package com.operametrix.ignition.git.automation;

import com.inductiveautomation.ignition.common.gson.JsonObject;
import com.inductiveautomation.ignition.gateway.dataroutes.RequestContext;
import com.operametrix.ignition.git.managers.FolderNames;
import com.operametrix.ignition.git.managers.GitManager;
import com.operametrix.ignition.git.managers.GitProjectManager;
import com.operametrix.ignition.git.managers.ProjectBackup;
import com.operametrix.ignition.git.managers.ProjectLoad;
import com.operametrix.ignition.git.managers.ProjectFile;
import com.operametrix.ignition.git.managers.Refusal;
import com.operametrix.ignition.git.managers.RepoLocator;
import com.operametrix.ignition.git.managers.SafePaths;
import com.operametrix.ignition.git.records.GitRunnerRecord;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The route a runner calls to install a release: the body is a project export zip, and the
 * project on this gateway is replaced by it.
 *
 * <p>A release replaces the whole project, not individual files — a file dropped from the
 * release must disappear from the gateway, which a copy-over never does. Two things are carried
 * across the replacement:
 * <ul>
 *   <li>{@code .git} — the module keeps the project's repository in the project folder, so
 *   deleting the folder would destroy it and every local commit. The working tree IS replaced, so
 *   afterwards the Changes list shows exactly how the gateway differs from its last commit.</li>
 *   <li>{@code ignition/global-props/data.bin} — the project properties hold per-gateway settings
 *   such as the default database connection, which a release ships neutral. A project set not
 *   to keep them takes the zip's, if it has one.</li>
 * </ul>
 *
 * <p>A release is authoritative: uncommitted edits on the gateway are overwritten, as with any
 * deployment. Before anything is replaced, every time, the whole project folder is moved to
 * {@code var/git-release/kept/<project>/<UTC time>} and kept there seven days; a swap that
 * fails moves it back, and every answer says where it is. The upload is streamed to {@code var/git-release}, outside
 * {@code projects/}, so a scan never sees a half-written project, then moved into place on the same
 * filesystem.
 */
public final class ReleaseReceiver {

    private static final Logger logger = LoggerFactory.getLogger(ReleaseReceiver.class);

    /** A Perspective project export is a few MB; this only stops a runaway upload filling the disk. */
    private static final long MAX_BYTES = 256L * 1024 * 1024;

    /** What a release may unpack to: a zip bomb must not fill the disk from a small upload. */
    static final long MAX_UNZIPPED_BYTES = 1024L * 1024 * 1024;
    static final int MAX_ENTRIES = 50_000;

    /** The {@code version} label goes into logs, events and a commit message; nothing else. */
    private static final Pattern VERSION = Pattern.compile("[\\w.+-]{0,64}");

    /** Project names are directory names; nothing that could climb out of {@code projects/}. */
    private static final Pattern PROJECT_NAME = Pattern.compile("[A-Za-z0-9_-]+");

    /** Per-gateway project properties, kept across a release and a replacing sync alike. */
    static final String GLOBAL_PROPS = "ignition/global-props/data.bin";

    private ReleaseReceiver() {
    }

    private static final class Refused extends Exception {
        private final int status;

        Refused(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    public static Object handle(RequestContext req, HttpServletResponse resp) {
        String rejected = RunnerAuth.reject(req, resp);
        if (rejected != null) {
            return rejected;
        }

        // Read from the raw query string, never getParameter(): without a zip Content-Type (curl's
        // default is form-urlencoded) getParameter makes Jetty parse the 256 MB body as a form and
        // the request dies with a 500 before a line of this runs.
        String project = queryParam(req, "project");
        String version = queryParam(req, "version");
        version = version == null ? "" : version.trim();
        if (project == null || !PROJECT_NAME.matcher(project).matches()) {
            resp.setStatus(HttpServletResponse.SC_BAD_REQUEST);
            return error("name the project with ?project=, letters, digits, _ and - only");
        }
        if (!VERSION.matcher(version).matches()) {
            resp.setStatus(HttpServletResponse.SC_BAD_REQUEST);
            return error("version: up to 64 letters, digits and . _ + - only");
        }
        // Opt-in: only a project someone set to Runner release, and that exists here, may be
        // replaced. A token alone once let a workflow create or overwrite any project it named.
        String refused = RunnerTrigger.refuse(project, GitRunnerRecord.MODE_RELEASE);
        if (refused != null) {
            resp.setStatus(HttpServletResponse.SC_CONFLICT);
            return error(refused);
        }
        if (!SyncScheduler.acquire(project)) {
            resp.setStatus(HttpServletResponse.SC_CONFLICT);
            return error("a sync or release of '" + project + "' is already running");
        }

        Path work = null;
        try {
            Path base = GitManager.getDataFolderPath().resolve("var").resolve("git-release");
            Files.createDirectories(base);
            work = Files.createTempDirectory(base, project + "-");

            Path zip = work.resolve("release.zip");
            long size = copyCapped(req.getRequest().getInputStream(), zip);
            if (size == 0) {
                throw new Refused(HttpServletResponse.SC_BAD_REQUEST,
                        "no release zip in the request body");
            }

            Path staged = work.resolve("project");
            int files;
            try {
                files = ReleaseZip.unzip(zip, staged, MAX_UNZIPPED_BYTES, MAX_ENTRIES);
            } catch (ReleaseZip.Refused r) {
                throw new Refused(r.status, r.getMessage());
            }
            if (!Files.isRegularFile(staged.resolve("project.json"))) {
                throw new Refused(HttpServletResponse.SC_BAD_REQUEST,
                        "the zip has no project.json at its root, so it is not a project export");
            }
            try {
                ProjectFile.checkFolder(staged, project, "the release zip");
                // Ignition's own export has "Load %" for the folder it stores as "Load %25", and cannot read that.
                FolderNames.store(staged);
            } catch (Refusal e) {
                throw new Refused(HttpServletResponse.SC_BAD_REQUEST, e.getMessage());
            }
            // A release carries no repository of its own; one in the zip would replace ours.
            deleteRecursively(staged.resolve(".git"));

            boolean keep = GitRunnerRecord.get().keepsProjectProperties(project);
            return install(project, version, staged, files, keep, resp);
        } catch (Refused r) {
            resp.setStatus(r.status);
            GitEvents.fire(GitEvent.of(GitEvent.RELEASE).project(project).user("runner")
                    .failure(r.getMessage()));
            return error(r.getMessage());
        } catch (Exception e) {
            logger.warn("Installing a release of '{}' failed.", project, e);
            resp.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            String reason = SafePaths.redact(GitEvents.reason(e), GitManager.getDataFolderPath());
            GitEvents.fire(GitEvent.of(GitEvent.RELEASE).project(project).user("runner").failure(reason));
            return error(reason);
        } finally {
            SyncScheduler.release(project);
            if (work != null) {
                try {
                    deleteRecursively(work);
                } catch (IOException e) {
                    logger.warn("Could not remove release staging folder {}.", work, e);
                }
            }
        }
    }

    /**
     * Swaps the release in ({@link #replace}), then records it (Combined) and loads it. Every answer
     * from the swap on says where the project folder as it was is: the backup of the replaced folder,
     * or, after a failed swap, back in place (with the backup of what was in its place, if anything).
     */
    static String install(String project, String version, Path staged, int files, boolean keep,
                          HttpServletResponse resp) throws Exception {
        String label = version.isEmpty() ? project : project + " " + version;
        Installed installed;
        try {
            installed = replace(project, staged, keep);
        } catch (SwapFailed e) {
            return failed(project, "The release " + label + " was not installed: " + e.getMessage(), false,
                    e.backup == null ? null : ProjectBackup.shown(e.backup), e, resp);
        }
        String propsNote = installed.propsNote();
        String kept = "; the replaced project folder is kept for 7 days at " + installed.backup();
        String committed;
        try {
            // Combined: the release is recorded in the gateway repository, limited to this project.
            committed = GitManager.combined()
                    ? com.operametrix.ignition.git.managers.DataDirGitManager.commitProjectFolder(project,
                            "Release " + label)
                    : null;
            ProjectLoad.take();
            GitProjectManager.importProject(project);
            GitProjectManager.reportHidden(project, "runner");
        } catch (Exception e) {
            return failed(project, "The release " + label + " is installed in the project folder, but recording or"
                    + " loading it failed: " + GitEvents.reason(e) + kept, true, installed.backup(), e, resp);
        }
        String note = ProjectLoad.take();
        boolean keptGit = Files.isDirectory(GitManager.getProjectFolderPath(project).resolve(".git"));

        logger.info("Runner installed release {} ({} files){}.", label, files, kept);
        String did = "Installed " + label + " (" + files + " files)" + (propsNote == null ? "" : "; " + propsNote) + kept;
        GitEvent.Builder event = GitEvent.of(GitEvent.RELEASE).project(project).user("runner");
        GitEvents.fire(note == null ? event.message(did).success() : event.warning(did + ". " + note));
        GitAudit.record(GitAudit.DELIVERY, "runner", project, null, committed,
                "Runner — release " + (version.isEmpty() ? "(no version)" : version) + ", " + files + " file(s)");

        JsonObject o = new JsonObject();
        o.addProperty("ok", note == null);
        o.addProperty("installed", true);
        o.addProperty("live", note == null);
        if (note != null) {
            // Not deployed as far as a workflow is concerned: its step fails, and the answer says why.
            resp.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            o.addProperty("error", note);
        }
        o.addProperty("project", project);
        o.addProperty("version", version);
        o.addProperty("files", files);
        o.addProperty("keptRepository", keptGit);
        o.addProperty("keptProjectProperties", ProjectProps.KEPT.equals(propsNote));
        if (committed != null) {
            o.addProperty("commit", committed);
        }
        o.addProperty("backup", installed.backup());
        return o.toString();
    }

    /**
     * Answers, logs and records a failure from the swap on, in {@code full}'s own words; only the log
     * says where the gateway is installed.
     */
    private static String failed(String project, String full, boolean installed, String backup, Exception e,
                                 HttpServletResponse resp) {
        logger.warn("{}", full, e);
        String message = SafePaths.redact(full, GitManager.getDataFolderPath());
        resp.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
        GitEvents.fire(GitEvent.of(GitEvent.RELEASE).project(project).user("runner").failure(message));
        JsonObject o = new JsonObject();
        o.addProperty("ok", false);
        o.addProperty("error", message);
        o.addProperty("installed", installed);
        o.addProperty("live", false);
        if (backup != null) {
            o.addProperty("backup", backup);
        }
        return o.toString();
    }

    /** What {@link #replace} did: the project-properties note (may be null) and the backup's path. */
    record Installed(String propsNote, String backup) {
    }

    /**
     * Test seam: called once the old folder is in its backup ({@code kept}), once the release is in
     * place ({@code release-moved}) and, after a failure, once the target is clear for the old
     * folder to go back ({@code cleared}).
     */
    static volatile java.util.function.Consumer<String> swapStep = step -> {
    };

    /**
     * Swaps the staged project in, keeping the repository and, unless the project takes them from
     * the release, the project properties.
     *
     * <p>Under the project's writers' lock and then its tree lock, the order every other writer
     * takes them, so no commit, pull or switch runs during the swap. First, every time, the project
     * folder is moved whole to its backup ({@link ProjectBackup#moveAside}, seven days); then the
     * staged folder is moved in and the backup's {@code .git} and project properties copied into it.
     * On a failure after the backup the folder is moved back ({@link #putBack}).
     */
    static Installed replace(String project, Path staged, boolean keep) throws Exception {
        Path target = GitManager.getProjectFolderPath(project);
        RepoLocator.Repo repo = GitManager.repoFor(project);
        synchronized (GitManager.lockFor(repo)) {
            synchronized (GitManager.treeLockFor(repo.root())) {
                if (!Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("project folder " + target + " is missing");
                }
                Path backup = ProjectBackup.moveAside(project, target);
                try {
                    swapStep.accept("kept");
                    Files.move(staged, target);
                    swapStep.accept("release-moved");
                    if (Files.isDirectory(backup.resolve(".git"), LinkOption.NOFOLLOW_LINKS)) {
                        ProjectBackup.copyTree(backup.resolve(".git"), target.resolve(".git"));
                    }
                    Path oldProps = backup.resolve(GLOBAL_PROPS);
                    String note = ProjectProps.settle(target.resolve(GLOBAL_PROPS),
                            Files.isRegularFile(oldProps) ? Files.readAllBytes(oldProps) : null, keep, "release",
                            project, GitEvent.of(GitEvent.RELEASE).project(project).user("runner"));
                    return new Installed(note, ProjectBackup.shown(backup));
                } catch (Throwable e) {
                    throw putBack(project, target, backup, e);
                }
            }
        }
    }

    /**
     * The swap failed: whatever is at the target is moved to a backup of its own and the project
     * folder moved back. Two renames; nothing is deleted. Answers what to throw.
     */
    private static SwapFailed putBack(String project, Path target, Path backup, Throwable cause) {
        String failed = swapReason(cause);
        Path other = null;
        try {
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                other = ProjectBackup.moveAside(project, target);
            }
            swapStep.accept("cleared");
            Files.move(backup, target);
            return new SwapFailed(failed + "; the project folder was put back as it was" + inItsPlace(other),
                    other, cause);
        } catch (IOException | RuntimeException e) {
            cause.addSuppressed(e);
            return new SwapFailed(failed + "; putting the project folder back failed too (" + swapReason(e)
                    + "): as it was, it is kept for 7 days at " + ProjectBackup.shown(backup) + " (copy it back to "
                    + target + " to restore it)" + inItsPlace(other), backup, cause);
        }
    }

    private static String inItsPlace(Path other) {
        return other == null ? ""
                : ", and what was in its place is kept for 7 days at " + ProjectBackup.shown(other);
    }

    /** {@link GitEvents#reason}, but a save that recreated the folder in the gap in words: its own message is a path. */
    private static String swapReason(Throwable e) {
        return e instanceof FileAlreadyExistsException ? "the project folder was recreated during the swap"
                : GitEvents.reason(e);
    }

    /** A failed swap: the message says where the project folder is, {@code backup} (may be null) what was kept. */
    static final class SwapFailed extends IOException {
        final Path backup;

        SwapFailed(String message, Path backup, Throwable cause) {
            super(message, cause);
            this.backup = backup;
        }
    }

    private static long copyCapped(InputStream in, Path out) throws IOException, Refused {
        long total = 0;
        try (InputStream src = in; OutputStream dst = Files.newOutputStream(out)) {
            byte[] buf = new byte[65536];
            int read;
            while ((read = src.read(buf)) != -1) {
                total += read;
                if (total > MAX_BYTES) {
                    throw new Refused(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE,
                            "release is larger than " + (MAX_BYTES / (1024 * 1024)) + " MB");
                }
                dst.write(buf, 0, read);
            }
        }
        return total;
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
    }

    private static String queryParam(RequestContext req, String name) {
        String query = req.getRequest().getQueryString();
        if (query == null) {
            return null;
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            String key = eq < 0 ? pair : pair.substring(0, eq);
            if (name.equals(URLDecoder.decode(key, StandardCharsets.UTF_8))) {
                return eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private static String error(String message) {
        JsonObject o = new JsonObject();
        o.addProperty("ok", false);
        o.addProperty("error", message);
        return o.toString();
    }
}

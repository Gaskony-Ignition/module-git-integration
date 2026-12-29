package com.operametrix.ignition.git.automation;

import com.inductiveautomation.ignition.common.gson.JsonObject;
import com.inductiveautomation.ignition.gateway.dataroutes.RequestContext;
import com.operametrix.ignition.git.GatewayHook;
import com.operametrix.ignition.git.managers.GitManager;
import com.operametrix.ignition.git.managers.GitProjectManager;
import com.operametrix.ignition.git.managers.IgnitionReformat;
import com.operametrix.ignition.git.managers.PageReset;
import com.operametrix.ignition.git.managers.RepoLocator;
import com.operametrix.ignition.git.records.GitRunnerRecord;
import jakarta.servlet.http.HttpServletResponse;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.StatusCommand;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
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
 * deployment, and kept first under {@code refs/gitcfg/backup/<time>-release} for seven days. The
 * old folder is renamed aside and put back on any failure, so a failed install changes nothing.
 * The upload is streamed to {@code var/git-release}, outside {@code projects/}, so a
 * scan never sees a half-written project, then moved into place on the same filesystem.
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
            // A release carries no repository of its own; one in the zip would replace ours.
            deleteRecursively(staged.resolve(".git"));

            boolean keep = GitRunnerRecord.get().keepsProjectProperties(project);
            Installed installed = replace(project, staged, work, keep);
            String propsNote = installed.propsNote();
            boolean keptGit = Files.isDirectory(GitManager.getProjectFolderPath(project).resolve(".git"));
            // Combined: the release is recorded in the gateway repository, limited to this project.
            String committed = GitManager.combined()
                    ? com.operametrix.ignition.git.managers.DataDirGitManager.commitProjectFolder(project,
                            "Release " + (version.isEmpty() ? project : project + " " + version))
                    : null;

            GitProjectManager.importProject(project);
            try {
                GatewayHook.getContext().getProjectManager().requestScan();
            } catch (Exception e) {
                logger.warn("Project scan request after installing a release failed.", e);
            }

            String label = version.isEmpty() ? project : project + " " + version;
            logger.info("Runner installed release {} ({} files).", label, files);
            GitEvents.fire(GitEvent.of(GitEvent.RELEASE)
                    .project(project)
                    .user("runner")
                    .message("Installed " + label + " (" + files + " files)"
                            + (propsNote == null ? "" : "; " + propsNote)
                            + (installed.backup() == null ? ""
                                    : "; uncommitted changes kept in " + installed.backup()))
                    .success());
            GitAudit.record(GitAudit.DELIVERY, "runner", project, null, committed,
                    "Runner — release " + (version.isEmpty() ? "(no version)" : version) + ", " + files + " file(s)");

            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("project", project);
            o.addProperty("version", version);
            o.addProperty("files", files);
            o.addProperty("keptRepository", keptGit);
            o.addProperty("keptProjectProperties", ProjectProps.KEPT.equals(propsNote));
            if (committed != null) {
                o.addProperty("commit", committed);
            }
            if (installed.backup() != null) {
                o.addProperty("backup", installed.backup());
            }
            return o.toString();
        } catch (Refused r) {
            resp.setStatus(r.status);
            GitEvents.fire(GitEvent.of(GitEvent.RELEASE).project(project).user("runner")
                    .failure(r.getMessage()));
            return error(r.getMessage());
        } catch (Exception e) {
            logger.warn("Installing a release of '{}' failed.", project, e);
            resp.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            GitEvents.fire(GitEvent.of(GitEvent.RELEASE).project(project).user("runner")
                    .failure(GitEvents.reason(e)));
            return error(GitEvents.reason(e));
        } finally {
            SyncScheduler.release(project);
            discardWork(work);
        }
    }

    /** What {@link #replace} did: the project-properties note and the backup ref, either may be null. */
    record Installed(String propsNote, String backup) {
    }

    /** Where {@link #replace} puts the old project folder inside the staging folder. */
    static final String OLD = "old";

    /**
     * Test seam: called after each step of the swap ({@code old-moved}, {@code release-moved},
     * {@code git-moved}), so a test can land a save or a {@code .git} in between.
     */
    static volatile java.util.function.Consumer<String> swapStep = step -> {
    };

    /**
     * Swaps the staged project in, keeping the repository and, unless the project takes them from
     * the release, the project properties.
     *
     * <p>Under the project's writers' lock and then its tree lock, the order every other writer
     * takes them, so no commit, pull or switch runs during the swap. The uncommitted state is kept
     * first under {@code refs/gitcfg/backup/<time>-release} (in Combined, in the gateway
     * repository), as Sync — replace keeps its own. The old folder is then renamed into
     * {@code work}, never deleted file by file, the staged one renamed in, and {@code .git} moved
     * across. Any failure puts the old folder back as it was; a save that landed in a folder
     * recreated in between is kept in it.
     */
    static Installed replace(String project, Path staged, Path work, boolean keep) throws Exception {
        Path target = GitManager.getProjectFolderPath(project);
        RepoLocator.Repo repo = GitManager.repoFor(project);
        synchronized (GitManager.lockFor(repo)) {
            synchronized (GitManager.treeLockFor(repo.root())) {
                if (!Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("project folder " + target + " is missing");
                }
                String backup = backup(repo);
                Path old = work.resolve(OLD);
                boolean hadGit = Files.isDirectory(target.resolve(".git"), LinkOption.NOFOLLOW_LINKS);
                Files.move(target, old);
                boolean gitMoved = false;
                try {
                    swapStep.accept("old-moved");
                    Files.move(staged, target);
                    swapStep.accept("release-moved");
                    if (hadGit) {
                        Files.move(old.resolve(".git"), target.resolve(".git"));
                        gitMoved = true;
                    }
                    swapStep.accept("git-moved");
                    Path oldProps = old.resolve(GLOBAL_PROPS);
                    String note = ProjectProps.settle(target.resolve(GLOBAL_PROPS),
                            Files.isRegularFile(oldProps) ? Files.readAllBytes(oldProps) : null, keep, "release",
                            project, GitEvent.of(GitEvent.RELEASE).project(project).user("runner"));
                    return new Installed(note, backup);
                } catch (Exception | Error e) {
                    try {
                        rollBack(target, old, staged, work, gitMoved);
                    } catch (Exception r) {
                        e.addSuppressed(r);
                        logger.error("Could not put project '{}' back after a failed release; the old folder,"
                                + " with its repository, is {}.", project, old, r);
                    }
                    throw e;
                }
            }
        }
    }

    /**
     * Keeps the project's uncommitted changes, as they are on disk, in a {@code release} backup on
     * top of HEAD, and returns its ref; null when there is no repository, no commit or nothing
     * uncommitted. Ignition's own reformatting and the per-gateway project properties do not count.
     */
    private static String backup(RepoLocator.Repo repo) throws Exception {
        if (!Files.isDirectory(repo.root().resolve(".git"))) {
            return null;
        }
        try (Git git = GitManager.getGit(repo.root())) {
            Repository r = git.getRepository();
            ObjectId head = r.resolve(Constants.HEAD);
            if (head == null) {
                return null;
            }
            StatusCommand sc = git.status();
            if (repo.scoped()) {
                sc.addPath(repo.pathspec());
            }
            List<String> changed = new ArrayList<>();
            for (String p : IgnitionReformat.realChanges(r, sc.call())) {
                if (repo.contains(p) && !p.equals(repo.prefix() + GLOBAL_PROPS)) {
                    changed.add(p);
                }
            }
            if (changed.isEmpty()) {
                return null;
            }
            String ref = PageReset.writeBackup(r, head, changed, "release", "runner");
            PageReset.prune(r, System.currentTimeMillis());
            return ref;
        }
    }

    /**
     * Puts the old folder back at {@code target}: its {@code .git} first if it was moved across,
     * then whatever is at {@code target} aside, then the old folder in. What was set aside is the
     * release when it had been moved in (dropped with {@code work}), or else a folder something
     * recreated in the gap, whose files are saves and are copied over the restored project.
     */
    private static void rollBack(Path target, Path old, Path staged, Path work, boolean gitMoved)
            throws IOException {
        if (gitMoved) {
            Files.move(target.resolve(".git"), old.resolve(".git"));
        }
        Path aside = null;
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            aside = work.resolve("set-aside");
            Files.move(target, aside);
        }
        Files.move(old, target);
        if (aside != null && Files.exists(staged, LinkOption.NOFOLLOW_LINKS)) {
            copyOver(aside, target);
        }
    }

    /** Copies every file under {@code from} over {@code to}, except a {@code .git}. */
    private static void copyOver(Path from, Path to) throws IOException {
        try (Stream<Path> walk = Files.walk(from)) {
            for (Path p : walk.sorted().toList()) {
                Path rel = from.relativize(p);
                if (rel.getNameCount() > 0 && rel.getName(0).toString().equals(".git")) {
                    continue;
                }
                Path dest = to.resolve(rel.toString());
                if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                    Files.createDirectories(dest);
                } else if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                    Files.copy(p, dest, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    /**
     * Removes the staging folder, unless it holds the project's only repository (a rollback that
     * could not put the old folder back): then it stays, and the log names it.
     */
    static void discardWork(Path work) {
        if (work == null) {
            return;
        }
        if (Files.exists(work.resolve(OLD).resolve(".git"), LinkOption.NOFOLLOW_LINKS)) {
            logger.error("Release staging folder {} holds the project's repository; it is kept. Move {} back"
                    + " to the project folder.", work, work.resolve(OLD).resolve(".git"));
            return;
        }
        try {
            deleteRecursively(work);
        } catch (IOException e) {
            logger.warn("Could not remove release staging folder {}.", work, e);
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

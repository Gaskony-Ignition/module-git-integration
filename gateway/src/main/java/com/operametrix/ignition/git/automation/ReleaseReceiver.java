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
 * deployment, and kept first under {@code refs/gitcfg/backup/<time>-release} for seven days (the
 * ref is logged). Where the repository cannot hold what is overwritten — no repository, no commit
 * yet, gitignored files, or a file saved during the swap — the old folder itself is kept for seven
 * days under {@code var/git-release/kept/}. The old folder is renamed aside and put back on any
 * failure of the swap, so a failed swap changes nothing. Once the swap is done the release is
 * installed: a failure recording (Combined) or loading it answers an error that says the release
 * is in and names the backup and kept folder. The upload is streamed to {@code var/git-release}, outside {@code projects/}, so a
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
            return install(project, version, staged, work, files, keep, resp);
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

    /**
     * Swaps the release in ({@link #replace}), then records it (Combined) and loads it. A failure in
     * the swap puts the old project back; a failure after it leaves the release installed, and the
     * answer says so and names the backup and the kept folder, if any.
     */
    static String install(String project, String version, Path staged, Path work, int files, boolean keep,
                          HttpServletResponse resp) throws Exception {
        Installed installed = replace(project, staged, work, keep);
        String propsNote = installed.propsNote();
        String label = version.isEmpty() ? project : project + " " + version;
        String committed;
        try {
            // Combined: the release is recorded in the gateway repository, limited to this project.
            committed = GitManager.combined()
                    ? com.operametrix.ignition.git.managers.DataDirGitManager.commitProjectFolder(project,
                            "Release " + label)
                    : null;
            GitProjectManager.importProject(project);
        } catch (Exception e) {
            String message = "The release " + label + " is installed in the project folder, but recording or"
                    + " loading it failed: " + GitEvents.reason(e) + kept(installed);
            logger.warn("{}", message, e);
            resp.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            GitEvents.fire(GitEvent.of(GitEvent.RELEASE).project(project).user("runner").failure(message));
            JsonObject o = new JsonObject();
            o.addProperty("ok", false);
            o.addProperty("error", message);
            o.addProperty("installed", true);
            if (installed.backup() != null) {
                o.addProperty("backup", installed.backup());
            }
            if (installed.kept() != null) {
                o.addProperty("keptFolder", installed.kept());
            }
            return o.toString();
        }
        try {
            GatewayHook.getContext().getProjectManager().requestScan();
        } catch (Exception e) {
            logger.warn("Project scan request after installing a release failed.", e);
        }
        boolean keptGit = Files.isDirectory(GitManager.getProjectFolderPath(project).resolve(".git"));

        logger.info("Runner installed release {} ({} files).", label, files);
        GitEvents.fire(GitEvent.of(GitEvent.RELEASE)
                .project(project)
                .user("runner")
                .message("Installed " + label + " (" + files + " files)"
                        + (propsNote == null ? "" : "; " + propsNote) + kept(installed))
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
        if (installed.kept() != null) {
            o.addProperty("keptFolder", installed.kept());
        }
        return o.toString();
    }

    /** "; uncommitted changes kept in …; the replaced folder kept at …", for what applies. */
    private static String kept(Installed installed) {
        return (installed.backup() == null ? "" : "; uncommitted changes kept in " + installed.backup())
                + (installed.kept() == null ? ""
                        : "; the replaced project folder is kept for 7 days at " + installed.kept());
    }

    /**
     * What {@link #replace} did: the project-properties note, the backup ref and the folder the old
     * project was kept in; each may be null.
     */
    record Installed(String propsNote, String backup, String kept) {
    }

    /** Where replaced project folders are kept, beside the staging folders; each named {@code <UTC time>-<project>}. */
    static final String KEPT = "kept";

    /** How long a kept project folder stays, as the backup refs. */
    static final long KEEP_MS = 7L * 24 * 60 * 60 * 1000;

    static final java.time.format.DateTimeFormatter STAMP =
            java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(java.time.ZoneOffset.UTC);

    /** Where {@link #replace} renames the old folder once the release is in and nothing in it needs keeping. */
    private static final String REPLACED = "replaced";

    /** Where {@link #replace} puts the old project folder inside the staging folder. */
    static final String OLD = "old";

    /**
     * Test seam: called after each step of the swap ({@code backed-up}, {@code old-moved},
     * {@code release-moved}, {@code git-moved}) and before a rollback moves the old folder back
     * ({@code rolling-back}), so a test can land a save or a {@code .git} in between.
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
     * recreated in between is kept in it. Once the release is in, the old folder is dropped with
     * {@code work}, or kept seven days ({@link #keep}) when the backup does not hold all of it.
     */
    static Installed replace(String project, Path staged, Path work, boolean keep) throws Exception {
        Path target = GitManager.getProjectFolderPath(project);
        RepoLocator.Repo repo = GitManager.repoFor(project);
        synchronized (GitManager.lockFor(repo)) {
            synchronized (GitManager.treeLockFor(repo.root())) {
                if (!Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("project folder " + target + " is missing");
                }
                Before before = backup(repo, project);
                swapStep.accept("backed-up");
                Path old = work.resolve(OLD);
                boolean hadGit = Files.isDirectory(target.resolve(".git"), LinkOption.NOFOLLOW_LINKS);
                Files.move(target, old);
                boolean gitMoved = false;
                String note;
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
                    note = ProjectProps.settle(target.resolve(GLOBAL_PROPS),
                            Files.isRegularFile(oldProps) ? Files.readAllBytes(oldProps) : null, keep, "release",
                            project, GitEvent.of(GitEvent.RELEASE).project(project).user("runner"));
                } catch (Exception | Error e) {
                    try {
                        rollBack(target, old, staged, work, gitMoved);
                    } catch (Exception r) {
                        e.addSuppressed(r);
                        logger.error("Could not put project '{}' back after a failed release; the old folder"
                                + " is {}, which is kept.", project, old, r);
                    }
                    throw e;
                }
                // The release is in. The old folder goes unless something in it is not in the backup.
                String why = before.keepReason() != null ? before.keepReason() : savedSince(repo, before, old);
                String kept = null;
                if (why != null) {
                    kept = keep(project, old, work, why);
                } else {
                    Files.move(old, work.resolve(REPLACED));
                }
                return new Installed(note, before.ref(), kept);
            }
        }
    }

    /**
     * What {@link #backup} found: the backup ref (null when nothing was uncommitted), the commit
     * the old folder's files are in (the backup, else HEAD; null with no commit), and why the old
     * folder must be kept as well, when the repository cannot hold all of it.
     */
    record Before(String ref, ObjectId reference, String keepReason) {
    }

    /**
     * Keeps the project's uncommitted changes, as they are on disk, in a {@code release} backup on
     * top of HEAD, logging its ref. Ignition's own reformatting and the per-gateway project
     * properties do not count. With no repository, no commit or a gitignored file in the project,
     * the repository cannot hold what the release overwrites, and the answer says so.
     */
    private static Before backup(RepoLocator.Repo repo, String project) throws Exception {
        if (!Files.isDirectory(repo.root().resolve(".git"))) {
            return new Before(null, null, "the project has no repository");
        }
        try (Git git = GitManager.getGit(repo.root())) {
            Repository r = git.getRepository();
            ObjectId head = r.resolve(Constants.HEAD);
            if (head == null) {
                return new Before(null, null, "the project's repository has no commit yet");
            }
            StatusCommand sc = git.status();
            if (repo.scoped()) {
                sc.addPath(repo.pathspec());
            }
            org.eclipse.jgit.api.Status status = sc.call();
            List<String> changed = new ArrayList<>();
            for (String p : IgnitionReformat.realChanges(r, status)) {
                if (repo.contains(p) && !p.equals(repo.prefix() + GLOBAL_PROPS)) {
                    changed.add(p);
                }
            }
            String ignored = null;
            for (String p : status.getIgnoredNotInIndex()) {
                if (repo.contains(p) && !p.equals(repo.prefix() + GLOBAL_PROPS)) {
                    ignored = p;
                    break;
                }
            }
            String why = ignored == null ? null : "the project has gitignored files (first: " + ignored + ")";
            if (changed.isEmpty()) {
                return new Before(null, head, why);
            }
            String ref = PageReset.writeBackup(r, head, changed, "release", "runner");
            PageReset.prune(r, System.currentTimeMillis());
            logger.info("Release of '{}': its {} uncommitted change(s) are kept in {}.", project, changed.size(), ref);
            return new Before(ref, r.resolve(ref), why);
        }
    }

    /**
     * Why the old folder holds something the backup does not: a file saved between the backup's
     * status read and the rename, which differs from (or is missing in) the commit the backup left
     * it in. Null when every file is there, or when there is no commit to compare with (then
     * {@link Before#keepReason} already keeps the folder).
     */
    private static String savedSince(RepoLocator.Repo repo, Before before, Path old) {
        if (before.reference() == null) {
            return null;
        }
        try (Git git = GitManager.getGit(repo.root()); Stream<Path> walk = Files.walk(old)) {
            Repository r = git.getRepository();
            try (org.eclipse.jgit.revwalk.RevWalk w = new org.eclipse.jgit.revwalk.RevWalk(r)) {
                org.eclipse.jgit.revwalk.RevTree tree = w.parseCommit(before.reference()).getTree();
                for (Path p : walk.filter(f -> Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)).sorted().toList()) {
                    String rel = old.relativize(p).toString().replace('\\', '/');
                    if (rel.equals(".git") || rel.startsWith(".git/") || rel.equals(GLOBAL_PROPS)) {
                        continue;
                    }
                    String path = repo.prefix() + rel;
                    try (org.eclipse.jgit.treewalk.TreeWalk t = org.eclipse.jgit.treewalk.TreeWalk.forPath(r, path, tree)) {
                        if (t == null || !IgnitionReformat.sameContent(path, r.open(t.getObjectId(0)).getBytes(),
                                Files.readAllBytes(p))) {
                            return "a file was saved while the release was being installed (first: " + rel + ")";
                        }
                    }
                }
            }
            return null;
        } catch (Exception e) {
            return "the old folder could not be compared with the backup (" + e + ")";
        }
    }

    /**
     * Moves the old folder to {@code var/git-release/kept/<UTC time>-<project>}, where it stays seven
     * days, and returns that path; older kept folders are pruned. Left in {@code work} if the move
     * fails, which then is not removed.
     */
    private static String keep(String project, Path old, Path work, String why) {
        Path root = work.getParent().resolve(KEPT);
        try {
            Files.createDirectories(root);
            pruneKept(root, System.currentTimeMillis());
            String stamp = STAMP.format(java.time.Instant.now());
            Path dest = root.resolve(stamp + "-" + project);
            for (int i = 2; Files.exists(dest, LinkOption.NOFOLLOW_LINKS); i++) {
                dest = root.resolve(stamp + "-" + project + "-" + i);
            }
            Files.move(old, dest);
            logger.warn("Release of '{}': {}, so the replaced project folder is kept for 7 days at {}.",
                    project, why, dest);
            return dest.toString();
        } catch (IOException e) {
            logger.error("Release of '{}': {}, but the replaced project folder could not be moved to {}; it stays at {}.",
                    project, why, root, old, e);
            return old.toString();
        }
    }

    /** Deletes the kept project folders whose name says they are older than seven days; answers their names. */
    static List<String> pruneKept(Path root, long now) throws IOException {
        List<String> gone = new ArrayList<>();
        if (!Files.isDirectory(root)) {
            return gone;
        }
        try (Stream<Path> list = Files.list(root)) {
            for (Path p : list.toList()) {
                String name = p.getFileName().toString();
                long when;
                try {
                    when = java.time.Instant.from(STAMP.parse(name.substring(0, Math.min(name.length(), 16))))
                            .toEpochMilli();
                } catch (RuntimeException e) {
                    continue;
                }
                if (now - when > KEEP_MS) {
                    deleteRecursively(p);
                    gone.add(name);
                }
            }
        }
        return gone;
    }

    /**
     * Puts the old folder back at {@code target}: its {@code .git} first if it was moved across,
     * then whatever is at {@code target} aside, then the old folder in. What was set aside is the
     * release when it had been moved in (dropped with {@code work}), or else a folder something
     * recreated in the gap, whose files are saves and are copied over the restored project. A
     * folder recreated again while this runs is set aside once more and the move retried once.
     */
    private static void rollBack(Path target, Path old, Path staged, Path work, boolean gitMoved)
            throws IOException {
        if (gitMoved) {
            Files.move(target.resolve(".git"), old.resolve(".git"));
        }
        List<Path> saves = new ArrayList<>();
        for (int attempt = 1; ; attempt++) {
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                Path aside = work.resolve(attempt == 1 ? "set-aside" : "set-aside-" + attempt);
                Files.move(target, aside);
                // The first is the release if it was moved in; a folder set aside on the retry is always saves.
                if (attempt > 1 || Files.exists(staged, LinkOption.NOFOLLOW_LINKS)) {
                    saves.add(aside);
                }
            }
            swapStep.accept("rolling-back");
            try {
                Files.move(old, target);
                break;
            } catch (java.nio.file.FileAlreadyExistsException e) {
                if (attempt >= 2) {
                    throw e;
                }
            }
        }
        for (Path s : saves) {
            copyOver(s, target);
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
     * Removes the staging folder, unless the old project folder is still in it (a rollback that
     * could not put it back, or a kept folder that could not be moved): then it stays, with or
     * without a {@code .git}, and the log names it.
     */
    static void discardWork(Path work) {
        if (work == null) {
            return;
        }
        Path old = work.resolve(OLD);
        if (Files.exists(old, LinkOption.NOFOLLOW_LINKS)) {
            logger.error("Release staging folder {} still holds the project's old folder {}"
                    + (Files.exists(old.resolve(".git"), LinkOption.NOFOLLOW_LINKS) ? ", with its repository" : "")
                    + "; it is kept. If the project folder is not as it was, move {} back to it.", work, old, old);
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

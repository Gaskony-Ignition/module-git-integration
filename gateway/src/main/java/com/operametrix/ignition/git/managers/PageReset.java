package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.ResetCommand;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheEditor;
import org.eclipse.jgit.dircache.DirCacheEntry;
import org.eclipse.jgit.lib.BranchConfig;
import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.RepositoryState;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * History's Reset and Changes' Discard on one repository (the gateway repository, a project's own, or
 * a project's folder of the gateway's in Combined, where a reset still moves the whole repository).
 * Before anything is thrown away it is kept in a backup commit under {@link #BACKUP_PREFIX}: the old
 * HEAD with the uncommitted files laid over it, so Undo can put them back. Backups older than seven
 * days are pruned each time a new one is written. A refusal is a {@link Refusal} (409).
 */
public final class PageReset {

    public static final String BACKUP_PREFIX = "refs/gitcfg/backup/";
    static final long KEEP_MS = 7L * 24 * 60 * 60 * 1000;
    private static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final int MAX_LISTED = 200;

    private PageReset() {
    }

    public enum Mode {
        SOFT, MIXED, HARD;

        public static Mode of(String s) {
            try {
                return valueOf(s == null ? "" : s.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Mode must be soft, mixed or hard.");
            }
        }

        ResetCommand.ResetType type() {
            return ResetCommand.ResetType.valueOf(name());
        }
    }

    /** One commit that would leave the branch. */
    public record Leaving(String sha, String subject) {
    }

    /**
     * What a reset would do. {@code files} (hard) are the paths the working tree changes in,
     * {@code uncommitted} the changes a hard reset overwrites (kept in the backup), both
     * project-relative (a leading {@code /} outside the project). {@code refused} is why it cannot run.
     */
    public record Preview(String branch, String target, String mode, List<Leaving> leaving, int leavingCount,
                          List<String> files, List<String> uncommitted, boolean wholeGateway, String refused) {
    }

    /** The result of a reset or discard: HEAD before and after, the backup ref (or null), files changed on disk. */
    public record Result(ObjectId before, ObjectId after, String backup, List<String> changed) {
    }

    /**
     * @param combined the repository is the shared gateway repository (Combined layout): a reset
     *                 there moves every project and the config, so a hard one is refused while
     *                 anything outside the picked scope is uncommitted
     */
    public static Preview preview(Git git, RepoLocator.Repo repo, boolean combined, String sha, Mode mode)
            throws Exception {
        Repository r = git.getRepository();
        String full = r.getFullBranch();
        ObjectId head = r.resolve(Constants.HEAD);
        RevCommit target = commit(r, sha);
        String branch = full != null && full.startsWith(Constants.R_HEADS) ? Repository.shortenRefName(full) : null;
        List<Leaving> leaving = new ArrayList<>();
        Set<ObjectId> leavingIds = new HashSet<>();
        if (head != null) {
            try (RevWalk w = new RevWalk(r)) {
                w.markStart(w.parseCommit(head));
                w.markUninteresting(w.parseCommit(target));
                for (RevCommit c : w) {
                    leavingIds.add(c.copy());
                    if (leaving.size() < MAX_LISTED) {
                        leaving.add(new Leaving(c.name(), c.getShortMessage()));
                    }
                }
            }
        }
        List<String> files = new ArrayList<>();
        List<String> uncommitted = new ArrayList<>();
        List<String> outside = new ArrayList<>();
        if (mode == Mode.HARD && head != null) {
            for (String f : ProjectScope.changedBetween(r, head, target)) {
                files.add(repo.toProjectPath(f));
            }
            for (String f : overwritten(git, target)) {
                if (inScope(repo, combined, f)) {
                    uncommitted.add(repo.toProjectPath(f));
                } else {
                    outside.add(f);
                }
            }
        }
        String refused = null;
        if (branch == null) {
            refused = "HEAD is not on a branch, so there is no branch to reset.";
        } else if (r.getRepositoryState() != RepositoryState.SAFE) {
            refused = "A " + r.getRepositoryState().getDescription().toLowerCase(Locale.ROOT)
                    + " is open in this repository. Finish or abort it first.";
        } else if (target.equals(head)) {
            refused = branch + " is already at " + target.abbreviate(7).name() + ".";
        } else {
            refused = belowUpstream(r, full, branch, target, leavingIds);
        }
        if (refused == null && !outside.isEmpty()) {
            refused = "A hard reset moves the whole gateway repository and would throw away "
                    + outside.size() + " uncommitted change(s) outside "
                    + (repo.scoped() ? "this project" : "the gateway configuration")
                    + " (first: " + outside.get(0) + "). Commit or discard them first.";
        }
        return new Preview(branch, target.name(), mode.name().toLowerCase(Locale.ROOT), leaving, leavingIds.size(),
                files, uncommitted, combined, refused);
    }

    /** Moves the branch to {@code sha}; a hard reset first writes the backup and prunes old ones. */
    public static Result reset(Git git, RepoLocator.Repo repo, boolean combined, String sha, Mode mode,
                               String who) throws Exception {
        Preview p = preview(git, repo, combined, sha, mode);
        if (p.refused() != null) {
            throw new Refusal(p.refused());
        }
        Repository r = git.getRepository();
        ObjectId before = r.resolve(Constants.HEAD);
        ObjectId target = ObjectId.fromString(p.target());
        String backup = null;
        Set<String> changed = new LinkedHashSet<>();
        if (mode == Mode.HARD) {
            ProjectFile.check(r, target);
            List<String> dirty = overwritten(git, target);
            backup = writeBackup(r, before, dirty, "reset", who);
            changed.addAll(ProjectScope.changedBetween(r, before, target));
            changed.addAll(dirty);
        }
        GitManager.inTree(git, () -> git.reset().setMode(mode.type()).setRef(target.name()).call());
        prune(r, System.currentTimeMillis());
        return new Result(before, r.resolve(Constants.HEAD), backup, new ArrayList<>(changed));
    }

    /**
     * Throws away the uncommitted changes of the listed resources (paths from {@link PageCommit#changes}),
     * after saving them to a backup. Answers the repo-relative files put back.
     */
    public static Result discard(Git git, RepoLocator.Repo repo, List<String> items, String who) throws Exception {
        return discard(git, repo, items, List.of(), who);
    }

    /**
     * As {@link #discard(Git, RepoLocator.Repo, List, String)}, also putting back {@code reformatted}:
     * repo-relative files Ignition only rewrote ({@link IgnitionReformat#reformatted}), which
     * {@link PageCommit#changes} does not list but the Designer's Commit panel does.
     */
    public static Result discard(Git git, RepoLocator.Repo repo, List<String> items, List<String> reformatted,
                                 String who) throws Exception {
        Repository r = git.getRepository();
        ObjectId head = r.resolve(Constants.HEAD);
        if (head == null) {
            throw new Refusal("There is no commit yet to put the files back to.");
        }
        java.util.Map<String, List<String>> listed = new java.util.HashMap<>();
        for (PageCommit.Change c : PageCommit.changes(git, repo)) {
            listed.put(c.path(), c.files());
        }
        Set<String> files = new LinkedHashSet<>();
        for (String item : items == null ? List.<String>of() : items) {
            String p = SafePaths.repoPath(item);
            List<String> f = listed.get(p);
            if (f == null) {
                throw new IllegalArgumentException("'" + p + "' has no uncommitted change here.");
            }
            for (String x : f) {
                files.add(repo.toRepoPath(x));
            }
        }
        files.addAll(reformatted);
        if (files.isEmpty()) {
            throw new IllegalArgumentException("Tick at least one resource to discard.");
        }
        ProjectFile.check(r, head, files);
        String backup = writeBackup(r, head, new ArrayList<>(files), "discard", who);
        List<String> list = new ArrayList<>(files);
        ResetCommand unstage = git.reset();
        list.forEach(unstage::addPath);
        unstage.call();
        putBack(git, head, list);
        prune(r, System.currentTimeMillis());
        return new Result(head, head, backup, list);
    }

    /** Whether a repo-relative path belongs to what was picked (Combined: its project, or everything but projects/). */
    private static boolean inScope(RepoLocator.Repo repo, boolean combined, String f) {
        if (repo.scoped()) {
            return repo.contains(f);
        }
        return !combined || !f.startsWith("projects/");
    }

    /**
     * Uncommitted changes a hard reset to {@code target} overwrites: every real change to a tracked
     * or staged file, and an untracked file only when the target has one at that path. Ignition's
     * reformatting of imported JSON is not a change ({@link IgnitionReformat}).
     */
    static List<String> overwritten(Git git, ObjectId target) throws Exception {
        Repository r = git.getRepository();
        Status s = git.status().call();
        Set<String> untracked = s.getUntracked();
        List<String> out = new ArrayList<>();
        try (RevWalk w = new RevWalk(r)) {
            var tree = w.parseCommit(target).getTree();
            for (String f : IgnitionReformat.realChanges(r, s)) {
                if (!untracked.contains(f) || TreeWalk.forPath(r, f, tree) != null) {
                    out.add(f);
                }
            }
        }
        return out;
    }

    /**
     * The reason a reset to {@code target} is refused because it would drop commits the branch's
     * upstream already has, or null. The upstream is the configured one, else the same name on a remote.
     */
    private static String belowUpstream(Repository r, String full, String branch, RevCommit target,
                                        Set<ObjectId> leaving) throws IOException {
        if (leaving.isEmpty()) {
            return null;
        }
        if (PushInFlight.any(r)) {
            for (ObjectId c : leaving) {
                if (PushInFlight.holds(r, c)) {
                    return "Refused: this would drop commit " + c.abbreviate(7).name() + " from " + branch
                            + " while it is being pushed. Wait for the push to end.";
                }
            }
        }
        String up = new BranchConfig(r.getConfig(), branch).getRemoteTrackingBranch();
        Ref upstream = up == null ? null : r.exactRef(up);
        if (upstream == null) {
            for (String remote : r.getRemoteNames()) {
                upstream = r.exactRef(Constants.R_REMOTES + remote + "/" + branch);
                if (upstream != null) {
                    break;
                }
            }
        }
        if (upstream == null || upstream.getObjectId() == null) {
            return null;
        }
        int dropped = 0;
        RevCommit first = null;
        try (RevWalk w = new RevWalk(r)) {
            w.markStart(w.parseCommit(upstream.getObjectId()));
            w.markUninteresting(w.parseCommit(target));
            for (RevCommit c : w) {
                if (leaving.contains(c)) {
                    dropped++;
                    if (first == null) {
                        first = c;
                    }
                }
            }
        }
        if (dropped == 0) {
            return null;
        }
        String name = Repository.shortenRefName(upstream.getName());
        return "Refused: this would move " + branch + " below " + name + ", dropping " + dropped
                + " commit(s) already on the remote (first: " + first.abbreviate(7).name() + " "
                + first.getShortMessage() + "). A reset never takes back pushed commits; revert them instead.";
    }

    private static RevCommit commit(Repository r, String sha) throws IOException {
        if (sha == null || !ObjectId.isId(sha.trim())) {
            throw new IllegalArgumentException("A full commit SHA is required.");
        }
        try (RevWalk w = new RevWalk(r)) {
            return w.parseCommit(ObjectId.fromString(sha.trim()));
        } catch (org.eclipse.jgit.errors.MissingObjectException
                 | org.eclipse.jgit.errors.IncorrectObjectTypeException e) {
            throw new IllegalArgumentException("No commit " + sha.trim() + " in this repository.");
        }
    }

    /**
     * A commit with {@code base} as parent and its tree with each of {@code paths} as it is on disk
     * now (removed when it is not on disk), under {@code refs/gitcfg/backup/<UTC time>-<kind>}. A
     * null {@code base} (a repository with no commit yet) makes a root commit of {@code paths} alone.
     */
    public static String writeBackup(Repository r, ObjectId base, List<String> paths, String kind, String who)
            throws IOException {
        Path work = r.getWorkTree().toPath();
        ObjectId commitId;
        try (ObjectInserter ins = r.newObjectInserter(); org.eclipse.jgit.lib.ObjectReader reader = r.newObjectReader();
             RevWalk w = new RevWalk(reader)) {
            DirCache dc = base == null ? DirCache.newInCore() : DirCache.read(reader, w.parseCommit(base).getTree());
            DirCacheEditor ed = dc.editor();
            for (String p : paths) {
                Path f = work.resolve(p);
                if (Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) {
                    ObjectId blob = ins.insert(Constants.OBJ_BLOB, Files.readAllBytes(f));
                    ed.add(new DirCacheEditor.PathEdit(p) {
                        @Override
                        public void apply(DirCacheEntry e) {
                            e.setFileMode(FileMode.REGULAR_FILE);
                            e.setObjectId(blob);
                        }
                    });
                } else {
                    ed.add(new DirCacheEditor.DeletePath(p));
                }
            }
            ed.finish();
            ObjectId tree = dc.writeTree(ins);
            PersonIdent me = new PersonIdent(who == null || who.isBlank() ? "gateway" : who, "");
            CommitBuilder cb = new CommitBuilder();
            cb.setTreeId(tree);
            if (base != null) {
                cb.setParentId(base);
            }
            cb.setAuthor(me);
            cb.setCommitter(me);
            // Said without where it came from: the page and a Designer (a forced branch delete) both write one.
            cb.setMessage("Backup before " + kind + (who == null || who.isBlank() ? "" : " by " + who) + "\n\n"
                    + (paths.isEmpty() ? "No uncommitted changes." : "Uncommitted:\n" + String.join("\n", paths)) + "\n");
            commitId = ins.insert(cb);
            ins.flush();
        }
        String stamp = STAMP.format(Instant.now());
        String name = BACKUP_PREFIX + stamp + "-" + kind;
        for (int i = 2; r.exactRef(name) != null; i++) {
            name = BACKUP_PREFIX + stamp + "-" + kind + "-" + i;
        }
        RefUpdate u = r.updateRef(name);
        u.setNewObjectId(commitId);
        u.setExpectedOldObjectId(ObjectId.zeroId());
        RefUpdate.Result res = u.update();
        if (res != RefUpdate.Result.NEW) {
            throw new IOException("Could not write the backup " + name + ": " + res);
        }
        return name;
    }

    /** Deletes the backups whose name says they are older than seven days; answers the names deleted. */
    public static List<String> prune(Repository r, long now) throws IOException {
        List<String> gone = new ArrayList<>();
        for (Ref ref : r.getRefDatabase().getRefsByPrefix(BACKUP_PREFIX)) {
            String rest = ref.getName().substring(BACKUP_PREFIX.length());
            long when;
            try {
                when = Instant.from(STAMP.parse(rest.substring(0, Math.min(rest.length(), 16)))).toEpochMilli();
            } catch (RuntimeException e) {
                continue;
            }
            if (now - when > KEEP_MS) {
                RefUpdate u = r.updateRef(ref.getName());
                u.setForceUpdate(true);
                RefUpdate.Result res = u.delete();
                if (res == RefUpdate.Result.FORCED || res == RefUpdate.Result.NO_CHANGE) {
                    gone.add(ref.getName());
                }
            }
        }
        return gone;
    }

    /** Writes each path as {@code commit} has it into the working tree, deleting it where the commit has none. */
    public static void putBack(Git git, ObjectId commit, List<String> paths) throws IOException {
        try (RevWalk w = new RevWalk(git.getRepository())) {
            putBackTree(git, w.parseCommit(commit).getTree(), paths);
        }
    }

    /** As {@link #putBack}, from a tree. */
    public static void putBackTree(Git git, ObjectId tree, List<String> paths) throws IOException {
        Repository r = git.getRepository();
        Path work = r.getWorkTree().toPath();
        for (String p : paths) {
            Path f = work.resolve(SafePaths.repoPath(p)).normalize();
            if (!f.startsWith(work)) {
                continue;
            }
            try (TreeWalk tw = TreeWalk.forPath(r, p, tree)) {
                if (tw == null || tw.getFileMode(0).getObjectType() != Constants.OBJ_BLOB) {
                    Files.deleteIfExists(f);
                    // A resource folder left empty would linger as a resource with no resource.json.
                    for (Path d = f.getParent(); d != null && !d.equals(work); d = d.getParent()) {
                        try (var ls = Files.list(d)) {
                            if (ls.findAny().isPresent()) {
                                break;
                            }
                        } catch (IOException e) {
                            break;
                        }
                        Files.deleteIfExists(d);
                    }
                } else {
                    ObjectLoader l = r.open(tw.getObjectId(0));
                    Files.createDirectories(f.getParent());
                    Files.write(f, l.getBytes());
                }
            }
        }
    }
}

package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.CherryPickResult;
import org.eclipse.jgit.api.CommitCommand;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The commit panel on Changes and its Revert and Cherry-pick, on one repository: the gateway
 * repository, a project's own (Separate), or a project's folder of the gateway's (Combined, where
 * every path stays inside the project). Paths in and out are project-relative. A refusal the person
 * can act on is a {@link Refusal} (409); a bad request an {@link IllegalArgumentException} (400).
 */
public final class PageCommit {

    private PageCommit() {
    }

    /** One changed resource (a folder holding {@code resource.json}) or file, and its changed files. */
    public record Change(String path, String kind, List<String> files) {
    }

    /**
     * HEAD, for an amend: the remote-tracking branch already holding it in {@code pushed}, or null;
     * {@code pushing}: it is on its way there ({@link PushInFlight}).
     */
    public record Head(String sha, String message, String pushed, boolean pushing) {
    }

    /** What the commit panel lists: the uncommitted changes, and HEAD (null before the first commit). */
    public record Listing(List<Change> changes, Head head) {
    }

    /**
     * The commit panel's list, read under {@link GitManager#treeLockFor}: a Designer branch switch
     * stashes, checks out and applies the stash under it, and a read between those steps listed the
     * stashed changes as gone. That lock is never held over network work, so the read never waits
     * on a fetch, pull or push.
     */
    public static Listing uncommitted(RepoLocator.Repo repo) throws Exception {
        synchronized (GitManager.treeLockFor(repo.root())) {
            try (Git git = GitManager.getGit(repo.root())) {
                List<Change> changes = changes(git, repo);
                Repository r = git.getRepository();
                ObjectId head = r.resolve(Constants.HEAD);
                if (head == null) {
                    return new Listing(changes, null);
                }
                try (RevWalk w = new RevWalk(r)) {
                    RevCommit c = w.parseCommit(head);
                    return new Listing(changes, new Head(c.name(), c.getFullMessage(), pushedIn(r),
                            PushInFlight.holds(r, c)));
                }
            }
        }
    }

    /**
     * What is uncommitted, by resource: counted through {@link IgnitionReformat}, so a file Ignition
     * only rewrote is not listed. Kind is added, deleted or modified (a resource with some of each).
     */
    public static List<Change> changes(Git git, RepoLocator.Repo repo) throws Exception {
        Repository r = git.getRepository();
        Status s = ProjectScope.status(git, repo);
        Set<String> added = new HashSet<>(s.getAdded());
        added.addAll(s.getUntracked());
        Set<String> removed = new HashSet<>(s.getRemoved());
        removed.addAll(s.getMissing());
        Map<String, List<String>> byItem = new TreeMap<>();
        for (String f : IgnitionReformat.realChanges(r, s)) {
            if (repo.contains(f)) {
                byItem.computeIfAbsent(resourceOf(r, repo, f), k -> new ArrayList<>()).add(f);
            }
        }
        List<Change> out = new ArrayList<>();
        byItem.forEach((item, files) -> {
            String kind = added.containsAll(files) ? "added" : removed.containsAll(files) ? "deleted" : "modified";
            out.add(new Change(repo.toProjectPath(item), kind, files.stream().map(repo::toProjectPath).toList()));
        });
        return out;
    }

    /** The resource folder a changed file belongs to (one with a resource.json, here or at HEAD), else the file. */
    static String resourceOf(Repository r, RepoLocator.Repo repo, String file) throws IOException {
        int i = file.lastIndexOf('/');
        if (i < 0) {
            return file;
        }
        String dir = file.substring(0, i);
        if (!repo.contains(dir + "/") || dir.equals(repo.pathspec())) {
            return file;
        }
        String marker = dir + "/resource.json";
        if (Files.exists(r.getWorkTree().toPath().resolve(marker)) || inHead(r, marker)) {
            return dir;
        }
        return file;
    }

    private static boolean inHead(Repository r, String path) throws IOException {
        ObjectId head = r.resolve("HEAD^{tree}");
        if (head == null) {
            return false;
        }
        try (RevWalk w = new RevWalk(r); TreeWalk tw = TreeWalk.forPath(r, path, w.parseTree(head))) {
            return tw != null;
        }
    }

    /** The remote-tracking branch that already holds HEAD (it was pushed), or null. */
    public static String pushedIn(Repository r) throws IOException {
        ObjectId head = r.resolve(Constants.HEAD);
        if (head == null) {
            return null;
        }
        try (RevWalk w = new RevWalk(r)) {
            RevCommit h = w.parseCommit(head);
            for (Ref ref : r.getRefDatabase().getRefsByPrefix(Constants.R_REMOTES)) {
                if (ref.getObjectId() == null || ref.getName().endsWith("/" + Constants.HEAD)) {
                    continue;
                }
                w.reset();
                RevCommit tip;
                try {
                    tip = w.parseCommit(ref.getObjectId());
                } catch (org.eclipse.jgit.errors.IncorrectObjectTypeException e) {
                    continue;
                }
                if (w.isMergedInto(h, tip)) {
                    return Repository.shortenRefName(ref.getName());
                }
            }
        }
        return null;
    }

    /**
     * Commits the ticked resources and files, whole, with {@code --only} so nothing else staged
     * rides along. Amend rewrites HEAD (keeping what it holds) and is refused once HEAD is on a
     * remote branch, or being pushed to one; an amend with nothing ticked changes only the message.
     */
    public static RevCommit commit(Git git, RepoLocator.Repo repo, List<String> items, String message,
                                   boolean amend, String authorName, String authorEmail) throws Exception {
        if (message == null || message.isBlank()) {
            throw new IllegalArgumentException("A commit message is required.");
        }
        ProjectScope.requireNoNestedRepo(repo);
        Repository r = git.getRepository();
        if (PageMerge.merging(r)) {
            // A commit now would take the merge's index with it, conflicts resolved or not.
            throw new Refusal("A merge is in progress: resolve its conflicts and Finish merge, or Abort merge, first.");
        }
        Set<String> listed = new HashSet<>();
        for (Change c : changes(git, repo)) {
            listed.add(c.path());
        }
        List<String> paths = new ArrayList<>();
        for (String item : items == null ? List.<String>of() : items) {
            String p = SafePaths.repoPath(item);
            if (!listed.contains(p)) {
                throw new IllegalArgumentException("'" + p + "' has no uncommitted change here.");
            }
            paths.add(repo.toRepoPath(p));
        }
        if (!amend && paths.isEmpty()) {
            throw new IllegalArgumentException("Tick at least one resource to commit.");
        }
        if (amend) {
            ObjectId head = r.resolve(Constants.HEAD);
            if (head == null) {
                throw new Refusal("There is no commit to amend yet.");
            }
            String pushed = pushedIn(r);
            if (pushed != null) {
                throw new Refusal("The last commit is already on " + pushed + ", so amending it would rewrite"
                        + " history others may have. Make a new commit instead.");
            }
            PushInFlight.refuseAmend(r);
            if (repo.scoped()) {
                for (String f : ProjectScope.changedFiles(r, head)) {
                    if (!repo.contains(f)) {
                        throw new Refusal("The last commit also changed " + f
                                + ", which is not in this project, so it cannot be amended from here.");
                    }
                }
            }
            if (paths.isEmpty()) {
                // Message only: anything already staged would ride along into the rewritten commit.
                Status s = git.status().call();
                for (Set<String> staged : List.of(s.getAdded(), s.getChanged(), s.getRemoved())) {
                    if (!staged.isEmpty()) {
                        throw new Refusal(staged.iterator().next() + " is staged; commit it or tick it first.");
                    }
                }
            }
        }
        ProjectScope.stage(git, paths);
        CommitCommand cmd = git.commit().setMessage(PolicyGate.trailer(message.strip()))
                .setAmend(amend).setAuthor(authorName, authorEmail == null ? "" : authorEmail);
        paths.forEach(cmd::setOnly);
        try {
            return cmd.call();
        } catch (Exception e) {
            // Unstage what this call staged, or the next commit would take it unasked.
            if (!paths.isEmpty()) {
                org.eclipse.jgit.api.ResetCommand unstage = git.reset();
                paths.forEach(unstage::addPath);
                unstage.call();
            }
            throw e;
        }
    }

    /**
     * Reverts one commit with a new commit by {@code authorName}. Refused while anything is
     * uncommitted, for a merge commit (no parent is picked here) and, in Combined, for a commit
     * that changed anything outside the project. A conflict is undone and named.
     */
    public static RevCommit revert(Git git, RepoLocator.Repo repo, String sha, String authorName,
                                   String authorEmail) throws Exception {
        Repository r = git.getRepository();
        RevCommit c = single(r, sha, "revert");
        requireClean(git, repo, "reverting");
        try {
            ProjectScope.revert(git, repo, c.name(), authorName, authorEmail);
        } catch (IllegalStateException e) {
            throw new Refusal(e.getMessage());
        }
        return head(r);
    }

    /** Applies one commit onto the checked-out branch, with the same refusals as {@link #revert}. */
    public static RevCommit cherryPick(Git git, RepoLocator.Repo repo, String sha, String authorName,
                                       String authorEmail) throws Exception {
        Repository r = git.getRepository();
        RevCommit c = single(r, sha, "cherry-pick");
        String branch = r.getFullBranch();
        if (branch == null || !branch.startsWith(Constants.R_HEADS)) {
            throw new Refusal("HEAD is not on a branch, so there is nothing to cherry-pick onto.");
        }
        try (RevWalk w = new RevWalk(r)) {
            if (w.isMergedInto(w.parseCommit(c), w.parseCommit(r.resolve(Constants.HEAD)))) {
                throw new Refusal("Commit " + c.abbreviate(7).name() + " is already on " + r.getBranch() + ".");
            }
        }
        List<String> touched = ProjectScope.changedFiles(r, c);
        if (repo.scoped()) {
            for (String f : touched) {
                if (!repo.contains(f)) {
                    throw new Refusal("Commit " + c.abbreviate(7).name() + " also changed " + f + ", which is not"
                            + " in this project, so it cannot be cherry-picked from here.");
                }
            }
        }
        requireClean(git, repo, "cherry-picking");
        CherryPickResult res = ProjectFile.merging(r, r.resolve(Constants.HEAD), c.getParent(0), c,
                git.cherryPick().include(c)::call);
        if (res.getStatus() == CherryPickResult.CherryPickStatus.OK) {
            ProjectScope.reauthorHead(git, authorName, authorEmail);
            return head(r);
        }
        // Only a conflict wrote anything; FAILED (a file Ignition was saving) stopped before writing.
        if (res.getStatus() == CherryPickResult.CherryPickStatus.CONFLICTING) {
            List<String> conflicting = new ArrayList<>(git.status().call().getConflicting());
            ProjectScope.undo(git, touched, c);
            r.writeCherryPickHead(null);
            throw new Refusal("Cherry-pick of " + c.abbreviate(7).name() + " conflicts with "
                    + (conflicting.isEmpty() ? "this branch" : repo.toProjectPath(conflicting.get(0)))
                    + ". It has been undone; nothing was changed.");
        }
        throw new Refusal("Cherry-pick of " + c.abbreviate(7).name() + " stopped"
                + (res.getFailingPaths() == null || res.getFailingPaths().isEmpty() ? ""
                        : " at " + repo.toProjectPath(res.getFailingPaths().keySet().iterator().next()))
                + ". Nothing was changed.");
    }

    /** The commit {@code sha} names, when it has exactly one parent. */
    private static RevCommit single(Repository r, String sha, String what) throws IOException {
        if (sha == null || !ObjectId.isId(sha.trim())) {
            throw new IllegalArgumentException("A full commit SHA is required.");
        }
        RevCommit c;
        try (RevWalk w = new RevWalk(r)) {
            c = w.parseCommit(ObjectId.fromString(sha.trim()));
        } catch (org.eclipse.jgit.errors.MissingObjectException
                 | org.eclipse.jgit.errors.IncorrectObjectTypeException e) {
            throw new IllegalArgumentException("No commit " + sha.trim() + " in this repository.");
        }
        if (c.getParentCount() > 1) {
            throw new Refusal("Commit " + c.abbreviate(7).name() + " is a merge commit. To " + what
                    + " one, git needs to be told which parent's side to keep, which this page does not offer.");
        }
        if (c.getParentCount() == 0) {
            throw new Refusal("Commit " + c.abbreviate(7).name() + " is the first commit, with no parent to "
                    + what + " against.");
        }
        return c;
    }

    private static void requireClean(Git git, RepoLocator.Repo repo, String what) throws Exception {
        Repository r = git.getRepository();
        List<String> dirty = new ArrayList<>();
        for (String f : IgnitionReformat.realChanges(r, ProjectScope.status(git, repo))) {
            if (repo.contains(f)) {
                dirty.add(f);
            }
        }
        if (!dirty.isEmpty()) {
            throw new Refusal(dirty.size() + " uncommitted change(s) (first: " + repo.toProjectPath(dirty.get(0))
                    + "). Commit them before " + what + ".");
        }
    }

    private static RevCommit head(Repository r) throws IOException {
        try (RevWalk w = new RevWalk(r)) {
            return w.parseCommit(r.resolve(Constants.HEAD));
        }
    }
}

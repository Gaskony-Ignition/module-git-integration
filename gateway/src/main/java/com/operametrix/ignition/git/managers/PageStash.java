package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.ResetCommand;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheEditor;
import org.eclipse.jgit.dircache.DirCacheEntry;
import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.RepositoryState;
import org.eclipse.jgit.merge.MergeStrategy;
import org.eclipse.jgit.merge.ResolveMerger;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.treewalk.filter.TreeFilter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Changes' Stash, Apply, Pop and Drop on one repository. JGit's stash command cannot be
 * limited to paths, and in Combined the gateway repository and its one {@code refs/stash} are shared
 * by every project and the config, so a stash is written here, in git's own format (a commit on HEAD
 * with the index commit as second parent and the untracked files' commit as third, logged on
 * {@code refs/stash}), holding only the picked scope's files: a project's prefix, or for the gateway
 * configuration everything outside {@code projects/}. Only changes {@link IgnitionReformat} counts are
 * stashed, so Ignition's own rewrites of its JSON stay where they are. Apply merges the stash onto HEAD
 * in memory first: a conflict, an uncommitted file it would overwrite, or a file outside the scope
 * refuses it with nothing written. A refusal is a {@link Refusal} (409).
 */
public final class PageStash {

    private PageStash() {
    }

    /** One stash entry, its repo-relative files, and whether every one is inside the scope picked. */
    public record Entry(int index, RevCommit commit, List<String> files, boolean inScope) {
    }

    /** A stash written: HEAD it was made on, the stash commit, and the repo-relative files it took. */
    public record Saved(ObjectId head, RevCommit stash, List<String> files) {
    }

    /** An apply or pop: the stash commit, and the repo-relative files written to disk. */
    public record Applied(RevCommit stash, List<String> files) {
    }

    /** The scope a stash may touch: the project's prefix, or for the gateway configuration all but projects/. */
    public static Predicate<String> scope(RepoLocator.Repo repo, boolean config) {
        return config ? f -> !f.startsWith("projects/") : repo::contains;
    }

    private static String where(RepoLocator.Repo repo, boolean config) {
        return config ? "the gateway configuration" : "this project";
    }

    /** The stash list, newest first, each with its files and whether it lies wholly in the scope. */
    public static List<Entry> entries(Git git, RepoLocator.Repo repo, boolean config) throws Exception {
        Predicate<String> in = scope(repo, config);
        List<Entry> out = new ArrayList<>();
        int i = 0;
        for (RevCommit c : git.stashList().call()) {
            List<String> files = files(git.getRepository(), c);
            out.add(new Entry(i++, c, files, files.stream().allMatch(in)));
        }
        return out;
    }

    /**
     * Stashes the scope's uncommitted changes with {@code message} (blank: git's "WIP on" line), then
     * puts those files back as HEAD has them.
     */
    public static Saved save(Git git, RepoLocator.Repo repo, boolean config, String message, String who,
                             String email) throws Exception {
        ProjectScope.requireNoNestedRepo(repo);
        Repository r = git.getRepository();
        ObjectId head = r.resolve(Constants.HEAD);
        if (head == null) {
            throw new Refusal("There is no commit yet to stash against.");
        }
        requireSafe(r);
        Predicate<String> in = scope(repo, config);
        Set<String> files = new LinkedHashSet<>();
        for (PageCommit.Change c : PageCommit.changes(git, repo)) {
            for (String f : c.files()) {
                String p = repo.toRepoPath(f);
                if (in.test(p)) {
                    files.add(p);
                }
            }
        }
        if (files.isEmpty()) {
            throw new Refusal("Nothing to stash: " + where(repo, config) + " has no uncommitted change.");
        }
        Set<String> untracked = git.status().call().getUntracked();
        List<String> tracked = files.stream().filter(f -> !untracked.contains(f)).toList();
        List<String> loose = files.stream().filter(untracked::contains).toList();
        PersonIdent me = new PersonIdent(who == null || who.isBlank() ? "gateway" : who, email == null ? "" : email);
        RevCommit stash;
        try (ObjectInserter ins = r.newObjectInserter(); ObjectReader reader = r.newObjectReader();
             RevWalk w = new RevWalk(reader)) {
            RevCommit h = w.parseCommit(head);
            String branch = r.getBranch();
            String on = h.abbreviate(7).name() + " " + h.getShortMessage();
            String text = message == null || message.isBlank()
                    ? "WIP on " + branch + ": " + on : "On " + branch + ": " + message.strip();
            ObjectId index = commit(ins, h.getTree(), me, "index on " + branch + ": " + on, head);
            List<ObjectId> parents = new ArrayList<>(List.of(head, index));
            if (!loose.isEmpty()) {
                ObjectId u = tree(ins, reader, null, r.getWorkTree().toPath(), loose);
                parents.add(commit(ins, u, me, "untracked files on " + branch + ": " + on));
            }
            ObjectId wt = tree(ins, reader, h.getTree(), r.getWorkTree().toPath(), tracked);
            ObjectId id = commit(ins, wt, me, text, parents.toArray(new ObjectId[0]));
            ins.flush();
            stash = w.parseCommit(id);
            push(r, stash, me, text);
        }
        ResetCommand unstage = git.reset();
        files.forEach(unstage::addPath);
        unstage.call();
        PageReset.putBack(git, head, new ArrayList<>(files));
        return new Saved(head, stash, new ArrayList<>(files));
    }

    /**
     * Applies the stash entry {@code sha} names onto the working tree and, for a pop, drops it.
     * Refused, with nothing changed, when it holds a file outside the scope, would overwrite an
     * uncommitted change, or conflicts with HEAD; a write that fails half way is put back.
     */
    public static Applied apply(Git git, RepoLocator.Repo repo, boolean config, String sha, boolean pop)
            throws Exception {
        Repository r = git.getRepository();
        Entry e = find(git, repo, config, sha);
        ObjectId head = r.resolve(Constants.HEAD);
        if (head == null) {
            throw new Refusal("There is no commit yet to apply the stash onto.");
        }
        requireSafe(r);
        String name = "Stash \"" + e.commit().getShortMessage() + "\"";
        if (!e.inScope()) {
            Predicate<String> in = scope(repo, config);
            String out = e.files().stream().filter(in.negate()).findFirst().orElse("");
            throw new Refusal(name + " also holds " + out + ", which is outside " + where(repo, config)
                    + ", so it cannot be applied from here.");
        }
        List<String> done = applyOnto(git, e.commit(), e.files(), head, name, repo::toProjectPath);
        if (pop) {
            drop(git, e);
        }
        return new Applied(e.commit(), done);
    }

    /**
     * Writes {@code stashCommit} (git's stash format) onto the working tree at {@code head}: refused,
     * with nothing written, when one of its {@code files} has an uncommitted change, when it conflicts
     * with HEAD, or when one of its untracked files exists again. Returns the files written.
     */
    static List<String> applyOnto(Git git, RevCommit stashCommit, List<String> files, ObjectId head, String name,
                                  java.util.function.UnaryOperator<String> show) throws Exception {
        Repository r = git.getRepository();
        List<String> busy = new ArrayList<>();
        Status s = git.status().call();
        for (String f : IgnitionReformat.realChanges(r, s)) {
            if (files.contains(f)) {
                busy.add(f);
            }
        }
        if (!busy.isEmpty()) {
            throw new Refusal(name + " would overwrite " + busy.size() + " uncommitted change(s) (first: "
                    + show.apply(busy.get(0)) + "). Stash or discard them first; committing them makes it conflict.");
        }
        List<String> written = new ArrayList<>();
        List<String> loose = new ArrayList<>();
        ObjectId result;
        ObjectId untrackedTree = null;
        try (RevWalk w = new RevWalk(r)) {
            RevCommit stash = w.parseCommit(stashCommit);
            RevCommit h = w.parseCommit(head);
            ResolveMerger m = (ResolveMerger) MergeStrategy.RECURSIVE.newMerger(r, true);
            m.setBase(stash.getParent(0));
            if (!m.merge(h, stash)) {
                List<String> at = m.getUnmergedPaths();
                throw new Refusal(name + " conflicts with " + r.getBranch()
                        + (at.isEmpty() ? "" : " at " + show.apply(at.get(0)))
                        + ". Nothing was changed; the stash is kept.");
            }
            result = m.getResultTreeId();
            written.addAll(diff(r, h.getTree(), result));
            if (stash.getParentCount() > 2) {
                untrackedTree = w.parseCommit(stash.getParent(2)).getTree();
                loose.addAll(paths(r, untrackedTree));
                Path work = r.getWorkTree().toPath();
                for (String f : loose) {
                    if (Files.exists(work.resolve(f), LinkOption.NOFOLLOW_LINKS)) {
                        throw new Refusal(name + " holds the untracked file " + show.apply(f)
                                + ", which exists again. Nothing was changed; the stash is kept.");
                    }
                }
            }
        }
        List<String> done = new ArrayList<>();
        try {
            PageReset.putBackTree(git, result, written);
            done.addAll(written);
            if (untrackedTree != null) {
                PageReset.putBackTree(git, untrackedTree, loose);
                done.addAll(loose);
            }
        } catch (IOException ex) {
            // Everything it touched matched HEAD (or was absent) before, so HEAD puts it back.
            List<String> all = new ArrayList<>(written);
            all.addAll(loose);
            PageReset.putBack(git, head, all);
            throw new Refusal(name + " could not be written (" + ex.getMessage() + "). Nothing was changed;"
                    + " the stash is kept.");
        }
        return done;
    }

    /** Whether {@code stashCommit} conflicts with {@code head}, merged in memory as {@link #applyOnto} does. */
    static boolean conflicts(Repository r, RevCommit stashCommit, ObjectId head) throws IOException {
        if (head == null) {
            return false;
        }
        try (RevWalk w = new RevWalk(r)) {
            RevCommit stash = w.parseCommit(stashCommit);
            ResolveMerger m = (ResolveMerger) MergeStrategy.RECURSIVE.newMerger(r, true);
            m.setBase(stash.getParent(0));
            return !m.merge(w.parseCommit(head), stash);
        }
    }

    /** Drops the stash entry {@code sha} names. */
    public static RevCommit drop(Git git, RepoLocator.Repo repo, boolean config, String sha) throws Exception {
        Entry e = find(git, repo, config, sha);
        if (!e.inScope()) {
            throw new Refusal("Stash \"" + e.commit().getShortMessage() + "\" also holds files outside "
                    + where(repo, config) + ", so it cannot be dropped from here.");
        }
        drop(git, e);
        return e.commit();
    }

    private static void drop(Git git, Entry e) throws Exception {
        git.stashDrop().setStashRef(e.index()).call();
    }

    /** Puts {@code stash} back on top of the stash list (Undo of a pop). */
    public static void restore(Repository r, RevCommit stash, String who) throws IOException {
        push(r, stash, new PersonIdent(who == null || who.isBlank() ? "gateway" : who, ""), stash.getFullMessage().strip());
    }

    /** Where {@code sha} is in the stash list now; refused when it is gone. */
    public static int indexOf(Git git, String sha) throws Exception {
        int i = 0;
        for (RevCommit c : git.stashList().call()) {
            if (c.name().equals(sha)) {
                return i;
            }
            i++;
        }
        return -1;
    }

    /** The repo-relative files among {@code paths} whose content on disk differs from {@code commit}'s. */
    public static List<String> editedSince(Repository r, ObjectId commit, List<String> paths) throws IOException {
        List<String> out = new ArrayList<>();
        Path work = r.getWorkTree().toPath();
        try (RevWalk w = new RevWalk(r); ObjectInserter.Formatter fmt = new ObjectInserter.Formatter()) {
            var tree = w.parseCommit(commit).getTree();
            for (String p : paths) {
                Path f = work.resolve(p);
                ObjectId want;
                try (TreeWalk tw = TreeWalk.forPath(r, p, tree)) {
                    want = tw == null ? null : tw.getObjectId(0);
                }
                ObjectId have = Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)
                        ? fmt.idFor(Constants.OBJ_BLOB, Files.readAllBytes(f)) : null;
                if (want == null ? have != null : !want.equals(have)) {
                    out.add(p);
                }
            }
        }
        return out;
    }

    private static Entry find(Git git, RepoLocator.Repo repo, boolean config, String sha) throws Exception {
        if (sha == null || !ObjectId.isId(sha.trim())) {
            throw new IllegalArgumentException("A stash entry's full SHA is required.");
        }
        for (Entry e : entries(git, repo, config)) {
            if (e.commit().name().equals(sha.trim())) {
                return e;
            }
        }
        throw new Refusal("That stash is no longer on the list. Look at the list again.");
    }

    private static void requireSafe(Repository r) {
        if (r.getRepositoryState() != RepositoryState.SAFE) {
            throw new Refusal("A " + r.getRepositoryState().getDescription().toLowerCase(java.util.Locale.ROOT)
                    + " is open in this repository. Finish or abort it first.");
        }
    }

    /** A stash's files: what its working-tree commit changed against HEAD then, plus its untracked files. */
    static List<String> files(Repository r, RevCommit c) throws IOException {
        Set<String> out = new LinkedHashSet<>();
        try (RevWalk w = new RevWalk(r)) {
            RevCommit s = w.parseCommit(c);
            out.addAll(diff(r, w.parseCommit(s.getParent(0)).getTree(), s.getTree()));
            if (s.getParentCount() > 2) {
                out.addAll(paths(r, w.parseCommit(s.getParent(2)).getTree()));
            }
        }
        return new ArrayList<>(out);
    }

    /** The untracked files a stash holds (its third parent), none when it holds none. */
    static List<String> untracked(Repository r, RevCommit c) throws IOException {
        try (RevWalk w = new RevWalk(r)) {
            RevCommit s = w.parseCommit(c);
            return s.getParentCount() > 2 ? paths(r, w.parseCommit(s.getParent(2)).getTree()) : List.of();
        }
    }

    private static List<String> diff(Repository r, ObjectId a, ObjectId b) throws IOException {
        List<String> out = new ArrayList<>();
        try (TreeWalk tw = new TreeWalk(r)) {
            tw.addTree(a);
            tw.addTree(b);
            tw.setRecursive(true);
            tw.setFilter(TreeFilter.ANY_DIFF);
            while (tw.next()) {
                out.add(tw.getPathString());
            }
        }
        return out;
    }

    private static List<String> paths(Repository r, ObjectId tree) throws IOException {
        List<String> out = new ArrayList<>();
        try (TreeWalk tw = new TreeWalk(r)) {
            tw.addTree(tree);
            tw.setRecursive(true);
            while (tw.next()) {
                out.add(tw.getPathString());
            }
        }
        return out;
    }

    /** {@code base} (or an empty tree) with each of {@code paths} as it is on disk, removed when it is not. */
    private static ObjectId tree(ObjectInserter ins, ObjectReader reader, ObjectId base, Path work, List<String> paths)
            throws IOException {
        DirCache dc = base == null ? DirCache.newInCore() : DirCache.read(reader, base);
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
        return dc.writeTree(ins);
    }

    private static ObjectId commit(ObjectInserter ins, ObjectId tree, PersonIdent who, String message,
                                   ObjectId... parents) throws IOException {
        CommitBuilder cb = new CommitBuilder();
        cb.setTreeId(tree);
        cb.setParentIds(parents);
        cb.setAuthor(who);
        cb.setCommitter(who);
        cb.setMessage(message + "\n");
        return ins.insert(cb);
    }

    /** Puts {@code stash} on top of {@code refs/stash}, logged as git logs it, so git and JGit list it. */
    private static void push(Repository r, ObjectId stash, PersonIdent who, String message) throws IOException {
        Ref current = r.exactRef(Constants.R_STASH);
        RefUpdate u = r.updateRef(Constants.R_STASH);
        u.setNewObjectId(stash);
        u.setRefLogIdent(who);
        u.setRefLogMessage(message, false);
        u.setForceRefLog(true);
        u.setExpectedOldObjectId(current == null ? ObjectId.zeroId() : current.getObjectId());
        RefUpdate.Result res = u.forceUpdate();
        if (res != RefUpdate.Result.NEW && res != RefUpdate.Result.FORCED && res != RefUpdate.Result.FAST_FORWARD) {
            throw new IOException("Could not write " + Constants.R_STASH + ": " + res);
        }
    }
}

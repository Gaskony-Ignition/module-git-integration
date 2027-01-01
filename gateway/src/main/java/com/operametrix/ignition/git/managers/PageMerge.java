package com.operametrix.ignition.git.managers;

import com.google.gson.JsonParser;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.diff.RawText;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheEntry;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.RepositoryState;
import org.eclipse.jgit.revwalk.RevCommit;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Changes' conflict view, on one repository: a merge a pull left open (the page's "Pull and
 * resolve conflicts…", or a Designer's pull). Lists the conflicting files by resource, reads each
 * one's base, ours and theirs from the index's stages, resolves a file to one side or to text the
 * person wrote, and finishes (the merge commit) or aborts the merge. In Combined every conflict in
 * the gateway repository is listed, a file outside the picked project with a leading {@code /}
 * ({@link RepoLocator.Repo#toProjectPath}): a merge cannot be finished with one hidden. Paths in and
 * out are project-relative.
 */
public final class PageMerge {

    private PageMerge() {
    }

    /** One conflicting resource (a folder holding {@code resource.json}) or file, and its conflicting files. */
    public record Group(String path, List<String> files) {
    }

    /** {@code theirs}: the commit being merged in; {@code message}: the merge's message. */
    public record State(boolean merging, String theirs, String message, List<Group> conflicts) {
    }

    /** One file's three sides (null where that side has no file) and the working tree's text. */
    public record Sides(String base, String ours, String theirs, String merged, boolean binary) {
    }

    public record Finished(RevCommit commit, ObjectId before, List<String> changed) {
    }

    /** {@code changed}: repo-relative files put back from HEAD; {@code backup}: the ref holding them as they were. */
    public record Aborted(List<String> changed, String backup) {
    }

    public static boolean merging(Repository r) {
        RepositoryState s = r.getRepositoryState();
        return s == RepositoryState.MERGING || s == RepositoryState.MERGING_RESOLVED;
    }

    public static State state(Git git, RepoLocator.Repo repo) throws Exception {
        Repository r = git.getRepository();
        if (!merging(r)) {
            return new State(false, null, null, List.of());
        }
        List<ObjectId> heads = r.readMergeHeads();
        String theirs = heads == null || heads.isEmpty() ? null : heads.get(0).name();
        String msg = r.readMergeCommitMsg();
        Map<String, List<String>> byItem = new TreeMap<>();
        for (String f : new TreeSet<>(git.status().call().getConflicting())) {
            byItem.computeIfAbsent(PageCommit.resourceOf(r, repo, f), k -> new ArrayList<>()).add(f);
        }
        List<Group> out = new ArrayList<>();
        byItem.forEach((item, files) ->
                out.add(new Group(repo.toProjectPath(item), files.stream().map(repo::toProjectPath).toList())));
        return new State(true, theirs, msg == null ? null : msg.strip(), out);
    }

    /** A path from the page, repo-relative, refused unless it is a file in conflict now. */
    private static String conflicting(RepoLocator.Repo repo, Set<String> conflicting, String path) {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("A file path is required.");
        }
        String p = SafePaths.repoPath(repo.toRepoPath(path.trim(), conflicting));
        if (!conflicting.contains(p)) {
            throw new Refusal("'" + path.trim() + "' is not in conflict (it may have been resolved already).");
        }
        return p;
    }

    /** The index's entry for {@code path} at {@code stage} (1 base, 2 ours, 3 theirs), or null. */
    private static ObjectId stage(DirCache dc, String path, int stage) {
        for (int i = 0; i < dc.getEntryCount(); i++) {
            DirCacheEntry e = dc.getEntry(i);
            if (e.getStage() == stage && e.getPathString().equals(path)) {
                return e.getObjectId();
            }
        }
        return null;
    }

    private static byte[] blob(Repository r, ObjectId id) throws IOException {
        if (id == null) {
            return null;
        }
        var l = r.open(id, Constants.OBJ_BLOB);
        if (l.getSize() > SafePaths.MAX_READ_BYTES) {
            throw new IllegalArgumentException("That file is over 5 MB, too large to show.");
        }
        return l.getBytes();
    }

    private static String text(byte[] b) {
        return b == null ? null : new String(b, StandardCharsets.UTF_8);
    }

    public static Sides sides(Git git, RepoLocator.Repo repo, String path) throws Exception {
        Repository r = git.getRepository();
        String p = conflicting(repo, git.status().call().getConflicting(), path);
        DirCache dc = r.readDirCache();
        byte[] base = blob(r, stage(dc, p, DirCacheEntry.STAGE_1));
        byte[] ours = blob(r, stage(dc, p, DirCacheEntry.STAGE_2));
        byte[] theirs = blob(r, stage(dc, p, DirCacheEntry.STAGE_3));
        Path f = SafePaths.resolve(r.getWorkTree().toPath(), p);
        byte[] merged = Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS) && Files.size(f) <= SafePaths.MAX_READ_BYTES
                ? Files.readAllBytes(f) : null;
        boolean binary = false;
        for (byte[] b : new byte[][]{base, ours, theirs}) {
            binary |= b != null && RawText.isBinary(b);
        }
        if (binary) {
            return new Sides(null, null, null, null, true);
        }
        return new Sides(text(base), text(ours), text(theirs), text(merged), false);
    }

    /**
     * Resolves files in conflict: {@code take} "ours" or "theirs" writes that side (deleting the file
     * where that side has none), "merged" writes {@code content} to the one file named; then each is
     * staged. Answers the repo-relative files resolved.
     */
    public static List<String> resolve(Git git, RepoLocator.Repo repo, List<String> paths, String take, String content)
            throws Exception {
        Repository r = git.getRepository();
        if (!merging(r)) {
            throw new Refusal("No merge is in progress here.");
        }
        if (!"ours".equals(take) && !"theirs".equals(take) && !"merged".equals(take)) {
            throw new IllegalArgumentException("take is ours, theirs or merged.");
        }
        Set<String> now = git.status().call().getConflicting();
        List<String> files = new ArrayList<>();
        for (String p : paths == null ? List.<String>of() : paths) {
            files.add(conflicting(repo, now, p));
        }
        if (files.isEmpty()) {
            throw new IllegalArgumentException("Name at least one file in conflict.");
        }
        Path work = r.getWorkTree().toPath();
        if ("merged".equals(take)) {
            if (files.size() != 1 || content == null) {
                throw new IllegalArgumentException("A merged result is one file and its text.");
            }
            String p = files.get(0);
            if (content.lines().anyMatch(l -> l.startsWith("<<<<<<<") || l.startsWith(">>>>>>>"))) {
                throw new Refusal("The merged text still has conflict markers (<<<<<<< or >>>>>>>). Edit them out first.");
            }
            if (p.endsWith(".json")) {
                try {
                    JsonParser.parseString(content);
                } catch (RuntimeException e) {
                    throw new Refusal("The merged " + p.substring(p.lastIndexOf('/') + 1) + " is not valid JSON, so the"
                            + " gateway could not load it: " + e.getMessage());
                }
            }
            ProjectFile.check(r, p, content.getBytes(StandardCharsets.UTF_8), "the merged text");
            Path f = SafePaths.resolve(work, p);
            Files.createDirectories(f.getParent());
            Files.write(f, content.getBytes(StandardCharsets.UTF_8));
            git.add().addFilepattern(p).call();
            return files;
        }
        int st = "ours".equals(take) ? DirCacheEntry.STAGE_2 : DirCacheEntry.STAGE_3;
        DirCache dc = r.readDirCache();
        for (String p : files) {
            ProjectFile.check(r, p, blob(r, stage(dc, p, st)), take);
        }
        for (String p : files) {
            ObjectId id = stage(dc, p, st);
            Path f = SafePaths.resolve(work, p);
            if (id == null) {
                git.rm().addFilepattern(p).call();
                Files.deleteIfExists(f);
            } else {
                Files.createDirectories(f.getParent());
                Files.write(f, r.open(id, Constants.OBJ_BLOB).getBytes());
                git.add().addFilepattern(p).call();
            }
        }
        return files;
    }

    /** The merge commit, by the person, once nothing is left in conflict. */
    public static Finished finish(Git git, String authorName, String authorEmail) throws Exception {
        Repository r = git.getRepository();
        if (!merging(r)) {
            throw new Refusal("No merge is in progress here.");
        }
        Set<String> left = new TreeSet<>(git.status().call().getConflicting());
        if (!left.isEmpty()) {
            throw new Refusal(left.size() + " file(s) are still in conflict: "
                    + String.join(", ", left.stream().limit(10).toList()) + (left.size() > 10 ? ", …" : "")
                    + ". Resolve each one first.");
        }
        ObjectId before = r.resolve(Constants.HEAD);
        String msg = r.readMergeCommitMsg();
        RevCommit c = git.commit()
                .setMessage(PolicyGate.trailer(msg == null || msg.isBlank() ? "Merge" : msg.strip()))
                .setAuthor(authorName, authorEmail == null ? "" : authorEmail).call();
        return new Finished(c, before, ProjectScope.changedBetween(r, before, c));
    }

    /**
     * Puts back every file the merge wrote (the conflicts and what came in), as HEAD has them, after
     * keeping them as they are now, resolutions included, in a backup ref on HEAD.
     */
    public static Aborted abort(Git git, String who) throws Exception {
        Repository r = git.getRepository();
        if (!merging(r)) {
            throw new Refusal("No merge is in progress here.");
        }
        List<ObjectId> heads = r.readMergeHeads();
        ObjectId theirs = heads == null || heads.isEmpty() ? null : heads.get(0);
        Set<String> paths = new TreeSet<>(git.status().call().getConflicting());
        if (theirs != null) {
            paths.addAll(ProjectScope.incoming(r, theirs));
        }
        List<String> changed = ProjectScope.mergeWrote(r, paths, theirs);
        ProjectFile.check(r, r.resolve(Constants.HEAD), changed);
        String backup = PageReset.writeBackup(r, r.resolve(Constants.HEAD), changed, "merge-abort", who);
        PageReset.prune(r, System.currentTimeMillis());
        ProjectScope.abortMerge(git, theirs);
        return new Aborted(changed, backup);
    }
}

package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevTree;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.revwalk.filter.RevFilter;
import org.eclipse.jgit.treewalk.AbstractTreeIterator;
import org.eclipse.jgit.treewalk.CanonicalTreeParser;
import org.eclipse.jgit.treewalk.EmptyTreeIterator;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.treewalk.filter.PathFilter;
import org.eclipse.jgit.treewalk.filter.TreeFilter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The File flow view: for each resource that differs anywhere between the working tree, HEAD and
 * the branch's remote copy (as of the last Fetch), which version of it each one holds. Rows are the
 * uncommitted resources, as the commit panel lists them, and those changed by commits not yet
 * pushed (merge base to HEAD) or not yet pulled (merge base to the remote copy). A version is named
 * by content: v1 is the merge base's, the copy both sides last agreed on; then v2, v3 as HEAD, the
 * working tree and the remote copy first hold something else. Null where the resource is absent.
 */
public final class FileFlow {

    /** Rows past this are left out, and the flow says so. */
    public static final int MAX = 500;

    private FileFlow() {
    }

    /** {@code base}: the merge base's version (v1), null when the resource is new on either side. */
    public record Row(String path, String base, String uncommitted, String local, String remote) {
    }

    /** {@code upstream} is remote/branch, null when the remote has no copy of the branch yet. */
    public record Flow(String branch, String upstream, int ahead, int behind, List<Row> rows, boolean truncated) {
    }

    /**
     * @param remote     the remote a push goes to
     * @param configured the repository's configured remote branch (the gateway repository's), or null
     */
    public static Flow of(Git git, RepoLocator.Repo repo, String remote, String configured) throws Exception {
        Repository r = git.getRepository();
        String full = r.getFullBranch();
        String branch = full != null && full.startsWith(Constants.R_HEADS) ? Repository.shortenRefName(full) : null;
        ObjectId headId = r.resolve("HEAD^{commit}");
        String upstream = null;
        ObjectId upId = null;
        if (branch != null && headId != null) {
            String target = ProjectScope.pushTarget(r, remote, configured);
            Ref ref = r.exactRef(Constants.R_REMOTES + remote + "/" + target);
            if (ref != null && ref.getObjectId() != null) {
                upstream = remote + "/" + target;
                upId = ref.getObjectId();
            }
        }
        // Uncommitted: resource -> its files that really changed, repo-relative.
        Map<String, List<String>> dirty = new TreeMap<>();
        for (PageCommit.Change c : PageCommit.changes(git, repo)) {
            dirty.put(repo.toRepoPath(c.path()), c.files().stream().map(repo::toRepoPath).toList());
        }
        try (RevWalk w = new RevWalk(r)) {
            RevCommit head = headId == null ? null : w.parseCommit(headId);
            RevCommit up = upId == null ? null : w.parseCommit(upId);
            RevCommit base = head;
            int ahead = 0;
            int behind = 0;
            if (head != null && up != null) {
                base = mergeBase(w, head, up);
                ahead = count(w, head, up);
                behind = count(w, up, head);
            }
            RevTree baseTree = base == null ? null : base.getTree();
            RevTree headTree = head == null ? null : head.getTree();
            RevTree upTree = up == null ? null : up.getTree();

            Set<String> resources = new TreeSet<>(dirty.keySet());
            for (RevTree side : new RevTree[] {headTree, upTree}) {
                if (side == null) {
                    continue;
                }
                for (String f : changed(r, baseTree, side)) {
                    if (repo.contains(f)) {
                        resources.add(resourceOf(r, repo, f, baseTree, headTree, upTree));
                    }
                }
            }
            List<Row> rows = new ArrayList<>();
            for (String res : resources) {
                Map<String, ObjectId> atBase = contents(r, baseTree, res);
                Map<String, ObjectId> local = contents(r, headTree, res);
                Map<String, ObjectId> remoteCopy = upTree == null ? Map.of() : contents(r, upTree, res);
                Map<String, ObjectId> work = working(r, local, dirty.get(res));
                if (local.equals(work) && local.equals(remoteCopy) && upTree != null) {
                    continue;
                }
                if (upTree == null && local.equals(work)) {
                    continue;
                }
                List<Map<String, ObjectId>> seen = new ArrayList<>();
                String b = label(seen, atBase);
                String l = label(seen, local);
                String u = label(seen, work);
                String o = upTree == null ? null : label(seen, remoteCopy);
                rows.add(new Row(repo.toProjectPath(res), b, u, l, o));
                if (rows.size() >= MAX) {
                    return new Flow(branch, upstream, ahead, behind, rows, true);
                }
            }
            return new Flow(branch, upstream, ahead, behind, rows, false);
        }
    }

    /** "v" and the content's place in the order first seen; null for an absent resource. */
    private static String label(List<Map<String, ObjectId>> seen, Map<String, ObjectId> content) {
        if (content.isEmpty()) {
            return null;
        }
        int i = seen.indexOf(content);
        if (i < 0) {
            seen.add(content);
            i = seen.size() - 1;
        }
        return "v" + (i + 1);
    }

    private static RevCommit mergeBase(RevWalk w, RevCommit a, RevCommit b) throws IOException {
        w.reset();
        w.setRevFilter(RevFilter.MERGE_BASE);
        w.markStart(a);
        w.markStart(b);
        RevCommit base = w.next();
        w.reset();
        w.setRevFilter(RevFilter.ALL);
        return base == null ? null : w.parseCommit(base);
    }

    /** Commits reachable from {@code from} and not from {@code not}. */
    private static int count(RevWalk w, RevCommit from, RevCommit not) throws IOException {
        w.reset();
        w.markStart(w.parseCommit(from));
        w.markUninteresting(w.parseCommit(not));
        int n = 0;
        while (w.next() != null) {
            n++;
        }
        w.reset();
        return n;
    }

    /** Files that differ between two trees; every file of {@code to} when {@code from} is null. */
    private static Set<String> changed(Repository r, RevTree from, RevTree to) throws IOException {
        Set<String> out = new TreeSet<>();
        try (TreeWalk tw = new TreeWalk(r)) {
            tw.addTree(iterator(r, from));
            tw.addTree(iterator(r, to));
            tw.setRecursive(true);
            tw.setFilter(TreeFilter.ANY_DIFF);
            while (tw.next()) {
                out.add(tw.getPathString());
            }
        }
        return out;
    }

    private static AbstractTreeIterator iterator(Repository r, RevTree tree) throws IOException {
        if (tree == null) {
            return new EmptyTreeIterator();
        }
        CanonicalTreeParser p = new CanonicalTreeParser();
        try (var reader = r.newObjectReader()) {
            p.reset(reader, tree);
        }
        return p;
    }

    /** The resource folder a file belongs to (one holding resource.json here or in any of the trees), else the file. */
    private static String resourceOf(Repository r, RepoLocator.Repo repo, String file, RevTree... trees)
            throws IOException {
        int i = file.lastIndexOf('/');
        if (i < 0) {
            return file;
        }
        String dir = file.substring(0, i);
        if (!repo.contains(dir + "/") || dir.equals(repo.pathspec())) {
            return file;
        }
        String marker = dir + "/resource.json";
        if (Files.exists(r.getWorkTree().toPath().resolve(marker))) {
            return dir;
        }
        for (RevTree t : trees) {
            if (t != null) {
                try (TreeWalk tw = TreeWalk.forPath(r, marker, t)) {
                    if (tw != null) {
                        return dir;
                    }
                }
            }
        }
        return file;
    }

    /** Each file under a resource (or the file itself) in a tree, and its blob. */
    private static Map<String, ObjectId> contents(Repository r, RevTree tree, String path) throws IOException {
        Map<String, ObjectId> out = new TreeMap<>();
        if (tree == null) {
            return out;
        }
        try (TreeWalk tw = new TreeWalk(r)) {
            tw.addTree(tree);
            tw.setRecursive(true);
            tw.setFilter(PathFilter.create(path));
            while (tw.next()) {
                out.put(tw.getPathString(), tw.getObjectId(0));
            }
        }
        return out;
    }

    /**
     * The working tree's copy: HEAD's, with each really changed file as it is on disk (gone when
     * deleted). A file Ignition only reformatted counts as HEAD's, as on the commit panel.
     */
    private static Map<String, ObjectId> working(Repository r, Map<String, ObjectId> local, List<String> changed)
            throws IOException {
        if (changed == null) {
            return local;
        }
        Map<String, ObjectId> out = new TreeMap<>(local);
        try (ObjectInserter.Formatter f = new ObjectInserter.Formatter()) {
            for (String file : changed) {
                Path p = r.getWorkTree().toPath().resolve(file);
                if (Files.isRegularFile(p)) {
                    out.put(file, f.idFor(Constants.OBJ_BLOB, Files.readAllBytes(p)));
                } else {
                    out.remove(file);
                }
            }
        }
        return out;
    }
}

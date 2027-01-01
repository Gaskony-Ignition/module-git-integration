package com.operametrix.ignition.git.managers;

import com.inductiveautomation.ignition.common.resourcecollection.json.ProjectEncoder;
import com.operametrix.ignition.git.automation.GitEvents;
import org.eclipse.jgit.diff.DiffAlgorithm;
import org.eclipse.jgit.diff.RawText;
import org.eclipse.jgit.diff.RawTextComparator;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.merge.MergeAlgorithm;
import org.eclipse.jgit.merge.MergeFormatter;
import org.eclipse.jgit.merge.MergeResult;
import org.eclipse.jgit.merge.RecursiveMerger;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Keeps a {@code project.json} Ignition cannot read off the disk: with one there, the gateway does not
 * start again. Every operation that writes a project's files asks here first, before it changes a file, the
 * index or a branch, and is refused ({@link Refusal}) when what it would write is one. A file that is
 * already on disk is never a reason to refuse, so a project whose own is unreadable can still take the
 * good version. What Ignition can read is asked of Ignition's own reader.
 */
public final class ProjectFile {

    private static final String NAME = "project.json";

    /** Stands for a folder of that name (or a submodule), which a checkout makes a folder: Ignition stops at it too. */
    private static final byte[] FOLDER = "a folder".getBytes(StandardCharsets.UTF_8);

    private ProjectFile() {
    }

    /** Why Ignition could not read {@code json} as a project.json, or null when it can. */
    static String fault(byte[] json) {
        if (json == FOLDER) {
            return "it is a folder";
        }
        try (InputStreamReader in = new InputStreamReader(new ByteArrayInputStream(json), StandardCharsets.UTF_8)) {
            return new ProjectEncoder().resourceCollectionManifestFromJson(in) == null ? "it is empty" : null;
        } catch (IOException | RuntimeException e) {
            return GitEvents.reason(e);
        }
    }

    /** Before the project files of {@code commit} (or a tree) are laid down whole. */
    public static void check(Repository r, ObjectId commit) throws IOException {
        check(r, commit, null);
    }

    /** Before those of {@code paths} (repo-relative) are laid down as {@code commit}, or a tree, has them; null: all. */
    public static void check(Repository r, ObjectId commit, Collection<String> paths) throws IOException {
        check(r, commit, paths, where(r, commit));
    }

    /** As {@link #check(Repository, ObjectId, Collection)}, with what the refusal calls the source. */
    static void check(Repository r, ObjectId commit, Collection<String> paths, String where) throws IOException {
        Map<String, byte[]> files = in(r, commit);
        if (paths != null) {
            files.keySet().retainAll(Set.copyOf(paths));
        }
        for (Map.Entry<String, byte[]> f : files.entrySet()) {
            check(r, f.getKey(), f.getValue(), where);
        }
    }

    /** Before {@code json} is written to {@code path} (repo-relative); any other file passes. */
    static void check(Repository r, String path, byte[] json, String where) throws IOException {
        if (json == null || !isProjectFile(r, path) || Arrays.equals(json, onDisk(r, path))) {
            return;
        }
        String fault = fault(json);
        if (fault != null) {
            throw refusal(project(r, path), path.equals(NAME) ? "projects/" + project(r, path) + "/" + NAME : path,
                    where, fault);
        }
    }

    /** Before a folder that is not in place yet (a release, a clone) becomes the project {@code name}. */
    public static void checkFolder(Path folder, String name, String where) throws IOException {
        String fault = fault(Files.readAllBytes(folder.resolve(NAME)));
        if (fault != null) {
            throw refusal(name, NAME, where, fault);
        }
    }

    /** Before a clone's {@code commit} is checked out, for the project {@code name}. */
    public static void checkClone(Repository r, ObjectId commit, String name) throws IOException {
        byte[] json = in(r, commit).get(NAME);
        String fault = json == null ? null : fault(json);
        if (fault != null) {
            throw refusal(name, NAME, where(r, commit), fault);
        }
    }

    private static Refusal refusal(String project, String file, String where, String fault) {
        return new Refusal("Nothing was changed: " + project + "'s project.json in " + where + " cannot be read ("
                + fault + ").\nIgnition does not start with a project.json it cannot read. Put " + file + " right in "
                + (where.contains("/") ? "the remote" : where) + " first, then try again.");
    }

    /**
     * Runs {@code step}, the merge of {@code theirs} into {@code ours} (a commit; {@code base} null for a
     * merge, the parent for a cherry-pick, the reverted commit for a revert), unless the project.json it would
     * leave is unreadable. One in which both sides changed the same lines stays in conflict as any file does,
     * but with ours on disk instead of a file full of conflict markers.
     */
    public static <T> T merging(Repository r, ObjectId ours, ObjectId base, ObjectId theirs,
                                GitManager.TreeStep<T> step) throws Exception {
        List<String> conflicts = checkMerge(r, ours, base, theirs);
        if (conflicts.isEmpty()) {
            return step.run();
        }
        // "-merge" is git's own word for a file it must not merge by line: ours stays, in conflict.
        Path attributes = r.getDirectory().toPath().resolve("info").resolve("attributes");
        byte[] before = Files.isRegularFile(attributes) ? Files.readAllBytes(attributes) : null;
        StringBuilder lines = new StringBuilder(before == null ? "" : new String(before, StandardCharsets.UTF_8) + "\n");
        conflicts.forEach(p -> lines.append('/').append(p.replace(' ', '?')).append(" -merge\n"));
        Files.createDirectories(attributes.getParent());
        Files.writeString(attributes, lines);
        try {
            return step.run();
        } finally {
            if (before == null) {
                Files.deleteIfExists(attributes);
            } else {
                Files.write(attributes, before);
            }
        }
    }

    /** {@link #merging}'s check alone: refuses, or answers the project.json files that would be in conflict. */
    public static List<String> checkMerge(Repository r, ObjectId ours, ObjectId base, ObjectId theirs)
            throws IOException {
        Map<String, byte[]> our = in(r, ours);
        Map<String, byte[]> their = in(r, theirs);
        Map<String, byte[]> old = base != null ? in(r, base) : mergeBase(r, ours, theirs);
        List<String> conflicts = new java.util.ArrayList<>();
        Set<String> paths = new TreeSet<>(our.keySet());
        paths.addAll(their.keySet());
        for (String p : paths) {
            byte[] a = our.get(p);
            byte[] b = their.get(p);
            byte[] o = old.get(p);
            if (Arrays.equals(b, o) || Arrays.equals(a, b)) {
                continue;
            }
            byte[] result = b;
            if (!Arrays.equals(a, o) && a != null && b != null && a != FOLDER && b != FOLDER) {
                result = merged(o == null ? new byte[0] : o, a, b);
                if (result == null) {
                    conflicts.add(p);
                    result = b;
                }
            }
            check(r, p, result, theirs == null ? "the first commit" : where(r, theirs));
        }
        return conflicts;
    }

    /** What a rebase does to the project.json files: each commit in turn onto the ones before it. */
    static final class Replay {
        private final Repository r;
        private final String where;
        private final Map<String, byte[]> now;

        /** {@code tip}: the remote's commit the others go on top of; refused when its own is unreadable. */
        Replay(Repository r, ObjectId tip) throws IOException {
            this.r = r;
            this.where = where(r, tip);
            this.now = in(r, tip);
            ProjectFile.check(r, tip);
        }

        /** False when this commit's change to one conflicts. */
        boolean add(ObjectId parent, ObjectId commit) throws IOException {
            Map<String, byte[]> their = in(r, commit);
            Map<String, byte[]> old = in(r, parent);
            Set<String> paths = new TreeSet<>(old.keySet());
            paths.addAll(their.keySet());
            for (String p : paths) {
                byte[] a = now.get(p);
                byte[] b = their.get(p);
                byte[] o = old.get(p);
                if (Arrays.equals(b, o) || Arrays.equals(a, b)) {
                    continue;
                }
                byte[] result = Arrays.equals(a, o) ? b
                        : a == null || b == null || a == FOLDER || b == FOLDER ? null : merged(o == null ? new byte[0] : o, a, b);
                if (result == null && b != null) {
                    return false;
                }
                if (result == null) {
                    now.remove(p);
                } else {
                    now.put(p, result);
                }
            }
            return true;
        }

        void checkResult() throws IOException {
            for (Map.Entry<String, byte[]> f : now.entrySet()) {
                ProjectFile.check(r, f.getKey(), f.getValue(), where);
            }
        }
    }

    /** The three merged by line as JGit merges a file, or null when they conflict. */
    private static byte[] merged(byte[] base, byte[] ours, byte[] theirs) throws IOException {
        MergeResult<RawText> m = new MergeAlgorithm(DiffAlgorithm.getAlgorithm(DiffAlgorithm.SupportedAlgorithm.HISTOGRAM))
                .merge(RawTextComparator.DEFAULT, new RawText(base), new RawText(ours), new RawText(theirs));
        if (m.containsConflicts()) {
            return null;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new MergeFormatter().formatMerge(out, m, List.of("base", "ours", "theirs"), StandardCharsets.UTF_8);
        return out.toByteArray();
    }

    /** The project files of the merge base; of several, of the one git merges them into. */
    private static Map<String, byte[]> mergeBase(Repository r, ObjectId ours, ObjectId theirs) throws IOException {
        if (ours == null || theirs == null) {
            return Map.of();
        }
        class Base extends RecursiveMerger {
            Base() {
                super(r, true);
            }

            Map<String, byte[]> files() throws IOException {
                RevCommit b = getBaseCommit(walk.parseCommit(ours), walk.parseCommit(theirs));
                return b == null ? Map.of() : in(r, reader, b.getTree());
            }
        }
        return new Base().files();
    }

    /** The project.json files of a commit or tree by repo-relative path; none for null. */
    private static Map<String, byte[]> in(Repository r, ObjectId commit) throws IOException {
        if (commit == null) {
            return new TreeMap<>();
        }
        try (RevWalk w = new RevWalk(r)) {
            return in(r, w.getObjectReader(), w.parseTree(commit));
        }
    }

    private static Map<String, byte[]> in(Repository r, org.eclipse.jgit.lib.ObjectReader reader, ObjectId tree)
            throws IOException {
        Map<String, byte[]> out = new TreeMap<>();
        try (TreeWalk tw = new TreeWalk(reader)) {
            tw.addTree(tree);
            while (tw.next()) {
                String p = tw.getPathString();
                if (isProjectFile(r, p) && tw.getFileMode(0).getObjectType() != Constants.OBJ_BLOB) {
                    out.put(p, FOLDER);
                } else if (tw.isSubtree()) {
                    // projects/<name>/ and no deeper: Ignition reads a project.json nowhere else.
                    if (p.equals("projects") || p.startsWith("projects/") && tw.getDepth() == 1) {
                        tw.enterSubtree();
                    }
                } else if (isProjectFile(r, p)) {
                    out.put(p, reader.open(tw.getObjectId(0)).getBytes());
                }
            }
        }
        return out;
    }

    /** A project's own repository has it at the top; the gateway's, in {@code projects/<name>/}. */
    private static boolean isProjectFile(Repository r, String path) {
        Path work = r.getWorkTree().toPath();
        boolean own = work.getParent() != null && work.getParent().endsWith("projects")
                || !Files.isDirectory(work.resolve("projects"));
        return own ? path.equals(NAME)
                : path.startsWith("projects/") && path.endsWith("/" + NAME) && path.split("/").length == 3;
    }

    private static String project(Repository r, String path) {
        return path.equals(NAME) ? r.getWorkTree().getName() : path.split("/")[1];
    }

    private static byte[] onDisk(Repository r, String path) throws IOException {
        Path f = r.getWorkTree().toPath().resolve(path);
        return Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS) ? Files.readAllBytes(f) : null;
    }

    /** {@code origin/main} for a remote branch's tip, else the commit. */
    private static String where(Repository r, ObjectId commit) throws IOException {
        for (Ref ref : r.getRefDatabase().getRefsByPrefix(Constants.R_REMOTES)) {
            if (commit.equals(ref.getObjectId())) {
                return Repository.shortenRefName(ref.getName());
            }
        }
        return "commit " + commit.abbreviate(7).name();
    }
}

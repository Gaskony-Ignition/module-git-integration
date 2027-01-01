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
 * good version. What Ignition can read is asked of Ignition's own reader. A folder whose name does the same
 * ({@link FolderNames}) is refused with it.
 */
public final class ProjectFile {

    private static final String NAME = "project.json";

    /** Stands for a folder of that name (or a submodule), which a checkout makes a folder: Ignition stops at it too. */
    private static final byte[] FOLDER = "a folder".getBytes(StandardCharsets.UTF_8);

    /** What a refusal calls the commit that is checked out. */
    private static final String HEAD = "the last commit";
    private static final String FIRST = "the first commit";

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
        Set<String> folders = folders(r, commit).keySet();
        if (paths != null) {
            folders.removeIf(f -> paths.stream().noneMatch(p -> p.startsWith(f + "/")));
        }
        checkFolders(r, folders, where);
    }

    /** Before {@code folders} (repo-relative, {@link #folders}) come in; one on disk already is no reason. */
    private static void checkFolders(Repository r, Collection<String> folders, String where) throws IOException {
        for (String f : folders) {
            String[] own = ownPath(r, f);
            if (!FolderNames.in(r.getWorkTree().toPath().resolve(f.substring(0, f.length() - own[1].length()))).contains(own[1])) {
                throw refusal(own[0], own[1], where);
            }
        }
    }

    private static Refusal refusal(String project, String folder, String where) {
        if (!FolderNames.undecodable(FolderNames.last(folder))) {
            return new Refusal("Nothing was changed: " + project + "'s script folder " + folder + " in " + where
                    + " has a name of only dots or slashes.\nIgnition does not start with it. "
                    + advice("give that folder another name on", "the folder as it is now", where));
        }
        String stored = FolderNames.stored(folder);
        return new Refusal("Nothing was changed: " + project + "'s folder " + folder + " in " + where + " has a name"
                + " Ignition cannot read.\nIgnition loads no project while one is there, and does not start with it. "
                + advice("rename that folder to " + FolderNames.last(stored)
                        + " (Ignition's own way to store it) on", "the folder as it is now", where));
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
            throw refusal(name, NAME, named(r, commit), fault);
        }
        for (String folder : folders(r, commit).keySet()) {
            throw refusal(name, folder, named(r, commit));
        }
    }

    private static Refusal refusal(String project, String file, String where, String fault) {
        return new Refusal("Nothing was changed: " + project + "'s project.json in " + where + " cannot be read ("
                + fault + ").\nIgnition does not start with a project.json it cannot read. "
                + (where.startsWith("the ") && !where.equals(HEAD) && !where.equals(FIRST)
                        ? "Put " + file + " right in " + where + " first, then try again."
                        : advice("commit a corrected " + file + " to", "the one that is in the project's folder now", where)));
    }

    /** What the user can do about it. What is committed or stashed cannot be put right there, only after it. */
    private static String advice(String fix, String now, String where) {
        if (where.equals(HEAD)) {
            return "Commit " + now + " instead.";
        }
        if (where.startsWith("commit ") || where.equals(FIRST)) {
            return "A commit cannot be changed: choose another one. To use a branch that ends with this one, "
                    + fix + " it in the remote, delete the branch here and switch to the remote's.";
        }
        if (where.startsWith("Stash ")) {
            return "A stash cannot be changed: take the other files out of it with git, or drop it.";
        }
        return where.contains("/") ? Character.toUpperCase(fix.charAt(0)) + fix.substring(1)
                + " that branch in the remote, then use that commit."
                : "Take the other side, or write the merged text yourself.";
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
            check(r, p, result, theirs == null ? FIRST : where(r, theirs));
        }
        // A merge takes a folder from theirs only where they changed it.
        Map<String, ObjectId> names = folders(r, theirs);
        if (!names.isEmpty()) {
            Map<String, ObjectId> was = base != null ? folders(r, base) : mergeBaseFolders(r, ours, theirs);
            names.entrySet().removeIf(f -> f.getValue().equals(was.get(f.getKey())));
            checkFolders(r, names.keySet(), where(r, theirs));
        }
        return conflicts;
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
        return mergeBase(r, ours, theirs, (reader, tree) -> in(r, reader, tree), Map.of());
    }

    private static Map<String, ObjectId> mergeBaseFolders(Repository r, ObjectId ours, ObjectId theirs) throws IOException {
        return mergeBase(r, ours, theirs, (reader, tree) -> folders(r, reader, tree), Map.of());
    }

    private interface Look<T> {
        T at(org.eclipse.jgit.lib.ObjectReader reader, ObjectId tree) throws IOException;
    }

    private static <T> T mergeBase(Repository r, ObjectId ours, ObjectId theirs, Look<T> look, T none) throws IOException {
        if (ours == null || theirs == null) {
            return none;
        }
        class Base extends RecursiveMerger {
            Base() {
                super(r, true);
            }

            T look() throws IOException {
                RevCommit b = getBaseCommit(walk.parseCommit(ours), walk.parseCommit(theirs));
                return b == null ? none : look.at(reader, b.getTree());
            }
        }
        return new Base().look();
    }

    /** The folders of a commit or tree whose name stops Ignition ({@link FolderNames}), by repo-relative path; none for null. */
    private static Map<String, ObjectId> folders(Repository r, ObjectId commit) throws IOException {
        if (commit == null) {
            return new TreeMap<>();
        }
        try (RevWalk w = new RevWalk(r)) {
            return folders(r, w.getObjectReader(), w.parseTree(commit));
        }
    }

    private static Map<String, ObjectId> folders(Repository r, org.eclipse.jgit.lib.ObjectReader reader, ObjectId tree)
            throws IOException {
        Map<String, ObjectId> out = new TreeMap<>();
        int above = own(r) ? 0 : 2;
        try (TreeWalk tw = new TreeWalk(reader)) {
            tw.addTree(tree);
            while (tw.next()) {
                int mode = tw.getFileMode(0).getObjectType();
                if (mode == Constants.OBJ_BLOB) {
                    continue;
                }
                // A submodule is checked out as a folder too.
                int depth = tw.getDepth() + 1 - above;
                String name = tw.getNameString();
                if (depth < 1) {
                    if (tw.isSubtree() && (depth == 0 || name.equals("projects"))) {
                        tw.enterSubtree();
                    }
                    continue;
                }
                boolean resource = tw.isSubtree() && TreeWalk.forPath(reader, "resource.json", tw.getObjectId(0)) != null;
                if (depth > 2 && !FolderNames.passedOver(name, depth, false) && FolderNames.undecodable(name)
                        || FolderNames.nameless(above == 0 ? tw.getPathString() : tw.getPathString().split("/", 3)[2], resource)) {
                    out.put(tw.getPathString(), tw.getObjectId(0));
                }
                if (tw.isSubtree() && !FolderNames.passedOver(name, depth, resource)) {
                    tw.enterSubtree();
                }
            }
        }
        return out;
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
        return own(r) ? path.equals(NAME)
                : path.startsWith("projects/") && path.endsWith("/" + NAME) && path.split("/").length == 3;
    }

    /** Whether {@code r} is a project's own repository, not the gateway's. */
    private static boolean own(Repository r) {
        Path work = r.getWorkTree().toPath();
        return work.getParent() != null && work.getParent().endsWith("projects")
                || !Files.isDirectory(work.resolve("projects"));
    }

    /** The project a repo-relative path is in, and the path in that project. */
    private static String[] ownPath(Repository r, String path) {
        return own(r) ? new String[] {r.getWorkTree().getName(), path}
                : new String[] {path.split("/")[1], path.split("/", 3)[2]};
    }

    private static String project(Repository r, String path) {
        return path.equals(NAME) ? r.getWorkTree().getName() : path.split("/")[1];
    }

    private static byte[] onDisk(Repository r, String path) throws IOException {
        Path f = r.getWorkTree().toPath().resolve(path);
        return Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS) ? Files.readAllBytes(f) : null;
    }

    /** {@link #HEAD}, {@code origin/main} for a remote branch's tip, else the commit. */
    private static String where(Repository r, ObjectId commit) throws IOException {
        if (commit.equals(r.resolve(Constants.HEAD))) {
            return HEAD;
        }
        return named(r, commit);
    }

    private static String named(Repository r, ObjectId commit) throws IOException {
        for (Ref ref : r.getRefDatabase().getRefsByPrefix(Constants.R_REMOTES)) {
            if (commit.equals(ref.getObjectId())) {
                return Repository.shortenRefName(ref.getName());
            }
        }
        return "commit " + commit.abbreviate(7).name();
    }
}

package com.operametrix.ignition.git.managers;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.ResetCommand;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * One level of Undo for the Versioning page: the last page action on a repository (commit, amend, revert,
 * cherry-pick, reset, discard, branch or tag created, stash, pop or apply of a stash), kept in {@code .git/gitcfg-last-action.json}
 * with HEAD before and after it and its backup ref. It can be undone only while the repository is
 * still as the action left it: HEAD and its branch unchanged and, for a new commit, not on a remote.
 */
public final class PageUndo {

    static final String FILE = "gitcfg-last-action.json";

    private PageUndo() {
    }

    /**
     * @param kind   commit, amend, revert, cherry-pick, reset, discard, branch, tag, stash, pop or apply
     * @param target the project it was done on, or "config" for the gateway repository picked whole
     * @param branch the full name HEAD was on afterwards
     * @param before HEAD before (the same as after for discard, branch, tag and the stash kinds)
     * @param backup the backup ref of a hard reset or discard, else null; for a pop or apply, the
     *               files as it wrote them
     * @param paths  repo-relative files a discard threw away (they are in the backup), a stash took
     *               or a pop or apply wrote
     * @param name   the branch or tag created, or the stash commit
     * @param at     the commit that branch or tag was created at
     * @param mode   the reset's mode
     */
    public record Action(String id, String kind, String target, String user, String branch, String before,
                         String after, String backup, List<String> paths, String name, String at, String mode) {
    }

    /** Whether the last action can be undone now, why not, and what Undo would do. */
    public record State(Action action, String reason, String will) {
        public boolean available() {
            return action != null && reason == null;
        }
    }

    /** What an undo did: the action undone and the repo-relative files it changed on disk. */
    public record Undone(Action action, List<String> changed) {
    }

    private static Path file(Repository r) {
        return r.getDirectory().toPath().resolve(FILE);
    }

    public static void record(Repository r, String kind, String target, String user, ObjectId before,
                              ObjectId after, String backup, List<String> paths, String name, String at,
                              String mode) throws IOException {
        Action a = new Action(Long.toString(System.currentTimeMillis(), 36), kind, target, user, r.getFullBranch(),
                before == null ? null : before.name(), after == null ? null : after.name(), backup, paths, name, at,
                mode);
        // By hand, not Gson's reflection: the gateway's Gson (2.8.9) cannot build a record.
        JsonObject o = new JsonObject();
        o.addProperty("id", a.id());
        o.addProperty("kind", a.kind());
        o.addProperty("target", a.target());
        o.addProperty("user", a.user());
        o.addProperty("branch", a.branch());
        o.addProperty("before", a.before());
        o.addProperty("after", a.after());
        o.addProperty("backup", a.backup());
        if (a.paths() != null) {
            JsonArray p = new JsonArray();
            a.paths().forEach(p::add);
            o.add("paths", p);
        }
        o.addProperty("name", a.name());
        o.addProperty("at", a.at());
        o.addProperty("mode", a.mode());
        Files.writeString(file(r), o.toString(), StandardCharsets.UTF_8);
    }

    public static Action read(Repository r) {
        try {
            Path f = file(r);
            if (!Files.isRegularFile(f)) {
                return null;
            }
            JsonObject o = JsonParser.parseString(Files.readString(f, StandardCharsets.UTF_8)).getAsJsonObject();
            List<String> paths = null;
            if (o.has("paths") && o.get("paths").isJsonArray()) {
                paths = new ArrayList<>();
                for (JsonElement e : o.getAsJsonArray("paths")) {
                    paths.add(e.getAsString());
                }
            }
            return new Action(str(o, "id"), str(o, "kind"), str(o, "target"), str(o, "user"), str(o, "branch"),
                    str(o, "before"), str(o, "after"), str(o, "backup"), paths, str(o, "name"), str(o, "at"),
                    str(o, "mode"));
        } catch (Exception e) {
            return null;
        }
    }

    private static String str(JsonObject o, String k) {
        return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsString() : null;
    }

    public static void clear(Repository r) throws IOException {
        Files.deleteIfExists(file(r));
    }

    private static String shortSha(String sha) {
        return sha == null ? "" : sha.substring(0, Math.min(7, sha.length()));
    }

    private static String label(String kind) {
        return switch (kind) {
            case "branch" -> "branch creation";
            case "tag" -> "tag creation";
            case "pop" -> "stash pop";
            case "apply" -> "stash apply";
            default -> kind;
        };
    }

    public static State state(Git git, RepoLocator.Repo repo, String target) throws Exception {
        Repository r = git.getRepository();
        Action a = read(r);
        if (a == null) {
            return new State(null, "Nothing to undo: no action from this page is recorded on this repository.", null);
        }
        String what = label(a.kind());
        if (!target.equals(a.target())) {
            return new State(a, "The last action from this page in this repository (" + what + ") was on "
                    + ("config".equals(a.target()) ? "the gateway configuration" : a.target()) + "; undo it there.", null);
        }
        ObjectId head = r.resolve(Constants.HEAD);
        if (head == null || a.after() == null || !head.name().equals(a.after())
                || !String.valueOf(r.getFullBranch()).equals(a.branch())) {
            return new State(a, "The " + what + " can no longer be undone: HEAD has moved since.", null);
        }
        boolean newCommit = List.of("commit", "amend", "revert", "cherry-pick").contains(a.kind());
        if (newCommit) {
            String pushed = PageCommit.pushedIn(r);
            if (pushed != null) {
                return new State(a, "The " + what + " can no longer be undone: it is already on " + pushed + ".", null);
            }
            if (PushInFlight.holds(r, head)) {
                return new State(a, "The " + what + " cannot be undone now: it is being pushed. Wait for the push to"
                        + " end.", null);
            }
        }
        if (a.before() == null) {
            return new State(a, "The first commit of a repository cannot be undone here.", null);
        }
        if (a.backup() != null && r.exactRef(a.backup()) == null) {
            return new State(a, "The " + what + " can no longer be undone: its backup " + a.backup()
                    + " is gone (backups are kept 7 days).", null);
        }
        String branch = Repository.shortenRefName(String.valueOf(a.branch()));
        switch (a.kind()) {
            case "branch", "tag" -> {
                String ref = ("branch".equals(a.kind()) ? Constants.R_HEADS : Constants.R_TAGS) + a.name();
                Ref ref0 = r.exactRef(ref);
                ObjectId at = ref0 == null ? null : r.getRefDatabase().peel(ref0).getPeeledObjectId();
                if (at == null && ref0 != null) {
                    at = ref0.getObjectId();
                }
                if (at == null || !at.name().equals(a.at())) {
                    return new State(a, "The " + what + " can no longer be undone: " + a.name()
                            + " is gone or has moved.", null);
                }
                if (ref.equals(r.getFullBranch())) {
                    return new State(a, "Branch " + a.name() + " is checked out, so its creation cannot be undone.", null);
                }
            }
            case "stash" -> {
                if (PageStash.indexOf(git, a.name()) < 0) {
                    return new State(a, "The stash can no longer be undone: it is no longer on the stash list.", null);
                }
            }
            case "pop", "apply" -> {
                List<String> edited = PageStash.editedSince(r, r.resolve(a.backup() + "^{commit}"),
                        a.paths() == null ? List.of() : a.paths());
                if (!edited.isEmpty()) {
                    return new State(a, edited.size() + " file(s) the " + what + " wrote have changed since (first: "
                            + repo.toProjectPath(edited.get(0)) + "), so it can no longer be undone.", null);
                }
            }
            default -> {
            }
        }
        List<String> writes = writes(r, a);
        List<String> busy = new ArrayList<>();
        for (String f : IgnitionReformat.realChanges(r, git.status().call())) {
            if (writes.contains(f)) {
                busy.add(f);
            }
        }
        if (!busy.isEmpty()) {
            return new State(a, busy.size() + " file(s) Undo would put back have changed since (first: "
                    + repo.toProjectPath(busy.get(0)) + "). Commit or discard them first.", null);
        }
        String will = switch (a.kind()) {
            case "commit" -> "Moves " + branch + " back to " + shortSha(a.before())
                    + ". The changes in commit " + shortSha(a.after()) + " become uncommitted again.";
            case "amend" -> "Moves " + branch + " back to the commit before the amend (" + shortSha(a.before())
                    + "). What the amend added becomes uncommitted.";
            case "revert", "cherry-pick" -> "Removes the " + a.kind() + " commit " + shortSha(a.after()) + " from "
                    + branch + " and puts its files back as they were.";
            case "reset" -> "Moves " + branch + " back to " + shortSha(a.before())
                    + ("hard".equals(a.mode()) ? ", puts its files back, and restores the uncommitted work saved in "
                    + a.backup() + "." : ".");
            case "discard" -> "Puts back the " + (a.paths() == null ? 0 : a.paths().size())
                    + " discarded file change(s) saved in " + a.backup() + ".";
            case "branch" -> "Deletes branch " + a.name() + ".";
            case "tag" -> "Deletes tag " + a.name() + " on this gateway.";
            case "stash" -> "Puts the " + count(a) + " stashed file change(s) back and takes the stash off the list.";
            case "pop" -> "Takes the " + count(a) + " file change(s) the pop wrote back out and puts the stash back on"
                    + " the list.";
            case "apply" -> "Takes the " + count(a) + " file change(s) the apply wrote back out. The stash stays on"
                    + " the list.";
            default -> null;
        };
        if (will == null) {
            return new State(a, "This action cannot be undone.", null);
        }
        return new State(a, null, will);
    }

    private static int count(Action a) {
        return a.paths() == null ? 0 : a.paths().size();
    }

    /** The repo-relative files undoing {@code a} writes on disk (a pop's or apply's are checked against its backup). */
    private static List<String> writes(Repository r, Action a) throws IOException {
        Set<String> out = new LinkedHashSet<>();
        boolean tree = "revert".equals(a.kind()) || "cherry-pick".equals(a.kind())
                || ("reset".equals(a.kind()) && "hard".equals(a.mode()));
        if (tree) {
            out.addAll(ProjectScope.changedBetween(r, ObjectId.fromString(a.after()), ObjectId.fromString(a.before())));
        }
        if (a.backup() != null && ("discard".equals(a.kind()) || "reset".equals(a.kind()))) {
            out.addAll(backupPaths(r, a));
        }
        if ("stash".equals(a.kind()) && a.paths() != null) {
            out.addAll(a.paths());
        }
        return new ArrayList<>(out);
    }

    /** The uncommitted files a backup holds: what changed between its parent and it, or the recorded list. */
    private static List<String> backupPaths(Repository r, Action a) throws IOException {
        if (a.paths() != null && !a.paths().isEmpty()) {
            return a.paths();
        }
        ObjectId b = r.resolve(a.backup() + "^{commit}");
        return b == null ? List.of() : ProjectScope.changedFiles(r, b);
    }

    /** Undoes the last action, when {@link #state} allows it and it is still the one {@code id} names. */
    public static Undone undo(Git git, RepoLocator.Repo repo, String target, String id) throws Exception {
        State s = state(git, repo, target);
        if (!s.available()) {
            throw new Refusal(s.reason());
        }
        Action a = s.action();
        if (id != null && !id.isBlank() && !id.equals(a.id())) {
            throw new Refusal("The last action changed while this was open. Look at Undo again.");
        }
        Repository r = git.getRepository();
        List<String> changed = new ArrayList<>();
        ObjectId before = ObjectId.fromString(a.before());
        ObjectId after = ObjectId.fromString(a.after());
        switch (a.kind()) {
            case "commit", "amend", "revert", "cherry-pick", "reset" -> {
                List<String> paths = ProjectScope.changedBetween(r, after, before);
                boolean tree = !"commit".equals(a.kind()) && !"amend".equals(a.kind())
                        && (!"reset".equals(a.kind()) || "hard".equals(a.mode()));
                List<String> saved = "reset".equals(a.kind()) && a.backup() != null ? backupPaths(r, a) : List.of();
                if (tree) {
                    // A file the backup is laid over is written as the backup has it.
                    ProjectFile.check(r, before, paths.stream().filter(p -> !saved.contains(p)).toList());
                }
                if (!saved.isEmpty()) {
                    ProjectFile.check(r, r.resolve(a.backup() + "^{commit}"), saved);
                }
                move(r, a.branch(), after, before);
                if (!paths.isEmpty()) {
                    ResetCommand idx = git.reset().setRef(before.name());
                    paths.forEach(idx::addPath);
                    idx.call();
                }
                if (tree) {
                    PageReset.putBack(git, before, paths);
                    changed.addAll(paths);
                }
                if (!saved.isEmpty()) {
                    PageReset.putBack(git, r.resolve(a.backup() + "^{commit}"), saved);
                    changed.addAll(saved);
                }
            }
            case "discard" -> {
                List<String> saved = backupPaths(r, a);
                ProjectFile.check(r, r.resolve(a.backup() + "^{commit}"), saved);
                PageReset.putBack(git, r.resolve(a.backup() + "^{commit}"), saved);
                changed.addAll(saved);
            }
            case "stash" -> changed.addAll(PageStash.apply(git, repo, "config".equals(target), a.name(), true).files());
            case "pop", "apply" -> {
                ProjectFile.check(r, before, a.paths());
                PageReset.putBack(git, before, a.paths());
                changed.addAll(a.paths());
                if ("pop".equals(a.kind())) {
                    try (org.eclipse.jgit.revwalk.RevWalk w = new org.eclipse.jgit.revwalk.RevWalk(r)) {
                        PageStash.restore(r, w.parseCommit(ObjectId.fromString(a.name())), a.user());
                    }
                }
            }
            case "branch", "tag" -> {
                RefUpdate u = r.updateRef(("branch".equals(a.kind()) ? Constants.R_HEADS : Constants.R_TAGS) + a.name());
                u.setForceUpdate(true);
                RefUpdate.Result res = u.delete();
                if (res != RefUpdate.Result.FORCED && res != RefUpdate.Result.FAST_FORWARD) {
                    throw new IOException("Could not delete " + a.name() + ": " + res);
                }
            }
            default -> throw new Refusal("This action cannot be undone.");
        }
        clear(r);
        return new Undone(a, new ArrayList<>(new LinkedHashSet<>(changed)));
    }

    private static void move(Repository r, String branch, ObjectId from, ObjectId to) throws IOException {
        RefUpdate u = r.updateRef(branch);
        u.setExpectedOldObjectId(from);
        u.setNewObjectId(to);
        u.setForceUpdate(true);
        u.setRefLogMessage("undo from the Versioning page", false);
        RefUpdate.Result res = u.update();
        if (res != RefUpdate.Result.FORCED && res != RefUpdate.Result.FAST_FORWARD && res != RefUpdate.Result.NO_CHANGE) {
            throw new IOException("Could not move " + branch + ": " + res);
        }
    }
}

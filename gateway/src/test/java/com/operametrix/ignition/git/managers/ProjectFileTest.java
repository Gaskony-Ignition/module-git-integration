package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.MergeCommand;
import org.eclipse.jgit.api.ResetCommand;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * No operation writes a project.json Ignition cannot read ({@link ProjectFile}): each is refused before
 * a file, the index, a branch or HEAD changes, and the good version always comes in.
 */
class ProjectFileTest {

    static final String PJ = "project.json";
    static final String GOOD = "{\n  \"title\": \"p\",\n  \"description\": \"\",\n  \"parent\": \"\",\n"
            + "  \"enabled\": true,\n  \"inheritable\": false\n}\n";
    static final String BAD = "{ not json\n";
    static final String X = "views/X/view.json";

    @TempDir
    Path dir;

    Path work;
    Git git;
    Repository r;
    RepoLocator.Repo repo;

    @BeforeEach
    void init() throws Exception {
        work = dir.resolve("data/projects/p");
        Files.createDirectories(work);
        git = Git.init().setDirectory(work.toFile()).setInitialBranch("main").call();
        r = git.getRepository();
        repo = new RepoLocator.Repo(work, "");
        commit(git, "init", Map.of(PJ, GOOD, X, "{\"x\":1}\n"));
    }

    @AfterEach
    void close() throws Exception {
        TestDataDir.clear();
        git.close();
    }

    static RevCommit commit(Git g, String message, Map<String, String> files) throws Exception {
        for (Map.Entry<String, String> f : files.entrySet()) {
            Path p = g.getRepository().getWorkTree().toPath().resolve(f.getKey());
            Files.createDirectories(p.getParent());
            Files.writeString(p, f.getValue());
        }
        g.add().addFilepattern(".").call();
        return g.commit().setMessage(message).setAuthor("t", "t@x").setCommitter("t", "t@x").call();
    }

    /** A commit on another branch, as a fetch brings one; HEAD, index and files stay. */
    RevCommit side(String branch, Map<String, String> files) throws Exception {
        String was = r.getBranch();
        git.checkout().setCreateBranch(true).setName(branch).call();
        if (files.containsKey(PJ + "/x")) {
            Files.delete(work.resolve(PJ));
            git.rm().addFilepattern(PJ).call();
        }
        RevCommit c = commit(git, branch, files);
        git.checkout().setName(was).call();
        return c;
    }

    /** Files, index and every ref, to compare. */
    Map<String, String> state() throws Exception {
        Map<String, String> out = new TreeMap<>();
        try (var files = Files.walk(work)) {
            for (Path p : files.filter(Files::isRegularFile).filter(p -> !p.startsWith(work.resolve(".git"))).toList()) {
                out.put("file " + work.relativize(p), Files.readString(p));
            }
        }
        var index = r.readDirCache();
        for (int i = 0; i < index.getEntryCount(); i++) {
            var e = index.getEntry(i);
            out.put("index " + e.getPathString() + " " + e.getStage(), e.getObjectId().name());
        }
        for (Ref ref : r.getRefDatabase().getRefs()) {
            out.put("ref " + ref.getName(), ref.getObjectId().name());
        }
        out.put("HEAD", r.getFullBranch());
        out.put("state", r.getRepositoryState().name());
        out.put("attributes", String.valueOf(Files.exists(work.resolve(".git/info/attributes"))));
        return out;
    }

    interface Step {
        void run() throws Exception;
    }

    void refused(Step step) throws Exception {
        Map<String, String> before = state();
        assertThatThrownBy(step::run).isInstanceOf(Refusal.class).hasMessageContaining("Nothing was changed")
                .hasMessageContaining("p's project.json").hasMessageContaining("cannot be read");
        assertThat(state()).isEqualTo(before);
    }

    static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** Each as Ignition 8.3.10 itself did when it was started with the file: FAULTED, or RUNNING. */
    @Test
    void faultsAreWhatStopsIgnitionFromStartingAndNoMore() {
        for (String stops : List.of(BAD, "", "  ", "<<<<<<< HEAD\n" + GOOD + "=======\n" + GOOD + ">>>>>>> x\n",
                "{\"title\":\"p\",\"description\":\"\",\"par", "[]", "\"x\"", "5", "null",
                "{\"title\":{\"a\":1},\"enabled\":true}", "{\"title\":\"p\",\"parent\":{\"a\":1},\"enabled\":true}",
                GOOD + " xx", GOOD + GOOD, "{\"title\":\"p\",\"enabled\":true,}",
                "{\"title\":null,\"description\":null,\"parent\":null,\"enabled\":null,\"inheritable\":null}",
                "{\"title\":\"p\",\"enabled\":[true]}", "{\"title\":\"T\",\"parent\":5,\"enabled\":1}", "{\"title\":[\"a\"],\"enabled\":true}")) {
            assertThat(ProjectFile.fault(b(stops))).as(stops).isNotNull();
        }
        for (String starts : List.of(GOOD, "{\"title\":\"p\",\"enabled\":\"yes\"}", "{\"title\":5,\"enabled\":true}",
                "{\"title\":\"p\",\"parent\":\"nosuch\",\"enabled\":true}", "{\"title\":\"p\",\"parent\":\"p\",\"enabled\":true}",
                "{\"title\":\"p\",\"enabled\":true,\"foo\":[1]}", "// c\n" + GOOD, "{'title':'p',enabled:true}",
                "{\"title\":\"a\",\"title\":\"b\",\"enabled\":true}", "{\"title\":true,\"enabled\":true}",
                "\ufeff" + GOOD, "{}")) {
            assertThat(ProjectFile.fault(b(starts))).as(starts).isNull();
        }
    }

    /** Each refusal says something that can be done: a commit or a stash cannot be put right where it is. */
    @Test
    void theRefusalSaysWhatCanBeDone() throws Exception {
        RevCommit bad = side("theirs", Map.of(PJ, BAD));
        assertThatThrownBy(() -> ProjectFile.check(r, bad)).hasMessageContaining("choose another one");
        assertThatThrownBy(() -> ProjectFile.check(r, bad, null, "Stash \"WIP on a/b\"")).hasMessageContaining("drop it");
        assertThatThrownBy(() -> ProjectFile.check(r, bad, null, "the release zip")).hasMessageContaining("right in the release zip first");
        assertThatThrownBy(() -> ProjectFile.check(r, bad, null, "theirs")).hasMessageContaining("Take the other side");
        var ref = r.updateRef("refs/remotes/origin/theirs");
        ref.setNewObjectId(bad);
        ref.update();
        assertThatThrownBy(() -> ProjectFile.check(r, bad)).hasMessageContaining("to that branch in the remote");
        RevCommit last = commit(git, "bad", Map.of(PJ, BAD));
        Files.writeString(work.resolve(PJ), GOOD);
        assertThatThrownBy(() -> ProjectFile.check(r, last)).hasMessageContaining("Commit the one that is in the project's folder now");
    }

    @Test
    void aPullIsRefusedFastForwardMergedOrRebased() throws Exception {
        RevCommit bad = side("theirs", Map.of(PJ, BAD));
        refused(() -> GitManager.mergeInTree(git, bad, MergeCommand.FastForwardMode.FF, "m", true, null));
        commit(git, "ours", Map.of(X, "{\"x\":2}\n"));
        refused(() -> GitManager.mergeInTree(git, bad, MergeCommand.FastForwardMode.FF, "m", false, new ArrayList<>()));

        Path origin = dir.resolve("origin");
        try (Git o = Git.cloneRepository().setURI(work.toUri().toString()).setDirectory(origin.toFile()).call()) {
            git.remoteAdd().setName("origin").setUri(new org.eclipse.jgit.transport.URIish(origin.toUri().toString())).call();
            commit(o, "theirs", Map.of(PJ, BAD));
            commit(git, "more", Map.of(X, "{\"x\":3}\n"));
            git.fetch().call();
            var c = r.getConfig();
            c.setString("branch", "main", "remote", "origin");
            c.setString("branch", "main", "merge", "refs/heads/main");
            c.save();
            refused(() -> ProjectRemote.pullUnderLock(git, "origin", git.pull(), new Object()));
            c.setString("pull", null, "rebase", "true");
            c.save();
            refused(() -> ProjectRemote.pullUnderLock(git, "origin", git.pull(), new Object()));

            // Put right in the remote, it comes in, both ways.
            commit(o, "right", Map.of(PJ, GOOD.replace("\"p\"", "\"fixed\"")));
            git.fetch().call();
            assertThat(ProjectRemote.pullUnderLock(git, "origin", git.pull(), new Object()).ok()).isTrue();
            assertThat(Files.readString(work.resolve(PJ))).contains("fixed");
            assertThat(Files.readString(work.resolve(X))).contains("3");
        }
    }

    @Test
    void aRebaseWhoseCommitsConflictInTheProjectFileIsRefusedBeforeItWritesMarkers() throws Exception {
        Path origin = dir.resolve("origin");
        try (Git o = Git.cloneRepository().setURI(work.toUri().toString()).setDirectory(origin.toFile()).call()) {
            git.remoteAdd().setName("origin").setUri(new org.eclipse.jgit.transport.URIish(origin.toUri().toString())).call();
            commit(o, "theirs", Map.of(PJ, GOOD.replace("\"p\"", "\"theirs\"")));
            commit(git, "ours", Map.of(PJ, GOOD.replace("\"p\"", "\"ours\"")));
            git.fetch().call();
            var c = r.getConfig();
            c.setString("branch", "main", "remote", "origin");
            c.setString("branch", "main", "merge", "refs/heads/main");
            c.setString("pull", null, "rebase", "true");
            c.save();
            Map<String, String> before = state();
            assertThatThrownBy(() -> ProjectRemote.pullUnderLock(git, "origin", git.pull(), new Object()))
                    .isInstanceOf(Refusal.class).hasMessageContaining("conflict with origin/main in\nproject.json");
            assertThat(state()).isEqualTo(before);
        }
    }

    /** Each side readable, the two merged line by line not: only the merge's result shows it. */
    @Test
    void aMergeWhoseResultIsUnreadableIsRefused() throws Exception {
        // Lines of spaces, each its own length, keep the two changes apart.
        String base = "{\n\"title\": \"p\"\n \n  \n   \n    \n,\"enabled\": true\n}\n";
        commit(git, "base", Map.of(PJ, base));
        String theirsText = base.replace("  \n   \n", "  \n,\"parent\": \"\"\n   \n");
        String oursText = base.replace("\"title\": \"p\"\n", "").replace(",\"enabled\"", "\"enabled\"");
        assertThat(ProjectFile.fault(b(theirsText))).isNull();
        assertThat(ProjectFile.fault(b(oursText))).isNull();
        RevCommit theirs = side("theirs", Map.of(PJ, theirsText));
        commit(git, "ours", Map.of(PJ, oursText));

        refused(() -> GitManager.mergeInTree(git, theirs, MergeCommand.FastForwardMode.FF, "m", false, null));
        // JGit's own merge of the two: clean, and not JSON.
        assertThat(git.merge().include(theirs).call().getMergeStatus().isSuccessful()).isTrue();
        assertThat(ProjectFile.fault(Files.readAllBytes(work.resolve(PJ)))).isNotNull();
    }

    /** Both changed the same line: ours stays on disk, whole, and the conflict is open to resolve. */
    @Test
    void aConflictInTheProjectFileLeavesOursOnDiskNotMarkers() throws Exception {
        String theirsText = GOOD.replace("\"p\"", "\"theirs\"");
        String oursText = GOOD.replace("\"p\"", "\"ours\"");
        RevCommit theirs = side("theirs", Map.of(PJ, theirsText, X, "{\"x\":5}\n"));
        commit(git, "ours", Map.of(PJ, oursText));
        List<String> conflicts = new ArrayList<>();

        var m = GitManager.mergeInTree(git, theirs, MergeCommand.FastForwardMode.FF, "m", true, conflicts);

        assertThat(m.getMergeStatus().toString()).isEqualToIgnoringCase("conflicting");
        assertThat(conflicts).containsExactly(PJ);
        assertThat(m.getConflicts()).containsOnlyKeys(PJ);
        assertThat(Files.readString(work.resolve(PJ))).isEqualTo(oursText);
        assertThat(Files.readString(work.resolve(X))).contains("5");
        assertThat(work.resolve(".git/info/attributes")).doesNotExist();
        assertThatThrownBy(() -> PageMerge.resolve(git, repo, List.of(PJ), "merged", "[]"))
                .isInstanceOf(Refusal.class).hasMessageContaining("cannot be read");
        PageMerge.resolve(git, repo, List.of(PJ), "theirs", null);
        assertThat(Files.readString(work.resolve(PJ))).isEqualTo(theirsText);
        PageMerge.finish(git, "t", "t@x");
        assertThat(git.status().call().isClean()).isTrue();
    }

    /** Changes to different lines still merge by themselves. */
    @Test
    void changesToDifferentLinesOfTheProjectFileStillMerge() throws Exception {
        RevCommit theirs = side("theirs", Map.of(PJ, GOOD.replace("\"inheritable\": false", "\"inheritable\": true")));
        commit(git, "ours", Map.of(PJ, GOOD.replace("\"p\"", "\"ours\"")));
        assertThat(GitManager.mergeInTree(git, theirs, MergeCommand.FastForwardMode.FF, "m", false, null)
                .getMergeStatus().isSuccessful()).isTrue();
        assertThat(Files.readString(work.resolve(PJ))).contains("\"ours\"").contains("\"inheritable\": true");
    }

    @Test
    void aBranchSwitchIsRefusedFromThePageAndTheDesigner() throws Exception {
        side("broken", Map.of(PJ, BAD));
        BranchSwitch.Dirty none = new BranchSwitch.Dirty() {
            @Override
            public Set<String> real(Repository x, org.eclipse.jgit.api.Status s) {
                return Set.of();
            }

            @Override
            public Set<String> reformatted(Repository x, org.eclipse.jgit.api.Status s) {
                return Set.of();
            }
        };
        refused(() -> BranchSwitch.switchTo(git, "broken", null, "", false, none, null));
        side("folder", Map.of(PJ + "/x", "x"));
        refused(() -> BranchSwitch.switchTo(git, "folder", null, "", false, none, null));
        // The Designer's stashes uncommitted work first: none may be put aside for a refused switch.
        Files.writeString(work.resolve(X), "{\"x\":9}\n");
        refused(() -> GitManager.checkoutBranch(work, "broken"));
    }

    @Test
    void resetRestoreAndUndoAreRefused() throws Exception {
        ObjectId bad = commit(git, "bad", Map.of(PJ, BAD));
        ObjectId good = commit(git, "good", Map.of(PJ, GOOD));
        refused(() -> PageReset.reset(git, repo, false, bad.name(), PageReset.Mode.HARD, "t"));
        refused(() -> GitManager.restoreTree(work, bad.name()));
        refused(() -> PageCommit.revert(git, repo, good.name(), "t", "t@x"));
        refused(() -> DataDirRemoteSync.moveToRemote(git, "main", bad, true));
        // Undo of a hard reset puts the branch and the files back where they were: at the bad commit here.
        PageUndo.record(r, "reset", "p", "t", bad, good, null, List.of(), null, null, "hard");
        refused(() -> PageUndo.undo(git, repo, "p", null));
    }

    @Test
    void aCherryPickAndAStashAreRefusedAndTheStashKept() throws Exception {
        RevCommit bad = side("bad", Map.of(PJ, BAD));
        refused(() -> PageCommit.cherryPick(git, repo, bad.name(), "t", "t@x"));

        Files.writeString(work.resolve(PJ), BAD);
        PageStash.save(git, repo, false, "broken", "t", "t@x");
        String sha = git.stashList().call().iterator().next().name();
        refused(() -> PageStash.apply(git, repo, false, sha, true));
        assertThat(git.stashList().call()).hasSize(1);
    }

    /** Uncommitted, the file is the only good one there is: nothing may put the committed one back over it. */
    @Test
    void discardAndStashDoNotPutAnUnreadableCommittedFileBack() throws Exception {
        commit(git, "bad", Map.of(PJ, BAD));
        Files.writeString(work.resolve(PJ), GOOD);
        refused(() -> PageReset.discard(git, repo, List.of(PJ), "t"));
        refused(() -> PageStash.save(git, repo, false, "x", "t", "t@x"));
    }

    /** The open merge brought the good file in; going back would put the unreadable one on disk again. */
    @Test
    void abortDoesNotPutAnUnreadableCommittedFileBack() throws Exception {
        commit(git, "bad", Map.of(PJ, BAD));
        RevCommit theirs = side("theirs", Map.of(PJ, GOOD, X, "{\"x\":\"theirs\"}\n"));
        commit(git, "ours", Map.of(X, "{\"x\":\"ours\"}\n"));
        GitManager.mergeInTree(git, theirs, MergeCommand.FastForwardMode.FF, "m", true, null);
        assertThat(Files.readString(work.resolve(PJ))).isEqualTo(GOOD);
        refused(() -> PageMerge.abort(git, "t"));
    }

    @Test
    void aProjectWhoseOwnFileIsUnreadableTakesTheGoodVersionAndEverythingElse() throws Exception {
        commit(git, "bad", Map.of(PJ, BAD));
        RevCommit other = side("other", Map.of(X, "{\"x\":7}\n"));
        assertThat(GitManager.mergeInTree(git, other, MergeCommand.FastForwardMode.FF, "m", false, null)
                .getMergeStatus().isSuccessful()).as("a pull that does not touch the file").isTrue();
        RevCommit good = side("good", Map.of(PJ, GOOD));
        assertThat(GitManager.mergeInTree(git, good, MergeCommand.FastForwardMode.FF, "m", false, null)
                .getMergeStatus().isSuccessful()).isTrue();
        assertThat(Files.readString(work.resolve(PJ))).isEqualTo(GOOD);
    }

    /** A link: refused before the folder's copy is made, and a switch the Designer makes to a remote's branch. */
    @Test
    void aLinkAndASwitchToARemoteBranchAreRefused() throws Exception {
        TestDataDir.install(dir.resolve("data"));
        Path origin = dir.resolve("origin");
        try (Git o = Git.cloneRepository().setURI(work.toUri().toString()).setDirectory(origin.toFile()).call()) {
            o.checkout().setCreateBranch(true).setName("broken").call();
            commit(o, "broken", Map.of(PJ, BAD));
            git.remoteAdd().setName("origin").setUri(new org.eclipse.jgit.transport.URIish(origin.toUri().toString())).call();
            git.fetch().call();
            refused(() -> ProjectLink.checkoutOver(git, "p", "origin", "broken"));
            assertThat(dir.resolve("data/var")).doesNotExist();
            refused(() -> GitManager.checkoutBranch(work, "origin/broken"));
        }
    }

    /** The gateway repository: projects/&lt;name&gt;/project.json is one, deeper or elsewhere is not. */
    @Test
    void inTheGatewayRepositoryEveryProjectsFileCountsAndNoOther() throws Exception {
        Path data = dir.resolve("gw");
        Files.createDirectories(data.resolve("projects"));
        try (Git g = Git.init().setDirectory(data.toFile()).setInitialBranch("main").call()) {
            commit(g, "init", Map.of("projects/a/" + PJ, GOOD, "config/x.json", "{}"));
            ObjectId elsewhere = commit(g, "elsewhere", Map.of("config/" + PJ, BAD, "projects/a/sub/" + PJ, BAD, PJ, BAD));
            ObjectId bad = commit(g, "b", Map.of("projects/b/" + PJ, ""));
            g.reset().setMode(ResetCommand.ResetType.HARD).setRef("HEAD~2").call();
            ProjectFile.check(g.getRepository(), elsewhere);
            assertThatThrownBy(() -> ProjectFile.check(g.getRepository(), bad)).isInstanceOf(Refusal.class)
                    .hasMessageContaining("b's project.json").hasMessageContaining("projects/b/project.json")
                    .hasMessageContaining("it is empty");
        }
    }

    @Test
    void aReleaseAndACloneAreCheckedBeforeTheyAreInPlace() throws Exception {
        Path staged = dir.resolve("staged");
        Files.createDirectories(staged);
        Files.writeString(staged.resolve(PJ), BAD);
        assertThatThrownBy(() -> ProjectFile.checkFolder(staged, "shop", "the release zip"))
                .isInstanceOf(Refusal.class).hasMessageContaining("shop's project.json in the release zip");
        ObjectId bad = side("bad", Map.of(PJ, BAD));
        assertThatThrownBy(() -> ProjectFile.checkClone(r, bad, "shop"))
                .isInstanceOf(Refusal.class).hasMessageContaining("shop's project.json");
        Files.writeString(staged.resolve(PJ), GOOD);
        ProjectFile.checkFolder(staged, "shop", "the release zip");
    }
}

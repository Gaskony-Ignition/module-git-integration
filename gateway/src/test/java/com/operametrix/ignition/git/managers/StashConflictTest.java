package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A Designer branch switch in Separate applying the stash saved for the branch: merged first and
 * written only when nothing conflicts and none of its files was saved since the checkout, so a file
 * Ignition saved since stays, the stash is kept and the user is told so.
 */
class StashConflictTest {

    static final String X = "views/X/view.json";
    static final String Y = "views/Y/view.json";

    @TempDir
    Path dir;

    Git git;

    void write(String rel, String text) throws IOException {
        Path p = dir.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text);
    }

    String read(String rel) throws IOException {
        return Files.readString(dir.resolve(rel));
    }

    void commit(String msg) throws Exception {
        git.add().addFilepattern(".").call();
        git.commit().setMessage(msg).setAuthor("t", "t@x").setCommitter("t", "t@x").call();
    }

    void init() throws Exception {
        git = Git.init().setDirectory(dir.toFile()).call();
        write(X, "{\"x\":1}");
        write(Y, "{\"y\":1}");
        commit("init");
    }

    void stash() throws Exception {
        git.stashCreate().setIncludeUntracked(true)
                .setWorkingDirectoryMessage("auto-stash: " + git.getRepository().getBranch()).call();
    }

    @AfterEach
    void tearDown() {
        if (git != null) {
            git.close();
        }
    }

    @Test
    void aConflictingStashWritesNothingAndKeepsAFileSavedSinceTheCheckout() throws Exception {
        init();
        write(X, "{\"stashed\":1}");
        stash();
        write(X, "{\"x\":2}");
        commit("moved on");
        write(Y, "{\"saved\":1}");

        String note = GitManager.applyStash(git, git.getRepository().getBranch());

        assertThat(read(Y)).isEqualTo("{\"saved\":1}");
        assertThat(read(X)).isEqualTo("{\"x\":2}");
        assertThat(git.status().call().getConflicting()).isEmpty();
        assertThat(git.stashList().call()).hasSize(1);
        assertThat(note).isEqualTo(GitManager.stashNote(git.getRepository().getBranch(), git.stashList().call().iterator().next()))
                .contains("kept in the repository's stash as \"auto-stash: ");
    }

    /** Whatever the refusal, the note is the one fixed message: the branch route, nothing else. */
    @Test
    void theNoteIsTheOneBranchRouteWhateverTheRefusal() throws Exception {
        init();
        String base = git.getRepository().resolve("HEAD").getName();
        String branch = git.getRepository().getBranch();
        write(X, "{\"stashed\":1}");
        stash();
        org.eclipse.jgit.revwalk.RevCommit saved = git.stashList().call().iterator().next();
        write(X, "{\"x\":2}");
        commit("moved on");

        String conflict = GitManager.applyStash(git, branch);

        assertThat(conflict).isEqualTo(GitManager.stashNote(branch, saved))
                .contains("pick commit " + base.substring(0, 7) + ", Actions › Create branch here…")
                .contains("switch this project to that branch")
                .contains("apply the stash from the sidebar (Actions › Pop)")
                .contains("If History does not list that commit, run git stash branch <name> "
                        + saved.getName().substring(0, 7) + " in the project folder")
                .doesNotContain("conflicts with")
                .doesNotContain("discard");

        // A different refusal (a file saved over one it holds) gives the same note.
        git.reset().setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD).setRef(base).call();
        write(X, "{\"saved\":1}");
        assertThat(GitManager.applyStash(git, branch)).isEqualTo(conflict);
        assertThat(read(X)).isEqualTo("{\"saved\":1}");
    }

    /**
     * The conflict note's route, followed step by step: a branch at the commit the stash was saved
     * on, a Designer switch to it, and the page's Pop there, which writes the stashed edit and takes
     * the stash off the list, so no later switch tries it again.
     */
    @Test
    void theConflictRouteWorks() throws Exception {
        init();
        String base = git.getRepository().resolve("HEAD").getName();
        write(X, "{\"stashed\":1}");
        stash();
        org.eclipse.jgit.revwalk.RevCommit saved = git.stashList().call().iterator().next();
        write(X, "{\"x\":2}");
        commit("moved on");
        assertThat(GitManager.applyStash(git, git.getRepository().getBranch())).contains("pick commit");

        // History › commit › Actions › Create branch here…
        RefCreate.branch(git, "rescue", base);
        // The Designer's switch to it.
        assertThat(GitManager.checkoutBranch(dir, "rescue")).isEmpty();
        // History sidebar › the stash › Actions › Pop.
        PageStash.apply(git, new RepoLocator.Repo(dir, ""), false, saved.getName(), true);

        assertThat(git.stashList().call()).isEmpty();
        assertThat(git.getRepository().getBranch()).isEqualTo("rescue");
        assertThat(read(X)).isEqualTo("{\"stashed\":1}");
    }

    @Test
    void aFileTheStashHoldsSavedSinceTheCheckoutIsKeptAndTheStashIsKept() throws Exception {
        init();
        write(X, "{\"stashed\":1}");
        stash();
        write(X, "{\"saved\":1}");

        String note = GitManager.applyStash(git, git.getRepository().getBranch());

        assertThat(read(X)).isEqualTo("{\"saved\":1}");
        assertThat(git.stashList().call()).hasSize(1);
        assertThat(note).isEqualTo(GitManager.stashNote(git.getRepository().getBranch(), git.stashList().call().iterator().next()))
                .contains("Create branch here");
    }

    /**
     * An untracked file the stash holds that the branch now has committed: Apply here is refused
     * every time (the file exists again); the note's branch route is followed and applies.
     */
    @Test
    void anUntrackedFileTheBranchNowTracksGetsTheBranchRouteWhichWorks() throws Exception {
        init();
        String base = git.getRepository().resolve("HEAD").getName();
        String loose = "views/U/view.json";
        write(loose, "{\"u\":1}");
        stash();
        org.eclipse.jgit.revwalk.RevCommit saved = git.stashList().call().iterator().next();
        write(loose, "{\"u\":2}");
        commit("U committed");

        String note = GitManager.applyStash(git, git.getRepository().getBranch());

        assertThat(read(loose)).isEqualTo("{\"u\":2}");
        assertThat(git.stashList().call()).hasSize(1);
        assertThat(note).isEqualTo(GitManager.stashNote(git.getRepository().getBranch(), saved))
                .contains("pick commit " + base.substring(0, 7) + ", Actions › Create branch here…");

        RefCreate.branch(git, "rescue", base);
        assertThat(GitManager.checkoutBranch(dir, "rescue")).isEmpty();
        PageStash.apply(git, new RepoLocator.Repo(dir, ""), false, saved.getName(), true);

        assertThat(git.stashList().call()).isEmpty();
        assertThat(git.getRepository().getBranch()).isEqualTo("rescue");
        assertThat(read(loose)).isEqualTo("{\"u\":1}");
    }

    @Test
    void aFileTheStashHoldsSavedSinceTheCheckoutIsKeptWhenAnotherOfItsFilesConflicts() throws Exception {
        init();
        write(X, "{\"stashed\":1}");
        write(Y, "{\"stashed\":1}");
        stash();
        write(Y, "{\"y\":2}");
        commit("moved on");
        write(X, "{\"saved\":1}");

        String note = GitManager.applyStash(git, git.getRepository().getBranch());

        assertThat(read(X)).isEqualTo("{\"saved\":1}");
        assertThat(read(Y)).isEqualTo("{\"y\":2}");
        assertThat(git.status().call().getConflicting()).isEmpty();
        assertThat(git.stashList().call()).hasSize(1);
        assertThat(note).isEqualTo(GitManager.stashNote(git.getRepository().getBranch(), git.stashList().call().iterator().next()));
    }

    @Test
    void aStashWithADeletedAnAddedAndAnUntrackedFileAppliesEachAndKeepsAFileSavedSince() throws Exception {
        init();
        String added = "views/A/view.json";
        String loose = "views/U/view.json";
        Files.delete(dir.resolve(Y));
        write(added, "{\"a\":1}");
        git.add().addFilepattern(added).call();
        write(loose, "{\"u\":1}");
        stash();
        assertThat(dir.resolve(Y)).exists();
        assertThat(dir.resolve(added)).doesNotExist();
        assertThat(dir.resolve(loose)).doesNotExist();
        write(X, "{\"saved\":1}");

        String note = GitManager.applyStash(git, git.getRepository().getBranch());

        assertThat(read(X)).isEqualTo("{\"saved\":1}");
        assertThat(dir.resolve(Y)).doesNotExist();
        assertThat(read(added)).isEqualTo("{\"a\":1}");
        assertThat(read(loose)).isEqualTo("{\"u\":1}");
        assertThat(git.stashList().call()).isEmpty();
        assertThat(note).isEmpty();
    }
}

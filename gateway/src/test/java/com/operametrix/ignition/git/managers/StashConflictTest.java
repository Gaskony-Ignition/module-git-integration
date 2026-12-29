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
        assertThat(note).contains("conflicts with").contains("kept in the repository's stash as \"auto-stash: ");
    }

    /** A conflict is refused on every try, so its note offers no "once committed" and names a route. */
    @Test
    void aConflictingStashNamesTheBranchRouteNotCommitOrDiscard() throws Exception {
        init();
        String base = git.getRepository().resolve("HEAD").getName();
        String branch = git.getRepository().getBranch();
        write(X, "{\"stashed\":1}");
        stash();
        write(X, "{\"x\":2}");
        commit("moved on");

        String note = GitManager.applyStash(git, branch);

        assertThat(note).contains("applying it here is refused every time")
                .contains("pick commit " + base.substring(0, 7) + ", Actions › Create branch here…")
                .contains("switch this project to that branch")
                .contains("apply the stash from the sidebar (Actions › Apply)")
                .doesNotContain("committed or discarded")
                .doesNotContain("Nothing on disk was changed");
    }

    /** The commit the stash was saved on is gone from every branch: no route through History is offered. */
    @Test
    void aConflictingStashWhoseCommitLeftEveryBranchSaysSo() throws Exception {
        init();
        String branch = git.getRepository().getBranch();
        write(X, "{\"stashed\":1}");
        stash();
        // The branch rewritten under it: a new root, so the saved-on commit is on no branch.
        git.checkout().setOrphan(true).setName("tmp").call();
        write(X, "{\"x\":9}");
        commit("rewritten");
        git.branchCreate().setName(branch).setForce(true).call();
        git.checkout().setName(branch).call();
        git.branchDelete().setBranchNames("tmp").setForce(true).call();

        String note = GitManager.applyStash(git, branch);

        assertThat(note).contains("is no longer on any branch, so it cannot be applied from here")
                .doesNotContain("Create branch here")
                .doesNotContain("committed or discarded");
    }

    /**
     * The conflict note's route, followed step by step: a branch at the commit the stash was saved
     * on, a Designer switch to it, and the page's Apply there, which writes the stashed edit.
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
        // History sidebar › the stash › Actions › Apply.
        PageStash.apply(git, new RepoLocator.Repo(dir, ""), false, saved.getName(), false);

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
        assertThat(note).contains("would overwrite 1 uncommitted change(s) (first: " + X + ")")
                .contains("kept in the repository's stash")
                .contains("Once the files it names are committed or discarded, apply it from the Versioning"
                        + " page's History tab: the stash in the sidebar › Actions › Apply.")
                .doesNotContain("Create branch here")
                .doesNotContain("Nothing on disk was changed");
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
        assertThat(note).contains("kept in the repository's stash");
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

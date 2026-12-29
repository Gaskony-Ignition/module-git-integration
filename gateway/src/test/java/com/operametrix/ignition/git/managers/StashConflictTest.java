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
    void aConflictingStashPutsBackOnlyItsFilesAndKeepsAFileSavedSinceTheCheckout() throws Exception {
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
                .contains("kept in the repository's stash");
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

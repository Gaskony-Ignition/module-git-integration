package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.StashApplyCommand;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A Designer branch switch in Separate whose saved stash no longer applies: only the stash's files
 * go back, so a file Ignition saved since the checkout stays, and the stash is kept.
 */
class StashConflictTest {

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

    @AfterEach
    void tearDown() {
        if (git != null) {
            git.close();
        }
    }

    @Test
    void aConflictingStashPutsBackOnlyItsFilesAndKeepsAFileSavedSinceTheCheckout() throws Exception {
        String x = "views/X/view.json";
        String y = "views/Y/view.json";
        git = Git.init().setDirectory(dir.toFile()).call();
        write(x, "{\"x\":1}");
        write(y, "{\"y\":1}");
        commit("init");
        write(x, "{\"stashed\":1}");
        git.stashCreate().setWorkingDirectoryMessage("auto-stash: " + git.getRepository().getBranch()).call();
        write(x, "{\"x\":2}");
        commit("moved on");
        String branch = git.getRepository().getBranch();
        Git saving = new Git(git.getRepository()) {
            @Override
            public StashApplyCommand stashApply() {
                try {
                    write(y, "{\"saved\":1}");
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                return super.stashApply();
            }
        };

        GitManager.applyStash(saving, branch);

        assertThat(read(y)).isEqualTo("{\"saved\":1}");
        assertThat(read(x)).isEqualTo("{\"x\":2}");
        assertThat(git.status().call().getConflicting()).isEmpty();
        assertThat(git.stashList().call()).hasSize(1);
    }
}

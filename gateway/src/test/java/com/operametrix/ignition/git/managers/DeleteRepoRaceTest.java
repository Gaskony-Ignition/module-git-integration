package com.operametrix.ignition.git.managers;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Delete versioning while git's background clean-up works in the same {@code .git}: it makes and removes
 * {@code gc.log.lock} there. A file gone before the delete reached it stopped the delete part way.
 */
class DeleteRepoRaceTest {

    @TempDir
    Path dir;

    @Test
    void aFileThatComesAndGoesMeanwhileDoesNotStopTheDelete() throws Exception {
        for (int round = 0; round < 30; round++) {
            Path git = Files.createDirectories(dir.resolve("r" + round).resolve(".git"));
            for (int i = 0; i < 40; i++) {
                Files.writeString(Files.createDirectories(git.resolve("objects/" + i)).resolve("o"), "x");
            }
            AtomicBoolean stop = new AtomicBoolean();
            Thread gc = new Thread(() -> {
                Path lock = git.resolve("gc.log.lock");
                while (!stop.get()) {
                    try {
                        Files.createFile(lock);
                        Files.deleteIfExists(lock);
                    } catch (IOException e) {
                        // The folder is gone, or the delete took the file first.
                    }
                }
            });
            gc.start();
            try {
                DataDirGitManager.deleteRecursively(git);
            } finally {
                stop.set(true);
                gc.join();
            }
            assertThat(git).as("round " + round).doesNotExist();
        }
    }

    /** The copy a link, a release and a Pull with no commit yet keep of the project folder first: the same clean-up. */
    @Test
    void aFileThatComesAndGoesMeanwhileDoesNotStopTheCopy() throws Exception {
        Path git = Files.createDirectories(dir.resolve("p").resolve(".git"));
        for (int i = 0; i < 40; i++) {
            Files.writeString(Files.createDirectories(git.resolve("objects/" + i)).resolve("o"), "x" + i);
        }
        AtomicBoolean stop = new AtomicBoolean();
        Thread gc = new Thread(() -> {
            for (int n = 0; !stop.get(); n = (n + 1) % 40) {
                Path lock = git.resolve("objects/" + n + "/gc.lock");
                try {
                    Files.createFile(lock);
                    Files.deleteIfExists(lock);
                } catch (IOException e) {
                    // Nothing else writes here.
                }
            }
        });
        gc.start();
        try {
            for (int round = 0; round < 200; round++) {
                Path copy = dir.resolve("copy" + round);
                ProjectBackup.copyTree(dir.resolve("p"), copy);
                for (int i = 0; i < 40; i++) {
                    assertThat(copy.resolve(".git/objects/" + i + "/o")).hasContent("x" + i);
                }
            }
        } finally {
            stop.set(true);
            gc.join();
        }
    }
}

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
}

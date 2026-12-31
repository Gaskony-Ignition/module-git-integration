package com.operametrix.ignition.git.managers;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;

/** At shutdown {@link GitManager#awaitWriters} waits for what is writing a repository, but not for ever. */
class AwaitWritersTest {

    @TempDir
    Path dir;

    @Test
    void aRunningWriterOfAProjectsRepositoryIsWaitedForAndOneThatNeverEndsIsNot() throws Exception {
        Object lock = GitManager.lockFor(new RepoLocator.Repo(dir, ""));
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch end = new CountDownLatch(1);
        Thread writer = new Thread(() -> {
            synchronized (lock) {
                writing.countDown();
                try {
                    end.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        writer.start();
        writing.await();

        assertThat(GitManager.awaitWriters(200)).as("still writing").isFalse();
        end.countDown();
        assertThat(GitManager.awaitWriters(10_000)).as("ended").isTrue();
        writer.join();
    }
}

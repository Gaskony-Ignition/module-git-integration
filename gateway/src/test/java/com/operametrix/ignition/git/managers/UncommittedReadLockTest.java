package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The commit panel's list read and a Designer branch switch take turns on the tree lock, so a read
 * never lands between the switch's stash, checkout and apply. The repository's writers' lock
 * ({@link GitManager#lockFor}), which some writers hold across network work, does not hold the read.
 */
class UncommittedReadLockTest {

    @TempDir
    Path tmp;

    Git git;
    RepoLocator.Repo repo;

    @BeforeEach
    void setUp() throws Exception {
        git = Git.init().setDirectory(tmp.toFile()).setInitialBranch("main").call();
        Files.writeString(tmp.resolve("a.txt"), "a\n");
        git.add().addFilepattern(".").call();
        git.commit().setMessage("base").setAuthor("t", "t@example.com").setCommitter("t", "t@example.com").call();
        git.branchCreate().setName("other").call();
        repo = new RepoLocator.Repo(tmp, "");
    }

    @AfterEach
    void tearDown() {
        git.close();
    }

    /** Runs {@code work} on another thread while this test holds {@code lock}; it must wait for it. */
    private <T> T waitsFor(Object lock, java.util.concurrent.Callable<T> work) throws Exception {
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            synchronized (lock) {
                held.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        holder.start();
        assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();
        CompletableFuture<T> f = CompletableFuture.supplyAsync(() -> {
            try {
                return work.call();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        Thread.sleep(300);
        boolean waited = !f.isDone();
        release.countDown();
        holder.join(5000);
        T out = f.get(10, TimeUnit.SECONDS);
        assertThat(waited).as("ran while the lock was held").isTrue();
        return out;
    }

    @Test
    void theListReadWaitsForTheTreeLock() throws Exception {
        Files.writeString(tmp.resolve("b.txt"), "b\n");
        PageCommit.Listing l = waitsFor(GitManager.treeLockFor(tmp), () -> PageCommit.uncommitted(repo));
        assertThat(l.changes()).extracting(PageCommit.Change::path).containsExactly("b.txt");
        assertThat(l.head()).isNotNull();
    }

    @Test
    void aBranchSwitchWaitsForTheTreeLock() throws Exception {
        boolean switched = waitsFor(GitManager.treeLockFor(tmp), () -> GitManager.checkoutBranch(tmp, "other"));
        assertThat(switched).isTrue();
        assertThat(git.getRepository().getBranch()).isEqualTo("other");
    }

    @Test
    void theListReadDoesNotWaitForTheWritersLock() throws Exception {
        Files.writeString(tmp.resolve("b.txt"), "b\n");
        Object writers = GitManager.lockFor(repo);
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            synchronized (writers) {
                held.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        holder.start();
        try {
            assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();
            PageCommit.Listing l = CompletableFuture.supplyAsync(() -> {
                try {
                    return PageCommit.uncommitted(repo);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }).get(5, TimeUnit.SECONDS);
            assertThat(l.changes()).extracting(PageCommit.Change::path).containsExactly("b.txt");
        } finally {
            release.countDown();
            holder.join(5000);
        }
    }
}

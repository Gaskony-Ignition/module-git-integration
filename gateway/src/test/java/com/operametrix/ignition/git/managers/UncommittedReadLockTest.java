package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The commit panel's list read and the local working-tree steps of a branch switch, a page reset
 * and the like take turns on the tree lock, so a read never lands between a step writing files and
 * moving HEAD. The writers' locks, which some writers hold across network work, do not hold the
 * read: neither a Separate repository's nor the gateway repository's ({@code DataDirGitManager.lock}).
 */
class UncommittedReadLockTest {

    @TempDir
    Path tmp;

    Git git;
    RepoLocator.Repo repo;
    RevCommit base;

    @BeforeEach
    void setUp() throws Exception {
        git = Git.init().setDirectory(tmp.toFile()).setInitialBranch("main").call();
        Files.createDirectories(tmp.resolve("config"));
        Files.writeString(tmp.resolve("a.txt"), "a\n");
        Files.writeString(tmp.resolve("config/c.txt"), "c\n");
        git.add().addFilepattern(".").call();
        base = git.commit().setMessage("base").setAuthor("t", "t@example.com").setCommitter("t", "t@example.com").call();
        git.branchCreate().setName("other").call();
        repo = new RepoLocator.Repo(tmp, "");
    }

    @AfterEach
    void tearDown() {
        git.close();
    }

    private Object tree() {
        return GitManager.treeLockFor(tmp);
    }

    @Test
    void theListReadWaitsForTheTreeLock() throws Exception {
        Files.writeString(tmp.resolve("b.txt"), "b\n");
        LockProbe.Outcome<PageCommit.Listing> o = LockProbe.run(tree(), () -> PageCommit.uncommitted(repo));
        assertThat(o.blocked()).as("waited for the tree lock").isTrue();
        assertThat(o.value().changes()).extracting(PageCommit.Change::path).containsExactly("b.txt");
        assertThat(o.value().head()).isNotNull();
    }

    @Test
    void theListReadDoesNotWaitForASeparateRepositorysWritersLock() throws Exception {
        Files.writeString(tmp.resolve("b.txt"), "b\n");
        assertThat(repo.scoped()).isFalse();
        LockProbe.Outcome<PageCommit.Listing> o = LockProbe.run(GitManager.lockFor(repo),
                () -> PageCommit.uncommitted(repo));
        assertThat(o.blocked()).isFalse();
        assertThat(o.finishedWhileHeld()).isTrue();
        assertThat(o.value().changes()).extracting(PageCommit.Change::path).containsExactly("b.txt");
    }

    @Test
    void theListReadDoesNotWaitForTheGatewayRepositorysLock() throws Exception {
        Files.writeString(tmp.resolve("config/d.txt"), "d\n");
        RepoLocator.Repo scoped = new RepoLocator.Repo(tmp, "config/");
        assertThat(scoped.scoped()).isTrue();
        assertThat(GitManager.lockFor(scoped)).isSameAs(DataDirGitManager.lock());
        LockProbe.Outcome<PageCommit.Listing> o = LockProbe.run(DataDirGitManager.lock(),
                () -> PageCommit.uncommitted(scoped));
        assertThat(o.blocked()).isFalse();
        assertThat(o.finishedWhileHeld()).isTrue();
        assertThat(o.value().changes()).extracting(PageCommit.Change::path).containsExactly("d.txt");
    }

    @Test
    void aDesignerBranchSwitchWaitsForTheTreeLock() throws Exception {
        LockProbe.Outcome<Boolean> o = LockProbe.run(tree(), () -> GitManager.checkoutBranch(tmp, "other"));
        assertThat(o.blocked()).isTrue();
        assertThat(o.value()).isTrue();
        assertThat(git.getRepository().getBranch()).isEqualTo("other");
    }

    @Test
    void thePagesBranchSwitchWaitsForTheTreeLock() throws Exception {
        LockProbe.Outcome<BranchSwitch.Result> o = LockProbe.run(tree(),
                () -> BranchSwitch.switchTo(git, "other", null, "", false, BranchSwitchTest.DIRTY, null));
        assertThat(o.blocked()).isTrue();
        assertThat(o.value().ok()).isTrue();
        assertThat(git.getRepository().getBranch()).isEqualTo("other");
    }

    @Test
    void aPageResetWaitsForTheTreeLock() throws Exception {
        Files.writeString(tmp.resolve("a.txt"), "a2\n");
        git.add().addFilepattern(".").call();
        git.commit().setMessage("second").setAuthor("t", "t@example.com").setCommitter("t", "t@example.com").call();
        LockProbe.Outcome<PageReset.Result> o = LockProbe.run(tree(),
                () -> PageReset.reset(git, repo, false, base.name(), PageReset.Mode.HARD, "t"));
        assertThat(o.blocked()).isTrue();
        assertThat(git.getRepository().resolve("HEAD")).isEqualTo(base.getId());
        assertThat(Files.readString(tmp.resolve("a.txt"))).isEqualTo("a\n");
    }
}

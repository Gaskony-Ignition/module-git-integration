package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.transport.RefSpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** The interactive Fetch's refspec: a branch made on the remote appears, one deleted there goes. */
class FetchAllBranchesTest {

    @TempDir
    Path tmp;

    Git remote;
    Git work;
    Git other;

    @BeforeEach
    void setUp() throws Exception {
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setDirectory(bare.toFile()).setInitialBranch("main").call().close();
        Path seed = tmp.resolve("seed");
        try (Git s = Git.cloneRepository().setURI(bare.toUri().toString()).setDirectory(seed.toFile()).call()) {
            Files.writeString(seed.resolve("a.txt"), "one");
            s.add().addFilepattern(".").call();
            s.commit().setMessage("one").setAuthor("t", "t@example.com").setCommitter("t", "t@example.com").call();
            s.branchRename().setNewName("main").call();
            s.push().setRemote("origin").setRefSpecs(new RefSpec("main")).call();
        }
        remote = Git.open(bare.toFile());
        work = Git.cloneRepository().setURI(bare.toUri().toString()).setDirectory(tmp.resolve("work").toFile())
                .setBranch("main").call();
        other = Git.cloneRepository().setURI(bare.toUri().toString()).setDirectory(tmp.resolve("other").toFile())
                .setBranch("main").call();
    }

    @AfterEach
    void tearDown() {
        other.close();
        work.close();
        remote.close();
    }

    private void fetchAll() throws Exception {
        work.fetch().setRemote("origin").setRemoveDeletedRefs(true)
                .setRefSpecs(new RefSpec(DataDirGitManager.FETCH_ALL)).call();
    }

    @Test
    void branchCreatedOnTheRemoteAppearsAndDeletedOneGoes() throws Exception {
        other.checkout().setCreateBranch(true).setName("feature/new").call();
        other.push().setRemote("origin").setRefSpecs(new RefSpec("feature/new:feature/new")).call();
        assertThat(work.getRepository().resolve("refs/remotes/origin/feature/new")).isNull();

        fetchAll();
        assertThat(work.getRepository().resolve("refs/remotes/origin/feature/new")).isNotNull();
        assertThat(work.getRepository().resolve("refs/remotes/origin/main")).isNotNull();

        remote.branchDelete().setBranchNames("feature/new").setForce(true).call();
        fetchAll();
        assertThat(work.getRepository().resolve("refs/remotes/origin/feature/new")).isNull();
        assertThat(work.getRepository().resolve("refs/remotes/origin/main")).isNotNull();
    }
}

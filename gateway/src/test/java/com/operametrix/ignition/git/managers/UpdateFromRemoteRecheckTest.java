package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.transport.RefSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Update from remote checks for uncommitted changes, fetches, then hard-resets the gateway
 * repository to the remote tip ({@link DataDirGitManager#moveToRemote}). A file Ignition saves
 * while the fetch is on the network is caught by the check repeated just before the reset: the
 * save stays and the branch does not move.
 */
class UpdateFromRemoteRecheckTest {

    @TempDir
    Path dir;

    @Test
    void aFileSavedDuringTheFetchRefusesTheResetAndStays() throws Exception {
        Path origin = dir.resolve("origin");
        Path data = dir.resolve("data");
        String file = "config/resources/core/a/config.json";
        try (Git o = Git.init().setDirectory(origin.toFile()).setInitialBranch("main").call()) {
            Files.createDirectories(origin.resolve(file).getParent());
            Files.writeString(origin.resolve(file), "{\"a\":1}");
            o.add().addFilepattern(".").call();
            o.commit().setMessage("init").setAuthor("t", "t@x").setCommitter("t", "t@x").call();
            try (Git git = Git.cloneRepository().setURI(origin.toUri().toString()).setDirectory(data.toFile())
                    .call()) {
                Files.writeString(origin.resolve(file), "{\"a\":2}");
                o.add().addFilepattern(".").call();
                o.commit().setMessage("two").setAuthor("t", "t@x").setCommitter("t", "t@x").call();
                ObjectId before = git.getRepository().resolve("HEAD");

                // As updateFromRemote: the check, then the fetch, during which Ignition saves the file.
                DataDirGitManager.refuseUncommittedForReset(git);
                git.fetch().setRemote("origin")
                        .setRefSpecs(new RefSpec("+refs/heads/main:refs/remotes/origin/main"))
                        .setTransportConfigCallback(t -> {
                            try {
                                Files.writeString(data.resolve(file), "{\"saved\":1}");
                            } catch (java.io.IOException e) {
                                throw new java.io.UncheckedIOException(e);
                            }
                        })
                        .call();
                ObjectId remoteId = git.getRepository().resolve("refs/remotes/origin/main");

                Throwable refused = org.assertj.core.api.Assertions.catchThrowable(
                        () -> DataDirGitManager.moveToRemote(git, "main", remoteId, false));

                assertThat(Files.readString(data.resolve(file))).isEqualTo("{\"saved\":1}");
                assertThat(git.getRepository().resolve("HEAD")).isEqualTo(before);
                assertThat(refused).isInstanceOf(RuntimeException.class)
                        .hasMessageContaining("Update from remote would discard 1 uncommitted change(s)")
                        .hasMessageContaining(file);
            }
        }
    }

    /**
     * The recheck runs inside the tree lock, immediately before the reset: a file Ignition saves
     * while the move waits for that lock is caught, the reset is refused and the save stays.
     */
    @Test
    void aFileSavedWhileTheTreeLockIsAwaitedIsRefusedNotLost() throws Exception {
        Path origin = dir.resolve("origin");
        Path data = dir.resolve("data");
        String file = "config/resources/core/a/config.json";
        try (Git o = Git.init().setDirectory(origin.toFile()).setInitialBranch("main").call()) {
            Files.createDirectories(origin.resolve(file).getParent());
            Files.writeString(origin.resolve(file), "{\"a\":1}");
            o.add().addFilepattern(".").call();
            o.commit().setMessage("init").setAuthor("t", "t@x").setCommitter("t", "t@x").call();
            try (Git git = Git.cloneRepository().setURI(origin.toUri().toString()).setDirectory(data.toFile())
                    .call()) {
                Files.writeString(origin.resolve(file), "{\"a\":2}");
                o.add().addFilepattern(".").call();
                ObjectId tip = o.commit().setMessage("two").setAuthor("t", "t@x").setCommitter("t", "t@x").call();
                git.fetch().setRemote("origin")
                        .setRefSpecs(new RefSpec("+refs/heads/main:refs/remotes/origin/main")).call();
                ObjectId before = git.getRepository().resolve("HEAD");

                // Nothing is uncommitted when the move starts; Ignition saves while it waits for the lock.
                LockProbe.Outcome<Throwable> o2 = LockProbe.run(GitManager.treeLockFor(data),
                        () -> org.assertj.core.api.Assertions.catchThrowable(
                                () -> DataDirGitManager.moveToRemote(git, "main", tip, false)),
                        () -> Files.writeString(data.resolve(file), "{\"saved\":1}"));

                assertThat(o2.blocked()).as("the move waited on the tree lock").isTrue();
                assertThat(Files.readString(data.resolve(file))).as("the file saved while the lock was awaited")
                        .isEqualTo("{\"saved\":1}");
                assertThat(git.getRepository().resolve("HEAD")).isEqualTo(before);
                assertThat(o2.value()).as("the reset is refused").isNotNull()
                        .hasMessageContaining("Update from remote would discard 1 uncommitted change(s)")
                        .hasMessageContaining(file);
            }
        }
    }

    @Test
    void withNothingSavedTheResetMovesToTheRemoteTip() throws Exception {
        Path origin = dir.resolve("origin");
        Path data = dir.resolve("data");
        String file = "config/resources/core/a/config.json";
        try (Git o = Git.init().setDirectory(origin.toFile()).setInitialBranch("main").call()) {
            Files.createDirectories(origin.resolve(file).getParent());
            Files.writeString(origin.resolve(file), "{\"a\":1}");
            o.add().addFilepattern(".").call();
            o.commit().setMessage("init").setAuthor("t", "t@x").setCommitter("t", "t@x").call();
            try (Git git = Git.cloneRepository().setURI(origin.toUri().toString()).setDirectory(data.toFile())
                    .call()) {
                Files.writeString(origin.resolve(file), "{\"a\":2}");
                o.add().addFilepattern(".").call();
                ObjectId tip = o.commit().setMessage("two").setAuthor("t", "t@x").setCommitter("t", "t@x").call();
                git.fetch().setRemote("origin")
                        .setRefSpecs(new RefSpec("+refs/heads/main:refs/remotes/origin/main")).call();

                DataDirGitManager.moveToRemote(git, "main", tip, false);

                assertThat(git.getRepository().resolve("HEAD")).isEqualTo(tip);
                assertThat(Files.readString(data.resolve(file))).isEqualTo("{\"a\":2}");
            }
        }
    }

    /**
     * A repository just created over a restored gateway (no HEAD, every file untracked): the remote's
     * files are laid over it, and what it had is kept first in a backup with no parent.
     */
    @Test
    void aFreshRepositoryTakesTheRemotesFilesAndKeepsItsOwnInABackupWithNoParent() throws Exception {
        Path origin = dir.resolve("origin");
        Path data = dir.resolve("data");
        String file = "config/resources/core/a/config.json";
        String mine = "config/resources/core/mine/config.json";
        try (Git o = Git.init().setDirectory(origin.toFile()).setInitialBranch("main").call()) {
            Files.createDirectories(origin.resolve(file).getParent());
            Files.writeString(origin.resolve(file), "{\"a\":1}");
            o.add().addFilepattern(".").call();
            ObjectId tip = o.commit().setMessage("init").setAuthor("t", "t@x").setCommitter("t", "t@x").call();
            for (String f : java.util.List.of(file, mine)) {
                Files.createDirectories(data.resolve(f).getParent());
                Files.writeString(data.resolve(f), "{\"restored\":1}");
            }
            try (Git git = Git.init().setDirectory(data.toFile()).setInitialBranch("main").call()) {
                git.remoteAdd().setName("origin")
                        .setUri(new org.eclipse.jgit.transport.URIish(origin.toUri().toString())).call();
                git.fetch().setRemote("origin")
                        .setRefSpecs(new RefSpec("+refs/heads/main:refs/remotes/origin/main")).call();
                TestDataDir.install(data);
                try {
                    DataDirGitManager.moveToRemote(git, "main", tip, true);
                } finally {
                    TestDataDir.clear();
                }

                org.eclipse.jgit.lib.Repository r = git.getRepository();
                assertThat(r.resolve("HEAD")).isEqualTo(tip);
                assertThat(r.getBranch()).isEqualTo("main");
                assertThat(Files.readString(data.resolve(file))).isEqualTo("{\"a\":1}");
                java.util.List<org.eclipse.jgit.lib.Ref> backups =
                        r.getRefDatabase().getRefsByPrefix(PageReset.BACKUP_PREFIX);
                assertThat(backups).hasSize(1);
                assertThat(backups.get(0).getName()).endsWith("-update-from-remote");
                try (org.eclipse.jgit.revwalk.RevWalk w = new org.eclipse.jgit.revwalk.RevWalk(r)) {
                    org.eclipse.jgit.revwalk.RevCommit b = w.parseCommit(backups.get(0).getObjectId());
                    assertThat(b.getParentCount()).isZero();
                    for (String f : java.util.List.of(file, mine)) {
                        try (org.eclipse.jgit.treewalk.TreeWalk t =
                                     org.eclipse.jgit.treewalk.TreeWalk.forPath(r, f, b.getTree())) {
                            assertThat(t).as(f + " in the backup").isNotNull();
                            assertThat(new String(r.open(t.getObjectId(0)).getBytes(),
                                    java.nio.charset.StandardCharsets.UTF_8)).isEqualTo("{\"restored\":1}");
                        }
                    }
                }
            }
        }
    }

    /**
     * Every update writes a backup inside the tree lock immediately before the reset, on top of the
     * HEAD it leaves: a file saved after the recheck is in it, though the reset overwrites it.
     */
    @Test
    void aFileSavedAfterTheRecheckIsKeptInTheBackupWrittenBeforeTheReset() throws Exception {
        Path origin = dir.resolve("origin");
        Path data = dir.resolve("data");
        String file = "config/resources/core/a/config.json";
        try (Git o = Git.init().setDirectory(origin.toFile()).setInitialBranch("main").call()) {
            Files.createDirectories(origin.resolve(file).getParent());
            Files.writeString(origin.resolve(file), "{\"a\":1}");
            o.add().addFilepattern(".").call();
            o.commit().setMessage("init").setAuthor("t", "t@x").setCommitter("t", "t@x").call();
            try (Git git = Git.cloneRepository().setURI(origin.toUri().toString()).setDirectory(data.toFile())
                    .call()) {
                Files.writeString(origin.resolve(file), "{\"a\":2}");
                o.add().addFilepattern(".").call();
                ObjectId tip = o.commit().setMessage("two").setAuthor("t", "t@x").setCommitter("t", "t@x").call();
                git.fetch().setRemote("origin")
                        .setRefSpecs(new RefSpec("+refs/heads/main:refs/remotes/origin/main")).call();
                ObjectId before = git.getRepository().resolve("HEAD");
                TestDataDir.install(data);
                DataDirGitManager.beforeUpdateBackup = () -> {
                    try {
                        Files.writeString(data.resolve(file), "{\"saved\":1}");
                    } catch (java.io.IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                };
                try {
                    DataDirGitManager.moveToRemote(git, "main", tip, false);
                } finally {
                    DataDirGitManager.beforeUpdateBackup = () -> {
                    };
                    TestDataDir.clear();
                }

                assertThat(git.getRepository().resolve("HEAD")).isEqualTo(tip);
                java.util.List<org.eclipse.jgit.lib.Ref> backups =
                        git.getRepository().getRefDatabase().getRefsByPrefix(PageReset.BACKUP_PREFIX);
                assertThat(backups).hasSize(1);
                assertThat(backups.get(0).getName()).endsWith("-update-from-remote");
                try (org.eclipse.jgit.revwalk.RevWalk w = new org.eclipse.jgit.revwalk.RevWalk(git.getRepository())) {
                    org.eclipse.jgit.revwalk.RevCommit b = w.parseCommit(backups.get(0).getObjectId());
                    assertThat(b.getParent(0).getId()).isEqualTo(before);
                    try (org.eclipse.jgit.treewalk.TreeWalk t =
                                 org.eclipse.jgit.treewalk.TreeWalk.forPath(git.getRepository(), file, b.getTree())) {
                        assertThat(new String(git.getRepository().open(t.getObjectId(0)).getBytes(),
                                java.nio.charset.StandardCharsets.UTF_8)).isEqualTo("{\"saved\":1}");
                    }
                }
            }
        }
    }
}

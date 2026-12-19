package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.StoredConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** Repositories from earlier versions get TLS checks back, no symlinks and no URL passwords. */
class RepoHardeningTest {

    @TempDir
    Path dir;

    @Test
    void anOldRepositoryIsHardenedOnce() throws Exception {
        try (Git git = Git.init().setDirectory(dir.toFile()).call()) {
            StoredConfig c = git.getRepository().getConfig();
            c.setBoolean("http", null, "sslVerify", false);
            c.setString("remote", "origin", "url", "https://me:hunter2@github.com/o/r.git");
            c.setString("remote", "backup", "url", "git@github.com:o/r.git");
            c.save();

            assertThat(RepoHardening.harden(git.getRepository())).isTrue();
            assertThat(RepoHardening.harden(git.getRepository())).isFalse();
            assertThat(RepoHardening.stripRemotePasswords(git.getRepository())).containsExactly("origin");
            assertThat(RepoHardening.stripRemotePasswords(git.getRepository())).isEmpty();
        }
        try (Git git = Git.open(dir.toFile())) {
            StoredConfig c = git.getRepository().getConfig();
            assertThat(c.getString("http", null, "sslVerify")).isNull();
            assertThat(c.getBoolean("core", null, "symlinks", true)).isFalse();
            assertThat(c.getString("http", null, "followRedirects")).isEqualTo("false");
            assertThat(c.getString("remote", "origin", "url")).isEqualTo("https://me@github.com/o/r.git");
            assertThat(c.getString("remote", "backup", "url")).isEqualTo("git@github.com:o/r.git");
        }
    }

    /** A commit of 300 new files in {@code origin}: more than a fetch unpacks, so it arrives as a pack. */
    private static void commitMany(Git o, Path origin, String tag) throws Exception {
        for (int i = 0; i < 300; i++) {
            java.nio.file.Files.writeString(origin.resolve(tag + i + ".txt"), tag + " " + i);
        }
        o.add().addFilepattern(".").call();
        o.commit().setMessage(tag).setSign(false).call();
    }

    @Test
    void aScratchRepositoryGcsInTheFetchThatTriggersIt(@TempDir Path origin) throws Exception {
        Path scratch = dir.resolve("scratch");
        try (Git o = Git.init().setDirectory(origin.toFile()).call();
             Git git = Git.init().setDirectory(scratch.toFile()).call()) {
            StoredConfig c = git.getRepository().getConfig();
            // JGit's automatic gc runs at more than limit + 1 packs: the third fetch's pack.
            c.setInt("gc", null, "autoPackLimit", 1);
            c.save();
            RepoHardening.foregroundGc(git.getRepository());
            git.remoteAdd().setName("origin").setUri(new org.eclipse.jgit.transport.URIish(origin.toUri().toString())).call();
            commitMany(o, origin, "a");
            git.fetch().setRemote("origin").call();
            commitMany(o, origin, "b");
            git.fetch().setRemote("origin").call();
            commitMany(o, origin, "c");
            git.fetch().setRemote("origin").call();
            // A gc in the fetch's own thread has packed the refs before the fetch returns.
            assertThat(scratch.resolve(".git/packed-refs")).exists();
            assertThat(scratch.resolve(".git/gc.log.lock")).doesNotExist();
        }
        try (Git git = Git.open(scratch.toFile())) {
            assertThat(git.getRepository().getConfig().getBoolean("gc", null, "autoDetach", true)).isFalse();
        }
    }
}

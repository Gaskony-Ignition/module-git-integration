package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/** {@link StaleLock}: which index.lock is removed at start-up, and what is said on meeting one. */
class StaleLockTest {

    @TempDir
    Path dir;
    private Path gitDir;
    private Path lock;
    private long started;

    @BeforeEach
    void setUp() throws Exception {
        Git.init().setDirectory(dir.toFile()).call().close();
        gitDir = dir.toRealPath().resolve(".git");
        lock = Files.createFile(gitDir.resolve("index.lock"));
        started = Files.getLastModifiedTime(lock).toMillis() + 1_000;
    }

    @Test
    void oneFromBeforeTheGatewayStartedIsRemoved() {
        assertThat(StaleLock.clear(gitDir, null, started)).isTrue();
        assertThat(lock).doesNotExist();
    }

    @Test
    void oneMadeSinceTheGatewayStartedStays() throws Exception {
        Files.setLastModifiedTime(lock, FileTime.fromMillis(started));
        assertThat(StaleLock.clear(gitDir, null, started)).isFalse();
        assertThat(lock).exists();
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void oneAnotherProcessHasOpenStays() throws Exception {
        Process holder = new ProcessBuilder("sleep", "30").redirectInput(lock.toFile()).start();
        try {
            assertThat(StaleLock.clear(gitDir, null, started)).isFalse();
            assertThat(lock).exists();
        } finally {
            holder.destroyForcibly().waitFor();
        }
        assertThat(StaleLock.clear(gitDir, null, started)).isTrue();
    }

    @Test
    void aCommitThatMeetsOneNamesTheFile() throws Exception {
        Files.writeString(dir.resolve("a.txt"), "a");
        try (Git git = Git.open(dir.toFile())) {
            Throwable e = catchThrowable(() -> git.add().addFilepattern(".").call());
            assertThat(e).hasMessageContaining("Exception caught during execution of add command");
            assertThat(PullGuard.plainOrNull(e)).contains(".git/index.lock").contains("delete that file");
            assertThat(StaleLock.metIn(e)).isEqualTo(PullGuard.plainOrNull(e));
        }
    }
}

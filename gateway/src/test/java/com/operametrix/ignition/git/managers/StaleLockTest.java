package com.operametrix.ignition.git.managers;

import com.operametrix.ignition.git.automation.GitEvents;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/** {@link StaleLock}: what is said of an index.lock at start-up, and on meeting one. */
class StaleLockTest {

    @TempDir
    Path dir;
    private Path gitDir;
    private Path lock;

    @BeforeEach
    void setUp() throws Exception {
        Git.init().setDirectory(dir.toFile()).call().close();
        gitDir = dir.toRealPath().resolve(".git");
        lock = Files.createFile(gitDir.resolve("index.lock"));
    }

    /** Another git may hold it, on a machine this one cannot see: it is named, with its age, and stays. */
    @Test
    void oneIsNamedWithItsAgeAndStays() throws Exception {
        Files.setLastModifiedTime(lock, FileTime.fromMillis(System.currentTimeMillis() - 5 * 3_600_000L));
        StaleLock.warn(gitDir, "P");
        assertThat(lock).exists();
        assertThat(GitEvents.recent().get(0).outcome()).isEqualTo("warning");
        assertThat(GitEvents.recent().get(0).project()).isEqualTo("P");
        assertThat(GitEvents.recent().get(0).message()).contains(".git/index.lock is there, 5 hours old")
                .contains("another git is using this repository");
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

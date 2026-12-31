package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** While a commit is being pushed ({@link PushInFlight}) nothing takes it, or one before it, off the branch. */
class PushInFlightTest {

    @TempDir
    Path dir;
    private Git git;
    private RepoLocator.Repo repo;
    private RevCommit one;
    private RevCommit two;
    private RevCommit three;

    @BeforeEach
    void setUp() throws Exception {
        git = Git.init().setDirectory(dir.toFile()).setInitialBranch("main").call();
        repo = new RepoLocator.Repo(dir, "");
        one = commit("one");
        two = commit("two");
        three = commit("three");
    }

    private RevCommit commit(String text) throws Exception {
        Files.writeString(dir.resolve("a.txt"), text);
        git.add().addFilepattern(".").call();
        return git.commit().setMessage(text).setAuthor("t", "t@x").setCommitter("t", "t@x").call();
    }

    @Test
    void aCommitAndThoseBeforeItAreHeldUntilThePushEnds() throws Exception {
        try (PushInFlight sending = PushInFlight.begin(git.getRepository(), List.of(two))) {
            assertThat(sending).isNotNull();
            assertThat(PushInFlight.holds(git.getRepository(), one)).isTrue();
            assertThat(PushInFlight.holds(git.getRepository(), two)).isTrue();
            assertThat(PushInFlight.holds(git.getRepository(), three)).as("made after the push began").isFalse();
        }
        assertThat(PushInFlight.holds(git.getRepository(), two)).isFalse();
    }

    @Test
    void anAmendIsRefusedFromThePageAndTheDesignerAndStagesNothing() throws Exception {
        Files.writeString(dir.resolve("a.txt"), "edited");
        try (PushInFlight sending = PushInFlight.begin(git.getRepository(), List.of(three))) {
            assertThat(sending).isNotNull();
            assertThatThrownBy(() -> PageCommit.commit(git, repo, List.of("a.txt"), "m", true, "t", "t@x"))
                    .isInstanceOf(Refusal.class).hasMessageContaining("is being pushed");
            assertThatThrownBy(() -> ProjectScope.commit(git, repo, List.of("a.txt"), "m", true, "t", "t@x"))
                    .isInstanceOf(Refusal.class).hasMessageContaining("is being pushed");
        }
        assertThat(git.getRepository().resolve("HEAD")).isEqualTo(three);
        assertThat(git.status().call().getChanged()).isEmpty();
    }

    @Test
    void anUndoAndAResetThatDropsItAreRefused() throws Exception {
        PageUndo.record(git.getRepository(), "commit", "config", "t", two, three, null, null, null, null, null);
        try (PushInFlight sending = PushInFlight.begin(git.getRepository(), List.of(three))) {
            assertThat(sending).isNotNull();
            assertThat(PageUndo.state(git, repo, "config").reason()).contains("is being pushed");
            assertThatThrownBy(() -> PageReset.reset(git, repo, false, two.name(), PageReset.Mode.HARD, "t"))
                    .isInstanceOf(Refusal.class).hasMessageContaining("while it is being pushed");
        }
        assertThat(PageUndo.state(git, repo, "config").available()).isTrue();
        assertThat(PageUndo.undo(git, repo, "config", null).action().kind()).isEqualTo("commit");
    }
}

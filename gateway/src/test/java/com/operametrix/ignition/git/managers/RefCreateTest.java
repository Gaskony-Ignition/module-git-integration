package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevTag;
import org.eclipse.jgit.revwalk.RevWalk;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Branch and tag at a picked commit, and tag delete, against a real repository. */
class RefCreateTest {

    @TempDir
    Path tmp;

    Git git;
    RevCommit first;
    RevCommit second;

    @BeforeEach
    void setUp() throws Exception {
        git = Git.init().setDirectory(tmp.toFile()).setInitialBranch("main").call();
        first = commit("one");
        second = commit("two");
    }

    @AfterEach
    void tearDown() {
        git.close();
    }

    private RevCommit commit(String text) throws Exception {
        Files.writeString(tmp.resolve("a.txt"), text);
        git.add().addFilepattern(".").call();
        return git.commit().setMessage(text).setAuthor("t", "t@example.com").setCommitter("t", "t@example.com").call();
    }

    private String at(String ref) throws Exception {
        var id = git.getRepository().resolve(ref + "^{commit}");
        return id == null ? null : id.name();
    }

    @Test
    void branchAtAnOlderCommitLeavesHeadAlone() throws Exception {
        RefCreate.branch(git, " feature/x ", first.name());
        assertThat(at("refs/heads/feature/x")).isEqualTo(first.name());
        assertThat(git.getRepository().getBranch()).isEqualTo("main");
        assertThat(git.getRepository().resolve("HEAD")).isEqualTo(second.getId());
    }

    @Test
    void invalidNamesAreRefused() {
        for (String bad : new String[] {"", "  ", "has space", "a..b", "x~1", "q?", "end.lock", "-lead", "HEAD", "a@{b", "t/"}) {
            assertThatThrownBy(() -> RefCreate.branch(git, bad, first.name()))
                    .as(bad).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> RefCreate.tag(git, bad, first.name(), null, null))
                    .as(bad).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void existingAndClashingNamesAreRefused() throws Exception {
        RefCreate.branch(git, "taken", first.name());
        assertThatThrownBy(() -> RefCreate.branch(git, "main", first.name()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("already exists");
        assertThatThrownBy(() -> RefCreate.branch(git, "taken", second.name()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("already exists");
        assertThatThrownBy(() -> RefCreate.branch(git, "taken/sub", second.name()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("clashes");
        assertThat(at("refs/heads/taken")).isEqualTo(first.name());
        RefCreate.tag(git, "v1", first.name(), null, null);
        assertThatThrownBy(() -> RefCreate.tag(git, "v1", second.name(), "again", new PersonIdent("t", "t@example.com")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("already exists");
        assertThat(at("refs/tags/v1")).isEqualTo(first.name());
    }

    @Test
    void unknownOrPartialShasAreRefused() {
        assertThatThrownBy(() -> RefCreate.branch(git, "b", "0".repeat(40)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("No commit");
        assertThatThrownBy(() -> RefCreate.branch(git, "b", first.name().substring(0, 12)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("full commit SHA");
        assertThatThrownBy(() -> RefCreate.tag(git, "t", "HEAD", null, null))
                .isInstanceOf(IllegalArgumentException.class);
        // A tree is an object, not a commit.
        assertThatThrownBy(() -> RefCreate.tag(git, "t", first.getTree().name(), null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("No commit");
    }

    @Test
    void aMessageMakesAnAnnotatedTagAndNoneALightweightOne() throws Exception {
        RefCreate.tag(git, "light", first.name(), "  ", null);
        RefCreate.tag(git, "heavy", first.name(), "Release one", new PersonIdent("Tagger", "tg@example.com"));
        Ref light = git.getRepository().exactRef(Constants.R_TAGS + "light");
        Ref heavy = git.getRepository().exactRef(Constants.R_TAGS + "heavy");
        assertThat(light.getObjectId()).isEqualTo(first.getId());
        try (RevWalk w = new RevWalk(git.getRepository())) {
            RevTag t = w.parseTag(heavy.getObjectId());
            assertThat(t.getObject().getId()).isEqualTo(first.getId());
            assertThat(t.getFullMessage()).isEqualTo("Release one\n");
            assertThat(t.getTaggerIdent().getName()).isEqualTo("Tagger");
        }
    }

    @Test
    void deleteTagRemovesOnlyThatTag() throws Exception {
        RefCreate.tag(git, "keep", first.name(), null, null);
        RefCreate.tag(git, "drop", second.name(), "annotated", new PersonIdent("t", "t@example.com"));
        RefCreate.deleteTag(git, "drop");
        assertThat(git.getRepository().exactRef(Constants.R_TAGS + "drop")).isNull();
        assertThat(at("refs/tags/keep")).isEqualTo(first.name());
        assertThatThrownBy(() -> RefCreate.deleteTag(git, "drop"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("no tag");
        assertThatThrownBy(() -> RefCreate.deleteTag(git, "../heads/main"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(git.getRepository().exactRef("refs/heads/main")).isNotNull();
    }
}

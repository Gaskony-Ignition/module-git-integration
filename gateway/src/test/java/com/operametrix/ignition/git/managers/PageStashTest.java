package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Stash, apply, pop, drop and their undo against a real repository laid out as Combined. */
class PageStashTest {

    @TempDir
    Path tmp;

    Git git;
    RepoLocator.Repo a;
    RepoLocator.Repo config;

    @BeforeEach
    void setUp() throws Exception {
        git = Git.init().setDirectory(tmp.toFile()).setInitialBranch("main").call();
        write("projects/A/a.txt", "a\n");
        write("projects/B/b.txt", "b\n");
        write("config/c.txt", "c\n");
        git.add().addFilepattern(".").call();
        git.commit().setMessage("base").setAuthor("t", "t@example.com").setCommitter("t", "t@example.com").call();
        a = new RepoLocator.Repo(tmp, "projects/A/");
        config = new RepoLocator.Repo(tmp, "");
    }

    @AfterEach
    void tearDown() {
        git.close();
    }

    private void write(String p, String text) throws Exception {
        Files.createDirectories(tmp.resolve(p).getParent());
        Files.writeString(tmp.resolve(p), text);
    }

    private String read(String p) throws Exception {
        return Files.exists(tmp.resolve(p)) ? Files.readString(tmp.resolve(p)) : null;
    }

    private List<RevCommit> stashes() throws Exception {
        return new ArrayList<>(git.stashList().call());
    }

    @Test
    void projectStashInCombinedTakesOnlyThatProjectAndPopPutsItBack() throws Exception {
        write("projects/A/a.txt", "a edited\n");
        write("projects/A/new.txt", "new\n");
        write("projects/B/b.txt", "b edited\n");
        write("config/c.txt", "c edited\n");

        PageStash.Saved s = PageStash.save(git, a, false, "my work", "alice", "a@example.com");

        assertThat(s.files()).containsExactlyInAnyOrder("projects/A/a.txt", "projects/A/new.txt");
        assertThat(read("projects/A/a.txt")).isEqualTo("a\n");
        assertThat(read("projects/A/new.txt")).isNull();
        assertThat(read("projects/B/b.txt")).isEqualTo("b edited\n");
        assertThat(read("config/c.txt")).isEqualTo("c edited\n");
        assertThat(stashes()).hasSize(1);
        assertThat(stashes().get(0).getShortMessage()).isEqualTo("On main: my work");
        assertThat(PageStash.files(git.getRepository(), stashes().get(0)))
                .containsExactlyInAnyOrder("projects/A/a.txt", "projects/A/new.txt");

        PageStash.Applied p = PageStash.apply(git, a, false, s.stash().name(), true);

        assertThat(p.files()).containsExactlyInAnyOrder("projects/A/a.txt", "projects/A/new.txt");
        assertThat(read("projects/A/a.txt")).isEqualTo("a edited\n");
        assertThat(read("projects/A/new.txt")).isEqualTo("new\n");
        assertThat(read("projects/B/b.txt")).isEqualTo("b edited\n");
        assertThat(stashes()).isEmpty();
    }

    @Test
    void jgitReadsTheStashItWrites() throws Exception {
        write("projects/A/a.txt", "a edited\n");
        write("projects/A/new.txt", "new\n");
        PageStash.save(git, a, false, "", "alice", "");
        assertThat(stashes().get(0).getShortMessage()).startsWith("WIP on main: ");
        git.stashApply().setStashRef("stash@{0}").call();
        assertThat(read("projects/A/a.txt")).isEqualTo("a edited\n");
        assertThat(read("projects/A/new.txt")).isEqualTo("new\n");
    }

    @Test
    void configStashLeavesProjectsAlone() throws Exception {
        write("config/c.txt", "c edited\n");
        write("projects/B/b.txt", "b edited\n");
        PageStash.Saved s = PageStash.save(git, config, true, "cfg", "alice", "");
        assertThat(s.files()).containsExactly("config/c.txt");
        assertThat(read("config/c.txt")).isEqualTo("c\n");
        assertThat(read("projects/B/b.txt")).isEqualTo("b edited\n");
    }

    @Test
    void nothingToStashIsRefused() {
        assertThatThrownBy(() -> PageStash.save(git, a, false, "x", "alice", ""))
                .isInstanceOf(Refusal.class).hasMessageContaining("Nothing to stash");
    }

    @Test
    void aConflictingPopIsRefusedAndChangesNothing() throws Exception {
        write("projects/A/a.txt", "stashed\n");
        PageStash.Saved s = PageStash.save(git, a, false, "x", "alice", "");
        write("projects/A/a.txt", "committed\n");
        git.add().addFilepattern("projects/A/a.txt").call();
        git.commit().setMessage("moved on").setAuthor("t", "t@example.com").setCommitter("t", "t@example.com").call();

        assertThatThrownBy(() -> PageStash.apply(git, a, false, s.stash().name(), true))
                .isInstanceOf(Refusal.class).hasMessageContaining("conflicts").hasMessageContaining("a.txt");
        assertThat(read("projects/A/a.txt")).isEqualTo("committed\n");
        assertThat(git.status().call().isClean()).isTrue();
        assertThat(stashes()).hasSize(1);
    }

    @Test
    void popOverAnUncommittedEditIsRefused() throws Exception {
        write("projects/A/a.txt", "stashed\n");
        PageStash.Saved s = PageStash.save(git, a, false, "x", "alice", "");
        write("projects/A/a.txt", "meanwhile\n");
        assertThatThrownBy(() -> PageStash.apply(git, a, false, s.stash().name(), true))
                .isInstanceOf(Refusal.class).hasMessageContaining("overwrite");
        assertThat(read("projects/A/a.txt")).isEqualTo("meanwhile\n");
        assertThat(stashes()).hasSize(1);
    }

    @Test
    void aStashHoldingAnotherProjectsFilesIsRefusedFromThisOne() throws Exception {
        write("projects/B/b.txt", "b edited\n");
        PageStash.Saved s = PageStash.save(git, new RepoLocator.Repo(tmp, "projects/B/"), false, "b", "alice", "");
        assertThat(PageStash.entries(git, a, false).get(0).inScope()).isFalse();
        assertThatThrownBy(() -> PageStash.apply(git, a, false, s.stash().name(), false))
                .isInstanceOf(Refusal.class).hasMessageContaining("projects/B/b.txt");
        assertThatThrownBy(() -> PageStash.drop(git, a, false, s.stash().name()))
                .isInstanceOf(Refusal.class);
        assertThat(read("projects/B/b.txt")).isEqualTo("b\n");
        assertThat(stashes()).hasSize(1);
    }

    @Test
    void dropRemovesOnlyThatEntry() throws Exception {
        write("projects/A/a.txt", "one\n");
        PageStash.Saved first = PageStash.save(git, a, false, "one", "alice", "");
        write("projects/A/a.txt", "two\n");
        PageStash.Saved second = PageStash.save(git, a, false, "two", "alice", "");
        PageStash.drop(git, a, false, first.stash().name());
        assertThat(stashes()).extracting(RevCommit::name).containsExactly(second.stash().name());
    }

    @Test
    void undoOfAStashAndOfAPop() throws Exception {
        var r = git.getRepository();
        write("projects/A/a.txt", "work\n");
        PageStash.Saved s = PageStash.save(git, a, false, "w", "alice", "");
        PageUndo.record(r, "stash", "A", "alice", r.resolve("HEAD"), r.resolve("HEAD"), null, s.files(),
                s.stash().name(), null, null);
        PageUndo.State st = PageUndo.state(git, a, "A");
        assertThat(st.available()).as(st.reason()).isTrue();
        PageUndo.undo(git, a, "A", st.action().id());
        assertThat(read("projects/A/a.txt")).isEqualTo("work\n");
        assertThat(stashes()).isEmpty();

        PageStash.Saved s2 = PageStash.save(git, a, false, "w2", "alice", "");
        PageStash.Applied p = PageStash.apply(git, a, false, s2.stash().name(), true);
        String backup = PageReset.writeBackup(r, r.resolve("HEAD"), p.files(), "pop", "alice");
        PageUndo.record(r, "pop", "A", "alice", r.resolve("HEAD"), r.resolve("HEAD"), backup, p.files(),
                p.stash().name(), null, null);
        st = PageUndo.state(git, a, "A");
        assertThat(st.available()).as(st.reason()).isTrue();
        PageUndo.undo(git, a, "A", st.action().id());
        assertThat(read("projects/A/a.txt")).isEqualTo("a\n");
        assertThat(stashes()).extracting(RevCommit::name).containsExactly(s2.stash().name());
    }

    @Test
    void undoOfAPopIsRefusedOnceItsFilesAreEdited() throws Exception {
        var r = git.getRepository();
        write("projects/A/a.txt", "work\n");
        PageStash.Saved s = PageStash.save(git, a, false, "w", "alice", "");
        PageStash.Applied p = PageStash.apply(git, a, false, s.stash().name(), true);
        String backup = PageReset.writeBackup(r, r.resolve("HEAD"), p.files(), "pop", "alice");
        PageUndo.record(r, "pop", "A", "alice", r.resolve("HEAD"), r.resolve("HEAD"), backup, p.files(),
                p.stash().name(), null, null);
        write("projects/A/a.txt", "edited after\n");
        assertThat(PageUndo.state(git, a, "A").available()).isFalse();
    }
}

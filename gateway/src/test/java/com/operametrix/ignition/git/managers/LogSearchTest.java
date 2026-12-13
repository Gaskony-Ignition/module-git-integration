package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Each field against a real repository: one commit per branch, one on a tag only. */
class LogSearchTest {

    @TempDir
    Path dir;

    private RevCommit commit(Git g, String file, String message, String author) throws Exception {
        Path f = dir.resolve(file);
        Files.createDirectories(f.getParent());
        Files.writeString(f, message);
        g.add().addFilepattern(file).call();
        return g.commit().setMessage(message).setAuthor(author, author + "@example.com")
                .setCommitter("t", "t@example.com").call();
    }

    @Test
    void eachFieldFindsOnlyItsMatches() throws Exception {
        try (Git g = Git.init().setDirectory(dir.toFile()).setInitialBranch("main").call()) {
            RevCommit base = commit(g, "projects/A/base.txt", "base", "Ann");
            RevCommit a = commit(g, "projects/A/views/Main.json", "Fix the pump.view (A)", "Bob");
            RevCommit other = commit(g, "projects/B/views/Main.json", "other project", "Ann");
            g.checkout().setCreateBranch(true).setName("side").setStartPoint(base).call();
            RevCommit side = commit(g, "config/side.txt", "side branch", "Cat");
            g.tag().setName("t1").setObjectId(side).setAnnotated(true).setMessage("tag").call();
            g.checkout().setName("main").call();
            g.branchDelete().setBranchNames("side").setForce(true).call();

            assertThat(LogSearch.search(g, LogSearch.Field.MESSAGE, "PUMP.VIEW", "")).containsExactly(a.name());
            assertThat(LogSearch.search(g, LogSearch.Field.AUTHOR, "ann", "")).containsExactlyInAnyOrder(
                    base.name(), other.name());
            assertThat(LogSearch.search(g, LogSearch.Field.AUTHOR, "cat@example", "")).containsExactly(side.name());
            assertThat(LogSearch.search(g, LogSearch.Field.SHA, a.name().substring(0, 8).toUpperCase(), ""))
                    .containsExactly(a.name());
            assertThat(LogSearch.search(g, LogSearch.Field.SHA, "not-hex", "")).isEmpty();
            assertThat(LogSearch.search(g, LogSearch.Field.RESOURCE, "views/main", "")).containsExactlyInAnyOrder(
                    a.name(), other.name());
            // Under a prefix only that project's files count, compared without the prefix.
            assertThat(LogSearch.search(g, LogSearch.Field.RESOURCE, "views/main", "projects/A/"))
                    .containsExactly(a.name());
            assertThat(LogSearch.search(g, LogSearch.Field.RESOURCE, "projects", "projects/A/")).isEmpty();
            assertThat(LogSearch.search(g, LogSearch.Field.MESSAGE, "  ", "")).isEmpty();
        }
    }

    @Test
    void anUnknownFieldIsRefused() {
        assertThat(LogSearch.field(null)).isEqualTo(LogSearch.Field.MESSAGE);
        assertThat(LogSearch.field("Resource")).isEqualTo(LogSearch.Field.RESOURCE);
        assertThatThrownBy(() -> LogSearch.field("committer")).isInstanceOf(IllegalArgumentException.class);
    }
}

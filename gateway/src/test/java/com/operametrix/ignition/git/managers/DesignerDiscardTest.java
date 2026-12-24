package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The Designer's Discard and its Undo against a real repository laid out as Combined: the
 * Commit panel's project-relative paths, a backup ref, and the page's own Undo record.
 */
class DesignerDiscardTest {

    @TempDir
    Path tmp;

    Git git;
    RepoLocator.Repo a;

    @BeforeEach
    void setUp() throws Exception {
        git = Git.init().setDirectory(tmp.toFile()).setInitialBranch("main").call();
        write("projects/A/views/V1/resource.json", "{}");
        write("projects/A/views/V1/view.json", "{\"w\":1}");
        write("projects/A/views/V2/resource.json", "{}");
        write("projects/A/views/V2/view.json", "{\"w\":2}");
        write("projects/B/views/V1/view.json", "{\"b\":1}");
        git.add().addFilepattern(".").call();
        git.commit().setMessage("base").setAuthor("t", "t@example.com").setCommitter("t", "t@example.com").call();
        a = new RepoLocator.Repo(tmp, "projects/A/");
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

    @Test
    void discardKeepsABackupRecordsItForUndoAndUndoPutsItBack() throws Exception {
        write("projects/A/views/V1/view.json", "{\"w\":833}");
        write("projects/A/views/V1/thumbnail.png", "png");
        write("projects/A/views/V2/view.json", "{\"w\":9}");
        write("projects/B/views/V1/view.json", "{\"b\":9}");

        DesignerDiscard.Done done = DesignerDiscard.discard(git, a, "A", List.of("views/V1"), "alice");

        assertThat(read("projects/A/views/V1/view.json")).isEqualTo("{\"w\":1}");
        assertThat(read("projects/A/views/V1/thumbnail.png")).isNull();
        assertThat(read("projects/A/views/V2/view.json")).as("not named").isEqualTo("{\"w\":9}");
        assertThat(read("projects/B/views/V1/view.json")).as("another project").isEqualTo("{\"b\":9}");
        assertThat(done.result().backup()).startsWith(PageReset.BACKUP_PREFIX).endsWith("-discard");
        assertThat(git.getRepository().exactRef(done.result().backup())).isNotNull();
        assertThat(done.result().changed()).containsExactlyInAnyOrder(
                "projects/A/views/V1/view.json", "projects/A/views/V1/thumbnail.png");
        PageUndo.Action last = PageUndo.read(git.getRepository());
        assertThat(last.kind()).isEqualTo("discard");
        assertThat(last.target()).isEqualTo("A");
        assertThat(last.user()).isEqualTo("alice");
        assertThat(done.undoId()).isEqualTo(last.id());
        // The page's Undo state sees the Designer's discard as its own.
        assertThat(PageUndo.state(git, a, "A").available()).isTrue();

        PageUndo.Undone u = DesignerDiscard.undo(git, a, "A", done.undoId());

        assertThat(u.action().kind()).isEqualTo("discard");
        assertThat(read("projects/A/views/V1/view.json")).isEqualTo("{\"w\":833}");
        assertThat(read("projects/A/views/V1/thumbnail.png")).isEqualTo("png");
        assertThat(PageUndo.read(git.getRepository())).isNull();
    }

    @Test
    void aProjectJsonIgnitionOnlyRewroteIsCheckedOutAsThePanelListsIt() throws Exception {
        write("projects/A/project.json", "{\"title\":\"A\",\"enabled\":true}");
        git.add().addFilepattern(".").call();
        git.commit().setMessage("project.json").setAuthor("t", "t@example.com")
                .setCommitter("t", "t@example.com").call();
        // What Ignition writes back on import: the same project, with "parent": "".
        write("projects/A/project.json", "{\"title\":\"A\",\"enabled\":true,\"parent\":\"\"}");
        write("projects/A/views/V2/view.json", "{\"w\":9}");
        // The Commit panel lists it (a plain JSON comparison) though the page counts it as no change.
        assertThat(a.inProject(GitManager.filterJsonOrderingChanges(git.getRepository(), tmp,
                git.status().call().getModified()))).contains("project.json");

        DesignerDiscard.Done done = DesignerDiscard.discard(git, a, "A", List.of("project.json"), "alice");

        assertThat(read("projects/A/project.json")).isEqualTo("{\"title\":\"A\",\"enabled\":true}");
        assertThat(read("projects/A/views/V2/view.json")).as("not named").isEqualTo("{\"w\":9}");
        assertThat(done.result().changed()).containsExactly("projects/A/project.json");
        assertThat(git.getRepository().exactRef(done.result().backup())).isNotNull();
        assertThat(git.status().call().getModified()).doesNotContain("projects/A/project.json");
        assertThat(done.undoId()).isEqualTo(PageUndo.read(git.getRepository()).id());
    }

    @Test
    void aPathWithNoChangeIsRefusedAndNothingIsDiscarded() throws Exception {
        write("projects/A/views/V1/view.json", "{\"w\":833}");

        assertThatThrownBy(() -> DesignerDiscard.discard(git, a, "A", List.of("views/V1", "views/V2"), "alice"))
                .hasMessage("'views/V2' has no uncommitted change to discard.");
        assertThat(read("projects/A/views/V1/view.json")).isEqualTo("{\"w\":833}");
        assertThat(git.getRepository().getRefDatabase().getRefsByPrefix(PageReset.BACKUP_PREFIX)).isEmpty();
    }

    @Test
    void aPathOutsideTheProjectIsRefused() {
        assertThatThrownBy(() -> DesignerDiscard.discard(git, a, "A", List.of("../B/views/V1"), "alice"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void undoIsRefusedOnceAnotherActionCameAfterTheDiscard() throws Exception {
        write("projects/A/views/V1/view.json", "{\"w\":833}");
        DesignerDiscard.Done done = DesignerDiscard.discard(git, a, "A", List.of("views/V1"), "alice");
        // An action's id is its time in milliseconds: the next one must not share it.
        Thread.sleep(5);
        write("projects/A/views/V2/view.json", "{\"w\":9}");
        DesignerDiscard.discard(git, a, "A", List.of("views/V2"), "bob");

        assertThatThrownBy(() -> DesignerDiscard.undo(git, a, "A", done.undoId()))
                .isInstanceOf(Refusal.class).hasMessageContaining("can no longer be undone");
        assertThat(read("projects/A/views/V1/view.json")).isEqualTo("{\"w\":1}");
        assertThatThrownBy(() -> DesignerDiscard.undo(git, a, "A", " ")).isInstanceOf(IllegalArgumentException.class);
    }
}

package com.operametrix.ignition.git.managers;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** Release and link backups of a project folder: seven days, removed only by the age sweep. */
class ProjectBackupTest {

    @TempDir
    Path data;

    @BeforeEach
    void setUp() throws Exception {
        TestDataDir.install(data);
    }

    @AfterEach
    void tearDown() throws Exception {
        ProjectBackup.beforeDelete = p -> {
        };
        TestDataDir.clear();
    }

    static Path write(Path p, String text) throws Exception {
        Files.createDirectories(p.getParent());
        return Files.writeString(p, text);
    }

    @Test
    void theSweepRemovesOnlyBackupsOlderThanSevenDays() throws Exception {
        Path stale = write(ProjectBackup.root().resolve("P/20200101T000000Z/project.json"), "{}").getParent();
        Path recent = write(ProjectBackup.root().resolve("Q/"
                + ProjectBackup.STAMP.format(Instant.now().minusSeconds(6 * 24 * 3600)) + "/project.json"), "{}")
                .getParent();

        assertThat(ProjectBackup.sweep(System.currentTimeMillis())).containsExactly(stale.toString());

        assertThat(stale).doesNotExist();
        assertThat(recent.resolve("project.json")).exists();
    }

    /** One old backup that cannot be deleted, another project's, stops neither a new backup nor the sweep. */
    @Test
    void anOldBackupThatCannotBeDeletedDoesNotStopANewOne() throws Exception {
        write(ProjectBackup.root().resolve("Q/20200101T000000Z/project.json"), "{}");
        write(ProjectBackup.root().resolve("Q/20200102T000000Z/project.json"), "{}");
        Path folder = data.resolve("projects/P");
        write(folder.resolve("project.json"), "{\"v\":1}");
        // The first of the two the sweep comes to, whichever that is, cannot be deleted.
        Path[] stuck = {null};
        ProjectBackup.beforeDelete = p -> {
            if (stuck[0] == null) {
                stuck[0] = p.getParent();
            }
            if (p.startsWith(stuck[0])) {
                throw new java.io.UncheckedIOException(new java.nio.file.AccessDeniedException(p.toString()));
            }
        };

        Path kept = ProjectBackup.moveAside("P", folder);

        assertThat(kept.resolve("project.json")).hasContent("{\"v\":1}");
        assertThat(folder).doesNotExist();
        assertThat(ProjectBackup.list("Q")).as("the sweep carries on past it")
                .containsExactly(ProjectBackup.shown(stuck[0]));
    }

    /**
     * JGit's objects and packs are read-only, which Windows refuses to delete: each file is writable
     * by the time it is deleted (checked there, since Linux deletes a read-only file anyway).
     */
    @Test
    void aReadOnlyFileInAnOldBackupIsMadeWritableAndDeleted() throws Exception {
        Path object = write(ProjectBackup.root().resolve("P/20200101T000000Z/.git/objects/ab/cd"), "x");
        Files.setPosixFilePermissions(object, java.nio.file.attribute.PosixFilePermissions.fromString("r--r--r--"));
        java.util.List<String> atDelete = new java.util.ArrayList<>();
        ProjectBackup.beforeDelete = p -> {
            if (p.equals(object)) {
                try {
                    atDelete.add(java.nio.file.attribute.PosixFilePermissions.toString(
                            Files.getPosixFilePermissions(p)));
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }
        };

        ProjectBackup.sweep(System.currentTimeMillis());

        assertThat(atDelete).singleElement().asString().startsWith("rw");
        assertThat(ProjectBackup.root().resolve("P/20200101T000000Z")).doesNotExist();
    }

    @Test
    void aNewBackupSweepsFirstAndNeverReusesAName() throws Exception {
        Path stale = write(ProjectBackup.root().resolve("P/20200101T000000Z/project.json"), "{}").getParent();
        Path folder = data.resolve("projects/P");
        write(folder.resolve("project.json"), "{\"v\":1}");

        Path first = ProjectBackup.copyAside("P", folder);
        Path second = ProjectBackup.copyAside("P", folder);

        assertThat(stale).doesNotExist();
        assertThat(first).isNotEqualTo(second);
        assertThat(first.resolve("project.json")).hasContent("{\"v\":1}");
        assertThat(second.resolve("project.json")).hasContent("{\"v\":1}");
        assertThat(ProjectBackup.list("P"))
                .containsExactlyInAnyOrder(ProjectBackup.shown(first), ProjectBackup.shown(second));
        assertThat(folder.resolve("project.json")).as("a copy leaves the folder").hasContent("{\"v\":1}");
    }

    @Test
    void moveAsideTakesTheFolderWhole() throws Exception {
        Path folder = data.resolve("projects/P");
        write(folder.resolve(".git/HEAD"), "ref: refs/heads/main\n");
        write(folder.resolve("views/A/view.json"), "{}");

        Path kept = ProjectBackup.moveAside("P", folder);

        assertThat(folder).doesNotExist();
        assertThat(kept.resolve(".git/HEAD")).hasContent("ref: refs/heads/main");
        assertThat(kept.resolve("views/A/view.json")).exists();
    }

    /** A real gateway answers its data folder as the relative path {@code data}; nothing is written here. */
    @Test
    void aBackupIsNamedBelowARelativeDataFolder() throws Exception {
        TestDataDir.install(Path.of("data"));

        assertThat(ProjectBackup.shown(ProjectBackup.root().resolve("P/20261229T101500Z")))
                .isEqualTo("var/git-release/kept/P/20261229T101500Z");
    }
}

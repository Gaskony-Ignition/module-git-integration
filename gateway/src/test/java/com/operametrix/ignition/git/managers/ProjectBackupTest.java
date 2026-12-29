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
        assertThat(ProjectBackup.list("P")).containsExactlyInAnyOrder(first.toString(), second.toString());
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
}

package com.operametrix.ignition.git.automation;

import com.operametrix.ignition.git.managers.GitManager;
import com.operametrix.ignition.git.managers.LockProbe;
import com.operametrix.ignition.git.managers.PageReset;
import com.operametrix.ignition.git.managers.ProjectBackup;
import com.operametrix.ignition.git.managers.RepoLocator;
import com.operametrix.ignition.git.managers.TestDataDir;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A runner release ({@link ReleaseReceiver#replace}, {@link ReleaseReceiver#install}) moves the whole
 * project folder to its backup first, every time, then moves the release in and copies the
 * repository and project properties across. Every answer after the backup names it.
 */
class ReleaseSwapTest {

    @TempDir
    Path data;

    Path project;
    Path staged;
    Git git;
    RevCommit committed;

    @BeforeEach
    void setUp() throws Exception {
        TestDataDir.install(data);
        project = Files.createDirectories(data.resolve("projects/P"));
        staged = data.resolve("var/git-release/P-1/project");
        write(staged.resolve("project.json"), "{\"title\":\"release\"}");
        write(staged.resolve("views/R/view.json"), "{\"r\":1}");
    }

    @AfterEach
    void tearDown() throws Exception {
        ReleaseReceiver.swapStep = step -> {
        };
        if (git != null) {
            git.close();
        }
        TestDataDir.clear();
    }

    static void write(Path p, String text) throws Exception {
        Files.createDirectories(p.getParent());
        Files.writeString(p, text);
    }

    /** A Separate project with one commit, an uncommitted edit to a view and a gitignored file. */
    void separateProjectWithAnEdit() throws Exception {
        git = Git.init().setDirectory(project.toFile()).setInitialBranch("main").call();
        write(project.resolve("project.json"), "{\"title\":\"old\"}");
        write(project.resolve("views/A/view.json"), "{\"a\":1}");
        write(project.resolve(".gitignore"), "*.log\n");
        git.add().addFilepattern(".").call();
        committed = git.commit().setMessage("init").setAuthor("t", "t@x").setCommitter("t", "t@x").call();
        write(project.resolve("views/A/view.json"), "{\"a\":2}");
        write(project.resolve("logs/run.log"), "ran");
    }

    /** The backup holds the old folder exactly: files, the edit, the ignored file and the history. */
    void assertBackupHoldsTheOldProject(Path backup) throws Exception {
        assertThat(backup.getParent()).isEqualTo(data.resolve("var/git-release/kept/P"));
        assertThat(backup.resolve("project.json")).hasContent("{\"title\":\"old\"}");
        assertThat(backup.resolve("views/A/view.json")).hasContent("{\"a\":2}");
        assertThat(backup.resolve("logs/run.log")).hasContent("ran");
        try (Git kept = Git.open(backup.toFile())) {
            assertThat(kept.getRepository().resolve("HEAD")).isEqualTo(committed.getId());
        }
    }

    @Test
    void theReleaseIsInstalledAndTheReplacedFolderIsKept() throws Exception {
        separateProjectWithAnEdit();

        ReleaseReceiver.Installed done = ReleaseReceiver.replace("P", staged, true);

        assertThat(project.resolve("project.json")).hasContent("{\"title\":\"release\"}");
        assertThat(project.resolve("views/R/view.json")).hasContent("{\"r\":1}");
        assertThat(project.resolve("views/A/view.json")).doesNotExist();
        git.close();
        git = Git.open(project.toFile());
        assertThat(git.getRepository().resolve("HEAD")).as("the repository carried across")
                .isEqualTo(committed.getId());
        assertThat(git.getRepository().getRefDatabase().getRefsByPrefix(PageReset.BACKUP_PREFIX))
                .as("the folder is the backup; no ref").isEmpty();
        assertBackupHoldsTheOldProject(Path.of(done.backup()));
        assertThat(ProjectBackup.list("P")).containsExactly(done.backup());
    }

    @Test
    void withNoRepositoryTheReplacedFolderIsKept() throws Exception {
        write(project.resolve("project.json"), "{\"title\":\"old\"}");
        write(project.resolve("views/A/view.json"), "{\"a\":1}");

        ReleaseReceiver.Installed done = ReleaseReceiver.replace("P", staged, true);

        assertThat(project.resolve("views/R/view.json")).hasContent("{\"r\":1}");
        assertThat(project.resolve(".git")).doesNotExist();
        assertThat(Path.of(done.backup()).resolve("views/A/view.json")).hasContent("{\"a\":1}");
        assertThat(ProjectBackup.list("P")).containsExactly(done.backup());
    }

    /** A save that recreates the project folder in the gap fails the swap; the answer names the backup. */
    @Test
    void aFailedSwapNamesTheBackupWhichHoldsTheOldProject() throws Exception {
        separateProjectWithAnEdit();
        ReleaseReceiver.swapStep = step -> {
            if (step.equals("kept")) {
                try {
                    write(project.resolve("views/S/view.json"), "{\"saved\":1}");
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
        };

        Throwable failed = org.assertj.core.api.Assertions.catchThrowable(
                () -> ReleaseReceiver.replace("P", staged, true));

        assertThat(ProjectBackup.list("P")).hasSize(1);
        Path backup = Path.of(ProjectBackup.list("P").get(0));
        assertThat(failed).hasMessageContaining("the project folder as it was is kept for 7 days at " + backup);
        assertBackupHoldsTheOldProject(backup);
        assertThat(project.resolve("views/S/view.json")).as("the save stays").hasContent("{\"saved\":1}");
    }

    @Test
    void aFailureAfterTheReleaseMovedNamesTheBackup() throws Exception {
        separateProjectWithAnEdit();
        ReleaseReceiver.swapStep = step -> {
            if (step.equals("release-moved")) {
                throw new IllegalStateException("disk full");
            }
        };

        Throwable failed = org.assertj.core.api.Assertions.catchThrowable(
                () -> ReleaseReceiver.replace("P", staged, true));

        Path backup = Path.of(ProjectBackup.list("P").get(0));
        assertThat(failed).hasMessageContaining("disk full")
                .hasMessageContaining("the project folder as it was is kept for 7 days at " + backup);
        assertBackupHoldsTheOldProject(backup);
    }

    @Test
    void backupsOlderThanSevenDaysAreSweptBeforeANewOne() throws Exception {
        Path stale = ProjectBackup.root().resolve("P/20200101T000000Z");
        write(stale.resolve("project.json"), "{}");
        separateProjectWithAnEdit();

        ReleaseReceiver.Installed done = ReleaseReceiver.replace("P", staged, true);

        assertThat(stale).doesNotExist();
        assertThat(ProjectBackup.list("P")).containsExactly(done.backup());
    }

    @Test
    void theSwapWaitsForTheWritersLockAndTheTreeLock() throws Exception {
        separateProjectWithAnEdit();
        RepoLocator.Repo repo = GitManager.repoFor("P");

        LockProbe.Outcome<ReleaseReceiver.Installed> writers =
                LockProbe.run(GitManager.lockFor(repo), () -> ReleaseReceiver.replace("P", staged, true));
        assertThat(writers.blocked()).isTrue();
        assertThat(writers.finishedWhileHeld()).isFalse();

        write(staged.resolve("project.json"), "{\"title\":\"release2\"}");
        LockProbe.Outcome<ReleaseReceiver.Installed> tree =
                LockProbe.run(GitManager.treeLockFor(repo.root()), () -> ReleaseReceiver.replace("P", staged, true));
        assertThat(tree.blocked()).isTrue();
        assertThat(tree.finishedWhileHeld()).isFalse();
        assertThat(project.resolve("project.json")).hasContent("{\"title\":\"release2\"}");
    }

    /** Combined: the project folder (no .git of its own) is kept; the gateway repository is untouched. */
    @Test
    void combinedKeepsTheProjectFolder() throws Exception {
        git = Git.init().setDirectory(data.toFile()).setInitialBranch("main").call();
        RepoLocator.writeLayout(data, RepoLocator.Layout.COMBINED);
        write(data.resolve(".gitignore"), "var/\n");
        write(project.resolve("project.json"), "{\"title\":\"old\"}");
        write(project.resolve("views/A/view.json"), "{\"a\":1}");
        write(data.resolve("config/c.json"), "{\"c\":1}");
        git.add().addFilepattern(".").call();
        committed = git.commit().setMessage("init").setAuthor("t", "t@x").setCommitter("t", "t@x").call();
        write(project.resolve("views/A/view.json"), "{\"a\":2}");
        write(data.resolve("config/c.json"), "{\"c\":2}");

        ReleaseReceiver.Installed done = ReleaseReceiver.replace("P", staged, true);

        assertThat(project.resolve("views/R/view.json")).hasContent("{\"r\":1}");
        assertThat(project.resolve(".git")).doesNotExist();
        assertThat(ProjectBackup.list("P")).containsExactly(done.backup());
        assertThat(Path.of(done.backup()).resolve("views/A/view.json")).hasContent("{\"a\":2}");
        assertThat(data.resolve("config/c.json")).hasContent("{\"c\":2}");
        assertThat(git.getRepository().resolve("HEAD")).isEqualTo(committed.getId());
    }

    /**
     * Loading the release fails after the swap (here the project manager is not there): the
     * release stays installed, and the answer is an error that says so and names the backup.
     */
    @Test
    void aFailureAfterTheSwapAnswersThatTheReleaseIsInAndNamesTheBackup() throws Exception {
        separateProjectWithAnEdit();
        int[] status = {0};
        jakarta.servlet.http.HttpServletResponse resp = (jakarta.servlet.http.HttpServletResponse)
                Proxy.newProxyInstance(getClass().getClassLoader(),
                        new Class<?>[] {jakarta.servlet.http.HttpServletResponse.class}, (proxy, m, args) -> {
                            if (m.getName().equals("setStatus")) {
                                status[0] = (Integer) args[0];
                            }
                            return null;
                        });
        String[] body = {null};

        Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(
                () -> body[0] = ReleaseReceiver.install("P", "1.0", staged, 2, true, resp));

        assertThat(project.resolve("views/R/view.json")).as("the release is installed").hasContent("{\"r\":1}");
        assertThat(thrown).as("install answers the failure instead of throwing").isNull();
        String backup = ProjectBackup.list("P").get(0);
        assertBackupHoldsTheOldProject(Path.of(backup));
        com.inductiveautomation.ignition.common.gson.JsonObject o =
                com.inductiveautomation.ignition.common.gson.JsonParser.parseString(body[0]).getAsJsonObject();
        assertThat(o.get("ok").getAsBoolean()).isFalse();
        assertThat(o.get("installed").getAsBoolean()).isTrue();
        assertThat(o.get("backup").getAsString()).isEqualTo(backup);
        assertThat(o.get("error").getAsString()).contains("The release P 1.0 is installed")
                .contains("the replaced project folder is kept for 7 days at " + backup);
        assertThat(status[0]).isEqualTo(500);
    }
}

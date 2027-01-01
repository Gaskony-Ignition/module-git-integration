package com.operametrix.ignition.git.automation;

import com.inductiveautomation.ignition.common.resourcecollection.json.ProjectEncoder;
import com.inductiveautomation.ignition.gateway.project.ProjectManager;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A runner release ({@link ReleaseReceiver#replace}, {@link ReleaseReceiver#install}) moves the whole
 * project folder to its backup first, every time, then moves the release in and copies the
 * repository and project properties across. A failed swap moves the folder back. Every answer says
 * where the old folder is.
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
        assertHoldsTheOldProject(backup);
    }

    void assertHoldsTheOldProject(Path folder) throws Exception {
        assertThat(folder.resolve("project.json")).hasContent("{\"title\":\"old\"}");
        assertThat(folder.resolve("views/A/view.json")).hasContent("{\"a\":2}");
        assertThat(folder.resolve("logs/run.log")).hasContent("ran");
        try (Git kept = Git.open(folder.toFile())) {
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
        assertBackupHoldsTheOldProject(data.resolve(done.backup()));
        assertThat(ProjectBackup.list("P")).containsExactly(done.backup());
    }

    @Test
    void withNoRepositoryTheReplacedFolderIsKept() throws Exception {
        write(project.resolve("project.json"), "{\"title\":\"old\"}");
        write(project.resolve("views/A/view.json"), "{\"a\":1}");

        ReleaseReceiver.Installed done = ReleaseReceiver.replace("P", staged, true);

        assertThat(project.resolve("views/R/view.json")).hasContent("{\"r\":1}");
        assertThat(project.resolve(".git")).doesNotExist();
        assertThat(data.resolve(done.backup()).resolve("views/A/view.json")).hasContent("{\"a\":1}");
        assertThat(ProjectBackup.list("P")).containsExactly(done.backup());
    }

    /** The project folder is what it was before the release: files, the edit, the ignored file and .git. */
    void assertProjectIsAsItWas() throws Exception {
        assertHoldsTheOldProject(project);
        assertThat(project.resolve("views/R")).doesNotExist();
        assertThat(project.resolve("views/S")).doesNotExist();
    }

    /** The answer the caller of {@code POST /runner-release} gets, and its status. */
    record Answer(int status, com.inductiveautomation.ignition.common.gson.JsonObject body) {
        String error() {
            return body.get("error").getAsString();
        }
    }

    Answer install() throws Exception {
        int[] status = {0};
        jakarta.servlet.http.HttpServletResponse resp = (jakarta.servlet.http.HttpServletResponse)
                Proxy.newProxyInstance(getClass().getClassLoader(),
                        new Class<?>[] {jakarta.servlet.http.HttpServletResponse.class}, (proxy, m, args) -> {
                            if (m.getName().equals("setStatus")) {
                                status[0] = (Integer) args[0];
                            }
                            return null;
                        });
        String body = ReleaseReceiver.install("P", "1.0", staged, 2, true, resp);
        // Whatever happened, neither the answer nor its event names where the gateway is installed.
        assertThat(body).doesNotContain(data.toString());
        assertThat(GitEvents.recent().get(0).message()).contains("P 1.0").doesNotContain(data.toString());
        return new Answer(status[0],
                com.inductiveautomation.ignition.common.gson.JsonParser.parseString(body).getAsJsonObject());
    }

    /** What a save does: it recreates the project folder with one file in it. */
    void save() {
        try {
            write(project.resolve("views/S/view.json"), "{\"saved\":1}");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * A save that recreates the project folder in the gap fails the swap: the folder goes back, .git
     * included, the save is kept in a backup of its own, and the answer says both.
     */
    @Test
    void aFailedSwapPutsTheFolderBackAndKeepsWhatWasSavedInTheGap() throws Exception {
        separateProjectWithAnEdit();
        ReleaseReceiver.swapStep = step -> {
            if (step.equals("kept")) {
                save();
            }
        };

        Answer a = install();

        assertProjectIsAsItWas();
        assertThat(ProjectBackup.list("P")).hasSize(1);
        String saved = ProjectBackup.list("P").get(0);
        assertThat(data.resolve(saved).resolve("views/S/view.json")).hasContent("{\"saved\":1}");
        assertThat(a.status()).isEqualTo(500);
        assertThat(a.body().get("ok").getAsBoolean()).isFalse();
        assertThat(a.body().get("installed").getAsBoolean()).isFalse();
        assertThat(a.body().get("backup").getAsString()).isEqualTo(saved);
        assertThat(a.error()).startsWith("The release P 1.0 was not installed: the project folder was recreated"
                        + " during the swap; the project folder was put back as it was")
                .contains("what was in its place is kept for 7 days at " + saved);
    }

    /** A failure once the release is in: the release is moved to a backup, the old folder goes back. */
    @Test
    void aFailureAfterTheReleaseMovedPutsTheFolderBack() throws Exception {
        separateProjectWithAnEdit();
        ReleaseReceiver.swapStep = step -> {
            if (step.equals("release-moved")) {
                throw new IllegalStateException("disk full");
            }
        };

        Answer a = install();

        assertProjectIsAsItWas();
        assertThat(ProjectBackup.list("P")).hasSize(1);
        String release = ProjectBackup.list("P").get(0);
        assertThat(data.resolve(release).resolve("views/R/view.json")).hasContent("{\"r\":1}");
        assertThat(a.body().get("backup").getAsString()).isEqualTo(release);
        assertThat(a.error()).contains("disk full").contains("the project folder was put back as it was");
    }

    /** Nothing in the folder's place: it goes back, and there is no backup left to name. */
    @Test
    void aFailureBeforeTheReleaseMovedPutsTheFolderBackAndLeavesNoBackup() throws Exception {
        separateProjectWithAnEdit();
        ReleaseReceiver.swapStep = step -> {
            if (step.equals("kept")) {
                throw new IllegalStateException("disk full");
            }
        };

        Answer a = install();

        assertProjectIsAsItWas();
        assertThat(ProjectBackup.list("P")).isEmpty();
        assertThat(a.body().has("backup")).isFalse();
        assertThat(a.error()).contains("disk full").endsWith("the project folder was put back as it was");
    }

    /**
     * The folder cannot go back either (a second save took its place): the answer says where it is,
     * and where the copy of what was first in its place (the release) is.
     */
    @Test
    void aFolderThatCannotBePutBackIsNamedInTheAnswer() throws Exception {
        separateProjectWithAnEdit();
        ReleaseReceiver.swapStep = step -> {
            if (step.equals("release-moved")) {
                throw new IllegalStateException("disk full");
            }
            if (step.equals("cleared")) {
                save();
            }
        };

        Answer a = install();

        String backup = a.body().get("backup").getAsString();
        assertBackupHoldsTheOldProject(data.resolve(backup));
        List<String> others = new ArrayList<>(ProjectBackup.list("P"));
        assertThat(others.remove(backup)).isTrue();
        assertThat(others).hasSize(1);
        assertThat(data.resolve(others.get(0)).resolve("views/R/view.json")).hasContent("{\"r\":1}");
        assertThat(a.error()).contains("disk full")
                .contains("putting the project folder back failed too (the project folder was recreated during the swap)")
                .contains("as it was, it is kept for 7 days at " + backup + " (copy it back to projects/P")
                .endsWith("what was in its place is kept for 7 days at " + others.get(0));
        assertThat(project.resolve("views/S/view.json")).as("the save stays").hasContent("{\"saved\":1}");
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
        assertThat(data.resolve(done.backup()).resolve("views/A/view.json")).hasContent("{\"a\":2}");
        assertThat(data.resolve("config/c.json")).hasContent("{\"c\":2}");
        assertThat(git.getRepository().resolve("HEAD")).isEqualTo(committed.getId());
    }

    /** A release that went in: the answer and the event name the backup below the data folder. */
    @Test
    void anInstalledReleaseIsAnsweredWithTheBackupBelowTheDataFolder() throws Exception {
        separateProjectWithAnEdit();
        // A gateway that does not know the project yet, so loading it is a project scan.
        ProjectManager projects = (ProjectManager) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {ProjectManager.class}, (proxy, m, args) -> switch (m.getName()) {
                    case "getNames" -> List.of();
                    // What the scan read: the project as it is on disk.
                    case "getManifests" -> Map.of("P", new ProjectEncoder().resourceCollectionManifestFromJson(
                            Files.readString(project.resolve("project.json"))));
                    case "find" -> java.util.Optional.empty();
                    default -> CompletableFuture.completedFuture(null);
                });
        TestDataDir.install(data, Map.of("getProjectManager", projects));

        Answer a = install();

        String backup = a.body().get("backup").getAsString();
        assertThat(a.body().get("ok").getAsBoolean()).isTrue();
        assertThat(backup).startsWith("var/git-release/kept/P/");
        assertBackupHoldsTheOldProject(data.resolve(backup));
        assertThat(GitEvents.recent().get(0).message()).contains("is kept for 7 days at " + backup);
    }

    /**
     * Loading the release fails after the swap (here the project manager is not there): the
     * release stays installed, and the answer is an error that says so and names the backup.
     */
    @Test
    void aFailureAfterTheSwapAnswersThatTheReleaseIsInAndNamesTheBackup() throws Exception {
        separateProjectWithAnEdit();

        Answer a = install();

        assertThat(project.resolve("views/R/view.json")).as("the release is installed").hasContent("{\"r\":1}");
        String backup = ProjectBackup.list("P").get(0);
        assertBackupHoldsTheOldProject(data.resolve(backup));
        assertThat(a.body().get("ok").getAsBoolean()).isFalse();
        assertThat(a.body().get("installed").getAsBoolean()).isTrue();
        assertThat(a.body().get("backup").getAsString()).isEqualTo(backup);
        assertThat(a.error()).contains("The release P 1.0 is installed")
                .contains("the replaced project folder is kept for 7 days at " + backup);
        assertThat(a.status()).isEqualTo(500);
    }
}

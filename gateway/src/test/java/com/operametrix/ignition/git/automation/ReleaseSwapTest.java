package com.operametrix.ignition.git.automation;

import com.inductiveautomation.ignition.gateway.model.GatewayContext;
import com.inductiveautomation.ignition.gateway.system.SystemManager;
import com.operametrix.ignition.git.GatewayHook;
import com.operametrix.ignition.git.managers.GitManager;
import com.operametrix.ignition.git.managers.LockProbe;
import com.operametrix.ignition.git.managers.PageReset;
import com.operametrix.ignition.git.managers.RepoLocator;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A runner release replaces the project folder by renaming: a save or a {@code .git} landing in
 * between puts the old folder back with its history, and the uncommitted state is kept first in a
 * {@code -release} backup. Drives {@link ReleaseReceiver#replace} and the cleanup {@code handle} runs.
 */
class ReleaseSwapTest {

    @TempDir
    Path data;

    Path project;
    Path work;
    Path staged;
    Git git;
    RevCommit committed;

    @BeforeEach
    void setUp() throws Exception {
        SystemManager sm = (SystemManager) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {SystemManager.class}, (proxy, m, args) -> {
                    if (m.getName().equals("getDataDir")) {
                        return data.toFile();
                    }
                    throw new UnsupportedOperationException(m.getName());
                });
        setContext((GatewayContext) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {GatewayContext.class}, (proxy, m, args) -> {
                    if (m.getName().equals("getSystemManager")) {
                        return sm;
                    }
                    throw new UnsupportedOperationException(m.getName());
                }));
        project = Files.createDirectories(data.resolve("projects/P"));
        work = Files.createDirectories(data.resolve("var/git-release/P-1"));
        staged = work.resolve("project");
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
        setContext(null);
    }

    private static void setContext(GatewayContext ctx) throws Exception {
        Field f = GatewayHook.class.getDeclaredField("context");
        f.setAccessible(true);
        f.set(null, ctx);
    }

    static void write(Path p, String text) throws Exception {
        Files.createDirectories(p.getParent());
        Files.writeString(p, text);
    }

    /** A Separate project with one commit and an uncommitted edit to a view. */
    void separateProjectWithAnEdit() throws Exception {
        git = Git.init().setDirectory(project.toFile()).setInitialBranch("main").call();
        write(project.resolve("project.json"), "{\"title\":\"old\"}");
        write(project.resolve("views/A/view.json"), "{\"a\":1}");
        write(project.resolve("views/B/view.json"), "{\"b\":1}");
        git.add().addFilepattern(".").call();
        committed = git.commit().setMessage("init").setAuthor("t", "t@x").setCommitter("t", "t@x").call();
        write(project.resolve("views/A/view.json"), "{\"a\":2}");
    }

    /** Runs the swap as {@code handle} does: replace, then the staging folder's cleanup. */
    ReleaseReceiver.Installed release() throws Exception {
        try {
            return ReleaseReceiver.replace("P", staged, work, true);
        } finally {
            ReleaseReceiver.discardWork(work);
        }
    }

    List<Ref> backups(Git g) throws Exception {
        return g.getRepository().getRefDatabase().getRefsByPrefix(PageReset.BACKUP_PREFIX);
    }

    static String blob(Git g, String ref, String path) throws Exception {
        try (RevWalk w = new RevWalk(g.getRepository())) {
            RevCommit c = w.parseCommit(g.getRepository().resolve(ref));
            try (TreeWalk t = TreeWalk.forPath(g.getRepository(), path, c.getTree())) {
                return t == null ? null
                        : new String(g.getRepository().open(t.getObjectId(0)).getBytes(), StandardCharsets.UTF_8);
            }
        }
    }

    /** The project and its repository are exactly as before the release: files, edit, history. */
    void assertUntouched() throws Exception {
        assertThat(project.resolve("project.json")).hasContent("{\"title\":\"old\"}");
        assertThat(project.resolve("views/A/view.json")).hasContent("{\"a\":2}");
        assertThat(project.resolve("views/B/view.json")).hasContent("{\"b\":1}");
        assertThat(project.resolve("views/R/view.json")).doesNotExist();
        git.close();
        git = Git.open(project.toFile());
        assertThat(git.getRepository().resolve("HEAD")).as("the project's history").isEqualTo(committed.getId());
        assertThat(git.log().call().iterator().next().getFullMessage()).isEqualTo("init");
    }

    @Test
    void theReleaseIsInstalledAndTheUncommittedEditIsKeptInAReleaseBackup() throws Exception {
        separateProjectWithAnEdit();

        ReleaseReceiver.Installed done = release();

        assertThat(project.resolve("project.json")).hasContent("{\"title\":\"release\"}");
        assertThat(project.resolve("views/R/view.json")).hasContent("{\"r\":1}");
        assertThat(project.resolve("views/A/view.json")).doesNotExist();
        git.close();
        git = Git.open(project.toFile());
        assertThat(git.getRepository().resolve("HEAD")).isEqualTo(committed.getId());
        assertThat(done.backup()).endsWith("-release");
        assertThat(backups(git)).extracting(Ref::getName).containsExactly(done.backup());
        assertThat(blob(git, done.backup(), "views/A/view.json")).isEqualTo("{\"a\":2}");
        assertThat(blob(git, done.backup(), "views/B/view.json")).isEqualTo("{\"b\":1}");
        assertThat(work).doesNotExist();
    }

    @Test
    void aFileSavedDuringTheSwapPutsTheOldProjectBackWithTheSave() throws Exception {
        separateProjectWithAnEdit();
        // A Designer save recreates the project folder between the two renames.
        ReleaseReceiver.swapStep = step -> {
            if (step.equals("old-moved")) {
                try {
                    write(project.resolve("views/S/view.json"), "{\"saved\":1}");
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
        };

        assertThatThrownBy(this::release).isInstanceOf(java.nio.file.FileAlreadyExistsException.class);

        assertUntouched();
        assertThat(project.resolve("views/S/view.json")).hasContent("{\"saved\":1}");
        assertThat(work).doesNotExist();
    }

    @Test
    void aGitRecreatedDuringTheSwapPutsTheOldProjectAndItsHistoryBack() throws Exception {
        separateProjectWithAnEdit();
        ReleaseReceiver.swapStep = step -> {
            if (step.equals("release-moved")) {
                try {
                    write(project.resolve(".git/HEAD"), "ref: refs/heads/stray\n");
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
        };

        assertThatThrownBy(this::release).isInstanceOf(java.nio.file.FileAlreadyExistsException.class);

        try (org.eclipse.jgit.lib.Repository r = new org.eclipse.jgit.storage.file.FileRepositoryBuilder()
                .setGitDir(project.resolve(".git").toFile()).build()) {
            assertThat(r.getObjectDatabase().has(committed))
                    .as("the project's .git still holds its commit 'init'").isTrue();
        }
        assertUntouched();
        // The edit the release would have overwritten was kept before anything moved.
        List<Ref> kept = backups(git);
        assertThat(kept).hasSize(1);
        assertThat(kept.get(0).getName()).endsWith("-release");
        assertThat(blob(git, kept.get(0).getName(), "views/A/view.json")).isEqualTo("{\"a\":2}");
    }

    @Test
    void aFailureAfterTheRepositoryMovedPutsItBack() throws Exception {
        separateProjectWithAnEdit();
        ReleaseReceiver.swapStep = step -> {
            if (step.equals("git-moved")) {
                throw new IllegalStateException("disk full");
            }
        };

        assertThatThrownBy(this::release).hasMessage("disk full");

        assertUntouched();
    }

    @Test
    void withNoRepositoryTheOldFolderStaysUntilTheReleaseIsIn() throws Exception {
        write(project.resolve("project.json"), "{\"title\":\"old\"}");
        write(project.resolve("views/A/view.json"), "{\"a\":1}");
        ReleaseReceiver.swapStep = step -> {
            if (step.equals("old-moved")) {
                throw new IllegalStateException("interrupted");
            }
        };

        assertThatThrownBy(this::release).hasMessage("interrupted");

        assertThat(project.resolve("project.json")).hasContent("{\"title\":\"old\"}");
        assertThat(project.resolve("views/A/view.json")).hasContent("{\"a\":1}");
    }

    /** A rollback that could not put the old folder back leaves the only .git in the staging folder. */
    @Test
    void theStagingFolderIsKeptWhileItHoldsTheOnlyRepository() throws Exception {
        write(work.resolve(ReleaseReceiver.OLD).resolve(".git/HEAD"), "ref: refs/heads/main\n");

        ReleaseReceiver.discardWork(work);

        assertThat(work.resolve(ReleaseReceiver.OLD).resolve(".git/HEAD")).hasContent("ref: refs/heads/main");
        Files.delete(work.resolve(ReleaseReceiver.OLD).resolve(".git/HEAD"));
        Files.delete(work.resolve(ReleaseReceiver.OLD).resolve(".git"));
        Files.delete(work.resolve(ReleaseReceiver.OLD));
        ReleaseReceiver.discardWork(work);
        assertThat(work).doesNotExist();
    }

    @Test
    void theSwapWaitsForTheWritersLockAndTheTreeLock() throws Exception {
        separateProjectWithAnEdit();
        RepoLocator.Repo repo = GitManager.repoFor("P");

        LockProbe.Outcome<ReleaseReceiver.Installed> writers =
                LockProbe.run(GitManager.lockFor(repo), () -> ReleaseReceiver.replace("P", staged, work, true));
        assertThat(writers.blocked()).isTrue();
        assertThat(writers.finishedWhileHeld()).isFalse();

        ReleaseReceiver.discardWork(work);
        Files.createDirectories(work);
        write(staged.resolve("project.json"), "{\"title\":\"release2\"}");
        LockProbe.Outcome<ReleaseReceiver.Installed> tree =
                LockProbe.run(GitManager.treeLockFor(repo.root()), () -> ReleaseReceiver.replace("P", staged, work, true));
        assertThat(tree.blocked()).isTrue();
        assertThat(tree.finishedWhileHeld()).isFalse();
        assertThat(project.resolve("project.json")).hasContent("{\"title\":\"release2\"}");
    }

    @Test
    void combinedKeepsTheProjectsUncommittedEditInTheGatewayRepository() throws Exception {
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

        ReleaseReceiver.Installed done = release();

        assertThat(project.resolve("views/R/view.json")).hasContent("{\"r\":1}");
        assertThat(project.resolve(".git")).doesNotExist();
        assertThat(done.backup()).endsWith("-release");
        assertThat(blob(git, done.backup(), "projects/P/views/A/view.json")).isEqualTo("{\"a\":2}");
        // Only the project's own work: config's pending edit is not the release's to keep.
        assertThat(blob(git, done.backup(), "config/c.json")).isEqualTo("{\"c\":1}");
        assertThat(data.resolve("config/c.json")).hasContent("{\"c\":2}");
    }

    /** A project with no repository (or a Combined one) has no .git to recognise the old folder by. */
    void projectWithNoRepository() throws Exception {
        write(project.resolve("project.json"), "{\"title\":\"old\"}");
        write(project.resolve("views/A/view.json"), "{\"a\":1}");
    }

    /** Saves {@code rel} in the project folder, recreating it if it is gone. */
    void save(String rel, String text) {
        try {
            write(project.resolve(rel), text);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    Path keptRoot() {
        return data.resolve("var/git-release").resolve(ReleaseReceiver.KEPT);
    }

    /** Every file under the kept folders, by path relative to its kept folder, with its content. */
    java.util.Map<String, String> keptFiles() throws Exception {
        java.util.Map<String, String> out = new java.util.TreeMap<>();
        if (!Files.isDirectory(keptRoot())) {
            return out;
        }
        try (java.util.stream.Stream<Path> walk = Files.walk(keptRoot())) {
            for (Path p : walk.filter(Files::isRegularFile).toList()) {
                Path rel = keptRoot().relativize(p);
                out.put(rel.subpath(1, rel.getNameCount()).toString().replace('\\', '/'), Files.readString(p));
            }
        }
        return out;
    }

    /**
     * A save in the swap gap and another while the rollback runs, with no .git: the second folder is
     * set aside too and the move retried, so the old project and both saves are in the project folder.
     */
    @Test
    void aSaveDuringTheRollbackIsSetAsideAndTheMoveRetriedWithNoRepository() throws Exception {
        projectWithNoRepository();
        int[] rolls = {0};
        ReleaseReceiver.swapStep = step -> {
            if (step.equals("old-moved")) {
                save("views/S1/view.json", "{\"s\":1}");
            } else if (step.equals("rolling-back") && rolls[0]++ == 0) {
                save("views/S2/view.json", "{\"s\":2}");
            }
        };

        Throwable failed = org.assertj.core.api.Assertions.catchThrowable(this::release);

        assertThat(project.resolve("project.json")).hasContent("{\"title\":\"old\"}");
        assertThat(project.resolve("views/A/view.json")).hasContent("{\"a\":1}");
        assertThat(project.resolve("views/S1/view.json")).hasContent("{\"s\":1}");
        assertThat(project.resolve("views/S2/view.json")).hasContent("{\"s\":2}");
        assertThat(project.resolve("views/R/view.json")).doesNotExist();
        assertThat(failed).isInstanceOf(java.nio.file.FileAlreadyExistsException.class);
        assertThat(failed.getSuppressed()).as("the rollback itself succeeded").isEmpty();
        assertThat(work).doesNotExist();
    }

    /**
     * With no .git, a rollback that cannot put the old folder back (a save recreates the project
     * folder on every try) leaves it in the staging folder, which is then kept, not deleted.
     */
    @Test
    void whenTheRollbackFailsTheStagingFolderKeepsTheOldFolderWithNoRepository() throws Exception {
        projectWithNoRepository();
        ReleaseReceiver.swapStep = step -> {
            if (step.equals("old-moved") || step.equals("rolling-back")) {
                save("views/S/view.json", "{\"s\":1}");
            }
        };

        Throwable failed = org.assertj.core.api.Assertions.catchThrowable(this::release);

        Path old = work.resolve(ReleaseReceiver.OLD);
        assertThat(old.resolve("project.json")).as("the old project, in the staging folder")
                .hasContent("{\"title\":\"old\"}");
        assertThat(old.resolve("views/A/view.json")).hasContent("{\"a\":1}");
        assertThat(failed).isNotNull();
        assertThat(failed.getSuppressed()).hasSize(1);
    }

    /**
     * A file saved after the backup read the status and before the rename is not in the backup:
     * the replaced folder is kept, with it.
     */
    @Test
    void aFileSavedBetweenTheBackupAndTheRenameIsKeptWithTheReplacedFolder() throws Exception {
        separateProjectWithAnEdit();
        ReleaseReceiver.swapStep = step -> {
            if (step.equals("backed-up")) {
                save("views/C/view.json", "{\"c\":1}");
            }
        };

        ReleaseReceiver.Installed done = release();

        assertThat(keptFiles()).containsEntry("views/C/view.json", "{\"c\":1}")
                .containsEntry("views/A/view.json", "{\"a\":2}");
        assertThat(project.resolve("views/R/view.json")).hasContent("{\"r\":1}");
        assertThat(done.kept()).isNotNull().startsWith(keptRoot().toString()).endsWith("-P");
        assertThat(done.backup()).endsWith("-release");
        assertThat(work).doesNotExist();
    }

    /** With no repository nothing can be backed up: the replaced folder is kept for seven days. */
    @Test
    void withNoRepositoryTheReplacedFolderIsKept() throws Exception {
        projectWithNoRepository();

        ReleaseReceiver.Installed done = release();

        assertThat(keptFiles()).containsEntry("project.json", "{\"title\":\"old\"}")
                .containsEntry("views/A/view.json", "{\"a\":1}");
        assertThat(project.resolve("views/R/view.json")).hasContent("{\"r\":1}");
        assertThat(done.kept()).isNotNull().endsWith("-P");
        assertThat(done.backup()).isNull();
        assertThat(work).doesNotExist();
    }

    @Test
    void withNoCommitYetTheReplacedFolderIsKept() throws Exception {
        git = Git.init().setDirectory(project.toFile()).setInitialBranch("main").call();
        projectWithNoRepository();

        ReleaseReceiver.Installed done = release();

        assertThat(keptFiles()).containsEntry("project.json", "{\"title\":\"old\"}")
                .containsEntry("views/A/view.json", "{\"a\":1}");
        assertThat(project.resolve(".git")).isDirectory();
        assertThat(done.kept()).isNotNull();
    }

    @Test
    void aGitignoredFileIsKeptWithTheReplacedFolder() throws Exception {
        separateProjectWithAnEdit();
        write(project.resolve(".gitignore"), "*.log\n");
        git.add().addFilepattern(".gitignore").call();
        git.commit().setMessage("ignore").setAuthor("t", "t@x").setCommitter("t", "t@x").call();
        write(project.resolve("logs/run.log"), "ran");

        ReleaseReceiver.Installed done = release();

        assertThat(keptFiles()).containsEntry("logs/run.log", "ran");
        assertThat(project.resolve("logs/run.log")).doesNotExist();
        assertThat(done.kept()).isNotNull();
    }

    @Test
    void keptFoldersOlderThanSevenDaysArePruned() throws Exception {
        String stale = "20200101T000000Z-P";
        String recent = ReleaseReceiver.STAMP.format(java.time.Instant.now().minusSeconds(3600)) + "-Q";
        write(keptRoot().resolve(stale).resolve("project.json"), "{}");
        write(keptRoot().resolve(recent).resolve("project.json"), "{}");
        projectWithNoRepository();

        release();

        assertThat(keptRoot().resolve(stale)).doesNotExist();
        assertThat(keptRoot().resolve(recent).resolve("project.json")).exists();
        assertThat(keptFiles()).containsEntry("views/A/view.json", "{\"a\":1}");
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

        Throwable thrown;
        try {
            thrown = org.assertj.core.api.Assertions.catchThrowable(
                    () -> body[0] = ReleaseReceiver.install("P", "1.0", staged, work, 2, true, resp));
        } finally {
            ReleaseReceiver.discardWork(work);
        }

        assertThat(project.resolve("views/R/view.json")).as("the release is installed").hasContent("{\"r\":1}");
        git.close();
        git = Git.open(project.toFile());
        List<Ref> kept = backups(git);
        assertThat(kept).hasSize(1);
        assertThat(blob(git, kept.get(0).getName(), "views/A/view.json")).isEqualTo("{\"a\":2}");
        assertThat(thrown).as("install answers the failure instead of throwing").isNull();
        com.inductiveautomation.ignition.common.gson.JsonObject o =
                com.inductiveautomation.ignition.common.gson.JsonParser.parseString(body[0]).getAsJsonObject();
        assertThat(o.get("ok").getAsBoolean()).isFalse();
        assertThat(o.get("installed").getAsBoolean()).isTrue();
        assertThat(o.get("backup").getAsString()).isEqualTo(kept.get(0).getName());
        assertThat(o.get("error").getAsString()).contains("The release P 1.0 is installed")
                .contains("uncommitted changes kept in " + kept.get(0).getName());
        assertThat(status[0]).isEqualTo(500);
    }
}

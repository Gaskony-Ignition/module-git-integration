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
}

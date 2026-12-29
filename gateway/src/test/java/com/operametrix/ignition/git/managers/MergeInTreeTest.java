package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.MergeCommand;
import org.eclipse.jgit.api.MergeResult;
import org.eclipse.jgit.api.ResetCommand;
import org.eclipse.jgit.api.StatusCommand;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link GitManager#mergeInTree}, the merge and conflict undo of the page project pull, the gateway
 * repository's pull and its Update from (a branch): the conflict list and the undo run under the
 * merge's tree lock, so a list read never names the files of a merge that is then undone, and the
 * status for the untracked set runs before it, so a list read never waits behind that one. The
 * {@code Git} handed in records, at each {@code status()}, whether the lock is held; the undo
 * ({@link ProjectScope#abortMerge}) reads status first. The last three tests go through each call
 * site's own merge method ({@code ProjectRemote.merge}, {@code DataDirGitManager.pullMerge} and
 * {@code updateFromMerge}), so a call site that undoes the merge itself, outside the hold, fails.
 */
class MergeInTreeTest {

    @TempDir
    Path dir;

    Git git;

    final List<Boolean> held = new ArrayList<>();

    @AfterEach
    void tearDown() {
        if (git != null) {
            git.close();
        }
    }

    void write(String rel, String text) throws Exception {
        Path p = dir.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text);
    }

    RevCommit commit(String msg) throws Exception {
        git.add().addFilepattern(".").call();
        return git.commit().setMessage(msg).setAuthor("t", "t@x").setCommitter("t", "t@x").call();
    }

    /** Ours and theirs both change V; theirs also adds N. Returns theirs; HEAD is ours. */
    RevCommit conflicting() throws Exception {
        git = Git.init().setDirectory(dir.toFile()).call();
        write("views/V/view.json", "{\"v\":1}");
        RevCommit base = commit("init");
        write("views/V/view.json", "{\"v\":2}");
        write("views/N/view.json", "{\"n\":1}");
        RevCommit theirs = commit("theirs");
        git.reset().setMode(ResetCommand.ResetType.HARD).setRef(base.getName()).call();
        write("views/V/view.json", "{\"v\":3}");
        commit("ours");
        return theirs;
    }

    Git probe() {
        Object lock = GitManager.treeLockFor(dir);
        return new Git(git.getRepository()) {
            @Override
            public StatusCommand status() {
                held.add(Thread.holdsLock(lock));
                return super.status();
            }
        };
    }

    @Test
    void aConflictIsListedAndUndoneUnderTheTreeLock() throws Exception {
        RevCommit theirs = conflicting();
        Object ours = git.getRepository().resolve("HEAD");
        List<String> conflicts = new ArrayList<>();

        MergeResult m = GitManager.mergeInTree(probe(), theirs, MergeCommand.FastForwardMode.FF, "Merge",
                false, conflicts);

        assertThat(m.getMergeStatus()).isEqualTo(MergeResult.MergeStatus.CONFLICTING);
        // The untracked set before the lock; the conflict list and the undo's status under it.
        assertThat(held).containsExactly(false, true, true);
        assertThat(conflicts).containsExactly("views/V/view.json");
        assertThat(Files.readString(dir.resolve("views/V/view.json"))).isEqualTo("{\"v\":3}");
        assertThat(dir.resolve("views/N/view.json")).doesNotExist();
        assertThat(git.getRepository().resolve("HEAD")).isEqualTo(ours);
        assertThat(git.getRepository().readMergeHeads()).isNull();
        assertThat(git.status().call().isClean()).isTrue();
    }

    /** Update from (a branch) takes no conflict list: the undo is still under the lock. */
    @Test
    void withNoConflictListTheUndoIsStillUnderTheTreeLock() throws Exception {
        RevCommit theirs = conflicting();

        MergeResult m = GitManager.mergeInTree(probe(), theirs, MergeCommand.FastForwardMode.FF, "Merge",
                false, null);

        assertThat(m.getMergeStatus()).isEqualTo(MergeResult.MergeStatus.CONFLICTING);
        assertThat(held).containsExactly(false, true);
        assertThat(git.status().call().isClean()).isTrue();
    }

    /** An untracked set handed in is used as it is: no status before the merge, only the undo's. */
    @Test
    void aGivenUntrackedSetIsNotReadAgain() throws Exception {
        RevCommit theirs = conflicting();
        write("views/U/view.json", "{\"u\":1}");

        MergeResult m = GitManager.mergeInTree(probe(), theirs, MergeCommand.FastForwardMode.FF, "Merge",
                false, null, java.util.Set.of("views/U/view.json"));

        assertThat(m.getMergeStatus()).isEqualTo(MergeResult.MergeStatus.CONFLICTING);
        assertThat(held).containsExactly(true);
        assertThat(Files.readString(dir.resolve("views/U/view.json"))).isEqualTo("{\"u\":1}");
        assertThat(dir.resolve("views/N/view.json")).doesNotExist();
        assertThat(git.getRepository().readMergeHeads()).isNull();
    }

    /** Pull and resolve conflicts: the merge is left open, listed, and nothing is undone. */
    @Test
    void keepOpenLeavesTheMergeOpen() throws Exception {
        RevCommit theirs = conflicting();
        List<String> conflicts = new ArrayList<>();

        MergeResult m = GitManager.mergeInTree(probe(), theirs, null, "Merge", true, conflicts);

        assertThat(m.getMergeStatus()).isEqualTo(MergeResult.MergeStatus.CONFLICTING);
        // Nothing is undone, so no untracked set is read: only the conflict list, under the lock.
        assertThat(held).containsExactly(true);
        assertThat(conflicts).containsExactly("views/V/view.json");
        assertThat(git.getRepository().readMergeHeads()).containsExactly(theirs.getId());
        assertThat(dir.resolve("views/N/view.json")).exists();
    }

    /** Pull only fast-forwards: a merge that is not one is refused and writes nothing. */
    @Test
    void ffOnlyRefusesAMergeAndWritesNothing() throws Exception {
        RevCommit theirs = conflicting();

        MergeResult m = GitManager.mergeInTree(probe(), theirs, MergeCommand.FastForwardMode.FF_ONLY, "Merge",
                false, new ArrayList<>());

        assertThat(m.getMergeStatus()).isEqualTo(MergeResult.MergeStatus.ABORTED);
        assertThat(held).containsExactly(false);
        assertThat(git.status().call().isClean()).isTrue();
    }

    /** Ours is back, theirs' new file gone, no merge open, nothing left changed. */
    void undone(Object ours) throws Exception {
        assertThat(Files.readString(dir.resolve("views/V/view.json"))).isEqualTo("{\"v\":3}");
        assertThat(dir.resolve("views/N/view.json")).doesNotExist();
        assertThat(git.getRepository().resolve("HEAD")).isEqualTo(ours);
        assertThat(git.getRepository().readMergeHeads()).isNull();
        assertThat(git.status().call().isClean()).isTrue();
    }

    /** The page project pull (ProjectRemote.pull) undoes a conflict under the lock. */
    @Test
    void thePageProjectPullUndoesAConflictUnderTheTreeLock() throws Exception {
        RevCommit theirs = conflicting();
        Object ours = git.getRepository().resolve("HEAD");
        List<String> files = new ArrayList<>();

        MergeResult m = ProjectRemote.merge(probe(), theirs, false, "Merge", false, files);

        assertThat(m.getMergeStatus()).isEqualTo(MergeResult.MergeStatus.CONFLICTING);
        assertThat(held).containsExactly(false, true, true);
        assertThat(files).containsExactly("views/V/view.json");
        undone(ours);
    }

    /** The gateway repository's pull (DataDirGitManager.pullFromBranch) undoes a conflict under the lock. */
    @Test
    void theGatewayRepositoryPullUndoesAConflictUnderTheTreeLock() throws Exception {
        RevCommit theirs = conflicting();
        Object ours = git.getRepository().resolve("HEAD");
        List<String> conflicts = new ArrayList<>();

        MergeResult m = DataDirGitManager.pullMerge(probe(), theirs, "Merge", false, conflicts);

        assertThat(m.getMergeStatus()).isEqualTo(MergeResult.MergeStatus.CONFLICTING);
        assertThat(held).containsExactly(false, true, true);
        assertThat(conflicts).containsExactly("views/V/view.json");
        undone(ours);
    }

    /**
     * Update from (DataDirGitManager.updateFromBranch) hands in the untracked set of the status it
     * already read: no second status before the merge, and the undo's under the lock.
     */
    @Test
    void updateFromUndoesAConflictUnderTheTreeLockWithItsOwnUntrackedSet() throws Exception {
        RevCommit theirs = conflicting();
        Object ours = git.getRepository().resolve("HEAD");

        MergeResult m = DataDirGitManager.updateFromMerge(probe(), theirs, "Merge",
                git.status().call().getUntracked());

        assertThat(m.getMergeStatus()).isEqualTo(MergeResult.MergeStatus.CONFLICTING);
        assertThat(held).containsExactly(true);
        undone(ours);
    }
}

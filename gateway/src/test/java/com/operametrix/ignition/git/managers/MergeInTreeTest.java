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
 * merge's tree lock, so a list read never names the files of a merge that is then undone. The
 * {@code Git} handed in records, at each {@code status()}, whether the lock is held; the undo
 * ({@link ProjectScope#abortMerge}) reads status first.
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
        // Untracked set, conflict list, the undo's status: all three under the lock.
        assertThat(held).containsExactly(true, true, true);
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
        assertThat(held).containsExactly(true, true);
        assertThat(git.status().call().isClean()).isTrue();
    }

    /** Pull and resolve conflicts: the merge is left open, listed, and nothing is undone. */
    @Test
    void keepOpenLeavesTheMergeOpen() throws Exception {
        RevCommit theirs = conflicting();
        List<String> conflicts = new ArrayList<>();

        MergeResult m = GitManager.mergeInTree(probe(), theirs, null, "Merge", true, conflicts);

        assertThat(m.getMergeStatus()).isEqualTo(MergeResult.MergeStatus.CONFLICTING);
        assertThat(held).containsExactly(true, true);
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
        assertThat(held).containsExactly(true);
        assertThat(git.status().call().isClean()).isTrue();
    }
}

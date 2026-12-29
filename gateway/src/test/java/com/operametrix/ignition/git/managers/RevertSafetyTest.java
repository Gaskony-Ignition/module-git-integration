package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A failed or refused revert must never discard uncommitted work, and a file Ignition only
 * reformatted (as it does on every import after a pull) must not block a revert.
 */
class RevertSafetyTest {

    @TempDir
    Path data;

    Git git;
    RepoLocator.Repo repo;
    String view;
    String other;

    void write(String rel, String text) throws Exception {
        Path p = repo.root().resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text);
    }

    String read(String rel) throws Exception {
        return Files.readString(repo.root().resolve(rel));
    }

    RevCommit commit(String msg) throws Exception {
        git.add().addFilepattern(".").call();
        return git.commit().setMessage(msg).setAuthor("t", "t@x").setCommitter("t", "t@x").call();
    }

    void setUp(RepoLocator.Layout layout) throws Exception {
        repo = RepoLocator.forProject(data, "A", layout);
        view = repo.prefix() + "views/V/view.json";
        other = repo.prefix() + "views/W/view.json";
        Files.createDirectories(repo.root());
        git = Git.init().setDirectory(repo.root().toFile()).call();
        write(view, "{\"v\":1}");
        write(other, "{\"o\":1}");
        commit("init");
    }

    @AfterEach
    void tearDown() {
        if (git != null) {
            git.close();
        }
    }

    void aReformattedFileDoesNotBlockTheRevert(RepoLocator.Layout layout) throws Exception {
        setUp(layout);
        write(view, "{\"v\":2}");
        RevCommit c = commit("two");
        write(view, "{\n  \"v\": 2\n}");
        write(other, "{\"o\":9}");

        assertThat(GitManager.revertCommit(repo, c.getName(), "alice", "")).isTrue();

        assertThat(read(view)).isEqualTo("{\"v\":1}");
        assertThat(read(other)).isEqualTo("{\"o\":9}");
    }

    void aConflictKeepsUncommittedWorkElsewhere(RepoLocator.Layout layout) throws Exception {
        setUp(layout);
        write(view, "{\"v\":2}");
        RevCommit c = commit("two");
        write(view, "{\"v\":3}");
        commit("three");
        write(other, "{\"o\":9}");
        String head = git.getRepository().resolve("HEAD").getName();

        assertThatThrownBy(() -> GitManager.revertCommit(repo, c.getName(), "alice", ""))
                .hasMessageContaining("conflict");

        assertThat(read(view)).isEqualTo("{\"v\":3}");
        assertThat(read(other)).isEqualTo("{\"o\":9}");
        assertThat(git.getRepository().resolve("HEAD").getName()).isEqualTo(head);
        assertThat(git.getRepository().readRevertHead()).isNull();
        assertThat(git.status().call().getConflicting()).isEmpty();
    }

    void uncommittedEditsToTheSameFileAreRefusedAndKept(RepoLocator.Layout layout) throws Exception {
        setUp(layout);
        write(view, "{\"v\":2}");
        RevCommit c = commit("two");
        write(view, "{\"v\":7}");
        write(other, "{\"o\":9}");

        assertThatThrownBy(() -> GitManager.revertCommit(repo, c.getName(), "alice", ""))
                .hasMessageContaining("uncommitted");

        assertThat(read(view)).isEqualTo("{\"v\":7}");
        assertThat(read(other)).isEqualTo("{\"o\":9}");
    }

    @Test
    void reformattedSeparate() throws Exception {
        aReformattedFileDoesNotBlockTheRevert(RepoLocator.Layout.SEPARATE);
    }

    @Test
    void reformattedCombined() throws Exception {
        aReformattedFileDoesNotBlockTheRevert(RepoLocator.Layout.COMBINED);
    }

    @Test
    void conflictSeparate() throws Exception {
        aConflictKeepsUncommittedWorkElsewhere(RepoLocator.Layout.SEPARATE);
    }

    @Test
    void conflictCombined() throws Exception {
        aConflictKeepsUncommittedWorkElsewhere(RepoLocator.Layout.COMBINED);
    }

    @Test
    void sameFileSeparate() throws Exception {
        uncommittedEditsToTheSameFileAreRefusedAndKept(RepoLocator.Layout.SEPARATE);
    }

    @Test
    void sameFileCombined() throws Exception {
        uncommittedEditsToTheSameFileAreRefusedAndKept(RepoLocator.Layout.COMBINED);
    }

    /** A conflicted pull in Combined, then Abort: other projects' and config's edits survive. */
    @Test
    void abortMergeTouchesOnlyWhatTheMergeWrote() throws Exception {
        setUp(RepoLocator.Layout.COMBINED);
        String config = "config/x.json";
        write(config, "{\"c\":1}");
        RevCommit base = commit("config");
        write(view, "{\"v\":2}");
        RevCommit theirs = commit("theirs");
        git.reset().setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD).setRef(base.getName()).call();
        write(view, "{\"v\":3}");
        commit("ours");
        write(other, "{\"o\":9}");
        write(config, "{\"c\":9}");

        assertThat(git.merge().include(theirs).call().getMergeStatus())
                .isEqualTo(org.eclipse.jgit.api.MergeResult.MergeStatus.CONFLICTING);
        ProjectScope.abortMerge(git, null);

        assertThat(read(view)).isEqualTo("{\"v\":3}");
        assertThat(read(other)).isEqualTo("{\"o\":9}");
        assertThat(read(config)).isEqualTo("{\"c\":9}");
        assertThat(git.getRepository().readMergeHeads()).isNull();
        assertThat(git.status().call().getConflicting()).isEmpty();
    }

    /**
     * An open merge where both sides deleted D and theirs added N; Ignition then saves D. Base has
     * V, W and D; returns theirs, with the merge open on V.
     */
    RevCommit openMergeThenSave(String d) throws Exception {
        write(d, "{\"d\":1}");
        RevCommit base = commit("d");
        write(view, "{\"v\":2}");
        write(repo.prefix() + "views/N/view.json", "{\"n\":1}");
        git.rm().addFilepattern(d).call();
        RevCommit theirs = commit("theirs");
        git.reset().setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD).setRef(base.getName()).call();
        write(view, "{\"v\":3}");
        git.rm().addFilepattern(d).call();
        commit("ours");
        assertThat(git.merge().include(theirs).call().getMergeStatus())
                .isEqualTo(org.eclipse.jgit.api.MergeResult.MergeStatus.CONFLICTING);
        write(d, "{\"mine\":1}");
        return theirs;
    }

    /** Abort of an open merge (Designer, page, header): a file on a path both sides deleted stays. */
    @Test
    void abortMergeLeavesAFileOnAPathBothSidesDeleted() throws Exception {
        setUp(RepoLocator.Layout.COMBINED);
        String d = repo.prefix() + "views/D/view.json";
        openMergeThenSave(d);

        ProjectScope.abortMerge(git, null);

        assertThat(read(d)).isEqualTo("{\"mine\":1}");
        assertThat(read(view)).isEqualTo("{\"v\":3}");
        assertThat(Files.exists(repo.root().resolve(repo.prefix() + "views/N/view.json"))).isFalse();
        assertThat(git.getRepository().readMergeHeads()).isNull();
    }

    /** The page's and header's Abort ({@link PageMerge#abort}): the same, and D is not named as put back. */
    @Test
    void pageMergeAbortLeavesAFileOnAPathBothSidesDeleted() throws Exception {
        setUp(RepoLocator.Layout.SEPARATE);
        String d = "views/D/view.json";
        openMergeThenSave(d);

        PageMerge.Aborted a = PageMerge.abort(git, "t");

        assertThat(read(d)).isEqualTo("{\"mine\":1}");
        assertThat(a.changed()).containsExactly("views/N/view.json", "views/V/view.json");
        assertThat(a.backup()).startsWith("refs/gitcfg/backup/").endsWith("-merge-abort");
        assertThat(git.getRepository().readMergeHeads()).isNull();
    }

    /** What a merge could have written: HEAD's paths and theirs', never one in neither. */
    @Test
    void mergeWroteKeepsOnlyPathsInHeadOrTheirs() throws Exception {
        setUp(RepoLocator.Layout.SEPARATE);
        String d = "views/D/view.json";
        RevCommit theirs = openMergeThenSave(d);

        assertThat(ProjectScope.mergeWrote(git.getRepository(),
                java.util.Set.of(view, "views/N/view.json", d), theirs))
                .containsExactlyInAnyOrder(view, "views/N/view.json");
        assertThat(ProjectScope.mergeWrote(git.getRepository(),
                java.util.Set.of(view, "views/N/view.json", d), null))
                .containsExactly(view);
    }

    /** {@code git} with {@code save} run just before its cherry-pick and revert: Ignition saving a file then. */
    Git savingDuring(Runnable save) {
        return new Git(git.getRepository()) {
            @Override
            public org.eclipse.jgit.api.CherryPickCommand cherryPick() {
                save.run();
                return super.cherryPick();
            }

            @Override
            public org.eclipse.jgit.api.RevertCommand revert() {
                save.run();
                return super.revert();
            }
        };
    }

    void save(String rel, String text) {
        try {
            write(rel, text);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Side branch "side" from init with {@code onSide}, checked out back on the first branch. */
    RevCommit onSide(java.util.concurrent.Callable<RevCommit> onSide) throws Exception {
        String main = git.getRepository().getBranch();
        git.checkout().setCreateBranch(true).setName("side").call();
        RevCommit c = onSide.call();
        git.checkout().setName(main).call();
        return c;
    }

    /** A cherry-pick JGit refuses (FAILED) because Ignition saved a file it touches: that file stays. */
    @Test
    void aFailedCherryPickKeepsAFileSavedMeanwhile() throws Exception {
        setUp(RepoLocator.Layout.SEPARATE);
        RevCommit c = onSide(() -> {
            write(view, "{\"v\":2}");
            return commit("two");
        });

        assertThatThrownBy(() -> PageCommit.cherryPick(savingDuring(() -> save(view, "{\"mine\":1}")), repo,
                c.getName(), "alice", "")).isInstanceOf(Refusal.class).hasMessageContaining("Nothing was changed");

        assertThat(read(view)).isEqualTo("{\"mine\":1}");
        assertThat(git.getRepository().readCherryPickHead()).isNull();
    }

    /**
     * A conflicted cherry-pick of a commit that deleted D (already gone here) and added N: undo
     * removes N, which it wrote, and keeps D, which Ignition saved meanwhile.
     */
    @Test
    void aConflictedCherryPickKeepsANewFileSavedMeanwhile() throws Exception {
        setUp(RepoLocator.Layout.SEPARATE);
        String d = "views/D/view.json";
        String n = "views/N/view.json";
        write(d, "{\"d\":1}");
        commit("d");
        RevCommit c = onSide(() -> {
            write(view, "{\"v\":2}");
            write(n, "{\"n\":1}");
            git.rm().addFilepattern(d).call();
            return commit("theirs");
        });
        write(view, "{\"v\":3}");
        git.rm().addFilepattern(d).call();
        commit("ours");

        assertThatThrownBy(() -> PageCommit.cherryPick(savingDuring(() -> save(d, "{\"mine\":1}")), repo,
                c.getName(), "alice", "")).isInstanceOf(Refusal.class).hasMessageContaining("conflicts");

        assertThat(read(d)).isEqualTo("{\"mine\":1}");
        assertThat(Files.exists(repo.root().resolve(n))).isFalse();
        assertThat(read(view)).isEqualTo("{\"v\":3}");
        assertThat(git.getRepository().readCherryPickHead()).isNull();
    }

    /**
     * A conflicted revert of a commit that added X, which a later commit deleted: the revert never
     * writes X, so a file Ignition saves there meanwhile stays.
     */
    @Test
    void aConflictedRevertKeepsAFileSavedMeanwhileOnAPathItAdded() throws Exception {
        setUp(RepoLocator.Layout.COMBINED);
        String x = repo.prefix() + "views/X/view.json";
        write(view, "{\"v\":2}");
        write(x, "{\"x\":1}");
        RevCommit c = commit("two");
        write(view, "{\"v\":3}");
        git.rm().addFilepattern(x).call();
        commit("three");

        assertThatThrownBy(() -> ProjectScope.revert(savingDuring(() -> save(x, "{\"mine\":1}")), repo,
                c.getName(), "alice", "")).hasMessageContaining("conflict");

        assertThat(read(x)).isEqualTo("{\"mine\":1}");
        assertThat(read(view)).isEqualTo("{\"v\":3}");
        assertThat(git.getRepository().readRevertHead()).isNull();
    }

    /**
     * A revert that conflicts on V while Ignition saves W, which the reverted commit also changed:
     * JGit answers FAILED, still naming V as unmerged, and writes nothing, so W keeps the save.
     */
    @Test
    void aRevertJGitRefusesKeepsAFileSavedMeanwhileEvenWithAConflictListed() throws Exception {
        setUp(RepoLocator.Layout.SEPARATE);
        write(view, "{\"v\":2}");
        write(other, "{\"o\":2}");
        RevCommit c = commit("two");
        write(view, "{\"v\":3}");
        commit("three");

        Throwable t = org.assertj.core.api.Assertions.catchThrowable(() -> ProjectScope.revert(
                savingDuring(() -> save(other, "{\"mine\":1}")), repo, c.getName(), "alice", ""));

        assertThat(read(other)).isEqualTo("{\"mine\":1}");
        assertThat(read(view)).isEqualTo("{\"v\":3}");
        assertThat(git.getRepository().readRevertHead()).isNull();
        assertThat(t).hasMessageContaining("Nothing was changed");
    }

    /**
     * A conflicted cherry-pick of a commit that made the same change to S as this branch did: the
     * pick never checks or writes S, so undoing the conflict keeps a file Ignition saved there.
     */
    @Test
    void aConflictedCherryPickKeepsAFileSavedMeanwhileThatBothSidesChangedAlike() throws Exception {
        setUp(RepoLocator.Layout.SEPARATE);
        RevCommit c = onSide(() -> {
            write(view, "{\"v\":2}");
            write(other, "{\"o\":2}");
            return commit("theirs");
        });
        write(view, "{\"v\":3}");
        write(other, "{\"o\":2}");
        commit("ours");

        assertThatThrownBy(() -> PageCommit.cherryPick(savingDuring(() -> save(other, "{\"mine\":1}")), repo,
                c.getName(), "alice", "")).isInstanceOf(Refusal.class).hasMessageContaining("conflicts");

        assertThat(read(other)).isEqualTo("{\"mine\":1}");
        assertThat(read(view)).isEqualTo("{\"v\":3}");
        assertThat(git.getRepository().readCherryPickHead()).isNull();
    }

    /**
     * Abort of an open merge where both sides made the same change to S, saved while the merge is
     * open: S stays and is not named as put back.
     */
    @Test
    void abortMergeKeepsAFileSavedOnAPathBothSidesChangedAlike() throws Exception {
        setUp(RepoLocator.Layout.SEPARATE);
        RevCommit base = git.log().call().iterator().next();
        write(view, "{\"v\":2}");
        write(other, "{\"o\":2}");
        RevCommit theirs = commit("theirs");
        git.reset().setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD).setRef(base.getName()).call();
        write(view, "{\"v\":3}");
        write(other, "{\"o\":2}");
        commit("ours");
        assertThat(git.merge().include(theirs).call().getMergeStatus())
                .isEqualTo(org.eclipse.jgit.api.MergeResult.MergeStatus.CONFLICTING);
        write(other, "{\"mine\":1}");

        PageMerge.Aborted a = PageMerge.abort(git, "t");

        assertThat(a.changed()).containsExactly(view);
        assertThat(read(other)).isEqualTo("{\"mine\":1}");
        assertThat(read(view)).isEqualTo("{\"v\":3}");
        assertThat(git.getRepository().readMergeHeads()).isNull();
    }

    /** After an import, a reformatted file the next pull changes no longer refuses the merge. */
    @Test
    void reformattedFilesDoNotBlockTheNextMerge() throws Exception {
        setUp(RepoLocator.Layout.COMBINED);
        RevCommit base = git.log().call().iterator().next();
        write(view, "{\"v\":2}");
        RevCommit theirs = commit("theirs");
        git.reset().setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD).setRef(base.getName()).call();
        write(view, "{\n  \"v\": 1\n}");

        ProjectScope.restoreReformatted(git, theirs);

        assertThat(git.merge().include(theirs).call().getMergeStatus().isSuccessful()).isTrue();
        assertThat(read(view)).isEqualTo("{\"v\":2}");
    }
}

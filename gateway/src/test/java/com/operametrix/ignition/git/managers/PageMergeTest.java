package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.MergeResult;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.RepositoryState;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The conflict view's list, sides, resolve, finish and abort against a real merge, laid out as Combined. */
class PageMergeTest {

    @TempDir
    Path tmp;

    Git git;
    RepoLocator.Repo a;
    ObjectId mine;
    ObjectId theirs;

    @BeforeEach
    void setUp() throws Exception {
        git = Git.init().setDirectory(tmp.toFile()).setInitialBranch("main").call();
        write("projects/A/res/resource.json", "{\"v\":1}\n");
        write("projects/A/res/code.py", "x = 1\n");
        write("config/c.txt", "c\n");
        commit("base");
        git.branchCreate().setName("other").call();
        write("projects/A/res/resource.json", "{\"v\":2}\n");
        write("projects/A/res/code.py", "x = 2\n");
        write("config/c.txt", "c mine\n");
        mine = commit("mine");
        git.checkout().setName("other").call();
        write("projects/A/res/resource.json", "{\"v\":3}\n");
        write("projects/A/res/code.py", "x = 3\n");
        write("config/c.txt", "c theirs\n");
        write("projects/A/new.txt", "new\n");
        theirs = commit("theirs");
        git.checkout().setName("main").call();
        MergeResult m = git.merge().include(theirs).setMessage("Merge other").call();
        assertThat(m.getMergeStatus()).isEqualTo(MergeResult.MergeStatus.CONFLICTING);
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

    private RevCommit commit(String m) throws Exception {
        git.add().addFilepattern(".").call();
        return git.commit().setMessage(m).setAuthor("t", "t@example.com").setCommitter("t", "t@example.com").call();
    }

    @Test
    void listsConflictsByResourceWithOutsideFilesMarked() throws Exception {
        PageMerge.State s = PageMerge.state(git, a);

        assertThat(s.merging()).isTrue();
        assertThat(s.theirs()).isEqualTo(theirs.name());
        assertThat(s.conflicts()).extracting(PageMerge.Group::path).containsExactly("/config/c.txt", "res");
        assertThat(s.conflicts().get(1).files()).containsExactly("res/code.py", "res/resource.json");
    }

    @Test
    void sidesComeFromTheIndexStages() throws Exception {
        PageMerge.Sides sd = PageMerge.sides(git, a, "res/code.py");

        assertThat(sd.base()).isEqualTo("x = 1\n");
        assertThat(sd.ours()).isEqualTo("x = 2\n");
        assertThat(sd.theirs()).isEqualTo("x = 3\n");
        assertThat(sd.merged()).contains("<<<<<<<");
        assertThatThrownBy(() -> PageMerge.sides(git, a, "res/missing.py")).isInstanceOf(Refusal.class);
        assertThatThrownBy(() -> PageMerge.sides(git, a, "/projects/B/x.txt")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void resolveThenFinishMakesTheMergeCommit() throws Exception {
        PageMerge.resolve(git, a, List.of("res/resource.json"), "theirs", null);
        assertThatThrownBy(() -> PageMerge.resolve(git, a, List.of("res/code.py"), "merged", "<<<<<<< x\n"))
                .isInstanceOf(Refusal.class);
        assertThatThrownBy(() -> PageMerge.finish(git, "alice", "a@example.com")).isInstanceOf(Refusal.class);
        PageMerge.resolve(git, a, List.of("res/code.py"), "merged", "x = 23\n");
        PageMerge.resolve(git, a, List.of("/config/c.txt"), "ours", null);

        PageMerge.Finished f = PageMerge.finish(git, "alice", "a@example.com");

        assertThat(f.commit().getParents()).extracting(RevCommit::getId).containsExactly(mine, theirs);
        assertThat(f.commit().getAuthorIdent().getName()).isEqualTo("alice");
        assertThat(read("projects/A/res/resource.json")).isEqualTo("{\"v\":3}\n");
        assertThat(read("projects/A/res/code.py")).isEqualTo("x = 23\n");
        assertThat(read("config/c.txt")).isEqualTo("c mine\n");
        assertThat(read("projects/A/new.txt")).isEqualTo("new\n");
        assertThat(f.changed()).containsExactlyInAnyOrder("projects/A/res/resource.json", "projects/A/res/code.py",
                "projects/A/new.txt");
        assertThat(git.getRepository().getRepositoryState()).isEqualTo(RepositoryState.SAFE);
        assertThat(git.status().call().isClean()).isTrue();
    }

    @Test
    void abortPutsTheFilesBackAndKeepsABackup() throws Exception {
        PageMerge.resolve(git, a, List.of("res/code.py"), "theirs", null);

        PageMerge.Aborted ab = PageMerge.abort(git, "alice");

        assertThat(git.getRepository().resolve("HEAD")).isEqualTo(mine);
        assertThat(git.getRepository().getRepositoryState()).isEqualTo(RepositoryState.SAFE);
        assertThat(git.status().call().isClean()).isTrue();
        assertThat(read("projects/A/res/code.py")).isEqualTo("x = 2\n");
        assertThat(read("projects/A/new.txt")).isNull();
        assertThat(new String(git.getRepository().open(TreeWalkHelper.blob(git, ab.backup(), "projects/A/res/code.py"))
                .getBytes())).isEqualTo("x = 3\n");
        assertThatThrownBy(() -> PageMerge.abort(git, "alice")).isInstanceOf(Refusal.class);
    }

    /** The index's entries of a file, "stage:blob". */
    private List<String> index(String path) throws Exception {
        List<String> out = new java.util.ArrayList<>();
        var dc = git.getRepository().readDirCache();
        for (int i = 0; i < dc.getEntryCount(); i++) {
            if (dc.getEntry(i).getPathString().equals(path)) {
                out.add(dc.getEntry(i).getStage() + ":" + dc.getEntry(i).getObjectId().name());
            }
        }
        return out;
    }

    private String staged(ObjectId commit, String path) throws Exception {
        return "0:" + TreeWalkHelper.blob(git, commit.name(), path).name();
    }

    @Test
    void theDesignersOtherSideCanBeTakenAfterTheFirst() throws Exception {
        String py = "projects/A/res/code.py";
        String cfg = "config/c.txt";

        GitManager.resolveConflict(tmp, py, "OURS");
        assertThat(read(py)).isEqualTo("x = 2\n");
        GitManager.resolveConflict(tmp, py, "THEIRS");
        assertThat(read(py)).isEqualTo("x = 3\n");
        assertThat(index(py)).containsExactly(staged(theirs, py));

        GitManager.resolveConflict(tmp, cfg, "THEIRS");
        assertThat(read(cfg)).isEqualTo("c theirs\n");
        GitManager.resolveConflict(tmp, cfg, "OURS");
        assertThat(read(cfg)).isEqualTo("c mine\n");
        assertThat(index(cfg)).containsExactly(staged(mine, cfg));
    }

    @Test
    void theDesignerNamesAResolvedFileOutsideTheProjectAndNothingTheMergeDidNotConflictIn() {
        GitManager.resolveConflict(tmp, "config/c.txt", "OURS");

        assertThat(GitManager.mergeConflicts(tmp)).containsExactly("config/c.txt", "projects/A/res/code.py",
                "projects/A/res/resource.json");
        assertThatThrownBy(() -> GitManager.resolveConflict(tmp, "projects/A/new.txt", "OURS"))
                .isInstanceOf(Refusal.class);
    }

    @Test
    void aSideThatDeletedTheFileLeavesNoFileAndTheOtherSideBringsItBack() throws Exception {
        git.reset().setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD).setRef(mine.name()).call();
        String py = "projects/A/res/code.py";
        git.rm().addFilepattern(py).call();
        git.commit().setMessage("mine deletes").setAuthor("t", "t@example.com").setCommitter("t", "t@example.com").call();
        assertThat(git.merge().include(theirs).setMessage("Merge other").call().getConflicts()).containsKey(py);

        GitManager.resolveConflict(tmp, py, "OURS");
        assertThat(read(py)).isNull();
        assertThat(index(py)).isEmpty();
        GitManager.resolveConflict(tmp, py, "THEIRS");
        assertThat(read(py)).isEqualTo("x = 3\n");
        GitManager.resolveConflict(tmp, py, "OURS");
        assertThat(read(py)).isNull();
        assertThat(index(py)).isEmpty();
    }

    /** A file's blob at a ref. */
    static final class TreeWalkHelper {
        static ObjectId blob(Git git, String ref, String path) throws Exception {
            var r = git.getRepository();
            try (var w = new org.eclipse.jgit.revwalk.RevWalk(r);
                 var tw = org.eclipse.jgit.treewalk.TreeWalk.forPath(r, path, w.parseCommit(r.resolve(ref)).getTree())) {
                return tw.getObjectId(0);
            }
        }
    }
}

package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.transport.RefSpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * File flow against a real clone and its remote: which version of each resource the working tree,
 * HEAD and origin/main hold, after edits, a commit not pushed and a commit only on the remote.
 */
class FileFlowTest {

    @TempDir
    Path tmp;

    Path work;
    Git git;

    @BeforeEach
    void setUp() throws Exception {
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setDirectory(bare.toFile()).setInitialBranch("main").call().close();
        Path seed = tmp.resolve("seed");
        try (Git s = Git.init().setDirectory(seed.toFile()).setInitialBranch("main").call()) {
            for (String r : new String[] {"A", "B", "C", "E", "F"}) {
                view(seed, "views/" + r, "1");
            }
            view(seed, "projects/Q/views/Z", "1");
            commit(s, "base");
            s.remoteAdd().setName("origin").setUri(new org.eclipse.jgit.transport.URIish(bare.toUri().toString())).call();
            s.push().setRemote("origin").setRefSpecs(new RefSpec("main")).call();
        }
        work = tmp.resolve("work");
        git = Git.cloneRepository().setURI(bare.toUri().toString()).setDirectory(work.toFile()).setBranch("main").call();
    }

    @AfterEach
    void tearDown() {
        git.close();
    }

    private static void view(Path root, String res, String text) throws Exception {
        Path d = root.resolve(res);
        Files.createDirectories(d);
        Files.writeString(d.resolve("resource.json"), "{}");
        Files.writeString(d.resolve("view.json"), "{\"v\":\"" + text + "\"}");
    }

    private static void commit(Git g, String message) throws Exception {
        g.add().addFilepattern(".").call();
        g.add().addFilepattern(".").setUpdate(true).call();
        g.commit().setMessage(message).setAuthor("t", "t@x").setCommitter("t", "t@x").call();
    }

    private static Map<String, String> rows(FileFlow.Flow f) {
        return f.rows().stream().collect(Collectors.toMap(FileFlow.Row::path,
                r -> r.base() + ": " + r.uncommitted() + " " + r.local() + " " + r.remote()));
    }

    @Test
    void eachResourceShowsWhichVersionIsUncommittedCommittedAndOnTheRemote() throws Exception {
        // Someone else pushes a change to C.
        Path other = tmp.resolve("other");
        try (Git o = Git.cloneRepository().setURI(tmp.resolve("remote.git").toUri().toString())
                .setDirectory(other.toFile()).setBranch("main").call()) {
            view(other, "views/C", "theirs");
            commit(o, "their C");
            o.push().call();
        }
        git.fetch().call();
        // Here: B committed, not pushed; A edited and D new, uncommitted; E deleted; F untouched.
        view(work, "views/B", "2");
        commit(git, "B 2");
        view(work, "views/A", "2");
        view(work, "views/D", "1");
        org.eclipse.jgit.util.FileUtils.delete(work.resolve("views/E").toFile(), org.eclipse.jgit.util.FileUtils.RECURSIVE);
        // B edited again on top of its unpushed commit.
        view(work, "views/B", "3");

        FileFlow.Flow f = FileFlow.of(git, new RepoLocator.Repo(work, ""), "origin", null);

        assertThat(f.branch()).isEqualTo("main");
        assertThat(f.upstream()).isEqualTo("origin/main");
        assertThat(f.ahead()).isEqualTo(1);
        assertThat(f.behind()).isEqualTo(1);
        assertThat(rows(f)).containsExactlyInAnyOrderEntriesOf(Map.of(
                "views/A", "v1: v2 v1 v1",
                "views/B", "v1: v3 v2 v1",
                "views/C", "v1: v1 v1 v2",
                "views/D", "null: v1 null null",
                "views/E", "v1: null v1 v1"));
    }

    @Test
    void aCommitThenAPushMovesTheVersionAlongUntilTheRowIsGone() throws Exception {
        RepoLocator.Repo repo = new RepoLocator.Repo(work, "");
        view(work, "views/A", "2");
        assertThat(rows(FileFlow.of(git, repo, "origin", null))).containsExactly(Map.entry("views/A", "v1: v2 v1 v1"));
        commit(git, "A 2");
        assertThat(rows(FileFlow.of(git, repo, "origin", null))).containsExactly(Map.entry("views/A", "v1: v2 v2 v1"));
        git.push().call();
        assertThat(FileFlow.of(git, repo, "origin", null).rows()).isEmpty();
    }

    @Test
    void inCombinedOnlyTheProjectsResourcesAreListedProjectRelative() throws Exception {
        view(work, "projects/Q/views/Z", "2");
        view(work, "views/A", "2");

        FileFlow.Flow f = FileFlow.of(git, new RepoLocator.Repo(work, "projects/Q/"), "origin", null);

        assertThat(rows(f)).containsExactly(Map.entry("views/Z", "v1: v2 v1 v1"));
    }

    @Test
    void aBranchTheRemoteDoesNotHaveListsOnlyUncommittedWithNoRemoteVersion() throws Exception {
        git.checkout().setCreateBranch(true).setName("feature").call();
        view(work, "views/B", "2");
        commit(git, "B on feature");
        view(work, "views/A", "2");

        FileFlow.Flow f = FileFlow.of(git, new RepoLocator.Repo(work, ""), "origin", null);

        assertThat(f.upstream()).isNull();
        assertThat(rows(f)).containsExactly(Map.entry("views/A", "v1: v2 v1 null"));
    }
}

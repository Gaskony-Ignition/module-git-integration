package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Which tags go with a push, against a real repository. */
class TagPushTest {

    @TempDir
    Path tmp;

    Git git;
    RevCommit one;
    RevCommit two;
    RevCommit side;

    @BeforeEach
    void setUp() throws Exception {
        git = Git.init().setDirectory(tmp.toFile()).setInitialBranch("main").call();
        one = commit("one");
        two = commit("two");
        git.checkout().setCreateBranch(true).setName("side").setStartPoint(one).call();
        side = commit("side");
        git.checkout().setName("main").call();
        git.tag().setName("v1").setObjectId(one).setAnnotated(false).call();
        git.tag().setName("v2").setObjectId(two).setMessage("two").call();
        git.tag().setName("off-branch").setObjectId(side).setAnnotated(false).call();
    }

    @AfterEach
    void tearDown() {
        git.close();
    }

    private RevCommit commit(String text) throws Exception {
        Files.writeString(tmp.resolve("a.txt"), text);
        git.add().addFilepattern(".").call();
        return git.commit().setMessage(text).setAuthor("t", "t@example.com").setCommitter("t", "t@example.com").call();
    }

    private ObjectId tagId(String name) throws Exception {
        return git.getRepository().exactRef("refs/tags/" + name).getObjectId();
    }

    @Test
    void sendsTheTagsOnTheBranchTheRemoteLacks() throws Exception {
        TagPush.Plan p = TagPush.plan(git.getRepository(), two, Map.of());
        assertThat(p.send()).containsExactly("v1", "v2");
        assertThat(p.conflicts()).isEmpty();
    }

    @Test
    void skipsATagTheRemoteHasAtTheSameObject() throws Exception {
        TagPush.Plan p = TagPush.plan(git.getRepository(), two, Map.of("v2", tagId("v2")));
        assertThat(p.send()).containsExactly("v1");
    }

    @Test
    void aTagTheRemoteHasElsewhereIsAConflict() throws Exception {
        TagPush.Plan p = TagPush.plan(git.getRepository(), two, Map.of("v1", two.getId()));
        assertThat(p.conflicts()).containsExactly("v1");
        assertThat(p.send()).containsExactly("v2");
    }

    @Test
    void onlyCommitsTheTipContains() throws Exception {
        TagPush.Plan p = TagPush.plan(git.getRepository(), one, Map.of());
        assertThat(p.send()).containsExactly("v1");
    }
}

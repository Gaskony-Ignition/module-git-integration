package com.operametrix.ignition.git.managers;

import com.inductiveautomation.ignition.common.gson.Gson;
import com.inductiveautomation.ignition.common.gson.JsonArray;
import com.inductiveautomation.ignition.common.gson.JsonObject;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.transport.RefSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PullRequestsTest {

    @Test
    void repoOfReadsHttpsAndScpUrls() {
        assertThat(PullRequests.repoOf("https://github.com/acme/site.git")).containsExactly("github.com", "acme/site");
        assertThat(PullRequests.repoOf("git@ghe.corp.example:acme/site.git")).containsExactly("ghe.corp.example", "acme/site");
        assertThat(PullRequests.repoOf("https://github.com/acme")).isNull();
        // GitHub's SSH over port 443 is github.com, so it gets api.github.com.
        assertThat(PullRequests.repoOf("ssh://git@ssh.github.com:443/acme/site.git")).containsExactly("github.com", "acme/site");
    }

    @Test
    void apiBaseNeverAssumesGithubDotCom() {
        assertThat(PullRequests.apiBase("github.com", List.of("github.com"), "")).isEqualTo("https://api.github.com");
        assertThat(PullRequests.apiBase("ghe.corp", List.of("github.com", "ghe.corp"), null)).isEqualTo("https://ghe.corp/api/v3");
        assertThat(PullRequests.apiBase("git.corp", List.of("github.com"), null)).isNull();
        assertThat(PullRequests.apiBase("git.corp", List.of(), "https://api.git.corp/v3/")).isEqualTo("https://api.git.corp/v3");
    }

    private static JsonArray prs(String json) {
        return new Gson().fromJson(json, JsonArray.class);
    }

    @Test
    void summariseKeepsOwnRepoBranchesAndPrefersTheOpenPr() {
        var out = PullRequests.summarise(prs("""
                [{"number":9,"state":"closed","merged_at":"2026-12-01T00:00:00Z","title":"old","html_url":"u9",
                  "head":{"ref":"x","repo":{"full_name":"acme/site"}},"base":{"ref":"trunk"}},
                 {"number":8,"state":"open","merged_at":null,"title":"new","html_url":"u8","draft":true,
                  "head":{"ref":"x","repo":{"full_name":"acme/site"}},"base":{"ref":"trunk"}},
                 {"number":7,"state":"open","merged_at":null,"title":"fork","html_url":"u7",
                  "head":{"ref":"y","repo":{"full_name":"someone/site"}},"base":{"ref":"trunk"}},
                 {"number":6,"state":"closed","merged_at":null,"title":"dropped","html_url":"u6",
                  "head":{"ref":"z","repo":{"full_name":"acme/site"}},"base":{"ref":"trunk"}}]
                """), "acme/site");
        assertThat(out).containsOnlyKeys("x", "z");
        assertThat(out.get("x").number()).isEqualTo(8);
        assertThat(out.get("x").draft()).isTrue();
        assertThat(out.get("x").base()).isEqualTo("trunk");
        assertThat(out.get("z").state()).isEqualTo("closed");
    }

    @Test
    void aSquashMergedPrCountsAsMerged() {
        var out = PullRequests.summarise(prs("""
                [{"number":3,"state":"closed","merged_at":"2026-12-02T00:00:00Z","title":"t","html_url":"u",
                  "head":{"ref":"feat","repo":{"full_name":"acme/site"}},"base":{"ref":"main"}}]
                """), "acme/site");
        assertThat(out.get("feat").state()).isEqualTo("merged");
    }

    @Test
    void foldSaysFailingBeforePending() {
        JsonObject runs = new Gson().fromJson(
                "{\"check_runs\":[{\"conclusion\":null},{\"conclusion\":\"failure\"}]}", JsonObject.class);
        assertThat(PullRequests.fold(runs, null)).isEqualTo("failing");
        JsonObject pend = new Gson().fromJson("{\"check_runs\":[{\"conclusion\":null},{\"conclusion\":\"success\"}]}", JsonObject.class);
        assertThat(PullRequests.fold(pend, null)).isEqualTo("pending");
        assertThat(PullRequests.fold(null, null)).isEqualTo("none");
        JsonObject ok = new Gson().fromJson("{\"check_runs\":[{\"conclusion\":\"success\"}]}", JsonObject.class);
        assertThat(PullRequests.fold(ok, null)).isEqualTo("passing");
    }

    @Test
    void mergedBadgeUsesTheRemoteDefaultBranchNotTheCheckedOutOne(@TempDir Path tmp) throws Exception {
        Path bare = tmp.resolve("r.git");
        Git.init().setBare(true).setDirectory(bare.toFile()).setInitialBranch("trunk").call().close();
        try (Git g = Git.cloneRepository().setURI(bare.toUri().toString()).setDirectory(tmp.resolve("w").toFile()).call()) {
            Files.writeString(tmp.resolve("w/a"), "1");
            g.add().addFilepattern(".").call();
            g.commit().setMessage("1").setAuthor("t", "t@x").setCommitter("t", "t@x").call();
            g.branchRename().setNewName("trunk").call();
            g.push().setRemote("origin").setRefSpecs(new RefSpec("trunk")).call();
            g.checkout().setCreateBranch(true).setName("task-1").call();
            Files.writeString(tmp.resolve("w/a"), "2");
            g.commit().setAll(true).setMessage("2").setAuthor("t", "t@x").setCommitter("t", "t@x").call();
            // task-1 is checked out and ahead of trunk: not merged, though it is "merged into itself".
            g.getRepository().getConfig().setString("remote", "origin", "fetch", "+refs/heads/*:refs/remotes/origin/*");
            g.fetch().setRemote("origin").call();
            g.getRepository().getConfig().setString("gitmodule", "remote", "defaultBranch", "trunk");
            assertThat(BranchHygiene.defaultBase(g.getRepository())).isEqualTo("origin/trunk");
            assertThat(BranchHygiene.mergedIntoDefault(g.getRepository(), "task-1")).isNull();
            g.checkout().setName("trunk").call();
            g.merge().include(g.getRepository().resolve("task-1")).call();
            g.push().setRemote("origin").setRefSpecs(new RefSpec("trunk")).call();
            g.fetch().setRemote("origin").call();
            assertThat(BranchHygiene.mergedIntoDefault(g.getRepository(), "task-1")).isEqualTo("origin/trunk");
            assertThat(BranchHygiene.mergedIntoDefault(g.getRepository(), "trunk")).isNull();
        }
    }
}

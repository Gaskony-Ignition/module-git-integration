package com.operametrix.ignition.git;

import com.inductiveautomation.ignition.common.gson.JsonParser;
import com.inductiveautomation.ignition.common.resourcecollection.json.ProjectEncoder;
import com.inductiveautomation.ignition.gateway.project.ProjectManager;
import com.operametrix.ignition.git.managers.PracticeProject;
import com.operametrix.ignition.git.managers.ProjectBackup;
import com.operametrix.ignition.git.managers.PullGuard;
import com.operametrix.ignition.git.managers.TestDataDir;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.URIish;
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
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * The link of a project to a remote with commits, from the first checkout to the answer the page
 * gets: the project is loaded before its history is fetched, and a failure after the files were
 * replaced is answered with that and with where the copy of the folder is. The remote is the
 * practice project's own origin, the one remote that needs no stored credential.
 */
class LinkAnswerTest {

    static final String P = PracticeProject.NAME;

    @TempDir
    Path data;

    Path project;
    Path origin;
    Git git;
    final List<String> loaded = new ArrayList<>();
    /** The projects the gateway knows. */
    List<String> known = List.of();

    @BeforeEach
    void setUp() throws Exception {
        // A gateway that does not know the project yet, so loading it is a project scan.
        ProjectManager projects = (ProjectManager) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {ProjectManager.class}, (proxy, m, args) -> switch (m.getName()) {
                    case "getNames" -> known;
                    case "requestScan" -> {
                        loaded.add(Files.readString(project.resolve("project.json")));
                        yield CompletableFuture.completedFuture(null);
                    }
                    // What the scan read: the project as it is on disk.
                    case "getManifests" -> Map.of(P, new ProjectEncoder().resourceCollectionManifestFromJson(
                            Files.readString(project.resolve("project.json"))));
                    case "find" -> java.util.Optional.empty();
                    default -> throw new UnsupportedOperationException(m.getName());
                });
        Map<String, Object> managers = new java.util.HashMap<>();
        managers.put("getProjectManager", projects);
        managers.put("getTagManager", null);
        TestDataDir.install(data, managers);

        origin = PracticeProject.origin(data);
        try (Git o = Git.init().setDirectory(origin.toFile()).setInitialBranch("main").call()) {
            for (int i = 1; i <= 2; i++) {
                Files.writeString(origin.resolve("project.json"), "{\"title\":\"remote " + i + "\"}");
                o.add().addFilepattern(".").call();
                o.commit().setMessage("c" + i).setAuthor("t", "t@x").setCommitter("t", "t@x").call();
            }
        }
        project = Files.createDirectories(PracticeProject.folder(data));
        Files.writeString(project.resolve("project.json"), "{\"title\":\"mine\"}");
        git = Git.init().setDirectory(project.toFile()).setInitialBranch("main").call();
        git.remoteAdd().setName("origin").setUri(new URIish(PracticeProject.originUrl(data))).call();
        // As checkoutRemote: the branch's tip only.
        git.fetch().setRemote("origin").setDepth(1)
                .setRefSpecs(new RefSpec("+refs/heads/main:refs/remotes/origin/main")).call();
    }

    @AfterEach
    void tearDown() throws Exception {
        git.close();
        TestDataDir.clear();
    }

    void link() throws Exception {
        checkout("main", true);
    }

    void checkout(String branch, boolean newLink) throws Exception {
        new GatewayScriptModule(GatewayHook.getContext())
                .setupGitFromRemoteRepo(P, "admin", "origin", branch, git, newLink);
    }

    /** What the page shows of an answer: the error up to the raw exception kept for its console. */
    static String shown(Exception e) {
        jakarta.servlet.http.HttpServletResponse resp = (jakarta.servlet.http.HttpServletResponse)
                Proxy.newProxyInstance(LinkAnswerTest.class.getClassLoader(),
                        new Class<?>[] {jakarta.servlet.http.HttpServletResponse.class}, (proxy, m, args) -> null);
        String m = JsonParser.parseString(new GatewayHook().error(resp, e)).getAsJsonObject()
                .get("error").getAsString();
        return m.contains(PullGuard.DETAILS) ? m.substring(0, m.indexOf(PullGuard.DETAILS)) : m;
    }

    /** The folder backup as the page names it: below the data folder. */
    String onlyBackup() throws Exception {
        List<String> all = ProjectBackup.list(P);
        assertThat(all).hasSize(1);
        assertThat(data.resolve(all.get(0)).resolve("project.json")).hasContent("{\"title\":\"mine\"}");
        return "var/git-release/kept/" + P + "/" + Path.of(all.get(0)).getFileName();
    }

    @Test
    void theLinkLoadsTheProjectAndFetchesItsWholeHistory() throws Exception {
        assertThat(git.getRepository().getObjectDatabase().getShallowCommits()).isNotEmpty();

        link();

        // Asked twice, the second being the scan that surely began after the files were there.
        assertThat(loaded).containsExactly("{\"title\":\"remote 2\"}", "{\"title\":\"remote 2\"}");
        assertThat(git.log().call()).hasSize(2);
    }

    @Test
    void aFailedHistoryFetchLeavesTheProjectLoadedAndTheAnswerNamesTheBackup() throws Exception {
        // The remote goes away once its branch is here: only the history fetch asks it again.
        Files.move(origin, data.resolve("gone"));

        Exception failed = catchThrowableOfType(Exception.class, this::link);

        assertThat(loaded).as("loaded before the history was fetched")
                .containsExactly("{\"title\":\"remote 2\"}", "{\"title\":\"remote 2\"}");
        assertThat(shown(failed)).contains("now has origin/main's files")
                .contains("the project folder as it was is kept for 7 days at " + onlyBackup())
                .endsWith("; the project has no repository yet, link it again to finish");
    }

    /** A Pull on a repository with no commit keeps that repository: nothing to link again. */
    @Test
    void aPullWhoseHistoryFetchFailsDoesNotAskForANewLink() throws Exception {
        Files.move(origin, data.resolve("gone"));

        Exception failed = catchThrowableOfType(Exception.class, () -> checkout("main", false));

        assertThat(shown(failed)).endsWith("kept for 7 days at " + onlyBackup());
    }

    /** The first checkout itself failing after the copy (here its branch was never fetched). */
    @Test
    void aFailedFirstCheckoutIsAnsweredWithTheBackup() throws Exception {
        Exception failed = catchThrowableOfType(Exception.class, () -> checkout("never-fetched", true));

        assertThat(shown(failed)).contains("the project folder as it was is kept for 7 days at " + onlyBackup());
    }

    /** The call the Designer names the new backup from. */
    @Test
    void theDesignerIsGivenTheBackupsBelowTheDataFolder() throws Exception {
        known = List.of(P);
        Path made = ProjectBackup.copyAside(P, project);

        assertThat(new GatewayScriptModule(GatewayHook.getContext()).projectBackups(P))
                .containsExactly("var/git-release/kept/" + P + "/" + made.getFileName());
    }

    @Test
    void projectInitNamesTheNewBackupBelowTheDataFolder() throws Exception {
        ProjectBackup.copyAside(P, project);
        List<String> before = ProjectBackup.list(P);
        assertThat(GatewayHook.newBackup(before, ProjectBackup.list(P))).isNull();

        Path made = ProjectBackup.copyAside(P, project);

        assertThat(GatewayHook.newBackup(before, ProjectBackup.list(P)))
                .isEqualTo("var/git-release/kept/" + P + "/" + made.getFileName());
    }
}

package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.CreateBranchCommand;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.transport.RefSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The practice project against real repositories: its seed, the coach's steps, Start over, layouts. */
class PracticeProjectTest {

    @TempDir
    Path data;

    static final Instant NOW = Instant.parse("2026-12-18T03:00:00Z");
    static final PersonIdent LEARNER = new PersonIdent("admin", "admin@example.com");

    private Path project() {
        return PracticeProject.folder(data);
    }

    private Path main() {
        return project().resolve("com.inductiveautomation.perspective/views/Main/view.json");
    }

    private Repository origin() throws Exception {
        return new FileRepositoryBuilder().setGitDir(PracticeProject.origin(data).toFile()).setMustExist(true).build();
    }

    private Map<String, Boolean> steps() throws Exception {
        return PracticeProject.state(data).steps().stream()
                .collect(Collectors.toMap(PracticeProject.Step::id, PracticeProject.Step::done));
    }

    private static List<String> log(Repository r, String ref) throws Exception {
        List<String> out = new ArrayList<>();
        try (Git g = new Git(r)) {
            for (RevCommit c : g.log().add(r.resolve(ref)).call()) {
                out.add(c.getAuthorIdent().getName() + ": " + c.getShortMessage());
            }
        }
        return out;
    }

    @Test
    void createBuildsTheProjectWithSeededHistoryAndItsOwnOrigin() throws Exception {
        PracticeProject.create(data, NOW, false);

        assertThat(PracticeProject.exists(data)).isTrue();
        assertThat(project().resolve("project.json")).exists();
        assertThat(Files.readString(main())).contains("North pump station").contains("Pump 1: running");
        try (Git g = Git.open(project().toFile())) {
            Repository r = g.getRepository();
            assertThat(r.getBranch()).isEqualTo("main");
            assertThat(log(r, "HEAD")).containsExactly("Ada: Name the station North",
                    "Grace: Show whether pump 1 is running", "Ada: Start the practice project");
            RevCommit first = g.log().add(r.resolve("HEAD")).call().iterator().next();
            assertThat(first.getAuthorIdent().getWhenAsInstant()).isEqualTo(NOW.minus(Duration.ofDays(7)));
            // Grace's branch is on origin only, so switching to it is a step to take.
            assertThat(r.getRefDatabase().getRefsByPrefix(Constants.R_HEADS)).extracting(x -> x.getName())
                    .containsExactly("refs/heads/main");
            assertThat(r.resolve("refs/remotes/origin/blue-header")).isNotNull();
            assertThat(r.resolve("refs/remotes/origin/main")).isEqualTo(r.resolve("HEAD"));
            assertThat(r.getConfig().getString("branch", "main", "merge")).isEqualTo("refs/heads/main");
            assertThat(r.getConfig().getString("remote", "origin", "url")).isEqualTo(PracticeProject.originUrl(data));
            assertThat(IgnitionReformat.realChanges(r, g.status().call())).isEmpty();
        }
        try (Repository o = origin()) {
            assertThat(log(o, "refs/heads/blue-header").get(0)).isEqualTo("Grace: Try a blue header");
            assertThat(o.resolve("refs/tags/v1.0^{commit}")).isEqualTo(o.resolve("refs/heads/main"));
        }
        PracticeProject.State st = PracticeProject.state(data);
        assertThat(st.exists()).isTrue();
        assertThat(st.steps()).extracting(PracticeProject.Step::id)
                .containsExactly("edit", "commit", "push", "pull", "branch");
        assertThat(steps()).doesNotContainValue(true);
        // Nothing left behind from the build.
        try (var s = Files.list(data.resolve(PracticeProject.WORK_DIR))) {
            assertThat(s.map(p -> p.getFileName().toString())).containsExactly("origin.git");
        }
    }

    @Test
    void theCoachFollowsEditCommitPushPullAndBranch() throws Exception {
        PracticeProject.create(data, NOW, false);
        try (Git g = Git.open(project().toFile())) {
            Files.writeString(main(), Files.readString(main()).replace("North pump station", "South pump station"));
            assertThat(steps()).containsEntry("edit", true).containsEntry("commit", false);

            g.add().addFilepattern(".").call();
            g.commit().setMessage("Rename to South").setAuthor(LEARNER).setCommitter(LEARNER).call();
            assertThat(steps()).containsEntry("edit", true).containsEntry("commit", true).containsEntry("push", false);

            g.push().setRemote("origin").setRefSpecs(new RefSpec("main:main")).call();
            assertThat(steps()).containsEntry("push", true).containsEntry("pull", false);

            String said = PracticeProject.teammatePush(data, NOW);
            assertThat(said).isEqualTo("Grace pushed \"Add shift note 1\" to origin/main.");
            assertThat(PracticeProject.state(data).teammatePushes()).isEqualTo(1);
            try (Repository o = origin()) {
                assertThat(log(o, "refs/heads/main").subList(0, 2))
                        .containsExactly("Grace: Add shift note 1", "admin: Rename to South");
            }
            // On origin is not in main: it takes a fetch and a pull.
            assertThat(steps()).containsEntry("pull", false);
            g.fetch().setRemote("origin").call();
            assertThat(steps()).containsEntry("pull", false);
            g.pull().call();
            assertThat(steps()).containsEntry("pull", true).containsEntry("branch", false);
            assertThat(project().resolve("com.inductiveautomation.perspective/views/Notes/view.json")).exists();

            g.checkout().setCreateBranch(true).setName("blue-header").setStartPoint("origin/blue-header")
                    .setUpstreamMode(CreateBranchCommand.SetupUpstreamMode.TRACK).call();
            assertThat(steps()).doesNotContainValue(false);

            PracticeProject.teammatePush(data, NOW);
            try (Repository o = origin()) {
                assertThat(log(o, "refs/heads/main").get(0)).isEqualTo("Grace: Add shift note 2");
            }
        }
    }

    @Test
    void startOverRebuildsAndCreateRefusesWhatIsAlreadyThere() throws Exception {
        PracticeProject.create(data, NOW, false);
        try (Git g = Git.open(project().toFile())) {
            Files.writeString(main(), "{}");
            g.add().addFilepattern(".").call();
            g.commit().setMessage("mine").setAuthor(LEARNER).setCommitter(LEARNER).call();
            g.push().setRemote("origin").setRefSpecs(new RefSpec("main:main")).call();
        }
        assertThat(steps()).containsEntry("push", true);
        assertThatThrownBy(() -> PracticeProject.create(data, NOW, false))
                .isInstanceOf(Refusal.class).hasMessageContaining("Start over");

        PracticeProject.create(data, NOW, true);
        assertThat(Files.readString(main())).contains("North pump station");
        assertThat(steps()).doesNotContainValue(true);
        try (Repository o = origin()) {
            assertThat(log(o, "refs/heads/main").get(0)).isEqualTo("Ada: Name the station North");
        }
    }

    @Test
    void aGitPracticeProjectThatIsNotOursIsLeftAlone() throws Exception {
        Files.createDirectories(project());
        Files.writeString(project().resolve("project.json"), "{\"title\":\"someone's\"}");
        assertThat(PracticeProject.state(data).foreign()).isTrue();
        assertThatThrownBy(() -> PracticeProject.create(data, NOW, true))
                .isInstanceOf(Refusal.class).hasMessageContaining("not the practice project");
        assertThat(Files.readString(project().resolve("project.json"))).isEqualTo("{\"title\":\"someone's\"}");
        assertThatThrownBy(() -> PracticeProject.teammatePush(data, NOW)).isInstanceOf(Refusal.class);
    }

    @Test
    void onlyThePracticeOriginGoesWithoutACredential() {
        String own = PracticeProject.originUrl(data);
        assertThat(PracticeProject.ownsRemote(data, "Git_Practice", List.of(own))).isTrue();
        assertThat(PracticeProject.ownsRemote(data, "Git_Practice", List.of(own, "https://example.com/x.git")))
                .isFalse();
        assertThat(PracticeProject.ownsRemote(data, "Git_Practice", List.of("file://" + own))).isFalse();
        assertThat(PracticeProject.ownsRemote(data, "Git_Practice", List.of())).isFalse();
        assertThat(PracticeProject.ownsRemote(data, "Other", List.of(own))).isFalse();
    }

    @Test
    void inCombinedThePracticeProjectStaysItsOwnRepository() throws Exception {
        RepoLocator.Repo r = RepoLocator.forProject(data, "Git_Practice", RepoLocator.Layout.COMBINED);
        assertThat(r.scoped()).isFalse();
        assertThat(r.root()).isEqualTo(project());

        // A Separate gateway with the practice project and one other, switched to Combined and back.
        LayoutSwitchTest.write(data, ".gitignore", IgnoreRules.editManaged("", m -> List.of("/*", "!/config/",
                "!/.gitignore")));
        LayoutSwitchTest.write(data, "config/resources/core/a.json", "{\"a\":1}");
        try (Git g = Git.init().setDirectory(data.toFile()).call()) {
            g.add().addFilepattern(".").call();
            g.commit().setMessage("config").setAuthor(LayoutSwitchTest.GW).call();
        }
        LayoutSwitchTest.write(data, "projects/B/project.json", "{\"title\":\"B\"}");
        PracticeProject.create(data, NOW, false);
        ObjectId head;
        try (Git g = Git.open(project().toFile())) {
            head = g.getRepository().resolve("HEAD");
        }

        LayoutSwitch.Result c = LayoutSwitch.toCombined(data, LayoutSwitchTest.GW, "20261218-120000",
                LayoutSwitchTest.DIRTY);
        assertThat(c.archived()).isEmpty();
        assertThat(c.projects()).containsExactly("B");
        assertThat(PracticeProject.exists(data)).isTrue();
        try (Git g = Git.open(data.toFile())) {
            assertThat(g.status().call().isClean()).isTrue();
            assertThat(ProjectScope.changedFiles(g.getRepository(), g.getRepository().resolve("HEAD")))
                    .contains("projects/B/project.json")
                    .noneMatch(p -> p.startsWith("projects/Git_Practice"));
        }

        LayoutSwitch.Result s = LayoutSwitch.toSeparate(data, LayoutSwitchTest.GW, "20261218-120100", false,
                false, LayoutSwitchTest.DIRTY);
        assertThat(s.projects()).containsExactly("B");
        try (Git g = Git.open(project().toFile())) {
            assertThat(g.getRepository().resolve("HEAD")).isEqualTo(head);
        }
        assertThat(PracticeProject.exists(data)).isTrue();
    }

    @Test
    void anOldCombinedBlockGetsThePracticeRuleOnce() {
        List<String> old = List.of("/*", LayoutSwitch.BLOCK_START, "!/projects/", "/projects/**/.resources/",
                LayoutSwitch.BLOCK_END, LayoutSwitch.DATA_BIN);
        List<String> next = LayoutSwitch.withPracticeRule(old);
        assertThat(next).containsExactly("/*", LayoutSwitch.BLOCK_START, "!/projects/", "/projects/**/.resources/",
                "/projects/Git_Practice", LayoutSwitch.BLOCK_END, LayoutSwitch.DATA_BIN);
        assertThat(LayoutSwitch.withPracticeRule(next)).isNull();
        assertThat(LayoutSwitch.withPracticeRule(List.of("/*", "!/config/"))).isNull();
    }
}

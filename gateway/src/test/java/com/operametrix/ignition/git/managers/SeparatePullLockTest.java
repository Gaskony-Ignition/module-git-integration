package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.StatusCommand;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The Designer's Separate pull ({@link ProjectRemote#pullUnderLock}): the reformatted files go back
 * to HEAD's bytes under the project's writers' lock, with the merge, never before it. The {@code Git}
 * handed in records, at each {@code status()} ({@link ProjectScope#restoreReformatted} reads it first)
 * and {@code merge()}, whether the lock is held. The pull handed in records any transport it opens:
 * there must be none, as the lock would then be held for as long as the remote takes.
 */
class SeparatePullLockTest {

    @TempDir
    Path dir;

    @Test
    void theReformattedFilesGoBackUnderTheWritersLock() throws Exception {
        Path origin = dir.resolve("origin");
        Path clone = dir.resolve("clone");
        try (Git o = Git.init().setDirectory(origin.toFile()).setInitialBranch("main").call()) {
            Files.createDirectories(origin.resolve("views/V"));
            Files.writeString(origin.resolve("views/V/view.json"), "{\"v\":1}");
            o.add().addFilepattern(".").call();
            o.commit().setMessage("init").setAuthor("t", "t@x").setCommitter("t", "t@x").call();
            try (Git git = Git.cloneRepository().setURI(origin.toUri().toString()).setDirectory(clone.toFile()).call()) {
                Files.writeString(origin.resolve("views/V/view.json"), "{\"v\":2}");
                o.add().addFilepattern(".").call();
                o.commit().setMessage("two").setAuthor("t", "t@x").setCommitter("t", "t@x").call();
                git.fetch().call();
                // Ignition's rewrite of the file it imported: the same JSON, other bytes.
                Files.writeString(clone.resolve("views/V/view.json"), "{\n  \"v\": 1\n}\n");

                Object lock = new Object();
                List<Boolean> held = new ArrayList<>();
                List<Boolean> merges = new ArrayList<>();
                Git probe = new Git(git.getRepository()) {
                    @Override
                    public StatusCommand status() {
                        held.add(Thread.holdsLock(lock));
                        return super.status();
                    }

                    @Override
                    public org.eclipse.jgit.api.MergeCommand merge() {
                        merges.add(Thread.holdsLock(lock));
                        return super.merge();
                    }
                };

                List<String> network = new ArrayList<>();
                ProjectRemote.DesignerPull r = ProjectRemote.pullUnderLock(probe, "origin",
                        git.pull().setTransportConfigCallback(t -> network.add(t.getURI().toString())), lock);

                assertThat(held).containsExactly(true);
                assertThat(merges).containsExactly(true);
                assertThat(network).as("the network under the lock").isEmpty();
                assertThat(r.ok()).isTrue();
                assertThat(Files.readString(clone.resolve("views/V/view.json"))).isEqualTo("{\"v\":2}");
            }
        }
    }

    /** What a diverged pull makes is what JGit's pull makes: the same message, parents and conflicts. */
    @Test
    void aDivergedPullMergesAsGitPullDoesAndAConflictIsLeftOpen() throws Exception {
        Path origin = dir.resolve("origin");
        Path clone = dir.resolve("clone");
        try (Git o = Git.init().setDirectory(origin.toFile()).setInitialBranch("main").call()) {
            commit(o, origin, "a.txt", "1\n");
            String url = origin.toUri().toString();
            try (Git git = Git.cloneRepository().setURI(url).setDirectory(clone.toFile()).call();
                 Git twin = Git.cloneRepository().setURI(url).setDirectory(dir.resolve("twin").toFile()).call()) {
                commit(twin, dir.resolve("twin"), "c.txt", "ours\n");
                var theirs = commit(o, origin, "b.txt", "theirs\n");
                var ours = commit(git, clone, "c.txt", "ours\n");
                git.fetch().call();

                ProjectRemote.DesignerPull r = ProjectRemote.pullUnderLock(git, "origin", git.pull(), new Object());

                assertThat(r.ok()).isTrue();
                try (org.eclipse.jgit.revwalk.RevWalk w = new org.eclipse.jgit.revwalk.RevWalk(git.getRepository())) {
                    var head = w.parseCommit(git.getRepository().resolve("HEAD"));
                    assertThat(head.getParents()).extracting(p -> p.name()).containsExactly(ours.name(), theirs.name());
                    // The same pull by JGit in a twin of the clone.
                    twin.pull().call();
                    var byJGit = twin.getRepository().parseCommit(twin.getRepository().resolve("HEAD"));
                    assertThat(byJGit.getParentCount()).isEqualTo(2);
                    assertThat(head.getFullMessage()).isEqualTo(byJGit.getFullMessage()).contains(url);
                }

                commit(o, origin, "a.txt", "2\n");
                commit(git, clone, "a.txt", "3\n");
                git.fetch().call();
                ProjectRemote.DesignerPull c = ProjectRemote.pullUnderLock(git, "origin", git.pull(), new Object());
                assertThat(c.ok()).isFalse();
                assertThat(c.merge().getConflicts()).containsOnlyKeys("a.txt");
                assertThat(git.status().call().getConflicting()).containsExactly("a.txt");
            }
        }
    }

    /** {@code pull.rebase} is followed as {@code branch.<name>.rebase} is, which overrides it; no network either way. */
    @Test
    void aRepositorySetToRebaseIsRebasedAndAConflictChangesNothing() throws Exception {
        Path origin = dir.resolve("origin");
        Path clone = dir.resolve("clone");
        try (Git o = Git.init().setDirectory(origin.toFile()).setInitialBranch("main").call()) {
            commit(o, origin, "a.txt", "1\n");
            try (Git git = Git.cloneRepository().setURI(origin.toUri().toString()).setDirectory(clone.toFile()).call()) {
                var config = git.getRepository().getConfig();
                config.unset("branch", "main", "rebase");
                config.setString("pull", null, "rebase", "true");
                config.save();
                var theirs = commit(o, origin, "b.txt", "theirs\n");
                commit(git, clone, "c.txt", "ours\n");
                git.fetch().call();
                List<String> network = new ArrayList<>();

                assertThat(ProjectRemote.pullUnderLock(git, "origin", git.pull().setTransportConfigCallback(
                        t -> network.add(t.getURI().toString())), new Object()).ok()).isTrue();

                var head = git.getRepository().parseCommit(git.getRepository().resolve("HEAD"));
                assertThat(head.getParents()).extracting(p -> p.name()).containsExactly(theirs.name());
                assertThat(head.getFullMessage()).isEqualTo("c.txt");
                assertThat(network).isEmpty();

                commit(o, origin, "a.txt", "2\n");
                var ours = commit(git, clone, "a.txt", "3\n");
                git.fetch().call();
                assertThatThrownBy(() -> ProjectRemote.pullUnderLock(git, "origin", git.pull(), new Object()))
                        .isInstanceOf(Refusal.class).hasMessageContaining("a.txt").hasMessageContaining("Nothing was changed");
                assertThat(git.getRepository().getFullBranch()).isEqualTo("refs/heads/main");
                assertThat(git.getRepository().resolve("HEAD")).isEqualTo(ours);
                assertThat(git.getRepository().getRepositoryState()).isEqualTo(org.eclipse.jgit.lib.RepositoryState.SAFE);
                assertThat(Files.readString(clone.resolve("a.txt"))).isEqualTo("3\n");

                config.setString("branch", "main", "rebase", "false");
                config.save();
                assertThat(ProjectRemote.pullUnderLock(git, "origin", git.pull(), new Object()).merge())
                        .as("the branch's own setting wins: a merge, here a conflicting one").isNotNull();
            }
        }
    }

    interface Clones {
        void run(Git origin, Git clone) throws Exception;
    }

    /** A clone one commit ahead and one behind, with pull.rebase as given, fetched. */
    private void rebasing(String value, Clones step) throws Exception {
        Path origin = dir.resolve("origin-" + value);
        Path clone = dir.resolve("clone-" + value);
        try (Git o = Git.init().setDirectory(origin.toFile()).setInitialBranch("main").call()) {
            commit(o, origin, "a.txt", "1\n");
            try (Git git = Git.cloneRepository().setURI(origin.toUri().toString()).setDirectory(clone.toFile()).call()) {
                var config = git.getRepository().getConfig();
                config.unset("branch", "main", "rebase");
                config.setString("pull", null, "rebase", value);
                config.save();
                commit(o, origin, "b.txt", "theirs\n");
                commit(git, clone, "c.txt", "ours\n");
                git.fetch().call();
                step.run(o, git);
            }
        }
    }

    /** Saved after the pull looked, before it wrote: kept, and nothing else moves either. */
    @Test
    void aFileSavedWhileARebaseIsPutTogetherIsKept() throws Exception {
        rebasing("true", (o, git) -> {
            Path clone = git.getRepository().getWorkTree().toPath();
            commit(o, o.getRepository().getWorkTree().toPath(), "a.txt", "2\n");
            git.fetch().call();
            var head = git.getRepository().resolve("HEAD");
            int[] looks = {0};
            Git saving = new Git(git.getRepository()) {
                @Override
                public StatusCommand status() {
                    if (++looks[0] == 3) {
                        try {
                            Files.writeString(clone.resolve("a.txt"), "MY EDIT\n");
                        } catch (java.io.IOException e) {
                            throw new java.io.UncheckedIOException(e);
                        }
                    }
                    return super.status();
                }
            };
            assertThatThrownBy(() -> ProjectRemote.pullUnderLock(saving, "origin", git.pull(), new Object()))
                    .isInstanceOf(Refusal.class).hasMessageContaining("saved just now:\na.txt");
            assertThat(looks[0]).isEqualTo(3);
            assertThat(Files.readString(clone.resolve("a.txt"))).isEqualTo("MY EDIT\n");
            assertThat(clone.resolve("b.txt")).doesNotExist();
            assertThat(git.getRepository().resolve("HEAD")).isEqualTo(head);
            assertThat(git.getRepository().getRepositoryState()).isEqualTo(org.eclipse.jgit.lib.RepositoryState.SAFE);
        });
    }

    @Test
    void anUntrackedFileInTheWayOfARebaseIsNamedAndKept() throws Exception {
        rebasing("true", (o, git) -> {
            Path file = git.getRepository().getWorkTree().toPath().resolve("b.txt");
            Files.writeString(file, "mine\n");
            assertThatThrownBy(() -> ProjectRemote.pullUnderLock(git, "origin", git.pull(), new Object()))
                    .isInstanceOf(Refusal.class).hasMessageContaining("in the way").hasMessageContaining("b.txt");
            assertThat(Files.readString(file)).isEqualTo("mine\n");
        });
    }

    @Test
    void everySpellingGitTakesForPullRebaseIsTaken() throws Exception {
        for (String yes : List.of("yes", "1", "on", "i", "m", "merges", "interactive", "TRUE")) {
            rebasing(yes, (o, git) -> {
                assertThat(ProjectRemote.pullUnderLock(git, "origin", git.pull(), new Object()).ok()).as(yes).isTrue();
                assertThat(git.getRepository().parseCommit(git.getRepository().resolve("HEAD")).getParentCount()).as(yes).isEqualTo(1);
            });
        }
        for (String no : List.of("no", "0", "off")) {
            rebasing(no, (o, git) -> {
                ProjectRemote.pullUnderLock(git, "origin", git.pull(), new Object());
                assertThat(git.getRepository().parseCommit(git.getRepository().resolve("HEAD")).getParentCount()).as(no).isEqualTo(2);
            });
        }
        rebasing("maybe", (o, git) -> assertThatThrownBy(
                () -> ProjectRemote.pullUnderLock(git, "origin", git.pull(), new Object()))
                .isInstanceOf(Refusal.class).hasMessageContaining("pull.rebase is 'maybe'"));
    }

    /** As git: push addresses if there are any, else every address. A new URL leaves that one only. */
    @Test
    void aPushGoesToEveryAddressGitWouldUse() throws Exception {
        rebasing("false", (o, git) -> {
            var c = git.getRepository().getConfig();
            c.setStringList("remote", "origin", "url", List.of("https://a.example/x.git", "https://b.example/x.git"));
            c.save();
            assertThat(ProjectRemote.addresses(git.getRepository(), "origin"))
                    .containsExactly("https://a.example/x.git", "https://b.example/x.git");
            c.setString("remote", "origin", "pushurl", "https://c.example/x.git");
            c.save();
            assertThat(ProjectRemote.addresses(git.getRepository(), "origin")).containsExactly("https://c.example/x.git");

            GitManager.setRemoteUrl(git.getRepository().getWorkTree().toPath(), "origin", "https://d.example/x.git");

            try (Git again = Git.open(git.getRepository().getWorkTree())) {
                assertThat(again.getRepository().getConfig().getStringList("remote", "origin", "url"))
                        .containsExactly("https://d.example/x.git");
                assertThat(again.getRepository().getConfig().getStringList("remote", "origin", "pushurl")).isEmpty();
                assertThat(again.getRepository().getRefDatabase().getRefsByPrefix("refs/remotes/origin/")).isEmpty();
            }
        });
    }

    @Test
    void aFailureAtOneAddressOfSeveralNamesItAndThoseThatHaveThePushWithoutTheirPasswords() {
        Refusal no = new Refusal("no");
        assertThat(ProjectRemote.failed(no, List.of("https://u:secret@b.example/x.git"), List.of())).isSameAs(no);
        assertThat(ProjectRemote.failed(no, List.of("https://u:secret@b.example/x.git"), List.of("https://u:secret@a.example/x.git")))
                .isInstanceOf(Refusal.class)
                .hasMessage("no\nThis is the answer of https://b.example/x.git. The push did reach https://a.example/x.git.");
        assertThat(ProjectRemote.failed(new RuntimeException("no" + PullGuard.DETAILS + "x"), List.of("https://b", "https://c"), List.of()))
                .hasMessage("no\nThis is the answer of https://b. It failed at https://c too." + PullGuard.DETAILS + "x");
    }

    private static org.eclipse.jgit.revwalk.RevCommit commit(Git git, Path root, String file, String text)
            throws Exception {
        Files.writeString(root.resolve(file), text);
        git.add().addFilepattern(".").call();
        return git.commit().setMessage(file).setAuthor("t", "t@x").setCommitter("t", "t@x").call();
    }
}

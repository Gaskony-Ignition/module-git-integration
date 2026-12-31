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

    private static org.eclipse.jgit.revwalk.RevCommit commit(Git git, Path root, String file, String text)
            throws Exception {
        Files.writeString(root.resolve(file), text);
        git.add().addFilepattern(".").call();
        return git.commit().setMessage(file).setAuthor("t", "t@x").setCommitter("t", "t@x").call();
    }
}

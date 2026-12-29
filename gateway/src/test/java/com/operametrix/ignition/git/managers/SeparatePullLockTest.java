package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.PullResult;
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
 * to HEAD's bytes under the project's writers' lock, with the pull, never before it. The
 * {@code Git} handed in records, at each {@code status()}, whether the lock is held
 * ({@link ProjectScope#restoreReformatted} reads status first), and the pull records it when its
 * fetch opens the transport.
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
                Git probe = new Git(git.getRepository()) {
                    @Override
                    public StatusCommand status() {
                        held.add(Thread.holdsLock(lock));
                        return super.status();
                    }
                };

                // The pull's fetch opens its transport: whether the lock is held for the pull itself.
                PullResult r = ProjectRemote.pullUnderLock(probe,
                        git.pull().setTransportConfigCallback(t -> held.add(Thread.holdsLock(lock))), lock);

                assertThat(held).containsExactly(true, true);
                assertThat(r.isSuccessful()).isTrue();
                assertThat(Files.readString(clone.resolve("views/V/view.json"))).isEqualTo("{\"v\":2}");
            }
        }
    }
}

package com.operametrix.ignition.git.managers;

import com.inductiveautomation.ignition.gateway.project.ProjectManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link GitProjectManager#scanProjects} waits for a scan that began after it was called. Ignition
 * answers a request made during a scan with that scan, which may have passed the changed files.
 */
class ProjectScanTest {

    /** What the running gateway holds: what the last finished scan read. */
    private volatile String gateway = "old";
    private volatile String disk = "old";
    private CompletableFuture<Void> running;

    private synchronized CompletableFuture<Void> requestScan() {
        if (running == null || running.isDone()) {
            String read = disk;
            running = CompletableFuture.runAsync(() -> gateway = read, CompletableFuture.delayedExecutor(150, TimeUnit.MILLISECONDS));
        }
        return running;
    }

    private ProjectManager projects(java.util.function.Supplier<CompletableFuture<Void>> scan) {
        return (ProjectManager) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {ProjectManager.class}, (proxy, m, args) -> {
                    if (m.getName().equals("requestScan")) {
                        return scan.get();
                    }
                    throw new UnsupportedOperationException(m.getName());
                });
    }

    @Test
    void aScanAlreadyRunningIsNotTakenForOneThatReadTheNewFiles() {
        requestScan();
        disk = "pulled";

        assertThat(GitProjectManager.scanProjects(projects(this::requestScan), 10_000)).isNull();

        assertThat(gateway).isEqualTo("pulled");
    }

    /** The scan running when the files changed may have passed them: the next is asked for once it ends. */
    @Test
    void aScanThatDoesNotFinishIsSaidAndTheNextOneIsAskedForWhenItEnds() {
        List<CompletableFuture<Void>> asked = new ArrayList<>();
        ProjectManager stalled = projects(() -> {
            if (asked.isEmpty() || asked.get(asked.size() - 1).isDone()) {
                asked.add(new CompletableFuture<>());
            }
            return asked.get(asked.size() - 1);
        });

        assertThat(GitProjectManager.scanProjects(stalled, 50)).isEqualTo(ProjectLoad.READING);
        assertThat(asked).hasSize(1);

        asked.get(0).complete(null);
        assertThat(asked).hasSize(2);
    }

    @Test
    void aScanThatFailedIsSaidWithItsReasonAndOneThatFailedBeforeItIsNot() {
        CompletableFuture<Void> broken = CompletableFuture.failedFuture(new java.io.IOException("disk gone"));
        assertThat(GitProjectManager.scanProjects(projects(() -> broken), 1_000))
                .contains("could not read its projects (disk gone)");

        List<CompletableFuture<Void>> answers = new ArrayList<>(List.of(broken, CompletableFuture.completedFuture(null)));
        assertThat(GitProjectManager.scanProjects(projects(() -> answers.remove(0)), 1_000)).isNull();
    }

    /** The outermost folder with a resource.json over other resources, from module/type down; .git is not looked at. */
    @Test
    void foldersIgnitionTakesForResourcesAreFound(@TempDir Path project) throws Exception {
        for (String dir : List.of("ignition/script-python/fold", "ignition/script-python/fold/leaf",
                "ignition/script-python/fold/deep/leaf", "ignition/script-python/plain/leaf", "com.x/views/Main",
                "com.y/type", "com.y/type/a", "com.z", "com.z/type/a", ".git/a/b", ".git/a/b/c")) {
            Files.createDirectories(project.resolve(dir));
            Files.writeString(project.resolve(dir).resolve("resource.json"), "{}");
        }
        Files.writeString(project.resolve("resource.json"), "{}");

        assertThat(GitProjectManager.foldersTakenForResources(project))
                .containsExactly("com.y/type", "ignition/script-python/fold");
    }
}

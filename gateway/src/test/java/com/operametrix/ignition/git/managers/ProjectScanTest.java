package com.operametrix.ignition.git.managers;

import com.inductiveautomation.ignition.gateway.project.ProjectManager;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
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

    @Test
    void aScanAlreadyRunningIsNotTakenForOneThatReadTheNewFiles() {
        ProjectManager projects = (ProjectManager) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {ProjectManager.class}, (proxy, m, args) -> {
                    if (m.getName().equals("requestScan")) {
                        return requestScan();
                    }
                    throw new UnsupportedOperationException(m.getName());
                });
        requestScan();
        disk = "pulled";

        GitProjectManager.scanProjects(projects);

        assertThat(gateway).isEqualTo("pulled");
    }
}

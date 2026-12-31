package com.operametrix.ignition.git.managers;

import com.inductiveautomation.ignition.common.resourcecollection.ResourceCollectionChangeEvent;
import com.inductiveautomation.ignition.common.resourcecollection.ResourceCollectionListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Auto-commits gateway config changes. Registered via {@code ConfigurationManager.addListener}
 * — the manager-level {@link ResourceCollectionListener} is the live notification surface
 * (per-resource {@code ResourceListener}s only work on a {@code RuntimeResourceCollection} you
 * hold yourself; {@code getConfigCollection()} builds a snapshot per call, so listeners added
 * there are never notified). Manager events carry no per-resource detail, so the commit message
 * is derived from the git status: changed files grouped into their resource directories. Commits
 * are authored as the gateway (its system name).
 *
 * <p>Events arriving within a short quiesce window coalesce into one commit (an operation often
 * triggers follow-up resources, e.g. a new device also creates its System tag definitions).
 * A clean tree after the quiesce is a no-op (e.g. the scan after {@link
 * DataDirGitManager#restoreToCommit} re-applies already-committed files), so no empty or
 * duplicate commits. The gitignored {@code local} collection is skipped.
 */
public class ConfigAutoCommitter implements ResourceCollectionListener {

    private static final Logger logger = LoggerFactory.getLogger(ConfigAutoCommitter.class);

    /**
     * How long config must stay unchanged before it is committed: the Git policy's setting (2 s
     * unless changed). Follow-up resources of one logical operation arrive within well under it.
     */
    private static long quiesceMs() {
        try {
            return com.operametrix.ignition.git.records.GitPolicyRecord.get().quietSeconds() * 1000L;
        } catch (RuntimeException e) {
            return com.operametrix.ignition.git.records.GitPolicy.DEFAULT_QUIET_SECONDS * 1000L;
        }
    }

    /** Files the gateway writes with no change event (a tag provider's groups) are found by this sweep. */
    private static final long SWEEP_MS = 15_000;

    /** After a branch switch or reset: how long config must be quiet, and the longest to wait for that. */
    private static final long SETTLE_QUIET_MS = 10_000;
    private static final long SETTLE_MAX_MS = 120_000;

    /** Epoch millis of the pending auto-commit, or 0 when none is scheduled; shown on the page. */
    private static volatile long nextCommitAt;

    /** Epoch millis of the last config change event, and until when a settle is waiting for quiet. */
    private static volatile long lastEvent;
    private static volatile long settleUntil;

    /** Milliseconds until the pending auto-commit, or -1 when none is waiting. */
    /** How long the auto-commit is still held ({@link #hold}); 0 when it is not. */
    public static long holdMs() {
        return Math.max(0, holdUntil - System.currentTimeMillis());
    }

    public static long commitInMs() {
        long at = nextCommitAt;
        return at == 0 ? -1 : Math.max(0, at - System.currentTimeMillis());
    }

    /**
     * After the gateway applied another branch's files: wait until config has been still for 10 s
     * (the scan has finished and what it regenerates has been written), at most 2 minutes, before
     * looking for changes, so they are committed together and not as a stream.
     */
    public static void settle() {
        lastEvent = System.currentTimeMillis();
        settleUntil = lastEvent + SETTLE_MAX_MS;
    }

    /** How soon to try again while the repository is mid-merge and cannot take a commit. */
    private static final long RETRY_MS = 30_000;

    /** Startup sweep delay — lets boot-time config writes settle into the same commit. */
    private static final long STARTUP_SWEEP_MS = 10_000;

    /** Runtime-only collection, gitignored — never part of a commit. */
    private static final String LOCAL_COLLECTION = "local";

    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "git-config-auto-commit");
        t.setDaemon(true);
        return t;
    });

    /** Epoch millis before which flush defers; set while a branch follow replaces the config. */
    private static volatile long holdUntil;

    /** Keeps the auto-commit away from files being replaced until {@code ms} from now . */
    public static synchronized void hold(long ms) {
        // The later deadline wins: a short hold must not cut short a longer one still running.
        holdUntil = Math.max(holdUntil, System.currentTimeMillis() + ms);
    }

    private final Object scheduleLock = new Object();
    private ScheduledFuture<?> scheduled;
    /** Set at shutdown, under {@link #scheduleLock}: nothing is scheduled any more. */
    private boolean stopped;

    @Override
    public void collectionAdded(ResourceCollectionChangeEvent event) {
        poke(event);
    }

    @Override
    public void collectionDeleted(ResourceCollectionChangeEvent event) {
        poke(event);
    }

    @Override
    public void collectionUpdated(ResourceCollectionChangeEvent event) {
        poke(event);
    }

    /**
     * Commits anything already dirty shortly after startup — changes made while the gateway or
     * this module was offline are the one case the listener can't see, so sweep them here
     * instead of leaving the repo dirty until the next config change.
     */
    public void commitLeftovers() {
        schedule(STARTUP_SWEEP_MS);
        executor.scheduleWithFixedDelay(this::sweep, SWEEP_MS, SWEEP_MS, TimeUnit.MILLISECONDS);
    }

    private void sweep() {
        try {
            boolean idle;
            synchronized (scheduleLock) {
                idle = scheduled == null;
            }
            if (idle && DataDirGitManager.isInitialized() && !DataDirGitManager.autoCommitHeld()
                    && !DataDirGitManager.getStatus().isEmpty()) {
                schedule(quiesceMs());
            }
        } catch (RuntimeException e) {
            logger.debug("Config sweep failed", e);
        }
    }

    /**
     * Starts no further commit and waits up to {@code ms} for one that is running: cut off part way it
     * leaves an index.lock, which stops every later commit ({@link StaleLock}).
     */
    public void shutdown(long ms) {
        if (executor.isShutdown()) {
            return;
        }
        synchronized (scheduleLock) {
            stopped = true;
            if (scheduled != null) {
                scheduled.cancel(false);
            }
        }
        try {
            // One thread: this runs once whatever it is doing has ended.
            executor.submit(() -> { }).get(Math.max(1, ms), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            logger.warn("The auto-commit was still running {} ms after the module was told to stop.", ms);
        }
        executor.shutdownNow();
    }

    private void poke(ResourceCollectionChangeEvent event) {
        // Any config change may be the policy arriving from a delivered or restored branch.
        executor.execute(() -> PolicyWatch.check("config change in " + event.getName()));
        if (LOCAL_COLLECTION.equals(event.getName()) || !DataDirGitManager.isInitialized()) {
            return;
        }
        lastEvent = System.currentTimeMillis();
        schedule(quiesceMs());
    }

    private void schedule(long delayMs) {
        synchronized (scheduleLock) {
            if (stopped) {
                return;
            }
            if (scheduled != null) {
                scheduled.cancel(false);
            }
            scheduled = executor.schedule(this::flush, delayMs, TimeUnit.MILLISECONDS);
            nextCommitAt = System.currentTimeMillis() + delayMs;
        }
    }

    private void flush() {
        synchronized (scheduleLock) {
            scheduled = null;
            nextCommitAt = 0;
        }
        long wait = holdUntil - System.currentTimeMillis();
        if (wait > 0) {
            schedule(wait + 250);
            return;
        }
        long now = System.currentTimeMillis();
        if (settleUntil > now && now - lastEvent < SETTLE_QUIET_MS) {
            schedule(SETTLE_QUIET_MS - (now - lastEvent) + 250);
            return;
        }
        settleUntil = 0;
        try {
            if (!DataDirGitManager.isInitialized()) {
                return;
            }
            if (DataDirGitManager.autoCommitHeld()) {
                // A protected branch: changes stay pending until a branch of the user's choosing.
                return;
            }
            List<DataDirGitManager.ConfigChange> status = DataDirGitManager.getStatus();
            if (status.isEmpty()) {
                return;
            }
            if (!DataDirGitManager.autoCommit(ConfigAutoCommitter::buildMessage)) {
                // Not committed with changes pending: a merge or revert is open in the repository.
                schedule(RETRY_MS);
            }
        } catch (Exception e) {
            logger.error("Auto-commit of config changes failed; the changes stay uncommitted.", e);
        }
    }

    /** Subject = first impacted resource (+count); body = one line per resource. */
    private static String buildMessage(List<DataDirGitManager.ConfigChange> status) {
        // Group files into their resource directory; mixed member change types read as an update.
        Map<String, Set<String>> verbsByDir = new LinkedHashMap<>();
        for (DataDirGitManager.ConfigChange c : status) {
            int slash = c.path().lastIndexOf('/');
            String dir = slash >= 0 ? c.path().substring(0, slash) : c.path();
            verbsByDir.computeIfAbsent(dir, k -> new LinkedHashSet<>()).add(verb(c.type()));
        }
        List<String> lines = verbsByDir.entrySet().stream()
                .map(e -> (e.getValue().size() == 1 ? e.getValue().iterator().next() : "Updated")
                        + " " + display(e.getKey()))
                .toList();

        if (lines.size() == 1) {
            return lines.get(0);
        }
        StringBuilder sb = new StringBuilder(lines.get(0))
                .append(" (+").append(lines.size() - 1).append(" more)\n");
        for (String line : lines) {
            sb.append('\n').append(line);
        }
        return sb.toString();
    }

    private static String verb(String type) {
        return switch (type) {
            case "DELETED" -> "Deleted";
            case "MODIFIED" -> "Updated";
            default -> "Added";
        };
    }

    private static String display(String dir) {
        return dir.startsWith("config/resources/") ? dir.substring("config/resources/".length()) : dir;
    }
}

package com.operametrix.ignition.git.managers;

import com.operametrix.ignition.git.automation.GitAudit;
import com.operametrix.ignition.git.automation.GitEvent;
import com.operametrix.ignition.git.automation.GitEvents;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.storage.file.FileBasedConfig;
import org.eclipse.jgit.util.FS;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Lets the gateway config repo follow a remote branch ("Sync — replace"), the way a project's
 * Delivery does. The settings live in the repository's own {@code .git/config}, not in a gateway
 * resource: a resource sits under {@code config/} and is versioned, so saving it would be an
 * auto-commit on top of the branch being followed, and the branch's copy of the resource would
 * overwrite the setting on the next replace.
 */
public final class ConfigSync {

    private static final Logger logger = LoggerFactory.getLogger(ConfigSync.class);

    public static final int MIN_INTERVAL_SECONDS = 30;
    public static final int DEFAULT_INTERVAL_SECONDS = 300;
    public static final String MODE_OFF = "off";
    public static final String MODE_REPLACE = "replace";
    /** Combined layout only: merge the branch in, refusing over local changes. */
    public static final String MODE_PULL = "pull";
    /** Combined layout only: pull when a runner calls {@code /runner-sync}, no timer. */
    public static final String MODE_RUNNER = "runner";

    private static final String SECTION = "gitmodule";
    private static final String SUBSECTION = "configsync";

    /**
     * The gateway repository's delivery. Pull and runner are kept but inactive in the Separate
     * layout, where each project has its own delivery.
     */
    public record Settings(String mode, String branch, int intervalSeconds) {
        /** Whether the timer runs it. */
        public boolean enabled() {
            return !branch.isBlank() && (MODE_REPLACE.equals(mode)
                    || (MODE_PULL.equals(mode) && GitManager.combined()));
        }

        /** Whether a runner's repo-update call may run it. */
        public boolean runner() {
            return MODE_RUNNER.equals(mode) && !branch.isBlank() && GitManager.combined();
        }
    }

    /** Last run's outcome; in memory, so it resets on restart. */
    public record LastRun(long time, boolean ok, String message, String commit) {}

    private static volatile LastRun lastRun;
    private static volatile long lastAttempt;
    private static final Semaphore RUNNING = new Semaphore(1);

    private ConfigSync() {
    }

    public static LastRun lastRun() {
        return lastRun;
    }

    private static FileBasedConfig config() {
        return new FileBasedConfig(DataDirGitManager.dataDir().resolve(".git/config").toFile(), FS.DETECTED);
    }

    public static Settings get() {
        if (!DataDirGitManager.isInitialized()) {
            return new Settings(MODE_OFF, "", DEFAULT_INTERVAL_SECONDS);
        }
        try {
            FileBasedConfig c = config();
            c.load();
            String mode = c.getString(SECTION, SUBSECTION, "mode");
            String branch = c.getString(SECTION, SUBSECTION, "branch");
            int interval = c.getInt(SECTION, SUBSECTION, "interval", DEFAULT_INTERVAL_SECONDS);
            boolean known = MODE_REPLACE.equals(mode) || MODE_PULL.equals(mode) || MODE_RUNNER.equals(mode);
            return new Settings(known ? mode : MODE_OFF,
                    branch == null ? "" : branch, Math.max(MIN_INTERVAL_SECONDS, interval));
        } catch (Exception e) {
            logger.warn("Could not read the config branch-follow settings.", e);
            return new Settings(MODE_OFF, "", DEFAULT_INTERVAL_SECONDS);
        }
    }

    /**
     * Whether Fetch also deletes local branches that are gone from the remote and merged into its
     * default. On unless someone turned it off: a merged pull request's branch is expected to go.
     */
    public static boolean pruneMergedOnFetch() {
        if (!DataDirGitManager.isInitialized()) {
            return true;
        }
        try {
            FileBasedConfig c = config();
            c.load();
            return c.getBoolean(SECTION, "branches", "pruneMergedOnFetch", true);
        } catch (Exception e) {
            logger.warn("Could not read the prune-on-fetch setting.", e);
            return true;
        }
    }

    public static void setPruneMergedOnFetch(boolean on) {
        if (!DataDirGitManager.isInitialized()) {
            throw new RuntimeException("Config versioning is not initialised.");
        }
        try {
            StoredConfig c = config();
            c.load();
            c.setBoolean(SECTION, "branches", "pruneMergedOnFetch", on);
            c.save();
        } catch (IOException | org.eclipse.jgit.errors.ConfigInvalidException e) {
            throw new RuntimeException(e);
        }
    }

    /** Pull request lookup: provider ("github"), API base URL ("" = the provider's default), credential id (0 = the remote's own). */
    public record PrLookup(String provider, String apiBase, long credentialId) {}

    public static PrLookup prLookup() {
        if (!DataDirGitManager.isInitialized()) {
            return new PrLookup("github", "", 0);
        }
        try {
            FileBasedConfig c = config();
            c.load();
            String provider = c.getString(SECTION, "pullrequests", "provider");
            String base = c.getString(SECTION, "pullrequests", "apiBase");
            return new PrLookup(provider == null || provider.isBlank() ? "github" : provider,
                    base == null ? "" : base, c.getLong(SECTION, "pullrequests", "credential", 0));
        } catch (Exception e) {
            logger.warn("Could not read the pull request lookup settings.", e);
            return new PrLookup("github", "", 0);
        }
    }

    public static void setPrLookup(PrLookup v) {
        if (!DataDirGitManager.isInitialized()) {
            throw new RuntimeException("Config versioning is not initialised.");
        }
        try {
            StoredConfig c = config();
            c.load();
            c.setString(SECTION, "pullrequests", "provider", v.provider());
            c.setString(SECTION, "pullrequests", "apiBase", v.apiBase());
            c.setLong(SECTION, "pullrequests", "credential", v.credentialId());
            c.save();
        } catch (IOException | org.eclipse.jgit.errors.ConfigInvalidException e) {
            throw new RuntimeException(e);
        }
    }

    public static void save(String mode, String branch, int intervalSeconds) {
        if (!DataDirGitManager.isInitialized()) {
            throw new RuntimeException("Config versioning is not initialised.");
        }
        String b = branch == null ? "" : branch.trim();
        boolean follows = MODE_REPLACE.equals(mode) || MODE_PULL.equals(mode) || MODE_RUNNER.equals(mode);
        if (follows && b.isEmpty()) {
            throw new RuntimeException("A branch to follow is required.");
        }
        if ((MODE_PULL.equals(mode) || MODE_RUNNER.equals(mode)) && !GitManager.combined()) {
            throw new RuntimeException("Pull and runner delivery for the whole gateway need the Combined"
                    + " layout; in Separate each project has its own delivery on the Projects tab.");
        }
        try {
            StoredConfig c = config();
            c.load();
            c.setString(SECTION, SUBSECTION, "mode", follows ? mode : MODE_OFF);
            c.setString(SECTION, SUBSECTION, "branch", b);
            c.setInt(SECTION, SUBSECTION, "interval", Math.max(MIN_INTERVAL_SECONDS, intervalSeconds));
            c.save();
        } catch (IOException | org.eclipse.jgit.errors.ConfigInvalidException e) {
            throw new RuntimeException(e);
        }
        lastAttempt = 0;
    }

    /** Called from the shared sync timer. */
    public static void tick(long nowSeconds) {
        if (!DataDirGitManager.isInitialized()) {
            return;
        }
        Settings s = get();
        if (!s.enabled() || nowSeconds - lastAttempt < s.intervalSeconds()) {
            return;
        }
        lastAttempt = nowSeconds;
        syncNow();
    }

    /** One run, or "already running" when one is in flight (the timer, the runner). */
    public static String syncNow() {
        return syncNow(0);
    }

    /**
     * The Sync now button: waits up to {@code SyncScheduler.SYNC_NOW_WAIT_SECONDS} for a run in
     * flight (the timer's, started by the delivery just set) to finish, then runs its own.
     */
    public static String syncNowWaiting() {
        return syncNow(com.operametrix.ignition.git.automation.SyncScheduler.SYNC_NOW_WAIT_SECONDS);
    }

    private static String syncNow(int waitSeconds) {
        Settings s = get();
        if (!s.enabled() && !s.runner()) {
            throw new RuntimeException("Branch follow is off.");
        }
        try {
            boolean free = RUNNING.tryAcquire();
            if (!free && waitSeconds > 0) {
                logger.info("Sync now for the gateway repository waits for the sync already running.");
            }
            if (!free && !RUNNING.tryAcquire(waitSeconds, TimeUnit.SECONDS)) {
                return waitSeconds == 0 ? "already running"
                        : "already running: another sync of the gateway repository was still running after "
                                + waitSeconds + " s; this one did not run";
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "already running";
        }
        ProjectLoad.take();
        try {
            PolicyGate.checkDelivery(s.mode());
            if (!MODE_REPLACE.equals(s.mode())) {
                return pull(s);
            }
            DataDirGitManager.ReplaceResult r = DataDirGitManager.replaceFromBranch(s.branch());
            if (r.refused() != null) {
                if (r.firstRefusal()) {
                    logger.warn("Config branch follow: {}", r.refused());
                    GitEvents.fire(GitEvent.of(GitEvent.SYNC).config().branch(s.branch()).warning(r.refused()));
                }
                lastRun = new LastRun(System.currentTimeMillis(), false, r.refused(), "");
                return r.refused();
            }
            if (!r.changed()) {
                return "up to date";
            }
            String message = (r.rolledBack() ? "Rolled back. " : "") + "Replaced config with " + r.commit().substring(0, 7) + " from "
                    + s.branch() + ": " + r.files().size() + " changed file(s), discarded "
                    + r.discardedCommits() + " local commit(s) and " + r.discardedChanges()
                    + " uncommitted change(s)";
            GitEvents.fire(GitEvent.of(GitEvent.SYNC).config().branch(s.branch())
                    .commit(r.commit()).message(message).files(r.files()).success());
            GitAudit.record(GitAudit.DELIVERY, "gateway", null, s.branch(), r.commit(),
                    "Sync — replace, " + r.files().size() + " file(s)" + (r.rolledBack() ? ", rolled back" : ""));
            String note = ProjectLoad.peek();
            lastRun = new LastRun(System.currentTimeMillis(), note == null, note == null ? message : message + ". " + note,
                    r.commit());
            return message;
        } catch (Exception e) {
            String reason = GitEvents.reason(e);
            logger.warn("Config branch follow failed.", e);
            GitEvents.fire(GitEvent.of(GitEvent.SYNC).config().branch(s.branch()).failure(reason));
            lastRun = new LastRun(System.currentTimeMillis(), false, reason, "");
            return "failed: " + reason;
        } finally {
            RUNNING.release();
        }
    }

    private static String pull(Settings s) {
        try {
            DataDirGitManager.PullResult r = DataDirGitManager.pullFromBranch(s.branch());
            if (!r.changed()) {
                if (r.warn()) {
                    logger.warn("Gateway pull: {}", r.note());
                    GitEvents.fire(GitEvent.of(GitEvent.SYNC).config().branch(s.branch()).warning(r.note()));
                    lastRun = new LastRun(System.currentTimeMillis(), false, r.note(), "");
                } else if (r.note().startsWith("Not merged through GitHub")) {
                    lastRun = new LastRun(System.currentTimeMillis(), false, r.note(), "");
                } else if (!r.note().equals("up to date")) {
                    GitEvents.fire(GitEvent.of(GitEvent.SYNC).config().branch(s.branch()).failure(r.note()));
                    lastRun = new LastRun(System.currentTimeMillis(), false, r.note(), "");
                }
                return r.note();
            }
            String message = "Pulled " + r.commit().substring(0, 7) + " from " + s.branch() + ": "
                    + r.files().size() + " changed file(s)";
            GitEvents.fire(GitEvent.of(GitEvent.SYNC).config().branch(s.branch())
                    .commit(r.commit()).message(message).files(r.files()).success());
            GitAudit.record(GitAudit.DELIVERY, s.runner() ? "runner" : "gateway", null, s.branch(), r.commit(),
                    (s.runner() ? "Runner — repo update" : "Sync — pull") + ", " + r.files().size() + " file(s)");
            String note = ProjectLoad.peek();
            lastRun = new LastRun(System.currentTimeMillis(), note == null, note == null ? message : message + ". " + note,
                    r.commit());
            return message;
        } catch (Exception e) {
            String reason = GitEvents.reason(e);
            logger.warn("Gateway pull failed.", e);
            GitEvents.fire(GitEvent.of(GitEvent.SYNC).config().branch(s.branch()).failure(reason));
            lastRun = new LastRun(System.currentTimeMillis(), false, reason, "");
            return "failed: " + reason;
        }
    }
}

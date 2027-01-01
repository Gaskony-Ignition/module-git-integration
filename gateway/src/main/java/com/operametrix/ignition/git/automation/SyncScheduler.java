package com.operametrix.ignition.git.automation;

import com.operametrix.ignition.git.managers.GitHubMerged;
import com.operametrix.ignition.git.managers.GitManager;
import com.operametrix.ignition.git.managers.ProjectFile;
import com.operametrix.ignition.git.managers.ProjectScope;
import com.operametrix.ignition.git.managers.PullGuard;
import com.operametrix.ignition.git.managers.GitProjectManager;
import com.operametrix.ignition.git.managers.IgnitionReformat;
import com.operametrix.ignition.git.records.GitRunnerRecord;
import com.operametrix.ignition.git.records.GitSyncRecord;
import org.eclipse.jgit.api.CreateBranchCommand;
import org.eclipse.jgit.api.FetchCommand;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.MergeResult;
import org.eclipse.jgit.api.ResetCommand;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.CanonicalTreeParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Inbound sync: fetch each configured project repository on a timer and, when the tracked branch
 * has moved, either fast-forward the project (Pull) or make it match the branch exactly (Replace).
 *
 * <p>This is the default inbound mechanism rather than a GitHub webhook because a webhook needs
 * GitHub to open a connection <em>to</em> the gateway, which is not possible on most OT networks
 * — see {@code docs/AUTOMATION.md}. Polling reaches the same state with no inbound exposure and
 * works against any remote, not only GitHub.
 */
public final class SyncScheduler {

    private static final Logger logger = LoggerFactory.getLogger(SyncScheduler.class);

    /** How often the scheduler wakes to see what is due; per-repository intervals are longer. */
    private static final int TICK_SECONDS = 15;

    private static ScheduledExecutorService executor;

    /** Repositories with a sync in flight — one pull per repository at a time. */
    private static final Set<String> IN_FLIGHT = ConcurrentHashMap.newKeySet();

    /** Guards {@link #inFlight} for a Sync now waiting on a run in flight; every removal notifies it. */
    private static final Object CLAIMS = new Object();

    /**
     * How long a Sync now waits for a run of the same project already in flight (the timer's, which
     * starts as soon as a delivery is set) before it runs its own.
     */
    public static final int SYNC_NOW_WAIT_SECONDS = 60;

    /** Project name to epoch-second of its last attempt. */
    private static final Map<String, Long> LAST_RUN = new ConcurrentHashMap<>();

    private SyncScheduler() {
    }

    public static synchronized void start() {
        if (executor != null) {
            return;
        }
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "git-sync");
            t.setDaemon(true);
            return t;
        });
        executor.scheduleWithFixedDelay(SyncScheduler::tick, TICK_SECONDS, TICK_SECONDS,
                TimeUnit.SECONDS);
        logger.debug("Git sync scheduler started.");
    }

    public static synchronized void shutdown() {
        if (executor == null) {
            return;
        }
        executor.shutdownNow();
        try {
            executor.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        executor = null;
        synchronized (CLAIMS) {
            IN_FLIGHT.clear();
            CLAIMS.notifyAll();
        }
        LAST_RUN.clear();
    }

    private static void tick() {
        try {
            long now = System.currentTimeMillis() / 1000L;
            try {
                com.operametrix.ignition.git.managers.ConfigSync.tick(now);
            } catch (Throwable t) {
                logger.error("Config branch follow tick failed.", t);
            }
            // Combined layout: per-project syncs are kept but inactive; the gateway delivery
            // (ConfigSync, above) moves the one repository.
            for (GitSyncRecord cfg : GitManager.combined() ? List.<GitSyncRecord>of() : GitSyncRecord.listEnabled()) {
                // A delete the listener missed would otherwise fail here on every tick.
                if (com.operametrix.ignition.git.managers.ProjectRecords.isGone(cfg.getProject())) {
                    com.operametrix.ignition.git.managers.ProjectRecords.reconcile();
                    continue;
                }
                Long last = LAST_RUN.get(cfg.getProject());
                if (last != null && now - last < cfg.getIntervalSeconds()) {
                    continue;
                }
                LAST_RUN.put(cfg.getProject(), now);
                syncNow(cfg);
            }
        } catch (Throwable t) {
            // The scheduler must survive a bad configuration; scheduleWithFixedDelay cancels the
            // task permanently if this ever propagates.
            logger.error("Git sync tick failed.", t);
        }
    }

    /**
     * Claims a project for a whole-project operation. A release replacing the folder while a sync
     * is pulling into it would leave neither intact, so both go through the same set.
     */
    public static boolean acquire(String project) {
        return IN_FLIGHT.add(project);
    }

    public static void release(String project) {
        synchronized (CLAIMS) {
            IN_FLIGHT.remove(project);
            CLAIMS.notifyAll();
        }
    }

    /** {@link #acquire}, waiting up to {@code waitSeconds} for the project to be released. */
    private static boolean claim(String project, int waitSeconds) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(waitSeconds);
        synchronized (CLAIMS) {
            if (waitSeconds > 0 && IN_FLIGHT.contains(project)) {
                logger.info("Sync now for project '{}' waits for the sync already running.", project);
            }
            while (!IN_FLIGHT.add(project)) {
                long left = end - System.nanoTime();
                if (left <= 0) {
                    return false;
                }
                TimeUnit.NANOSECONDS.timedWait(CLAIMS, left);
            }
            return true;
        }
    }

    /** Runs one repository's sync for the runner's repo update: as {@link #syncNow}, audited as the runner. */
    public static String syncForRunner(GitSyncRecord cfg) {
        VIA.set("Runner — repo update");
        try {
            return syncNow(cfg);
        } finally {
            VIA.remove();
        }
    }

    private static final ThreadLocal<String> VIA = new ThreadLocal<>();

    /**
     * Merges {@code tracked}. A conflicted merge would leave markers in the project's files and the
     * repository mid-merge, refusing every later sync, so it is undone — only the files it could
     * have written ({@link ProjectScope#abortMerge}), never by a hard reset, which would also take
     * an edit a Designer saved since the clean-tree check. A merge that failed outright wrote nothing.
     */
    static MergeResult mergeOrUndo(Git git, ObjectId tracked, String message) throws Exception {
        return GitManager.mergeInTree(git, tracked, null, message, false, null);
    }

    /** The refusal (also logged) when the project has real uncommitted changes, else null. */
    private static String uncommittedNote(Git git, Repository repo, String project, String user, String branch,
                                          String remoteName) throws Exception {
        Set<String> edits = IgnitionReformat.realChanges(repo, git.status().call());
        if (edits.isEmpty()) {
            return null;
        }
        String note = "local changes present (" + edits.size() + " uncommitted); not pulling";
        GitEvents.fire(GitEvent.of(GitEvent.SYNC).project(project).user(user)
                .branch(branch).remote(remoteName).failure(note));
        return note;
    }

    /** Runs one repository's sync, or answers "already running" when one is in flight (the timer). */
    public static String syncNow(GitSyncRecord cfg) {
        return syncNow(cfg, 0);
    }

    /**
     * The Sync now button: a run already in flight (the timer's, say, started by the delivery just
     * set) is waited for, up to {@link #SYNC_NOW_WAIT_SECONDS}, then this one runs, so the person
     * gets the result of a run they asked for rather than "already running".
     */
    public static String syncNowWaiting(GitSyncRecord cfg) {
        return syncNow(cfg, SYNC_NOW_WAIT_SECONDS);
    }

    private static String syncNow(GitSyncRecord cfg, int waitSeconds) {
        String project = cfg.getProject();
        if (GitManager.combined()) {
            throw new IllegalStateException("A project has no delivery of its own in the Combined layout;"
                    + " the gateway's delivery (Configure versioning) moves every project.");
        }
        try {
            if (!claim(project, waitSeconds)) {
                return waitSeconds == 0 ? "already running"
                        : "already running: another sync of this project was still running after "
                                + waitSeconds + " s; this one did not run";
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "already running";
        }
        try {
            com.operametrix.ignition.git.managers.PolicyGate.checkDelivery(cfg.isReplace() ? "replace" : "pull");
            String result = run(cfg);
            if (waitSeconds > 0 && result.equals("up to date")) {
                // Asked for by a person: what came in before may not be live yet.
                GitProjectManager.loadIfStale(project);
            }
            return result;
        } catch (Exception e) {
            logger.warn("Git sync failed for project '{}'.", project, e);
            GitEvents.fire(GitEvent.of(GitEvent.SYNC)
                    .project(project)
                    .user(cfg.getIgnitionUser())
                    .remote(cfg.getRemoteName())
                    .failure(GitEvents.reason(e)));
            return "failed: " + GitEvents.reason(e);
        } finally {
            release(project);
        }
    }

    private static String run(GitSyncRecord cfg) throws Exception {
        String project = cfg.getProject();
        String user = cfg.getIgnitionUser();
        String remoteName = cfg.getRemoteName();

        Path dir = GitManager.getProjectFolderPath(project);
        if (!Files.isDirectory(dir.resolve(".git"))) {
            throw new IllegalStateException("project is not under version control");
        }

        try (Git git = Git.open(dir.toFile())) {
            Repository repo = git.getRepository();

            // An unborn repository needs a clone, not a merge. Sync is unattended, so it reports
            // the condition rather than deciding to materialise a whole project by itself.
            if (repo.resolve("HEAD") == null) {
                throw new IllegalStateException(
                        "repository has no commits yet — run Pull once from the Designer to finish it");
            }

            String current = repo.getBranch();
            String branch = cfg.getBranch().isBlank() ? current : cfg.getBranch();
            boolean replace = cfg.isReplace();

            // Checked before the fetch too, so a project with uncommitted work costs no network call
            // every interval; checked again under the lock below, as edits can land meanwhile.
            if (!replace) {
                String note = uncommittedNote(git, repo, project, user, branch, remoteName);
                if (note != null) {
                    return note;
                }
            }
            // The fetch only moves remote-tracking refs, so it runs before the project's lock: a slow
            // remote must not hold up that project's Designer commits.
            FetchCommand fetch = git.fetch().setRemote(remoteName).setRemoveDeletedRefs(true);
            GitManager.setAuthentication(fetch, project, user, remoteName);
            fetch.call();

            ObjectId before;
            boolean switched;
            String message;
            // The lock a Designer's commit, pull and checkout on this project take too.
            synchronized (GitManager.lockFor(GitManager.repoFor(project))) {
                // Someone has a Designer open with unsaved work. Pull mode refuses: silently
                // discarding or stashing an engineer's changes is worse than not syncing. Replace mode
                // was chosen to be authoritative, like a release, so it goes ahead and says so.
                if (!replace) {
                    String note = uncommittedNote(git, repo, project, user, branch, remoteName);
                    if (note != null) {
                        return note;
                    }
                    Status status = git.status().call();
                    // What is left is Ignition's rewrite of files it imported, identical in content.
                    // Restore HEAD's bytes so the checkout and merge below see a clean tree.
                    Set<String> reformatted = IgnitionReformat.reformatted(repo, status);
                    if (!reformatted.isEmpty()) {
                        git.checkout().addPaths(new ArrayList<>(reformatted)).call();
                    }
                }

                ObjectId tracked = repo.resolve("refs/remotes/" + remoteName + "/" + branch);
                if (tracked == null) {
                    // Unattended: say so and stay put; switching branches is a person's decision.
                    throw new IllegalStateException(PullGuard.missingBranch(branch, remoteName));
                }

                before = repo.resolve("HEAD");
                switched = !branch.equals(current);

                if (switched || !tracked.equals(before)) {
                    String notMerged = GitHubMerged.refusal(repo, tracked,
                            GitManager.getRemoteUrl(repo.getWorkTree().toPath(), remoteName));
                    if (notMerged != null) {
                        if (GitHubMerged.firstRefusal("project:" + project, tracked)) {
                            logger.warn("Project '{}': {}", project, notMerged);
                            GitEvents.fire(GitEvent.of(GitEvent.SYNC).project(project).user(user).branch(branch)
                                    .remote(remoteName).commit(tracked.getName()).warning(notMerged));
                        }
                        return notMerged;
                    }
                }

                // Before the switch and the merge or reset below, so a refusal leaves the branch where it is.
                ObjectId onto = switched ? repo.resolve("refs/heads/" + branch) : before;
                if (switched && onto != null && !replace) {
                    ProjectFile.check(repo, onto);
                }
                if (replace || onto == null) {
                    ProjectFile.check(repo, tracked);
                } else {
                    ProjectFile.checkMerge(repo, onto, null, tracked);
                }

                if (replace) {
                    // Compared with HEAD, not the working tree: a replace runs when the branch moves,
                    // as a release runs when one is published, not whenever someone edits.
                    if (!switched && tracked.equals(before)) {
                        return "up to date";
                    }
                    message = replace(git, repo, branch, current, remoteName, tracked, before, switched,
                            project, GitEvent.of(GitEvent.SYNC).project(project).user(user).branch(branch)
                                    .remote(remoteName).commit(tracked.getName()));
                } else {
                    // Sync set to follow a branch that is not the one checked out: switch to it.
                    // Pulling it into whatever IS checked out merges the wrong branch, and because the
                    // local ref never exists the comparison below never matches, so it re-pulled and
                    // rescanned the project on every interval. The tree is clean (refused above).
                    if (switched) {
                        checkout(git, repo, branch, remoteName);
                    }

                    ObjectId local = repo.resolve(branch);
                    if (!switched && tracked.equals(local)) {
                        return "up to date";
                    }

                    // The remote branch moved BACKWARDS (a force-push, e.g. a promotion rolled back).
                    // A pull changes nothing, and reporting it as a sync would re-import and rescan
                    // every interval. Following it is what Replace mode is for.
                    if (!switched && local != null && isAncestor(repo, tracked, local)) {
                        return "remote branch is behind this gateway; not applied (Replace mode follows it)";
                    }

                    if (!tracked.equals(local)) {
                        // Merge the very commit fetched and checked above, never a second fetch's tip:
                        // a push in between would otherwise be installed unchecked.
                        MergeResult merge = mergeOrUndo(git, tracked,
                                com.operametrix.ignition.git.managers.PolicyGate.trailer(
                                        "Merge " + remoteName + "/" + branch));
                        if (!merge.getMergeStatus().isSuccessful()) {
                            throw new IllegalStateException("merge " + merge.getMergeStatus()
                                    + (switched ? "; switched from " + current + " to " + branch + ", nothing merged"
                                            : "; nothing was changed"));
                        }
                    }
                    message = switched ? "Switched from " + current + " to " + branch + "; pulled" : "Pulled";
                }
            }

            ObjectId after = repo.resolve(branch);
            List<String> changed = changedPaths(repo, before, after);

            // The files under data/projects changed; Ignition does not notice on its own.
            GitProjectManager.importProject(project);
            GitProjectManager.reportEdited(git, changed, project, user);

            GitEvents.fire(GitEvent.of(GitEvent.SYNC)
                    .project(project)
                    .user(user)
                    .branch(branch)
                    .remote(remoteName)
                    .commit(after == null ? "" : after.getName())
                    .message(message + " " + changed.size() + " changed file(s) from "
                            + remoteName + "/" + branch)
                    .files(changed)
                    .success());
            GitAudit.record(GitAudit.DELIVERY, user, project, branch, after == null ? "" : after.getName(),
                    (VIA.get() != null ? VIA.get() : replace ? "Sync — replace" : "Sync — pull") + " from " + remoteName + ", "
                            + changed.size() + " file(s)");
            return (replace ? "replaced, " : "pulled ") + changed.size() + " file(s)";
        }
    }

    private static void checkout(Git git, Repository repo, String branch, String remoteName)
            throws Exception {
        boolean exists = repo.findRef("refs/heads/" + branch) != null;
        GitManager.inTree(git, () -> git.checkout()
                .setName(branch)
                .setCreateBranch(!exists)
                .setUpstreamMode(CreateBranchCommand.SetupUpstreamMode.TRACK)
                .setStartPoint(exists ? null : remoteName + "/" + branch)
                .call());
    }

    /**
     * Makes the project exactly the remote branch, as {@link ReleaseReceiver} does with a zip: files
     * the branch dropped disappear, uncommitted edits are overwritten, and a branch moved backwards
     * is followed. The gateway's own project properties are kept, because they hold per-gateway
     * settings a branch ships neutral, unless the project was set to take them from the branch.
     * Returns the start of the event message, which says which happened.
     */
    private static String replace(Git git, Repository repo, String branch, String current,
                                  String remoteName, ObjectId tracked, ObjectId before,
                                  boolean switched, String project, GitEvent.Builder warning)
            throws Exception {
        Path props = repo.getWorkTree().toPath().resolve(ReleaseReceiver.GLOBAL_PROPS);
        byte[] keptProps = Files.isRegularFile(props) ? Files.readAllBytes(props) : null;

        Status status = git.status().call();
        Set<String> overwritten = IgnitionReformat.realChanges(repo, status);
        overwritten.remove(ReleaseReceiver.GLOBAL_PROPS);

        // What this throws away is kept first, as the gateway repository's Sync — replace keeps it:
        // HEAD (local commits stay reachable from it) with the overwritten files laid over it,
        // under refs/gitcfg/backup/<time>-sync-replace for 7 days.
        ObjectId head = repo.resolve(org.eclipse.jgit.lib.Constants.HEAD);
        if (head != null && (!overwritten.isEmpty() || !head.equals(tracked))) {
            com.operametrix.ignition.git.managers.PageReset.writeBackup(repo, head, new java.util.ArrayList<>(overwritten),
                    "sync-replace", null);
            com.operametrix.ignition.git.managers.PageReset.prune(repo, System.currentTimeMillis());
        }
        // Clean first so the checkout cannot trip over an edit, then move the branch itself —
        // reset, not merge, so a rollback lands and local commits never block it.
        GitManager.inTree(git, () -> {
            git.reset().setMode(ResetCommand.ResetType.HARD).call();
            git.clean().setCleanDirectories(true).call();
            if (switched) {
                checkout(git, repo, branch, remoteName);
            }
            return git.reset().setMode(ResetCommand.ResetType.HARD).setRef(tracked.getName()).call();
        });

        String propsNote = ProjectProps.settle(props, keptProps,
                GitRunnerRecord.get().keepsProjectProperties(project), "branch", project, warning);

        // The rollback leads: it is the one thing in this message someone reading the log is
        // looking for.
        StringBuilder m = new StringBuilder();
        if (before != null && !switched && isAncestor(repo, tracked, before)) {
            m.append("Rolled back. ");
        }
        if (!overwritten.isEmpty()) {
            m.append("Overwrote ").append(overwritten.size()).append(" uncommitted change(s). ");
        }
        if (propsNote != null) {
            m.append(Character.toUpperCase(propsNote.charAt(0))).append(propsNote.substring(1)).append(". ");
        }
        m.append(switched
                ? "Switched from " + current + " to " + branch + "; replaced with" : "Replaced with");
        return m.toString();
    }

    private static boolean isAncestor(Repository repo, ObjectId maybeAncestor, ObjectId of) {
        try (RevWalk walk = new RevWalk(repo)) {
            return walk.isMergedInto(walk.parseCommit(maybeAncestor), walk.parseCommit(of));
        } catch (Exception e) {
            return false;
        }
    }

    /** Paths that differ between two commits; empty when either end is unknown. */
    private static List<String> changedPaths(Repository repo, ObjectId from, ObjectId to) {
        List<String> out = new ArrayList<>();
        if (from == null || to == null || from.equals(to)) {
            return out;
        }
        try (RevWalk walk = new RevWalk(repo);
             ObjectReader reader = repo.newObjectReader();
             Git git = new Git(repo)) {
            CanonicalTreeParser oldTree = new CanonicalTreeParser();
            oldTree.reset(reader, walk.parseCommit(from).getTree());
            CanonicalTreeParser newTree = new CanonicalTreeParser();
            newTree.reset(reader, walk.parseCommit(to).getTree());
            for (DiffEntry entry : git.diff().setOldTree(oldTree).setNewTree(newTree).call()) {
                out.add(DiffEntry.ChangeType.DELETE.equals(entry.getChangeType())
                        ? entry.getOldPath() : entry.getNewPath());
            }
        } catch (Exception e) {
            logger.debug("Could not diff {}..{} for the sync event.", from.getName(), to.getName(), e);
        }
        return out;
    }

}

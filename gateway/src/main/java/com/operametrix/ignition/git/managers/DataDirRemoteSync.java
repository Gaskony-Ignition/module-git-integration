package com.operametrix.ignition.git.managers;

import static com.operametrix.ignition.git.managers.DataDirGitManager.authOrigin;
import static com.operametrix.ignition.git.managers.DataDirGitManager.changedBetween;
import static com.operametrix.ignition.git.managers.DataDirGitManager.commitAll;
import static com.operametrix.ignition.git.managers.DataDirGitManager.commitsNotIn;
import static com.operametrix.ignition.git.managers.DataDirGitManager.dataDir;
import static com.operametrix.ignition.git.managers.DataDirGitManager.fetchBranch;
import static com.operametrix.ignition.git.managers.DataDirGitManager.gatewayAuthor;
import static com.operametrix.ignition.git.managers.DataDirGitManager.isConfigPath;
import static com.operametrix.ignition.git.managers.DataDirGitManager.isInitialized;
import static com.operametrix.ignition.git.managers.DataDirGitManager.isNestedRepo;
import static com.operametrix.ignition.git.managers.DataDirGitManager.midOperation;
import static com.operametrix.ignition.git.managers.DataDirGitManager.outsideLock;
import static com.operametrix.ignition.git.managers.DataDirGitManager.pullFromBranch;
import static com.operametrix.ignition.git.managers.DataDirGitManager.pushBranch;
import static com.operametrix.ignition.git.managers.DataDirGitManager.refuseMidOperation;
import static com.operametrix.ignition.git.managers.DataDirGitManager.requireInitialised;
import static com.operametrix.ignition.git.managers.DataDirGitManager.trackingRef;
import static com.operametrix.ignition.git.managers.DataDirGitManager.writeGitignore;
import static com.operametrix.ignition.git.managers.DataDirGitManager.DATA_DIR_LOCK;
import static com.operametrix.ignition.git.managers.DataDirGitManager.ORIGIN;
import static com.operametrix.ignition.git.managers.DataDirGitManager.logger;
import com.operametrix.ignition.git.managers.DataDirGitManager.PullResult;
import com.operametrix.ignition.git.automation.GitEvent;
import com.operametrix.ignition.git.automation.GitEvents;
import com.operametrix.ignition.git.records.GitConfigRemoteRecord;
import org.eclipse.jgit.api.CommitCommand;
import org.eclipse.jgit.api.FetchCommand;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.LsRemoteCommand;
import org.eclipse.jgit.api.ResetCommand;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.ignore.FastIgnoreRule;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.URIish;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Map;
import static com.operametrix.ignition.git.GatewayHook.getContext;

/** Joining, matching, replacing from, pulling from and restoring the data directory repository. */
public abstract class DataDirRemoteSync extends DataDirIgnoreTree {

    /** Commits on the fetched remote branch that are not here, and whether it shares no history. */
    public record Relation(int behind, boolean unrelated) {}

    /**
     * What Join remote history would delete: files on the fetched remote branch, outside
     * {@code config/} (and {@code projects/} in Combined), that this gateway does not have, and
     * files anywhere that this gateway has but does not version ({@code .gitignore} or never
     * versioned: {@code ignition.conf}, {@code users.json}). The join commits this gateway's files
     * as they are, so each of these goes from the branch. {@code missing} holds the first kind,
     * {@code unversioned} the second.
     */
    public record JoinDeletions(List<String> missing, List<String> unversioned) {
        static final JoinDeletions NONE = new JoinDeletions(List.of(), List.of());
    }

    public static JoinDeletions joinDeletions() {
        GitConfigRemoteRecord remote = GitConfigRemoteRecord.get();
        if (remote == null || !isInitialized()) {
            return JoinDeletions.NONE;
        }
        boolean combined = GitManager.combined();
        synchronized (DATA_DIR_LOCK) {
            try (Git git = GitManager.getGit(dataDir())) {
                Repository repo = git.getRepository();
                ObjectId tip = repo.resolve(trackingRef(pushBranch(repo, remote)) + "^{tree}");
                if (tip == null) {
                    return JoinDeletions.NONE;
                }
                List<String> missing = new ArrayList<>();
                List<String> unversioned = new ArrayList<>();
                List<FastIgnoreRule> rules = ignoreRules();
                try (org.eclipse.jgit.treewalk.TreeWalk tw = new org.eclipse.jgit.treewalk.TreeWalk(repo)) {
                    tw.addTree(tip);
                    tw.setRecursive(true);
                    while (tw.next()) {
                        String p = tw.getPathString();
                        if (p.equals(".gitignore")) {
                            continue;
                        }
                        boolean here = Files.exists(dataDir().resolve(p));
                        boolean inside = p.startsWith("config/") || (combined && p.startsWith("projects/"));
                        // The join's add skips what this gateway does not version, so the remote's
                        // copy goes too, though a file of that name is here (another gateway's
                        // ignition.conf or password hashes).
                        if (here ? unversioned(rules, p) : !inside) {
                            (here ? unversioned : missing).add(p);
                        }
                    }
                }
                return new JoinDeletions(missing, unversioned);
            } catch (Exception e) {
                return JoinDeletions.NONE;
            }
        }
    }

    /** Excluded by the never-versioned block or by {@code .gitignore}, itself or a folder above it. */
    static boolean unversioned(List<FastIgnoreRule> rules, String path) {
        if (IgnoreRules.denied(path)) {
            return true;
        }
        for (int i = path.indexOf('/'); i >= 0; i = path.indexOf('/', i + 1)) {
            if (decide(rules, path.substring(0, i), true).excluded()) {
                return true;
            }
        }
        return decide(rules, path, false).excluded();
    }

    public static Relation relation() {
        GitConfigRemoteRecord remote = GitConfigRemoteRecord.get();
        if (remote == null || !isInitialized()) {
            return new Relation(0, false);
        }
        synchronized (DATA_DIR_LOCK) {
            try (Git git = GitManager.getGit(dataDir())) {
                Repository repo = git.getRepository();
                ObjectId head = repo.resolve("HEAD");
                ObjectId tip = repo.resolve(trackingRef(pushBranch(repo, remote)));
                if (head == null || tip == null) {
                    return new Relation(0, false);
                }
                try (RevWalk walk = new RevWalk(repo)) {
                    walk.setRevFilter(org.eclipse.jgit.revwalk.filter.RevFilter.MERGE_BASE);
                    walk.markStart(walk.parseCommit(head));
                    walk.markStart(walk.parseCommit(tip));
                    if (walk.next() == null) {
                        return new Relation(0, true);
                    }
                    walk.reset();
                    walk.setRevFilter(org.eclipse.jgit.revwalk.filter.RevFilter.ALL);
                    walk.markStart(walk.parseCommit(tip));
                    walk.markUninteresting(walk.parseCommit(head));
                    int n = 0;
                    for (RevCommit ignored : walk) {
                        n++;
                    }
                    return new Relation(n, false);
                }
            } catch (Exception e) {
                return new Relation(0, false);
            }
        }
    }

    /**
     * Pull on the Versioning page: the push branch merged in (fast-forward or merge), as
     * {@link #pullFromBranch} does for a delivery but without the GitHub-merged check, which is for
     * unattended deliveries. Refuses with the files when anything is uncommitted.
     */
    public static PullResult pullConfig() {
        return pullConfig(false);
    }

    /** {@code keepConflicts}: a merge that conflicts is left open for Changes' conflict view. */
    public static PullResult pullConfig(boolean keepConflicts) {
        GitConfigRemoteRecord remote = GitConfigRemoteRecord.get();
        if (remote == null) {
            throw new RuntimeException("No remote configured.");
        }
        PolicyGate.checkDelivery("pull");
        String branch;
        synchronized (DATA_DIR_LOCK) {
            try (Git git = GitManager.getGit(dataDir())) {
                branch = pushBranch(git.getRepository(), remote);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
        PullResult r = pullFromBranch(branch, false, keepConflicts);
        if (!r.changed() && r.files().isEmpty() && GitManager.combined()) {
            GitProjectManager.loadIfStale(null);
        }
        return r;
    }

    /** The branch Push sends to; the caller holds the lock. */
    private static String pushBranchOf(GitConfigRemoteRecord remote) {
        try (Git git = GitManager.getGit(dataDir())) {
            return pushBranch(git.getRepository(), remote);
        } catch (Exception e) {
            throw new RuntimeException(e.getMessage() == null ? e.toString() : e.getMessage(), e);
        }
    }

    /** Fetches {@code branch} into its tracking ref, outside the repository's lock. */
    private static void fetchTracking(GitConfigRemoteRecord remote, String branch) {
        outsideLock(git -> fetchTracking(git, remote, branch));
    }

    private static Object fetchTracking(Git git, GitConfigRemoteRecord remote, String branch) throws Exception {
        FetchCommand fetch = git.fetch().setRemote(ORIGIN).setRemoveDeletedRefs(true)
                .setRefSpecs(new RefSpec("+refs/heads/" + branch + ":" + trackingRef(branch)));
        authOrigin(git, fetch, remote);
        return fetchBranch(fetch, branch);
    }

    /** Where Join remote history leaves the branch's previous tip (this gateway's own history). */
    public static final String BEFORE_JOIN_REF = "refs/git-module/before-join";

    /**
     * Join remote history: for a remote branch with no commit in common with this gateway's
     * repository (each gateway's repository starts with its own first commit), move this branch to
     * the remote tip keeping the working tree as it is (soft reset), and commit what differs as one
     * commit. Nothing on the gateway changes; push and pull work from then on.
     *
     * @return the new commit
     */
    public static String joinRemoteHistory(String user) {
        PolicyGate.check(PolicyGate.Action.BRANCH_SWITCH);
        GitConfigRemoteRecord remote = GitConfigRemoteRecord.get();
        if (remote == null) {
            throw new RuntimeException("No remote configured.");
        }
        String branch;
        synchronized (DATA_DIR_LOCK) {
            requireInitialised();
            refuseMidOperation();
            branch = pushBranchOf(remote);
        }
        // The network outside the lock, so a slow remote holds up no commit; what is checked below is
        // read again inside it.
        fetchTracking(remote, branch);
        synchronized (DATA_DIR_LOCK) {
            // Delete versioning may have run since the fetch, and a write now would make a .git again.
            requireInitialised();
            refuseMidOperation();
            if (!branch.equals(pushBranchOf(remote))) {
                throw new RuntimeException("The branch was switched while the remote was being read."
                        + " Nothing was changed; try again.");
            }
            ConfigAutoCommitter.hold(30_000);
            try (Git git = GitManager.getGit(dataDir())) {
                commitAll("Config changes before joining the remote history");
                Repository repo = git.getRepository();
                ObjectId tip = repo.resolve(trackingRef(branch));
                if (tip == null) {
                    throw new RuntimeException(PullGuard.missingBranch(branch, ORIGIN));
                }
                String layout = LayoutCheck.problem(repo, tip, null, ORIGIN + "/" + branch, GitManager.combined());
                if (layout != null) {
                    throw new RuntimeException(layout);
                }
                if (!relation().unrelated()) {
                    throw new RuntimeException(ORIGIN + "/" + branch + " already shares history with this gateway's"
                            + " repository; use Pull instead. Nothing was changed.");
                }
                // This gateway's own history leaves the branch: keep it under a ref, so it can be
                // found and is never garbage-collected.
                RefUpdate keep = repo.updateRef(BEFORE_JOIN_REF);
                keep.setNewObjectId(repo.resolve("HEAD"));
                keep.setForceUpdate(true);
                keep.update();
                String who = user != null ? user : gatewayAuthor();
                // HEAD moves to the remote tip before the commit puts this gateway's config back on
                // top: one step for a list read, which in between saw the difference as uncommitted.
                String commit = GitManager.inTree(git, () -> {
                    git.reset().setMode(ResetCommand.ResetType.SOFT).setRef(tip.name()).call();
                    git.add().addFilepattern(".").call();
                    git.add().setUpdate(true).addFilepattern(".").call();
                    return git.commit()
                            .setMessage(PolicyGate.trailer("This gateway's config on top of " + ORIGIN + "/" + branch))
                            .setAuthor(who, "").setCommitter(gatewayAuthor(), "").call().getName();
                });
                org.eclipse.jgit.lib.StoredConfig cfg = repo.getConfig();
                cfg.setString("branch", repo.getBranch(), "remote", ORIGIN);
                cfg.setString("branch", repo.getBranch(), "merge", "refs/heads/" + branch);
                cfg.save();
                GitEvents.fire(GitEvent.of(GitEvent.PULL).config().user(who).branch(branch).commit(commit)
                        .message("Joined " + ORIGIN + "/" + branch + ": this gateway's config committed on top; its earlier"
                                + " history is kept at " + BEFORE_JOIN_REF).success());
                return commit;
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException(e.getMessage() == null ? e.toString() : e.getMessage(), e);
            } finally {
                ConfigAutoCommitter.hold(6_000);
            }
        }
    }

    /**
     * Number of commits on the local branch that are not yet on the remote tracking ref — the
     * "unsynced" count for the page's sync indicator. When nothing has been pushed yet, every
     * commit counts. 0 when no remote is configured or the branches are level.
     */
    public static int aheadCount() {
        GitConfigRemoteRecord remote = GitConfigRemoteRecord.get();
        // Guard on the repo existing too: after a gwbk restore the remote record survives but
        // .git does not, and calling getGit() on the missing repo would log a spurious ERROR
        // on every /remote poll. Not-initialized ⇒ nothing pushed ⇒ 0 ahead.
        if (remote == null || !isInitialized()) {
            return 0;
        }
        synchronized (DATA_DIR_LOCK) {
            try (Git git = GitManager.getGit(dataDir())) {
                Repository repo = git.getRepository();
                ObjectId head = repo.resolve("HEAD");
                if (head == null) {
                    return 0;
                }
                try (RevWalk walk = new RevWalk(repo)) {
                    walk.markStart(walk.parseCommit(head));
                    ObjectId trackingId = repo.resolve(trackingRef(pushBranch(repo, remote)));
                    if (trackingId != null) {
                        walk.markUninteresting(walk.parseCommit(trackingId));
                    }
                    int count = 0;
                    for (RevCommit ignored : walk) {
                        count++;
                    }
                    return count;
                }
            } catch (Exception e) {
                logger.warn("Could not compute the unsynced commit count", e);
                return 0;
            }
        }
    }

    /**
     * A throwaway repository for an ls-remote with no local one. Without a repository JGit reads
     * http.followRedirects from nowhere and follows the first redirect, credential and all.
     */
    static Repository noRedirects() {
        Repository mem = new org.eclipse.jgit.internal.storage.dfs.InMemoryRepository(
                new org.eclipse.jgit.internal.storage.dfs.DfsRepositoryDescription("remote-test"));
        mem.getConfig().setString("http", null, "followRedirects", "false");
        return mem;
    }

    /** Validate URI + credential with an ls-remote — touches no local or remote state. */
    public static void testRemote(String uri, long sshKeyId, long httpsCredentialId) {
        GitConfigRemoteRecord saved = GitConfigRemoteRecord.get();
        String mismatch = saved == null ? null
                : PolicyGate.credentialMismatch(PolicyGate.hostOf(saved.getUri()), uri);
        if (mismatch != null) {
            throw new RuntimeException("The saved credential belongs to " + PolicyGate.hostOf(saved.getUri())
                    + "; enter the secret again to test " + PolicyGate.hostOf(uri) + ".");
        }
        try {
            try (Repository mem = noRedirects()) {
                LsRemoteCommand lsRemote = Git.wrap(mem).lsRemote().setRemote(uri).setHeads(true);
                GitManager.setAuthenticationFromIds(lsRemote, uri, sshKeyId, httpsCredentialId);
                lsRemote.call();
            }
        } catch (PolicyGate.Refused e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e.getMessage() == null ? e.toString() : e.getMessage(), e);
        }
    }

    /** Test with raw plaintext secrets (not yet persisted) — used by the inline Configure drawer. */
    public static void testRemoteRaw(String uri, String sshKeyPlaintext, String httpsUser,
                                     String httpsPassword) {
        try {
            try (Repository mem = noRedirects()) {
                LsRemoteCommand lsRemote = Git.wrap(mem).lsRemote().setRemote(uri).setHeads(true);
                GitManager.setAuthenticationRaw(lsRemote, uri, sshKeyPlaintext, httpsUser, httpsPassword);
                lsRemote.call();
            }
        } catch (PolicyGate.Refused e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e.getMessage() == null ? e.toString() : e.getMessage(), e);
        }
    }

    /**
     * Refused while an operation is open or there is a real uncommitted change, a tracked file's or an
     * untracked one: the hard reset (and a fresh repository's clean) of an update from remote would
     * take them, in Combined every project's too.
     */
    static void refuseUncommittedForReset(Git git) throws Exception {
        Repository repo = git.getRepository();
        String busy = midOperation(repo);
        if (busy != null) {
            throw new RuntimeException("Refused: " + busy);
        }
        Path work = repo.getWorkTree().toPath();
        List<String> edits = IgnitionReformat.realChanges(repo, git.status().call()).stream()
                .filter(p -> !Files.isDirectory(work.resolve(p).resolve(".git"))).sorted().toList();
        if (!edits.isEmpty()) {
            throw new RuntimeException("Update from remote would discard " + edits.size()
                    + " uncommitted change(s); commit or discard them first: "
                    + String.join(", ", edits.subList(0, Math.min(10, edits.size())))
                    + (edits.size() > 10 ? ", …" : ""));
        }
    }

    /** Test seam: runs between the recheck and the backup of {@link #moveToRemote}. */
    static volatile Runnable beforeUpdateBackup = () -> {
    };

    /**
     * Update from remote's move of the branch (and HEAD) and the working tree to {@code remoteId},
     * under the tree lock. An existing repository is checked again for uncommitted changes inside
     * that lock, immediately before the hard reset: a file saved during the fetch, or while this
     * waited for the lock, would otherwise go with the reset. Then, every time, the uncommitted
     * files as they are on disk are kept on top of HEAD in {@code refs/gitcfg/backup/<time>-update-from-remote}
     * (seven days), immediately before the reset.
     */
    static void moveToRemote(Git git, String branch, ObjectId remoteId, boolean fresh) throws Exception {
        Repository repo = git.getRepository();
        GitManager.inTree(git, () -> {
            ProjectFile.check(repo, remoteId);
            // Under the tree lock and immediately before the reset: a save made while this waited
            // for the lock is caught here instead of being lost to the reset.
            if (!fresh) {
                refuseUncommittedForReset(git);
            }
            beforeUpdateBackup.run();
            // Immediately before the reset, every time: what it replaces is kept for seven days.
            PageReset.writeBackup(repo, repo.resolve(Constants.HEAD), uncommittedFiles(repo, git),
                    "update-from-remote", null);
            PageReset.prune(repo, System.currentTimeMillis());
            git.branchCreate().setName(branch).setStartPoint(remoteId.name()).setForce(true).call();
            repo.updateRef(Constants.HEAD).link("refs/heads/" + branch);
            if (fresh) {
                // Fresh repo laid over a restored working tree: config/ exists but is untracked,
                // so a hard reset would hit checkout conflicts. Stage the remote tree (MIXED)
                // then overwrite the tracked files via a path-checkout. clean() runs WITHOUT
                // setCleanDirectories(true): a directory clean deletes untracked dirs wholesale,
                // taking gitignored runtime data nested inside them with it (e.g. the tag value
                // store config/ignition/tags/valueStore.idb) — JGit does not spare it.
                git.reset().setMode(ResetCommand.ResetType.MIXED).setRef(remoteId.name()).call();
                git.checkout().setStartPoint(remoteId.name()).setAllPaths(true).call();
                git.clean().call();
            } else {
                // Existing repo (fast-forward): a hard reset moves tracked files (add/modify/
                // delete) to the remote tip and leaves untracked/ignored runtime data — the tag
                // value store, db, keystore — untouched. No clean needed.
                git.reset().setMode(ResetCommand.ResetType.HARD).setRef(remoteId.name()).call();
            }
            return null;
        });
    }

    /**
     * Bring config up to the configured remote's HEAD and apply it to the running gateway. Handles
     * two entry states:
     * <ul>
     *   <li><b>Not initialized</b> — e.g. after a gateway-backup restore, which brings back
     *       {@code config/} and the surviving {@link GitConfigRemoteRecord} but <em>not</em>
     *       {@code <dataDir>/.git}: the repo is re-created, {@code origin} is wired from the record,
     *       and the remote branch is fetched and laid down.</li>
     *   <li><b>Initialized but behind</b> — fetch and fast-forward the working tree to the remote tip.</li>
     * </ul>
     * Refuses when the local branch has diverged (commits not on the remote) so nothing is discarded —
     * push or restore those first. The working tree is forced to exactly the remote tree the same way
     * {@link GitManager#restoreTree} does (overwrite tracked, {@code git clean} untracked), so gitignored
     * key material (keystore / projects / db / {@code config/local}) is preserved. Returns the new HEAD
     * short hash.
     */
    public static String updateFromRemote() {
        GitConfigRemoteRecord remote = GitConfigRemoteRecord.get();
        if (remote == null) {
            throw new RuntimeException("No remote is configured to update from.");
        }
        String branch = remote.getBranch();
        boolean fresh;
        synchronized (DATA_DIR_LOCK) {
            fresh = !isInitialized();
            if (!fresh) {
                try (Git git = GitManager.getGit(dataDir())) {
                    refuseUncommittedForReset(git);
                } catch (RuntimeException e) {
                    throw e;
                } catch (Exception e) {
                    throw new RuntimeException(e.getMessage() == null ? e.toString() : e.getMessage(), e);
                }
            }
        }
        if (!fresh) {
            // The network outside the lock, so a slow remote holds up no commit. A repository made below
            // is fetched inside it: it has no commit yet, so there is none to hold up, and one made
            // before the remote's history is in place would part from it.
            fetchTracking(remote, branch);
        }
        synchronized (DATA_DIR_LOCK) {
            if (fresh == isInitialized()) {
                throw new RuntimeException("Config versioning was " + (fresh ? "initialised" : "deleted")
                        + " meanwhile. Nothing was changed; try again.");
            }
            try {
                if (fresh) {
                    // Re-establish the repo from the saved remote (post-restore recovery).
                    try (Git git = Git.init().setDirectory(dataDir().toFile())
                            .setInitialBranch(MasterRename.initialBranch(branch)).call()) {
                        RepoHardening.harden(git.getRepository());
                        git.remoteAdd().setName(ORIGIN).setUri(new URIish(remote.getUri())).call();
                    }
                    if (!Files.exists(dataDir().resolve(".gitignore"))) {
                        writeGitignore();
                    }
                }
                try (Git git = GitManager.getGit(dataDir())) {
                    Repository repo = git.getRepository();
                    if (fresh) {
                        fetchTracking(git, remote, branch);
                    } else {
                        refuseUncommittedForReset(git);
                    }

                    ObjectId remoteId = repo.resolve(trackingRef(branch));
                    if (remoteId == null) {
                        throw new RuntimeException(PullGuard.missingBranch(branch, ORIGIN));
                    }
                    // Without the branch's .gitignore the gateway's runtime data (db/, ignition.conf,
                    // users.json) is no longer ignored: the clean below or the next commit takes it.
                    try (RevWalk walk = new RevWalk(repo)) {
                        if (TreeWalk.forPath(repo, Constants.DOT_GIT_IGNORE, walk.parseCommit(remoteId).getTree()) == null) {
                            throw new RuntimeException(ORIGIN + "/" + branch + " has no .gitignore at the top, so"
                                    + " taking it on would expose this gateway's own data (db/, ignition.conf) to git."
                                    + " Push this gateway's .gitignore to that branch first.");
                        }
                    }
                    String layout = LayoutCheck.problem(repo, remoteId, fresh ? null : repo.resolve(Constants.HEAD), ORIGIN + "/" + branch,
                            GitManager.combined());
                    if (layout != null) {
                        throw new RuntimeException(layout);
                    }

                    ObjectId head = fresh ? null : repo.resolve(Constants.HEAD);
                    if (head != null) {
                        if (head.equals(remoteId)) {
                            return remoteId.abbreviate(7).name();  // already up to date
                        }
                        try (RevWalk walk = new RevWalk(repo)) {
                            boolean remoteContainsLocal = walk.isMergedInto(
                                    walk.parseCommit(head), walk.parseCommit(remoteId));
                            if (!remoteContainsLocal) {
                                throw new RuntimeException("Local config has commit(s) not on the remote. "
                                        + "Push or restore first — update-from-remote won't discard them.");
                            }
                            // The branch force-moved below may not be the checked-out one.
                            ObjectId existing = repo.resolve(Constants.R_HEADS + branch);
                            if (existing != null && !walk.isMergedInto(walk.parseCommit(existing),
                                    walk.parseCommit(remoteId))) {
                                throw new RuntimeException("Local branch '" + branch + "' has commit(s) not on the"
                                        + " remote. Push or restore first — update-from-remote won't discard them.");
                            }
                        }
                    }

                    moveToRemote(git, branch, remoteId, fresh);

                    applyConfigToRunningGateway();
                    if (GitManager.combined()) {
                        applyProjects(changedBetween(repo, head, remoteId));
                    }
                    return remoteId.abbreviate(7).name();
                }
            } catch (RuntimeException e) {
                if (fresh && e instanceof Refusal) {
                    // Nothing was laid down, so the repository made above goes too.
                    try {
                        DataDirGitManager.deleteRecursively(dataDir().resolve(".git"));
                    } catch (java.io.IOException ex) {
                        logger.warn("Could not remove the repository made for an update that was refused", ex);
                    }
                }
                throw e;
            } catch (Exception e) {
                logger.error("Update-from-remote failed", e);
                throw new RuntimeException(e.getMessage() == null ? e.toString() : e.getMessage(), e);
            }
        }
    }

    /** What Match remote would do to the checked-out branch; {@code commits} are subjects, newest first. */
    public record MatchPreview(String local, String remote, String head, int ahead, int behind, List<String> commits,
                               int uncommitted, boolean sameContents, int differingFiles, String tip,
                               List<String> uncommittedFiles, String id) {}

    /**
     * Fetches the push branch and reports what Match remote would discard; changes nothing local. The
     * list is kept under a new id, for {@code who} alone: a confirm names it, so another user's
     * preview, or the same user's in another tab, never stands in for it.
     */
    public static MatchPreview matchRemotePreview(String who) {
        GitConfigRemoteRecord remote = GitConfigRemoteRecord.get();
        if (remote == null) {
            throw new RuntimeException("No remote configured.");
        }
        String branch;
        synchronized (DATA_DIR_LOCK) {
            try (Git git = GitManager.getGit(dataDir())) {
                branch = pushBranch(git.getRepository(), remote);
            } catch (Exception e) {
                throw new RuntimeException(e.getMessage() == null ? e.toString() : e.getMessage(), e);
            }
        }
        // Network outside the lock; the comparison below reads the branch inside it.
        outsideLock(git -> {
            FetchCommand fetch = git.fetch().setRemote(ORIGIN).setRemoveDeletedRefs(true)
                    .setRefSpecs(new RefSpec("+refs/heads/" + branch + ":" + trackingRef(branch)));
            authOrigin(git, fetch, remote);
            return fetchBranch(fetch, branch);
        });
        synchronized (DATA_DIR_LOCK) {
            // Delete versioning may have run since the fetch, and a write now would make a .git again.
            requireInitialised();
            try (Git git = GitManager.getGit(dataDir())) {
                Repository repo = git.getRepository();
                String local = repo.getBranch();
                ObjectId tip = repo.resolve(trackingRef(branch));
                ObjectId head = repo.resolve(Constants.HEAD);
                if (tip == null) {
                    throw new RuntimeException(PullGuard.missingBranch(branch, ORIGIN));
                }
                List<String> subjects = new ArrayList<>();
                int ahead = 0;
                boolean same = false;
                try (RevWalk walk = new RevWalk(repo)) {
                    if (head != null) {
                        walk.markStart(walk.parseCommit(head));
                        walk.markUninteresting(walk.parseCommit(tip));
                        for (RevCommit c : walk) {
                            ahead++;
                            if (subjects.size() < 20) {
                                subjects.add(c.getShortMessage());
                            }
                        }
                        same = walk.parseCommit(head).getTree().equals(walk.parseCommit(tip).getTree());
                    }
                }
                int behind = head == null ? 0 : commitsNotIn(repo, tip, head);
                List<String> dirty = uncommittedFiles(repo, git);
                MatchPreview shown = new MatchPreview(local, ORIGIN + "/" + branch, head == null ? "" : head.getName(),
                        ahead, behind, subjects, dirty.size(), same, same ? 0 : changedBetween(repo, head, tip).size(),
                        tip.getName(), dirty, java.util.UUID.randomUUID().toString());
                long now = System.currentTimeMillis();
                PREVIEWS.values().removeIf(k -> now - k.at() > PREVIEW_TTL_MS);
                PREVIEWS.put(shown.id(), new KeptPreview(previewKey(who), shown, now));
                return shown;
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException(e.getMessage() == null ? e.toString() : e.getMessage(), e);
            }
        }
    }

    /**
     * Match remote: the checked-out branch becomes the remote's {@code pushTo} branch, exactly.
     *
     * @param previewId     the id of the list the user confirmed; used once, whatever the outcome
     * @param previewedHead the HEAD the preview listed; refused if a commit has landed since, so
     *                      nothing is discarded that the user was not shown
     */
    public static ReplaceResult matchRemote(String previewId, String previewedHead, String who) {
        GitConfigRemoteRecord remote = GitConfigRemoteRecord.get();
        if (remote == null) {
            throw new RuntimeException("No remote configured.");
        }
        // Taken out before anything else, the policy included: a list is confirmed once, and any
        // refusal drops it too.
        KeptPreview kept = previewId == null ? null : PREVIEWS.remove(previewId);
        // A reset to the remote's branch: allowed where Sync — replace is, not where only pull is,
        // and, being a hard reset, only where the "Reset and undo" policy is on (Nigel, 22/12/2026).
        PolicyGate.checkDelivery("replace");
        PolicyGate.check(PolicyGate.Action.MATCH_REMOTE);
        String local;
        String branch;
        synchronized (DATA_DIR_LOCK) {
            refuseMidOperation();
            try (Git git = GitManager.getGit(dataDir())) {
                local = git.getRepository().getBranch();
                branch = pushBranch(git.getRepository(), remote);
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
        if (kept == null || !kept.who().equals(previewKey(who))
                || System.currentTimeMillis() - kept.at() > PREVIEW_TTL_MS
                || !kept.preview().head().equals(previewedHead)) {
            throw new RuntimeException("Open Match remote again to see what it would discard.");
        }
        return replaceFromBranch(local, branch, true, kept.preview(), who);
    }

    /** A Match remote list as shown, by its id: whose it is and when it was made. */
    record KeptPreview(String who, MatchPreview preview, long at) {}

    /** The lists shown and not yet confirmed; one expires after 10 minutes unconfirmed. */
    static final Map<String, KeptPreview> PREVIEWS = new ConcurrentHashMap<>();
    static final long PREVIEW_TTL_MS = 10 * 60 * 1000L;

    static String previewKey(String who) {
        return who == null ? "" : who;
    }

    /** The uncommitted changes a hard reset would take, sorted (not Ignition's own reformatting). */
    static List<String> uncommittedFiles(Repository repo, Git git) throws Exception {
        return IgnitionReformat.realChanges(repo, git.status().call()).stream()
                .filter(p -> !isNestedRepo(p)).sorted().toList();
    }

    /** Outcome of one {@link #replaceFromBranch} run. {@code commit} is empty when nothing was done. */
    public record ReplaceResult(boolean changed, String commit, int discardedCommits,
                                int discardedChanges, List<String> files, boolean rolledBack,
                                String refused, boolean firstRefusal, String backup) {
        public ReplaceResult(boolean changed, String commit, int discardedCommits, int discardedChanges,
                             List<String> files, boolean rolledBack) {
            this(changed, commit, discardedCommits, discardedChanges, files, rolledBack, null, false, null);
        }

        /** Not installed: the tip is not merged through GitHub ({@code firstRefusal}: say so in the log). */
        static ReplaceResult refused(String why, boolean first) {
            return new ReplaceResult(false, "", 0, 0, List.of(), false, why, first, null);
        }
    }

    /** Ref holding the last remote tip a branch-follow replaced the config with. */
    static final String SYNCED_REF = "refs/git-module/config-synced";

    /**
     * Makes config exactly the remote branch: fetch, then, unless the tip is the one last applied and
     * HEAD already has its tree, point the local branch and HEAD at it, hard-reset, remove untracked
     * files the repository does not ignore, and apply with a settings rescan. Local commits and
     * uncommitted changes are discarded and counted; a branch moved backwards is followed.
     *
     * <p>Untracked files are removed one by one, not by {@code git clean -d}: a directory clean takes
     * gitignored runtime data nested inside an untracked directory with it (see
     * {@link #updateFromRemote()}).
     */
    public static ReplaceResult replaceFromBranch(String branch) {
        return replaceFromBranch(branch, branch, false);
    }

    /**
     * {@code localName}: the local branch to point at the remote's {@code branch}. {@code manual}: a
     * person asked (Match remote), so the "merged on GitHub" delivery check does not apply and a
     * gateway that is ahead with an identical tree is still reset.
     */
    public static ReplaceResult replaceFromBranch(String localName, String branch, boolean manual) {
        return replaceFromBranch(localName, branch, manual, null, null);
    }

    /**
     * @param shown Match remote only: the list the user confirmed. Refused if HEAD, the remote tip or
     *              the set of uncommitted files differs from it; a backup ref keeps what the reset drops.
     * @param who   Match remote only: the user, named in the backup
     */
    static ReplaceResult replaceFromBranch(String localName, String branch, boolean manual,
                                           MatchPreview shown, String who) {
        String previewedHead = shown == null ? null : shown.head();
        GitConfigRemoteRecord remote = GitConfigRemoteRecord.get();
        if (remote == null) {
            throw new RuntimeException("No remote is configured to follow.");
        }
        if (branch == null || branch.isBlank()) {
            throw new RuntimeException("No branch is set to follow.");
        }
        if (!isInitialized()) {
            throw new RuntimeException("Config versioning is not initialised.");
        }
        // The fetch only moves the remote-tracking ref, so it runs outside the lock (as in
        // pullFromBranch); everything that reads or changes the branch is checked again inside.
        outsideLock(git -> {
            FetchCommand fetch = git.fetch().setRemote(ORIGIN).setRemoveDeletedRefs(true)
                    .setRefSpecs(new RefSpec("+refs/heads/" + branch + ":" + trackingRef(branch)));
            authOrigin(git, fetch, remote);
            return fetchBranch(fetch, branch);
        });
        synchronized (DATA_DIR_LOCK) {
            // Delete versioning may have run since the fetch, and a write now would make a .git again.
            requireInitialised();
            try (Git git = GitManager.getGit(dataDir())) {
                Repository repo = git.getRepository();

                ObjectId tip = repo.resolve(trackingRef(branch));
                if (tip == null) {
                    throw new RuntimeException(PullGuard.missingBranch(branch, ORIGIN));
                }
                String layout = LayoutCheck.problem(repo, tip, null, ORIGIN + "/" + branch,
                        GitManager.combined());
                if (layout != null) {
                    throw new RuntimeException(layout);
                }
                ObjectId head = repo.resolve(Constants.HEAD);
                if (previewedHead != null && (head == null || !head.getName().equals(previewedHead))) {
                    throw new RuntimeException("The branch changed since the list was shown (a commit was made). "
                            + "Open Match remote again to see what it would discard now.");
                }
                if (shown != null && !tip.getName().equals(shown.tip())) {
                    throw new RuntimeException(ORIGIN + "/" + branch + " moved since the list was shown (now "
                            + tip.abbreviate(7).name() + "). Open Match remote again to see what it would bring in now.");
                }
                if (shown != null && !uncommittedFiles(repo, git).equals(shown.uncommittedFiles())) {
                    throw new RuntimeException("The uncommitted changes differ from the list that was shown. "
                            + "Open Match remote again to see what it would discard now.");
                }
                ProjectFile.check(repo, tip);
                ObjectId applied = repo.resolve(SYNCED_REF);
                if (!manual && !tip.equals(applied)) {
                    String notMerged = GitHubMerged.refusal(repo, tip, remote.getUri());
                    if (notMerged != null) {
                        return ReplaceResult.refused(notMerged, GitHubMerged.firstRefusal("config", tip));
                    }
                }

                try (RevWalk walk = new RevWalk(repo)) {
                    RevCommit tipCommit = walk.parseCommit(tip);
                    // Without the branch's .gitignore the reset drops this gateway's, and the
                    // untracked clean-up below then deletes its runtime data (db/, ignition.conf).
                    if (TreeWalk.forPath(repo, Constants.DOT_GIT_IGNORE, tipCommit.getTree()) == null) {
                        throw new RuntimeException(ORIGIN + "/" + branch + " has no .gitignore at the top, so"
                                + " replacing this gateway's config with it would delete the gateway's own data"
                                + " (db/, ignition.conf). Push this gateway's .gitignore to that branch first."
                                + " Nothing was changed.");
                    }
                    if (tip.equals(applied) && head != null && (!manual || head.equals(tip))
                            && walk.parseCommit(head).getTree().equals(tipCommit.getTree())) {
                        return new ReplaceResult(false, "", 0, 0, List.of(), false);
                    }

                    // Commits of the branch itself that the gateway had applied are not "local": a
                    // branch moved backwards drops them, but nobody on this gateway made them.
                    int discardedCommits = 0;
                    boolean rolledBack = head != null && !head.equals(tip) && walk.isMergedInto(
                            walk.parseCommit(tip), walk.parseCommit(head));
                    if (head != null) {
                        walk.reset();
                        walk.markStart(walk.parseCommit(head));
                        walk.markUninteresting(tipCommit);
                        // Match remote lists every commit not on the remote, so it counts them all.
                        if (applied != null && !manual) {
                            walk.markUninteresting(walk.parseCommit(applied));
                        }
                        for (RevCommit ignored : walk) {
                            discardedCommits++;
                        }
                    }
                    // The hard reset below takes every uncommitted change, projects' too in Combined.
                    int discardedChanges = (int) IgnitionReformat.realChanges(repo, git.status().call()).stream()
                            .filter(p -> !isNestedRepo(p)).count();
                    List<String> files = changedBetween(repo, head, tip);

                    // Match remote and the scheduled Sync — replace keep what they throw away, as Reset
                    // does: the old HEAD plus the uncommitted files as they are on disk, pruned after the
                    // same seven days.
                    String backup = null;
                    if (head != null && (discardedCommits > 0 || discardedChanges > 0)) {
                        backup = PageReset.writeBackup(repo, head, uncommittedFiles(repo, git),
                                shown != null ? "match-remote" : "sync-replace", shown != null ? who : null);
                        PageReset.prune(repo, System.currentTimeMillis());
                    }
                    // Hold the auto-committer first: it must not commit the rescan's own events, or
                    // a local commit lands on top of the tip just applied.
                    ConfigAutoCommitter.hold(30_000);
                    GitManager.inTree(git, () -> {
                        git.branchCreate().setName(localName).setStartPoint(tip.name()).setForce(true).call();
                        repo.updateRef(Constants.HEAD).link("refs/heads/" + localName);
                        ProjectScope.setUpstream(repo, ORIGIN, branch);
                        return git.reset().setMode(ResetCommand.ResetType.HARD).setRef(tip.name()).call();
                    });
                    // Combined: a project that exists only on this gateway is not the branch's to
                    // delete; it stays, and the Logs tab says so.
                    List<String> kept = ProjectScope.removeUntracked(repo, GitManager.combined());
                    for (String k : kept) {
                        logger.warnf("Sync - replace kept %s: it is on this gateway only, not on %s.", k, branch);
                        GitEvents.fire(GitEvent.of(GitEvent.SYNC).config().branch(branch).files(List.of(k))
                                .warning("Kept " + k + ": a project on this gateway only, not on " + branch
                                        + ". Commit it or delete it."));
                    }

                    RefUpdate mark = repo.updateRef(SYNCED_REF);
                    mark.setNewObjectId(tip);
                    mark.setForceUpdate(true);
                    mark.update();

                    applyConfigToRunningGateway();
                    if (GitManager.combined()) {
                        applyProjects(files);
                    }
                    ConfigAutoCommitter.hold(6_000);
                    return new ReplaceResult(true, tip.name(), discardedCommits, discardedChanges, files,
                            rolledBack, null, false, backup);
                }
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                logger.error("Config branch follow failed", e);
                throw new RuntimeException(e.getMessage() == null ? e.toString() : e.getMessage(), e);
            }
        }
    }

    /**
     * Restore config to exactly the state of {@code commitHash} and apply it to the running gateway.
     * Uses {@link GitManager#restoreTree} (keeps HEAD on the branch) then makes a forward
     * "Restore config to &lt;shortHash&gt;" commit, then triggers a config scan so the gateway picks
     * up the on-disk changes without a restart. No-op commit is skipped when nothing changed.
     */
    public static void restoreToCommit(String commitHash, String actingUser) {
        synchronized (DATA_DIR_LOCK) {
            refuseMidOperation();
            String shortHash;
            try (Git git = GitManager.getGit(dataDir())) {
                ObjectId id = git.getRepository().resolve(commitHash);
                if (id == null) {
                    throw new RuntimeException("Commit not found: " + commitHash);
                }
                shortHash = id.abbreviate(7).name();
                if (!GitManager.combined()) {
                    ProjectFile.check(git.getRepository(), id);
                }
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            // The restore overwrites the tree and cleans untracked files: commit what is pending first
            // (held on a protected branch, or inside the quiet period) so it stays in history. The
            // restore commits on this branch anyway, so a protected branch is no reason to skip it.
            commitAll("Config changes before restoring to " + shortHash);

            if (GitManager.combined()) {
                restoreOutsideProjects(commitHash);
            } else {
                GitManager.restoreTree(dataDir(), commitHash);
            }

            try (Git git = GitManager.getGit(dataDir())) {
                Status s = git.status().call();
                boolean staged = !s.getAdded().isEmpty() || !s.getChanged().isEmpty() || !s.getRemoved().isEmpty();
                if (!staged) {
                    logger.infof("Restore to %s produced no changes; skipping commit.", shortHash);
                    return;
                }
                CommitCommand commit = git.commit().setMessage(PolicyGate.trailer("Restore config to " + shortHash));
                commit.setAuthor(actingUser, GitManager.resolveUserEmail(actingUser));
                commit.call();
            } catch (Exception e) {
                logger.error("Error committing restore to " + commitHash, e);
                throw new RuntimeException(e);
            }
        }
        applyConfigToRunningGateway();
    }

    /**
     * {@link GitManager#restoreTree} for the Combined layout: everything but {@code projects/}, which
     * the Designer owns. Restoring the whole tree would throw away every project's uncommitted
     * work and delete projects created since that commit.
     */
    static void restoreOutsideProjects(String commitHash) {
        try (Git git = GitManager.getGit(dataDir())) {
            Repository repo = git.getRepository();
            ObjectId targetId = repo.resolve(commitHash);
            ObjectId headId = repo.resolve(Constants.HEAD);
            if (targetId == null || headId == null) {
                throw new RuntimeException("Commit not found: " + commitHash);
            }
            try (RevWalk walk = new RevWalk(repo)) {
                RevCommit target = walk.parseCommit(targetId);
                for (String path : changedBetween(repo, targetId, headId)) {
                    if (isConfigPath(path) && TreeWalk.forPath(repo, path, target.getTree()) == null) {
                        git.rm().addFilepattern(path).call();
                    }
                }
                var checkout = git.checkout().setStartPoint(target);
                boolean any = false;
                try (TreeWalk tw = new TreeWalk(repo)) {
                    tw.addTree(target.getTree());
                    tw.setRecursive(false);
                    while (tw.next()) {
                        if (isConfigPath(tw.getPathString())) {
                            checkout.addPath(tw.getPathString());
                            any = true;
                        }
                    }
                }
                if (any) {
                    checkout.call();
                }
                // File by file, never a directory clean: see restoreTree.
                java.util.Set<String> strays = new java.util.HashSet<>();
                for (String p : git.status().call().getUntracked()) {
                    if (isConfigPath(p)) {
                        strays.add(p);
                    }
                }
                if (!strays.isEmpty()) {
                    git.clean().setPaths(strays).call();
                }
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            logger.error("Error restoring config to " + commitHash, e);
            throw new RuntimeException(e);
        }
    }

    /**
     * Load changed project files into the running gateway (Combined: a pull, branch follow or
     * checkout of the gateway repository can change any project). Ignition does not notice files
     * changing under {@code projects/} on its own. One scan reads every project, and writes none
     * ({@link GitProjectManager#importProject}).
     *
     * @param changedPaths repo-relative paths, or null when any project may have changed
     */
    public static void applyProjects(List<String> changedPaths) {
        if (changedPaths != null && changedPaths.isEmpty()) {
            GitProjectManager.loadIfStale(null);
            return;
        }
        if (changedPaths != null && changedPaths.stream().noneMatch(p -> p.startsWith("projects/"))) {
            return;
        }
        GitProjectManager.load(changedPaths == null ? GitProjectManager.allOnDisk()
                : GitProjectManager.projectsIn(changedPaths), null);
    }

    /** Apply on-disk config to the running gateway in-process (no restart). */
    public static void applyConfigToRunningGateway() {
        try {
            getContext().getConfigurationManager().requestScan().join();
        } catch (Exception e) {
            logger.error("Error requesting config scan after restore", e);
            throw new RuntimeException(e);
        }
    }
}

package com.operametrix.ignition.git.managers;

import com.operametrix.ignition.git.records.GitPolicyRecord;
import com.operametrix.ignition.git.records.GitProjectsConfigRecord;
import com.operametrix.ignition.git.records.GitRemoteCredentialsRecord;
import com.operametrix.ignition.git.records.GitSyncRecord;
import org.eclipse.jgit.api.FetchCommand;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.LsRemoteCommand;
import org.eclipse.jgit.api.MergeCommand;
import org.eclipse.jgit.api.MergeResult;
import org.eclipse.jgit.api.PushCommand;
import org.eclipse.jgit.api.RebaseResult;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.BranchConfig.BranchRebaseMode;
import org.eclipse.jgit.lib.BranchTrackingStatus;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.PushResult;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.RemoteRefUpdate;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Fetch, Pull and Push of a project's own repository (Separate layout) from the Versioning page's
 * History tab. They authenticate with the project's credential, the one its delivery uses: the sync
 * record's user's, else the only one attached to the project's remote; never the signed-in user's
 * own. In Combined a project is in the gateway repository, whose remote actions are the config ones.
 */
public final class ProjectRemote {

    private ProjectRemote() {
    }

    /** The project's repository, the remote it uses and whose stored credential authenticates. */
    public record Target(RepoLocator.Repo repo, String remote, String user) {
    }

    public record Fetched(String branch, int ahead, int behind) {
    }

    /**
     * {@code conflicts}: the files a merge left open stopped on (only when asked to keep it);
     * {@code files}: what the pull changed.
     */
    public record Pulled(boolean changed, String branch, String commit, String message, List<String> conflicts,
                         List<String> files) {
        public Pulled(boolean changed, String branch, String commit, String message) {
            this(changed, branch, commit, message, List.of(), List.of());
        }

        public Pulled(boolean changed, String branch, String commit, String message, List<String> conflicts) {
            this(changed, branch, commit, message, conflicts, List.of());
        }
    }

    /** {@link GitProjectManager#reportEdited} for a pull by {@link #pull}, once it is loaded. */
    public static void reportEdited(String project, Pulled p, String user) throws Exception {
        try (Git git = GitManager.getGit(target(project).repo().root())) {
            GitProjectManager.reportEdited(git, p.files(), project, user);
        }
    }

    /** {@code url}: where it went, which need not be the project's remote any more. */
    public record Pushed(String from, String to, String commit, List<String> tags, String user, String url) {
    }

    /**
     * Whose stored credential a project's remote actions use, or a {@link Refusal} saying why there is
     * none; null for the practice project's own origin, which needs none. {@code remote}: the
     * project's remote name.
     */
    public static String credentialUser(String project, String remote) {
        if (PracticeProject.is(project)) {
            try {
                if (PracticeProject.ownsRemote(GitManager.getDataFolderPath(), project,
                        GitManager.remoteUrls(GitManager.repoFor(project).root(), remote))) {
                    return null;
                }
            } catch (Exception e) {
                throw new RuntimeException(e.getMessage(), e);
            }
        }
        GitProjectsConfigRecord pr = GitProjectsConfigRecord.findByProjectName(project);
        List<GitRemoteCredentialsRecord> attached = new ArrayList<>();
        if (pr != null) {
            for (GitRemoteCredentialsRecord c : GitRemoteCredentialsRecord.listByProject(pr.getId())) {
                if (remote.equals(c.getRemoteName()) && (c.getHttpsCredentialId() > 0 || c.getSshKeyId() > 0)) {
                    attached.add(c);
                }
            }
        }
        GitSyncRecord sync = GitSyncRecord.findByProject(project);
        String owner = sync == null ? null : sync.getIgnitionUser();
        if (owner != null && attached.stream().anyMatch(c -> owner.equalsIgnoreCase(c.getIgnitionUser()))) {
            return owner;
        }
        Set<String> users = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        attached.forEach(c -> users.add(c.getIgnitionUser()));
        if (users.size() == 1) {
            return users.iterator().next();
        }
        if (users.isEmpty()) {
            throw new Refusal("No credential is attached to " + project + "'s remote. Pick one in Projects ›"
                    + " Edit › Credential.");
        }
        throw new Refusal(users.size() + " users attached credentials to " + project + "'s remote ("
                + String.join(", ", users) + "). Set Authenticate as in Projects › Edit › Delivery to the one"
                + " the gateway uses.");
    }

    /** The project's repository, remote and credential user, or a refusal saying what is missing. */
    public static Target target(String project) {
        if (project == null || project.isBlank()) {
            throw new IllegalArgumentException("A project is required.");
        }
        String name = project.trim();
        // repoFor checks the name through SafePaths.
        RepoLocator.Repo repo = GitManager.repoFor(name);
        if (repo.scoped()) {
            throw new Refusal(name + " is in the gateway repository (Combined layout): its Fetch, Pull and Push"
                    + " are the gateway repository's.");
        }
        if (!Files.isDirectory(repo.root().resolve(".git"))) {
            throw new IllegalArgumentException("That repository is not initialised.");
        }
        GitSyncRecord sync = GitSyncRecord.findByProject(name);
        String remote = sync != null && sync.getRemoteName() != null && !sync.getRemoteName().isBlank()
                ? sync.getRemoteName() : "origin";
        boolean has;
        try {
            has = GitManager.listRemotes(repo.root()).stream().anyMatch(r -> r[0].equals(remote));
        } catch (Exception e) {
            throw new RuntimeException(e.getMessage(), e);
        }
        if (!has) {
            throw new Refusal(name + " has no remote. Set one in Projects › Edit.");
        }
        return new Target(repo, remote, credentialUser(name, remote));
    }

    public static Fetched fetch(String project) throws Exception {
        Target t = target(project);
        try (Git git = GitManager.getGit(t.repo().root())) {
            fetch(git, project.trim(), t);
            Repository r = git.getRepository();
            BranchTrackingStatus ts = r.getBranch() == null ? null : BranchTrackingStatus.of(r, r.getBranch());
            return new Fetched(r.getBranch(), ts == null ? 0 : ts.getAheadCount(), ts == null ? 0 : ts.getBehindCount());
        }
    }

    private static void fetch(Git git, String project, Target t) throws Exception {
        FetchCommand fetch = git.fetch().setRemote(t.remote()).setRemoveDeletedRefs(true);
        GitManager.setAuthentication(fetch, project, t.user(), t.remote());
        try {
            fetch.call();
        } catch (GitAPIException e) {
            throw PullGuard.error(e);
        }
    }

    /**
     * The pull's merge ({@link GitManager#mergeInTree}): fast-forward only per {@code ffOnly}; a
     * conflict is listed into {@code files} and, unless {@code keepConflicts}, undone under the tree
     * lock. Its own method so a test can hand it a {@code Git} that records where status runs.
     */
    static MergeResult merge(Git git, ObjectId tip, boolean ffOnly, String message, boolean keepConflicts,
                             List<String> files) throws Exception {
        return GitManager.mergeInTree(git, tip,
                ffOnly ? MergeCommand.FastForwardMode.FF_ONLY : MergeCommand.FastForwardMode.FF,
                message, keepConflicts, files);
    }

    /** The outcome of {@link #pullUnderLock}; {@code merge} is null only for a pull that rebased. */
    public record DesignerPull(boolean ok, org.eclipse.jgit.api.MergeResult merge) {
    }

    /**
     * The Designer's Separate pull under the project's writers' {@code lock}, once {@code remote} has
     * been fetched: HEAD's bytes back for the reformatted files the pull would change
     * ({@link ProjectScope#restoreReformatted}), then the merge {@code git pull} makes of what was
     * fetched, with its message and its {@code pull.ff} setting. It does not go to the network, so a
     * slow remote does not hold up the project's commits; only a pull JGit has to refuse goes to
     * {@code pull} itself, which fetches again. A repository set to rebase on a pull is rebased
     * ({@link #rebase}). Its own method so a test can hand it a {@code Git} that records where status runs.
     */
    public static DesignerPull pullUnderLock(Git git, String remote, org.eclipse.jgit.api.PullCommand pull,
                                             Object lock) throws Exception {
        synchronized (lock) {
            Repository r = git.getRepository();
            String branch = r.getBranch();
            BranchTrackingStatus tracking = BranchTrackingStatus.of(r, branch);
            if (tracking != null && r.resolve(tracking.getRemoteTrackingBranch()) != null) {
                ProjectFile.checkMerge(r, r.resolve(Constants.HEAD), null, r.resolve(tracking.getRemoteTrackingBranch()));
                ProjectScope.restoreReformatted(git, r.resolve(tracking.getRemoteTrackingBranch()));
            }
            org.eclipse.jgit.lib.StoredConfig config = r.getConfig();
            String merge = config.getString("branch", branch, "merge");
            String theirs = Repository.shortenRefName(merge == null ? branch : merge);
            String url = config.getString("remote", remote, "url");
            ObjectId tip = r.resolve(Constants.R_REMOTES + remote + "/" + theirs);
            if (tip == null) {
                tip = fetched(r, theirs);
            }
            if (tip == null || url == null
                    || r.getRepositoryState() != org.eclipse.jgit.lib.RepositoryState.SAFE) {
                org.eclipse.jgit.api.PullResult p = pull.call();
                return new DesignerPull(p.isSuccessful(), p.getMergeResult());
            }
            BranchRebaseMode mode = rebaseMode(config, branch);
            if (mode != BranchRebaseMode.NONE) {
                rebase(git, remote + "/" + theirs, tip, mode);
                return new DesignerPull(true, null);
            }
            org.eclipse.jgit.api.MergeCommand m = git.merge()
                    .include("branch '" + theirs + "' of " + url, tip);
            MergeCommand.FastForwardMode.Merge ff = config.getEnum(MergeCommand.FastForwardMode.Merge.values(),
                    "pull", null, "ff", null);
            if (ff != null) {
                m.setFastForward(MergeCommand.FastForwardMode.valueOf(ff));
            }
            org.eclipse.jgit.api.MergeResult result = ProjectFile.merging(r, r.resolve(Constants.HEAD), null, tip, m::call);
            return new DesignerPull(result.getMergeStatus().isSuccessful(), result);
        }
    }

    /** As git reads it: the branch's own {@code branch.<name>.rebase}, else {@code pull.rebase} for every branch. */
    static BranchRebaseMode rebaseMode(org.eclipse.jgit.lib.Config config, String branch) {
        BranchRebaseMode own = config.getEnum(BranchRebaseMode.values(), "branch", branch, "rebase", null);
        return own != null ? own
                : config.getEnum(BranchRebaseMode.values(), "pull", null, "rebase", BranchRebaseMode.NONE);
    }

    /**
     * Puts the branch's own commits on top of {@code tip}, or refuses and leaves everything as it was:
     * the Designer has nowhere to resolve a rebase that stopped on a conflict, so that one is undone.
     */
    private static void rebase(Git git, String theirs, ObjectId tip, BranchRebaseMode mode) throws Exception {
        Repository r = git.getRepository();
        String set = "Not pulled: this repository is set to rebase on a pull,\nand ";
        if (PushInFlight.any(r)) {
            throw new Refusal(set + "a push of its commits is still running. Pull again once it has ended.");
        }
        checkRebase(r, theirs, tip, set);
        // A rebase wants a clean tree, and Ignition's rewrite of the files it imported is no edit.
        Set<String> reformatted = IgnitionReformat.reformatted(r, git.status().call());
        if (!reformatted.isEmpty()) {
            git.checkout().addPaths(new ArrayList<>(reformatted)).call();
        }
        RebaseResult result = git.rebase().setUpstream(tip).setUpstreamName(theirs)
                .setPreserveMerges(mode == BranchRebaseMode.MERGES).call();
        if (result.getStatus().isSuccessful()) {
            return;
        }
        if (result.getStatus() == RebaseResult.Status.UNCOMMITTED_CHANGES) {
            throw new Refusal(set + "a rebase needs everything committed. Commit or discard first:\n"
                    + named(result.getUncommittedChanges()));
        }
        Set<String> conflicts = new TreeSet<>(git.status().call().getConflicting());
        if (r.getRepositoryState().isRebasing()) {
            git.rebase().setOperation(org.eclipse.jgit.api.RebaseCommand.Operation.ABORT).call();
        }
        throw new Refusal(set + (conflicts.isEmpty() ? "the rebase onto " + theirs + " stopped (" + result.getStatus() + ")."
                : "its commits conflict with " + theirs + " in\n" + named(conflicts))
                + "\nThe rebase was undone and nothing was changed. The Versioning page's Pull merges instead,"
                + "\nand can leave the conflicts open to resolve there.");
    }

    /**
     * The commits put on top one by one, for the project's own file only: a rebase writes the remote's
     * version first and then each commit's, and one that conflicts leaves conflict markers until it is undone.
     */
    private static void checkRebase(Repository r, String theirs, ObjectId tip, String set) throws Exception {
        try (org.eclipse.jgit.revwalk.RevWalk w = new org.eclipse.jgit.revwalk.RevWalk(r)) {
            w.markStart(w.parseCommit(r.resolve(Constants.HEAD)));
            w.markUninteresting(w.parseCommit(tip));
            w.setRevFilter(org.eclipse.jgit.revwalk.filter.RevFilter.NO_MERGES);
            w.sort(org.eclipse.jgit.revwalk.RevSort.TOPO);
            w.sort(org.eclipse.jgit.revwalk.RevSort.REVERSE, true);
            ProjectFile.Replay on = new ProjectFile.Replay(r, tip);
            for (org.eclipse.jgit.revwalk.RevCommit c : w) {
                if (!on.add(c.getParentCount() == 0 ? null : c.getParent(0), c)) {
                    throw new Refusal(set + "its commits conflict with " + theirs + " in\nproject.json"
                            + "\nNothing was changed. The Versioning page's Pull merges instead,"
                            + "\nand can leave the conflicts open to resolve there.");
                }
            }
            on.checkResult();
        }
    }

    /** The commit a fetch brought for {@code branch} with no tracking ref for it, or null. */
    private static ObjectId fetched(Repository r, String branch) throws java.io.IOException {
        java.nio.file.Path f = r.getDirectory().toPath().resolve(Constants.FETCH_HEAD);
        if (java.nio.file.Files.isRegularFile(f)) {
            for (String line : java.nio.file.Files.readAllLines(f)) {
                if (line.contains("\tbranch '" + branch + "' of ")) {
                    return ObjectId.fromString(line.substring(0, 40));
                }
            }
        }
        return null;
    }

    private static String named(java.util.Collection<String> files) {
        return String.join("\n", files.stream().sorted().limit(20).toList()) + (files.size() > 20 ? "\n..." : "");
    }

    /**
     * Merges the remote copy of the checked-out branch: a fast-forward only when the Git policy says
     * so. Refused while anything is uncommitted; a conflict is undone and its files named, unless
     * {@code keepConflicts} (the person chose "Pull and resolve conflicts"), which leaves the merge
     * open for Changes' conflict view.
     */
    public static Pulled pull(String project, boolean keepConflicts) throws Exception {
        PolicyGate.checkDelivery("pull");
        Target t = target(project);
        String name = project.trim();
        try (Git git = GitManager.getGit(t.repo().root())) {
            Repository r = git.getRepository();
            if (r.resolve(Constants.HEAD) == null) {
                throw new Refusal(name + " has no commits yet.");
            }
            // The network part runs before the project's lock, as the sync timer's does.
            fetch(git, name, t);
            synchronized (GitManager.lockFor(t.repo())) {
                if (PageMerge.merging(r)) {
                    throw new Refusal("Not pulled: a merge is already in progress in " + name
                            + ". Finish or abort it on the Changes tab first.");
                }
                String branch = r.getBranch();
                String upstream = ProjectScope.pushTarget(r, t.remote(), null);
                ObjectId tip = r.resolve(Constants.R_REMOTES + t.remote() + "/" + upstream);
                if (tip == null) {
                    throw new Refusal("'" + upstream + "' is not on " + t.remote() + ". Push it first.");
                }
                ObjectId before = r.resolve(Constants.HEAD);
                try (RevWalk walk = new RevWalk(r)) {
                    if (walk.isMergedInto(walk.parseCommit(tip), walk.parseCommit(before))) {
                        return new Pulled(false, branch, before.getName(), "Already up to date");
                    }
                }
                Set<String> edits = IgnitionReformat.realChanges(r, git.status().call());
                if (!edits.isEmpty()) {
                    throw new Refusal("Not pulled: " + name + " has " + edits.size() + " uncommitted change(s): "
                            + String.join(", ", edits.stream().sorted().limit(10).toList())
                            + (edits.size() > 10 ? ", …" : "") + ". Commit or discard them in the Designer first.");
                }
                ProjectScope.restoreReformatted(git, tip);
                boolean ffOnly = GitPolicyRecord.get().fastForwardOnly();
                List<String> files = new ArrayList<>();
                MergeResult merge = merge(git, tip, ffOnly,
                        PolicyGate.trailer("Merge " + t.remote() + "/" + upstream), keepConflicts, files);
                MergeResult.MergeStatus st = merge.getMergeStatus();
                if (ffOnly && st == MergeResult.MergeStatus.ABORTED) {
                    throw new Refusal("Not pulled: Pull only fast-forwards (Git policy), and " + branch + " has commits "
                            + t.remote() + "/" + upstream + " does not. Push them first.");
                }
                if (st == MergeResult.MergeStatus.CONFLICTING) {
                    files.sort(null);
                    if (keepConflicts) {
                        return new Pulled(false, branch, before.getName(), "The merge of " + t.remote() + "/" + upstream
                                + " stopped on " + files.size() + " conflict(s); resolve them on the Changes tab.", files);
                    }
                    throw new Refusal("Not pulled: the merge conflicts in " + String.join(", ", files)
                            + ". Nothing was changed.", files);
                }
                if (!st.isSuccessful()) {
                    throw new Refusal("Not pulled: " + st + ". Nothing was changed.");
                }
                if (r.getConfig().getString("branch", branch, "merge") == null) {
                    ProjectScope.setUpstream(r, t.remote(), upstream);
                }
                ObjectId after = r.resolve(Constants.HEAD);
                return new Pulled(true, branch, after.getName(), "Pulled " + t.remote() + "/" + upstream
                        + " into " + branch + " (" + (st == MergeResult.MergeStatus.FAST_FORWARD ? "fast-forward" : "merge") + ")",
                        List.of(), ProjectScope.changedBetween(r, before, after));
            }
        }
    }

    /**
     * Whether a remote is still the one a push began with. If it was changed or removed meanwhile, the
     * tracking refs the push may have written are the old repository's, and go.
     */
    public static boolean stillAt(Repository r, String remote, String url) throws java.io.IOException {
        if (java.util.Objects.equals(url, r.getConfig().getString("remote", remote, "url"))) {
            return true;
        }
        OriginSync.dropTracking(r, remote);
        return false;
    }

    /** Moves the remote's tracking refs to what a push has just put on its branches. */
    public static void track(Repository r, String remote, PushResult result) throws java.io.IOException {
        for (RemoteRefUpdate u : result.getRemoteUpdates()) {
            if (u.getRemoteName().startsWith(Constants.R_HEADS) && (u.getStatus() == RemoteRefUpdate.Status.OK
                    || u.getStatus() == RemoteRefUpdate.Status.UP_TO_DATE)) {
                RefUpdate ru = r.updateRef(Constants.R_REMOTES + remote + "/"
                        + Repository.shortenRefName(u.getRemoteName()));
                ru.setNewObjectId(u.getNewObjectId());
                ru.setForceUpdate(true);
                ru.update();
            }
        }
    }

    /**
     * Pushes the checked-out branch to its upstream (the first time: the same name, recorded as its
     * upstream), with the tags on it the remote does not have. Never forces; a tag the remote has at
     * another commit refuses the whole push.
     */
    public static Pushed push(String project) throws Exception {
        PolicyGate.check(PolicyGate.Action.PUSH);
        Target t = target(project);
        String name = project.trim();
        PushInFlight sending = null;
        try (Git git = GitManager.getGit(t.repo().root())) {
            Repository r = git.getRepository();
            ObjectId head;
            String local;
            String upstream;
            String url;
            LsRemoteCommand ls = git.lsRemote();
            PushCommand push = git.push();
            synchronized (GitManager.lockFor(t.repo())) {
                head = r.resolve(Constants.HEAD);
                if (head == null) {
                    throw new Refusal(name + " has no commits to push.");
                }
                local = r.getBranch();
                upstream = ProjectScope.pushTarget(r, t.remote(), null);
                url = r.getConfig().getString("remote", t.remote(), "url");
                // Both go to the address read here, with its credential: the remote may be changed or
                // removed while the first of them waits for an answer.
                GitManager.setAuthentication(ls, name, t.user(), t.remote());
                GitManager.setAuthentication(push, name, t.user(), t.remote());
                sending = PushInFlight.begin(r, List.of(head));
            }
            ls.setRemote(url).setTags(true);
            TagPush.Plan tags;
            try {
                tags = TagPush.plan(r, head, TagPush.remoteTags(ls.call()));
            } catch (GitAPIException e) {
                throw PullGuard.error(e);
            }
            if (!tags.conflicts().isEmpty()) {
                throw new Refusal(TagPush.refusal(tags.conflicts(), t.remote()));
            }
            List<RefSpec> specs = new ArrayList<>();
            // The commit, not the branch: one made meanwhile goes with the next push.
            specs.add(new RefSpec(head.name() + ":" + Constants.R_HEADS + upstream));
            specs.addAll(TagPush.specs(tags.send()));
            push.setRemote(url).setRefSpecs(specs).setRefLeaseSpecs(TagPush.leases(tags.send()));
            Iterable<PushResult> results;
            try {
                results = push.call();
            } catch (GitAPIException e) {
                throw PullGuard.error(e);
            }
            for (PushResult result : results) {
                for (RemoteRefUpdate u : result.getRemoteUpdates()) {
                    RemoteRefUpdate.Status st = u.getStatus();
                    if (st == RemoteRefUpdate.Status.OK || st == RemoteRefUpdate.Status.UP_TO_DATE) {
                        continue;
                    }
                    if (u.getRemoteName().startsWith(Constants.R_TAGS)) {
                        throw new Refusal(TagPush.refusal(List.of(Repository.shortenRefName(u.getRemoteName())),
                                t.remote()));
                    }
                    if (st == RemoteRefUpdate.Status.REJECTED_NONFASTFORWARD) {
                        throw new Refusal("Push rejected: " + t.remote() + "/" + upstream + " has commits " + local
                                + " does not. Pull first; it never force-pushes.");
                    }
                    throw new Refusal("Push rejected: " + st + (u.getMessage() == null ? "" : " — " + u.getMessage()));
                }
            }
            synchronized (GitManager.lockFor(t.repo())) {
                if (stillAt(r, t.remote(), url)) {
                    RefUpdate ru = r.updateRef(Constants.R_REMOTES + t.remote() + "/" + upstream);
                    ru.setNewObjectId(head);
                    ru.setForceUpdate(true);
                    ru.update();
                    if (local.equals(r.getBranch()) && r.getConfig().getString("branch", local, "merge") == null) {
                        ProjectScope.setUpstream(r, t.remote(), upstream);
                    }
                }
            }
            return new Pushed(local, upstream, head.getName(), tags.send(), t.user(), url);
        } finally {
            if (sending != null) {
                sending.close();
            }
        }
    }
}

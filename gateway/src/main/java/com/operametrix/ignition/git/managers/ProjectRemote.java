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
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.BranchConfig.BranchRebaseMode;
import org.eclipse.jgit.lib.BranchTrackingStatus;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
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
        String key = config.getString("branch", branch, "rebase") != null ? "branch." + branch + ".rebase" : "pull.rebase";
        String v = key.startsWith("pull") ? config.getString("pull", null, "rebase") : config.getString("branch", branch, "rebase");
        return switch (v == null ? "false" : v.trim().toLowerCase(java.util.Locale.ROOT)) {
            // A key with no "=" reads as the empty text, which git takes for true.
            case "true", "yes", "on", "1", "", "interactive", "i" -> BranchRebaseMode.REBASE;
            case "merges", "m" -> BranchRebaseMode.MERGES;
            case "false", "no", "off", "0" -> BranchRebaseMode.NONE;
            default -> throw new Refusal("Not pulled: " + key + " is '" + v + "' in this repository's git config,"
                    + " which git does not know.\nSet it to true or false.");
        };
    }

    /**
     * Puts the branch's own commits on top of {@code tip}, or refuses. They are put together in memory first;
     * the files and the branch change only once every one of them fits, by a checkout that, as a
     * fast-forward's, refuses with nothing written when a file it needs has been saved meanwhile.
     */
    private static void rebase(Git git, String theirs, ObjectId tip, BranchRebaseMode mode) throws Exception {
        Repository r = git.getRepository();
        String set = "Not pulled: this repository is set to rebase on a pull,\nand ";
        if (PushInFlight.any(r)) {
            throw new Refusal(set + "a push of its commits is still running. Pull again once it has ended.");
        }
        org.eclipse.jgit.api.Status status = git.status().call();
        Set<String> edits = new TreeSet<>(IgnitionReformat.realChanges(r, status));
        edits.removeAll(status.getUntracked());
        if (!edits.isEmpty()) {
            throw new Refusal(set + "a rebase needs everything committed. Commit or discard first:\n" + named(edits));
        }
        ObjectId head = r.resolve(Constants.HEAD);
        ObjectId top = replay(r, head, tip, mode, theirs, set);
        ProjectFile.check(r, top);
        // Ignition's rewrite of the files it imported is no edit, and would be in the checkout's way.
        ProjectScope.restoreReformattedFor(git, head, top);
        GitManager.inTree(git, () -> {
            org.eclipse.jgit.dircache.DirCache index = r.lockDirCache();
            try {
                var checkout = new org.eclipse.jgit.dircache.DirCacheCheckout(r, r.parseCommit(head).getTree(), index,
                        r.parseCommit(top).getTree());
                checkout.setFailOnConflict(true);
                checkout.checkout();
            } catch (org.eclipse.jgit.errors.CheckoutConflictException e) {
                throw new Refusal(set + "these files are in the way, not committed or saved just now:\n"
                        + named(List.of(e.getConflictingFiles())) + "\nNothing was changed.");
            } finally {
                index.unlock();
            }
            RefUpdate ru = r.updateRef(Constants.HEAD);
            ru.setExpectedOldObjectId(head);
            ru.setNewObjectId(top);
            ru.setRefLogMessage("pull (rebase): onto " + theirs, false);
            RefUpdate.Result res = ru.forceUpdate();
            if (res != RefUpdate.Result.FORCED && res != RefUpdate.Result.FAST_FORWARD && res != RefUpdate.Result.NO_CHANGE) {
                throw new java.io.IOException("Could not move the branch: " + res);
            }
            return null;
        });
    }

    /** The commits of {@code head} that {@code tip} lacks, one by one onto {@code tip}, in the object store only. */
    private static ObjectId replay(Repository r, ObjectId head, ObjectId tip, BranchRebaseMode mode, String theirs,
                                   String set) throws Exception {
        List<RevCommit> own = new ArrayList<>();
        try (RevWalk w = new RevWalk(r)) {
            w.markStart(w.parseCommit(head));
            w.markUninteresting(w.parseCommit(tip));
            w.sort(org.eclipse.jgit.revwalk.RevSort.TOPO);
            w.sort(org.eclipse.jgit.revwalk.RevSort.REVERSE, true);
            for (RevCommit c : w) {
                if (c.getParentCount() < 2) {
                    own.add(c);
                } else if (mode == BranchRebaseMode.MERGES) {
                    throw new Refusal(set + "to keep merge commits (merges), of which this branch has one of its own."
                            + "\nThis Pull cannot do that. Nothing was changed. The Versioning page's Pull merges instead.");
                }
            }
        }
        RevCommit top = r.parseCommit(tip);
        org.eclipse.jgit.lib.PersonIdent gateway = new org.eclipse.jgit.lib.PersonIdent(r);
        for (RevCommit c : own) {
            var m = (org.eclipse.jgit.merge.ResolveMerger) org.eclipse.jgit.merge.MergeStrategy.RECURSIVE.newMerger(r, true);
            m.setBase(c.getParentCount() == 0 ? null : c.getParent(0));
            if (!m.merge(top, c)) {
                throw new Refusal(set + "its commits conflict with " + theirs + " in\n"
                        + named(m.getUnmergedPaths() == null ? List.of() : m.getUnmergedPaths())
                        + "\nNothing was changed. The Versioning page's Pull merges instead,"
                        + "\nand can leave the conflicts open to resolve there.");
            }
            if (m.getResultTreeId().equals(top.getTree())) {
                // The remote has the same change already.
                continue;
            }
            try (org.eclipse.jgit.lib.ObjectInserter ins = r.newObjectInserter()) {
                var cb = new org.eclipse.jgit.lib.CommitBuilder();
                cb.setTreeId(m.getResultTreeId());
                cb.setParentId(top);
                cb.setAuthor(c.getAuthorIdent());
                cb.setCommitter(gateway);
                cb.setMessage(c.getFullMessage());
                ObjectId id = ins.insert(cb);
                ins.flush();
                top = r.parseCommit(id);
            }
        }
        return top;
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

    /** Where a push to {@code remote} goes, as git reads it: its push addresses if it has any, else every address. */
    public static List<String> addresses(Repository r, String remote) throws java.net.URISyntaxException {
        org.eclipse.jgit.transport.RemoteConfig c = new org.eclipse.jgit.transport.RemoteConfig(r.getConfig(), remote);
        return (c.getPushURIs().isEmpty() ? c.getURIs() : c.getPushURIs()).stream()
                .map(org.eclipse.jgit.transport.URIish::toPrivateString).toList();
    }

    /**
     * Whether a push to {@code remote} would still go to {@code sent}, as it did when this one began. If it was
     * changed or removed meanwhile, the tracking refs the push may have written are the old repository's, and go.
     */
    public static boolean stillAt(Repository r, String remote, List<String> sent) throws Exception {
        if (sent.equals(addresses(r, remote))) {
            return true;
        }
        OriginSync.dropTracking(r, remote);
        return false;
    }

    /**
     * What to throw when a push to several addresses failed at some: the first failure, with the addresses it
     * failed at and those that took it, without any password in them. One address: the failure as it is.
     */
    public static RuntimeException failed(RuntimeException first, List<String> failed, List<String> reached) {
        if (failed.size() + reached.size() < 2) {
            return first;
        }
        String all = first.getMessage() == null ? first.toString() : first.getMessage();
        int details = all.indexOf(PullGuard.DETAILS);
        int end = details < 0 ? all.length() : details;
        // A tag's refusal says so of its own address; another one has the push.
        String said = reached.isEmpty() ? all.substring(0, end) : all.substring(0, end).replace(TagPush.NOTHING, "");
        String message = said + "\nThis is the answer of " + shown(failed.subList(0, 1)) + "."
                + (failed.size() < 2 ? "" : " It failed at " + shown(failed.subList(1, failed.size())) + " too.")
                + (reached.isEmpty() ? "" : " The push did reach " + shown(reached) + ".") + all.substring(end);
        return first instanceof Refusal ? new Refusal(message) : new RuntimeException(message, first);
    }

    private static String shown(List<String> addresses) {
        return String.join(", ", addresses.stream().map(u -> u.replaceFirst("//[^/@]*@", "//")).toList());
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
        synchronized (GitManager.pushLockFor(t.repo())) {
            return push(t, name);
        }
    }

    private static Pushed push(Target t, String name) throws Exception {
        PushInFlight sending = null;
        try (Git git = GitManager.getGit(t.repo().root())) {
            Repository r = git.getRepository();
            ObjectId head;
            String local;
            String upstream;
            List<String> urls;
            List<LsRemoteCommand> looks = new ArrayList<>();
            List<PushCommand> pushes = new ArrayList<>();
            synchronized (GitManager.lockFor(t.repo())) {
                head = r.resolve(Constants.HEAD);
                if (head == null) {
                    throw new Refusal(name + " has no commits to push.");
                }
                local = r.getBranch();
                upstream = ProjectScope.pushTarget(r, t.remote(), null);
                // All go to the addresses read here, with their credential: the remote may be changed or
                // removed while the first of them waits for an answer.
                urls = addresses(r, t.remote());
                for (String url : urls) {
                    LsRemoteCommand ls = git.lsRemote().setRemote(url).setTags(true);
                    PushCommand push = git.push().setRemote(url);
                    GitManager.setAuthentication(ls, name, t.user(), t.remote());
                    GitManager.setAuthentication(push, name, t.user(), t.remote());
                    looks.add(ls);
                    pushes.add(push);
                }
                sending = PushInFlight.begin(r, List.of(head));
            }
            Set<String> sentTags = new TreeSet<>();
            List<PushResult> results = new ArrayList<>();
            List<String> reached = new ArrayList<>();
            List<String> failed = new ArrayList<>();
            RuntimeException first = null;
            // One address after the other, as git does: one that fails does not keep the next from getting it.
            for (int i = 0; i < urls.size(); i++) {
                try {
                    TagPush.Plan tags = TagPush.plan(r, head, TagPush.remoteTags(looks.get(i).call()));
                    if (!tags.conflicts().isEmpty()) {
                        throw new Refusal(TagPush.refusal(tags.conflicts(), t.remote()));
                    }
                    List<RefSpec> specs = new ArrayList<>();
                    // The commit, not the branch: one made meanwhile goes with the next push.
                    specs.add(new RefSpec(head.name() + ":" + Constants.R_HEADS + upstream));
                    specs.addAll(TagPush.specs(tags.send()));
                    for (PushResult result : pushes.get(i).setRefSpecs(specs)
                            .setRefLeaseSpecs(TagPush.leases(tags.send())).call()) {
                        results.add(result);
                        refuseRejected(result, t.remote(), upstream, local);
                    }
                    reached.add(urls.get(i));
                    sentTags.addAll(tags.send());
                } catch (GitAPIException | Refusal e) {
                    failed.add(urls.get(i));
                    first = first != null ? first : e instanceof Refusal refusal ? refusal : PullGuard.error(e);
                }
            }
            synchronized (GitManager.lockFor(t.repo())) {
                if (stillAt(r, t.remote(), urls)) {
                    // Also after a failure: what one address has must not be amended away.
                    for (PushResult result : results) {
                        track(r, t.remote(), result);
                    }
                    if (!reached.isEmpty() && local.equals(r.getBranch())
                            && r.getConfig().getString("branch", local, "merge") == null) {
                        ProjectScope.setUpstream(r, t.remote(), upstream);
                    }
                }
            }
            if (first != null) {
                throw failed(first, failed, reached);
            }
            return new Pushed(local, upstream, head.getName(), List.copyOf(sentTags), t.user(), String.join(", ", urls));
        } finally {
            if (sending != null) {
                sending.close();
            }
        }
    }

    private static void refuseRejected(PushResult result, String remote, String upstream, String local) {
        for (RemoteRefUpdate u : result.getRemoteUpdates()) {
            RemoteRefUpdate.Status st = u.getStatus();
            if (st == RemoteRefUpdate.Status.OK || st == RemoteRefUpdate.Status.UP_TO_DATE) {
                continue;
            }
            if (u.getRemoteName().startsWith(Constants.R_TAGS)) {
                throw new Refusal(TagPush.refusal(List.of(Repository.shortenRefName(u.getRemoteName())), remote));
            }
            if (st == RemoteRefUpdate.Status.REJECTED_NONFASTFORWARD) {
                throw new Refusal("Push rejected: " + remote + "/" + upstream + " has commits " + local
                        + " does not. Pull first; it never force-pushes.");
            }
            throw new Refusal("Push rejected: " + st + (u.getMessage() == null ? "" : " — " + u.getMessage()));
        }
    }
}

package com.operametrix.ignition.git.managers;

import com.operametrix.ignition.git.SshTransportConfigCallback;
import com.operametrix.ignition.git.records.GitConfigRemoteRecord;
import com.operametrix.ignition.git.records.GitProjectsConfigRecord;
import com.operametrix.ignition.git.records.GitRemoteCredentialsRecord;
import com.operametrix.ignition.git.records.GitReposUsersRecord;
import com.operametrix.ignition.git.records.GitUserHttpsCredentialRecord;
import com.operametrix.ignition.git.records.GitUserSshKeyRecord;
import com.inductiveautomation.ignition.common.gson.Gson;
import com.inductiveautomation.ignition.common.gson.GsonBuilder;
import com.inductiveautomation.ignition.common.gson.JsonArray;
import com.inductiveautomation.ignition.common.gson.JsonElement;
import com.inductiveautomation.ignition.common.gson.JsonObject;
import com.inductiveautomation.ignition.common.resourcecollection.LastModification;
import com.inductiveautomation.ignition.common.resourcecollection.Resource;
import com.inductiveautomation.ignition.common.resourcecollection.ResourcePath;
import com.inductiveautomation.ignition.common.resourcecollection.ResourceType;
import com.inductiveautomation.ignition.common.util.DatasetBuilder;
import com.inductiveautomation.ignition.common.util.LoggerEx;
import org.apache.commons.io.FileUtils;
import org.eclipse.jgit.api.CheckoutCommand;
import org.eclipse.jgit.api.CommitCommand;
import org.eclipse.jgit.api.CreateBranchCommand;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.ListBranchCommand;
import org.eclipse.jgit.api.LogCommand;
import org.eclipse.jgit.api.MergeCommand;
import org.eclipse.jgit.api.MergeResult;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.api.TransportCommand;
import org.eclipse.jgit.lib.BranchConfig;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheEntry;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevTree;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.treewalk.AbstractTreeIterator;
import org.eclipse.jgit.treewalk.CanonicalTreeParser;
import org.eclipse.jgit.treewalk.EmptyTreeIterator;
import org.eclipse.jgit.transport.RemoteConfig;
import org.eclipse.jgit.transport.URIish;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.treewalk.filter.PathFilter;
import org.eclipse.jgit.util.io.DisabledOutputStream;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Optional;


import static com.operametrix.ignition.git.GatewayHook.getContext;

public class GitManager {
    private final static LoggerEx logger = LoggerEx.newBuilder().build(GitManager.class);

    static public Git getGit(Path projectFolderPath) {
        try {
            // Build the repository directly rather than via Git.open(), which registers it in
            // JGit's reference-counted RepositoryCache. Callers open+close a short-lived Git per
            // operation; the cache's own lifecycle plus our explicit closes race to decrement the
            // same shared repo past zero, spamming "close() called when useCnt is already zero".
            // An uncached FileRepository (useCnt=1) is closed exactly once, cleanly.
            Repository repo = new FileRepositoryBuilder()
                    .setGitDir(projectFolderPath.resolve(".git").toFile())
                    .setWorkTree(projectFolderPath.toFile())
                    .build();
            return new Git(repo);
        } catch (IOException e) {
            logger.error("Unable to retrieve Git repository", e);
            throw new RuntimeException(e);
        }
    }

    /** {@code projects/<name>}; a name that is not a project name is refused ({@link SafePaths}). */
    public static Path getProjectFolderPath(String projectName) {
        return SafePaths.projectFolder(getDataFolderPath(), projectName);
    }

    public static Path getDataFolderPath() {
        return getContext().getSystemManager().getDataDir().toPath();
    }

    public static RepoLocator.Layout layout() {
        return RepoLocator.readLayout(getDataFolderPath());
    }

    public static boolean combined() {
        return layout() == RepoLocator.Layout.COMBINED;
    }

    /**
     * Whether {@code project} is in the gateway repository: Combined, except the practice project,
     * which is always its own. {@code null} (the config) follows the layout.
     */
    public static boolean combinedFor(String project) {
        return combined() && !PracticeProject.is(project);
    }

    /** The repository a project's git operations run against, and its path prefix there. */
    public static RepoLocator.Repo repoFor(String projectName) {
        return RepoLocator.forProject(getDataFolderPath(), projectName, layout());
    }

    /**
     * What a mutation of this project's repository synchronises on. In Combined the repository is
     * the config repository too, so project and config writes take the same lock; in Separate
     * nothing is shared and nothing waits.
     */
    public static Object lockFor(RepoLocator.Repo repo) {
        return repo.scoped() ? DataDirGitManager.lock()
                : REPO_LOCKS.computeIfAbsent(repo.root().toAbsolutePath().normalize(), k -> new Object());
    }

    /**
     * At shutdown: waits up to {@code ms} for the commits, merges and switches running now, in every
     * repository, to end. One cut off part way leaves an index.lock ({@link StaleLock}).
     */
    public static boolean awaitWriters(long ms) {
        Thread t = new Thread(() -> {
            List<Object> locks = new ArrayList<>(REPO_LOCKS.values());
            locks.add(DataDirGitManager.lock());
            for (Object lock : locks) {
                synchronized (lock) {
                    logger.trace("A repository is free.");
                }
            }
        }, "git-shutdown-wait");
        t.setDaemon(true);
        t.start();
        try {
            t.join(Math.max(1, ms));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return !t.isAlive();
    }

    /**
     * What a read of the uncommitted list and a branch switch's working-tree steps synchronise on,
     * per repository root. Held only over local git work, never over a fetch, pull or push, so a
     * list read never waits on the network (unlike {@link #lockFor}, which some writers hold across
     * it). Taken inside {@link #lockFor} by a switch, and on its own by a read, so it cannot deadlock.
     */
    public static Object treeLockFor(Path root) {
        return TREE_LOCKS.computeIfAbsent(root.toAbsolutePath().normalize(), k -> new Object());
    }

    private static final java.util.concurrent.ConcurrentHashMap<Path, Object> TREE_LOCKS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Local git work on the working tree, index or HEAD: never a fetch, pull or push. */
    @FunctionalInterface
    public interface TreeStep<T> {
        T run() throws Exception;
    }

    /**
     * Runs a merge, checkout or reset under {@link #treeLockFor} the repository's work tree. Such a
     * step writes files and the index before it moves HEAD, and a list read in between listed the
     * files coming in as uncommitted changes. Callers already hold the writers' lock.
     */
    public static <T> T inTree(Git git, TreeStep<T> step) throws Exception {
        synchronized (treeLockFor(git.getRepository().getWorkTree().toPath())) {
            return step.run();
        }
    }

    /**
     * Merges {@code tip} under {@link #inTree}. On a conflict its files go into {@code conflicts}
     * (sorted; null to skip) and, unless {@code keepOpen}, the merge is undone
     * ({@link ProjectScope#abortMerge}) under the same hold, so a list read never sees the conflicted
     * files of a merge that is then undone. {@code ff} null leaves the repository's own setting.
     */
    public static MergeResult mergeInTree(Git git, ObjectId tip, MergeCommand.FastForwardMode ff, String message,
                                          boolean keepOpen, List<String> conflicts) throws Exception {
        return inTree(git, () -> {
            MergeCommand mc = git.merge().include(tip).setMessage(message);
            if (ff != null) {
                mc.setFastForward(ff);
            }
            MergeResult m = ProjectFile.merging(git.getRepository(), git.getRepository().resolve(Constants.HEAD), null,
                    tip, mc::call);
            // A merge that failed outright wrote nothing; only a conflict left files to undo.
            if (m.getMergeStatus() == MergeResult.MergeStatus.CONFLICTING) {
                if (conflicts != null) {
                    conflicts.addAll(new java.util.TreeSet<>(git.status().call().getConflicting()));
                }
                if (!keepOpen) {
                    ProjectScope.abortMerge(git, tip);
                }
            }
            return m;
        });
    }

    private static final java.util.concurrent.ConcurrentHashMap<Path, Object> PUSH_LOCKS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** One push at a time per repository; taken before {@link #lockFor}, and held through the network. */
    public static Object pushLockFor(RepoLocator.Repo repo) {
        return repo.scoped() ? DataDirGitManager.PUSH_LOCK
                : PUSH_LOCKS.computeIfAbsent(repo.root().toAbsolutePath().normalize(), p -> new Object());
    }

    /** One lock per Separate repository, so two Designers on one project take turns. */
    private static final java.util.concurrent.ConcurrentHashMap<Path, Object> REPO_LOCKS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Seconds a fetch, push, pull or ls-remote may wait on the network before it fails. */
    public static final int NET_TIMEOUT_SECONDS = 60;


    public static void clearDirectory(Path folderPath) {
        try {
            if (folderPath.toFile().exists()) {
                FileUtils.cleanDirectory(folderPath.toFile());
            }
        } catch (Exception e) {
            logger.error(e.toString(), e);
        }
    }

    /**
     * Set authentication on a transport command. Every remote must have an
     * explicit credential FK (SshKeyId / HttpsCredentialId) set via
     * setRemoteCredentialRef on a GitRemoteCredentialsRecord; auth fails
     * with a clear error if no FK is set or the referenced credential is gone.
     *
     * Auth type (SSH vs HTTPS) is determined from the remote's URL in .git/config.
     */
    public static void setAuthentication(TransportCommand<?, ?> command, String projectName,
                                          String userName, String remoteName) throws Exception {
        command.setTimeout(NET_TIMEOUT_SECONDS);
        RepoLocator.Repo repo = repoFor(projectName);
        Path root = repo.root();
        // The practice origin is a folder on the gateway's own disk: nothing to authenticate.
        if (PracticeProject.ownsRemote(getDataFolderPath(), projectName, remoteUrls(root, remoteName))) {
            return;
        }
        if (repo.scoped()) {
            // One remote for the whole gateway, with the credential set on the Versioning page.
            GitConfigRemoteRecord gw = GitConfigRemoteRecord.get();
            if (gw == null) {
                throw new Exception("No remote is set for the gateway repository. Set one on the"
                        + " Versioning page (Configure versioning).");
            }
            if ("origin".equals(remoteName)) {
                try (Git git = getGit(root)) {
                    DataDirGitManager.syncOrigin(git, gw);
                }
            }
            // A Designer can add another remote to the gateway repository; the gateway's credential
            // must not follow it to a different host.
            guardUrls(configuredUrls(root, remoteName), PolicyGate.hostOf(gw.getUri()));
            setAuthenticationFromIds(command, gw.getUri(), gw.getSshKeyId(), gw.getHttpsCredentialId());
            return;
        }
        GitRemoteCredentialsRecord creds = getRemoteCredentialsRecord(projectName, userName, remoteName);
        List<String> urls = configuredUrls(root, remoteName);
        boolean isSsh = !urls.get(0).toLowerCase().startsWith("http");

        if (isSsh) {
            String sshKey = resolveSshKey(creds);
            if (sshKey == null || sshKey.isEmpty()) {
                throw new Exception("No SSH credential assigned to remote '" + remoteName
                        + "'. Open the Remotes popup and pick an SSH key for this remote.");
            }
            guardUrls(urls, null);
            command.setTransportConfigCallback(new SshTransportConfigCallback(sshKey));
        } else {
            GitUserHttpsCredentialRecord httpRecord = creds == null || creds.getHttpsCredentialId() <= 0
                    ? null : GitUserHttpsCredentialRecord.findByIdAndUser(creds.getHttpsCredentialId(),
                            creds.getIgnitionUser());
            if (httpRecord == null) {
                throw new Exception("No HTTPS credential assigned to remote '" + remoteName
                        + "'. Open the Remotes popup and pick an HTTPS credential for this remote.");
            }
            guardUrls(urls, boundHost(httpRecord));
            command.setCredentialsProvider(
                    new UsernamePasswordCredentialsProvider(httpRecord.getUserName(), httpRecord.getPassword()));
        }
    }

    /** An HTTPS credential's host; "" (bound to nothing, so sent nowhere) when it has none. */
    private static String boundHost(GitUserHttpsCredentialRecord c) {
        return c.getHostPattern() == null ? "" : c.getHostPattern();
    }

    /**
     * {@link #remoteUrls}, refusing a name that is not a configured remote: JGit opens an unknown
     * remote name as a URL, so with no URLs to check a caller could name any host and be sent the
     * credential.
     */
    private static List<String> configuredUrls(Path root, String remoteName) throws Exception {
        List<String> urls = remoteUrls(root, remoteName);
        if (urls.isEmpty()) {
            throw new Exception("'" + remoteName + "' is not a remote of this repository.");
        }
        return urls;
    }

    /** Every URL a remote contacts: its fetch URL and any push URL. */
    static List<String> remoteUrls(Path root, String remoteName) throws Exception {
        List<String> out = new ArrayList<>();
        try (Git git = getGit(root)) {
            for (RemoteConfig config : git.remoteList().call()) {
                if (config.getName().equals(remoteName)) {
                    config.getURIs().forEach(u -> out.add(u.toString()));
                    config.getPushURIs().forEach(u -> out.add(u.toString()));
                }
            }
        }
        return out;
    }

    /**
     * Before any credential is attached: the URL rules and the policy's allowed hosts, and the
     * credential's own host ({@code null} for an SSH key, which has none). Refuses rather than
     * sending a secret somewhere it was not set up for.
     */
    private static void guardUrls(List<String> urls, String boundHost) throws Exception {
        for (String u : urls) {
            PolicyGate.checkHost(u);
            String mismatch = PolicyGate.credentialMismatch(boundHost, u);
            if (mismatch != null) {
                throw new Exception(mismatch);
            }
        }
    }

    /**
     * Auth from explicit credential ids — the data-dir config remote, which has no
     * project/user context (auth type follows the URL scheme, like {@link #setAuthentication}).
     * {@code url} must be the URL the command contacts; the caller sets origin from the record first.
     */
    public static void setAuthenticationFromIds(TransportCommand<?, ?> command, String url,
                                                long sshKeyId, long httpsCredentialId) throws Exception {
        command.setTimeout(NET_TIMEOUT_SECONDS);
        boolean isSsh = url != null && !url.toLowerCase().startsWith("http");
        if (isSsh) {
            GitUserSshKeyRecord keyRecord = sshKeyId > 0 ? GitUserSshKeyRecord.findById(sshKeyId) : null;
            if (keyRecord == null || keyRecord.getSSHKey() == null || keyRecord.getSSHKey().isEmpty()) {
                throw new Exception("No SSH credential assigned to the config remote. Pick one in the Remote card.");
            }
            guardUrls(List.of(url), null);
            command.setTransportConfigCallback(new SshTransportConfigCallback(keyRecord.getSSHKey()));
        } else {
            GitUserHttpsCredentialRecord httpRecord =
                    httpsCredentialId > 0 ? GitUserHttpsCredentialRecord.findById(httpsCredentialId) : null;
            if (httpRecord == null) {
                throw new Exception("No HTTPS credential assigned to the config remote. Pick one in the Remote card.");
            }
            guardUrls(url == null ? List.of() : List.of(url), boundHost(httpRecord));
            command.setCredentialsProvider(
                    new UsernamePasswordCredentialsProvider(httpRecord.getUserName(), httpRecord.getPassword()));
        }
    }

    /**
     * Auth from raw plaintext secrets — used to Test the config remote before it (or its
     * credential) is persisted. Auth type follows the URL scheme.
     */
    public static void setAuthenticationRaw(TransportCommand<?, ?> command, String url,
                                            String sshKeyPlaintext, String httpsUser,
                                            String httpsPassword) throws Exception {
        command.setTimeout(NET_TIMEOUT_SECONDS);
        PolicyGate.checkHost(url);
        boolean isSsh = url != null && !url.toLowerCase().startsWith("http");
        if (isSsh) {
            if (sshKeyPlaintext == null || sshKeyPlaintext.isEmpty()) {
                throw new Exception("A private key is required to test an SSH remote.");
            }
            command.setTransportConfigCallback(new SshTransportConfigCallback(sshKeyPlaintext));
        } else {
            command.setCredentialsProvider(new UsernamePasswordCredentialsProvider(
                    httpsUser == null ? "" : httpsUser, httpsPassword == null ? "" : httpsPassword));
        }
    }

    private static String resolveSshKey(GitRemoteCredentialsRecord creds) {
        if (creds == null || creds.getSshKeyId() <= 0) {
            return null;
        }
        // The key must still be the remote record's user's own (ids of deleted keys are not reused,
        // but a reference must never resolve to someone else's key).
        GitUserSshKeyRecord keyRecord = GitUserSshKeyRecord.findByIdAndUser(creds.getSshKeyId(), creds.getIgnitionUser());
        return keyRecord == null ? null : keyRecord.getSSHKey();
    }

    public static void setCommitAuthor(CommitCommand command, String projectName, String userName) {
        try {
            String email = resolveUserEmail(userName);
            command.setAuthor(userName, email);
        } catch (Exception e) {
            logger.error("An error occurred while setting up commit author.", e);
        }
    }

    /**
     * Resolve a user's email address from Ignition's user source system.
     * Searches all configured user sources for the given username and returns
     * the first email found in the user's contact info.
     *
     * @return the email address, or empty string if not found
     */
    public static String resolveUserEmail(String userName) {
        try {
            // 8.3 keeps user sources as config resources; the old SimpleORM table is empty, so the
            // query that used to list them found none and every commit went out with no email.
            var userSources = getContext().getUserSourceManager();
            for (var source : userSources.getUserProfileHandler().getResources()) {
                try {
                    com.inductiveautomation.ignition.gateway.user.UserSourceProfile profile =
                            userSources.getProfile(source.name());
                    if (profile == null) {
                        continue;
                    }
                    com.inductiveautomation.ignition.common.user.User user =
                            profile.getUser(userName).orElse(null);
                    if (user != null) {
                        for (com.inductiveautomation.ignition.common.user.ContactInfo contact
                                : user.getContactInfo()) {
                            if ("email".equalsIgnoreCase(contact.getContactType())) {
                                String email = contact.getValue();
                                if (email != null && !email.isEmpty()) {
                                    return email;
                                }
                            }
                        }
                    }
                } catch (Exception e) {
                    // Skip this user source, try the next one
                }
            }
        } catch (Exception e) {
            logger.error("Error resolving email for user: " + userName, e);
        }
        logger.warnf("No email found in user contact info for '%s'", userName);
        return "";
    }

    public static GitProjectsConfigRecord getGitProjectConfigRecord(String projectName) throws Exception {
        GitProjectsConfigRecord gitProjectsConfigRecord = GitProjectsConfigRecord.findByProjectName(projectName);

        if (gitProjectsConfigRecord == null) {
            throw new Exception("Git Project not configured.");
        }

        return gitProjectsConfigRecord;
    }

    public static GitReposUsersRecord getGitReposUserRecord(GitProjectsConfigRecord gitProjectsConfigRecord,
                                                            String userName) throws Exception {
        GitReposUsersRecord user = GitReposUsersRecord.findByProjectAndUser(
                gitProjectsConfigRecord.getId(), userName);

        if (user == null) {
            throw new Exception("Git User not configured.");
        }

        return user;
    }

    public static int countOccurrences(Set<String> list, String prefix) {
        int count = 0;
        for (String str : list) {
            if (str.startsWith(prefix)) {
                count++;
            }
        }
        return count;
    }

    public static void uncommittedChangesBuilder(String projectName,
                                                 Set<String> updates,
                                                 String type,
                                                 List<String> changes,
                                                 DatasetBuilder builder) {
        for (String update : updates) {
            String[] rowData = new String[4];
            String actor = "unknown";
            String timestamp = "";
            String path = update;

            if (hasActor(path)) {
                String[] pathSplitted = update.split("/");
                path = String.join("/", Arrays.copyOf(pathSplitted, pathSplitted.length - 1));

                actor = getActor(projectName, path);
                timestamp = getTimestamp(projectName, path);
            }

            rowData[0] = path;
            rowData[1] = type;
            if (!changes.contains(path)) {
                rowData[2] = actor;
                rowData[3] = timestamp;
                changes.add(path);
                builder.addRow((Object[]) rowData);
            }
        }
    }

    public static boolean hasActor(String resource) {
        boolean hasActor = false;

        if (resource.startsWith("ignition")) {
            hasActor = Boolean.TRUE;
        }

        if (resource.startsWith("com.inductiveautomation.")) {
            hasActor = Boolean.TRUE;
        }

        return hasActor;
    }

    public static String getTimestamp(String projectName, String path) {
        Optional<Resource> resourceOpt = getContext().getProjectManager().getResource(projectName, getResourcePath(path));

        if (resourceOpt.isPresent()) {
            return LastModification.of(resourceOpt.get())
                    .map(LastModification::timestamp)
                    .map(date -> new SimpleDateFormat("yyyy-MM-dd HH:mm").format(date))
                    .orElse("");
        }

        return "";
    }

    public static String getActor(String projectName, String path) {
        Optional<Resource> resourceOpt = getContext().getProjectManager().getResource(projectName, getResourcePath(path));

        if (resourceOpt.isPresent()) {
            return LastModification.of(resourceOpt.get()).map(LastModification::actor).orElse("unknown");
        }

        return "unknown";
    }

    public static ResourcePath getResourcePath(String resourcePath) {
        String moduleId = "";
        String typeId = "";
        String resource = "";
        String[] paths = resourcePath.split("/");

        if (paths.length > 0) {
            moduleId = paths[0];
        }
        if (paths.length > 1) {
            typeId = paths[1];
        }
        if (paths.length > 2) {
            resource = resourcePath.replace(moduleId + "/" + typeId + "/", "");
        }

        return new ResourcePath(new ResourceType(moduleId, typeId), resource);
    }

    /**
     * Filter out JSON files whose only differences are key ordering.
     * Compares HEAD content with working tree content using Gson's semantic equality.
     */
    public static Set<String> filterJsonOrderingChanges(Repository repository, Path projectPath, Set<String> files) {
        Set<String> filtered = new LinkedHashSet<>();
        for (String filePath : files) {
            if (!filePath.endsWith(".json")) {
                filtered.add(filePath);
                continue;
            }
            try {
                String oldContent = "";
                ObjectId headId = repository.resolve("HEAD");
                if (headId != null) {
                    try (RevWalk revWalk = new RevWalk(repository)) {
                        RevCommit commit = revWalk.parseCommit(headId);
                        try (TreeWalk treeWalk = new TreeWalk(repository)) {
                            treeWalk.addTree(commit.getTree());
                            treeWalk.setRecursive(true);
                            treeWalk.setFilter(PathFilter.create(filePath));
                            if (treeWalk.next()) {
                                ByteArrayOutputStream out = new ByteArrayOutputStream();
                                try (ObjectReader reader = repository.newObjectReader()) {
                                    reader.open(treeWalk.getObjectId(0)).copyTo(out);
                                }
                                oldContent = out.toString();
                            }
                        }
                    }
                }

                Path workingFile = projectPath.resolve(filePath);
                String newContent = "";
                if (Files.exists(workingFile)) {
                    newContent = new String(Files.readAllBytes(workingFile));
                }

                Gson gson = new Gson();
                JsonElement oldJson = gson.fromJson(oldContent, JsonElement.class);
                JsonElement newJson = gson.fromJson(newContent, JsonElement.class);
                if (oldJson != null && oldJson.equals(newJson)) {
                    continue;
                }
            } catch (Exception e) {
                // If anything fails, include the file (safe default)
            }
            filtered.add(filePath);
        }
        return filtered;
    }

    private static final Set<String> METADATA_FILENAMES = new HashSet<>(Arrays.asList("resource.json", "thumbnail.png"));

    /**
     * Filter out metadata-only changes from a status set. A metadata file (resource.json,
     * thumbnail.png) is suppressed when no sibling source file in the same Ignition resource
     * directory also changed across any status category.
     *
     * @param allChangedFiles union of all status sets (for cross-category sibling detection)
     * @param targetSet       the specific status set to filter
     * @return a new set with metadata-only entries removed
     */
    public static Set<String> filterMetadataOnlyChanges(Set<String> allChangedFiles, Set<String> targetSet) {
        // Group all changed files by parent directory (only for Ignition resource paths)
        Map<String, List<String>> dirToFiles = new HashMap<>();
        for (String file : allChangedFiles) {
            if (!hasActor(file)) {
                continue;
            }
            int lastSlash = file.lastIndexOf('/');
            if (lastSlash < 0) {
                continue;
            }
            String dir = file.substring(0, lastSlash);
            String filename = file.substring(lastSlash + 1);
            dirToFiles.computeIfAbsent(dir, k -> new ArrayList<>()).add(filename);
        }

        // Identify directories that have ONLY metadata files (no source files changed)
        Set<String> metadataOnlyDirs = new HashSet<>();
        for (Map.Entry<String, List<String>> entry : dirToFiles.entrySet()) {
            boolean hasSourceFile = false;
            for (String filename : entry.getValue()) {
                if (!METADATA_FILENAMES.contains(filename)) {
                    hasSourceFile = true;
                    break;
                }
            }
            if (!hasSourceFile) {
                metadataOnlyDirs.add(entry.getKey());
            }
        }

        // Remove metadata file paths from targetSet for metadata-only directories
        Set<String> filtered = new LinkedHashSet<>();
        for (String file : targetSet) {
            if (hasActor(file)) {
                int lastSlash = file.lastIndexOf('/');
                if (lastSlash >= 0) {
                    String dir = file.substring(0, lastSlash);
                    String filename = file.substring(lastSlash + 1);
                    if (metadataOnlyDirs.contains(dir) && METADATA_FILENAMES.contains(filename)) {
                        continue;
                    }
                }
            }
            filtered.add(file);
        }
        return filtered;
    }

    /**
     * Filter out metadata-only entries from a commit file list (format "CHANGE_TYPE:path").
     * Suppresses resource.json/thumbnail.png entries when no sibling source file in the same
     * resource directory also changed in the commit.
     */
    public static List<String> filterMetadataOnlyCommitFiles(List<String> files) {
        // Parse paths and group by parent directory
        Map<String, List<String>> dirToFilenames = new HashMap<>();
        for (String entry : files) {
            int colonIdx = entry.indexOf(':');
            if (colonIdx < 0) {
                continue;
            }
            String path = entry.substring(colonIdx + 1);
            if (!hasActor(path)) {
                continue;
            }
            int lastSlash = path.lastIndexOf('/');
            if (lastSlash < 0) {
                continue;
            }
            String dir = path.substring(0, lastSlash);
            String filename = path.substring(lastSlash + 1);
            dirToFilenames.computeIfAbsent(dir, k -> new ArrayList<>()).add(filename);
        }

        // Identify metadata-only directories
        Set<String> metadataOnlyDirs = new HashSet<>();
        for (Map.Entry<String, List<String>> entry : dirToFilenames.entrySet()) {
            boolean hasSourceFile = false;
            for (String filename : entry.getValue()) {
                if (!METADATA_FILENAMES.contains(filename)) {
                    hasSourceFile = true;
                    break;
                }
            }
            if (!hasSourceFile) {
                metadataOnlyDirs.add(entry.getKey());
            }
        }

        // Filter out metadata entries from metadata-only directories
        List<String> filtered = new ArrayList<>();
        for (String entry : files) {
            int colonIdx = entry.indexOf(':');
            if (colonIdx >= 0) {
                String path = entry.substring(colonIdx + 1);
                if (hasActor(path)) {
                    int lastSlash = path.lastIndexOf('/');
                    if (lastSlash >= 0) {
                        String dir = path.substring(0, lastSlash);
                        String filename = path.substring(lastSlash + 1);
                        if (metadataOnlyDirs.contains(dir) && METADATA_FILENAMES.contains(filename)) {
                            continue;
                        }
                    }
                }
            }
            filtered.add(entry);
        }
        return filtered;
    }

    /**
     * Normalize JSON content by sorting keys recursively for consistent diffing.
     * Returns the original content unchanged if it is not valid JSON.
     */
    public static String normalizeJson(String content) {
        if (content == null || content.isEmpty()) {
            return content;
        }
        try {
            Gson gson = new Gson();
            JsonElement element = gson.fromJson(content, JsonElement.class);
            if (element != null) {
                JsonElement sorted = sortJsonKeys(element);
                return new GsonBuilder().setPrettyPrinting().create().toJson(sorted);
            }
        } catch (Exception e) {
            // Not valid JSON, return as-is
        }
        return content;
    }

    private static JsonElement sortJsonKeys(JsonElement element) {
        if (element.isJsonObject()) {
            JsonObject original = element.getAsJsonObject();
            JsonObject sorted = new JsonObject();
            List<String> keys = new ArrayList<>(original.keySet());
            Collections.sort(keys);
            for (String key : keys) {
                sorted.add(key, sortJsonKeys(original.get(key)));
            }
            return sorted;
        } else if (element.isJsonArray()) {
            JsonArray sortedArray = new JsonArray();
            for (JsonElement item : element.getAsJsonArray()) {
                sortedArray.add(sortJsonKeys(item));
            }
            return sortedArray;
        }
        return element;
    }

    public static List<String> listLocalBranches(Path projectFolderPath) throws Exception {
        try (Git git = getGit(projectFolderPath)) {
            List<Ref> refs = git.branchList().call();
            List<String> branches = new ArrayList<>();
            for (Ref ref : refs) {
                branches.add(Repository.shortenRefName(ref.getName()));
            }
            return branches;
        }
    }

    public static List<String> listRemoteBranches(Path projectFolderPath) throws Exception {
        try (Git git = getGit(projectFolderPath)) {
            List<Ref> refs = git.branchList().setListMode(ListBranchCommand.ListMode.REMOTE).call();
            List<String> branches = new ArrayList<>();
            for (Ref ref : refs) {
                branches.add(Repository.shortenRefName(ref.getName()));
            }
            return branches;
        }
    }

    public static String getCurrentBranch(Path projectFolderPath) throws Exception {
        try (Git git = getGit(projectFolderPath)) {
            Repository repo = git.getRepository();
            String branch = repo.getBranch();
            // In detached HEAD, getBranch() returns the full commit hash
            String fullBranch = repo.getFullBranch();
            if (fullBranch != null && !fullBranch.startsWith("refs/heads/")) {
                return branch.substring(0, 7) + " (detached)";
            }
            return branch;
        }
    }

    public static boolean createBranch(Path projectFolderPath, String branchName) throws Exception {
        try (Git git = getGit(projectFolderPath)) {
            git.branchCreate().setName(branchName).call();
            return true;
        }
    }

    private static final String STASH_PREFIX = "auto-stash: ";

    /** The switch with its per-branch stash: "" when done, else the note that the stash was kept. */
    public static String checkoutBranch(Path projectFolderPath, String branchName) throws Exception {
        return checkoutBranch(projectFolderPath, branchName, true);
    }

    /**
     * A Designer checkout: per-branch stash in Separate, refused while anything is uncommitted in
     * Combined. Returns "" when done, else the note that the branch's stash was kept unapplied.
     */
    public static String checkoutBranch(RepoLocator.Repo repo, String branchName) throws Exception {
        if (!repo.scoped()) {
            return checkoutBranch(repo.root(), branchName, true);
        }
        try (Git git = getGit(repo.root())) {
            refuseUncommittedGatewayWide(git, repo);
        }
        // No stash either way: an older one saved here would hold the whole gateway's work.
        return checkoutBranch(repo.root(), branchName, false);
    }

    /**
     * In Combined a checkout moves config and every project, and JGit's stash cannot be limited to
     * one project's paths: stashing would put other projects' and config's uncommitted work aside
     * where nobody looks for it. So any real change refuses, as the page's branch switch does. A
     * file Ignition only reformatted goes back to HEAD instead, or it would block the checkout.
     */
    static void refuseUncommittedGatewayWide(Git git, RepoLocator.Repo repo) throws Exception {
        Repository r = git.getRepository();
        Status status = git.status().call();
        Set<String> real = IgnitionReformat.realChanges(r, status);
        if (!real.isEmpty()) {
            List<String> elsewhere = real.stream().filter(p -> !repo.contains(p)).sorted().toList();
            List<String> own = real.stream().filter(repo::contains).map(repo::toProjectPath).sorted().toList();
            StringBuilder m = new StringBuilder("This gateway keeps config and every project in one repository,"
                    + " so a checkout needs no uncommitted work anywhere in it. Nothing was changed.");
            if (!elsewhere.isEmpty()) {
                m.append("\n\nUncommitted outside this project (config auto-commits within a few seconds;"
                        + " other projects are committed from their own Designer):\n").append(listOf(elsewhere));
            }
            if (!own.isEmpty()) {
                m.append("\n\nUncommitted in this project (commit or discard them first; they cannot be"
                        + " put aside per branch here):\n").append(listOf(own));
            }
            throw new IllegalStateException(m.toString());
        }
        Set<String> rewritten = IgnitionReformat.reformatted(r, status);
        if (!rewritten.isEmpty()) {
            git.checkout().addPaths(new ArrayList<>(rewritten)).call();
        }
    }

    private static String listOf(List<String> files) {
        return String.join("\n", files.subList(0, Math.min(20, files.size())))
                + (files.size() > 20 ? "\n... and " + (files.size() - 20) + " more" : "");
    }

    private static String checkoutBranch(Path projectFolderPath, String branchName, boolean stash)
            throws Exception {
        // Stash, checkout and apply as one step for a list read (treeLockFor), which otherwise saw
        // the stashed changes as gone in between.
        synchronized (treeLockFor(projectFolderPath)) {
            return switchTree(projectFolderPath, branchName, stash);
        }
    }

    private static String switchTree(Path projectFolderPath, String branchName, boolean stash)
            throws Exception {
        try (Git git = getGit(projectFolderPath)) {
            String currentBranch = git.getRepository().getBranch();
            // Before the stash too: a refused switch leaves the uncommitted changes where they are.
            String local = localBranchExists(git, branchName) ? branchName : localNameOf(git, branchName);
            ObjectId target = git.getRepository().resolve(localBranchExists(git, local)
                    ? Constants.R_HEADS + local : Constants.R_REMOTES + branchName);
            if (target != null) {
                ProjectFile.check(git.getRepository(), target);
            }

            // Stash uncommitted changes on the current branch
            if (stash) {
                stashChanges(git, currentBranch);
            }

            // If a local branch with this name already exists, just switch to it.
            if (localBranchExists(git, branchName)) {
                git.checkout().setName(branchName).call();
                return stash ? applyStash(git, branchName) : "";
            }

            // Otherwise treat branchName as a remote-tracking branch "<remote>/<branch>". The remote
            // is not necessarily "origin", so resolve it from the configured remotes to derive the
            // local branch name and the start-point ref (e.g. "test/master" -> local "master"
            // tracking "test/master"). Note: git allows one local branch per name, so a branch shared
            // across remotes collapses to a single local branch — once it exists we just switch to it.
            String localName = localNameOf(git, branchName);

            if (localBranchExists(git, localName)) {
                // A local branch for this name already exists (e.g. created at clone time) — switch to it.
                git.checkout().setName(localName).call();
            } else {
                git.checkout()
                        .setCreateBranch(true)
                        .setName(localName)
                        .setUpstreamMode(CreateBranchCommand.SetupUpstreamMode.TRACK)
                        .setStartPoint(branchName)
                        .call();
            }

            // Apply stashed changes for the target branch if any exist
            return stash ? applyStash(git, localName) : "";
        }
    }

    /** The branch name without the remote it starts with, if any. */
    private static String localNameOf(Git git, String branchName) {
        for (String remote : git.getRepository().getRemoteNames()) {
            if (branchName.startsWith(remote + "/")) {
                return branchName.substring(remote.length() + 1);
            }
        }
        return branchName;
    }

    private static boolean localBranchExists(Git git, String branchName) throws Exception {
        for (Ref ref : git.branchList().call()) {
            if (Repository.shortenRefName(ref.getName()).equals(branchName)) {
                return true;
            }
        }
        return false;
    }

    private static void stashChanges(Git git, String branchName) throws Exception {
        Status status = git.status().call();
        boolean hasChanges = !status.getUncommittedChanges().isEmpty()
                || !status.getUntracked().isEmpty()
                || !status.getModified().isEmpty()
                || !status.getMissing().isEmpty();

        if (hasChanges) {
            git.stashCreate()
                    .setIncludeUntracked(true)
                    .setWorkingDirectoryMessage(STASH_PREFIX + branchName)
                    .call();
        }
    }

    /**
     * Applies the stash saved for {@code branchName}, as the page's Apply does: merged in memory
     * first, refused when it conflicts or one of its files has a change saved since the checkout,
     * and written only once both pass, so nothing on disk is lost either way. Returns "" when it was
     * applied (or there was none), else the note for the user that it is kept in the stash.
     */
    static String applyStash(Git git, String branchName) throws Exception {
        String targetMessage = STASH_PREFIX + branchName;
        Collection<RevCommit> stashes = git.stashList().call();
        int index = 0;
        for (RevCommit stash : stashes) {
            if (stash.getFullMessage().strip().equals(targetMessage)) {
                Repository r = git.getRepository();
                try {
                    PageStash.applyOnto(git, stash, PageStash.files(r, stash), r.resolve(Constants.HEAD),
                            "The stash \"" + targetMessage + "\"", f -> f);
                } catch (Refusal e) {
                    String note = stashNote(branchName, stash);
                    logger.warn(note + " (" + e.getMessage() + ")");
                    return note;
                }
                git.stashDrop().setStashRef(index).call();
                return "";
            }
            index++;
        }
        return "";
    }

    /**
     * The one note for a stash {@link #applyStash} refused, whatever the reason: it applies cleanly
     * onto the commit it was saved on, so the route is a branch there.
     */
    static String stashNote(String branchName, RevCommit stash) {
        String at = stash.getParent(0).getName().substring(0, 7);
        return "Your uncommitted changes saved for " + branchName + " were not applied, so nothing on disk was"
                + " overwritten. They are kept in the repository's stash as \"" + STASH_PREFIX + branchName + "\" ("
                + stash.getName().substring(0, 7) + "). To apply them: on the Versioning page's History tab, pick"
                + " commit " + at + ", Actions › Create branch here…, switch this project to that branch, then apply"
                + " the stash from the sidebar (Actions › Pop). Commit them there and merge into " + branchName
                + ". If History does not list that commit, run git stash branch <name> "
                + stash.getName().substring(0, 7) + " in the project folder instead, then drop the"
                + " stash from the sidebar (Actions › Drop…).";
    }

    public static List<String> getResourceDiffContent(String projectName, String resourcePath) {
        Path projectPath = getProjectFolderPath(projectName);
        SafePaths.repoPath(resourcePath);

        // For Ignition resources, the directory contains resource.json (metadata) plus
        // one or more data files (view.json, data.bin, code.py, etc.).
        // We want the data files, not the metadata.
        String filePath = resourcePath;
        if (hasActor(resourcePath)) {
            filePath = findDataFile(projectPath, resourcePath);
        }

        RepoLocator.Repo repo = repoFor(projectName);
        return getWorkingTreeDiffContent(repo.root(), repo.toRepoPath(filePath));
    }

    /** {@code [oldContent, newContent]} of one file, HEAD vs working tree (JSON-normalized). */
    public static List<String> getWorkingTreeDiffContent(Path workDir, String filePath) {
        SafePaths.repoPath(filePath);
        String oldContent = "";
        String newContent = "";

        // Read old content from HEAD
        try (Repository repository = getGit(workDir).getRepository()) {
            ObjectId headId = repository.resolve("HEAD");
            if (headId != null) {
                try (RevWalk revWalk = new RevWalk(repository)) {
                    RevCommit commit = revWalk.parseCommit(headId);
                    RevTree tree = commit.getTree();

                    try (TreeWalk treeWalk = new TreeWalk(repository)) {
                        treeWalk.addTree(tree);
                        treeWalk.setRecursive(true);
                        treeWalk.setFilter(PathFilter.create(filePath));

                        if (treeWalk.next()) {
                            ObjectId objectId = treeWalk.getObjectId(0);
                            ByteArrayOutputStream out = new ByteArrayOutputStream();
                            try (ObjectReader reader = repository.newObjectReader()) {
                                reader.open(objectId).copyTo(out);
                            }
                            oldContent = out.toString();
                        }
                    }
                }
            }
        } catch (IOException e) {
            logger.error("Error reading HEAD content for diff", e);
        }

        // Read new content from working tree: only a regular file inside it, of a size a diff
        // can show (refused with the reason, rather than read).
        try {
            newContent = SafePaths.readCapped(SafePaths.resolve(workDir, filePath), SafePaths.MAX_READ_BYTES);
        } catch (IOException e) {
            logger.error("Error reading working tree content for diff", e);
        }

        // Normalize JSON to eliminate key-ordering noise in diffs
        if (filePath.endsWith(".json")) {
            oldContent = normalizeJson(oldContent);
            newContent = normalizeJson(newContent);
        }

        return Arrays.asList(oldContent, newContent);
    }

    /**
     * Find the primary data file inside an Ignition resource directory,
     * skipping resource.json (which is metadata).
     * Falls back to resource.json if no other files exist.
     */
    private static String findDataFile(Path projectPath, String resourcePath) {
        Path resourceDir = projectPath.resolve(resourcePath.replace("/", File.separator));
        if (Files.isDirectory(resourceDir)) {
            try {
                java.util.Optional<Path> dataFile = Files.list(resourceDir)
                        .filter(Files::isRegularFile)
                        .filter(p -> !p.getFileName().toString().equals("resource.json"))
                        .filter(p -> !p.getFileName().toString().equals("thumbnail.png"))
                        .findFirst();
                if (dataFile.isPresent()) {
                    return resourcePath + "/" + dataFile.get().getFileName().toString();
                }
            } catch (IOException e) {
                logger.error("Error listing resource directory", e);
            }
        }
        // Fallback to resource.json if no data file found
        return resourcePath + "/resource.json";
    }

    public static BranchHygiene.Result deleteBranch(Path projectFolderPath, String branchName, boolean force,
                                                    java.util.Map<String, String> protectedBranches) throws Exception {
        try (Git git = getGit(projectFolderPath)) {
            return BranchHygiene.delete(git, branchName, force, protectedBranches);
        }
    }

    public static List<BranchHygiene.Info> localBranchInfo(Path projectFolderPath,
                                                           java.util.Map<String, String> protectedBranches) throws Exception {
        try (Git git = getGit(projectFolderPath)) {
            return BranchHygiene.classify(git, protectedBranches);
        }
    }

    /** The most commits one history page returns. */
    public static final int MAX_LOG = 500;

    /**
     * Get paginated commit history from the repository log.
     *
     * @param projectFolderPath path to the git working directory
     * @param skip              number of commits to skip (for pagination)
     * @param limit             maximum number of commits to return
     * @return list of String arrays: [fullHash, shortHash, author, date, message, refs]
     */
    public static List<String[]> getCommitLog(Path projectFolderPath, int skip, int limit) {
        return getCommitLog(new RepoLocator.Repo(projectFolderPath, ""), skip, limit);
    }

    /** As above, limited to the project's folder when the repository is shared. */
    public static List<String[]> getCommitLog(RepoLocator.Repo scope, int skip, int limit) {
        skip = Math.max(0, skip);
        limit = Math.max(1, Math.min(MAX_LOG, limit));
        List<String[]> commits = new ArrayList<>();
        try (Git git = getGit(scope.root())) {
            Repository repo = git.getRepository();

            // Build a map of commit hash → branch names for ref decorations
            Map<String, List<String>> refMap = new HashMap<>();
            for (Ref ref : repo.getRefDatabase().getRefsByPrefix(Constants.R_HEADS)) {
                ObjectId id = ref.getPeeledObjectId() != null ? ref.getPeeledObjectId() : ref.getObjectId();
                String name = ref.getName().substring(Constants.R_HEADS.length());
                refMap.computeIfAbsent(id.getName(), k -> new ArrayList<>()).add(name);
            }
            for (Ref ref : repo.getRefDatabase().getRefsByPrefix(Constants.R_REMOTES)) {
                ObjectId id = ref.getPeeledObjectId() != null ? ref.getPeeledObjectId() : ref.getObjectId();
                String name = ref.getName().substring(Constants.R_REMOTES.length());
                refMap.computeIfAbsent(id.getName(), k -> new ArrayList<>()).add(name);
            }

            LogCommand logCmd = git.log().setSkip(skip).setMaxCount(limit);
            ProjectScope.limitLog(logCmd, scope);

            // Include the upstream remote-tracking branch so fetched commits
            // appear in the history even before merging/pulling.
            String branch = repo.getBranch();
            if (branch != null) {
                BranchConfig branchConfig = new BranchConfig(repo.getConfig(), branch);
                String trackingBranch = branchConfig.getTrackingBranch();
                if (trackingBranch != null) {
                    Ref trackingRef = repo.exactRef(trackingBranch);
                    if (trackingRef != null) {
                        // Adding any ref disables the default HEAD start, so add both
                        ObjectId headId = repo.resolve(Constants.HEAD);
                        if (headId != null) {
                            logCmd.add(headId);
                        }
                        ObjectId trackingId = trackingRef.getObjectId();
                        if (trackingId != null) {
                            logCmd.add(trackingId);
                        }
                    }
                }
            }

            Iterable<RevCommit> log = logCmd.call();
            SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm");
            for (RevCommit commit : log) {
                String fullHash = commit.getName();
                String shortHash = fullHash.substring(0, 7);
                String authorName = commit.getAuthorIdent().getName();
                String authorEmail = commit.getAuthorIdent().getEmailAddress();
                String author = (authorName == null || authorName.isEmpty()) ? authorEmail : authorName;
                String date = dateFormat.format(commit.getAuthorIdent().getWhen());
                String message = commit.getShortMessage();
                List<String> refs = refMap.getOrDefault(fullHash, java.util.Collections.emptyList());
                String refsStr = String.join(",", refs);
                commits.add(new String[]{fullHash, shortHash, author, date, message, refsStr});
            }
        } catch (Exception e) {
            logger.error("Error getting commit log", e);
        }
        return commits;
    }

    /**
     * List files changed in a specific commit by diffing against its parent tree.
     * Handles initial commits (no parent) via {@link EmptyTreeIterator}.
     *
     * @param projectFolderPath path to the git working directory
     * @param commitHash        full SHA-1 hash of the commit
     * @return list of strings in format "CHANGE_TYPE:path" (e.g. "ADD:src/Foo.java")
     */
    public static List<String> getCommitFileList(Path projectFolderPath, String commitHash) {
        List<String> files = new ArrayList<>();
        try (Git git = getGit(projectFolderPath);
             Repository repository = git.getRepository()) {

            ObjectId commitId = repository.resolve(commitHash);
            try (RevWalk revWalk = new RevWalk(repository)) {
                RevCommit commit = revWalk.parseCommit(commitId);

                AbstractTreeIterator parentTreeIter;
                if (commit.getParentCount() > 0) {
                    RevCommit parent = revWalk.parseCommit(commit.getParent(0).getId());
                    parentTreeIter = prepareTreeParser(repository, parent);
                } else {
                    parentTreeIter = new EmptyTreeIterator();
                }

                AbstractTreeIterator commitTreeIter = prepareTreeParser(repository, commit);

                try (DiffFormatter diffFormatter = new DiffFormatter(DisabledOutputStream.INSTANCE)) {
                    diffFormatter.setRepository(repository);
                    List<DiffEntry> diffs = diffFormatter.scan(parentTreeIter, commitTreeIter);
                    for (DiffEntry entry : diffs) {
                        String path = entry.getChangeType() == DiffEntry.ChangeType.DELETE
                                ? entry.getOldPath()
                                : entry.getNewPath();
                        files.add(entry.getChangeType().name() + ":" + path);
                    }
                }
            }
        } catch (Exception e) {
            logger.error("Error getting commit file list", e);
        }
        return files;
    }

    /**
     * Get the old (parent) and new (commit) content for a specific file at a given commit.
     *
     * @param projectFolderPath path to the git working directory
     * @param commitHash        full SHA-1 hash of the commit
     * @param filePath          repository-relative file path
     * @return two-element list: [oldContent, newContent]; empty strings for missing content
     */
    public static List<String> getCommitFileDiffContent(Path projectFolderPath, String commitHash, String filePath) {
        SafePaths.repoPath(filePath);
        String oldContent = "";
        String newContent = "";

        try (Git git = getGit(projectFolderPath);
             Repository repository = git.getRepository()) {

            ObjectId commitId = repository.resolve(commitHash);
            try (RevWalk revWalk = new RevWalk(repository)) {
                RevCommit commit = revWalk.parseCommit(commitId);

                // Get new content from the commit
                newContent = getFileContentAtCommit(repository, commit, filePath);

                // Get old content from parent (if exists)
                if (commit.getParentCount() > 0) {
                    RevCommit parent = revWalk.parseCommit(commit.getParent(0).getId());
                    oldContent = getFileContentAtCommit(repository, parent, filePath);
                }
            }
        } catch (Exception e) {
            logger.error("Error getting commit file diff content", e);
        }

        if (filePath.endsWith(".json")) {
            oldContent = normalizeJson(oldContent);
            newContent = normalizeJson(newContent);
        }

        return Arrays.asList(oldContent, newContent);
    }

    /** Create a {@link CanonicalTreeParser} positioned at the root of a commit's tree. */
    private static CanonicalTreeParser prepareTreeParser(Repository repository, RevCommit commit) throws IOException {
        try (ObjectReader reader = repository.newObjectReader()) {
            CanonicalTreeParser treeParser = new CanonicalTreeParser();
            treeParser.reset(reader, commit.getTree().getId());
            return treeParser;
        }
    }

    /** Read the UTF-8 content of a file at a specific commit, or empty string if not found. */
    private static String getFileContentAtCommit(Repository repository, RevCommit commit, String filePath) {
        try (TreeWalk treeWalk = new TreeWalk(repository)) {
            treeWalk.addTree(commit.getTree());
            treeWalk.setRecursive(true);
            treeWalk.setFilter(PathFilter.create(filePath));

            if (treeWalk.next()) {
                ObjectId objectId = treeWalk.getObjectId(0);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                try (ObjectReader reader = repository.newObjectReader()) {
                    reader.open(objectId).copyTo(out);
                }
                return out.toString();
            }
        } catch (IOException e) {
            logger.error("Error reading file content at commit", e);
        }
        return "";
    }

    /**
     * Discard uncommitted changes for the given paths.
     * Tracked (modified/deleted) files are checked out from HEAD.
     * Untracked (created) files are deleted via git clean.
     *
     * @param projectFolderPath path to the git working directory
     * @param paths             list of resource paths to discard
     * @return true if discard succeeded
     */
    public static boolean discardChanges(Path projectFolderPath, List<String> paths) {
        paths.forEach(SafePaths::repoPath);
        try (Git git = getGit(projectFolderPath)) {
            Status status = git.status().call();
            Set<String> untracked = status.getUntracked();

            List<String> trackedPaths = new ArrayList<>();
            Set<String> untrackedPaths = new HashSet<>();
            org.eclipse.jgit.lib.ObjectId headTree = git.getRepository().resolve("HEAD^{tree}");

            // A resource folder is usually both: tracked files plus one Ignition just wrote (a view's
            // thumbnail.png). Its tracked files go back to HEAD and only its untracked files are
            // deleted; deleting the folder as a whole removed the resource itself.
            for (String path : paths) {
                boolean tracked = headTree != null && TreeWalk.forPath(git.getRepository(), path,
                        headTree) != null;
                boolean anyUntracked = false;
                for (String u : untracked) {
                    if (u.equals(path) || u.startsWith(path + "/")) {
                        untrackedPaths.add(tracked ? u : path);
                        anyUntracked = true;
                    }
                }
                if (tracked || !anyUntracked) {
                    trackedPaths.add(path);
                }
            }

            // Revert tracked files to HEAD
            if (!trackedPaths.isEmpty()) {
                CheckoutCommand checkout = git.checkout();
                for (String path : trackedPaths) {
                    checkout.addPath(path);
                }
                checkout.call();
            }

            // Remove untracked files directly. JGit's CleanCommand.setPaths()
            // + setCleanDirectories(true) silently no-ops on file paths that
            // aren't in getUntrackedFolders(); deleting via Files is reliable.
            for (String path : untrackedPaths) {
                Path target = SafePaths.resolve(projectFolderPath, path);
                if (java.nio.file.Files.isDirectory(target)) {
                    try (java.util.stream.Stream<Path> walk = java.nio.file.Files.walk(target)) {
                        walk.sorted(java.util.Comparator.reverseOrder())
                                .forEach(p -> {
                                    try {
                                        java.nio.file.Files.deleteIfExists(p);
                                    } catch (IOException ex) {
                                        logger.warn("Failed to delete " + p + " during discard", ex);
                                    }
                                });
                    }
                } else {
                    java.nio.file.Files.deleteIfExists(target);
                }
            }

            return true;
        } catch (Exception e) {
            logger.error("Error discarding changes", e);
            return false;
        }
    }

    /**
     * Create a new commit that reverses the changes of the specified commit (git revert).
     * If the revert produces merge conflicts, the operation is aborted via hard reset
     * and an error is thrown so the repo is never left in a conflicted state.
     */
    public static boolean revertCommit(RepoLocator.Repo scope, String commitHash, String userName) {
        return revertCommit(scope, commitHash, userName,
                userName == null || userName.isEmpty() ? "" : resolveUserEmail(userName));
    }

    public static boolean revertCommit(RepoLocator.Repo scope, String commitHash, String userName, String email) {
        try (Git git = getGit(scope.root())) {
            Repository repo = git.getRepository();
            ObjectId commitId = repo.resolve(commitHash);
            if (commitId == null) {
                throw new RuntimeException("Commit not found: " + commitHash);
            }

            // Guard against reverting commits that aren't reachable from the
            // current HEAD. The History panel shows both the current branch
            // and its upstream tracking branch, so users can pick a remote-only
            // commit by mistake; JGit's revert silently does nothing for those.
            ObjectId headId = repo.resolve(Constants.HEAD);
            if (headId == null) {
                throw new RuntimeException("Cannot revert: HEAD is not resolvable.");
            }
            try (RevWalk walk = new RevWalk(repo)) {
                RevCommit headCommit = walk.parseCommit(headId);
                RevCommit targetCommit = walk.parseCommit(commitId);
                walk.markStart(headCommit);
                boolean reachable = false;
                for (RevCommit c : walk) {
                    if (c.getId().equals(targetCommit.getId())) {
                        reachable = true;
                        break;
                    }
                }
                if (!reachable) {
                    throw new RuntimeException("Cannot revert: commit "
                            + commitId.abbreviate(7).name()
                            + " is not on the current branch. Switch to the branch that contains it first.");
                }
            }

            ProjectScope.revert(git, scope, commitHash, userName, email);
            return true;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            logger.error("Error reverting commit " + commitHash, e);
            throw new RuntimeException(e);
        }
    }

    /**
     * Restore the working tree and index to exactly match the tree of {@code targetHash},
     * WITHOUT moving the current branch ref (HEAD stays on the branch). This is the primitive
     * behind "restore config to version X": after this call the index is staged so the caller
     * commits a forward "Restore to …" commit, keeping history linear and the repo on a branch
     * (unlike a commit checkout, which would detach HEAD).
     *
     * Robust to a dirty working tree: tracked files are overwritten to the target content,
     * tracked files that exist at HEAD but not in the target are removed, and untracked
     * (non-ignored) files are deleted via {@code git clean} — so the working tree ends up
     * exactly matching the target version. {@code .gitignore} is honored, so ignored paths
     * (db/logs/keystore/projects) are always preserved.
     */
    public static void restoreTree(Path workDir, String targetHash) {
        try (Git git = getGit(workDir)) {
            Repository repo = git.getRepository();
            ObjectId targetId = repo.resolve(targetHash);
            if (targetId == null) {
                throw new RuntimeException("Commit not found: " + targetHash);
            }
            ObjectId headId = repo.resolve(Constants.HEAD);
            if (headId == null) {
                throw new RuntimeException("Cannot restore: HEAD is not resolvable.");
            }

            try (RevWalk walk = new RevWalk(repo)) {
                RevCommit targetCommit = walk.parseCommit(targetId);
                RevCommit headCommit = walk.parseCommit(headId);

                ProjectFile.check(repo, targetId);
                // 1. Remove tracked files that exist at HEAD but not in the target. Diff with
                //    old=target, new=head: ChangeType.ADD == present in head, absent in target.
                AbstractTreeIterator targetTree = prepareTreeParser(repo, targetCommit);
                AbstractTreeIterator headTree = prepareTreeParser(repo, headCommit);
                try (DiffFormatter df = new DiffFormatter(DisabledOutputStream.INSTANCE)) {
                    df.setRepository(repo);
                    for (DiffEntry e : df.scan(targetTree, headTree)) {
                        if (e.getChangeType() == DiffEntry.ChangeType.ADD) {
                            git.rm().addFilepattern(e.getNewPath()).call();
                        }
                    }
                }

                // 2. Restore every path in the target tree to the target content (overwriting any
                //    dirty tracked files), staged for the forward commit.
                git.checkout().setStartPoint(targetCommit).setAllPaths(true).call();

                // 3. Delete stray untracked (non-ignored) files so the working tree matches the
                //    target. NOTE: intentionally NO setCleanDirectories(true) — a directory clean
                //    deletes untracked directories wholesale, taking gitignored runtime data nested
                //    inside them with it (e.g. config/ignition/tags/valueStore.idb, the tag value
                //    store), which JGit does not spare the way C git does. Tracked deletions are
                //    already handled by step 1's git rm.
                git.clean().call();
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            logger.error("Error restoring tree to " + targetHash, e);
            throw new RuntimeException(e);
        }
    }

    // ── Remote management ──────────────────────────────────────────────

    /**
     * List all remotes configured in the git repository.
     *
     * @param projectFolderPath path to the git working directory
     * @return list of String arrays: [name, url]
     */
    public static List<String[]> listRemotes(Path projectFolderPath) throws Exception {
        List<String[]> remotes = new ArrayList<>();
        try (Git git = getGit(projectFolderPath)) {
            List<RemoteConfig> configs = git.remoteList().call();
            for (RemoteConfig config : configs) {
                String name = config.getName();
                String url = config.getURIs().isEmpty() ? "" : config.getURIs().get(0).toString();
                remotes.add(new String[]{name, url});
            }
        }
        return remotes;
    }

    public static void addRemote(Path projectFolderPath, String name, String url) throws Exception {
        try (Git git = getGit(projectFolderPath)) {
            git.remoteAdd().setName(name).setUri(new URIish(url)).call();
        }
    }

    public static void removeRemote(Path projectFolderPath, String name) throws Exception {
        try (Git git = getGit(projectFolderPath)) {
            git.remoteRemove().setRemoteName(name).call();
            // remoteRemove() only clears the remote.<name> config section; it leaves the
            // remote-tracking refs behind, so prune refs/remotes/<name>/* as well —
            // otherwise the removed remote's branches keep showing in the branch list.
            Repository repo = git.getRepository();
            for (Ref ref : repo.getRefDatabase().getRefsByPrefix(Constants.R_REMOTES + name + "/")) {
                RefUpdate update = repo.updateRef(ref.getName());
                update.setForceUpdate(true);
                update.delete();
            }
        }
    }

    public static void setRemoteUrl(Path projectFolderPath, String name, String newUrl) throws Exception {
        try (Git git = getGit(projectFolderPath)) {
            URIish uri = new URIish(newUrl);
            org.eclipse.jgit.lib.StoredConfig c = git.getRepository().getConfig();
            List<String> was = List.of(c.getStringList("remote", name, "url"));
            if (was.isEmpty()) {
                throw new Refusal("There is no remote '" + name + "' in this repository.");
            }
            // The one address shown is the one used: further ones, and push addresses, go.
            c.setString("remote", name, "url", uri.toPrivateString());
            c.unset("remote", name, "pushurl");
            c.save();
            if (!was.equals(List.of(uri.toPrivateString()))) {
                OriginSync.dropTracking(git.getRepository(), name);
            }
        }
    }

    /**
     * Get the URL of a named remote from the git config.
     */
    public static String getRemoteUrl(Path projectFolderPath, String remoteName) throws Exception {
        try (Git git = getGit(projectFolderPath)) {
            List<RemoteConfig> configs = git.remoteList().call();
            for (RemoteConfig config : configs) {
                if (config.getName().equals(remoteName)) {
                    return config.getURIs().isEmpty() ? null : config.getURIs().get(0).toString();
                }
            }
        }
        return null;
    }

    // ── Merge conflict resolution ──────────────────────────────────────

    /**
     * Get the list of files currently in merge conflict.
     */
    public static List<String> getConflictingFiles(Path projectFolderPath) {
        try (Git git = getGit(projectFolderPath)) {
            Status status = git.status().call();
            return new ArrayList<>(status.getConflicting());
        } catch (Exception e) {
            logger.error("Error getting conflicting files", e);
            return new ArrayList<>();
        }
    }

    /**
     * Every file the open merge conflicted in, resolved since or not: the files in conflict now and
     * those git listed in MERGE_MSG when the merge stopped. Empty when nothing is in conflict and no
     * merge is open.
     */
    public static Set<String> mergeConflicts(Path projectFolderPath) {
        try (Git git = getGit(projectFolderPath)) {
            return mergeConflicts(git);
        } catch (Exception e) {
            logger.error("Error listing the merge's conflicts", e);
            return new java.util.TreeSet<>();
        }
    }

    private static Set<String> mergeConflicts(Git git) throws Exception {
        Set<String> out = new java.util.TreeSet<>(git.status().call().getConflicting());
        Repository r = git.getRepository();
        String msg = r.resolve("MERGE_HEAD") == null ? null : r.readMergeCommitMsg();
        if (msg != null) {
            boolean listed = false;
            for (String line : msg.split("\n")) {
                if (line.matches("#? ?Conflicts:")) {
                    listed = true;
                } else if (listed && line.matches("#?\t.+")) {
                    out.add(line.substring(line.indexOf('\t') + 1));
                }
            }
        }
        return out;
    }

    /**
     * Resolve a single conflicting file by accepting "ours" or "theirs", and stage it. A side that
     * deleted the file leaves no file. The other side can be taken afterwards, until the merge is
     * finished: the first take cleared the index's stages, so that one is read from HEAD (ours) or
     * MERGE_HEAD (theirs). A file the merge did not conflict in is refused.
     *
     * @param stage "OURS" or "THEIRS"
     */
    public static boolean resolveConflict(Path projectFolderPath, String filePath, String stage) {
        SafePaths.repoPath(filePath);
        boolean ours = "OURS".equals(stage);
        try (Git git = getGit(projectFolderPath)) {
            Repository r = git.getRepository();
            boolean onSide;
            CheckoutCommand take = git.checkout().addPath(filePath);
            if (git.status().call().getConflicting().contains(filePath)) {
                onSide = hasStage(r, filePath, ours ? DirCacheEntry.STAGE_2 : DirCacheEntry.STAGE_3);
                take.setStage(ours ? CheckoutCommand.Stage.OURS : CheckoutCommand.Stage.THEIRS);
            } else if (mergeConflicts(git).contains(filePath)) {
                ObjectId side = r.resolve(ours ? "HEAD" : "MERGE_HEAD");
                try (RevWalk walk = new RevWalk(r);
                     TreeWalk at = TreeWalk.forPath(r, filePath, walk.parseCommit(side).getTree())) {
                    onSide = at != null;
                }
                take.setStartPoint(side.name());
            } else {
                throw new Refusal("'" + filePath + "' is not in conflict.");
            }
            if (onSide) {
                ProjectFile.check(r, r.resolve(ours ? "HEAD" : "MERGE_HEAD"), List.of(filePath));
                take.call();
                git.add().addFilepattern(filePath).call();
            } else {
                git.rm().addFilepattern(filePath).call();
                java.nio.file.Files.deleteIfExists(SafePaths.resolve(r.getWorkTree().toPath(), filePath));
            }
            return true;
        } catch (Refusal e) {
            throw e;
        } catch (Exception e) {
            logger.error("Error resolving conflict for " + filePath, e);
            throw new RuntimeException("Failed to resolve conflict: " + e.getMessage());
        }
    }

    private static boolean hasStage(Repository r, String path, int stage) throws IOException {
        DirCache index = r.readDirCache();
        for (int i = 0; i < index.getEntryCount(); i++) {
            if (index.getEntry(i).getStage() == stage && index.getEntry(i).getPathString().equals(path)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Complete a merge by committing after all conflicts are resolved.
     * Reads the default merge commit message from .git/MERGE_MSG.
     */
    public static boolean completeMergeCommit(Path projectFolderPath, String projectName, String userName) {
        try (Git git = getGit(projectFolderPath)) {
            // Verify no remaining conflicts
            Status status = git.status().call();
            if (!status.getConflicting().isEmpty()) {
                throw new RuntimeException("Cannot complete merge: " +
                        status.getConflicting().size() + " unresolved conflict(s) remain.");
            }
            CommitCommand commit = git.commit();
            commit.setMessage(PolicyGate.trailer(readMergeMessage(git.getRepository())));
            setCommitAuthor(commit, projectName, userName);
            commit.call();
            return true;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            logger.error("Error completing merge commit", e);
            throw new RuntimeException("Failed to complete merge: " + e.getMessage());
        }
    }

    /**
     * Read the merge message generated by git during the merge (.git/MERGE_MSG).
     */
    private static String readMergeMessage(Repository repository) {
        try {
            Path mergeMsgFile = repository.getDirectory().toPath().resolve("MERGE_MSG");
            if (java.nio.file.Files.exists(mergeMsgFile)) {
                return new String(java.nio.file.Files.readAllBytes(mergeMsgFile)).trim();
            }
        } catch (IOException e) {
            logger.warn("Could not read MERGE_MSG", e);
        }
        return "Merge commit";
    }

    /**
     * Get the "ours" (HEAD) and "theirs" (MERGE_HEAD) content for a conflicting file.
     *
     * @return two-element list: [oursContent, theirsContent]
     */
    public static List<String> getConflictDiffContent(Path projectFolderPath, String filePath) {
        SafePaths.repoPath(filePath);
        String oursContent = "";
        String theirsContent = "";

        try (Git git = getGit(projectFolderPath)) {
            Repository repository = git.getRepository();

            // Read ours (HEAD)
            ObjectId headId = repository.resolve("HEAD");
            if (headId != null) {
                try (RevWalk revWalk = new RevWalk(repository)) {
                    RevCommit headCommit = revWalk.parseCommit(headId);
                    oursContent = getFileContentAtCommit(repository, headCommit, filePath);
                }
            }

            // Read theirs (MERGE_HEAD)
            ObjectId mergeHeadId = repository.resolve("MERGE_HEAD");
            if (mergeHeadId != null) {
                try (RevWalk revWalk = new RevWalk(repository)) {
                    RevCommit mergeCommit = revWalk.parseCommit(mergeHeadId);
                    theirsContent = getFileContentAtCommit(repository, mergeCommit, filePath);
                }
            }
        } catch (Exception e) {
            logger.error("Error getting conflict diff content for " + filePath, e);
        }

        if (filePath.endsWith(".json")) {
            oursContent = normalizeJson(oursContent);
            theirsContent = normalizeJson(theirsContent);
        }

        return Arrays.asList(oursContent, theirsContent);
    }

    // ── Per-remote credential lookup ───────────────────────────────────

    /**
     * Look up a {@link GitRemoteCredentialsRecord} for a given project, user, and remote name.
     *
     * @return the credential record, or null if not found
     */
    public static GitRemoteCredentialsRecord getRemoteCredentialsRecord(
            String projectName, String userName, String remoteName) throws Exception {
        GitProjectsConfigRecord projectRecord = getGitProjectConfigRecord(projectName);
        return GitRemoteCredentialsRecord.findByProjectUserRemote(
                projectRecord.getId(), userName, remoteName);
    }

}

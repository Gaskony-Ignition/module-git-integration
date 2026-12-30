package com.operametrix.ignition.git.managers;

import com.inductiveautomation.ignition.common.util.LoggerEx;
import com.operametrix.ignition.git.automation.GitAudit;
import com.operametrix.ignition.git.automation.GitEvent;
import com.operametrix.ignition.git.automation.GitEvents;
import com.operametrix.ignition.git.records.GitConfigRemoteRecord;
import com.operametrix.ignition.git.records.ModeStore;
import org.eclipse.jgit.api.CommitCommand;
import org.eclipse.jgit.api.FetchCommand;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.LsRemoteCommand;
import org.eclipse.jgit.api.PushCommand;
import org.eclipse.jgit.api.ResetCommand;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.ignore.FastIgnoreRule;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import com.operametrix.ignition.git.records.GitPolicy;
import com.operametrix.ignition.git.records.GitPolicyRecord;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.PushResult;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.RemoteRefUpdate;
import org.eclipse.jgit.transport.URIish;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static com.operametrix.ignition.git.GatewayHook.getContext;

/**
 * Gateway data-directory ("config-as-code") versioning. A single git repo rooted at the Ignition
 * data directory tracks gateway config (primarily {@code <dataDir>/config/}); the per-project repos
 * under {@code <dataDir>/projects/} are versioned separately and are excluded here via {@code .gitignore}.
 *
 * <p>This is a thin orchestration layer over the static {@link GitManager} primitives — all of which
 * take a working-dir {@link Path} and are reused directly against {@link #dataDir()}. The only
 * config-specific logic lives here: init/{@code .gitignore}, a plain porcelain status (the
 * project-resource actor/metadata helpers in {@link GitManager} must NOT be applied to config files),
 * restore-to-version, and applying restored files to the running gateway via {@code requestScan()}.
 */
public class DataDirGitManager {
    private static final LoggerEx logger = LoggerEx.newBuilder().build(DataDirGitManager.class);

    /**
     * Serializes our own git mutations and status reads so a {@code /dirty} poll never observes a
     * half-staged index while the gateway concurrently rewrites {@code config/} files.
     */
    private static final Object DATA_DIR_LOCK = new Object();

    /**
     * Held for reading by a fetch or push outside {@link #DATA_DIR_LOCK} (so a slow remote does not
     * hold up auto-commits and Designers), for writing by Delete versioning: the delete waits for
     * fetches in flight and none starts while it runs, so none writes into a removed {@code .git}.
     * Never taken while holding {@link #DATA_DIR_LOCK}.
     */
    private static final java.util.concurrent.locks.ReentrantReadWriteLock FETCHES =
            new java.util.concurrent.locks.ReentrantReadWriteLock();

    private interface NetworkStep<T> {
        T run(Git git) throws Exception;
    }

    /** A network step on the gateway repository, outside {@link #DATA_DIR_LOCK}; see {@link #FETCHES}. */
    private static <T> T outsideLock(NetworkStep<T> step) {
        FETCHES.readLock().lock();
        try {
            requireInitialised();
            try (Git git = GitManager.getGit(dataDir())) {
                return step.run(git);
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e.getMessage() == null ? e.toString() : e.getMessage(), e);
        } finally {
            FETCHES.readLock().unlock();
        }
    }

    private static void requireInitialised() {
        if (!isInitialized()) {
            throw new RuntimeException("Config versioning is not initialised.");
        }
    }

    /** Config-as-code lives under {@code config/}; the {@code .gitignore} sits at the repo root. */

    private static final String ROOT_RULES_COMMENT = IgnoreRules.ROOT_RULES_COMMENT;
    private static final List<String> GITIGNORE_LINES = IgnoreRules.TEMPLATE;

    /** The data-root paths 3.8.0 to 3.9.10 listed one by one in {@code .gitignore}. */
    private static final List<String> PRE_3911_ROOT_PATHS = List.of(
            "gateway.xml", "gateway.xml_clean", "ignition.conf", "logback.xml", "log4j.properties",
            "commissioning.json", "redundancy.xml", "modules.json", "email-profiles");

    /** Written once {@link #denyRootOnce} has run, so a path the user later ticks stays ticked. */
    private static final String ROOT_DENIED_MARKER = ".git-module-root-denied";

    /** A single uncommitted config change. {@code type} ∈ ADDED | MODIFIED | DELETED | UNTRACKED. */
    public record ConfigChange(String path, String type) {}

    public static Path dataDir() {
        return GitManager.getDataFolderPath();
    }

    /** The lock every write to the data-directory repository takes (projects too, in Combined). */
    public static Object lock() {
        return DATA_DIR_LOCK;
    }

    /** In Combined, {@code projects/} belongs to the Designer's commits, not to config's. */
    private static boolean isConfigPath(String path) {
        return !GitManager.combined() || !(path.equals("projects") || path.startsWith("projects/"));
    }

    /** v1 "is config versioning enabled" signal — the repo state lives entirely in {@code .git}. */
    public static boolean isInitialized() {
        return Files.exists(dataDir().resolve(".git"));
    }

    /** The gateway repository's HEAD commit and branch, for an audit row; blanks when unreadable. */
    public static String[] headAndBranch() {
        try (Git git = GitManager.getGit(dataDir())) {
            org.eclipse.jgit.lib.ObjectId h = git.getRepository().resolve("HEAD");
            return new String[] {h == null ? "" : h.getName(), git.getRepository().getBranch()};
        } catch (Exception e) {
            return new String[] {"", ""};
        }
    }

    /**
     * First-run initialization: {@code git init} at the data dir, write {@code .gitignore}, stage all
     * non-ignored files, and make the baseline commit. Explicit (never auto-run at startup).
     */
    public static void initRepo() {
        synchronized (DATA_DIR_LOCK) {
            if (isInitialized()) {
                throw new RuntimeException("Config versioning is already initialized.");
            }
            GitConfigRemoteRecord configured = GitConfigRemoteRecord.get();
            try (Git git = Git.init().setDirectory(dataDir().toFile())
                    .setInitialBranch(MasterRename.initialBranch(configured == null ? null : configured.getBranch()))
                    .call()) {
                RepoHardening.harden(git.getRepository());
                writeGitignore();
                stageScope(git, false);
                // Authored as the gateway (like the auto-commits), not the acting web user, so the
                // whole config history is uniformly attributed to the gateway.
                git.commit().setMessage(PolicyGate.trailer("Initial config-as-code commit")).setAuthor(gatewayAuthor(), "").call();
            } catch (Exception e) {
                logger.error("Error initializing config versioning repo", e);
                throw new RuntimeException(e);
            }
        }
    }

    /** The gateway's system name — the author for config-repo commits (init + auto-commits). */
    private static String gatewayAuthor() {
        return getContext().getSystemPropertiesManager().getSystemName();
    }

    private static void writeGitignore() throws IOException {
        Path gitignore = dataDir().resolve(".gitignore");
        if (!Files.exists(gitignore)) {
            Files.write(gitignore, IgnoreRules.editManaged("", managed -> GITIGNORE_LINES)
                    .getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * Porcelain list of uncommitted config changes (JGit honors
     * {@code .gitignore}, so db/logs/keystore/projects never appear). JSON key-ordering-only
     * changes are suppressed via {@link GitManager#filterJsonOrderingChanges}.
     */
    public static List<ConfigChange> getStatus() {
        synchronized (DATA_DIR_LOCK) {
            List<ConfigChange> changes = new ArrayList<>();
            try (Git git = GitManager.getGit(dataDir())) {
                Repository repo = git.getRepository();
                Status s = scopedStatus(git);

                // Build path -> type with deletions taking precedence over modifications.
                TreeMap<String, String> byPath = new TreeMap<>();
                for (String p : s.getUntracked()) byPath.put(p, "UNTRACKED");
                for (String p : s.getAdded()) byPath.put(p, "ADDED");
                for (String p : s.getModified()) byPath.put(p, "MODIFIED");
                for (String p : s.getChanged()) byPath.put(p, "MODIFIED");
                for (String p : s.getMissing()) byPath.put(p, "DELETED");
                for (String p : s.getRemoved()) byPath.put(p, "DELETED");

                Set<String> survivors = GitManager.filterJsonOrderingChanges(repo, dataDir(), byPath.keySet());
                for (Map.Entry<String, String> e : byPath.entrySet()) {
                    // A staged removal under projects/ comes from a Git ignore exclusion (git rm
                    // --cached); nothing else stages one without committing it, so it is config's.
                    if (survivors.contains(e.getKey()) && !isNestedRepo(e.getKey())
                            && (isConfigPath(e.getKey()) || s.getRemoved().contains(e.getKey()))) {
                        changes.add(new ConfigChange(e.getKey(), e.getValue()));
                    }
                }
            } catch (Exception e) {
                logger.error("Error computing data-dir git status", e);
                throw new RuntimeException(e);
            }
            return changes;
        }
    }

    /**
     * Whether a reported path is itself a git repository. {@code config/resources} is one, so JGit
     * reports it modified whenever the inner repo moves while {@code add} can never stage it — the
     * repo is permanently dirty and the auto-committer writes an empty commit on every config
     * change. An inner repo keeps its own history; it is not this repo's change to record.
     */
    private static boolean isNestedRepo(String path) {
        return Files.isDirectory(dataDir().resolve(path).resolve(".git"));
    }

    /**
     * Stage everything the repository covers. JGit honours {@code .gitignore}, so that file is the
     * only thing deciding what is versioned — the module used to stage a hard-coded scope as well,
     * which meant a data-root file nothing ignored was still never committed, and the tree had to
     * hide it. {@code update} stages deletions of tracked files; the first pass adds the rest.
     */
    private static void stageScope(Git git, boolean update) throws Exception {
        git.add().setUpdate(update).addFilepattern(".").call();
    }

    private static Status scopedStatus(Git git) throws Exception {
        return git.status().call();
    }

    /**
     * Once, on a repository initialised before 3.9.12: add the root rules and untrack whatever they
     * now exclude, in one commit. 3.8.0 staged everything its fixed list of root files missed, so
     * an upgraded gateway committed other modules' runtimes and caches.
     *
     * <p>The rules go ABOVE the managed section: git's last match wins, so a root path the user
     * ticked on there keeps its negation. The marker stops it running twice — otherwise a path the
     * user ticks on later would be re-ignored at the next restart.
     *
     * @return the paths untracked, empty when there was nothing to do
     */
    public static List<String> denyRootOnce() {
        synchronized (DATA_DIR_LOCK) {
            if (!isInitialized() || Files.exists(dataDir().resolve(ROOT_DENIED_MARKER))) {
                return List.of();
            }
            List<String> untracked = new ArrayList<>();
            try (Git git = GitManager.getGit(dataDir())) {
                Path gitignore = dataDir().resolve(".gitignore");
                List<String> lines = Files.exists(gitignore)
                        ? new ArrayList<>(Files.readAllLines(gitignore)) : new ArrayList<>();
                boolean rulesAdded = lines.stream().noneMatch(l -> l.trim().equals("/*"));
                if (rulesAdded) {
                    // 3.8.0 excluded each of these, so one still versioned was ticked on — and
                    // ticking deletes its line rather than adding a negation, so nothing below the
                    // new rules would keep it. Give it one.
                    List<FastIgnoreRule> before = ignoreRules();
                    List<String> kept = new ArrayList<>();
                    for (String name : PRE_3911_ROOT_PATHS) {
                        boolean isDir = Files.isDirectory(dataDir().resolve(name));
                        if (isTracked(git.getRepository(), name, isDir)
                                && !decide(before, name, isDir).excluded()) {
                            kept.add(name);
                        }
                    }
                    writeIgnoreFile(IgnoreRules.editManaged(String.join("\n", lines), managed -> {
                        int at = managed.indexOf(IgnoreRules.OLD_TAB_MARKER);
                        managed.addAll(at < 0 ? managed.size() : at,
                                List.of(ROOT_RULES_COMMENT, "/*", "!/config/", "!/.gitignore", ""));
                        for (String name : kept) {
                            boolean isDir = Files.isDirectory(dataDir().resolve(name));
                            managed.add("!/" + name + (isDir ? "/" : ""));
                            if (isDir) {
                                managed.add("!/" + name + "/**");
                            }
                        }
                        return managed;
                    }));
                }

                // A .gitignore line has no effect on a tracked file, so the rules alone would leave
                // everything 3.8.0 swept in still versioned. Only what the ROOT rules exclude is
                // untracked; a tracked file deeper down that a template glob covers is left as it was.
                List<FastIgnoreRule> rules = ignoreRules();
                DirCache cache = git.getRepository().readDirCache();
                for (int i = 0; i < cache.getEntryCount(); i++) {
                    String path = cache.getEntry(i).getPathString();
                    int slash = path.indexOf('/');
                    String top = slash < 0 ? path : path.substring(0, slash);
                    if (decide(rules, top, slash >= 0).excluded()) {
                        untracked.add(path);
                    }
                }
                if (rulesAdded || !untracked.isEmpty()) {
                    if (!untracked.isEmpty()) {
                        var rm = git.rm().setCached(true);
                        untracked.forEach(rm::addFilepattern);
                        rm.call();
                    }
                    git.add().addFilepattern(".gitignore").call();
                    git.commit().setMessage(PolicyGate.trailer("Only config/ is versioned by default ("
                                    + untracked.size() + " data-root files untracked)"))
                            .setAuthor(gatewayAuthor(), "").call();
                }
                Files.writeString(dataDir().resolve(ROOT_DENIED_MARKER),
                        "Root ignore rules added by Git Integration 3.9.12.\n");
            } catch (Exception e) {
                logger.error("Could not restrict the config repository to config/", e);
                throw new RuntimeException(e);
            }
            return untracked;
        }
    }

    private static final String POLICY_VERSIONED_MARKER = ".git-module-policy-versioned";

    private static final String COMBINED_RULES_MARKER = ".git-module-combined-rules-v2";

    /**
     * 4.4.0, once, Combined only: the config globs scoped to /config/, the catch-all
     * {@code !/projects/**} dropped and data.bin made an ordinary line
     * ({@link LayoutSwitch#migrateCombinedRules}). Nothing else in the file changes.
     */
    public static boolean combinedRulesOnce() {
        synchronized (DATA_DIR_LOCK) {
            if (!isInitialized() || !GitManager.combined()
                    || Files.exists(dataDir().resolve(COMBINED_RULES_MARKER))) {
                return false;
            }
            boolean changed = false;
            try {
                Path gitignore = dataDir().resolve(".gitignore");
                String next = IgnoreRules.editManaged(
                        Files.exists(gitignore) ? Files.readString(gitignore) : "", LayoutSwitch::migrateCombinedRules);
                if (next != null) {
                    writeIgnoreFile(next);
                    try (Git git = GitManager.getGit(dataDir())) {
                        git.add().addFilepattern(".gitignore").call();
                        git.commit().setOnly(".gitignore")
                                .setMessage(PolicyGate.trailer("Scope the config ignore rules to config/"))
                                .setAuthor(gatewayAuthor(), "").call();
                    }
                    changed = true;
                }
                Files.writeString(dataDir().resolve(COMBINED_RULES_MARKER),
                        "Combined ignore rules scoped to config/ by Git Integration 4.4.0.\n");
            } catch (Exception e) {
                logger.error("Could not update the Combined ignore rules; check the Git ignore tab.", e);
            }
            return changed;
        }
    }

    /**
     * Combined: keeps the practice project out of the gateway repository before it is built, for a
     * block written before it existed ({@link LayoutSwitch#withPracticeRule}). Commits {@code .gitignore}
     * only; nothing to do in Separate, where {@code /*} keeps every project out.
     */
    public static void ignorePractice() throws Exception {
        synchronized (DATA_DIR_LOCK) {
            if (!isInitialized() || !GitManager.combined()) {
                return;
            }
            Path gitignore = dataDir().resolve(".gitignore");
            String next = IgnoreRules.editManaged(
                    Files.exists(gitignore) ? Files.readString(gitignore) : "", LayoutSwitch::withPracticeRule);
            if (next == null) {
                return;
            }
            writeIgnoreFile(next);
            try (Git git = GitManager.getGit(dataDir())) {
                git.add().addFilepattern(".gitignore").call();
                git.commit().setOnly(".gitignore")
                        .setMessage(PolicyGate.trailer("Keep the practice project out of the gateway repository"))
                        .setAuthor(gatewayAuthor(), "").call();
            }
        }
    }

    private static final String IGNORE_BLOCKS_MARKER = ".git-module-ignore-blocks";

    /**
     * 4.5.0, once: the module's own {@code .gitignore} lines go between markers
     * ({@link IgnoreRules#split}), so later module writes leave every other line where it is.
     * Commits {@code .gitignore} only.
     *
     * @return whether the file was rewritten
     */
    public static boolean ignoreBlocksOnce() {
        synchronized (DATA_DIR_LOCK) {
            if (!isInitialized() || Files.exists(dataDir().resolve(IGNORE_BLOCKS_MARKER))) {
                return false;
            }
            boolean changed = false;
            try {
                Path gitignore = dataDir().resolve(".gitignore");
                if (Files.exists(gitignore)) {
                    String before = Files.readString(gitignore, StandardCharsets.UTF_8);
                    String next = IgnoreRules.editManaged(before, managed -> managed);
                    if (!next.equals(before)) {
                        writeIgnoreFile(next);
                        try (Git git = GitManager.getGit(dataDir())) {
                            git.add().addFilepattern(".gitignore").call();
                            git.commit().setOnly(".gitignore")
                                    .setMessage(PolicyGate.trailer("Mark the Git module's .gitignore lines"))
                                    .setAuthor(gatewayAuthor(), "").call();
                        }
                        changed = true;
                    }
                }
                Files.writeString(dataDir().resolve(IGNORE_BLOCKS_MARKER),
                        "Module .gitignore lines put between markers by Git Integration 4.5.0.\n");
            } catch (Exception e) {
                logger.error("Could not mark the module's .gitignore lines; check the Git ignore tab.", e);
            }
            return changed;
        }
    }

    /**
     * 4.1.0, once: the records rule in an existing {@code .gitignore} is rewritten so the Git policy
     * is versioned and every other record of this module stays out. The marker stops it running
     * again, so a user who later edits those lines keeps their edit.
     *
     * @return whether the file was rewritten
     */
    public static boolean versionPolicyOnce() {
        synchronized (DATA_DIR_LOCK) {
            if (!isInitialized() || Files.exists(dataDir().resolve(POLICY_VERSIONED_MARKER))) {
                return false;
            }
            boolean changed = false;
            try {
                Path gitignore = dataDir().resolve(".gitignore");
                String next = IgnoreRules.editManaged(
                        Files.exists(gitignore) ? Files.readString(gitignore) : "", IgnoreRules::versionPolicy);
                if (next != null) {
                    writeIgnoreFile(next);
                    try (Git git = GitManager.getGit(dataDir())) {
                        git.add().addFilepattern(".gitignore").call();
                        git.commit().setOnly(".gitignore")
                                .setMessage(PolicyGate.trailer("Version the Git policy with the config"))
                                .setAuthor(gatewayAuthor(), "").call();
                    }
                    changed = true;
                }
                Files.writeString(dataDir().resolve(POLICY_VERSIONED_MARKER),
                        "Git policy carve-out added by Git Integration 4.1.0.\n");
            } catch (Exception e) {
                logger.error("Could not version the Git policy; check the Git ignore tab.", e);
                throw new RuntimeException(e);
            }
            return changed;
        }
    }

    private static final String IGNORED_SEEN = "git-module-ignored-seen.json";
    private static volatile List<IgnoredChanges.Item> ignoredCache = List.of();
    private static volatile long ignoredCacheAt;

    private static java.util.Map<String, String> ignoredSeen() {
        Path f = dataDir().resolve(".git").resolve(IGNORED_SEEN);
        try {
            if (Files.exists(f)) {
                java.util.Map<String, String> m = new com.google.gson.Gson().fromJson(Files.readString(f),
                        new com.google.gson.reflect.TypeToken<java.util.Map<String, String>>() { }.getType());
                return m == null ? new java.util.HashMap<>() : m;
            }
        } catch (Exception e) {
            logger.debug("Could not read the acknowledged ignored changes", e);
        }
        return new java.util.HashMap<>();
    }

    /**
     * Resources a person changed that Git ignore keeps out of the repository, newest first, minus
     * the ones acknowledged. Cached for 20 s: it reads every resource.json.
     */
    public static List<IgnoredChanges.Item> ignoredUserChanges() {
        if (!isInitialized()) {
            return List.of();
        }
        long now = System.currentTimeMillis();
        if (now - ignoredCacheAt < 20_000) {
            return ignoredCache;
        }
        try {
            List<FastIgnoreRule> rules = ignoreRules();
            ignoredCache = IgnoredChanges.scan(dataDir(), p -> unversioned(rules, p), ignoredSeen());
        } catch (Exception e) {
            logger.debug("Could not look for ignored changes", e);
            ignoredCache = List.of();
        }
        ignoredCacheAt = now;
        return ignoredCache;
    }

    /** Hides what is listed now until one of those resources is changed again. */
    public static void acknowledgeIgnoredChanges() {
        ignoredCacheAt = 0;
        java.util.Map<String, String> seen = ignoredSeen();
        for (IgnoredChanges.Item i : ignoredUserChanges()) {
            seen.put(i.resource(), i.time());
        }
        try {
            Files.writeString(dataDir().resolve(".git").resolve(IGNORED_SEEN), new com.google.gson.Gson().toJson(seen));
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        ignoredCacheAt = 0;
    }

    /** The auto-committer's last commit; {@link #foldTarget} folds only into this one. */
    private static volatile ObjectId lastAutoCommit;

    /** How long after an auto-commit a related change is folded into it rather than committed alone. */
    static final long FOLD_WINDOW_MS = 90_000;

    /**
     * {@code module/name} of the resource a config path belongs to, or null above resource level.
     * A tag provider and the tag groups and definitions the gateway generates for it share it.
     */
    static String resourceKey(String path) {
        String[] p = path.split("/");
        return p.length >= 7 && p[0].equals("config") && p[1].equals("resources") ? p[3] + "/" + p[5] : null;
    }

    /**
     * HEAD when this change belongs in it: an auto-commit by the gateway, under
     * {@link #FOLD_WINDOW_MS} old, not on any remote, and the change touches a resource HEAD touched.
     * That is the gateway generating files for something it just committed (a tag provider's tag
     * groups); a pushed commit is never rewritten.
     */
    static RevCommit foldTarget(Repository repo, List<String> changed, long nowMs, String author,
                                ObjectId lastAuto)
            throws java.io.IOException {
        ObjectId head = repo.resolve(Constants.HEAD);
        if (head == null) {
            return null;
        }
        try (RevWalk walk = new RevWalk(repo)) {
            RevCommit last = walk.parseCommit(head);
            // Only the auto-committer's own last commit: an explicit one ("Git policy changed", a
            // remote save) keeps its message and stays restorable on its own.
            if (!head.equals(lastAuto) || last.getParentCount() != 1
                    || !author.equals(last.getAuthorIdent().getName())
                    || nowMs - last.getCommitTime() * 1000L > FOLD_WINDOW_MS) {
                return null;
            }
            for (org.eclipse.jgit.lib.Ref ref : repo.getRefDatabase().getRefsByPrefix(Constants.R_REMOTES)) {
                if (ref.getObjectId() != null && walk.isMergedInto(last, walk.parseCommit(ref.getObjectId()))) {
                    return null;
                }
            }
            Set<String> mine = new HashSet<>();
            for (ConfigChange c : committedChanges(repo, last)) {
                String k = resourceKey(c.path());
                if (k != null) {
                    mine.add(k);
                }
            }
            for (String path : changed) {
                String k = resourceKey(path);
                if (k != null && mine.contains(k)) {
                    return last;
                }
            }
            return null;
        }
    }

    /** What {@code commit} changed against its parent, as the page's change types. */
    static List<ConfigChange> committedChanges(Repository repo, RevCommit commit) {
        List<ConfigChange> out = new ArrayList<>();
        try (org.eclipse.jgit.lib.ObjectReader reader = repo.newObjectReader(); Git git = new Git(repo);
             RevWalk walk = new RevWalk(repo)) {
            org.eclipse.jgit.treewalk.CanonicalTreeParser oldTree = new org.eclipse.jgit.treewalk.CanonicalTreeParser();
            org.eclipse.jgit.treewalk.CanonicalTreeParser newTree = new org.eclipse.jgit.treewalk.CanonicalTreeParser();
            oldTree.reset(reader, walk.parseCommit(commit.getParent(0)).getTree());
            newTree.reset(reader, commit.getTree());
            for (var e : git.diff().setOldTree(oldTree).setNewTree(newTree).call()) {
                boolean del = e.getChangeType() == org.eclipse.jgit.diff.DiffEntry.ChangeType.DELETE;
                out.add(new ConfigChange(del ? e.getOldPath() : e.getNewPath(), del ? "DELETED"
                        : e.getChangeType() == org.eclipse.jgit.diff.DiffEntry.ChangeType.ADD ? "ADDED" : "MODIFIED"));
            }
        } catch (Exception e) {
            logger.debug("Could not list the files of the last commit", e);
        }
        return out;
    }

    /**
     * The auto-committer's commit: everything dirty, in one commit, or folded into the gateway's own
     * last unpushed commit when it is the same resource (see {@link #foldTarget}). {@code message}
     * is given every file the commit will hold.
     */
    public static boolean autoCommit(java.util.function.Function<List<ConfigChange>, String> message) {
        synchronized (DATA_DIR_LOCK) {
            if (!isInitialized() || getStatus().isEmpty()) {
                return false;
            }
            // Checked again under the lock: a branch switch (to a protected branch) or a commit hold
            // that began after the committer's own checks must not have its pending config committed.
            // Under the lock the host is not waited on; a branch not yet asked about counts as held.
            if (autoCommitHeld() || ConfigAutoCommitter.holdMs() > 0) {
                return false;
            }
            List<ConfigChange> status = getStatus();
            List<String> changed = status.stream().map(ConfigChange::path).toList();
            try (Git git = GitManager.getGit(dataDir())) {
                RevCommit fold = foldTarget(git.getRepository(), changed, System.currentTimeMillis(), gatewayAuthor(),
                        lastAutoCommit);
                List<ConfigChange> all = status;
                if (fold != null) {
                    java.util.Map<String, ConfigChange> merged = new java.util.LinkedHashMap<>();
                    committedChanges(git.getRepository(), fold).forEach(c -> merged.put(c.path(), c));
                    status.forEach(c -> merged.put(c.path(), c));
                    all = new ArrayList<>(merged.values());
                }
                var commit = commitConfig(git, changed, message.apply(all), gatewayAuthor(), GitManager.combined(),
                        fold != null);
                if (commit == null) {
                    logger.info("Config changes not committed: " + midOperation(git.getRepository()));
                    return false;
                }
                lastAutoCommit = commit.copy();
                GitEvents.fire(GitEvent.of(GitEvent.AUTOCOMMIT).config()
                        .user(gatewayAuthor()).commit(commit.getName())
                        .message((fold != null ? "Folded into " + fold.abbreviate(7).name() + " (amended, now "
                                + commit.abbreviate(7).name() + "): " : "") + message.apply(all))
                        .files(all.stream().map(ConfigChange::path).toList()).success());
            } catch (Exception e) {
                logger.error("Error committing data-dir config", e);
                GitEvents.fire(GitEvent.of(GitEvent.AUTOCOMMIT).config()
                        .user(gatewayAuthor()).files(changed).failure(GitEvents.reason(e)));
                throw new RuntimeException(e);
            }
            return true;
        }
    }

    /**
     * True while the checked-out branch is one the host will not take a direct push to
     * ({@link BranchProtection}): config changes are left pending there, for the user to carry onto
     * a branch of their own.
     */
    public static boolean autoCommitHeld() {
        return protectedReason() != null;
    }

    /** Why the checked-out branch is held, or null. */
    public static String protectedReason() {
        if (!isInitialized()) {
            return null;
        }
        try (Git git = GitManager.getGit(dataDir())) {
            return BranchProtection.why(git.getRepository().getBranch());
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Auto-commit path ({@link ConfigAutoCommitter}): commit all dirty config authored as the
     * gateway (its system name), or no-op on a clean tree (avoids empty commits when a change
     * batch was already covered, e.g. the scan after a restore). Committing does not change
     * on-disk config, so the running gateway is already consistent — no {@code requestScan()}
     * here. Returns whether a commit was made. On a branch the host protects nothing is committed
     * (the changes stay pending for the user to carry to another branch); {@link #commitAll} is
     * for the operations that must commit regardless.
     */
    public static boolean commitAllIfDirty(String message) {
        return !autoCommitHeld() && commitAll(message);
    }

    /** As {@link #commitAllIfDirty}, but also on a protected branch: an explicit join or layout switch. */
    public static boolean commitAll(String message) {
        synchronized (DATA_DIR_LOCK) {
            if (!isInitialized() || getStatus().isEmpty()) {
                return false;
            }
            List<String> changed = getStatus().stream().map(ConfigChange::path).toList();
            try (Git git = GitManager.getGit(dataDir())) {
                var commit = commitConfig(git, changed, message, gatewayAuthor(), GitManager.combined());
                if (commit == null) {
                    // Left for the auto-committer's retry, or the next change, once the operation ends.
                    logger.info("Config changes not committed: " + midOperation(git.getRepository()));
                    return false;
                }
                GitEvents.fire(GitEvent.of(GitEvent.AUTOCOMMIT).config()
                        .user(gatewayAuthor()).commit(commit.getName())
                        .message(message).files(changed).success());
            } catch (Exception e) {
                logger.error("Error committing data-dir config", e);
                GitEvents.fire(GitEvent.of(GitEvent.AUTOCOMMIT).config()
                        .user(gatewayAuthor()).files(changed).failure(GitEvents.reason(e)));
                throw new RuntimeException(e);
            }
            return true;
        }
    }

    /**
     * Why the gateway repository cannot take a commit of its own now, or null when it can. A
     * Designer's pull that stopped on conflicts (Combined) leaves MERGE_HEAD here: a config commit
     * would complete that merge as the gateway's, recording the remote as merged while dropping
     * its changes.
     */
    public static String midOperation(Repository r) {
        org.eclipse.jgit.lib.RepositoryState state = r.getRepositoryState();
        return switch (state) {
            case SAFE, BARE -> null;
            case MERGING, MERGING_RESOLVED -> "a merge is in progress in the gateway repository (a pull stopped"
                    + " on conflicts). Resolve it on the Changes tab or in the Designer, or abort"
                    + " the merge, first.";
            default -> "the gateway repository is in the middle of an operation (" + state.getDescription()
                    + "). Finish or abort it first.";
        };
    }

    /** {@link #midOperation} for the page's status, or null; never throws. */
    public static String midOperationNow() {
        if (!isInitialized()) {
            return null;
        }
        try (Git git = GitManager.getGit(dataDir())) {
            return midOperation(git.getRepository());
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * The page header's Abort for a merge left open in the gateway repository — a Designer closed
     * while its pull was in conflict. As {@code POST /merge-abort}: the policy's Reset and undo, a
     * backup ref and the files put back ({@link PageMerge#abort}), a {@code git merge abort} audit
     * row; then config and projects reload from disk.
     *
     * @return the files put back and the backup ref
     */
    public static PageMerge.Aborted abortOpenMerge(String who) {
        PolicyGate.check(PolicyGate.Action.RESET_UNDO);
        PageMerge.Aborted a;
        synchronized (DATA_DIR_LOCK) {
            ConfigAutoCommitter.hold(30_000);
            try (Git git = GitManager.getGit(dataDir())) {
                org.eclipse.jgit.lib.RepositoryState state = git.getRepository().getRepositoryState();
                if (state != org.eclipse.jgit.lib.RepositoryState.MERGING
                        && state != org.eclipse.jgit.lib.RepositoryState.MERGING_RESOLVED) {
                    throw new RuntimeException("No merge is in progress in the gateway repository.");
                }
                a = PageMerge.abort(git, who);
                GitAudit.record(GitAudit.MERGE_ABORT, who, null, git.getRepository().getBranch(),
                        git.getRepository().resolve(Constants.HEAD).name(), "aborted the merge, "
                                + a.changed().size() + " file(s) put back; backup " + a.backup() + "; from the page header");
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException(e.getMessage() == null ? e.toString() : e.getMessage(), e);
            } finally {
                ConfigAutoCommitter.hold(6_000);
            }
            applyConfigToRunningGateway();
            if (GitManager.combined()) {
                applyProjects(null);
            }
        }
        return a;
    }

    /** Throws when {@link #midOperation} has a reason; for actions a person asked for. */
    public static void refuseMidOperation() {
        try (Git git = GitManager.getGit(dataDir())) {
            String why = midOperation(git.getRepository());
            if (why != null) {
                throw new IllegalStateException("Refused: " + why);
            }
        }
    }

    /**
     * Stages and commits config's changes; null, with nothing staged, while the repository is
     * mid-merge, revert or cherry-pick (see {@link #midOperation}).
     */
    static org.eclipse.jgit.revwalk.RevCommit commitConfig(Git git, List<String> changed, String message,
                                                         String author, boolean combined) throws Exception {
        return commitConfig(git, changed, message, author, combined, false);
    }

    /** {@code amend}: replaces HEAD (see {@link #foldTarget}), keeping its author. */
    static org.eclipse.jgit.revwalk.RevCommit commitConfig(Git git, List<String> changed, String message,
                                                         String author, boolean combined, boolean amend)
            throws Exception {
        if (midOperation(git.getRepository()) != null) {
            return null;
        }
        CommitCommand cc = git.commit().setMessage(PolicyGate.trailer(message)).setAuthor(author, "")
                .setAmend(amend);
        Set<String> conflicting = git.status().call().getConflicting();
        if (combined) {
            // The same repository holds every project; stage exactly the config changes,
            // so a Designer's uncommitted work is never swept into an auto-commit. A staged
            // project file that is not a removal (a Git ignore exclusion's rm --cached) is
            // unstaged rather than committed. Not `commit --only`: that takes each path's
            // working-tree file, which would put an excluded file straight back.
            ProjectScope.stage(git, changed.stream().filter(p -> !conflicting.contains(p)).toList());
            Status staged = git.status().call();
            for (Set<String> set : List.of(staged.getAdded(), staged.getChanged())) {
                for (String path : set) {
                    if (path.equals("projects") || path.startsWith("projects/")) {
                        git.reset().addPath(path).call();
                    }
                }
            }
        } else {
            if (!conflicting.isEmpty()) {
                return null;
            }
            stageScope(git, false);
            stageScope(git, true);
        }
        return cc.call();
    }

    /** Paginated commit history for the config repo. */
    public static List<String[]> history(int skip, int limit) {
        return GitManager.getCommitLog(dataDir(), skip, limit);
    }

    /** Files changed in a commit, as {@code "CHANGE_TYPE:path"}. */
    public static List<String> commitFiles(String commitHash) {
        return GitManager.getCommitFileList(dataDir(), commitHash);
    }

    /**
     * {@code [oldContent, newContent]} for a file (JSON-normalized): at a commit when
     * {@code commitHash} is given, otherwise HEAD vs working tree (uncommitted changes).
     */
    public static List<String> fileDiff(String commitHash, String filePath) {
        if (commitHash == null || commitHash.isBlank()) {
            // The working tree holds far more than the repository: only a file it versions, or
            // one .gitignore lets it version, is read.
            String path = SafePaths.repoPath(filePath);
            try (Git git = GitManager.getGit(dataDir())) {
                boolean tracked = isTracked(git.getRepository(), path, false);
                if (IgnoreRules.denied(path) || !tracked && decide(ignoreRules(), path, false).excluded()) {
                    throw new IllegalArgumentException(path + " is not versioned (.gitignore excludes it).");
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
            return GitManager.getWorkingTreeDiffContent(dataDir(), path);
        }
        // History holds what was once versioned, which a later .gitignore cannot take back; the
        // never-versioned paths stay unreadable here too.
        String path = SafePaths.repoPath(filePath);
        if (IgnoreRules.denied(path)) {
            throw new IllegalArgumentException(path + " is never shown (keys, certificates, local config).");
        }
        return GitManager.getCommitFileDiffContent(dataDir(), commitHash, path);
    }

    // ----- Remote (manual push only — never pushed automatically) -----

    private static final String ORIGIN = "origin";

    /** Last manual push outcome for the page's status line (in-memory; resets on restart). */
    private static volatile long lastPushTime;
    private static volatile String lastPushError;

    public static long getLastPushTime() {
        return lastPushTime;
    }

    public static String getLastPushError() {
        return lastPushError;
    }

    /** Save (create or update) the config remote: persist the record and sync origin in .git/config. */
    public static void saveRemote(String uri, String branch, long sshKeyId, long httpsCredentialId) {
        if (uri == null || uri.isBlank()) {
            throw new RuntimeException("Remote URI cannot be empty.");
        }
        if (branch == null || branch.isBlank()) {
            throw new RuntimeException("Branch cannot be empty.");
        }
        synchronized (DATA_DIR_LOCK) {
            GitConfigRemoteRecord record = GitConfigRemoteRecord.get();
            if (record == null) {
                record = new GitConfigRemoteRecord();
            } else if (isInitialized()) {
                try (Git git = GitManager.getGit(dataDir())) {
                    OriginSync.rememberIfUnset(git, record.getBranch());
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }
            record.setUri(uri.trim());
            record.setBranch(branch.trim());
            record.setSshKeyId(sshKeyId);
            record.setHttpsCredentialId(httpsCredentialId);
            record.save();
            // Origin follows the EFFECTIVE record, which is not the one just saved when it went
            // to core under an active mode's override.
            if (!isInitialized()) {
                return;
            }
            try (Git git = GitManager.getGit(dataDir())) {
                GitConfigRemoteRecord effective = ModeStore.effective(GitConfigRemoteRecord::get);
                if (effective != null) {
                    syncOrigin(git, effective);
                }
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
    }

    /**
     * A fetch of one followed branch, with a branch deleted on the remote (usually merged) said
     * plainly rather than as JGit's "Remote does not have refs/heads/x available for fetch".
     */
    private static org.eclipse.jgit.transport.FetchResult fetchBranch(FetchCommand fetch, String branch)
            throws Exception {
        try {
            return fetch.call();
        } catch (org.eclipse.jgit.api.errors.GitAPIException e) {
            String m = String.valueOf(e.getMessage()) + " " + String.valueOf(e.getCause());
            if (m.contains("does not have") || m.contains("not advertise")) {
                throw new RuntimeException(PullGuard.missingBranch(branch, ORIGIN) + PullGuard.DETAILS + e, e);
            }
            throw PullGuard.error(e);
        }
    }

    /** The remote branch's tip after fetching it, or null when the remote does not have it. */
    private static ObjectId fetchTipOrNull(Git git, GitConfigRemoteRecord remote, String branch) throws Exception {
        FetchCommand fetch = git.fetch().setRemote(ORIGIN)
                .setRefSpecs(new RefSpec("+refs/heads/" + branch + ":" + trackingRef(branch)));
        authOrigin(git, fetch, remote);
        try {
            fetch.call();
        } catch (org.eclipse.jgit.api.errors.GitAPIException e) {
            String m = String.valueOf(e.getMessage()) + " " + String.valueOf(e.getCause());
            if (m.contains("does not have") || m.contains("not advertise")) {
                return null;
            }
            throw PullGuard.error(e);
        }
        return git.getRepository().resolve(trackingRef(branch));
    }

    /** Origin from the effective record; see {@link OriginSync}. */
    static void syncOrigin(Git git, GitConfigRemoteRecord remote) throws IOException {
        OriginSync.apply(git, remote.getUri(), remote.getBranch());
    }

    /** {@link #syncOrigin} from outside, after the effective record changed (a reset to core). */
    public static void resyncOrigin() {
        GitConfigRemoteRecord remote = ModeStore.effective(GitConfigRemoteRecord::get);
        if (remote == null) {
            return;
        }
        synchronized (DATA_DIR_LOCK) {
            // Checked under the lock: a Delete versioning that ran while this waited for it has
            // removed .git, and writing origin then would make a .git holding only a config file,
            // which reads as initialised with no commits.
            if (!isInitialized()) {
                return;
            }
            try (Git git = GitManager.getGit(dataDir())) {
                syncOrigin(git, remote);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }
    }

    /** Origin set from the record, then the record's credential — never one without the other. */
    private static void authOrigin(Git git, org.eclipse.jgit.api.TransportCommand<?, ?> cmd,
                                   GitConfigRemoteRecord remote) throws Exception {
        syncOrigin(git, remote);
        GitManager.setAuthenticationFromIds(cmd, remote.getUri(), remote.getSshKeyId(), remote.getHttpsCredentialId());
    }

    public static void removeRemote() {
        synchronized (DATA_DIR_LOCK) {
            // With no repository (a remote kept by Delete versioning) there is no origin to drop,
            // and removing it would write a .git/config that makes one.
            if (isInitialized()) {
                try (Git git = GitManager.getGit(dataDir())) {
                    git.remoteRemove().setRemoteName(ORIGIN).call();
                } catch (Exception e) {
                    logger.warn("Could not remove origin from the config repo", e);
                }
            }
            GitConfigRemoteRecord record = GitConfigRemoteRecord.get();
            if (record != null) {
                record.delete();
            }
            lastPushTime = 0;
            lastPushError = null;
        }
    }

    /**
     * Completely remove config versioning: delete {@code <dataDir>/.git} (all history), the
     * {@code .gitignore}, and the remote record. **Credential records are kept** (they are shared
     * with the Designer per-project repos). Afterward {@link #isInitialized()} is false, so the
     * page reverts to the Initialize screen. Opens no JGit handle (so the working tree isn't
     * locked during the recursive delete).
     */
    /**
     * Deletes the gateway repository and its {@code .gitignore}. The saved remote and its credential
     * link stay unless {@code removeRemote}, so initialising again (or Update from remote) reconnects.
     */
    public static void deleteRepo(boolean removeRemote) {
        FETCHES.writeLock().lock();
        try {
            deleteRepoLocked(removeRemote);
        } finally {
            FETCHES.writeLock().unlock();
        }
    }

    private static void deleteRepoLocked(boolean removeRemote) {
        synchronized (DATA_DIR_LOCK) {
            if (!isInitialized()) {
                throw new RuntimeException("Config versioning is not initialized.");
            }
            if (GitManager.combined()) {
                throw new RuntimeException("This repository holds every project too (Combined layout)."
                        + " Switch the layout back to Separate first, then delete versioning.");
            }
            try {
                GitConfigRemoteRecord record = removeRemote ? GitConfigRemoteRecord.get() : null;
                if (record != null) {
                    record.delete();
                }
                deleteRecursively(dataDir().resolve(".git"));
                Files.deleteIfExists(dataDir().resolve(".gitignore"));
                lastPushTime = 0;
                lastPushError = null;
            } catch (Exception e) {
                logger.error("Failed to remove config versioning", e);
                throw new RuntimeException(e);
            }
        }
    }

    /** Recursively delete a path (depth-first), tolerating a missing root. */
    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var walk = Files.walk(root)) {
            walk.sorted(java.util.Comparator.reverseOrder())
                    .forEach(p -> {
                        try {
                            Files.delete(p);
                        } catch (IOException e) {
                            throw new RuntimeException("Could not delete " + p, e);
                        }
                    });
        }
    }

    /**
     * The remote branch the checked-out branch pushes to ({@link ProjectScope#pushTarget}): its
     * upstream, else the configured branch for the repository's home branch, else the same name.
     * Falls back to the configured branch when HEAD is detached, for the status line only.
     */
    public static String pushBranch(Repository repo, GitConfigRemoteRecord remote) {
        try {
            return ProjectScope.pushTarget(repo, ORIGIN, remote.getBranch());
        } catch (Exception e) {
            return remote.getBranch();
        }
    }

    /** {@code [checked-out branch, remote branch]} a push would use now; for the page's labels. */
    public static String[] pushTargetNow(GitConfigRemoteRecord remote) {
        if (!isInitialized()) {
            return new String[] {"", remote.getBranch()};
        }
        synchronized (DATA_DIR_LOCK) {
            try (Git git = GitManager.getGit(dataDir())) {
                return new String[] {git.getRepository().getBranch(), pushBranch(git.getRepository(), remote)};
            } catch (Exception e) {
                return new String[] {"", remote.getBranch()};
            }
        }
    }

    /**
     * Manual push of the checked-out branch: to its upstream, or — the first time — to the
     * configured branch (home branch) or the same name, recorded as its upstream. Never another
     * branch onto the configured one: in the Combined layout a Designer can check one out.
     *
     * With it go the tags on the pushed commits that the remote does not have ({@link TagPush}).
     */
    public static Pushed push() {
        PolicyGate.check(PolicyGate.Action.PUSH);
        GitConfigRemoteRecord remote = GitConfigRemoteRecord.get();
        if (remote == null) {
            throw new RuntimeException("No remote configured.");
        }
        Pushed target = new Pushed("", remote.getBranch(), List.of());
        try {
            // A change inside the auto-commit's quiet period is not a commit yet, and a push now
            // would report "up to date" while it waits.
            commitAllIfDirty("Config changes before remote sync");
            target = doPush(remote);
            GitEvents.fire(GitEvent.of(GitEvent.PUSH).config()
                    .user(gatewayAuthor()).branch(target.to()).remote(remote.getUri())
                    .message("Pushed " + target.from() + " to " + target.to()
                            + (target.tags().isEmpty() ? "" : " with tags " + String.join(", ", target.tags())))
                    .success());
            return target;
        } catch (RuntimeException e) {
            GitEvents.fire(GitEvent.of(GitEvent.PUSH).config()
                    .user(gatewayAuthor()).branch(target.to()).remote(remote.getUri())
                    .failure(GitEvents.reason(e)));
            throw e;
        }
    }

    /** What a push sent: the local branch, the remote branch, and the tags that went with it. */
    public record Pushed(String from, String to, List<String> tags) {
    }

    /** One push at a time, so an earlier one never moves the tracking ref back; taken before {@link #DATA_DIR_LOCK}. */
    private static final Object PUSH_LOCK = new Object();

    /**
     * The network runs outside {@link #DATA_DIR_LOCK}: a slow or unreachable remote (each step waits up
     * to a minute) must not hold up auto-commits, commits and every Designer in Combined. What is sent
     * is the commit HEAD was at when the push began; one made meanwhile goes with the next push.
     */
    private static Pushed doPush(GitConfigRemoteRecord remote) {
        synchronized (PUSH_LOCK) {
            try {
                String local;
                String target;
                ObjectId head;
                synchronized (DATA_DIR_LOCK) {
                    try (Git git = GitManager.getGit(dataDir())) {
                        local = git.getRepository().getBranch();
                        target = ProjectScope.pushTarget(git.getRepository(), ORIGIN, remote.getBranch());
                        head = git.getRepository().resolve(Constants.HEAD);
                    }
                    // The auto-commit would fold a change into this commit while it is on its way out,
                    // and the branch would then have parted from the remote's.
                    lastAutoCommit = null;
                }
                List<String> tags = outsideLock(git -> send(git, remote, head, target));
                BranchProtection.pushed(target);
                synchronized (DATA_DIR_LOCK) {
                    // Delete versioning may have run since, and a write now would make a .git again.
                    requireInitialised();
                    try (Git git = GitManager.getGit(dataDir())) {
                        // Advance the local remote-tracking ref so the history can mark which commits are
                        // on the remote (our refspec doesn't update it automatically).
                        Repository repo = git.getRepository();
                        if (head != null) {
                            RefUpdate ru = repo.updateRef(trackingRef(target));
                            ru.setNewObjectId(head);
                            ru.setForceUpdate(true);
                            ru.update();
                        }
                        // setUpstream is the checked-out branch's: not another one's, switched to meanwhile.
                        if (local.equals(repo.getBranch())) {
                            ProjectScope.setUpstream(repo, ORIGIN, target);
                        }
                    }
                }
                lastPushTime = System.currentTimeMillis();
                lastPushError = null;
                return new Pushed(local, target, tags);
            } catch (PolicyGate.Refused | Refusal e) {
                lastPushTime = System.currentTimeMillis();
                lastPushError = e.getMessage();
                throw e;
            } catch (Exception e) {
                String friendly = friendlyPushError(e);
                lastPushTime = System.currentTimeMillis();
                lastPushError = friendly;
                logger.error("Push of the config repo failed", e);
                throw new RuntimeException(friendly, e);
            }
        }
    }

    /** The push itself: {@code head} to {@code target} with its tags, once checked against the remote. */
    private static List<String> send(Git git, GitConfigRemoteRecord remote, ObjectId head, String target)
            throws Exception {
        // Never push over a branch laid out another way or with unrelated history.
        String layout = LayoutCheck.problem(git.getRepository(), fetchTipOrNull(git, remote, target),
                head, ORIGIN + "/" + target, GitManager.combined());
        if (layout != null) {
            throw new RuntimeException(layout);
        }
        LsRemoteCommand ls = git.lsRemote().setRemote(ORIGIN).setTags(true);
        authOrigin(git, ls, remote);
        TagPush.Plan tags = TagPush.plan(git.getRepository(), head,
                TagPush.remoteTags(ls.call()));
        if (!tags.conflicts().isEmpty()) {
            throw new Refusal(TagPush.refusal(tags.conflicts(), ORIGIN));
        }
        List<RefSpec> specs = new ArrayList<>();
        specs.add(new RefSpec(head.name() + ":refs/heads/" + target));
        specs.addAll(TagPush.specs(tags.send()));
        PushCommand push = git.push()
                .setRemote(ORIGIN)
                .setRefSpecs(specs)
                .setRefLeaseSpecs(TagPush.leases(tags.send()));
        authOrigin(git, push, remote);
        for (PushResult result : push.call()) {
            for (RemoteRefUpdate update : result.getRemoteUpdates()) {
                RemoteRefUpdate.Status st = update.getStatus();
                if (update.getRemoteName().startsWith(Constants.R_TAGS)
                        && st != RemoteRefUpdate.Status.OK && st != RemoteRefUpdate.Status.UP_TO_DATE) {
                    throw new Refusal(TagPush.refusal(
                            List.of(Repository.shortenRefName(update.getRemoteName())), ORIGIN));
                }
                if (st != RemoteRefUpdate.Status.OK
                        && st != RemoteRefUpdate.Status.UP_TO_DATE) {
                    BranchProtection.pushRefused(target, update.getMessage() + " " + result.getMessages());
                    if (st == RemoteRefUpdate.Status.REJECTED_NONFASTFORWARD) {
                        throw new RuntimeException("Push rejected: the remote branch '"
                                + target + "' has commits this gateway doesn't "
                                + "have (non-fast-forward). Reconcile them before pushing — "
                                + "bring the remote's commits into this gateway, or reset the "
                                + "remote branch if its history isn't needed (e.g. it was "
                                + "seeded with a README).");
                    }
                    throw new RuntimeException("Push rejected: " + st
                            + (update.getMessage() != null ? " — " + update.getMessage() : ""));
                }
            }
        }
        return tags.send();
    }

    /** Map a raw push failure (transport/auth/JGit) to a concise, user-facing message. */
    private static String friendlyPushError(Exception e) {
        String raw = e.getMessage() == null ? e.toString() : e.getMessage();
        // Already-friendly messages we threw ourselves (e.g. the non-fast-forward explanation).
        if (raw.startsWith("Push rejected:")) {
            return raw;
        }
        String low = raw.toLowerCase();
        // Authorization: authenticated OK, but this credential can't push (read-only / no write
        // scope). JGit surfaces the refused receive-pack service, usually an HTTP 403.
        if (low.contains("receive-pack") || low.contains("not permitted")
                || low.contains(" 403") || low.contains("forbidden")
                || low.contains("permission denied") || low.contains("write access")) {
            return "Push denied: the credential can read this repository but isn't allowed to push "
                    + "to it. Grant it write access, or use a token/key with write (push) permission.";
        }
        // Authentication: the gateway couldn't sign in at all — wrong or expired credential.
        if (low.contains("not authorized") || low.contains("authentication")
                || low.contains("auth fail") || low.contains(" 401")
                || low.contains("invalid username") || low.contains("invalid credential")) {
            return "Authentication failed: the gateway couldn't sign in to the remote. Check the "
                    + "remote's credential — the token, password or SSH key may be wrong or expired.";
        }
        if (low.contains("unable to access") || low.contains("cannot open")
                || low.contains("unknownhost") || low.contains("unknown host")
                || low.contains("connection") || low.contains("timed out")
                || low.contains("not found") || low.contains("could not read")) {
            return "Could not reach the remote repository. Check the URL and that the gateway has "
                    + "network access to it.";
        }
        return "Push failed: " + raw;
    }

    /** What the interactive Fetch asks for: every remote branch. */
    static final String FETCH_ALL = "+refs/heads/*:refs/remotes/" + ORIGIN + "/*";

    private static String trackingRef(String branch) {
        return "refs/remotes/" + ORIGIN + "/" + branch;
    }

    /**
     * Ref pointers for the history: {@code [localHeadHash, remoteHeadHash]} (full hashes). The
     * remote head is the local remote-tracking ref that {@link #push()} advances; it is {@code ""}
     * when no remote is configured or nothing has been pushed. These mark just the two tip commits
     * (like git's branch pointers), not every commit.
     */
    public static String[] pointerHashes() {
        String local = "";
        String remote = "";
        if (!isInitialized()) {
            return new String[]{local, remote};
        }
        synchronized (DATA_DIR_LOCK) {
            try (Git git = GitManager.getGit(dataDir())) {
                Repository repo = git.getRepository();
                ObjectId head = repo.resolve("HEAD");
                if (head != null) {
                    local = head.getName();
                }
                GitConfigRemoteRecord r = GitConfigRemoteRecord.get();
                if (r != null) {
                    ObjectId trackingId = repo.resolve(trackingRef(pushBranch(repo, r)));
                    if (trackingId != null) {
                        remote = trackingId.getName();
                    }
                }
            } catch (Exception e) {
                logger.warn("Could not resolve config repo ref pointers", e);
            }
        }
        return new String[]{local, remote};
    }

    /**
     * What a Fetch found: {@code goneBranch} is the branch Pull and Push use when the remote no
     * longer has it (usually merged and deleted there; informational, not a failure), and
     * {@code pruned} the local branches removed because they were gone and merged.
     */
    public record FetchOutcome(String goneBranch, List<String> pruned) {}

    /**
     * Fetches every remote branch, so ahead/behind and {@link #relation} for the branch Remote sync
     * pushes to are current and a branch made on the remote can be switched to. With the
     * prune setting on, also deletes local branches that are gone from the remote and already in its
     * default branch. Changes nothing in the working tree.
     */
    public static FetchOutcome fetchConfig() {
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
        // The network part runs outside the lock (it only moves remote-tracking refs), so a slow or
        // unreachable remote does not hold up auto-commits, the page and every Designer in Combined.
        org.eclipse.jgit.transport.FetchResult fetched = outsideLock(git -> {
            // Every branch, so one created on the remote shows in Branches; pruning drops deleted ones.
            FetchCommand fetch = git.fetch().setRemote(ORIGIN).setRemoveDeletedRefs(true)
                    .setRefSpecs(new RefSpec(FETCH_ALL));
            authOrigin(git, fetch, remote);
            return fetchBranch(fetch, branch);
        });
        synchronized (DATA_DIR_LOCK) {
            // Delete versioning may have run since the fetch, and a write now would make a .git again.
            requireInitialised();
            try (Git git = GitManager.getGit(dataDir())) {
                setRemoteHead(git.getRepository(), fetched);
                String gone = git.getRepository().resolve(trackingRef(branch)) == null ? branch : null;
                return new FetchOutcome(gone, ConfigSync.pruneMergedOnFetch() ? pruneGoneMerged(git) : List.of());
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException(e.getMessage() == null ? e.toString() : e.getMessage(), e);
            }
        }
    }

    /**
     * Records the remote's default branch in the repository config, so nothing has to assume it is
     * called main. The remote's HEAD names it when it says so; otherwise the branch at the same
     * commit (main or master first). Left as it was when the remote shows neither.
     */
    static void setRemoteHead(Repository repo, org.eclipse.jgit.transport.FetchResult fr) {
        try {
            Ref head = fr.getAdvertisedRef(Constants.HEAD);
            if (head == null) {
                return;
            }
            String target = null;
            if (head.isSymbolic()) {
                target = head.getTarget().getName();
            } else if (head.getObjectId() != null) {
                for (Ref r : fr.getAdvertisedRefs()) {
                    if (r.getName().startsWith(Constants.R_HEADS) && head.getObjectId().equals(r.getObjectId())
                            && (target == null || r.getName().equals(Constants.R_HEADS + "main")
                                    || (r.getName().equals(Constants.R_HEADS + "master")
                                            && !target.equals(Constants.R_HEADS + "main")))) {
                        target = r.getName();
                    }
                }
            }
            if (target == null || !target.startsWith(Constants.R_HEADS) || repo.exactRef(
                    Constants.R_REMOTES + ORIGIN + "/" + Repository.shortenRefName(target)) == null) {
                return;
            }
            // In the config, not as a symbolic origin/HEAD: that ref makes a later prune of the branch it
            // names fail ("Could not delete refs/remotes/origin/main").
            org.eclipse.jgit.lib.StoredConfig cfg = repo.getConfig();
            cfg.setString("gitmodule", "remote", "defaultBranch", Repository.shortenRefName(target));
            cfg.save();
        } catch (Exception e) {
            logger.debug("Could not record the remote's default branch", e);
        }
    }

    /** Branches the gateway delivery follows must stay; the checked-out one is protected by the delete itself. */
    private static java.util.Map<String, String> deliveryGuard() {
        ConfigSync.Settings gw = ConfigSync.get();
        return !ConfigSync.MODE_OFF.equals(gw.mode()) && !gw.branch().isBlank()
                ? java.util.Map.of(gw.branch(), "delivery") : java.util.Map.of();
    }

    /** Safe-deletes every local branch whose remote copy is gone and whose tip is in the remote default. */
    static List<String> pruneGoneMerged(Git git) throws Exception {
        List<String> out = new ArrayList<>();
        for (BranchHygiene.Info i : BranchHygiene.classify(git, deliveryGuard())) {
            if (i.gone() && i.protectedReason() == null
                    && BranchHygiene.mergedIntoDefault(git.getRepository(), i.name()) != null
                    && BranchHygiene.delete(git, i.name(), false, deliveryGuard()).ok()) {
                out.add(i.name());
            }
        }
        return out;
    }

    /**
     * Update from's merge ({@link GitManager#mergeInTree}): fast-forward when it can, a conflict
     * undone under the tree lock. Its own method so a test can hand it a {@code Git} that records
     * where status runs.
     */
    static org.eclipse.jgit.api.MergeResult updateFromMerge(Git git, ObjectId tip, String message) throws Exception {
        return GitManager.mergeInTree(git, tip, org.eclipse.jgit.api.MergeCommand.FastForwardMode.FF, message,
                false, null);
    }

    /** What "Update from <branch>" did: kind is up-to-date, fast-forward, merge or conflict. */
    public record UpdateResult(String kind, String commit, List<String> files, String message) {}

    /**
     * Merges {@code origin/<source>} into the checked-out branch of the gateway repository (the
     * "Update from main" a pull request needs when its base moved on): fetches that one branch, then
     * fast-forwards or makes a merge commit. Refuses while anything is uncommitted or a merge is
     * open. A conflict is undone and reported with the files, never left half-merged.
     */
    public static UpdateResult updateFromBranch(String source) {
        GitConfigRemoteRecord remote = GitConfigRemoteRecord.get();
        if (remote == null) {
            throw new RuntimeException("No remote configured.");
        }
        PolicyGate.checkDelivery("pull");
        if (source == null || source.isBlank() || !Repository.isValidRefName(Constants.R_HEADS + source.trim())) {
            throw new RuntimeException("Pick a branch to update from.");
        }
        String src = source.trim();
        outsideLock(git -> {
            FetchCommand fetch = git.fetch().setRemote(ORIGIN).setRemoveDeletedRefs(true)
                    .setRefSpecs(new RefSpec("+refs/heads/" + src + ":" + trackingRef(src)));
            authOrigin(git, fetch, remote);
            return fetchBranch(fetch, src);
        });
        synchronized (DATA_DIR_LOCK) {
            // Delete versioning may have run since the fetch, and a write now would make a .git again.
            requireInitialised();
            try (Git git = GitManager.getGit(dataDir())) {
                Repository repo = git.getRepository();
                String busy = midOperation(repo);
                if (busy != null) {
                    throw new RuntimeException("Refused: " + busy);
                }
                String current = repo.getBranch();
                if (repo.getFullBranch() == null || !repo.getFullBranch().startsWith(Constants.R_HEADS)) {
                    throw new RuntimeException("HEAD is not on a branch; switch to a branch first.");
                }
                ObjectId tip = repo.resolve(trackingRef(src));
                if (tip == null) {
                    throw new RuntimeException("'" + src + "' is not on " + ORIGIN + ".");
                }
                Status status = git.status().call();
                Set<String> edits = IgnitionReformat.realChanges(repo, status);
                if (!edits.isEmpty()) {
                    throw new RuntimeException("Refused: " + edits.size() + " uncommitted change(s) ("
                            + String.join(", ", edits.stream().sorted().limit(10).toList())
                            + (edits.size() > 10 ? ", …" : "") + "). Commit them first.");
                }
                Set<String> reformatted = IgnitionReformat.reformatted(repo, status);
                if (!reformatted.isEmpty()) {
                    git.checkout().addPaths(new ArrayList<>(reformatted)).call();
                }
                ObjectId before = repo.resolve(Constants.HEAD);
                String layout = LayoutCheck.problem(repo, tip, before, ORIGIN + "/" + src, GitManager.combined());
                if (layout != null) {
                    throw new RuntimeException(layout);
                }
                String label = ORIGIN + "/" + src + " into " + current;
                try (RevWalk walk = new RevWalk(repo)) {
                    if (walk.isMergedInto(walk.parseCommit(tip), walk.parseCommit(before))) {
                        return new UpdateResult("up-to-date", "", List.of(), current + " already has " + ORIGIN + "/" + src + ".");
                    }
                    boolean ff = walk.isMergedInto(walk.parseCommit(before), walk.parseCommit(tip));
                    ConfigAutoCommitter.hold(30_000);
                    try {
                        var merge = updateFromMerge(git, tip,
                                PolicyGate.trailer("Merge " + ORIGIN + "/" + src + " into " + current));
                        if (merge.getMergeStatus() == org.eclipse.jgit.api.MergeResult.MergeStatus.CONFLICTING) {
                            List<String> conflicts = new ArrayList<>(merge.getConflicts().keySet());
                            java.util.Collections.sort(conflicts);
                            return new UpdateResult("conflict", "", conflicts, "Merging " + label
                                    + " conflicts in " + conflicts.size() + " file(s); nothing was changed."
                                    + " Resolve it in the Designer, or use GitHub's Update branch.");
                        }
                        if (!merge.getMergeStatus().isSuccessful()) {
                            throw new RuntimeException("Merge " + label + " failed: " + merge.getMergeStatus()
                                    + "; nothing was changed.");
                        }
                        ObjectId after = repo.resolve(Constants.HEAD);
                        List<String> files = changedBetween(repo, before, after);
                        applyConfigToRunningGateway();
                        applyProjects(files);
                        return new UpdateResult(ff ? "fast-forward" : "merge", after.getName(), files,
                                (ff ? "Fast-forwarded " : "Merged ") + label + " (" + files.size() + " changed file(s)).");
                    } finally {
                        ConfigAutoCommitter.hold(6_000);
                    }
                }
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                logger.error("Update from branch failed", e);
                throw new RuntimeException(e.getMessage() == null ? e.toString() : e.getMessage(), e);
            }
        }
    }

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
        return pullFromBranch(branch, false, keepConflicts);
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
        synchronized (DATA_DIR_LOCK) {
            if (!isInitialized()) {
                throw new RuntimeException("Config versioning is not initialised.");
            }
            refuseMidOperation();
            ConfigAutoCommitter.hold(30_000);
            try (Git git = GitManager.getGit(dataDir())) {
                commitAll("Config changes before joining the remote history");
                Repository repo = git.getRepository();
                String branch = pushBranch(repo, remote);
                FetchCommand fetch = git.fetch().setRemote(ORIGIN).setRemoveDeletedRefs(true)
                        .setRefSpecs(new RefSpec("+refs/heads/" + branch + ":" + trackingRef(branch)));
                authOrigin(git, fetch, remote);
                fetchBranch(fetch, branch);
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
    private static Repository noRedirects() {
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
        synchronized (DATA_DIR_LOCK) {
            boolean fresh = !isInitialized();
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
                    if (!fresh) {
                        refuseUncommittedForReset(git);
                    }

                    FetchCommand fetch = git.fetch().setRemote(ORIGIN).setRemoveDeletedRefs(true)
                            .setRefSpecs(new RefSpec("+refs/heads/" + branch + ":" + trackingRef(branch)));
                    authOrigin(git, fetch, remote);
                    fetchBranch(fetch, branch);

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
    private record KeptPreview(String who, MatchPreview preview, long at) {}

    /** The lists shown and not yet confirmed; one expires after 10 minutes unconfirmed. */
    private static final Map<String, KeptPreview> PREVIEWS = new ConcurrentHashMap<>();
    static final long PREVIEW_TTL_MS = 10 * 60 * 1000L;

    private static String previewKey(String who) {
        return who == null ? "" : who;
    }

    /** The uncommitted changes a hard reset would take, sorted (not Ignition's own reformatting). */
    private static List<String> uncommittedFiles(Repository repo, Git git) throws Exception {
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
     * Combined layout: commit one project's folder exactly as it is on disk (a runner release
     * replaced it, or the project was deleted). Nothing outside {@code projects/<name>/}.
     *
     * @return the short hash, or "" when there was nothing to commit
     */
    public static String commitProjectFolder(String project, String message) {
        synchronized (DATA_DIR_LOCK) {
            RepoLocator.Repo repo = GitManager.repoFor(project);
            try (Git git = GitManager.getGit(repo.root())) {
                RevCommit c = ProjectScope.commitAll(git, repo, message, gatewayAuthor());
                return c == null ? "" : c.abbreviate(7).name();
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
    }

    /**
     * Combined layout: projects tracked in the gateway repository whose folder has gone, so their
     * removal is recorded. The Designer's commits are limited to its own project and config's
     * auto-commit leaves {@code projects/} alone, so nothing else would ever commit it.
     */
    public static List<String> trackedProjects() {
        java.util.Set<String> out = new java.util.TreeSet<>();
        if (!isInitialized() || !GitManager.combined()) {
            return List.of();
        }
        synchronized (DATA_DIR_LOCK) {
            try (Git git = GitManager.getGit(dataDir())) {
                DirCache cache = git.getRepository().readDirCache();
                for (int i = 0; i < cache.getEntryCount(); i++) {
                    String p = cache.getEntry(i).getPathString();
                    int slash = p.indexOf('/', 9);
                    if (p.startsWith("projects/") && slash > 9) {
                        out.add(p.substring(9, slash));
                    }
                }
            } catch (Exception e) {
                logger.warn("Could not list the projects in the gateway repository", e);
            }
        }
        return new ArrayList<>(out);
    }

    /**
     * Switch the repository layout (Versioning page, admin only). Config's own pending changes are
     * committed first, as the auto-committer would within seconds anyway; anything else uncommitted
     * — a project's Designer work — refuses the switch and changes nothing.
     */
    public static LayoutSwitch.Result switchLayout(RepoLocator.Layout target, boolean restoreHistory, String user) {
        return switchLayout(target, restoreHistory, false, user);
    }

    /** {@code archiveLeftovers}: to Separate, move a leftover {@code projects/<name>/.git} to the archive first. */
    public static LayoutSwitch.Result switchLayout(RepoLocator.Layout target, boolean restoreHistory,
                                                   boolean archiveLeftovers, String user) {
        PolicyGate.check(PolicyGate.Action.LAYOUT_SWITCH);
        if (!isInitialized()) {
            throw new RuntimeException("Config versioning is not initialised; initialise it first.");
        }
        synchronized (DATA_DIR_LOCK) {
            refuseMidOperation();
            ConfigAutoCommitter.hold(30_000);
            try {
                commitAll("Config changes before switching the repository layout");
                org.eclipse.jgit.lib.PersonIdent author = new org.eclipse.jgit.lib.PersonIdent(gatewayAuthor(), "");
                String stamp = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss").format(new java.util.Date());
                LayoutSwitch.Result r = target == RepoLocator.Layout.COMBINED
                        ? LayoutSwitch.toCombined(dataDir(), author, stamp, IgnitionReformat::realChanges)
                        : LayoutSwitch.toSeparate(dataDir(), author, stamp, restoreHistory, archiveLeftovers,
                                IgnitionReformat::realChanges);
                if (target == RepoLocator.Layout.SEPARATE) {
                    // The Designer only offers git to a registered project; a repository made here
                    // needs the same marker an init from the Designer writes.
                    for (String p : r.projects()) {
                        if (com.operametrix.ignition.git.records.GitProjectsConfigRecord.findByProjectName(p) == null) {
                            var rec = new com.operametrix.ignition.git.records.GitProjectsConfigRecord();
                            rec.setProjectName(p);
                            rec.save();
                        }
                    }
                }
                GitEvents.fire(GitEvent.of("layout").config().user(user != null ? user : gatewayAuthor()).commit(r.commit())
                        .message(target == RepoLocator.Layout.COMBINED
                                ? "Combined " + r.projects().size() + " project(s) into the gateway repository"
                                : "Separated " + r.projects().size() + " project(s) into their own repositories"
                                        + (r.restored().isEmpty() ? "" : " (" + r.restored().size() + " with their earlier history)"))
                        .files(r.projects()).success());
                return r;
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException(e.getMessage() == null ? e.toString() : e.getMessage(), e);
            } finally {
                ConfigAutoCommitter.hold(6_000);
            }
        }
    }

    /** Outcome of one {@link #pullFromBranch} run. */
    /** {@code warn}: a refusal to show on the Logs tab as a warning, once per tip. */
    /** {@code merging}: the merge stopped on conflicts and was left open ({@code files} are they). */
    public record PullResult(boolean changed, String commit, List<String> files, String note, boolean warn,
                             boolean merging) {
        public PullResult(boolean changed, String commit, List<String> files, String note) {
            this(changed, commit, files, note, false, false);
        }

        public PullResult(boolean changed, String commit, List<String> files, String note, boolean warn) {
            this(changed, commit, files, note, warn, false);
        }
    }

    /**
     * Combined layout's "Sync — pull" and runner repo updates: fetch the branch and merge it into
     * the gateway repository, then load what changed. Refuses while anything (config or any
     * project) has a real uncommitted change, and does not follow a branch moved backwards —
     * as a project's Pull does in the Separate layout.
     */
    public static PullResult pullFromBranch(String branch) {
        return pullFromBranch(branch, true);
    }

    /** {@code delivery}: an unattended delivery, which "Only deliver commits merged on GitHub" applies to. */
    public static PullResult pullFromBranch(String branch, boolean delivery) {
        return pullFromBranch(branch, delivery, false);
    }

    /**
     * The gateway repository pull's merge ({@link GitManager#mergeInTree}), with the repository's own
     * fast-forward setting: a conflict is listed into {@code conflicts} and, unless {@code keepOpen},
     * undone under the tree lock. Its own method so a test can hand it a {@code Git} that records
     * where status runs.
     */
    static org.eclipse.jgit.api.MergeResult pullMerge(Git git, ObjectId tip, String message, boolean keepOpen,
                                                      List<String> conflicts) throws Exception {
        return GitManager.mergeInTree(git, tip, null, message, keepOpen, conflicts);
    }

    /**
     * {@code keepConflicts}: a manual pull the person asked to resolve here; a merge that conflicts
     * stays open (MERGE_HEAD, the conflicted files on disk), nothing is loaded into the gateway, and
     * the auto-commit commits nothing until it is finished or aborted ({@link #midOperation}).
     */
    public static PullResult pullFromBranch(String branch, boolean delivery, boolean keepConflicts) {
        GitConfigRemoteRecord remote = GitConfigRemoteRecord.get();
        if (remote == null) {
            throw new RuntimeException("No remote is configured to pull from.");
        }
        if (branch == null || branch.isBlank()) {
            throw new RuntimeException("No branch is set to follow.");
        }
        // The fetch only moves the remote-tracking ref, so it runs outside the lock: a slow remote
        // must not hold up config auto-commits and every Designer in Combined.
        outsideLock(git -> {
            FetchCommand fetch = git.fetch().setRemote(ORIGIN).setRemoveDeletedRefs(true)
                    .setRefSpecs(new RefSpec("+refs/heads/" + branch + ":" + trackingRef(branch)));
            authOrigin(git, fetch, remote);
            return fetchBranch(fetch, branch);
        });
        // Asked before the lock: a first ask waits up to 3 s for the host's answer.
        boolean protectedBranch = BranchProtection.isProtected(branch);
        synchronized (DATA_DIR_LOCK) {
            // Delete versioning may have run since the fetch, and a write now would make a .git again.
            requireInitialised();
            try (Git git = GitManager.getGit(dataDir())) {
                Repository repo = git.getRepository();
                String busy = midOperation(repo);
                if (busy != null) {
                    return new PullResult(false, "", List.of(), busy.substring(0, 1).toUpperCase()
                            + busy.substring(1) + " Not pulling.");
                }
                Status status = git.status().call();
                Set<String> edits = new HashSet<>(IgnitionReformat.realChanges(repo, status));
                // On a protected branch pending config is the user's to carry elsewhere; a
                // fast-forward leaves it alone, or git refuses it if the same file changed.
                GitPolicy policy = GitPolicyRecord.get();
                boolean ffOnly = !delivery && (policy.fastForwardOnly() || protectedBranch);
                if (ffOnly) {
                    edits.removeIf(p -> p.startsWith("config/"));
                }
                if (!edits.isEmpty()) {
                    return new PullResult(false, "", new ArrayList<>(edits), "local changes present ("
                            + edits.size() + " uncommitted: " + String.join(", ", edits.stream().sorted().limit(10).toList())
                            + (edits.size() > 10 ? ", …" : "") + "); not pulling");
                }
                Set<String> reformatted = IgnitionReformat.reformatted(repo, status);
                if (!reformatted.isEmpty()) {
                    git.checkout().addPaths(new ArrayList<>(reformatted)).call();
                }

                ObjectId tip = repo.resolve(trackingRef(branch));
                if (tip == null) {
                    throw new RuntimeException(PullGuard.missingBranch(branch, ORIGIN));
                }
                String layout = LayoutCheck.problem(repo, tip, repo.resolve(Constants.HEAD), ORIGIN + "/" + branch,
                        GitManager.combined());
                if (layout != null) {
                    throw new RuntimeException(layout);
                }
                ObjectId before = repo.resolve(Constants.HEAD);
                if (delivery && !tip.equals(before)) {
                    String notMerged = GitHubMerged.refusal(repo, tip, remote.getUri());
                    if (notMerged != null) {
                        return new PullResult(false, "", List.of(), notMerged,
                                GitHubMerged.firstRefusal("config", tip));
                    }
                }
                ConfigAutoCommitter.hold(30_000);
                String switchedFrom = null;
                try {
                    // A delivery follows its branch, switching to it. A manual Pull merges the checked-out
                    // branch's push target into it: that target can have another name (an upstream set by
                    // Join or a Branch change), and switching there would leave unpushed commits behind.
                    if (delivery && !branch.equals(repo.getBranch())) {
                        switchedFrom = repo.getBranch();
                        boolean exists = repo.findRef("refs/heads/" + branch) != null;
                        GitManager.inTree(git, () -> git.checkout().setName(branch).setCreateBranch(!exists)
                                .setUpstreamMode(org.eclipse.jgit.api.CreateBranchCommand.SetupUpstreamMode.TRACK)
                                .setStartPoint(exists ? null : ORIGIN + "/" + branch).call());
                    }
                    ObjectId local = repo.resolve(Constants.HEAD);
                    if (!tip.equals(local)) {
                        try (RevWalk walk = new RevWalk(repo)) {
                            if (local != null && walk.isMergedInto(walk.parseCommit(tip), walk.parseCommit(local))) {
                                if (delivery) {
                                    return new PullResult(false, "", List.of(), "remote branch is behind this"
                                            + " gateway; not applied (Sync — replace follows it)");
                                }
                                int n = commitsNotIn(repo, local, tip);
                                return new PullResult(false, "", List.of(), "Nothing to pull: this gateway is "
                                        + n + " commit" + (n == 1 ? "" : "s") + " ahead of " + ORIGIN + "/" + branch
                                        + ". Push sends them, or Match remote discards them.");
                            }
                            if (ffOnly && local != null && !walk.isMergedInto(walk.parseCommit(local), walk.parseCommit(tip))) {
                                int n = commitsNotIn(repo, local, tip);
                                return new PullResult(false, "", List.of(), "Pull only fast-forwards"
                                        + (protectedBranch
                                                ? " ('" + branch + "' is a protected branch)" : " (Git policy)")
                                        + ", and this gateway has " + n + " commit"
                                        + (n == 1 ? "" : "s") + " " + ORIGIN + "/" + branch + " does not. Match remote"
                                        + " makes this branch the same as the remote, discarding them.");
                            }
                        }
                        List<String> conflicts = new ArrayList<>();
                        boolean keepOpen = keepConflicts && !delivery;
                        var merge = pullMerge(git, tip,
                                PolicyGate.trailer("Merge " + ORIGIN + "/" + branch), keepOpen, conflicts);
                        if (!merge.getMergeStatus().isSuccessful()) {
                            if (merge.getMergeStatus() == org.eclipse.jgit.api.MergeResult.MergeStatus.CONFLICTING) {
                                if (keepOpen) {
                                    return new PullResult(false, "", conflicts, "The merge of " + ORIGIN + "/" + branch
                                            + " stopped on " + conflicts.size()
                                            + " conflict(s); resolve them on the Changes tab.", false, true);
                                }
                                if (switchedFrom == null) {
                                    throw new Refusal("Not pulled: the merge conflicts in " + String.join(", ", conflicts)
                                            + ". Nothing was changed.", conflicts);
                                }
                            }
                            // The checkout above already happened; say so rather than "nothing changed".
                            throw new RuntimeException("Pull failed: merge " + merge.getMergeStatus() + (switchedFrom == null
                                    ? "; nothing was changed."
                                    : "; the merge was undone, but the gateway is now on '" + branch
                                            + "' (it was on '" + switchedFrom + "')."));
                        }
                    }
                    ObjectId after = repo.resolve(Constants.HEAD);
                    if (after == null || after.equals(before)) {
                        return new PullResult(false, "", List.of(), "up to date");
                    }
                    List<String> files = changedBetween(repo, before, after);
                    applyConfigToRunningGateway();
                    applyProjects(files);
                    return new PullResult(true, after.getName(), files, "");
                } finally {
                    ConfigAutoCommitter.hold(6_000);
                }
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                logger.error("Gateway pull failed", e);
                throw new RuntimeException(e.getMessage() == null ? e.toString() : e.getMessage(), e);
            }
        }
    }

    /** Commits reachable from {@code from} but not from {@code excluding}. */
    private static int commitsNotIn(Repository repo, ObjectId from, ObjectId excluding) throws java.io.IOException {
        try (RevWalk walk = new RevWalk(repo)) {
            walk.markStart(walk.parseCommit(from));
            walk.markUninteresting(walk.parseCommit(excluding));
            int n = 0;
            for (RevCommit ignored : walk) {
                n++;
            }
            return n;
        }
    }

    private static List<String> changedBetween(Repository repo, ObjectId from, ObjectId to) {
        List<String> out = new ArrayList<>();
        try (RevWalk walk = new RevWalk(repo);
             org.eclipse.jgit.lib.ObjectReader reader = repo.newObjectReader();
             Git git = new Git(repo)) {
            org.eclipse.jgit.treewalk.CanonicalTreeParser oldTree = new org.eclipse.jgit.treewalk.CanonicalTreeParser();
            if (from != null) {
                oldTree.reset(reader, walk.parseCommit(from).getTree());
            }
            org.eclipse.jgit.treewalk.CanonicalTreeParser newTree = new org.eclipse.jgit.treewalk.CanonicalTreeParser();
            newTree.reset(reader, walk.parseCommit(to).getTree());
            for (var e : git.diff().setOldTree(from == null ? new org.eclipse.jgit.treewalk.EmptyTreeIterator() : oldTree)
                    .setNewTree(newTree).call()) {
                out.add(e.getChangeType() == org.eclipse.jgit.diff.DiffEntry.ChangeType.DELETE
                        ? e.getOldPath() : e.getNewPath());
            }
        } catch (Exception e) {
            logger.debug("Could not list files changed by the branch follow", e);
        }
        return out;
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
    private static void restoreOutsideProjects(String commitHash) {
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
     * changing under {@code projects/} on its own.
     *
     * @param changedPaths repo-relative paths, or null for every project
     */
    public static void applyProjects(List<String> changedPaths) {
        try {
            java.util.Set<String> names = new java.util.TreeSet<>();
            if (changedPaths == null) {
                names.addAll(getContext().getProjectManager().getNames());
            } else {
                for (String p : changedPaths) {
                    if (p.startsWith("projects/") && p.indexOf('/', 9) > 9) {
                        names.add(p.substring(9, p.indexOf('/', 9)));
                    }
                }
            }
            for (String name : names) {
                if (getContext().getProjectManager().getNames().contains(name)
                        && Files.isRegularFile(GitManager.getProjectFolderPath(name).resolve("project.json"))) {
                    GitProjectManager.importProject(name);
                }
            }
            getContext().getProjectManager().requestScan();
        } catch (Exception e) {
            logger.warn("Could not load the changed projects into the gateway", e);
        }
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

    // ------------------------------------------------------------------
    // .gitignore management (the Versioning page's Excluded-files tree)
    // ------------------------------------------------------------------

    /**
     * Everything the page appends lives below this marker, so the template above it — and any
     * hand-written rule a user added — is never rewritten, reordered or lost.
     */

    /** How many entries a folder's include/exclude roll-up will visit before giving up. */
    private static final int ROLLUP_BUDGET = 2000;

    /**
     * One row of the exclusion tree.
     *
     * @param name      the entry's own name
     * @param path      repo-relative path, {@code /}-separated, no trailing slash
     * @param directory whether it is a folder
     * @param excluded  whether git currently ignores it
     * @param tracked   whether it is in the index — a tracked file stays tracked whatever
     *                  {@code .gitignore} says, which is why the two are reported separately
     * @param rule      the {@code .gitignore} line that decided it, or null if nothing matched
     * @param ownRule   true when {@code rule} is this exact path's own line (so unticking can
     *                  delete the line); false when an inherited glob decided it, and the row
     *                  must be read-only because unticking one path cannot undo a glob
     * @param childState for folders: INCLUDED, EXCLUDED, MIXED or UNKNOWN (roll-up budget spent)
     * @param reincludable whether ticking this row can actually re-include it. Git will not
     *                     re-include anything whose PARENT DIRECTORY is excluded, so a negation
     *                     under an excluded folder is silently ineffective — the row must be
     *                     read-only rather than offering an edit that does nothing
     */
    public record TreeEntry(String name, String path, boolean directory, boolean excluded,
                            boolean tracked, String rule, boolean ownRule, String childState,
                            boolean reincludable) {}

    private static List<FastIgnoreRule> ignoreRules() throws IOException {
        return IgnoreRules.parse(dataDir().resolve(".gitignore"));
    }

    private static FastIgnoreRule matchRule(List<FastIgnoreRule> rules, String path, boolean isDir) {
        return IgnoreRules.matchRule(rules, path, isDir);
    }

    private static IgnoreRules.Decision decide(List<FastIgnoreRule> rules, String path, boolean isDir) {
        return IgnoreRules.decide(rules, path, isDir);
    }

    private static boolean isOwnLine(FastIgnoreRule rule, String path, boolean isDir) {
        return IgnoreRules.isOwnLine(rule, path, isDir);
    }

    /** Is this path in the index? Tracked files ignore {@code .gitignore} entirely. */
    private static boolean isTracked(Repository repo, String path, boolean isDir) throws IOException {
        DirCache cache = repo.readDirCache();
        if (!isDir) {
            return cache.findEntry(path) >= 0;
        }
        String prefix = path + "/";
        for (int i = 0; i < cache.getEntryCount(); i++) {
            if (cache.getEntry(i).getPathString().startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * List one directory level of the data dir, with each entry's exclusion state. Lazy by design:
     * a data directory carries history, logs and caches, and eagerly walking it would be both slow
     * and pointless — the large directories are exactly the excluded ones.
     *
     * @param relPath repo-relative directory, or "" / null for the data-dir root
     */
    public static List<TreeEntry> listTree(String relPath) {
        synchronized (DATA_DIR_LOCK) {
            String base = normalize(relPath);
            Path dir = base.isEmpty() ? dataDir() : dataDir().resolve(base);
            if (!dir.normalize().startsWith(dataDir().normalize())) {
                throw new RuntimeException("Path escapes the data directory: " + relPath);
            }
            if (!Files.isDirectory(dir)) {
                throw new RuntimeException("Not a directory: " + relPath);
            }
            List<TreeEntry> out = new ArrayList<>();
            try (Git git = GitManager.getGit(dataDir())) {
                Repository repo = git.getRepository();
                List<FastIgnoreRule> rules = ignoreRules();
                try (var stream = Files.list(dir)) {
                    List<Path> entries = stream.sorted(DIR_FIRST).toList();
                    for (Path p : entries) {
                        String name = p.getFileName().toString();
                        if (name.equals(".git")) {
                            continue; // the repo's own plumbing is not a config choice
                        }
                        boolean isDir = Files.isDirectory(p);
                        String path = base.isEmpty() ? name : base + "/" + name;
                        IgnoreRules.Decision d = decide(rules, path, isDir);
                        boolean excluded = d.excluded();
                        FastIgnoreRule own = matchRule(rules, path, isDir);
                        boolean ownRule = own != null && own == d.rule() && isOwnLine(own, path, isDir);
                        out.add(new TreeEntry(name, path, isDir, excluded,
                                isTracked(repo, path, isDir),
                                d.rule() == null ? null : d.rule().toString(), ownRule,
                                isDir ? rollUp(p, path, rules, excluded) : null,
                                !d.fromAncestor()));
                    }
                }
            } catch (Exception e) {
                logger.error("Error listing config tree at '" + relPath + "'", e);
                throw new RuntimeException(e);
            }
            return out;
        }
    }

    /**
     * How many entries a search may look at. A data directory holds logs, caches and tag history,
     * so an unbounded walk would hang the page on exactly the gateways that need this most.
     */
    private static final int SEARCH_BUDGET = 40000;

    /** How many matches a search returns before it stops looking. */
    private static final int SEARCH_LIMIT = 200;

    /** Search results, and whether the walk gave up before it finished. */
    public record SearchResult(List<TreeEntry> entries, boolean truncated) {}

    /**
     * Find every entry whose name contains {@code query}, anywhere under the data directory.
     * Breadth-first, so a match near the root is found before the walk spends its budget deep in
     * {@code logs/}. Both budgets report as {@code truncated} rather than silently returning a
     * partial list that looks complete.
     */
    public static SearchResult searchTree(String query) {
        String needle = query == null ? "" : query.trim().toLowerCase(java.util.Locale.ROOT);
        if (needle.isEmpty()) {
            return new SearchResult(List.of(), false);
        }
        synchronized (DATA_DIR_LOCK) {
            List<TreeEntry> out = new ArrayList<>();
            boolean truncated = false;
            try (Git git = GitManager.getGit(dataDir())) {
                Repository repo = git.getRepository();
                List<FastIgnoreRule> rules = ignoreRules();
                java.util.Deque<String> queue = new java.util.ArrayDeque<>();
                queue.add("");
                int seen = 0;
                while (!queue.isEmpty()) {
                    String base = queue.poll();
                    Path dir = base.isEmpty() ? dataDir() : dataDir().resolve(base);
                    if (!Files.isDirectory(dir)) {
                        continue;
                    }
                    try (var stream = Files.list(dir)) {
                        for (Path p : stream.sorted(DIR_FIRST).toList()) {
                            String name = p.getFileName().toString();
                            if (name.equals(".git")) {
                                continue;
                            }
                            if (++seen > SEARCH_BUDGET) {
                                truncated = true;
                                queue.clear();
                                break;
                            }
                            boolean isDir = Files.isDirectory(p);
                            String path = base.isEmpty() ? name : base + "/" + name;
                            if (isDir) {
                                queue.add(path);
                            }
                            if (!name.toLowerCase(java.util.Locale.ROOT).contains(needle)) {
                                continue;
                            }
                            if (out.size() >= SEARCH_LIMIT) {
                                truncated = true;
                                queue.clear();
                                break;
                            }
                            IgnoreRules.Decision d = decide(rules, path, isDir);
                            FastIgnoreRule own = matchRule(rules, path, isDir);
                            out.add(new TreeEntry(name, path, isDir, d.excluded(),
                                    isTracked(repo, path, isDir),
                                    d.rule() == null ? null : d.rule().toString(),
                                    own != null && own == d.rule() && isOwnLine(own, path, isDir),
                                    // The roll-up is a per-directory walk of its own; a flat result
                                    // list has no folder tick to roll up into.
                                    isDir ? "UNKNOWN" : null,
                                    !d.fromAncestor()));
                        }
                    } catch (IOException e) {
                        logger.debug("Skipped an unreadable folder while searching: " + base, e);
                    }
                }
            } catch (Exception e) {
                logger.error("Error searching the config tree for '" + query + "'", e);
                throw new RuntimeException(e);
            }
            return new SearchResult(out, truncated);
        }
    }

    /** Folders before files, then case-insensitive by name — the order a file browser uses. */
    private static final java.util.Comparator<Path> DIR_FIRST =
            java.util.Comparator.<Path, Boolean>comparing(p -> !Files.isDirectory(p))
                    .thenComparing(p -> p.getFileName().toString(), String.CASE_INSENSITIVE_ORDER);

    /**
     * Roll a folder's children up to INCLUDED / EXCLUDED / MIXED so a collapsed folder can show a
     * partial tick. Recursion stops at excluded directories — everything under one is excluded, and
     * those are the directories with a hundred thousand files in them.
     */
    private static String rollUp(Path dir, String path, List<FastIgnoreRule> rules, boolean selfExcluded) {
        if (selfExcluded) {
            return "EXCLUDED";
        }
        int[] budget = { ROLLUP_BUDGET };
        boolean[] seen = { false, false }; // included, excluded
        boolean complete = walkRollUp(dir, path, rules, budget, seen);
        if (!complete) {
            return "UNKNOWN";
        }
        if (seen[0] && seen[1]) {
            return "MIXED";
        }
        return seen[1] ? "EXCLUDED" : "INCLUDED";
    }

    private static boolean walkRollUp(Path dir, String path, List<FastIgnoreRule> rules,
                                      int[] budget, boolean[] seen) {
        try (var stream = Files.list(dir)) {
            for (Path p : (Iterable<Path>) stream::iterator) {
                if (budget[0]-- <= 0) {
                    return false;
                }
                String name = p.getFileName().toString();
                if (name.equals(".git")) {
                    continue;
                }
                boolean isDir = Files.isDirectory(p);
                String child = path + "/" + name;
                boolean excluded = decide(rules, child, isDir).excluded();
                seen[excluded ? 1 : 0] = true;
                if (isDir && !excluded && !walkRollUp(p, child, rules, budget, seen)) {
                    return false;
                }
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** The raw {@code .gitignore}, for the page's source view. Empty string when there is none. */
    public static String readIgnoreFile() {
        synchronized (DATA_DIR_LOCK) {
            try {
                Path gitignore = dataDir().resolve(".gitignore");
                return Files.exists(gitignore)
                        ? Files.readString(gitignore, StandardCharsets.UTF_8) : "";
            } catch (IOException e) {
                logger.error("Error reading .gitignore", e);
                throw new RuntimeException(e);
            }
        }
    }

    /** Replace {@code .gitignore} wholesale — the source view's Save. */
    public static void writeIgnoreFile(String text) {
        synchronized (DATA_DIR_LOCK) {
            try {
                // Whatever was written, the deny block ends the file: no edit can re-include a key.
                String body = IgnoreRules.withDenyBlock(text);
                Files.write(dataDir().resolve(".gitignore"), body.getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                logger.error("Error writing .gitignore", e);
                throw new RuntimeException(e);
            }
        }
    }

    /**
     * Apply tick/untick edits from the tree.
     *
     * <p>Excluding appends an anchored literal line. Including removes that line if the path owns
     * one, and otherwise appends a negation — never deleting the glob, because deleting
     * {@code **}{@code /logs} to recover one file is how a gateway starts versioning a gigabyte of
     * logs. Lines are added at the end of the managed block; a line outside it is removed only when
     * it names exactly the path being ticked (otherwise the tick could not take effect), never a glob.
     *
     * <p>Excluding a TRACKED path also removes it from the index. A {@code .gitignore} line has no
     * effect on a file git is already tracking, so without this the page would report an exclusion
     * that had not happened.
     *
     * @return the number of paths whose index entry was dropped
     */
    public static int applyIgnoreEdits(List<String> exclude, List<String> include) {
        synchronized (DATA_DIR_LOCK) {
            int untracked = 0;
            try (Git git = GitManager.getGit(dataDir())) {
                Repository repo = git.getRepository();
                IgnoreRules.Parts parts = IgnoreRules.split(readIgnoreFile());
                List<String> managed = parts.managed();
                List<List<String>> all = List.of(parts.before(), managed, parts.after());

                for (String raw : include == null ? List.<String>of() : include) {
                    String path = normalize(raw);
                    if (path.isEmpty()) {
                        continue;
                    }
                    boolean isDir = Files.isDirectory(dataDir().resolve(path));
                    boolean removed = false;
                    for (List<String> lines : all) {
                        removed |= lines.removeIf(l -> isLiteralFor(l, path, isDir));
                    }
                    if (!removed) {
                        // An inherited glob excluded it — negate rather than weaken the glob.
                        managed.add("!/" + path + (isDir ? "/" : ""));
                        if (isDir) {
                            // A rule like `**/certificates/*` excludes the CONTENTS, not the
                            // folder, so negating the folder alone re-includes nothing visible.
                            // Negate the contents too. Safe because the caller only offers the
                            // tick when no ancestor directory is excluded (see `reincludable`),
                            // which is the one case git refuses to re-include.
                            managed.add("!/" + path + "/**");
                        }
                    }
                }

                for (String raw : exclude == null ? List.<String>of() : exclude) {
                    String path = normalize(raw);
                    if (path.isEmpty()) {
                        continue;
                    }
                    boolean isDir = Files.isDirectory(dataDir().resolve(path));
                    // A stale negation would beat the new exclusion, so clear it first.
                    for (List<String> lines : all) {
                        lines.removeIf(l -> isNegationFor(l, path, isDir)
                                || (isDir && l.trim().equals("!/" + path + "/**")));
                    }
                    String literal = "/" + path + (isDir ? "/" : "");
                    if (all.stream().flatMap(List::stream).noneMatch(l -> l.trim().equals(literal))) {
                        managed.add(literal);
                    }
                    if (isTracked(repo, path, isDir)) {
                        git.rm().setCached(true).addFilepattern(path).call();
                        untracked++;
                    }
                }

                writeIgnoreFile(IgnoreRules.join(parts));
            } catch (Exception e) {
                logger.error("Error applying .gitignore edits", e);
                throw new RuntimeException(e);
            }
            return untracked;
        }
    }

    private static boolean isLiteralFor(String line, String path, boolean isDir) {
        String t = line.trim();
        return t.equals("/" + path) || t.equals(path)
                || (isDir && (t.equals("/" + path + "/") || t.equals(path + "/")));
    }

    private static boolean isNegationFor(String line, String path, boolean isDir) {
        String t = line.trim();
        return t.equals("!/" + path) || t.equals("!" + path)
                || (isDir && (t.equals("!/" + path + "/") || t.equals("!" + path + "/")));
    }

    /** Trim slashes and reject traversal, so a path parameter can never leave the data dir. */
    private static String normalize(String relPath) {
        if (relPath == null) {
            return "";
        }
        String p = relPath.replace('\\', '/').trim();
        while (p.startsWith("/")) {
            p = p.substring(1);
        }
        while (p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        if (p.equals("..") || p.startsWith("../") || p.contains("/../") || p.endsWith("/..")) {
            throw new RuntimeException("Invalid path: " + relPath);
        }
        return p;
    }
}

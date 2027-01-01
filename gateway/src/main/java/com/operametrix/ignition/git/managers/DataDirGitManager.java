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
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.dircache.DirCache;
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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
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
public class DataDirGitManager extends DataDirRemoteSync {
    static final LoggerEx logger = LoggerEx.newBuilder().build(DataDirGitManager.class);

    /**
     * Serializes our own git mutations and status reads so a {@code /dirty} poll never observes a
     * half-staged index while the gateway concurrently rewrites {@code config/} files.
     */
    static final Object DATA_DIR_LOCK = new Object();

    /**
     * Held for reading by a fetch or push outside {@link #DATA_DIR_LOCK} (so a slow remote does not
     * hold up auto-commits and Designers), for writing by Delete versioning: the delete waits for
     * fetches in flight and none starts while it runs, so none writes into a removed {@code .git}.
     * Never taken while holding {@link #DATA_DIR_LOCK}.
     */
    private static final java.util.concurrent.locks.ReentrantReadWriteLock FETCHES =
            new java.util.concurrent.locks.ReentrantReadWriteLock();

    interface NetworkStep<T> {
        T run(Git git) throws Exception;
    }

    /** A network step on the gateway repository, outside {@link #DATA_DIR_LOCK}; see {@link #FETCHES}. */
    static <T> T outsideLock(NetworkStep<T> step) {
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

    static void requireInitialised() {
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
    static boolean isConfigPath(String path) {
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
    static String gatewayAuthor() {
        return getContext().getSystemPropertiesManager().getSystemName();
    }

    static void writeGitignore() throws IOException {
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
                for (String p : s.getUntracked()) {
                    byPath.put(p, "UNTRACKED");
                }
                for (String p : s.getAdded()) {
                    byPath.put(p, "ADDED");
                }
                for (String p : s.getModified()) {
                    byPath.put(p, "MODIFIED");
                }
                for (String p : s.getChanged()) {
                    byPath.put(p, "MODIFIED");
                }
                for (String p : s.getMissing()) {
                    byPath.put(p, "DELETED");
                }
                for (String p : s.getRemoved()) {
                    byPath.put(p, "DELETED");
                }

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
    static boolean isNestedRepo(String path) {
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
     * {@link #FOLD_WINDOW_MS} old, not on any remote or on its way to one ({@link PushInFlight}), and the
     * change touches a resource HEAD touched. That is the gateway generating files for something it just committed (a tag provider's tag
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
            if (PushInFlight.holds(repo, last)) {
                return null;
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
     * Commits {@code .gitignore} and what the caller has staged, nothing else: a config change made while
     * the gateway was down is the start-up sweep's, under a message of its own. Not while the
     * auto-commit is held (a protected branch) or an operation is open: then it stays staged.
     */
    static void commitStaged(String message) throws Exception {
        if (autoCommitHeld()) {
            return;
        }
        synchronized (DATA_DIR_LOCK) {
            try (Git git = GitManager.getGit(dataDir())) {
                if (midOperation(git.getRepository()) != null) {
                    return;
                }
                git.add().addFilepattern(".gitignore").call();
                Status staged = git.status().call();
                if (staged.getAdded().isEmpty() && staged.getChanged().isEmpty() && staged.getRemoved().isEmpty()) {
                    return;
                }
                git.commit().setMessage(PolicyGate.trailer(message)).setAuthor(gatewayAuthor(), "").call();
            }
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

    static final String ORIGIN = "origin";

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
    static org.eclipse.jgit.transport.FetchResult fetchBranch(FetchCommand fetch, String branch)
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

    /**
     * The remote branch's tip after fetching it, or null when the remote does not have it. Fetched by the
     * remote's address: the tracking ref is moved under the lock, and only while that remote is the one set.
     */
    private static ObjectId fetchTipOrNull(Git git, GitConfigRemoteRecord remote, String branch) throws Exception {
        FetchCommand fetch = git.fetch().setRemote(remote.getUri())
                .setRefSpecs(new RefSpec(Constants.R_HEADS + branch));
        authRemote(fetch, remote);
        Ref tip;
        try {
            tip = fetch.call().getAdvertisedRef(Constants.R_HEADS + branch);
        } catch (org.eclipse.jgit.api.errors.GitAPIException e) {
            String m = String.valueOf(e.getMessage()) + " " + String.valueOf(e.getCause());
            if (m.contains("does not have") || m.contains("not advertise")) {
                return null;
            }
            throw PullGuard.error(e);
        }
        if (tip == null) {
            return null;
        }
        synchronized (DATA_DIR_LOCK) {
            if (isInitialized() && stillSet(remote)) {
                track(git.getRepository(), branch, tip.getObjectId());
            }
        }
        return tip.getObjectId();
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
    static void authOrigin(Git git, org.eclipse.jgit.api.TransportCommand<?, ?> cmd,
                                   GitConfigRemoteRecord remote) throws Exception {
        syncOrigin(git, remote);
        authRemote(cmd, remote);
    }

    /** The record's credential, for a command that goes to the record's own address rather than to origin. */
    private static void authRemote(org.eclipse.jgit.api.TransportCommand<?, ?> cmd, GitConfigRemoteRecord remote)
            throws Exception {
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

    /**
     * Deletes a folder and all in it. Git's own clean-up runs in the background after a fetch or a
     * commit and adds and removes files here meanwhile (gc.log.lock): one already gone is deleted, and
     * one that appeared behind the walk is taken by the next pass.
     */
    static void deleteRecursively(Path root) throws IOException {
        IOException last = null;
        for (int pass = 0; pass < 50 && Files.exists(root, LinkOption.NOFOLLOW_LINKS); pass++) {
            last = null;
            List<Path> all = new ArrayList<>();
            try (var walk = Files.walk(root)) {
                walk.forEach(all::add);
            } catch (java.io.UncheckedIOException e) {
                last = e.getCause();
            }
            all.sort(java.util.Comparator.reverseOrder());
            for (Path p : all) {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    last = e;
                }
            }
            if (last != null) {
                java.util.concurrent.locks.LockSupport.parkNanos(20_000_000L);
            }
        }
        if (Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Could not delete " + root + (last == null ? "" : ": " + last), last);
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
        synchronized (PUSH_LOCK) {
            // Read once the push before this one has ended: the remote may have been changed meanwhile.
            GitConfigRemoteRecord remote = GitConfigRemoteRecord.get();
            if (remote == null) {
                throw new RuntimeException("No remote configured.");
            }
            Pushed target = new Pushed("", remote.getBranch(), List.of(), remote.getUri(), "");
            try {
                // A change inside the auto-commit's quiet period is not a commit yet, and a push now
                // would report "up to date" while it waits.
                commitAllIfDirty("Config changes before remote sync");
                target = doPush(remote);
                GitEvents.fire(GitEvent.of(GitEvent.PUSH).config()
                        .user(gatewayAuthor()).branch(target.to()).remote(remote.getUri()).commit(target.commit())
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
    }

    /** What a push sent: the local branch, the remote branch, the tags that went with it, and where to. */
    public record Pushed(String from, String to, List<String> tags, String uri, String commit) {
    }

    /** One push at a time, so an earlier one never moves the tracking ref back; taken before {@link #DATA_DIR_LOCK}. */
    static final Object PUSH_LOCK = new Object();

    /**
     * The network runs outside {@link #DATA_DIR_LOCK}: a slow or unreachable remote (each step waits up
     * to a minute) must not hold up auto-commits, commits and every Designer in Combined. What is sent
     * is the commit HEAD was at when the push began; one made meanwhile goes with the next push. The
     * remote can be changed or removed meanwhile too: {@link #send} goes by its address, never by
     * origin, and nothing is written about a remote that is no longer the one set.
     */
    private static Pushed doPush(GitConfigRemoteRecord remote) {
        PushInFlight sending = null;
        try {
            String local;
            String target;
            ObjectId head;
            synchronized (DATA_DIR_LOCK) {
                // Before syncOrigin writes, which would leave a .git that is no repository.
                requireInitialised();
                try (Git git = GitManager.getGit(dataDir())) {
                    Repository repo = git.getRepository();
                    GitConfigRemoteRecord now = GitConfigRemoteRecord.get();
                    if (now != null) {
                        syncOrigin(git, now);
                    }
                    local = repo.getBranch();
                    target = ProjectScope.pushTarget(repo, ORIGIN, remote.getBranch());
                    head = repo.resolve(Constants.HEAD);
                    // No amend, undo or auto-commit fold takes it out of the branch while it is on its way.
                    sending = PushInFlight.begin(repo, head == null ? List.of() : List.of(head));
                }
                lastAutoCommit = null;
            }
            List<String> tags = outsideLock(git -> send(git, remote, head, target));
            synchronized (DATA_DIR_LOCK) {
                // Delete versioning may have run since, and a write now would make a .git again.
                requireInitialised();
                if (stillSet(remote)) {
                    BranchProtection.pushed(target);
                    try (Git git = GitManager.getGit(dataDir())) {
                        // Advance the local remote-tracking ref so the history can mark which commits are
                        // on the remote (our refspec doesn't update it automatically).
                        Repository repo = git.getRepository();
                        track(repo, target, head);
                        // setUpstream is the checked-out branch's: not another one's, switched to meanwhile.
                        if (local.equals(repo.getBranch())) {
                            ProjectScope.setUpstream(repo, ORIGIN, target);
                        }
                    }
                    lastPushTime = System.currentTimeMillis();
                    lastPushError = null;
                }
            }
            return new Pushed(local, target, tags, remote.getUri(), head.getName());
        } catch (PolicyGate.Refused | Refusal e) {
            pushFailed(remote, e.getMessage());
            throw e;
        } catch (Exception e) {
            String friendly = friendlyPushError(e);
            pushFailed(remote, friendly);
            logger.error("Push of the config repo failed", e);
            throw new RuntimeException(friendly, e);
        } finally {
            if (sending != null) {
                sending.close();
            }
        }
    }

    private static void pushFailed(GitConfigRemoteRecord remote, String why) {
        if (stillSet(remote)) {
            lastPushTime = System.currentTimeMillis();
            lastPushError = why;
        }
    }

    /** Whether the gateway's remote is still the one an operation began with: its address and its branch. */
    private static boolean stillSet(GitConfigRemoteRecord remote) {
        GitConfigRemoteRecord now = GitConfigRemoteRecord.get();
        return now != null && remote.getUri().equals(now.getUri()) && remote.getBranch().equals(now.getBranch());
    }

    private static void track(Repository repo, String branch, ObjectId commit) throws IOException {
        if (commit != null) {
            RefUpdate ru = repo.updateRef(trackingRef(branch));
            ru.setNewObjectId(commit);
            ru.setForceUpdate(true);
            ru.update();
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
        LsRemoteCommand ls = git.lsRemote().setRemote(remote.getUri()).setTags(true);
        authRemote(ls, remote);
        TagPush.Plan tags = TagPush.plan(git.getRepository(), head,
                TagPush.remoteTags(ls.call()));
        if (!tags.conflicts().isEmpty()) {
            throw new Refusal(TagPush.refusal(tags.conflicts(), ORIGIN));
        }
        List<RefSpec> specs = new ArrayList<>();
        specs.add(new RefSpec(head.name() + ":refs/heads/" + target));
        specs.addAll(TagPush.specs(tags.send()));
        PushCommand push = git.push()
                .setRemote(remote.getUri())
                .setRefSpecs(specs)
                .setRefLeaseSpecs(TagPush.leases(tags.send()));
        authRemote(push, remote);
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

    static String trackingRef(String branch) {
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
                ObjectId onto = delivery && !branch.equals(repo.getBranch())
                        ? repo.resolve(Constants.R_HEADS + branch) : before;
                if (onto != null && !onto.equals(before)) {
                    ProjectFile.check(repo, onto);
                }
                if (onto == null) {
                    ProjectFile.check(repo, tip);
                } else {
                    ProjectFile.checkMerge(repo, onto, null, tip);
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
                    GitProjectManager.reportEdited(git, files, null, null);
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
    static int commitsNotIn(Repository repo, ObjectId from, ObjectId excluding) throws java.io.IOException {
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

    static List<String> changedBetween(Repository repo, ObjectId from, ObjectId to) {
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
}

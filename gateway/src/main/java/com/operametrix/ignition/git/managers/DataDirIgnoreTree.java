package com.operametrix.ignition.git.managers;

import static com.operametrix.ignition.git.managers.DataDirGitManager.dataDir;
import static com.operametrix.ignition.git.managers.DataDirGitManager.DATA_DIR_LOCK;
import static com.operametrix.ignition.git.managers.DataDirGitManager.logger;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.ignore.FastIgnoreRule;
import org.eclipse.jgit.lib.Repository;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Git ignore management for the data directory repository (the Versioning page's Excluded-files tree). */
public abstract class DataDirIgnoreTree {

    // ------------------------------------------------------------------
    // .gitignore management (the Versioning page's Excluded-files tree)
    // ------------------------------------------------------------------

    /**
     * Everything the page appends lives below this marker, so the template above it — and any
     * hand-written rule a user added — is never rewritten, reordered or lost.
     */

    /** How many entries a folder's include/exclude roll-up will visit before giving up. */
    static final int ROLLUP_BUDGET = 2000;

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

    static List<FastIgnoreRule> ignoreRules() throws IOException {
        return IgnoreRules.parse(dataDir().resolve(".gitignore"));
    }

    static FastIgnoreRule matchRule(List<FastIgnoreRule> rules, String path, boolean isDir) {
        return IgnoreRules.matchRule(rules, path, isDir);
    }

    static IgnoreRules.Decision decide(List<FastIgnoreRule> rules, String path, boolean isDir) {
        return IgnoreRules.decide(rules, path, isDir);
    }

    static boolean isOwnLine(FastIgnoreRule rule, String path, boolean isDir) {
        return IgnoreRules.isOwnLine(rule, path, isDir);
    }

    /** Is this path in the index? Tracked files ignore {@code .gitignore} entirely. */
    static boolean isTracked(Repository repo, String path, boolean isDir) throws IOException {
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
    static final int SEARCH_BUDGET = 40000;

    /** How many matches a search returns before it stops looking. */
    static final int SEARCH_LIMIT = 200;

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
    static final java.util.Comparator<Path> DIR_FIRST =
            java.util.Comparator.<Path, Boolean>comparing(p -> !Files.isDirectory(p))
                    .thenComparing(p -> p.getFileName().toString(), String.CASE_INSENSITIVE_ORDER);

    /**
     * Roll a folder's children up to INCLUDED / EXCLUDED / MIXED so a collapsed folder can show a
     * partial tick. Recursion stops at excluded directories — everything under one is excluded, and
     * those are the directories with a hundred thousand files in them.
     */
    static String rollUp(Path dir, String path, List<FastIgnoreRule> rules, boolean selfExcluded) {
        if (selfExcluded) {
            return "EXCLUDED";
        }
        int[] budget = {ROLLUP_BUDGET};
        boolean[] seen = {false, false}; // included, excluded
        boolean complete = walkRollUp(dir, path, rules, budget, seen);
        if (!complete) {
            return "UNKNOWN";
        }
        if (seen[0] && seen[1]) {
            return "MIXED";
        }
        return seen[1] ? "EXCLUDED" : "INCLUDED";
    }

    static boolean walkRollUp(Path dir, String path, List<FastIgnoreRule> rules,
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

    static boolean isLiteralFor(String line, String path, boolean isDir) {
        String t = line.trim();
        return t.equals("/" + path) || t.equals(path)
                || (isDir && (t.equals("/" + path + "/") || t.equals(path + "/")));
    }

    static boolean isNegationFor(String line, String path, boolean isDir) {
        String t = line.trim();
        return t.equals("!/" + path) || t.equals("!" + path)
                || (isDir && (t.equals("!/" + path + "/") || t.equals("!" + path + "/")));
    }

    /** Trim slashes and reject traversal, so a path parameter can never leave the data dir. */
    static String normalize(String relPath) {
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

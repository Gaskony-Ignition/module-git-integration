package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The Designer's Discard, done the way the Versioning page's is: what is thrown away is first kept
 * in a backup ({@link PageReset#discard}, {@code refs/gitcfg/backup/<time>-discard}, 7 days) and
 * recorded as the repository's last page action ({@link PageUndo}), so the Designer's Undo and the
 * page's are one and the same. The Commit panel names changes by its own resource paths, which
 * are matched here to the page's resources. Paths are project-relative; callers hold the lock.
 */
public final class DesignerDiscard {

    private DesignerDiscard() {
    }

    /** What was discarded, and the id Undo names it by (null when it could not be recorded). */
    public record Done(PageReset.Result result, String undoId) {
    }

    /**
     * The page's resources ({@link PageCommit#changes}) the Designer's paths name: the same
     * resource, one inside a folder it names, or one holding a file it names.
     */
    static List<String> items(Git git, RepoLocator.Repo repo, List<String> designerPaths) throws Exception {
        List<PageCommit.Change> changes = PageCommit.changes(git, repo);
        Set<String> out = new LinkedHashSet<>();
        for (String raw : designerPaths == null ? List.<String>of() : designerPaths) {
            String d = SafePaths.repoPath(raw);
            boolean found = false;
            for (PageCommit.Change c : changes) {
                if (names(d, c.path()) || c.files().stream().anyMatch(f -> names(d, f))) {
                    out.add(c.path());
                    found = true;
                }
            }
            if (!found) {
                throw new IllegalArgumentException("'" + d + "' has no uncommitted change to discard.");
            }
        }
        return new ArrayList<>(out);
    }

    private static boolean names(String designerPath, String path) {
        return path.equals(designerPath) || path.startsWith(designerPath + "/");
    }

    /** Discards the Designer's paths after backing them up, and records it for Undo. */
    public static Done discard(Git git, RepoLocator.Repo repo, String project, List<String> designerPaths,
                               String who) throws Exception {
        PageReset.Result res = PageReset.discard(git, repo, items(git, repo, designerPaths), who);
        String id = null;
        try {
            PageUndo.record(git.getRepository(), "discard", project, who, res.before(), res.after(), res.backup(),
                    res.changed(), null, null, null);
            PageUndo.Action a = PageUndo.read(git.getRepository());
            id = a == null ? null : a.id();
        } catch (Exception e) {
            // The files are already discarded and backed up; only Undo is lost, as on the page.
        }
        return new Done(res, id);
    }

    /**
     * Undoes the discard {@code id} names, only while it is still this repository's last page
     * action: a Designer can undo its own discard, never whatever was done after it.
     */
    public static PageUndo.Undone undo(Git git, RepoLocator.Repo repo, String project, String id) throws Exception {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("Which discard to undo is required.");
        }
        PageUndo.Action last = PageUndo.read(git.getRepository());
        if (last == null || !id.equals(last.id()) || !"discard".equals(last.kind())) {
            // Two lines: the Designer shows it in a JOptionPane, which does not wrap.
            throw new Refusal("The discard can no longer be undone: something else was done in this repository"
                    + " since.\nIts backup is still kept for 7 days.");
        }
        return PageUndo.undo(git, repo, project, id);
    }
}

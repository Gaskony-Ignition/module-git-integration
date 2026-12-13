package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevObject;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.revwalk.filter.RevFilter;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.treewalk.filter.AndTreeFilter;
import org.eclipse.jgit.treewalk.filter.PathFilter;
import org.eclipse.jgit.treewalk.filter.TreeFilter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;

/**
 * The Graph tab's search: the commits reachable from any branch, tag or HEAD that match, newest
 * first. A plain case-insensitive substring everywhere: JGit's own message and author filters
 * read a query with a dot or bracket in it as a regular expression. No gateway context, so it is
 * unit tested.
 */
public final class LogSearch {

    public enum Field { MESSAGE, AUTHOR, SHA, RESOURCE }

    /** At most this many matches, the same cap as the history routes. */
    public static final int MAX = GitManager.MAX_LOG;

    private LogSearch() {
    }

    public static Field field(String name) {
        if (name == null || name.isBlank()) {
            return Field.MESSAGE;
        }
        try {
            return Field.valueOf(name.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Search by message, author, sha or resource, not '" + name + "'.");
        }
    }

    /**
     * @param prefix the project's folder in a shared repository ({@code projects/<name>/}), or "":
     *               a resource search then matches only paths under it, compared without it
     */
    public static List<String> search(Git git, Field field, String query, String prefix) throws IOException {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<String> out = new ArrayList<>();
        if (q.isEmpty() || field == Field.SHA && !q.matches("[0-9a-f]{1,40}")) {
            return out;
        }
        Repository repo = git.getRepository();
        try (RevWalk walk = new RevWalk(repo)) {
            List<Ref> refs = new ArrayList<>(repo.getRefDatabase().getRefsByPrefix(Constants.R_HEADS));
            refs.addAll(repo.getRefDatabase().getRefsByPrefix(Constants.R_REMOTES));
            refs.addAll(repo.getRefDatabase().getRefsByPrefix(Constants.R_TAGS));
            Ref head = repo.exactRef(Constants.HEAD);
            if (head != null) {
                refs.add(head);
            }
            for (Ref r : refs) {
                ObjectId id = r.getObjectId();
                if (id == null) {
                    continue;
                }
                RevObject o = walk.peel(walk.parseAny(id));
                if (o instanceof RevCommit c) {
                    walk.markStart(c);
                }
            }
            switch (field) {
                case MESSAGE -> walk.setRevFilter(commits(c -> lower(c.getFullMessage()).contains(q)));
                case AUTHOR -> walk.setRevFilter(commits(c -> {
                    PersonIdent a = c.getAuthorIdent();
                    return lower(a.getName() + " <" + a.getEmailAddress() + ">").contains(q);
                }));
                case SHA -> walk.setRevFilter(commits(c -> c.name().startsWith(q)));
                case RESOURCE -> {
                    TreeFilter path = new PathContains(prefix, q);
                    walk.setTreeFilter(prefix.isEmpty()
                            ? AndTreeFilter.create(path, TreeFilter.ANY_DIFF)
                            : AndTreeFilter.create(new TreeFilter[]{
                                PathFilter.create(prefix.substring(0, prefix.length() - 1)), path,
                                TreeFilter.ANY_DIFF}));
                }
                default -> throw new IllegalStateException(field.name());
            }
            for (RevCommit c : walk) {
                out.add(c.name());
                if (out.size() >= MAX) {
                    break;
                }
            }
        }
        return out;
    }

    private static String lower(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT);
    }

    private static RevFilter commits(Predicate<RevCommit> test) {
        return new RevFilter() {
            @Override
            public boolean include(RevWalk walker, RevCommit c) {
                return test.test(c);
            }

            @Override
            public RevFilter clone() {
                return this;
            }
        };
    }

    /** A file whose path (below the prefix) contains the text; every folder is walked into. */
    private static final class PathContains extends TreeFilter {
        private final String prefix;
        private final String text;

        PathContains(String prefix, String text) {
            this.prefix = prefix;
            this.text = text;
        }

        @Override
        public boolean include(TreeWalk w) {
            if (w.isSubtree()) {
                return true;
            }
            String p = w.getPathString();
            if (p.startsWith(prefix)) {
                p = p.substring(prefix.length());
            }
            return p.toLowerCase(Locale.ROOT).contains(text);
        }

        @Override
        public boolean shouldBeRecursive() {
            return true;
        }

        @Override
        public TreeFilter clone() {
            return this;
        }
    }
}

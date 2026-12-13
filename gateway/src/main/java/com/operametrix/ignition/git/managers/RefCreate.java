package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;

import java.io.IOException;

/**
 * Branches and tags made at a commit the Graph tab picked, and a tag deleted from its sidebar,
 * kept free of any gateway context. Every refusal is an {@link IllegalArgumentException}, which
 * the routes answer 400 with the message as it stands.
 */
public final class RefCreate {

    private RefCreate() {
    }

    /** A new local branch {@code name} at commit {@code sha}; HEAD and the working tree stay. */
    public static void branch(Git git, String name, String sha) throws IOException, GitAPIException {
        Repository repo = git.getRepository();
        String n = name(repo, name, Constants.R_HEADS, "branch");
        RevCommit c = commit(repo, sha);
        git.branchCreate().setName(n).setStartPoint(c).call();
    }

    /** A tag at {@code sha}: annotated, by {@code tagger}, when a message is given, else lightweight. */
    public static void tag(Git git, String name, String sha, String message, PersonIdent tagger)
            throws IOException, GitAPIException {
        Repository repo = git.getRepository();
        String n = name(repo, name, Constants.R_TAGS, "tag");
        RevCommit c = commit(repo, sha);
        boolean annotated = message != null && !message.isBlank();
        var cmd = git.tag().setName(n).setObjectId(c).setAnnotated(annotated);
        if (annotated) {
            cmd.setMessage(message.strip() + "\n").setTagger(tagger);
        }
        cmd.call();
    }

    /** Deletes the local tag {@code name}; a remote copy is not touched. */
    public static void deleteTag(Git git, String name) throws IOException, GitAPIException {
        String n = name == null ? "" : name.trim();
        // Checked before the lookup: a loose-ref read would follow refs/tags/../heads/main.
        if (n.isEmpty() || !Repository.isValidRefName(Constants.R_TAGS + n)
                || git.getRepository().exactRef(Constants.R_TAGS + n) == null) {
            throw new IllegalArgumentException("There is no tag '" + n + "'.");
        }
        git.tagDelete().setTags(Constants.R_TAGS + n).call();
    }

    /** {@code name} trimmed, once it is a valid ref name under {@code prefix} that is not taken. */
    static String name(Repository repo, String name, String prefix, String what) throws IOException {
        String n = name == null ? "" : name.trim();
        if (n.isEmpty()) {
            throw new IllegalArgumentException("A " + what + " name is required.");
        }
        // git itself refuses these two as branch names, though they pass as ref names.
        if (!Repository.isValidRefName(prefix + n) || n.startsWith("-") || n.equals(Constants.HEAD)) {
            throw new IllegalArgumentException("'" + n + "' is not a valid " + what
                    + " name: no spaces, ~ ^ : ? * [ \\, '..', '@{', or a leading '-' or trailing '.lock'.");
        }
        if (repo.exactRef(prefix + n) != null) {
            throw new IllegalArgumentException("A " + what + " named '" + n + "' already exists.");
        }
        // feature/x cannot sit beside a ref named feature, nor feature beside feature/x.
        if (repo.getRefDatabase().isNameConflicting(prefix + n)) {
            throw new IllegalArgumentException("'" + n + "' clashes with an existing " + what
                    + " that it would have to sit inside or contain.");
        }
        return n;
    }

    private static RevCommit commit(Repository repo, String sha) throws IOException {
        if (sha == null || !ObjectId.isId(sha.trim())) {
            throw new IllegalArgumentException("A full commit SHA is required.");
        }
        try (RevWalk w = new RevWalk(repo)) {
            return w.parseCommit(ObjectId.fromString(sha.trim()));
        } catch (org.eclipse.jgit.errors.MissingObjectException
                 | org.eclipse.jgit.errors.IncorrectObjectTypeException e) {
            throw new IllegalArgumentException("No commit " + sha.trim() + " in this repository.");
        }
    }
}

package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.transport.PushResult;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.RemoteRefUpdate;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** What the Designer's Push sends, what it refuses and what it really sent; no gateway context. */
public final class DesignerPush {

    private DesignerPush() {
    }

    /** What a push sent and where to, from its own result: the branch that was checked out, or the first of several. */
    public record Sent(String remote, String branch, String commit) {
        public static Sent of(List<PushResult> results, String local) {
            String branch = "";
            String commit = "";
            Set<String> to = new LinkedHashSet<>();
            for (PushResult result : results) {
                to.add(result.getURI().toString());
                for (RemoteRefUpdate u : result.getRemoteUpdates()) {
                    String name = Repository.shortenRefName(u.getRemoteName());
                    if (u.getRemoteName().startsWith("refs/heads/") && (branch.isEmpty() || name.equals(local))) {
                        branch = name;
                        commit = u.getNewObjectId().name();
                    }
                }
            }
            return new Sent(String.join(", ", to), branch, commit);
        }
    }

    public static void refuseRejected(PushResult result) {
        for (RemoteRefUpdate update : result.getRemoteUpdates()) {
            switch (update.getStatus()) {
                case REJECTED_NONFASTFORWARD -> throw new Refusal("REJECTED_NONFASTFORWARD: Push rejected — the remote"
                        + " contains commits that the local branch does not have. "
                        + "This typically happens after amending a commit that was already pushed.");
                case REJECTED_REMOTE_CHANGED -> throw new Refusal("Force push refused: " + update.getRemoteName()
                        + " is not at the commit this repository last saw there. Fetch, look at what it has, then push again.");
                case REJECTED_NODELETE, REJECTED_OTHER_REASON -> throw new Refusal("Push rejected: " + update.getMessage());
                default -> {
                }
            }
        }
    }

    public static RefSpec spec(Map<String, ObjectId> heads, String local, String remoteBranch) {
        ObjectId head = heads.get(local);
        if (head == null) {
            throw new RuntimeException("There is no branch with commits checked out to push.");
        }
        return new RefSpec(head.name() + ":refs/heads/" + remoteBranch);
    }

    /**
     * Whether git's own rule for a push that names no branch sends this one to its namesake: no push rule
     * is configured, and that is its upstream here. Any other set-up is left to git.
     */
    public static boolean toItself(Repository r, String remote, String branch) {
        StoredConfig c = r.getConfig();
        return c.getString("push", null, "default") == null && c.getStringList("remote", remote, "push").length == 0
                && remote.equals(c.getString("branch", branch, "remote"))
                && ("refs/heads/" + branch).equals(c.getString("branch", branch, "merge"));
    }
}

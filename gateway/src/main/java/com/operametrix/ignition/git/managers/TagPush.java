package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevObject;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.RefLeaseSpec;
import org.eclipse.jgit.transport.RefSpec;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The tags a push sends with its branch: each tag on a commit the pushed tip contains that the remote
 * does not have. A tag the remote holds under the same name at another object is never overwritten:
 * the caller refuses the whole push. No gateway context, so it is unit tested.
 */
public final class TagPush {

    /** In a refusal: untrue for a push that reached another address. */
    static final String NOTHING = " Nothing was pushed.";

    private TagPush() {
    }

    /** {@code send}: tags to create on the remote; {@code conflicts}: names the remote has elsewhere. */
    public record Plan(List<String> send, List<String> conflicts) {
    }

    /** The remote's tags, by short name, from an ls-remote. */
    public static Map<String, ObjectId> remoteTags(Collection<Ref> advertised) {
        Map<String, ObjectId> out = new HashMap<>();
        for (Ref r : advertised) {
            String n = r.getName();
            if (n.startsWith(Constants.R_TAGS) && !n.endsWith("^{}")) {
                out.put(n.substring(Constants.R_TAGS.length()), r.getObjectId());
            }
        }
        return out;
    }

    public static Plan plan(Repository repo, ObjectId tip, Map<String, ObjectId> remoteTags) throws IOException {
        List<String> send = new ArrayList<>();
        List<String> conflicts = new ArrayList<>();
        if (tip == null) {
            return new Plan(send, conflicts);
        }
        try (RevWalk walk = new RevWalk(repo)) {
            for (Ref t : repo.getRefDatabase().getRefsByPrefix(Constants.R_TAGS)) {
                String name = t.getName().substring(Constants.R_TAGS.length());
                ObjectId there = remoteTags.get(name);
                if (t.getObjectId().equals(there)) {
                    continue;
                }
                RevObject o = walk.peel(walk.parseAny(t.getObjectId()));
                if (!(o instanceof RevCommit c) || !walk.isMergedInto(c, walk.parseCommit(tip))) {
                    continue;
                }
                (there == null ? send : conflicts).add(name);
            }
        }
        send.sort(null);
        conflicts.sort(null);
        return new Plan(send, conflicts);
    }

    public static String refusal(List<String> conflicts, String remote) {
        boolean one = conflicts.size() == 1;
        return "Push rejected: " + (one ? "tag " : "tags ") + String.join(", ", conflicts) + (one ? " is" : " are")
                + " already on " + remote + " at another commit, and a tag there is never overwritten."
                + NOTHING + " Delete or rename " + (one ? "it" : "them") + " here (History › Tags), then push again.";
    }

    public static List<RefSpec> specs(List<String> tags) {
        List<RefSpec> out = new ArrayList<>();
        for (String t : tags) {
            out.add(new RefSpec(Constants.R_TAGS + t + ":" + Constants.R_TAGS + t));
        }
        return out;
    }

    /** Each tag may only be created: one made on the remote since the ls-remote is not replaced. */
    public static List<RefLeaseSpec> leases(List<String> tags) {
        List<RefLeaseSpec> out = new ArrayList<>();
        for (String t : tags) {
            out.add(new RefLeaseSpec(Constants.R_TAGS + t, ObjectId.zeroId().name()));
        }
        return out;
    }
}

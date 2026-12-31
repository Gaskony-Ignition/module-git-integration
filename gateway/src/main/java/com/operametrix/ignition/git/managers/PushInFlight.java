package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevWalk;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * The commits being sent to a remote now. A push goes to the network without the repository's lock, and
 * the remote-tracking ref moves only once it has ended, so until then nothing else says that a commit is
 * on its way out: amended or undone meanwhile, it arrives all the same and the branch has parted from
 * the remote's. Begun under the writers' lock ({@link GitManager#lockFor}) with the commits it sends,
 * and closed when the push has ended, sent or not.
 */
public final class PushInFlight implements AutoCloseable {

    private static final List<PushInFlight> SENDING = new ArrayList<>();

    private final Path repo;
    private final List<ObjectId> tips;

    private PushInFlight(Path repo, List<ObjectId> tips) {
        this.repo = repo;
        this.tips = tips;
    }

    /** {@code tips}: the commits the push sends; what they are built on goes with them. */
    public static PushInFlight begin(Repository r, Collection<? extends ObjectId> tips) {
        PushInFlight p = new PushInFlight(key(r), tips.stream().map(ObjectId::copy).toList());
        synchronized (SENDING) {
            SENDING.add(p);
        }
        return p;
    }

    @Override
    public void close() {
        synchronized (SENDING) {
            SENDING.remove(this);
        }
    }

    private static Path key(Repository r) {
        return r.getDirectory().toPath().toAbsolutePath().normalize();
    }

    private static List<ObjectId> tips(Repository r) {
        Path key = key(r);
        synchronized (SENDING) {
            return SENDING.stream().filter(p -> p.repo.equals(key)).flatMap(p -> p.tips.stream()).toList();
        }
    }

    /** Whether a push of this repository is running. */
    public static boolean any(Repository r) {
        return !tips(r).isEmpty();
    }

    /** Whether {@code commit}, or a commit after it, is being pushed. */
    public static boolean holds(Repository r, ObjectId commit) throws IOException {
        List<ObjectId> tips = commit == null ? List.of() : tips(r);
        if (tips.isEmpty()) {
            return false;
        }
        try (RevWalk w = new RevWalk(r)) {
            for (ObjectId tip : tips) {
                w.reset();
                if (w.isMergedInto(w.parseCommit(commit), w.parseCommit(tip))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Refuses an amend of HEAD while it is being pushed. */
    public static void refuseAmend(Repository r) {
        try {
            if (holds(r, r.resolve(Constants.HEAD))) {
                throw new Refusal("The last commit is being pushed, so it cannot be amended now. Wait for the push"
                        + " to end, or make a new commit.");
            }
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}

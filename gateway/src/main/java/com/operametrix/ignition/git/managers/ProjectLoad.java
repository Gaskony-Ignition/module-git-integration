package com.operametrix.ignition.git.managers;

import com.inductiveautomation.ignition.common.gson.JsonObject;
import com.inductiveautomation.ignition.common.gson.JsonParser;

/**
 * Whether what a Git operation wrote is live in the running gateway. The files are in place either way;
 * Ignition reads them in a project scan, which can take longer than the operation waits, or fail. The
 * thread that waited ({@link GitProjectManager}) leaves a sentence here, and whoever answers for the
 * operation takes it, so none answers plain success for a project that is not live.
 */
public final class ProjectLoad {

    static final String READING = "The files are in place, but the gateway is still reading its projects, so it may"
            + " still run the version before. The change goes live when it has read them.";

    private static final ThreadLocal<String> NOTE = new ThreadLocal<>();

    private ProjectLoad() {
    }

    static String failed(String reason) {
        return "The files are in place, but the gateway could not read its projects (" + reason + "), so it may still"
                + " run the version before. The gateway log has the detail.";
    }

    /** {@code known}: the gateway had the project before; it then keeps the whole of it as it was. */
    static String unreadable(String project, String reason, boolean known) {
        return project + "'s project.json cannot be read (" + reason + "), so the gateway "
                + (known ? "still runs the version before." : "does not show the project.")
                + " Put the file right before the gateway is restarted: Ignition does not start with one it cannot read.";
    }

    /** Nothing loads while one project.json on the gateway is unreadable, whichever project's it is. */
    static String held(java.util.List<String> stale, java.util.List<String> broken) {
        return "The files are in place, but the gateway still runs the version before of " + String.join(", ", stale)
                + ": Ignition loads no project while the project.json of " + String.join(", ", broken)
                + " cannot be read, and does not start with it either. Put that file right first.";
    }

    /** Nothing loads either while a folder has a name Ignition cannot decode ({@link FolderNames}). */
    static String named(java.util.List<String> stale, String project, String folder) {
        String stored = FolderNames.stored(folder);
        return "The files are in place, but the gateway still runs the version before of " + String.join(", ", stale)
                + ": Ignition loads no project while " + project + " has the folder " + folder + ", whose name it cannot"
                + " read, and does not start with it either. Rename it to " + FolderNames.last(stored)
                + " in data/projects/" + project + ", or install a release of " + project + ", which replaces it.";
    }

    /** {@code text} null: everything is live. */
    static void note(String text) {
        NOTE.set(text == null ? "" : text);
    }

    /** What this thread's last load left to say, or null when everything is live; it stays. */
    public static String peek() {
        String note = NOTE.get();
        return note == null || note.isEmpty() ? null : note;
    }

    /** {@link #peek}, once: also called before an operation, to drop what an earlier one left. */
    public static String take() {
        String note = peek();
        NOTE.remove();
        return note;
    }

    /** {@link #take}, but "" when something was loaded and is live, and null only when nothing was loaded. */
    public static String takeLoaded() {
        String note = NOTE.get();
        NOTE.remove();
        return note;
    }

    /** A route's JSON answer with {@code live: false} and the {@code note} added when there is one. */
    public static Object answer(Object json, String note) {
        if (note == null || !(json instanceof String s)) {
            return json;
        }
        JsonObject o = JsonParser.parseString(s).getAsJsonObject();
        o.addProperty("live", false);
        o.addProperty("note", note);
        return o.toString();
    }
}

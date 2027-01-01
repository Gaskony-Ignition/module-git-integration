package com.operametrix.ignition.git.automation;

import com.inductiveautomation.ignition.common.gson.Gson;
import com.inductiveautomation.ignition.common.gson.JsonObject;
import com.inductiveautomation.ignition.gateway.dataroutes.RequestContext;
import com.operametrix.ignition.git.managers.GitManager;
import com.operametrix.ignition.git.managers.GitProjectManager;
import com.operametrix.ignition.git.managers.ProjectLoad;
import com.operametrix.ignition.git.records.GitProjectsConfigRecord;
import com.operametrix.ignition.git.records.GitRemoteCredentialsRecord;
import com.operametrix.ignition.git.records.GitRunnerRecord;
import com.operametrix.ignition.git.records.GitSyncRecord;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * The route a runner calls in repo-updates mode: pull the named project's branch now.
 *
 * <p>Access control is {@link RunnerAuth}; everything the session would normally do is done
 * there instead, before the body is read.
 *
 * <p>Unlike the webhook this replaced, the caller is on the local network — the runner dials out
 * to GitHub and is handed the job over its own connection, so nothing about this route needs to
 * be reachable from the internet.
 */
public final class RunnerTrigger {

    private static final Logger logger = LoggerFactory.getLogger(RunnerTrigger.class);

    /** Bodies above this are refused unread. The real body is a few dozen bytes. */
    private static final int MAX_BODY_BYTES = 64 * 1024;

    private RunnerTrigger() {
    }

    public static Object handle(RequestContext req, HttpServletResponse resp) {
        String rejected = RunnerAuth.reject(req, resp);
        if (rejected != null) {
            return rejected;
        }

        String project;
        try {
            byte[] body = RunnerAuth.readBody(req, MAX_BODY_BYTES);
            JsonObject o = new Gson().fromJson(new String(body, StandardCharsets.UTF_8),
                    JsonObject.class);
            project = o != null && o.has("project") && !o.get("project").isJsonNull()
                    ? o.get("project").getAsString() : null;
        } catch (IllegalStateException tooBig) {
            resp.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
            return "{\"error\":\"body too large\"}";
        } catch (Exception e) {
            resp.setStatus(HttpServletResponse.SC_BAD_REQUEST);
            return "{\"error\":\"body is not JSON\"}";
        }

        if (GitManager.combined()) {
            return combined(resp, project);
        }

        if (project == null || project.isBlank()) {
            resp.setStatus(HttpServletResponse.SC_BAD_REQUEST);
            return "{\"error\":\"no project named\"}";
        }

        String refused = refuse(project, GitRunnerRecord.MODE_REPO);
        if (refused != null) {
            resp.setStatus(HttpServletResponse.SC_CONFLICT);
            JsonObject o = new JsonObject();
            o.addProperty("error", refused);
            return o.toString();
        }

        // A Scheduled sync record, when one exists, says which branch and credential to use.
        // Without one the project's own checked-out branch and remote are used.
        GitSyncRecord sync = GitSyncRecord.findByProject(project);
        if (sync == null) {
            sync = fromProject(project);
        }
        if (sync == null) {
            resp.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return "{\"error\":\"'" + project + "' is not a git repository with a remote on this gateway\"}";
        }

        try {
            // Runs even when the scheduled timer is off: that says "pull on demand only".
            ProjectLoad.take();
            String result = SyncScheduler.syncForRunner(sync);
            if (result.equals("up to date")) {
                // What came in before may not be live yet, as after a first call answered 500.
                GitProjectManager.loadIfStale(project);
            }
            String note = ProjectLoad.take();
            logger.info("Runner requested a sync of '{}': {}", project, result);
            JsonObject o = new JsonObject();
            // syncNow reports a failed pull as a result, not an exception; the workflow step
            // must still fail, as it does in the Combined layout.
            o.addProperty("ok", !result.startsWith("failed") && !notMerged(result) && note == null);
            o.addProperty("project", project);
            o.addProperty("result", result);
            live(o, result, note);
            if (result.startsWith("failed") || note != null) {
                resp.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            } else if (notMerged(result)) {
                // The workflow step fails, so the run shows the gateway did not take it.
                resp.setStatus(HttpServletResponse.SC_CONFLICT);
            }
            return o.toString();
        } catch (Exception e) {
            logger.warn("Runner-requested sync of '{}' failed.", project, e);
            resp.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            JsonObject o = new JsonObject();
            o.addProperty("ok", false);
            o.addProperty("error", String.valueOf(e.getMessage()));
            return o.toString();
        }
    }

    /**
     * Combined layout: there is one repository, so a repo update pulls the gateway's branch whatever
     * project the workflow names. Opt-in is the gateway delivery set to Runner — repo updates.
     */
    private static Object combined(HttpServletResponse resp, String project) {
        if (!com.operametrix.ignition.git.managers.ConfigSync.get().runner()) {
            resp.setStatus(HttpServletResponse.SC_CONFLICT);
            return "{\"error\":\"this gateway keeps every project in one repository; set its delivery to"
                    + " Runner - repo updates (Configure versioning) first\"}";
        }
        ProjectLoad.take();
        String result = com.operametrix.ignition.git.managers.ConfigSync.syncNow();
        if (result.equals("up to date")) {
            GitProjectManager.loadIfStale(null);
        }
        String note = ProjectLoad.take();
        logger.info("Runner requested a pull of the gateway repository: {}", result);
        JsonObject o = new JsonObject();
        o.addProperty("ok", !result.startsWith("failed") && !notMerged(result) && note == null);
        if (project != null) {
            o.addProperty("project", project);
        }
        o.addProperty("result", result);
        live(o, result, note);
        if (result.startsWith("failed") || note != null) {
            resp.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
        } else if (notMerged(result)) {
            resp.setStatus(HttpServletResponse.SC_CONFLICT);
        }
        return o.toString();
    }

    /**
     * {@code live}: whether the gateway runs what the branch holds, for the workflow to test. A pull whose
     * projects are not live yet fails the step, as a release does, with the reason in {@code error}.
     */
    private static void live(JsonObject o, String result, String note) {
        String r = result.toLowerCase(java.util.Locale.ROOT);
        o.addProperty("live", note == null && (r.equals("up to date") || r.startsWith("pulled ")
                || r.startsWith("replaced") || r.startsWith("rolled back")));
        if (note != null) {
            o.addProperty("error", note);
        }
    }

    /** A refusal by "Only deliver commits merged on GitHub". */
    private static boolean notMerged(String result) {
        return result.startsWith("Not merged through GitHub");
    }

    /**
     * An unsaved sync setting built from the project itself: its checked-out branch, its remote,
     * and the user whose stored credential that remote already uses. Null when the project is not
     * a repository with a remote.
     */
    static GitSyncRecord fromProject(String project) {
        GitProjectManager.ProjectStatus status = GitProjectManager.listProjectStatus().stream()
                .filter(p -> p.name().equals(project) && p.versioned()
                        && p.remoteUrl() != null && !p.remoteUrl().isBlank())
                .findFirst().orElse(null);
        if (status == null) {
            return null;
        }
        String remote = status.remoteName() == null ? "origin" : status.remoteName();

        String user = GitRunnerRecord.get().getIgnitionUser();
        GitProjectsConfigRecord reg = GitProjectsConfigRecord.findByProjectName(project);
        if (reg != null) {
            user = GitRemoteCredentialsRecord.listByProject(reg.getId()).stream()
                    .filter(c -> remote.equals(c.getRemoteName())
                            && (c.getHttpsCredentialId() > 0 || c.getSshKeyId() > 0))
                    .map(GitRemoteCredentialsRecord::getIgnitionUser)
                    .findFirst().orElse(user);
        }

        GitSyncRecord s = new GitSyncRecord();
        s.setProject(project);
        s.setEnabled(false);
        s.setRemoteName(remote);
        String branch = status.branch();
        s.setBranch(branch == null || branch.contains("(detached)") ? "" : branch);
        s.setIgnitionUser(user);
        return s;
    }

    /**
     * Why the runner may not deliver to this project by {@code mode}, or null when it may. Both
     * runner routes share it: delivery is opt-in, so the project must exist here and be set to
     * exactly this delivery on the Projects tab.
     */
    static String refuse(String project, String mode) {
        if (!project.matches("[A-Za-z0-9_-]+")) {
            return "not a project name: letters, digits, _ and - only";
        }
        if (!Files.isRegularFile(
                GitManager.getProjectFolderPath(project).resolve("project.json"))) {
            return "there is no project '" + project + "' on this gateway; create it, then set its"
                    + " delivery on the Projects tab";
        }
        com.operametrix.ignition.git.managers.PolicyGate.Refused policy =
                com.operametrix.ignition.git.managers.PolicyGate.decideDelivery(
                        com.operametrix.ignition.git.records.GitPolicyRecord.get(),
                        com.operametrix.ignition.git.records.ModeStore.activeMode().orElse(null), "runner");
        if (policy != null) {
            return policy.getMessage();
        }
        if (!mode.equals(GitRunnerRecord.get().chosenMode(project))) {
            return "'" + project + "' is not set to runner "
                    + (GitRunnerRecord.MODE_RELEASE.equals(mode) ? "release" : "repo updates")
                    + " on this gateway (Projects tab, Delivery)";
        }
        return null;
    }
}

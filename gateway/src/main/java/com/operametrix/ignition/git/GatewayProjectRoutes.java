package com.operametrix.ignition.git;

import static com.operametrix.ignition.git.GatewayHook.actor;
import static com.operametrix.ignition.git.GatewayHook.aheadBehind;
import static com.operametrix.ignition.git.GatewayHook.autoRenameMaster;
import static com.operametrix.ignition.git.GatewayHook.getContext;
import static com.operametrix.ignition.git.GatewayHook.webUser;
import com.operametrix.ignition.git.automation.GitAudit;
import com.operametrix.ignition.git.automation.GitEvent;
import com.operametrix.ignition.git.automation.GitEvents;
import com.operametrix.ignition.git.automation.SyncScheduler;
import com.operametrix.ignition.git.records.GitProjectsConfigRecord;
import com.operametrix.ignition.git.records.GitRunnerRecord;
import com.operametrix.ignition.git.records.ModeStore;
import com.operametrix.ignition.git.managers.PracticeProject;
import com.operametrix.ignition.git.managers.ProjectRemote;
import com.operametrix.ignition.git.managers.Refusal;
import com.operametrix.ignition.git.managers.PolicyGate;
import com.operametrix.ignition.git.records.GitSyncRecord;
import com.operametrix.ignition.git.records.GitRemoteCredentialsRecord;
import com.operametrix.ignition.git.records.GitUserHttpsCredentialRecord;
import com.operametrix.ignition.git.records.GitUserSshKeyRecord;
import com.operametrix.ignition.git.managers.CredentialCheck;
import com.operametrix.ignition.git.managers.DataDirGitManager;
import com.operametrix.ignition.git.managers.GitManager;
import com.operametrix.ignition.git.managers.SafePaths;
import com.inductiveautomation.ignition.common.gson.Gson;
import com.inductiveautomation.ignition.common.gson.JsonArray;
import com.inductiveautomation.ignition.common.gson.JsonObject;
import com.inductiveautomation.ignition.gateway.dataroutes.RequestContext;
import com.operametrix.ignition.git.managers.GitProjectManager;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.List;

/** Handlers for Git ignore, the project list, delivery and the runner. */
public abstract class GatewayProjectRoutes extends GatewayRemoteRoutes {

    /**
     * One directory level of the data dir with each entry's exclusion state. Lazy on purpose — the
     * big directories in a data dir (db, logs, caches) are exactly the excluded ones, so walking
     * eagerly would cost the most where it buys the least.
     */
    Object handleTree(RequestContext req, HttpServletResponse resp) {
        try {
            String path = req.getParameter("path");
            JsonArray arr = new JsonArray();
            for (DataDirGitManager.TreeEntry e : DataDirGitManager.listTree(path)) {
                arr.add(treeJson(e));
            }
            JsonObject out = new JsonObject();
            out.addProperty("path", path == null ? "" : path);
            out.add("entries", arr);
            return out.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    Object handleTreeSearch(RequestContext req, HttpServletResponse resp) {
        try {
            DataDirGitManager.SearchResult res =
                    DataDirGitManager.searchTree(req.getParameter("q"));
            JsonArray arr = new JsonArray();
            for (DataDirGitManager.TreeEntry e : res.entries()) {
                arr.add(treeJson(e));
            }
            JsonObject out = new JsonObject();
            out.add("entries", arr);
            out.addProperty("truncated", res.truncated());
            return out.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    static JsonObject treeJson(DataDirGitManager.TreeEntry e) {
        JsonObject o = new JsonObject();
        o.addProperty("name", e.name());
        o.addProperty("path", e.path());
        o.addProperty("directory", e.directory());
        o.addProperty("excluded", e.excluded());
        o.addProperty("tracked", e.tracked());
        o.addProperty("rule", e.rule());
        o.addProperty("ownRule", e.ownRule());
        o.addProperty("childState", e.childState());
        o.addProperty("reincludable", e.reincludable());
        return o;
    }

    Object handleGetIgnore(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject o = new JsonObject();
            o.addProperty("text", DataDirGitManager.readIgnoreFile());
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /**
     * Two shapes, so the tree never has to reconstruct a file it did not author: {@code {text}}
     * replaces {@code .gitignore} wholesale (the source view), while {@code {exclude, include}}
     * applies tick/untick edits by appending to the managed block.
     */
    Object handleSaveIgnore(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            JsonObject out = new JsonObject();
            if (body.has("text") && !body.get("text").isJsonNull()) {
                DataDirGitManager.writeIgnoreFile(body.get("text").getAsString());
                out.addProperty("untracked", 0);
            } else {
                int untracked = DataDirGitManager.applyIgnoreEdits(
                        stringList(body, "exclude"), stringList(body, "include"));
                out.addProperty("untracked", untracked);
            }
            // A .gitignore write is a plain file change, so ConfigAutoCommitter — which listens for
            // config RESOURCE changes — never sees it. Without this the edit sat uncommitted until
            // something else happened to commit, and a newly included file showed as "not yet
            // committed" indefinitely.
            DataDirGitManager.commitAllIfDirty("Updated .gitignore");
            out.addProperty("success", true);
            return out.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    static List<String> stringList(JsonObject body, String key) {
        List<String> out = new ArrayList<>();
        if (body.has(key) && body.get(key).isJsonArray()) {
            for (var el : body.getAsJsonArray(key)) {
                out.add(el.getAsString());
            }
        }
        return out;
    }

    /**
     * Delete a stored credential. Only the acting user's own credentials can be removed — the
     * records are per-user and a gateway admin editing someone else's would break their remotes
     * without telling them.
     */
    Object handleRemoveCredential(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            String type = optString(body, "type");
            long id = body.get("id").getAsLong();
            String actor = actor(req);
            if ("SSH".equalsIgnoreCase(type)) {
                GitUserSshKeyRecord record = GitUserSshKeyRecord.findByIdAndUser(id, actor);
                if (record == null) {
                    throw new RuntimeException("No such SSH key for this user.");
                }
                record.delete();
                GitAudit.record(GitAudit.CREDENTIAL_REMOVED, actor, null, null, null,
                        "SSH key '" + record.getKeyName() + "'");
            } else if ("HTTPS".equalsIgnoreCase(type)) {
                GitUserHttpsCredentialRecord record =
                        GitUserHttpsCredentialRecord.findByIdAndUser(id, actor);
                if (record == null) {
                    throw new RuntimeException("No such credential for this user.");
                }
                record.delete();
                GitAudit.record(GitAudit.CREDENTIAL_REMOVED, actor, null, null, null,
                        "HTTPS credential " + record.getUserName() + "@" + record.getHostPattern());
            } else {
                throw new RuntimeException("Unknown credential type: " + type);
            }
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** Every project on the gateway with its git state — see GitProjectManager#listProjectStatus. */
    Object handleProjects(RequestContext req, HttpServletResponse resp) {
        try {
            List<GitProjectManager.ProjectStatus> projects = GitProjectManager.listProjectStatus();
            // A mode outliving its project would be inherited by the next project created under
            // that name, which is a delivery nobody chose. A project the platform still has counts
            // as present: a runner release deletes the folder before moving the new one in.
            if (!ModeStore.reading()) {
                List<String> present = new ArrayList<>(projects.stream()
                        .map(GitProjectManager.ProjectStatus::name).toList());
                present.addAll(getContext().getProjectManager().getNames());
                synchronized (GitRunnerRecord.EDIT_LOCK) {
                    GitRunnerRecord fresh = GitRunnerRecord.get();
                    if (!fresh.pruneMissing(present).isEmpty()) {
                        fresh.save();
                    }
                }
            }
            GitRunnerRecord runner = GitRunnerRecord.get();
            boolean runnerOn = runner.isEnabled() && runner.hasToken();

            JsonArray arr = new JsonArray();
            // Combined: every project is the one repository, so ask once.
            Map<Path, int[]> tracking = new HashMap<>();
            for (GitProjectManager.ProjectStatus p : projects) {
                JsonObject o = new JsonObject();
                o.addProperty("name", p.name());
                o.addProperty("title", p.title());
                o.addProperty("versioned", p.versioned());
                if (PracticeProject.is(p.name())) {
                    o.addProperty("practice", true);
                }
                o.addProperty("branch", p.branch());
                if (p.versioned() && p.branch() != null) {
                    int[] ab = tracking.computeIfAbsent(GitManager.repoFor(p.name()).root(),
                            r -> {
                                int[] x = aheadBehind(r);
                                return x == null ? new int[0] : x;
                            });
                    if (ab.length == 2) {
                        o.addProperty("ahead", ab[0]);
                        o.addProperty("behind", ab[1]);
                    }
                }
                o.addProperty("remoteName", p.remoteName());
                o.addProperty("remoteUrl", p.remoteUrl());
                o.addProperty("changes", p.changes());
                o.addProperty("error", p.error());
                o.addProperty("imagePrefix", GitProjectsConfigRecord.imagePrefixFor(p.name()));
                o.addProperty("credentialIssue", CredentialCheck.issueFor(p.name()));
                // The signed-in user's credential on this project's remote, so the drawer shows it
                // instead of an empty pick (credentials are per user, per project remote).
                String viewer = webUser(req).orElse(null);
                GitProjectsConfigRecord pr = viewer == null ? null : GitProjectsConfigRecord.findByProjectName(p.name());
                GitRemoteCredentialsRecord mine = pr == null || p.remoteName() == null ? null
                        : GitRemoteCredentialsRecord.findByProjectUserRemote(pr.getId(), viewer, p.remoteName());
                // SSH keys and HTTPS credentials number separately, so the id alone is ambiguous.
                if (mine != null && mine.getHttpsCredentialId() > 0) {
                    o.addProperty("credentialId", mine.getHttpsCredentialId());
                    o.addProperty("credentialType", "https");
                } else if (mine != null && mine.getSshKeyId() > 0) {
                    o.addProperty("credentialId", mine.getSshKeyId());
                    o.addProperty("credentialType", "ssh");
                }
                if (!GitManager.combinedFor(p.name()) && p.versioned() && p.remoteUrl() != null
                        && !p.remoteUrl().isBlank()) {
                    // Whose credential Changes' Fetch, Pull and Push use, or why there is none.
                    try {
                        o.addProperty("remoteUser", ProjectRemote.credentialUser(p.name(),
                                p.remoteName() == null ? "origin" : p.remoteName()));
                    } catch (Refusal r) {
                        o.addProperty("remoteUserIssue", r.getMessage());
                    }
                    GitSyncRecord s0 = GitSyncRecord.findByProject(p.name());
                    o.addProperty("renameMaster", autoRenameMaster(GitManager.repoFor(p.name()).root(),
                            s0 != null && s0.isEnabled() && !s0.getBranch().isBlank() ? s0.getBranch() : null,
                            p.name()));
                }

                // A runner delivery on a runner nobody switched on delivers nothing; say so.
                o.addProperty("runnerEnabled", runnerOn);
                GitSyncRecord sync = GitSyncRecord.findByProject(p.name());
                o.addProperty("delivery", deliveryOf(runner, sync, p.name()));
                o.addProperty("keepProjectProperties", runner.keepsProjectProperties(p.name()));
                o.addProperty("syncBranch", sync == null ? "" : sync.getBranch());
                o.addProperty("syncIntervalSeconds", sync == null
                        ? GitSyncRecord.DEFAULT_INTERVAL_SECONDS : sync.getIntervalSeconds());
                o.addProperty("syncUser", sync == null ? "" : sync.getIgnitionUser());
                o.addProperty("syncFrom", sync == null ? null : sync.definedIn());
                // The sync record's resource name, for the platform's resource routes (row ⋮).
                o.addProperty("syncId", sync == null ? null : String.valueOf(sync.getId()));
                o.add("syncDefined", sync == null ? new JsonArray()
                        : definedJson(GitSyncRecord.TYPE, String.valueOf(sync.getId())));
                arr.add(o);
            }
            JsonObject out = new JsonObject();
            out.addProperty("layout", GitManager.combined() ? "combined" : "separate");
            out.add("projects", arr);
            out.add("imageFolders", imageStoreFolders());
            return out.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /**
     * Writes the project's configured image folder into its repository.
     *
     * <p>The same snapshot the Designer's Commit panel offers. It belongs here too because this is
     * where the folder is chosen — configuring a prefix on the gateway and then having to open a
     * Designer to act on it is a split nobody would design on purpose.
     */
    Object handleSnapshotImages(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            String project = optString(body, "project");
            if (project == null || project.isBlank()) {
                throw new RuntimeException("A project name is required.");
            }
            boolean ok = scriptModule.snapshotImages(project.trim());
            JsonObject o = new JsonObject();
            o.addProperty("ok", ok);
            o.addProperty("imagePrefix", GitProjectsConfigRecord.imagePrefixFor(project.trim()));
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /**
     * Top-level folders in the gateway image store, so the Projects tab can offer them rather than
     * asking someone to type a path they have to go and look up.
     */
    JsonArray imageStoreFolders() {
        JsonArray out = new JsonArray();
        com.operametrix.ignition.git.managers.GitImageManager.listFolders().forEach(out::add);
        return out;
    }


    /**
     * Set which image-store folder a project versions. Empty means none, which is the default.
     */
    Object handleProjectImages(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            String project = optString(body, "project");
            if (project == null || project.isBlank()) {
                throw new RuntimeException("A project name is required.");
            }
            GitProjectsConfigRecord record = GitProjectsConfigRecord.findByProjectName(project.trim());
            if (record == null) {
                throw new RuntimeException("Project '" + project.trim() + "' is not under version control.");
            }
            String prefix = optString(body, "imagePrefix");
            record.setImagePrefix(prefix == null ? "" : prefix);
            record.save();
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("imagePrefix", record.getImagePrefix());
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /**
     * Put a project under version control: clone when a URL is given, otherwise initialise a local
     * repository. The same two paths the Designer's setup wizard offers, so a gateway admin can do
     * it before anyone opens a Designer.
     */
    Object handleProjectInit(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            String project = optString(body, "project");
            if (project == null || project.isBlank()) {
                throw new RuntimeException("A project name is required.");
            }
            String url = optString(body, "url");
            String actor = actor(req);
            // The drawer sends its delivery with the init, so leaving the page mid-save cannot
            // leave a linked project with Delivery Off. Checked first, so a bad value inits nothing.
            String delivery = body.has("delivery") ? checkDelivery(body) : null;
            boolean ok;
            // A remote with commits replaces the project's files; the folder backup made first is named back.
            String name = SafePaths.projectName(project.trim());
            List<String> before = com.operametrix.ignition.git.managers.ProjectBackup.list(name);
            if (url == null || url.isBlank()) {
                ok = scriptModule.initializeLocalProject(project, actor);
            } else {
                PolicyGate.checkHost(url.trim());
                long sshKeyId = body.has("sshKeyId") && !body.get("sshKeyId").isJsonNull()
                        ? body.get("sshKeyId").getAsLong() : 0L;
                long httpsId = body.has("httpsCredentialId") && !body.get("httpsCredentialId").isJsonNull()
                        ? body.get("httpsCredentialId").getAsLong() : 0L;
                ok = scriptModule.initializeProject(project, url.trim(), actor, sshKeyId, httpsId,
                        optString(body, "branch"));
                if (ok && (sshKeyId > 0 || httpsId > 0)) {
                    CredentialCheck.checkSoon(sshKeyId > 0 ? "SSH" : "HTTPS",
                            sshKeyId > 0 ? sshKeyId : httpsId);
                }
            }
            if (ok && delivery != null) {
                applyDelivery(body, project, delivery, actor);
            }
            JsonObject o = new JsonObject();
            o.addProperty("ok", ok);
            String backup = newBackup(before, com.operametrix.ignition.git.managers.ProjectBackup.list(name));
            if (backup != null) {
                o.addProperty("backup", backup);
            }
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** The newest folder backup in {@code after} that was not in {@code before}, else null. */
    static String newBackup(List<String> before, List<String> after) {
        for (String b : after) {
            if (!before.contains(b)) {
                return b;
            }
        }
        return null;
    }

    /** Attach or replace a project's remote, with the credential it should authenticate with. */
    /**
     * Attaches a stored credential to a project's remote.
     *
     * <p>Without this the Projects tab could set a remote it could never authenticate to: the
     * credential association lived only in the Designer's Remotes popup, so a project set up
     * entirely from the gateway page still needed a Designer before it could fetch or push.
     * Auth type follows the remote's URL, so exactly one of the two ids is meaningful; passing
     * zero for both clears the association.
     */
    Object handleProjectCredential(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            String project = optString(body, "project");
            if (project == null || project.isBlank()) {
                throw new RuntimeException("A project is required.");
            }
            String remoteName = optString(body, "remoteName");
            if (remoteName == null || remoteName.isBlank()) {
                remoteName = "origin";
            }
            // Always the signed-in user's own record, and only one of their own credentials.
            String owner = actor(req);
            long sshKeyId = optLong(body, "sshKeyId");
            long httpsCredentialId = optLong(body, "httpsCredentialId");
            boolean ok = scriptModule.setRemoteCredentialRefImpl(
                    project, remoteName, owner, sshKeyId, httpsCredentialId);
            if (!ok) {
                throw new RuntimeException(
                        "Could not attach the credential — check the gateway log.");
            }
            CredentialCheck.checkSoon(sshKeyId > 0 ? "SSH" : "HTTPS",
                    sshKeyId > 0 ? sshKeyId : httpsCredentialId);
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    Object handleProjectRemote(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            String project = optString(body, "project");
            String name = optString(body, "name");
            String url = optString(body, "url");
            if (project == null || project.isBlank() || url == null || url.isBlank()) {
                throw new RuntimeException("A project and a remote URL are required.");
            }
            List<String> remotes = GitManager.listRemotes(GitManager.repoFor(project.trim()).root()).stream()
                    .map(r -> r[0]).toList();
            // Not named: origin, or the project's only remote when that has another name.
            String remoteName = name != null && !name.isBlank() ? name.trim()
                    : remotes.size() == 1 ? remotes.get(0) : "origin";
            // Changing the one there is: added again, git kept both addresses and pushed to each.
            boolean there = remotes.contains(remoteName);
            boolean ok = there ? scriptModule.setRemoteUrl(project, remoteName, url.trim(), actor(req))
                    : scriptModule.addRemote(project, remoteName, url.trim(), actor(req));
            JsonObject o = new JsonObject();
            o.addProperty("ok", ok);
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    // ── Delivery and logs ─────────────────────────────────────────────────────────────────────────────

    /** The Logs tab: the last events, and how many fired and failed since the gateway started. */
    Object handleGetEvents(RequestContext req, HttpServletResponse resp) {
        try {
            JsonArray log = new JsonArray();
            for (GitEvent e : GitEvents.recent()) {
                JsonObject eo = new JsonObject();
                eo.addProperty("type", e.type());
                eo.addProperty("outcome", e.outcome());
                eo.addProperty("scope", e.scope());
                eo.addProperty("project", e.project());
                eo.addProperty("user", e.user());
                eo.addProperty("branch", e.branch());
                eo.addProperty("remote", e.remote());
                eo.addProperty("commit", e.commit());
                eo.addProperty("message", e.message());
                eo.addProperty("fileCount", e.files().size());
                eo.addProperty("timestamp", e.timestamp());
                log.add(eo);
            }
            GitEvents.Stats stats = GitEvents.stats();
            JsonObject so = new JsonObject();
            so.addProperty("fired", stats.fired());
            so.addProperty("failures", stats.failures());

            JsonObject o = new JsonObject();
            o.add("log", log);
            o.add("stats", so);
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    Object handleClearEvents(RequestContext req, HttpServletResponse resp) {
        try {
            GitEvents.clearLog();
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** off, runner-release, runner-repo, sync-pull or sync-replace — the one answer per project. */
    static String deliveryOf(GitRunnerRecord runner, GitSyncRecord sync, String project) {
        String mode = runner.chosenMode(project);
        if (GitRunnerRecord.MODE_RELEASE.equals(mode)) {
            return "runner-release";
        }
        if (GitRunnerRecord.MODE_REPO.equals(mode)) {
            return "runner-repo";
        }
        if (sync != null && sync.isEnabled()) {
            return sync.isReplace() ? "sync-replace" : "sync-pull";
        }
        return "off";
    }

    /**
     * Sets how a project receives changes. The runner's mode and the sync record are written
     * together so they can never both claim the project: the runner delivers only to a project
     * whose mode is set, and the scheduler only runs an enabled sync record.
     */
    Object handleSaveDelivery(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            String project = SafePaths.projectName(optString(body, "project"));
            String delivery = checkDelivery(body);
            applyDelivery(body, project, delivery, actor(req));
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("delivery", delivery);
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    static String checkDelivery(JsonObject body) {
        String delivery = optString(body, "delivery");
        if (!List.of("off", "runner-release", "runner-repo", "sync-pull", "sync-replace")
                .contains(delivery)) {
            throw new RuntimeException("Unknown delivery '" + delivery + "'.");
        }
        PolicyGate.checkDelivery(delivery);
        return delivery;
    }

    static void applyDelivery(JsonObject body, String project, String delivery, String actor) {
        if (GitManager.combined()) {
            // One repository: pulls are the gateway's delivery. A release still replaces one
            // project. The project's sync record is left as it was, for a switch back to Separate.
            if (!delivery.equals("off") && !delivery.equals("runner-release")) {
                throw new RuntimeException("In the Combined layout a project's delivery is Off or Runner —"
                        + " release; pulls are set once for the gateway (Configure versioning › Delivery).");
            }
            synchronized (GitRunnerRecord.EDIT_LOCK) {
                GitRunnerRecord runner = GitRunnerRecord.get();
                if (delivery.equals("off")) {
                    runner.clearMode(project);
                } else {
                    runner.setMode(project, GitRunnerRecord.MODE_RELEASE);
                }
                keepProjectProperties(body, runner, project);
                runner.save();
            }
            return;
        }
        boolean pulls = delivery.startsWith("sync-") || delivery.equals("runner-repo");
        if (pulls) {
            // The list only holds folders with a root project.json, so a missing row is not
            // a missing remote.
            GitProjectManager.ProjectStatus status = GitProjectManager.listProjectStatus().stream()
                    .filter(p -> p.name().equals(project)).findFirst().orElse(null);
            if (status == null) {
                throw new RuntimeException("'" + project + "' has no project.json at the root of its"
                        + " folder, so it is not an Ignition project as checked out.");
            }
            if (status.remoteUrl() == null || status.remoteUrl().isBlank()) {
                throw new RuntimeException("'" + project + "' has no remote to pull from; set one first.");
            }
        }

        // Unattended, so it authenticates as a named user's stored credential rather than whoever
        // is in a Designer: the admin saving it (the default), or the owner already set. Naming
        // anyone else would let this admin's delivery use that user's credential.
        String owner = null;
        if (pulls) {
            owner = optString(body, "ignitionUser");
            owner = owner == null || owner.isBlank() ? actor : owner.trim();
            if (owner == null) {
                throw new SecurityException("Sign in to set a delivery that pulls.");
            }
            GitSyncRecord existing = GitSyncRecord.findByProject(project);
            String current = existing == null ? null : existing.getIgnitionUser();
            if (!owner.equalsIgnoreCase(actor) && (current == null || !owner.equalsIgnoreCase(current))) {
                throw new SecurityException("A delivery can authenticate as you (" + actor + ") or as the user"
                        + " already set" + (current == null || current.isBlank() ? "" : " (" + current + ")")
                        + ", not as '" + owner + "'. That user can set it themselves.");
            }
        }

        synchronized (GitRunnerRecord.EDIT_LOCK) {
            GitRunnerRecord runner = GitRunnerRecord.get();
            switch (delivery) {
                case "runner-release" -> runner.setMode(project, GitRunnerRecord.MODE_RELEASE);
                case "runner-repo" -> runner.setMode(project, GitRunnerRecord.MODE_REPO);
                default -> runner.clearMode(project);
            }
            keepProjectProperties(body, runner, project);
            runner.save();
        }

        // The sync record also carries the branch and credential a runner repo update pulls
        // with, so it is kept (disabled) rather than deleted when the timer is not wanted.
        GitSyncRecord sync = GitSyncRecord.findByProject(project);
        if (sync == null && pulls) {
            sync = new GitSyncRecord();
            sync.setProject(project);
        }
        if (sync != null) {
            sync.setEnabled(delivery.startsWith("sync-"));
            if (pulls) {
                sync.setMode(delivery.equals("sync-replace")
                        ? GitSyncRecord.MODE_REPLACE : GitSyncRecord.MODE_PULL);
                sync.setBranch(optString(body, "branch"));
                if (body.has("intervalSeconds")) {
                    sync.setIntervalSeconds((int) optLong(body, "intervalSeconds"));
                }
                if (body.has("remoteName")) {
                    sync.setRemoteName(optString(body, "remoteName"));
                }
                sync.setIgnitionUser(owner);
            }
            sync.save();
        }
    }

    /** Stored whatever the delivery; only Sync — replace and Release read it. Absent leaves it. */
    static void keepProjectProperties(JsonObject body, GitRunnerRecord runner, String project) {
        if (body.has("keepProjectProperties") && !body.get("keepProjectProperties").isJsonNull()) {
            runner.setKeepProjectProperties(project, body.get("keepProjectProperties").getAsBoolean());
        }
    }

    Object handleSaveRunner(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            GitRunnerRecord cfg;
            String issued = null;
            synchronized (GitRunnerRecord.EDIT_LOCK) {
                cfg = GitRunnerRecord.get();
                if (body.has("enabled")) {
                    cfg.setEnabled(body.get("enabled").getAsBoolean());
                }
                // Whoever configures the runner is the fallback credential owner for repo updates.
                cfg.setIgnitionUser(actor(req));

                if (body.has("generateToken") && body.get("generateToken").getAsBoolean()) {
                    issued = cfg.generateToken();
                } else if (body.has("clearToken") && body.get("clearToken").getAsBoolean()) {
                    cfg.setToken(null);
                }
                cfg.save();
            }

            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("hasToken", cfg.hasToken());
            if (issued != null) {
                // The only time this value ever leaves the gateway. It is not recoverable
                // afterwards — a lost token is replaced, not read back.
                o.addProperty("token", issued);
            }
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    Object handleSyncNow(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            String project = optString(body, "project");
            GitSyncRecord cfg = GitSyncRecord.findByProject(project);
            if (cfg == null) {
                throw new RuntimeException("Sync is not configured for '" + project + "'.");
            }
            // A disabled record is kept only for a runner repo update's branch and credential.
            if (!cfg.isEnabled()) {
                throw new RuntimeException("Sync is off for '" + project + "'; set a Sync delivery first.");
            }
            return syncOutcome(SyncScheduler.syncNowWaiting(cfg));
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /**
     * A Sync now result for the page: {@code outcome} is "ok" (pulled, replaced or up to date),
     * "failed", or "warning" (it ran but did not pull: local changes, not merged on GitHub, behind,
     * already running), so a run that changed nothing is not shown as a success.
     */
    static String syncOutcome(String result) {
        String r = result == null ? "" : result;
        String outcome = r.startsWith("failed") ? "failed"
                : r.equals("up to date") || r.startsWith("pulled ") || r.startsWith("replaced, ")
                        || r.startsWith("Pulled ") || r.startsWith("Replaced config") || r.startsWith("Rolled back")
                        ? "ok" : "warning";
        JsonObject o = new JsonObject();
        o.addProperty("ok", !outcome.equals("failed"));
        o.addProperty("outcome", outcome);
        o.addProperty("result", r);
        return o.toString();
    }

    static boolean optBool(JsonObject body, String key) {
        return body.has(key) && !body.get(key).isJsonNull() && body.get(key).getAsBoolean();
    }
}

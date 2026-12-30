package com.operametrix.ignition.git;

import static com.operametrix.ignition.git.GatewayHook.actor;
import static com.operametrix.ignition.git.GatewayHook.gatewayGuarded;
import static com.operametrix.ignition.git.GatewayHook.getContext;
import static com.operametrix.ignition.git.GatewayHook.ok;
import static com.operametrix.ignition.git.GatewayHook.optBool;
import static com.operametrix.ignition.git.GatewayHook.optString;
import static com.operametrix.ignition.git.GatewayHook.readRepo;
import static com.operametrix.ignition.git.GatewayHook.webUser;
import com.operametrix.ignition.git.automation.GitAudit;
import com.operametrix.ignition.git.automation.GitEvent;
import com.operametrix.ignition.git.automation.GitEvents;
import com.operametrix.ignition.git.records.GitConfigRemoteRecord;
import com.operametrix.ignition.git.records.GitProjectsConfigRecord;
import com.operametrix.ignition.git.managers.RefCreate;
import com.operametrix.ignition.git.managers.FileFlow;
import com.operametrix.ignition.git.managers.PracticeProject;
import com.operametrix.ignition.git.managers.PageCommit;
import com.operametrix.ignition.git.managers.PageMerge;
import com.operametrix.ignition.git.managers.PageReset;
import com.operametrix.ignition.git.managers.PageStash;
import com.operametrix.ignition.git.managers.PageUndo;
import com.operametrix.ignition.git.managers.ProjectRemote;
import com.operametrix.ignition.git.managers.PolicyGate;
import com.operametrix.ignition.git.managers.BranchProtection;
import com.operametrix.ignition.git.managers.PullRequests;
import com.operametrix.ignition.git.records.GitSyncRecord;
import com.operametrix.ignition.git.records.GitUserHttpsCredentialRecord;
import com.operametrix.ignition.git.managers.ConfigAutoCommitter;
import com.operametrix.ignition.git.managers.IgnoredChanges;
import com.operametrix.ignition.git.managers.ConfigSync;
import com.operametrix.ignition.git.managers.DataDirGitManager;
import com.operametrix.ignition.git.managers.GitManager;
import com.operametrix.ignition.git.managers.ViewDiff;
import com.operametrix.ignition.git.managers.RepoLocator;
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

/** Handlers for what the Versioning page does to a repository: fetch, pull, history, commit, stash, merge. */
public abstract class GatewayPageActionRoutes extends GatewayRouteBase {

    Object handleConfigFetch(RequestContext req, HttpServletResponse resp) {
        try {
            DataDirGitManager.FetchOutcome fo = DataDirGitManager.fetchConfig();
            DataDirGitManager.Relation r = DataDirGitManager.relation();
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("goneBranch", fo.goneBranch());
            JsonArray pruned = new JsonArray();
            fo.pruned().forEach(pruned::add);
            o.add("pruned", pruned);
            o.addProperty("ahead", DataDirGitManager.aheadCount());
            o.addProperty("behind", r.behind());
            o.addProperty("unrelated", r.unrelated());
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** Resources a person changed that Git ignore keeps out of the repository. */
    Object handleIgnoredChanges(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject o = new JsonObject();
            JsonArray items = new JsonArray();
            List<IgnoredChanges.Item> all = DataDirGitManager.ignoredUserChanges();
            all.stream().limit(50).forEach(i -> {
                JsonObject io = new JsonObject();
                io.addProperty("resource", i.resource().replaceFirst("^config/resources/", ""));
                io.addProperty("actor", i.actor());
                io.addProperty("time", i.time());
                items.add(io);
            });
            o.addProperty("count", all.size());
            o.add("items", items);
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    Object handleIgnoredChangesAck(RequestContext req, HttpServletResponse resp) {
        try {
            DataDirGitManager.acknowledgeIgnoredChanges();
            return ok();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /**
     * Match remote: {@code confirm} false returns what it would discard; true does it. Never a push,
     * so the remote is untouched.
     */
    Object handleMatchRemote(RequestContext req, HttpServletResponse resp) {
        String who = actor(req);
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            boolean confirm = body != null && body.has("confirm") && body.get("confirm").getAsBoolean();
            JsonObject o = new JsonObject();
            if (!confirm) {
                DataDirGitManager.MatchPreview p = DataDirGitManager.matchRemotePreview(who);
                o.addProperty("ok", true);
                o.addProperty("local", p.local());
                o.addProperty("remote", p.remote());
                o.addProperty("head", p.head());
                o.addProperty("previewId", p.id());
                o.addProperty("ahead", p.ahead());
                o.addProperty("behind", p.behind());
                o.addProperty("uncommitted", p.uncommitted());
                o.addProperty("sameContents", p.sameContents());
                o.addProperty("differingFiles", p.differingFiles());
                JsonArray files = new JsonArray();
                p.uncommittedFiles().forEach(files::add);
                o.add("uncommittedFiles", files);
                JsonArray commits = new JsonArray();
                p.commits().forEach(commits::add);
                o.add("commits", commits);
                return o.toString();
            }
            if (!body.has("head") || body.get("head").isJsonNull() || body.get("head").getAsString().isBlank()) {
                throw new IllegalArgumentException("Match remote needs the head from its list: open it again.");
            }
            DataDirGitManager.ReplaceResult r = DataDirGitManager.matchRemote(optString(body, "previewId"),
                    body.get("head").getAsString(), who);
            o.addProperty("ok", true);
            o.addProperty("changed", r.changed());
            o.addProperty("discardedCommits", r.discardedCommits());
            o.addProperty("discardedChanges", r.discardedChanges());
            if (r.backup() != null) {
                o.addProperty("backup", r.backup());
            }
            if (r.changed()) {
                String[] hb = DataDirGitManager.headAndBranch();
                String msg = "Matched the remote: discarded " + r.discardedCommits() + " local commit(s) and "
                        + r.discardedChanges() + " uncommitted change(s)";
                GitEvents.fire(GitEvent.of(GitEvent.MATCH).config().user(who).branch(hb[1]).commit(r.commit())
                        .message(msg).files(r.files()).success());
                GitAudit.record(GitAudit.MATCH, who, null, hb[1], r.commit(), msg);
            }
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** Changes' Fetch on a project's own repository, as the project's credential. */
    Object handleProjectFetch(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            ProjectRemote.Fetched f = ProjectRemote.fetch(optString(body, "project"));
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("branch", f.branch());
            o.addProperty("ahead", f.ahead());
            o.addProperty("behind", f.behind());
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** Changes' Pull on a project's own repository; an audit row only when commits came in. */
    Object handleProjectPull(RequestContext req, HttpServletResponse resp) {
        String who = actor(req);
        String project = null;
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            project = optString(body, "project");
            ProjectRemote.Pulled p = ProjectRemote.pull(project, optBool(body, "resolve"));
            if (!p.conflicts().isEmpty()) {
                GitEvents.fire(GitEvent.of(GitEvent.PULL).project(project.trim()).user(who).branch(p.branch())
                        .message(p.message()).files(p.conflicts()).success());
                GitAudit.record(GitAudit.PULL, who, project.trim(), p.branch(), p.commit(), "merge left open on "
                        + p.conflicts().size() + " conflict(s) to resolve; from the Versioning page");
            }
            if (p.changed()) {
                GitProjectManager.importProject(project.trim());
                getContext().getProjectManager().requestScan();
                GitEvents.fire(GitEvent.of(GitEvent.PULL).project(project.trim()).user(who).branch(p.branch())
                        .commit(p.commit()).message(p.message()).success());
                GitAudit.record(GitAudit.PULL, who, project.trim(), p.branch(), p.commit(),
                        p.message() + "; from the Versioning page");
            }
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("changed", p.changed());
            o.addProperty("message", p.message());
            o.addProperty("merging", !p.conflicts().isEmpty());
            JsonArray conflicts = new JsonArray();
            p.conflicts().forEach(conflicts::add);
            o.add("conflicts", conflicts);
            return o.toString();
        } catch (Exception e) {
            if (project != null && !project.isBlank()) {
                GitEvents.fire(GitEvent.of(GitEvent.PULL).project(project.trim()).user(who).failure(GitEvents.reason(e)));
            }
            return error(resp, e);
        }
    }

    /** Changes' Push on a project's own repository: the branch and its new tags, never forced. */
    Object handleProjectPush(RequestContext req, HttpServletResponse resp) {
        String who = actor(req);
        String project = null;
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            project = optString(body, "project");
            ProjectRemote.Pushed p = ProjectRemote.push(project);
            String name = project.trim();
            String url = GitManager.getRemoteUrl(GitManager.repoFor(name).root(), ProjectRemote.target(name).remote());
            String tags = p.tags().isEmpty() ? "" : " with tags " + String.join(", ", p.tags());
            GitEvents.fire(GitEvent.of(GitEvent.PUSH).project(name).user(who).remote(url).branch(p.to())
                    .commit(p.commit()).message("Pushed " + p.from() + " to " + p.to() + tags).success());
            GitAudit.record(GitAudit.PUSH, who, name, p.to(), p.commit(), "remote=" + url + "; from " + p.from()
                    + tags + "; credential of " + p.user() + "; from the Versioning page");
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("from", p.from());
            o.addProperty("to", p.to());
            JsonArray t = new JsonArray();
            p.tags().forEach(t::add);
            o.add("tags", t);
            return o.toString();
        } catch (Exception e) {
            if (project != null && !project.isBlank()) {
                GitEvents.fire(GitEvent.of(GitEvent.PUSH).project(project.trim()).user(who).failure(GitEvents.reason(e)));
            }
            return error(resp, e);
        }
    }

    /** Pull for the gateway repository; an audit row only when commits came in. */
    Object handleConfigPull(RequestContext req, HttpServletResponse resp) {
        String who = actor(req);
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            DataDirGitManager.PullResult r = DataDirGitManager.pullConfig(body != null && optBool(body, "resolve"));
            JsonObject o = new JsonObject();
            if (r.merging()) {
                String[] hb = DataDirGitManager.headAndBranch();
                GitEvents.fire(GitEvent.of(GitEvent.PULL).config().user(who).branch(hb[1]).message(r.note())
                        .files(r.files()).success());
                GitAudit.record(GitAudit.PULL, who, null, hb[1], hb[0], "merge left open on " + r.files().size()
                        + " conflict(s) to resolve; from the Versioning page");
                o.addProperty("ok", true);
                o.addProperty("changed", false);
                o.addProperty("merging", true);
                o.addProperty("message", r.note());
                JsonArray conflicts = new JsonArray();
                r.files().forEach(conflicts::add);
                o.add("conflicts", conflicts);
                return o.toString();
            }
            o.addProperty("ok", r.changed() || "up to date".equals(r.note()));
            o.addProperty("changed", r.changed());
            o.addProperty("message", r.changed() ? r.files().size() + " changed file(s)" : r.note());
            JsonArray files = new JsonArray();
            r.files().forEach(files::add);
            o.add("files", files);
            if (r.changed()) {
                String[] hb = DataDirGitManager.headAndBranch();
                GitEvents.fire(GitEvent.of(GitEvent.PULL).config().user(who).branch(hb[1]).commit(r.commit())
                        .message("Pulled " + r.files().size() + " changed file(s)").files(r.files()).success());
                GitAudit.record(GitAudit.PULL, who, null, hb[1], r.commit(), r.files().size() + " file(s)");
            } else if (!"up to date".equals(r.note())) {
                resp.setStatus(HttpServletResponse.SC_CONFLICT);
                o.addProperty("error", r.note());
            }
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** Update from <branch>: merge origin/<branch> into the gateway repository's checked-out branch. */
    Object handleConfigUpdateFrom(RequestContext req, HttpServletResponse resp) {
        String who = actor(req);
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            String source = optString(body, "branch");
            DataDirGitManager.UpdateResult r = DataDirGitManager.updateFromBranch(source);
            JsonObject o = new JsonObject();
            o.addProperty("ok", !"conflict".equals(r.kind()));
            o.addProperty("kind", r.kind());
            o.addProperty("message", r.message());
            JsonArray files = new JsonArray();
            r.files().forEach(files::add);
            o.add("files", files);
            if ("fast-forward".equals(r.kind()) || "merge".equals(r.kind())) {
                String[] hb = DataDirGitManager.headAndBranch();
                GitEvents.fire(GitEvent.of(GitEvent.PULL).config().user(who).branch(hb[1]).commit(r.commit())
                        .message(r.message()).files(r.files()).success());
                GitAudit.record(GitAudit.PULL, who, null, hb[1], r.commit(),
                        "update from " + source + " (" + r.kind() + ")");
            }
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** Delete a local branch; refuses unmerged, unpushed or protected ones unless forced (not protected). */
    Object handleBranchDelete(RequestContext req, HttpServletResponse resp) {
        String who = webUser(req).orElse("Versioning page");
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            String project = optString(body, "project");
            boolean config = "config".equals(optString(body, "repo"));
            String branch = optString(body, "branch");
            boolean force = body != null && body.has("force") && body.get("force").getAsBoolean();
            PolicyGate.check(PolicyGate.Action.BRANCH_SWITCH);
            if (branch == null || branch.isBlank()) {
                throw new RuntimeException("A branch is required.");
            }
            if (!config && (project == null || project.isBlank())) {
                throw new RuntimeException("A project or repo=config is required.");
            }
            boolean gateway = config || GitManager.combinedFor(project);
            Path root = gateway ? GitManager.getDataFolderPath() : GitManager.repoFor(project.trim()).root();
            Map<String, String> guarded = new HashMap<>();
            if (gateway) {
                guarded.putAll(gatewayGuarded());
            } else {
                GitSyncRecord sync = GitSyncRecord.findByProject(project.trim());
                if (sync != null && sync.isEnabled() && !sync.getBranch().isBlank()) {
                    guarded.put(sync.getBranch(), "sync");
                }
            }
            com.operametrix.ignition.git.managers.BranchHygiene.Result r;
            synchronized (gateway ? DataDirGitManager.lock() : GitManager.lockFor(GitManager.repoFor(project.trim()))) {
                r = GitManager.deleteBranch(root, branch.trim(), force, guarded);
            }
            JsonObject o = new JsonObject();
            o.addProperty("ok", r.ok());
            o.addProperty("kind", r.kind());
            o.addProperty("count", r.count());
            o.addProperty("message", r.message());
            if (r.ok()) {
                GitAudit.record(GitAudit.BRANCH, who, config ? null : project.trim(), branch.trim(), "",
                        "deleted local branch" + (force ? " (forced)" : ""));
            }
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** What a ref write from History acts on: the request's {@code project} or {@code repo: "config"}. */
    record RefTarget(Path root, Object lock, String project, RepoLocator.Repo repo) {
    }

    static RefTarget refTarget(JsonObject body) {
        String project = optString(body, "project");
        boolean config = "config".equals(optString(body, "repo"));
        if (!config && (project == null || project.isBlank())) {
            throw new IllegalArgumentException("A project or repo=config is required.");
        }
        // repoFor checks the name through SafePaths; in Combined it is the gateway repository.
        RepoLocator.Repo repo = config ? new RepoLocator.Repo(GitManager.getDataFolderPath(), "")
                : GitManager.repoFor(project.trim());
        if (!java.nio.file.Files.isDirectory(repo.root().resolve(".git"))) {
            throw new IllegalArgumentException("That repository is not initialised.");
        }
        Object lock = config ? DataDirGitManager.lock() : GitManager.lockFor(repo);
        return new RefTarget(repo.root(), lock, config ? null : project.trim(), repo);
    }

    /** A local branch at a commit picked on History. Checking it out is /branch-checkout's. */
    Object handleCreateBranchAt(RequestContext req, HttpServletResponse resp) {
        String who = webUser(req).orElse("Versioning page");
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            PolicyGate.check(PolicyGate.Action.BRANCH_SWITCH);
            RefTarget t = refTarget(body);
            String name = optString(body, "name");
            String sha = optString(body, "sha");
            synchronized (t.lock()) {
                try (org.eclipse.jgit.api.Git git = GitManager.getGit(t.root())) {
                    RefCreate.branch(git, name, sha);
                    remember(git, t, "branch", who, null, null, null, null, name.trim(), sha.trim(), null);
                }
            }
            GitAudit.record(GitAudit.BRANCH, who, t.project(), name.trim(), sha.trim(), "created local branch");
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("branch", name.trim());
            o.addProperty("message", "Created branch " + name.trim() + " at " + sha.trim().substring(0, 7));
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** A tag at a commit picked on History: annotated when the request carries a message. */
    Object handleCreateTagAt(RequestContext req, HttpServletResponse resp) {
        String who = webUser(req).orElse("Versioning page");
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            PolicyGate.check(PolicyGate.Action.BRANCH_SWITCH);
            RefTarget t = refTarget(body);
            String name = optString(body, "name");
            String sha = optString(body, "sha");
            String message = optString(body, "message");
            boolean annotated = message != null && !message.isBlank();
            synchronized (t.lock()) {
                try (org.eclipse.jgit.api.Git git = GitManager.getGit(t.root())) {
                    RefCreate.tag(git, name, sha, message,
                            new org.eclipse.jgit.lib.PersonIdent(who, GitManager.resolveUserEmail(who)));
                    remember(git, t, "tag", who, null, null, null, null, name.trim(), sha.trim(), null);
                }
            }
            GitAudit.record(GitAudit.BRANCH, who, t.project(), "", sha.trim(),
                    "created " + (annotated ? "annotated" : "lightweight") + " tag " + name.trim());
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("tag", name.trim());
            o.addProperty("message", "Created tag " + name.trim() + " at " + sha.trim().substring(0, 7));
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** Deletes a local tag; a copy already pushed stays on the remote. */
    Object handleDeleteTag(RequestContext req, HttpServletResponse resp) {
        String who = webUser(req).orElse("Versioning page");
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            PolicyGate.check(PolicyGate.Action.BRANCH_SWITCH);
            RefTarget t = refTarget(body);
            String name = optString(body, "name");
            synchronized (t.lock()) {
                try (org.eclipse.jgit.api.Git git = GitManager.getGit(t.root())) {
                    RefCreate.deleteTag(git, name);
                }
            }
            GitAudit.record(GitAudit.BRANCH, who, t.project(), "", "", "deleted local tag " + name.trim());
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("message", "Deleted tag " + name.trim() + " here; a copy already pushed stays on the remote.");
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** The commit panel on Changes: what is uncommitted in the picked repository, and HEAD for an amend. */
    Object handleUncommitted(RequestContext req, HttpServletResponse resp) {
        try {
            RepoLocator.Repo repo = readRepo(req);
            JsonObject o = new JsonObject();
            JsonArray arr = new JsonArray();
            PageCommit.Listing l = PageCommit.uncommitted(repo);
            for (PageCommit.Change c : l.changes()) {
                JsonObject co = new JsonObject();
                co.addProperty("path", c.path());
                co.addProperty("kind", c.kind());
                JsonArray files = new JsonArray();
                c.files().forEach(files::add);
                co.add("files", files);
                arr.add(co);
            }
            if (l.head() != null) {
                JsonObject h = new JsonObject();
                h.addProperty("sha", l.head().sha());
                h.addProperty("message", l.head().message());
                h.addProperty("pushed", l.head().pushed());
                o.add("head", h);
            }
            o.add("changes", arr);
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /**
     * History's File flow: for each resource that differs anywhere, which version is
     * uncommitted, which is in HEAD and which is on the remote copy a push goes to.
     */
    Object handleFileFlow(RequestContext req, HttpServletResponse resp) {
        try {
            RepoLocator.Repo repo = readRepo(req);
            String project = req.getParameter("project");
            String remote = "origin";
            String configured = null;
            if (project != null && !repo.scoped()) {
                GitSyncRecord sync = GitSyncRecord.findByProject(project.trim());
                if (sync != null && sync.getRemoteName() != null && !sync.getRemoteName().isBlank()) {
                    remote = sync.getRemoteName();
                }
            } else {
                GitConfigRemoteRecord rec = GitConfigRemoteRecord.get();
                configured = rec == null ? null : rec.getBranch();
            }
            FileFlow.Flow f;
            try (org.eclipse.jgit.api.Git git = GitManager.getGit(repo.root())) {
                f = FileFlow.of(git, repo, remote, configured);
            }
            JsonObject o = new JsonObject();
            o.addProperty("branch", f.branch());
            o.addProperty("upstream", f.upstream());
            o.addProperty("ahead", f.ahead());
            o.addProperty("behind", f.behind());
            o.addProperty("truncated", f.truncated());
            JsonArray rows = new JsonArray();
            for (FileFlow.Row r : f.rows()) {
                JsonObject ro = new JsonObject();
                ro.addProperty("path", r.path());
                ro.addProperty("base", r.base());
                ro.addProperty("uncommitted", r.uncommitted());
                ro.addProperty("local", r.local());
                ro.addProperty("remote", r.remote());
                rows.add(ro);
            }
            o.add("rows", rows);
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** The practice project: whether it is there, and the coach's steps with which are done. */
    Object handlePractice(RequestContext req, HttpServletResponse resp) {
        try {
            PracticeProject.State st = PracticeProject.state(GitManager.getDataFolderPath());
            JsonObject o = new JsonObject();
            o.addProperty("project", PracticeProject.NAME);
            o.addProperty("exists", st.exists());
            o.addProperty("foreign", st.foreign());
            o.addProperty("branch", st.branch());
            o.addProperty("teammatePushes", st.teammatePushes());
            JsonArray steps = new JsonArray();
            for (PracticeProject.Step x : st.steps()) {
                JsonObject so = new JsonObject();
                so.addProperty("id", x.id());
                so.addProperty("title", x.title());
                so.addProperty("how", x.how());
                so.addProperty("command", x.command());
                so.addProperty("done", x.done());
                steps.add(so);
            }
            o.add("steps", steps);
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** Builds the practice project, or with {@code startOver} rebuilds it, then has the gateway load it. */
    Object handlePracticeCreate(RequestContext req, HttpServletResponse resp) {
        String who = actor(req);
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            boolean startOver = optBool(body, "startOver");
            synchronized (GitManager.lockFor(GitManager.repoFor(PracticeProject.NAME))) {
                DataDirGitManager.ignorePractice();
                PracticeProject.create(GitManager.getDataFolderPath(), java.time.Instant.now(), startOver);
                // A repository made here needs the marker a Designer init writes, or the Designer's
                // remote dialogs fail on it ("Git Project not configured").
                if (GitProjectsConfigRecord.findByProjectName(PracticeProject.NAME) == null) {
                    GitProjectsConfigRecord rec = new GitProjectsConfigRecord();
                    rec.setProjectName(PracticeProject.NAME);
                    rec.save();
                }
            }
            getContext().getProjectManager().requestScan();
            logger.info(who + (startOver ? " started the practice project over" : " created the practice project"));
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("message", startOver ? "The practice project is back to its start."
                    : "The practice project is ready.");
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** Grace pushes a change to the practice origin, for the learner to fetch and pull. */
    Object handlePracticeTeammate(RequestContext req, HttpServletResponse resp) {
        try {
            String message = PracticeProject.teammatePush(GitManager.getDataFolderPath(), java.time.Instant.now());
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("message", message);
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** Commits the resources ticked in the commit panel on Changes, as the signed-in user. */
    Object handleCommitChanges(RequestContext req, HttpServletResponse resp) {
        String who = actor(req);
        RefTarget t = null;
        List<String> paths = new ArrayList<>();
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            PolicyGate.check(PolicyGate.Action.DESIGNER_COMMIT);
            t = refTarget(body);
            if (body.has("paths") && body.get("paths").isJsonArray()) {
                body.getAsJsonArray("paths").forEach(e -> paths.add(e.getAsString()));
            }
            String message = optString(body, "message");
            boolean amend = optBool(body, "amend");
            org.eclipse.jgit.revwalk.RevCommit c;
            String branch;
            synchronized (t.lock()) {
                try (org.eclipse.jgit.api.Git git = GitManager.getGit(t.root())) {
                    org.eclipse.jgit.lib.ObjectId before = git.getRepository().resolve("HEAD");
                    c = PageCommit.commit(git, t.repo(), paths, message, amend, who, GitManager.resolveUserEmail(who));
                    branch = git.getRepository().getBranch();
                    remember(git, t, amend ? "amend" : "commit", who, before, c, null, null, null, null, null);
                }
            }
            GitEvent.Builder ev = GitEvent.of(GitEvent.COMMIT).user(who).branch(branch).commit(c.name())
                    .message(message).files(paths);
            GitEvents.fire((t.project() == null ? ev.config() : ev.project(t.project())).success());
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("sha", c.name());
            o.addProperty("message", (amend ? "Amended the last commit" : "Committed " + paths.size() + " resource(s)")
                    + " as " + c.abbreviate(7).name());
            return o.toString();
        } catch (Exception e) {
            if (t != null) {
                GitEvent.Builder ev = GitEvent.of(GitEvent.COMMIT).user(who).files(paths);
                GitEvents.fire((t.project() == null ? ev.config() : ev.project(t.project())).failure(GitEvents.reason(e)));
            }
            return error(resp, e);
        }
    }

    /**
     * Holds the config auto-commit while someone composes a commit in the commit panel on Changes,
     * or its sweep commits everything dirty under them, the ticked file and the rest alike. The
     * page renews it every 20 s while a file is ticked or a message typed; 45 s outlasts one missed
     * renewal, and once the page stops the auto-commit resumes within a minute, or within about two
     * and a quarter after a hidden tab's last {@link #HIDDEN_HOLD_MS} hold and a sweep. Config only: in
     * Combined the auto-commit leaves projects/ alone, so a project's panel never needs it.
     */
    static final long COMMIT_HOLD_MS = 45_000;
    /**
     * The longest hold a page may ask for ({@code "ms"}), which a hidden tab does: Chrome runs its
     * timers only once a minute after 5 minutes hidden, so a renewal can come 60 s after the last.
     * 120 s outlasts that minute with a margin and a 15 s sweep.
     */
    static final long HIDDEN_HOLD_MS = 120_000;

    /** The hold a request gets: what it asks for, kept between the normal hold and the longest. */
    static long holdFor(long asked) {
        return Math.min(HIDDEN_HOLD_MS, Math.max(COMMIT_HOLD_MS, asked));
    }

    Object handleCommitHold(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            if (!"config".equals(optString(body, "repo"))) {
                throw new IllegalArgumentException("Only the gateway configuration repository is auto-committed.");
            }
            PolicyGate.check(PolicyGate.Action.DESIGNER_COMMIT);
            ConfigAutoCommitter.hold(holdFor(body != null && body.has("ms") && body.get("ms").isJsonPrimitive()
                    ? body.get("ms").getAsLong() : 0));
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** Revert (a new commit undoing one) or cherry-pick (one applied onto the checked-out branch). */
    Object handleApplyCommit(RequestContext req, HttpServletResponse resp, boolean pick) {
        String who = actor(req);
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            PolicyGate.check(PolicyGate.Action.DESIGNER_COMMIT);
            RefTarget t = refTarget(body);
            String sha = optString(body, "sha");
            org.eclipse.jgit.revwalk.RevCommit c;
            List<String> changed;
            String branch;
            synchronized (t.lock()) {
                try (org.eclipse.jgit.api.Git git = GitManager.getGit(t.root())) {
                    org.eclipse.jgit.lib.Repository r = git.getRepository();
                    org.eclipse.jgit.lib.ObjectId before = r.resolve("HEAD");
                    String email = GitManager.resolveUserEmail(who);
                    c = pick ? PageCommit.cherryPick(git, t.repo(), sha, who, email)
                            : PageCommit.revert(git, t.repo(), sha, who, email);
                    changed = com.operametrix.ignition.git.managers.ProjectScope.changedBetween(r, before, c);
                    branch = r.getBranch();
                    remember(git, t, pick ? "cherry-pick" : "revert", who, before, c, null, null, null, null, null);
                }
            }
            loadChanged(t, changed);
            String what = (pick ? "cherry-picked " : "reverted ") + sha.trim().substring(0, 7);
            GitEvent.Builder ev = GitEvent.of(GitEvent.COMMIT).user(who).branch(branch).commit(c.name())
                    .message(what).files(changed);
            GitEvents.fire((t.project() == null ? ev.config() : ev.project(t.project())).success());
            GitAudit.record(pick ? GitAudit.CHERRY_PICK : GitAudit.REVERT, who, t.project(), branch, c.name(),
                    what + "; from the Versioning page");
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("sha", c.name());
            o.addProperty("message", (pick ? "Cherry-picked " : "Reverted ") + sha.trim().substring(0, 7)
                    + " as " + c.abbreviate(7).name());
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** The repository a page action is recorded against: the project picked, or "config". */
    static String targetOf(RefTarget t) {
        return t.project() == null ? "config" : t.project();
    }

    /** Records the last page action for Undo; a failure to record never fails the action itself. */
    void remember(org.eclipse.jgit.api.Git git, RefTarget t, String kind, String who,
                          org.eclipse.jgit.lib.ObjectId before, org.eclipse.jgit.lib.ObjectId after, String backup,
                          List<String> paths, String name, String at, String mode) {
        try {
            org.eclipse.jgit.lib.Repository r = git.getRepository();
            org.eclipse.jgit.lib.ObjectId head = r.resolve("HEAD");
            PageUndo.record(r, kind, targetOf(t), who, before == null && after == null ? head : before,
                    after == null ? head : after, backup, paths, name, at, mode);
        } catch (Exception e) {
            logger.warn("Could not record the last page action for Undo", e);
        }
    }

    /** Files a page action changed on disk, loaded into the running gateway the way a pull loads them. */
    void loadChanged(RefTarget t, List<String> changed) {
        if (changed.isEmpty()) {
            return;
        }
        if (t.repo().scoped() || t.project() == null) {
            if (changed.stream().anyMatch(p -> !p.startsWith("projects/"))) {
                ConfigAutoCommitter.hold(10_000);
                DataDirGitManager.applyConfigToRunningGateway();
            }
            DataDirGitManager.applyProjects(changed);
        } else {
            GitProjectManager.importProject(t.project());
            getContext().getProjectManager().requestScan();
        }
    }

    /** What "Reset <branch> to here" would do, before it is confirmed. Changes nothing. */
    Object handleResetPreview(RequestContext req, HttpServletResponse resp) {
        try {
            RepoLocator.Repo repo = readRepo(req);
            PageReset.Mode mode = PageReset.Mode.of(req.getParameter("mode"));
            PageReset.Preview p;
            try (org.eclipse.jgit.api.Git git = GitManager.getGit(repo.root())) {
                p = PageReset.preview(git, repo, GitManager.combinedFor(req.getParameter("project")),
                        req.getParameter("sha"), mode);
            }
            JsonObject o = new JsonObject();
            o.addProperty("branch", p.branch());
            o.addProperty("target", p.target());
            o.addProperty("mode", p.mode());
            JsonArray leaving = new JsonArray();
            for (PageReset.Leaving l : p.leaving()) {
                JsonObject c = new JsonObject();
                c.addProperty("sha", l.sha());
                c.addProperty("subject", l.subject());
                leaving.add(c);
            }
            o.add("leaving", leaving);
            o.addProperty("leavingCount", p.leavingCount());
            JsonArray files = new JsonArray();
            p.files().forEach(files::add);
            o.add("files", files);
            JsonArray dirty = new JsonArray();
            p.uncommitted().forEach(dirty::add);
            o.add("uncommitted", dirty);
            o.addProperty("wholeGateway", p.wholeGateway());
            o.addProperty("refused", p.refused());
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** Moves the checked-out branch to a commit: soft, mixed or hard (a hard one backed up first). */
    Object handleReset(RequestContext req, HttpServletResponse resp) {
        String who = actor(req);
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            PolicyGate.check(PolicyGate.Action.RESET_UNDO);
            RefTarget t = refTarget(body);
            PageReset.Mode mode = PageReset.Mode.of(optString(body, "mode"));
            String sha = optString(body, "sha");
            String m = mode.name().toLowerCase(java.util.Locale.ROOT);
            PageReset.Result res;
            String branch;
            synchronized (t.lock()) {
                try (org.eclipse.jgit.api.Git git = GitManager.getGit(t.root())) {
                    res = PageReset.reset(git, t.repo(), GitManager.combinedFor(t.project()), sha, mode, who);
                    branch = git.getRepository().getBranch();
                    remember(git, t, "reset", who, res.before(), res.after(), res.backup(), null, null, sha.trim(), m);
                }
            }
            loadChanged(t, res.changed());
            GitAudit.record(GitAudit.RESET, who, t.project(), branch, res.after().name(),
                    m + " reset from " + res.before().name() + (res.backup() == null ? "" : "; backup " + res.backup())
                            + "; from the Versioning page");
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("sha", res.after().name());
            o.addProperty("backup", res.backup());
            o.addProperty("message", "Reset " + branch + " to " + res.after().abbreviate(7).name() + " (" + m + ")"
                    + (res.backup() == null ? "" : "; the old state is kept in " + res.backup()));
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** Throws away the ticked resources' uncommitted changes, kept first in a backup for Undo. */
    Object handleDiscard(RequestContext req, HttpServletResponse resp) {
        String who = actor(req);
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            PolicyGate.check(PolicyGate.Action.RESET_UNDO);
            RefTarget t = refTarget(body);
            List<String> paths = new ArrayList<>();
            if (body.has("paths") && body.get("paths").isJsonArray()) {
                body.getAsJsonArray("paths").forEach(e -> paths.add(e.getAsString()));
            }
            PageReset.Result res;
            String branch;
            synchronized (t.lock()) {
                try (org.eclipse.jgit.api.Git git = GitManager.getGit(t.root())) {
                    res = PageReset.discard(git, t.repo(), paths, who);
                    branch = git.getRepository().getBranch();
                    remember(git, t, "discard", who, null, null, res.backup(), res.changed(), null, null, null);
                }
            }
            loadChanged(t, res.changed());
            GitAudit.record(GitAudit.DISCARD, who, t.project(), branch, res.after().name(),
                    "discarded " + res.changed().size() + " file(s) of " + paths.size() + " resource(s); backup "
                            + res.backup() + "; from the Versioning page");
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("backup", res.backup());
            o.addProperty("message", "Discarded " + paths.size() + " resource(s); Undo puts them back");
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** Whether the last page action on the picked repository can be undone, and what Undo would do. */
    Object handleUndoState(RequestContext req, HttpServletResponse resp) {
        try {
            RepoLocator.Repo repo = readRepo(req);
            String project = req.getParameter("project");
            PageUndo.State s;
            try (org.eclipse.jgit.api.Git git = GitManager.getGit(repo.root())) {
                s = PageUndo.state(git, repo, project == null ? "config" : project.trim());
            }
            JsonObject o = new JsonObject();
            o.addProperty("available", s.available());
            o.addProperty("reason", s.reason());
            o.addProperty("will", s.will());
            if (s.action() != null) {
                o.addProperty("id", s.action().id());
                o.addProperty("kind", s.action().kind());
                o.addProperty("user", s.action().user());
            }
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** Undoes the last page action on the picked repository (one level). */
    Object handleUndo(RequestContext req, HttpServletResponse resp) {
        String who = actor(req);
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            PolicyGate.check(PolicyGate.Action.RESET_UNDO);
            RefTarget t = refTarget(body);
            PageUndo.Undone u;
            String branch;
            String head;
            synchronized (t.lock()) {
                try (org.eclipse.jgit.api.Git git = GitManager.getGit(t.root())) {
                    u = PageUndo.undo(git, t.repo(), targetOf(t), optString(body, "id"));
                    branch = git.getRepository().getBranch();
                    org.eclipse.jgit.lib.ObjectId h = git.getRepository().resolve("HEAD");
                    head = h == null ? "" : h.name();
                }
            }
            loadChanged(t, u.changed());
            PageUndo.Action a = u.action();
            GitAudit.record(GitAudit.UNDO, who, t.project(), branch, head, "undid the " + a.kind()
                    + (a.name() == null ? "" : " of " + a.name()) + " by " + a.user() + " (" + a.before() + " → "
                    + a.after() + "); from the Versioning page");
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("kind", a.kind());
            o.addProperty("message", "Undid the " + a.kind());
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /**
     * How long a stash, apply or pop of the gateway repository keeps the config auto-commit away, so
     * it cannot commit a half-written state; loading the result holds it again.
     */
    static final long STASH_HOLD_MS = 30_000;

    /** Stashes the picked repository's uncommitted changes (in Combined only the picked scope's). */
    Object handleStash(RequestContext req, HttpServletResponse resp) {
        String who = actor(req);
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            PolicyGate.check(PolicyGate.Action.DESIGNER_COMMIT);
            RefTarget t = refTarget(body);
            if (t.project() == null) {
                ConfigAutoCommitter.hold(STASH_HOLD_MS);
            }
            PageStash.Saved s;
            String branch;
            synchronized (t.lock()) {
                try (org.eclipse.jgit.api.Git git = GitManager.getGit(t.root())) {
                    s = PageStash.save(git, t.repo(), t.project() == null, optString(body, "message"), who,
                            GitManager.resolveUserEmail(who));
                    branch = git.getRepository().getBranch();
                    remember(git, t, "stash", who, null, null, null, s.files(), s.stash().name(), null, null);
                }
            }
            loadChanged(t, s.files());
            GitAudit.record(GitAudit.STASH, who, t.project(), branch, s.stash().name(), "stashed "
                    + s.files().size() + " file(s) as \"" + s.stash().getShortMessage() + "\"; from the Versioning page");
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("sha", s.stash().name());
            o.addProperty("files", s.files().size());
            o.addProperty("message", "Stashed " + s.files().size() + " file change(s)");
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** Applies a stash entry ({@code sha}) to the picked repository; a pop drops it after. */
    Object handleStashApply(RequestContext req, HttpServletResponse resp, boolean pop) {
        String who = actor(req);
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            PolicyGate.check(PolicyGate.Action.DESIGNER_COMMIT);
            RefTarget t = refTarget(body);
            if (t.project() == null) {
                ConfigAutoCommitter.hold(STASH_HOLD_MS);
            }
            PageStash.Applied a;
            String branch;
            synchronized (t.lock()) {
                try (org.eclipse.jgit.api.Git git = GitManager.getGit(t.root())) {
                    a = PageStash.apply(git, t.repo(), t.project() == null, optString(body, "sha"), pop);
                    org.eclipse.jgit.lib.Repository r = git.getRepository();
                    branch = r.getBranch();
                    String kind = pop ? "pop" : "apply";
                    String backup = PageReset.writeBackup(r, r.resolve("HEAD"), a.files(), kind, who);
                    remember(git, t, kind, who, null, null, backup, a.files(), a.stash().name(), null, null);
                }
            }
            loadChanged(t, a.files());
            GitAudit.record(pop ? GitAudit.STASH_POP : GitAudit.STASH_APPLY, who, t.project(), branch,
                    a.stash().name(), (pop ? "popped" : "applied") + " \"" + a.stash().getShortMessage() + "\", "
                            + a.files().size() + " file(s); from the Versioning page");
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("files", a.files().size());
            o.addProperty("message", (pop ? "Popped" : "Applied") + " the stash: " + a.files().size()
                    + " file change(s)" + (pop ? "" : "; it stays on the list"));
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** Drops a stash entry ({@code sha}): its changes are gone. The Reset and undo policy field. */
    Object handleStashDrop(RequestContext req, HttpServletResponse resp) {
        String who = actor(req);
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            PolicyGate.check(PolicyGate.Action.RESET_UNDO);
            RefTarget t = refTarget(body);
            org.eclipse.jgit.revwalk.RevCommit c;
            String branch;
            synchronized (t.lock()) {
                try (org.eclipse.jgit.api.Git git = GitManager.getGit(t.root())) {
                    c = PageStash.drop(git, t.repo(), t.project() == null, optString(body, "sha"));
                    branch = git.getRepository().getBranch();
                }
            }
            GitAudit.record(GitAudit.STASH_DROP, who, t.project(), branch, c.name(),
                    "dropped \"" + c.getShortMessage() + "\"; from the Versioning page");
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("message", "Dropped the stash \"" + c.getShortMessage() + "\"");
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** The merge open in the picked repository, if any, and its files in conflict by resource. */
    Object handleConflicts(RequestContext req, HttpServletResponse resp) {
        try {
            RepoLocator.Repo repo = readRepo(req);
            PageMerge.State st;
            try (org.eclipse.jgit.api.Git git = GitManager.getGit(repo.root())) {
                st = PageMerge.state(git, repo);
            }
            JsonObject o = new JsonObject();
            o.addProperty("merging", st.merging());
            o.addProperty("theirs", st.theirs());
            o.addProperty("message", st.message());
            JsonArray arr = new JsonArray();
            for (PageMerge.Group g : st.conflicts()) {
                JsonObject go = new JsonObject();
                go.addProperty("path", g.path());
                JsonArray files = new JsonArray();
                g.files().forEach(files::add);
                go.add("files", files);
                arr.add(go);
            }
            o.add("conflicts", arr);
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /**
     * One file in conflict: base, ours and theirs from the index, the working tree's text (with the
     * conflict markers) to edit; a Perspective view also gets base→ours and base→theirs by component.
     */
    Object handleConflictFile(RequestContext req, HttpServletResponse resp) {
        try {
            RepoLocator.Repo repo = readRepo(req);
            String path = req.getParameter("path");
            PageMerge.Sides sd;
            try (org.eclipse.jgit.api.Git git = GitManager.getGit(repo.root())) {
                sd = PageMerge.sides(git, repo, path);
            }
            JsonObject o = new JsonObject();
            o.addProperty("path", path);
            o.addProperty("binary", sd.binary());
            o.addProperty("base", sd.base());
            o.addProperty("ours", sd.ours());
            o.addProperty("theirs", sd.theirs());
            o.addProperty("merged", sd.merged());
            if (!sd.binary() && ViewDiff.isView(path)) {
                List<ViewDiff.Component> ours = ViewDiff.compare(nz(sd.base()), nz(sd.ours()));
                List<ViewDiff.Component> theirs = ViewDiff.compare(nz(sd.base()), nz(sd.theirs()));
                if (ours != null) {
                    o.add("oursComponents", ViewDiff.toJson(ours));
                }
                if (theirs != null) {
                    o.add("theirsComponents", ViewDiff.toJson(theirs));
                }
            }
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    static String nz(String s) {
        return s == null ? "" : s;
    }

    /** Resolves files in conflict to ours, theirs or a merged text, and stages them. The Commits policy field. */
    Object handleResolveConflict(RequestContext req, HttpServletResponse resp) {
        String who = actor(req);
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            PolicyGate.check(PolicyGate.Action.DESIGNER_COMMIT);
            RefTarget t = refTarget(body);
            List<String> paths = new ArrayList<>();
            if (body.has("paths") && body.get("paths").isJsonArray()) {
                body.getAsJsonArray("paths").forEach(e -> paths.add(e.getAsString()));
            } else if (optString(body, "path") != null) {
                paths.add(optString(body, "path"));
            }
            String take = optString(body, "take");
            String content = body.has("content") && !body.get("content").isJsonNull()
                    ? body.get("content").getAsString() : null;
            List<String> done;
            String branch;
            String head;
            synchronized (t.lock()) {
                try (org.eclipse.jgit.api.Git git = GitManager.getGit(t.root())) {
                    done = PageMerge.resolve(git, t.repo(), paths, take, content);
                    branch = git.getRepository().getBranch();
                    head = git.getRepository().resolve("HEAD").name();
                }
            }
            GitAudit.record(GitAudit.RESOLVE, who, t.project(), branch, head, "took " + take + " for "
                    + String.join(", ", done) + "; from the Versioning page");
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("message", "Resolved " + done.size() + " file(s) with " + ("merged".equals(take)
                    ? "your edit" : take));
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** The merge commit, as the signed-in user, once nothing is in conflict; the gateway loads the result. */
    Object handleMergeFinish(RequestContext req, HttpServletResponse resp) {
        String who = actor(req);
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            PolicyGate.check(PolicyGate.Action.DESIGNER_COMMIT);
            RefTarget t = refTarget(body);
            PageMerge.Finished f;
            String branch;
            synchronized (t.lock()) {
                try (org.eclipse.jgit.api.Git git = GitManager.getGit(t.root())) {
                    f = PageMerge.finish(git, who, GitManager.resolveUserEmail(who));
                    branch = git.getRepository().getBranch();
                }
            }
            loadChanged(t, f.changed());
            GitEvent.Builder ev = GitEvent.of(GitEvent.COMMIT).user(who).branch(branch).commit(f.commit().name())
                    .message(f.commit().getShortMessage()).files(f.changed());
            GitEvents.fire((t.project() == null ? ev.config() : ev.project(t.project())).success());
            GitAudit.record(GitAudit.MERGE_FINISH, who, t.project(), branch, f.commit().name(), "merge commit over "
                    + f.before().name() + ", " + f.changed().size() + " file(s) changed; from the Versioning page");
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("sha", f.commit().name());
            o.addProperty("message", "Merged as " + f.commit().abbreviate(7).name());
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** Puts the repository back as it was before the merge, keeping its state in a backup ref. Reset and undo policy. */
    Object handleMergeAbort(RequestContext req, HttpServletResponse resp) {
        String who = actor(req);
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            PolicyGate.check(PolicyGate.Action.RESET_UNDO);
            RefTarget t = refTarget(body);
            if (t.project() == null || t.repo().scoped()) {
                ConfigAutoCommitter.hold(STASH_HOLD_MS);
            }
            PageMerge.Aborted a;
            String branch;
            String head;
            synchronized (t.lock()) {
                try (org.eclipse.jgit.api.Git git = GitManager.getGit(t.root())) {
                    a = PageMerge.abort(git, who);
                    branch = git.getRepository().getBranch();
                    head = git.getRepository().resolve("HEAD").name();
                }
            }
            loadChanged(t, a.changed());
            GitAudit.record(GitAudit.MERGE_ABORT, who, t.project(), branch, head, "aborted the merge, "
                    + a.changed().size() + " file(s) put back; backup " + a.backup() + "; from the Versioning page");
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("backup", a.backup());
            o.addProperty("message", "Merge aborted; the files are as before it. The merge's state is kept in "
                    + a.backup());
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    Object handleBranchPrune(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            boolean on = body != null && body.has("on") && body.get("on").getAsBoolean();
            ConfigSync.setPruneMergedOnFetch(on);
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("on", on);
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** Pull request state per branch of the gateway remote, from GitHub; {@code error} says why not. */
    Object handleBranchPrs(RequestContext req, HttpServletResponse resp) {
        try {
            com.operametrix.ignition.git.records.GitConfigRemoteRecord remote =
                    com.operametrix.ignition.git.records.GitConfigRemoteRecord.get();
            ConfigSync.PrLookup set = ConfigSync.prLookup();
            JsonObject o = new JsonObject();
            PullRequests.Result r;
            if (remote == null) {
                r = new PullRequests.Result("No remote is set.", "", Map.of());
            } else {
                BranchProtection.Host h = BranchProtection.host(remote);
                r = h.blocked() != null ? new PullRequests.Result(h.blocked(), "", Map.of())
                        : PullRequests.lookup(h.uri(), h.token(), set.provider(), set.apiBase(),
                                com.operametrix.ignition.git.records.GitPolicyRecord.get().gitHubHosts());
            }
            o.addProperty("error", r.error());
            o.addProperty("repo", r.repo());
            o.addProperty("provider", set.provider());
            o.addProperty("apiBase", set.apiBase());
            o.addProperty("credentialId", set.credentialId());
            JsonObject by = new JsonObject();
            r.byBranch().forEach((branch, p) -> {
                JsonObject po = new JsonObject();
                po.addProperty("number", p.number());
                po.addProperty("url", p.url());
                po.addProperty("title", p.title());
                po.addProperty("state", p.state());
                po.addProperty("draft", p.draft());
                po.addProperty("base", p.base());
                po.addProperty("checks", p.checks());
                by.add(branch, po);
            });
            o.add("byBranch", by);
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    Object handleBranchPrsSettings(RequestContext req, HttpServletResponse resp) {
        String who = actor(req);
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            String provider = optString(body, "provider");
            String base = optString(body, "apiBase");
            long cred = body != null && body.has("credentialId") && !body.get("credentialId").isJsonNull()
                    ? body.get("credentialId").getAsLong() : 0L;
            if (provider == null || provider.isBlank()) {
                provider = "github";
            }
            base = base == null ? "" : base.trim();
            if (!base.isEmpty() && !base.toLowerCase().startsWith("https://")) {
                throw new RuntimeException("The API base URL must start with https://.");
            }
            if (cred > 0 && GitUserHttpsCredentialRecord.findByIdAndUser(cred, who) == null) {
                throw new RuntimeException("That credential is not yours; pick one of your own.");
            }
            ConfigSync.setPrLookup(new ConfigSync.PrLookup(provider.trim(), base, cred));
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    Object handleConfigJoin(RequestContext req, HttpServletResponse resp) {
        String who = actor(req);
        try {
            String commit = DataDirGitManager.joinRemoteHistory(who);
            GitAudit.record(GitAudit.JOIN, who, null, DataDirGitManager.headAndBranch()[1], commit,
                    "this gateway's config committed on top of the remote branch");
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("commit", commit);
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }
}

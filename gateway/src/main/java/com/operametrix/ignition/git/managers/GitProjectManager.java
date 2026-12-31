package com.operametrix.ignition.git.managers;

import com.inductiveautomation.ignition.common.gson.Gson;
import com.inductiveautomation.ignition.common.gson.GsonBuilder;
import com.inductiveautomation.ignition.common.gson.JsonObject;
import com.inductiveautomation.ignition.common.resourcecollection.ResourceCollectionManifest;
import com.inductiveautomation.ignition.common.resourcecollection.ResourceManifest;
import com.inductiveautomation.ignition.common.resourcecollection.json.ResourceManifestSerializer;
import com.inductiveautomation.ignition.common.util.LoggerEx;
import com.inductiveautomation.ignition.gateway.project.ProjectManager;
import com.operametrix.ignition.git.automation.GitEvent;
import com.operametrix.ignition.git.automation.GitEvents;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

import static com.operametrix.ignition.git.GatewayHook.getContext;
import static com.operametrix.ignition.git.managers.GitManager.getProjectFolderPath;

public class GitProjectManager {
    private final static LoggerEx logger = LoggerEx.newBuilder().build(GitProjectManager.class);

    /** Gson configured to (de)serialize the per-resource {@code resource.json} manifest format. */
    private static final Gson RESOURCE_GSON = new GsonBuilder()
            .registerTypeAdapter(ResourceManifest.class, ResourceManifestSerializer.forProject())
            .create();

    /**
     * One row of the Versioning page's Projects tab.
     *
     * @param versioned whether {@code projects/<name>/.git} exists — the only thing that decides
     *                  it, since {@code .git/config} owns the repo and its remotes
     * @param changes   uncommitted paths, or -1 when the count could not be read
     */
    public record ProjectStatus(String name, String title, boolean versioned, String branch,
                                String remoteName, String remoteUrl, int changes, String error) {}

    /**
     * Every project on the gateway with its git state. Lists UNVERSIONED projects too: the question
     * the page answers is "is this project in git", and a project missing from a list of repos looks
     * identical to one nobody has set up yet.
     *
     * <p>Degrades per project rather than failing the page — one unreadable repo should not hide the
     * other nine, so its row carries the error instead.
     */
    public static List<ProjectStatus> listProjectStatus() {
        Path projectsDir = GitManager.getDataFolderPath().resolve("projects");
        List<ProjectStatus> out = new ArrayList<>();
        if (!Files.isDirectory(projectsDir)) {
            return out;
        }
        try (var stream = Files.list(projectsDir)) {
            List<Path> dirs = stream.filter(Files::isDirectory)
                    .filter(p -> Files.exists(p.resolve("project.json")))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString(),
                            String.CASE_INSENSITIVE_ORDER))
                    .toList();
            for (Path dir : dirs) {
                out.add(statusOf(dir));
            }
        } catch (IOException e) {
            logger.error("Error listing projects", e);
            throw new RuntimeException(e);
        }
        return out;
    }

    private static ProjectStatus statusOf(Path dir) {
        String name = dir.getFileName().toString();
        String title = name;
        try {
            JsonObject o = RESOURCE_GSON.fromJson(
                    new String(Files.readAllBytes(dir.resolve("project.json")), StandardCharsets.UTF_8),
                    JsonObject.class);
            if (o != null && o.has("title") && !o.get("title").isJsonNull()) {
                String t = o.get("title").getAsString();
                if (!t.isBlank()) {
                    title = t;
                }
            }
        } catch (Exception ignored) {
            // A project.json we cannot parse is still a project; the folder name will do.
        }
        if (GitManager.combinedFor(name)) {
            return combinedStatusOf(name, title);
        }
        if (!Files.isDirectory(dir.resolve(".git"))) {
            return new ProjectStatus(name, title, false, null, null, null, 0, null);
        }
        try (org.eclipse.jgit.api.Git git = GitManager.getGit(dir)) {
            String branch = git.getRepository().getBranch();
            String remoteName = null;
            String remoteUrl = null;
            Set<String> remotes = git.getRepository().getRemoteNames();
            if (!remotes.isEmpty()) {
                remoteName = remotes.contains("origin") ? "origin" : remotes.iterator().next();
                remoteUrl = git.getRepository().getConfig().getString("remote", remoteName, "url");
            }
            // Ignition's rewrite of files it imported is not an edit; see IgnitionReformat.
            int changes = IgnitionReformat.realChanges(git.getRepository(), git.status().call()).size();
            return new ProjectStatus(name, title, true, branch, remoteName, remoteUrl, changes, null);
        } catch (Exception e) {
            logger.warn("Could not read the git state of project '" + name + "'", e);
            return new ProjectStatus(name, title, true, null, null, null, -1, e.getMessage());
        }
    }

    /** Combined: every project is in the gateway repository; its branch and remote are the gateway's. */
    private static ProjectStatus combinedStatusOf(String name, String title) {
        if (!DataDirGitManager.isInitialized()) {
            return new ProjectStatus(name, title, false, null, null, null, 0, null);
        }
        RepoLocator.Repo repo = GitManager.repoFor(name);
        try {
            ProjectScope.requireNoNestedRepo(repo);
        } catch (IllegalStateException e) {
            return new ProjectStatus(name, title, true, null, null, null, -1, e.getMessage());
        }
        try (org.eclipse.jgit.api.Git git = GitManager.getGit(repo.root())) {
            String branch = git.getRepository().getBranch();
            Set<String> remotes = git.getRepository().getRemoteNames();
            String remoteName = remotes.contains("origin") ? "origin" : remotes.stream().findFirst().orElse(null);
            String remoteUrl = remoteName == null ? null
                    : git.getRepository().getConfig().getString("remote", remoteName, "url");
            int changes = repo.inProject(IgnitionReformat.realChanges(git.getRepository(),
                    ProjectScope.status(git, repo))).size();
            return new ProjectStatus(name, title, true, branch, remoteName, remoteUrl, changes, null);
        } catch (Exception e) {
            logger.warn("Could not read the git state of project '" + name + "'", e);
            return new ProjectStatus(name, title, true, null, null, null, -1, e.getMessage());
        }
    }

    /**
     * Loads into the running gateway what a Git operation wrote in the project's folder. The files are
     * already in place, so Ignition is asked to read them (a project scan), never handed the project
     * back: handing it back wrote every file again, and an edit saved after the files were read, by a
     * Designer or on disk, was put back to its old text without a word. A scan writes no file, so a
     * resource the operation did not touch, or one edited since, stays as it is.
     */
    public static void importProject(String projectName) {
        ProjectManager projectManager = getContext().getProjectManager();
        if (projectManager.getNames().contains(projectName)) {
            try {
                // A project.json Ignition cannot read is the caller's to report; a scan only logs it.
                loadProjectManifest(getProjectFolderPath(projectName));
            } catch (IOException | RuntimeException e) {
                logger.error("An error occurred while importing '" + projectName + "' project.", e);
                throw new RuntimeException(e);
            }
        }
        scanProjects(projectManager);
    }

    /**
     * Waits for a project scan that began after this call. Asked while a scan is running, Ignition
     * answers with that one, which may have passed the changed files already; once it is over, the
     * next answer is of a scan that began later. Waits 30 s for each at most: the files are in place,
     * and the project shows them when the scan ends.
     */
    static void scanProjects(ProjectManager projectManager) {
        try {
            projectManager.requestScan().get(30, java.util.concurrent.TimeUnit.SECONDS);
            projectManager.requestScan().get(30, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            logger.warn("The project scan after a Git operation did not finish in time; the gateway shows the"
                    + " changed files once it does.", e);
        }
    }

    /**
     * Files of {@code changed} (repo-relative, what a pull brought) that no longer hold what HEAD does:
     * edited while the pull was finishing. The edit is kept, uncommitted, over the pulled version, and
     * an event says so.
     */
    public static List<String> reportEdited(org.eclipse.jgit.api.Git git, List<String> changed, String project,
                                            String user) {
        try {
            Set<String> edited = new java.util.TreeSet<>(IgnitionReformat.realChanges(git.getRepository(),
                    git.status().call()));
            edited.retainAll(changed);
            if (edited.isEmpty()) {
                return List.of();
            }
            List<String> files = new ArrayList<>(edited);
            GitEvent.Builder event = GitEvent.of(GitEvent.PULL);
            (project == null ? event.config() : event.project(project)).user(user).files(files);
            GitEvents.fire(event.warning(files.size() + " file(s) the pull changed were edited while it finished: "
                    + String.join(", ", files.stream().limit(10).toList()) + (files.size() > 10 ? ", …" : "")
                    + ". The edit is kept, uncommitted; the pulled version is in the last commit."));
            return files;
        } catch (Exception e) {
            logger.warn("Could not check for files edited during a pull", e);
            return List.of();
        }
    }

    public static ResourceCollectionManifest loadProjectManifest(Path projectPath) throws IOException {
        String json = new String(Files.readAllBytes(projectPath.resolve("project.json")), StandardCharsets.UTF_8);
        JsonObject o = RESOURCE_GSON.fromJson(json, JsonObject.class);

        String title = (o.has("title") && !o.get("title").isJsonNull())
                ? o.get("title").getAsString() : projectPath.getFileName().toString();
        String description = (o.has("description") && !o.get("description").isJsonNull())
                ? o.get("description").getAsString() : "";
        boolean enabled = !o.has("enabled") || o.get("enabled").getAsBoolean();
        boolean inheritable = o.has("inheritable") && o.get("inheritable").getAsBoolean();
        String parent = (o.has("parent") && !o.get("parent").isJsonNull())
                ? o.get("parent").getAsString() : "";

        return new ResourceCollectionManifest(title, description, enabled, inheritable, parent);
    }
}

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
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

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
     *
     * <p>What did not go live is said by an event and left for the caller's answer ({@link ProjectLoad}):
     * a scan that did not finish or failed, and a project.json Ignition cannot read, with which it keeps
     * the whole project as it was.
     */
    public static void importProject(String projectName) {
        load(List.of(projectName), projectName);
    }

    /** {@link #importProject}, but a project.json Ignition cannot read is thrown: a link or a release then failed. */
    public static void importNewProject(String projectName) {
        try {
            if (getContext().getProjectManager().getNames().contains(projectName)) {
                loadProjectManifest(getProjectFolderPath(projectName));
            }
        } catch (IOException | RuntimeException e) {
            logger.error("An error occurred while importing '" + projectName + "' project.", e);
            throw new RuntimeException(e);
        }
        importProject(projectName);
    }

    /**
     * One scan, then what is not live after it. {@code written}: the projects the operation wrote;
     * {@code only}: the one it was for, named in the event, or null for the gateway repository's.
     */
    static void load(List<String> written, String only) {
        ProjectManager projectManager = getContext().getProjectManager();
        List<String> known = projectManager.getNames();
        String note = scanProjects(projectManager, SCAN_WAIT_MS);
        for (String name : written) {
            Path json = getProjectFolderPath(name).resolve("project.json");
            // Never one an operation of this module brought (ProjectFile refuses it): it was on disk already.
            String fault = null;
            try {
                fault = Files.exists(json) ? ProjectFile.fault(Files.readAllBytes(json)) : null;
            } catch (IOException e) {
                fault = GitEvents.reason(e);
            }
            if (fault != null) {
                logger.warn("The project.json of '" + name + "' cannot be read: " + fault);
                note = (note == null ? "" : note + " ") + ProjectLoad.unreadable(name, fault, known.contains(name));
            }
        }
        ProjectLoad.note(note);
        if (note != null) {
            GitEvent.Builder event = GitEvent.of("load");
            GitEvents.fire((only == null ? event.config() : event.project(only)).warning(note));
        }
    }

    private static final long SCAN_WAIT_MS = 30_000;

    /**
     * Waits for a project scan that began after this call. Asked while a scan is running, Ignition
     * answers with that one, which may have passed the changed files already; once it is over, the
     * next answer is of a scan that began later. Waits {@code ms} for each at most: a stalled folder,
     * in any project, holds the scan up. The next scan is then asked for when that one ends.
     *
     * @return what to say when the scan did not finish or failed, or null when it read everything
     */
    static String scanProjects(ProjectManager projectManager, long ms) {
        CompletableFuture<?> running = projectManager.requestScan();
        try {
            try {
                running.get(ms, TimeUnit.MILLISECONDS);
            } catch (ExecutionException e) {
                logger.debug("The scan already running failed; the next one decides.", e);
            }
        } catch (TimeoutException e) {
            running.whenComplete((r, t) -> projectManager.requestScan());
            logger.warn("The project scan running at a Git operation had not finished after " + ms
                    + " ms; the changed files are read by the next one.");
            return ProjectLoad.READING;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ProjectLoad.READING;
        }
        try {
            projectManager.requestScan().get(ms, TimeUnit.MILLISECONDS);
            return null;
        } catch (TimeoutException e) {
            logger.warn("The project scan after a Git operation had not finished after " + ms
                    + " ms; the gateway shows the changed files once it has.");
            return ProjectLoad.READING;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ProjectLoad.READING;
        } catch (ExecutionException e) {
            logger.warn("The project scan after a Git operation failed.", e);
            return ProjectLoad.failed(GitEvents.reason(e));
        }
    }

    /**
     * After a Pull, a link or a release, once it is loaded: folders of the project that hold a
     * {@code resource.json} of their own. Ignition's scan takes such a folder for a resource and drops
     * everything below it, without a word; the event names them.
     */
    public static void reportHidden(String project, String user) {
        try {
            List<String> folders = foldersTakenForResources(getProjectFolderPath(project));
            if (!folders.isEmpty()) {
                GitEvents.fire(GitEvent.of("load").project(project).user(user).files(folders).warning(
                        "Ignition does not show what is inside " + folders.size() + " folder(s) of " + project
                                + ", because each holds a resource.json of its own: "
                                + String.join(", ", folders.stream().limit(10).toList())
                                + (folders.size() > 10 ? ", …" : "")
                                + ". Delete that file where it is only a folder, or move what is inside"
                                + " elsewhere, and commit."));
            }
        } catch (IOException | RuntimeException e) {
            logger.warn("Could not look for folders Ignition takes for resources in '" + project + "'", e);
        }
    }

    /**
     * The outermost folders, from {@code <module>/<type>} down, with a {@code resource.json} beside
     * folders that hold resources: relative to the project, sorted.
     */
    static List<String> foldersTakenForResources(Path project) throws IOException {
        List<Path> resources = new ArrayList<>();
        Files.walkFileTree(project, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                Path folder = project.relativize(dir);
                if (folder.startsWith(".git")) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                if (folder.getNameCount() >= 2 && Files.isRegularFile(dir.resolve("resource.json"))) {
                    resources.add(folder);
                }
                return FileVisitResult.CONTINUE;
            }
        });
        Set<Path> all = new HashSet<>(resources);
        Set<String> out = new java.util.TreeSet<>();
        for (Path r : resources) {
            // The outermost folder above this resource that is a resource too.
            for (int n = 2; n < r.getNameCount(); n++) {
                if (all.contains(r.subpath(0, n))) {
                    out.add(r.subpath(0, n).toString().replace('\\', '/'));
                    break;
                }
            }
        }
        return new ArrayList<>(out);
    }

    /**
     * Files of {@code changed} (repo-relative, what a pull brought) that no longer hold what HEAD does:
     * edited while the pull was finishing. The edit is kept, uncommitted, over the pulled version, and
     * an event says so. Also names the changed projects' folders Ignition hides ({@link #reportHidden}).
     */
    public static List<String> reportEdited(org.eclipse.jgit.api.Git git, List<String> changed, String project,
                                            String user) {
        (project == null ? projectsIn(changed) : List.of(project)).forEach(p -> reportHidden(p, user));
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

    /** The projects that gateway repository paths ({@code projects/<name>/…}) belong to, those still on disk. */
    static List<String> projectsIn(List<String> paths) {
        return paths.stream().filter(p -> p.startsWith("projects/") && p.indexOf('/', 9) > 9)
                .map(p -> p.substring(9, p.indexOf('/', 9))).distinct()
                .filter(p -> Files.isDirectory(getProjectFolderPath(p))).toList();
    }

    public static ResourceCollectionManifest loadProjectManifest(Path projectPath) throws IOException {
        String json = new String(Files.readAllBytes(projectPath.resolve("project.json")), StandardCharsets.UTF_8);
        JsonObject o = RESOURCE_GSON.fromJson(json, JsonObject.class);
        if (o == null) {
            throw new IOException("it is empty");
        }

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

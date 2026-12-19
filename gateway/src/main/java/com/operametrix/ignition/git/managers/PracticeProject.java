package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.URIish;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Git_Practice: a small Perspective project with a made-up history and its own origin, a bare
 * repository in the data directory, so git can be learnt from the Versioning page with no real
 * remote and no credential. It is always its own repository, in both layouts. A teammate, Grace,
 * can be made to push a change on request; the coach steps are read off the repository.
 */
public final class PracticeProject {

    public static final String NAME = "Git_Practice";
    public static final String BRANCH = "main";
    public static final String SIDE_BRANCH = "blue-header";
    public static final String TAG = "v1.0";
    /** Seeded authors only: a commit with any other address is the learner's. */
    static final String DOMAIN = "@practice.invalid";
    /** Marks Grace's pushes made on request, as opposed to her seeded commits. */
    static final String TEAMMATE_TRAILER = "Practice-Teammate: Grace";
    static final String WORK_DIR = "git-practice";

    private PracticeProject() {
    }

    public static boolean is(String project) {
        return project != null && NAME.equals(project.trim());
    }

    public static Path folder(Path dataDir) {
        return dataDir.resolve("projects").resolve(NAME);
    }

    public static Path origin(Path dataDir) {
        return dataDir.resolve(WORK_DIR).resolve("origin.git");
    }

    /** The origin's URL as the project's {@code .git/config} has it: a plain absolute path. */
    public static String originUrl(Path dataDir) {
        return origin(dataDir).toAbsolutePath().normalize().toString();
    }

    /**
     * Whether a remote of {@code project} is the practice origin and nothing else, so it needs no
     * credential and no host check: it never leaves the gateway's disk.
     */
    public static boolean ownsRemote(Path dataDir, String project, List<String> urls) {
        String own = originUrl(dataDir);
        return is(project) && !urls.isEmpty() && urls.stream().allMatch(own::equals);
    }

    /** Whether the practice project is there: its folder is a repository whose origin is ours. */
    public static boolean exists(Path dataDir) {
        Path folder = folder(dataDir);
        if (!Files.isDirectory(folder.resolve(".git")) || !Files.isDirectory(origin(dataDir))) {
            return false;
        }
        try (Repository r = open(folder)) {
            return originUrl(dataDir).equals(r.getConfig().getString("remote", "origin", "url"));
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Builds the project and its origin, or with {@code startOver} rebuilds them from scratch. Built
     * in a scratch folder first, so a failure leaves what was there. Refuses a {@code Git_Practice}
     * folder that is not the practice project.
     */
    public static void create(Path dataDir, Instant now, boolean startOver) throws Exception {
        Path folder = folder(dataDir);
        boolean ours = exists(dataDir);
        if (Files.exists(folder) && !ours) {
            throw new Refusal("A project named " + NAME + " is already on this gateway and is not the practice"
                    + " project. Rename or delete it first.");
        }
        if (ours && !startOver) {
            throw new Refusal("The practice project is already there. Start over rebuilds it.");
        }
        Path work = dataDir.resolve(WORK_DIR);
        Files.createDirectories(work);
        Path stage = Files.createTempDirectory(work, "build-");
        try {
            Path project = stage.resolve(NAME);
            Path bare = stage.resolve("origin.git");
            seed(project, bare, originUrl(dataDir), now);
            delete(origin(dataDir));
            delete(folder);
            Files.createDirectories(folder.getParent());
            Files.move(bare, origin(dataDir));
            Files.move(project, folder);
        } finally {
            delete(stage);
        }
    }

    /** Grace's change: a note in the Notes view, committed and pushed to origin's main. */
    public static String teammatePush(Path dataDir, Instant now) throws Exception {
        if (!exists(dataDir)) {
            throw new Refusal("There is no practice project. Create it first.");
        }
        Path work = dataDir.resolve(WORK_DIR);
        Path clone = Files.createTempDirectory(work, "grace-");
        try (Git g = Git.cloneRepository().setURI(originUrl(dataDir)).setDirectory(clone.toFile())
                .setBranch(BRANCH).call()) {
            int n = teammateCommits(g.getRepository(), Constants.R_HEADS + BRANCH) + 1;
            writeView(clone, "Notes", notesView(n));
            g.add().addFilepattern(".").call();
            PersonIdent grace = ident("Grace", now);
            String subject = "Add shift note " + n;
            g.commit().setMessage(subject + "\n\n" + TEAMMATE_TRAILER).setAuthor(grace).setCommitter(grace).call();
            g.push().setRemote("origin").setRefSpecs(new RefSpec(BRANCH + ":" + BRANCH)).call();
            return "Grace pushed \"" + subject + "\" to origin/" + BRANCH + ".";
        } finally {
            delete(clone);
        }
    }

    public record Step(String id, String title, String how, String command, boolean done) {
    }

    /** {@code exists}: false, and {@code foreign} when a Git_Practice folder is someone else's. */
    public record State(boolean exists, boolean foreign, String branch, int teammatePushes, List<Step> steps) {
    }

    public static State state(Path dataDir) throws Exception {
        if (!exists(dataDir)) {
            return new State(false, Files.exists(folder(dataDir)), null, 0, List.of());
        }
        boolean edited;
        boolean committed;
        boolean pulled;
        boolean branched;
        String branch;
        try (Git g = new Git(open(folder(dataDir)))) {
            Repository r = g.getRepository();
            branch = r.getBranch();
            edited = !IgnitionReformat.realChanges(r, g.status().call()).isEmpty();
            committed = learnerCommits(r, Constants.R_HEADS) > 0;
            pulled = teammateCommits(r, Constants.R_HEADS + BRANCH) > 0;
            branched = r.exactRef(Constants.R_HEADS + SIDE_BRANCH) != null;
        }
        boolean pushed;
        int pushes;
        try (Repository o = new FileRepositoryBuilder().setGitDir(origin(dataDir).toFile()).setMustExist(true).build()) {
            pushed = learnerCommits(o, Constants.R_HEADS + BRANCH) > 0;
            pushes = teammateCommits(o, Constants.R_HEADS + BRANCH);
        }
        List<Step> steps = new ArrayList<>();
        steps.add(new Step("edit", "Change something",
                "Open " + NAME + " in the Designer, change the Main view (the title's text, say) and save. The"
                        + " change is on the gateway's disk; git sees it, but nothing is saved in git yet.",
                "git status", edited || committed));
        steps.add(new Step("commit", "Commit it",
                "Commit… on the Graph tab: tick the resource, say what changed, Commit. A commit is a snapshot"
                        + " in this repository only; nobody else has it yet.",
                "git commit -m \"…\" -- <files>", committed));
        steps.add(new Step("push", "Push it",
                "Push sends your commits to origin, the shared copy, where your teammates get them.",
                "git push origin " + BRANCH, pushed));
        steps.add(new Step("pull", "Get Grace's change",
                "Have Grace push a change, then Fetch: the graph shows origin/" + BRANCH + " ahead of yours."
                        + " Pull brings her commit into your " + BRANCH + ".",
                "git fetch origin; git pull", pulled));
        steps.add(new Step("branch", "Try Grace's branch",
                "Grace pushed " + SIDE_BRANCH + " to try a new header. Switch to origin/" + SIDE_BRANCH
                        + " in the graph: git makes a local branch that follows it.",
                "git switch " + SIDE_BRANCH, branched));
        return new State(true, false, branch, pushes, steps);
    }

    /** Commits reachable from the refs under {@code prefix} whose author is not a seeded one. */
    static int learnerCommits(Repository r, String prefix) throws IOException {
        int n = 0;
        for (RevCommit c : reachable(r, prefix)) {
            if (!c.getAuthorIdent().getEmailAddress().endsWith(DOMAIN)) {
                n++;
            }
        }
        return n;
    }

    static int teammateCommits(Repository r, String prefix) throws IOException {
        int n = 0;
        for (RevCommit c : reachable(r, prefix)) {
            if (c.getFullMessage().contains(TEAMMATE_TRAILER)) {
                n++;
            }
        }
        return n;
    }

    private static List<RevCommit> reachable(Repository r, String prefix) throws IOException {
        List<RevCommit> out = new ArrayList<>();
        try (RevWalk w = new RevWalk(r)) {
            List<Ref> refs = prefix.endsWith("/") ? r.getRefDatabase().getRefsByPrefix(prefix)
                    : r.exactRef(prefix) == null ? List.of() : List.of(r.exactRef(prefix));
            for (Ref ref : refs) {
                ObjectId id = ref.getObjectId();
                if (id != null) {
                    w.markStart(w.parseCommit(id));
                }
            }
            for (RevCommit c : w) {
                out.add(c);
            }
        }
        return out;
    }

    /**
     * Three commits on main by Ada and Grace, a week apart, v1.0 on the last, and Grace's
     * {@value #SIDE_BRANCH} branch pushed to origin only. {@code originUrl}: where origin will be
     * once moved into place.
     */
    static void seed(Path project, Path bare, String originUrl, Instant now) throws Exception {
        Git.init().setBare(true).setDirectory(bare.toFile()).setInitialBranch(BRANCH).call().close();
        try (Git g = Git.init().setDirectory(project.toFile()).setInitialBranch(BRANCH).call()) {
            RepoHardening.harden(g.getRepository());
            write(project.resolve("project.json"), PROJECT_JSON);
            write(project.resolve("com.inductiveautomation.perspective/page-config/config.json"), PAGE_CONFIG);
            write(project.resolve("com.inductiveautomation.perspective/page-config/resource.json"),
                    resourceJson("config.json"));
            writeView(project, "Main", mainView("Pump station", false, false));
            commit(g, ident("Ada", now.minus(Duration.ofDays(21))), "Start the practice project");
            writeView(project, "Main", mainView("Pump station", true, false));
            commit(g, ident("Grace", now.minus(Duration.ofDays(14))), "Show whether pump 1 is running");
            writeView(project, "Main", mainView("North pump station", true, false));
            RevCommit v1 = commit(g, ident("Ada", now.minus(Duration.ofDays(7))), "Name the station North");
            g.tag().setName(TAG).setObjectId(v1).setAnnotated(true).setMessage("First release")
                    .setTagger(ident("Ada", now.minus(Duration.ofDays(7)))).call();

            g.remoteAdd().setName("origin").setUri(new URIish(bare.toAbsolutePath().toString())).call();
            g.push().setRemote("origin").setRefSpecs(new RefSpec(BRANCH + ":" + BRANCH)).setPushTags().call();

            g.checkout().setCreateBranch(true).setName(SIDE_BRANCH).call();
            writeView(project, "Main", mainView("North pump station", true, true));
            commit(g, ident("Grace", now.minus(Duration.ofDays(3))), "Try a blue header");
            g.push().setRemote("origin").setRefSpecs(new RefSpec(SIDE_BRANCH + ":" + SIDE_BRANCH)).call();
            g.checkout().setName(BRANCH).call();
            g.branchDelete().setBranchNames(SIDE_BRANCH).setForce(true).call();

            g.fetch().setRemote("origin").call();
            StoredConfig c = g.getRepository().getConfig();
            c.setString("branch", BRANCH, "remote", "origin");
            c.setString("branch", BRANCH, "merge", Constants.R_HEADS + BRANCH);
            c.setString("remote", "origin", "url", originUrl);
            c.save();
        }
    }

    private static RevCommit commit(Git g, PersonIdent who, String message) throws Exception {
        g.add().addFilepattern(".").call();
        return g.commit().setMessage(message).setAuthor(who).setCommitter(who).call();
    }

    private static PersonIdent ident(String name, Instant when) {
        return new PersonIdent(name, name.toLowerCase(java.util.Locale.ROOT) + DOMAIN, when, ZoneOffset.UTC);
    }

    private static Repository open(Path workTree) throws IOException {
        return new FileRepositoryBuilder().setGitDir(workTree.resolve(".git").toFile())
                .setWorkTree(workTree.toFile()).setMustExist(true).build();
    }

    private static void writeView(Path project, String name, String viewJson) throws IOException {
        Path dir = project.resolve("com.inductiveautomation.perspective/views").resolve(name);
        write(dir.resolve("view.json"), viewJson);
        write(dir.resolve("resource.json"), resourceJson("view.json"));
    }

    private static void write(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.UTF_8);
    }

    static void delete(Path p) throws IOException {
        if (!Files.exists(p)) {
            return;
        }
        try (Stream<Path> s = Files.walk(p)) {
            for (Path x : s.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(x);
            }
        }
    }

    private static final String PROJECT_JSON = """
            {
              "title": "Git practice",
              "description": "Practice project for learning git on the Versioning page. Start over rebuilds it.",
              "parent": "",
              "enabled": true,
              "inheritable": false
            }
            """;

    private static final String PAGE_CONFIG = """
            {
              "pages": {
                "/": {
                  "title": "Git practice",
                  "viewPath": "Main"
                }
              }
            }
            """;

    private static String resourceJson(String file) {
        return """
                {
                  "scope": "G",
                  "version": 1,
                  "restricted": false,
                  "overridable": true,
                  "files": [
                    "%s"
                  ],
                  "attributes": {
                    "lastModification": {
                      "actor": "practice",
                      "timestamp": "2026-12-01T00:00:00Z"
                    }
                  }
                }
                """.formatted(file);
    }

    private static String label(String name, String text, String style) {
        return """
                      {
                        "type": "ia.display.label",
                        "meta": {
                          "name": "%s"
                        },
                        "props": {
                          "text": "%s",
                          "style": {%s}
                        }
                      }""".formatted(name, text, style);
    }

    static String mainView(String title, boolean running, boolean blue) {
        String titleStyle = "\"fontSize\": \"24px\"" + (blue ? ", \"backgroundColor\": \"#1565C0\", \"color\": \"#FFFFFF\"" : "");
        String children = label("Title", title, titleStyle)
                + (running ? ",\n" + label("Status", "Pump 1: running", "") : "");
        return """
                {
                  "custom": {},
                  "params": {},
                  "props": {},
                  "root": {
                    "type": "ia.container.flex",
                    "meta": {
                      "name": "root"
                    },
                    "props": {
                      "direction": "column"
                    },
                    "children": [
                %s
                    ]
                  }
                }
                """.formatted(children);
    }

    private static String notesView(int n) {
        StringBuilder children = new StringBuilder();
        for (int i = 1; i <= n; i++) {
            children.append(i > 1 ? ",\n" : "").append(label("Note" + i, "Shift note " + i + " from Grace", ""));
        }
        return """
                {
                  "custom": {},
                  "params": {},
                  "props": {},
                  "root": {
                    "type": "ia.container.flex",
                    "meta": {
                      "name": "root"
                    },
                    "props": {
                      "direction": "column"
                    },
                    "children": [
                %s
                    ]
                  }
                }
                """.formatted(children);
    }
}

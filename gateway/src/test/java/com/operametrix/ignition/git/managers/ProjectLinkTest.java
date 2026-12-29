package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.transport.RefSpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The first checkout of a remote with commits over a project ({@link ProjectLink#checkoutOver}, the
 * step both the link of a project to a remote and a Pull on a repository with no commit end in):
 * the checkout is forced and followed by {@code clean -d} and a hard reset, so a copy of the whole
 * project folder is kept first, every time ({@link ProjectBackup}).
 */
class ProjectLinkTest {

    @TempDir
    Path dir;

    Path project;

    @BeforeEach
    void setUp() throws Exception {
        TestDataDir.install(dir);
        project = dir.resolve("projects/P");
    }

    @AfterEach
    void tearDown() throws Exception {
        TestDataDir.clear();
    }

    static void write(Path p, String text) throws Exception {
        Files.createDirectories(p.getParent());
        Files.writeString(p, text);
    }

    /** A remote with one commit: a project.json, a view the project also has, and a .gitignore. */
    Path remote() throws Exception {
        Path origin = dir.resolve("origin");
        try (Git o = Git.init().setDirectory(origin.toFile()).setInitialBranch("main").call()) {
            write(origin.resolve("project.json"), "{\"title\":\"remote\"}");
            write(origin.resolve("views/R/view.json"), "{\"r\":\"remote\"}");
            write(origin.resolve(".gitignore"), "*.log\n");
            o.add().addFilepattern(".").call();
            o.commit().setMessage("remote").setAuthor("t", "t@x").setCommitter("t", "t@x").call();
        }
        return origin;
    }

    /** A never-versioned project: a file the remote also has, files it has not, nested, and one it ignores. */
    Map<String, String> projectFiles() throws Exception {
        Map<String, String> files = new TreeMap<>();
        files.put("project.json", "{\"title\":\"mine\"}");
        files.put("views/R/view.json", "{\"r\":\"mine\"}");
        files.put("views/Mine/view.json", "{\"m\":1}");
        files.put("views/Mine/resource.json", "{\"scope\":\"G\"}");
        files.put("ignition/script-python/lib/code.py", "x = 1\n");
        files.put("cache/run.log", "ran");
        for (Map.Entry<String, String> e : files.entrySet()) {
            write(project.resolve(e.getKey()), e.getValue());
        }
        return files;
    }

    /** A repository on the project folder with origin added, as materializeRepo makes it. */
    Git linked(Path origin) throws Exception {
        Git git = Git.init().setDirectory(project.toFile()).setInitialBranch("main").call();
        git.remoteAdd().setName("origin").setUri(new org.eclipse.jgit.transport.URIish(origin.toUri().toString()))
                .call();
        return git;
    }

    /** As checkoutRemote: its branch fetched into the tracking ref, nothing checked out. */
    static void fetch(Git git) throws Exception {
        git.fetch().setRemote("origin")
                .setRefSpecs(new RefSpec("+refs/heads/main:refs/remotes/origin/main")).call();
    }

    /** Every file under {@code root} but its .git, by relative path, with its content. */
    static Map<String, String> files(Path root) throws Exception {
        Map<String, String> out = new TreeMap<>();
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path p : walk.filter(Files::isRegularFile).toList()) {
                String rel = root.relativize(p).toString().replace('\\', '/');
                if (!rel.startsWith(".git/")) {
                    out.put(rel, Files.readString(p));
                }
            }
        }
        return out;
    }

    @Test
    void linkingAProjectWithContentToARemoteWithCommitsKeepsACopyOfTheFolder() throws Exception {
        Path origin = remote();
        Map<String, String> mine = projectFiles();
        try (Git git = linked(origin)) {
            fetch(git);

            Path backup = ProjectLink.checkoutOver(git, "P", "origin", "main");

            assertThat(files(backup)).as("every file the project had, gitignored too").isEqualTo(mine);
            assertThat(backup.resolve(".git")).isDirectory();
            assertThat(backup.getParent()).isEqualTo(dir.resolve("var/git-release/kept/P"));
            assertThat(project.resolve("project.json")).hasContent("{\"title\":\"remote\"}");
            assertThat(project.resolve("views/Mine")).doesNotExist();
            assertThat(git.getRepository().getBranch()).isEqualTo("main");
            assertThat(ProjectBackup.list("P")).containsExactly(ProjectBackup.shown(backup));
            assertThat(git.getRepository().getRefDatabase().getRefsByPrefix(PageReset.BACKUP_PREFIX))
                    .as("the folder copy is the backup; no ref").isEmpty();
        }
    }

    /**
     * A repository whose first checkout never happened (an init that failed after git init), pulled:
     * the Pull goes to the same first checkout, and the folder is kept the same way.
     */
    @Test
    void aPullOnARepositoryWithNoCommitKeepsACopyOfTheFolder() throws Exception {
        Path origin = remote();
        linked(origin).close();
        Map<String, String> mine = projectFiles();
        try (Git git = Git.open(project.toFile())) {
            assertThat(git.getRepository().resolve("HEAD")).isNull();
            fetch(git);

            Path backup = ProjectLink.checkoutOver(git, "P", "origin", "main");

            assertThat(files(backup)).isEqualTo(mine);
            assertThat(project.resolve("views/R/view.json")).hasContent("{\"r\":\"remote\"}");
        }
    }

    /** Unconditional: a folder with nothing but its new .git is kept as well. */
    @Test
    void anEmptyProjectFolderIsKeptToo() throws Exception {
        Path origin = remote();
        try (Git git = linked(origin)) {
            fetch(git);

            Path backup = ProjectLink.checkoutOver(git, "P", "origin", "main");

            assertThat(backup.resolve(".git")).isDirectory();
            assertThat(files(backup)).isEmpty();
            assertThat(ProjectBackup.list("P")).containsExactly(ProjectBackup.shown(backup));
            assertThat(project.resolve("project.json")).hasContent("{\"title\":\"remote\"}");
        }
    }

    /** A checkout that fails after the copy names it, and the copy holds the project's files. */
    @Test
    void aFailedCheckoutNamesTheBackup() throws Exception {
        Path origin = remote();
        Map<String, String> mine = projectFiles();
        try (Git git = linked(origin)) {
            // Nothing fetched: origin/main does not resolve, so the checkout fails.
            Throwable failed = org.assertj.core.api.Assertions.catchThrowable(
                    () -> ProjectLink.checkoutOver(git, "P", "origin", "main"));

            assertThat(ProjectBackup.list("P")).hasSize(1);
            String backup = ProjectBackup.list("P").get(0);
            assertThat(failed).hasMessageContaining("the project folder as it was is kept for 7 days at " + backup);
            assertThat(files(dir.resolve(backup))).isEqualTo(mine);
        }
    }
}

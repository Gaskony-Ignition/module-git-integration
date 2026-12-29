package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The first checkout of a remote with commits over a project ({@link ProjectLink#checkoutOver}, the
 * step both the link of a project to a remote and a Pull on a repository with no commit end in):
 * the checkout is forced and followed by {@code clean -d} and a hard reset, so every file the
 * project had is kept first in a {@code -link} backup, a root commit since HEAD is unborn.
 */
class ProjectLinkTest {

    @TempDir
    Path dir;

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
    Map<String, String> projectFiles(Path project) throws Exception {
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

    /** As checkoutRemote: origin set, its branch fetched into the tracking ref, nothing checked out. */
    static void fetch(Git git, Path origin) throws Exception {
        git.fetch().setRemote("origin")
                .setRefSpecs(new RefSpec("+refs/heads/main:refs/remotes/origin/main")).call();
    }

    static String blob(Git g, String ref, String path) throws Exception {
        try (RevWalk w = new RevWalk(g.getRepository())) {
            RevCommit c = w.parseCommit(g.getRepository().resolve(ref));
            try (TreeWalk t = TreeWalk.forPath(g.getRepository(), path, c.getTree())) {
                return t == null ? null
                        : new String(g.getRepository().open(t.getObjectId(0)).getBytes(), StandardCharsets.UTF_8);
            }
        }
    }

    /** Every file the project had, read back from the backup; null for one it does not hold. */
    static Map<String, String> fromBackup(Git git, String ref, Map<String, String> files) throws Exception {
        Map<String, String> out = new TreeMap<>();
        for (String p : files.keySet()) {
            out.put(p, ref == null || git.getRepository().resolve(ref) == null ? null : blob(git, ref, p));
        }
        return out;
    }

    @Test
    void linkingAProjectWithContentToARemoteWithCommitsKeepsEveryFileInALinkBackup() throws Exception {
        Path origin = remote();
        Path project = dir.resolve("projects/P");
        Map<String, String> files = projectFiles(project);
        // As materializeRepo: a new repository on the project folder, origin added, then checkoutRemote.
        try (Git git = Git.init().setDirectory(project.toFile()).setInitialBranch("main").call()) {
            git.remoteAdd().setName("origin").setUri(new org.eclipse.jgit.transport.URIish(origin.toUri().toString()))
                    .call();
            fetch(git, origin);

            String backup = ProjectLink.checkoutOver(git, "origin", "main");

            assertThat(fromBackup(git, backup, files)).as("every file the project had, from the backup")
                    .isEqualTo(files);
            assertThat(project.resolve("project.json")).hasContent("{\"title\":\"remote\"}");
            assertThat(project.resolve("views/Mine")).doesNotExist();
            assertThat(backup).startsWith(PageReset.BACKUP_PREFIX).endsWith("-link");
            try (RevWalk w = new RevWalk(git.getRepository())) {
                assertThat(w.parseCommit(git.getRepository().resolve(backup)).getParentCount())
                        .as("a root commit: HEAD was unborn").isZero();
            }
            assertThat(git.getRepository().getBranch()).isEqualTo("main");
            assertThat(ProjectLink.backups(project)).containsExactly(backup);
        }
    }

    /**
     * A repository whose first checkout never happened (an init that failed after git init), pulled:
     * the Pull goes to the same first checkout, and the files are kept the same way.
     */
    @Test
    void aPullOnARepositoryWithNoCommitKeepsEveryFileInALinkBackup() throws Exception {
        Path origin = remote();
        Path project = dir.resolve("projects/P");
        try (Git git = Git.init().setDirectory(project.toFile()).setInitialBranch("main").call()) {
            git.remoteAdd().setName("origin").setUri(new org.eclipse.jgit.transport.URIish(origin.toUri().toString()))
                    .call();
        }
        // Edited on the gateway since the failed init, with nothing ever committed.
        Map<String, String> files = projectFiles(project);
        try (Git git = Git.open(project.toFile())) {
            assertThat(git.getRepository().resolve("HEAD")).isNull();
            // As pullImpl with no HEAD: checkoutRemote's fetch, then the first checkout.
            fetch(git, origin);

            String backup = ProjectLink.checkoutOver(git, "origin", "main");

            assertThat(fromBackup(git, backup, files)).as("every file the project had, from the backup")
                    .isEqualTo(files);
            assertThat(project.resolve("views/R/view.json")).hasContent("{\"r\":\"remote\"}");
            assertThat(backup).endsWith("-link");
        }
    }

    @Test
    void anEmptyProjectFolderWritesNoBackup() throws Exception {
        Path origin = remote();
        Path project = Files.createDirectories(dir.resolve("projects/P"));
        try (Git git = Git.init().setDirectory(project.toFile()).setInitialBranch("main").call()) {
            git.remoteAdd().setName("origin").setUri(new org.eclipse.jgit.transport.URIish(origin.toUri().toString()))
                    .call();
            fetch(git, origin);

            assertThat(ProjectLink.checkoutOver(git, "origin", "main")).isNull();
            assertThat(ProjectLink.backups(project)).isEmpty();
            assertThat(project.resolve("project.json")).hasContent("{\"title\":\"remote\"}");
        }
        assertThat(ProjectLink.backups(dir.resolve("projects/None"))).isEqualTo(List.of());
    }
}

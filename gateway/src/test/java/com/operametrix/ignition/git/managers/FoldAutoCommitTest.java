package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** When a change is folded into the gateway's last commit, and when it never is. */
class FoldAutoCommitTest {

    private static final String P = "config/resources/core/ignition/";

    @TempDir
    Path dir;

    private void write(String rel) throws Exception {
        Path f = dir.resolve(rel);
        Files.createDirectories(f.getParent());
        Files.writeString(f, rel);
    }

    private RevCommit commit(Git git, String author, String message, String... files) throws Exception {
        for (String f : files) {
            write(f);
        }
        git.add().addFilepattern(".").call();
        return git.commit().setMessage(message).setAuthor(author, "").setCommitter(author, "").call();
    }

    @Test
    void generatedFilesJoinTheCommitOfTheSameProvider() throws Exception {
        try (Git git = Git.init().setDirectory(dir.toFile()).call()) {
            commit(git, "someone", "base", "README");
            commit(git, "gw", "Added tag-provider", P + "tag-provider/Prov/config.json");
            RevCommit target = DataDirGitManager.foldTarget(git.getRepository(),
                    List.of(P + "tag-group/Prov/Default/config.json"), System.currentTimeMillis(), "gw",
                    git.getRepository().resolve("HEAD"));
            assertThat(target).isNotNull();
            assertThat(target.getShortMessage()).isEqualTo("Added tag-provider");
        }
    }

    @Test
    void anotherResourceIsNotFolded() throws Exception {
        try (Git git = Git.init().setDirectory(dir.toFile()).call()) {
            commit(git, "someone", "base", "README");
            commit(git, "gw", "Added tag-provider", P + "tag-provider/Prov/config.json");
            assertThat(DataDirGitManager.foldTarget(git.getRepository(), List.of(P + "holiday/Other/config.json"),
                    System.currentTimeMillis(), "gw",
                    git.getRepository().resolve("HEAD"))).isNull();
        }
    }

    @Test
    void aPersonsCommitIsNeverRewritten() throws Exception {
        try (Git git = Git.init().setDirectory(dir.toFile()).call()) {
            commit(git, "someone", "base", "README");
            commit(git, "alice", "Edited", P + "tag-provider/Prov/config.json");
            assertThat(DataDirGitManager.foldTarget(git.getRepository(),
                    List.of(P + "tag-group/Prov/Default/config.json"), System.currentTimeMillis(), "gw",
                    git.getRepository().resolve("HEAD"))).isNull();
        }
    }

    @Test
    void aCommitOlderThanTheWindowIsNotFolded() throws Exception {
        try (Git git = Git.init().setDirectory(dir.toFile()).call()) {
            commit(git, "someone", "base", "README");
            commit(git, "gw", "Added tag-provider", P + "tag-provider/Prov/config.json");
            long later = System.currentTimeMillis() + DataDirGitManager.FOLD_WINDOW_MS + 5_000;
            assertThat(DataDirGitManager.foldTarget(git.getRepository(),
                    List.of(P + "tag-group/Prov/Default/config.json"), later, "gw",
                    git.getRepository().resolve("HEAD"))).isNull();
        }
    }

    @Test
    void aPushedCommitIsNeverRewritten() throws Exception {
        try (Git git = Git.init().setDirectory(dir.toFile()).call()) {
            commit(git, "someone", "base", "README");
            RevCommit c = commit(git, "gw", "Added tag-provider", P + "tag-provider/Prov/config.json");
            git.getRepository().updateRef("refs/remotes/origin/main").link("refs/heads/master");
            org.eclipse.jgit.lib.RefUpdate ru = git.getRepository().updateRef("refs/remotes/origin/main");
            ru.setNewObjectId(c);
            ru.forceUpdate();
            assertThat(DataDirGitManager.foldTarget(git.getRepository(),
                    List.of(P + "tag-group/Prov/Default/config.json"), System.currentTimeMillis(), "gw",
                    git.getRepository().resolve("HEAD"))).isNull();
        }
    }

    @Test
    void anExplicitGatewayCommitIsNotFolded() throws Exception {
        try (Git git = Git.init().setDirectory(dir.toFile()).call()) {
            commit(git, "someone", "base", "README");
            commit(git, "gw", "Git policy changed", P + "tag-provider/Prov/config.json");
            // Not the auto-committer's own last commit.
            assertThat(DataDirGitManager.foldTarget(git.getRepository(),
                    List.of(P + "tag-group/Prov/Default/config.json"), System.currentTimeMillis(), "gw", null)).isNull();
        }
    }

    @Test
    void resourceKeyIsModuleAndName() {
        assertThat(DataDirGitManager.resourceKey(P + "tag-group/Prov/Default/config.json")).isEqualTo("ignition/Prov");
        assertThat(DataDirGitManager.resourceKey(P + "tag-definition/Prov/unary-resource.json"))
                .isEqualTo("ignition/Prov");
        assertThat(DataDirGitManager.resourceKey("config/resources/core/ignition/translations/resource.json")).isNull();
        assertThat(DataDirGitManager.resourceKey("projects/x/a.json")).isNull();
    }

    @Test
    void committedChangesListTheFilesWithTheirTypes() throws Exception {
        try (Git git = Git.init().setDirectory(dir.toFile()).call()) {
            commit(git, "someone", "base", "README");
            RevCommit c = commit(git, "gw", "x", P + "tag-provider/Prov/config.json");
            assertThat(DataDirGitManager.committedChanges(git.getRepository(), c))
                    .containsExactly(new DataDirGitManager.ConfigChange(P + "tag-provider/Prov/config.json", "ADDED"));
        }
    }
}

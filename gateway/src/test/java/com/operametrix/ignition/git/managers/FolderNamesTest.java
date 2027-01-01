package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.MergeCommand;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link FolderNames}: what stopped Ignition 8.3.10 and the 2027 beta when it was tried on a gateway, and no more. */
class FolderNamesTest {

    private static final String S = "ignition/script-python/";

    @TempDir
    Path dir;

    private static void resource(Path project, String folder) throws Exception {
        Files.writeString(Files.createDirectories(project.resolve(folder)).resolve("resource.json"), "{}");
        Files.writeString(project.resolve(folder).resolve("code.py"), "x = 1\n");
    }

    @Test
    void theFoldersThatStopIgnitionAndNoOthers() throws Exception {
        for (String stops : List.of("Load %", "%", "a%b", "%2", "%zz", "%-1", "% 1", "%u0041", "100%", "50% x", "%%", "%25%",
                "%2f", "%2F%2f", "%2e", "%2e%2e", "...")) {
            Path p = dir.resolve("stops");
            resource(p, S + stops);
            assertThat(FolderNames.in(p)).as(stops).containsExactly(S + stops);
            Files.move(p, dir.resolve("done" + System.nanoTime()));
        }
        Path p = dir.resolve("p");
        for (String starts : List.of("Load %25", "a%2Fb", "a%2fb", "%00", "%ff", "%c3%bc", "%5c", "%20", "%43ON", "a+b",
                "a%2eb.", "%2E%2E%2Fx", ".hid", "a.", "a..b", "ok", "50%.tmp", "50%.deleted-1")) {
            resource(p, S + starts);
        }
        // Inside a resource, and where Ignition does not look.
        Files.createDirectories(p.resolve(S + "ok/Load %"));
        Files.createDirectories(p.resolve(S + "x.tmp/Load %"));
        Files.createDirectories(p.resolve(".git/refs/heads/50%"));
        Files.createDirectories(p.resolve("ignition/Load %"));
        Files.createDirectories(p.resolve("Load %"));
        resource(p, S + "a/...");
        resource(p, "com.inductiveautomation.perspective/views/...");
        Files.createDirectories(p.resolve(S + "..../in"));
        assertThat(FolderNames.in(p)).isEmpty();
        // A plain folder, one above a resource, any third level, and below a unary resource.
        resource(p, S + "50%/in %");
        Files.createDirectories(p.resolve("docs/notes/a%"));
        Files.createDirectories(p.resolve(S + "u/a%"));
        Files.writeString(p.resolve(S + "u/unary-resource.json"), "{}");
        assertThat(FolderNames.in(p)).containsExactlyInAnyOrder(S + "50%", S + "50%/in %", "docs/notes/a%", S + "u/a%");
    }

    @Test
    void aReleaseGetsTheNamesIgnitionStores() throws Exception {
        resource(dir, S + "Load %");
        resource(dir, S + "50%/in %");
        resource(dir, S + "Done %25");
        FolderNames.store(dir);
        assertThat(FolderNames.in(dir)).isEmpty();
        for (String f : List.of("Load %25", "50%25/in %25", "Done %25")) {
            assertThat(dir.resolve(S + f + "/code.py")).exists();
        }
        resource(dir, S + "Load %");
        assertThatThrownBy(() -> FolderNames.store(dir)).isInstanceOf(Refusal.class)
                .hasMessageContaining(S + "Load % and Load %25");
        assertThat(dir.resolve(S + "Load %/code.py")).exists();
        Files.move(dir.resolve(S + "Load %"), dir.resolve(S + "..."));
        assertThatThrownBy(() -> FolderNames.store(dir)).isInstanceOf(Refusal.class).hasMessageContaining("only dots");
    }

    private static RevCommit commit(Git g, String message) throws Exception {
        g.add().addFilepattern(".").call();
        g.add().addFilepattern(".").setUpdate(true).call();
        return g.commit().setMessage(message).setAuthor("t", "t@x").setCommitter("t", "t@x").call();
    }

    private static Map<String, String> state(Repository r) throws Exception {
        Map<String, String> out = new TreeMap<>();
        try (var files = Files.walk(r.getWorkTree().toPath())) {
            for (Path f : files.filter(Files::isRegularFile).filter(f -> !f.toString().contains("/.git/")).toList()) {
                out.put(f.toString(), Files.readString(f));
            }
        }
        out.put("HEAD", r.resolve("HEAD").name());
        return out;
    }

    interface Step {
        void run() throws Exception;
    }

    private static void refused(Repository r, String folder, Step step) throws Exception {
        Map<String, String> before = state(r);
        assertThatThrownBy(step::run).isInstanceOf(Refusal.class).hasMessageContaining("Nothing was changed: p's")
                .hasMessageContaining(folder);
        assertThat(state(r)).isEqualTo(before);
    }

    /** In a project's own repository and in the gateway's: each operation's own check, before it changes anything. */
    @Test
    void everyOperationOfGitRefusesOne() throws Exception {
        for (String prefix : List.of("", "projects/p/")) {
            Path work = Files.createDirectories(prefix.isEmpty() ? dir.resolve("projects/p") : dir.resolve("data"));
            Path p = work.resolve(prefix);
            Files.createDirectories(p);
            Files.writeString(p.resolve("project.json"), "{\"title\":\"p\",\"enabled\":true}");
            resource(p, S + "m");
            try (Git g = Git.init().setDirectory(work.toFile()).setInitialBranch("main").call()) {
                Repository r = g.getRepository();
                RevCommit first = commit(g, "first");
                g.checkout().setCreateBranch(true).setName("theirs").call();
                resource(p, S + "Load %");
                RevCommit bad = commit(g, "percent");
                Files.writeString(p.resolve(S + "Load %/code.py"), "x = 2\n");
                RevCommit changed = commit(g, "changed");
                g.checkout().setName("main").call();
                String folder = S + "Load % in ";
                // Switch, reset, restore, link and the like lay a commit down; a merge, a cherry-pick and a revert merge one in.
                refused(r, folder, () -> ProjectFile.check(r, bad));
                refused(r, folder, () -> ProjectFile.check(r, bad, List.of(prefix + S + "Load %/code.py")));
                ProjectFile.check(r, bad, List.of(prefix + S + "m/code.py"));
                refused(r, folder, () -> ProjectFile.checkMerge(r, first, null, bad));
                refused(r, folder, () -> ProjectFile.checkMerge(r, first, bad, changed));
                refused(r, folder, () -> ProjectFile.checkClone(r, bad, "p"));
                refused(r, folder, () -> GitManager.mergeInTree(g, bad, MergeCommand.FastForwardMode.FF, "m", true, null));
                assertThatThrownBy(() -> ProjectFile.check(r, bad)).hasMessageContaining("rename that folder to Load %25");

                // One that is on disk already is no reason: what else comes, and the good name, can come in.
                g.merge().include(changed).call();
                ProjectFile.check(r, bad);
                Files.move(p.resolve(S + "Load %"), p.resolve(S + "Load %25"));
                RevCommit good = commit(g, "renamed");
                ProjectFile.check(r, good);
                // A merge that leaves it as it was brings none in, and taking the good commit back does.
                ProjectFile.checkMerge(r, good, bad, commit(g, "nothing"));
                refused(r, folder, () -> ProjectFile.checkMerge(r, good, good, changed));
                resource(p, S + "...");
                RevCommit dots = commit(g, "dots");
                g.checkout().setName("theirs").call();
                refused(r, "script folder " + S + "... in ", () -> ProjectFile.check(r, dots));
            }
        }
    }
}

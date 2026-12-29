package com.operametrix.ignition.git.managers;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Project names and client-supplied paths never leave the project or repository. */
class SafePathsTest {

    @TempDir
    Path data;

    @Test
    void projectNamesAreIgnitionNamesOnly() {
        assertThat(SafePaths.projectName("Demo_Mining-2")).isEqualTo("Demo_Mining-2");
        for (String bad : new String[]{null, "", "..", ".", "../config", "a/b", "a\\b", "a b", "/etc", "C:x"}) {
            assertThatThrownBy(() -> SafePaths.projectName(bad)).as(String.valueOf(bad))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(SafePaths.projectFolder(data, "A")).isEqualTo(data.resolve("projects").resolve("A").toAbsolutePath());
        assertThatThrownBy(() -> SafePaths.projectFolder(data, "..")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void repoPathsStayRelativeAndOutOfGit() {
        assertThat(SafePaths.repoPath("ignition/x/view.json")).isEqualTo("ignition/x/view.json");
        assertThat(SafePaths.repoPath("a\\b.json")).isEqualTo("a/b.json");
        for (String bad : new String[]{"/etc/passwd", "../../etc/passwd", "a/../../b", ".git/config",
                "x/.GIT/HEAD", "C:/Windows/win.ini", "", " "}) {
            assertThatThrownBy(() -> SafePaths.repoPath(bad)).as(bad).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void aSymlinkLeadingOutOfTheRepositoryIsRefused() throws Exception {
        Path repo = Files.createDirectories(data.resolve("repo"));
        Path outside = Files.writeString(data.resolve("secret.txt"), "secret");
        Files.writeString(repo.resolve("ok.txt"), "ok");
        Files.createSymbolicLink(repo.resolve("link.txt"), outside);
        Files.createSymbolicLink(repo.resolve("dir"), data);
        assertThat(SafePaths.readCapped(SafePaths.resolve(repo, "ok.txt"), 100)).isEqualTo("ok");
        assertThatThrownBy(() -> SafePaths.resolve(repo, "link.txt")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SafePaths.resolve(repo, "dir/secret.txt")).isInstanceOf(IllegalArgumentException.class);
        assertThat(SafePaths.readCapped(SafePaths.resolve(repo, "missing.txt"), 100)).isEmpty();
    }

    @Test
    void readsAreCappedAndRegularFilesOnly() throws Exception {
        Path big = Files.write(data.resolve("big.bin"), new byte[2048]);
        assertThatThrownBy(() -> SafePaths.readCapped(big, 1024)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SafePaths.readCapped(data, 1024)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void errorsDoNotNameTheInstallFolder() {
        Path root = Path.of("/usr/local/bin/ignition/data");
        assertThat(SafePaths.redact("Cannot open /usr/local/bin/ignition/data/projects/A/.git/HEAD", root))
                .isEqualTo("Cannot open projects/A/.git/HEAD");
        assertThat(SafePaths.redact("in /usr/local/bin/ignition/data", root)).isEqualTo("in .");
    }

    /** A real gateway answers its data folder as the relative path {@code data}. */
    @Test
    void aPathBelowARelativeDataFolderLosesTheFolder() {
        Path root = Path.of("data");
        String backup = "var/git-release/kept/P/20261229T101500Z";
        assertThat(SafePaths.redact("data/" + backup, root)).isEqualTo(backup);
        assertThat(SafePaths.redact("data\\var\\git-release\\kept\\P", root)).isEqualTo("var\\git-release\\kept\\P");
        assertThat(SafePaths.redact("kept for 7 days at data/" + backup + ".", root))
                .isEqualTo("kept for 7 days at " + backup + ".");
        assertThat(SafePaths.redact("kept for 7 days at\ndata/" + backup, root))
                .isEqualTo("kept for 7 days at\n" + backup);
        for (String below : new String[]{"projects/X/project.json", "config/resources/core/x.json",
                "git-practice/origin.git", ".git/index.lock", ".gitignore"}) {
            assertThat(SafePaths.redact("Cannot write data/" + below, root)).isEqualTo("Cannot write " + below);
        }
    }

    /** A data folder given as {@code ./data} puts that same form in its paths. */
    @Test
    void aDotSlashDataFolderIsTakenOffInBothForms() {
        Path root = Path.of("./data");
        assertThat(SafePaths.redact("Cannot open data/var/x", root)).isEqualTo("Cannot open var/x");
        assertThat(SafePaths.redact("Cannot open " + root.resolve("var/x"), root)).isEqualTo("Cannot open var/x");
        assertThat(SafePaths.redact("Cannot open ../data/var/x", root)).isEqualTo("Cannot open ../data/var/x");
    }

    /**
     * An install path that itself holds {@code " data/config/"}: the full path goes whole. Run in a
     * JVM of its own, as the working directory is what a relative data folder is resolved against.
     */
    @Test
    void anInstallPathHoldingTheRelativeFormIsStillTakenOffWhole() throws Exception {
        Path cwd = Files.createDirectories(data.resolve("Plant data/config/ign"));
        String classes = Path.of(SafePaths.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                + File.pathSeparator
                + Path.of(RedactInstallPath.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classes, RedactInstallPath.class.getName())
                // Its error output stays out of what is compared: a JVM told its options by the
                // environment (JAVA_TOOL_OPTIONS) says so there.
                .directory(cwd.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        String out = new String(p.getInputStream().readAllBytes());
        assertThat(p.waitFor()).as(out).isZero();
        assertThat(out.trim()).isEqualTo("Cannot open projects/A/x");
    }

    static class RedactInstallPath {
        public static void main(String[] args) {
            Path root = Path.of("data");
            System.out.println(SafePaths.redact("Cannot open " + root.toAbsolutePath().resolve("projects/A/x"), root));
        }
    }

    /**
     * A space can be inside a folder's name, so the word {@code data} after one may be its end. Only
     * before a name the module does not use below the data folder: {@code Plant data/config/x} is cut.
     */
    @Test
    void aFolderWhoseNameEndsInTheWordDataIsKept() {
        for (String other : new String[]{"Plant data/view.json", "views/Plant data/Overview/view.json"}) {
            assertThat(SafePaths.redact(other, Path.of("data"))).isEqualTo(other);
        }
    }

    @Test
    void aNameThatOnlyEndsInTheRelativeDataFolderIsKept() {
        for (String other : new String[]{"metadata/var/x", "my-data/var/x", "x.data/var/y", "/opt/data/var/x",
                "a\\data\\var\\x", "git@host:data/projects/repo.git", "database/var/x", "no data",
                "Großdata/var/x", "vorrådata/var/x"}) {
            assertThat(SafePaths.redact(other, Path.of("data"))).isEqualTo(other);
        }
    }
}

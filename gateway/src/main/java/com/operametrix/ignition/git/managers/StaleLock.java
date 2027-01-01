package com.operametrix.ignition.git.managers;

import com.operametrix.ignition.git.automation.GitEvent;
import com.operametrix.ignition.git.automation.GitEvents;
import org.eclipse.jgit.errors.LockFailedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * {@code .git/index.lock}, which git makes while it writes the index and which stays when git is stopped
 * at that moment. No commit can be made until it is gone. It is never removed here: a git on another
 * machine or in another container that has this folder may be using it, and cannot be seen from here.
 */
public final class StaleLock {

    private static final Logger logger = LoggerFactory.getLogger(StaleLock.class);

    private StaleLock() {
    }

    /** Warns of one in any repository of this gateway: the data directory's and each project's own. */
    public static void atStartup() {
        Path data = GitManager.getDataFolderPath();
        warn(data.resolve(".git"), null);
        Path projects = data.resolve("projects");
        if (!Files.isDirectory(projects)) {
            return;
        }
        try (DirectoryStream<Path> dirs = Files.newDirectoryStream(projects, Files::isDirectory)) {
            for (Path dir : dirs) {
                warn(dir.resolve(".git"), dir.getFileName().toString());
            }
        } catch (IOException e) {
            logger.warn("Could not look for lock files left in the projects' repositories.", e);
        }
    }

    /** An event naming {@code gitDir}'s index.lock and its age, if there is one. {@code project}: null for the gateway's. */
    static void warn(Path gitDir, String project) {
        Path lock = gitDir.resolve("index.lock");
        try {
            if (Files.isRegularFile(lock)) {
                long minutes = Math.max(0, System.currentTimeMillis() - Files.getLastModifiedTime(lock).toMillis()) / 60_000;
                fire(project, shown(lock) + " is there, " + (minutes < 120 ? minutes + " minute(s)" : minutes / 60 + " hours")
                        + " old: git may have been stopped part way, or another git is using this repository. Nothing can"
                        + " be committed in it until the file is gone. If no git is running on it, delete the file.");
            }
        } catch (IOException | RuntimeException e) {
            logger.warn("Could not look at the lock file {}.", lock, e);
        }
    }

    private static void fire(String project, String text) {
        logger.warn(text);
        GitEvent.Builder event = GitEvent.of("lock");
        GitEvents.fire((project == null ? event.config() : event.project(project)).warning(text));
    }

    /** {@link #met} for the lock file somewhere in {@code e}'s causes, or null when that is not what went wrong. */
    public static String metIn(Throwable e) {
        Throwable t = e;
        for (int i = 0; i < 10 && t != null; i++) {
            if (t instanceof LockFailedException locked) {
                return met(locked);
            }
            t = t.getCause();
        }
        return null;
    }

    /** What to say when git met a lock file, naming it. */
    static String met(LockFailedException e) {
        String file = e.getFile() == null ? "a .lock file in .git" : shown(Path.of(e.getFile().getPath() + ".lock"));
        return "Another git process is writing this repository, or one was stopped part way and left its lock file: "
                + file + ". If it is still there in a minute and no git is running on this gateway, delete that file.";
    }

    /** Below the data folder, as the page names files; a unit test has no gateway to ask for it. */
    private static String shown(Path file) {
        try {
            return SafePaths.redact(file.toString(), GitManager.getDataFolderPath());
        } catch (RuntimeException e) {
            return file.toString();
        }
    }
}

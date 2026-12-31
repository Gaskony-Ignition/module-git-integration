package com.operametrix.ignition.git.managers;

import com.operametrix.ignition.git.automation.GitEvent;
import com.operametrix.ignition.git.automation.GitEvents;
import org.eclipse.jgit.errors.LockFailedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * {@code .git/index.lock}, which git makes while it writes the index and which stays when the gateway
 * is stopped at that moment. No commit can be made until it is gone, so one left from before this
 * gateway started is removed at start-up, unless another process may be using it.
 */
public final class StaleLock {

    private static final Logger logger = LoggerFactory.getLogger(StaleLock.class);

    private StaleLock() {
    }

    /** Every repository of this gateway: the data directory's and each project's own. */
    public static void atStartup() {
        long started = ManagementFactory.getRuntimeMXBean().getStartTime();
        Path data = GitManager.getDataFolderPath();
        clear(data.resolve(".git"), null, started);
        Path projects = data.resolve("projects");
        if (!Files.isDirectory(projects)) {
            return;
        }
        try (DirectoryStream<Path> dirs = Files.newDirectoryStream(projects, Files::isDirectory)) {
            for (Path dir : dirs) {
                clear(dir.resolve(".git"), dir.getFileName().toString(), started);
            }
        } catch (IOException e) {
            logger.warn("Could not look for lock files left in the projects' repositories.", e);
        }
    }

    /**
     * Removes {@code gitDir}'s index.lock when it was written before {@code started} and no other process
     * may be using it; an event says which of the two happened. {@code project}: null for the gateway's.
     *
     * @return whether it was removed
     */
    static boolean clear(Path gitDir, String project, long started) {
        Path lock = gitDir.resolve("index.lock");
        try {
            if (!Files.isRegularFile(lock) || Files.getLastModifiedTime(lock).toMillis() >= started) {
                return false;
            }
            String holder = holder(lock);
            if (holder != null) {
                fire(project, "Left " + shown(lock) + " in place: " + holder + " may be using it. Nothing can be"
                        + " committed in that repository until it is gone.");
                return false;
            }
            Files.delete(lock);
            fire(project, "Removed " + shown(lock) + ", left when git was stopped part way before this gateway"
                    + " started. Nothing could have been committed in that repository while it was there.");
            return true;
        } catch (IOException | RuntimeException e) {
            logger.warn("Could not remove the lock file {}; nothing can be committed there until it is gone.", lock, e);
            return false;
        }
    }

    private static void fire(String project, String text) {
        logger.warn(text);
        GitEvent.Builder event = GitEvent.of("lock");
        GitEvents.fire((project == null ? event.config() : event.project(project)).warning(text));
    }

    /**
     * Another process that may hold the lock: one that has the file open, or a git working in that
     * repository (git keeps the lock with the file closed while an editor is open). Null when there is
     * none. Where a git process does not show its folder, it counts as working in this one.
     */
    static String holder(Path lock) {
        Path work = lock.toAbsolutePath().normalize().getParent().getParent();
        long self = ProcessHandle.current().pid();
        List<ProcessHandle> others = ProcessHandle.allProcesses().filter(p -> p.pid() != self).toList();
        for (ProcessHandle p : others) {
            Path proc = Path.of("/proc", Long.toString(p.pid()));
            if (hasOpen(proc.resolve("fd"), lock)) {
                return "process " + p.pid();
            }
            if (name(p, proc).startsWith("git") && !ended(proc)) {
                Path folder = link(proc.resolve("cwd"));
                if (folder == null || folder.startsWith(work)) {
                    return "a running git (process " + p.pid() + ")";
                }
            }
        }
        return null;
    }

    private static boolean hasOpen(Path fds, Path lock) {
        Path real = lock.toAbsolutePath().normalize();
        try (DirectoryStream<Path> open = Files.newDirectoryStream(fds)) {
            for (Path fd : open) {
                if (real.equals(link(fd))) {
                    return true;
                }
            }
        } catch (IOException | RuntimeException e) {
            // No /proc here, another user's process, or one that has just ended.
            return false;
        }
        return false;
    }

    /** Ended, and still listed only because nobody has collected it: common in a container. */
    private static boolean ended(Path proc) {
        try {
            return Files.readAllLines(proc.resolve("status")).stream().anyMatch(l -> l.matches("State:\\s+[ZX].*"));
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private static Path link(Path p) {
        try {
            return Files.readSymbolicLink(p);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** The program's name; from /proc, which shows other users' processes too, else from the platform. */
    private static String name(ProcessHandle p, Path proc) {
        try {
            return Files.readString(proc.resolve("comm")).trim().toLowerCase(Locale.ROOT);
        } catch (IOException e) {
            String command = p.info().command().orElse("");
            return command.substring(Math.max(command.lastIndexOf('/'), command.lastIndexOf('\\')) + 1)
                    .toLowerCase(Locale.ROOT);
        }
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
                + file + ". If it is still there in a minute and no git is running on this gateway, delete that file;"
                + " a gateway restart removes a left-over index.lock too.";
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

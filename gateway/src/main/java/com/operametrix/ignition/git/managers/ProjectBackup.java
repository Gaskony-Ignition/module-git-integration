package com.operametrix.ignition.git.managers;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * The one rule that protects a project's files from a release and from a link to a remote: before
 * anything replaces them, the whole project folder, {@code .git} included, is moved or copied to
 * {@code <data>/var/git-release/kept/<project>/<UTC time>}, every time. A backup stays seven days and
 * is removed only by {@link #sweep}, which runs at start-up and before each new backup.
 */
public final class ProjectBackup {

    private static final Logger logger = LoggerFactory.getLogger(ProjectBackup.class);

    /** How long a backup stays. */
    public static final long KEEP_MS = 7L * 24 * 60 * 60 * 1000;

    static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    private ProjectBackup() {
    }

    /** {@code <data>/var/git-release/kept}. */
    public static Path root() {
        return GitManager.getDataFolderPath().resolve("var").resolve("git-release").resolve("kept");
    }

    /** Moves {@code folder} to a new backup of {@code project} and answers where it is. */
    public static Path moveAside(String project, Path folder) throws IOException {
        Path dest = next(project);
        Files.move(folder, dest);
        logger.info("The project folder of '{}' is kept for 7 days at {}.", project, dest);
        return dest;
    }

    /** Copies {@code folder} to a new backup of {@code project} and answers where it is. */
    public static Path copyAside(String project, Path folder) throws IOException {
        Path dest = next(project);
        copyTree(folder, dest);
        logger.info("A copy of the project folder of '{}' is kept for 7 days at {}.", project, dest);
        return dest;
    }

    /**
     * A backup as every answer names it: below the data folder ({@code var/git-release/kept/…}), never
     * where the gateway is installed. The gateway log has the full path.
     */
    public static String shown(Path backup) {
        return SafePaths.redact(backup.toString(), GitManager.getDataFolderPath()).replace('\\', '/');
    }

    /** The backups of {@code project}, newest first, as {@link #shown}. */
    public static List<String> list(String project) throws IOException {
        Path dir = root().resolve(SafePaths.projectName(project));
        List<String> out = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return out;
        }
        try (Stream<Path> s = Files.list(dir)) {
            s.map(ProjectBackup::shown).sorted(Comparator.reverseOrder()).forEach(out::add);
        }
        return out;
    }

    /** Test seam: called with each path of an old backup immediately before it is deleted. */
    static volatile java.util.function.Consumer<Path> beforeDelete = p -> {
    };

    /**
     * Deletes every backup older than seven days; answers the paths deleted. One that cannot be
     * deleted is logged and left for the next sweep: it must never stop a new backup.
     */
    public static List<String> sweep(long now) throws IOException {
        List<String> gone = new ArrayList<>();
        Path root = root();
        if (!Files.isDirectory(root)) {
            return gone;
        }
        try (Stream<Path> projects = Files.list(root)) {
            for (Path project : projects.filter(Files::isDirectory).toList()) {
                try (Stream<Path> backups = Files.list(project)) {
                    for (Path b : backups.toList()) {
                        String name = b.getFileName().toString();
                        long when;
                        try {
                            when = Instant.from(STAMP.parse(name.substring(0, Math.min(name.length(), 16))))
                                    .toEpochMilli();
                        } catch (RuntimeException e) {
                            continue;
                        }
                        if (now - when > KEEP_MS) {
                            try {
                                delete(b);
                                gone.add(b.toString());
                            } catch (IOException | RuntimeException e) {
                                logger.warn("Could not remove the old project backup {}.", b, e);
                            }
                        }
                    }
                } catch (IOException | RuntimeException e) {
                    logger.warn("Could not read the project backups in {}.", project, e);
                }
            }
        }
        return gone;
    }

    /** Sweeps, then answers a new, not yet existing backup path for {@code project}. */
    private static Path next(String project) throws IOException {
        sweep(System.currentTimeMillis());
        Path dir = Files.createDirectories(root().resolve(SafePaths.projectName(project)));
        String stamp = STAMP.format(Instant.now());
        Path dest = dir.resolve(stamp);
        for (int i = 2; Files.exists(dest, LinkOption.NOFOLLOW_LINKS); i++) {
            dest = dir.resolve(stamp + "-" + i);
        }
        return dest;
    }

    /**
     * Copies every directory and regular file under {@code from} to {@code to}. Git's own clean-up runs in
     * the background after a fetch and removes files in {@code .git} meanwhile (gc.log.lock, objects it has
     * packed): when one goes behind the walk, another pass takes what took its place.
     */
    public static void copyTree(Path from, Path to) throws IOException {
        if (!Files.isDirectory(from, LinkOption.NOFOLLOW_LINKS)) {
            throw new NoSuchFileException(from.toString());
        }
        for (int pass = 0; pass < 50; pass++) {
            if (copyPass(from, to)) {
                return;
            }
        }
        throw new IOException("Could not copy " + from + ": its files kept changing");
    }

    /** One pass over the tree, leaving what is copied already; whether no file went meanwhile. */
    private static boolean copyPass(Path from, Path to) throws IOException {
        boolean[] whole = {true};
        Files.walkFileTree(from, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes attrs) throws IOException {
                Files.createDirectories(to.resolve(from.relativize(d).toString()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path p, BasicFileAttributes attrs) throws IOException {
                Path dest = to.resolve(from.relativize(p).toString());
                if (attrs.isRegularFile() && !Files.exists(dest, LinkOption.NOFOLLOW_LINKS)) {
                    try {
                        Files.copy(p, dest, StandardCopyOption.COPY_ATTRIBUTES);
                    } catch (NoSuchFileException e) {
                        return visitFileFailed(p, e);
                    }
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path p, IOException e) throws IOException {
                if (!(e instanceof NoSuchFileException)) {
                    throw e;
                }
                whole[0] = false;
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path d, IOException e) throws IOException {
                return e == null ? FileVisitResult.CONTINUE : visitFileFailed(d, e);
            }
        });
        return whole[0];
    }

    private static void delete(Path root) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                // JGit writes objects and packs read-only, and Windows refuses to delete a read-only file.
                if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                    p.toFile().setWritable(true);
                }
                beforeDelete.accept(p);
                Files.delete(p);
            }
        }
    }
}

package com.operametrix.ignition.git.managers;

import com.inductiveautomation.ignition.common.util.ResourceUtil;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Folders whose name keeps Ignition from starting. Nearly always one it cannot decode: it stores the resource {@code Load %} in the folder
 * {@code Load %25}; with a folder {@code Load %} in any project its scan takes in nothing, for no project,
 * and a gateway that is started with one does not start. Its own project export has such names as they are
 * shown, so an export is where they come from. Which names those are is asked of Ignition. The other kind is a
 * script named with nothing but dots or slashes: the gateway loads it, and hangs at its next start.
 */
public final class FolderNames {

    private FolderNames() {
    }

    /** Whether Ignition cannot decode {@code name}, a folder's. */
    static boolean undecodable(String name) {
        try {
            ResourceUtil.unescapeIllegalCharacters(name);
            return false;
        } catch (IllegalArgumentException e) {
            return true;
        }
    }

    /**
     * Whether Ignition's scan passes over a project's folder {@code name} and all below it. {@code depth}: 1 for
     * those directly in the project; {@code resource}: it holds a resource.json, so it is a resource, whole.
     */
    static boolean passedOver(String name, int depth, boolean resource) {
        return name.equals(".git") || name.endsWith(".tmp") || name.contains(".deleted-") || depth > 1 && resource;
    }

    /** Whether {@code path}, a folder in a project, is a script whose name is only dots or slashes once decoded. */
    static boolean nameless(String path, boolean resource) {
        String[] p = path.split("/");
        return resource && p.length == 3 && path.startsWith("ignition/script-python/") && !undecodable(p[2])
                && ResourceUtil.unescapeIllegalCharacters(p[2]).matches("[./]+");
    }

    static String last(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }

    /** How Ignition stores each part of {@code path} that it cannot decode as it stands. */
    static String stored(String path) {
        List<String> parts = new ArrayList<>();
        for (String p : path.split("/")) {
            parts.add(undecodable(p) ? ResourceUtil.escapeIllegalCharacters(p) : p);
        }
        return String.join("/", parts);
    }

    /** Both kinds in a project's folder, relative to it with {@code /}; the outermost of several first. */
    public static List<String> in(Path project) throws IOException {
        List<String> out = new ArrayList<>();
        if (!Files.isDirectory(project)) {
            return out;
        }
        Files.walkFileTree(project, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (dir.equals(project)) {
                    return FileVisitResult.CONTINUE;
                }
                String name = dir.getFileName().toString();
                Path rel = project.relativize(dir);
                int depth = rel.getNameCount();
                String path = rel.toString().replace('\\', '/');
                boolean resource = Files.exists(dir.resolve("resource.json"), LinkOption.NOFOLLOW_LINKS);
                if (depth > 2 && !passedOver(name, depth, false) && undecodable(name) || nameless(path, resource)) {
                    out.add(path);
                }
                return passedOver(name, depth, resource)
                        ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException e) {
                return FileVisitResult.CONTINUE;
            }
        });
        return out;
    }

    /**
     * Gives each folder of {@code staged}, a release that is not in place yet, whose name Ignition cannot decode
     * the name it stores. {@link Refusal} when the release has a folder of that name too, as they would be one
     * resource, and for a script without a name.
     */
    public static void store(Path staged) throws IOException {
        List<String> folders = new ArrayList<>(in(staged));
        // The innermost first: renaming one leaves the paths above it as they are.
        folders.sort(Comparator.comparingInt((String f) -> f.split("/").length).reversed());
        for (String f : folders) {
            if (!undecodable(last(f))) {
                throw new Refusal("Nothing was changed: the release zip has the script folder " + f + ", a name of only"
                        + " dots or slashes. Ignition does not start with it. Give it another name.");
            }
            Path from = staged.resolve(f);
            String name = ResourceUtil.escapeIllegalCharacters(from.getFileName().toString());
            if (Files.exists(from.resolveSibling(name), LinkOption.NOFOLLOW_LINKS)) {
                throw new Refusal("Nothing was changed: the release zip has both the folder " + f + " and " + name
                        + " beside it. Ignition stores the first under the second's name. Leave one of them out.");
            }
        }
        for (String f : folders) {
            Path from = staged.resolve(f);
            Files.move(from, from.resolveSibling(ResourceUtil.escapeIllegalCharacters(from.getFileName().toString())));
        }
    }
}

package com.operametrix.ignition.git.managers;

import com.inductiveautomation.ignition.common.gson.JsonElement;
import com.inductiveautomation.ignition.common.model.ApplicationScope;
import com.inductiveautomation.ignition.common.resourcecollection.Resource;
import com.inductiveautomation.ignition.common.resourcecollection.ResourceCollectionManifest;
import com.inductiveautomation.ignition.common.resourcecollection.ResourceManifest;
import com.inductiveautomation.ignition.common.resourcecollection.ResourcePath;
import com.inductiveautomation.ignition.common.resourcecollection.ResourceType;
import com.inductiveautomation.ignition.common.resourcecollection.RuntimeResourceCollection;
import com.inductiveautomation.ignition.common.resourcecollection.json.ProjectEncoder;
import com.inductiveautomation.ignition.common.util.ResourceUtil;
import com.inductiveautomation.ignition.gateway.project.ProjectManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Whether the gateway runs what a project's folder holds: asked of the loaded project, file by file. It is
 * not only when a difference is known: what cannot be compared (a file that cannot be read, a folder whose
 * name Ignition does not take for a resource's) is logged and counts as running, as a good release must not fail for it.
 */
final class LoadedProject {

    private static final Logger logger = LoggerFactory.getLogger(LoadedProject.class);

    private LoadedProject() {
    }

    /** A folder that is gone, or has no project.json, is no project: then the gateway must not have one either. */
    static boolean isOnDisk(ProjectManager projects, String name, Path folder) {
        return isOnDisk(projects, name, folder, false);
    }

    /** {@code strict}: a resource the gateway does not have counts also when Ignition may not take its name. */
    static boolean isOnDisk(ProjectManager projects, String name, Path folder, boolean strict) {
        try {
            String differs = difference(projects, name, folder, strict);
            if (differs != null) {
                logger.debug("{}: {}", name, differs);
            }
            return differs == null;
        } catch (IOException | RuntimeException e) {
            logger.debug("{} could not be compared with the gateway", name, e);
            return true;
        }
    }

    private static String difference(ProjectManager projects, String name, Path folder, boolean strict)
            throws IOException {
        Path json = folder.resolve("project.json");
        ResourceCollectionManifest has = projects.getManifests().get(name);
        if (!Files.exists(json)) {
            return has == null ? null : "the gateway still has it";
        }
        String fault = Files.isRegularFile(json) ? ProjectFile.fault(Files.readAllBytes(json)) : "it is a folder";
        ResourceCollectionManifest want = fault != null ? null
                : new ProjectEncoder().resourceCollectionManifestFromJson(text(json));
        if (want == null || !want.equals(has)) {
            return "the gateway has " + has + ", the disk " + (fault != null ? fault : want);
        }
        // Every name a loaded resource of these folders can have.
        Set<String> onDisk = new HashSet<>();
        for (Path dir : resources(folder)) {
            String rel = folder.relativize(dir).toString().replace('\\', '/');
            Set<String> names = names(rel);
            onDisk.addAll(names);
            try {
                ResourceManifest manifest = Files.isRegularFile(dir.resolve("resource.json"))
                        ? new ProjectEncoder().resourceManifestFromJson(text(dir.resolve("resource.json"))) : null;
                if (manifest == null) {
                    continue;
                }
                Optional<Resource> loaded = names.stream().map(n -> projects.getResource(name, path(n)))
                        .flatMap(Optional::stream).filter(r -> name.equals(r.getDefiningCollectionName())).findFirst();
                if (loaded.isPresent() ? !same(loaded.get(), manifest, dir) : strict || legal(rel)) {
                    return "the gateway does not have " + rel + " as it is on disk";
                }
                if (loaded.isEmpty()) {
                    logger.debug("{}: the gateway shows no {}, whose name it may not take", name, rel);
                }
            } catch (IOException | RuntimeException e) {
                logger.debug("{}: {} could not be compared with the gateway", name, rel, e);
            }
        }
        Optional<RuntimeResourceCollection> all = projects.find(name);
        for (Resource r : all.isEmpty() ? List.<Resource>of() : all.get().getResources()) {
            if (name.equals(r.getDefiningCollectionName()) && !r.isFolder() && !r.getDataKeys().isEmpty()
                    && Collections.disjoint(onDisk, names(rel(r.getResourcePath())))) {
                return "the gateway still has " + r.getResourcePath();
            }
        }
        return null;
    }

    /** As Ignition reads it: a byte that is no UTF-8 is no error. */
    private static String text(Path json) throws IOException {
        return new String(Files.readAllBytes(json), StandardCharsets.UTF_8);
    }

    private static boolean same(Resource loaded, ResourceManifest manifest, Path folder) throws IOException {
        if (!own(loaded.getAttributes()).equals(own(manifest.getAttributes()))
                || loaded.getApplicationScope() != ApplicationScope.parseScope(manifest.getScope())
                || loaded.isRestricted() != manifest.isRestricted() || loaded.isOverridable() != manifest.isOverridable()) {
            return false;
        }
        for (String file : manifest.getFiles()) {
            Path f = folder.resolve(file);
            if (Files.isRegularFile(f) && !loaded.getDataDigest(file).map(d -> d.equalsIgnoreCase(sha256(f))).orElse(false)) {
                return false;
            }
        }
        return true;
    }

    /** Without the stamp Ignition puts on a resource changed outside it: loaded, it is not the one on disk. */
    private static Map<String, JsonElement> own(Map<String, JsonElement> attributes) {
        Map<String, JsonElement> own = new TreeMap<>(attributes);
        own.keySet().removeAll(List.of("lastModification", "lastModificationSignature"));
        return own;
    }

    /** The folders Ignition takes for resources: the outermost with a resource.json or a unary-resource.json. */
    private static List<Path> resources(Path project) throws IOException {
        List<Path> out = new ArrayList<>();
        Files.walkFileTree(project, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                String name = dir.getFileName().toString();
                if (dir.equals(project.resolve(".git")) || !dir.equals(project)
                        && (name.endsWith(".tmp") || name.contains(".deleted-"))) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                if (project.relativize(dir).getNameCount() < 2 || !Files.isRegularFile(dir.resolve("resource.json"))
                        && !Files.isRegularFile(dir.resolve("unary-resource.json"))) {
                    return FileVisitResult.CONTINUE;
                }
                out.add(dir);
                return FileVisitResult.SKIP_SUBTREE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException e) {
                logger.debug("{} could not be read", file, e);
                return FileVisitResult.CONTINUE;
            }
        });
        return out;
    }

    /**
     * {@code rel} as it stands, and with each part as Ignition shows it and as Ignition stores it: the folder
     * {@code Load %25} is the resource {@code Load %}, and {@code %2F} is stored as {@code %2f}.
     */
    private static Set<String> names(String rel) {
        Set<String> out = new LinkedHashSet<>();
        try {
            List<String> shown = Stream.of(rel.split("/")).map(ResourceUtil::unescapeIllegalCharacters).toList();
            out.add(String.join("/", shown));
            out.add(String.join("/", shown.stream().map(ResourceUtil::escapeIllegalCharacters).toList()));
        } catch (IllegalArgumentException e) {
            logger.debug("{} is not encoded as Ignition does", rel);
        }
        out.add(rel);
        return out;
    }

    /** Whether Ignition takes each folder of {@code rel} for a resource's. */
    private static boolean legal(String rel) {
        try {
            return Stream.of(rel.split("/")).skip(2).map(ResourceUtil::unescapeIllegalCharacters)
                    .allMatch(ResourceUtil::isLegalName);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static ResourcePath path(String rel) {
        String[] p = rel.split("/", 3);
        return new ResourcePath(new ResourceType(p[0], p[1]), p.length < 3 ? "" : p[2]);
    }

    private static String rel(ResourcePath p) {
        return p.getModuleId() + "/" + p.getType() + (p.getFolderPath().isEmpty() ? "" : "/" + p.getFolderPath());
    }

    private static String sha256(Path f) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(f)));
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}

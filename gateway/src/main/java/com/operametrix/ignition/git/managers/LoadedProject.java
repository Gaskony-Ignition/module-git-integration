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
import com.inductiveautomation.ignition.gateway.project.ProjectManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/** Whether the gateway runs what a project's folder holds: asked of the loaded project, file by file. */
final class LoadedProject {

    private static final Logger logger = LoggerFactory.getLogger(LoadedProject.class);

    private LoadedProject() {
    }

    /** A folder that is gone, or has no project.json, is no project: then the gateway must not have one either. */
    static boolean isOnDisk(ProjectManager projects, String name, Path folder) {
        Path json = folder.resolve("project.json");
        if (!Files.exists(json)) {
            return !projects.getManifests().containsKey(name);
        }
        try {
            ResourceCollectionManifest want = new ProjectEncoder().resourceCollectionManifestFromJson(Files.readString(json));
            if (want == null || !want.equals(projects.getManifests().get(name))) {
                logger.debug("{}: the gateway has {}, the disk {}", name, projects.getManifests().get(name), want);
                return false;
            }
            Map<String, ResourceManifest> onDisk = resources(folder);
            for (Map.Entry<String, ResourceManifest> r : onDisk.entrySet()) {
                Optional<Resource> loaded = projects.getResource(name, path(r.getKey()));
                if (loaded.isEmpty() || !name.equals(loaded.get().getDefiningCollectionName())
                        || !same(loaded.get(), r.getValue(), folder.resolve(r.getKey()))) {
                    logger.debug("{}: the gateway does not have {} as it is on disk", name, r.getKey());
                    return false;
                }
            }
            Optional<RuntimeResourceCollection> all = projects.find(name);
            for (Resource r : all.isEmpty() ? List.<Resource>of() : all.get().getResources()) {
                if (name.equals(r.getDefiningCollectionName()) && !r.isFolder() && !r.getDataKeys().isEmpty()
                        && !onDisk.containsKey(rel(r.getResourcePath()))
                        && !Files.exists(folder.resolve(rel(r.getResourcePath())).resolve("unary-resource.json"))) {
                    logger.debug("{}: the gateway still has {}", name, r.getResourcePath());
                    return false;
                }
            }
            return true;
        } catch (IOException | RuntimeException e) {
            logger.debug("{} could not be compared with the gateway", name, e);
            return false;
        }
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

    /** The folders Ignition takes for resources: the outermost with a resource.json it can read, by path. */
    private static Map<String, ResourceManifest> resources(Path project) throws IOException {
        Map<String, ResourceManifest> out = new TreeMap<>();
        Files.walkFileTree(project, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Path rel = project.relativize(dir);
                String name = dir.getFileName().toString();
                if (!dir.equals(project) && (name.startsWith(".") || name.endsWith(".tmp") || name.contains(".deleted-"))) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                Path json = dir.resolve("resource.json");
                if (rel.getNameCount() < 2 || !Files.isRegularFile(json)) {
                    return FileVisitResult.CONTINUE;
                }
                try {
                    ResourceManifest m = new ProjectEncoder().resourceManifestFromJson(Files.readString(json));
                    if (m != null) {
                        out.put(rel.toString().replace('\\', '/'), m);
                    }
                } catch (RuntimeException | java.nio.charset.CharacterCodingException e) {
                    logger.debug("Ignition skips {}: its resource.json cannot be read", dir);
                }
                return FileVisitResult.SKIP_SUBTREE;
            }
        });
        return out;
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

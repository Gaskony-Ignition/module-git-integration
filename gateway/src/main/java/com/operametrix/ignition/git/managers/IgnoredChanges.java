package com.operametrix.ignition.git.managers;

import com.google.gson.Gson;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * Resources a person changed that Git ignore keeps out of the repository. Ignition records who last
 * changed each resource ({@code attributes.lastModification.actor} in its {@code resource.json}), and
 * its own defaults, imports and migrations carry a fixed set of non-person actors, so a person's
 * change is told from the gateway's own writes without guessing from content.
 */
public final class IgnoredChanges {

    private IgnoredChanges() {
    }

    /** What the platform and modules write as the actor when no person did. */
    static final Set<String> NOT_A_PERSON = Set.of("system", "system-init", "8.3-migration", "import", "unknown",
            "default", "Git Integration", "theme-manager", "gateway");

    /** {@code resource} is the resource folder, repository-relative. */
    public record Item(String resource, String actor, String time) {}

    /**
     * @param root     the data folder
     * @param excluded whether a repository-relative file path is kept out by Git ignore
     * @param seen     resources already acknowledged: their last change time ({@code resource} to {@code time})
     */
    public static List<Item> scan(Path root, Predicate<String> excluded, java.util.Map<String, String> seen) {
        Path base = root.resolve("config/resources");
        if (!Files.isDirectory(base)) {
            return List.of();
        }
        List<Item> out = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(base)) {
            walk.filter(p -> p.getFileName().toString().equals("resource.json")).forEach(p -> {
                String rel = root.relativize(p).toString().replace('\\', '/');
                // The local collection is runtime state, ignored by design.
                if (rel.startsWith("config/resources/local/") || !excluded.test(rel)) {
                    return;
                }
                try {
                    JsonObject attrs = new Gson().fromJson(Files.readString(p, StandardCharsets.UTF_8), JsonObject.class)
                            .getAsJsonObject("attributes");
                    JsonObject last = attrs == null ? null : attrs.getAsJsonObject("lastModification");
                    if (last == null || !last.has("actor")) {
                        return;
                    }
                    String actor = last.get("actor").getAsString();
                    String time = last.has("timestamp") ? last.get("timestamp").getAsString() : "";
                    String dir = rel.substring(0, rel.length() - "/resource.json".length());
                    boolean acknowledged = seen.containsKey(dir) && time.compareTo(seen.get(dir)) <= 0;
                    if (actor.isBlank() || NOT_A_PERSON.contains(actor) || acknowledged) {
                        return;
                    }
                    out.add(new Item(dir, actor, time));
                } catch (IOException | RuntimeException e) {
                    // An unreadable resource.json is not a person's change to report.
                }
            });
        } catch (IOException e) {
            return List.of();
        }
        out.sort(Comparator.comparing(Item::time).reversed());
        return out;
    }
}

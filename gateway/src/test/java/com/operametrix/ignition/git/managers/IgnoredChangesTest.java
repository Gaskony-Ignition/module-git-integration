package com.operametrix.ignition.git.managers;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** A person's change to an ignored resource is told from the gateway's own writes by its recorded actor. */
class IgnoredChangesTest {

    @TempDir
    Path root;

    private void resource(String dir, String actor, String time) throws Exception {
        Path f = root.resolve(dir).resolve("resource.json");
        Files.createDirectories(f.getParent());
        Files.writeString(f, "{\"version\":1,\"attributes\":{\"lastModification\":{\"actor\":\"" + actor
                + "\",\"timestamp\":\"" + time + "\"}}}");
    }

    private static final String ALL = "config/resources/core/";

    @Test
    void reportsPeopleAndSkipsTheGatewaysOwnActors() throws Exception {
        resource(ALL + "ignition/schedule/Night", "alice", "2026-12-10T01:00:00Z");
        resource(ALL + "ignition/schedule/Default", "system-init", "2026-12-09T01:00:00Z");
        resource(ALL + "ignition/images", "import", "2026-12-09T01:00:00Z");
        resource(ALL + "ignition/translations", "8.3-migration", "2026-12-09T01:00:00Z");
        List<IgnoredChanges.Item> got = IgnoredChanges.scan(root, p -> true, Map.of());
        assertThat(got).extracting(IgnoredChanges.Item::resource).containsExactly(ALL + "ignition/schedule/Night");
        assertThat(got.get(0).actor()).isEqualTo("alice");
    }

    @Test
    void aVersionedResourceIsNotReported() throws Exception {
        resource(ALL + "ignition/schedule/Night", "alice", "2026-12-10T01:00:00Z");
        assertThat(IgnoredChanges.scan(root, p -> false, Map.of())).isEmpty();
    }

    @Test
    void theLocalCollectionIsIgnoredByDesign() throws Exception {
        resource("config/resources/local/ignition/schedule/Night", "alice", "2026-12-10T01:00:00Z");
        assertThat(IgnoredChanges.scan(root, p -> true, Map.of())).isEmpty();
    }

    @Test
    void anAcknowledgedChangeStaysHiddenUntilChangedAgain() throws Exception {
        String dir = ALL + "ignition/schedule/Night";
        resource(dir, "alice", "2026-12-10T01:00:00Z");
        assertThat(IgnoredChanges.scan(root, p -> true, Map.of(dir, "2026-12-10T01:00:00Z"))).isEmpty();
        resource(dir, "bob", "2026-12-10T02:00:00Z");
        assertThat(IgnoredChanges.scan(root, p -> true, Map.of(dir, "2026-12-10T01:00:00Z")))
                .extracting(IgnoredChanges.Item::actor).containsExactly("bob");
    }

    @Test
    void newestFirstAndUnreadableFilesAreSkipped() throws Exception {
        resource(ALL + "ignition/a", "alice", "2026-12-10T01:00:00Z");
        resource(ALL + "ignition/b", "bob", "2026-12-10T03:00:00Z");
        Path bad = root.resolve(ALL + "ignition/c/resource.json");
        Files.createDirectories(bad.getParent());
        Files.writeString(bad, "not json");
        assertThat(IgnoredChanges.scan(root, p -> true, Map.of())).extracting(IgnoredChanges.Item::actor)
                .containsExactly("bob", "alice");
    }
}

package com.operametrix.ignition.git.managers;

import com.inductiveautomation.ignition.common.gson.JsonPrimitive;
import com.inductiveautomation.ignition.common.model.ApplicationScope;
import com.inductiveautomation.ignition.common.resourcecollection.Resource;
import com.inductiveautomation.ignition.common.resourcecollection.ResourceCollectionManifest;
import com.inductiveautomation.ignition.common.resourcecollection.ResourcePath;
import com.inductiveautomation.ignition.common.util.ResourceUtil;
import com.inductiveautomation.ignition.gateway.project.ProjectManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link LoadedProject}: live only when the gateway holds what the folder does, whatever a scan answered. */
class LoadedProjectTest {

    @TempDir
    Path project;
    final Map<String, String> digests = new HashMap<>();
    String title = "p";
    int scope = ApplicationScope.ALL;

    @BeforeEach
    void write() throws Exception {
        Files.writeString(project.resolve("project.json"), "{\"title\":\"p\",\"enabled\":true}");
        Path r = Files.createDirectories(project.resolve("ignition/script-python/a/m"));
        Files.writeString(r.resolve("code.py"), "x = 1\n");
        Files.writeString(r.resolve("resource.json"),
                "{\"scope\":\"A\",\"version\":1,\"files\":[\"code.py\"],\"attributes\":{\"k\":\"v\"}}");
        digests.put("ignition/script-python/a/m", sha(r.resolve("code.py")));
    }

    static String sha(Path f) throws Exception {
        return java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(f)));
    }

    ProjectManager gateway() {
        return (ProjectManager) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {ProjectManager.class},
                (proxy, m, args) -> switch (m.getName()) {
                    case "getManifests" -> Map.of("p", new ResourceCollectionManifest(title, "", true, false, ""));
                    case "find" -> Optional.empty();
                    case "getResource" -> resource((ResourcePath) args[1]);
                    default -> throw new UnsupportedOperationException(m.getName());
                });
    }

    private Optional<Resource> resource(ResourcePath path) {
        String digest = digests.get(path.getModuleId() + "/" + path.getType() + "/" + path.getFolderPath());
        return digest == null ? Optional.empty() : Optional.of((Resource) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {Resource.class}, (proxy, m, args) -> switch (m.getName()) {
                    case "getDefiningCollectionName" -> "p";
                    case "getAttributes" -> Map.of("k", new JsonPrimitive("v"),
                            "lastModification", new JsonPrimitive("external"), "lastModificationSignature", new JsonPrimitive("s"));
                    case "getApplicationScope" -> scope;
                    case "isRestricted" -> false;
                    case "isOverridable" -> true;
                    case "getDataDigest" -> Optional.of(digest);
                    default -> throw new UnsupportedOperationException(m.getName());
                }));
    }

    boolean live() {
        return LoadedProject.isOnDisk(gateway(), "p", project);
    }

    @Test
    void liveOnlyWhenTheGatewayHasEveryFileAsItIsOnDisk() throws Exception {
        assertThat(live()).isTrue();
        Files.writeString(project.resolve("ignition/script-python/a/m/code.py"), "x = 2\n");
        assertThat(live()).as("changed on disk").isFalse();
        digests.put("ignition/script-python/a/m", sha(project.resolve("ignition/script-python/a/m/code.py")));
        assertThat(live()).isTrue();
        digests.clear();
        assertThat(live()).as("not in the gateway").isFalse();
    }

    /** Ignition puts its own stamp on a resource changed outside it; everything else in resource.json counts. */
    @Test
    void theStampOfAChangeDoesNotCountTheRestOfResourceJsonDoes() throws Exception {
        Path json = project.resolve("ignition/script-python/a/m/resource.json");
        String was = Files.readString(json);
        Files.writeString(json, was.replace("\"k\":\"v\"", "\"k\":\"v\",\"lastModification\":{\"actor\":\"someone\"}"));
        assertThat(live()).as("another stamp").isTrue();
        Files.writeString(json, was.replace("\"k\":\"v\"", "\"k\":\"w\""));
        assertThat(live()).as("another attribute").isFalse();
        Files.writeString(json, was);
        scope = ApplicationScope.GATEWAY;
        assertThat(live()).as("another scope").isFalse();
        scope = ApplicationScope.ALL;
        Files.writeString(json, was.replace("\"version\"", "\"restricted\":true,\"version\""));
        assertThat(live()).as("restricted").isFalse();
    }

    @Test
    void theProjectsOwnFileCountsToo() throws Exception {
        title = "before";
        assertThat(live()).isFalse();
        title = "p";
        Files.writeString(project.resolve("project.json"), "{ not json");
        assertThat(live()).isFalse();
    }

    /** What Ignition itself skips does not count: a resource.json it cannot read, git's folder, one below another. */
    @Test
    void whatIgnitionSkipsIsNotMissed() throws Exception {
        for (String dir : new String[] {"ignition/script-python/broken", ".git/a/b", "ignition/script-python/a/m/deep"}) {
            Files.createDirectories(project.resolve(dir));
            Files.writeString(project.resolve(dir).resolve("resource.json"), dir.contains("broken") ? "{ no" : "{}");
        }
        assertThat(live()).isTrue();
        Files.delete(project.resolve("project.json"));
        assertThat(live()).as("no project there, but the gateway runs one").isFalse();
        assertThat(LoadedProject.isOnDisk(gateway(), "other", project)).as("no project there nor in the gateway").isTrue();
    }

    private void resource(String rel, byte[] json) throws Exception {
        Path r = Files.createDirectories(project.resolve("ignition/script-python/" + rel));
        Files.writeString(r.resolve("code.py"), "x = 1\n");
        Files.write(r.resolve("resource.json"), json);
    }

    private static final byte[] JSON = "{\"scope\":\"A\",\"version\":1,\"files\":[\"code.py\"],\"attributes\":{\"k\":\"v\"}}".getBytes();

    /** Each folder as Ignition stores the name, and the name its loaded resource has. */
    @Test
    void aNameIgnitionStoresEncodedIsMatched() throws Exception {
        String digest = digests.get("ignition/script-python/a/m");
        for (String[] n : new String[][] {{"Load %25", "Load %"}, {"a%22b", "a\"b"}, {"a%2ab", "a*b"}, {"a%3ab", "a:b"},
                {"a%3cb", "a<b"}, {"a%3eb", "a>b"}, {"a%3fb", "a?b"}, {"a%7cb", "a|b"},
                {"50%25/in %25", "50%/in %"}, {"x %2525", "x %25"}, {"a%2Fb", "a%2fb"}, {"a%2fc", "a%2fc"}, {"a+b", "a+b"}}) {
            resource(n[0], JSON);
            // One Ignition would not take as a new name may never come in: no known difference.
            assertThat(live()).as(n[0] + " not in the gateway")
                    .isEqualTo(java.util.stream.Stream.of(n[1].split("/")).anyMatch(x -> !ResourceUtil.isLegalName(x) || x.contains("%2f")));
            digests.put("ignition/script-python/" + n[1], "0");
            assertThat(live()).as(n[0] + " with other contents").isFalse();
            digests.put("ignition/script-python/" + n[1], digest);
            assertThat(live()).as(n[0]).isTrue();
        }
    }

    /** No difference is known there, and a release must not fail for it. */
    @Test
    void whatCannotBeComparedCountsAsLive() throws Exception {
        resource("not %zz", JSON);
        resource(".hidden", JSON);
        // A backslash is a separator to Ignition's own path, whichever way it is written.
        resource("a%5cb", JSON);
        assertThat(live()).as("names Ignition does not take").isTrue();
        resource("latin", new String(JSON).replace("\"v\"}", "\"v\",\"lastModification\":\"f\u00fcr\"}").getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        digests.put("ignition/script-python/latin", digests.get("ignition/script-python/a/m"));
        assertThat(live()).as("not UTF-8").isTrue();
        digests.remove("ignition/script-python/latin");
        assertThat(live()).as("not UTF-8, and not in the gateway").isFalse();
        ProjectManager broken = (ProjectManager) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {ProjectManager.class},
                (proxy, m, args) -> {
                    throw new IllegalStateException("cannot tell");
                });
        assertThat(LoadedProject.isOnDisk(broken, "p", project)).isTrue();
    }
}

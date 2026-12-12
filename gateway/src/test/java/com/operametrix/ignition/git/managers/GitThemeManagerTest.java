package com.operametrix.ignition.git.managers;

import com.operametrix.ignition.git.GatewayHook;
import com.inductiveautomation.ignition.gateway.model.GatewayContext;
import com.inductiveautomation.ignition.gateway.system.SystemManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** The Themes snapshot against a data directory on disk: which theme it copies into the project. */
class GitThemeManagerTest {

    @TempDir
    Path data;
    private Path project;

    @BeforeEach
    void install() throws Exception {
        Path themes = data.resolve("config/resources/core/com.inductiveautomation.perspective/themes");
        for (String t : new String[] {"light-cool", "dark-warm"}) {
            Files.createDirectories(themes.resolve(t));
            Files.writeString(themes.resolve(t).resolve("index.css"), "/* " + t + " */");
        }
        project = Files.createDirectories(data.resolve("projects/P"));
        SystemManager sm = (SystemManager) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {SystemManager.class}, (proxy, m, args) -> {
                    if (m.getName().equals("getDataDir")) {
                        return data.toFile();
                    }
                    throw new UnsupportedOperationException(m.getName());
                });
        setContext((GatewayContext) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {GatewayContext.class}, (proxy, m, args) -> {
                    if (m.getName().equals("getSystemManager")) {
                        return sm;
                    }
                    throw new UnsupportedOperationException(m.getName());
                }));
    }

    @AfterEach
    void uninstall() throws Exception {
        setContext(null);
    }

    private static void setContext(GatewayContext ctx) throws Exception {
        Field f = GatewayHook.class.getDeclaredField("context");
        f.setAccessible(true);
        f.set(null, ctx);
    }

    @Test
    void aProjectWithNoSessionPropsSnapshotsTheDefaultTheme() {
        GitThemeManager.exportTheme(project);
        assertThat(project.resolve("themes/light-cool/index.css")).hasContent("/* light-cool */");
    }

    @Test
    void theThemeTheSessionPropsNameIsSnapshotted() throws Exception {
        Path props = Files.createDirectories(project.resolve("com.inductiveautomation.perspective/session-props"));
        Files.writeString(props.resolve("props.json"), "{\"props\":{\"theme\":\"dark-warm\"}}");
        GitThemeManager.exportTheme(project);
        assertThat(project.resolve("themes/dark-warm/index.css")).hasContent("/* dark-warm */");
        assertThat(project.resolve("themes/light-cool")).doesNotExist();
    }
}

package com.operametrix.ignition.git.managers;

import com.inductiveautomation.ignition.gateway.model.GatewayContext;
import com.inductiveautomation.ignition.gateway.system.SystemManager;
import com.operametrix.ignition.git.GatewayHook;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.file.Path;

/** A gateway context whose only answer is the data directory, for code that reads {@code GitManager.getDataFolderPath}. */
public final class TestDataDir {

    private TestDataDir() {
    }

    public static void install(Path data) throws Exception {
        SystemManager sm = (SystemManager) Proxy.newProxyInstance(TestDataDir.class.getClassLoader(),
                new Class<?>[] {SystemManager.class}, (proxy, m, args) -> {
                    if (m.getName().equals("getDataDir")) {
                        return data.toFile();
                    }
                    throw new UnsupportedOperationException(m.getName());
                });
        set((GatewayContext) Proxy.newProxyInstance(TestDataDir.class.getClassLoader(),
                new Class<?>[] {GatewayContext.class}, (proxy, m, args) -> {
                    if (m.getName().equals("getSystemManager")) {
                        return sm;
                    }
                    throw new UnsupportedOperationException(m.getName());
                }));
    }

    public static void clear() throws Exception {
        set(null);
    }

    private static void set(GatewayContext ctx) throws Exception {
        Field f = GatewayHook.class.getDeclaredField("context");
        f.setAccessible(true);
        f.set(null, ctx);
    }
}

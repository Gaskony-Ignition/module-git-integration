package com.operametrix.ignition.git.records.legacy;

/**
 * Whether this gateway still has the pre-8.3 internal-database persistence ({@code PersistentRecord},
 * on SimpleORM) that {@link GitLegacyImporter} reads. Ignition 8.3 has it; Ignition 2027 has neither
 * the classes nor the {@code GatewayContext} methods that reach them, and loading the importer there
 * fails with {@code NoClassDefFoundError: simpleorm/...}. Kept out of the importer itself, which cannot
 * be loaded at all on such a gateway.
 */
public final class LegacyStore {

    private LegacyStore() {
    }

    static final String PERSISTENT_RECORD = "com.inductiveautomation.ignition.gateway.localdb.persistence.PersistentRecord";

    /** True when the platform can load {@code PersistentRecord}, without initialising it. */
    public static boolean present() {
        return present(PERSISTENT_RECORD, LegacyStore.class.getClassLoader());
    }

    static boolean present(String className, ClassLoader loader) {
        try {
            Class.forName(className, false, loader);
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }
}

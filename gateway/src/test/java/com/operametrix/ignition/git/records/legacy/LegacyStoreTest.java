package com.operametrix.ignition.git.records.legacy;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class LegacyStoreTest {

    private final ClassLoader loader = LegacyStoreTest.class.getClassLoader();

    @Test
    void presentWhenTheClassLoads() {
        assertThat(LegacyStore.present(String.class.getName(), loader)).isTrue();
    }

    @Test
    void absentWhenTheClassIsMissing() {
        assertThat(LegacyStore.present("com.inductiveautomation.ignition.gateway.localdb.persistence.NoSuchRecord", loader)).isFalse();
    }

    @Test
    void the83SdkHasTheStore() {
        // The 8.3 SDK on the test classpath carries PersistentRecord, so 8.3 still runs the importer.
        assertThat(LegacyStore.present()).isTrue();
    }
}

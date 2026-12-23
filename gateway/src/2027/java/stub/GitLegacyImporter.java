package com.operametrix.ignition.git.records.legacy;

import com.inductiveautomation.ignition.gateway.model.GatewayContext;

/**
 * The Ignition 2027 build's stand-in for the pre-8.3 SimpleORM config importer: 2027 does not ship
 * SimpleORM, so there is nothing to read. A gateway upgraded from before 8.3 migrates on 8.3 first.
 */
public final class GitLegacyImporter {
    private GitLegacyImporter() {
    }

    public static void migrateIfNeeded(GatewayContext ctx) {
        // Nothing to migrate: the legacy tables cannot be read on 2027.
    }
}

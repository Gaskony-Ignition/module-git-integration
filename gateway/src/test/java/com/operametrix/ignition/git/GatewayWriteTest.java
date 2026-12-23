package com.operametrix.ignition.git;

import com.google.common.collect.ImmutableSet;
import com.inductiveautomation.ignition.common.auth.permissions.PermissionsConfig;
import com.inductiveautomation.ignition.common.auth.security.level.SecurityLevelConfig;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A Combined-layout switch from the Designer needs the gateway's config write permission. */
class GatewayWriteTest {

    private static SecurityLevelConfig roles(String... names) {
        return new SecurityLevelConfig("Authenticated", "", ImmutableSet.of(
                new SecurityLevelConfig("Roles", "", ImmutableSet.copyOf(
                        java.util.Arrays.stream(names).map(SecurityLevelConfig::new).toList()))));
    }

    private static final PermissionsConfig ADMIN_WRITE = PermissionsConfig.of(PermissionsConfig.Type.AnyOf,
            ImmutableSet.of(roles("Administrator")));

    @Test
    void aUserWithoutTheWritePermissionIsRefused() {
        assertThatThrownBy(() -> GatewayScriptModule.refuseWithoutWrite(ADMIN_WRITE, ImmutableSet.of(roles("Designer")),
                "dz-user", "a branch switch"))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("dz-user does not have it")
                .hasMessageContaining("a branch switch");
        assertThatThrownBy(() -> GatewayScriptModule.refuseWithoutWrite(ADMIN_WRITE, ImmutableSet.of(), "anon", "x"))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    void aUserWithItIsLetThrough() {
        assertThatCode(() -> GatewayScriptModule.refuseWithoutWrite(ADMIN_WRITE,
                ImmutableSet.of(roles("Administrator", "Designer")), "admin", "a branch switch"))
                .doesNotThrowAnyException();
    }

    @Test
    void aSessionUserIsReadThroughTheGatewaysOwnUserType() {
        // What a Designer session's authUser attribute holds on 8.3 (the gateway's RPC routes cast it so).
        com.inductiveautomation.ignition.gateway.clientcomm.ClientReqSession.User u =
                new com.inductiveautomation.ignition.gateway.clientcomm.ClientReqSession.User() {
                    public com.google.common.collect.ImmutableCollection<String> getRoles() {
                        return ImmutableSet.of("Administrator");
                    }

                    public com.google.common.collect.ImmutableCollection<String> getSecurityZones() {
                        return ImmutableSet.of();
                    }

                    public com.google.common.collect.ImmutableCollection<SecurityLevelConfig> getSecurityLevels() {
                        return ImmutableSet.of(roles("Administrator"));
                    }

                    public java.util.Optional<com.inductiveautomation.ignition.common.user.AuthenticatedUser> getUser() {
                        return java.util.Optional.empty();
                    }

                    public com.inductiveautomation.ignition.common.QualifiedPath getPath() {
                        return null;
                    }
                };
        assertThatCode(() -> GatewayScriptModule.refuseWithoutWrite(ADMIN_WRITE, GatewayScriptModule.levelsOf(u),
                "admin", "a branch switch")).doesNotThrowAnyException();
    }

    @Test
    void anUnreadableSessionUserIsRefusedSayingSoNotAsMissingThePermission() {
        assertThat(GatewayScriptModule.levelsOf("admin")).isNull();
        assertThatThrownBy(() -> GatewayScriptModule.refuseWithoutWrite(ADMIN_WRITE, GatewayScriptModule.levelsOf(null),
                "admin", "a branch switch"))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("could not be read");
    }
}

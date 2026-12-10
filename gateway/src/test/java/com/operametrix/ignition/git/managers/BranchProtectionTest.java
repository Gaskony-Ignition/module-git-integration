package com.operametrix.ignition.git.managers;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class BranchProtectionTest {

    @Test
    void aHostsProtectedBranchRefusalsAreRecognised() {
        assertThat(BranchProtection.isRefusal("protected branch hook declined")).isTrue();
        assertThat(BranchProtection.isRefusal("GH006: Protected branch update failed for refs/heads/main")).isTrue();
        assertThat(BranchProtection.isRefusal("GH013: Repository rule violations found")).isTrue();
    }

    @Test
    void otherRefusalsAndNoMessageAreNot() {
        assertThat(BranchProtection.isRefusal(null)).isFalse();
        assertThat(BranchProtection.isRefusal("")).isFalse();
        assertThat(BranchProtection.isRefusal("non-fast-forward")).isFalse();
        assertThat(BranchProtection.isRefusal("failed to lock")).isFalse();
        assertThat(BranchProtection.isRefusal("pre-receive hook declined")).isFalse();
    }
}

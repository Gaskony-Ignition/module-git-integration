package com.operametrix.ignition.git;

import com.operametrix.ignition.git.managers.ConfigAutoCommitter;
import java.lang.reflect.Field;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The commit panel's hold on the config auto-commit, as one request sets it. */
class CommitHoldTest {

    /** Chrome runs a tab's timers once a minute after it has been hidden for 5 minutes. */
    private static final long THROTTLED_RENEWAL_MS = 60_000;
    /** The auto-commit's sweep, which commits whatever is dirty once the hold has lapsed. */
    private static final long SWEEP_MS = 15_000;

    /**
     * The hold is static and the later deadline wins, so one set before (by another test, or this
     * one) would pass the check below on its own and outlast the test: none before, none after.
     */
    @BeforeEach
    @AfterEach
    void noHold() throws Exception {
        Field f = ConfigAutoCommitter.class.getDeclaredField("holdUntil");
        f.setAccessible(true);
        f.setLong(null, 0L);
    }

    @Test
    void aHiddenTabsHoldOutlastsItsOnceAMinuteRenewalAndASweep() {
        assertThat(ConfigAutoCommitter.holdMs()).isZero();
        ConfigAutoCommitter.hold(GatewayHook.holdFor(GatewayHook.HIDDEN_HOLD_MS));
        assertThat(ConfigAutoCommitter.holdMs()).isGreaterThan(THROTTLED_RENEWAL_MS + SWEEP_MS);
    }

    @Test
    void aRequestAsksForNoMoreThanTheLongestHoldAndNoLessThanTheNormalOne() {
        assertThat(GatewayHook.holdFor(0)).isEqualTo(GatewayHook.COMMIT_HOLD_MS);
        assertThat(GatewayHook.holdFor(-5)).isEqualTo(GatewayHook.COMMIT_HOLD_MS);
        assertThat(GatewayHook.holdFor(100_000)).isEqualTo(100_000);
        assertThat(GatewayHook.holdFor(Long.MAX_VALUE)).isEqualTo(GatewayHook.HIDDEN_HOLD_MS);
    }
}

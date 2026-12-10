package com.operametrix.ignition.git;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.swing.SwingUtilities;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;

/** Reading the gateway's policy refusals and telling the controls when they change. */
class PolicyRefusalsTest {

    private DesignerFixture fx;
    private final List<Boolean> runs = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        fx = new DesignerFixture();
        Edt.run(() -> PolicyRefusals.onChange(() -> runs.add(SwingUtilities.isEventDispatchThread())));
        runs.clear();
    }

    @AfterEach
    void tearDown() {
        doReturn(List.of()).when(fx.rpc).getPolicyRefusals();
        PolicyRefusals.refresh();
        fx.close();
    }

    @Test
    void readsEachActionsReasonAndSkipsMalformedLines() {
        doReturn(List.of("PUSH\toff in deployment mode Prod", "garbage", "\tno action", "BRANCH_SWITCH\tlocked"))
                .when(fx.rpc).getPolicyRefusals();
        PolicyRefusals.refresh();
        assertThat(PolicyRefusals.reason("PUSH")).isEqualTo("off in deployment mode Prod");
        assertThat(PolicyRefusals.reason("BRANCH_SWITCH")).isEqualTo("locked");
        assertThat(PolicyRefusals.reason("DESIGNER_COMMIT")).isNull();
        assertThat(PolicyRefusals.label("Push", "PUSH")).isEqualTo("Push (off in deployment mode Prod)");
        assertThat(PolicyRefusals.label("Commit", "DESIGNER_COMMIT")).isEqualTo("Commit");
    }

    @Test
    void listenersRunOnTheEdtAndOnlyWhenSomethingChanged() {
        doReturn(List.of("PUSH\toff")).when(fx.rpc).getPolicyRefusals();
        PolicyRefusals.refresh();
        Edt.flush();
        PolicyRefusals.refresh();
        Edt.flush();
        assertThat(runs).containsExactly(true);
    }

    @Test
    void anUnreachableGatewayKeepsTheLastKnownPolicy() {
        doReturn(List.of("PUSH\toff")).when(fx.rpc).getPolicyRefusals();
        PolicyRefusals.refresh();
        doThrow(new RuntimeException("gateway restarting")).when(fx.rpc).getPolicyRefusals();
        PolicyRefusals.refresh();
        Edt.flush();
        assertThat(PolicyRefusals.reason("PUSH")).isEqualTo("off");
        assertThat(runs).hasSize(1);
    }
}

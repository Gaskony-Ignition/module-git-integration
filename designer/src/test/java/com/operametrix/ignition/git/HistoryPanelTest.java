package com.operametrix.ignition.git;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.swing.AbstractButton;
import javax.swing.JTable;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static com.operametrix.ignition.git.DesignerFixture.ds;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;

/** The History panel built for real: Load More paging and the policy on Push. */
class HistoryPanelTest {

    private static final String[] COLS = {"hash", "shortHash", "author", "date", "message", "refs"};

    private DesignerFixture fx;
    private HistoryPanel panel;
    private final AtomicInteger loads = new AtomicInteger();

    @BeforeEach
    void setUp() {
        fx = new DesignerFixture();
        panel = Edt.call(HistoryPanel::new);
        panel.setOnLoadMore(loads::incrementAndGet);
        panel.setData(page(0, 2), false);
        Edt.flush();
    }

    @AfterEach
    void tearDown() {
        refuse();
        fx.close();
    }

    private static com.inductiveautomation.ignition.common.Dataset page(int from, int n) {
        Object[][] rows = new Object[n][];
        for (int i = 0; i < n; i++) {
            rows[i] = new Object[] {"h" + (from + i), "s" + (from + i), "a", "d", "m" + (from + i), i == 0 ? "main,origin/main" : ""};
        }
        return ds(COLS, rows);
    }

    private void refuse(String... lines) {
        doReturn(List.of(lines)).when(fx.rpc).getPolicyRefusals();
        PolicyRefusals.refresh();
        Edt.flush();
    }

    private AbstractButton loadMore() {
        return Edt.call(() -> Swing.button(panel, "Load More"));
    }

    @Test
    void loadMoreIsDisabledUntilThePageArrivesSoItIsNotAppendedTwice() {
        Edt.run(() -> loadMore().doClick());
        Edt.run(() -> loadMore().doClick());
        assertThat(loads).hasValue(1);
        assertThat(Edt.call(() -> loadMore().isEnabled())).isFalse();

        panel.setData(page(2, 2), true);
        Edt.flush();
        assertThat(panel.getCurrentOffset()).isEqualTo(4);
        assertThat(Edt.call(() -> Swing.one(panel, JTable.class).getValueAt(3, 0))).isEqualTo("m3");
        assertThat(Edt.call(() -> loadMore().isEnabled())).isTrue();
    }

    @Test
    void aFailedLoadCanBeTriedAgain() {
        Edt.run(() -> loadMore().doClick());
        panel.loadMoreFailed();
        Edt.flush();
        Edt.run(() -> loadMore().doClick());
        assertThat(loads).hasValue(2);
        assertThat(panel.getCurrentOffset()).isEqualTo(2);
    }

    @Test
    void aRefreshReplacesTheRows() {
        panel.setData(page(10, 1), false);
        Edt.flush();
        assertThat(panel.getCurrentOffset()).isEqualTo(1);
        assertThat(Edt.call(() -> Swing.one(panel, JTable.class).getValueAt(0, 0))).isEqualTo("m10");
        HistoryPanel.CommitNode node = (HistoryPanel.CommitNode) Edt.call(() -> Swing.one(panel, JTable.class).getValueAt(0, 2));
        assertThat(node.refs).containsExactly("main", "origin/main");
    }

    @Test
    void thePolicyDisablesPushWithTheReason() {
        refuse("PUSH\toff in deployment mode Prod");
        AbstractButton push = Edt.call(() -> Swing.button(panel, "Push"));
        assertThat((boolean) Edt.call(push::isEnabled)).isFalse();
        assertThat((String) Edt.call(push::getToolTipText)).isEqualTo("Push (off in deployment mode Prod)");
        refuse();
        assertThat((boolean) Edt.call(push::isEnabled)).isTrue();
        assertThat((String) Edt.call(push::getToolTipText)).isEqualTo("Push");
    }

    @Test
    void aPanelBuiltAfterThePolicyIsKnownStartsWithPushDisabled() {
        refuse("PUSH\toff in deployment mode Prod");
        HistoryPanel later = Edt.call(HistoryPanel::new);
        assertThat(Edt.call(() -> Swing.button(later, "Push").isEnabled())).isFalse();
    }
}

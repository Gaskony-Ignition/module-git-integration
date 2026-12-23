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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doReturn;

/** The History panel built for real: Load More paging, its row menu, and no Pull, Push or Fetch of its own. */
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
    void aCommitsRowMenuOffersRevertButNoCheckout() {
        List<HistoryPanel.CommitNode> reverted = new java.util.ArrayList<>();
        panel.setOnRevertRequested(reverted::add);
        javax.swing.JPopupMenu menu = Edt.call(() -> panel.rowMenu(1));
        List<String> items = Edt.call(() -> Swing.all(menu, javax.swing.JMenuItem.class).stream()
                .map(javax.swing.JMenuItem::getText).toList());
        assertThat(items).containsExactly("Revert Commit");
        Edt.run(() -> Swing.all(menu, javax.swing.JMenuItem.class).get(0).doClick());
        assertThat(reverted).extracting(n -> n.hash).containsExactly("h1");
    }

    @Test
    void historyHasNoPullPushOrFetchOfItsOwn() {
        // They are labelled buttons on the Commit tab: one place, not a second set of icons here.
        for (String name : List.of("Pull", "Push", "Fetch")) {
            assertThatThrownBy(() -> Edt.call(() -> Swing.button(panel, name))).as(name).hasRootCauseMessage("no button " + name);
        }
        assertThat(Edt.call(() -> Swing.button(panel, "Refresh"))).isNotNull();
    }
}

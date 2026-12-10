package com.operametrix.ignition.git;

import com.inductiveautomation.ignition.common.ConcurrencySessionInfo;
import com.inductiveautomation.ignition.designer.concurrency.DesignerResourceEditManager;
import com.inductiveautomation.ignition.designer.gui.StatusBar;
import com.jidesoft.docking.DockingManager;

import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.Timer;
import java.awt.Component;
import java.lang.reflect.Field;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

/**
 * A DesignerHook started for a versioned project against a {@link DesignerFixture}, with its
 * timers stopped so each test runs the status poll itself.
 */
public final class StartedHook implements AutoCloseable {

    public final DesignerHook hook;
    public final DockingManager docking = mock(DockingManager.class);
    public final StatusBar statusBar = mock(StatusBar.class);

    public StartedHook(DesignerFixture fx) throws Exception {
        DesignerResourceEditManager edits = mock(DesignerResourceEditManager.class);
        doReturn(Optional.of(new ConcurrencySessionInfo("s1", "127.0.0.1", "designer-host", DesignerFixture.USER, 0L)))
                .when(edits).getCurrentSessionInfo();
        doReturn(edits).when(fx.context).getResourceEditManager();
        doReturn(DesignerFixture.PROJECT).when(fx.context).getProjectName();
        doReturn(statusBar).when(fx.context).getStatusBar();
        doReturn(docking).when(fx.context).getDockingManager();
        doReturn(true).when(fx.rpc).isProjectRegistered(DesignerFixture.PROJECT);

        // The startup refreshes answer with rows of their own, so a test can wait for them to land
        // rather than have one arrive late over what the test is checking.
        doReturn(DesignerFixture.ds(new String[] {"resource", "type"}, new Object[] {"views/Start", "Modified"}))
                .when(fx.rpc).getUncommitedChanges(DesignerFixture.PROJECT, DesignerFixture.USER);
        Object[][] history = new Object[3][];
        for (int i = 0; i < 3; i++) {
            history[i] = new Object[] {"s" + i, "s" + i, "a", "d", "start " + i, ""};
        }
        doReturn(DesignerFixture.ds(new String[] {"hash", "shortHash", "author", "date", "message", "refs"}, history))
                .when(fx.rpc).getCommitHistory(DesignerFixture.PROJECT, 0, HistoryPanel.PAGE_SIZE);

        hook = new DesignerHook();
        // LicenseState is sealed; the hook does not read it.
        hook.startup(fx.context, null);
        Edt.await("the status bar and panels", () -> hook.commitPanel != null && hook.historyPanel != null);
        Edt.await("the startup refreshes", () -> hook.historyPanel.getCurrentOffset() == 3
                && Edt.call(() -> Swing.all(hook.commitPanel, JLabel.class).stream()
                        .anyMatch(l -> "Changes (1)".equals(l.getText()))));
        Edt.run(() -> {
            hook.gitUserTimer.stop();
            hook.commitRefreshTimer.stop();
            hook.panelVisibilityTimer.stop();
        });
    }

    /** Fires the status poll once, as its timer would, and waits until it has been applied. */
    public void poll() {
        Edt.run(() -> {
            Timer t = hook.gitUserTimer;
            t.getActionListeners()[0].actionPerformed(null);
        });
        AtomicBoolean polling = polling();
        Edt.await("the status poll", () -> !polling.get());
    }

    private AtomicBoolean polling() {
        try {
            Field f = DesignerHook.class.getDeclaredField("polling");
            f.setAccessible(true);
            return (AtomicBoolean) f.get(hook);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    public String branchLabel() {
        return Edt.call(() -> hook.branchButton.getText());
    }

    /** The status bar's notice (layout change, branch switched on the gateway), or null. */
    public String notice() {
        return Edt.call(() -> {
            JPanel bar = hook.gitStatusBar;
            String out = null;
            for (Component c : bar.getComponents()) {
                if (c instanceof JLabel && !(c instanceof JButton)) {
                    out = ((JLabel) c).getText();
                }
            }
            return out;
        });
    }

    @Override
    public void close() {
        Edt.run(hook::shutdown);
        Edt.flush();
    }
}

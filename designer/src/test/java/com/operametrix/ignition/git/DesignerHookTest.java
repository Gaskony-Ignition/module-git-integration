package com.operametrix.ignition.git;

import com.inductiveautomation.ignition.common.resourcecollection.ResourcePath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.swing.JLabel;

import static com.operametrix.ignition.git.DesignerFixture.PROJECT;
import static com.operametrix.ignition.git.DesignerFixture.ds;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** The status bar's poll, the branch label and the panels' refreshes, against a mocked gateway. */
class DesignerHookTest {

    private DesignerFixture fx;
    private StartedHook started;

    @BeforeEach
    void start() throws Exception {
        fx = new DesignerFixture();
        doReturn("main").when(fx.rpc).getCurrentBranch(PROJECT);
        doReturn("separate").when(fx.rpc).getRepositoryLayout();
        doReturn(true).when(fx.rpc).isRegisteredUser(anyString(), anyString());
        started = new StartedHook(fx);
        Edt.await("the branch label", () -> "main".equals(started.branchLabel()));
        started.poll();
    }

    @AfterEach
    void stop() {
        try {
            if (started != null) {
                started.close();
            }
        } finally {
            fx.close();
        }
        assertThat(fx.rpcOnEdt).as("RPCs made on the EDT").isEmpty();
        assertThat(fx.dialogsOffEdt).as("dialogs shown off the EDT").isEmpty();
    }

    /** Fires the frame-visibility poll, which regroups Commit and History with the Project Browser. */
    private void regroup(String activeFrame) {
        doReturn(mock(com.jidesoft.docking.DockableFrame.class)).when(started.docking).getFrame("Project Browser");
        doReturn(activeFrame).when(started.docking).getActiveFrameKey();
        Edt.run(() -> started.hook.panelVisibilityTimer.getActionListeners()[0].actionPerformed(null));
    }

    @Test
    void regroupingKeepsTheCommitTabTheUserPicked() throws Exception {
        regroup("Commit");
        // Past the 2 s grouping timer startup set going, which must leave the choice alone too.
        Thread.sleep(2500);
        Edt.run(() -> { });
        verify(started.docking, never()).activateFrame("Project Browser");
    }

    @Test
    void regroupingBringsTheProjectBrowserForwardOtherwise() {
        regroup("Project Browser");
        verify(started.docking).activateFrame("Project Browser");
    }

    @Test
    void startupAsksTheGatewayOffTheEdtAndBuildsTheStatusBar() {
        assertThat(fx.rpcCalls).contains("isProjectRegistered", "setupLocalRepo", "getCurrentBranch",
                "getUncommitedChanges", "getCommitHistory");
        verify(started.statusBar).addDisplay(started.hook.gitStatusBar);
        assertThat(started.notice()).isNull();
    }

    @Test
    void statusPollSurvivesAGatewayException() {
        doThrow(new RuntimeException("gateway restarting")).when(fx.rpc).isRegisteredUser(anyString(), anyString());
        started.poll();
        doReturn(true).when(fx.rpc).isRegisteredUser(anyString(), anyString());
        long before = fx.calls("getRepositoryLayout");
        started.poll();
        // The second poll ran, rather than being refused as still in progress.
        assertThat(fx.calls("getRepositoryLayout")).isEqualTo(before + 1);
    }

    @Test
    void branchSwitchedOnTheGatewayReloadsWhenNothingIsUnsaved() throws Exception {
        doReturn("dev").when(fx.rpc).getCurrentBranch(PROJECT);
        started.poll();
        assertThat(started.branchLabel()).isEqualTo("dev");
        assertThat(started.notice()).isEqualTo("Switched to 'dev' on the gateway; the project was reloaded.");
        verify(fx.tabs).close(fx.openTab, false);
        verify(fx.frame).updateProject();
    }

    @Test
    void branchSwitchedOnTheGatewayKeepsAnEditStillInAnOpenTab() throws Exception {
        // The edit reaches the change list only when the tab's editor commits it.
        ResourcePath edited = DesignerFixture.path("views/Edited");
        doAnswer(inv -> {
            if (fx.changes.isEmpty()) {
                fx.unsaved(edited);
            }
            return null;
        }).when(fx.tabs).commitAll();
        doReturn("dev").when(fx.rpc).getCurrentBranch(PROJECT);
        started.poll();
        assertThat(started.notice())
                .isEqualTo("Switched to 'dev' on the gateway. Save or discard your edits, then File > Update Project.");
        verify(fx.tabs, never()).close(any(ResourcePath.class), anyBoolean());
        verify(fx.frame, never()).updateProject();
        verify(fx.project, never()).discardChanges(any());
    }

    @Test
    void aSwitchMadeInThisDesignerIsNotReportedAsOneOnTheGateway() throws Exception {
        Edt.run(() -> started.hook.localSwitch(true));
        doReturn("dev").when(fx.rpc).getCurrentBranch(PROJECT);
        started.poll();
        assertThat(started.branchLabel()).isEqualTo("main");
        assertThat(started.notice()).isNull();

        Edt.run(() -> started.hook.localSwitch(false));
        Edt.await("the label to follow the switch", () -> "dev".equals(started.branchLabel()));
        started.poll();
        assertThat(started.notice()).isNull();
        verify(fx.frame, never()).updateProject();
    }

    @Test
    void anUnreadableBranchShowsUnknownAndIsNotASwitch() throws Exception {
        doThrow(new Exception("no repo")).when(fx.rpc).getCurrentBranch(PROJECT);
        started.poll();
        assertThat(started.branchLabel()).isEqualTo("unknown");
        doReturn("dev").when(fx.rpc).getCurrentBranch(PROJECT);
        started.poll();
        assertThat(started.branchLabel()).isEqualTo("dev");
        assertThat(started.notice()).isNull();
    }

    @Test
    void layoutChangeIsAnnouncedAndItsBranchChangeIsNotASwitch() throws Exception {
        assertThat(DesignerHook.combinedLayout()).isFalse();
        doReturn("combined").when(fx.rpc).getRepositoryLayout();
        doReturn("dev").when(fx.rpc).getCurrentBranch(PROJECT);
        started.poll();
        assertThat(DesignerHook.combinedLayout()).isTrue();
        assertThat(started.notice()).isEqualTo("Layout is now Combined: branches and the remote are gateway-wide.");
        verify(fx.frame, never()).updateProject();
    }

    @Test
    void refreshBranchLabelShowsUnknownWhenTheGatewayFails() throws Exception {
        doThrow(new Exception("down")).when(fx.rpc).getCurrentBranch(PROJECT);
        Edt.run(() -> started.hook.refreshBranchLabel());
        Edt.await("unknown", () -> "unknown".equals(started.branchLabel()));
    }

    @Test
    void refreshCommitPanelShowsTheGatewaysGitFolderRefusal() {
        doThrow(new RuntimeException("wrap", new IllegalStateException("Remove the leftover .git folder in projects/Proj")))
                .when(fx.rpc).getUncommitedChanges(anyString(), anyString());
        Edt.run(() -> started.hook.refreshCommitPanel());
        Edt.await("the error", () -> changesLabel().contains("Changes unavailable"));
        assertThat(changesLabel()).contains("leftover .git folder");
    }

    @Test
    void refreshCommitPanelListsTheChanges() {
        doReturn(ds(new String[] {"resource", "type"}, new Object[] {"views/A", "Modified"},
                new Object[] {"views/B", "Created"}))
                .when(fx.rpc).getUncommitedChanges(anyString(), anyString());
        Edt.run(() -> started.hook.refreshCommitPanel());
        Edt.await("two changes", () -> changesLabel().equals("Changes (2)"));
    }

    @Test
    void refreshHistoryPanelLoadsTheFirstPage() {
        doReturn(ds(new String[] {"hash", "shortHash", "author", "date", "message", "refs"},
                new Object[] {"h1", "h1", "a", "d", "first", ""}))
                .when(fx.rpc).getCommitHistory(PROJECT, 0, HistoryPanel.PAGE_SIZE);
        Edt.run(() -> started.hook.refreshHistoryPanel());
        Edt.await("one commit", () -> started.hook.historyPanel.getCurrentOffset() == 1);
        verify(fx.rpc, org.mockito.Mockito.atLeastOnce()).getCommitHistory(anyString(), anyInt(), anyInt());
    }

    private String changesLabel() {
        return Edt.call(() -> {
            for (JLabel l : Swing.all(started.hook.commitPanel, JLabel.class)) {
                if (l.getText() != null && l.getText().contains("Changes")) {
                    return l.getText();
                }
            }
            return "";
        });
    }
}

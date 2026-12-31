package com.operametrix.ignition.git;

import com.jidesoft.docking.DockableFrame;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

/** Which tab is in front once the Commit and History panels are put beside the Project Browser. */
class PanelTabsTest {

    @Test
    void showingThePanelsLeavesTheProjectBrowserInFront() throws Exception {
        assertEquals("Project Browser", inFrontAfterShowing("Project Browser"));
    }

    @Test
    void theCommitOrHistoryTabTheUserPickedStaysInFront() throws Exception {
        assertEquals("Commit", inFrontAfterShowing("Commit"));
        assertEquals("History", inFrontAfterShowing("History"));
    }

    /** A workspace whose layout has neither panel: showing one makes it the active frame. */
    private static String inFrontAfterShowing(String before) throws Exception {
        try (DesignerFixture fx = new DesignerFixture(); StartedHook started = new StartedHook(fx)) {
            AtomicReference<String> active = new AtomicReference<>(before);
            Answer<Void> front = i -> {
                active.set(i.getArgument(0));
                return null;
            };
            doAnswer(i -> active.get()).when(started.docking).getActiveFrameKey();
            doAnswer(front).when(started.docking).showFrame(anyString());
            doAnswer(front).when(started.docking).activateFrame(anyString());
            doReturn(mock(DockableFrame.class)).when(started.docking).getFrame("Project Browser");
            Edt.run(() -> started.hook.panelVisibilityTimer.getActionListeners()[0].actionPerformed(null));
            return active.get();
        }
    }
}

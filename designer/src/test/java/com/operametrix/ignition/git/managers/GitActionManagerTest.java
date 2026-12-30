package com.operametrix.ignition.git.managers;

import com.operametrix.ignition.git.CommitPanel;
import com.operametrix.ignition.git.DesignerFixture;
import com.operametrix.ignition.git.DesignerHook;
import com.operametrix.ignition.git.DiffViewerPopup;
import com.operametrix.ignition.git.Edt;
import com.operametrix.ignition.git.HistoryPanel;
import com.operametrix.ignition.git.PullPopup;
import com.operametrix.ignition.git.StartedHook;
import com.inductiveautomation.ignition.common.Dataset;
import com.inductiveautomation.ignition.common.resourcecollection.ResourcePath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static com.operametrix.ignition.git.DesignerFixture.PROJECT;
import static com.operametrix.ignition.git.DesignerFixture.USER;
import static com.operametrix.ignition.git.DesignerFixture.ds;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * How GitActionManager wires the Commit and History panels to the gateway, and the actions it
 * starts without a popup: every RPC off the EDT, and the panel told how each one ended.
 */
class GitActionManagerTest {

    private DesignerFixture fx;
    private DesignerHook hook;
    private final CommitPanel commitPanel = mock(CommitPanel.class);
    private final HistoryPanel historyPanel = mock(HistoryPanel.class);

    @BeforeEach
    void setUp() {
        fx = new DesignerFixture();
        hook = mock(DesignerHook.class);
        DesignerHook.instance = hook;
        GitActionManager.wireCommitPanel(commitPanel, PROJECT, USER);
        GitActionManager.wireHistoryPanel(historyPanel, PROJECT, USER);
    }

    @AfterEach
    void tearDown() {
        fx.close();
        assertThat(fx.rpcOnEdt).as("RPCs made on the EDT").isEmpty();
        assertThat(fx.dialogsOffEdt).as("dialogs shown off the EDT").isEmpty();
    }

    private CommitPanel.CommitRequestHandler commitHandler() {
        ArgumentCaptor<CommitPanel.CommitRequestHandler> c = ArgumentCaptor.forClass(CommitPanel.CommitRequestHandler.class);
        verify(commitPanel).setOnCommitRequested(c.capture());
        return c.getValue();
    }

    @SuppressWarnings("unchecked")
    private Consumer<List<String>> discardHandler() {
        ArgumentCaptor<Consumer<List<String>>> c = ArgumentCaptor.forClass(Consumer.class);
        verify(commitPanel).setOnDiscardRequested(c.capture());
        return c.getValue();
    }

    // ---------------------------------------------------------------- commit

    @Test
    void commitFromThePanelRunsOffTheEdtAndReportsSuccess() {
        Edt.run(() -> commitHandler().accept(List.of("views/A"), "msg", false));
        verify(commitPanel, timeout(10_000)).commitFinished(true);
        verify(fx.rpc).commit(PROJECT, USER, List.of("views/A"), "msg", false);
    }

    @Test
    void failedCommitTellsThePanelItFailed() {
        doThrow(new RuntimeException("rejected by hook")).when(fx.rpc)
                .commit(anyString(), anyString(), any(), anyString(), anyBoolean());
        Edt.run(() -> commitHandler().accept(List.of("views/A"), "msg", true));
        verify(commitPanel, timeout(10_000)).commitFinished(false);
        Edt.await("the error", () -> !fx.dialogsSaying("rejected by hook").isEmpty());
    }

    @Test
    void amendFillsInTheLastCommitMessageReadOffTheEdt() {
        doReturn(ds(new String[] {"message"}, new Object[] {"last message"}))
                .when(fx.rpc).getCommitHistory(PROJECT, 0, 1);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Consumer<Boolean>> c = ArgumentCaptor.forClass(Consumer.class);
        verify(commitPanel).setOnAmendToggled(c.capture());
        Edt.run(() -> c.getValue().accept(true));
        verify(commitPanel, timeout(10_000)).setCommitMessage("last message");
        Edt.run(() -> c.getValue().accept(false));
        verify(commitPanel).setCommitMessage("");
    }

    // ---------------------------------------------------------------- link to a remote

    /** The wizard warns that a remote with commits replaces the project's files; Cancel links nothing. */
    @Test
    void linkToARemoteWarnsFirstAndCancelLinksNothing() throws Exception {
        fx.confirm.set(javax.swing.JOptionPane.CANCEL_OPTION);
        boolean[] linked = {false};
        boolean[] cancelled = {false};
        Edt.run(() -> GitActionManager.linkToRemote(PROJECT, USER, "https://git.example/r.git", 0, 7,
                () -> linked[0] = true, () -> cancelled[0] = true));
        Edt.flush();
        verify(fx.rpc, never()).initializeProject(anyString(), anyString(), anyString(),
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong());
        assertThat(cancelled[0]).isTrue();
        assertThat(linked[0]).isFalse();
        assertThat(fx.dialogs).containsExactly(new DesignerFixture.Shown("showConfirmDialog",
                GitActionManager.LINK_WARNING));
        assertThat(GitActionManager.LINK_WARNING).contains("this project's files are replaced by the remote's")
                .contains("every time, a copy of the project folder is kept on the gateway in"
                        + " var/git-release/kept/<project>/<time>, for 7 days");
    }

    /** Linked after the warning: the project is loaded and the folder backup the gateway made is named. */
    @Test
    void linkToARemoteNamesTheBackupTheProjectsFilesAreKeptIn() throws Exception {
        fx.confirm.set(javax.swing.JOptionPane.OK_OPTION);
        String ref = "var/git-release/kept/" + PROJECT + "/20261229T060000Z";
        doReturn(List.of(), List.of(ref)).when(fx.rpc).projectBackups(PROJECT);
        boolean[] linked = {false};
        Edt.run(() -> GitActionManager.linkToRemote(PROJECT, USER, "https://git.example/r.git", 0, 7,
                () -> linked[0] = true, () -> { }));
        Edt.await("the backup named", () -> !fx.dialogsSaying(ref).isEmpty());
        verify(fx.rpc).initializeProject(PROJECT, "https://git.example/r.git", USER, 0, 7);
        verify(fx.frame).updateProject();
        verify(hook).reinitializeAfterSetup();
        assertThat(linked[0]).isTrue();
        assertThat(fx.dialogs.get(0).method()).isEqualTo("showConfirmDialog");
        assertThat(fx.dialogsSaying(ref).get(0).message()).contains("A copy of the project folder as it was is kept on the gateway for 7 days at");
    }

    // ---------------------------------------------------------------- discard

    @Test
    void discardKeepsOnlyThatResourcesDesignerEditsReloadsAndOffersUndo() throws Exception {
        ResourcePath a = DesignerFixture.path("views/A");
        ResourcePath b = DesignerFixture.path("views/B");
        fx.unsaved(a);
        fx.unsaved(b);
        doReturn(List.of("Discarded 1 resource(s); Undo puts them back", "id1"))
                .when(fx.rpc).discardChanges(PROJECT, List.of(a.toString()));
        fx.option.set(1);
        Edt.run(() -> discardHandler().accept(List.of(a.toString())));
        verify(fx.frame).updateProject();
        verify(fx.project).discardChanges(a);
        verify(fx.project, never()).discardChanges(b);
        verify(hook).refreshCommitPanel();
        // The gateway's own words, the same the Versioning page shows, with Undo beside OK.
        assertThat(fx.dialogs).containsExactly(new DesignerFixture.Shown("showOptionDialog",
                "Discarded 1 resource(s); Undo puts them back"));
        verify(fx.rpc, never()).undoDiscard(anyString(), anyString());
    }

    /** An older gateway module answers the discard with a boolean: it ran, the Designer needs a restart. */
    @Test
    void discardAnsweredInAnotherModuleVersionsTypeReloadsAndAsksForARestart() throws Exception {
        org.mockito.Mockito.doThrow(new ClassCastException(
                "class java.lang.Boolean cannot be cast to class java.util.List"))
                .when(fx.rpc).discardChanges(PROJECT, List.of("views/A"));
        Edt.run(() -> discardHandler().accept(List.of("views/A")));
        verify(fx.frame).updateProject();
        verify(hook).refreshCommitPanel();
        assertThat(fx.dialogsSaying("The discard was done on the gateway, but this Designer could not read"
                + " the gateway's answer")).hasSize(1);
        assertThat(fx.dialogsSaying("Restart the Designer before using Git again.")).hasSize(1);
        assertThat(fx.dialogsSaying("cannot be cast")).isEmpty();
        assertThat(fx.titles).containsExactly("Discard Changes");
    }

    @Test
    void undoAfterADiscardPutsItBackThroughTheGatewayAndReloadsAgain() throws Exception {
        doReturn(List.of("Discarded 1 resource(s); Undo puts them back", "id1"))
                .when(fx.rpc).discardChanges(PROJECT, List.of("views/A"));
        doReturn("Undid the discard").when(fx.rpc).undoDiscard(PROJECT, "id1");
        fx.option.set(0);
        Edt.run(() -> discardHandler().accept(List.of("views/A")));
        verify(fx.rpc).undoDiscard(PROJECT, "id1");
        verify(fx.frame, org.mockito.Mockito.times(2)).updateProject();
        verify(hook, org.mockito.Mockito.times(2)).refreshCommitPanel();
        assertThat(fx.dialogs).containsExactly(
                new DesignerFixture.Shown("showOptionDialog", "Discarded 1 resource(s); Undo puts them back"),
                new DesignerFixture.Shown("showMessageDialog", "Undid the discard"));
    }

    @Test
    void anUndoTheGatewayRefusesSaysWhyAndReloadsNothingMore() throws Exception {
        doReturn(List.of("Discarded 1 resource(s); Undo puts them back", "id1"))
                .when(fx.rpc).discardChanges(PROJECT, List.of("views/A"));
        doThrow(new Exception("The discard can no longer be undone: something else was done"))
                .when(fx.rpc).undoDiscard(PROJECT, "id1");
        fx.option.set(0);
        Edt.run(() -> discardHandler().accept(List.of("views/A")));
        assertThat(fx.dialogsSaying("Could not undo the discard: The discard can no longer be undone")).hasSize(1);
        verify(fx.frame).updateProject();
    }

    @Test
    void aDiscardWithNoUndoRecordedOnlySaysWhereItIsKept() throws Exception {
        doReturn(List.of("Discarded 1 resource(s); they are kept in refs/gitcfg/backup/x-discard", ""))
                .when(fx.rpc).discardChanges(PROJECT, List.of("views/A"));
        Edt.run(() -> discardHandler().accept(List.of("views/A")));
        assertThat(fx.dialogs).containsExactly(new DesignerFixture.Shown("showMessageDialog",
                "Discarded 1 resource(s); they are kept in refs/gitcfg/backup/x-discard"));
        verify(fx.rpc, never()).undoDiscard(anyString(), anyString());
    }

    @Test
    void discardThatThrowsIsReported() throws Exception {
        doThrow(new RuntimeException("Reset, discard and undo are off in deployment mode Prod"))
                .when(fx.rpc).discardChanges(anyString(), any());
        Edt.run(() -> discardHandler().accept(List.of("views/A")));
        assertThat(fx.dialogsSaying("Failed to discard changes: Reset, discard and undo are off")).hasSize(1);
        verify(fx.frame, never()).updateProject();
    }

    // ---------------------------------------------------------------- snapshots

    @Test
    void snapshotRunsOffTheEdtThenReloadsKeepingUnsavedEdits() {
        fx.unsaved(DesignerFixture.path("views/Unsaved"));
        ArgumentCaptor<Runnable> c = ArgumentCaptor.forClass(Runnable.class);
        verify(commitPanel).setOnSnapshotThemesRequested(c.capture());
        Edt.run(() -> c.getValue().run());
        verify(hook, timeout(10_000)).refreshCommitPanel();
        verify(fx.rpc).snapshotThemes(PROJECT);
        verify(fx.frame).updateProject();
        verify(fx.project, never()).discardChanges(any());
    }

    @Test
    void failedSnapshotSaysWhichAndWhy() {
        doThrow(new RuntimeException("no tag provider")).when(fx.rpc).snapshotTags(PROJECT);
        ArgumentCaptor<Runnable> c = ArgumentCaptor.forClass(Runnable.class);
        verify(commitPanel).setOnSnapshotTagsRequested(c.capture());
        Edt.run(() -> c.getValue().run());
        Edt.await("the error", () -> !fx.dialogsSaying("Failed to snapshot tags: no tag provider").isEmpty());
        verify(fx.frame, never()).updateProject();
    }

    // ---------------------------------------------------------------- history

    @Test
    void loadMoreReadsTheNextPageOffTheEdtAndAppendsIt() {
        Dataset page = ds(new String[] {"hash"}, new Object[] {"h51"});
        doReturn(50).when(historyPanel).getCurrentOffset();
        doReturn(page).when(fx.rpc).getCommitHistory(PROJECT, 50, HistoryPanel.PAGE_SIZE);
        ArgumentCaptor<Runnable> c = ArgumentCaptor.forClass(Runnable.class);
        verify(historyPanel).setOnLoadMore(c.capture());
        Edt.run(() -> c.getValue().run());
        verify(historyPanel, timeout(10_000)).setData(page, true);
        verify(historyPanel, never()).loadMoreFailed();
    }

    @Test
    void failedLoadMoreLetsItBeTriedAgain() {
        doThrow(new RuntimeException("down")).when(fx.rpc).getCommitHistory(anyString(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyInt());
        ArgumentCaptor<Runnable> c = ArgumentCaptor.forClass(Runnable.class);
        verify(historyPanel).setOnLoadMore(c.capture());
        Edt.run(() -> c.getValue().run());
        verify(historyPanel, timeout(10_000)).loadMoreFailed();
        verify(historyPanel, never()).setData(any(), anyBoolean());
    }

    @Test
    void pushFromTheCommitPanelWithOneRemotePushesToItWithoutAPopup() throws Exception {
        doReturn(ds(new String[] {"name", "url"}, new Object[] {"upstream", "https://example.com/r.git"}))
                .when(fx.rpc).listRemotes(PROJECT);
        doReturn(true).when(fx.rpc).hasRemoteRepository(PROJECT);
        ArgumentCaptor<Runnable> c = ArgumentCaptor.forClass(Runnable.class);
        verify(commitPanel).setOnPushRequested(c.capture());
        Edt.run(() -> c.getValue().run());
        verify(hook, timeout(10_000)).refreshHistoryPanel();
        verify(fx.rpc).push(PROJECT, USER, "upstream", false, false, false);
    }

    @Test
    void fetchFromTheCommitPanelWhenRemotesCannotBeReadFallsBackToOrigin() throws Exception {
        doThrow(new Exception("down")).when(fx.rpc).listRemotes(PROJECT);
        doReturn(true).when(fx.rpc).hasRemoteRepository(PROJECT);
        ArgumentCaptor<Runnable> c = ArgumentCaptor.forClass(Runnable.class);
        verify(commitPanel).setOnFetchRequested(c.capture());
        Edt.run(() -> c.getValue().run());
        verify(hook, timeout(10_000)).refreshHistoryPanel();
        verify(fx.rpc).fetch(PROJECT, USER, "origin");
    }

    @Test
    void pullFromTheCommitPanelOpensThePullPopupWithTheRemotes() throws Exception {
        doReturn(ds(new String[] {"name", "url"}, new Object[] {"origin", "https://example.com/r.git"},
                new Object[] {"prod", "https://example.com/p.git"})).when(fx.rpc).listRemotes(PROJECT);
        // The popup already open (a JDialog cannot be built headless): Pull shows it again, refilled.
        PullPopup popup = mock(PullPopup.class);
        java.lang.reflect.Field f = GitActionManager.class.getDeclaredField("pullPopup");
        f.setAccessible(true);
        f.set(null, popup);
        try {
            ArgumentCaptor<Runnable> c = ArgumentCaptor.forClass(Runnable.class);
            verify(commitPanel).setOnPullRequested(c.capture());
            Edt.run(() -> c.getValue().run());
            verify(popup).setRemotes(List.of("origin", "prod"));
            verify(popup).resetCheckboxes();
            verify(popup).setVisible(true);
            assertThat(fx.calls("pull")).as("nothing pulled before Pull in the popup").isZero();
        } finally {
            f.set(null, null);
        }
    }

    // ---------------------------------------------------------------- diffs and remotes

    @Test
    void diffIsReadOffTheEdtAndShown() throws Exception {
        doReturn(List.of("old", "new")).when(fx.rpc).getResourceDiff(PROJECT, "views/A");
        AtomicReference<MockedConstruction<DiffViewerPopup>> viewers = new AtomicReference<>();
        AtomicReference<List<Object>> args = new AtomicReference<>();
        Edt.run(() -> viewers.set(mockConstruction(DiffViewerPopup.class,
                (m, ctx) -> args.set(new java.util.ArrayList<Object>(ctx.arguments())))));
        try {
            ArgumentCaptor<java.util.function.BiConsumer<String, String>> c = ArgumentCaptor.forClass(java.util.function.BiConsumer.class);
            verify(commitPanel).setOnDiffRequested(c.capture());
            Edt.run(() -> c.getValue().accept("views/A", "Modified"));
            assertThat(args.get()).startsWith((Object) "views/A", "old", "new");
        } finally {
            Edt.run(() -> viewers.get().close());
        }
    }

    @Test
    void diffThatFailsSaysSo() {
        doThrow(new RuntimeException("too large")).when(fx.rpc).getResourceDiff(PROJECT, "views/A");
        Edt.run(() -> GitActionManager.showDiffViewer(PROJECT, "views/A", "Modified"));
        assertThat(fx.dialogsSaying("Failed to load diff: too large")).hasSize(1);
    }

    @Test
    void remotesInTheCombinedLayoutAreShownReadOnly() throws Exception {
        doReturn("combined").when(fx.rpc).getRepositoryLayout();
        doReturn("main").when(fx.rpc).getCurrentBranch(PROJECT);
        doReturn(ds(new String[] {"name", "url"}, new Object[] {"origin", "https://example.com/gw.git"}))
                .when(fx.rpc).listRemotes(PROJECT);
        try (StartedHook started = new StartedHook(fx)) {
            Edt.await("the combined layout", DesignerHook::combinedLayout);
            Edt.run(() -> GitActionManager.showRemotesPopup(PROJECT, USER));
            assertThat(fx.dialogsSaying("one repository, with one remote")).hasSize(1);
            assertThat(fx.dialogsSaying("origin   https://example.com/gw.git")).hasSize(1);
        }
    }

    @Test
    void credentialsThatCannotBeReadSaySoAndKeepTheListShown() throws Exception {
        doThrow(new RuntimeException("gateway gone")).when(fx.rpc).listUserSshKeys(USER);
        // The popup already open (a JDialog cannot be built headless): reopening it rereads the list.
        com.operametrix.ignition.git.UserCredentialsPopup popup = mock(com.operametrix.ignition.git.UserCredentialsPopup.class);
        java.lang.reflect.Field f = GitActionManager.class.getDeclaredField("userCredentialsPopup");
        f.setAccessible(true);
        f.set(null, popup);
        try {
            Edt.run(() -> GitActionManager.showCredentialsPopup(PROJECT, USER));
            assertThat(fx.dialogsSaying("Could not read your credentials: gateway gone")).hasSize(1);
            verify(popup, never()).setSshKeyData(any());
            verify(popup, never()).setHttpsCredentialData(any());
        } finally {
            f.set(null, null);
        }
    }

    @Test
    void takeForAllTakesThatSideForFilesAlreadyResolvedToo() {
        // The gateway's list of what is still in conflict no longer names views/A, taken as ours before.
        doReturn(List.of("views/B")).when(fx.rpc).getConflictingFiles(PROJECT);

        GitActionManager.takeForAll(PROJECT, List.of("views/A", "views/B"), "THEIRS");

        verify(fx.rpc).resolveConflict(PROJECT, "views/A", "THEIRS");
        verify(fx.rpc).resolveConflict(PROJECT, "views/B", "THEIRS");
    }
}

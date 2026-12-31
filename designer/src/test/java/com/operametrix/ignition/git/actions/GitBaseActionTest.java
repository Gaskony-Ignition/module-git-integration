package com.operametrix.ignition.git.actions;

import com.operametrix.ignition.git.DesignerFixture;
import com.operametrix.ignition.git.DesignerHook;
import com.operametrix.ignition.git.Edt;
import com.operametrix.ignition.git.PolicyRefusals;
import com.operametrix.ignition.git.PullText;
import com.inductiveautomation.ignition.common.resourcecollection.ResourcePath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import javax.swing.JOptionPane;
import java.util.List;

import static com.operametrix.ignition.git.DesignerFixture.PROJECT;
import static com.operametrix.ignition.git.DesignerFixture.USER;
import static com.operametrix.ignition.git.DesignerFixture.ds;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * The Designer's git actions against a mocked gateway: every RPC off the EDT, every dialog on it,
 * and what each action does when the gateway refuses, fails or says no.
 */
class GitBaseActionTest {

    private DesignerFixture fx;
    private DesignerHook hook;

    @BeforeEach
    void setUp() {
        fx = new DesignerFixture();
        hook = mock(DesignerHook.class);
        DesignerHook.instance = hook;
    }

    @AfterEach
    void tearDown() {
        fx.close();
        assertThat(fx.rpcOnEdt).as("RPCs made on the EDT").isEmpty();
        assertThat(fx.dialogsOffEdt).as("dialogs shown off the EDT").isEmpty();
    }

    private void refuse(String... lines) {
        doReturn(List.of(lines)).when(fx.rpc).getPolicyRefusals();
        PolicyRefusals.refresh();
        Edt.flush();
    }

    // ---------------------------------------------------------------- offEdt

    @Test
    void offEdtRunsTheCallOnAWorkerBehindAProgressDialog() throws Exception {
        doReturn("main").when(fx.rpc).getCurrentBranch(PROJECT);
        String branch = Edt.call(() -> GitBaseAction.offEdt("Reading", () -> DesignerHook.rpc.getCurrentBranch(PROJECT)));
        assertThat(branch).isEqualTo("main");
        assertThat(fx.calls("getCurrentBranch")).isEqualTo(1);
        assertThat(fx.progressDialogs()).isEqualTo(1);
    }

    @Test
    void offEdtRethrowsTheCallsOwnException() throws Exception {
        doThrow(new IllegalStateException("boom")).when(fx.rpc).createBranch(PROJECT, "x");
        assertThatThrownBy(() -> Edt.call(() -> GitBaseAction.offEdt("Creating", () -> DesignerHook.rpc.createBranch(PROJECT, "x"))))
                .cause().isInstanceOf(IllegalStateException.class).hasMessage("boom");
    }

    @Test
    void offEdtOffTheEdtRunsInPlaceWithNoDialog() throws Exception {
        doReturn("main").when(fx.rpc).getCurrentBranch(PROJECT);
        assertThat(GitBaseAction.offEdt("Reading", () -> DesignerHook.rpc.getCurrentBranch(PROJECT))).isEqualTo("main");
        assertThat(fx.progressDialogs()).isZero();
    }

    // ---------------------------------------------------------------- commit

    @Test
    void commitRefreshesThePanelsAndReportsSuccess() {
        assertThat(GitBaseAction.handleCommitAction(List.of("views/A"), "msg", false)).isTrue();
        verify(fx.rpc).commit(PROJECT, USER, List.of("views/A"), "msg", false);
        verify(hook).refreshCommitPanel();
        verify(hook).refreshHistoryPanel();
    }

    @Test
    void failedCommitReportsFalseAndShowsTheErrorOnTheEdt() {
        doThrow(new RuntimeException("nothing to commit")).when(fx.rpc)
                .commit(anyString(), anyString(), any(), anyString(), anyBoolean());
        assertThat(GitBaseAction.handleCommitAction(List.of("views/A"), "msg", false)).isFalse();
        Edt.await("the error", () -> !fx.dialogsSaying("nothing to commit").isEmpty());
        verify(hook, never()).refreshCommitPanel();
    }

    // ---------------------------------------------------------------- live on the gateway

    @Test
    void aPullWhoseProjectIsNotLiveYetSaysSoOnceItIsLoaded() throws Exception {
        doReturn(true).when(fx.rpc).hasRemoteRepository(PROJECT);
        doReturn("The files are in place, but the gateway is still reading its projects.").when(fx.rpc).takeLoadNote(PROJECT);
        Edt.run(() -> GitBaseAction.handlePullAction("origin", false, false, false));
        Edt.await("the warning", () -> !fx.dialogsSaying("still reading its projects").isEmpty());
        verify(fx.rpc).pull(PROJECT, USER, "origin", false, false, false);
        assertThat(fx.dialogsSaying("File > Update Project")).hasSize(1);
    }

    @Test
    void aPullWhoseProjectIsLiveSaysNothingMore() throws Exception {
        doReturn(true).when(fx.rpc).hasRemoteRepository(PROJECT);
        doReturn("").when(fx.rpc).takeLoadNote(PROJECT);
        Edt.run(() -> GitBaseAction.handlePullAction("origin", false, false, false));
        verify(fx.rpc, timeout(10_000)).takeLoadNote(PROJECT);
        Edt.flush();
        assertThat(fx.dialogs).isEmpty();
    }

    // ---------------------------------------------------------------- push

    @Test
    void pushRunsOffTheEdtAndRefreshes() throws Exception {
        doReturn(true).when(fx.rpc).hasRemoteRepository(PROJECT);
        Edt.run(() -> GitBaseAction.handlePushAction("origin"));
        verify(hook, timeout(10_000)).refreshHistoryPanel();
        Edt.flush();
        verify(fx.rpc).push(PROJECT, USER, "origin", false, false, false);
        assertThat(fx.dialogs).isEmpty();
    }

    @Test
    void pushWithNoRemoteSaysSoAndDoesNotPush() throws Exception {
        Edt.run(() -> GitBaseAction.handlePushAction("origin"));
        Edt.await("the warning", () -> !fx.dialogsSaying("Add a remote before pushing").isEmpty());
        verify(fx.rpc, never()).push(anyString(), anyString(), anyString(), anyBoolean(), anyBoolean(), anyBoolean());
    }

    @Test
    void rejectedPushOffersAForcePushWhichRunsOffTheEdt() throws Exception {
        doReturn(true).when(fx.rpc).hasRemoteRepository(PROJECT);
        doThrow(new Exception("REJECTED_NONFASTFORWARD")).when(fx.rpc)
                .push(PROJECT, USER, "origin", false, false, false);
        fx.confirm.set(JOptionPane.YES_OPTION);
        Edt.run(() -> GitBaseAction.handlePushAction("origin"));
        verify(fx.rpc, timeout(10_000)).push(PROJECT, USER, "origin", false, false, true);
        // Once after the rejected push, once after the forced one.
        verify(hook, timeout(10_000).times(2)).refreshHistoryPanel();
        assertThat(fx.dialogsSaying("Do you want to force push?")).hasSize(1);
    }

    @Test
    void rejectedPushDoesNotOfferForceWhenThePolicyRefusesIt() throws Exception {
        refuse("FORCE_PUSH\toff in deployment mode Prod");
        doReturn(true).when(fx.rpc).hasRemoteRepository(PROJECT);
        doThrow(new Exception("REJECTED_NONFASTFORWARD")).when(fx.rpc)
                .push(PROJECT, USER, "origin", false, false, false);
        fx.confirm.set(JOptionPane.YES_OPTION);
        Edt.run(() -> GitBaseAction.handlePushAction("origin"));
        Edt.await("the warning", () -> !fx.dialogsSaying("Force push is off in deployment mode Prod").isEmpty());
        assertThat(fx.dialogsSaying("Do you want to force push?")).isEmpty();
        verify(fx.rpc, never()).push(PROJECT, USER, "origin", false, false, true);
    }

    @Test
    void failedPushShowsTheGatewaysPlainMessage() throws Exception {
        doReturn(true).when(fx.rpc).hasRemoteRepository(PROJECT);
        doThrow(new Exception("Authentication failed for origin" + PullText.DETAILS + "TransportException: 401"))
                .when(fx.rpc).push(PROJECT, USER, "origin", false, false, false);
        Edt.run(() -> GitBaseAction.handlePushAction("origin"));
        Edt.await("the error", () -> !fx.dialogs.isEmpty());
        assertThat(fx.dialogs).containsExactly(new DesignerFixture.Shown("showError", "Authentication failed for origin"));
    }

    // ---------------------------------------------------------------- pull

    @Test
    void pullRunsOffTheEdtThenReloadsTheProject() throws Exception {
        doReturn(true).when(fx.rpc).hasRemoteRepository(PROJECT);
        Edt.run(() -> GitBaseAction.handlePullAction("origin", true, false, false));
        verify(hook, timeout(10_000)).refreshHistoryPanel();
        Edt.flush();
        assertThat(fx.dialogs).isEmpty();
        verify(fx.rpc).pull(PROJECT, USER, "origin", true, false, false);
        verify(fx.frame).updateProject();
        verify(hook).refreshBranchLabel();
        assertThat(fx.calls("getConflictingFiles")).isEqualTo(1);
    }

    /** A pull on a repository with no commit yet replaced the files: the folder backup it made is named. */
    @Test
    void aPullThatReplacedTheProjectsFilesNamesTheFolderBackup() throws Exception {
        doReturn(true).when(fx.rpc).hasRemoteRepository(PROJECT);
        String ref = "var/git-release/kept/" + PROJECT + "/20261229T060000Z";
        doReturn(List.of(), List.of(ref)).when(fx.rpc).projectBackups(PROJECT);
        Edt.run(() -> GitBaseAction.handlePullAction("origin", false, false, false));
        verify(hook, timeout(10_000)).refreshHistoryPanel();
        Edt.await("the backup named", () -> !fx.dialogsSaying(ref).isEmpty());
        verify(fx.rpc).pull(PROJECT, USER, "origin", false, false, false);
        assertThat(fx.dialogsSaying(ref)).hasSize(1);
        assertThat(fx.dialogsSaying(ref).get(0).message()).contains("A copy of the project folder as it was is kept on the gateway for 7 days at");
    }

    @Test
    void pullIsRefusedWhileTheDesignerHasUnsavedEdits() throws Exception {
        fx.unsaved(DesignerFixture.path("views/Unsaved"));
        Edt.run(() -> GitBaseAction.handlePullAction("origin", false, false, false));
        assertThat(fx.dialogsSaying("Pull reloads this project from the gateway")).hasSize(1);
        assertThat(fx.dialogsSaying("views/Unsaved")).hasSize(1);
        verify(fx.rpc, never()).pull(anyString(), anyString(), anyString(), anyBoolean(), anyBoolean(), anyBoolean());
        verify(fx.frame, never()).updateProject();
    }

    @Test
    void pullOffersAMergeLeftOpenInsteadOfPulling() throws Exception {
        doReturn(List.of("views/A/view.json")).when(fx.rpc).getConflictingFiles(PROJECT);
        fx.confirm.set(JOptionPane.NO_OPTION);
        Edt.run(() -> GitBaseAction.handlePullAction("origin", false, false, false));
        assertThat(fx.dialogsSaying("A merge from an earlier pull is still open, with 1 file(s)")).hasSize(1);
        assertThat(fx.dialogsSaying("no branch switched until it is finished or aborted")).hasSize(1);
        verify(fx.rpc, never()).pull(anyString(), anyString(), anyString(), anyBoolean(), anyBoolean(), anyBoolean());
    }

    @Test
    void pullRefusedWithAFileListShowsItWhole() throws Exception {
        doReturn(true).when(fx.rpc).hasRemoteRepository(PROJECT);
        doThrow(new Exception("Not pulled: these files have uncommitted changes:\nviews/A\nviews/B"))
                .when(fx.rpc).pull(anyString(), anyString(), anyString(), anyBoolean(), anyBoolean(), anyBoolean());
        Edt.run(() -> GitBaseAction.handlePullAction("origin", false, false, false));
        Edt.await("the warning", () -> !fx.dialogs.isEmpty());
        assertThat(fx.dialogs.get(0).method()).isEqualTo("showMessageDialog");
        assertThat(fx.dialogs.get(0).message()).endsWith("views/A\nviews/B");
        verify(fx.frame, never()).updateProject();
    }

    @Test
    void pullAfterTheRemoteBranchIsGoneSwitchesPullsAndOffersToDeleteTheOldBranch() throws Exception {
        doReturn(true).when(fx.rpc).hasRemoteRepository(PROJECT);
        doThrow(new Exception(PullText.GONE_PREFIX + "feature\torigin\tmain\tThe remote branch feature is gone."))
                .doReturn(true)
                .when(fx.rpc).pull(PROJECT, USER, "origin", false, false, false);
        doReturn(ds(new String[] {"name", "merged", "ahead"}, new Object[] {"feature", true, 0}))
                .when(fx.rpc).getLocalBranchInfo(PROJECT);
        doReturn("main").when(fx.rpc).getCurrentBranch(PROJECT);
        doReturn("").when(fx.rpc).deleteBranch(PROJECT, "feature", false);
        fx.option.set(0);
        fx.confirm.set(JOptionPane.YES_OPTION);

        Edt.run(() -> GitBaseAction.handlePullAction("origin", false, false, false));
        verify(fx.rpc, timeout(10_000)).deleteBranch(PROJECT, "feature", false);
        Edt.flush();

        InOrder order = inOrder(fx.tabs, hook, fx.rpc);
        order.verify(fx.tabs).close(fx.openTab, false);
        order.verify(hook).localSwitch(true);
        order.verify(fx.rpc).checkoutBranch(PROJECT, "main");
        order.verify(hook).localSwitch(false);
        order.verify(fx.rpc).pull(PROJECT, USER, "origin", false, false, false);
        assertThat(fx.calls("pull")).isEqualTo(2);
        assertThat(fx.dialogsSaying("Switch to main")).isEmpty();
        assertThat(fx.dialogsSaying("feature is merged into main")).hasSize(1);
    }

    @Test
    void pullAfterTheRemoteBranchIsGoneDoesNotOfferASwitchThePolicyRefuses() throws Exception {
        refuse("BRANCH_SWITCH\toff in deployment mode Prod");
        doReturn(true).when(fx.rpc).hasRemoteRepository(PROJECT);
        doThrow(new Exception(PullText.GONE_PREFIX + "feature\torigin\tmain\tThe remote branch feature is gone."))
                .when(fx.rpc).pull(PROJECT, USER, "origin", false, false, false);
        fx.option.set(0);
        Edt.run(() -> GitBaseAction.handlePullAction("origin", false, false, false));
        Edt.await("the warning", () -> !fx.dialogsSaying("off in deployment mode Prod").isEmpty());
        Edt.flush();
        verify(fx.rpc, never()).checkoutBranch(anyString(), anyString());
        verify(fx.tabs, never()).close(any(ResourcePath.class), anyBoolean());
    }

    // ---------------------------------------------------------------- switch

    @Test
    void checkoutClosesTabsSwitchesOffTheEdtAndReloads() throws Exception {
        Edt.run(() -> GitBaseAction.handleCheckoutAction("dev"));
        InOrder order = inOrder(fx.tabs, hook, fx.rpc, fx.frame);
        order.verify(fx.tabs).close(fx.openTab, false);
        order.verify(hook).localSwitch(true);
        order.verify(fx.rpc).checkoutBranch(PROJECT, "dev");
        order.verify(fx.frame).updateProject();
        order.verify(hook).localSwitch(false);
        verify(hook).refreshBranchLabel();
    }

    @Test
    void checkoutSaysWhenTheBranchsStashWasKeptUnapplied() throws Exception {
        doReturn("Not applied: kept in the stash as \"auto-stash: dev\" (abc1234).")
                .when(fx.rpc).checkoutBranch(PROJECT, "dev");
        Edt.run(() -> GitBaseAction.handleCheckoutAction("dev"));
        verify(fx.frame).updateProject();
        assertThat(fx.dialogsSaying("kept in the stash as \"auto-stash: dev\"")).hasSize(1);
        assertThat(fx.titles).containsExactly("Switch branch");
    }

    /** An older gateway module answers the switch with a boolean: the switch ran, the Designer needs a restart. */
    @Test
    void checkoutAnsweredInAnotherModuleVersionsTypeReloadsAndAsksForARestart() throws Exception {
        org.mockito.Mockito.doThrow(new ClassCastException(
                "class java.lang.Boolean cannot be cast to class java.lang.String"))
                .when(fx.rpc).checkoutBranch(PROJECT, "dev");
        Edt.run(() -> GitBaseAction.handleCheckoutAction("dev"));
        verify(fx.frame).updateProject();
        assertThat(fx.dialogs).containsExactly(new DesignerFixture.Shown("showMessageDialog",
                "The switch to dev was made on the gateway, but this Designer could not read the gateway's answer:\n"
                        + "the gateway runs a different version of the Git module than this Designer, which was"
                        + " open while the module was upgraded.\nRestart the Designer before using Git again."));
        assertThat(fx.titles).containsExactly("Switch branch");
        assertThat(fx.dialogsSaying("cannot be cast")).isEmpty();
    }

    @Test
    void checkoutThatAppliedItsStashShowsNoDialog() throws Exception {
        doReturn("").when(fx.rpc).checkoutBranch(PROJECT, "dev");
        Edt.run(() -> GitBaseAction.handleCheckoutAction("dev"));
        verify(fx.frame).updateProject();
        assertThat(fx.dialogs).isEmpty();
    }

    @Test
    void checkoutRefusedByPolicyKeepsTheTabsAndAsksNothing() throws Exception {
        refuse("BRANCH_SWITCH\toff in deployment mode Prod");
        Edt.run(() -> GitBaseAction.handleCheckoutAction("dev"));
        assertThat(fx.dialogs).containsExactly(new DesignerFixture.Shown("showMessageDialog",
                "Branch changes are off in deployment mode Prod."));
        assertThat(fx.titles).containsExactly("Switch branch");
        verify(fx.tabs, never()).close(any(ResourcePath.class), anyBoolean());
        assertThat(fx.rpcCalls).doesNotContain("checkoutBranch", "getConflictingFiles");
    }

    @Test
    void checkoutWithUnsavedEditsKeepsTheTabs() throws Exception {
        fx.unsaved(DesignerFixture.path("views/Unsaved"));
        Edt.run(() -> GitBaseAction.handleCheckoutAction("dev"));
        assertThat(fx.dialogsSaying("Switch reloads this project")).hasSize(1);
        assertThat(fx.titles).containsExactly("Switch");
        verify(fx.tabs, never()).close(any(ResourcePath.class), anyBoolean());
        verify(fx.rpc, never()).checkoutBranch(anyString(), anyString());
    }

    @Test
    void switchInTheCombinedLayoutAsksInTheSwitchWordsAndDeclinedDoesNothing() throws Exception {
        // The layout the status poll keeps, set on the hook as a poll would.
        java.lang.reflect.Field layout = DesignerHook.class.getDeclaredField("layout");
        layout.setAccessible(true);
        layout.set(hook, "combined");
        fx.confirm.set(JOptionPane.NO_OPTION);
        Edt.run(() -> GitBaseAction.handleCheckoutAction("dev"));
        assertThat(fx.dialogsSaying("Switch to dev?")).hasSize(1);
        assertThat(fx.dialogsSaying("Check out")).isEmpty();
        assertThat(fx.titles).containsExactly("Switch branch");
        verify(fx.rpc, never()).checkoutBranch(anyString(), anyString());
        verify(fx.tabs, never()).close(any(ResourcePath.class), anyBoolean());
    }

    @Test
    void failedCheckoutEndsTheLocalSwitchAndDoesNotReload() throws Exception {
        doThrow(new Exception("checkout conflict")).when(fx.rpc).checkoutBranch(PROJECT, "dev");
        Edt.run(() -> GitBaseAction.handleCheckoutAction("dev"));
        assertThat(fx.dialogsSaying("checkout conflict")).hasSize(1);
        verify(hook).localSwitch(true);
        verify(hook).localSwitch(false);
        verify(fx.frame, never()).updateProject();
    }

    @Test
    void checkoutCommitIsGoneFromTheDesignerAndTheRpc() {
        // It left the repository on no branch; nothing in the Designer or the RPC offers it now.
        java.util.function.Predicate<Class<?>> offersIt = c -> java.util.Arrays.stream(c.getDeclaredMethods())
                .anyMatch(m -> m.getName().equals("checkoutCommit") || m.getName().equals("handleCheckoutCommitAction")
                        || m.getName().equals("onCheckoutRequested") || m.getName().equals("setOnCheckoutRequested"));
        assertThat(offersIt).rejects(com.operametrix.ignition.git.GitScriptInterface.class, GitBaseAction.class,
                com.operametrix.ignition.git.CommitDetailPopup.class, com.operametrix.ignition.git.HistoryPanel.class);
    }

    // ---------------------------------------------------------------- branches

    @Test
    void createBranchCreatesThenChecksOut() throws Exception {
        Edt.run(() -> GitBaseAction.handleCreateBranchAction("feature"));
        InOrder order = inOrder(fx.rpc);
        order.verify(fx.rpc).createBranch(PROJECT, "feature");
        order.verify(fx.rpc).checkoutBranch(PROJECT, "feature");
    }

    @Test
    void failedCreateBranchDoesNotCheckOut() throws Exception {
        doThrow(new Exception("already exists")).when(fx.rpc).createBranch(PROJECT, "feature");
        Edt.run(() -> GitBaseAction.handleCreateBranchAction("feature"));
        assertThat(fx.dialogsSaying("already exists")).hasSize(1);
        verify(fx.rpc, never()).checkoutBranch(anyString(), anyString());
    }

    @Test
    void deleteOfAnUnmergedBranchWarnsWithTheCountThenForces() throws Exception {
        doReturn("unmerged|2|Branch has 2 unmerged commits").when(fx.rpc).deleteBranch(PROJECT, "old", false);
        doReturn("").when(fx.rpc).deleteBranch(PROJECT, "old", true);
        fx.option.set(0);
        Edt.run(() -> GitBaseAction.handleDeleteBranchAction("old"));
        assertThat(fx.dialogsSaying("has 2 commits not merged into the current branch")).hasSize(1);
        verify(fx.rpc).deleteBranch(PROJECT, "old", true);
    }

    @Test
    void deleteOfAnUnmergedBranchCancelledDoesNotForce() throws Exception {
        doReturn("unpushed|1|Branch has 1 unpushed commit").when(fx.rpc).deleteBranch(PROJECT, "old", false);
        fx.option.set(1);
        Edt.run(() -> GitBaseAction.handleDeleteBranchAction("old"));
        assertThat(fx.dialogsSaying("has 1 commit not on any remote")).hasSize(1);
        verify(fx.rpc, never()).deleteBranch(PROJECT, "old", true);
    }

    @Test
    void deleteOfAProtectedBranchIsOnlyReported() throws Exception {
        doReturn("protected|0|main is protected").when(fx.rpc).deleteBranch(PROJECT, "main", false);
        fx.option.set(0);
        Edt.run(() -> GitBaseAction.handleDeleteBranchAction("main"));
        assertThat(fx.dialogs).containsExactly(new DesignerFixture.Shown("showMessageDialog", "main is protected"));
        verify(fx.rpc, never()).deleteBranch(PROJECT, "main", true);
    }

    // ---------------------------------------------------------------- fetch, revert

    @Test
    void fetchRunsOffTheEdt() throws Exception {
        doReturn(true).when(fx.rpc).hasRemoteRepository(PROJECT);
        Edt.run(() -> GitBaseAction.handleFetchAction("upstream"));
        verify(hook, timeout(10_000)).refreshHistoryPanel();
        verify(fx.rpc).fetch(PROJECT, USER, "upstream");
        assertThat(fx.dialogs).isEmpty();
    }

    @Test
    void fetchWithNoRemoteSaysSo() throws Exception {
        Edt.run(() -> GitBaseAction.handleFetchAction("origin"));
        Edt.await("the warning", () -> !fx.dialogsSaying("Add a remote before fetching").isEmpty());
        verify(fx.rpc, never()).fetch(anyString(), anyString(), anyString());
    }

    @Test
    void revertAsksThenRevertsOffTheEdtAndReloads() throws Exception {
        fx.confirm.set(JOptionPane.YES_OPTION);
        Edt.run(() -> GitBaseAction.handleRevertCommitAction("abcfull", "abc", "bad change"));
        verify(fx.rpc).revertCommit(PROJECT, USER, "abcfull");
        verify(fx.frame).updateProject();
        verify(hook).refreshHistoryPanel();
    }

    @Test
    void failedRevertDoesNotReload() throws Exception {
        fx.confirm.set(JOptionPane.YES_OPTION);
        doThrow(new Exception("revert conflict")).when(fx.rpc).revertCommit(PROJECT, USER, "abcfull");
        Edt.run(() -> GitBaseAction.handleRevertCommitAction("abcfull", "abc", "bad change"));
        assertThat(fx.dialogsSaying("revert conflict")).hasSize(1);
        verify(fx.frame, never()).updateProject();
    }

    // ---------------------------------------------------------------- reload and errors

    @Test
    void reloadDropsOnlyTheNamedEdits() throws Exception {
        ResourcePath a = DesignerFixture.path("views/A");
        ResourcePath b = DesignerFixture.path("views/B");
        fx.unsaved(a);
        fx.unsaved(b);
        Edt.run(() -> GitBaseAction.pullProjectFromGateway(java.util.Set.of(a.toString())));
        verify(fx.project).discardChanges(a);
        verify(fx.project, never()).discardChanges(b);
        verify(fx.frame).updateProject();
    }

    @Test
    void layoutRefusalIsShownWrappedInsteadOfCut() throws Exception {
        String refusal = "Using an existing repository is refused: " + "the data directory already holds one ".repeat(8);
        Edt.run(() -> GitBaseAction.showPlainError(new Exception(refusal)));
        assertThat(fx.dialogs).hasSize(1);
        assertThat(fx.dialogs.get(0).message().split("\n")).allSatisfy(line -> assertThat(line.length()).isLessThanOrEqualTo(90));
        assertThat(fx.dialogs.get(0).message().replace('\n', ' ')).isEqualTo(refusal.trim());
    }

    @Test
    void unsavedChangesCountsAnEditStillInAnOpenTab() throws Exception {
        org.mockito.Mockito.doAnswer(inv -> {
            fx.unsaved(DesignerFixture.path("views/InTab"));
            return null;
        }).when(fx.tabs).commitAll();
        assertThat(Edt.call(GitBaseAction::unsavedChanges)).containsExactly(DesignerFixture.path("views/InTab"));
    }
}

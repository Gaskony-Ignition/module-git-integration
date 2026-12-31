package com.operametrix.ignition.git.managers;

import com.operametrix.ignition.git.actions.GitBaseAction;
import com.operametrix.ignition.git.BranchPopup;
import com.operametrix.ignition.git.CommitDetailPopup;
import com.operametrix.ignition.git.CreateBranchPopup;
import com.operametrix.ignition.git.UserCredentialsPopup;
import com.operametrix.ignition.git.DesignerHook;
import com.operametrix.ignition.git.DiffViewerPopup;
import com.operametrix.ignition.git.InitProgressDialog;
import com.operametrix.ignition.git.InitRepoPopup;
import com.operametrix.ignition.git.PullPopup;
import com.operametrix.ignition.git.PushPopup;
import com.operametrix.ignition.git.FetchPopup;
import com.operametrix.ignition.git.RemotesPopup;
import com.operametrix.ignition.git.CommitPanel;
import com.operametrix.ignition.git.HistoryPanel;
import com.operametrix.ignition.git.MergeConflictPopup;
import com.inductiveautomation.ignition.client.util.gui.ErrorUtil;
import com.inductiveautomation.ignition.common.Dataset;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.util.ArrayList;
import java.util.List;

import static com.operametrix.ignition.git.DesignerHook.context;
import static com.operametrix.ignition.git.DesignerHook.rpc;
import static com.operametrix.ignition.git.actions.GitBaseAction.handleCheckoutAction;
import static com.operametrix.ignition.git.actions.GitBaseAction.handleCommitAction;
import static com.operametrix.ignition.git.actions.GitBaseAction.handleCreateBranchAction;
import static com.operametrix.ignition.git.actions.GitBaseAction.handleDeleteBranchAction;
import static com.operametrix.ignition.git.actions.GitBaseAction.handleFetchAction;
import static com.operametrix.ignition.git.actions.GitBaseAction.handlePullAction;
import static com.operametrix.ignition.git.actions.GitBaseAction.handlePushAction;
import static com.operametrix.ignition.git.actions.GitBaseAction.handleRevertCommitAction;
import static com.operametrix.ignition.git.actions.GitBaseAction.offEdt;
import static com.operametrix.ignition.git.actions.GitBaseAction.pullProjectFromGateway;
public class GitActionManager {

    static PullPopup pullPopup;
    static PushPopup pushPopup;
    static FetchPopup fetchPopup;
    static BranchPopup branchPopup;
    static UserCredentialsPopup userCredentialsPopup;
    static InitRepoPopup initRepoPopup;
    static RemotesPopup remotesPopup;
    private static final Logger logger = LoggerFactory.getLogger(GitActionManager.class);



    /**
     * Run a gateway-state snapshot operation on a background thread with a modal
     * progress dialog, then refresh the Commit panel so the resulting file changes
     * become visible for review and per-file commit selection.
     */
    private static void runSnapshot(String label, SnapshotCall call) {
        InitProgressDialog progress = new InitProgressDialog(context.getFrame(),
                "Snapshotting " + label);
        new SwingWorker<Void, Void>() {
            @Override
            protected Void doInBackground() throws Exception {
                progress.setStatus("Writing " + label + " to project files...");
                call.run();
                return null;
            }

            @Override
            protected void done() {
                progress.complete();
                try {
                    get();
                    // A theme snapshot rewrites a project resource (session props). An empty set
                    // drops none of the user's unsaved edits: the snapshot did not refuse on them.
                    pullProjectFromGateway(java.util.Set.of());
                    if (DesignerHook.instance != null) {
                        DesignerHook.instance.refreshCommitPanel();
                    }
                } catch (Exception e) {
                    Throwable cause = e.getCause() != null ? e.getCause() : e;
                    logger.error("Error snapshotting " + label, cause);
                    String detail = cause.getMessage() != null
                            ? cause.getMessage() : cause.getClass().getSimpleName();
                    ErrorUtil.showError("Failed to snapshot " + label + ": " + detail, cause);
                }
            }
        }.execute();
        progress.setVisible(true);
    }

    @FunctionalInterface
    private interface SnapshotCall {
        void run() throws Exception;
    }

    public static void showPullPopup(String projectName, String userName) {
        List<String> remoteNames = getRemoteNames(projectName);

        if (pullPopup != null) {
            pullPopup.setRemotes(remoteNames);
            pullPopup.resetCheckboxes();
            pullPopup.setVisible(true);
            pullPopup.toFront();
        } else {
            pullPopup = new PullPopup(context.getFrame()) {
                @Override
                public void onPullAction(String remoteName, boolean importTags, boolean importTheme, boolean importImages) {
                    handlePullAction(remoteName, importTags, importTheme, importImages);
                    resetCheckboxes();
                }
            };
            pullPopup.setRemotes(remoteNames);
        }
    }

    public static void showPushPopup(String projectName, String userName) {
        // No remote lists as "origin" alone, and the action says so from its worker.
        List<String> remoteNames = getRemoteNames(projectName);

        // Single remote: skip popup, push immediately
        if (remoteNames.size() <= 1) {
            String remote = remoteNames.isEmpty() ? "origin" : remoteNames.get(0);
            handlePushAction(remote);
            return;
        }

        // Multiple remotes: show popup
        if (pushPopup != null) {
            pushPopup.setRemotes(remoteNames);
            pushPopup.setVisible(true);
            pushPopup.toFront();
        } else {
            pushPopup = new PushPopup(context.getFrame()) {
                @Override
                public void onPush(String remoteName) {
                    handlePushAction(remoteName);
                }
            };
            pushPopup.setRemotes(remoteNames);
        }
    }

    private static List<String> getRemoteNames(String projectName) {
        List<String> remoteNames = new ArrayList<>();
        try {
            Dataset remotes = offEdt("Reading remotes", () -> rpc.listRemotes(projectName));
            for (int i = 0; i < remotes.getRowCount(); i++) {
                remoteNames.add((String) remotes.getValueAt(i, "name"));
            }
        } catch (Exception e) {
            logger.error("Error listing remotes", e);
        }
        if (remoteNames.isEmpty()) {
            remoteNames.add("origin");
        }
        return remoteNames;
    }

    public static void showFetchAction(String projectName, String userName) {
        // No remote lists as "origin" alone, and the action says so from its worker.
        List<String> remoteNames = getRemoteNames(projectName);

        // Single remote: skip popup, fetch immediately
        if (remoteNames.size() <= 1) {
            String remote = remoteNames.isEmpty() ? "origin" : remoteNames.get(0);
            handleFetchAction(remote);
            return;
        }

        // Multiple remotes: show popup
        if (fetchPopup != null) {
            fetchPopup.setRemotes(remoteNames);
            fetchPopup.setVisible(true);
            fetchPopup.toFront();
        } else {
            fetchPopup = new FetchPopup(context.getFrame()) {
                @Override
                public void onFetch(String remoteName) {
                    handleFetchAction(remoteName);
                }
            };
            fetchPopup.setRemotes(remoteNames);
        }
    }

    /** The current branch, local rows and remote branches, read in one trip off the EDT. */
    @SuppressWarnings("unchecked")
    private static Object[] readBranches(String projectName) throws Exception {
        return offEdt("Reading branches", () -> new Object[] {
                rpc.getCurrentBranch(projectName),
                BranchPopup.rows(rpc.getLocalBranchInfo(projectName)),
                rpc.getRemoteBranches(projectName)});
    }

    @SuppressWarnings("unchecked")
    public static void showBranchPopup(String projectName, String userName) {
        try {
            Object[] read = readBranches(projectName);
            String currentBranch = (String) read[0];
            List<BranchPopup.Row> localBranches = (List<BranchPopup.Row>) read[1];
            List<String> remoteBranches = (List<String>) read[2];

            if (branchPopup != null) {
                branchPopup.setData(currentBranch, localBranches, remoteBranches);
                branchPopup.setGatewayWide(gatewayWide());
                branchPopup.setVisible(true);
                branchPopup.toFront();
            } else {
                branchPopup = new BranchPopup(currentBranch, localBranches, remoteBranches, context.getFrame()) {
                    @Override
                    public void onCheckoutBranch(String branchName) {
                        handleCheckoutAction(branchName);
                        onRefresh();
                    }

                    @Override
                    public void onCreateBranchRequested() {
                        BranchPopup branchPopupRef = this;
                        new CreateBranchPopup(context.getFrame()) {
                            @Override
                            public void onCreateBranch(String branchName) {
                                handleCreateBranchAction(branchName);
                                branchPopupRef.onRefresh();
                            }
                        };
                    }

                    @Override
                    public void onDeleteBranch(String branchName) {
                        handleDeleteBranchAction(branchName);
                        onRefresh();
                    }

                    @Override
                    public void onRefresh() {
                        try {
                            Object[] read = readBranches(projectName);
                            setData((String) read[0], (List<BranchPopup.Row>) read[1], (List<String>) read[2]);
                        } catch (Exception ex) {
                            logger.error("Error refreshing branch data", ex);
                        }
                    }

                    @Override
                    public void onCleanupRequested() {
                        BranchPopup popup = this;
                        InitProgressDialog progress = new InitProgressDialog(context.getFrame(), "Fetching");
                        new SwingWorker<Void, Void>() {
                            @Override
                            protected Void doInBackground() throws Exception {
                                fetchAllRemotes(projectName, userName, progress);
                                return null;
                            }

                            @Override
                            protected void done() {
                                progress.complete();
                                try {
                                    get();
                                    popup.onRefresh();
                                    List<BranchPopup.Row> candidates = new ArrayList<>();
                                    for (BranchPopup.Row r : popup.localRows()) {
                                        if (r.protectedReason() == null && (r.gone() || r.merged())) {
                                            candidates.add(r);
                                        }
                                    }
                                    if (candidates.isEmpty()) {
                                        JOptionPane.showMessageDialog(popup,
                                                "Nothing to clean up: no local branch is gone from the remote or merged.",
                                                "Clean Up Branches", JOptionPane.INFORMATION_MESSAGE);
                                        return;
                                    }
                                    List<String> picked = popup.promptCleanup(candidates);
                                    if (picked.isEmpty()) {
                                        return;
                                    }
                                    Dataset result = offEdt("Deleting branches",
                                            () -> rpc.cleanupBranches(projectName, picked));
                                    StringBuilder sb = new StringBuilder();
                                    int deleted = 0;
                                    for (int i = 0; i < result.getRowCount(); i++) {
                                        if (Boolean.TRUE.equals(result.getValueAt(i, "ok"))) {
                                            deleted++;
                                        } else {
                                            sb.append("\n  ").append(result.getValueAt(i, "reason"));
                                        }
                                    }
                                    String summary = "Deleted " + deleted + " of " + picked.size() + " branch"
                                            + (picked.size() == 1 ? "" : "es") + ".";
                                    if (sb.length() > 0) {
                                        summary += "\n\nNot deleted:" + sb;
                                    }
                                    JOptionPane.showMessageDialog(popup, summary, "Clean Up Branches",
                                            sb.length() > 0 ? JOptionPane.WARNING_MESSAGE : JOptionPane.INFORMATION_MESSAGE);
                                    popup.onRefresh();
                                } catch (Exception ex) {
                                    Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                                    logger.error("Error cleaning up branches", cause);
                                    ErrorUtil.showError(cause);
                                }
                            }
                        }.execute();
                        progress.setVisible(true);
                    }

                    @Override
                    public void onRefreshFromRemote() {
                        BranchPopup popup = this;
                        InitProgressDialog progress = new InitProgressDialog(context.getFrame(), "Refreshing Branches");
                        new SwingWorker<Void, Void>() {
                            @Override
                            protected Void doInBackground() throws Exception {
                                fetchAllRemotes(projectName, userName, progress);
                                return null;
                            }

                            @Override
                            protected void done() {
                                progress.complete();
                                try {
                                    get();
                                    Object[] read = readBranches(projectName);
                                    popup.setData((String) read[0], (List<BranchPopup.Row>) read[1],
                                            (List<String>) read[2]);
                                    if (DesignerHook.instance != null) {
                                        DesignerHook.instance.refreshHistoryPanel();
                                    }
                                } catch (Exception ex) {
                                    Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                                    logger.error("Error refreshing branch data", cause);
                                }
                            }
                        }.execute();
                        progress.setVisible(true);
                    }
                };
                branchPopup.setGatewayWide(gatewayWide());
            }
        } catch (Exception e) {
            logger.error("Error showing branch popup", e);
        }
    }

    private static void fetchAllRemotes(String projectName, String userName, InitProgressDialog progress)
            throws Exception {
        if (!rpc.hasRemoteRepository(projectName)) {
            return;
        }
        Dataset remotes = rpc.listRemotes(projectName);
        for (int i = 0; i < remotes.getRowCount(); i++) {
            String remoteName = (String) remotes.getValueAt(i, "name");
            progress.setStatus("Fetching from " + remoteName + "...");
            try {
                rpc.fetch(projectName, userName, remoteName);
            } catch (Exception fetchEx) {
                logger.warn("Fetch from '" + remoteName + "' failed; continuing with local refresh", fetchEx);
            }
        }
    }

    public static void showCredentialsPopup(String projectName, String userName) {
        try {
            if (userCredentialsPopup != null) {
                refreshUserCredentialsPopup(userName);
                userCredentialsPopup.setVisible(true);
                userCredentialsPopup.toFront();
            } else {
                userCredentialsPopup = new UserCredentialsPopup(context.getFrame()) {
                    @Override
                    public void onSaveSshKey(String keyName, String sshKey) {
                        boolean success = callOffEdt("Saving credentials", () -> rpc.saveUserSshKey(userName, keyName, sshKey));
                        if (success) {
                            refreshUserCredentialsPopup(userName);
                        } else {
                            JOptionPane.showMessageDialog(userCredentialsPopup,
                                    "Failed to save SSH key.", "Error", JOptionPane.ERROR_MESSAGE);
                        }
                    }

                    @Override
                    public void onDeleteSshKey(long keyId) {
                        boolean success = callOffEdt("Saving credentials", () -> rpc.deleteUserSshKey(userName, keyId));
                        if (success) {
                            refreshUserCredentialsPopup(userName);
                        } else {
                            JOptionPane.showMessageDialog(userCredentialsPopup,
                                    "Failed to delete SSH key.", "Error", JOptionPane.ERROR_MESSAGE);
                        }
                    }

                    @Override
                    public void onSaveHttpsCredential(String hostPattern, String credUserName, String password) {
                        boolean success;
                        try {
                            success = offEdt("Saving credentials",
                                    () -> rpc.saveUserHttpsCredential(userName, hostPattern, credUserName, password));
                        } catch (Exception e) {
                            // The gateway refuses a host it cannot match (no host, a URL) with a
                            // message that says what to enter; uncaught it was lost on the EDT.
                            Throwable cause = e;
                            while (cause.getCause() != null) {
                                cause = cause.getCause();
                            }
                            JOptionPane.showMessageDialog(userCredentialsPopup, cause.getMessage(),
                                    "HTTPS credential", JOptionPane.WARNING_MESSAGE);
                            return;
                        }
                        if (success) {
                            refreshUserCredentialsPopup(userName);
                        } else {
                            JOptionPane.showMessageDialog(userCredentialsPopup,
                                    "Failed to save HTTPS credential.", "Error", JOptionPane.ERROR_MESSAGE);
                        }
                    }

                    @Override
                    public void onDeleteHttpsCredential(long credentialId) {
                        boolean success = callOffEdt("Saving credentials", () -> rpc.deleteUserHttpsCredential(userName, credentialId));
                        if (success) {
                            refreshUserCredentialsPopup(userName);
                        } else {
                            JOptionPane.showMessageDialog(userCredentialsPopup,
                                    "Failed to delete HTTPS credential.", "Error", JOptionPane.ERROR_MESSAGE);
                        }
                    }
                };
                refreshUserCredentialsPopup(userName);
            }
        } catch (Exception e) {
            logger.error("Error showing user credentials popup", e);
        }
    }

    private static void refreshUserCredentialsPopup(String userName) {
        if (userCredentialsPopup == null) {
            return;
        }
        Dataset[] creds = readCredentials(userName);
        if (creds[0] == null && creds[1] == null) {
            // The read failed (and said so): keep the list on screen rather than blank it.
            return;
        }
        userCredentialsPopup.setSshKeyData(creds[0]);
        userCredentialsPopup.setHttpsCredentialData(creds[1]);
    }

    /** The user's SSH keys and HTTPS credentials, read off the EDT; empty when the gateway fails. */
    private static Dataset[] readCredentials(String userName) {
        try {
            return offEdt("Reading credentials", () -> new Dataset[] {
                    rpc.listUserSshKeys(userName), rpc.listUserHttpsCredentials(userName)});
        } catch (Exception e) {
            // Shown: an empty list with no word why reads as "you have no credentials".
            logger.error("Error reading credentials", e);
            ErrorUtil.showError("Could not read your credentials: " + e.getMessage(), e);
            return new Dataset[] {null, null};
        }
    }

    /** A credential save or delete, off the EDT; false when it failed or threw. */
    private static boolean callOffEdt(String title, java.util.concurrent.Callable<Boolean> call) {
        try {
            return offEdt(title, call);
        } catch (Exception e) {
            logger.error(title + " failed", e);
            return false;
        }
    }

    /**
     * Add a one-shot WindowListener to the UserCredentialsPopup that runs the given
     * callback when the popup is closed, then removes itself.
     */
    private static void addCredentialsCloseListener(String userName, Runnable onClose) {
        if (userCredentialsPopup == null) {
            return;
        }
        userCredentialsPopup.addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosed(WindowEvent e) {
                onClose.run();
                userCredentialsPopup.removeWindowListener(this);
            }
        });
    }

    /** The gateway's layout changed under an open Designer: open popups follow it. */
    public static void onLayoutChanged(boolean combined) {
        if (branchPopup != null) {
            branchPopup.setGatewayWide(combined);
        }
        if (remotesPopup != null) {
            // Editable in Separate, a read-only message in Combined: the next open builds the right one.
            remotesPopup.dispose();
            remotesPopup = null;
        }
    }

    /** Combined layout: one repository for the gateway, so branches and remotes are gateway-wide. */
    public static boolean gatewayWide() {
        // The layout the status poll keeps (every 10 s), so this is safe on the EDT.
        return DesignerHook.combinedLayout();
    }

    public static void showRemotesPopup(String projectName, String userName) {
        if (gatewayWide()) {
            // Read-only: the remote and its credential belong to the gateway repository.
            StringBuilder text = new StringBuilder("This gateway keeps every project and its config in one"
                    + " repository, with one remote.\nIt is set on the gateway's Versioning page"
                    + " (Platform > System > Versioning > Configure versioning).\n");
            try {
                Dataset remotes = offEdt("Reading remotes", () -> rpc.listRemotes(projectName));
                for (int i = 0; i < remotes.getRowCount(); i++) {
                    text.append("\n").append(remotes.getValueAt(i, "name")).append("   ")
                            .append(remotes.getValueAt(i, "url"));
                }
                if (remotes.getRowCount() == 0) {
                    text.append("\nNo remote is set yet.");
                }
            } catch (Exception e) {
                logger.error("Error listing remotes", e);
            }
            JOptionPane.showMessageDialog(context.getFrame(), text.toString(), "Remotes",
                    JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        try {
            Dataset remotes = offEdt("Reading remotes", () -> rpc.listRemotes(projectName));
            Dataset[] creds = readCredentials(userName);
            Dataset sshKeys = creds[0];
            Dataset httpsCreds = creds[1];

            if (remotesPopup != null) {
                remotesPopup.setSavedCredentials(sshKeys, httpsCreds);
                remotesPopup.setData(remotes);
                remotesPopup.setVisible(true);
                remotesPopup.toFront();
            } else {
                remotesPopup = new RemotesPopup(context.getFrame()) {
                    @Override
                    public boolean onAddRemote(String name, String url) {
                        try {
                            offEdt("Adding " + name, () -> rpc.addRemote(projectName, name, url, userName));
                            onRefresh();
                            return true;
                        } catch (Exception e) {
                            logger.error("Error adding remote", e);
                            ErrorUtil.showError("Failed to add remote: " + e.getMessage(), e);
                            return false;
                        }
                    }

                    @Override
                    public boolean onEditRemote(String name, String newUrl) {
                        try {
                            offEdt("Updating " + name, () -> rpc.setRemoteUrl(projectName, name, newUrl, userName));
                            onRefresh();
                            return true;
                        } catch (Exception e) {
                            logger.error("Error updating remote", e);
                            ErrorUtil.showError("Failed to update remote: " + e.getMessage(), e);
                            return false;
                        }
                    }

                    @Override
                    public void onRemoveRemote(String name) {
                        try {
                            offEdt("Removing " + name, () -> rpc.removeRemote(projectName, name, userName));
                            onRefresh();
                        } catch (Exception e) {
                            logger.error("Error removing remote", e);
                            ErrorUtil.showError("Failed to remove remote: " + e.getMessage(), e);
                        }
                    }

                    @Override
                    public void onRefresh() {
                        try {
                            Dataset freshRemotes = offEdt("Reading remotes", () -> rpc.listRemotes(projectName));
                            Dataset[] fresh = readCredentials(userName);
                            setSavedCredentials(fresh[0], fresh[1]);
                            setData(freshRemotes);
                        } catch (Exception e) {
                            // Shown, or the dialog keeps an out-of-date list with no word why.
                            logger.error("Error refreshing remotes", e);
                            ErrorUtil.showError("Could not reload the remotes: " + e.getMessage(), e);
                        }
                    }

                    @Override
                    public void onSavedCredentialSelected(String remoteName, long sshKeyId, long httpsCredentialId) {
                        try {
                            offEdt("Saving the credential", () -> rpc.setRemoteCredentialRef(
                                    projectName, remoteName, userName, sshKeyId, httpsCredentialId));
                        } catch (Exception e) {
                            logger.error("Error setting credential reference", e);
                            ErrorUtil.showError("Failed to associate credential: " + e.getMessage(), e);
                        }
                    }

                    @Override
                    public long getSavedCredentialId(String remoteName, boolean isHttps) {
                        try {
                            Dataset ref = offEdt("Reading the credential",
                                    () -> rpc.getRemoteCredentialRef(projectName, remoteName, userName));
                            if (ref == null || ref.getRowCount() == 0) {
                                return 0;
                            }
                            String col = isHttps ? "httpsCredentialId" : "sshKeyId";
                            Object val = ref.getValueAt(0, col);
                            return val instanceof Number ? ((Number) val).longValue() : 0;
                        } catch (Exception e) {
                            logger.error("Error getting remote credential reference", e);
                            return 0;
                        }
                    }

                    @Override
                    public void onConfigureCredentials() {
                        showCredentialsPopup(projectName, userName);
                        addCredentialsCloseListener(userName, () -> {
                            Dataset[] fresh = readCredentials(userName);
                            if (remotesPopup != null) {
                                remotesPopup.setSavedCredentials(fresh[0], fresh[1]);
                                remotesPopup.refreshCredentialDropdown();
                            }
                        });
                    }
                };
                remotesPopup.setSavedCredentials(sshKeys, httpsCreds);
                remotesPopup.setData(remotes);
            }
        } catch (Exception e) {
            logger.error("Error showing remotes popup", e);
        }
    }

    /** Said before a link to a remote, which replaces the project's files when the remote has commits. */
    static final String LINK_WARNING = "If this remote already has commits, this project's files are replaced by"
            + " the remote's:\nevery resource the project has now, saved or not committed, is overwritten or"
            + " removed.\nBefore that, every time, a copy of the project folder is kept on the gateway in"
            + " var/git-release/kept/<project>/<time>, for 7 days.\n\n"
            + "Link the project to this remote?";

    /**
     * The wizard's link to a remote: warns first that the project's files are replaced when the
     * remote has commits, then links off the EDT, loads the project from the gateway and names the
     * folder backup the gateway kept them in. {@code onLinked} closes the wizard;
     * {@code onCancelled} gives it back after a cancel or a failure.
     */
    static void linkToRemote(String projectName, String userName, String repoUri, long sshKeyId,
                             long httpsCredentialId, Runnable onLinked, Runnable onCancelled) {
        if (JOptionPane.showConfirmDialog(context.getFrame(), LINK_WARNING, "Link to a remote",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) {
            onCancelled.run();
            return;
        }
        InitProgressDialog progress = new InitProgressDialog(context.getFrame(), "Cloning Repository");
        new SwingWorker<String, Void>() {
            @Override
            protected String doInBackground() throws Exception {
                progress.setStatus("Connecting to remote and cloning repository...");
                List<String> before = backupsQuietly(projectName);
                rpc.initializeProject(projectName, repoUri, userName, sshKeyId, httpsCredentialId);
                return newBackup(before, backupsQuietly(projectName));
            }

            @Override
            protected void done() {
                String backup;
                try {
                    backup = get();
                } catch (Exception e) {
                    progress.complete();
                    Throwable cause = e.getCause() != null ? e.getCause() : e;
                    logger.error("Error initializing repository", cause);
                    ErrorUtil.showError("Failed to initialize repository: " + cause.getMessage(), cause);
                    onCancelled.run();
                    return;
                }
                progress.setStatus("Syncing project to Designer...");
                pullProjectFromGateway();
                progress.setStatus("Complete");
                progress.complete();
                onLinked.run();
                if (DesignerHook.instance != null) {
                    DesignerHook.instance.reinitializeAfterSetup();
                }
                showBackup(backup);
            }
        }.execute();
        progress.setVisible(true);
    }

    /** The project's folder backups, or none when the gateway cannot say (an older module, say). */
    public static List<String> backupsQuietly(String projectName) {
        try {
            List<String> b = rpc.projectBackups(projectName);
            return b == null ? List.of() : b;
        } catch (Exception e) {
            logger.debug("Could not read the project's folder backups", e);
            return List.of();
        }
    }

    /** The newest backup in {@code after} that was not in {@code before}, else null. */
    public static String newBackup(List<String> before, List<String> after) {
        for (String b : after) {
            if (!before.contains(b)) {
                return b;
            }
        }
        return null;
    }

    /** Names the folder backup the project's own files were kept in when the remote's replaced them. */
    public static void showBackup(String backup) {
        if (backup == null) {
            return;
        }
        JOptionPane.showMessageDialog(context.getFrame(), "The project now has the remote's files. A copy of"
                        + " the project folder as it was is kept on the gateway for 7 days at\n" + backup,
                "Project files replaced", JOptionPane.INFORMATION_MESSAGE);
    }

    public static void showInitRepoPopup(String projectName, String userName) {
        if (initRepoPopup != null) {
            // Credentials may have been added or removed since the wizard was last open.
            Dataset[] creds = readCredentials(userName);
            initRepoPopup.setSavedCredentials(creds[0], creds[1]);
            initRepoPopup.refreshCredentialDropdown();
            initRepoPopup.setVisible(true);
            initRepoPopup.toFront();
        } else {
            Dataset[] creds = readCredentials(userName);
            Dataset sshKeys = creds[0];
            Dataset httpsCreds = creds[1];

            initRepoPopup = new InitRepoPopup(context.getFrame()) {
                @Override
                public void onInitialize(String repoUri, long sshKeyId, long httpsCredentialId) {
                    setEnabled(false);
                    linkToRemote(projectName, userName, repoUri, sshKeyId, httpsCredentialId, () -> {
                        dispose();
                        initRepoPopup = null;
                    }, () -> setEnabled(true));
                }

                @Override
                public void onLocalInitialize() {
                    setEnabled(false);
                    InitProgressDialog progress = new InitProgressDialog(context.getFrame(), "Initializing Repository");
                    new SwingWorker<Void, Void>() {
                        @Override
                        protected Void doInBackground() throws Exception {
                            progress.setStatus("Creating local repository...");
                            rpc.initializeLocalProject(projectName, userName);
                            return null;
                        }

                        @Override
                        protected void done() {
                            try {
                                get();
                                progress.setStatus("Complete");
                                progress.complete();
                                dispose();
                                initRepoPopup = null;
                                DesignerHook.instance.reinitializeAfterSetup();
                            } catch (Exception e) {
                                progress.complete();
                                Throwable cause = e.getCause() != null ? e.getCause() : e;
                                logger.error("Error initializing local repository", cause);
                                ErrorUtil.showError("Failed to initialize local repository: " + cause.getMessage(), cause);
                                setEnabled(true);
                            }
                        }
                    }.execute();
                    progress.setVisible(true);
                }

                @Override
                public void onConfigureCredentials() {
                    showCredentialsPopup(projectName, userName);
                    addCredentialsCloseListener(userName, () -> {
                        Dataset[] fresh = readCredentials(userName);
                        if (initRepoPopup != null) {
                            initRepoPopup.setSavedCredentials(fresh[0], fresh[1]);
                            initRepoPopup.refreshCredentialDropdown();
                        }
                    });
                }
            };
            initRepoPopup.setSavedCredentials(sshKeys, httpsCreds);
        }
    }

    public static void showDiffViewer(String projectName, String resource, String type) {
        try {
            List<String> diff = offEdt("Reading the diff", () -> rpc.getResourceDiff(projectName, resource));
            String oldContent = diff.get(0);
            String newContent = diff.get(1);
            new DiffViewerPopup(resource, oldContent, newContent, context.getFrame());
        } catch (Exception e) {
            logger.error("Error showing diff viewer", e);
            JOptionPane.showMessageDialog(context.getFrame(),
                    "Failed to load diff: " + e.getMessage(),
                    "Error", JOptionPane.ERROR_MESSAGE);
        }
    }

    public static void showCommitDetailPopup(String projectName, String fullHash, String shortHash,
                                               String message, String author, String date) {
        try {
            List<String> files = offEdt("Reading the commit", () -> rpc.getCommitFiles(projectName, fullHash));
            new CommitDetailPopup(fullHash, shortHash, message, author, date, files, context.getFrame()) {
                @Override
                public void onFileDiffRequested(String commitHash, String filePath, String changeType) {
                    showCommitFileDiff(projectName, commitHash, filePath, shortHash);
                }

                @Override
                public void onRevertRequested(String commitHash, String shortHash, String message) {
                    handleRevertCommitAction(commitHash, shortHash, message);
                }
            };
        } catch (Exception e) {
            logger.error("Error showing commit detail popup", e);
            JOptionPane.showMessageDialog(context.getFrame(),
                    "Failed to load commit details: " + e.getMessage(),
                    "Error", JOptionPane.ERROR_MESSAGE);
        }
    }

    public static void showCommitFileDiff(String projectName, String commitHash, String filePath, String shortHash) {
        try {
            List<String> diff = offEdt("Reading the diff",
                    () -> rpc.getCommitFileDiff(projectName, commitHash, filePath));
            String oldContent = diff.get(0);
            String newContent = diff.get(1);
            new DiffViewerPopup(filePath + " @ " + shortHash, oldContent, newContent, context.getFrame());
        } catch (Exception e) {
            logger.error("Error showing commit file diff", e);
            JOptionPane.showMessageDialog(context.getFrame(),
                    "Failed to load diff: " + e.getMessage(),
                    "Error", JOptionPane.ERROR_MESSAGE);
        }
    }

    /**
     * Take ours or Take theirs for every file the dialog lists, the ones already resolved the other
     * way too: the dialog then shows that side on every row.
     */
    static void takeForAll(String projectName, List<String> files, String stage) {
        for (String filePath : files) {
            rpc.resolveConflict(projectName, filePath, stage);
        }
    }

    public static void showMergeConflictPopup(String projectName, String userName,
                                                List<String> conflictingFiles) {
        new MergeConflictPopup(conflictingFiles, context.getFrame()) {
            @Override
            public void onResolveConflict(String filePath, String stage) {
                new Thread(() -> {
                    try {
                        rpc.resolveConflict(projectName, filePath, stage);
                        SwingUtilities.invokeLater(() -> markResolved(filePath, stage));
                    } catch (Exception e) {
                        logger.error("Error resolving conflict for " + filePath, e);
                        SwingUtilities.invokeLater(() ->
                                JOptionPane.showMessageDialog(this,
                                        "Failed to resolve conflict: " + e.getMessage(),
                                        "Error", JOptionPane.ERROR_MESSAGE));
                    }
                }).start();
            }

            @Override
            public void onResolveAllConflicts(String stage) {
                new Thread(() -> {
                    try {
                        takeForAll(projectName, conflictingFiles, stage);
                        SwingUtilities.invokeLater(() -> markAllResolved(stage));
                    } catch (Exception e) {
                        logger.error("Error resolving all conflicts", e);
                        SwingUtilities.invokeLater(() ->
                                JOptionPane.showMessageDialog(this,
                                        "Failed to resolve conflicts: " + e.getMessage(),
                                        "Error", JOptionPane.ERROR_MESSAGE));
                    }
                }).start();
            }

            @Override
            public void onAbortMerge() {
                int confirm = JOptionPane.showConfirmDialog(this,
                        "Abort the merge? All changes from the pull will be discarded.",
                        "Abort merge", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
                if (confirm != JOptionPane.YES_OPTION || !GitBaseAction.noUnsavedChanges("Abort merge")) {
                    return;
                }

                new Thread(() -> {
                    try {
                        rpc.abortMerge(projectName);
                        SwingUtilities.invokeLater(() -> {
                            pullProjectFromGateway();
                            dispose();
                        });
                    } catch (Exception e) {
                        logger.error("Error aborting merge", e);
                        SwingUtilities.invokeLater(() ->
                                JOptionPane.showMessageDialog(this,
                                        "Failed to abort merge: " + e.getMessage(),
                                        "Error", JOptionPane.ERROR_MESSAGE));
                    } finally {
                        if (DesignerHook.instance != null) {
                            DesignerHook.instance.refreshCommitPanel();
                            DesignerHook.instance.refreshHistoryPanel();
                        }
                    }
                }).start();
            }

            @Override
            public void onCompleteMerge() {
                if (!GitBaseAction.noUnsavedChanges("Finish merge")) {
                    return;
                }
                new Thread(() -> {
                    try {
                        rpc.completeMergeCommit(projectName, userName);
                        SwingUtilities.invokeLater(() -> {
                            pullProjectFromGateway();
                            dispose();
                        });
                    } catch (Exception e) {
                        logger.error("Error completing merge", e);
                        SwingUtilities.invokeLater(() ->
                                JOptionPane.showMessageDialog(this,
                                        "Failed to finish the merge: " + e.getMessage(),
                                        "Error", JOptionPane.ERROR_MESSAGE));
                    } finally {
                        if (DesignerHook.instance != null) {
                            DesignerHook.instance.refreshCommitPanel();
                            DesignerHook.instance.refreshHistoryPanel();
                        }
                    }
                }).start();
            }

            @Override
            public void onViewDiff(String filePath) {
                try {
                    List<String> diff = offEdt("Reading the diff", () -> rpc.getConflictDiff(projectName, filePath));
                    String oursContent = diff.get(0);
                    String theirsContent = diff.get(1);
                    new DiffViewerPopup(filePath, oursContent, theirsContent, this,
                            "Ours (HEAD)", "Theirs (incoming)");
                } catch (Exception e) {
                    logger.error("Error showing conflict diff", e);
                    JOptionPane.showMessageDialog(this,
                            "Failed to load conflict diff: " + e.getMessage(),
                            "Error", JOptionPane.ERROR_MESSAGE);
                }
            }
        };
    }

    public static void wireCommitPanel(CommitPanel panel, String projectName, String userName) {
        panel.setOnPullRequested(() -> showPullPopup(projectName, userName));

        panel.setOnPushRequested(() -> showPushPopup(projectName, userName));

        panel.setOnFetchRequested(() -> showFetchAction(projectName, userName));

        panel.setOnRefreshRequested(() -> {
            if (DesignerHook.instance != null) {
                DesignerHook.instance.refreshCommitPanel();
            }
        });

        panel.setOnSnapshotTagsRequested(() ->
                runSnapshot("tags", () -> rpc.snapshotTags(projectName)));
        panel.setOnSnapshotThemesRequested(() ->
                runSnapshot("themes", () -> rpc.snapshotThemes(projectName)));
        panel.setOnSnapshotImagesRequested(() ->
                runSnapshot("images", () -> rpc.snapshotImages(projectName)));

        panel.setOnDiffRequested((resource, type) -> showDiffViewer(projectName, resource, type));

        panel.setOnDiscardRequested(GitBaseAction::handleDiscardAction);

        panel.setOnCommitRequested((changes, message, amend) -> new Thread(() -> {
            boolean ok = false;
            try {
                ok = handleCommitAction(changes, message, amend);
                if (DesignerHook.instance != null) {
                    DesignerHook.instance.refreshCommitPanel();
                }
            } catch (Exception e) {
                logger.error("Error committing from panel", e);
            } finally {
                panel.commitFinished(ok);
            }
        }).start());

        panel.setOnAmendToggled(amend -> {
            if (amend) {
                new Thread(() -> {
                    try {
                        Dataset history = rpc.getCommitHistory(projectName, 0, 1);
                        if (history.getRowCount() > 0) {
                            String lastMessage = (String) history.getValueAt(0, "message");
                            panel.setCommitMessage(lastMessage);
                        }
                    } catch (Exception e) {
                        logger.error("Error fetching last commit message", e);
                    }
                }).start();
            } else {
                panel.setCommitMessage("");
            }
        });
    }

    public static void wireHistoryPanel(HistoryPanel panel, String projectName, String userName) {
        panel.setOnRefreshRequested(() -> {
            if (DesignerHook.instance != null) {
                DesignerHook.instance.refreshHistoryPanel();
            }
        });

        panel.setOnCommitSelected(node ->
                showCommitDetailPopup(projectName, node.hash, node.shortHash, node.message,
                        node.author, node.date));

        panel.setOnRevertRequested(node ->
                handleRevertCommitAction(node.hash, node.shortHash, node.message));

        panel.setOnLoadMore(() -> {
            // Read on the EDT, where the rows change, not on the worker.
            int offset = panel.getCurrentOffset();
            new Thread(() -> {
                try {
                    Dataset moreData = rpc.getCommitHistory(projectName, offset, HistoryPanel.PAGE_SIZE);
                    panel.setData(moreData, true);
                } catch (Exception e) {
                    logger.error("Error loading more commits for history", e);
                    panel.loadMoreFailed();
                }
            }).start();
        });
    }

}

package com.operametrix.ignition.git;

import com.operametrix.ignition.git.actions.GitBaseAction;
import com.operametrix.ignition.git.managers.GitActionManager;
import com.operametrix.ignition.git.utils.IconUtils;
import com.inductiveautomation.ignition.client.gateway_interface.GatewayConnection;
import com.inductiveautomation.ignition.common.BundleUtil;
import com.inductiveautomation.ignition.common.Dataset;
import com.inductiveautomation.ignition.common.ConcurrencySessionInfo;
import com.inductiveautomation.ignition.common.licensing.LicenseState;

import com.inductiveautomation.ignition.designer.gui.StatusBar;
import com.inductiveautomation.ignition.designer.model.DesignerContext;
import com.inductiveautomation.ignition.designer.model.AbstractDesignerModuleHook;

import com.jidesoft.docking.DockContext;
import com.jidesoft.docking.DockableFrame;
import com.jidesoft.docking.DockingManager;

import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Insets;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public class DesignerHook extends AbstractDesignerModuleHook {
    private static final org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger(DesignerHook.class);
    private static final String PROJECT_BROWSER_KEY = "Project Browser";

    public static DesignerHook instance;
    public static GitScriptInterface rpc = RpcReasons.wrap(GatewayConnection.getRpcInterface(
            GitScriptInterface.SERIALIZER,
            "com.operametrix.ignition.git",
            GitScriptInterface.class
    ));
    public static DesignerContext context;
    public static String projectName;
    public static String userName;
    JPanel gitStatusBar;
    JButton branchButton;
    Timer gitUserTimer;
    /** The gateway's repository layout as last seen; re-read on the status poll. */
    private volatile String layout;
    private JLabel layoutNotice;
    /** One status poll at a time: a slow gateway must not pile them up. */
    private final AtomicBoolean polling = new AtomicBoolean();
    /** Set while this Designer switches branch itself; see {@link #localSwitch}. */
    private volatile boolean switchingHere;
    private final AtomicInteger switchGeneration = new AtomicInteger();

    CommitPanel commitPanel;
    DockableFrame commitFrame;
    boolean commitFrameInitialized;
    Timer commitRefreshTimer;
    HistoryPanel historyPanel;
    DockableFrame historyFrame;
    boolean historyFrameInitialized;
    Timer panelVisibilityTimer;

    @Override
    public void startup(DesignerContext context, LicenseState activationState) throws Exception {
        super.startup(context, activationState);
        instance = this;
        DesignerHook.context = context;
        BundleUtil.get().addBundle("DesignerHook", getClass(), "DesignerHook");

        projectName = context.getProjectName();

        Optional<ConcurrencySessionInfo> sessionInfo = context.getResourceEditManager().getCurrentSessionInfo();
        userName = sessionInfo.map(ConcurrencySessionInfo::username).orElse("");

        // The gateway is asked on a worker, and the status bar and panels built on the EDT once it
        // answers, so a slow gateway does not hold up the Designer opening.
        new Thread(() -> {
            layout = readLayout();
            boolean registered;
            try {
                registered = rpc.isProjectRegistered(projectName);
                if (registered) {
                    rpc.setupLocalRepo(projectName, userName);
                }
            } catch (Exception e) {
                logger.error("Git: could not read this project's repository from the gateway", e);
                return;
            }
            SwingUtilities.invokeLater(() -> {
                if (registered) {
                    initStatusBar();
                    initCommitPanel();
                    initHistoryPanel();
                } else {
                    initStatusBarUnregistered();
                }
            });
        }, "git-startup").start();
    }

    /** Combined layout, as the status poll last read it; no RPC, so safe on the EDT. */
    public static boolean combinedLayout() {
        return instance != null && "combined".equals(instance.layout);
    }

    /** Sets {@code button}'s user icon once {@code valid} has been asked off the EDT. */
    private static void setUserIconLater(JButton button, java.util.concurrent.Callable<Boolean> valid) {
        new Thread(() -> {
            boolean ok;
            try {
                ok = valid.call();
            } catch (Exception e) {
                return;
            }
            SwingUtilities.invokeLater(() -> button.setIcon(IconUtils.getIcon(ok
                    ? "/com/operametrix/ignition/git/icons/ic_verified_user.svg"
                    : "/com/operametrix/ignition/git/icons/ic_unregister_user.svg")));
        }).start();
    }

    private void initStatusBar() {
        StatusBar statusBar = context.getStatusBar();
        gitStatusBar = new JPanel();

        // Branch button: git icon + branch name
        branchButton = new JButton();
        branchButton.setIcon(IconUtils.getIcon("/com/operametrix/ignition/git/icons/ic_git.svg"));
        branchButton.setFont(branchButton.getFont().deriveFont(Font.BOLD));
        branchButton.setToolTipText("Manage Branches");
        styleStatusBarButton(branchButton);
        branchButton.addActionListener(e -> GitBaseAction.handleBranchAction());
        gitStatusBar.add(branchButton);
        // "unknown" until the gateway answers: the poll never reads it as a branch switch.
        branchButton.setText("unknown");
        refreshBranchLabel();

        // Remotes button: filled cloud icon + "Remotes" label
        JButton remotesButton = new JButton("Remotes", IconUtils.getIcon("/com/operametrix/ignition/git/icons/ic_cloud_filled.svg"));
        remotesButton.setToolTipText("Manage Remotes");
        styleStatusBarButton(remotesButton);
        remotesButton.addActionListener(e -> GitActionManager.showRemotesPopup(projectName, userName));
        gitStatusBar.add(remotesButton);

        // User button: user icon + username
        JButton userButton = new JButton(userName,
                IconUtils.getIcon("/com/operametrix/ignition/git/icons/ic_unregister_user.svg"));
        setUserIconLater(userButton, () -> rpc.isRegisteredUser(projectName, userName));
        userButton.setToolTipText("Manage Git Credentials");
        styleStatusBarButton(userButton);
        userButton.addActionListener(e -> GitActionManager.showCredentialsPopup(projectName, userName));
        gitStatusBar.add(userButton);

        statusBar.addDisplay(gitStatusBar);

        // The RPCs run on a worker and only the results reach the EDT, so a slow or restarting
        // gateway never freezes the Designer; an exception ends that poll, never the timer.
        gitUserTimer = new Timer(10000, e -> poll(() -> {
            int generation = switchGeneration.get();
            boolean valid = rpc.isRegisteredUser(projectName, userName);
            String branch;
            try {
                branch = rpc.getCurrentBranch(projectName);
            } catch (Exception ex) {
                branch = null;
            }
            String now = readLayout();
            String polledBranch = branch;
            return () -> {
                String userIconPath1 = valid ? "/com/operametrix/ignition/git/icons/ic_verified_user.svg" : "/com/operametrix/ignition/git/icons/ic_unregister_user.svg";
                userButton.setIcon(IconUtils.getIcon(userIconPath1));
                boolean layoutChanged = applyLayout(now, false);
                // A switch made from this Designer, or one under way while this poll read the
                // branch, is not a switch on the gateway page; nor is the branch a layout change
                // brings with it. The label is left to the switch, which sets it when it ends.
                if (switchingHere || generation != switchGeneration.get() || branchButton == null) {
                    return;
                }
                if (polledBranch == null) {
                    branchButton.setText("unknown");
                    return;
                }
                String shown = branchButton.getText();
                branchButton.setText(polledBranch);
                if (!layoutChanged && shown != null && !"unknown".equals(shown) && !shown.equals(polledBranch)) {
                    followBranchSwitch(polledBranch);
                }
            };
        }));

        gitUserTimer.start();
    }

    /**
     * The branch was switched from the gateway page. The gateway already holds the new branch's
     * resources, but the Designer only loads them on Update Project — so load them here, unless
     * that would throw away edits this Designer has not saved.
     */
    private void followBranchSwitch(String branch) {
        String notice;
        if (GitBaseAction.unsavedChanges().isEmpty()) {
            GitBaseAction.closeAllEditorTabs();
            GitBaseAction.pullProjectFromGateway();
            refreshCommitPanel();
            refreshHistoryPanel();
            notice = "Switched to '" + branch + "' on the gateway; the project was reloaded.";
        } else {
            notice = "Switched to '" + branch + "' on the gateway. Save or discard your edits, then File > Update Project.";
        }
        if (layoutNotice != null) {
            gitStatusBar.remove(layoutNotice);
        }
        layoutNotice = new JLabel(notice);
        gitStatusBar.add(layoutNotice);
        gitStatusBar.revalidate();
        gitStatusBar.repaint();
    }

    private void initStatusBarUnregistered() {
        StatusBar statusBar = context.getStatusBar();
        gitStatusBar = new JPanel();

        // Git icon + "Configure" — opens init wizard
        JButton notConfiguredButton = new JButton("Configure",
                IconUtils.getIcon("/com/operametrix/ignition/git/icons/ic_git.svg"));
        styleStatusBarButton(notConfiguredButton);
        notConfiguredButton.addActionListener(e -> GitActionManager.showInitRepoPopup(projectName, userName));
        gitStatusBar.add(notConfiguredButton);

        // User button — manage credentials before init
        JButton userButton = new JButton(userName,
                IconUtils.getIcon("/com/operametrix/ignition/git/icons/ic_unregister_user.svg"));
        setUserIconLater(userButton, () -> hasUserCredentials(userName));
        userButton.setToolTipText("Manage Git Credentials");
        styleStatusBarButton(userButton);
        userButton.addActionListener(e -> GitActionManager.showCredentialsPopup(projectName, userName));
        gitStatusBar.add(userButton);

        statusBar.addDisplay(gitStatusBar);

        // Poll to update user icon when credentials are added/removed
        gitUserTimer = new Timer(10000, e -> poll(() -> {
            boolean hasCreds = hasUserCredentials(userName);
            String now = readLayout();
            // Whether a layout change made this project versioned is only asked when it changed.
            boolean registered = layoutChanges(now) && rpc.isProjectRegistered(projectName);
            return () -> {
                String iconPath = hasCreds
                        ? "/com/operametrix/ignition/git/icons/ic_verified_user.svg"
                        : "/com/operametrix/ignition/git/icons/ic_unregister_user.svg";
                userButton.setIcon(IconUtils.getIcon(iconPath));
                applyLayout(now, registered);
            };
        }));
        gitUserTimer.start();
    }

    @FunctionalInterface
    private interface PollCall {
        /** Runs off the EDT; returns what to apply on it. */
        Runnable run() throws Exception;
    }

    private void poll(PollCall call) {
        if (!polling.compareAndSet(false, true)) {
            return;
        }
        new Thread(() -> {
            try {
                SwingUtilities.invokeLater(call.run());
            } catch (Exception ex) {
                // The gateway is restarting or unreachable: the next poll tries again.
            } finally {
                polling.set(false);
            }
        }, "git-status-poll").start();
    }

    /**
     * This Designer is switching branch itself (true), or has finished (false). On finishing the
     * label is set to the new branch before the poll compares against it again.
     */
    public void localSwitch(boolean on) {
        switchGeneration.incrementAndGet();
        if (on) {
            switchingHere = true;
            return;
        }
        new Thread(() -> {
            String branch;
            try {
                branch = rpc.getCurrentBranch(projectName);
            } catch (Exception e) {
                branch = null;
            }
            String shown = branch;
            SwingUtilities.invokeLater(() -> {
                if (branchButton != null && shown != null) {
                    branchButton.setText(shown);
                }
                switchGeneration.incrementAndGet();
                switchingHere = false;
            });
        }).start();
    }

    /** The gateway's repository layout, or null when it cannot be read. Call off the EDT. */
    private String readLayout() {
        try {
            return rpc.getRepositoryLayout();
        } catch (Exception e) {
            return null;
        }
    }

    private boolean layoutChanges(String now) {
        return now != null && layout != null && !now.equals(layout);
    }

    /**
     * An admin can switch the layout while this Designer is open. Branches, remotes and whether
     * this project is versioned all follow it, so pick it up here rather than on the next open.
     * On the EDT, with {@code now} read by the poll; true when the layout changed.
     */
    private boolean applyLayout(String now, boolean registered) {
        if (now == null || now.equals(layout)) {
            return false;
        }
        boolean first = layout == null;
        layout = now;
        if (first) {
            return false;
        }
        boolean combined = "combined".equals(now);
        if (branchButton == null && registered) {
            reinitializeAfterSetup();
        } else {
            refreshBranchLabel();
            refreshCommitPanel();
            refreshHistoryPanel();
        }
        GitActionManager.onLayoutChanged(combined);
        if (gitStatusBar != null) {
            if (layoutNotice != null) {
                gitStatusBar.remove(layoutNotice);
            }
            layoutNotice = new JLabel(combined
                    ? "Layout is now Combined: branches and the remote are gateway-wide."
                    : "Layout is now Separate: this project has its own repository.");
            gitStatusBar.add(layoutNotice);
            gitStatusBar.revalidate();
            gitStatusBar.repaint();
        }
        return true;
    }

    private boolean hasUserCredentials(String userName) {
        try {
            Dataset sshKeys = rpc.listUserSshKeys(userName);
            if (sshKeys != null && sshKeys.getRowCount() > 0) {
                return true;
            }
            Dataset httpsCreds = rpc.listUserHttpsCredentials(userName);
            if (httpsCreds != null && httpsCreds.getRowCount() > 0) {
                return true;
            }
        } catch (Exception e) {
            // ignore
        }
        return false;
    }

    private static void styleStatusBarButton(JButton button) {
        button.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        button.setContentAreaFilled(false);
        button.setBorderPainted(false);
        button.setFocusPainted(false);
        button.setMargin(new Insets(0, 0, 0, 0));
        button.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseEntered(MouseEvent e) {
                button.setContentAreaFilled(true);
                button.setBorderPainted(true);
            }

            @Override
            public void mouseExited(MouseEvent e) {
                button.setContentAreaFilled(false);
                button.setBorderPainted(false);
            }
        });
    }

    public void reinitializeAfterSetup() {
        if (gitUserTimer != null) {
            gitUserTimer.stop();
        }

        StatusBar statusBar = context.getStatusBar();
        if (gitStatusBar != null) {
            statusBar.removeDisplay(gitStatusBar);
        }

        if (panelVisibilityTimer != null) {
            panelVisibilityTimer.stop();
            panelVisibilityTimer = null;
        }

        cleanupCommitPanel();
        cleanupHistoryPanel();

        initStatusBar();
        initCommitPanel();
        initHistoryPanel();
    }

    private void initCommitPanel() {
        commitPanel = new CommitPanel();
        GitActionManager.wireCommitPanel(commitPanel, projectName, userName);

        commitFrame = new DockableFrame("Commit",
                IconUtils.getIcon("/com/operametrix/ignition/git/icons/ic_commit.svg"));
        commitFrame.setTitle(BundleUtil.get().getStringLenient("DesignerHook.Commit.Title"));
        commitFrame.getContentPane().add(commitPanel);
        commitFrame.setPreferredSize(new Dimension(525, 400));
        commitFrame.setAutohideWidth(525);
        commitFrame.setDockedWidth(525);

        DockingManager dockingManager = context.getDockingManager();

        // Add frame initially hidden, then group it as a tab with the Project Browser
        commitFrame.setInitSide(DockContext.DOCK_SIDE_WEST);
        commitFrame.setInitIndex(0);
        commitFrame.setInitMode(DockContext.STATE_HIDDEN);
        dockingManager.addFrame(commitFrame);
        commitFrameInitialized = true;

        // Defer tab grouping until the Designer layout is fully initialized
        Timer dockTimer = new Timer(2000, e -> {
            DockableFrame projectBrowser = dockingManager.getFrame(PROJECT_BROWSER_KEY);
            String before = dockingManager.getActiveFrameKey();
            dockingManager.showFrame(commitFrame.getKey());
            if (projectBrowser != null) {
                dockingManager.moveFrame(commitFrame.getKey(), PROJECT_BROWSER_KEY);
            }
            if (historyFrameInitialized) {
                dockingManager.showFrame(historyFrame.getKey());
                dockingManager.moveFrame(historyFrame.getKey(), PROJECT_BROWSER_KEY);
            }
            if (projectBrowser != null) {
                keepUsersTab(dockingManager, before);
            }
        });
        dockTimer.setRepeats(false);
        dockTimer.start();

        // Keep Commit/History panels visible across workspace switches.
        // Not all workspaces fire JIDE docking events for custom frames,
        // so we poll at a short interval and only act when needed.
        panelVisibilityTimer = new Timer(1000, e -> {
            if (!commitFrameInitialized && !historyFrameInitialized) {
                return;
            }
            DockingManager dm = context.getDockingManager();
            boolean needsRestore = false;
            if (commitFrameInitialized && commitFrame != null) {
                DockableFrame f = dm.getFrame(commitFrame.getKey());
                // isHidden() catches JIDE's logical hidden state; !isDisplayable()
                // catches frames removed from the Swing hierarchy by workspace switches
                // (some workspaces detach frames without using JIDE's hidden API)
                if (f == null || f.isHidden() || !f.isDisplayable()) {
                    needsRestore = true;
                }
            }
            if (historyFrameInitialized && historyFrame != null) {
                DockableFrame f = dm.getFrame(historyFrame.getKey());
                if (f == null || f.isHidden() || !f.isDisplayable()) {
                    needsRestore = true;
                }
            }
            if (needsRestore) {
                ensurePanelsVisible();
            }
        });
        panelVisibilityTimer.start();

        // Mark changed resources in the Project Browser, fed by the same refresh below.
        GitChangeBadges.install(context);

        // Auto-refresh timer
        commitRefreshTimer = new Timer(15000, e -> refreshCommitPanel());
        commitRefreshTimer.start();

        // Initial refresh
        refreshCommitPanel();
    }

    public void refreshBranchLabel() {
        if (branchButton == null) {
            return;
        }
        new Thread(() -> {
            try {
                String branch = rpc.getCurrentBranch(projectName);
                SwingUtilities.invokeLater(() -> branchButton.setText(branch));
            } catch (Exception e) {
                SwingUtilities.invokeLater(() -> branchButton.setText("unknown"));
            }
        }).start();
    }

    public void refreshCommitPanel() {
        if (commitPanel == null) {
            return;
        }
        new Thread(() -> {
            PolicyRefusals.refresh();
            try {
                Dataset ds = rpc.getUncommitedChanges(projectName, userName);
                commitPanel.setChangesData(ds);
                // The Project Browser badges read the same dataset — one poll feeds both, so the
                // marks in the tree can never disagree with the Changes list beside them.
                GitChangeBadges.update(ds);
            } catch (Exception e) {
                // A refusal the gateway words for the user is shown, never left as blank badges;
                // a transient failure (gateway restarting) is not worth one.
                Throwable root = e;
                while (root.getCause() != null) {
                    root = root.getCause();
                }
                String msg = root.getMessage();
                if (msg != null && msg.contains(".git folder")) {
                    commitPanel.showError(msg);
                }
            }
        }).start();
    }

    private void cleanupCommitPanel() {
        if (commitRefreshTimer != null) {
            commitRefreshTimer.stop();
            commitRefreshTimer = null;
        }
        if (commitFrameInitialized) {
            try {
                DockingManager dockingManager = context.getDockingManager();
                dockingManager.removeFrame("Commit");
            } catch (Exception ignored) {
            }
            commitFrameInitialized = false;
        }
        commitPanel = null;
        commitFrame = null;
    }

    private void initHistoryPanel() {
        historyPanel = new HistoryPanel();
        GitActionManager.wireHistoryPanel(historyPanel, projectName, userName);

        historyFrame = new DockableFrame("History",
                IconUtils.getIcon("/com/operametrix/ignition/git/icons/ic_history.svg"));
        historyFrame.setTitle(BundleUtil.get().getStringLenient("DesignerHook.History.Title"));
        historyFrame.getContentPane().add(historyPanel);
        historyFrame.setPreferredSize(new Dimension(525, 400));
        historyFrame.setAutohideWidth(525);
        historyFrame.setDockedWidth(525);

        DockingManager dockingManager = context.getDockingManager();

        historyFrame.setInitSide(DockContext.DOCK_SIDE_WEST);
        historyFrame.setInitIndex(0);
        historyFrame.setInitMode(DockContext.STATE_HIDDEN);
        dockingManager.addFrame(historyFrame);
        historyFrameInitialized = true;

        // Initial data load
        refreshHistoryPanel();
    }

    public void refreshHistoryPanel() {
        if (historyPanel == null) {
            return;
        }
        new Thread(() -> {
            try {
                Dataset ds = rpc.getCommitHistory(projectName, 0, HistoryPanel.PAGE_SIZE);
                historyPanel.setData(ds, false);
            } catch (Exception e) {
                // Silently ignore refresh errors
            }
        }).start();
    }

    private void ensurePanelsVisible() {
        if (!commitFrameInitialized && !historyFrameInitialized) {
            return;
        }
        DockingManager dm = context.getDockingManager();
        DockableFrame projectBrowser = dm.getFrame(PROJECT_BROWSER_KEY);
        String before = dm.getActiveFrameKey();

        if (commitFrameInitialized && commitFrame != null) {
            if (dm.getFrame(commitFrame.getKey()) == null) {
                dm.addFrame(commitFrame);
            }
            dm.showFrame(commitFrame.getKey());
            if (projectBrowser != null) {
                dm.moveFrame(commitFrame.getKey(), PROJECT_BROWSER_KEY);
            }
        }
        if (historyFrameInitialized && historyFrame != null) {
            if (dm.getFrame(historyFrame.getKey()) == null) {
                dm.addFrame(historyFrame);
            }
            dm.showFrame(historyFrame.getKey());
            if (projectBrowser != null) {
                dm.moveFrame(historyFrame.getKey(), PROJECT_BROWSER_KEY);
            }
        }
        if (projectBrowser != null) {
            keepUsersTab(dm, before);
        }
    }

    /**
     * Bring the Project Browser forward after grouping, unless the user has already picked Commit
     * or History: these run a second or two after Init, and a click on the tab in that time was
     * otherwise undone. {@code before} is the frame that was active before the panels were shown:
     * showing them makes one of them active, which is not the user's pick.
     */
    private static void keepUsersTab(DockingManager dm, String before) {
        dm.activateFrame("Commit".equals(before) || "History".equals(before) ? before : PROJECT_BROWSER_KEY);
    }

    private void cleanupHistoryPanel() {
        if (historyFrameInitialized) {
            try {
                DockingManager dockingManager = context.getDockingManager();
                dockingManager.removeFrame("History");
            } catch (Exception ignored) {
            }
            historyFrameInitialized = false;
        }
        historyPanel = null;
        historyFrame = null;
    }

    @Override
    public void notifyProjectSaveDone() {
        super.notifyProjectSaveDone();
        // Saving is when the change list changes, so refresh then rather than leaving it to the
        // 15-second poll. Twice: the first pass catches the common case immediately, and the
        // gateway can still be writing the last resource as this fires, which the follow-up
        // covers. Both are cheap — one RPC that feeds the Changes list and the badges together.
        refreshCommitPanel();
        Timer settle = new Timer(1200, e -> refreshCommitPanel());
        settle.setRepeats(false);
        settle.start();
    }

    @Override
    public void shutdown() {
        super.shutdown();

        StatusBar statusBar = context.getStatusBar();
        if (gitStatusBar != null) {
            statusBar.removeDisplay(gitStatusBar);
        }

        if (gitUserTimer != null) {
            gitUserTimer.stop();
        }

        if (panelVisibilityTimer != null) {
            panelVisibilityTimer.stop();
            panelVisibilityTimer = null;
        }

        GitChangeBadges.uninstall();

        cleanupCommitPanel();
        cleanupHistoryPanel();
    }
}

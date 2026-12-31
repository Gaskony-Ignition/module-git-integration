package com.operametrix.ignition.git;

import com.operametrix.ignition.git.automation.GitAudit;
import com.operametrix.ignition.git.automation.GitEvent;
import com.operametrix.ignition.git.automation.ReleaseReceiver;
import com.operametrix.ignition.git.automation.RunnerTrigger;
import com.operametrix.ignition.git.automation.GitEvents;
import com.operametrix.ignition.git.automation.SyncScheduler;
import com.operametrix.ignition.git.records.GitConfigRemoteRecord;
import com.operametrix.ignition.git.records.GitProjectsConfigRecord;
import com.operametrix.ignition.git.records.GitPolicyRecord;
import com.operametrix.ignition.git.records.GitRunnerRecord;
import com.operametrix.ignition.git.records.ModeStore;
import com.operametrix.ignition.git.managers.BranchHygiene;
import com.operametrix.ignition.git.managers.PageMerge;
import com.operametrix.ignition.git.managers.PageStash;
import com.operametrix.ignition.git.managers.PolicyGate;
import com.operametrix.ignition.git.records.GitSyncRecord;
import com.operametrix.ignition.git.records.GitRemoteCredentialsRecord;
import com.operametrix.ignition.git.records.GitReposUsersRecord;
import com.operametrix.ignition.git.records.GitUserHttpsCredentialRecord;
import com.operametrix.ignition.git.records.GitUserSshKeyRecord;
import com.operametrix.ignition.git.records.legacy.GitLegacyImporter;
import com.operametrix.ignition.git.records.legacy.LegacyStore;
import com.operametrix.ignition.git.records.legacy.RetiredResourceCleanup;
import com.operametrix.ignition.git.managers.ConfigAutoCommitter;
import com.operametrix.ignition.git.managers.BranchGraph;
import com.operametrix.ignition.git.managers.CompareLink;
import com.operametrix.ignition.git.managers.BranchSwitch;
import com.operametrix.ignition.git.managers.ConfigSync;
import com.operametrix.ignition.git.managers.IgnitionReformat;
import com.operametrix.ignition.git.managers.CredentialCheck;
import com.operametrix.ignition.git.managers.ProjectRecords;
import com.operametrix.ignition.git.managers.DataDirGitManager;
import com.operametrix.ignition.git.managers.GitManager;
import com.operametrix.ignition.git.managers.PolicyWatch;
import com.operametrix.ignition.git.managers.RepoHardening;
import com.operametrix.ignition.git.managers.SafePaths;
import com.operametrix.ignition.git.managers.LayoutSwitch;
import com.operametrix.ignition.git.managers.LogSearch;
import com.operametrix.ignition.git.managers.ViewDiff;
import com.operametrix.ignition.git.managers.MasterRename;
import com.operametrix.ignition.git.managers.RepoLocator;
import com.inductiveautomation.ignition.common.gson.Gson;
import com.inductiveautomation.ignition.common.gson.JsonArray;
import com.inductiveautomation.ignition.common.gson.JsonObject;
import com.inductiveautomation.ignition.common.licensing.LicenseState;
import com.inductiveautomation.ignition.gateway.dataroutes.AccessControlStrategy;
import com.inductiveautomation.ignition.gateway.config.ResourceTypeMetaRegistry;
import com.inductiveautomation.ignition.gateway.dataroutes.HttpMethod;
import com.inductiveautomation.ignition.gateway.dataroutes.PermissionType;
import com.inductiveautomation.ignition.gateway.dataroutes.RequestContext;
import com.inductiveautomation.ignition.gateway.dataroutes.RouteGroup;
import com.inductiveautomation.ignition.gateway.model.GatewayContext;
import com.inductiveautomation.ignition.gateway.rpc.GatewayRpcImplementation;
import com.inductiveautomation.ignition.gateway.web.session.WebUiSession;
import com.inductiveautomation.ignition.gateway.web.systemjs.SystemJsModule;
import com.operametrix.ignition.git.managers.GitProjectManager;
import com.operametrix.ignition.git.managers.StaleLock;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.Optional;

public class GatewayHook extends GatewayProjectRoutes {
    public static final String MODULE_NAME = "Git";

    /** Alias for both the mounted JS bundle (/res/<alias>/…) and the data routes (/data/<alias>/…). */
    private static final String MOUNT_ALIAS = "git-config";

    private ProjectRecords projectRecords;
    static GatewayContext context;

    private GitProjectsConfigRecord.Handler projectHandler;
    private GitReposUsersRecord.Handler repoUserHandler;
    private GitUserSshKeyRecord.Handler sshKeyHandler;
    private GitUserHttpsCredentialRecord.Handler httpsCredHandler;
    private GitRemoteCredentialsRecord.Handler remoteCredHandler;
    private GitConfigRemoteRecord.Handler configRemoteHandler;
    private GitSyncRecord.Handler syncHandler;
    private GitRunnerRecord.Handler runnerHandler;
    private GitPolicyRecord.Handler policyHandler;
    private com.operametrix.ignition.git.records.GitAuditRecord.Handler auditHandler;
    private ConfigAutoCommitter autoCommitter;

    /** The longest a shutdown waits for a running commit, merge or switch. */
    private static final long SHUTDOWN_WAIT_MS = 5_000;

    /** Gateway context, available after {@link #setup(GatewayContext)} has run. */
    public static GatewayContext getContext() {
        return context;
    }

    @Override
    public void setup(GatewayContext gatewayContext) {
        context = gatewayContext;

        // Register the 8.3 resource/config types (replaces SimpleORM schema bootstrap).
        ResourceTypeMetaRegistry registry = context.getConfigurationManager().getResourceTypeMetaRegistry();
        registry.register(GitProjectsConfigRecord.META);
        registry.register(GitReposUsersRecord.META);
        registry.register(GitUserSshKeyRecord.META);
        registry.register(GitUserHttpsCredentialRecord.META);
        registry.register(GitRemoteCredentialsRecord.META);
        registry.register(GitConfigRemoteRecord.META);
        registry.register(GitSyncRecord.META);
        registry.register(GitRunnerRecord.META);
        registry.register(GitPolicyRecord.META);
        registry.register(com.operametrix.ignition.git.records.GitAuditRecord.META);
        // Metas for types this module no longer registers a live handler for, so the retired
        // resources under them can be found and deleted once in startup() — see the class javadoc.
        RetiredResourceCleanup.registerMetas(registry);

        // Create the resource handlers (DAOs) and publish them to the record façades.
        projectHandler = new GitProjectsConfigRecord.Handler(context);
        repoUserHandler = new GitReposUsersRecord.Handler(context);
        sshKeyHandler = new GitUserSshKeyRecord.Handler(context);
        httpsCredHandler = new GitUserHttpsCredentialRecord.Handler(context);
        remoteCredHandler = new GitRemoteCredentialsRecord.Handler(context);
        configRemoteHandler = new GitConfigRemoteRecord.Handler(context);
        syncHandler = new GitSyncRecord.Handler(context);
        runnerHandler = new GitRunnerRecord.Handler(context);
        policyHandler = new GitPolicyRecord.Handler(context);
        auditHandler = new com.operametrix.ignition.git.records.GitAuditRecord.Handler(context);

        GitProjectsConfigRecord.setHandler(projectHandler);
        GitReposUsersRecord.setHandler(repoUserHandler);
        GitUserSshKeyRecord.setHandler(sshKeyHandler);
        GitUserHttpsCredentialRecord.setHandler(httpsCredHandler);
        GitRemoteCredentialsRecord.setHandler(remoteCredHandler);
        GitConfigRemoteRecord.setHandler(configRemoteHandler);
        GitSyncRecord.setHandler(syncHandler);
        GitRunnerRecord.setHandler(runnerHandler);
        GitPolicyRecord.setHandler(policyHandler);
        com.operametrix.ignition.git.records.GitAuditRecord.setHandler(auditHandler);
        com.operametrix.ignition.git.automation.GitAudit.setContext(context);

        scriptModule = new GatewayScriptModule(context);

        // Register the React gateway web page (config-as-code history/restore) under Platform → System,
        // alongside the Scan File System / Modes actions. NOTE: "system" is best-effort to merge into
        // the platform's built-in System category; verify the exact key on a live gateway and adjust
        // (fall back to a dedicated category under Platform if it doesn't merge).
        SystemJsModule jsModule = new SystemJsModule(
                "com.operametrix.ignition.git.GitConfig",
                "/res/" + MOUNT_ALIAS + "/gitConfig.js");
        context.getWebResourceManager().getNavigationModel().getPlatform()
                .addCategory("system", cat -> cat
                        .label("System")
                        .requiredPermission(PermissionType.WRITE)
                        .addPage("Versioning", page -> page
                                .position(50)
                                .mount("/config-versioning", "GitConfigPage", jsModule)));

        logger.info("setup()");
    }

    @Override
    public void startup(LicenseState licenseState) {
        // 4.5.0: the policy, the gateway remote and the runner are singletons now; move each
        // collection's copy to where a singleton lives before anything reads them.
        try {
            com.operametrix.ignition.git.records.legacy.SingletonMigration.Result moved =
                    com.operametrix.ignition.git.records.legacy.SingletonMigration.migrate(
                            DataDirGitManager.dataDir().resolve("config").resolve("resources"));
            if (moved.changed()) {
                context.getConfigurationManager().requestScan().join();
                logger.info("Moved {} to the platform's singleton layout.", moved.moved());
            }
            for (String k : moved.kept()) {
                logger.warn("{} is left over beside its singleton and is not read; delete it.", k);
            }
        } catch (Exception e) {
            // Unmoved, a Prod lock-down override would read as no policy at all: lock instead.
            GitPolicyRecord.unreadable();
            logger.error("Could not move the Git policy, remote and runner settings to the singleton"
                    + " layout; the policy stays locked until it succeeds (restart the module).", e);
        }
        // Release and link backups of project folders stay seven days.
        try {
            com.operametrix.ignition.git.managers.ProjectBackup.sweep(System.currentTimeMillis());
        } catch (Exception e) {
            logger.warn("Could not remove project folder backups older than 7 days.", e);
        }
        projectHandler.startup();
        repoUserHandler.startup();
        sshKeyHandler.startup();
        httpsCredHandler.startup();
        remoteCredHandler.startup();
        configRemoteHandler.startup();
        syncHandler.startup();
        runnerHandler.startup();
        policyHandler.startup();
        auditHandler.startup();

        // 3.5.0 handed Release to every project folder on a gateway whose runner was on. A stored
        // delivery is indistinguishable from a chosen one, so 3.7.0 forgets them all once and never
        // assigns another.
        try {
            clearAssignedDeliveries();
        } catch (Exception e) {
            logger.error("Could not clear the deliveries an earlier version assigned; check each"
                    + " project's delivery on the Projects tab.", e);
        }

        // Before the first commit: a lock file left by a gateway stopped in the middle of one.
        StaleLock.atStartup();

        // .gitignore alone decides what the config repository versions (3.8.0). 3.9.12 makes it
        // exclude the data root apart from config/, and untracks what 3.8.0 swept in, once.
        try {
            List<String> untracked = DataDirGitManager.denyRootOnce();
            if (!untracked.isEmpty()) {
                logger.info("Config repository now versions only config/ by default; untracked {}"
                        + " data-root files.", untracked.size());
                GitEvents.fire(GitEvent.of("ignore").config()
                        .message("Only config/ is versioned by default — data-root files untracked")
                        .files(untracked).success());
            }
        } catch (Exception e) {
            logger.error("Could not restrict the config repository to config/; check the Git ignore tab.", e);
        }

        // 4.1.0: the Git policy is versioned with the config (every other record stays out), and a
        // gateway always has one in core so a deployment mode has something to override.
        try {
            if (DataDirGitManager.versionPolicyOnce()) {
                logger.info("Config repository now versions the Git policy.");
            }
            if (DataDirGitManager.combinedRulesOnce()) {
                logger.info("Combined layout: config ignore rules now apply under config/ only.");
            }
            // 4.5.0: after the migrations above, which still read the unmarked file.
            if (DataDirGitManager.ignoreBlocksOnce()) {
                logger.info("Config repository: the module's .gitignore lines now sit between markers.");
            }
        } catch (Exception e) {
            logger.error("Could not version the Git policy; check the Git ignore tab.", e);
        }
        try {
            GitPolicyRecord.ensureCore();
        } catch (Exception e) {
            logger.error("Could not write the default Git policy.", e);
        }

        // 4.3.0: TLS checks back on, no symlinks in checkouts, no passwords in remote URLs, every
        // stored key encrypted and every HTTPS credential bound to a host, before anything syncs.
        RepoHardening.atStartup();
        com.operametrix.ignition.git.managers.GitHubMerged.loadNow();
        PolicyWatch.check("start-up: a mode switch or a change made while the gateway was down");

        // Scheduled sync. Inert until a project has a sync record configured, so starting it
        // unconditionally costs one idle thread and keeps the wiring in one place.
        SyncScheduler.start();
        CredentialCheck.start();

        // One-time migration of any legacy SimpleORM rows from a pre-8.3 install. Ignition 2027 has no
        // SimpleORM store (and the importer cannot even load there), so it is skipped on that platform.
        try {
            if (LegacyStore.present()) {
                GitLegacyImporter.migrateIfNeeded(context);
            } else {
                logger.info("No pre-8.3 internal database store on this platform; legacy git config import skipped.");
            }
        } catch (Exception e) {
            logger.error("Legacy git config migration failed; existing credentials may need to be re-entered.", e);
        }

        // One-time removal of resources left behind by features retired in earlier versions
        // (Event delivery/Outbound triggers in 3.0.0, the webhook receiver in 2.14.0). Runs after
        // the live handlers have started and before ConfigAutoCommitter attaches, so the deletion
        // lands inside the same startup window commitLeftovers() sweeps into one config commit.
        RetiredResourceCleanup.deleteRetired(context);

        // Auto-commit gateway config changes (no-op until the data-dir repo is initialized).
        // Manager-level listener — see ConfigAutoCommitter's javadoc for why not getConfigCollection().
        autoCommitter = new ConfigAutoCommitter();
        context.getConfigurationManager().addListener(autoCommitter);
        // Changes made while the gateway/module was offline can't reach the listener — sweep them.
        autoCommitter.commitLeftovers();
        Runtime.getRuntime().addShutdownHook(atExit);

        // Deletes and renames made while the module was not running reach no listener.
        projectRecords = new ProjectRecords();
        context.getProjectManager().addListener(projectRecords);
        ProjectRecords.reconcile();

        logger.info("startup()");
    }

    /**
     * Also run when the gateway's JVM exits: in a run that went through the commissioning screen (a module
     * just accepted) Ignition exits without shutting its modules down. JGit releases its locks at that
     * moment, so a commit then running is given up, not finished: the next start commits the change.
     */
    private final Thread atExit = new Thread(this::finishWriters, "git-exit-wait");

    /**
     * A commit cut off part way leaves an index.lock, and nothing is committed until it is gone: gives what
     * is running a few seconds, all in all, and starts no further auto-commit.
     */
    private void finishWriters() {
        long until = System.currentTimeMillis() + SHUTDOWN_WAIT_MS;
        if (autoCommitter != null) {
            autoCommitter.shutdown(until - System.currentTimeMillis());
        }
        if (!GitManager.awaitWriters(until - System.currentTimeMillis())) {
            logger.warn("A Git operation was still running {} ms after the module was told to stop.", SHUTDOWN_WAIT_MS);
        }
    }

    @Override
    public void shutdown() {
        if (projectRecords != null) {
            context.getProjectManager().removeListener(projectRecords);
            projectRecords.shutdown();
        }
        if (autoCommitter != null) {
            context.getConfigurationManager().removeListener(autoCommitter);
        }
        finishWriters();
        try {
            Runtime.getRuntime().removeShutdownHook(atExit);
        } catch (IllegalStateException e) {
            logger.debug("The gateway is exiting; its own wait for running commits stays.");
        }
        SyncScheduler.shutdown();
        CredentialCheck.shutdown();
        if (runnerHandler != null) {
            runnerHandler.shutdown();
        }
        if (policyHandler != null) {
            policyHandler.shutdown();
        }
        if (auditHandler != null) {
            auditHandler.shutdown();
        }
        if (syncHandler != null) {
            syncHandler.shutdown();
        }
        if (configRemoteHandler != null) {
            configRemoteHandler.shutdown();
        }
        if (remoteCredHandler != null) {
            remoteCredHandler.shutdown();
        }
        if (httpsCredHandler != null) {
            httpsCredHandler.shutdown();
        }
        if (sshKeyHandler != null) {
            sshKeyHandler.shutdown();
        }
        if (repoUserHandler != null) {
            repoUserHandler.shutdown();
        }
        if (projectHandler != null) {
            projectHandler.shutdown();
        }
        logger.info("shutdown()");
    }

    @Override
    public boolean isFreeModule() {
        return true;
    }

    @Override
    public boolean isMakerEditionCompatible() {
        return true;
    }

    @Override
    public Optional<GatewayRpcImplementation> getRpcImplementation() {
        return Optional.of(GatewayRpcImplementation.of(GitScriptInterface.SERIALIZER, RpcErrors.wrap(scriptModule)));
    }

    // ── Gateway web page: mounted React bundle + REST routes ───────────────────────────────────

    @Override
    public Optional<String> getMountPathAlias() {
        return Optional.of(MOUNT_ALIAS);
    }

    @Override
    public Optional<String> getMountedResourceFolder() {
        return Optional.of("mounted");
    }

    /**
     * REST routes backing the Versioning page. Mounted under {@code /data/git-config/…}.
     * Reads require READ, mutations require WRITE (gateway config-admin). All return JSON.
     */
    @Override
    public void mountRouteHandlers(RouteGroup routes) {
        routes.newRoute("/status").method(HttpMethod.GET).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.READ).nocache()
                .handler(this::handleStatus).mount();

        // CSRF token for the current web UI session. GET is CSRF-exempt; the page echoes this value
        // in the X-CSRF-Token header on mutating (POST) routes, which the gateway's web-session
        // access control requires.
        routes.newRoute("/csrf").method(HttpMethod.GET).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.READ).nocache()
                .handler(this::handleCsrf).mount();

        routes.newRoute("/history").method(HttpMethod.GET).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.READ).nocache()
                .handler(this::handleHistory).mount();

        routes.newRoute("/commit-files").method(HttpMethod.GET).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.READ)
                .handler(this::handleCommitFiles).mount();

        routes.newRoute("/file-diff").method(HttpMethod.GET).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.READ)
                .handler(this::handleFileDiff).mount();

        routes.newRoute("/remote").method(HttpMethod.GET).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.READ).nocache()
                .handler(this::handleGetRemote).mount();

        routes.newRoute("/credentials").method(HttpMethod.GET).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.READ).nocache()
                .handler(this::handleGetCredentials).mount();

        routes.newRoute("/secret-ref").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE).nocache()
                .handler(this::handleSecretRef).mount();

        // WRITE, unlike the other reads: it names every secret in every provider. POST, because
        // the gateway only mounts a WRITE route on an unsafe method (and wants its CSRF token).
        routes.newRoute("/secret-providers").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE).nocache()
                .handler(this::handleGetSecretProviders).mount();

        routes.newRoute("/remote").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(scoped(this::handleSaveRemote)).mount();

        routes.newRoute("/remote-remove").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleRemoveRemote).mount();

        routes.newRoute("/remote-test").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleTestRemote).mount();

        routes.newRoute("/push").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handlePush).mount();

        routes.newRoute("/credentials").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(scoped(this::handleAddCredential)).mount();

        routes.newRoute("/credential-remove").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleRemoveCredential).mount();

        routes.newRoute("/credential-check").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleCheckCredential).mount();

        routes.newRoute("/projects").method(HttpMethod.GET).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.READ).nocache()
                .handler(this::handleProjects).mount();

        routes.newRoute("/project-init").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(loads(scoped(this::handleProjectInit))).mount();

        routes.newRoute("/project-remote").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleProjectRemote).mount();

        routes.newRoute("/project-images").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleProjectImages).mount();

        routes.newRoute("/project-snapshot-images").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleSnapshotImages).mount();


        routes.newRoute("/project-credential").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleProjectCredential).mount();

        // The Logs tab, and each project's delivery: how, if at all, changes reach it.
        routes.newRoute("/events").method(HttpMethod.GET).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.READ).nocache()
                .handler(this::handleGetEvents).mount();

        routes.newRoute("/events-clear").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleClearEvents).mount();

        routes.newRoute("/delivery").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(scoped(this::handleSaveDelivery)).mount();

        routes.newRoute("/sync-now").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(loads(this::handleSyncNow)).mount();

        routes.newRoute("/abort-merge").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(loads(this::handleAbortMerge)).mount();

        routes.newRoute("/restore").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleRestore).mount();

        routes.newRoute("/init").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleInit).mount();

        routes.newRoute("/config-delivery").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleSaveConfigDelivery).mount();

        routes.newRoute("/config-sync-now").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(loads(this::handleConfigSyncNow)).mount();

        routes.newRoute("/update-from-remote").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(loads(this::handleUpdateFromRemote)).mount();

        routes.newRoute("/deinit").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleDeinit).mount();

        // Runner access (Credentials tab), and the two routes the runner itself calls.
        routes.newRoute("/runner").method(HttpMethod.GET).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.READ).nocache()
                .handler(this::handleGetRunner).mount();

        routes.newRoute("/runner").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(scoped(this::handleSaveRunner)).mount();

        // OPEN_ROUTE on purpose and uniquely: a workflow step has no gateway session and no way
        // to obtain the X-CSRF-Token that requirePermission's strategy demands, so the route
        // authenticates itself by bearer token. It stays a 404 until one is generated.
        routes.newRoute("/runner-sync").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .accessControl(AccessControlStrategy.OPEN_ROUTE).nocache()
                .handler(RunnerTrigger::handle).mount();

        // Same gate as /runner-sync. The body is a project export zip, streamed to disk.
        routes.newRoute("/runner-release").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .accessControl(AccessControlStrategy.OPEN_ROUTE).nocache()
                .handler(ReleaseReceiver::handle).mount();

        // --- Excluded files (.gitignore management) ---
        routes.newRoute("/tree").method(HttpMethod.GET).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.READ).nocache()
                .handler(this::handleTree).mount();

        routes.newRoute("/tree-search").method(HttpMethod.GET).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.READ).nocache()
                .handler(this::handleTreeSearch).mount();

        routes.newRoute("/ignore").method(HttpMethod.GET).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.READ).nocache()
                .handler(this::handleGetIgnore).mount();

        routes.newRoute("/ignore").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleSaveIgnore).mount();
        routes.newRoute("/layout").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleSaveLayout).mount();

        routes.newRoute("/branch-graph").method(HttpMethod.GET).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.READ).nocache()
                .handler(this::handleBranchGraph).mount();
        routes.newRoute("/log-search").method(HttpMethod.GET).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.READ).nocache()
                .handler(this::handleLogSearch).mount();
        routes.newRoute("/stashes").method(HttpMethod.GET).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.READ).nocache()
                .handler(this::handleStashes).mount();
        routes.newRoute("/branch-rename-master").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleRenameMaster).mount();
        routes.newRoute("/branch-checkout").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(loads(this::handleBranchCheckout)).mount();
        routes.newRoute("/policy").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(scoped(this::handleSavePolicy)).mount();
        routes.newRoute("/mode-reset").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleModeReset).mount();
        routes.newRoute("/mode-override").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleModeOverride).mount();
        routes.newRoute("/override-audit").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleOverrideAudit).mount();
        routes.newRoute("/definition").method(HttpMethod.GET).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.READ).nocache()
                .handler(this::handleGetDefinition).mount();
        routes.newRoute("/config-fetch").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleConfigFetch).mount();
        routes.newRoute("/config-update-from").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(loads(this::handleConfigUpdateFrom)).mount();
        routes.newRoute("/branch-delete").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleBranchDelete).mount();
        routes.newRoute("/create-branch-at").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleCreateBranchAt).mount();
        routes.newRoute("/create-tag-at").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleCreateTagAt).mount();
        routes.newRoute("/delete-tag").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleDeleteTag).mount();
        routes.newRoute("/uncommitted").method(HttpMethod.GET).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.READ).nocache()
                .handler(this::handleUncommitted).mount();
        routes.newRoute("/file-flow").method(HttpMethod.GET).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.READ).nocache()
                .handler(this::handleFileFlow).mount();
        routes.newRoute("/practice").method(HttpMethod.GET).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.READ).nocache()
                .handler(this::handlePractice).mount();
        routes.newRoute("/practice/create").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(loads(this::handlePracticeCreate)).mount();
        routes.newRoute("/practice/teammate").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handlePracticeTeammate).mount();
        routes.newRoute("/commit-changes").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleCommitChanges).mount();
        routes.newRoute("/commit-hold").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleCommitHold).mount();
        routes.newRoute("/revert-commit").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(loads((req, resp) -> handleApplyCommit(req, resp, false))).mount();
        routes.newRoute("/cherry-pick").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(loads((req, resp) -> handleApplyCommit(req, resp, true))).mount();
        routes.newRoute("/reset-preview").method(HttpMethod.GET).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.READ).nocache()
                .handler(this::handleResetPreview).mount();
        routes.newRoute("/reset").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(loads(this::handleReset)).mount();
        routes.newRoute("/discard").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(loads(this::handleDiscard)).mount();
        routes.newRoute("/undo-state").method(HttpMethod.GET).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.READ).nocache()
                .handler(this::handleUndoState).mount();
        routes.newRoute("/undo").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(loads(this::handleUndo)).mount();
        routes.newRoute("/stash").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(loads(this::handleStash)).mount();
        routes.newRoute("/stash-apply").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(loads((req, resp) -> handleStashApply(req, resp, false))).mount();
        routes.newRoute("/stash-pop").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(loads((req, resp) -> handleStashApply(req, resp, true))).mount();
        routes.newRoute("/stash-drop").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleStashDrop).mount();
        routes.newRoute("/conflicts").method(HttpMethod.GET).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.READ).nocache()
                .handler(this::handleConflicts).mount();
        routes.newRoute("/conflict-file").method(HttpMethod.GET).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.READ).nocache()
                .handler(this::handleConflictFile).mount();
        routes.newRoute("/resolve-conflict").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleResolveConflict).mount();
        routes.newRoute("/merge-finish").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(loads(this::handleMergeFinish)).mount();
        routes.newRoute("/merge-abort").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(loads(this::handleMergeAbort)).mount();
        routes.newRoute("/branch-prune").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleBranchPrune).mount();
        routes.newRoute("/ignored-changes").method(HttpMethod.GET).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.READ).nocache()
                .handler(this::handleIgnoredChanges).mount();
        routes.newRoute("/ignored-changes-ack").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleIgnoredChangesAck).mount();
        routes.newRoute("/config-match-remote").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(loads(this::handleMatchRemote)).mount();
        routes.newRoute("/branch-prs-settings").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleBranchPrsSettings).mount();
        routes.newRoute("/branch-prs").method(HttpMethod.GET).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.READ).nocache()
                .handler(this::handleBranchPrs).mount();
        routes.newRoute("/project-fetch").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleProjectFetch).mount();
        routes.newRoute("/project-pull").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(loads(this::handleProjectPull)).mount();
        routes.newRoute("/project-push").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleProjectPush).mount();
        routes.newRoute("/config-pull").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(loads(this::handleConfigPull)).mount();
        routes.newRoute("/config-join").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(loads(this::handleConfigJoin)).mount();
        routes.newRoute("/project-add-peek").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleProjectAddPeek).mount();
        routes.newRoute("/project-add").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(loads(scoped(this::handleProjectAdd))).mount();
        routes.newRoute("/audit").method(HttpMethod.GET).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.READ).nocache()
                .handler(this::handleGetAudit).mount();
        routes.newRoute("/audit").method(HttpMethod.POST).type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .handler(this::handleSaveAudit).mount();
    }

    private static long optId(JsonObject body, String key) {
        return body.has(key) && !body.get(key).isJsonNull() ? body.get(key).getAsLong() : 0L;
    }

    /** Add from repository, step one: the repository's branches and a suggested project name. */
    private Object handleProjectAddPeek(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            GatewayScriptModule.RepoPeek p = scriptModule.peekRepository(optString(body, "url"),
                    optString(body, "branch"), actor(req), optId(body, "sshKeyId"), optId(body, "httpsCredentialId"));
            JsonObject o = new JsonObject();
            JsonArray branches = new JsonArray();
            p.branches().forEach(branches::add);
            o.add("branches", branches);
            o.addProperty("defaultBranch", p.defaultBranch());
            o.addProperty("suggestedName", p.suggestedName());
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /**
     * Add a project the gateway does not have from its repository: {@code url}, {@code branch}
     * (blank: the remote's default), {@code name}, a credential, and optionally a delivery.
     */
    private Object handleProjectAdd(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            String name = optString(body, "name");
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("A project name is required.");
            }
            name = name.trim();
            String delivery = body.has("delivery") ? checkDelivery(body) : null;
            long ssh = optId(body, "sshKeyId");
            long https = optId(body, "httpsCredentialId");
            String[] r = scriptModule.addProjectFromRepository(name, optString(body, "url"),
                    optString(body, "branch"), actor(req), ssh, https);
            if (ssh > 0 || https > 0) {
                CredentialCheck.checkSoon(ssh > 0 ? "SSH" : "HTTPS", ssh > 0 ? ssh : https);
            }
            if (delivery != null && !delivery.equals("off")) {
                if (!body.has("branch") || optString(body, "branch") == null || optString(body, "branch").isBlank()) {
                    body.addProperty("branch", r[0]);
                }
                applyDelivery(body, name, delivery, actor(req));
            }
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("project", name);
            o.addProperty("branch", r[0]);
            o.addProperty("commit", r[1]);
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** The audit setting: on/off, the chosen profile (blank: the gateway's), and the choices. */
    private Object handleGetAudit(RequestContext req, HttpServletResponse resp) {
        try {
            com.operametrix.ignition.git.records.GitAuditRecord.Config c =
                    com.operametrix.ignition.git.records.GitAuditRecord.get();
            JsonObject o = new JsonObject();
            o.addProperty("enabled", c.on());
            o.addProperty("profile", c.profileOrBlank());
            o.addProperty("gatewayHasProfile", GitAudit.gatewayHasProfile());
            JsonArray profiles = new JsonArray();
            GitAudit.available().forEach(profiles::add);
            o.add("profiles", profiles);
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    private Object handleSaveAudit(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            boolean enabled = !body.has("enabled") || body.get("enabled").isJsonNull() || body.get("enabled").getAsBoolean();
            String profile = optString(body, "profile");
            profile = profile == null ? "" : profile.trim();
            if (!profile.isEmpty() && !GitAudit.available().contains(profile)) {
                throw new IllegalArgumentException("There is no audit profile '" + profile + "' on this gateway.");
            }
            // Written to the profile in use before the change, so turning auditing off is on record.
            GitAudit.record(GitAudit.AUDIT, actor(req), null, null, null,
                    enabled ? "audit profile " + (profile.isEmpty() ? "of the gateway" : profile) : "auditing off");
            com.operametrix.ignition.git.records.GitAuditRecord.save(
                    new com.operametrix.ignition.git.records.GitAuditRecord.Config(enabled, profile));
            return ok();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /**
     * The installed module's version, as the release carries it. The build appends a timestamp so
     * every build counts as an upgrade, and the platform renders that as
     * {@code 3.7.0 (b2026092110)} — neither the build number nor a fourth segment means anything to
     * a reader, so both are trimmed off.
     */
    private String moduleVersion() {
        try {
            String full = context.getModuleManager().getActiveModules().stream()
                    .filter(m -> GitRunnerRecord.MODULE_ID.equals(m.getId()))
                    .findFirst()
                    .map(m -> m.getVersion().toString())
                    .orElse("");
            int space = full.indexOf(' ');
            String number = space > 0 ? full.substring(0, space) : full;
            String[] parts = number.split("\\.");
            return parts.length > 3
                    ? String.join(".", parts[0], parts[1], parts[2]) : number;
        } catch (Exception e) {
            logger.debug("Could not read the module version.", e);
            return "";
        }
    }

    /**
     * The one-time 3.7.0 clear: every runner mode forgotten and every scheduled sync disabled, so
     * no project delivers until somebody picks its delivery. Reported on the Logs tab as well as
     * the gateway log — a gateway that quietly stopped deploying would be worse than the problem.
     */
    private void clearAssignedDeliveries() {
        List<String> runnerModes = GitRunnerRecord.clearAssignedDeliveries();
        if (runnerModes == null) {
            return;
        }
        List<String> syncs = new ArrayList<>();
        for (GitSyncRecord sync : GitSyncRecord.listEnabled()) {
            sync.setEnabled(false);
            sync.save();
            syncs.add(sync.getProject());
        }
        List<String> all = new ArrayList<>(runnerModes);
        all.addAll(syncs);
        if (all.isEmpty()) {
            return;
        }
        logger.info("Cleared the deliveries an earlier version assigned ({}). Each project is Off"
                + " until its delivery is chosen on the Projects tab.", String.join(", ", all));
        GitEvents.fire(GitEvent.of("delivery").config()
                .message("Deliveries an earlier version assigned were cleared — choose each"
                        + " project's delivery on the Projects tab")
                .files(all)
                .success());
    }

    private Object handleStatus(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject o = new JsonObject();
            boolean init = DataDirGitManager.isInitialized();
            o.addProperty("initialized", init);
            // Every tab is drawn after this call, so it is what puts the module's version on the
            // page. Nothing else the UI fetches is both unconditional and uncached.
            o.addProperty("version", moduleVersion());
            o.addProperty("layout", GitManager.combined() ? "combined" : "separate");
            o.add("policy", policyJson());
            // Every mode created here, active or not: the drawers' Create Override offers each.
            JsonArray modes = new JsonArray();
            ModeStore.modes().forEach(modes::add);
            o.add("modes", modes);
            JsonArray changes = new JsonArray();
            boolean dirty = false;
            if (init) {
                List<DataDirGitManager.ConfigChange> list = DataDirGitManager.getStatus();
                dirty = !list.isEmpty();
                for (DataDirGitManager.ConfigChange c : list) {
                    JsonObject co = new JsonObject();
                    co.addProperty("path", c.path());
                    co.addProperty("type", c.type());
                    changes.add(co);
                }
            }
            o.addProperty("dirty", dirty);
            o.add("changes", changes);
            // A merge left open in the gateway repository (a Designer closed mid-conflict) blocks
            // config commits and pulls until it is completed or aborted.
            String busy = DataDirGitManager.midOperationNow();
            if (busy != null) {
                o.addProperty("midOperation", busy);
            }
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    private Object handleAbortMerge(RequestContext req, HttpServletResponse resp) {
        try {
            PageMerge.Aborted a = DataDirGitManager.abortOpenMerge(actor(req));
            String[] hb = DataDirGitManager.headAndBranch();
            GitEvents.fire(GitEvent.of(GitEvent.PULL).config().user(actor(req))
                    .branch(hb[1]).commit(hb[0]).message("Aborted the merge left open in the gateway repository")
                    .success());
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("backup", a.backup());
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** Repository layout switch: {@code {"layout":"separate"|"combined","restoreHistory":bool}}. */
    private Object handleSaveLayout(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            String layout = optString(body, "layout");
            if (!"separate".equals(layout) && !"combined".equals(layout)) {
                throw new RuntimeException("Unknown layout '" + layout + "'.");
            }
            LayoutSwitch.Result r = DataDirGitManager.switchLayout("combined".equals(layout)
                    ? RepoLocator.Layout.COMBINED : RepoLocator.Layout.SEPARATE, optBool(body, "restoreHistory"),
                    optBool(body, "archiveLeftovers"), webUser(req).orElse(null));
            JsonObject o = new JsonObject();
            GitAudit.record(GitAudit.LAYOUT, actor(req), null,
                    DataDirGitManager.headAndBranch()[1], DataDirGitManager.headAndBranch()[0],
                    "to " + layout + (optBool(body, "restoreHistory") ? ", project history restored" : ""));
            o.addProperty("ok", true);
            o.addProperty("layout", layout);
            o.addProperty("projects", r.projects().size());
            o.addProperty("restored", r.restored().size());
            o.addProperty("archived", r.archived().size());
            if (!"combined".equals(layout)) {
                // A new repository has no remote, so a Sync delivery kept from before would fail on
                // every interval until one is set.
                List<String> noRemote = new ArrayList<>();
                for (GitSyncRecord sync : GitSyncRecord.listEnabled()) {
                    try {
                        String url = GitManager.getRemoteUrl(GitManager.repoFor(sync.getProject()).root(),
                                sync.getRemoteName());
                        if (url == null || url.isBlank()) {
                            noRemote.add(sync.getProject());
                        }
                    } catch (Exception e) {
                        noRemote.add(sync.getProject());
                    }
                }
                if (!noRemote.isEmpty()) {
                    o.addProperty("warning", "Sync delivery is on for " + String.join(", ", noRemote)
                            + ", but the repository has no remote now. Add one in the Designer's Remotes,"
                            + " or set the delivery to Off on the Projects tab.");
                }
            }
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }


    /**
     * The commit graph for one repository: {@code ?project=<name>} (in Combined, the gateway
     * repository with commits outside {@code projects/<name>/} flagged) or {@code ?repo=config}.
     */
    /**
     * The host's open-a-pull-request page for the checked-out branch, only once it is pushed and
     * is not the default branch; null otherwise (nothing to open).
     */
    private static CompareLink.Link compareLink(org.eclipse.jgit.lib.Repository repo, String branch, String defaultBase)
            throws java.io.IOException {
        if (branch == null || defaultBase == null || !defaultBase.startsWith("origin/")) {
            return null;
        }
        String base = defaultBase.substring("origin/".length());
        org.eclipse.jgit.lib.Ref pushed = repo.exactRef("refs/remotes/origin/" + branch);
        org.eclipse.jgit.lib.Ref baseRef = repo.exactRef("refs/remotes/" + defaultBase);
        String uri = repo.getConfig().getString("remote", "origin", "url");
        if (branch.equals(base) || pushed == null || baseRef == null || uri == null) {
            return null;
        }
        List<String> subjects = CompareLink.subjects(repo, pushed.getObjectId(), baseRef.getObjectId());
        if (subjects.isEmpty()) {
            return null;
        }
        return CompareLink.build(uri, com.operametrix.ignition.git.records.GitPolicyRecord.get().gitHubHosts(), base,
                branch, subjects.get(0),
                CompareLink.bodyOf(subjects));
    }

    private Object handleBranchGraph(RequestContext req, HttpServletResponse resp) {
        try {
            String project = req.getParameter("project");
            boolean config = "config".equals(req.getParameter("repo"));
            int limit = Math.max(1, Math.min(GitManager.MAX_LOG,
                    parseInt(req.getParameter("limit"), BranchGraph.DEFAULT_LIMIT)));
            boolean combined = GitManager.combinedFor(config ? null : project);
            Path root;
            String prefix = null;
            Map<String, String> guarded;
            if (config) {
                root = GitManager.getDataFolderPath();
                guarded = gatewayGuarded();
            } else {
                if (project == null || project.isBlank()) {
                    throw new RuntimeException("A project or repo=config is required.");
                }
                RepoLocator.Repo repo = GitManager.repoFor(project.trim());
                root = repo.root();
                if (repo.scoped()) {
                    prefix = repo.prefix();
                    guarded = gatewayGuarded();
                } else {
                    guarded = new HashMap<>();
                    GitSyncRecord sync = GitSyncRecord.findByProject(project.trim());
                    if (sync != null && sync.isEnabled() && !sync.getBranch().isBlank()) {
                        guarded.put(sync.getBranch(), "sync");
                    }
                }
            }
            if (!java.nio.file.Files.isDirectory(root.resolve(".git"))) {
                throw new RuntimeException(config || combined
                        ? "The gateway repository is not initialised."
                        : "Project '" + project + "' is not under version control.");
            }
            BranchGraph.Result r;
            String defaultBase;
            CompareLink.Link compare = null;
            int[] activity;
            try (org.eclipse.jgit.api.Git git = GitManager.getGit(root)) {
                r = BranchGraph.build(git, limit, prefix, guarded);
                activity = BranchGraph.activity(git.getRepository(), prefix, java.time.Instant.now(),
                        ACTIVITY_DAYS);
                defaultBase = BranchHygiene.defaultBase(git.getRepository());
                compare = compareLink(git.getRepository(), r.branch(), defaultBase);
            }
            JsonObject o = new JsonObject();
            o.addProperty("layout", combined ? "combined" : "separate");
            o.addProperty("scope", config ? "config" : combined ? "gateway" : "project");
            o.addProperty("branch", r.branch());
            o.addProperty("headSha", r.headSha());
            o.addProperty("lanes", r.lanes());
            o.addProperty("truncated", r.truncated());
            o.addProperty("filtered", prefix != null);
            o.addProperty("pruneMergedOnFetch", ConfigSync.pruneMergedOnFetch());
            o.addProperty("defaultBase", defaultBase);
            if (compare != null) {
                JsonObject co = new JsonObject();
                co.addProperty("url", compare.url());
                co.addProperty("host", compare.host());
                co.addProperty("reason", compare.reason());
                o.add("compare", co);
            }
            JsonArray commits = new JsonArray();
            for (BranchGraph.Commit c : r.commits()) {
                JsonObject co = new JsonObject();
                co.addProperty("sha", c.sha());
                co.addProperty("shortSha", c.shortSha());
                JsonArray parents = new JsonArray();
                c.parents().forEach(parents::add);
                co.add("parents", parents);
                co.addProperty("author", c.author());
                co.addProperty("time", c.time());
                co.addProperty("subject", c.subject());
                co.addProperty("lane", c.lane());
                co.addProperty("touches", c.touches());
                commits.add(co);
            }
            o.add("commits", commits);
            JsonArray edges = new JsonArray();
            for (BranchGraph.Edge e : r.edges()) {
                JsonObject eo = new JsonObject();
                eo.addProperty("from", e.from());
                eo.addProperty("fromLane", e.fromLane());
                eo.addProperty("to", e.to());
                eo.addProperty("toLane", e.toLane());
                eo.addProperty("lane", e.lane());
                edges.add(eo);
            }
            o.add("edges", edges);
            JsonArray refs = new JsonArray();
            for (BranchGraph.RefInfo f : r.refs()) {
                JsonObject fo = new JsonObject();
                fo.addProperty("name", f.name());
                fo.addProperty("type", f.type());
                fo.addProperty("sha", f.sha());
                fo.addProperty("head", f.head());
                refs.add(fo);
            }
            o.add("refs", refs);
            JsonArray branches = new JsonArray();
            for (BranchGraph.Branch b : r.branches()) {
                JsonObject bo = new JsonObject();
                bo.addProperty("name", b.info().name());
                bo.addProperty("upstream", b.info().upstream());
                bo.addProperty("gone", b.info().gone());
                bo.addProperty("ahead", b.info().ahead());
                bo.addProperty("behind", b.behind());
                bo.addProperty("merged", b.info().merged());
                bo.addProperty("mergedInto", b.mergedInto());
                bo.addProperty("protectedReason", b.info().protectedReason());
                bo.addProperty("sha", b.sha());
                bo.addProperty("subject", b.subject());
                bo.addProperty("time", b.time());
                branches.add(bo);
            }
            o.add("branches", branches);
            JsonArray days = new JsonArray();
            for (int n : activity) {
                days.add(n);
            }
            o.add("activity", days);
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    // History's commit activity chart: twelve weeks, a count a day.
    private static final int ACTIVITY_DAYS = 84;

    /**
     * The repository a History tab read names: {@code ?project=} through {@code repoFor} (the name
     * checked by SafePaths; in Combined a prefix of the gateway repository), else the gateway
     * repository whole, as {@code /branch-graph?repo=config} draws it.
     */
    static RepoLocator.Repo readRepo(RequestContext req) {
        String project = req.getParameter("project");
        RepoLocator.Repo repo = project == null
                ? new RepoLocator.Repo(GitManager.getDataFolderPath(), "")
                : GitManager.repoFor(project.trim());
        if (!java.nio.file.Files.isDirectory(repo.root().resolve(".git"))) {
            throw new IllegalArgumentException(project == null || repo.scoped()
                    ? "The gateway repository is not initialised."
                    : "Project '" + project.trim() + "' is not under version control.");
        }
        return repo;
    }

    private Object handleLogSearch(RequestContext req, HttpServletResponse resp) {
        try {
            RepoLocator.Repo repo = readRepo(req);
            LogSearch.Field field = LogSearch.field(req.getParameter("field"));
            List<String> shas;
            try (org.eclipse.jgit.api.Git git = GitManager.getGit(repo.root())) {
                shas = LogSearch.search(git, field, req.getParameter("q"), repo.prefix());
            }
            JsonObject o = new JsonObject();
            o.addProperty("field", field.name().toLowerCase(java.util.Locale.ROOT));
            JsonArray arr = new JsonArray();
            shas.forEach(arr::add);
            o.add("shas", arr);
            o.addProperty("truncated", shas.size() >= LogSearch.MAX);
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    private Object handleStashes(RequestContext req, HttpServletResponse resp) {
        try {
            RepoLocator.Repo repo = readRepo(req);
            JsonArray arr = new JsonArray();
            try (org.eclipse.jgit.api.Git git = GitManager.getGit(repo.root())) {
                for (PageStash.Entry e : PageStash.entries(git, repo, req.getParameter("project") == null)) {
                    org.eclipse.jgit.revwalk.RevCommit c = e.commit();
                    JsonObject so = new JsonObject();
                    so.addProperty("ref", "stash@{" + e.index() + "}");
                    so.addProperty("sha", c.name());
                    so.addProperty("message", c.getShortMessage());
                    so.addProperty("time", java.time.Instant.ofEpochSecond(c.getCommitTime()).toString());
                    so.addProperty("files", e.files().size());
                    // In Combined the list is the gateway repository's, every project's and the config's.
                    so.addProperty("inScope", e.inScope());
                    arr.add(so);
                }
            }
            JsonObject o = new JsonObject();
            o.add("stashes", arr);
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /**
     * Who made a request: the signed-in page user's name, else the platform's actor (an API token,
     * a security zone). On 8.3 that is what {@code req.getActor()} returns; 2027's {@code getActor()}
     * gives a page user as {@code idp:<provider>:<path>:<name>} instead, while records, credential
     * owners and the Designer's RPC calls name the user, so the name is read first.
     */
    static String actor(RequestContext req) {
        return webUser(req).orElse(req.getActor());
    }

    /** The signed-in gateway user behind a page request, if there is one. */
    static java.util.Optional<String> webUser(RequestContext req) {
        return WebUiSession.find(req)
                .flatMap(s -> s.getUserContext().getWebAuthUser())
                .map(u -> u.getUserName());
    }

    /** Branches the gateway delivery follows, which a gateway-wide repository must keep. */
    static Map<String, String> gatewayGuarded() {
        Map<String, String> out = new HashMap<>();
        ConfigSync.Settings gw = ConfigSync.get();
        if (!ConfigSync.MODE_OFF.equals(gw.mode()) && !gw.branch().isBlank()) {
            out.put(gw.branch(), "delivery");
        }
        return out;
    }

    /**
     * Switch the branch of one repository ({@code project} or {@code repo: "config"}). Refuses,
     * with the files, when uncommitted work would be affected; never stashes.
     */
    /**
     * The name a repository's lone {@code master} should take to match its remote: {@code wanted},
     * else (no branch configured) {@code main} when origin has main and no master. Null when there
     * is nothing to offer or the repository cannot be read.
     */
    private static String renameTarget(Path root, String wanted) {
        if (!java.nio.file.Files.isDirectory(root.resolve(".git"))) {
            return null;
        }
        try (org.eclipse.jgit.api.Git git = GitManager.getGit(root)) {
            org.eclipse.jgit.lib.Repository r = git.getRepository();
            String w = wanted;
            if (w == null || w.isBlank()) {
                w = r.exactRef("refs/remotes/origin/main") != null
                        && r.exactRef("refs/remotes/origin/master") == null ? "main" : null;
            }
            return MasterRename.target(r, w);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * A repository made before 4.2.0 sits on a lone {@code master} while its remote's branch is
     * {@code main}, so the page read "Remote sync (master → main)" as if the module had the branch
     * wrong. Renamed here, where the page first sees it, with a line on the Logs tab. Returns the
     * name still to offer on the Rename button: only when the policy forbids branch changes or the
     * rename failed. MasterRename leaves anything but a lone, checked-out master alone, and a
     * delivery that follows master by name keeps it.
     *
     * @param project the project, or null for the gateway repository
     */
    static String autoRenameMaster(Path root, String wanted, String project) {
        String to = renameTarget(root, wanted);
        if (to == null) {
            return null;
        }
        try {
            PolicyGate.check(PolicyGate.Action.BRANCH_SWITCH);
        } catch (Exception refused) {
            return to;
        }
        try {
            synchronized (project == null ? DataDirGitManager.lock() : GitManager.lockFor(GitManager.repoFor(project))) {
                try (org.eclipse.jgit.api.Git git = GitManager.getGit(root)) {
                    if (MasterRename.target(git.getRepository(), to) == null) {
                        return null;
                    }
                    MasterRename.rename(git, to, "origin");
                }
            }
            GitEvents.fire(GitEvent.of(GitEvent.CHECKOUT).project(project == null ? "" : project).user("gateway")
                    .branch(to).message("Renamed local master to " + to + " to match the remote").success());
            return null;
        } catch (Exception e) {
            // The page asks every few seconds: say it once per repository, not on every poll.
            if (RENAME_WARNED.add(root.toString())) {
                LoggerFactory.getLogger(GatewayHook.class).warn("Could not rename local master to {}{}: {}", to,
                        project == null ? "" : " in project " + project, e.getMessage());
            }
            return to;
        }
    }

    private static final java.util.Set<String> RENAME_WARNED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Rename local master to the remote's branch name: {@code project}, or {@code repo:"config"}. */
    private Object handleRenameMaster(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            PolicyGate.check(PolicyGate.Action.BRANCH_SWITCH);
            String project = optString(body, "project");
            boolean gateway = "config".equals(optString(body, "repo")) || GitManager.combinedFor(project);
            Path root;
            String to;
            if (gateway) {
                root = GitManager.getDataFolderPath();
                GitConfigRemoteRecord remote = GitConfigRemoteRecord.get();
                to = renameTarget(root, remote == null ? null : remote.getBranch());
            } else {
                if (project == null || project.isBlank()) {
                    throw new RuntimeException("A project or repo=config is required.");
                }
                root = GitManager.repoFor(project.trim()).root();
                GitSyncRecord sync = GitSyncRecord.findByProject(project.trim());
                to = renameTarget(root, sync != null && sync.isEnabled() && !sync.getBranch().isBlank()
                        ? sync.getBranch() : null);
            }
            if (to == null) {
                throw new RuntimeException("Nothing to rename: the repository is not on a lone master branch"
                        + " behind a remote with another name.");
            }
            synchronized (gateway ? DataDirGitManager.lock() : GitManager.lockFor(GitManager.repoFor(project.trim()))) {
                try (org.eclipse.jgit.api.Git git = GitManager.getGit(root)) {
                    MasterRename.rename(git, to, "origin");
                }
            }
            GitEvents.fire(GitEvent.of(GitEvent.CHECKOUT).project(gateway ? "" : project)
                    .user(webUser(req).orElse("Versioning page")).branch(to)
                    .message("Renamed local master to " + to).success());
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("branch", to);
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    private Object handleBranchCheckout(RequestContext req, HttpServletResponse resp) {
        String project = null;
        boolean config = false;
        String branch = null;
        String who = webUser(req).orElse("Versioning page");
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            project = optString(body, "project");
            config = "config".equals(optString(body, "repo"));
            branch = optString(body, "branch");
            PolicyGate.check(PolicyGate.Action.BRANCH_SWITCH);
            if (branch == null || branch.isBlank()) {
                throw new RuntimeException("A branch is required.");
            }
            if (!config && (project == null || project.isBlank())) {
                throw new RuntimeException("A project or repo=config is required.");
            }
            branch = branch.trim();
            boolean gateway = config || GitManager.combinedFor(project);
            Path root = gateway ? GitManager.getDataFolderPath() : GitManager.repoFor(project.trim()).root();
            if (!java.nio.file.Files.isDirectory(root.resolve(".git"))) {
                throw new RuntimeException("That repository is not initialised.");
            }

            String followed;
            String where;
            if (gateway) {
                ConfigSync.Settings gw = ConfigSync.get();
                followed = ConfigSync.MODE_OFF.equals(gw.mode()) ? null : gw.branch();
                where = "Configure versioning > Delivery";
            } else {
                GitSyncRecord sync = GitSyncRecord.findByProject(project.trim());
                followed = sync != null && sync.isEnabled() ? sync.getBranch() : null;
                where = "the Projects tab (Edit > Delivery)";
            }

            BranchSwitch.Result r;
            // The host is asked about protection before the lock: under it the first answer is not
            // awaited, and a branch not yet known is held rather than committed onto.
            if (gateway) {
                DataDirGitManager.protectedReason();
            }
            // Separate: the project's own lock, which its Designer and sync timer take too.
            synchronized (gateway ? DataDirGitManager.lock() : GitManager.lockFor(GitManager.repoFor(project.trim()))) {
                if (gateway) {
                    DataDirGitManager.refuseMidOperation();
                }
                ConfigAutoCommitter.hold(30_000);
                // Pending changes on a protected branch are carried to the new one, not committed here.
                boolean held = gateway && DataDirGitManager.autoCommitHeld();
                try (org.eclipse.jgit.api.Git git = GitManager.getGit(root)) {
                    r = BranchSwitch.switchTo(git, branch, followed, where, gateway, DIRTY,
                            held ? null : () -> DataDirGitManager.commitAllIfDirty(
                                    "Config changes before switching branch"));
                }
            }

            JsonObject o = new JsonObject();
            o.addProperty("ok", r.ok());
            o.addProperty("message", r.message());
            if (!r.ok()) {
                o.addProperty("refused", r.refused());
                JsonArray files = new JsonArray();
                r.files().forEach(files::add);
                o.add("files", files);
                return o.toString();
            }
            o.addProperty("branch", r.branch());

            // Only a real switch changes files; "already on it" must not rescan.
            if (!r.message().startsWith("Already")) {
                if (gateway) {
                    // The gateway regenerates files for what the new branch brings back (tag groups for
                    // a provider); let that settle before looking for changes.
                    ConfigAutoCommitter.settle();
                    DataDirGitManager.applyConfigToRunningGateway();
                    if (!config) {
                        DataDirGitManager.applyProjects(null);
                    } else if (GitManager.combined()) {
                        DataDirGitManager.applyProjects(null);
                    }
                } else {
                    GitProjectManager.importProject(project.trim());
                }
                GitEvent.Builder ev = GitEvent.of(GitEvent.CHECKOUT).user(who).branch(r.branch())
                        .message("Switched to '" + r.branch() + "'" + (r.created() ? " (new tracking branch)" : "")
                                + (gateway ? " for the whole gateway repository" : ""));
                GitEvents.fire((gateway ? ev.config() : ev.project(project.trim())).success());
                org.eclipse.jgit.lib.ObjectId head;
                try (org.eclipse.jgit.api.Git g = GitManager.getGit(root)) {
                    head = g.getRepository().resolve("HEAD");
                }
                GitAudit.record(GitAudit.BRANCH, who, config ? null : project.trim(), r.branch(),
                        head == null ? "" : head.getName(), gateway ? "whole gateway repository" : "");
            }
            return o.toString();
        } catch (Exception e) {
            GitEvents.fire((config ? GitEvent.of(GitEvent.CHECKOUT).config()
                    : GitEvent.of(GitEvent.CHECKOUT).project(project == null ? "" : project.trim()))
                    .user(who).branch(branch == null ? "" : branch).failure(GitEvents.reason(e)));
            return error(resp, e);
        }
    }

    private static final BranchSwitch.Dirty DIRTY = new BranchSwitch.Dirty() {
        public java.util.Set<String> real(org.eclipse.jgit.lib.Repository repo, org.eclipse.jgit.api.Status s) {
            return IgnitionReformat.realChanges(repo, s);
        }

        public java.util.Set<String> reformatted(org.eclipse.jgit.lib.Repository repo, org.eclipse.jgit.api.Status s) {
            return IgnitionReformat.reformatted(repo, s);
        }
    };

    /** Ahead/behind of a repository's checked-out branch against its upstream; null with none. */
    static int[] aheadBehind(Path root) {
        try (org.eclipse.jgit.api.Git git = GitManager.getGit(root)) {
            org.eclipse.jgit.lib.Repository repo = git.getRepository();
            String b = repo.getBranch();
            org.eclipse.jgit.lib.BranchTrackingStatus st = org.eclipse.jgit.lib.BranchTrackingStatus.of(repo, b);
            return st == null ? null : new int[]{st.getAheadCount(), st.getBehindCount()};
        } catch (Exception e) {
            return null;
        }
    }

    private Object handleCsrf(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject o = new JsonObject();
            WebUiSession.find(req).ifPresent(s -> o.addProperty("token", s.getCsrfToken()));
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    private Object handleHistory(RequestContext req, HttpServletResponse resp) {
        try {
            int skip = parseInt(req.getParameter("skip"), 0);
            int limit = Math.max(1, Math.min(GitManager.MAX_LOG, parseInt(req.getParameter("limit"), 25)));
            if (req.getParameter("project") != null) {
                return projectHistory(readRepo(req), skip, limit);
            }
            List<String[]> commits = DataDirGitManager.history(skip, limit);
            boolean remoteConfigured = GitConfigRemoteRecord.get() != null;
            String[] pointers = DataDirGitManager.pointerHashes();
            JsonArray arr = new JsonArray();
            for (String[] c : commits) {
                JsonObject co = new JsonObject();
                co.addProperty("hash", c[0]);
                co.addProperty("shortHash", c[1]);
                co.addProperty("author", c[2]);
                co.addProperty("date", c[3]);
                co.addProperty("message", c[4]);
                co.addProperty("refs", c[5]);
                arr.add(co);
            }
            JsonObject o = new JsonObject();
            o.add("commits", arr);
            o.addProperty("remoteConfigured", remoteConfigured);
            // Ref pointers: which single commit the local and remote branch tips point at.
            o.addProperty("localHead", pointers[0]);
            o.addProperty("remoteHead", pointers[1]);
            o.addProperty("hasMore", commits.size() == limit);
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** A project's commits, from its own repository or, in Combined, those touching its folder. */
    private static String projectHistory(RepoLocator.Repo repo, int skip, int limit) {
        List<String[]> commits = GitManager.getCommitLog(repo, skip, limit);
        JsonArray arr = new JsonArray();
        for (String[] c : commits) {
            JsonObject co = new JsonObject();
            co.addProperty("hash", c[0]);
            co.addProperty("shortHash", c[1]);
            co.addProperty("author", c[2]);
            co.addProperty("date", c[3]);
            co.addProperty("message", c[4]);
            co.addProperty("refs", c[5]);
            arr.add(co);
        }
        JsonObject o = new JsonObject();
        o.add("commits", arr);
        o.addProperty("hasMore", commits.size() == limit);
        return o.toString();
    }

    private Object handleCommitFiles(RequestContext req, HttpServletResponse resp) {
        try {
            String hash = req.getParameter("hash");
            boolean forProject = req.getParameter("project") != null;
            RepoLocator.Repo repo = forProject ? readRepo(req) : null;
            List<String> entries = forProject
                    ? GitManager.getCommitFileList(repo.root(), hash)
                    : DataDirGitManager.commitFiles(hash);
            JsonArray arr = new JsonArray();
            for (String entry : entries) {
                int idx = entry.indexOf(':');
                String path = idx >= 0 ? entry.substring(idx + 1) : entry;
                // In Combined the commit may change config and other projects too: only this
                // project's files, project-relative, as the Designer gets them.
                if (forProject && !repo.contains(path)) {
                    continue;
                }
                JsonObject fo = new JsonObject();
                fo.addProperty("changeType", idx >= 0 ? entry.substring(0, idx) : "");
                fo.addProperty("path", forProject ? repo.toProjectPath(path) : path);
                arr.add(fo);
            }
            JsonObject o = new JsonObject();
            o.add("files", arr);
            // History's commit detail: the whole message, not just the graph's subject line.
            java.nio.file.Path root = forProject ? repo.root() : GitManager.getDataFolderPath();
            try (org.eclipse.jgit.api.Git git = GitManager.getGit(root);
                 org.eclipse.jgit.revwalk.RevWalk walk = new org.eclipse.jgit.revwalk.RevWalk(git.getRepository())) {
                org.eclipse.jgit.lib.ObjectId id = hash == null ? null : git.getRepository().resolve(hash);
                if (id != null) {
                    org.eclipse.jgit.revwalk.RevCommit c = walk.parseCommit(id);
                    JsonObject co = new JsonObject();
                    co.addProperty("sha", c.name());
                    co.addProperty("author", c.getAuthorIdent().getName());
                    co.addProperty("email", c.getAuthorIdent().getEmailAddress());
                    co.addProperty("time", c.getAuthorIdent().getWhenAsInstant().toString());
                    co.addProperty("message", c.getFullMessage());
                    o.add("commit", co);
                }
            }
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    private Object handleFileDiff(RequestContext req, HttpServletResponse resp) {
        try {
            String hash = req.getParameter("hash");
            String path = req.getParameter("path");
            if (req.getParameter("project") != null) {
                RepoLocator.Repo repo = readRepo(req);
                if (hash == null || hash.isBlank()) {
                    throw new IllegalArgumentException("A commit is required for a project's file diff.");
                }
                // toRepoPath refuses a path outside the project (a leading /) in Combined.
                List<String> d = GitManager.getCommitFileDiffContent(repo.root(), hash,
                        repo.toRepoPath(SafePaths.repoPath(path)));
                return fileDiffJson(path, d.get(0), d.get(1));
            }
            List<String> diff = DataDirGitManager.fileDiff(hash, path);
            return fileDiffJson(path, diff.size() > 0 ? diff.get(0) : "", diff.size() > 1 ? diff.get(1) : "");
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    // old and new text; a Perspective view also gets components, its change by component.
    private static String fileDiffJson(String path, String oldText, String newText) {
        JsonObject o = new JsonObject();
        o.addProperty("old", oldText);
        o.addProperty("new", newText);
        List<ViewDiff.Component> components = ViewDiff.isView(path) ? ViewDiff.compare(oldText, newText) : null;
        if (components != null) {
            o.add("components", ViewDiff.toJson(components));
        }
        return o.toString();
    }

    private Object handleRestore(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            String hash = body != null && body.has("hash") && !body.get("hash").isJsonNull()
                    ? body.get("hash").getAsString() : null;
            if (hash == null || hash.isEmpty()) {
                throw new RuntimeException("Missing commit hash.");
            }
            DataDirGitManager.restoreToCommit(hash, actor(req));
            String[] hb = DataDirGitManager.headAndBranch();
            GitAudit.record(GitAudit.RESTORE, actor(req), null, hb[1], hash,
                    "config restored to this commit");
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("applied", true);
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    private Object handleInit(RequestContext req, HttpServletResponse resp) {
        try {
            DataDirGitManager.initRepo();
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("initialized", true);
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /**
     * Fetch the configured remote and bring config to its HEAD — used to pull committed changes,
     * and to re-attach + recover after a gateway-backup restore (which drops {@code .git} but keeps
     * the remote record). See {@link DataDirGitManager#updateFromRemote()}.
     */
    private Object handleUpdateFromRemote(RequestContext req, HttpServletResponse resp) {
        try {
            String hash = DataDirGitManager.updateFromRemote();
            GitAudit.record(GitAudit.RESTORE, actor(req), null,
                    DataDirGitManager.headAndBranch()[1], hash, "config updated from the remote");
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("hash", hash);
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    private Object handleSaveConfigDelivery(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            if (GitConfigRemoteRecord.get() == null) {
                throw new RuntimeException("Set the config repository remote first.");
            }
            int interval = body.has("intervalSeconds") && !body.get("intervalSeconds").isJsonNull()
                    ? body.get("intervalSeconds").getAsInt() : ConfigSync.DEFAULT_INTERVAL_SECONDS;
            PolicyGate.checkDelivery(optString(body, "mode"));
            ConfigSync.save(optString(body, "mode"), optString(body, "branch"), interval);
            return ok();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    private Object handleConfigSyncNow(RequestContext req, HttpServletResponse resp) {
        try {
            return syncOutcome(ConfigSync.syncNowWaiting());
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    private static int parseInt(String s, int def) {
        try {
            return s == null ? def : Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }
}

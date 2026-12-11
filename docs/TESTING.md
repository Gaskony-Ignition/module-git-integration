# Testing

`./gradlew test` runs the gateway's unit tests (branches, layout, Git ignore, policy, URLs, paths,
sync and delivery records) and the Designer's panels and actions against a mocked RPC. Everything that
needs a running gateway is in the regression suite. Unit tests are extra: no row of the action
inventory below counts as covered by one, because a mock stands in for the thing the row names.

## Designer unit tests

```bash
./gradlew :designer:test -x :web-ui:build
```

They run headless against a Mockito `GitScriptInterface`, with no gateway or display.
`DesignerFixture` sets `DesignerHook.rpc` and `context` (one project, one open editor tab, a frame
that answers `getWorkspace` and `updateProject` the way the Designer's does) and records every RPC
with the thread it ran on: each test class fails if any RPC ran on the EDT or any dialog was shown
off it. `JOptionPane`, `ErrorUtil` and the progress dialog are Mockito static and construction mocks
registered on the EDT (they are per-thread, so the fixture keeps that EDT alive).

They cover the actions (commit, push and force push, pull and its open-merge, unsaved-edit and
gone-branch paths, fetch, checkout, checkout commit, create, delete and revert), the policy
refusals that disable or refuse them, the Commit and History panels' wiring (commit kept on
failure and disabled while running, discard refused or failed, snapshots, amend, Load More), the
status poll (an exception, a switch on the gateway with and without unsaved edits, the local-switch
guard, a layout change), the change badges and their roll-up, the branch rows and the Remotes
form's credential list.

A Swing dialog cannot be built headless, so the popups themselves are not covered: their
callbacks in `GitActionManager` (Remotes add/edit/remove, credentials, merge conflicts, the branch
popup), more than one remote, and anything drawn on screen. The Designer smoke test below covers
those.

## Regression suite

```bash
rm -rf build/moduleContent && ./gradlew build
test/regression/run.sh gitreg            # any free rig slot name
```

`run.sh` schedules `rig-<name>` (or uses it if it is already up), installs
`build/GitIntegration-<version>.modl` (or `$MODL`) with the neutral fixtures `Example_A` and
`Example_B`, and starts five smart-HTTP git servers over TLS in two sidecar containers on the docker
bridge (a rig gateway cannot reach its host; `run.sh` removes the sidecars on exit): `dev` and `prod` (users `writer` and `reader`; a reader cannot push), `untrusted`
(a self-signed certificate), `redirect` (302 to `sink`, which is the second container) and `sink`.
Their test CA goes into the gateway JVM's truststore. Every request is logged with the
server and user, which is how the suite proves a credential reached only its own server.

It then runs `suite.js` in nine phases, in this order: `sep1` (Separate), `comb` (Combined), `sep2`
(Separate again, history restored), `sep3` (add a project from its repository, Fetch and Pull,
update from a branch, delete and prune branches, delete versioning and join a remote), `audit`,
`merged`, `modes` (core, then a restart in `Dev`, then in `Prod`), `sync` (ahead and behind a
protected main, Match remote, pending auto-commits, ignored changes) and `web` (`web.js`, the
Versioning page clicked in headless Chromium). They cover config versioning, projects and branches,
deliveries and the runner, per-mode records, and the security refusals (project names, file paths,
remote URLs, credential owners and hosts, TLS, redirects, an unreadable policy). `audit` sets a local audit
profile as the gateway's own and checks one row per essential action and none for a busy sync
loop. `merged` turns on Only deliver commits merged on GitHub: `run.sh` makes a throwaway GPG
key on the gateway's host, the gateway trusts it in place of GitHub's
(`-Dgitmodule.trustedSigningKeys` in `ignition.conf`, test gateways only), and the suite signs
commits with it. It prints a PASS/FAIL
table and exits 1 on any FAIL.

`modes` leaves the gateway restarted with `ignition.config.mode=Prod` in `ignition.conf`, and `sync`
and `web` then run in it. `web` begins by deleting the gateway's versioning, remote and credentials, so
it does not depend on what came before; whether `sync` and `web` behave after `modes` in one run has
not been checked at the time of writing (the default list gained them without a live run), so the
first full run is the check.

The `web` phase is the only thing that clicks the page. Routes in it are used to set a check up or to
read the result, never in place of the click: every check ends at the commit, file, git server request
or record the click should have produced.

The rig slot and the servers are always released. `--keep` leaves both up, and
`--only comb,sep2` re-runs some phases against that state; `--only web` runs the page checks alone. The admin password is read with
`rig pass` at run time; the server passwords are made per run and kept in
`~/.cache/rig/gitreg-<name>/` (0700) until the run ends.

Not scripted, and listed as uncovered in the inventory: the Designer against a real gateway (commit, push, pull, branch popup, revert author, and the audit rows
its push, pull, checkout, revert, remote and credential changes write) — smoke it by hand with the
`ignition:designer-drive` skill in both layouts.

## Suites

| Suite | Command |
| ----- | ------- |
| regression | `rm -rf build/moduleContent && ./gradlew build && test/regression/run.sh gitreg` |

The unit tests (`./gradlew test`) are not a suite here, since no inventory row is covered by them.
Record a pass with `modules/test-mark.sh <repo> regression`.

## Action inventory

One row per action a user or caller can take, listed from the code: the gateway routes in
`GatewayHook.mountRouteHandlers`, the methods of `GitScriptInterface`, the Designer's buttons, menus
and popups (`DesignerHook`, `GitActionManager`, the popup classes), the Versioning page's buttons and
forms (`web-ui/src/pages/GitConfig`) and the background jobs.

A row is covered only when a test does that action on the surface named and checks where it lands.
A route is covered by `suite.js` calling it against the real gateway and git servers, or by `web.js`
clicking the page that calls it; either way the check reads the commit, file, ref, request log or
record. Route rows that say "refusals" are covered for the refused cases only. A Designer row counts
only for a test that drives a real Designer against a real gateway; the Designer unit tests use a
mocked `GitScriptInterface`, so they are named after `uncovered` and do not count. The RPC layer is
not called by any test: `suite.js` fakes a Designer commit with shell git.

| Action | Surface | Test | Suite |
| ------ | ------- | ---- | ----- |
| GET /status (versioning state, policy, layout, modes) | Gateway REST | `test/regression/suite.js` "init config versioning" | regression |
| GET /csrf (CSRF token for the page) | Gateway REST | `test/regression/suite.js` login(): throws without a token, every POST check needs it | regression |
| GET /history (commit list) | Gateway REST | `test/regression/suite.js` "Changes settle, History lists it, file diff reads it" | regression |
| GET /commit-files (files in a commit) | Gateway REST | `test/regression/suite.js` "an internal user source never commits its users' password hashes" | regression |
| GET /file-diff (diff of one file) | Gateway REST | `test/regression/suite.js` "file-diff: absolute, .., .git and never-versioned paths refused"; web.js "History › a resource opens its diff" | regression |
| GET /remote (gateway remote, ahead and behind) | Gateway REST | `test/regression/suite.js` "config remote: push goes main → main, as writer, to dev" | regression |
| POST /remote (set the gateway remote) | Gateway REST | `test/regression/suite.js` "config remote: push goes main → main, as writer, to dev" | regression |
| POST /remote-remove | Gateway REST | `test/regression/web.js` "Remote › Remove remote… (confirmed)" | regression |
| POST /remote-test (test connection) | Gateway REST | `test/regression/suite.js` "untrusted TLS certificate refused, credential never sent", "redirect to another host not followed" (refusals; the success path is in web.js "Remote › Test connection") | regression |
| POST /push (push the gateway repository) | Gateway REST | `test/regression/suite.js` "config remote: push goes main → main, as writer, to dev" | regression |
| GET /credentials | Gateway REST | `test/regression/suite.js` "HTTPS credentials saved (writer, reader)" | regression |
| POST /credentials (add or edit a credential) | Gateway REST | `test/regression/suite.js` "HTTPS credentials saved (writer, reader)" | regression |
| POST /credential-remove | Gateway REST | `test/regression/suite.js` "credential added and removed write one row each" | regression |
| POST /credential-check (ask the host with a stored token) | Gateway REST | `test/regression/web.js` "Credentials › Check asks the remote with the stored token" | regression |
| POST /secret-ref (check a secret-provider reference) | Gateway REST | uncovered |  |
| POST /secret-providers (list secret providers) | Gateway REST | uncovered |  |
| GET /projects | Gateway REST | `test/regression/suite.js` "Branch column ↑1 ↓1" | regression |
| POST /project-init (version a project, local or with a remote) | Gateway REST | `test/regression/suite.js` "init Example_B locally, starts on main" | regression |
| POST /project-remote (set a project remote) | Gateway REST | `test/regression/suite.js` "link Example_A to its remote (Separate)" | regression |
| POST /project-images (choose the images folder) | Gateway REST | `test/regression/web.js` "Projects › Edit › Images folder, then Snapshot images now" | regression |
| POST /project-snapshot-images | Gateway REST | `test/regression/web.js` "Projects › Edit › Images folder, then Snapshot images now" | regression |
| POST /project-credential (attach a credential to a project) | Gateway REST | `test/regression/suite.js` "another user's credential cannot be attached" | regression |
| GET /events | Gateway REST | `test/regression/suite.js` "delivery blocked by policy answers 403; loosening it logs a warning" | regression |
| POST /events-clear | Gateway REST | `test/regression/web.js` "Logs › lists the events and Clear empties them" | regression |
| POST /delivery (project delivery mode) | Gateway REST | `test/regression/suite.js` "Sync — pull brings a remote commit in" | regression |
| POST /sync-now (project) | Gateway REST | `test/regression/suite.js` "Sync — pull brings a remote commit in" | regression |
| POST /abort-merge | Gateway REST | `test/regression/web.js` "Header › Abort merge… puts the files back" | regression |
| POST /restore (restore config to a commit) | Gateway REST | `test/regression/suite.js` "restore writes one row"; web.js "History › Restore this version brings a deleted resource back" | regression |
| POST /init (initialise config versioning) | Gateway REST | `test/regression/suite.js` "init config versioning" | regression |
| POST /config-delivery | Gateway REST | `test/regression/suite.js` "Sync — replace keeps a gateway-only project and warns" | regression |
| POST /config-sync-now | Gateway REST | `test/regression/suite.js` "Sync — pull merges the branch in (Combined)" | regression |
| POST /update-from-remote (blank page re-attach) | Gateway REST | `test/regression/suite.js` "Delete versioning keeps the remote; a new repository joins the remote history" | regression |
| POST /deinit (delete versioning) | Gateway REST | `test/regression/suite.js` "Delete versioning keeps the remote; a new repository joins the remote history" | regression |
| GET /runner | Gateway REST | `test/regression/suite.js` "runner release replaces the project, keeps .git" | regression |
| POST /runner (enable runner, issue token) | Gateway REST | `test/regression/suite.js` "runner release replaces the project, keeps .git" | regression |
| POST /runner-sync (runner updates a project from its branch) | Gateway REST | `test/regression/suite.js` "runner repo update pulls the branch" | regression |
| POST /runner-release (runner delivers a zip) | Gateway REST | `test/regression/suite.js` "runner release replaces the project, keeps .git" | regression |
| GET /tree (ignore tree) | Gateway REST | `test/regression/suite.js` "Git ignore tree below the root" | regression |
| GET /tree-search | Gateway REST | `test/regression/web.js` "Git ignore › Search" (inside "Git ignore › ticking it again and Save versions it" and the ticks that use searchRow) | regression |
| GET /ignore | Gateway REST | `test/regression/suite.js` "Git ignore tab writes only inside the managed block" | regression |
| POST /ignore | Gateway REST | `test/regression/suite.js` "Git ignore tab writes only inside the managed block" | regression |
| POST /layout (Separate or Combined) | Gateway REST | `test/regression/suite.js` "switch to Combined" | regression |
| GET /branch-graph | Gateway REST | `test/regression/suite.js` "Branches graph for a project" | regression |
| POST /branch-rename-master (rename local master to main) | Gateway REST | uncovered (the automatic rename is covered, the route is not called) |  |
| POST /branch-checkout | Gateway REST | `test/regression/suite.js` "switch branch succeeds and the content changes" | regression |
| POST /policy | Gateway REST | `test/regression/suite.js` "policy change writes one row with the settings" | regression |
| POST /mode-reset (remove a mode override) | Gateway REST | `test/regression/suite.js` "Prod: removing the override loosens the policy and logs a warning" | regression |
| POST /mode-override (create a mode override) | Gateway REST | `test/regression/suite.js` "Create Override for Prod from core (page route)" | regression |
| POST /override-audit | Gateway REST | `test/regression/suite.js` "platform singleton route serves the policy; Create Override, Move, Remove through it" | regression |
| GET /definition (a mode's record) | Gateway REST | `test/regression/suite.js` "Save to Prod changes only Prod; Remove Override deletes it" | regression |
| POST /config-fetch | Gateway REST | `test/regression/suite.js` "Fetch shows the remote ahead; Pull brings it in" | regression |
| POST /config-update-from (merge a branch in) | Gateway REST | `test/regression/suite.js` "Update from main: merge commit, up to date, conflict undone; Delete refuses unpushed work" | regression |
| POST /branch-delete | Gateway REST | `test/regression/suite.js` "Delete branch: unpushed refused then forced; merged + gone is pruned on Fetch; MERGED is against the default branch" | regression |
| POST /branch-prune | Gateway REST | `test/regression/suite.js` "Delete branch: unpushed refused then forced; merged + gone is pruned on Fetch; MERGED is against the default branch" | regression |
| GET /ignored-changes | Gateway REST | `test/regression/suite.js` "a person's change to an ignored resource is reported, and dismissed until changed again" | regression |
| POST /ignored-changes-ack | Gateway REST | `test/regression/suite.js` "a person's change to an ignored resource is reported, and dismissed until changed again" | regression |
| POST /config-match-remote | Gateway REST | `test/regression/suite.js` "Match remote lists what it discards, then makes local equal the remote" | regression |
| POST /branch-prs-settings | Gateway REST | `test/regression/suite.js` "Fetch reports a deleted checked-out branch as information; pull request state says why it is off" | regression |
| GET /branch-prs | Gateway REST | `test/regression/suite.js` "Fetch reports a deleted checked-out branch as information; pull request state says why it is off" | regression |
| POST /config-pull | Gateway REST | `test/regression/suite.js` "Sync — pull works again with the kept credential" | regression |
| POST /config-join (join an unrelated remote history) | Gateway REST | `test/regression/suite.js` "Delete versioning keeps the remote; a new repository joins the remote history" | regression |
| POST /project-add-peek (read a repository) | Gateway REST | `test/regression/suite.js` "read a repository: branches and a project name from its title" | regression |
| POST /project-add (add a project from a repository) | Gateway REST | `test/regression/suite.js` "add a project from its repository: it appears, loads and shows its branch" | regression |
| GET /audit (audit setting) | Gateway REST | `test/regression/suite.js` "gateway audit profile in use by default" | regression |
| POST /audit (set the audit profile) | Gateway REST | `test/regression/suite.js` "audit set to Off writes the change, then nothing" | regression |
| RPC pull: Pull | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC push: Push (including force) | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC commit: Commit (including amend) | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC getUncommitedChanges: List uncommitted changes | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC isRegisteredUser: Is the user registered | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC snapshotTags: Snapshot tags | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC snapshotThemes: Snapshot themes | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC snapshotImages: Snapshot images | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC setupLocalRepo: Set up a local repository | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC getLocalBranches: List local branches | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC getRemoteBranches: List remote branches | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC getCurrentBranch: Current branch | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC createBranch: Create a branch | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC checkoutBranch: Check out a branch | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC getLocalBranchInfo: Local branch rows | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC deleteBranch: Delete a branch | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC cleanupBranches: Clean up branches | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC getRepositoryLayout: Repository layout | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC getPolicyRefusals: Policy refusals | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC isProjectRegistered: Is the project registered | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC initializeProject: Initialise a project with a remote | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC getResourceDiff: Diff of one resource | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC getCommitHistory: Commit history | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC getCommitFiles: Files in a commit | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC getCommitFileDiff: Diff of a file in a commit | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC discardChanges: Discard changes | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC initializeLocalProject: Initialise a project locally | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC checkoutCommit: Check out a commit | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC revertCommit: Revert a commit | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC hasRemoteRepository: Has a remote | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC fetch: Fetch | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC listRemotes: List remotes | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC addRemote: Add a remote | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC removeRemote: Remove a remote | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC setRemoteUrl: Change a remote URL | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC getConflictingFiles: List conflicting files | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC resolveConflict: Resolve a conflict (ours or theirs) | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC abortMerge: Abort a merge | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC completeMergeCommit: Complete a merge commit | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC getConflictDiff: Diff of a conflicting file | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC saveUserSshKey: Save an SSH key | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC deleteUserSshKey: Delete an SSH key | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC listUserSshKeys: List SSH keys | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC saveUserHttpsCredential: Save an HTTPS credential | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC deleteUserHttpsCredential: Delete an HTTPS credential | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC listUserHttpsCredentials: List HTTPS credentials | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC setRemoteCredentialRef: Set a remote credential | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| RPC getRemoteCredentialRef: Get a remote credential | RPC | uncovered (suite.js fakes a Designer commit with shell git) |  |
| Status bar: branch button opens the Branch popup | Designer | uncovered (unit: DesignerHookTest) |  |
| Status bar: Remotes button opens the Remotes popup | Designer | uncovered (unit: DesignerHookTest) |  |
| Status bar: user button opens the Credentials popup | Designer | uncovered (unit: DesignerHookTest) |  |
| Status bar: Configure button opens the Init popup | Designer | uncovered (unit: DesignerHookTest) |  |
| Status bar: branch label and badges follow the gateway (status poll) | Designer | uncovered (unit: DesignerHookTest, GitChangeBadgesTest) |  |
| Commit panel: Commit selected files | Designer | uncovered (unit: CommitPanelTest, GitBaseActionTest) |  |
| Commit panel: Commit with Amend | Designer | uncovered (unit: CommitPanelTest) |  |
| Commit panel: select all and untick files | Designer | uncovered |  |
| Commit panel: Snapshot Tags | Designer | uncovered (unit: CommitPanelTest) |  |
| Commit panel: Snapshot Themes | Designer | uncovered (unit: CommitPanelTest) |  |
| Commit panel: Snapshot Images | Designer | uncovered (unit: CommitPanelTest) |  |
| Commit panel: Refresh | Designer | uncovered (unit: CommitPanelTest) |  |
| Commit panel: View Diff of a changed resource | Designer | uncovered (unit: GitActionManagerTest) |  |
| Commit panel: Discard Changes | Designer | uncovered (unit: CommitPanelTest) |  |
| History panel: Refresh | Designer | uncovered (unit: HistoryPanelTest) |  |
| History panel: Push button opens the Push popup | Designer | uncovered (unit: HistoryPanelTest) |  |
| History panel: Fetch button opens the Fetch popup | Designer | uncovered (unit: HistoryPanelTest) |  |
| History panel: Pull button opens the Pull popup | Designer | uncovered (unit: HistoryPanelTest) |  |
| History panel: Load More | Designer | uncovered (unit: HistoryPanelTest) |  |
| History panel: row menu Checkout Commit | Designer | uncovered (unit: HistoryPanelTest, GitBaseActionTest) |  |
| History panel: row menu Revert Commit | Designer | uncovered (unit: HistoryPanelTest, GitBaseActionTest) |  |
| History panel: open the commit detail popup | Designer | uncovered (unit: GitActionManagerTest) |  |
| Commit detail popup: open a file diff | Designer | uncovered (unit: GitActionManagerTest) |  |
| Commit detail popup: Checkout | Designer | uncovered (unit: GitBaseActionTest) |  |
| Commit detail popup: Revert Commit | Designer | uncovered (unit: GitBaseActionTest) |  |
| Push popup: Push | Designer | uncovered (unit: GitBaseActionTest) |  |
| Push popup: force push after a refused push | Designer | uncovered (unit: GitBaseActionTest) |  |
| Pull popup: Pull and Import (tags, theme, images) | Designer | uncovered (unit: GitBaseActionTest) |  |
| Pull popup: pull that leaves a merge open opens the merge conflict popup | Designer | uncovered (unit: GitBaseActionTest) |  |
| Fetch popup: Fetch | Designer | uncovered (unit: GitBaseActionTest) |  |
| Branch popup: Create Branch opens the Create branch dialog | Designer | uncovered (unit: BranchPopupRowsTest) |  |
| Create branch dialog: Create | Designer | uncovered (unit: GitBaseActionTest) |  |
| Branch popup: Refresh local and remote lists | Designer | uncovered (unit: BranchPopupRowsTest) |  |
| Branch popup: Clean up… | Designer | uncovered (unit: BranchPopupRowsTest) |  |
| Branch popup: Checkout a local branch | Designer | uncovered (unit: GitBaseActionTest) |  |
| Branch popup: Delete a local branch | Designer | uncovered (unit: GitBaseActionTest) |  |
| Branch popup: Checkout a remote branch | Designer | uncovered |  |
| Init popup: Yes, clone from remote then Initialize | Designer | uncovered (unit: GitActionManagerTest) |  |
| Init popup: No, initialize locally | Designer | uncovered (unit: GitActionManagerTest) |  |
| Init popup: Configure… credentials | Designer | uncovered (unit: GitActionManagerTest) |  |
| Remotes popup: Add Remote | Designer | uncovered (unit: RemotesPopupTest, GitActionManagerTest) |  |
| Remotes popup: Edit a remote | Designer | uncovered (unit: RemotesPopupTest, GitActionManagerTest) |  |
| Remotes popup: Remove a remote | Designer | uncovered (unit: GitActionManagerTest) |  |
| Remotes popup: Configure… credentials | Designer | uncovered (unit: GitActionManagerTest) |  |
| Credentials popup: Add SSH key | Designer | uncovered (unit: GitActionManagerTest) |  |
| Credentials popup: Add HTTPS credential | Designer | uncovered (unit: GitActionManagerTest) |  |
| Credentials popup: Remove a credential | Designer | uncovered (unit: GitActionManagerTest) |  |
| Merge conflict popup: View Diff | Designer | uncovered (unit: GitActionManagerTest) |  |
| Merge conflict popup: Accept Ours or Accept Theirs for a file | Designer | uncovered (unit: GitActionManagerTest) |  |
| Merge conflict popup: Accept All Ours or All Theirs | Designer | uncovered (unit: GitActionManagerTest) |  |
| Merge conflict popup: Abort Merge | Designer | uncovered (unit: GitActionManagerTest) |  |
| Merge conflict popup: Complete Merge | Designer | uncovered (unit: GitActionManagerTest) |  |
| Diff viewer: open the diff of a resource | Designer | uncovered |  |
| Header: Initialize versioning | Web page | `test/regression/web.js` "Initialize versioning (blank page)" | regression |
| Header: Update from remote (blank page) | Web page | `test/regression/web.js` "Update from remote (blank page) re-attaches to the remote" | regression |
| Header: Configure versioning opens the drawer | Web page | `test/regression/web.js` "Configure versioning › Open the Remote tab" | regression |
| Header: Remote sync › Push | Web page | `test/regression/web.js` "Header › Remote sync › Push sends the branch as writer" | regression |
| Header: Remote sync › Cancel | Web page | `test/regression/web.js` "Header › Remote sync › Cancel pushes nothing" | regression |
| Header: Fetch | Web page | `test/regression/web.js` "Header › Fetch updates origin and changes no files" | regression |
| Header: Pull | Web page | `test/regression/web.js` "Header › Pull merges the remote branch in" | regression |
| Header: Match remote… | Web page | `test/regression/web.js` "Header › Match remote… discards local commits after the preview" | regression |
| Header: Abort merge… | Web page | `test/regression/web.js` "Header › Abort merge… puts the files back" | regression |
| Header: Join remote history… | Web page | `test/regression/web.js` "Header › Join remote history… puts this gateway on top of an unrelated remote" | regression |
| Header: Delete merged branches tick | Web page | `test/regression/web.js` "Header › Delete merged branches tick is saved both ways" | regression |
| Header: Rename local master to main | Web page | uncovered |  |
| Configure versioning: Delivery saved (config) | Web page | `test/regression/web.js` "Configure versioning › Delivery saved (Sync — replace, branch, interval)" | regression |
| Configure versioning: Sync now | Web page | `test/regression/web.js` "Configure versioning › Sync now brings the branch in" | regression |
| Configure versioning: Layout › Switch to Combined… | Web page | `test/regression/web.js` "Configure versioning › Layout › Switch to Combined…" | regression |
| Configure versioning: Layout › Switch to Separate… | Web page | `test/regression/web.js` "Configure versioning › Layout › Switch to Separate… with earlier history restored" | regression |
| Configure versioning: Delete versioning (confirm) | Web page | `test/regression/web.js` "Configure versioning › Delete versioning keeps the saved remote" | regression |
| Configure versioning: Delete versioning, also remove the saved remote | Web page | `test/regression/web.js` "Configure versioning › Delete versioning with Also remove the saved remote" | regression |
| Configure versioning: Delete versioning › Cancel | Web page | `test/regression/web.js` "Configure versioning › Delete › Cancel keeps versioning" | regression |
| Remote tab: Save Changes | Web page | `test/regression/web.js` "Remote › Save Changes stores the URI, branch, username and token" | regression |
| Remote tab: Test connection | Web page | `test/regression/web.js` "Remote › Test connection reaches the server with the token" | regression |
| Remote tab: Create token on GitHub | Web page | `test/regression/web.js` "Remote › Create token on GitHub opens the host's token page" | regression |
| Remote tab: Remove remote… | Web page | `test/regression/web.js` "Remote › Remove remote… (confirmed)" | regression |
| Credentials tab: Add credential (HTTPS token) | Web page | `test/regression/web.js` "Credentials › Add credential (HTTPS, typed token)" | regression |
| Credentials tab: Add credential (SSH key) | Web page | `test/regression/web.js` "Credentials › Add credential (SSH key, typed)" | regression |
| Credentials tab: Edit | Web page | `test/regression/web.js` "Credentials › Edit keeps the credential and renames it" | regression |
| Credentials tab: Remove | Web page | `test/regression/web.js` "Credentials › Remove (confirmed)" | regression |
| Credentials tab: Check | Web page | `test/regression/web.js` "Credentials › Check asks the remote with the stored token" | regression |
| Credentials tab: Pull request status › Save | Web page | `test/regression/web.js` "Credentials › Pull request status saved" | regression |
| Credentials tab: Create Override in a mode | Web page | `test/regression/web.js` "Credentials › Edit › ⋮ Create Override in Dev" | regression |
| Credentials tab: Remove Override | Web page | `test/regression/web.js` "Credentials › Edit › pick the Dev definition › ⋮ Remove Override" | regression |
| Runner tab: Save Changes (enable, issue token) | Web page | `test/regression/web.js` "Runner › Save Changes turns deliveries on and issues a token that works" | regression |
| Runner tab: Copy token | Web page | `test/regression/web.js` "Runner › Copy puts the token on the clipboard" | regression |
| Policy tab: Save Changes | Web page | `test/regression/web.js` "Policy › Save Changes stores every setting" | regression |
| Policy tab: ? help | Web page | `test/regression/web.js` "Policy › ? shows what a setting allows" | regression |
| Policy tab: Audit log › Edit | Web page | `test/regression/web.js` "Policy › Audit log › Edit saves the profile choice" | regression |
| History: expand a commit | Web page | `test/regression/web.js` "History › expanding a commit lists its resources" | regression |
| History: open a resource diff | Web page | `test/regression/web.js` "History › a resource opens its diff" | regression |
| History: Restore this version | Web page | `test/regression/web.js` "History › Restore this version brings a deleted resource back" | regression |
| History: Restore › Cancel | Web page | `test/regression/web.js` "History › Restore › Cancel changes nothing" | regression |
| History: Load older commits | Web page | `test/regression/web.js` "History › Load older commits shows the rest" | regression |
| History: search box | Web page | `test/regression/web.js` "History › the search box filters the commits" | regression |
| Branches: Set the gateway remote | Web page | `test/regression/web.js` "Branches › Set the gateway remote opens Configure versioning" | regression |
| Branches: Switch to this branch | Web page | `test/regression/web.js` "Branches › Switch to this branch" | regression |
| Branches: click a branch label in the graph | Web page | `test/regression/web.js` "Branches › a branch label in the graph switches to it" | regression |
| Branches: Check out a remote-only branch | Web page | `test/regression/web.js` "Branches › Check out a branch only on the remote" | regression |
| Branches: Delete | Web page | `test/regression/web.js` "Branches › Delete a merged branch" | regression |
| Branches: Delete anyway | Web page | `test/regression/web.js` "Branches › Delete anyway removes an unmerged branch" | regression |
| Branches: Merge this branch in | Web page | `test/regression/web.js` "Branches › Merge this branch in" | regression |
| Branches: Open pull request | Web page | `test/regression/web.js` "Branches › Open pull request opens the host's compare page" | regression |
| Branches: Set up pull request status | Web page | `test/regression/web.js` "Branches › Set up pull request status opens Credentials" | regression |
| Branches: ? help | Web page | `test/regression/web.js` "Branches › ? shows the branch actions help" | regression |
| Projects: Edit › version a project local-only | Web page | `test/regression/web.js` "Projects › Edit › version a project local-only" | regression |
| Projects: Edit › version with a remote and credential | Web page | `test/regression/web.js` "Projects › Edit › version a project with a remote and credential" | regression |
| Projects: Edit › change remote URL and credential | Web page | `test/regression/web.js` "Projects › Edit › change a project's remote URL and credential" | regression |
| Projects: Edit › Delivery Sync — pull | Web page | `test/regression/web.js` "Projects › Edit › Delivery: Sync — pull with branch, interval and user" | regression |
| Projects: Edit › Delivery Sync — replace | Web page | `test/regression/web.js` "Projects › Edit › Sync — replace with project properties taken from the branch" | regression |
| Projects: Edit › Delivery Runner (Combined) | Web page | `test/regression/web.js` "Projects (Combined) › Edit › Runner — release with properties from the branch" | regression |
| Projects: Edit › Images folder and Snapshot images now | Web page | `test/regression/web.js` "Projects › Edit › Images folder, then Snapshot images now" | regression |
| Projects: Sync now | Web page | `test/regression/web.js` "Projects › Sync now pulls the project's branch" | regression |
| Projects: Branches | Web page | `test/regression/web.js` "Projects › Branches › switch the project's branch" | regression |
| Projects: Branches › Set this project's remote | Web page | `test/regression/web.js` "Projects › Branches › Set this project's remote opens its Edit drawer" | regression |
| Projects: Move Definition between modes | Web page | `test/regression/web.js` "Projects › row ⋮ Move Definition moves a delivery from Dev to Prod" | regression |
| Projects: Add from repository (read, then add) | Web page | `test/regression/web.js` "Projects › Add from repository clones a new project" | regression |
| Projects (Combined): Add from repository is off | Web page | `test/regression/web.js` "Projects (Combined) › Add from repository is off" | regression |
| Git ignore: untick and Save | Web page | `test/regression/web.js` "Git ignore › unticking a file and Save stops versioning it" | regression |
| Git ignore: tick again and Save | Web page | `test/regression/web.js` "Git ignore › ticking it again and Save versions it" | regression |
| Git ignore: Edit .gitignore (raw text) | Web page | `test/regression/web.js` "Git ignore › Edit .gitignore saves the raw text" | regression |
| Git ignore: switch view, Discard unsaved ticks | Web page | `test/regression/web.js` "Git ignore › switching view with unsaved ticks › Discard drops them" | regression |
| Git ignore: Discard my edit and reload | Web page | `test/regression/web.js` "Git ignore › Discard my edit and reload follows the gateway's new .gitignore" | regression |
| Git ignore: Collapse | Web page | `test/regression/web.js` "Git ignore › Collapse shows only the top level" | regression |
| Git ignore: open a folder | Web page | `test/regression/web.js` "Git ignore › a folder opens to its contents" | regression |
| Git ignore: Expand | Web page | `test/regression/web.js` "Git ignore › Expand opens three levels" | regression |
| Git ignore: Show excluded off | Web page | `test/regression/web.js` "Git ignore › Show excluded off hides excluded rows" | regression |
| Git ignore: Jump to | Web page | `test/regression/web.js` "Git ignore › Jump to opens just that folder" | regression |
| Git ignore: ? help | Web page | `test/regression/web.js` "Git ignore › ? explains what is not versioned" | regression |
| Git ignore: Search box | Web page | `test/regression/web.js` "Git ignore" checks that fill Search (searchRow) | regression |
| Ignored changes notice: Dismiss and Git ignore link | Web page | `test/regression/web.js` "Ignored changes › Git ignore link and Dismiss" | regression |
| Logs tab: Clear | Web page | `test/regression/web.js` "Logs › lists the events and Clear empties them" | regression |
| Projects: Rename to main (project on a lone master) | Web page | uncovered |  |
| Remote tab: secret-provider reference instead of a typed token | Web page | uncovered |  |
| Credentials tab: Add credential with a secret-provider reference | Web page | uncovered |  |
| ConfigAutoCommitter: commit a config change after the quiet period | Background job | `test/regression/suite.js` "config change auto-commits only config/" | regression |
| ConfigAutoCommitter: wait for quiet after a branch switch | Background job | `test/regression/suite.js` "after a branch switch the auto-commit waits for config to be quiet" | regression |
| ConfigAutoCommitter: fold generated files into the commit they belong to | Background job | `test/regression/suite.js` "generated files for a resource just committed are folded into that commit, never one already pushed" | regression |
| ConfigAutoCommitter: hold on a protected branch | Background job | `test/regression/suite.js` "protected branch: a push the host refuses is remembered, changes stay pending, Pull fast-forwards over them" | regression |
| ConfigAutoCommitter: startup and periodic sweep of offline changes | Background job | uncovered |  |
| SyncScheduler: interval pull, replace and runner-repo deliveries (tick) | Background job | uncovered (every delivery check sets intervalSeconds 3600 and calls sync-now instead) |  |
| ConfigSync: scheduled config delivery | Background job | uncovered (same: config-sync-now is called, the timer never fires) |  |
| CredentialCheck: daily check of every stored token | Background job | uncovered (the Check button is covered, the daily job is not) |  |
| ProjectRecords: clean up a deleted project's record after 5 seconds | Background job | uncovered |  |
| PolicyWatch: log a warning when the policy is loosened | Background job | `test/regression/suite.js` "Prod: removing the override loosens the policy and logs a warning" | regression |
| IgnoredChanges: report a person's change to an ignored resource (20 s cache) | Background job | `test/regression/suite.js` "a person's change to an ignored resource is reported, and dismissed until changed again" | regression |
| GitAudit: one audit row per essential action, none for a busy sync loop | Background job | `test/regression/suite.js` "a busy sync loop with nothing to install writes no rows" | regression |

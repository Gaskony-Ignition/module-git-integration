# Testing

`./gradlew test` runs the gateway's unit tests (branches, layout, Git ignore, policy, URLs, paths,
sync and delivery records) and the Designer's panels and actions against a mocked RPC. Everything that
needs a running gateway is in the regression suite. A row of the action inventory below whose only
test is a unit test or a mocked-RPC Designer test carries the suite `unit`, `unit2027` or `designer-unit`, and is
**not** counted as covered by the real gateway, page or Designer, because a mock stands in for the
thing the row names. There are 61 such rows: 25 `unit`, 1 `unit2027` and 35 `designer-unit`.

## Building

Copy `gradle.template.properties` to `gradle.properties` and fill in the keystore, then:

- `./gradlew build` makes the signed `build/GitIntegration-<version>.modl`, for Ignition 8.3;
- `./gradlew build -Ptarget2027` makes `build/GitIntegration-<version>-ignition2027.modl`, for
  Ignition 2027 ([IGNITION-2027.md](IGNITION-2027.md));
- `-Punsigned` makes an unsigned file, for a test gateway started with
  `-Dignition.allowunsignedmodules=true` (`test/regression/docker.sh`).

`test/regression/shots.sh` retakes the Versioning page's pictures in the README.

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
gone-branch paths, fetch, branch switch, create, delete and revert), the policy
refusals that disable or refuse them, the Commit and History panels' wiring (Pull, Push and Fetch
on the Commit panel and none on History, commit kept on failure and disabled while running,
discard with its outcome and Undo, refused or failed, snapshots, amend, Load More), the status
poll (an exception, a switch on the gateway with and without unsaved edits, the local-switch
guard, a layout change), the change badges and their roll-up, the branch rows and the Remotes
form's credential list.

A Swing dialog cannot be built headless, so the popups themselves are not covered: their
callbacks in `GitActionManager` (Remotes add/edit/remove, credentials, merge conflicts, the branch
popup), more than one remote, and anything drawn on screen. The `designer` phase of the
regression suite covers those in the real Designer.

## Regression suite

With only Docker (Linux):

```bash
test/regression/docker.sh                    # sep1 … sync
test/regression/docker.sh --only web         # the Versioning page, clicked
```

`docker.sh` builds three images, each labelled with its Dockerfile's hash so an edited Dockerfile
rebuilds it (`--rebuild` forces all three): `gitreg-gateway` (Ignition 8.3.10 with git),
`gitreg-gitserver` (the TLS git servers' tools) and `gitreg-runner` (Node, Playwright 1.63.0's
Chromium, the docker CLI, JDK 17, curl, unzip, ssh-keygen). It builds the module afresh, unsigned
(`./gradlew build -Punsigned`), in the runner every time, deleting only the unsigned file it is about
to make (a signed file in `build/`, of either version, stays); `--modl <file>` tests that file instead.
Then it runs `run.sh --local` in the runner as the calling user, on the host network with the
Docker socket: a throwaway gateway of its own, `gitreg-docker-<time>-<pid>` on a free port (so it never
meets `run.sh --local`'s `gitreg-local` on 8097 or another run's; `GITREG_NAME=<name>` reuses one an
earlier `--keep` run left, on the port it publishes, and a run never removes a gateway it did not start), started with `-Dignition.allowunsignedmodules=true`,
which `commission.js` trusts through the commissioning screen (Trust Unsigned Module, then the
licence). `--only` and `--keep` pass through to `run.sh`. Mounting the Docker socket gives the runner
root on the host: run it on a machine where that is acceptable, as for any Docker-in-Docker test.

With the rig tool and a signed build:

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

`--local` does the same with a stock gateway container `gitreg-local` on this machine (port
8097) and the git servers on the local docker bridge; it is the last resort, for when every rig is
full, and how the 2027 suites run (below).

It then runs `suite.js`. By default: `sep1` (Separate), `comb` (Combined), `sep2` (Separate
again, history restored), `sep3`, `audit`, `merged`, `modes` (core, then a restart in `Dev`,
then in `Prod`) and `sync` (ahead/behind, Match remote, protected branches, the quiet period) —
covering config versioning, projects and branches, deliveries and the
runner, per-mode records, and the security refusals (project names, file paths, remote URLs,
credential owners and hosts, TLS, redirects, an unreadable policy). `audit` sets a local audit
profile as the gateway's own and checks one row per essential action and none for a busy sync
loop. `merged` turns on Only deliver commits merged on GitHub: `run.sh` makes a throwaway GPG
key on the gateway's host, the gateway trusts it in place of GitHub's
(`-Dgitmodule.trustedSigningKeys` in `ignition.conf`, test gateways only), and the suite signs
commits with it. It prints a PASS/FAIL
table and exits 1 on any FAIL.

The `web` phase is the only thing that clicks the page. Routes in it set a check up or read the
result, never stand in for the click: every check ends at the commit, file, git server request or
record the click should have produced.

The rig slot and the servers are always released. `--keep` leaves both up, and
`--only comb,sep2` re-runs some phases against that state; `--only web` runs the page checks alone. The admin password is read with
`rig pass` at run time; the server passwords are made per run and kept in
`~/.cache/rig/gitreg-<name>/` (0700) until the run ends.

Three phases run only with `--only`. `web` and `designer` run alone, on a fresh gateway: `run.sh` refuses
them with other phases or on a kept gateway, as the gateway phases leave credentials and mode
definitions those phases would trip over. The three:

- `web` clicks the real Versioning page with Playwright, at a 1366×640 viewport, and checks where
  each action lands (the commit, the file, the remote's branch, the stored record). A failed check
  leaves a screenshot, the page's text and a `.log` of what the browser saw since the page's last
  document load (`netlog.js`; `node test/regression/netlog-probe.js` checks, in Chromium with no
  gateway, that a `history.pushState` keeps that record and a new document starts a new one).
- `scheduled` waits for the timers and start-up jobs to act by themselves (auto-commit sweeps,
  project and config sync, the credential check, the start-up migrations). It restarts its
  gateway, so it is kept apart.
- `designer` logs the real Designer (the `ignition:designer-drive` container) into the gateway
  and drives every popup and panel, reading the outcome on the gateway. A Java probe
  (`designer-probe/Probe.java`) reads the Swing tree. `DESIGNER_DRIVE` points at another
  designer-drive tool folder. The release run keeps the container on SERVER-PC's Docker
  (`DESIGNER_DOCKER_HOST=ssh://win-host`; `DESIGNER_FORWARD_SSH=win-host` forwards the oci rig's
  gateway onto the PC's loopback, which the container reaches as `host.docker.internal`: Docker
  Desktop's containers cannot reach this VM's address): on this VM other sessions' load timed out
  UI checks. The container (`ignition-designer-web:8.3.6`, volume `ign-designer-home` holding a
  cached 8.3.10 Designer runtime) is started there before the run and removed after. Without the two
  variables it is the local container. `DESIGNER_FORWARD_SSH` needs `DESIGNER_DOCKER_HOST`: the
  phase refuses to start with only the first, since the forward rides the ssh connection that
  `test/regression/designer-ssh/ssh` (first on `PATH` when `DESIGNER_DOCKER_HOST` is set) opens to
  that host, a connection of its own rather than the shared `~/.ssh` master, whose `MaxSessions`
  refused it. The forward (`ssh -O forward -R`, or `-L` on a rig's own master) is cancelled with
  `ssh -O cancel` when the phase ends, passed, failed or interrupted.

## Action inventory

`python3 test/inventory-check.py` checks that every test named in a Test cell is a check in the file the row names.

| Action | Surface | Test | Suite |
|---|---|---|---|
| GET /status (module version, policy, modes, midOperation) | gateway | `test/regression/suite.js` "init config versioning" | regression, regression2027 |
| GET /csrf (token every mutation needs) | gateway | `test/regression/suite.js` "init config versioning" | regression, regression2027 |
| GET /history | gateway | `test/regression/suite.js` "Changes settle, History lists it, file diff reads it" | regression, regression2027 |
| GET /commit-files | gateway | `test/regression/suite.js` "an internal user source never commits its users' password hashes" | regression, regression2027 |
| GET /file-diff (path refusals included) | gateway | `test/regression/suite.js` "file-diff: absolute, .., .git and never-versioned paths refused (with and without hash)" | regression, regression2027 |
| GET /remote (behind, unrelated, delivery, renameMaster) | gateway | `test/regression/suite.js` "Fetch shows the remote ahead; Pull brings it in" | regression, regression2027 |
| GET /credentials (lists both by id, never a secret) | gateway | `test/regression/suite.js` "HTTPS credentials saved (writer, reader)" | regression, regression2027 |
| GET /projects (ahead/behind, syncId, renameMaster) | gateway | `test/regression/suite.js` "Branch column ↑1 ↓1" | regression, regression2027 |
| GET /events | gateway | `test/regression/suite.js` "Sync — pull refuses an unsigned tip, warns once, leaves the project as it was" | regression, regression2027 |
| GET /runner | gateway | `test/regression/suite.js` "a named runner left in Dev by 4.4 is moved to the singleton layout at the next start" | regression, regression2027 |
| GET /tree | gateway | `test/regression/suite.js` "Git ignore tree below the root" | regression, regression2027 |
| GET /ignore | gateway | `test/regression/suite.js` "Git ignore tab writes only inside the managed block" | regression, regression2027 |
| GET /branch-graph | gateway | `test/regression/suite.js` "Branches graph for a project" | regression, regression2027 |
| GET /log-search (message, author, sha, resource; project or repo=config) | gateway | `test/regression/suite.js` "log-search: message, author, SHA and resource each find exactly their commits (project, Separate)" | regression, regression2027 |
| GET /log-search resource on the gateway repository | gateway | `test/regression/suite.js` "log-search: resource on the gateway repository finds the commit of a config change" | regression, regression2027 |
| GET /file-diff components (a view.json's change by component; text only for anything else or a view that does not parse; ?project= in Separate) | gateway | `test/regression/suite.js` "file-diff of a view.json lists the components changed and added, with each value (project, Separate)" | regression, regression2027 |
| GET /file-diff components with ?project= and on the gateway repository (Combined) | gateway | `test/regression/suite.js` "file-diff of a view.json lists its components with ?project= and on the gateway repository (Combined)" | regression, regression2027 |
| GET /stashes | gateway | `test/regression/suite.js` "stashes: lists a stash made on disk" | regression, regression2027 |
| GET /history, /commit-files, /file-diff with ?project= (Separate) | gateway | `test/regression/suite.js` "history, commit-files and file-diff take ?project= (Separate)" | regression, regression2027 |
| GET /history, /commit-files, /file-diff, /log-search with ?project= (Combined: that project only, project-relative) | gateway | `test/regression/suite.js` "?project= routes in Combined see only that project, paths project-relative" | regression, regression2027 |
| ?project= read routes refuse bad project names and paths outside the project | gateway | `test/regression/suite.js` "traversal project names refused", "file-diff: absolute, .., .git and never-versioned paths refused (with and without hash)" | regression, regression2027 |
| GET /definition (one collection's definition) | gateway | `test/regression/suite.js` "Create Override for Prod from core (page route)" | regression, regression2027 |
| GET /ignored-changes | gateway | `test/regression/suite.js` "a person's change to an ignored resource is reported, and dismissed until changed again" | regression, regression2027 |
| GET /branch-prs | gateway | `test/regression/suite.js` "Fetch reports a deleted checked-out branch as information; pull request state says why it is off" | regression, regression2027 |
| GET /audit | gateway | `test/regression/suite.js` "gateway audit profile in use by default" | regression, regression2027 |
| POST /remote (save config remote, ?saveTo=) | gateway | `test/regression/suite.js` "config remote: push goes main → main, as writer, to dev" | regression, regression2027 |
| POST /remote-test | gateway | `test/regression/suite.js` "remote URLs: local, plain, loopback, link-local, backslash and password URLs refused" | regression, regression2027 |
| POST /push (config repo) | gateway | `test/regression/suite.js` "config remote: push goes main → main, as writer, to dev" | regression, regression2027 |
| POST /push sends tags (the pushed commits' tags the remote lacks; a tag the remote has elsewhere refuses, nothing sent) | gateway | `test/regression/suite.js` "config push sends the tags on the pushed commits; a tag the remote has elsewhere refuses it and changes nothing" | regression, regression2027 |
| POST /project-push (branch and its new tags, as the project's credential; nothing new on a second push) | gateway | `test/regression/suite.js` "project-push sends the branch and the tags on its commits the remote lacks, as the project's credential" | regression, regression2027 |
| POST /project-push refuses a tag the remote has at another commit, remote unchanged | gateway | `test/regression/suite.js` "project-push refuses a tag the remote has at another commit and changes nothing on the remote" | regression, regression2027 |
| POST /project-push uses the project's credential, not the signed-in user's | gateway | `test/regression/suite.js` "project-push from another signed-in user with no credential of their own uses the project's (writer)" | regression, regression2027 |
| POST /project-fetch, POST /project-pull (fast-forward, up to date) | gateway | `test/regression/suite.js` "project-fetch moves origin and reports ↑↓; project-pull fast-forwards, then says up to date" | regression, regression2027 |
| POST /project-pull: fast-forward-only policy, uncommitted work, merge | gateway | `test/regression/suite.js` "project-pull: fast-forward-only refuses a diverged branch, uncommitted work refuses, then a merge pulls" | regression, regression2027 |
| POST /project-fetch, -pull, -push refusals (no remote, no credential, bad, unknown or missing project, push and pull policy) | gateway | `test/regression/suite.js` "project routes refuse: no remote, no credential, bad or unknown project, push and pull the policy forbids — the remote unchanged" | regression, regression2027 |
| POST /project-fetch, -pull, -push without a session or CSRF token | gateway | `test/regression/suite.js` "project routes refuse a request with no session and one with no CSRF token" | regression, regression2027 |
| POST /project-fetch, -pull, -push in Combined (refused, naming the gateway repository) | gateway | `test/regression/suite.js` "project-fetch, -pull and -push in Combined refuse, naming the gateway repository; nothing moves" | regression, regression2027 |
| Audit: project push and pull from the page | gateway | `test/regression/suite.js` "project Push and Pull (Changes tab) write one row each, naming the credential; a Pull with nothing new writes none" | regression, regression2027 |
| Delete versioning waits for fetches outside the lock (no partial .git) | gateway | `test/regression/suite.js` "Delete versioning while fetches, pulls and merges are on the network leaves no .git" | regression, regression2027 |
| Push tag selection (on the tip, not on the remote, conflicts) | gateway | `gateway/src/test/java/com/operametrix/ignition/git/managers/TagPushTest.java` | unit |
| POST /credentials (add/edit HTTPS and SSH credential) | gateway | `test/regression/suite.js` "HTTPS credentials saved (writer, reader)" | regression, regression2027 |
| POST /credential-remove | gateway | `test/regression/suite.js` "credential added and removed write one row each" | regression, regression2027 |
| POST /project-init | gateway | `test/regression/suite.js` "link Example_A to its remote (Separate)" | regression, regression2027 |
| POST /project-remote | gateway | `test/regression/suite.js` "a project on a lone master behind a remote main is renamed by itself" | regression, regression2027 |
| POST /project-credential | gateway | `test/regression/suite.js` "another user's credential cannot be attached" | regression, regression2027 |
| POST /delivery (project delivery, ignitionUser, keepProjectProperties) | gateway | `test/regression/suite.js` "Sync — pull brings a remote commit in" | regression, regression2027 |
| POST /sync-now (project) | gateway | `test/regression/suite.js` "Sync — pull brings a remote commit in" | regression, regression2027 |
| POST /sync-now while a sync of the project is running (waits for it, then runs its own) | gateway | `test/regression/suite.js` "Sync now while a sync of the project is running waits for it, then runs its own (Separate)" | regression, regression2027 |
| POST /restore | gateway | `test/regression/suite.js` "restore writes one row" | regression, regression2027 |
| POST /init | gateway | `test/regression/suite.js` "init config versioning" | regression, regression2027 |
| POST /deinit (removeRemote) | gateway | `test/regression/suite.js` "Delete versioning keeps the remote; a new repository joins the remote history"; "Delete versioning while the page reads the remote leaves no .git; Remove remote with no repository makes none" | regression, regression2027 |
| POST /config-delivery | gateway | `test/regression/suite.js` "Sync — replace keeps a gateway-only project and warns" | regression, regression2027 |
| POST /config-sync-now | gateway | `test/regression/suite.js` "Sync — pull merges the branch in (Combined)" | regression, regression2027 |
| POST /config-sync-now while a sync is running (waits for it, then runs its own) | gateway | `test/regression/suite.js` "config Sync now while a sync is running waits for it, then runs its own (Combined)" | regression, regression2027 |
| POST /update-from-remote | gateway | `test/regression/suite.js` "Prod: update from remote uses the Prod reader on the prod server only" | regression, regression2027 |
| POST /runner (enable, generateToken, clearToken) | gateway | `test/regression/suite.js` "runner release replaces the project, keeps .git" | regression, regression2027 |
| POST /runner-sync (bearer token, no CSRF) | gateway | `test/regression/suite.js` "runner repo update pulls the branch" | regression, regression2027 |
| POST /runner-release (bearer token, no CSRF) | gateway | `test/regression/suite.js` "runner release replaces the project, keeps .git" | regression, regression2027 |
| POST /ignore (managed block, raw text) | gateway | `test/regression/suite.js` "Git ignore tab writes only inside the managed block" | regression, regression2027 |
| POST /layout (separate/combined, restoreHistory, archiveLeftovers) | gateway | `test/regression/suite.js` "switch to Combined" | regression, regression2027 |
| POST /branch-checkout (project or config) | gateway | `test/regression/suite.js` "switch branch succeeds and the content changes" | regression, regression2027 |
| POST /policy | gateway | `test/regression/suite.js` "policy option saved and shown, off by default" | regression, regression2027 |
| POST /mode-override | gateway | `test/regression/suite.js` "mode override created and removed write one row each" | regression, regression2027 |
| POST /mode-reset | gateway | `test/regression/suite.js` "mode override created and removed write one row each" | regression, regression2027 |
| POST /override-audit | gateway | `test/regression/suite.js` "platform singleton route serves the policy; Create Override, Move, Remove through it" | regression, regression2027 |
| POST /config-fetch | gateway | `test/regression/suite.js` "Fetch shows the remote ahead; Pull brings it in" | regression, regression2027 |
| POST /config-pull | gateway | `test/regression/suite.js` "Fetch shows the remote ahead; Pull brings it in" | regression, regression2027 |
| POST /config-update-from (a conflict undone: tree clean, HEAD kept, the list read does not name the file) | gateway | `test/regression/suite.js` "Update from main: merge commit, up to date, conflict undone; Delete refuses unpushed work" | regression, regression2027 |
| POST /branch-delete | gateway | `test/regression/suite.js` "Delete branch: unpushed refused then forced (its commits kept in a backup ref); merged + gone is pruned on Fetch; MERGED is against the default branch" | regression, regression2027 |
| POST /create-branch-at (project Separate, config repository; taken, invalid and clashing names, unknown or short SHA refused, refs unchanged) | gateway | `test/regression/suite.js` "create-branch-at, create-tag-at, delete-tag on a project (Separate): refs at the commit, refusals change nothing", "create-branch-at, create-tag-at, delete-tag on the gateway config repository" | regression, regression2027 |
| POST /create-tag-at (annotated with a message, lightweight without; same refusals) | gateway | `test/regression/suite.js` "create-branch-at, create-tag-at, delete-tag on a project (Separate): refs at the commit, refusals change nothing" | regression, regression2027 |
| POST /delete-tag (only that tag; missing and `../` names refused) | gateway | `test/regression/suite.js` "create-branch-at, create-tag-at, delete-tag on a project (Separate): refs at the commit, refusals change nothing" | regression, regression2027 |
| POST /create-branch-at, /create-tag-at, /delete-tag with a project in Combined (the gateway repository) | gateway | `test/regression/suite.js` "create-branch-at, create-tag-at, delete-tag with a project in Combined act on the gateway repository" | regression, regression2027 |
| GET /uncommitted, POST /commit-changes (and amend), /revert-commit, /cherry-pick on a project, Separate (by resource, reformatted JSON left out; parent, files, author, message checked with git) | gateway | `test/regression/suite.js` "commit-changes, revert-commit, cherry-pick on a project (Separate): listed by resource, each commit checked with git" | regression, regression2027 |
| GET /uncommitted, POST /commit-changes, /revert-commit, /cherry-pick on the gateway repository (Separate and Combined) | gateway | `test/regression/suite.js` "commit-changes, revert-commit, cherry-pick on the gateway config repository", "commit-changes on the gateway repository in Combined" | regression, regression2027 |
| POST /commit-changes, /revert-commit, /cherry-pick on a project in Combined (only that project; --only keeps other staged files out) | gateway | `test/regression/suite.js` "commit-changes, revert-commit, cherry-pick on a project in Combined stay in the project", "commit-changes for a project in Combined commits only that project, with --only; the others stay uncommitted" | regression, regression2027 |
| POST /revert-commit, /cherry-pick refusals (dirty tree, merge commit, already on the branch, conflict undone with HEAD and tree kept), bad project names, paths and SHAs | gateway | `test/regression/suite.js` "commit routes refuse: a dirty tree, a merge commit, a conflict (undone, tree clean, HEAD kept), bad names and paths" | regression, regression2027 |
| POST /commit-changes amend refused once HEAD is on the remote | gateway | `test/regression/suite.js` "amend is refused once HEAD is on the remote (Separate project, synced from it)" | regression, regression2027 |
| POST /commit-changes, /revert-commit, /cherry-pick without a session or CSRF token, and with the policy's Commits off | gateway | `test/regression/suite.js` "commit routes refuse with no session, no CSRF token, and with Commits off in the Git policy" | regression, regression2027 |
| POST /commit-hold (holds the config auto-commit past its sweep, lapses after 45 s; a project refused) | gateway | `test/regression/suite.js` "commit-hold keeps a dirty config file from the auto-commit past its 15 s sweep, and once the 45 s hold lapses the sweep commits it" | regression, regression2027 |
| POST /commit-hold `ms`: kept between the 45 s hold and the 120 s one a hidden tab asks for, which outlasts a once-a-minute renewal and a sweep (pure) | gateway | `gateway/src/test/java/com/operametrix/ignition/git/CommitHoldTest.java` | unit |
| GET /reset-preview, POST /reset soft, mixed and hard, each undone (POST /undo, GET /undo-state); hard keeps the uncommitted edit in a backup ref on the old HEAD (project, Separate) | gateway | `test/regression/suite.js` "reset-preview and reset on a project (Separate): soft, mixed and hard each move the branch and are undone; hard keeps the uncommitted edit in a backup" | regression, regression2027 |
| POST /reset hard on the gateway config repository (settings rescan), undone | gateway | `test/regression/suite.js` "reset hard on the gateway config repository, and undone" | regression, regression2027 |
| POST /reset on a project in Combined (the gateway repository), each mode, undone | gateway | `test/regression/suite.js` "reset on a project in Combined: soft, mixed and hard each move the gateway repository and are undone" | regression, regression2027 |
| POST /reset refused below the upstream (preview and post, 409, HEAD kept); to the upstream itself allowed | gateway | `test/regression/suite.js` "reset refuses to move a branch below its upstream, with the reason; back to the upstream itself it goes" | regression, regression2027 |
| POST /reset hard refused in Combined while another project has uncommitted changes; preview says whole gateway | gateway | `test/regression/suite.js` "reset in Combined: the preview says it moves the whole gateway; hard is refused while another project has uncommitted changes, soft is not" | regression, regression2027 |
| Backup refs older than 7 days pruned at the next backup, newer ones kept | gateway | `test/regression/suite.js` "a hard reset prunes backups older than 7 days and keeps newer ones" | regression, regression2027 |
| POST /discard (tracked edit, deleted file, new resource; backup ref content) and POST /undo restoring it; a second undo refused | gateway | `test/regression/suite.js` "discard puts the ticked resources back as committed, keeping them in a backup; undo restores them" | regression, regression2027 |
| POST /undo of a commit, amend, revert, cherry-pick, branch and tag created on the page | gateway | `test/regression/suite.js` "undo takes back a commit, an amend, a revert, a cherry-pick, a branch and a tag made on the page, one level each" | regression, regression2027 |
| GET /undo-state, POST /undo refused after a newer commit and after a push | gateway | `test/regression/suite.js` "undo is refused once HEAD has moved (a new commit) or the commit is on the remote (pushed)" | regression, regression2027 |
| POST /reset, /discard, /undo without a session or CSRF token, and with Reset and undo off in the Git policy | gateway | `test/regression/suite.js` "reset, discard and undo refuse with no session, no CSRF token, and with Reset and undo off in the Git policy" | regression, regression2027 |
| Audit: reset, discard and undo from the page | gateway | `test/regression/suite.js` "reset, discard and undo from the page write one row each" | regression, regression2027 |
| POST /stash (edit and new resource onto refs/stash, files put back, gateway drops the resource), GET /stashes (`inScope`, `files`), POST /stash-pop (files back, gateway loads it, entry dropped) (project, Separate) | gateway | `test/regression/suite.js` "stash and pop on a project (Separate): stash takes the edit and the new resource onto refs/stash, puts the files back and the gateway drops the resource; pop puts both back, the gateway loads it, the entry is dropped" | regression, regression2027 |
| POST /stash-pop refused on a conflict (409, nothing changed, stash kept), POST /stash-apply (entry kept), POST /stash-drop (and a second drop refused) | gateway | `test/regression/suite.js` "stash pop that conflicts is refused (409) with nothing changed and the stash kept; apply keeps the entry; drop removes it" | regression, regression2027 |
| POST /stash-pop refused when it would overwrite an uncommitted edit of the same file (409, edit and stash kept) | gateway | `test/regression/suite.js` "stash pop onto an uncommitted edit of the same file is refused (409) with the edit and the stash kept" | regression, regression2027 |
| POST /undo of a stash and of a pop (GET /undo-state kinds stash, pop) | gateway | `test/regression/suite.js` "undo takes back a stash (the changes come back, the entry goes) and a pop (the changes go, the entry comes back)" | regression, regression2027 |
| POST /stash, /stash-apply, /stash-pop, /stash-drop without a session or CSRF token; Commits off refuses the first three, Reset and undo off refuses Drop | gateway | `test/regression/suite.js` "stash routes refuse no session, no CSRF token; Stash, Apply and Pop with Commits off, Drop with Reset and undo off" | regression, regression2027 |
| POST /stash on a project in Combined (only its files; another project's and config's edits stay; pop, apply and drop of it refused from another project and from config; pop puts it back, gateway loads it) | gateway | `test/regression/suite.js` "stash on a project in Combined takes only that project: another project's and the config's uncommitted files stay and are not in it; from another project it is refused; pop puts it back and the gateway loads it" | regression, regression2027 |
| POST /stash and /stash-pop of the gateway configuration in Combined (only config/; a project's edit stays; the gateway drops and reloads the holiday) | gateway | `test/regression/suite.js` "stash of the gateway configuration in Combined takes only config: a project's uncommitted edit stays; the gateway drops the stashed holiday and pop brings it back" | regression, regression2027 |
| Audit: stash, pop, apply and drop from the page | gateway | `test/regression/suite.js` "stash, pop, apply and drop from the page write one row each" | regression, regression2027 |
| Commit panel list read (`GET /uncommitted`): it waits for the tree lock; a Designer branch switch, the page's branch switch and a page reset hold that lock; the read waits for neither a Separate repository's writers' lock nor the gateway repository's (`DataDirGitManager.lock`), both held across network work. The other `GitManager.inTree` sites (Designer Combined and page project pull merges and the conflict undo that shares their hold, delivery replace and checkout, the gateway repository's pull and Update from (a branch) with their conflict undo, update from remote, join, Match remote, setting a project up from a remote) are called from methods that need a gateway. The merge and conflict undo of the page project pull, the gateway repository's pull, Update from and the sync timer is one helper, `GitManager.mergeInTree`: `MergeInTreeTest` hands it a `Git` whose `status()` records `Thread.holdsLock(GitManager.treeLockFor(dir))`, and shows no status runs before the lock, the conflict list and the undo (`ProjectScope.abortMerge` reads status first) run under it, a merge left open is listed under it, the undo leaves a file on a path both sides deleted and a file saved before the merge on a path both sides changed alike, an untracked file where theirs has one fails the merge before it writes, and fast-forward only writes nothing; moving the undo or the conflict list out of the hold, or a status before it, fails it. Each call site's merge is its own method, and `MergeInTreeTest` runs each with that `Git`: `ProjectRemote.merge` (page project pull), `DataDirGitManager.pullMerge` (gateway repository pull) and `DataDirGitManager.updateFromMerge` (Update from); one that leaves the merge open and undoes it itself, outside the hold, fails its test. `SyncMergeTest.aConflictIsUndoneUnderTheTreeLock` does the same for the sync timer's `mergeOrUndo`. The calls to those methods, in `ProjectRemote.pull`, `DataDirGitManager.pullFromBranch` and `DataDirGitManager.updateFromBranch`, need a gateway (the project's record, the Git policy, the data directory), as does `GatewayScriptModule`'s Separate pull calling `ProjectRemote.pullUnderLock`; these calls are covered only by the regression suite's conflict and pull checks. `SeparatePullLockTest` shows `ProjectRemote.pullUnderLock` puts the reformatted files back under the writers' lock and pulls under it: its `status()` and the pull's transport callback each record `Thread.holdsLock`, and a pull moved out of the hold fails it | gateway | `gateway/src/test/java/com/operametrix/ignition/git/managers/UncommittedReadLockTest.java`, `gateway/src/test/java/com/operametrix/ignition/git/managers/MergeInTreeTest.java`, `gateway/src/test/java/com/operametrix/ignition/git/automation/SyncMergeTest.java`, `gateway/src/test/java/com/operametrix/ignition/git/managers/SeparatePullLockTest.java` | unit |
| Stash format, Combined scoping, conflict and overwrite refusals, drop, undo of stash and pop (pure) | gateway | `gateway/src/test/java/com/operametrix/ignition/git/managers/PageStashTest.java` | unit |
| POST /project-pull refused on conflicts (409, `conflicts`, nothing changed, and the commit panel's list read names none of the files); with `resolve` the merge stays open and the list names each conflicted file; GET /conflicts (by resource), GET /conflict-file (base, ours, theirs, merged; a view's components); POST /resolve-conflict (theirs, merged text, ours; project.json, markers refused); commit during a merge refused; POST /merge-finish (refused while conflicts are left; merge commit, parents, author; gateway loads it) (project, Separate) | gateway | `test/regression/suite.js` "pull and resolve conflicts on a project (Separate): a plain Pull refuses naming the files; with resolve the merge stays open, listed by resource with base, ours and theirs (a view by component); theirs, a merged text and ours resolve it; Finish makes the merge commit as the signed-in user and the gateway loads it" | regression, regression2027 |
| POST /resolve-conflict, /merge-finish, /merge-abort without a session or CSRF token; Commits off refuses resolve and finish, Reset and undo off refuses abort | gateway | `test/regression/suite.js` "conflict routes refuse no session, no CSRF token; resolve and Finish with Commits off, Abort with Reset and undo off; nothing changes" | regression, regression2027 |
| POST /merge-abort (project, Separate: HEAD and files back, incoming file gone, backup ref holds the merge, gateway keeps its version) | gateway | `test/regression/suite.js` "Abort merge on a project (Separate) puts HEAD and every file back as before the pull, keeps the resolutions in a backup ref, and the gateway keeps its own version" | regression, regression2027 |
| POST /config-pull refused on conflicts (409, nothing changed, and the list read names none of the files); with `resolve` the merge stays open (status.midOperation) and the list names both conflicted files; GET /conflicts?repo=config; resolve theirs and merged; the config auto-commit commits nothing while the merge is open, after its hold and a sweep; POST /merge-finish (gateway reloads the holiday; the sweep then commits the waiting file) | gateway | `test/regression/suite.js` "pull and resolve conflicts on the gateway config repository: a plain Pull refuses with the files; with resolve the merge stays open; once resolved the auto-commit still commits nothing until Finish, which makes the merge commit, the gateway reloads the holiday, and the sweep then commits the waiting file" | regression, regression2027 |
| GET /conflicts and POST /resolve-conflict, /merge-finish on a project in Combined (a config file in conflict listed with a leading `/`; a `/` path not in conflict refused 400; gateway loads the project) | gateway | `test/regression/suite.js` "pull and resolve conflicts with a project in Combined: the project view lists a config file in conflict with a leading /, resolves it and nothing else outside; Finish as the signed-in user, the gateway loads the project" | regression, regression2027 |
| POST /merge-abort on a project in Combined | gateway | `test/regression/suite.js` "Abort merge with a project in Combined puts the gateway repository's HEAD and files back and keeps the merge in a backup ref" | regression, regression2027 |
| Audit: conflict resolve, merge finish and merge abort from the page | gateway | `test/regression/suite.js` "conflict resolve, merge finish and merge abort from the page write one row each" | regression, regression2027 |
| Conflict listing by resource, sides from the index stages, resolve refusals, finish (parents, author), abort (files back, backup) (pure) | gateway | `gateway/src/test/java/com/operametrix/ignition/git/managers/PageMergeTest.java` | unit |
| Abort of an open merge (Designer, page, header) and the conflict undo: a file on a path both sides deleted stays, and is not named as put back | gateway | `gateway/src/test/java/com/operametrix/ignition/git/managers/RevertSafetyTest.java` abortMergeLeavesAFileOnAPathBothSidesDeleted, pageMergeAbortLeavesAFileOnAPathBothSidesDeleted, mergeWroteKeepsOnlyPathsInHeadOrTheirs | unit |
| A stopped cherry-pick or revert and a file Ignition saves meanwhile: a cherry-pick JGit refuses (FAILED) writes nothing and undoes nothing, so the saved file stays; a conflicted one removes the file it added and keeps one saved on a path its commit deleted; a conflicted revert keeps one saved on a path the reverted commit added | gateway | `gateway/src/test/java/com/operametrix/ignition/git/managers/RevertSafetyTest.java` aFailedCherryPickKeepsAFileSavedMeanwhile, aConflictedCherryPickKeepsANewFileSavedMeanwhile, aConflictedRevertKeepsAFileSavedMeanwhileOnAPathItAdded | unit |
| A stopped revert JGit answers FAILED (a file being saved) while also naming a conflicted path: nothing is undone, so the saved file stays | gateway | `gateway/src/test/java/com/operametrix/ignition/git/managers/RevertSafetyTest.java` aRevertJGitRefusesKeepsAFileSavedMeanwhileEvenWithAConflictListed | unit |
| A conflicted cherry-pick, and Abort of an open merge, keep a file Ignition saved on a path both sides changed alike, and Abort does not name it as put back | gateway | `gateway/src/test/java/com/operametrix/ignition/git/managers/RevertSafetyTest.java` aConflictedCherryPickKeepsAFileSavedMeanwhileThatBothSidesChangedAlike, abortMergeKeepsAFileSavedOnAPathBothSidesChangedAlike | unit |
| Designer branch switch (Separate) applying the branch's saved stash: merged first and written only when it neither conflicts nor holds a file saved since the checkout; refused, nothing is written, a file saved since stays (one the stash holds too, alone or with another file conflicting), the stash is kept and the switch returns the note naming it; a stash with a deleted, an added and an untracked file applies each and keeps a file saved since | gateway | `gateway/src/test/java/com/operametrix/ignition/git/managers/StashConflictTest.java` aConflictingStashPutsBackOnlyItsFilesAndKeepsAFileSavedSinceTheCheckout, aFileTheStashHoldsSavedSinceTheCheckoutIsKeptAndTheStashIsKept, aFileTheStashHoldsSavedSinceTheCheckoutIsKeptWhenAnotherOfItsFilesConflicts, aStashWithADeletedAnAddedAndAnUntrackedFileAppliesEachAndKeepsAFileSavedSince | unit |
| Update from remote: a file saved during the fetch is caught by the uncommitted-changes check repeated just before the hard reset (`DataDirGitManager.moveToRemote`): refused, the file stays, HEAD does not move; with nothing saved the reset moves to the remote tip. The fetch and the call to `moveToRemote` in `updateFromRemote` need a gateway (the remote record, the data directory) | gateway | `gateway/src/test/java/com/operametrix/ignition/git/managers/UpdateFromRemoteRecheckTest.java` aFileSavedDuringTheFetchRefusesTheResetAndStays, withNothingSavedTheResetMovesToTheRemoteTip | unit |
| Ref routes refuse no session, no CSRF token, the Git policy (branch changes off) and traversal names | gateway | `test/regression/suite.js` "ref routes refuse a request with no session, one with no CSRF token, and one the Git policy forbids", "traversal project names refused" | regression, regression2027 |
| Branch and tag at a commit, tag delete: name, SHA and existing-ref rules | gateway | `gateway/src/test/java/com/operametrix/ignition/git/managers/RefCreateTest.java` | unit |
| POST /branch-prune | gateway | `test/regression/suite.js` "Delete branch: unpushed refused then forced (its commits kept in a backup ref); merged + gone is pruned on Fetch; MERGED is against the default branch" | regression, regression2027 |
| POST /ignored-changes-ack | gateway | `test/regression/suite.js` "a person's change to an ignored resource is reported, and dismissed until changed again" | regression, regression2027 |
| POST /config-match-remote (preview and confirm) | gateway | `test/regression/suite.js` "Match remote lists what it discards, then makes local equal the remote" | regression, regression2027 |
| Sync — replace on a project (Separate) keeps the discarded local commit and edit in a backup ref | gateway | `test/regression/suite.js` "Sync — replace on a project keeps the local commit and the uncommitted edit it discards in a backup ref" | regression, regression2027 |
| Sync — replace (scheduled delivery, Sync now) keeps a discarded local commit in a backup ref | gateway | `test/regression/suite.js` "Sync — replace keeps the local commit it discards in a backup ref" | regression, regression2027 |
| POST /config-match-remote with uncommitted changes: listed, kept in a backup ref with the old HEAD, discarded | gateway | `test/regression/suite.js` "Match remote with uncommitted changes: lists them, keeps the old HEAD and the files in a backup ref, then discards them" | regression, regression2027 |
| POST /config-match-remote refuses other uncommitted files at the same count | gateway | `test/regression/suite.js` "Match remote refuses when the uncommitted files differ from its list, even at the same count, and discards nothing" | regression, regression2027 |
| POST /config-match-remote refuses after the remote moved | gateway | `test/regression/suite.js` "Match remote refuses when the remote moved after its list was shown, and leaves the branch where it was" | regression, regression2027 |
| POST /config-match-remote: each user's list is their own | gateway | `test/regression/suite.js` "Match remote: another user's list does not stand in for this user's (a file they never saw is not discarded)" | regression, regression2027 |
| POST /config-match-remote: each list has its own id, used once; two sessions of one user confirm only their own | gateway | `test/regression/suite.js` "Match remote: two sessions of the same user each confirm their own list (a file only the second saw is not discarded by the first's confirm), and a refused list cannot be confirmed again" | regression, regression2027 |
| BranchProtection under the repository lock: a branch never asked about is held, not committed onto, and nothing waits (pure) | gateway | `gateway/src/test/java/com/operametrix/ignition/git/managers/BranchProtectionTest.java` aBranchNeverAskedAboutIsHeldUnderTheLockWithoutWaiting | unit |
| POST /config-match-remote refused with Reset and undo off | gateway | `test/regression/suite.js` "Match remote is refused while the \"Reset and undo\" policy is off, the local commit stays, and the refused list is gone" | regression, regression2027 |
| POST /config-pull asks the host about branch protection outside the repository lock | gateway | `test/regression/suite.js` "Pull asks the host whether the branch is protected before taking the repository lock: a slow first answer does not hold up other config work" | regression, regression2027 |
| Match remote under the Reset and undo field (pure) | gateway | `gateway/src/test/java/com/operametrix/ignition/git/managers/PolicyGateTest.java` matchRemoteFollowsResetAndUndo | unit |
| Force delete keeps a backup ref; a merged, pushed delete keeps none (pure) | gateway | `gateway/src/test/java/com/operametrix/ignition/git/managers/BranchHygieneTest.java` unpushedBranchIsRefusedWithCountThenForced, mergedAndPushedDeleteKeepsNoBackup | unit |
| Designer Pull, Abort merge and Finish merge in Combined need the gateway's config write permission; Pull follows the policy's Sync — pull; Abort merge and Discard Changes follow Reset and undo and keep a backup ref as the page's do; a refusal shows the gateway's reason | designer | `test/regression/designer.js` "Combined › Pull without the gateway's config write permission is refused, saying so, and moves nothing", "Combined › Merge Conflicts › resolving a config file (outside the project) without the gateway's config write permission is refused and leaves it in conflict", "Combined › Merge Conflicts › Finish merge and Abort merge without the gateway's config write permission are refused, saying so, and leave the merge in progress", "Commit panel › Discard Changes (row menu) puts the file back, keeping a backup ref, and offers Undo", "Commit panel › Discard Changes is off with Reset and undo off in the Git policy, saying why, and changes nothing" | designer |
| Designer branch switch, create and delete in Combined need the gateway's config write permission | designer | `test/regression/designer.js` "Combined › Branch popup › local Switch without the gateway's config write permission is refused, saying so, and moves nothing", "Combined › Branch popup › Create Branch without the gateway's config write permission is refused and creates nothing", "Combined › Branch popup › Delete without the gateway's config write permission is refused and keeps the branch", "Combined › with the gateway's config write permission, Switch, Create Branch and Delete in the Branch popup act on the gateway repository"; also `gateway/src/test/java/com/operametrix/ignition/git/GatewayWriteTest.java` | designer |
| A loose file at a project's root is not imported as a resource; after a Designer branch switch and Abort merge in Combined it stays, and the Designer's next Pull goes through | designer | `test/regression/designer.js` "Combined › a README at the project root stays put through a Designer branch switch and Abort merge, and the next Designer Pull goes through"; also `gateway/src/test/java/com/operametrix/ignition/git/managers/LooseRootFileTest.java` | designer |
| A refusal on a Designer RPC with no throws clause keeps the gateway's reason (mock RPC) | designer | `designer/src/test/java/com/operametrix/ignition/git/RpcReasonsTest.java` | designer-unit |
| POST /branch-prs-settings | gateway | `test/regression/suite.js` "Fetch reports a deleted checked-out branch as information; pull request state says why it is off" | regression, regression2027 |
| POST /config-join | gateway | `test/regression/suite.js` "Delete versioning keeps the remote; a new repository joins the remote history" | regression, regression2027 |
| POST /project-add-peek | gateway | `test/regression/suite.js` "read a repository: branches and a project name from its title" | regression, regression2027 |
| POST /project-add | gateway | `test/regression/suite.js` "add a project from its repository: it appears, loads and shows its branch" | regression, regression2027 |
| POST /audit | gateway | `test/regression/suite.js` "audit set to Off writes the change, then nothing" | regression, regression2027 |
| Runner routes refuse a bad or missing bearer token and traversal names | gateway | `test/regression/suite.js` "traversal project names refused" | regression, regression2027 |
| POST /secret-providers | gateway | `test/regression/web.js` "Credentials › Add credential (HTTPS, stored secret) authenticates with the provider's secret" | web, web2027 |
| POST /secret-ref | gateway | `test/regression/web.js` "Remote › Save Changes with a Referenced secret authenticates with the provider's secret" | web, web2027 |
| POST /credential-check | gateway | `test/regression/web.js` "Credentials › Check asks the remote with the stored token" | web, web2027 |
| POST /project-images | gateway | `test/regression/web.js` "Projects › Edit › Images folder, then Snapshot images now" | web, web2027 |
| POST /project-snapshot-images | gateway | `test/regression/web.js` "Projects › Edit › Images folder, then Snapshot images now" | web, web2027 |
| POST /events-clear | gateway | `test/regression/web.js` "Logs › lists the events and Clear empties them" | web, web2027 |
| POST /remote-remove | gateway | `test/regression/web.js` "Remote › Remove remote… (confirmed)" | web, web2027 |
| POST /abort-merge (files back, a `-merge-abort` backup ref holding the merge) | gateway | `test/regression/web.js` "Header › Abort merge… puts the files back and keeps the merge in a backup ref" | web, web2027 |
| POST /abort-merge refused with Reset and undo off (403, the merge stays open); Audit: header merge abort (one `git merge abort` row ending "from the page header", the answer's `backup`) | gateway | `test/regression/suite.js` "header Abort merge (POST /abort-merge) is refused with Reset and undo off and the merge stays open; then it writes one git merge abort row from the page header" | regression, regression2027 |
| POST /branch-rename-master (gateway repository) | gateway | `test/regression/web.js` "Header › Rename local master to main (offered when the automatic rename failed)" | web, web2027 |
| POST /branch-rename-master (project) | gateway | `test/regression/web.js` "Projects › Rename to main (offered when the automatic rename failed)" | web, web2027 |
| GET /tree-search | gateway | `test/regression/web.js` "Git ignore › unticking a file and Save stops versioning it" | web, web2027 |
| Settings › Git ignore: the "?" pop-up opens beside its button | web | `test/regression/web.js` "Git ignore › the ? button beside the description opens its explanation beside it, not over the page's title and tabs" | web, web2027 |
| RPC pull (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Pull popup › Pull merges the remote branch and imports the ticked tags, theme and images" | designer |
| RPC push (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Push popup › Push sends the branch to the remote picked" | designer |
| RPC commit (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Commit panel › Commit commits only the ticked file, with the message typed" | designer |
| RPC getUncommitedChanges (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Commit panel › Refresh lists a change made on the gateway at once" | designer |
| RPC isRegisteredUser (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Status bar › user button opens User Credentials" | designer |
| RPC snapshotTags (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Commit panel › Tags snapshots the gateway tag providers into the project" | designer |
| Tag snapshot's read on Ignition 2027: `GitTagManager.readConfigs` falls back to `getTagConfigsAsync(TagConfigQuery)` built by reflection (the 8.3-built classes against the 2027.2.0-beta4 SDK, a stand-in provider) | gateway | `gateway/src/test2027/java/com/operametrix/ignition/git/managers/GitTagManager2027Test.java` readConfigsAsksTheProviderWithARecursiveLocalPropertiesQueryForThePaths, theSdkIsIgnition2027s | unit2027 |
| RPC snapshotThemes (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Commit panel › Themes snapshots the project's theme into the project" | designer |
| RPC snapshotImages (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Commit panel › Images snapshots the project's images folder into the project" | designer |
| RPC setupLocalRepo (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Init Repo › No, initialize locally › Initialize makes the repository and its first commit" | designer |
| RPC getRemoteBranches (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Branch popup › remote Refresh fetches and lists a new remote branch" | designer |
| RPC getCurrentBranch (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Status bar › branch button opens Branch Management listing the branches" | designer |
| RPC createBranch (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Branch popup › Create Branch creates the branch and checks it out" | designer |
| RPC checkoutBranch (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Branch popup › local Switch (row menu) switches branch" | designer |
| RPC getLocalBranchInfo (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Branch popup › local Refresh lists a branch made on the gateway" | designer |
| RPC deleteBranch (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Branch popup › Delete (row menu, confirmed) deletes the branch" | designer |
| RPC cleanupBranches (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Branch popup › Clean up… deletes the merged branches ticked" | designer |
| RPC getRepositoryLayout (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Status bar › layout notice appears when the gateway switches layout" | designer |
| RPC getPolicyRefusals (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Commit panel › Push (one remote) pushes the branch, as the remote's saved credential" (Push is enabled only when no refusal is returned) | designer |
| RPC isProjectRegistered (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Status bar › Configure opens Initialize Git Repository" | designer |
| RPC initializeProject (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Init Repo › Yes, clone from remote › Initialize clones it, behind the progress dialog" | designer |
| RPC getResourceDiff (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Commit panel › View Diff (row menu) shows the change" | designer |
| RPC getCommitHistory (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "History › Load More loads the next page of commits" | designer |
| RPC getCommitFiles (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "History › double-click a commit opens Commit Detail with the files it changed" | designer |
| RPC getCommitFileDiff (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Commit Detail › double-click a file shows its diff at that commit" | designer |
| RPC discardChanges (GitScriptInterface, called by the Designer; backup ref and Undo record as the page's Discard; driven through the real Designer) | gateway | `test/regression/designer.js` "Commit panel › Discard Changes (row menu) puts the file back, keeping a backup ref, and offers Undo", "Commit panel › Discard Changes on a project.json Ignition only rewrote (parent added) checks it out" | designer |
| RPC undoDiscard (GitScriptInterface, called by the Designer; the page's Undo of that discard only; driven through the real Designer) | gateway | `test/regression/designer.js` "Commit panel › Undo after Discard Changes puts the change back from the backup, with no commit" | designer |
| Designer discard and its undo: Commit panel paths matched to the page's resources, backup ref, Undo record, undo refused once something else was done (logic) | gateway | `gateway/src/test/java/com/operametrix/ignition/git/managers/DesignerDiscardTest.java` discardKeepsABackupRecordsItForUndoAndUndoPutsItBack, aProjectJsonIgnitionOnlyRewroteIsCheckedOutAsThePanelListsIt, aPathWithNoChangeIsRefusedAndNothingIsDiscarded, aPathOutsideTheProjectIsRefused, undoIsRefusedOnceAnotherActionCameAfterTheDiscard | unit |
| RPC initializeLocalProject (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Init Repo › No, initialize locally › Initialize makes the repository and its first commit" | designer |
| RPC revertCommit (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "History row menu › Revert Commit makes a commit that undoes it" | designer |
| RPC hasRemoteRepository (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Push popup › Push sends the branch to the remote picked" | designer |
| RPC fetch (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Fetch popup › Fetch brings the remote branch in and changes no files" | designer |
| RPC listRemotes (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Status bar › Remotes opens Manage Remotes" | designer |
| RPC addRemote (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Remotes › Add Remote (+) saves the remote with the credential picked" | designer |
| RPC removeRemote (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Remotes › Remove (row menu) deletes the remote" | designer |
| RPC setRemoteUrl (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Remotes › Edit (row menu) changes the URL" | designer |
| RPC getConflictingFiles (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Merge Conflict › Pull into a conflict opens the popup listing both files" | designer |
| RPC resolveConflict (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Merge Conflict › Take ours resolves the file to our side" | designer |
| RPC abortMerge (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Merge Conflict › Abort merge (confirmed) puts the branch back as it was" | designer |
| RPC completeMergeCommit (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Merge Conflict › Finish merge commits a merge with both parents" | designer |
| RPC getConflictDiff (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Merge Conflict › View Diff shows ours and theirs side by side" | designer |
| RPC saveUserSshKey (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Credentials › Add SSH Key saves it for this user" | designer |
| RPC deleteUserSshKey (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Credentials › Remove (row menu) deletes the SSH key" | designer |
| RPC listUserSshKeys (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Credentials › Remove (row menu) deletes the SSH key" | designer |
| RPC saveUserHttpsCredential (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Credentials › Add HTTPS Credential saves it for this user" | designer |
| RPC deleteUserHttpsCredential (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Credentials › Remove (row menu) deletes an HTTPS credential and keeps the other" | designer |
| RPC listUserHttpsCredentials (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Credentials › Remove (row menu) deletes an HTTPS credential and keeps the other" | designer |
| RPC setRemoteCredentialRef (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Remotes › Add Remote (+) saves the remote with the credential picked" | designer |
| RPC getRemoteCredentialRef (GitScriptInterface, called by the Designer; driven through the real Designer) | gateway | `test/regression/designer.js` "Commit panel › Push (one remote) pushes the branch, as the remote's saved credential" | designer |
| Blank page: Initialize versioning | web | `test/regression/web.js` "Initialize versioning (blank page)" | web, web2027 |
| Blank page: Update from remote | web | `test/regression/web.js` "Update from remote (blank page) re-attaches to the remote" | web, web2027 |
| Page tabs open (Changes, History, Projects, Settings and its Remote, Credentials, Policy, Runner and Git ignore, Logs, Help) | web | `test/regression/web.js` "Configure versioning › Open Settings › Remote", "Tabs › Changes, History, Projects, Settings, Logs and Help; Settings holds Remote, Credentials, Policy, Runner and Git ignore" | web, web2027 |
| Changes toolbar: Fetch | web | `test/regression/web.js` "Changes › toolbar Fetch updates origin and changes no files" | web, web2027 |
| Changes toolbar: Pull | web | `test/regression/web.js` "Changes › toolbar Pull merges the remote branch in" | web, web2027 |
| Changes: What changed (diff of an uncommitted resource) and Hide, Commit there, Nothing to commit | web | `test/regression/web.js` "Changes › What changed shows an uncommitted resource's change line by line and Hide closes it; Commit there records it; then Nothing to commit" | web, web2027 |
| Header: no Fetch, Pull, Match remote or Push (they are on the toolbar) | web | `test/regression/web.js` "Header › only the state, Abort merge and Configure versioning: no Fetch, Pull, Match remote or Push" | web, web2027 |
| Settings › Policy: Delete merged branches tick | web | `test/regression/web.js` "Settings › Policy › Delete merged branches tick is saved both ways" | web, web2027 |
| Changes toolbar: Match remote… (preview, confirm) | web | `test/regression/web.js` "Changes › toolbar Match remote… discards local commits after the preview" | web, web2027 |
| Changes toolbar: Match remote… Cancel | web | `test/regression/web.js` "Changes › toolbar Match remote… › Cancel keeps the local commits" | web, web2027 |
| Changes toolbar: Match remote… names each uncommitted file (one in the singular) and keeps them in a backup | web | `test/regression/web.js` "Changes › toolbar Match remote… names each uncommitted file it discards (one reads in the singular), and keeps them in a backup" | web, web2027 |
| Changes toolbar: Match remote… off with Reset and undo off | web | `test/regression/web.js` "Changes › toolbar Match remote… is off with Reset and undo off in the Git policy, and says why" | web, web2027 |
| Changes toolbar: Push, confirm | web | `test/regression/web.js` "Changes › toolbar Push sends the branch as writer" | web, web2027 |
| Changes toolbar: Push, Cancel | web | `test/regression/web.js` "Changes › toolbar Push › Cancel pushes nothing" | web, web2027 |
| Changes toolbar: Match remote… with 20 uncommitted files fits 1366×640 (three named, the rest counted; Show all in a scrolling box) | web | `test/regression/web.js` "Changes › toolbar Match remote… with 20 uncommitted files fits 1366×640 with no page scroll: three named, and 17 more, Show all lists the 20 in a box that scrolls; Cancel keeps them" | web, web2027 |
| Header: Abort merge… confirm | web | `test/regression/web.js` "Header › Abort merge… puts the files back and keeps the merge in a backup ref" | web, web2027 |
| Header: Abort merge… confirm says the resolutions are kept in a backup for 7 days; Cancel | web | `test/regression/web.js` "Header › Abort merge… › Cancel leaves the merge open" | web, web2027 |
| Header: Abort merge… off with Reset and undo off, saying why | web | `test/regression/web.js` "Header › Abort merge… is off with Reset and undo off in the Git policy, and says why" | web, web2027 |
| Header: Rename local master to main | web | `test/regression/web.js` "Header › Rename local master to main (offered when the automatic rename failed)" | web, web2027 |
| Changes toolbar: Join remote history… confirm | web | `test/regression/web.js` "Changes › toolbar Join remote history… puts this gateway on top of an unrelated remote" | web, web2027 |
| Changes toolbar: Join remote history… Cancel | web | `test/regression/web.js` "Changes › toolbar Join remote history… › Cancel changes nothing" | web, web2027 |
| Header: Configure versioning button (opens drawer) | web | `test/regression/web.js` "History › Set the gateway remote opens Configure versioning" | web, web2027 |
| Configure versioning drawer: Open Settings › Remote | web | `test/regression/web.js` "Configure versioning › Open Settings › Remote" | web, web2027 |
| First-run checklist (Changes and Configure versioning): initialise, remote, credential, first push, each ticking itself off | web | `test/regression/web.js` "Set up versioning › the checklist ticks off initialise, remote, credential and first push, and goes once all four are done" | web, web2027 |
| First-run checklist on Changes: the credential step's Settings › Remote link | web | `test/regression/web.js` "Set up versioning › on Changes, the credential step's Settings › Remote link opens Settings › Remote" | web, web2027 |
| First-run checklist in Configure versioning: Changes › Push link (closes the drawer) | web | `test/regression/web.js` "Set up versioning › Configure versioning's Changes › Push link closes the drawer and opens Changes" | web, web2027 |
| First-run checklist on Changes: one line (next step, its link), All four steps opens the four over the page | web | `test/regression/web.js` "Layout › at 1366×640, initialised with the set-up line: no tab or sub-tab scrolls the page; on Changes, with 12 uncommitted files, Commit is on screen; All four steps opens over the page without a scroll" | web, web2027 |
| Layout: every tab and Settings' and Help's own tabs at 1366×640 with no page scroll, not initialised (Initialize versioning on screen) | web | `test/regression/web.js` "Layout › at 1366×640, not initialised: no tab or sub-tab scrolls the page (Changes with its set-up line), and Initialize versioning is on screen" | web, web2027 |
| Layout: every tab and sub-tab at 1366×640, initialised with the set-up line; Changes' commit panel and Commit on screen with 12 uncommitted files | web | `test/regression/web.js` "Layout › at 1366×640, initialised with the set-up line: no tab or sub-tab scrolls the page; on Changes, with 12 uncommitted files, Commit is on screen; All four steps opens over the page without a scroll" | web, web2027 |
| Layout: every tab and sub-tab at 1366×640, set up (no set-up line); Commit on screen with 12 uncommitted files | web | `test/regression/web.js` "Layout › at 1366×640, set up (remote pushed, no set-up line): no tab or sub-tab scrolls the page; on Changes, with 12 uncommitted files, Commit is on screen" | web, web2027 |
| Configure versioning drawer: Delivery select, branch, interval, Save | web | `test/regression/web.js` "Configure versioning › Delivery saved (Sync — replace, branch, interval)" | web, web2027 |
| Configure versioning drawer: opened before the remote record loads, its delivery fields fill in when it arrives | web | `test/regression/web.js` "Configure versioning › opened before the remote record has loaded, the delivery fields fill in when it arrives" | web, web2027 |
| Configure versioning drawer: Sync now | web | `test/regression/web.js` "Configure versioning › Sync now brings the branch in" | web, web2027 |
| Configure versioning drawer: Cancel | web | `test/regression/web.js` "Configure versioning › Cancel saves nothing" | web, web2027 |
| Configure versioning drawer: policy-refused deliveries disabled | web | `test/regression/web.js` "Configure versioning › Delivery refused by the policy is listed disabled and cannot be picked" | web, web2027 |
| Configure versioning drawer: Delivery Sync — pull (Combined) | web | `test/regression/web.js` "Configure versioning (Combined) › Delivery Sync — pull saved" | web, web2027 |
| Configure versioning drawer, layout: Switch to Combined… confirm | web | `test/regression/web.js` "Configure versioning › Layout › Switch to Combined…" | web, web2027 |
| Configure versioning drawer, layout: Switch to Combined… Cancel | web | `test/regression/web.js` "Configure versioning › Layout › Switch to Combined… › Cancel keeps the layout" | web, web2027 |
| Configure versioning drawer, layout: Switch to Separate… confirm, restore history ticked | web | `test/regression/web.js` "Configure versioning › Layout › Switch to Separate… with earlier history restored" | web, web2027 |
| Configure versioning drawer, layout: Restore history unticked | web | `test/regression/web.js` "Configure versioning › Layout › Restore history unticked gives each project a new repository" | web, web2027 |
| Configure versioning drawer, layout: Archive leftover .git ticked | web | `test/regression/web.js` "Configure versioning › Layout › Archive leftovers ticked moves a project's own .git to var/git-archive" | web, web2027 |
| Configure versioning drawer, layout: Archive leftover .git unticked | web | `test/regression/web.js` "Configure versioning › Layout › Archive leftovers unticked: a project's own .git refuses the switch and stays" | web, web2027 |
| Configure versioning drawer, delete: Delete versioning confirm (keeps remote) | web | `test/regression/web.js` "Configure versioning › Delete versioning keeps the saved remote" | web, web2027 |
| Configure versioning drawer, delete: Also remove the saved remote tick | web | `test/regression/web.js` "Configure versioning › Delete versioning with Also remove the saved remote" | web, web2027 |
| Configure versioning drawer, delete: Cancel | web | `test/regression/web.js` "Configure versioning › Delete › Cancel keeps versioning" | web, web2027 |
| Settings › Remote: Save Changes (URI, branch, username, token) | web | `test/regression/web.js` "Remote › Save Changes stores the URI, branch, username and token" | web, web2027 |
| Settings › Remote: Save Changes with referenced secret (provider, secret name) | web | `test/regression/web.js` "Remote › Save Changes with a Referenced secret authenticates with the provider's secret" | web, web2027 |
| Settings › Remote: Test connection | web | `test/regression/web.js` "Remote › Test connection reaches the server with the token" | web, web2027 |
| Settings › Remote: Create token on GitHub | web | `test/regression/web.js` "Remote › Create token on GitHub opens the host's token page" | web, web2027 |
| Settings › Remote: Remove remote… confirm | web | `test/regression/web.js` "Remote › Remove remote… (confirmed)" | web, web2027 |
| Settings › Remote: Remove remote… Cancel | web | `test/regression/web.js` "Remote › Remove remote… › Cancel keeps the remote" | web, web2027 |
| Settings › Remote: Remove remote… on the blank page | web | `test/regression/web.js` "Remote › Remove remote… on the blank page (remote kept by Delete versioning)" | web, web2027 |
| Settings › Credentials: Add credential, HTTPS typed token | web | `test/regression/web.js` "Credentials › Add credential (HTTPS, typed token)" | web, web2027 |
| Settings › Credentials: Add credential, HTTPS stored secret | web | `test/regression/web.js` "Credentials › Add credential (HTTPS, stored secret) authenticates with the provider's secret" | web, web2027 |
| Settings › Credentials: Add credential, SSH key | web | `test/regression/web.js` "Credentials › Add credential (SSH key, typed)" | web, web2027 |
| Settings › Credentials: Add credential Cancel | web | `test/regression/web.js` "Credentials › Add credential › Cancel stores nothing" | web, web2027 |
| Settings › Credentials: Edit (rename) | web | `test/regression/web.js` "Credentials › Edit keeps the credential and renames it" | web, web2027 |
| Settings › Credentials: Edit Cancel | web | `test/regression/web.js` "Credentials › Edit › Cancel keeps the name" | web, web2027 |
| Settings › Credentials: Remove confirm | web | `test/regression/web.js` "Credentials › Remove (confirmed)" | web, web2027 |
| Settings › Credentials: Remove Cancel | web | `test/regression/web.js` "Credentials › Remove › Cancel keeps it" | web, web2027 |
| Settings › Credentials: Check | web | `test/regression/web.js` "Credentials › Check asks the remote with the stored token" | web, web2027 |
| Settings › Credentials: the list reloading (after Check) keeps the table and keyboard focus | web | `test/regression/web.js` "Credentials › the list reloading after Check keeps the table in place: the row's Edit button keeps keyboard focus" | web, web2027 |
| Settings › Credentials: a list that cannot be read shows the error and Try again, not "None yet" | web | `test/regression/web.js` "Credentials › a list that cannot be read says so with the gateway's words, not \"None yet\"; Try again then shows the table" | web, web2027 |
| Settings › Credentials: Pull request status Save | web | `test/regression/web.js` "Credentials › Pull request status saved" | web, web2027 |
| Settings › Credentials: Edit ⋮ Create Override confirm | web | `test/regression/web.js` "Credentials › Edit › ⋮ Create Override in Dev" | web, web2027 |
| Settings › Credentials: Edit ⋮ Create Override Cancel | web | `test/regression/web.js` "Credentials › Edit › ⋮ Create Override › Cancel creates nothing" | web, web2027 |
| Settings › Credentials: Edit ⋮ Remove Override confirm | web | `test/regression/web.js` "Credentials › Edit › pick the Dev definition › ⋮ Remove Override › Cancel keeps it" | web, web2027 |
| Settings › Credentials: Edit ⋮ Remove Override Cancel | web | `test/regression/web.js` "Credentials › Edit › pick the Dev definition › ⋮ Remove Override › Cancel keeps it" | web, web2027 |
| Settings › Runner: Save Changes (enable, new token) | web | `test/regression/web.js` "Runner › Save Changes turns deliveries on and issues a token that works" | web, web2027 |
| Settings › Runner: Copy token | web | `test/regression/web.js` "Runner › Copy puts the token on the clipboard" | web, web2027 |
| Settings › Policy: Save Changes (every setting) | web | `test/regression/web.js` "Policy › Save Changes stores every setting" | web, web2027 |
| Settings › Policy: ? help | web | `test/regression/web.js` "Policy › ? shows what a setting allows" | web, web2027 |
| Settings › Policy: Audit log Edit, Save | web | `test/regression/web.js` "Policy › Audit log › Edit saves the profile choice" | web, web2027 |
| Settings › Policy: Audit log Edit, Cancel | web | `test/regression/web.js` "Policy › Audit log › Edit › Cancel keeps the profile choice" | web, web2027 |
| Projects: Edit, version a project local-only | web | `test/regression/web.js` "Projects › Edit › version a project local-only" | web, web2027 |
| Projects: Edit, version a project with remote and credential | web | `test/regression/web.js` "Projects › Edit › version a project with a remote and credential" | web, web2027 |
| Projects: Edit, change remote URL and credential | web | `test/regression/web.js` "Projects › Edit › change a project's remote URL and credential" | web, web2027 |
| Projects: Edit Cancel | web | `test/regression/web.js` "Projects › Edit › Cancel keeps the remote URL" | web, web2027 |
| Projects: Edit, Delivery Sync — pull (branch, interval, user) | web | `test/regression/web.js` "Projects › Edit › Delivery: Sync — pull with branch, interval and user" | web, web2027 |
| Projects: Edit, Sync — replace with project properties kept/taken | web | `test/regression/web.js` "Projects › Edit › Sync — replace with project properties taken from the branch" | web, web2027 |
| Projects: Edit, policy-refused deliveries disabled | web | `test/regression/web.js` "Projects › Edit › Delivery refused by the policy is listed disabled and cannot be picked" | web, web2027 |
| Projects: Edit, Images folder and Snapshot images now | web | `test/regression/web.js` "Projects › Edit › Images folder, then Snapshot images now" | web, web2027 |
| Projects: Edit, Runner — release (Combined) | web | `test/regression/web.js` "Projects (Combined) › Edit › Runner — release with properties from the branch" | web, web2027 |
| Projects: Sync now | web | `test/regression/web.js` "Projects › Sync now pulls the project's branch" | web, web2027 |
| Projects: Rename to main | web | `test/regression/web.js` "Projects › Rename to main (offered when the automatic rename failed)" | web, web2027 |
| Projects: Add from repository (Read repository, clone) | web | `test/regression/web.js` "Projects › Add from repository clones a new project" | web, web2027 |
| Projects: Add from repository Cancel | web | `test/regression/web.js` "Projects › Add from repository › Cancel adds nothing" | web, web2027 |
| Projects (Combined): Add from repository hidden | web | `test/regression/web.js` "Projects (Combined) › Add from repository is off" | web, web2027 |
| Projects: row ⋮ Move Definition confirm | web | `test/regression/web.js` "Projects › row ⋮ Move Definition moves a delivery from Dev to Prod" | web, web2027 |
| Projects: row ⋮ Move Definition Cancel | web | `test/regression/web.js` "Projects › ⋮ Move Definition › Cancel leaves it in Dev" | web, web2027 |
| History: Set the gateway remote (no remote) | web | `test/regression/web.js` "History › Set the gateway remote opens Configure versioning" | web, web2027 |
| History: Set this project's remote (opens Projects) | web | `test/regression/web.js` "History › Set this project's remote opens the Projects tab" | web, web2027 |
| History: repository picker (gateway, project) | web | `test/regression/web.js` "History › the repository picker loads the gateway repository, then a project" | web, web2027 |
| History: a picked project that stops being versioned shows as not versioned in the picker, and keeps that label while the list is read again (Stash); one that no longer exists shows its name alone | web | `test/regression/web.js` "History › a project that stops being versioned while picked is shown in the picker as not versioned; one that no longer exists is shown by its name alone" | web, web2027 |
| Changes and History: repository picker shown and usable while a graph loads and after one fails | web | `test/regression/web.js` "Changes and History › the repository picker is there and switches repository while a graph loads and after one fails" | web, web2027 |
| Changes and History: repository picker menu opened while a graph loads stays open when it arrives, and picks; keyboard focus stays in the menu across the load and is on the picker after the pick | web | `test/regression/web.js` "Changes and History › the repository picker's menu opened while a graph loads stays open when it arrives, and picks the repository" | web, web2027 |
| History: search by message | web | `test/regression/web.js` "History › search by message shows exactly the commits that match" | web, web2027 |
| History: search by author | web | `test/regression/web.js` "History › search by author shows exactly the commits that match" | web, web2027 |
| History: search by SHA | web | `test/regression/web.js` "History › search by SHA shows exactly the commits that match" | web, web2027 |
| History: search by resource | web | `test/regression/web.js` "History › search by resource shows exactly the commits that match" | web, web2027 |
| History: sidebar local and remote branches, tags, stashes | web | `test/regression/web.js` "History › the sidebar lists the branches, tags and stashes on disk" | web, web2027 |
| History: double-click a local branch (gateway repository) | web | `test/regression/web.js` "History › double-click a local branch switches to it (gateway repository)" | web, web2027 |
| History: double-click a local branch (project) | web | `test/regression/web.js` "History › double-click a local branch switches to it (project)" | web, web2027 |
| History: double-click a branch only on the remote | web | `test/regression/web.js` "History › double-click a branch only on the remote switches to it" | web, web2027 |
| History: double-click, Cancel (project) | web | `test/regression/web.js` "History › double-click › Cancel stays on the branch" | web, web2027 |
| History: double-click, Cancel (remote branch) | web | `test/regression/web.js` "History › Switch › Cancel stays on the branch" | web, web2027 |
| History: Switch refused on a dirty tree | web | `test/regression/web.js` "History › double-click on a dirty tree is refused with the files and moves nothing" | web, web2027 |
| History: Switch refused for unrelated history | web | `test/regression/web.js` "History › Switch to a branch with no history in common is refused and deletes nothing" | web, web2027 |
| History: graph label click switches | web | `test/regression/web.js` "History › a branch label in the graph switches to it" | web, web2027 |
| History: commit detail and Copy SHA | web | `test/regression/web.js` "History › a commit opens its detail; Copy SHA puts the SHA on the clipboard" | web, web2027 |
| History: commit detail resource diff | web | `test/regression/web.js` "History › a changed resource in the commit detail shows its old and new content" | web, web2027 |
| History: diff Split / Inline toggle (kept across reloads) | web | `test/regression/web.js` "History › Inline shows one column with − and + rows and both line numbers, Split pairs them, and the choice is kept" | web, web2027 |
| History: a view.json's component changes in the commit detail | web | `test/regression/web.js` "History › a view.json change lists the component changed and the one added, with the old and new value" | web, web2027 |
| History: a large diff is cut at 1000 lines with a note | web | `test/regression/web.js` "History › a diff over 1000 lines draws the first 1000 and says how many there are" | web, web2027 |
| History: no page scroll at 1366×640 (with a text diff, a view's components and a large diff open, Split and Inline; the toolbar on a project and the gateway repository, the project Push dialog) | web | `test/regression/web.js` "History › no page scroll and no stray scroll bars at 1366×640" | web, web2027 |
| History: Delete (merged) confirm | web | `test/regression/web.js` "History › Delete a merged branch" | web, web2027 |
| History: Delete Cancel | web | `test/regression/web.js` "History › Delete › Cancel keeps the branch" | web, web2027 |
| History: Delete anyway (unmerged) | web | `test/regression/web.js` "History › Delete anyway removes an unmerged branch" | web, web2027 |
| History: Delete anyway? Keep it | web | `test/regression/web.js` "History › Delete anyway? › Keep it keeps the unmerged branch" | web, web2027 |
| History: Merge this branch in (Update from…) | web | `test/regression/web.js` "History › Merge this branch in" | web, web2027 |
| History: Open pull request | web | `test/regression/web.js` "History › Open pull request opens the host's compare page" | web, web2027 |
| History: Set up pull request status | web | `test/regression/web.js` "History › Set up pull request status opens Credentials" | web, web2027 |
| History: ? help | web | `test/regression/web.js` "History › ? shows the branch actions help" | web, web2027 |
| History: right-click › Create branch here… (project) | web | `test/regression/web.js` "History › right-click › Create branch here… makes the branch at that commit and labels its row (project)" | web, web2027 |
| History: Create branch here… with Check out after creating (gateway repository) | web | `test/regression/web.js` "History › right-click › Create branch here… with Check out after creating switches the gateway to it" | web, web2027 |
| History: Create branch here… refused for a taken or invalid name | web | `test/regression/web.js` "History › Create branch here… with a name already taken says so and creates nothing" | web, web2027 |
| History: Create branch here… Cancel | web | `test/regression/web.js` "History › Create branch here… › Cancel creates nothing" | web, web2027 |
| History: keyboard: row Enter, Actions menu › Create tag here… (annotated) | web | `test/regression/web.js` "History › keyboard: a row, Enter, Actions › Create tag here… with a message makes an annotated tag" | web, web2027 |
| History: right-click › Create tag here… (lightweight) | web | `test/regression/web.js` "History › right-click › Create tag here… without a message makes a lightweight tag" | web, web2027 |
| History: right-click › Copy SHA | web | `test/regression/web.js` "History › right-click › Copy SHA puts that commit's SHA on the clipboard" | web, web2027 |
| History: commit panel › tick, message, Commit (project, Separate) | web | `test/regression/web.js` "History › commit panel (project) › tick one resource, a message, Commit: only it is committed, as the signed-in user" | web, web2027 |
| History: N uncommitted — Commit… (back to the panel from a commit's detail) | web | `test/regression/web.js` "History › commit panel (project) › Amend the last commit: message prefilled, the ticked file goes into it" | web, web2027 |
| History: commit panel › Amend the last commit (prefilled message) | web | `test/regression/web.js` "History › commit panel (project) › Amend the last commit: message prefilled, the ticked file goes into it" | web, web2027 |
| History: commit panel keeps a typed message when its changes are committed elsewhere (Nothing left to commit) | web | `test/regression/web.js` "History › commit panel (project) › a typed message survives the changes being committed elsewhere: the panel stays, says nothing is left to commit, and keeps the text and focus" | web, web2027 |
| History: commit panel keeps its message and ticks across opening a commit | web | `test/regression/web.js` "History › commit panel (project) › a message and ticks being written survive opening a commit: back from it with \"uncommitted — Commit…\", both are still there" | web, web2027 |
| History: commit panel › Amend off once the last commit is pushed | web | `test/regression/web.js` "History › commit panel › Amend is off once the last commit is on the remote, and says so" | web, web2027 |
| History: commit panel › Commit (gateway configuration), the auto-commit held while a file is ticked, and a list read landing while the commit runs (its reply held back 16 s) does not call the file gone | web | `test/regression/web.js` "History › commit panel (gateway configuration) commits the ticked file only, after the auto-commit's sweeps and its first hold have run out" | web, web2027 |
| History: commit panel (gateway configuration) › the auto-commit stays held while a commit is open in the panel's place | web | `test/regression/web.js` "History › commit panel (gateway configuration) ticked and typed, then a commit opened: the auto-commit stays off the ticked file until the panel commits it" | web, web2027 |
| History: commit panel (gateway configuration) › a hidden tab asks at once for the 120 s hold (Chrome runs a hidden tab's timers once a minute) | web | `test/regression/web.js` "History › commit panel (gateway configuration) with a file ticked, the tab being hidden asks the gateway at once for its longer hold" | web, web2027 |
| History: commit panel (gateway configuration) › a tab frozen past its hold says, when it wakes, which ticked file is no longer uncommitted (a discarded tab reloads with no ticks and says nothing: not tested, nothing to show) | web | `test/regression/web.js` "History › commit panel (gateway configuration) with a file ticked, a tab frozen past its hold says when it wakes that the ticked file is no longer uncommitted" | web, web2027 |
| History: commit panel (gateway configuration) › a ticked file committed behind the panel's back is named (committed with git while the hold is still on, standing in for a module restart's leftover sweep; a file swept and edited again between two reads is not said: not tested) | web | `test/regression/web.js` "History › commit panel (gateway configuration) with a file ticked, the file committed behind the panel's back is named as no longer uncommitted" | web, web2027 |
| Changes: an operation refused for a stale CSRF token (as after a session renewal) asks for the current one and is sent again once, and succeeds | web | `test/regression/web.js` "Changes › toolbar Fetch sent with a stale CSRF token asks for the current one and sends again once" | web, web2027 |
| Changes: an operation refused with 403 while the CSRF token stays the same (a permission, the Git policy) is sent once, not again | web | `test/regression/web.js` "Changes › toolbar Fetch refused with 403 while the CSRF token stays the same is sent once" | web, web2027 |
| Changes: two operations (toolbar Fetch and the commit panel's hold) refused for a stale CSRF token, the second refusal landing after the first one's resend renewed the page's token: each is sent again once with the current token and succeeds | web | `test/regression/web.js` "Changes › two operations refused for a stale CSRF token, the second refusal landing after the first one's resend: each is sent again once with the current token and succeeds" | web, web2027 |
| Changes: two operations (toolbar Fetch and the commit panel's hold) refused together for a stale CSRF token ask `/csrf` once (the second refusal shares the request still out) and are each sent again once with the current token | web | `test/regression/web.js` "Changes › two operations refused together for a stale CSRF token ask for the current token once and are each sent again once" | web, web2027 |
| Changes: an operation whose CSRF token request never answers gives up on it within the minute and is sent (so it cannot stay counted as running; the 30-minute request timeout itself: not tested) | web | `test/regression/web.js` "Changes › toolbar Fetch with the CSRF token request never answering gives up on it within the minute and sends the operation" | web, web2027 |
| History: commit panel (gateway configuration) › after the panel's own commit, the read after the one it sets off is compared: a ticked file committed behind its back after that read is named on the next one (that the read the commit sets off is passed over is the Stash check's; a renamed never-committed resource's false alarm: not tested) | web | `test/regression/web.js` "History › commit panel (gateway configuration) after the panel's own commit, a ticked file committed behind its back is named on the next list read" | web, web2027 |
| History: commit panel (gateway configuration) › a ticked file that leaves the list and comes back is unticked, and no hold is asked for it | web | `test/regression/web.js` "History › commit panel (gateway configuration) a ticked file that leaves the list and comes back is unticked, and the page asks for no hold for it" | web, web2027 |
| History: commit panel (project) › the page's own Stash takes a ticked file off the list without the "no longer uncommitted" toast | web | `test/regression/web.js` "History › commit panel (project) with a file ticked, the page's own Stash takes it off the list without calling it gone" | web, web2027 |
| History: commit panel (gateway configuration) open with nothing ticked: no hold | web | `test/regression/web.js` "History › commit panel (gateway configuration) open with nothing ticked or typed: the auto-commit still commits" | web, web2027 |
| History: commit panel › Commit and right-click › Revert… (Combined project) | web | `test/regression/web.js` "History (Combined) › commit panel on a project commits only its ticked file; Revert… undoes it" | web, web2027 |
| History: right-click › Revert… (project) | web | `test/regression/web.js` "History › right-click › Revert… (project) makes a commit undoing it, as the signed-in user" | web, web2027 |
| History: right-click › Revert… refused (uncommitted work), shown on the page | web | `test/regression/web.js` "History › right-click › Revert… with uncommitted work shows the refusal and changes nothing" | web, web2027 |
| History: right-click › Cherry-pick onto the branch… (gateway configuration) | web | `test/regression/web.js` "History › right-click › Cherry-pick onto the branch… (gateway configuration) applies a side branch's commit as the signed-in user" | web, web2027 |
| History: right-click › Revert… / Cherry-pick… › Cancel (HEAD kept) | web | `test/regression/web.js` "History › the commit panel and the Revert and Cherry-pick confirms fit at 1366×640 with no page scroll" | web, web2027 |
| History: commit panel, Revert and Cherry-pick confirms at 1366×640 | web | `test/regression/web.js` "History › the commit panel and the Revert and Cherry-pick confirms fit at 1366×640 with no page scroll" | web, web2027 |
| History: right-click › Reset main to here… preview and Mixed (project) | web | `test/regression/web.js` "History › right-click › Reset main to here… (project) lists the commits leaving; Mixed moves the branch and keeps the files as uncommitted changes" | web, web2027 |
| History: Reset… Hard (preview of files and uncommitted edit, backup ref) | web | `test/regression/web.js` "History › Reset… Hard previews the files and the uncommitted edit, keeps them in a backup, and moves the branch" | web, web2027 |
| History: Reset… below the upstream refused in the dialog | web | `test/regression/web.js` "History › Reset… below the upstream is refused in the dialog with the reason; Reset is off and nothing moves" | web, web2027 |
| History: Reset… Cancel | web | `test/regression/web.js` "History › the Reset dialog, the Discard and Undo confirms fit at 1366×640 with no page scroll; Cancel changes nothing" | web, web2027 |
| History (Combined): Reset… says whole gateway; Hard refused with another project's change | web | `test/regression/web.js` "History (Combined) › Reset… on a project says it moves the whole gateway; Hard with another project's uncommitted change is refused in the dialog" | web, web2027 |
| History: commit panel › Discard… (confirm) and toolbar Undo discard… | web | `test/regression/web.js` "History › commit panel › Discard… puts the ticked resource back and keeps the change in a backup; Undo discard… restores it" | web, web2027 |
| History: commit panel › Discard… Cancel, toolbar Undo… Cancel | web | `test/regression/web.js` "History › the Reset dialog, the Discard and Undo confirms fit at 1366×640 with no page scroll; Cancel changes nothing" | web, web2027 |
| History toolbar: Undo reset… (mixed and hard) | web | `test/regression/web.js` "History › toolbar Undo reset… says what it will do, then puts the branch back", "History › toolbar Undo reset… after a hard reset puts the commits, the files and the uncommitted edit back" | web, web2027 |
| History toolbar: Undo commit… | web | `test/regression/web.js` "History › toolbar Undo commit… after a panel commit puts the change back as uncommitted" | web, web2027 |
| History toolbar: Undo off after a newer commit, after a push (with the reason) | web | `test/regression/web.js` "History › toolbar Undo is off once a newer commit is made, and says why", "History › toolbar Undo is off once the commit is pushed, and says why" | web, web2027 |
| History: Reset…, Discard… and Undo off with the policy's Reset and undo off | web | `test/regression/web.js` "History › with Reset and undo off in the Git policy, Reset…, Discard… and Undo are off and say why" | web, web2027 |
| History: Reset dialog, Discard and Undo confirms at 1366×640 | web | `test/regression/web.js` "History › the Reset dialog, the Discard and Undo confirms fit at 1366×640 with no page scroll; Cancel changes nothing" | web, web2027 |
| History toolbar: Stash… (message, confirm) and Pop; sidebar lists the stash | web | `test/regression/web.js` "History › toolbar Stash… with a message stashes the uncommitted change and puts the file back; the sidebar lists it; Pop puts it back and takes it off" | web, web2027 |
| History toolbar: Undo stash…, Undo pop… | web | `test/regression/web.js` "History › toolbar Undo stash… puts the stashed changes back and takes the stash off; Undo pop… puts the stash back" | web, web2027 |
| Graph sidebar stash › Actions › Apply, Pop, Drop… (confirm), Drop… Cancel | web | `test/regression/web.js` "History › sidebar stash › Actions › Apply keeps the entry; Pop takes it off; Drop… › Cancel keeps it; Drop… (confirmed) removes it" | web, web2027 |
| History: Pop that conflicts refused on the page | web | `test/regression/web.js` "History › Pop of a stash that conflicts is refused on the page with the reason; the file and the stash stay" | web, web2027 |
| History: Stash…, Pop and the stash menu off with Commits off; Drop… off with Reset and undo off | web | `test/regression/web.js` "History › with Commits off, Stash… and Pop are off and say why; with Reset and undo off, the stash menu's Drop… is off" | web, web2027 |
| History: Stash dialog, stash menu and Drop confirm at 1366×640; Stash… Cancel | web | `test/regression/web.js` "History › the Stash dialog, the stash menu and the Drop confirm fit at 1366×640 with no page scroll" | web, web2027 |
| History: toolbar Pull (project) refused with the files, Resolve conflicts…, Conflicts panel, Base / Ours / Theirs panes, Take theirs, Take ours, Edit merged… › Save merged, Finish merge; conflict view and editor at 1366×640 | web | `test/regression/web.js` "History › Conflicts (project) › toolbar Pull refused into the Conflicts state with the files, which fits 1366×640 with its list in a box of its own; Resolve conflicts… lists them; a view opens with Base, Ours and Theirs and the page fits 1366×640; Take theirs, Take ours and Edit merged… resolve them; Finish merge commits as the signed-in user" | web, web2027 |
| History: Conflicts panel's Finish merge off with Commits off, Abort merge… off with Reset and undo off; Abort merge… › Cancel; Abort merge | web | `test/regression/web.js` "History › Conflicts (project) › Finish merge is off with Commits off and Abort merge… with Reset and undo off, each saying why; Abort merge… › Cancel leaves it open; Abort merge puts HEAD and the files back and keeps the merge in a backup" | web, web2027 |
| History: Edit merged… › a refused Save merged keeps the merge editor (text, caret, focus); a resolving one puts focus on the Conflicts list | web | `test/regression/web.js` "History › Conflicts (project) › a refused Save merged keeps the merge editor and puts focus back in the text with its caret where it was; a Save merged that resolves the last file puts focus on the Conflicts list" | web, web2027 |
| History: Edit merged… › the open file resolved outside the page closes its editor; the text is never saved into another file | web | `test/regression/web.js` "History › Conflicts (project) › text typed for one file is never saved into another: the open file resolved outside the page closes its merge editor, and the other file stays in conflict and untouched" | web, web2027 |
| History: conflict view focus › a refused Take ours clicked without focus, and Save merged leaving a resource one file, keep focus in the view | web | `test/regression/web.js` "History › Conflicts (project) › a refused Take ours clicked without focus leaves focus in the conflict view; Save merged on one of two files leaves focus in the view once the resource is down to one file" | web, web2027 |
| History: conflict view focus › the focus a resolve leaves for later is dropped once the user moves on (list failing, typing in another file's editor) | web | `test/regression/web.js` "History › Conflicts (project) › with the conflicts list failing after a resolve, the user goes on to the other file and types: focus stays in the text when the list arrives" | web, web2027 |
| History: a conflict file that cannot be read (error, Try again) | web | `test/regression/web.js` "History › Conflicts (project) › a conflict file that cannot be read says so with the gateway's words and a Try again, which then shows its sides" | web, web2027 |
| History: Conflicts on the gateway repository (Resolve conflicts…, Take theirs, Finish merge; gateway loads the holiday) | web | `test/regression/web.js` "History › Conflicts (gateway repository) › toolbar Pull refused into the Conflicts state with the file; Resolve conflicts…, Take theirs on a holiday and Finish merge commit as the signed-in user and the gateway loads the incoming holiday" | web, web2027 |
| History (Combined): Conflicts on a project (Resolve conflicts…, Take ours, Finish merge) | web | `test/regression/web.js` "History (Combined) › Conflicts › toolbar Pull on a project refused into the Conflicts state with the file; Resolve conflicts… lists the project's resource project-relative; Take ours and Finish merge commit the gateway repository as the signed-in user" | web, web2027 |
| History (Combined): Stash… on a project, entry off from another project, Pop | web | `test/regression/web.js` "History (Combined) › Stash… on a project takes only its files (another project's edit stays); from that project the entry's Apply, Pop and Drop… are off; Pop puts it back" | web, web2027 |
| History: sidebar tag Delete confirm | web | `test/regression/web.js` "History › sidebar › Delete a tag (confirmed) deletes only that tag; the confirm says a pushed copy stays on the remote" | web, web2027 |
| History: sidebar tag Delete Cancel | web | `test/regression/web.js` "History › sidebar › Delete a tag › Cancel keeps it" | web, web2027 |
| History: commit menu and create/delete dialogs at 1366×640 (menu inside the window, no page scroll) | web | `test/regression/web.js` "History › the commit menu and the create and delete dialogs fit at 1366×640 with no page scroll" | web, web2027 |
| History (Combined): Switch switches every project | web | `test/regression/web.js` "History (Combined) › checking out a branch switches every project" | web, web2027 |
| History (Combined): a project's search and commit detail | web | `test/regression/web.js` "History (Combined) › a project's search and commit detail see only that project, paths project-relative" | web, web2027 |
| History (Combined): right-click › Create tag here… on a project | web | `test/regression/web.js` "History (Combined) › right-click › Create tag here… on a project tags the gateway repository at that commit" | web, web2027 |
| History toolbar: Push (gateway repository), with a tag | web | `test/regression/web.js` "History › toolbar Push (gateway repository) pushes the branch and a new tag as writer" | web, web2027 |
| History toolbar: Fetch and Pull (gateway repository) | web | `test/regression/web.js` "History › toolbar Fetch (gateway repository) shows ↓1 and changes no files; Pull brings the commit in and draws it" | web, web2027 |
| History toolbar: Match remote… (gateway repository) | web | `test/regression/web.js` "History › toolbar Match remote… (gateway repository) discards local commits after the preview" | web, web2027 |
| History toolbar: Join remote history… (gateway repository) | web | `test/regression/web.js` "History › toolbar Join remote history… (gateway repository) puts this gateway on top of an unrelated remote" | web, web2027 |
| History toolbar: Push… on a project (Separate), with a tag, as the project's credential | web | `test/regression/web.js` "History › toolbar Push… on a project sends the branch and its new tag as the project's credential" | web, web2027 |
| History toolbar: Push… Cancel on a project | web | `test/regression/web.js` "History › toolbar Push… › Cancel on a project pushes nothing" | web, web2027 |
| History toolbar: Fetch on a project | web | `test/regression/web.js` "History › toolbar Fetch on a project shows ↓1 and changes no files" | web, web2027 |
| History toolbar: Pull on a project | web | `test/regression/web.js` "History › toolbar Pull on a project brings the remote commit in and the graph reloads (↓0)" | web, web2027 |
| History toolbar: a project with no remote (disabled, says why) | web | `test/regression/web.js` "History › a project with no remote: Fetch, Pull and Push… are disabled and say why" | web, web2027 |
| Graph toolbar (Combined): a project's toolbar acts on the gateway repository | web | `test/regression/web.js` "History (Combined) › a project's toolbar says it acts on the gateway repository; Push pushes it as writer" | web, web2027 |
| History: Reset… opens on Hard; Soft and Mixed behind Advanced | web | `test/regression/web.js` "History › Reset… opens on Hard, saying what it keeps in a backup; Soft and Mixed are only behind Advanced; Cancel changes nothing" | web, web2027 |
| History: Switch button on a local and a remote-only branch row | web | `test/regression/web.js` "History › Switch on a local branch row switches to it (gateway repository); Switch on a remote-only row makes a tracking branch" | web, web2027 |
| History: a gateway commit's resources | web | `test/regression/web.js` "History › a gateway commit lists its resources" | web, web2027 |
| History: a gateway commit's resource diff | web | `test/regression/web.js` "History › a gateway commit's resource opens its diff" | web, web2027 |
| History: commit menu Restore this version…, confirm | web | `test/regression/web.js` "History › right-click › Restore this version… brings a deleted resource back, as a new commit on the branch" | web, web2027 |
| History: Show older commits (200 more, up to 500) | web | `test/regression/web.js` "History › Show older commits draws the next 200 (the Gateway history tab's Load older commits)" | web, web2027 |
| History: Restore this version… Cancel | web | `test/regression/web.js` "History › right-click › Restore this version… › Cancel changes nothing" | web, web2027 |
| Settings › Git ignore: tick/untick a file, Save | web | `test/regression/web.js` "Git ignore › unticking a file and Save stops versioning it" | web, web2027 |
| Settings › Git ignore: re-tick, Save | web | `test/regression/web.js` "Git ignore › ticking it again and Save versions it" | web, web2027 |
| Settings › Git ignore: Save keeps the open tree (folders open, rows not redrawn, scroll, focus on a tick) | web | `test/regression/web.js` "Git ignore › Save keeps the open tree in place: config stays open, its rows are the same ones, not redrawn, the tree keeps its scroll and a focused tick keeps focus" | web, web2027 |
| Settings › Git ignore: Search box | web | `test/regression/web.js` "Git ignore › unticking a file and Save stops versioning it" | web, web2027 |
| Settings › Git ignore: Edit .gitignore (raw text) Save | web | `test/regression/web.js` "Git ignore › Edit .gitignore saves the raw text" | web, web2027 |
| Settings › Git ignore: switch view with unsaved ticks, Discard | web | `test/regression/web.js` "Git ignore › switching view with unsaved ticks › Discard drops them" | web, web2027 |
| Settings › Git ignore: switch view with unsaved ticks, Keep editing | web | `test/regression/web.js` "Git ignore › switching view with unsaved ticks › Keep editing keeps them" | web, web2027 |
| Settings › Git ignore: Discard my edit and reload | web | `test/regression/web.js` "Git ignore › an open edit notices the gateway's .gitignore changed by a pull elsewhere; Discard my edit and reload follows it" | web, web2027 |
| Settings › Git ignore: Collapse | web | `test/regression/web.js` "Git ignore › Collapse shows only the top level" | web, web2027 |
| Settings › Git ignore: open a folder (twisty) | web | `test/regression/web.js` "Git ignore › a folder opens to its contents" | web, web2027 |
| Settings › Git ignore: Expand | web | `test/regression/web.js` "Git ignore › Expand opens three levels" | web, web2027 |
| Settings › Git ignore: Show excluded tick | web | `test/regression/web.js` "Git ignore › Show excluded off hides excluded rows" | web, web2027 |
| Settings › Git ignore: Jump to | web | `test/regression/web.js` "Git ignore › Jump to opens just that folder" | web, web2027 |
| Settings › Git ignore: ? what is not versioned | web | `test/regression/web.js` "Git ignore › ? explains what is not versioned" | web, web2027 |
| Ignored changes notice: on Changes and Settings › Git ignore only, Git ignore link and Dismiss | web | `test/regression/web.js` "Ignored changes › shown on Changes and Git ignore only; Git ignore link and Dismiss" | web, web2027 |
| Logs: Clear | web | `test/regression/web.js` "Logs › lists the events and Clear empties them" | web, web2027 |
| Settings › Remote: Use a different username tick | web | `test/regression/web.js` "Remote › Use a different username: unticked sends \"git\", ticked sends the name typed" | web, web2027 |
| Settings › Policy, Remote and Runner: Resource Definitions menu Create Override / Move Definition / Remove Override and the Collection / Select Definition pickers | web | `test/regression/web.js` "Policy/Remote/Runner › ⋮ Create Override, Collection Dev", "… Move Definition, Collection Prod", "… Remove Override" | web, web2027 |
| Settings › Credentials: Snippet copy button | web | `test/regression/web.js` "Runner › Copy puts the token on the clipboard" (the Snippet is only rendered on the Runner tab) | web, web2027 |
| Projects drawer: Authenticate as select | web | `test/regression/web.js` "Projects › Edit › Authenticate as another user is refused and saves nothing" | web, web2027 |
| Git command: commit panel (git add + git commit --only, ticked resource), run by git in a copy: same commit | web | `test/regression/web.js` "Git command › commit panel shows git add and git commit --only for the ticked resource; git running it gives the same commit" | web, web2027 |
| Git command: Amend (git commit --amend --reset-author --only) | web | `test/regression/web.js` "Git command › Amend shows git commit --amend --reset-author --only; git running it gives the same commit" | web, web2027 |
| Git command: Revert… confirm (git revert --no-edit) | web | `test/regression/web.js` "Git command › Revert… shows git revert --no-edit <sha>; git running it gives the same tree" | web, web2027 |
| Git command: Cherry-pick… confirm (git cherry-pick) | web | `test/regression/web.js` "Git command › Cherry-pick… shows git cherry-pick <sha>; git running it gives the same tree" | web, web2027 |
| Git command: Reset… dialog, each mode (git reset --soft / --mixed / --hard) | web | `test/regression/web.js` "Git command › Reset… Soft shows git reset --soft <sha>; git running it leaves the same branch, index and files", "Git command › Reset… Mixed shows git reset --mixed <sha>; git running it leaves the same branch, index and files", "Git command › Reset… Hard shows git reset --hard <sha>; git running it leaves the same branch, index and files" | web, web2027 |
| Git command: Discard… confirm (git restore + git clean) | web | `test/regression/web.js` "Git command › Discard… shows git restore for the edited resource and git clean for the new one; git running them leaves the same files" | web, web2027 |
| Git command: Create branch here… and Create tag here… (git branch, git tag -a) | web | `test/regression/web.js` "Git command › Create branch here… and Create tag here… (with a message) show git branch and git tag -a; git running them makes the same refs" | web, web2027 |
| Git command: Delete a tag, Delete a branch (git tag -d, git branch -d) | web | `test/regression/web.js` "Git command › Delete a tag and Delete a branch show git tag -d and git branch -d; git running them removes the same refs" | web, web2027 |
| Git command: Stash… and Pop (git stash push -u -m, git stash pop) | web | `test/regression/web.js` "Git command › Stash… shows git stash push -u -m; Pop shows git stash pop; git running each gives the same stash and files" | web, web2027 |
| Git command: Switch confirm (git switch) | web | `test/regression/web.js` "Git command › Switch to a branch shows git switch; git running it checks out the same branch" | web, web2027 |
| Git command: toolbar Push… (git push to the upstream; last action names the tags the remote received) | web | `test/regression/web.js` "Git command › toolbar Push… shows git push to the upstream; the last action names the tag the remote received" | web, web2027 |
| Git command: toolbar Fetch (last action git fetch --prune) | web | `test/regression/web.js` "Git command › toolbar Fetch shows git fetch --prune origin as the last action" | web, web2027 |
| Git command: Copy command | web | `test/regression/web.js` "Git command › Copy command puts the shown command on the clipboard" | web, web2027 |
| Git command: the dialogs fit at 1366×640 | web | `test/regression/web.js` "Git command › the dialogs with a command fit at 1366×640 with no page scroll" | web, web2027 |
| Git command: commit panel in Combined (paths under projects/<name>/) | web | `test/regression/web.js` "Git command (Combined) › the commit panel shows the project's paths under projects/<name>/, and the commit holds exactly those" | web, web2027 |
| Activity chart: 12 weeks of commits a day on every branch, remote branch and tag | web | `test/regression/web.js` "Activity › the 12-week chart counts commits a day on every branch and tag as git does, with backdated commits on a branch not checked out" | web, web2027 |
| Activity chart in Combined: only commits touching projects/<name>/ | web | `test/regression/web.js` "Activity (Combined) › a project's chart counts only commits touching projects/<name>/, as git log -- that path does" | web, web2027 |
| Actions palette: Ctrl K, find by typing, Enter opens the same dialog (Create branch at HEAD) | web | `test/regression/web.js` "Actions palette › Ctrl K, "create branch", Enter: the Create branch dialog for HEAD; creating makes the branch at HEAD" | web, web2027 |
| Actions palette: a toolbar button chosen runs it (Fetch); a disabled one shows its reason and does nothing (Pop) | web | `test/regression/web.js` "Actions palette › Pop with no stash is listed with its reason and choosing it does nothing; Fetch chosen runs the toolbar Fetch" | web, web2027 |
| Actions palette: Actions (Ctrl K) link, fit at 1366×640, Escape returns focus | web | `test/regression/web.js` "Actions palette › the Actions (Ctrl K) link opens it; at 1366×640 it is on screen with no page scroll, and Escape gives focus back" | web, web2027 |
| File flow: per resource, the version uncommitted, in the branch and on its remote copy, and the next step; a panel commit moves it along | web | `test/regression/web.js` "File flow › each resource shows its version uncommitted, in main and on origin/main, and the next step; a commit on the panel moves it along" | web, web2027 |
| File flow: at 1366×640 it scrolls down in its pane, never sideways, not the page | web | `test/regression/web.js` "File flow › at 1366×640, with more rows than fit, it scrolls down in its pane, never sideways, and the page does not" | web, web2027 |
| History tab: the Graph and File flow panes fill the window as it grows (640, 768, 900 high), with no page scroll | web | `test/regression/web.js` "History › the pane fills the window as it grows from 640 to 768 and 900 high, in Graph and File flow, with no page scroll" | web, web2027 |
| Git command: a confirm dialog's command wraps between words, never inside one | web | `test/regression/web.js` "Git command › a confirm dialog's command wraps between words, never inside one" | web, web2027 |
| File flow in Combined: only the project's own resources, project-relative; opened from the palette | web | `test/regression/web.js` "File flow (Combined) › a project's File flow, opened from the palette, lists only its own resources, project-relative" | web, web2027 |
| Help: Five everyday jobs, each opening its tab | web | `test/regression/web.js` "Help › Five everyday jobs: each names its job and opens the tab that does it" | web, web2027 |
| Practice: Create the practice project builds Git_Practice (seeded history, own origin), the gateway loads it, nothing to commit (GET /practice, POST /practice/create) | web | `test/regression/web.js` "Practice › Create the practice project makes Git_Practice with Ada and Grace's history and its own origin; the gateway loads it with nothing to commit and no step done" | web, web2027 |
| Practice: Open in Changes before the repository list has loaded shows Git_Practice in the picker | web | `test/regression/web.js` "Practice › Open in Changes while the repository list is still loading shows Git_Practice in the picker" | web, web2027 |
| Practice: the coach's steps tick off as done — edit, Commit, Push…, Have Grace push a change (POST /practice/teammate) then Fetch and Pull, Switch to origin/blue-header; Open in Changes; no credential on its origin | web | `test/regression/web.js` "Practice › each step ticks itself off as it is done: edit, Commit on the Changes tab, Push…, Have Grace push a change then Fetch and Pull, Switch to origin/blue-header" | web, web2027 |
| Practice: Start over… (Cancel, and confirmed) | web | `test/regression/web.js` "Practice › Start over… › Cancel changes nothing; confirmed, Git_Practice and its origin go back to the made-up history and no step is done" | web, web2027 |
| Practice: the tab at 1366×640, only the next step explaining itself | web | `test/regression/web.js` "Practice › at 1366×640 the tab shows every step with no page scroll" | web, web2027 |
| Practice in Combined: its own repository, left out of the gateway repository; panel paths project-relative; Push… with no credential | web | `test/regression/web.js` "Practice (Combined) › Git_Practice stays its own repository: the gateway repository leaves it out, its panel commits project paths into its own history, and Push… needs no credential" | web, web2027 |
| Practice through the switch back to Separate: its repository and history as they were | web | `test/regression/web.js` "Practice › the switch back to Separate leaves Git_Practice's own repository and history as they were" | web, web2027 |
| Practice: a project named Git_Practice that is not the practice project: the tab's alert and no Create button, POST /practice/create refused (409), the folder left as it was | web | `test/regression/web.js` "Practice › with a project named Git_Practice that is not the practice project, the tab says so and offers no Create, POST /practice/create is refused, and the folder is left as it was" | web, web2027 |
| Practice: the Graph toolbar says origin is a folder on this gateway, so no credential is needed | web | `test/regression/web.js` "Practice › each step ticks itself off as it is done: edit, Commit on the Changes tab, Push…, Have Grace push a change then Fetch and Pull, Switch to origin/blue-header" | web, web2027 |
| Practice project: seed, coach steps, Grace's push, Start over, a Git_Practice that is not ours, the credential exemption only for its own origin, own repository through both layout switches, the Combined ignore rule (pure) | gateway | `gateway/src/test/java/com/operametrix/ignition/git/managers/PracticeProjectTest.java` | unit |
| Designer on Git_Practice: opens set up (branch on the status bar, no Configure) | designer | `test/regression/designer.js` "Practice › Git_Practice opens set up in the Designer: its branch on the status bar and no Configure" | designer |
| Designer on Git_Practice: Commit panel Commit, then Push to its own origin with no credential | designer | `test/regression/designer.js` "Practice › Commit from the Commit panel, then Push sends main to its own origin with no credential" | designer |
| Designer on Git_Practice in Combined: no layout notice; Commit and Push land in its own history and origin | designer | `test/regression/designer.js` "Practice (Combined) › the Designer keeps Git_Practice its own repository: no layout notice, and Commit and Push land in its history and origin, not the gateway repository" | designer |
| Designer on Git_Practice in Combined: Remotes › Add Remote (+) lands in projects/Git_Practice/.git/config with the credential picked (Edit shows it), not in the gateway repository | designer | `test/regression/designer.js` "Practice (Combined) › Remotes › Add Remote (+) on Git_Practice lands in its own .git/config with the credential picked, not in the gateway repository; a credential for its origin is refused, as that needs none" | designer |
| Designer on Git_Practice: Edit on its origin saves (its own origin passes the host check) and the credential picked is refused ("Git_Practice's origin is a folder on this gateway; it needs no credential."), the URL kept | designer | `test/regression/designer.js` "Practice (Combined) › Remotes › Add Remote (+) on Git_Practice lands in its own .git/config with the credential picked, not in the gateway repository; a credential for its origin is refused, as that needs none" | designer |
| Actions palette: Switch to <branch> (origin/blue-header, confirmed; the branch and its upstream) | web | `test/regression/web.js` "Practice › each step ticks itself off as it is done: edit, Commit on the Changes tab, Push…, Have Grace push a change then Fetch and Pull, Switch to origin/blue-header" | web, web2027 |
| Actions palette: Create tag at <branch>… (the tag dialog for HEAD; the tag made there) | web | `test/regression/web.js` "Actions palette › chosen on a project: Create tag at main…, Search commits, Push…, Pull, Stash… and Undo stash… each do what their own control does" | web, web2027 |
| Actions palette: Search commits (focus in the search box; what is typed finds what git log --grep finds) | web | `test/regression/web.js` "Actions palette › chosen on a project: Create tag at main…, Search commits, Push…, Pull, Stash… and Undo stash… each do what their own control does" | web, web2027 |
| Actions palette: Push… on a project (the remote's main moves) | web | `test/regression/web.js` "Actions palette › chosen on a project: Create tag at main…, Search commits, Push…, Pull, Stash… and Undo stash… each do what their own control does" | web, web2027 |
| Actions palette: Pull on a project (the remote commit comes in) | web | `test/regression/web.js` "Actions palette › chosen on a project: Create tag at main…, Search commits, Push…, Pull, Stash… and Undo stash… each do what their own control does" | web, web2027 |
| Actions palette: Stash… (the change goes onto the stash and off the disk) | web | `test/regression/web.js` "Actions palette › chosen on a project: Create tag at main…, Search commits, Push…, Pull, Stash… and Undo stash… each do what their own control does" | web, web2027 |
| Actions palette: Undo… (Undo stash…: the stash comes off, the change is back) | web | `test/regression/web.js` "Actions palette › chosen on a project: Create tag at main…, Search commits, Push…, Pull, Stash… and Undo stash… each do what their own control does" | web, web2027 |
| Actions palette: Pull on the gateway repository | web | `test/regression/web.js` "Actions palette › chosen on the gateway repository: Pull, Merge this branch in, Push, Match remote… and Join remote history… each do what their own button does" | web, web2027 |
| Actions palette: Merge this branch in | web | `test/regression/web.js` "Actions palette › chosen on the gateway repository: Pull, Merge this branch in, Push, Match remote… and Join remote history… each do what their own button does" | web, web2027 |
| Actions palette: Push | web | `test/regression/web.js` "Actions palette › chosen on the gateway repository: Pull, Merge this branch in, Push, Match remote… and Join remote history… each do what their own button does" | web, web2027 |
| Actions palette: Match remote… | web | `test/regression/web.js` "Actions palette › chosen on the gateway repository: Pull, Merge this branch in, Push, Match remote… and Join remote history… each do what their own button does" | web, web2027 |
| Actions palette: Join remote history… | web | `test/regression/web.js` "Actions palette › chosen on the gateway repository: Pull, Merge this branch in, Push, Match remote… and Join remote history… each do what their own button does" | web, web2027 |
| Git command: project toolbar Pull (git fetch + git merge of the upstream) | web | `test/regression/web.js` "History › toolbar Pull on a project brings the remote commit in and the graph reloads (↓0)" | web, web2027 |
| Git command: Resolve conflicts… on a project | web | `test/regression/web.js` "History › Conflicts (project) › toolbar Pull refused into the Conflicts state with the files, which fits 1366×640 with its list in a box of its own; Resolve conflicts… lists them; a view opens with Base, Ours and Theirs and the page fits 1366×640; Take theirs, Take ours and Edit merged… resolve them; Finish merge commits as the signed-in user" | web, web2027 |
| Git command: Resolve conflicts… on the gateway repository | web | `test/regression/web.js` "History › Conflicts (gateway repository) › toolbar Pull refused into the Conflicts state with the file; Resolve conflicts…, Take theirs on a holiday and Finish merge commit as the signed-in user and the gateway loads the incoming holiday" | web, web2027 |
| Git command: Resolve conflicts… on a project in Combined (the gateway repository's pull) | web | `test/regression/web.js` "History (Combined) › Conflicts › toolbar Pull on a project refused into the Conflicts state with the file; Resolve conflicts… lists the project's resource project-relative; Take ours and Finish merge commit the gateway repository as the signed-in user" | web, web2027 |
| Git command: Merge this branch in (git fetch + git merge origin/<branch>), run by git in a clone: same tree and parents | web | `test/regression/web.js` "History › Merge this branch in" | web, web2027 |
| Git command: gateway toolbar Fetch (git fetch --prune origin) | web | `test/regression/web.js` "History › toolbar Fetch (gateway repository) shows ↓1 and changes no files; Pull brings the commit in and draws it" | web, web2027 |
| Git command: gateway toolbar Pull (git fetch + git merge of the upstream) | web | `test/regression/web.js` "History › toolbar Fetch (gateway repository) shows ↓1 and changes no files; Pull brings the commit in and draws it" | web, web2027 |
| Git command: gateway toolbar Push (git push to the upstream; the last action names the tags the remote received) | web | `test/regression/web.js` "History › toolbar Push (gateway repository) pushes the branch and a new tag as writer" | web, web2027 |
| Git command: gateway Push with changes still pending (git add -A and git commit before the push) | web | `test/regression/web.js` "History › toolbar Push (gateway repository) with a change still pending shows git add -A and git commit before the push, and pushes that commit" | web, web2027 |
| Git command: gateway toolbar Match remote… (git fetch, git reset --hard, git clean -fd) | web | `test/regression/web.js` "History › toolbar Match remote… (gateway repository) discards local commits after the preview" | web, web2027 |
| Git command: gateway toolbar Join remote history… (git fetch, git reset --soft, git add -A, git commit) | web | `test/regression/web.js` "History › toolbar Join remote history… (gateway repository) puts this gateway on top of an unrelated remote" | web, web2027 |
| Git command: stash Apply (git stash apply), run by git in a copy: same files and stash | web | `test/regression/web.js` "Git command › sidebar stash › Actions › Apply shows git stash apply and Drop… shows git stash drop; git running each gives the same files and stash" | web, web2027 |
| Git command: stash Drop… (git stash drop, in the confirm and as the last action), run by git in a copy | web | `test/regression/web.js` "Git command › sidebar stash › Actions › Apply shows git stash apply and Drop… shows git stash drop; git running each gives the same files and stash" | web, web2027 |
| Git command: conflict Take theirs (git checkout --theirs + git add, the resource's unmerged files) | web | `test/regression/web.js` "History › Conflicts (project) › toolbar Pull refused into the Conflicts state with the files, which fits 1366×640 with its list in a box of its own; Resolve conflicts… lists them; a view opens with Base, Ours and Theirs and the page fits 1366×640; Take theirs, Take ours and Edit merged… resolve them; Finish merge commits as the signed-in user", and on the gateway repository "History › Conflicts (gateway repository) › …" | web, web2027 |
| Git command: conflict Take ours (git checkout --ours + git add), in Separate and in Combined (paths under projects/<name>/) | web | `test/regression/web.js` "History › Conflicts (project) › toolbar Pull refused into the Conflicts state with the files, which fits 1366×640 with its list in a box of its own; …", and "History (Combined) › Conflicts › toolbar Pull on a project refused into the Conflicts state with the file; …" | web, web2027 |
| Git command: conflict Save merged (git add) | web | `test/regression/web.js` "History › Conflicts (project) › toolbar Pull refused into the Conflicts state with the files, which fits 1366×640 with its list in a box of its own; Resolve conflicts… lists them; a view opens with Base, Ours and Theirs and the page fits 1366×640; Take theirs, Take ours and Edit merged… resolve them; Finish merge commits as the signed-in user" | web, web2027 |
| Git command: Finish merge (git commit --no-edit), project, gateway repository and Combined | web | `test/regression/web.js` "History › Conflicts (project) › toolbar Pull refused into the Conflicts state with the files, which fits 1366×640 with its list in a box of its own; …", "History › Conflicts (gateway repository) › …", "History (Combined) › Conflicts › …" | web, web2027 |
| Git command: Abort merge… (git merge --abort) | web | `test/regression/web.js` "History › Conflicts (project) › Finish merge is off with Commits off and Abort merge… with Reset and undo off, each saying why; Abort merge… › Cancel leaves it open; Abort merge puts HEAD and the files back and keeps the merge in a backup" | web, web2027 |
| Git command: Delete anyway (git branch -D, in the confirm and as the last action) | web | `test/regression/web.js` "History › Delete anyway removes an unmerged branch" | web, web2027 |
| Git command: Undo says git has no undo command, and leaves no last-action line | web | `test/regression/web.js` "History › toolbar Undo commit… after a panel commit puts the change back as uncommitted" | web, web2027 |
| Projects drawer: Keep this gateway's project properties tick outside Sync — replace | web | `test/regression/web.js` "Projects › Edit › Runner — release: Keep this gateway's project properties…" | web, web2027 |
| Commit button: refuses empty message or nothing ticked; disabled while running; message kept on failure (mock RPC) | designer | `designer/src/test/java/com/operametrix/ignition/git/CommitPanelTest.java` commitIsDisabledWhileOneRunsSoASecondClickStartsNothing, aFailedCommitKeepsTheMessageAndAmendAndEnablesCommitAgain, anEmptyMessageOrNoTickedFileIsRefusedWithoutStartingACommit | designer-unit |
| Commit action: off the EDT, success, refresh (mock RPC) | designer | `designer/src/test/java/com/operametrix/ignition/git/actions/GitBaseActionTest.java` commitRefreshesThePanelsAndReportsSuccess, failedCommitReportsFalseAndShowsTheErrorOnTheEdt | designer-unit |
| Amend last commit tick fills the last message (mock RPC) | designer | `designer/src/test/java/com/operametrix/ignition/git/managers/GitActionManagerTest.java` amendFillsInTheLastCommitMessageReadOffTheEdt | designer-unit |
| Amend needs no ticked file (logic) | designer | `designer/src/test/java/com/operametrix/ignition/git/CommitPanelTest.java` amendNeedsNoTickedFile | designer-unit |
| Commit disabled by policy with reason (logic) | designer | `designer/src/test/java/com/operametrix/ignition/git/CommitPanelTest.java` thePolicyDisablesCommitWithTheReasonAndARunningCommitOutlastsItsLifting | designer-unit |
| Commit panel Refresh keeps ticked files (logic) | designer | `designer/src/test/java/com/operametrix/ignition/git/CommitPanelTest.java` aRefreshKeepsTheTickedFiles | designer-unit |
| Commit panel refresh lists the changes (mock RPC) | designer | `designer/src/test/java/com/operametrix/ignition/git/DesignerHookTest.java` refreshCommitPanelListsTheChanges | designer-unit |
| Discard Changes row action: reload, the gateway's outcome with Undo, Undo through the gateway, refusals (mock RPC) | designer | `designer/src/test/java/com/operametrix/ignition/git/managers/GitActionManagerTest.java` discardKeepsOnlyThatResourcesDesignerEditsReloadsAndOffersUndo, undoAfterADiscardPutsItBackThroughTheGatewayAndReloadsAgain, anUndoTheGatewayRefusesSaysWhyAndReloadsNothingMore, aDiscardWithNoUndoRecordedOnlySaysWhereItIsKept, discardThatThrowsIsReported | designer-unit |
| Discard Changes confirmation says what is kept and for how long; the policy's Reset and undo disables it (logic) | designer | `designer/src/test/java/com/operametrix/ignition/git/CommitPanelTest.java` discardSaysWhatIsKeptAndForHowLongThenSendsTheResource, aDeclinedDiscardSendsNothing, thePolicysResetAndUndoDisablesDiscardWithTheReason | designer-unit |
| Snapshot Tags / Themes / Images action (mock RPC) | designer | `designer/src/test/java/com/operametrix/ignition/git/managers/GitActionManagerTest.java` snapshotRunsOffTheEdtThenReloadsKeepingUnsavedEdits, failedSnapshotSaysWhichAndWhy | designer-unit |
| View Diff action (mock RPC) | designer | `designer/src/test/java/com/operametrix/ignition/git/managers/GitActionManagerTest.java` diffIsReadOffTheEdtAndShown, diffThatFailsSaysSo | designer-unit |
| History panel refresh (mock RPC) | designer | `designer/src/test/java/com/operametrix/ignition/git/DesignerHookTest.java` refreshHistoryPanelLoadsTheFirstPage | designer-unit |
| History panel Load More (mock RPC) | designer | `designer/src/test/java/com/operametrix/ignition/git/HistoryPanelTest.java` loadMoreIsDisabledUntilThePageArrivesSoItIsNotAppendedTwice, aFailedLoadCanBeTriedAgain | designer-unit |
| Commit panel Pull, Push and Fetch: labelled buttons that run their actions (logic) | designer | `designer/src/test/java/com/operametrix/ignition/git/CommitPanelTest.java` pullPushAndFetchAreLabelledButtonsThatEachRunTheirAction | designer-unit |
| Commit panel Push button disabled by policy with the reason, Pull and Fetch left (logic) | designer | `designer/src/test/java/com/operametrix/ignition/git/CommitPanelTest.java` thePolicyDisablesPushWithTheReasonAndLeavesPullAndFetch, aPanelBuiltAfterThePolicyIsKnownStartsWithPushDisabled | designer-unit |
| History panel has no Pull, Push or Fetch of its own (logic) | designer | `designer/src/test/java/com/operametrix/ignition/git/HistoryPanelTest.java` historyHasNoPullPushOrFetchOfItsOwn | designer-unit |
| Commit panel Pull opens the Pull popup with the remotes (mock RPC) | designer | `designer/src/test/java/com/operametrix/ignition/git/managers/GitActionManagerTest.java` pullFromTheCommitPanelOpensThePullPopupWithTheRemotes | designer-unit |
| Push action: push, force-push offer, plain error (mock RPC) | designer | `designer/src/test/java/com/operametrix/ignition/git/actions/GitBaseActionTest.java` pushRunsOffTheEdtAndRefreshes, rejectedPushOffersAForcePushWhichRunsOffTheEdt, failedPushShowsTheGatewaysPlainMessage | designer-unit |
| Push with one remote pushes without a popup (mock RPC) | designer | `designer/src/test/java/com/operametrix/ignition/git/managers/GitActionManagerTest.java` pushFromTheCommitPanelWithOneRemotePushesToItWithoutAPopup | designer-unit |
| Pull action: pull, unsaved-edit refusal, open merge, gone branch (mock RPC) | designer | `designer/src/test/java/com/operametrix/ignition/git/actions/GitBaseActionTest.java` pullRunsOffTheEdtThenReloadsTheProject, pullIsRefusedWhileTheDesignerHasUnsavedEdits, pullOffersAMergeLeftOpenInsteadOfPulling, pullAfterTheRemoteBranchIsGoneSwitchesPullsAndOffersToDeleteTheOldBranch | designer-unit |
| Fetch action (mock RPC) | designer | `designer/src/test/java/com/operametrix/ignition/git/actions/GitBaseActionTest.java` fetchRunsOffTheEdt, fetchWithNoRemoteSaysSo | designer-unit |
| Fetch with unreadable remotes falls back to origin (mock RPC) | designer | `designer/src/test/java/com/operametrix/ignition/git/managers/GitActionManagerTest.java` fetchFromTheCommitPanelWhenRemotesCannotBeReadFallsBackToOrigin | designer-unit |
| Switch branch action: Switch words in its dialogs (mock RPC) | designer | `designer/src/test/java/com/operametrix/ignition/git/actions/GitBaseActionTest.java` checkoutClosesTabsSwitchesOffTheEdtAndReloads, checkoutRefusedByPolicyKeepsTheTabsAndAsksNothing, checkoutWithUnsavedEditsKeepsTheTabs, switchInTheCombinedLayoutAsksInTheSwitchWordsAndDeclinedDoesNothing | designer-unit |
| Switch branch action: the gateway's note that the branch's saved changes were kept in the stash, unapplied, is shown after the reload; none when it applied (mock RPC) | designer | `designer/src/test/java/com/operametrix/ignition/git/actions/GitBaseActionTest.java` checkoutSaysWhenTheBranchsStashWasKeptUnapplied, checkoutThatAppliedItsStashShowsNoDialog | designer-unit |
| Create branch action (mock RPC) | designer | `designer/src/test/java/com/operametrix/ignition/git/actions/GitBaseActionTest.java` createBranchCreatesThenChecksOut | designer-unit |
| Delete branch action (mock RPC) | designer | `designer/src/test/java/com/operametrix/ignition/git/actions/GitBaseActionTest.java` deleteOfAnUnmergedBranchWarnsWithTheCountThenForces, deleteOfAProtectedBranchIsOnlyReported | designer-unit |
| Checkout Commit removed: no row menu item, Commit Detail button, action or RPC (logic) | designer | `designer/src/test/java/com/operametrix/ignition/git/HistoryPanelTest.java` aCommitsRowMenuOffersRevertButNoCheckout; `designer/src/test/java/com/operametrix/ignition/git/actions/GitBaseActionTest.java` checkoutCommitIsGoneFromTheDesignerAndTheRpc | designer-unit |
| History row menu Revert Commit action (mock RPC) | designer | `designer/src/test/java/com/operametrix/ignition/git/actions/GitBaseActionTest.java` revertAsksThenRevertsOffTheEdtAndReloads, failedRevertDoesNotReload | designer-unit |
| Remotes form credential choice (logic only) | designer | `designer/src/test/java/com/operametrix/ignition/git/RemotesPopupTest.java` editingTheUrlKeepsThePickedCredential, aCredentialIsAttachedOnlyToARemoteTheGatewayAccepted | designer-unit |
| Remotes in Combined layout read-only (mock RPC) | designer | `designer/src/test/java/com/operametrix/ignition/git/managers/GitActionManagerTest.java` remotesInTheCombinedLayoutAreShownReadOnly | designer-unit |
| Branch popup row model (logic only) | designer | `designer/src/test/java/com/operametrix/ignition/git/BranchPopupRowsTest.java` rowsReadEachColumnAndTreatOnlyTrueAsTrue, labelNamesWhatIsWorthKnowingBeforeADelete | designer-unit |
| Status bar poll, branch label, gateway-side switch, layout change (mock RPC) | designer | `designer/src/test/java/com/operametrix/ignition/git/DesignerHookTest.java` startupAsksTheGatewayOffTheEdtAndBuildsTheStatusBar, branchSwitchedOnTheGatewayReloadsWhenNothingIsUnsaved, layoutChangeIsAnnouncedAndItsBranchChangeIsNotASwitch | designer-unit |
| Change badges on the project browser (logic) | designer | `designer/src/test/java/com/operametrix/ignition/git/GitChangeBadgesTest.java` eachChangedResourceGetsItsKindsColour | designer-unit |
| Policy refusals disable actions (logic) | designer | `designer/src/test/java/com/operametrix/ignition/git/PolicyRefusalsTest.java` readsEachActionsReasonAndSkipsMalformedLines | designer-unit |
| Status bar: branch button (Manage Branches) (real Designer) | designer | `test/regression/designer.js` "Status bar › branch button opens Branch Management listing the branches" | designer |
| Status bar: Remotes button (real Designer) | designer | `test/regression/designer.js` "Status bar › Remotes opens Manage Remotes" | designer |
| Status bar: user button (Manage Git Credentials) (real Designer) | designer | `test/regression/designer.js` "Status bar › user button opens User Credentials" | designer |
| Status bar: Configure button (repository not set up) (real Designer) | designer | `test/regression/designer.js` "Status bar › Configure opens Initialize Git Repository" | designer |
| Status bar: layout notice (real Designer) | designer | `test/regression/designer.js` "Status bar › layout notice appears when the gateway switches layout" | designer |
| Commit dock frame opens and docks (real Designer) | designer | `test/regression/designer.js` "Commit dock frame opens and docks beside the Project Browser" | designer |
| History dock frame opens and docks (real Designer) | designer | `test/regression/designer.js` "History dock frame opens and docks beside the Project Browser" | designer |
| Commit panel: Commit button (real Designer) | designer | `test/regression/designer.js` "Commit panel › Commit commits only the ticked file, with the message typed" | designer |
| Commit panel: Amend last commit tick (real Designer) | designer | `test/regression/designer.js` "Commit panel › Amend last commit fills in the last message, then replaces that commit" | designer |
| Commit panel: select-all header tick (real Designer) | designer | `test/regression/designer.js` "Commit panel › select-all header tick ticks every row, a second click unticks them" | designer |
| Commit panel: Snapshot Tags / Themes / Images buttons (real Designer) | designer | `test/regression/designer.js` "Commit panel › Tags snapshots…", "… Themes snapshots…", "… Images snapshots…" | designer |
| Commit panel: Refresh (real Designer) | designer | `test/regression/designer.js` "Commit panel › Refresh lists a change made on the gateway at once" | designer |
| Commit panel: View Diff row menu (real Designer) | designer | `test/regression/designer.js` "Commit panel › View Diff (row menu) shows the change" | designer |
| Commit panel: Discard Changes row menu, backup ref, outcome with Undo (real Designer) | designer | `test/regression/designer.js` "Commit panel › Discard Changes (row menu) puts the file back, keeping a backup ref, and offers Undo" | designer |
| Commit panel: Undo after Discard Changes (real Designer) | designer | `test/regression/designer.js` "Commit panel › Undo after Discard Changes puts the change back from the backup, with no commit" | designer |
| History panel: Refresh toolbar button (real Designer) | designer | `test/regression/designer.js` "History › Refresh lists a commit made on the gateway" | designer |
| Commit panel: Pull / Push / Fetch labelled buttons, none on History (real Designer) | designer | `test/regression/designer.js` "Commit panel › Pull, Push and Fetch are labelled buttons there, and History has none of them", "Commit panel › Push (one remote)…", "Commit panel › Fetch (one remote)…", "Fetch popup › Fetch…", "Pull popup › Pull…" | designer |
| History panel: Load More (real Designer) | designer | `test/regression/designer.js` "History › Load More loads the next page of commits" | designer |
| History panel: row menu has no Checkout Commit (real Designer) | designer | `test/regression/designer.js` "History row menu › offers Revert Commit and no Checkout Commit" | designer |
| History panel: row menu Revert Commit (real Designer) | designer | `test/regression/designer.js` "History row menu › Revert Commit makes a commit that undoes it" | designer |
| History panel: row opens Commit Detail popup (real Designer) | designer | `test/regression/designer.js` "History › double-click a commit opens Commit Detail with the files it changed" | designer |
| Commit Detail popup: file diff, Revert Commit, no Checkout (real Designer) | designer | `test/regression/designer.js` "Commit Detail › double-click a file shows its diff…", "… Revert Commit…", "Commit Detail › offers Revert Commit and no Checkout, and opening it moves nothing" | designer |
| Diff viewer popup opens (real Designer) | designer | `test/regression/designer.js` "Diff viewer popup opens on a double-click of a change" | designer |
| Pull popup (titled Pull): Images/Themes/Tags ticks, Pull, Cancel (real Designer) | designer | `test/regression/designer.js` "Pull popup › Pull merges the remote branch and imports the ticked tags, theme and images", "Pull popup › titled Pull, with the remote and Images, Themes and Tags; Cancel pulls nothing" | designer |
| Push popup: remote pick, Push, Cancel (real Designer) | designer | `test/regression/designer.js` "Push popup › Push sends the branch to the remote picked", "Push popup › Cancel pushes nothing" | designer |
| Fetch popup: remote pick, Fetch, Cancel (real Designer) | designer | `test/regression/designer.js` "Fetch popup › Fetch brings the remote branch in and changes no files", "Fetch popup › Cancel fetches nothing" | designer |
| Create Branch popup: Create, Cancel (real Designer) | designer | `test/regression/designer.js` "Branch popup › Create Branch creates the branch and checks it out", "Branch popup › Create Branch Cancel creates nothing" | designer |
| Branch popup: Create Branch (+), local Refresh, remote Refresh (real Designer) | designer | `test/regression/designer.js` "Branch popup › Create Branch…", "… local Refresh…", "… remote Refresh…" | designer |
| Branch popup: Switch (local and remote row menu) (real Designer) | designer | `test/regression/designer.js` "Branch popup › local Switch (row menu) switches branch", "… remote Switch (row menu)…" | designer |
| Branch popup: Delete (row menu) (real Designer) | designer | `test/regression/designer.js` "Branch popup › Delete (row menu, confirmed) deletes the branch" | designer |
| Branch popup: Clean up… (fetch, ticked list, delete) (real Designer) | designer | `test/regression/designer.js` "Branch popup › Clean up… deletes the merged branches ticked" | designer |
| Merge Conflict popup: View Diff (real Designer) | designer | `test/regression/designer.js` "Merge Conflict › View Diff shows ours and theirs side by side" | designer |
| Merge Conflict popup: Take ours / Take theirs (real Designer) | designer | `test/regression/designer.js` "Merge Conflict › Take ours…", "Merge Conflict › Take theirs…" | designer |
| Merge Conflict popup: Take ours for all / Take theirs for all (real Designer) | designer | `test/regression/designer.js` "Merge Conflict › Take ours for all…", "Merge Conflict › Take theirs for all…" | designer |
| Merge Conflict popup: Abort merge (real Designer) | designer | `test/regression/designer.js` "Merge Conflict › Abort merge (confirmed) puts the branch back as it was" | designer |
| Merge Conflict popup: Finish merge (real Designer) | designer | `test/regression/designer.js` "Merge Conflict › Finish merge commits a merge with both parents" | designer |
| Init Repo popup: Yes clone from remote / No initialize locally / Cancel (real Designer) | designer | `test/regression/designer.js` "Init Repo › Yes, clone from remote › Initialize…", "Init Repo › No, initialize locally…", "Init Repo › Cancel closes it and sets nothing up" | designer |
| Init Repo popup: Configure…, Back, Initialize, Cancel (real Designer) | designer | `test/regression/designer.js` "Init Repo › Configure… opens User Credentials from the remote form", "Init Repo › Yes, clone from remote, then Back returns to the choice" | designer |
| Remotes popup: Add Remote (+), Edit, Remove, Configure…, Back, Save; the address field and column read Repository URL (real Designer) | designer | `test/regression/designer.js` "Remotes › Add Remote (+)…", "… Edit (row menu)…", "… Remove (row menu)…", "… Configure…, Back returns to the list" | designer |
| Credentials popup: Add SSH Key, Add HTTPS Credential, Remove (row menu) (real Designer) | designer | `test/regression/designer.js` "Credentials › Add SSH Key…", "… Add HTTPS Credential…", "… Remove (row menu)…" | designer |
| Init progress dialog (real Designer) | designer | `test/regression/designer.js` "Init Repo › Yes, clone from remote › Initialize clones it, behind the progress dialog" | designer |
| ConfigAutoCommitter: commits config changes after the quiet period | scheduled | `test/regression/suite.js` "config change auto-commits only config/" | regression, regression2027 |
| ConfigAutoCommitter: pending change shown with seconds to commit, policy delay | scheduled | `test/regression/suite.js` "a change shows as pending at once, with the seconds until it is committed, and the delay is the policy's" | regression, regression2027 |
| ConfigAutoCommitter: held on a protected branch | scheduled | `test/regression/suite.js` "protected branch: a push the host refuses is remembered, changes stay pending, Pull fast-forwards over them" | regression, regression2027 |
| ConfigAutoCommitter: waits for quiet after a branch switch | scheduled | `test/regression/suite.js` "after a branch switch the auto-commit waits for config to be quiet" | regression, regression2027 |
| ConfigAutoCommitter: folds generated files into the just-committed resource | scheduled | `test/regression/suite.js` "generated files for a resource just committed are folded into that commit, never one already pushed" | regression, regression2027 |
| ConfigAutoCommitter: fold rules (never a pushed or a person's commit) | scheduled | `gateway/src/test/java/com/operametrix/ignition/git/managers/FoldAutoCommitTest.java` aPushedCommitIsNeverRewritten, aPersonsCommitIsNeverRewritten | unit |
| ConfigAutoCommitter: startup sweep and periodic sweep | scheduled | `test/regression/suite.js` "periodic sweep commits a file no listener reports (15 s timer)", "start-up sweep commits a change made while the gateway was down (10 s after start)" | scheduled |
| SyncScheduler: timer tick with nothing due writes no audit row | scheduled | `test/regression/suite.js` "a busy sync loop with nothing to install writes no rows" | regression, regression2027 |
| SyncScheduler: timer tick runs a due project Pull or Replace by itself | scheduled | `test/regression/suite.js` "Sync — pull: the timer runs a due project pull by itself", "Sync — replace: the timer runs a due project replace by itself" | scheduled |
| SyncScheduler: merge-or-undo on a conflicting pull | scheduled | `gateway/src/test/java/com/operametrix/ignition/git/automation/SyncMergeTest.java` aConflictIsUndoneButAnEditElsewhereSurvives | unit |
| SyncScheduler: a delivery's merge waits for the tree lock, so a list read never lands mid-merge | scheduled | `gateway/src/test/java/com/operametrix/ignition/git/automation/SyncMergeTest.java` theMergeWaitsForTheTreeLock | unit |
| SyncScheduler: refuses an unsigned tip when Only deliver merged is on | scheduled | `test/regression/suite.js` "Sync — pull refuses an unsigned tip, warns once, leaves the project as it was" | regression, regression2027 |
| SyncScheduler: installs a signed tip | scheduled | `test/regression/suite.js` "Sync — pull installs a signed tip" | regression, regression2027 |
| ConfigSync: timer-run config delivery by itself | scheduled | `test/regression/suite.js` "Configure versioning delivery: the timer replaces the config from the branch, and again on its interval" | scheduled |
| Delivery runner: repo update trigger pulls the branch | scheduled | `test/regression/suite.js` "runner repo update pulls the branch" | regression, regression2027 |
| Delivery runner: release receiver installs the zip | scheduled | `test/regression/suite.js` "runner release replaces the project, keeps .git" | regression, regression2027 |
| CredentialCheck: startup (+30 s) and daily scheduled check | scheduled | `test/regression/suite.js` "credential check runs by itself 30 s after start", "credential check: its next (daily) run is scheduled" | scheduled |
| CredentialCheck: check on credential add / attach | scheduled | `test/regression/suite.js` "a credential is checked when it is added, and again when it is attached to a project" | scheduled |
| PolicyWatch: warning when the policy got looser (config change, startup) | scheduled | `test/regression/suite.js` "turning the option off logs the loosening" | regression, regression2027 |
| BranchProtection: remembered refused push, protected-branch rules | scheduled | `gateway/src/test/java/com/operametrix/ignition/git/managers/BranchProtectionTest.java` BranchProtectionTest (class; the background GitHub lookup itself is not driven) | unit |
| GitAudit: one audit row per essential action, none for pollers | scheduled | `test/regression/suite.js` "push writes one row (user, branch, commit)" | regression, regression2027 |
| Startup: SingletonMigration moves 4.4 named records up a level | scheduled | `test/regression/suite.js` "a named runner left in Dev by 4.4 is moved to the singleton layout at the next start" | regression, regression2027 |
| Startup: SingletonMigration logic | scheduled | `gateway/src/test/java/com/operametrix/ignition/git/records/legacy/SingletonMigrationTest.java` SingletonMigrationTest (class) | unit |
| Startup: RepoHardening on existing repositories | scheduled | `gateway/src/test/java/com/operametrix/ignition/git/managers/RepoHardeningTest.java` anOldRepositoryIsHardenedOnce | unit |
| Add from repository: the temporary clone's automatic gc finishes inside the fetch, before its folder is deleted or moved | gateway | `gateway/src/test/java/com/operametrix/ignition/git/managers/RepoHardeningTest.java` aScratchRepositoryGcsInTheFetchThatTriggersIt | unit |
| Startup: ignoreBlocksOnce wraps an old .gitignore | scheduled | `gateway/src/test/java/com/operametrix/ignition/git/managers/IgnoreBlocksTest.java` wrappingAnOldFileKeepsForeignLinesInOrderAndMovesTheModuleLinesIn | unit |
| Startup: GitLegacyImporter (SimpleORM tables to resources) | scheduled | `test/regression/suite.js` "GitLegacyImporter: a pre-8.3 SSH key row becomes an encrypted credential resource and leaves its table" | scheduled |
| Startup: RetiredResourceCleanup | scheduled | `test/regression/suite.js` "RetiredResourceCleanup: a retired git-trigger resource is deleted at start" | scheduled |
| Startup: denyRootOnce and versionPolicyOnce on an older repository | scheduled | `test/regression/suite.js` "denyRootOnce: …", "versionPolicyOnce: …" | scheduled |

## Suites

| Suite | Command |
|---|---|
| unit | `./gradlew test` |
| designer-unit | `./gradlew :designer:test -x :web-ui:build` |
| unit2027 | `./gradlew :gateway:test2027` |
| regression | `LOCAL_NAME=gitreg test/regression/run.sh --local` |
| web | `LOCAL_NAME=gitweb test/regression/run.sh --local --only web` |
| scheduled | `LOCAL_NAME=gitsched test/regression/run.sh --local --only scheduled` |
| designer | `DESIGNER_DOCKER_HOST=ssh://win-host DESIGNER_FORWARD_SSH=win-host test/regression/run.sh gitdes --rig oci --only designer` |
| regression2027 | `IGNITION=2027.2.0-beta4 test/regression/run.sh --local` |
| web2027 | `IGNITION=2027.2.0-beta4 test/regression/run.sh --local --only web` |
| refusal | `test/regression/run.sh --local --refusal` |
| refusal2027 | `IGNITION=2027.2.0-beta4 test/regression/run.sh --local --refusal` |

These are the release run: from the repository root, on a clean tree, with the signed
`build/GitIntegration-<version>.modl` that the release builds. On a rig `run.sh` installs only a signed
file (the `rig modl` route: the file in `data/var/ignition/modl` and a `data/modules.json` entry with its
`certFingerprint`, no `-Dignition.allowunsignedmodules`) and exits 2 if `build/` holds only the unsigned
one. regression, web and scheduled run with `--local` on SERVER-PC's WSL distro `cigate`, never on
nigel-VM; designer runs its gateway on the oci rig. Each suite has its own rig name or `LOCAL_NAME`
(`--local` names its container `gitreg-<LOCAL_NAME>`), so two of them never share or remove each
other's gateway.
Everyday runs without a signed file use `test/regression/docker.sh` (add `--only web` for the page),
which builds and installs the unsigned module, or `test/regression/run.sh --local` with `--only <phase>`.

### Ignition 2027

Each release is two files from the same code: `GitIntegration-<version>.modl` for 8.3 (`./gradlew build`) and
`GitIntegration-<version>-ignition2027.modl` for 2027 (`./gradlew build -Ptarget2027`, required version
`2027.2.0`; the 8.3 file requires `8.3.0`, and the two differ only in that line of `module.xml`). A gateway
refuses a module that requires another major version. Ignition 2027 is Inductive Automation's beta: these
rows are tested on 2027.2.0-beta4 only.

`IGNITION=<version>` picks the gateway for `run.sh` (8.3.10 unless given; `IMAGE` names another image of that
version) and `--ignition <version>` does for `docker.sh`. A 2027 gateway gets the 2027 file and any other the
8.3 file, by name (`build/*.modl` matches both): the signed one if `build/` has it, else the unsigned one
(`--local` only). Before a gateway starts, `run.sh` reads `requiredIgnitionVersion` from the file's
`module.xml` and stops (exit 2) if it is not the gateway's major. After a `--local` install it reads the
module's row from the gateway's module list (`module-state.js`, the `/data/api/v1/modules` lists the Modules
page shows on both versions) and stops (exit 6) unless it is `ACTIVE`.

`regression2027` and `web2027` are `regression` and `web` on 2027.2.0-beta4 with the 2027 file, run with
`--local` (a stock gateway container on this machine), and so are `refusal` and `refusal2027` (`--refusal`
is `--local` only). They are an exception to the workspace's rig-first rule: a rig gateway is the rig's
own image (8.3.10) and no rig has run 2027, so `run.sh` refuses a rig run with any other `IGNITION` or
`IMAGE` (exit 2). They move to a rig once one has run 2027. Sign-in, the
commissioning screen (`commission.js`) and the Versioning page work on both versions unchanged. `scheduled`
and `designer` have not been run on 2027. `unit2027` (`./gradlew :gateway:test2027`, a Java 25 toolchain,
which the 2027 SDK needs) runs the tag snapshot's 2027 read against the 2027.2.0-beta4 SDK: the classes
as built for 8.3, which reach the 2027 form the way a 2027 gateway makes them, by a missing method.

`refusal` and `refusal2027` install the other version's file (8.3.10 gets the 2027 file; 2027 the 8.3 one)
and pass only if the module is not running and the gateway log says why
(`Module "Git Integration" requires Ignition … and is not compatible with Ignition …`). They print the
module list's row and the log lines.

On 2027 the module skips the one-time import of pre-8.3 settings: 2027 has no pre-8.3 internal database
store (no `PersistentRecord`, no SimpleORM), so there is nothing to import, and the importer cannot load
there. The `scheduled` phase's import check covers 8.3 only.

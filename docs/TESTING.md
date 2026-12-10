# Testing

`./gradlew test` covers the pure logic (branches, layout, Git ignore, policy, URLs, paths) and the
Designer's panels and actions. Everything that needs a running gateway is in the regression suite.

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
`Example_B`, and on the rig host starts five smart-HTTP git servers over TLS on the docker
bridge: `dev` and `prod` (users `writer` and `reader`; a reader cannot push), `untrusted`
(a self-signed certificate), `redirect` (302 to `sink` on the rig's LAN address) and `sink`.
Their test CA goes into the gateway JVM's truststore. Every request is logged with the
server and user, which is how the suite proves a credential reached only its own server.

It then runs `suite.js` in six phases — `sep1` (Separate), `comb` (Combined), `sep2`
(Separate again, history restored), `audit`, `merged` and `modes` (core, then a restart in
`Dev`, then in `Prod`) — covering config versioning, projects and branches, deliveries and the
runner, per-mode records, and the security refusals (project names, file paths, remote URLs,
credential owners and hosts, TLS, redirects, an unreadable policy). `audit` sets a local audit
profile as the gateway's own and checks one row per essential action and none for a busy sync
loop. `merged` turns on Only deliver commits merged on GitHub: `run.sh` makes a throwaway GPG
key on the gateway's host, the gateway trusts it in place of GitHub's
(`-Dgitmodule.trustedSigningKeys` in `ignition.conf`, test gateways only), and the suite signs
commits with it. It prints a PASS/FAIL
table and exits 1 on any FAIL.

The rig slot and the servers are always released. `--keep` leaves both up, and
`--only comb,sep2` re-runs some phases against that state. The admin password is read with
`rig pass` at run time; the server passwords are made per run and kept in
`~/.cache/rig/gitreg-<name>/` (0700) until the run ends.

Not scripted: the Designer against a real gateway (commit, push, pull, branch popup, revert author, and the audit rows
its push, pull, checkout, revert, remote and credential changes write) — smoke it by hand with the
`ignition:designer-drive` skill in both layouts.

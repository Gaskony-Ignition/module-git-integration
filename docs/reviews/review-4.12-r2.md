# Review 4.12 r2 (GAS-487)

Verdict: HOLD

Independent re-review of `cloud/git-4.12` (head 3dde7b2) against `origin/main`, 24/12/2026, in a
cloud session. One finding holds the release: a regression in the Designer's Discard Changes,
which 4.12 rewrote. The picker finding from the earlier review is fixed, and its test was
break-checked here.

## The picker finding

Fixed in code: `web-ui/src/pages/GitConfig/GraphView.tsx:1051-1069` renders `{picker}` in both
early returns of `RepoGraph` (loading, and error / no graph). `GraphView` remounts `RepoGraph` per
repository (`key={repo}`) and the page reload in `open()` resets the picked repository to the
gateway's, so the web check's "error" half really picks a new repository rather than re-reading
the same one.

## Findings

1. **The Designer's Discard Changes refuses a row the Designer lists: `project.json` after
   Ignition's rewrite.**
   `gateway/src/main/java/com/operametrix/ignition/git/managers/DesignerDiscard.java:28-34` (new
   in 4.12) matches each Commit-panel path against `PageCommit.changes`, which counts through
   `IgnitionReformat.realChanges`; that treats `"parent": ""` added to `project.json` as no
   change. The Commit panel's list (`GatewayScriptModule.java:696-750`,
   `getUncommitedChangesImpl`) filters with `GitManager.filterJsonOrderingChanges` instead, a plain
   Gson equality, so it still lists `project.json`. Ignition writes `"parent": ""` into every
   imported `project.json` (repo CLAUDE.md), so after a clone or pull the panel shows `project.json`
   and its row menu's Discard Changes fails with "Failed to discard changes: 'project.json' has no
   uncommitted change to discard." (`GitBaseAction.java:826-831`), while the row stays listed. On
   `origin/main` the same RPC checked the path out and succeeded, so this is a regression in a
   changed action. (A `resource.json` whose only change is its `files` order is hidden from the
   panel as metadata-only, so `project.json` is the case that shows.) No test covers it:
   `DesignerDiscardTest` has no reformatted file and designer.js discards a code file.
   *Proof:* a scratch JUnit test (not committed) in `gateway/src/test/.../managers/`: commit
   `{"title":"A","enabled":true}` as `project.json`, rewrite it as
   `{"title":"A","enabled":true,"parent":""}`; `GitManager.filterJsonOrderingChanges` returns
   `project.json`, and `DesignerDiscard.discard(git, new Repo(tmp, ""), "A", List.of("project.json"),
   "alice")` throws "has no uncommitted change to discard". Passed (both assertions held) on 3dde7b2.
   Fix by listing through the same `IgnitionReformat` filter, or by skipping (not refusing) a path
   that is only reformatted; add the case to `DesignerDiscardTest` and the designer phase.

## Runs

- `./gradlew build test -Punsigned` (JDK 17, Maven Central mirror via an uncommitted
  `~/.gradle/init.d` script): BUILD SUCCESSFUL, 378 tests, 0 failures (gateway and headless Designer
  units).
- `test/regression/docker.sh --only web --modl <that build>` on a throwaway
  `inductiveautomation/ignition:8.3.10` gateway: **248 passed, 0 failed**.
- Break-check of the picker test: `GraphView.tsx` as at c6dac18 (fix reverted) in a separate
  worktree, built unsigned, same web phase on a fresh gateway: **247 passed, 1 failed**. Only the
  new check failed, on both tabs:
  `loadingPicker:false, loadingAsked:false, errorShown:true, errorPicker:false`. It passes on the
  fixed build (above), so the check depends on the fix.
- Finding 1's probe: a scratch JUnit test, run with `./gradlew :gateway:test --tests` and then
  deleted (not committed).
- `python3 test/inventory-check.py`: 571 rows, 0 missing. `modules/test-gate.sh .` (workspace):
  no uncovered row, missing file or unknown suite. It fails only because no suite has a pass
  marker for HEAD yet, which is expected before a release.
- Sandbox notes: the three `gitreg-*` images were built with the proxy's CA (runner) and host
  networking, labelled with the repo Dockerfiles' hashes so `docker.sh` used them. No repo file
  changed. JDK 17 was installed from apt.

## Not run

- **Designer phase** (`test/regression/designer.js`): there is no Designer in the cloud, so this is
  not counted against the code. The 4.12 changes to designer.js (Discard and Undo, the Pull popup,
  the Commit panel's Pull/Push/Fetch buttons) have still never run anywhere. The release gate needs a
  `designer` pass for HEAD before release.
- Scheduled and gateway phases (`sep1` … `sync`): the gateway code changes since main are the
  Designer discard/undo RPCs, removal of `checkoutCommit`, and wording. The discard/undo path is
  covered by `DesignerDiscardTest` (run above) and by designer.js (not run).
- The lint gate (`standards/gate/lint-gate.sh`): the standards repo is not in this session.
  `lint-baseline.json` is `[]`, and the module has no Ignition project code for the gate to lint.

## Checked, no finding

- The Designer discard/undo RPCs take `GitManager.lockFor(repo)` (the `DataDirGitManager` lock in
  Combined), check `PolicyGate RESET_UNDO`, act as the RPC session (`caller`/`project`), pass paths
  through `SafePaths.repoPath`, and refuse `../` (`aPathOutsideTheProjectIsRefused`). Undo needs the
  exact id of the repository's last action, and that action must be a discard.
- `GET /remote`'s new `credential` field is a boolean only; no secret or secret name is exposed.
- Removing `checkoutCommit` removes a Designer RPC only (no scripting function), and the CHANGELOG
  records it.
- `PruneSetting` invalidates `remote`, so the tick follows the saved value.

# Builder r2 (GAS-487): review 4.12 r2, finding 1

Branch `cloud/git-4.12`, 24/12/2026, in a cloud session.

## The finding

The Designer's Commit panel lists `project.json` after Ignition writes `"parent": ""` into it
(`GatewayScriptModule.getUncommitedChangesImpl` filters with `GitManager.filterJsonOrderingChanges`,
a plain Gson equality), but 4.12's `DesignerDiscard.items` matched only `PageCommit.changes`, which
counts through `IgnitionReformat.realChanges` and leaves that file out. Discard Changes on the row
failed with "'project.json' has no uncommitted change to discard." and the row stayed.

## The choice: Discard checks the file out; the panel's list is unchanged

The reference is `origin/main`: `GatewayScriptModule.discardChangesImpl` backed up every dirty path
under the named ones (raw `Status`: modified, changed, added, removed, missing, untracked) with
`PageReset.writeBackup`, then `GitManager.discardChanges(repo.root(), repoPaths)` checked them out
from HEAD. A reformat-only `project.json` was therefore checked out and the RPC succeeded. 4.12 keeps
that outcome:

- `DesignerDiscard.discard` still matches the page's resources (`PageCommit.changes`) first. A named
  path that matches none of them but names a file `IgnitionReformat.reformatted` reports (a modified
  `.json` whose content equals HEAD's) is now taken too, instead of refused.
- `PageReset.discard` gains an overload taking those repo-relative files; they join the same backup
  (`refs/gitcfg/backup/<time>-discard`), are checked out from HEAD with the rest, and are in the Undo
  record. The old signature delegates with none, so the Versioning page's Discard is unchanged.
- A path naming nothing at all is still refused (`aPathWithNoChangeIsRefusedAndNothingIsDiscarded`).

Why not hide reformat-only files from the panel instead: that list (`getUncommitedChangesImpl`) also
drives what the Commit panel can commit and the project browser's change badges, so filtering it
through `IgnitionReformat` would change more than Discard, and would stop a user committing the
rewritten `project.json` to make it go away for good, which they can do today. Making Discard
accept what the panel shows is the smaller change and restores 4.11's behaviour (a row the panel
lists can be discarded). Ignition may write `"parent": ""` back on the import after the discard, as
it did on main; the row then returns, as it did on main.

## Tests

- `DesignerDiscardTest.aProjectJsonIgnitionOnlyRewroteIsCheckedOutAsThePanelListsIt`: commits
  `projects/A/project.json` as `{"title":"A","enabled":true}`, rewrites it with `"parent":""`,
  asserts `filterJsonOrderingChanges` lists it (as the panel does), discards `project.json` and
  checks the file is HEAD's again, an unnamed change is kept, a backup ref exists, and the Undo
  record is this discard.
- **Break-check:** with `DesignerDiscard.java` and `PageReset.java` reverted (test kept), the test
  failed with `IllegalArgumentException: 'project.json' has no uncommitted change to discard.`
  (`DesignerDiscard.items`), 5 run, 1 failed; with the fix restored, 5 passed.
- `test/regression/designer.js`: "Commit panel › Discard Changes on a project.json Ignition only
  rewrote (parent added) checks it out", after the Undo check. It commits the project's
  `project.json` without `parent`, writes it back with `"parent": ""`, finds the row, discards it
  from the row menu and passes on "Discarded 1 resource(s)" with no "Failed to discard"; it then
  resets to the HEAD it started from. Listed in `docs/TESTING.md` (RPC discardChanges row).
  **Not run:** there is no Designer in the cloud; it runs when the designer phase runs on the
  workstation.

## Runs

- `rm -rf build/moduleContent && ./gradlew build test -Punsigned` (JDK 17 from apt, Maven Central
  through an uncommitted `~/.gradle/init.d` mirror script, as Central answered 429): BUILD
  SUCCESSFUL, 379 tests, 0 failures (gateway and headless Designer units; r2 had 378, plus the new one).
- `test/regression/docker.sh --only web --modl build/GitIntegration-4.12.0.unsigned.modl` on a
  throwaway `inductiveautomation/ignition:8.3.10` gateway: **248 passed, 0 failed**. The three
  `gitreg-*` images were built from scratch copies of the repo Dockerfiles with the proxy's CA added,
  labelled with the repo Dockerfiles' hashes so `docker.sh` used them; no repo file changed.
  Containers removed after.
- `python3 test/inventory-check.py`: 571 rows, 0 missing.

## Not run

- The designer phase, including the new check: no Designer here. The release gate still needs a
  `designer` pass for HEAD from the workstation.
- The unsigned build is for tests only; a release `.modl` is signed on the workstation.

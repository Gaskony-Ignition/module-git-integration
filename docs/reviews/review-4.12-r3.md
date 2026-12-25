# Review 4.12 r3 (GAS-487)

Verdict: PASS

Independent re-review of `cloud/git-4.12` at fcb6c39 (commits since 3dde7b2: e6e7293, fc9867d,
fcb6c39), 25/12/2026, in a cloud session. Review r2's one finding, Designer Discard Changes refusing
a `project.json` Ignition only rewrote, is fixed, and its new unit test fails with the fix reverted.
No finding holds the release. Three small findings below are non-blocking: two doc gaps from these
commits, and one build issue that was already there.

## Review r2 finding 1: fixed

- `DesignerDiscard.pick` (`gateway/.../managers/DesignerDiscard.java:44-74`) now also takes, for a
  named path, the in-scope files `IgnitionReformat.reformatted` reports (a modified `.json` equal to
  HEAD's once normalised). `PageReset.discard` (`PageReset.java:188-219`) adds them to the same
  backup, unstage and checkout, so they are in the backup ref and in `Result.changed`, which the Undo
  record holds. The 4-argument overload delegates with `List.of()`, so the Versioning page's
  Discard (`GatewayHook.java:1492`) is unchanged.
- A path that names nothing is still refused (`aPathWithNoChangeIsRefusedAndNothingIsDiscarded`
  passes). A `../` path is still refused through `SafePaths.repoPath`, and the call still runs under
  `GitManager.lockFor(repo)` with the `RESET_UNDO` policy check (`GatewayScriptModule.java:1338-1361`).
- Reformatted files outside the project (Combined) are dropped by `repo.contains(f)`. Matching goes
  through `repo.toProjectPath(f)`, so a folder row also takes a reformatted file inside it. That file
  equals HEAD's, so checking it out loses nothing.
- **r2 scratch probe, re-run:** the same scratch JUnit test (not committed, deleted after): commit
  `{"title":"A","enabled":true}` as `project.json` in a repo rooted at the temp folder
  (`new Repo(tmp, "")`), rewrite it with `"parent":""`, check `filterJsonOrderingChanges` lists it,
  then call `DesignerDiscard.discard(..., List.of("project.json"), "alice")`. On fcb6c39 the call
  succeeds, the file is HEAD's again, `changed()` is `[project.json]`, and `undo` with the returned
  id puts the `"parent"` version back. A second scratch case stages the rewrite (`git add`) first;
  it is discarded and the tree is clean. It passed before the fix too, because a staged rewrite
  counts as a real change.
- **Break-check:** with `DesignerDiscard.java` and `PageReset.java` reverted to 3dde7b2 and the tests
  kept: `DesignerDiscardTest` ran 5 with 1 failed
  (`aProjectJsonIgnitionOnlyRewroteIsCheckedOutAsThePanelListsIt`:
  `IllegalArgumentException: 'project.json' has no uncommitted change to discard.`), and the r2
  probe failed with the same message. With the fix restored, both pass.

## Findings (non-blocking)

1. **The unit row in `docs/TESTING.md` leaves out the new test, and the RPC row lists a unit file
   under a designer suite.** `docs/TESTING.md:293` (the "Designer discard and its undo … (logic)",
   `unit` row) still names four `DesignerDiscardTest` cases and not
   `aProjectJsonIgnitionOnlyRewroteIsCheckedOutAsThePanelListsIt`. `docs/TESTING.md:291` (the RPC
   discardChanges row, suite `designer`) gains "also `…/DesignerDiscardTest.java`", a unit file
   in a designer row. `inventory-check.py` still passes (571 rows, 0 missing), so the test gate does
   not catch it. *Proof:* `grep -n aProjectJson docs/TESTING.md` finds no match. Fix: add the case
   name to row 293 and drop the "also" from row 291.
2. **`docs/reviews/builder-r2.md` promises run results it does not contain.** The last line
   ("See the commit that adds this file's run results below.") is followed by nothing, and no later
   commit adds them. The report gives the break-check but not the full unit, build or web runs.
   *Proof:* `tail -3 docs/reviews/builder-r2.md`. The results are in this review's Runs section;
   fill in or delete that line.
3. **Pre-existing, not from these commits: the build does not set a source encoding, so the
   Designer units fail under a non-UTF-8 locale.** No `options.encoding` appears in any Gradle file,
   and the JDK 17 toolchain then reads sources in the platform charset.
   `BranchPopupRowsTest.labelNamesWhatIsWorthKnowingBeforeADelete`
   (`designer/src/test/java/com/operametrix/ignition/git/BranchPopupRowsTest.java:30`, from d87e7a9)
   fails because its `↑` comes out as `���` when built under `LANG` unset/POSIX. It passes after a
   `clean` under `C.UTF-8`. The same risk applies to any non-ASCII string in main code. *Proof:*
   `unset LANG LC_ALL; ./gradlew clean :designer:test -Punsigned` gives 103 tests, 1 failed. Fix:
   `tasks.withType(JavaCompile).configureEach { options.encoding = 'UTF-8' }`.

## The new designer.js check (read, not run)

`test/regression/designer.js:733-761` commits `project.json` without `parent`, writes it back with
`"parent": ""`, discards the row from the Commit panel's row menu, and passes on
`Discarded 1 resource(s)` with no `Failed to discard`. That wording matches `discardChangesImpl`'s
reply (`GatewayScriptModule.java:1358-1360`). Its cleanup (`reset -q <head>`, then
`checkout -- project.json`) puts HEAD and the file back as the checks after it expect. Its dialog
handling follows the existing Undo check at 709-731. It is listed in `docs/TESTING.md`.

## Runs

- `./gradlew clean build test -Punsigned` (JDK 17 from apt, `LANG=C.UTF-8`, Maven Central mirror
  via an uncommitted `~/.gradle/init.d` script): BUILD SUCCESSFUL. 379 tests, 0 failures: gateway
  276 (r2's 275 plus the new one), headless Designer 103. The first run, under the sandbox's POSIX
  locale, is finding 3.
- `test/regression/docker.sh --only web --modl <that build>` on a throwaway
  `inductiveautomation/ignition:8.3.10` gateway: **248 passed, 0 failed**. The commits under review
  change no web-ui code; this confirms the web side is still green.
- r2 probe and break-check: above.
- `python3 test/inventory-check.py`: 571 rows, 0 missing.
- Sandbox notes: the three `gitreg-*` images were built from scratch copies of the repo Dockerfiles,
  with the proxy CA and HTTPS apt sources added and host networking, labelled with the repo
  Dockerfiles' hashes so `docker.sh` used them. The gateway container was removed after the run.
  No repo file changed.

## Not run

- **Designer phase** (`test/regression/designer.js`): there is no Designer in the cloud, so this is
  not counted against the code. Neither the new project.json check nor r2's list of 4.12
  designer.js checks has run anywhere yet. The release gate needs a `designer` pass for HEAD.
- Scheduled and gateway phases: the code change is confined to `DesignerDiscard`/`PageReset`. Those
  classes are covered by `DesignerDiscardTest` (run) and designer.js (not run). `PageReset.discard`'s
  page path is unchanged and passed through the web phase (the Versioning page's Discard checks).
- The lint gate (`standards/gate/lint-gate.sh`): the standards repo is not in this session.
  `lint-baseline.json` is `[]`, and these commits touch no Ignition project code.

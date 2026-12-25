# Review 4.12 r6 (GAS-487, next)

Verdict: PASS

Independent review of `cloud/git-4.12-next` 501b642..d082eca (13 commits), version 4.12.0,
25/12/2026, in a cloud session. Two faults were found and fixed on `cloud/git-4.12-next` before
this review was written (fast-forward, 8d89e59 and c095105); the final head is c095105. Nothing
left holds the release. Findings 3 to 5 are non-blocking.

## What each commit changes

- **bb99bd7** (r3 1). `docs/TESTING.md:321` lists `aProjectJsonIgnitionOnlyRewroteIsCheckedOutAsThePanelListsIt`
  in the unit row; the `discardChanges` designer row no longer claims the unit file. Correct.
- **cab71fd** (r4 1). `GatewayHook.java:2419-2429`: the dangling Javadoc is gone, `webUser` has its own.
  Comment only.
- **6e8c455** (r3 3). `build.gradle.kts:31-32` sets `options.encoding = "UTF-8"` for every JavaCompile and
  Javadoc task. Break-check: with the two lines removed and LANG/LC_ALL unset, `./gradlew test` fails
  (`BranchPopupRowsTest > labelNamesWhatIsWorthKnowingBeforeADelete`, 1 of 103); with them, it passes.
- **07edd6c** (r4 2). `CLAUDE.md:113` and `docs/IGNITION-2027.md:44` say `idp:<provider>:<path>:<name>`;
  no `/usr:` is left.
- **1bd98ae** (r5 4). `docs/GETTING-STARTED.md:65` says "any `https://` address", as `Remote.tsx` does.
- **21508a8** (r5 3). `docs/reviews/web-pageload.md:3-6` names the builds its runs used and that it
  applies to 4.12.0; "since withdrawn" is gone.
- **7602f8f** (r5 2). The capture moves to `test/regression/netlog.js`, resetting on a main-frame
  navigation request instead of `framenavigated`; `netlog-probe.js` checks it in Chromium. The probe
  passes 6/6. Break-check: the same probe against r5's `framenavigated` reset fails 4 of 6 (since, console,
  responses, the pending request). Runs only when a check has failed, so changes no check's outcome.
- **2d7d906** (r4 5). `docker.sh:58` deletes only `GitIntegration-$VER$SUFFIX.unsigned.modl`, the file it
  builds and then installs (`docker.sh:59`); `VER`/`SUFFIX` are set at lines 35-36. Correct.
- **4483908** (r4 3). `gateway/src/test2027/.../GitTagManager2027Test.java` links the 8.3-built classes to
  the 2027.2.0-beta4 SDK on a Java 25 toolchain. Break-checks: `localPropsOnly(false)` in `byQuery` fails
  it, a wrong builder method name (`recursivee`) fails it; restored, it passes. TESTING.md has the
  `unit2027` suite row and the inventory row.
- **51bddbd** (r4 6). `run.sh:41-45` refuses a rig run unless the image is `inductiveautomation/ignition:8.3.10`.
  Run here: `IGNITION=2027.2.0-beta4` and `IMAGE=foo/ignition:8.3.10` with a rig name exit 2 with the
  message; `IGNITION=8.3.10` goes past it.
- **0329455**. `shots.sh` runs `--only ${SHOTS_PHASE:-web}`. `designer.js:107-120` `shotRegion` returns at once
  without `SHOTS`; both call sites sit inside `if (E.SHOTS …)` (`designer.js:1462`, `:1512`), and nothing
  outside the `try` can throw (an empty row list gives NaN, which scrot refuses inside the `try`). With
  `SHOTS` unset no check's steps or predicate change. With it set, the Clean up check also sees
  `dz-gone`; its predicate tests only `dz-merged`.
- **8230862, 5b005c5**. I looked at both pictures. `designer-branch-cleanup.png` (1920×1052) shows
  Branch Management with `dz-gone [gone] [merged]`, `dz-merged [merged]`, `↑4` marks and **Clean up…**:
  it matches "Branch list with gone and merged marks, and Clean up". `project-browser-badges.png`
  (184×408) shows amber dots on **Views** and **Main**: it matches "amber dot on a changed view and its folder".
- **d082eca**. README to 1,454 words (`wc -w`). The Policy items and per-mode override are in
  `docs/MODES.md:42,66-70`; the managed `# >>> Git Integration` block in `docs/INTERNALS.md:146`; Join remote
  history's file list in `docs/LAYOUT.md:153-155` (not MODES/INTERNALS as the commit says, but linked from
  the README). One statement was in no doc: finding 1.

CHANGELOG: nothing in the range changes what the module does (tests, docs, pictures, a comment, the
compiler's source encoding), so the unchanged `[4.12.0]` entry is right.

## Findings

1. **Fixed (was blocking): d082eca dropped "unticking a tracked path also untracks it" from the README,
   and no doc said it elsewhere.** It is user-facing: Save removes the file from the branch, and a
   gateway that pulls the branch loses it. Behaviour checked in `DataDirGitManager.java:313`
   (`rm --cached`) and `web.js:3847` (untracked, still on disk). c095105 adds it to INTERNALS.md's Git
   ignore tree rules (`docs/INTERNALS.md:136-137`).
2. **Fixed (was blocking): the Designer check "Commit panel › Discard Changes is off with Reset and undo
   off in the Git policy, saying why, and changes nothing" could never pass.** Part 2 below. 8d89e59.
3. **Non-blocking: `project-browser-badges.png` clips the Filter field at its top edge.**
   `designer.js:1516` takes `y0` 36 px above the first row, which cuts the field in half. Fix: a larger
   margin, or the tree's own bounds.
4. **Non-blocking: `designer-branch-cleanup.png` is the whole 1920×1052 window, mostly empty lists.**
   Shown at README width the text is about a third of its size. Fix: crop to the lists' used rows, or
   size the window before the shot.
5. **Non-blocking: `netlog.js:10` also resets on a main-frame navigation request that never commits a
   document** (a 204, a download, a navigation cancelled by another). The record from the page still
   shown is dropped. Rare in this suite; resetting on `domcontentloaded` or on the response of that
   request would avoid it.

r5's findings 1 to 5 are closed: the README gate passes; findings 2-4 above; r4 1, 2, 3, 5, 6 and r3 1, 3
as listed per commit.

## Part 2: the failed Designer check

**Test fault, deterministic, not flaky.** `designer.js:916` (at d082eca) required the menu item's text to
match `/Reset, discard and undo are off/`. The item is `CommitPanel.discardItem` (`CommitPanel.java:252`):
`PolicyRefusals.label("Discard Changes", "RESET_UNDO")`, which appends the gateway's *short* reason from
`getPolicyRefusals` → `PolicyGate.refusals()` (`PolicyGate.java:241`, `r.shortReason()`), i.e.
`Discard Changes (off on this gateway)` or `(off in <mode>)`. The full sentence "Reset, discard and undo
are off on this gateway (Git policy)." is the refusal *message*, shown when an action is refused, never
the label. `CommitPanelTest.thePolicysResetAndUndoDisablesDiscardWithTheReason` pins the short form, so
the product is as designed. The check was rewritten in 555a255 without a Designer run (its message
says so). Everything else in the check (policy POST, Refresh re-reading the policy via
`DesignerHook.refreshCommitPanel` → `PolicyRefusals.refresh`, the item disabled) is consistent with the code.

Fix (8d89e59): `designer.js:122` `DISCARD_OFF = /^Discard Changes \(off (on this gateway|in [^)]+)\)$/`,
used at `designer.js:920`. Break-check: the labels the gateway's `PolicyGate.decide` builds for Reset and
undo off (compiled classes, no mode and mode Dev) are false under the old predicate and true under the
new one; `Discard Changes` and `Discard Changes (off)` are false under the new one.

**Not run in the real Designer here.** The designer phase needs the designer-drive tool
(`DESIGNER_DRIVE`, default `/Home-Claude/ignition-claude-toolkit/plugins/ignition/skills/designer-drive/tool`,
its `login.sh`) and the `ignition-designer-web:8.3.6` container with a cached 8.3.10 Designer runtime
(`designer.js:11-25`, TESTING.md). Neither is in this sandbox, and ignition-claude-toolkit is outside this
session's repositories. So: changed, not yet checked on the Designer; the group should be run three
times on the workstation (`run.sh <rig> --only designer`).

## Runs

JDK 17 (apt, `/usr/lib/jvm/java-17-openjdk-amd64`), Java 25 toolchain (apt `openjdk-25-jdk-headless`) for
`test2027`, Maven Central through an uncommitted `~/.gradle/init.d` mirror script.

- `LC_ALL=C.UTF-8 ./gradlew test :gateway:test2027` at d082eca: exit 0. gateway 280, Designer 103,
  test2027 2: **385 tests, 0 failures, 0 errors, 0 skipped**.
- Same with LANG/LC_ALL/LANGUAGE unset (`clean` first) at 8d89e59: exit 0, the same 385.
- `node test/regression/netlog-probe.js`: 6/6, exit 0 (break-check above: exit 1).
- `python3 test/inventory-check.py`: 572 rows, 0 missing, exit 0.
- `git fetch --tags; bash workspace-ignition/modules/readme-gate.sh .` at c095105: exit 0 (v4.11.0 base;
  screenshots newer than the UI changes).
- `bash workspace-ignition/modules/test-gate.sh .` at c095105: exit 1, only "suite '<s>' has not passed
  for c095105d3897" for designer, designer-unit, regression, regression2027, scheduled, unit, unit2027,
  web, web2027.

## Not run

- The designer phase (above), and the regression, web and scheduled phases in this part.
- The lint gate (`standards/gate` is not in this session); the range touches no Ignition project code.

# Review: fix/designer-suite-races (real-Designer test harness)

Reviewed 24/12/2026 by a scheduled independent review (did not write the change).
Branch `fix/designer-suite-races` on `main` a511374: 4caa625, 46fc878, 28bce4f, 3c081c6.
Only `test/regression/designer.js` changes (+74 / -15). `node --check` passes.

## Verdict: HOLD

The diff itself is sound: nothing in it makes a check pass without the behaviour happening, and
two changes make checks stricter. HOLD only because the bar (designer phase, 76 passed / 0 failed,
twice in a row) could **not be run** in this cloud container; see "Runs". Once two clean runs are
recorded on a host with the designer-drive container, this review has no objection to merging.

## Findings

Line numbers are on `origin/fix/designer-suite-races`.

1. **Click gate, `test/regression/designer.js:48-65`: not green by construction, but it can absorb a
   slow product (nit / judgement).** `clickReady` waits up to 30 s while a showing
   `InitProgressDialog` (the module's own `APPLICATION_MODAL` dialog,
   `designer/src/main/java/com/operametrix/ignition/git/InitProgressDialog.java:15`) or a modal the
   point is not inside is in front, then throws naming it. A progress dialog that never closes, or an
   unexpected error dialog, still fails the check (with a better message than before). What it does
   hide: an operation whose progress dialog now lingers for anything under 30 s, which before would
   have swallowed the click and failed. That is a responsiveness regression, not a correctness one,
   and the checks still assert the outcome on the gateway. Suggest logging when the gate waited more
   than a few seconds (what and how long), so a slowdown shows up in the run output. Not break-checked
   (its race needs a remote); I agree it cannot turn a wrong outcome into a pass.
2. **Click gate accepts a point inside *any* modal, `designer.js:59`.** With two modals up, a click
   inside the one underneath passes the gate though the top one takes it. The check would then fail on
   its outcome, so this is not masking; nit.
3. **History wheel scroll bypasses the gate, `designer.js:410`.** `historyRowInView` wheels with a raw
   `xdo` (no `clickReady`); if something modal is in front the wheel is lost and the loop retries, then
   throws "never scrolled into view" after 60 tries, without naming the dialog. Fails loudly; nit
   (route it through `clickReady` for the better message).
4. **Row position read then clicked, `designer.js:814-816`, `879-881`, `891-892`.** `historyRowInView`
   returns `r.y`; a History refresh between that read and the click moves the row. Narrower than
   before the change, not closed. Nit.
5. **Revert checks now require History to show the revert, `designer.js:841-853`, `883-885`
   (tightened, good).** `revertShown` waits up to 60 s for `/^Revert/` at the top of History and its
   `.catch(() => false)` feeds `shown=false` into `pass`, so a timeout fails the check. The row before
   each revert is a non-Revert commit (`dz gateway commit`, then `dz add x` after `historyRefresh`), so
   the condition is a real change. Suggest matching the exact subject (`Revert "dz add x"`) rather than
   the `^Revert` prefix, so a stale first revert at the top could never satisfy the second check.
6. **Abort Merge cleanup, `designer.js:358-372` (acceptable).** Runs in `finally` after `passed` is
   decided, so its swallowed errors cannot turn a failure into a pass. If the prompt takes longer than
   5 s to appear it is missed; the next check's click gate then throws naming `Abort Merge`, which
   fails loudly (cascade, not green). Nit.
7. **Security-properties poll, `designer.js:1408` (acceptable).** `r.json.config &&` turns a
   TypeError into "not yet" inside a 30 s `until`; still throws if the record never reads back as
   written. Observation: the gateway answering 200 with no `config` while a config scan applies is
   platform behaviour worth noting, not a module failure.

No retries of assertions, no loosened comparisons, no raised timeouts on an existing assertion. Each
new wait is on a probe-read or git-read condition and ends in a throw or a `false` passed to `pass`.

## Runs

| Run | Passed | Failed | Notes |
|-----|--------|--------|-------|
| 1 | not run | not run | blocked: see below |
| 2 | not run | not run | blocked |

Blocked by the container, not the harness or the module. The designer phase needs (per
`designer.js:11-22` and `docs/TESTING.md`): the designer-drive container `ignition-designer-web`
(X display, xdotool, a Designer runtime and launch client already cached from an 8.3 gateway) and
`login.sh` from the designer-drive skill (`/Home-Claude/ignition-claude-toolkit/...`). Neither exists
in this cloud container, the toolkit repo is outside this session's GitHub scope, and no image for the
container is defined in either repo. Docker itself works here (daemon started, Docker Hub pulls work),
so `test/regression/docker.sh` gateway phases could run, but `--only designer` cannot. Building a
stand-in Designer container would not be the repo's everyday route and was not attempted.

To clear the HOLD: on the workstation, `test/regression/docker.sh --only designer` (or
`run.sh <rig> --only designer`) twice on `fix/designer-suite-races`, both 76/0.

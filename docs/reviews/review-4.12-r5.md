# Review 4.12 r5 (GAS-487, next)

Verdict: PASS

Independent review of `cloud/git-4.12-next` at 501b642 against review r4's base 8f51b49 (7 commits),
version 4.12.0. 25/12/2026, in a cloud session. No product code was changed for this review. No
finding holds the release. The five findings below are non-blocking.

## What each commit changes

- **3b91e25 and its merge 80d4dc8.** `docs/reviews/builder-r2.md` gains its Runs and Not run
  sections. Docs only. This closes r4 finding 4's merge-back point (r3 finding 2's fix is now on
  this branch).
- **1dd61ca, adb584f (merged in 29965ef).** `test/regression/web.js:31-64`: `failShot` also writes
  `<n>.log` with the console, page errors, failed requests, pending requests (one sent before the
  last navigation is marked) and script/stylesheet/`/app/`/`/res/`/non-2xx responses since the last
  navigation; `watch()` is attached when `open()` makes a page (`web.js:110`). Test tooling only: it
  runs only when a check has already failed and changes no check's outcome. `failShot` reads
  `netlog`, declared after it, only at call time, so there is no TDZ fault.
  `docs/reviews/web-pageload.md` records the page-load fault, what was ruled out and the next run.
- **bbcf3f6.** README down to 1,487 words. The text it removes was moved, not dropped: the scroll
  note, force-with-lease, and the unsaved-edits and Combined refusals are in `docs/EVERYDAY.md:45-108`;
  the Remote form's options in `docs/GETTING-STARTED.md:62-70`; the 2027 test scope and other-version
  refusal in `docs/IGNITION-2027.md:11,71`; build commands in a new `docs/TESTING.md` Building
  section. Each moved statement still matches the code. `builder-next.md` now says what the branch is
  rather than narrating the run.
- **501b642.** 23 Versioning page pictures retaken by `shots.sh` on 8.3.10 with the 4.12.0 build.
  They have the same dimensions as before (2732 wide, deviceScaleFactor 2) and show
  `Git Integration 4.12.0`. I looked at `versioning-changes.png` and `versioning-remote.png` against
  their captions and the README and `Remote.tsx`. Both match: Changes has its toolbar, the diff and
  the commit panel; Remote has Type the secret / Use a stored secret, Use a different username and
  Create token on GitHub.

CHANGELOG: nothing in this range changes the module (tests, docs and pictures only), so the
unchanged `[4.12.0]` entry is right.

## Findings (non-blocking)

1. **The README gate fails, on a timestamp, for two Designer pictures that still match the UI.**
   `readme-gate.sh` exits 1. It reports that `docs/images/designer-branch-cleanup.png` and
   `docs/images/project-browser-badges.png` are older than UI source changed since v4.11.0. I checked
   the Designer source between v4.11.0 and 501b642. `BranchPopup.java` changes only the context-menu
   item "Checkout" to "Switch" (lines 187, 252), and that menu is not in the picture. Its title,
   Clean up..., the Clean Up Branches dialog, its text and its buttons are unchanged. No badge code
   (`DotBorder`, the Project Browser renderer) changed. Both pictures still show the current UI. At
   8f51b49 the gate failed on these two plus `excluded-files.png`, which 501b642 retook; r4 did not
   run this gate. Fix: retake both in the real Designer on the workstation, or release with
   `--skip-readme-check` and say so in the release notes, as `release.sh` asks.
2. **The failure capture resets on in-page navigations too.** `web.js:47`: Playwright emits
   `framenavigated` for same-document navigations (`history.pushState`/`replaceState`) as well as
   for new documents. A probe here showed it: `goto` to `/a`, then `pushState('/b')`, gave two main-frame
   events. If the gateway app changes its URL while it loads or routes, the log drops what came
   before. That includes console messages and the `/res/` responses the page-load report relies on.
   Requests the same document still has pending would be wrongly marked "(an earlier document)"
   (`web.js:36`). The module itself never pushes history (`grep` of `web-ui/src` finds none), but the
   gateway app might, and that was not checked here. Fix: reset on `page.on('request')` for
   `r.isNavigationRequest() && r.frame() === page.mainFrame()`, or on `domcontentloaded`, not on
   `framenavigated`.
3. **`docs/reviews/web-pageload.md:3` describes itself as being for the 4.11.1 candidate on
   `fix/designer-suite-races`.** On a 4.12.0 branch that is stale framing. Line 42 ("since
   withdrawn") narrates the run. It is a report, so this is minor. Fix: say which build its runs used,
   and that it applies to 4.12.0.
4. **`docs/GETTING-STARTED.md:65` says Create token on GitHub appears "on a GitHub address".**
   `Remote.tsx:37-46,126` shows it for any `https://` address, so that GitHub Enterprise Server is
   covered, and the retaken `versioning-remote.png` shows it for `https://172.17.0.15:9480`. This
   predates the range. Fix: "on an `https://` address (meant for GitHub or GitHub Enterprise)".
5. **Open findings from r4 and r3 remain, untouched by this range.** r4 1: the dangling Javadoc at
   `GatewayHook.java:2419`. r4 2: `idp:<provider>:/usr:<name>` is still in `CLAUDE.md:113` and
   `docs/IGNITION-2027.md:44`. r4 3: the 2027 `byQuery` path has no test. r4 5: `docker.sh:57`
   still runs `rm -rf build/GitIntegration-*.modl`. r4 6: the 2027 rows run under `--local`. r3 1:
   `grep -c aProjectJson docs/TESTING.md` gives 0. r3 3: no Gradle file sets `options.encoding`.

## Runs

All from 501b642, JDK 17 (apt, `/usr/lib/jvm/java-17-openjdk-amd64`), Maven Central through an
uncommitted `~/.gradle/init.d` mirror script (the GCS mirror first, Central removed).

- `LC_ALL=C.UTF-8 ./gradlew test`: exit 0, BUILD SUCCESSFUL. **383 tests, 0 failures, 0 errors, 0
  skipped**: gateway 280, headless Designer 103 (as at r4).
- `python3 test/inventory-check.py`: 571 rows, 0 missing, exit 0.
- `bash workspace-ignition/modules/readme-gate.sh .` (after `git fetch --tags`; compares against
  v4.11.0): exit 1. Sections present and in order, 17 images, README updated, every image
  referenced, no narrated history. The one failure is finding 1.
- `bash workspace-ignition/modules/test-gate.sh .`: exit 1. The only lines are "suite '<s>' has not
  passed for 501b64260614" for `designer`, `designer-unit`, `regression`, `regression2027`,
  `scheduled`, `unit`, `web` and `web2027`, as expected for a new HEAD. No other line.

## Not run

- The regression, web and designer phases. Only tests, docs and pictures changed since r4, and
  501b642's commit reports web 248/248 on 8.3.10 for this build. The release gate still needs
  every suite marked for HEAD (`test-mark.sh`), including `designer` from the workstation.
- The lint gate (`standards/gate` is not in this session). `lint-baseline.json` is `[]` and the
  range touches no Ignition project code.

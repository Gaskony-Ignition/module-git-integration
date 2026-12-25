# Review 4.12 r4 (GAS-487, next)

Verdict: PASS

Independent review of `cloud/git-4.12-next` at 8f51b49 against review r3's base fcb6c39 (21 commits:
GAS-453 Ignition 2027, GAS-585/586 domutils, GAS-589 Designer suite races and ssh-forward cancel,
docs/IGNITION-2027.md, docs/reviews/builder-next.md). 25/12/2026, in a cloud session. No product
code was changed for this review. No finding holds the release. The six findings below are
non-blocking.

## What was checked

- **Actor resolution.** Every `req.getActor()` in `gateway/src/main` now goes through
  `GatewayHook.actor(req)` (`GatewayHook.java:2426-2428`), which returns `webUser(req)` first and
  otherwise `req.getActor()`. `grep -rn "getActor()" gateway/src/main` finds only that helper and its
  Javadoc. The routes that already used `webUser(req).orElse(req.getActor())` (audit, events, page
  actions) are unchanged in meaning. On 8.3 the credential-owner routes (SSH/HTTPS credential list,
  add, edit, remove, attach; runner `setIgnitionUser`; config-remote credential; init, add remote,
  delivery) used to call `getActor()` directly and now take the session user's name first. On 8.3
  the two give the same name for a page user. The 8.3 web phase's credential checks (owner-scoped
  list, edit, remove, attach) passed, so ownership still matches. Nothing skips a permission check:
  `actor(req)` only names the user and authorises nothing. `PolicyGate`, the owner checks
  (`findByIdAndUser`) and the route permissions are unchanged. `handleLayout`'s
  `webUser(req).orElse(null)` and the `"Versioning page"` fallbacks are unchanged.
- **GitAudit.** Disassembling 8.3.6's `AuditRecordBuilder` shows its `build()` calls the same
  9-argument `DefaultAuditRecord` constructor. Every field is still set explicitly, so audit rows
  on 8.3 are unchanged. The regression `audit` phase passed on 8.3 and on 2027.
- **LegacyStore, ProjectProps.idpOf, GitTagManager.readConfigs.** On 8.3 each one takes the 8.3 call
  first and reaches the 2027 form only on `NoSuchMethodError`/`AbstractMethodError`. `LegacyStore`
  loads `PersistentRecord` with `initialize=false` and catches `LinkageError`. On 8.3 the importer
  still runs (`the83SdkHasTheStore`).
- **Two-file rules (workspace modules/CLAUDE.md, "Ignition 2027 beta").** `./gradlew build` then
  `./gradlew build -Ptarget2027` without clean gives `GitIntegration-4.12.0.unsigned.modl`
  (`requiredIgnitionVersion` 8.3.0) and `GitIntegration-4.12.0-ignition2027.unsigned.modl` (2027.2.0).
  A default build after that, again without clean, writes 8.3.0 back. Each file's required version
  matches its name. The suites pick their file by name (`run.sh:44-56`; `docker.sh` passes `$SUFFIX`).
  No suite globs `build/*.modl`. `run.sh` refuses a file for the wrong major before any gateway
  starts: exit 2 for the 2027 file on 8.3 and for the 8.3 file on 2027, both tried.
- **domutils (GAS-585/586).** yarn.lock holds one domutils, 4.1.2. css-select 7 and htmlparser2 12
  are ESM-only and are forced under renderkid 3 (CJS). That works because the build pins Node
  24.22.3, which has require(esm). `pretty-error` renders an error correctly on Node 22.24 here. All
  of it is dev-only and the bundle is unaffected.
- **GAS-589 (read, not run).** `designer.js` records each `-O forward` and turns it into the matching
  `-O cancel`. The cancel runs in a `finally` around the checks and from exit/SIGINT/SIGTERM/SIGHUP
  handlers, registered once. A half-set `DESIGNER_FORWARD_SSH` is refused. `designer-ssh/ssh` uses a
  ControlPath of its own.

## Findings (non-blocking)

1. **Dangling Javadoc in GatewayHook.** `GatewayHook.java:2419`, `/** The signed-in gateway user
   behind a page request, for the Logs tab. */`, now sits directly above `actor()`'s own Javadoc and
   no longer documents `webUser`. Fix: move it to `webUser` (line 2430) or delete it.
2. **The 2027 actor form is written two ways.** `CLAUDE.md:113` and `docs/IGNITION-2027.md:44` say
   `idp:<provider>:/usr:<name>`, while `docs/IGNITION-2027.md:74` and `suite.js:136-138` say
   (and match) `idp:<provider>:<path>:<name>`. Fix: use one form, `<path>`, since the suite accepts
   any path.
3. **The 2027 tag-config branch has no test anywhere.** `GitTagManager.readConfigs`/`byQuery`
   (`GitTagManager.java:66-87`) builds `TagConfigQuery` by reflection, by method name. It is reached
   only from the Designer's tag snapshot, and the Designer phase has never run on 2027. No unit test
   drives `byQuery` with a fake provider either. A wrong builder method name would surface only as a
   failed snapshot on a 2027 gateway. This is documented (README:153-155, IGNITION-2027.md "Not run
   on 2027"). Under the workspace "every action is tested for real" rule, the 2027 file's release
   notes must keep saying the Designer is untested on 2027. Fix: add a unit test with a stub provider
   class that has only the query form, or run the Designer phase on 2027.
4. **Review r3's findings are still open on this branch.** `grep -c aProjectJson docs/TESTING.md`
   gives 0 (r3 finding 1). No Gradle file sets `options.encoding` (r3 finding 3). r3 finding 2 was
   fixed on `cloud/git-4.12` in 3b91e25, which is not on this branch, so the merge back needs it.
5. **Running `docker.sh` deletes both majors' files, signed ones included.** Without `--modl`,
   `docker.sh:57` runs `rm -rf build/GitIntegration-*.modl`. With two files, a docker.sh run between
   building both signed files and `release.sh` removes the other major's signed file. The pattern
   predates these commits, but two files make it bite. Fix: delete only
   `GitIntegration-$VER$SUFFIX*.modl`.
6. **The 2027 suite rows run on this VM, against the rig-first rule.** `docs/TESTING.md`
   Suites (`regression2027`, `web2027`, `refusal`, `refusal2027`) are `run.sh --local` only. That is
   justified while no rig has run 2027 and `--refusal` is `--local` only by design. The section
   should say this is an exception to the workspace rig-first rule, and the rows should move to a rig
   once one has run 2027.

## Runs

All from 8f51b49, unsigned builds (no keystore in the cloud), JDK 17 from apt, `LC_ALL=C.UTF-8`,
Maven Central through an uncommitted `~/.gradle/init.d` mirror script (the GCS mirror, added first,
unique name).

- `./gradlew clean build test -Punsigned`: BUILD SUCCESSFUL. 383 tests, 0 failures: gateway 280
  (r3's 276 plus the four 2027 units), headless Designer 103.
- `./gradlew build -Ptarget2027 -Punsigned` without clean: both files, module.xml as above. A
  default rebuild afterwards: 8.3.0 again.
- `python3 test/inventory-check.py`: 571 rows, 0 missing.
- `test/regression/docker.sh --only web --modl <8.3 file>` on 8.3.10: **248 passed, 0 failed**.
- `test/regression/docker.sh --modl <8.3 file>` (the gateway phases) on 8.3.10: **194 passed, 0
  failed**. The builder ran this only on 2027. It is the evidence that the `actor(req)` sweep leaves
  8.3 unchanged.
- `test/regression/docker.sh --ignition 2027.2.0-beta4 --modl <2027 file>`: **194 passed, 0 failed**.
- Refusal: the 2027 file on 8.3.10 is FAULTED and the log says it "requires Ignition 2027.2.0 … not
  compatible with Ignition 8.3.10". The 8.3 file on 2027.2.0-beta4 is FAULTED and refused the same
  way. Both PASS.
- `module-state.js` read `healthy state=ACTIVE` after every suite install, on both versions.
- Sandbox: the `gitreg-*` images were built from scratch copies of the repo Dockerfiles. The copies
  add the proxy CA, `Acquire::https::CAInfo` and HTTPS apt sources, and use host networking. They are
  labelled with the repo Dockerfiles' hashes so `docker.sh` used them. Every container was removed;
  no repo file changed except this report.

## Not run

- **Designer phase** (`designer.js`, including GAS-589's forward cancel and the races fixes): there
  is no Designer in the cloud. This is not a finding. The release gate needs a `designer` pass for
  HEAD on 8.3.
- `web2027`: the builder reports 248/248. It was not re-run here: the regression phase was run on
  2027 instead, as asked.
- `scheduled` phase, and the lint gate (`standards/gate` is not in this session; `lint-baseline.json`
  is `[]` and these commits touch no Ignition project code).

# Builder: cloud/git-4.12-next (GAS-453, GAS-585, GAS-586, GAS-589)

Branch `cloud/git-4.12-next`, cut from `cloud/git-4.12` at `fcb6c39` on 25/12/2026 in a cloud
session, as asked. `cloud/git-4.12` moved on to `3b91e25` during the run, a docs-only commit
(`docs/reviews/builder-r2.md`). It is not on this branch. Version stays 4.12.0.

## GAS-453: Ignition 2027

`origin/cloud/2027-gas-453` (cut from main at `a511374`) is merged in (`cf85446`), not rebased, so its
five commits stay as they were reviewed. The code merged with no conflicts. That includes
`LegacyStore`, `GitAudit`'s `DefaultAuditRecord`, `ProjectProps.idpOf`, `GitTagManager.readConfigs`,
`build.gradle.kts`'s `target2027`, `module-state.js` and the `gateway.Dockerfile` `IGNITION` arg. The
merge also applied 2027's `actor(req)` to 4.12's own new routes (Discard, Undo, Stash, Commit, Match
remote and the rest): no route reads `req.getActor()` directly any more. Conflicts and how they were
resolved:

| File | Resolution |
|---|---|
| CHANGELOG.md | 4.12.0 kept as the version. 2027's Added and Fixed entries are folded into 4.12.0's. |
| README.md | 4.12's wording, plus 2027's two-file install note and its `-Ptarget2027` build line. |
| test/regression/docker.sh | 2027's `IGNITION`/`gitreg-gateway:$IGNITION`, plus 4.12's `SHOTS` pass-through. |
| test/regression/run.sh | 4.12's fresh-gateway check for web/designer, plus `IGNITION` in the export. |
| docs/TESTING.md | 4.12's table as the base. 2027's columns go on the 213 rows 2027 had run, its four Suites rows, and its "Ignition 2027" section. Once regression2027 and web2027 passed here, every regression and web row is marked. |

`docs/IGNITION-2027.md` is the deliverable: the two files, why there are two, each API change and why,
the tests, and installing on 2027.

`run.sh` installs files by name: `GitIntegration-<v>.modl` on 8.3 and `-ignition2027.modl` on 2027,
signed if `build/` has it. Before a gateway starts it reads `requiredIgnitionVersion` and refuses a
file for the wrong major. `docker.sh` builds and passes the file for its `--ignition`.

## GAS-585, GAS-586: domutils

The Dependabot alerts could not be read from here (403 for this integration). `npm audit` names the
advisories: GHSA-pvqx-4ghw-x6gp (quadratic position comparison), GHSA-42h4-gpjh-8xhf
(`removeSubsets()` CPU) and three more. All of them affect domutils `<=4.0.2`. `npm view domutils
version` is 4.1.2, the latest.

The path that pulled it in: html-webpack-plugin 5.6.8 (dev) > pretty-error 4 > renderkid 3 >
css-select 4.3.0 and htmlparser2 6.1.0 > domutils 2.8.0.

Forcing domutils 4.1.2 alone broke renderkid (`adapter.isTag is not a function`, css-select 4 against
ESM domutils 4). The fix resolves domutils `^4.1.2`, css-select `^7.0.0` and htmlparser2 `^12.0.0`,
which depend on domutils 4; renderkid is their only user. pretty-error's rendered output is
byte-identical to the old versions' on Node 22.24 and on the build's Node 24.22.3.

- yarn.lock has a single domutils (4.1.2).
- `npm ls domutils`: only 4.1.2, under css-select 7.0.0 and htmlparser2 12.0.0.
- `npm audit` on an npm lockfile made from the same manifest (resolutions as overrides, IA's registry
  for `@inductiveautomation`): 0 vulnerabilities. The same lockfile without the three resolutions
  gives 6 high, the domutils advisories.
- The shipped bundle (`mounted/gitConfig.js`) never contained domutils.

## GAS-589: the Designer's ssh forward

The `ssh -O forward -R` was not on `cloud/git-4.12`. It was only on `origin/fix/designer-suite-races`,
which was not merged anywhere, so that branch is merged in (`7c6cc60`, its nine commits). Conflicts:

- designer.js: a comment, where 4.12's "Abort merge" wins, also in the branch's new Abort-merge
  answer.
- designer.js: the History row-menu check, where 4.12 wins. 4.12 removed Checkout Commit, so its
  "no Checkout Commit" check stays and the branch's detach check goes.
- TESTING.md Suites: the branch's `designer` command, plus the 2027 rows.

The fix:

- Each forward the phase adds is recorded: `-R` onto the Designer's host, or `-L` on a rig's master.
- `ssh -O cancel` with the same arguments runs when the phase ends: in a `finally`, and from `exit`,
  SIGINT, SIGTERM and SIGHUP handlers, which are registered only once a forward exists.
- `DESIGNER_FORWARD_SSH` without `DESIGNER_DOCKER_HOST` is refused when the phase starts.
- TESTING.md names `test/regression/designer-ssh/ssh` and the pairing.

How it was checked, with stub `ssh`/`docker` and the real designer.js copied beside a stub
`designer-ssh/ssh`:

- The phase failing after the forward: forward then cancel logged, no forward left.
- The fix branch's code in the same harness: the forward was left behind.
- The half-set variables: refused with the message.

**The Designer phase itself was not run: there is no Designer here.**

## Runs

These ran here, in a sandbox, on unsigned builds. Unsigned is for this builder run only.

- Builds:
  - `./gradlew build -Punsigned`, then `./gradlew build -Punsigned -Ptarget2027` without clean.
  - The two files: `GitIntegration-4.12.0.unsigned.modl` (required version 8.3.0) and
    `GitIntegration-4.12.0-ignition2027.unsigned.modl` (2027.2.0).
  - JDK 17 was installed to build. Maven Central answered 429, so a local `~/.gradle/init.d` mirror
    script was used (not committed).
- Unit tests: `./gradlew test --rerun`, 383 of 383. That is 379 plus the four 2027 tests.
- `python3 test/inventory-check.py`: 571 rows, 0 missing.
- Suites with `test/regression/docker.sh --modl <file>`:
  - web, on 8.3.10: 248 of 248.
  - regression2027, all gateway phases on `inductiveautomation/ignition:2027.2.0-beta4` (the newest
    2027 tag on Docker Hub): 194 of 194.
  - refusal, the 2027 file on 8.3.10: PASS (FAULTED, the log refuses it).
  - refusal2027, the 8.3 file on 2027: PASS.
  - web2027, the web phase on 2027.2.0-beta4: 248 of 248.
- The `gitreg-*` images were built from the repo's Dockerfiles with the proxy's CA added (labelled
  with the Dockerfiles' own hashes). No repo file was changed for that.
- Not run:
  - designer (no Designer).
  - scheduled.
  - The workspace lint gate: `standards/gate` is not in this sandbox.

# Review 4.12 r2 (GAS-487) — in progress

Independent re-review of `cloud/git-4.12` (head 3dde7b2) against `origin/main`, 24/12/2026, in a
cloud session. Verdict pending: runs still going.

## The picker finding

Fixed in code: `web-ui/src/pages/GitConfig/GraphView.tsx:1051-1069` renders `{picker}` in both
early returns of `RepoGraph` (loading, and error / no graph). `GraphView` remounts `RepoGraph` per
repository (`key={repo}`) and the page reload in `open()` resets the picked repository to the
gateway's, so the web check's "error" half really picks a new repository rather than re-reading
the same one.

## Findings (draft)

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

## Runs (draft)

- `./gradlew build test -Punsigned` (JDK 17, Maven Central mirror via an uncommitted
  `~/.gradle/init.d` script): BUILD SUCCESSFUL, 378 tests, 0 failures (gateway and headless Designer
  units).
- `test/regression/docker.sh --only web --modl <that build>` on a throwaway
  `inductiveautomation/ignition:8.3.10` gateway: **248 passed, 0 failed**.

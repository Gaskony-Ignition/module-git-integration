# CLAUDE.md

Standing instructions and gotchas. `docs/INTERNALS.md` has the REST routes,
resource types, manager classes and Designer popups.

## Project overview

An Ignition 8.3 module: a Git client in the Designer (commit, push, pull,
conflicts, branches, tag/theme/image snapshots) and versioning of the gateway
**data directory** from Platform → System → Versioning. Gaskony's fork of
AXONE-IO and Operametrix's module.

## Build commands

```bash
rm -rf build/moduleContent && ./gradlew build   # -> build/GitIntegration-<ver>.modl
```

Clear `build/moduleContent` first or old jars ship. Prettier violations fail webpack: run
`node_modules/.bin/prettier --write "src/**/*.{ts,tsx}"` in `web-ui/`.

Tests: `./gradlew test` covers the pure branch, layout, Git ignore, policy and
origin logic (`gateway/src/test`); the gateway side is `test/regression/run.sh`,
or with only Docker `test/regression/docker.sh` (docs/TESTING.md; `-Punsigned` builds without a keystore); `./gradlew :designer:test` covers the Designer's panels and actions
headless against a mocked RPC. Popups and dialogs need the real Designer (docs/TESTING.md).

## Architecture

`common` (DG: RPC interface), `designer` (D: panels, popups, status bar), `gateway`
(G: git operations, persistence, REST routes), `web-ui` (React page in the gateway jar).
No Vision client scope.

## Gotchas

- **RPC implementation must implement `GitScriptInterface` directly.** 8.3's
  `RpcDelegate` discovers `@RpcInterface` only on the concrete class's direct
  interfaces, with no superclass walk.
- **A custom `ProtoRpcSerializer` registers a `Dataset`/`BasicDataset`
  Java-serialization adapter.** The default serializer has no `Dataset`
  support, so without it every `Dataset`-returning RPC round-trips empty with
  no error.
- **After any gateway-side project mutation (pull, checkout, init, snapshot),
  the Designer must call `GitBaseAction.pullProjectFromGateway()`** — it
  discards stale edits via `DesignableProject.discardChanges`, then reflectively
  calls `IgnitionDesigner.updateProject()`, or gateway changes never show.
- **The config-as-code repo is rooted at the data directory and `.gitignore` is
  the only thing deciding what it versions** (never reintroduce a
  staging scope; a file nothing ignored was silently never committed).
  `/*` + `!/config/` keep out other modules' runtimes (CPython, Chromium).
- **`ConfigAutoCommitter` (a `ResourceCollectionListener`) is the only live
  config-change notification**; per-resource listeners are never notified and a
  plain file write (`.gitignore`) is not one, so that path commits itself.
  Events within 2s coalesce; `commitLeftovers()` sweeps offline changes.
- **Restore resets the working tree to the target commit and keeps HEAD on the
  branch** (unlike the detaching checkout), then applies it by settings rescan.
- **`GITIGNORE_LINES` must ignore the SQLite sidecars `*-wal`/`*-shm`**, or
  `git add .` races the tag value store and dies with `FileNotFoundException`,
  so init never completes on a live gateway.
- **Git ignore tree**: excluding a tracked path also runs `git rm --cached`;
  re-including under a glob appends a negation, never edits it. Rules in
  `docs/INTERNALS.md`.
- **Change badges are a `DotBorder`, not `addBadge`** (the renderer stops painting
  added badges after the first commit).
- **The platform's `TextInput`/`SelectInput`/`TextArea` render their `label`
  prop into an invisible legend.** Import the wrapped versions from
  `web-ui/src/pages/GitConfig/fields.tsx`, not from `../../webui`.
- **`Radio` is a radio GROUP** (a `radios` array; a single `label`/`checked`
  blanks the page). `SelectInput` needs `values`, and its `onChange` hands back
  MUI's event — sweep every form in a browser before releasing.
- **Ignition rewrites the JSON it imports** (final newline, apostrophes, `"parent"`,
  `files` order), so git sees those files modified with identical content. Count changes through `IgnitionReformat`,
  never raw `Status`, or Pull always refuses.
- **Changed project files reach Ignition by a project scan only** (`GitProjectManager.importProject`), never
  `createOrReplace`: that writes every file back, over an edit saved a moment before. `requestScan()` asked during a
  scan answers with that one, so wait for two.
- **Delivery is opt-in per project, only pulls in, and is only set from the
  Projects drawer** — never add a migration that writes one. Off refuses the
  runner; `POST /delivery` keeps runner mode and sync record exclusive (`docs/AUTOMATION.md`).
- **Drawers render outside `.gitcfg`**: add `gitcfg` to their body.
- **A release replaces the project folder but carries `.git` and
  `global-props/data.bin` across**, or it destroys the repository and the
  gateway's project properties.
- **Runner routes read the raw query string**, never `getParameter` (Jetty 500s on a large body).
- **Styles:** colour from the platform tokens (`--neutral-*`, `--primary`,
  `--warning-dark` for amber text), the rest from `--gitcfg-*` in `_styles.scss`;
  no hex or font stack elsewhere. `.ia-card-header` and
  `.gitcfg-blank > div:first-child` reach into platform DOM.
- **Every project git operation goes through `GitManager.repoFor(project)`**,
  never `projects/<name>` directly: in Combined the project is a prefix of the
  data-dir repository. Paths handed to the Designer stay project-relative
  (`ProjectScope`, `Repo.inProject`/`toProjectPath`); writers hold
  `DataDirGitManager.lock()`. Combined commits use `--only`, never for an
  `rm --cached` (it re-adds from disk).
- **The Policy, Remote and Runner tabs are gateway-lib's `ResourceModeSingletonPage`**
  (`@inductiveautomation/ignition-gateway-lib`, a webpack external). It reads the gateway app's
  Redux store (`gateway`, `permissions`, `userSession` CSRF, its `BaseApi`), so it is rendered under
  `OnGatewayStore` and its form under `OnOwnStore` (`web-ui/src/store/bridge.tsx`). It only works
  for `.singleton()` types; Save Changes is routed to the module's own route (`singleton.ts`).
- **Modes (`docs/MODES.md`):** records go through `ModeStore` (`?saveTo=` any mode);
  credentials only via `GitManager.setAuthentication*` (policy, host checks);
  config remote ops use `authOrigin`, so `origin` follows the mode's record.
- **Designer RPCs act as the session, not their arguments**: `GatewayScriptModule.caller`
  and `project` read `RpcDelegate.CURRENT_CONTEXT` (user, open project); a route calls in
  with no RPC context and passes `actor(req)`. Attaching a credential checks its owner.
- **Every client-supplied name or path goes through `SafePaths`** (project names,
  repo-relative paths, 5 MB reads); in Combined a leading `/` path is accepted only for a
  file in conflict. Remote URLs go through `PolicyGate.checkHost` (`RemoteUrls`).
- **Image snapshot walks the store tree** (`getImages` lists one level) **and import
  merges, never deletes**: the store is gateway-scoped, shared by every project.

- **Two files, one code base: `-Ptarget2027` builds the Ignition 2027 file** (2027.2.0; only
  `module.xml` differs). The code is compiled against the 8.3 SDK and must also link on 2027, which
  removed `PersistentRecord`/SimpleORM (the legacy importer runs only if `LegacyStore.present()`),
  `AuditRecordBuilder` (use `DefaultAuditRecord.newBuilder()`), `GlobalProps.getIdp()` and
  `getTagConfigsAsync(List, boolean, boolean)` (2027's forms by reflection, only when the 8.3 method is
  missing), and gives `req.getActor()` as `idp:<provider>:<path>:<name>`: name route users with `actor(req)`.
  Check a change links on 2027 with the `regression2027` suite (`docs/TESTING.md`); a reflective 2027
  path gets a test in `gateway/src/test2027` (`./gradlew :gateway:test2027`, Java 25, the 2027 SDK).

## Module packaging

Module ID `com.operametrix.ignition.git`; version from `version.properties` plus a build
timestamp; requires Ignition 8.3.0. Libraries and how `:web-ui` is bundled: `docs/INTERNALS.md`.
Signing: `gradle.properties` (gitignored; template `gradle.template.properties`).

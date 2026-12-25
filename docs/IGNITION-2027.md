# Ignition 2027

Git Integration ships two files per release, built from the same code (GAS-453):

| File | For | `requiredIgnitionVersion` | Build |
|---|---|---|---|
| `GitIntegration-<version>.modl` | Ignition 8.3 | `8.3.0` | `./gradlew build` |
| `GitIntegration-<version>-ignition2027.modl` | Ignition 2027 | `2027.2.0` | `./gradlew build -Ptarget2027` |

Ignition 2027 is a beta (pre-release) from Inductive Automation. The 2027 file is tested on
2027.2.0-beta4 only, and may need rebuilding for the final 2027 release. Its Designer side has not been
run on 2027.

## Why two files

A gateway refuses a module that requires a different major version: an 8.3 file does not start on 2027
(the gateway log says `Module "Git Integration" requires Ignition … and is not compatible with Ignition
…`), and the reverse. A required version of `dev` passes both gates but is undocumented, and the SDK
plugin refuses it; the workspace ruling (23/12/2026) is a separate file per major, each built, signed
and tested on its own version.

The two files differ only in that line of `module.xml`, and in their name. The jars are the same:
the code is compiled against the 8.3 SDK and has to link on 2027 too. Building both:
`./gradlew build`, then `./gradlew build -Ptarget2027` without `clean`, so `build/` holds both
(`release.sh` in the workspace does the same and refuses a release unless each file's required
version matches its name). `-Ptarget2027=false` builds the 8.3 file.

## What changed in the code, and why

Each of these used an 8.3 API that 2027 removed or changed. On 8.3 the code takes the same path as
before; the 2027 form is used only when the 8.3 one is missing.

- **Legacy config importer.** 2027 has no pre-8.3 internal database store: no `PersistentRecord`, no
  SimpleORM (`simple-orm` is not in the 2027 gateway). Loading `GitLegacyImporter` there failed the
  module's start-up with `NoClassDefFoundError: simpleorm/...`. `LegacyStore.present()` checks for
  `PersistentRecord` without initialising it, and `GatewayHook` runs the importer only when it is
  there; on 2027 it logs that the import was skipped. There is nothing to import on 2027 anyway: no
  2027 gateway was ever a pre-8.3 one. `LegacyStore` is a class of its own because the importer
  cannot be loaded at all on 2027.
- **Audit rows (`GitAudit`).** 8.3's gateway `AuditRecordBuilder` is gone in 2027. The module builds
  rows with `DefaultAuditRecord.newBuilder()` from ignition-common, which both versions have (8.3's
  builder built the same `DefaultAuditRecord`). Before, no audit row was written on 2027.
- **Who made a request (`GatewayHook.actor(req)`).** 2027's `req.getActor()` gives a page user as
  `idp:<provider>:<path>:<name>`, while records, credential owners and the Designer's RPC calls name the
  user. Every route names its user with `actor(req)`: the signed-in page user's name first, else the
  platform's actor (an API token, a security zone). Without it, credentials and records saved from
  the Versioning page were not found again under their owner on 2027. 4.12's own routes (Discard,
  Undo, Stash, Commit, Match remote and the rest) were changed the same way when the 2027 work was
  merged onto 4.12.
- **Project identity provider (`ProjectProps.idpOf`).** 2027 replaced `GlobalProps.getIdp()` with a list,
  `getIdps()`, each with a name. A replace reads it by reflection when `getIdp()` is missing; several
  providers are joined with `, `.
- **Tag configuration read (`GitTagManager.readConfigs`).** 8.3's
  `getTagConfigsAsync(List, boolean, boolean)` became `getTagConfigsAsync(TagConfigQuery)`. The tag
  snapshot calls the 2027 form by reflection (the class is not in the 8.3 SDK) only when the 8.3
  method is missing. `GitTagManager2027Test` runs that read against the 2027.2.0-beta4 SDK; the
  Designer's tag snapshot itself has not been run on 2027.

Nothing else differed: sign-in, the commissioning screen and the Versioning page work on both
versions unchanged.

## Tests

- Unit: `ProjectPropsTest` (2027's `getIdps()` list: one, several, blank names, none, and an object
  without the method) and `LegacyStoreTest` (present when the class loads, absent when it is missing,
  and the 8.3 SDK has the store). `GitTagManager2027Test` (`./gradlew :gateway:test2027`, needs a Java 25
  toolchain) links the module's classes, built against 8.3, to the 2027.2.0-beta4 SDK with a stand-in
  tag provider: the 8.3 call fails with `NoSuchMethodError` as on a 2027 gateway, and the query built
  by reflection must ask for the paths, recursive, local properties only.
- Suites (`docs/TESTING.md`, "Ignition 2027"): `IGNITION=<version>` picks the gateway for `run.sh`
  (`--ignition` for `docker.sh`), and the suite installs the file for that version by name. Before a
  gateway starts, `run.sh` reads `requiredIgnitionVersion` from the file's `module.xml` and stops if it
  is not the gateway's major; after a `--local` install it stops unless the module's row on the
  gateway's module list is `ACTIVE` (`module-state.js`). `regression2027` and `web2027` are the gateway
  and web phases on 2027.2.0-beta4 with the 2027 file; `refusal` and `refusal2027` install the other
  version's file and pass only if the gateway does not run it and its log says why.
- The ignored-changes check expects the platform's own actor form on 2027
  (`idp:<provider>:<path>:<name>`): that one is the platform's record, which the module reports as
  written.
- Not run on 2027: the `scheduled` phase (its pre-8.3 import check is 8.3 only) and the `designer`
  phase.

## Installing on a 2027 gateway

The same route as 8.3: the `.modl` in `user-lib/modules` with an entry in `data/modules.json`, or
Config → Modules → Install or Upgrade Module, then a restart. A module whose certificate the gateway
does not trust goes to Quarantined Modules (Platform › System › Modules): Review Certificate › Accept,
then set `onStartup` back to `enabled` and restart. A fresh 2027 gateway with an untrusted signed
module holds at "Activate Pending Modules" on its welcome page: Review › Trust Certificate › Finish
Setup › Start Gateway. Unsigned modules need `-Dignition.allowunsignedmodules=true`, as on 8.3.

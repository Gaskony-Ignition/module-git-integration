# Git Integration

Version control for Ignition 8.3 (with a separate file for the Ignition 2027 beta) — project
resources from the Designer, gateway configuration from the gateway. A Gaskony build of
[OperaMetrix's Git module](https://github.com/operametrix/ignition-git-module),
under the Beerware licence.

> **Not an Inductive Automation product, and not supported by Inductive Automation.** Independent work, largely built with AI tools and tested for one purpose on a limited subset of gateway versions and platforms. Take the ideas; fork and review it before it goes near production. Feedback is welcome in Issues; improvements are made where possible, but no support is guaranteed. [NOTICE.md](NOTICE.md) says more.

## Why this exists

Two people editing the same gateway is two people overwriting each other, and a
gateway backup is a snapshot, not a history: it cannot tell you what changed
between Tuesday and Friday or who changed it. Ignition has no built-in answer,
so put it in git, as every other trade does.

Upstream covers the Designer half well. This build adds what was missing: seeing at a glance which resources you have not committed, controlling
what the gateway-config repository versions (so a repo never fills with SQLite
databases and log files), and answering from the gateway which projects are in
git at all. A release or a branch can also come down onto the gateway on a
schedule, or the moment it is published, without anyone opening a Designer.

For sites where git is new, it also teaches: every action shows
the git command behind it, a File flow view shows where each change sits, and a practice
project lets someone try commit, push and pull without risk.

## What it looks like

Uncommitted work is marked in the Project Browser. Green is new, amber is
changed, and a folder carries the state of what is inside it — red if something
under it was deleted, since a deleted resource has no tree node of its own.

![Change badges in the Designer's Project Browser](docs/images/project-browser-badges.png)

The gateway's Versioning page decides what config-as-code covers. The **Git
ignore** tree shows the whole data directory: a ticked row is versioned, an
unticked one is greyed and says why (its own `.gitignore` line, an inherited rule,
or its parent folder). By default only `config/` is versioned.

![The Git ignore tree on the gateway Versioning page](docs/images/excluded-files.png)

The **Graph** tab draws a repository's commits, with the branches, tags and stashes in a sidebar.
The commit panel on the right lists uncommitted resources to tick and commit, amend or discard.
Right-click a commit to branch, tag, revert, cherry-pick or reset. Fetch, Pull, Push, Stash, Pop
and Undo sit in the toolbar. Every action shows the git command that does the same, typed at the
repository's root, with Copy: a dialog shows it before you confirm, and the line above the graph
shows the last one run. The top of the sidebar charts the last 12 weeks of commits, a bar a day.

![The Graph tab: activity chart, last command, commit graph, commit panel](docs/images/versioning-graph.png)

**File flow**, the Graph tab's second view, has a row for each resource that differs anywhere,
with its version uncommitted, in the branch and on the remote, and the next step with its command:
Commit, Push, Pull, or Pull then Push. The commit panel's ticks are the staging step.

![File flow: where each changed resource sits, and the next step](docs/images/versioning-file-flow.png)

**Ctrl K** (or **Actions…**) opens a palette of the tab's actions, found by typing. One that
cannot run now says why. Choosing one opens the same dialog as its button.

![The actions palette, with a disabled entry and its reason](docs/images/versioning-palette.png)

The **Practice** tab builds Git_Practice, a small Perspective project with a made-up history and
its own origin on the gateway, so Push and Pull need no credential. Five steps (change, commit,
push, get a teammate's change, try their branch) tick themselves off as git shows them done, each
with its command. Make the changes in the Designer; **Start over** rebuilds the project and its
origin.

![The Practice tab: the steps, two done](docs/images/versioning-practice.png)

A pull or merge that conflicts opens a **Conflicts** panel. Each file shows its Base, Ours and
Theirs side by side, with Take ours, Take theirs and Edit merged.

![A merge conflict: Base, Ours and Theirs for one file](docs/images/versioning-conflicts.png)

The **Projects** tab lists every project on the gateway, unversioned ones
included, and how changes reach each one. **Edit** opens a drawer with
**Repository** and **Delivery** tabs. A project's Push and Pull use the project's credential,
not yours. **Add from repository** clones a branch into a new project on this gateway and
loads it (Separate layout).

![Add project from repository](docs/images/versioning-add-project.png)

![The Projects tab: branch, remote, delivery, state](docs/images/versioning-projects.png)

![A project's drawer, Delivery tab](docs/images/versioning-project-drawer.png)

**Credentials** shows, for each of your repository credentials, when its token expires,
what it may touch and which projects it can read or push, asked of the host on save, daily
and on **Check**. A project whose credential has expired, expires within 14 days or cannot
read its remote says so on the Projects tab.

![The Remote tab: Use a different username, Create token on GitHub](docs/images/versioning-remote.png)

![The Credentials tab: expiry, scope and reach](docs/images/versioning-credentials.png)

**Logs** lists every commit, push, pull, sync, checkout and release since the
gateway started, with the user, including an unattended one that failed, and why.

![The Logs tab](docs/images/versioning-logs.png)

Sync state and Match remote: [docs/SYNC.md](docs/SYNC.md). Match remote lists what it will
discard first. What Reset, Match remote, Sync — replace, Discard or a forced branch delete throws
away is kept 7 days under `refs/gitcfg/backup/`.

![Sync header](docs/images/versioning-sync.png)

## What it does

**In the Designer** — clone or initialise a project repository, manage remotes
and credentials, commit from a dockable panel with per-resource selection, amend
the last commit, browse history and diffs, switch and clean up branches, and
push or pull. Force push is a force with lease: it refuses when the remote branch
moved since the last fetch. A pull, checkout, revert or merge abort is refused while the
Designer has unsaved edits, listing them. In the Combined layout a Designer's branch switch,
pull or merge also needs the gateway's config write permission.

**On the gateway** — versions the data directory as code, commits automatically
when a config resource changes, shows history and per-commit diffs, restores a
previous commit, and pushes to a remote. **Git ignore** edits `.gitignore`
directly: unticking a tracked path also untracks it. The module's own lines sit
between `# >>> Git Integration` and `# <<< Git Integration` markers, so lines you
or another tool add outside them are left where they are. **Join remote history**
links this gateway to a branch another gateway started, and lists the files its
commit would delete from that branch (missing here, or not versioned here).

**Repository layout** — one repository per project (default), or the whole
gateway as one repository. Switch under **Versioning → Configure versioning →
Layout**. [docs/LAYOUT.md](docs/LAYOUT.md) has the differences,
branch handling and what a switch does.

**Delivery** — each project has one, chosen on the Projects tab: Off (default), Runner — release,
Runner — repo updates, Sync — pull or Sync — replace. It only brings changes in; nothing is pushed.
What each does: [docs/AUTOMATION.md](docs/AUTOMATION.md).

**Deployment modes** — on an 8.3 gateway running in a mode (Dev, Prod), the
**Policy** tab sets what the module may do there: push, Designer commits,
branch and layout switches, which deliveries, which remote hosts, and whether a delivery
must be a commit merged on GitHub. Each mode can override it. Each essential action writes
one row to the gateway's audit profile. [docs/MODES.md](docs/MODES.md) has the setup.

![The Policy tab: the gateway's settings page](docs/images/versioning-policy.png)

This build adds the gateway-side Versioning page, change badges, branches and
delivery on top of upstream 2.1.0 ([CHANGELOG.md](CHANGELOG.md)).

## How to use it

Install the signed `.modl` from the latest release through **Config → Modules →
Install or Upgrade Module**, then restart the gateway. Pick the file for your
gateway: `GitIntegration-<version>.modl` is for Ignition 8.3,
`GitIntegration-<version>-ignition2027.modl` for Ignition 2027 (same code). Ignition 2027 is a
beta (pre-release) from Inductive Automation: the 2027 file is tested on 2027.2.0-beta4 only, its
Designer side has not been run on 2027, and it may need rebuilding for the final 2027 release. A
gateway refuses the other version's file: the module does not start and the gateway log says it
requires the other version.

- **Project versioning:** open a project, click **Configure** in the Designer's
  status bar, and either clone a remote or initialise locally. Commit from the
  **Commit** tab beside the Project Browser.
- **Branches:** the **Branch** button opens local and remote lists; **Clean up…**
  offers every gone or merged branch.

  ![Branch list with gone and merged marks, and Clean up](docs/images/designer-branch-cleanup.png)

- **Gateway config:** **Platform → System → Versioning → Initialize versioning**.
  Adjust what is covered under **Git ignore**.
- **Delivery:** **Versioning → Projects → Edit**, choose the delivery, Save. The
  project must exist on the gateway first; for its first release, create it
  empty under **Platform → Projects**.

A runner delivery needs no git credential on the gateway; Sync needs one and a route to the
git host, and reports only to Logs. Setup for both: [docs/AUTOMATION.md](docs/AUTOMATION.md).
Remotes are HTTPS or SSH with TLS checked; private CAs and a production checklist are in
[docs/MODES.md](docs/MODES.md) and [docs/TROUBLESHOOTING.md](docs/TROUBLESHOOTING.md).

To build, copy `gradle.template.properties` to `gradle.properties`, fill in the keystore, and
run `./gradlew build` for the signed `build/GitIntegration-<version>.modl`, or
`./gradlew build -Ptarget2027` for the 2027 file, `build/GitIntegration-<version>-ignition2027.modl`.

## Licence

Beerware (Revision 42) — see [LICENSE.md](LICENSE.md) and `license.html`. The
original notice is retained; this build is modified and distributed by Gaskony.

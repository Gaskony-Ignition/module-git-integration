# Git Integration

Version control for Ignition 8.3 — project resources from the Designer, gateway
configuration from the gateway. A Gaskony build of
[OperaMetrix's Git module](https://github.com/operametrix/ignition-git-module),
under the Beerware licence.

> **Not an Inductive Automation product, and not supported by Inductive Automation.** Independent work, largely built with AI tools and tested for one purpose on a limited subset of gateway versions and platforms. Take the ideas; fork and review it before it goes near production. Feedback is welcome in Issues; improvements are made where possible, but no support is guaranteed. [NOTICE.md](NOTICE.md) says more.

## Why this exists

Two people editing the same gateway is two people overwriting each other, and a
gateway backup is a snapshot, not a history: it cannot tell you what changed
between Tuesday and Friday or who changed it. Ignition has no built-in answer,
so put it in git, as every other trade does.

Upstream covers the Designer half well. This build adds what was missing: seeing at a glance which resources you have not committed, controlling
what the gateway repository versions (so a repo never fills with SQLite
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

The gateway's Versioning page decides what config-as-code covers. The **Settings › Git
ignore** tree shows the whole data directory: a ticked row is versioned, an
unticked one is greyed and says why (its own `.gitignore` line, an inherited rule,
or its parent folder). By default only `config/` is versioned.

![The Git ignore tree on the gateway Versioning page (taken before 4.12.0, when Git ignore was a top tab)](docs/images/excluded-files.png)

New to git? [docs/GETTING-STARTED.md](docs/GETTING-STARTED.md) sets versioning up step by step, and
[docs/EVERYDAY.md](docs/EVERYDAY.md) covers the five everyday jobs: see what changed, commit, get
others' changes, undo, and resolve a conflict.

The Versioning page has five tabs: **Changes**, **History**, **Projects**, **Settings** (Remote,
Credentials, Policy, Runner and Git ignore) and **Logs**, with **Help** at the end. The header shows
how the gateway repository stands against its remote and holds **Configure versioning**, which
starts with a **Set up versioning** checklist (initialise, remote, credential, first push) until
all four are done.

**Changes** lists the uncommitted resources of the repository picked at the top (the gateway
repository or a versioned project). **What changed** shows a resource's change line by line; tick
resources, write a message and **Commit**, amend the last commit, or **Discard** (kept in a backup
for 7 days; **Undo** puts it back). Fetch, Pull, Match remote… and Push sit in its toolbar (Fetch, Pull and Push… for a project's own
repository); Changes and History share it. A Pull
that stops on conflicts shows a **Conflicts** state with the resources and **Resolve conflicts…**.

**History** draws the same repository's commits, with the branches, tags and stashes in a sidebar;
each branch has a **Switch** button. Click a commit for its resources and their diffs; right-click it
to branch, tag, revert, cherry-pick, reset, or (on the gateway repository) **Restore this version…**.
Reset opens on Hard, which keeps what it replaces in a backup; Soft and Mixed are behind
**Advanced**. Every action shows the git command that does the same, typed at the repository's root,
with Copy: a dialog shows it before you confirm, and the line above the graph shows the last one
run. The top of the sidebar charts the last 12 weeks of commits, a bar a day.

![The graph: activity chart, last command, commit graph, commit panel (taken before 4.12.0, when this was the Graph tab)](docs/images/versioning-graph.png)

**File flow**, History's second view, has a row for each resource that differs anywhere,
with its version uncommitted, in the branch and on the remote, and the next step with its command:
Commit, Push, Pull, or Pull then Push. The commit panel's ticks are the staging step.

![File flow: where each changed resource sits, and the next step (taken before 4.12.0)](docs/images/versioning-file-flow.png)

**Ctrl K** (or **Actions (Ctrl K)**) opens a palette of the tab's actions, found by typing. One that
cannot run now says why. Choosing one opens the same dialog as its button.

![The actions palette, with a disabled entry and its reason (taken before 4.12.0)](docs/images/versioning-palette.png)

**Help › Practice** builds Git_Practice, a small Perspective project with a made-up history and
its own origin on the gateway, so Push and Pull need no credential. Five steps (change, commit,
push, get a teammate's change, try their branch) tick themselves off as git shows them done, each
with its command. Make the changes in the Designer; **Start over** rebuilds the project and its
origin.

![Practice: the steps, two done (taken before 4.12.0, when Practice was a top tab)](docs/images/versioning-practice.png)

**Resolve conflicts…** pulls again and leaves the merge open: each resource shows its Base, Ours
and Theirs side by side, with **Take ours**, **Take theirs** and **Edit merged**, then **Finish
merge**; **Abort merge** puts everything back.

![A merge conflict: Base, Ours and Theirs for one file (taken before 4.12.0)](docs/images/versioning-conflicts.png)

The **Projects** tab lists every project on the gateway, unversioned ones
included, and how changes reach each one. **Edit** opens a drawer with
**Repository** and **Delivery** tabs. A project's Push and Pull use the project's credential,
not yours. **Add from repository** clones a branch into a new project on this gateway and
loads it (Separate layout).

![Add project from repository (taken before 4.12.0)](docs/images/versioning-add-project.png)

![The Projects tab: branch, remote, delivery, state (taken before 4.12.0)](docs/images/versioning-projects.png)

![A project's drawer, Delivery tab (taken before 4.12.0)](docs/images/versioning-project-drawer.png)

**Settings › Remote** holds the gateway repository's Repository URL, branch and secret (**Type the
secret**, or **Use a stored secret** from a secret provider), with **Use a different username** and
**Create token on GitHub**.

![Settings › Remote: Use a different username, Create token on GitHub (taken before 4.12.0, when the secret's choices were Embedded and Referenced and the URL field was Repository URI)](docs/images/versioning-remote.png)

**Settings › Credentials** shows, for each of your repository credentials, when its token expires,
what it may touch and which projects it can read or push, asked of the host on save, daily
and on **Check**. A project whose credential has expired, expires within 14 days or cannot
read its remote says so on the Projects tab.

![Settings › Credentials: expiry, scope and reach (taken before 4.12.0)](docs/images/versioning-credentials.png)

**Logs** lists the last 50 commits, pushes, pulls, syncs, switches and releases (newer ones push the
oldest out, and a gateway restart empties it), with the user, including an unattended one that
failed, and why.

![The Logs tab (taken before 4.12.0)](docs/images/versioning-logs.png)

Sync state and Match remote: [docs/SYNC.md](docs/SYNC.md). Match remote lists what it will
discard first. What Reset, Match remote, Sync — replace, Discard or a forced branch delete throws
away is kept 7 days under `refs/gitcfg/backup/`.

![The header before 4.12.0, with Fetch, Delete merged branches, Pull, Match remote and Remote sync; it now holds only the state, Abort merge, Rename local master and Configure versioning](docs/images/versioning-sync.png)

## What it does

**In the Designer** — clone or initialise a project repository, manage remotes
and credentials, commit from a dockable panel with per-resource selection, amend
the last commit, browse history and diffs, switch and clean up branches, and
push or pull. Force push is a force with lease: it refuses when the remote branch
moved since the last fetch. A pull, branch switch, revert or merge abort is refused while the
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
**Settings › Policy** tab sets what the module may do there: push, commits,
branch and layout switches, which deliveries, which remote hosts, and whether a delivery
must be a commit merged on GitHub. Each mode can override it. Each essential action writes
one row to the gateway's audit profile. [docs/MODES.md](docs/MODES.md) has the setup.

![Settings › Policy: the gateway's settings page (taken before 4.12.0, when Policy was a top tab)](docs/images/versioning-policy.png)

This build adds the gateway-side Versioning page, change badges, branches and
delivery on top of upstream 2.1.0 ([CHANGELOG.md](CHANGELOG.md)).

## How to use it

Install the signed `.modl` from the latest release through **Config → Modules →
Install or Upgrade Module**, then restart the gateway.

- **Project versioning:** open a project, click **Configure** in the Designer's
  status bar, and either clone a remote or initialise locally. Commit from the
  **Commit** tab beside the Project Browser.
- **Branches:** the **Branch** button opens local and remote lists; **Clean up…**
  offers every gone or merged branch.

  ![Branch list with gone and merged marks, and Clean up](docs/images/designer-branch-cleanup.png)

- **Gateway config:** **Platform → System → Versioning → Initialize versioning**, then follow the
  **Set up versioning** checklist ([docs/GETTING-STARTED.md](docs/GETTING-STARTED.md)). Adjust what
  is covered under **Settings › Git ignore**.
- **Delivery:** **Versioning → Projects → Edit**, choose the delivery, Save. The
  project must exist on the gateway first; for its first release, create it
  empty under **Platform → Projects**.

A runner delivery needs no git credential on the gateway; Sync needs one and a route to the
git host, and reports only to Logs. Setup for both: [docs/AUTOMATION.md](docs/AUTOMATION.md).
Remotes are HTTPS or SSH with TLS checked; private CAs and a production checklist are in
[docs/MODES.md](docs/MODES.md) and [docs/TROUBLESHOOTING.md](docs/TROUBLESHOOTING.md).

To build, copy `gradle.template.properties` to `gradle.properties`, fill in the keystore, and
run `./gradlew build` for the signed `build/GitIntegration-<version>.modl`. `./gradlew build
-Punsigned` builds `GitIntegration-<version>.unsigned.modl` with no keystore, for a test gateway
(`test/regression/docker.sh`, [docs/TESTING.md](docs/TESTING.md)).

## Licence

Beerware (Revision 42) — see [LICENSE.md](LICENSE.md) and `license.html`. The
original notice is retained; this build is modified and distributed by Gaskony.

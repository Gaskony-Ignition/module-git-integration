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
so put it in git, as other trades do.

Upstream covers the Designer half well. This build adds what was missing: seeing at a glance
which resources you have not committed, controlling what the gateway repository versions (so a
repo never fills with SQLite databases and log files), and answering from the gateway which
projects are in git at all. A release or a branch can also come down onto the gateway on a
schedule, or the moment it is published, without anyone opening a Designer.

For sites where git is new, it also teaches: every action shows the git command behind it, a
File flow view shows where each change sits, and a practice project lets someone try commit,
push and pull without risk.

## What it looks like

Uncommitted work is marked in the Project Browser: green is new, amber changed, and a folder
carries the state of what is inside it.

![Change badges in the Designer's Project Browser](docs/images/project-browser-badges.png)

The gateway's **Platform → System → Versioning** page has five tabs: **Changes**, **History**,
**Projects**, **Settings** (Remote, Credentials, Policy, Runner, Git ignore) and **Logs**, with
**Help** at the end. The header shows how the gateway repository stands against its remote and
holds **Configure versioning**, which starts with a **Set up versioning** checklist (initialize,
remote, credential, first push) until all four are done. Changes shows the checklist as one line:
how many steps are done, the next one and its link, with **All four steps** for the rest.

![The header and the Changes toolbar: Fetch, Pull, Match remote… and Push](docs/images/versioning-sync.png)

**Changes** lists the uncommitted resources of the repository picked at its top (the gateway
repository or a versioned project). **What changed** shows a resource's change line by line; tick
resources, write a message and **Commit**, amend the last commit, or **Discard** (kept in a backup
for 7 days; **Undo** puts it back). The list scrolls inside the commit panel, so the message and
Commit stay on screen however many resources changed. Fetch, Pull, Match remote… and Push are on
its toolbar.

![Changes: an uncommitted resource's change, line by line, in the commit panel above the message and Commit](docs/images/versioning-changes.png)

**History** draws the same repository's commits, with branches, tags and stashes in a sidebar;
each branch has a **Switch** button. Click a commit for its resources and diffs; right-click it to
branch, tag, revert, cherry-pick, reset, or (on the gateway repository) **Restore this version…**.
Reset opens on Hard, which keeps what it replaces in a backup; Soft and Mixed are behind
**Advanced**. Every action shows the git command that does the same, with Copy, and the line above
the graph shows the last one run. The sidebar charts the last 12 weeks of commits, a bar a day.

![History: the commit graph, branches and tags](docs/images/versioning-graph.png)

**File flow**, History's second view, has a row for each resource that differs anywhere: its
version uncommitted, in the branch and on the remote, and the next step with its command.

![File flow: where each changed resource sits, and the next step](docs/images/versioning-file-flow.png)

**Ctrl K** opens a palette of actions; one that cannot run says why.

![The actions palette, with a disabled entry and its reason](docs/images/versioning-palette.png)

A Pull that stops on conflicts shows a **Conflicts** state. **Resolve conflicts…** leaves the merge
open: each resource shows Base, Ours and Theirs side by side, with **Take ours**, **Take theirs**
and **Edit merged**, then **Finish merge**; **Abort merge** puts everything back.

![A merge conflict: Base, Ours and Theirs for one view](docs/images/versioning-conflicts.png)

**Help** holds the five everyday jobs, each opening the tab that does it, and **Practice**, which
builds Git_Practice: a small project with a made-up history and its own origin on the gateway, so
Push and Pull need no credential. Its steps tick themselves off as git shows them done.

![Help › Practice: the steps, the first three done](docs/images/versioning-practice.png)

**Projects** lists every project on the gateway, versioned or not, and how changes reach each.
**Edit** opens its drawer; **Add from repository** clones a branch into a new project.

![The Projects tab: branch, remote, delivery, state](docs/images/versioning-projects.png)

![A project's drawer, Delivery tab](docs/images/versioning-project-drawer.png)

![Add project from repository](docs/images/versioning-add-project.png)

**Settings › Remote** holds the gateway repository's Repository URL, branch and secret (**Type the
secret**, or **Use a stored secret** from a secret provider), with **Use a different username**
and **Create token on GitHub**.

![Settings › Remote](docs/images/versioning-remote.png)

**Settings › Credentials** shows when each credential's token expires, what it may touch and
which projects it can read or push, asked of the host on save, daily and on **Check**.

![Settings › Credentials: each credential and what it reaches](docs/images/versioning-credentials.png)

**Settings › Git ignore** shows the whole data directory: a ticked row is versioned, an unticked
one is greyed and says why (its own `.gitignore` line, an inherited rule, or its parent folder).
By default only `config/` is versioned.

![Settings › Git ignore: the data directory, what is versioned and why not](docs/images/excluded-files.png)

**Logs** lists the last 50 commits, pushes, pulls, syncs, switches and releases, with who, and
why one failed.

![The Logs tab](docs/images/versioning-logs.png)

## What it does

**In the Designer** — clone or initialise a project repository, manage remotes and credentials,
commit from a dockable panel with per-resource selection, amend the last commit, browse history
and diffs, switch and clean up branches, and push or pull. Force push is a force with lease: it
refuses when the remote branch moved since the last fetch. A pull, branch switch, revert or merge
abort is refused while the Designer has unsaved edits, listing them. In the Combined layout a
Designer's branch switch, pull or merge also needs the gateway's config write permission.

**On the gateway** — versions the data directory as code, commits automatically when a config
resource changes, shows history and per-commit diffs, restores a previous version, and pushes to
a remote. **Git ignore** edits `.gitignore` directly (unticking a tracked path also untracks it),
keeping its own lines between `# >>> Git Integration` markers. **Join remote history** links this
gateway to a branch another gateway started, and lists the files its commit would delete.

**Nothing is thrown away unseen** — Match remote lists what it will discard first. What Reset,
Match remote, Sync — replace, Discard or a forced branch delete throws away is kept 7 days under
`refs/gitcfg/backup/`. Sync state and Match remote: [docs/SYNC.md](docs/SYNC.md).

**Repository layout** — one repository per project (default), or the whole gateway as one
repository, switched under **Configure versioning → Layout**. [docs/LAYOUT.md](docs/LAYOUT.md) has
the differences and what a switch does.

**Delivery** — each project has one, chosen on the Projects tab: Off (default), Runner — release,
Runner — repo updates, Sync — pull or Sync — replace. It only brings changes in; nothing is
pushed. What each does: [docs/AUTOMATION.md](docs/AUTOMATION.md).

**Deployment modes** — on a gateway running in a mode (Dev, Prod), **Settings › Policy** sets what
the module may do there: push, commits, branch and layout switches, which deliveries, which remote
hosts, and whether a delivery must be a commit merged on GitHub. Each mode can override it. Each
essential action writes one row to the gateway's audit profile. [docs/MODES.md](docs/MODES.md) has
the setup.

![Settings › Policy, with a setting's help open](docs/images/versioning-policy.png)

## How to use it

Install the signed `.modl` from the latest release in **Config → Modules → Install or
Upgrade Module**, then restart the gateway. Pick the file for your
gateway: `GitIntegration-<version>.modl` is for Ignition 8.3,
`GitIntegration-<version>-ignition2027.modl` for Ignition 2027 (same code). Ignition 2027 is a
beta (pre-release) from Inductive Automation: the 2027 file is tested on 2027.2.0-beta4 only, its
Designer side has not been run on 2027, and it may need rebuilding for the final 2027 release. A
gateway refuses the other version's file: the module does not start and the gateway log says it
requires the other version.

- **Project versioning:** open a project, click **Configure** in the Designer's status bar, and
  either clone a remote or initialise locally. Commit from the **Commit** tab beside the Project
  Browser, which also has labelled **Pull**, **Push** and **Fetch** buttons.
- **Branches:** the **Branch** button opens local and remote lists; **Clean up…** offers every gone
  or merged branch.

  ![Branch list with gone and merged marks, and Clean up](docs/images/designer-branch-cleanup.png)

- **Gateway config:** **Platform → System → Versioning → Initialize versioning**, then follow the
  **Set up versioning** checklist. New to git? [docs/GETTING-STARTED.md](docs/GETTING-STARTED.md)
  goes step by step, and [docs/EVERYDAY.md](docs/EVERYDAY.md) covers the five everyday jobs.
- **Delivery:** **Versioning → Projects → Edit**, choose the delivery, Save. The project must
  exist on the gateway first; for its first release, create it empty under **Platform → Projects**.

A runner delivery needs no git credential on the gateway; Sync needs one and a route to the git
host ([docs/AUTOMATION.md](docs/AUTOMATION.md)). Remotes are HTTPS or SSH with TLS checked;
private CAs and a production checklist are in
[docs/MODES.md](docs/MODES.md) and [docs/TROUBLESHOOTING.md](docs/TROUBLESHOOTING.md).

To build, copy `gradle.template.properties` to `gradle.properties`, fill in the keystore, and run
`./gradlew build` for the signed `build/GitIntegration-<version>.modl`, or `./gradlew build
-Ptarget2027` for the 2027 file, `build/GitIntegration-<version>-ignition2027.modl`. `-Punsigned`
builds an unsigned one for a test gateway (`test/regression/docker.sh`,
[docs/TESTING.md](docs/TESTING.md)). `test/regression/shots.sh` retakes the Versioning page's
pictures.

## Licence

Beerware (Revision 42) — see [LICENSE.md](LICENSE.md) and `license.html`. The
original notice is retained; this build is modified and distributed by Gaskony.

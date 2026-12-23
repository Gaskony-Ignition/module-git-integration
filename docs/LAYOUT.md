# Repository layout and branches

Some teams want each project in its own repository; others want the whole
gateway — config and every project — as one repository they can read, review
and branch as a unit. A gateway setting picks one, and an admin can switch
either way at any time.

| | Separate (default) | Combined |
| --- | --- | --- |
| Repositories | One per project at `projects/<name>`, plus the gateway repository at the data directory | One at the data directory, holding `config/` and `projects/` |
| Designer commit, diff, history, revert, badges | That project's repository | Limited to `projects/<name>/`; a commit never takes config or another project with it |
| Branches, switch, pull, push, fetch | Per project | Gateway-wide: switching branch switches config and every project, then reloads them |
| Remote and credential | Per project, in the Designer's Remotes popup | One, set under Settings › Remote; the Designer shows it read-only |
| Delivery | Per project on the Projects tab | Pulls set once in Configure versioning › Delivery (Sync — pull, Sync — replace, Runner — repo updates); a project keeps Off or Runner — release |

**Branches.** One gateway has one checked-out branch per project (Combined: one for
everything), shared by everyone editing it, so the gateway page shows it. The
Projects tab has a Branch column with ↑/↓ against the upstream. The Versioning
page's **History** tab picks a repository at the top (Gateway repository or any
versioned project; **Changes** shares the pick) and draws its commit graph, with a sidebar of local branches
(gone, merged, ahead and behind marked), remote branches, tags and stashes. With
no remote set, the view says so and links to where it is set. In Combined a
project's view shows the gateway repository and dims commits that leave that
project. The search box dims every commit that does not match, by message,
author, SHA or resource (a path, in Combined within the project). Clicking a
commit opens its message, author, date and SHA (**Copy SHA**) and the resources
it changed, each with its old and new content. A branch's **Switch** button in the
sidebar (or a double-click on the branch) switches to it after a confirm (**Fetch**,
in the toolbar of Changes and History, brings in every remote branch, so one made on
the remote is listed; a remote-only one gets a tracking branch); it is refused, with the files, while there is uncommitted work
or while a sync or delivery follows another branch.

The **Changes** tab shows the picked repository's **commit panel** (History shows it too beside the
graph, or, with a commit open, an **N uncommitted — Commit…** button that brings it back). It lists
each changed resource (its folder) or file, with what Ignition only reformatted left out, and a
**What changed** button that shows the uncommitted change line by line; tick the
ones to commit, write a message, **Commit**. Only the ticked ones go in, whole (no part of a file),
authored by you. **Amend the last commit** fills in its message and adds the ticked ones to it; it is
off once that commit is on a remote branch. In Combined a project's panel lists and commits only that
project's files. Right-click a commit for **Revert…** (a new commit undoing it) and **Cherry-pick onto
<branch>…**; both are refused while anything is uncommitted and for a merge commit, and a conflict is
undone, leaving the files and HEAD as they were. The Git policy's **Commits** setting turns all of
these off.

The gateway repository's History also has **Open pull request** for a pushed branch: it opens the host's
new pull request page with the title and description prefilled from the branch's commits (GitHub, GitLab,
Bitbucket Cloud; a GitHub Enterprise host must be listed in the policy). The page needs no token; nothing is
created until you confirm on the host.

The gateway repository's History also has **Merge this branch in**, which merges a
chosen remote branch (the remote's default one pre-selected) into the checked-out branch, for a
pull request whose base has moved on; **Delete** in the sidebar on any branch that is not the current one or
protected (unmerged or unpushed work is refused, then offered as Delete anyway).
**Delete merged branches** (Settings › Policy, Branches and commits; this gateway's own setting, saved
the moment it is ticked, on unless you turn it off) makes Fetch remove a local branch only when the
remote no longer has it and its tip is already in the remote's default branch; a branch whose remote
copy is gone but which has unmerged work is marked **remote deleted** and kept. **merged** means the
tip is already in the remote's default branch; a squash or rebase merge shows only with pull request
status set up, under **Pull request status** on Settings › Credentials (API base URL and an HTTPS
credential with read-only Pull requests and Commit statuses/Checks on that one repository; optional,
and Fetch, Pull and Push never use it). `ssh.github.com` (SSH over port 443) counts as github.com.

![History on a project: commit graph, branches, tags and stashes, and the commit panel (taken before 4.12.0, when this was the Graph tab)](images/versioning-graph.png)

![Right-click on a commit: branch, tag, revert, cherry-pick, reset, copy SHA (taken before 4.12.0; the gateway repository's menu now also has Restore this version…)](images/versioning-graph-menu.png)

In Combined, a Designer branch switch moves config and every
project, so it is refused, naming the files, while anything in the repository is
uncommitted — config, another project, or this one (its changes cannot be put
aside per branch, as they are in Separate). Files Ignition only reformatted do
not count. A Designer pull, branch switch, revert or merge abort is refused while that
Designer has unsaved edits, including one still open in an editor tab, listing
them: save first, then try again.

A Designer pull that stops on a conflict leaves the merge open for the Designer's conflict
dialog; on the page, a Pull that would conflict changes nothing and Changes shows **Conflicts: Pull
stopped**, where **Resolve conflicts…** pulls again and leaves the merge open to resolve there. While it is open the gateway makes no config commits (the auto-commit
retries every 30 seconds), and page pulls, branch switches, restores, the layout
switch and Join remote history are refused. A Designer that pulls or switches branch
while one is open offers the conflict dialog again; the Versioning header shows
**Merge in progress** with **Abort merge…**, which puts back only the files the
merge changed.

**Any Designer user moves the whole gateway in Combined.** Pull, branch switch, push and
force push from a Designer act on the gateway repository with the gateway's
credential, for config and every project. On a gateway where that matters, turn
off **Create, switch and delete branches** and **Force push** (and Push, if
Designers should not push) in a Prod policy override ([MODES.md](MODES.md)).

In Combined, a revert from the Designer is refused when the commit also changed
files outside that project, rather than undoing config or another project's
work from a window that cannot show it. Config's auto-commit and **Restore**
leave `projects/` alone. A runner release and a deleted project are each
committed for that project's folder only. An open Designer follows a layout or
branch switch within ten seconds, without reopening.

![Configure versioning, Layout tab (taken before 4.12.0; the drawer now opens with the Set up versioning checklist until setup is done)](images/versioning-layout.png)

To switch: **Versioning → Configure versioning → Layout**. It is
refused, with nothing changed, while any project has uncommitted work.

- **Separate → Combined** moves each project's `.git` to
  `var/git-archive/<name>-<time>.git` (kept, so its history and remotes can come
  back), adds `projects/` to the gateway repository's `.gitignore` rules, and
  commits every project in one commit. History is not merged in. The config
  rules (`db/`, `logs`, `*.log`…) are scoped to `config/` so they never drop a
  project's files, and rules you add under `projects/` under Settings › Git ignore
  apply. Each project's `global-props/data.bin` (per-gateway project properties)
  is left out by an ordinary line: tick it under Settings › Git ignore to share it.
  A Combined repository from before 4.4.0 has its rules updated this way once
  at start-up, in one commit.
- **Combined → Separate** gives each project its own repository again — its
  archived one if you tick *Restore each project's earlier history* and one
  exists, with one commit for what changed meanwhile; otherwise a new repository
  with one commit of its current files — and takes `projects/` back out of the
  gateway repository. It is refused, naming the folder, when a project folder
  is a link or mount leading outside the data directory, or sits inside another
  git work tree: a new `.git` there would land in someone else's checkout. A
  `projects/<name>/.git` left from before blocks the switch until you tick
  *Archive leftover .git folders*, which moves it to `var/git-archive`.

Per-project credentials and deliveries are kept while Combined. A project's
remotes live in its own `.git`, so they come back only with *Restore each
project's earlier history*; without it the new repository has no remote, and the
switch warns when a Sync delivery is still on for such a project (it would fail on
every interval until a remote is added in the Designer or the delivery is set to
Off). The archive also keeps what was only in the old repository: its stashes
(per-branch uncommitted work) and commits never pushed. The gateway's Pull and
Runner deliveries stop while Separate.

## Using an existing repository

The module does not remap folders: the gateway repository has `config/` at the
top and, in Combined, `projects/<name>/`. A repository laid out another way —
say `gateway/config/` and `project/` — is refused before anything is pushed to
it or pulled from it, as is a branch whose history is unrelated to the
gateway's. Restructure it once, on your side:

```text
git mv gateway/config config
git mv project projects/<ProjectName>
git commit -m "Gateway repository layout"
git push
```

Then bring the two histories together once. Every gateway's repository starts
with its own first commit, so a remote branch another gateway created shares no
history with this one: after **Fetch**, the page offers **Join remote history**.
It moves this gateway's branch onto the remote's latest commit, keeping every file
on the gateway as it is, and commits the differences as one commit ("This
gateway's config on top of origin/main"). Push and Pull work from then on. It
is refused when the remote's layout does not match, and needs the policy's
branch changes. The commit drops what this gateway does not version from the
branch too (another gateway's `ignition.conf` or `users.json`, say), never
replacing it with this gateway's copy; the confirmation lists those files in two
groups, files not on this gateway and files here but not versioned. This
gateway's earlier commits leave the branch and the History tab, and are kept at
`refs/git-module/before-join` (`git log refs/git-module/before-join`).

When the remote's URL changes, the old repository's remote-tracking branches are
dropped, so nothing is compared with a repository the gateway no longer points
at until the next Fetch.

**Fetch**, **Pull** and **Push** sit in the toolbar of Changes and History: Fetch updates how far
the remote is ahead, Pull merges it in (fast-forward or merge), refused with the file list while
anything is uncommitted and when the policy does not allow Sync — pull.

**Delete versioning** keeps the saved remote and its credential unless you tick
*Also remove the saved remote*, so initialising again reconnects (Update from
remote, or a new repository and Join remote history).

New repositories start on the configured remote branch (default `main`). One
made before 4.2.0 may sit on a lone `master` while the remote's branch is `main`;
the Versioning page renames it to `main` the first time it shows that repository
(gateway or project) — same commits, upstream kept — and says so on the Logs tab.
When the policy turns branch changes off, or the rename failed, it offers **Rename
local master to main** instead, and a delivery that follows `master` by name keeps it.
A failed rename says why: most often another git operation holds the branch, or one
that stopped left a `.lock` file in `.git` (`refs/heads/master.lock`,
`refs/heads/main.lock` or `HEAD.lock`) to delete before trying again.

## Designer branch list

The **Branch** button opens local and remote lists. A fetch drops remote
branches that were deleted on the remote, and the local list marks a branch
`[gone]` (its remote branch was deleted), `[merged]` (already in the current
branch's upstream, else HEAD) or `↑3` (three commits on no remote). Delete refuses
the checked-out branch and the branch a scheduled sync follows. A branch with
unmerged or unpushed commits asks again, with the commit count, before **Delete
anyway**. **Clean up…** fetches, then offers every gone or merged branch, ticked.

**Pull** fetches with prune first. If the checked-out branch's remote branch was
deleted — usually because it was merged — it says so and offers **Switch to main
and pull** (the remote's default branch, else the configured one, else main or
master), then offers to delete the local branch if it is merged, or says how many
commits it would lose. The sync timer and the runner only log a warning.

![Branch list with gone and merged marks, and Clean up](images/designer-branch-cleanup.png)

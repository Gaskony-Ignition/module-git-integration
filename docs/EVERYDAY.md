# Five everyday jobs

For someone who does not know git. Each job is done on the gateway's **Versioning** page
(Platform → System → Versioning) or in the Designer. The same list, shorter, is on the page under
**Help › Five everyday jobs**; **Help › Practice** lets you try them on a practice project first.

New words (repository, commit, remote, push, pull, branch, conflict) are explained at the top of
[GETTING-STARTED.md](GETTING-STARTED.md).

**Which repository?** At the top of **Changes** and **History**, **Repository** picks what you
are looking at: the **Gateway repository** (the gateway's own settings) or one versioned project.
Both tabs show the same pick.

## 1. See what changed

**On the page**

1. Open **Changes** and pick the repository.
2. Under *Uncommitted changes* is every resource changed since the last commit, marked
   added, modified or deleted.
3. Press **What changed** beside a resource to see the change line by line. **Hide** closes it.

When nothing is waiting, the tab says *Nothing to commit* and points to **History**, where
earlier changes are: click a commit to see its resources and what changed in each.

The gateway's own settings are committed by themselves a few seconds after each change, so on
the gateway repository a change often shows in History rather than Changes.

**In the Designer**

Changed resources are marked in the Project Browser: green is new, amber is changed, and a
folder shows red when something under it was deleted. The **Commit** tab beside the Project
Browser lists them; double-click one (or right-click › View Diff) to see its change.

## 2. Commit

A commit records your change with a message, so others can see what changed and why.

**On the page**

1. On **Changes**, tick the resources to commit (or **All**).
2. Write in **Commit message** what you did and why.
3. Press **Commit**. Only the ticked resources go in, and the commit is made in your name.

The list scrolls inside the commit panel, so the message and Commit stay on screen however many
resources changed.

**Amend the last commit** adds the ticked resources to the last commit and lets you change its
message. It is off once that commit has been pushed, because others may already have it.

While you have something ticked or typed on the gateway repository, the gateway waits with its
own automatic commit, so your commit gets your message.

**In the Designer**

On the **Commit** tab, tick the resources, write the message and press **Commit**. **Amend last
commit** works as above.

**When it goes wrong**

- *Commit* is greyed out: write a message and tick at least one resource.
- The button says it is off in a deployment mode (for example *off in Prod*): the Git policy
  does not allow commits on this gateway (docs/MODES.md). Make the change on a gateway where
  commits are allowed.

## 3. Get others' changes, and send yours

**Pull** brings in what others pushed. **Push** sends your commits to the remote so others get
them.

**On the page**

The toolbar at the top of **Changes** (and **History**) has the buttons:

- for the gateway repository: **Fetch**, **Pull**, **Match remote…** and **Push**;
- for a project's own repository: **Fetch**, **Pull** and **Push…**.

**Fetch** only looks: it updates **↑** (your commits not on the remote yet) and **↓** (commits on
the remote you do not have yet) and changes no files. **Pull** brings the ↓ commits in; on the gateway
repository it shows the count, *Pull (3)*, when there are some. **Push** shows what it will send and asks first; it
never overwrites the remote.

The page header shows the same ↑ and ↓ for the gateway repository, and how many changes are
waiting to be committed.

**In the Designer**

Use the **Pull** and **Push** buttons on the Designer's **Commit** tab (**Fetch** is beside them).
After a Pull the Designer reloads the project, so the
pulled changes show. A Designer pull is refused while it has unsaved edits, and lists them: save
them, then pull again.

**When it goes wrong**

- **Pull is refused because something is uncommitted.** The message lists the files, for example
  *local changes present (2 uncommitted: …); not pulling*, or for a project *Not pulled: … has 2
  uncommitted change(s) … Commit or discard them in the Designer first.* Commit them (job 2) or
  throw them away (job 4), then Pull again.
- **Push is refused because the remote has commits you do not have.** The Push dialog warns
  first (*the push will be refused: Pull first*), and the refusal says *Push rejected: … has
  commits …*. Press **Pull**, then **Push** again. In the Designer the refusal may offer to force
  push, which overwrites the remote and deletes other people's commits from it: say no, Pull, then
  Push. A force push is a force with lease: it refuses when the remote branch moved since the last
  fetch.
- **A Designer pull, branch switch, revert or merge abort is refused while that Designer has
  unsaved edits**, listing them: save them, then try again. In the Combined layout a Designer's
  branch switch, pull or merge also needs the gateway's config write permission
  ([MODES.md](MODES.md)).
- **The branch is protected.** Some hosts (GitHub, for example) protect a branch such as `main`, so
  changes only reach it through a pull request. The gateway finds this out by itself. On a
  protected branch it does not commit its own changes (the header shows them as *pending (held:
  protected branch)*), Pull only fast-forwards (adds the remote's commits when you have none of
  your own), and the host may refuse your Push. To get your change in: in **History**, create a
  branch (right-click the latest commit › **Create branch here…**, tick **Switch to it after
  creating**), Push it, then (on the gateway repository) press **Open pull request** in History, which opens
  the host's pull request page filled in. If Pull says it only fast-forwards and
  your branch has commits the remote does not, **Match remote…** makes your branch the same as the
  remote's: it lists what it would throw away, asks first, and keeps that in a backup for 7 days.
- **Pull is refused by the Git policy.** On a gateway whose policy does not allow Sync — pull,
  the page's Pull is off and says why (docs/MODES.md).

## 4. Undo

**On the page**

- **Throw away an uncommitted change**: on **Changes**, tick the resources and press
  **Discard…**. They go back to how they were in the last commit, for everyone using this gateway.
  What is thrown away is kept in a backup for 7 days.
- **Undo the last action**: the **Undo …** button (Changes and History; it names the action, for
  example *Undo discard…*) undoes the last thing this page did to the repository (a commit, a
  discard, a reset, a revert, a stash and so on), as long as nothing has changed since. It says what it will do before it does it.
- **Go back to an older version of the gateway's settings**: on **History**, with the gateway
  repository picked, right-click the commit › **Restore this version…**. The gateway's settings
  become exactly what they were in that commit and are applied without a restart; uncommitted
  setting changes are thrown away. This is recorded as a new commit, so the history after it is
  kept.
- **Undo one commit, keeping the later ones**: right-click it › **Revert…**. A new commit undoes
  it.
- **Move the branch back to an older commit**: right-click it › **Reset <branch> to here…** (for example *Reset main to here…*). The dialog
  opens on **Hard**: the files become that commit's, and what they were is kept in a backup for 7
  days. It lists the commits that leave the branch and the files that change before you confirm.
  **Advanced: keep the changes (Soft, Mixed)** is for people who know git. A reset never drops
  commits already on the remote.

**In the Designer**

On the **Commit** tab, right-click a resource › **Discard Changes**. The changes are kept in a
backup for 7 days, and the message that follows offers **Undo**, which puts them back. In the
**History** tab, right-click a commit to revert it.

**When it goes wrong**

- **Undo is greyed out**: hover it for the reason. Usually something changed after the action,
  or the backup has expired.
- Reset, Discard and Undo are off when the Git policy turns off *Reset and undo* (docs/MODES.md).

## 5. Resolve a conflict

A conflict happens when the same resource was changed here and on the remote, differently.
Nothing is lost: git stops and asks which to keep.

**On the page**

1. Press **Pull**. If it would conflict, nothing changes, and **Changes** shows
   **Conflicts: Pull stopped** with the resources in conflict.
2. Press **Resolve conflicts…**, then confirm. It pulls again and leaves the merge open.
   (**Not now** closes the notice and changes nothing.)
3. The commit panel becomes a **Conflicts** list. Click a resource: it shows the three versions
   side by side, *Base* (before either change), *Ours* (this gateway's) and *Theirs* (the
   remote's).
4. Press **Take ours** to keep this gateway's version, **Take theirs** to keep the remote's, or
   **Edit merged…** to write the result yourself. Then **Back** to the list.
5. When every resource is done, press **Finish merge**. The gateway commits the result and loads
   it. Then **Push**, so the remote has it too.

**Abort merge…** (in the list, and in the page header while a merge is open) puts every file back
as it was before the pull. While a merge is open on the gateway repository, the gateway makes no
automatic commits.

**In the Designer**

When a Designer Pull stops on a conflict, the Designer's conflict dialog lists the files. For
each, keep one side (**Take ours** or **Take theirs**); then **Finish merge**, or **Abort
merge** to put everything back.

**When it goes wrong**

- **Resolve conflicts… is greyed out**: the Git policy does not allow commits on this gateway,
  and finishing a merge is a commit.
- **The page says *Merge in progress*** in the header: a merge was left open (by this page or a
  Designer). Finish it as above, or press **Abort merge…**.

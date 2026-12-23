# Sync state and generated files

The page header says where the gateway repository stands against its remote: **↑** commits to push,
**↓** commits to pull, and how many changes are waiting to be committed ("2 pending,
committing in 110 s"). The wait is the policy's **Auto-commit after** setting. Hover the
numbers for what each means. The header also shows **Merge in progress** with **Abort merge…**
while a merge is open, **Rename local master to main** when that is offered, and **Configure
versioning**. Since 4.12.0 it holds no Fetch, Pull or Push buttons.

![The header before 4.12.0, when it also held Fetch, Delete merged branches, Pull, Match remote and Remote sync (taken before 4.12.0)](images/versioning-sync.png)

The toolbar of **Changes** and **History** has **Fetch**, **Pull**, **Match remote…** and **Push**
for the gateway repository, and **Fetch**, **Pull** and **Push…** for a project's own repository.
**Push** commits what is still waiting, says what it will push, and never force-pushes.
It sends the tags on the pushed commits that the remote does not have; a tag the remote already has
at another commit stops the push, and is never overwritten. When the remote has commits this
gateway does not, the push is refused: Pull first.
**Match remote** is for a gateway that has fallen ahead of a protected `main` and can no longer
push: it lists the commits and uncommitted changes it would discard, asks, and resets the
checked-out branch to the remote. It never pushes. The old branch tip and the uncommitted files are kept
under `refs/gitcfg/backup/<time>-match-remote` for 7 days, as Reset keeps them. Each list shown has
its own id and is confirmed once, by the user and tab that opened it, within 10 minutes; confirming
is refused if the uncommitted files or the remote's tip are not the ones listed, and a refused list
is gone: open it again to see the new list. The policy's Reset and undo turns it off.

![Match remote lists what it discards (taken before 4.11.1, so in 4.11 layout: the dialog now also names up to three uncommitted files, counts the rest, and says what is kept in a backup)](images/versioning-match-remote.png)

![Push says what it pushes (taken before 4.12.0, when the button was Remote sync)](images/versioning-remote-sync-confirm.png)

The gateway does not auto-commit onto a branch the host protects (it asks GitHub, and remembers a
branch that refused a push): its changes wait, and carry to whichever branch you switch to. Under
Settings › Policy, **Branches and commits** sets whether Pull only fast-forwards, the auto-commit
delay, and **Delete merged branches** (saved at once). Branches that exist only on the remote
are listed under Remote branches on the History tab; its **Switch** button (or a double-click)
switches to it.

![Fast-forward-only Pull and the auto-commit delay (taken before 4.12.0)](images/versioning-policy-branches.png)

Files the gateway writes after an action, such as a tag provider's tag groups, are folded into
that action's commit while it is unpushed. After a branch switch the module waits for the gateway
to go quiet before it commits, so the files the switch regenerates are not taken for work. A change a person made to a resource that Git ignore keeps out of the
repository is listed at the top of the page, so it is not lost unseen.

![Changes Git ignore hides (taken before 4.12.0)](images/versioning-ignored-changes.png)


Protection is looked up, not configured. When the host cannot be asked (no token, no access, offline) a
branch counts as unprotected for a minute before it is asked again, so an auto-commit can still land on a
protected branch then. A push the host refuses for protection is remembered on this gateway for seven days.

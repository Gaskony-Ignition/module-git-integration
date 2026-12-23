# Sync state and generated files

The header says where the gateway stands against its remote: **↑** commits to push,
**↓** commits to pull, and how many changes are waiting to be committed ("2 pending,
committing in 110 s"). The wait is the policy's **Auto-commit after** setting. Hover the
numbers for what each means.

![The header: ahead, behind, pending changes, Match remote and Remote sync](images/versioning-sync.png)

**Remote sync** commits what is still waiting, says what it will push, and never force-pushes.
It sends the tags on the pushed commits that the remote does not have; a tag the remote already has
at another commit stops the push, and is never overwritten. The Graph tab's toolbar has the same
Fetch, Pull, Match remote and Remote sync for the gateway repository, and Fetch, Pull and Push for a
project's own repository.
**Match remote** is for a gateway that has fallen ahead of a protected `main` and can no longer
push: it lists the commits and uncommitted changes it would discard, asks, and resets the
checked-out branch to the remote. It never pushes. The old branch tip and the uncommitted files are kept
under `refs/gitcfg/backup/<time>-match-remote` for 7 days, as Reset keeps them. Each list shown has
its own id and is confirmed once, by the user and tab that opened it, within 10 minutes; confirming
is refused if the uncommitted files or the remote's tip are not the ones listed, and a refused list
is gone: open it again to see the new list. The policy's Reset and undo turns it off.

![Match remote lists what it discards (taken before 4.11.1: the dialog now also names up to three uncommitted files, counts the rest, and says what is kept in a backup)](images/versioning-match-remote.png)

![Remote sync says what it pushes](images/versioning-remote-sync-confirm.png)

The gateway does not auto-commit onto a branch the host protects (it asks GitHub, and remembers a
branch that refused a push): its changes wait, and carry to whichever branch you switch to. On the
Policy tab, **Branches and commits** sets whether Pull only fast-forwards and the auto-commit delay. Branches that exist only on the remote
are listed under Remote branches on the Graph tab; double-click one to check it out.

![Fast-forward-only Pull and the auto-commit delay](images/versioning-policy-branches.png)

Files the gateway writes after an action, such as a tag provider's tag groups, are folded into
that action's commit while it is unpushed. After a branch switch the module waits for the gateway
to go quiet before it commits, so the files the switch regenerates are not taken for work. A change a person made to a resource that Git ignore keeps out of the
repository is listed at the top of the page, so it is not lost unseen.

![Changes Git ignore hides](images/versioning-ignored-changes.png)


Protection is looked up, not configured. When the host cannot be asked (no token, no access, offline) a
branch counts as unprotected for a minute before it is asked again, so an auto-commit can still land on a
protected branch then. A push the host refuses for protection is remembered on this gateway for seven days.

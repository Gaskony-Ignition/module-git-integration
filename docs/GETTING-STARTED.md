# Getting started

This page sets up versioning on a gateway from nothing, then puts a project under
version control. It assumes the module is installed (README, "How to use it").
Everything on the gateway side is on **Platform → System → Versioning**.

## The words you will meet

- **Repository** — a folder whose history git keeps. The gateway has one for its
  own settings (**the gateway repository**, in the data directory); each project
  can have one too.
- **Commit** — one saved step in that history: what changed, who changed it, when,
  and a message saying why.
- **Remote** — a copy of the repository on a server (GitHub, GitLab or a server of
  your own) that other people and gateways share.
- **Push** — send your commits to the remote.
- **Pull** — bring the remote's new commits into your copy.
- **Branch** — a separate line of history. Most sites work on `main`; a branch lets
  someone try a change without touching `main`.
- **Conflict** — the same thing was changed in two places, differently, and git
  cannot choose. A person picks which one to keep.

## Set up versioning: the checklist

The **Changes** tab starts with a one-line **Set up versioning** checklist: how many of its four
steps are done, the next step and a link to where it is done. **All four steps** opens the whole
list over the page. The **Configure versioning** drawer (top right of the page) shows the four
steps in full. Each step ticks itself off when the gateway reports it done, and the checklist goes
away when all four are done. Before initialising, it shows on Changes above the **Initialize
versioning** button. Do the steps in order.

### 1. Initialize versioning

Open **Versioning**. The page says *Config versioning is not initialized*. Press **Initialize
versioning**. The gateway creates the gateway repository in its data directory and commits its
configuration as it is now: that is the first commit.

**Settings › Git ignore** decides which files are versioned. By default only `config/` is.

If the page instead offers **Update from remote**, a remote is already saved (for example after a
gateway backup was restored, which does not bring back the history). Update from remote
reconnects to it and brings the configuration to its latest commit. **Initialize versioning**
starts a fresh history from what is on disk.

The step ticks off once the repository exists.

### 2. Set the remote

The remote is where the gateway's commits go to be shared and kept safe.

1. Create an empty repository on your git host (GitHub, GitLab or your own server). Copy its
   address: an `https://…` or an SSH (`ssh://…` or `git@…`) address.
2. Open **Settings › Remote** (the checklist's **Settings › Remote** link goes there).
3. Paste the address into **Repository URL**.
4. In **Branch**, type the branch to push to. Left blank, it is `main`.

Save comes after step 3, on the same page. The step ticks off once a remote is saved.

### 3. Add its credential

The gateway needs a way to sign in to the remote. On the same page, under **CREDENTIAL**, pick
how the **Secret** is given:

- **Type the secret** — type it into the form. For an `https://` address it is a **Password /
  token**; for SSH it is a **Private key**. On any `https://` address (meant for GitHub or GitHub
  Enterprise Server), **Create token on GitHub** opens that host's new-token page already filled in
  (read and write access to the repository's contents, 90 days): sign in, press Generate token, and
  paste the token here. The username sent is `git` unless you tick **Use a different username**.
- **Use a stored secret** — the secret stays in one of the gateway's secret providers. Pick the
  **Provider** and the **Secret name**. If there is no provider yet, create one under
  **Security › Secret Providers** first. With deployment modes, this is the better choice:
  each mode can point at its own secret (docs/MODES.md).

Press **Test connection**. *Connection OK.* means the gateway reached the remote and signed in.
Anything else says what went wrong (a wrong token, a host the Git policy does not allow, a
certificate the gateway does not trust: docs/TROUBLESHOOTING.md).

Press **Save Changes** (top right) to save the remote and its credential together.

The step ticks off once the saved remote has a credential: an HTTPS username and token, or an SSH
key, typed or stored.

### 4. Push for the first time

Open **Changes**. Its toolbar has **Fetch**, **Pull**, **Match remote…** and **Push**. Press
**Push**. A dialog says what it will send (the branch, how many commits, any tags) and shows
the git command that does the same. Confirm with **Push**.

The step ticks off when the last push worked, or when the remote already has every commit the
gateway has. The checklist then goes away.

From now on the gateway commits its own configuration by itself, a few seconds after each change
(**Settings › Policy**, *Auto-commit after*). The page header shows how far it is from the remote:
**↑** commits not pushed yet, **↓** commits on the remote not pulled yet, and changes still
waiting to be committed. Push again whenever ↑ is more than 0.

If the remote already had commits from somewhere else (for example a README made when the
repository was created, or another gateway), the page offers **Join remote history…** instead of
Pull. It is explained in docs/LAYOUT.md, "Using an existing repository".

## Put a project under version control

The gateway repository holds the gateway's settings. A project's resources (views, scripts,
queries) are versioned in a repository of their own, in the default **Separate** layout.

1. **If the project's repository will have a remote**, first add the credential for it under
   **Settings › Credentials** › **Add credential** (an HTTPS username and token, or an SSH key).
   A project uses a stored credential from this list, not the gateway remote's one.
2. Open **Projects**. Every project on the gateway is listed, versioned or not.
3. Press **Edit** on the project's row. The drawer opens on its **Repository** tab.
4. Tick **Put this project under version control**.
5. In **Repository URL**, paste the project's remote, or leave it empty for a repository on this
   gateway only (you can add a remote later). With a URL, pick the **Credential** from step 1.
6. Press **Save**.

With a remote that is empty, the project's current files become its first commit and are sent to
it. With a remote that already has commits, the project takes the remote's version of the
branch: every file the project has is overwritten or removed. The drawer, and the Designer's
setup wizard before it links, warn about this. The project's files are kept first, every one as it
was on disk, in a backup ref `refs/gitcfg/backup/<time>-link` for 7 days, and the message after
the link names it. To get a file back, check it out from that ref in the project's folder:
`git checkout refs/gitcfg/backup/<time>-link -- <path>` (or `git show <ref>:<path>` to read it).
A **Pull** on a project whose repository has no commit yet (a link that failed part way) takes
the same first checkout and keeps the same backup.

In the **Combined** layout (one repository for the whole gateway, chosen under **Configure
versioning › Layout**) every project is already in the gateway repository, and the drawer says
so. docs/LAYOUT.md explains the two layouts.

The project's **Delivery** tab (how changes reach the project by themselves) is optional and Off
by default: docs/AUTOMATION.md.

## In the Designer

Open the project in the Designer.

- If the project is not versioned yet, the status bar at the bottom shows a git icon and
  **Configure**. Click it to clone a remote into the project or create a local repository. The
  button with your user name beside it manages your own git credentials (SSH keys and HTTPS
  tokens).
- Once versioned, the **Commit** tab sits beside the Project Browser, and changed resources are
  marked in the Project Browser itself: green is new, amber is changed, and a folder shows red
  when something under it was deleted.

The everyday work — seeing what changed, committing, getting others' changes, undoing, and
resolving a conflict — is in [EVERYDAY.md](EVERYDAY.md), on the web page and in the Designer.

To try it all without touching real work, open **Help › Practice** on the Versioning page. It
builds a small practice project with its own remote on the gateway, so Push and Pull need no
credential.

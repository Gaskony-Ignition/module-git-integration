# Changelog

Gaskony builds of the OperaMetrix Git module. Versions up to 2.1.0 are
upstream's; everything below is this fork.

## [4.12.1] - 2027-01-01

### Fixed
- A commit can no longer be amended, undone or reset away while it is being pushed. The push ran on and delivered
  it all the same, and the gateway's branch and the remote's then no longer matched. The page and the
  Designer now say that it is being pushed. A push sends the commits that were there when it began; later ones go
  with the next push.
- A Pull, a release or any other operation that changes a project no longer says plain success when the running gateway does
  not have the change. The module now compares the loaded project with its folder. What keeps it back is
  named, on the page, in the Designer and in Logs: a project scan that is still running or failed, or another project's unreadable
  project.json or folder name, with which Ignition loads no project at all. A Pull with nothing new loads what is still missing.
- A runner release or repo update whose project is not live fails its workflow step (500) instead of
  looking deployed, and so does the same call sent again until it is. Both answers have a new field, `live`, that a
  workflow can test (docs/AUTOMATION.md).
- No action puts a project.json on disk that Ignition cannot read: with one there, the gateway does not start
  again. A Pull, a sync, a branch switch, a restore, a reset, a revert, a cherry-pick, a stash, a link, a release or
  any other operation that would bring one is refused before it changes anything, and says which project and why. The
  good version always comes in. Before, a Pull took it and showed a parser error.
- The same goes for a folder whose name Ignition cannot read, such as `Load %`. Ignition stores that resource as
  `Load %25`, but its own project export has `Load %`; with that folder in one project it loads none, and does not start
  again. A release now gives such folders the name Ignition stores, so an export works as it is. Everything that comes in
  from git is refused, with the project, the folder and the right name.
- A project.json that both sides of a merge changed on the same lines stays in conflict as before, but with this
  gateway's version on disk, not one full of conflict markers, which stopped a restart too.
- After a Pull, a link or a release, Logs names folders that hold a `resource.json` of their own: Ignition
  shows nothing of what is inside them.
- A remote changed or removed while a push runs is no longer put back when the push ends.
  It delivers to the remote it began with, never to the new one. The event and the audit row name what was sent and where.
- Two pushes of one project at the same time no longer make one of them fail: the second waits for the first.
- A push to a remote with several addresses tries each, as git does. When one fails, the message names it and those
  that have the commits, and what was sent counts as sent: it cannot be amended, undone or reset away, as long as no later
  Fetch finds the first address without it (Fetch reads the first one only). The Designer's first push of a new branch
  still stops at the first address that fails.
- Push of the gateway repository before Initialize is refused. It left a `.git` folder that Initialize took for a repository.
- Projects › Edit on the page: changing a project's Repository URL leaves that one address. Git kept the old one beside it,
  and a push then went to both. It changes the project's own remote when that is not called `origin`.
- The Designer's Pull on a project of its own repository follows `pull.rebase` as well as
  `branch.<name>.rebase`, in every spelling git takes. The commits are put together before any file is written, so one that
  conflicts changes nothing and names the files; it used to leave the project in the middle of the rebase. A branch set to
  keep its merge commits (`merges`) that has one is refused.
- A gateway that is stopped waits a few seconds for a running commit, so that no `.git/index.lock` is left to block every
  commit after it. One that is there at start-up is named in Logs with its age, and a commit that meets one names the file.
- Linking a project could fail with an internal error when git's background clean-up ran at that moment.
- The Versioning page no longer stays scrolled when the trial banner arrives late, nor scrolls for a
  moment while it loads.
- Designer: the first time a workspace was opened in a versioned project, the Commit tab could jump in front of the
  Project Browser. The tab that was in front stays there.
- Designer, Merge Conflicts: Take theirs after Take ours on the same file (or the reverse) left the
  first side in the file and in the merge while the dialog showed the second. The side taken last is
  now the one kept, until Finish merge. Take ours on a file this gateway had deleted kept the incoming
  file; it now leaves it deleted. Take ours for all and Take theirs for all take every listed file, not
  only those still unresolved, as the dialog shows. A file the merge did not conflict in is refused.
- Push (gateway repository) no longer holds the repository lock while it waits on the remote: with a
  slow or unreachable remote every commit, auto-commit and Designer in Combined waited with it, up to a
  minute for each step. A commit made meanwhile goes with the next push.
- The Designer's Pull on a project of its own repository holds the project's lock for the merge only, not
  for a second fetch, so a slow remote does not hold up that project's commits.
- An edit saved while a Pull was finishing could be lost: the module handed the whole project back to
  Ignition, so a resource saved in a Designer, or a file written on disk, in that moment went back to its old text
  with no message. After a Pull, a switch, a revert, a sync, a release and every other Git operation Ignition now
  reads the files itself (a project scan) and the module writes none of them. A file the pull changed and that was
  edited in that moment keeps the edit, uncommitted, and the event log names it. The `resource.json`
  files a Pull brought are no longer listed as changed straight after it.
- Join remote history and Update from remote no longer hold the repository lock while they wait on the remote.
- A commit of many resources stages them in one pass over the index instead of two per resource (the
  Commit panel in the Designer and on the page, and the auto-commit in Combined): 500 resources took
  about 4 s, now about 0.2 s, and each doubling took four times as long.
- A Pull or a branch switch started while the gateway was already asking the host whether the branch is
  protected did not wait for the answer and took the branch as protected: the Pull was refused as "only
  fast-forwards", the switch left the config change pending. It now waits for that same answer.
- Delete versioning could stop part way ("Could not delete … gc.log.lock") when git's background clean-up was
  running, and left a broken `.git`. It now deletes all of it.
- At start-up, taking tracked keys and certificates out of the repository is committed at once with its
  own message; it was left to the auto-commit's next sweep.
- Tests: the `designer` phase says when the Designer container does not exist or is not running, and
  prints ssh's error when the forward fails.
- Copy SHA, Copy command and the runner token's Copy did nothing, and said nothing, on a gateway opened
  over plain HTTP at an address other than localhost, where browsers give a page no clipboard. They now
  copy there too, and say so if the browser refuses.

### Changed
- Libraries: Ignition SDK 8.3.11 (was 8.3.6; the module still installs on 8.3.0), Apache MINA sshd
  2.21.0 (was 2.20.1, with its security fixes of 26/12/2026), JUnit 6.1.3, Gradle 9.9.4, Node 26.15.1,
  and newer web-ui packages (webpack-cli 8, sass 2.3.0 and minor releases).
- The build runs Checkstyle 14.4.0 in `check`. The code changes it asked for alter no behaviour.
- The Ignition 2027 file is tested on 2027.2.0-beta5 (was beta4).

### Removed
- The web page's standalone developer page (`yarn run:dev`), which had stopped rendering outside a
  gateway, with html-webpack-plugin, html-minifier-terser (Dependabot #139 to #147, less minimatch's, which
  11.0.31 fixes) and webpack-dev-server. Build tooling only: the shipped page is unchanged by it.

## [4.12.0] - 2026-12-24

### Changed
- Merged with 4.11.1: its fixes (the Designer shows the gateway's reason for a refusal, a loose file
  at a project root is not imported as a resource, the Combined Designer checks) are in 4.12.0, in
  4.12's words (Switch, Take ours, Finish merge, Abort merge).
- The Versioning page's ten tabs are five: **Changes** (what is uncommitted, with Commit, Discard,
  Undo and the remote's Fetch, Pull and Push), **History** (the graph, which was the Graph tab, now
  with the Gateway history tab's Restore as "Restore this version…" on a commit), **Projects**,
  **Settings** (Remote, Credentials, Policy, Runner, Git ignore) and **Logs**, with **Help** (Practice
  and the five everyday jobs) at the end. The repository picked stays picked between Changes and
  History.
- The page header keeps the ahead/behind state, Abort merge and Configure versioning; its Fetch,
  Pull, Match remote and Push repeated the toolbar's and are gone. Delete merged branches moved to
  Settings › Policy.
- One vocabulary on the page, in the Designer and in the docs: Switch (not Checkout), Push (not
  Remote sync), Pull (not Pull and Import), Take ours / Take theirs, Finish merge, Repository URL,
  the gateway repository, Type the secret / Use a stored secret.
- Reset… opens on Hard, which keeps what it replaces in a backup for 7 days; Soft and Mixed are behind
  Advanced.
- Designer: labelled Pull, Push and Fetch buttons on the Commit tab (the History tab keeps Refresh);
  the pull dialog is titled Pull and its button is Pull. Discard Changes says the changes are kept
  for 7 days and offers Undo afterwards, through the page's own backup and Undo. The
  `discardChanges` and `checkoutBranch` RPCs changed, so a 4.12 Designer needs a 4.12 gateway and the
  reverse.

### Added
- **A file for the Ignition 2027 beta.** The same code builds two files: `GitIntegration-<version>.modl`
  is for Ignition 8.3 (required version 8.3.0, unchanged) and `GitIntegration-<version>-ignition2027.modl`
  is for Ignition 2027 (required version 2027.2.0); `./gradlew build -Ptarget2027` builds the 2027 file.
  Ignition 2027 is a beta (pre-release) from Inductive Automation: the 2027 file is tested on
  2027.2.0-beta4 only and may need rebuilding for the final 2027 release. A gateway refuses the other
  version's file. The gateway regression suite and the Versioning page checks run on 2027.2.0-beta4 with
  the 2027 file (`regression2027` and `web2027` in `docs/TESTING.md`); the Designer side has not been run
  on 2027.
- Configure versioning and the Changes tab start with a Set up versioning checklist: initialize,
  remote, credential, first push, each ticked off as it is done. On Changes it is one line, the next
  step and its link; All four steps opens the four over the page.
- What changed: the diff of an uncommitted resource, in the commit panel.
- A Pull refused on conflicts shows a Conflicts state with the resources and Resolve conflicts…,
  not only a line in a refusal.
- A Switch button on every branch row (double-click still works).
- docs/GETTING-STARTED.md and docs/EVERYDAY.md, for people new to git.
- History's Show older commits draws 200 more, up to 500 (Load older commits, from the Gateway
  history tab).
- SECURITY.md: report a vulnerability privately through the repository's Security tab (Report a
  vulnerability); the Issues tab is for reports that are not sensitive.
- `test/regression/shots.sh` retakes the Versioning page's pictures in docs/images, each inside the
  web check that sets its state up; `test/inventory-check.py` fails when a test the Action inventory
  names is not in the file it names.

### Fixed
- The module starts on Ignition 2027: the one-time import of pre-8.3 settings runs only where the
  gateway still has the pre-8.3 internal database store, which 2027 does not (it failed the module's
  start-up there).
- On Ignition 2027, audit rows are written, credentials and records saved from the Versioning page are
  found again under their owner, and a replace reads the project properties' identity provider. Each used
  an 8.3 API that 2027 removed or changed; 8.3 is unchanged. The Designer's tag snapshot calls 2027's form
  of the tag configuration read as well, but has not been run on 2027.
- Changes and History: the repository picker was missing while a graph loaded or after one failed,
  so a repository whose graph was slow or failed left no way to pick another (GAS-487). It shows in
  every state now.
- At 1366×640 no tab or sub-tab scrolls the page, initialised or not, with the set-up checklist or
  without it (the review measured Changes at 773 px of 608, Remote, Policy and Runner at 742 and Git
  ignore at 658). On Changes the checklist is one line; the repository picker shares the Actions,
  Undo and Stash row; the branch shares the no-remote notice's row; the commit panel's list (and a
  change's diff) scrolls inside the panel, with the message, Amend, Commit and Discard always at its
  foot. On History the picker shares the branch line's row. Settings' Remote, Policy and Runner forms
  and the Git ignore tree are sized to the room under Settings' own tab row, the not-initialised card
  to the room under the tabs, and the ignored-changes notice and the Conflicts state's detail open
  over the page. The Conflicts state is one line; its resources scroll in a box of their own.
- Settings › Git ignore's "?" opens its explanation beside it again, not over the page's title and
  tabs.
- A commit picked on History no longer leaves "N uncommitted — Commit…" on Changes, nor History's
  search its match count. The checklist's Changes › Push link opens the gateway repository.
- Designer: the Pull popup closes before the pull starts, so it is never open beside the pull's
  outcome, also titled Pull. Undo's refusal ("can no longer be undone") is on two lines. A tag push
  refused for an existing tag points at History › Tags (it said Graph › Tags).
- The checklist's first step reads Initialize versioning, as its button does.
- Abort merge and the undo of a conflicting pull, Update from or sync no longer delete or put back a
  file on a path both sides of the merge had deleted or changed alike (one Ignition saved there
  while the merge ran or was open): the merge never wrote it.
- The page header's Abort merge (`POST /abort-merge`) checks the policy's Reset and undo, keeps the
  merge in a `-merge-abort` backup ref and writes a `git merge abort` audit row, as the Conflicts
  state's Abort merge and the Designer's do. With Reset and undo off its button is off and says why,
  and its confirm says the resolutions are kept in a backup for 7 days.
- A cherry-pick or revert that stops no longer destroys a file Ignition saved while it ran on a path
  it never wrote. One git refused because of such a save is not undone (it wrote nothing), even when
  git also names a conflict; a conflicted one leaves a path both sides changed alike and deletes a
  file only where the commit it applies has one. A file it did write, saved again while it ran, still
  goes back to HEAD.
- Designer, Separate layout: a branch switch applies the changes saved for the branch only when they
  neither conflict with it nor touch a file saved since the switch; otherwise it writes nothing (a
  conflict reset the whole project, losing any file saved since the switch). The stash is kept, and
  the Designer says so with one message, whatever the reason: the stash's name, and the route that
  works, a branch made on the History tab at the commit it was saved on, a switch to it and the
  stash popped there; if History does not list the commit, `git stash branch <name> <sha>` run in
  the project folder does the same (it leaves the stash on the list, so drop it afterwards).
- Designer: a branch switch or Discard Changes answered by a gateway running another version of the
  module (a Designer left open across an upgrade) reloads the project and asks for a Designer
  restart, instead of showing a raw type error after the switch or discard was already done. This
  catch is in the 4.12 Designer: a Designer left open from 4.11 still runs 4.11's code and still
  shows the raw error after the upgrade. Restart every open Designer after upgrading the module.
- Linking a project to a remote that already has commits, from the Projects drawer or the
  Designer's setup wizard, replaced the project's files with the remote's and kept no copy, so a
  project never versioned before was lost. A runner release overwrote uncommitted changes and, if
  its swap failed, could leave a half-deleted project. Now one rule protects both: before a release,
  a link to a remote with commits or a Pull on a repository with no commit yet replaces anything,
  the whole project folder (its `.git`, gitignored files and uncommitted edits included) is moved or
  copied to `var/git-release/kept/<project>/<UTC time>`, every time, and kept for 7 days. Backups
  older than that are removed at start-up and before each new one, and by nothing else; one
  that cannot be deleted is logged and stops nothing. Every message after that point, success or
  failure, names the backup's path (to undo, copy it back), except when a release's swap fails: the
  project folder is then moved back as it was, `.git` included, and the message says so and names
  the backup of whatever was in its place, if anything. If the folder cannot be moved back either,
  the message names both its backup and that one. A backup is always named below the data folder
  (`var/git-release/kept/…`); only the gateway log has the full path. Each release or link keeps
  one full copy of the project for 7 days, so allow that much disk. The
  drawer and the wizard say so before the link and name the backup after it; a release's answer
  carries it as `backup`. A release waits for a Designer or page commit, pull or switch on that
  project to finish, and they wait for it.
- Update from remote checks again for uncommitted changes inside the tree lock, immediately before
  it resets the gateway repository, so a file saved while the fetch ran or while the update waited
  (in Combined, in any project) is kept and the update is refused, as it is when the change was
  there before. Every update then keeps what the reset replaces in
  `refs/gitcfg/backup/<time>-update-from-remote` (7 days), written immediately before the reset.
- Designer, Separate layout: Pull puts reformatted files back under the project's lock, and setting a
  project up from a remote takes that lock too, so the sync timer or another pull waits for it.
- The ignored-changes notice ("resources changed by users are ignored by Git ignore") shows on
  Changes and Settings › Git ignore only. Above every tab it pushed Help › Practice past 1366×640.
- Match remote's dialog said "1 uncommitted change are discarded"; one commit or one change now
  reads "is".
- A fresh clone builds: the branch carried `web-ui/node_modules` as a link to itself, so yarn could
  not create the folder.

- The web page's build no longer pulls in a vulnerable domutils (Dependabot #135, #136: quadratic node
  position comparison, `removeSubsets()` CPU, and three more, every version up to 4.0.2): domutils is
  4.1.2, with css-select 7 and htmlparser2 12 under html-webpack-plugin's error renderer. Build tooling
  only; nothing shipped in the module used it.

### Removed
- The Gateway history tab's grid search: History's search covers it.
- The Designer's Checkout Commit (History row menu, Commit Detail) and its detached-HEAD result, with
  the `checkoutCommit` RPC, and the gateway's `GitManager.checkoutCommit` it called.

### Tests
- The Designer phase (GAS-589) cancels the ssh forward it adds (`-O cancel`) when it ends, passed,
  failed or interrupted, and refuses `DESIGNER_FORWARD_SSH` without `DESIGNER_DOCKER_HOST`. It now
  carries the fix/designer-suite-races work (the Designer container on another Docker engine,
  `test/regression/designer-ssh/ssh`).
- The web phase follows the new tabs (1366×640 throughout) and checks what is new: the Set up
  versioning checklist, the header without remote buttons, the tabs, What changed and Commit on
  Changes, the Conflicts state, Switch on branch rows, Reset opening on Hard, Show older commits,
  Restore this version in History, Help's five jobs. run.sh runs the web and designer phases alone.
- The Action inventory names each 4.12 surface (Settings › Remote, Configure versioning › Layout,
  Push rather than Remote sync) and has a row, with a check, for the checklist's Settings › Remote
  link on Changes, Configure versioning's Changes › Push link, What changed's Hide, the notice's tabs
  and Match remote's singular. Every test it names exists (`test/inventory-check.py`).
- After the review (GAS-487): a 1366×640 sweep of every tab and Settings' and Help's own tabs in
  the web phase, run three times (not initialised; initialised with the set-up line, 12 uncommitted
  files, Commit on screen, All four steps open; set up, no set-up line). The Conflicts state is
  measured while it shows, its list in a box of its own. Git ignore's "?" pop-up must open beside
  its button. Stronger checks: Help's five jobs each clicked; Restore must make a new commit; the
  checklist's credential tick seen before the first push; `test/inventory-check.py` counts only
  check names. designer.js follows the 4.12 Designer (the Pull popup told apart from the pull's
  outcome, Undo required after Discard, Discard with Reset and undo off asserted disabled) and was
  not run: there is no Designer here.
- Release run of the commit released, 24/12/2026, in a sandbox: `run.sh --local` on
  `inductiveautomation/ignition:8.3.10` (the suite's gateway image built from it with git, and its
  git-server image, built locally), each run on a fresh gateway, with an unsigned build of the final
  code. Unit tests twice: 275 gateway and 103 Designer, all passed each time. Gateway phases (sep1 …
  sync): 194 of 194 twice. Web phase: 247 of 247 twice, one of them the shots.sh run that took the
  pictures. Not run: the Designer phase (no Designer in the sandbox; the lead runs it, `run.sh
  <name> --rig oci --only designer`) and the scheduled phase. Every Versioning page picture in
  README.md and docs/ was retaken by that shots.sh run; the two Designer pictures
  (project-browser-badges.png, designer-branch-cleanup.png) need a real Designer and were not.
- The repository picker (GAS-487, after the re-review): a web check holds every graph read, then
  answers every one with an error, on Changes and on History, and each time the picker must be
  there and pick a project (the request it sends, then the graph it draws). Seen failing on the
  build without the fix (247 passed, 1 failed: the picker missing in both states on both tabs),
  then restored. Web phase 248 of 248 three times on the fixed build (`docker.sh --only web`,
  `inductiveautomation/ignition:8.3.10`, unsigned), two of them in a row; unit tests 378 of 378.
- Break-checks after the review, each seen failing, then restored: the 4.12.0 page as reviewed
  (0e7d9db's bundle, `WEB_BUNDLE`): the not-initialised sweep failed (six tabs scrolled,
  Initialize versioning at y=720–760) and the set-up sweep failed (Remote, Policy, Runner and Git
  ignore scrolled, Commit at y=800–832); the Conflicts state scrolled History on the build before its
  one-line form; one bundle with four breaks (no `span.gitcfg-help` rule, Help's Undo job opening
  History, the Conflicts list unbounded, the credential never ticked) failed the "?" check, the
  five-jobs check, the Conflicts check and the checklist check (5 failed: the set-up sweep too, the
  checklist never going); a test named only in a comment
  (`test/inventory-check.py` failed); the Combined refusal taken out of checkoutBranch
  (CombinedSafetyTest failed 2 of 5).
- Break-checks before the review, for the checks then new, each seen failing, then restored: the credential step's link
  sent to Logs; Configure versioning's Changes › Push link leaving the drawer open; What changed
  without Hide (one broken bundle, `WEB_BUNDLE`, 3 checks failed); the notice back on every tab
  (its check and the Practice fit check failed); "are" for one change (its check failed); a renamed
  web check and a missing test file (`test/inventory-check.py` failed); RpcReasons not unwrapping
  (RpcReasonsTest failed).
- An earlier run on 24/12/2026 of 0e7d9db (before the review): gateway phases 194 of 194 twice, web
  phase 243 of 243 twice.
- Earlier run, docker.sh on 23/12/2026 before the merge with 4.11.1: gateway phases 194 of 194, web
  phase 241 of 241.
- Break-checks, all built into one module and run together, each seen failing (41 checks failed),
  then restored: no Set up versioning checklist; Fetch put back in the header; What changed showing
  no diff; no Switch button on branch rows; Reset opening on Mixed; Help without the five jobs; Show
  older commits drawing nothing more; the Conflicts state without its heading; Settings' sub-tabs out
  of order; Restore this version left out of the History menu.

## [4.11.1] - 2026-12-23

### Fixed
- Match remote keeps what it discards: the old branch tip and the uncommitted files go under
  `refs/gitcfg/backup/<time>-match-remote` for 7 days, as Reset's do, and the toast names the ref.
- Match remote compares the uncommitted files themselves with the list it showed, not their count:
  one file swapped for another at the same count was discarded unseen. The dialog now names them
  (three, then how many more, and so for the commits), fitting 1366×640; Show all lists every file
  in a box that scrolls inside the dialog.
- Match remote's list has its own id, which the confirm must send: another user's preview, or the
  same user's in another tab, no longer stands in for it. A list is confirmed once, expires after
  10 minutes, and is dropped when its confirm is refused.
- Match remote is refused if the remote's branch moved after the list was shown, so it never resets
  to a commit nobody was shown.
- Match remote is refused while the Git policy's Reset and undo is off, as it is a hard reset.
- In the Combined layout a Designer's branch switch, commit checkout, branch create or delete (which act
  on the gateway repository: every project and the gateway's config) needs the gateway's config write
  permission as well as the policy's Create, switch and delete branches. The Designer session's user
  is read as the gateway's own RPC routes read it; when it cannot be read the call is refused saying
  so, and logged.
- Asking the host whether a branch is protected (a first ask waits up to 3 s) no longer happens while
  holding the gateway repository's lock, which held up every auto-commit and Designer meanwhile.
  Callers ask before the lock; one that did not (a branch never asked about) treats the branch as
  held until the answer arrives, so pending config is never committed onto a protected branch.
- The auto-commit checks again, under the repository lock, that the branch is not held and no commit
  hold is running: a switch to a protected branch that began while it was about to commit no longer
  has its pending config committed there.
- In the Combined layout a Designer's Pull, Abort merge and Finish merge need the gateway's config
  write permission too; its Pull follows the policy's Sync — pull, as the page's Pull does. A
  Designer's Abort merge follows Reset and undo and keeps the merge's state in a backup ref, as the
  page's does; so does Discard Changes (`refs/gitcfg/backup/<time>-discard`).
- Sync — replace, the gateway repository's and a project's, keeps the local commits and uncommitted
  files it discards under `refs/gitcfg/backup/<time>-sync-replace` for 7 days, as Match remote does.
- In the Combined layout, resolving a conflict in a file outside the open project (config, another
  project) from the Designer needs the gateway's config write permission.
- A Designer action the gateway refused through a call that declares no exception (Discard
  Changes, Abort merge, resolving a conflict, Commit and others) said "Failed to discard changes:
  null": the client wraps the gateway's error, and its own message is empty. The Designer now shows
  the gateway's reason, such as "Reset, discard and undo are off on this gateway (Git policy)."
- A loose file at a project's root (a README, a .gitattributes) was imported as an empty folder
  resource of that name. In the Combined layout, after a Designer checkout or Abort merge reloaded the
  projects, the Designer held each one as an unsaved edit and refused its next Pull or Checkout until
  it was saved. Root files are no longer imported; only files below a module folder are resources.
  4.11.0 has the same import code (since 4.0), so this is not new in 4.11.1.
- Force-deleting a branch with unpushed or unmerged commits keeps its tip under
  `refs/gitcfg/backup/<time>-delete-<branch>` for 7 days, and says so. A Designer's delete in Combined
  takes the gateway repository's lock, as the page's does.

### Tests
- `test/regression/docker.sh` runs the gateway and web suites with Docker alone: it builds the
  module unsigned (`./gradlew build -Punsigned`) each run, a gateway image with git, the git-server
  image and a runner with Playwright, gives each run its own gateway on a free port, runs as the
  calling user, and clicks through the unsigned module's commissioning screen.
- The gateway's unit tests no longer read the developer's ~/.gitconfig (one with commit.gpgsign
  failed 122 of them).
- Match remote checks with uncommitted changes in play, per-list ids, two sessions of one user and
  a 20-file dialog at 1366×640; GET /credentials checked for real; hold waits poll the gateway
  (holdMs, commitInMs) instead of sleeping; the Designer phase waits for the imports instead of a
  fixed 3 s, and has checks for the Combined write permission and Discard's backup, which need a
  real Designer to run.
- Release run, docker.sh on 23/12/2026 with an unsigned build of the final code (`./gradlew build
  -Punsigned` from that commit, given with `--modl`: the sandbox's runner could not reach Maven to
  build its own): gateway phases 194 of 194, web phase 233 of 233. The Designer phase was not run
  here (no Designer): its checks for the Combined write permission, Discard's backup and the
  Combined conflict resolve await a run on a real Designer.
- Break-checks, each run separately and seen failing, then restored: no Match remote backup; a count
  instead of the file list; no pinned remote tip; one shared preview; previews keyed by user, not by
  id; no Reset and undo gate; a list kept after a policy refusal; the host asked inside the lock; no
  force-delete backup; no Sync — replace backup, the gateway repository's and a project's; the Match
  remote file list removed, all 20 files listed, Show all removed, the Reset and undo gate removed
  from the button; GatewayWriteTest with the Designer's user type ignored; BranchProtectionTest with
  a cold branch answered "not protected"; the unit tests with the developer's ~/.gitconfig read (122
  of 269 failed).
- The Designer checks for the Combined write permission now withhold it by pointing it at a role
  only a second user (dz-gwwrite) holds, which runs the config scans: withheld from admin, it also
  refused admin's scan that should have given it back, so later checks failed with 403. Setup that
  needs the permission (a remote, a push, the branch to check out) runs before it is withheld; git
  status polls use `--no-optional-locks`, so they no longer take the index lock from the gateway.
  New Designer checks: Complete Merge and Abort Merge refused in Combined without the permission,
  and a README at a project root kept through a Designer checkout and Abort merge, the next Pull
  going through. The Merge Conflicts popup stays open between the resolve and Complete/Abort checks
  (closing it asks Abort Merge, whose prompt took the next check's clicks).
- Run on 24/12/2026 on a signed build of the final code (`run.sh gitreg --rig oci`): default
  phases 194 of 194, web 233 of 233, Designer 76 of 76.
- Designer break-checks, each a signed build run on its own and seen failing, then restored: no Reset
  and undo gate on Discard, and no write check on Pull, Abort merge, branch delete and branch switch
  (Discard, Checkout, Delete and Pull checks failed); the loose-root-file fix reverted and no write
  check on branch create (Create and README checks failed); no write check on resolving a conflict
  outside the project (resolve check failed); no write check on Abort merge alone, and on Finish
  merge alone (the Complete/Abort check failed each time). A pre-fix build showed "Failed to discard
  changes: null" in the Discard check.

## [4.11.0] - 2026-12-19

### Added
- Every action on the Graph tab shows the git command that does the same, typed at the
  repository's root, with Copy and a note on what the gateway does that git would not (refusals,
  backups, author). A confirm dialog shows it before the action; the line above the graph shows
  the last one run. Commands follow the layout: a Combined project's paths are under
  projects/<name>/.
- File flow, a second view of the Graph tab: a row per resource that differs anywhere, with the
  version uncommitted, in the branch and on the remote, and the next step with its git command:
  Commit, Push, Pull, or Pull then Push. The commit panel's ticks are the staging step.
  `GET /file-flow` serves it.
- The last 12 weeks of commits as a bar a day at the top of the Graph sidebar (in Combined, only
  commits touching the project).
- Ctrl K (or Actions…) opens a palette of the tab's actions, found by typing; one that cannot run
  says why. Choosing one opens the same dialog as its button.
- Practice tab: builds Git_Practice, a small Perspective project with a made-up history and its own
  origin, a folder on the gateway, so Push and Pull need no credential. Five steps (change, commit,
  push, get a teammate's change, try their branch) tick themselves off as git shows them done;
  Start over rebuilds both. It is its own repository in either layout, and the Designer opens it set
  up, with Commit, Pull, Push and Remotes acting on its own history and origin.

### Changed
- Stash… names the files it takes (git stash push -u -- <files>), so a file Ignition only
  reformatted stays where it is.
- File flow and the dialogs fit 1366×640: one unbroken git command per line, wrapped between words.

### Fixed
- The Graph tab's panes fill the window and grow with it; they kept the first height measured,
  often 160 px, because the gateway shell's empty stretch counted as content below the page.
- Add from repository (and reading a repository for it) could fail with NoSuchFileException on
  gc.log.lock: JGit's automatic gc after the fetch ran on its own thread while the temporary folder
  was deleted or moved. That folder's gc now runs inside the fetch.
- A commit's subject keeps at least 6rem beside its ref labels; with several labels it shrank to
  nothing and could not be clicked.

### Security
- The page's build packages at their latest versions, which clears the ws and
  http-proxy-middleware alerts (both from webpack-dev-server). Sass moves to 2.x.

## [4.10.0] - 2026-12-13

### Added
- A **Graph** tab on the Versioning page, in place of the Branches tab and the Projects › Branches
  drawer. A picker at the top chooses the repository: Gateway configuration or any versioned project
  (in Combined a project's view is the gateway repository, commits that leave the project dimmed).
- Search over the graph by message, author, SHA or resource (a path; in Combined within the project).
  Commits that do not match are dimmed, so the lanes stay where they were.
- A sidebar of local branches, remote branches, tags and stashes. Double-click a branch to check it
  out, with the same confirm and the same refusals as before (uncommitted work, a followed branch,
  unrelated history); Delete stays on each local branch that is not checked out or protected.
- Click a commit for its message, author, date and SHA (with **Copy SHA**) and the resources it
  changed, each with its old and new content.
- Every diff on the page (Graph commit detail, History) has **Split** and **Inline**: Split pairs
  removed and added lines side by side, Inline is one column marked − and +, both with old and new
  line numbers. The choice is kept in the browser.
- A changed Perspective view (`view.json`) also lists its components added, removed or changed, by
  path (`root/FlexContainer/Label_1`), and for a changed one each prop, position or event value
  that differs, old and new. Anything else, or a view that does not parse, shows the text diff only.
- A diff over 1000 lines draws the first 1000 and says how many there are, instead of stalling the
  browser; a changed block too big to line up is shown as removed, then added.
- Right-click a commit in the graph (or use **Actions** in its detail, from the keyboard) for
  **Create branch here…**, **Create tag here…** and **Copy SHA**. A new branch can be checked out
  straight away, through the same confirm and refusals as a double-click. A tag with a message is
  annotated, without one lightweight. A taken or invalid name is refused in the dialog with the
  reason. Works on the gateway repository and any project, Separate or Combined; the Git policy's
  branch switch turns it off.
- **Delete** on each tag in the sidebar, after a confirm. It deletes the tag on this gateway only; a
  copy already pushed stays on the remote.
- A **Fetch**, **Pull** and **Push** toolbar on the Graph tab for the repository the picker shows,
  with ↑ and ↓ for the checked-out branch. For the gateway repository (and a project in Combined,
  which is in it, as the toolbar says) these are the header's own Fetch, Pull or Join remote
  history, Match remote and Remote sync, with the same confirms and refusals. For a project in
  Separate they act on its own repository with the project's credential: the one its delivery
  authenticates with, else the only one attached to its remote, never the signed-in user's. With no
  remote or no credential the buttons are disabled and say why. Pull merges the branch's remote copy
  (fast-forward only when the Git policy says so; refused while anything is uncommitted; a conflict
  is undone and named) and needs Sync — pull in the policy's deliveries; Push needs Push to remotes.
- Push sends tags: the branch and every tag on its commits that the remote does not have, for the
  gateway repository (Remote sync, header or toolbar) and a project. A tag the remote has at another
  commit refuses the whole push, naming it; nothing is sent and the remote's tag is never
  overwritten. The toast lists the tags sent.
- Routes `POST /create-branch-at`, `/create-tag-at` and `/delete-tag`; `POST /project-fetch`,
  `/project-pull` and `/project-push`. `POST /push` answers `tags`. `GET /projects` carries
  `remoteUser` (whose credential those routes use) or `remoteUserIssue`.
- A **commit panel** on the Graph tab while the picked repository has uncommitted changes: each changed
  resource or file (counted the way Pull counts them, so a file Ignition only reformatted is not
  listed), ticked whole to commit, a message, **Commit**, as the signed-in user. **Amend the last
  commit** fills in its message and adds the ticked ones to it; it is off, and says why, once that
  commit is on a remote branch. Works on the gateway repository and any project; in Combined a
  project's panel commits only that project's files (`--only`).
  On the gateway repository the config auto-commit waits while a file is ticked or a message
  typed, or its 15 s sweep committed everything dirty, the ticked file included, under the
  gateway's name before the person pressed Commit. The panel holds it for 45 s at a time and
  renews the hold every 20 s while it has a tick or a message; an open panel with neither holds
  nothing, so the auto-commit carries on as before.
- **Revert…** and **Cherry-pick onto <branch>…** on a commit's right-click menu, each after a confirm,
  as a new commit by the signed-in user. Refused while anything is uncommitted and for a merge commit;
  a conflict is undone, leaving the files and HEAD as they were, and named.
- Routes `GET /uncommitted`, `POST /commit-changes`, `/commit-hold`, `/revert-commit` and `/cherry-pick`.
- **Reset <branch> to here…** on a commit's right-click menu: Soft, Mixed or Hard, with what it would
  do shown first (the commits that leave the branch; for Hard the files that change and the
  uncommitted changes it overwrites). A reset that would drop a commit already on the branch's
  upstream is refused, with the reason in the dialog. Hard first keeps the old HEAD and any
  uncommitted work in a backup commit under `refs/gitcfg/backup/<UTC time>-reset`; backups older than
  7 days are deleted each time a new one is written. In Combined the dialog says the reset moves the
  whole gateway, and Hard is refused while anything outside the picked project (or, for the gateway
  configuration, any project) has uncommitted changes. The gateway loads the result as after a Pull.
- **Discard…** in the commit panel throws away the ticked resources' uncommitted changes, after a
  confirm, keeping them first in a backup (`…-discard`).
- **Undo** on the Graph tab takes back the last action taken there on that repository, one level:
  commit, amend, revert, cherry-pick, reset, discard, or a branch or tag created. It shows what it
  will do before it runs, and is off, saying why, once HEAD has moved since or the commit is on a
  remote. The last action is kept in `.git/gitcfg-last-action.json`.
- Git policy **Reset and undo** (on by default): off refuses Reset, Discard and Undo.
- **Conflicts** on the Graph tab. Pull on the Graph toolbar (a project's own repository, or the
  gateway repository for the config and Combined projects) that hits a conflict is refused on the
  page with the files, and nothing changes; **Pull and resolve conflicts…** pulls again and leaves
  the merge open. The Conflicts panel lists each resource in conflict, also when a Designer's pull
  left the merge open. Opening one shows Base, Ours and Theirs side by side (a view by component);
  **Take ours**, **Take theirs** or **Edit merged…** (text files) resolves it. **Finish merge**
  commits as the signed-in user and the gateway loads the result; **Abort merge…** puts every file
  back and keeps the merge in a backup ref for 7 days. Resolve and Finish come under the policy's
  **Commits**, Abort under **Reset and undo**. While the merge is open the commit panel and the
  config auto-commit commit nothing. Routes `GET /conflicts`, `/conflict-file`, `POST
  /resolve-conflict`, `/merge-finish`, `/merge-abort`; `resolve` on `/project-pull` and
  `/config-pull`; audit rows `git conflict resolve`, `git merge finish`, `git merge abort`.
- **Stash…** and **Pop** beside Undo on the Graph tab. Stash saves the picked repository's
  uncommitted changes (counted as the commit panel counts them, so Ignition's own rewrites of its
  JSON stay out) with an optional message and puts those files back as committed; Pop puts the
  newest stash that belongs to the picked repository back and takes it off the list. Each stash row
  in the sidebar has **Actions**: Apply (the stash stays), Pop, and Drop… after a confirm. The
  gateway loads the files that change, as after a Pull.
  In Combined the gateway repository and its stash list are shared, so a stash holds only the
  picked project's files (the gateway configuration's: everything outside `projects/`); another
  project's uncommitted work is left where it is. An entry holding files outside the picked
  repository is dimmed there, and its Apply, Pop and Drop are refused. An apply or pop that
  conflicts with the branch, would overwrite an uncommitted change, or would recreate an untracked
  file that exists again is refused with the reason on the page; nothing is written and the stash is
  kept. Stash, Apply and Pop come under the policy's **Commits**, Drop under **Reset and undo**.
  Undo takes back a stash (the changes come back, the entry goes) and a pop or apply (the files it
  wrote go back to the commit; a popped stash goes back on the list), while those files are as it
  left them. A stash or pop of the gateway configuration holds the config auto-commit while it runs.
  Routes `POST /stash`, `/stash-apply`, `/stash-pop`, `/stash-drop`; `GET /stashes` carries `files`
  and `inScope`. Audit rows `git stash`, `git stash pop`, `git stash apply`, `git stash drop`.
- Routes `GET /reset-preview`, `/undo-state`; `POST /reset`, `/discard`, `/undo`. Audit rows
  `git reset`, `git discard`, `git undo`.
- `GET /file-diff` carries `components` for a `view.json`.
- Routes `GET /log-search` and `GET /stashes`; `/history`, `/commit-files` and `/file-diff` take
  `?project=` (paths project-relative; in Combined only that project's files).

### Fixed
- **Sync now** (a project's, and the gateway repository's in Configure versioning) pressed while the
  timer's sync of the same repository is running waits for it, up to 60 s, then runs its own and
  shows that result. It answered "already running" and ran nothing, which is what a person got
  pressing Sync now straight after setting a delivery up, since the timer syncs a new delivery at
  once. After 60 s it still says so rather than wait on.
- Delete versioning no longer leaves a partial `.git` behind when a Fetch, Pull, Merge this branch
  in, Match remote's preview or a delivery was on the network at the time: those fetches run outside
  the repository lock, and one still running wrote `FETCH_HEAD`, refs and objects into a new `.git`.
  The delete now waits for fetches in flight and none starts while it runs, and each one checks the
  repository is still there before writing.

### Changed
- The Git policy's **Commit from the Designer** is now **Commits**: it also covers the Graph tab's
  commit panel, Revert and Cherry-pick. The stored field (`designerCommit`) is unchanged, so a saved
  policy keeps its value; refusals read "Commits are off …".

### Removed
- The Branches tab and the Branches button and drawer on the Projects tab: the Graph tab does both.
  A project's **Set this project's remote** now opens the Projects tab.

## [4.9.3] - 2026-12-12

### Security
- Switching the gateway to a branch with no history in common with its own is refused, pointing to
  Join remote history. Such a branch (one cut from an empty repository, say) replaced the whole
  configuration: Ignition deleted every resource it lacked, including users.json and the
  `config/local` certificates, which switching back did not restore.
- Match remote, Sync — replace and Update from remote refuse a branch with no `.gitignore` at the
  top. Taking one on dropped the gateway's own `.gitignore`: replace then deleted the gateway's
  runtime data (`db/`, `ignition.conf`, `users.json`), and the other paths left it to be committed.
- A Designer fetch, pull or push naming something that is not a configured remote (a URL, say) is
  refused. JGit opened an unknown remote name as a URL, so in the Combined layout the gateway's
  credential could be sent to a host a Designer user chose, and in Separate a user's own credential
  could reach a host outside the allowed hosts.
- A credential's id is never reused after it is deleted, and a remote's credential is looked up as
  its user's own, so a reference left by a deleted credential no longer resolves to someone else's.
- The Credentials tab lists only the signed-in user's own credentials.
- The unused `getLocalBranches` RPC is removed; the Designer lists branches with `getLocalBranchInfo`.

### Fixed
- Editing a credential on a gateway with deployment modes: a name typed straight after the drawer
  opened was overwritten when the definition's reply arrived, so the rename saved the old name.
- History's search box filters the commits (it ignored what was typed).
- A project's saved tag, image and theme snapshots survive a Pull, branch switch, sync or Themes
  snapshot. Once a gateway project scan had seen the `tags/` folder, the next of these deleted it.
- Pull and Import with Themes ticked imports the themes. Only themes kept the old way (a
  `<name>.css` file beside a folder) were imported; 8.3 themes, and what the Themes snapshot writes,
  are a folder only, and were silently skipped.
- Fetch and the Branch popup's remote Refresh work against a server on git protocol v0. Every fetch
  asked to unshallow, which such a server answers with no ACK/NAK on a complete repository
  ("Expected ACK/NAK, found EOF"); the branch list then showed nothing. Only a shallow repository
  is now deepened.
- The Remote tab's Embedded / Referenced choice changes how the token is stored (picking Referenced
  did nothing), and Cancel puts back a username or secret field that was hidden at the time.
- The Remote tab keeps what you have changed while the page refreshes in the background. With
  changes waiting to be committed it reloaded the remote every few seconds, and each reload put the
  secret fields back to their saved values, so a click on Referenced could be undone.
- Manage Remotes in the Designer says so when it cannot reload the list after Add, Edit or Remove,
  instead of staying on the form.
- Pull and Import with Images ticked imports images inside a folder the gateway's image store
  already has (`Builtin/icons/24`, say). Creating that folder again failed, and every image under it
  was skipped.
- Clicking the Commit or History tab in the first two seconds after a project opens or is
  initialised keeps that tab; the Project Browser was brought back in front of it.
- The Themes snapshot works on a project with no session props of its own, taking the default
  theme Perspective uses for it (light-cool). It refused with "No Perspective session properties
  found", although the Designer adds those only sometimes.
- Remove remote works after Delete versioning kept the remote (it failed with "Config versioning is
  not initialised").
- Pull on the Versioning page merges into the checked-out branch. When that branch's push target had
  another name (after Join or a Branch change) it switched to a branch of that name, leaving unpushed
  commits behind.
- Restore commits pending config changes first, so a held or not-yet-committed change is kept in
  history instead of being overwritten.
- Force push from the Designer is a force with lease: it refuses when the remote branch moved since
  this repository last fetched, instead of overwriting a colleague's commits.
- Pull from the Designer in the Combined layout follows Pull only fast-forwards and protected branches,
  as the Versioning page's Pull does.
- Match remote is allowed where Sync — replace is (it was gated as Sync — pull). docs/MODES.md says
  which delivery each manual action needs.
- Switching branch in the Separate layout applied another branch's auto-stash when one name was the
  start of the other (dev and dev2).
- An auto-commit is folded only into the auto-committer's own last commit, never into an explicit one
  such as "Git policy changed".
- A failed Designer commit in the Separate layout no longer leaves its files staged for the next one;
  an amend with no files no longer fails.
- Update from remote refuses to move a branch that has commits not on the remote, not only the
  checked-out one.
- Reading another mode's remote definition no longer repoints origin or renames a branch, and the
  Projects list no longer drops a project's runner delivery while a runner release is replacing it.
  Runner record edits no longer overwrite each other.
- Fetch, Match remote and the branch follow fetch outside the repository lock, so a slow remote no
  longer holds up auto-commits and every Designer.
- A theme snapshot re-imports the project, so the Designer sees it.
- Designer: remote calls run off the UI thread (status timer, checkout, revert, branches, popups); the
  status timer survives an error; the project is reloaded on the UI thread and after a failed pull that
  followed a branch switch; a gateway-side branch switch with unsaved edits closes the tabs; the
  commit message is kept when a commit fails; a failed discard says so; editing a remote's URL keeps
  its credential, and a refused remote change attaches none; actions the policy refuses are disabled;
  no false "switched on the gateway" notice.
- Versioning page: project credentials are matched by type and id (SSH keys and HTTPS credentials
  number separately); the raw .gitignore editor warns when the file changed under an unsaved edit;
  Delete versioning and Remove remote report failures; older history can be loaded; Remove credential
  and Remove override ask first; stale lists after checkout, layout and delivery changes; Merge this
  branch in is disabled when Pull is refused; Combined help text in Git ignore.

### Removed
- Unused code: the Designer's old commit popup and the page's unused resource copy and delete calls.

## [4.9.1] - 2026-12-10

### Security
- The pull request token is sent only to the API host its credential is bound to. Before, a
  credential bound to the remote's host (github.com) also went to any API base URL a user with
  write access typed in, and a credential saved with no host was sent anywhere.
- Pull request links from the API are used only if they are http(s).

### Fixed
- A branch the host protects is looked up before the first auto-commit after a restart (it waits up
  to 3 s once), so that commit no longer lands on it.
- A refused push is remembered as protection only when the host says so (protected branch, GH006,
  GH013, rule violation). A refusal by a size limit or secret scan no longer holds the gateway's
  changes for a week.
- Match remote checks, inside the same lock as the reset, that nothing was committed or changed since
  its list was shown; the confirmation must carry the list's head.
- A folded auto-commit's Logs row names the commit it was folded into and the amended one.
- Build-time dependencies terser 5.51.4 and minimatch 11.0.12 (Dependabot alerts).

### Note
- The v4.7.0 tag was moved to 15db638, the commit holding that code; its `version.properties` reads
  4.8.0. The v4.7.0 `.modl` was built from an uncommitted tree, so rebuilding the tag will not give the
  same file.

## [4.9.0] - 2026-12-10

### Added
- **Match remote** (Versioning page header): makes the checked-out branch the same as the remote's,
  for a gateway that is ahead of a protected `main` and cannot push. It lists the commits and
  uncommitted changes it would discard (or says the files are identical and only the history
  differs) and asks first. It refuses if a commit lands between the list and the confirmation, and
  it never pushes. It has its own entry in the Logs tab and the audit profile.
- **Protected branches are asked of the host, not set.** The gateway reads GitHub's `protected`
  flag for the checked-out branch (with the credential chosen under Pull request status) and
  remembers, on this gateway only, a branch the host refused a push to. On such a branch it does not
  auto-commit: changes stay pending (the header says "held: protected branch") until you switch to
  another branch, where they carry across and are committed. Pull only fast-forwards it, and says why
  when it cannot. Nothing is configured, and nothing in the versioned policy can change it.
- **Pull only fast-forwards** (Policy tab): the same Pull rule on every branch. A merge commit made
  on the gateway can never reach a protected remote.
- **Auto-commit after (seconds)** (Policy tab, 1 to 600, default 2): the quiet period is now
  configurable. While it runs, the header lists the change as pending with "committing in N s".
- Branches that exist only on the remote are listed with a **Check out** button, which makes a
  local tracking branch. The "Update from" menu is now "Merge into <branch> from", and its help says
  it is a merge, not a switch.
- **Remote sync** asks first, saying what it pushes ("2 commits, after committing 1 pending change"),
  and that it never force-pushes.
- The header shows ahead and behind separately (↑ ↓) with a tooltip, and the number of changes the
  gateway has made that are not committed yet.
- **Changes Git ignore hides**: a notice on the Versioning page lists resources that a person
  changed (from the resource's own last-modified-by record) but that Git ignore keeps out of the
  repository. Dismiss hides an entry until that resource changes again.

### Changed
- On a branch the host protects, every other automatic commit (remote and override saves, policy and
  `.gitignore` changes, a Designer's pull) leaves changes pending too, not just the auto-commit.
- Remote sync commits changes still inside the quiet period before pushing, so it no longer reports
  "Up to date" while a change waits.
- Pull, when this gateway is ahead of the remote, says "Nothing to pull: this gateway is 3 commits
  ahead of origin/main. Remote sync pushes them, or Match remote discards them."
- Files the gateway writes after the action that caused them (a tag provider's tag groups and type
  definitions) are folded into that action's commit, when it is the gateway's own commit, under
  90 s old and not yet pushed. After a push they become their own commit. A 15 s sweep also picks up
  files written with no change event, so they no longer wait for the next edit.
- After a branch switch the auto-commit waits until config has been quiet for 10 s (at most 120 s)
  before looking for changes, so the gateway regenerating its files is not committed as work.

## [4.8.0] - 2026-12-10

### Changed
- **Delete merged branches on Fetch is now on by default.** It removes a local branch only when
  the remote no longer has it and its tip is already in the remote's default branch; a branch with
  unmerged commits is never deleted. The tick box moved next to Fetch, and the Branches help says
  what it removes. A choice already saved (on or off) is kept. A local branch whose remote copy is
  gone is marked **remote deleted**.
- Pull request status setup (API base URL, token) moved from the Branches tab to the Credentials tab,
  under **Pull request status**. The Branches tab shows only each branch's result, and a small
  "Set up pull request status" link when it is not working.

### Fixed
- The page did not redraw after Fetch, Pull or Remote sync: the history list was cached by the
  browser, and Pull, Push and Abort merge did not refresh the Branches tab or its pull request state.
- `ssh.github.com` (GitHub's SSH over port 443) was read as a different host: pull request state
  asked for an API base URL, and the Open pull request link was hidden. It now counts as github.com
  (and `altssh.gitlab.com` as gitlab.com).
- The "Update from" row on the Branches tab no longer has the Fetch tick box in it.

## [4.7.0] - 2026-12-10

### Added
- Branches tab (gateway repository): **Open pull request**, shown when the checked-out branch is
  pushed, is not the default branch and has commits the default branch lacks. It opens the
  host's new pull request page in a new tab, with the title (newest commit subject) and the
  description (one line per commit on the branch) filled in. No token, nothing stored, nothing
  sent: the link is built from the remote URL. GitHub and GitHub Enterprise hosts listed in the
  policy, GitLab (gitlab.com) and Bitbucket Cloud (branches only, it takes no text). Hidden for
  any other host. Hidden too when the branch already has an open pull request, if pull request
  state is set up.
- Branch rows show **no PR yet** for a pushed, unmerged branch with no pull request, when pull
  request state is set up.

## [4.6.0] - 2026-12-09

### Added
- Branches tab (gateway repository): **Update <branch> from** merges a chosen remote branch, the
  remote's default one pre-selected, into the checked-out branch: fast-forward, merge commit, or
  up to date. Refused while anything is uncommitted; a conflict changes nothing and lists the
  files. Pull is unchanged and merges only the remote copy of the checked-out branch; its
  tooltip now says so.
- Branches tab: **Delete** on every branch that is not checked out or protected. Unmerged or
  unpushed work is refused, then offered again as **Delete anyway**. The remote is never touched.
- Option **delete local branches that are gone from the remote and already merged into its
  default branch on Fetch**, off by default.
- Pull request state per branch (number, open, draft, merged, closed, checks passing, failing or
  pending, link), read from GitHub or GitHub Enterprise. Optional: pick a provider, an API base
  URL and an HTTPS credential from the Credentials tab (a token stored like the others, through
  a secret provider if you use one). With none set it says pull request state is unavailable and
  why. Fetch, Pull and Push never use it. Least privilege: a fine-grained token on that one
  repository with read-only Pull requests and Commit statuses/Checks. A 401, a missing scope and
  an SSO-unauthorised token each have their own message. Results are cached for 60 s.

### Changed
- **MERGED** now means the branch tip is already in the remote's default branch (taken from the
  remote's HEAD at Fetch, never assumed to be `main`). It was measured against the checked-out
  branch, so it showed on the branch you were on. With pull request state set up, a merged pull
  request decides it, which also covers squash and rebase merges, and a branch with an open
  pull request is never shown as merged.
- Fetch: a checked-out branch that was deleted on the remote (usually after a pull request
  merge) is reported as information, not as "Fetch failed".

## [4.5.7] - 2026-12-08

### Changed
- Remote tab, HTTPS credential: the username is sent as `git` unless **Use a different username**
  is ticked, which shows the field. A saved username other than `git` loads with it ticked.

- Remote tab, HTTPS credential: **Create token on GitHub** opens the repository host's new
  fine-grained token page with the name, description, 90 days and repository contents read and
  write filled in (github.com or Enterprise Server). Nothing is stored or sent by the module.

### Fixed
- Remote tab: text typed into the credential fields could vanish before it was saved. The
  platform page was handed new `transformData` and `send` functions on every render; they are
  now stable. Not reproduced on a gateway yet.

## [4.5.6] - 2026-12-08

### Fixed
- Fetch on the Remote tab fetches every branch on the remote, not just the configured one, so a
  branch made on GitHub shows in Branches with **Switch to this branch**, and one deleted there
  disappears. The configured Remote branch (the push target) is unchanged by switching. Timer
  Sync, delivery and pull still follow their one branch.

## [4.5.5] - 2026-11-25

### Changed
- Dependencies updated to the latest stable releases. No change to what the module does.
- Build: Gradle wrapper 7.6 → 9.9.2, io.ia.sdk.modl plugin 0.4.1 → 0.5.0, node-gradle plugin
  7.0.2 → 7.1.0; the web page builds with Node 24.22.3, npm 12.2.3 and Yarn 1.22.22. The
  `.modl` bundles the same jars as 4.5.4.
- Java: Lombok 1.18.42 → 1.18.48 and, for the tests only, slf4j-simple 2.0.17 → 2.0.20. JGit
  7.8.1, sshd 2.20.1, commons-codec 1.23.0 and SLF4J 2.0.20 were already the latest. JUnit stays
  on 5.14.4 (launcher 1.14.4), the latest 5.x, under the modules' JUnit 5 policy, and
  jython-ia (compile only) stays on 2.7.3.5, the version Ignition 8.3 declares.
- Gateway page: Redux Toolkit 1.9.7 → 2.15.0 and react-redux 8.1.3 → 9.3.1. Redux Toolkit is
  now bundled with the page instead of taken from the gateway, so the page's RTK Query runs on
  the core it was built for.
- Gateway page tooling: Babel 7 → 8, ESLint 8 → 10 with a flat config, @typescript-eslint 5 →
  typescript-eslint 8.74, TypeScript 4.9 → 6.0.3, Prettier 2 → 3 (the sources are reformatted
  to its defaults), webpack 5.113, babel-loader 10, css-loader 7, style-loader 4, sass 1.108,
  sass-loader 17, eslint-webpack-plugin 6, fork-ts-checker-webpack-plugin 9.2, rimraf 6,
  @types/react 18.3.32 and @types/react-dom 18.3.7. React stays on 18.3.1 and TypeScript on 6,
  as typescript-eslint, ts-loader and fork-ts-checker cannot use TypeScript 7.
- `yarn audit` is clear: react-router-dom is resolved to 7.18.7 (it comes only with the
  gateway's ignition-web-ui, is never bundled, and 6.x has two open advisories) and
  fork-ts-checker's minimatch to 11.0.9.

## [4.5.4] - 2026-11-13

### Fixed
- Join remote history's confirmation headed its list "files the remote branch has outside
  config/ that this gateway does not", though the list also held files this gateway has but does
  not version, and ran every file together in one paragraph. It now says the commit also deletes
  these files from the remote branch, in two groups (not on this gateway; on this gateway but not
  versioned), one file per line, in a box that scrolls on its own so the dialog fits a 1366x640
  window.
- After the remote's URL changed (the Configure versioning drawer, a mode override created or
  removed, or a project's remote URL set from the Designer), the old repository's
  remote-tracking branches stayed until the next Fetch, so for a moment the page compared this
  gateway with them and could offer Join remote history. A changed URL now drops that remote's
  tracking branches, and the page points origin at the remote record before it counts anything.

## [4.5.3] - 2026-11-13

### Fixed
- When renaming a local master branch failed, the toast showed JGit's own text ("Unexpected
  rename result LOCK_FAILURE"). Each rename failure now says what happened and what to do: the
  branch is locked by another git operation or a stale .lock file in .git, a branch with that
  name already exists, the name is not valid, master is gone or not checked out, or the
  repository folder cannot be written. JGit's text stays in the browser console and the log.
- Join remote history's confirmation did not list files the join removes from the remote branch
  although this gateway has them, because it does not version them (another gateway's
  `ignition.conf` or `users.json`): the commit dropped them, correctly, without saying so. They
  are listed now, marked as not versioned here.
- Join remote history moved this gateway's earlier commits off the branch with only the reflog
  holding them. They are kept at `refs/git-module/before-join`, and the Logs entry says so.

## [4.5.2] - 2026-11-13

### Fixed
- The Designer did not see an edit still open in an editor tab (a Perspective view changed in the
  Property Editor, for one) as unsaved, so pull, checkout, revert and merge abort went ahead and
  the reload threw it away. Open tabs are committed to the project before the check, as File >
  Save does, and the refusal lists them.
- Configure versioning scrolled inside itself at 1366x640. It now has three tabs, Delivery,
  Layout and Delete; Branch and Every sit side by side; what each delivery does is a tooltip on
  the "?" beside "How changes reach this gateway"; Sync — replace says "(overwrites local edits)"
  in the list; a long last-run message stops at three lines, the full text in its tooltip.
- The Designer History panel's Push button did not look disabled when the Git policy turns
  pushing off; it is now drawn faded.
- In the Combined layout, the Designer's checkout confirmations ran on one line wider than the
  screen; they wrap.

### Added
- Unit tests for the deployment-mode singleton record paths (read, save to a mode, Create and
  Remove Override).

## [4.5.1] - 2026-11-12

### Fixed
- Every "?" help button is drawn as a small circle, as the one beside Deliveries allowed was.
- A project's drawer on the Versioning page scrolled inside itself at 1366x640-768, cutting off
  "Every (seconds…)". It now has two tabs, Repository and Delivery; Branch and Every sit side by
  side; the explanations of "Keep this gateway's project properties" and "Authenticate as" are
  tooltips on their "?"; Sync — replace says "(overwrites local edits)" in the list instead of a
  line under it. Nothing scrolls at 1366x640, with deployment-mode definitions shown too.

## [4.5.0] - 2026-11-12

### Fixed
- Configure versioning showed a remote's saved Secret Provider reference blank when the
  definition loaded after it, so changing only the branch asked for the secret again. The saved
  reference is shown, and a save with it left blank keeps it; a new host still asks for it.
- A project's drawer showed its Credential as unpicked even when one was attached; it shows the
  signed-in user's credential for that project's remote.

### Changed
- Deployment-mode overrides now use the gateway's own Resource Definitions panel. The Policy tab,
  and the new **Remote** and **Runner** tabs, are the platform's settings page: Save Changes,
  "Select Definition to Configure", and the ⋮ menu's **Create Override**, **Move Definition** and
  **Remove Override**, as on Gateway Settings or a historian. Each project with a delivery gets the
  platform's row ⋮ on the Projects tab, and the project and credential drawers' menus gain Move
  Definition. The module's own "Save to" and definition picker are gone from those three records.
- The gateway repository's remote moved from Configure versioning to the **Remote** tab, and Runner
  access from the Credentials tab to the **Runner** tab. Configure versioning keeps delivery,
  layout and Delete versioning. Saves still go through the module, so a blank secret keeps the
  definition's, a new host asks again, and hosts are checked against the policy.
- The policy, the gateway remote and the runner settings are stored as platform singletons
  (`<collection>/com.operametrix.ignition.git/git-policy/` instead of `.../git-policy/policy/`).
  At start-up each one is moved, in core and every mode, then the config is rescanned; the
  versioned-policy `.gitignore` lines already cover the new place. If the move fails the policy
  reads as locked until it succeeds.
- The gateway's audit profile gets a row for an override created, moved or removed from the
  platform's menu too.
- The gateway repository's `.gitignore` keeps the module's own lines between
  `# >>> Git Integration` and `# <<< Git Integration` markers, and the never-versioned key and
  certificate lines in a second marked block that is always moved back to the end of the file.
  Module writes (initialise, layout switch, start-up updates, Git ignore tab ticks) change only
  those blocks, so lines you or another tool add outside them stay where they are. An existing
  file is converted once at start-up, in one commit of `.gitignore` alone.

### Added
- Join remote history lists, in its confirmation, the files on the remote branch outside
  `config/` (and `projects/` in the Combined layout) that this gateway does not have, which the
  join commit deletes from the branch.

## [4.4.5] - 2026-11-12

### Added
- Policy tab: a "?" beside each setting, on the page and in Edit policy, opens a short
  explanation of what it allows; the Audit log row's description moved behind one too.

### Changed
- A repository made before 4.2.0 that still sits on a lone `master` while its remote's branch is
  `main` is renamed to `main` by itself when the Versioning page first shows it (gateway
  repository and each project), with a line on the Logs tab. The page no longer reads
  "Remote sync (master → main)". When the policy turns branch changes off, the Rename button is
  offered instead; a delivery that follows `master` by name keeps it.

## [4.4.4] - 2026-11-12

### Added
- "Keep this gateway's project properties", per project, in the Projects drawer for Sync — replace
  and Runner — release. On (the default, and what every earlier version did) a replace puts the
  gateway's own `ignition/global-props/data.bin` back; off takes the branch's or the zip's, keeping
  the gateway's only when the incoming project has none. The run's log entry says which, and
  keeping properties that name no identity provider when the incoming ones name one logs a
  warning once per incoming file. `POST /delivery` takes `keepProjectProperties`.

## [4.4.3] - 2026-11-12

### Fixed
- Combined: a Designer's checkout of a branch or commit stashed the whole gateway repository,
  other projects' and config's uncommitted work with it. It is now refused, naming the files,
  while anything in the repository is uncommitted (files Ignition only reformatted do not count),
  as the page's branch switch is.
- A Designer pull, checkout, revert, merge abort or merge completion no longer throws away the
  Designer's unsaved edits: it is refused, listing them, until they are saved. Discarding one
  resource's changes drops only that resource's Designer edits. An edit still in an open view
  tab is not seen until the tab hands it to the project (switching tabs or saving does), so save
  before these actions.
- Discarding one resource from the commit panel deleted its whole folder when Ignition had
  written a new file into it (a view's `thumbnail.png`), removing the resource. Its tracked files
  now go back to the last commit and only its new files are deleted.
- Scheduled sync checks for uncommitted changes before fetching again, so a project with local
  work makes no network call every interval.
- Combined: a config auto-commit (or any config commit) while a Designer's pull was in conflict
  completed that merge as a gateway commit, dropping the remote's changes. No config commit is made
  while a merge, revert or cherry-pick is open; the auto-commit retries every 30 seconds, and page
  pulls, branch switches, restores, the layout switch and Join remote history are refused. A
  conflicted file is never staged.
- A merge left open (the Designer closed mid-conflict) can be finished again: a Designer pull or
  checkout offers the conflict dialog, and the Versioning header shows Merge in progress with
  Abort merge.
- A pull that stops on a conflict (Designer Abort, the page's Pull, a project sync) puts back only
  the files the merge wrote instead of hard-resetting the repository, which in Combined took every
  other project's and config's uncommitted work.
- A pull after an import no longer fails with a checkout conflict over files Ignition only
  reformatted, in any project (Combined) as well as the one pulling.
- A revert that stopped before writing anything no longer undoes files.
- A project's sync, its Designer's commit, pull, checkout and abort, and the page's branch switch
  now take the same lock, so a sync cannot merge into a project mid-commit. Fetches run before the
  lock.
- Sync now showed a green toast when the sync failed or did not pull; it now shows an error. It
  also refuses a project whose Sync delivery is off.
- Sync — replace in Combined reported "discarded 0 uncommitted changes" while it discarded
  projects' changes; it counts the whole repository.
- Update from remote on an initialised repository hard-reset over uncommitted changes; it is now
  refused, naming them.
- A gateway pull that switched branch before its merge failed said "nothing was changed"; it now
  says which branch the gateway is on.
- Combined: Push all branches from the Designer skipped the remote layout check; every branch is
  checked.
- The auto-commit hold keeps the later of two deadlines, and the SSH host-key fingerprint in a
  remote test is per call, not shared between two tests at once.
- Switching to Separate warns when a project's Sync delivery is on but its new repository has no
  remote.
- The History tab's Author column stays on one line.

### Security
- `POST /delivery` took the credential owner from the request body, so a WRITE user could make a
  delivery authenticate with another user's stored credential. Only the caller, or the owner
  already set, is accepted (403 otherwise).
- Saving the config remote with a different host and no new secret kept the old host's secret;
  it now asks for the secret again.

### Changed
- docs/LAYOUT.md and docs/MODES.md say plainly that in Combined any Designer user's pull,
  checkout, push and force push act on the whole gateway with the gateway's credential, and
  recommend turning off branches and force push in a Prod policy override. LAYOUT.md no longer
  says per-project remotes come back after switching to Separate without restoring history, and
  notes that stashes and unpushed commits stay in the archive.

## [4.4.2] - 2026-11-12

### Fixed
- A revert that failed (a conflict with later changes) discarded every uncommitted change in the
  project, not just its own; in the Combined layout, every uncommitted change in the project. It
  now puts back only the files the commit changed, and a revert whose files have uncommitted
  edits is refused before anything is touched.
- A revert straight after Pull and Import no longer fails with "conflicts detected": files
  Ignition only reformatted on import (same content as the commit) no longer count as edits.
- Switching to a branch whose saved uncommitted changes no longer apply keeps them in the stash
  (and says so on the Logs tab) instead of dropping them.

## [4.4.1] - 2026-11-12

### Added
- Designer actions now write the same audit rows as the gateway page: a pull, a checkout of a
  commit, a revert, and a remote linked, added, changed or removed (push, branch switch and
  credential changes already did).
- A row from a Designer names the Designer's host as the actor host and Designer as the
  originating context, instead of `gateway`.

## [4.4.0] - 2026-11-11

### Security
- A remote URL whose user name is a token (`https://ghp_…@github.com/…`) is refused, and remote
  URLs are logged and audited without their user part.
- Internal user sources' `users.json` (password hashes and their history) is never versioned, in
  every collection. Start-up untracks it in an existing repository in one commit and warns on the
  Logs tab: older commits still hold the hashes, so rotate those passwords if the repository was
  shared.
- Switching Combined → Separate is refused, naming the folder, when a project folder is a link or
  mount leading outside the data directory or sits inside another git work tree, so no `.git` is
  planted in someone else's checkout.

### Added
- **Add from repository** on the Projects tab: brings in a project the gateway does not have —
  repository URL, your credential, branch (the remote's default), project name (from the
  project's title) and an optional delivery. Cloned under `var/` first; refused without a root
  `project.json`, for a name already in use or a URL the policy refuses, and nothing is left
  behind on failure. Separate layout only.
- **Fetch** and **Pull** for the gateway repository beside Remote sync, and **Join remote
  history** for a remote branch another gateway started (no common history): this gateway's
  config is committed on top of the remote tip, and nothing on the gateway changes.
- Delete versioning keeps the saved remote unless *Also remove the saved remote* is ticked.
- A leftover `projects/<name>/.git` no longer blocks switching back to Separate for good: tick
  *Archive leftover .git folders*.
- **Audit log.** One row in an audit profile per essential action: a push (page or Designer), a
  delivery installed (sync or runner), a Pull that brought commits in, Join remote history, a
  project added from its repository, a branch switch, a layout switch, a restore or update from
  the remote, a policy change, a credential added or removed, a mode override created or removed.
  Each carries the user, project, branch and commit. Polls, fetches, auto-commits, per-file detail
  and refusals stay on the Logs tab only. **Policy › Audit log** picks the profile: by default the
  gateway's own (Security › General Settings), else Off. Writes run in the background and never
  hold up the git action; a failing profile is logged once.
- **Only deliver commits merged on GitHub**, a policy option, off by default and overridable per
  mode: deliveries (Sync — pull/replace for projects and the gateway repository, Runner — repo
  updates, and Add from repository) install a branch tip only when GitHub's web-flow key signed it
  and the remote is GitHub (`github.com` or a listed GitHub Enterprise host); the commit checked is
  the commit merged, with no second fetch. Others are refused,
  with one warning per tip on the Logs tab; the runner route answers 409. GitHub's keys are bundled
  in the module (docs/MODES.md); nothing is fetched at run time.
- Combined layout: the config ignore rules apply under `config/` only, so `!/projects/` alone
  re-includes projects and rules written under `projects/` work; `global-props/data.bin` is an
  ordinary Git ignore tick (excluded by default). Existing Combined repositories are updated once
  at start-up.
- Regression suite: audit rows for each essential action and none for a busy sync loop, and
  GitHub-merged-only refusing an unsigned tip and installing a signed one (a throwaway key stands
  in for GitHub's).

### Changed
- Shorter policy refusals ("Branch changes are off in Prod (Git policy).") on the page and in the
  Designer, and the loosened-policy warning ("Policy now allows more in Prod: push to remotes.").
- Versioning page: sentence case throughout (Configure versioning, Remote sync, Git ignore) apart
  from the platform's own labels; a row count beside each tab's title and a fade at the bottom of a
  table while more rows sit below; the Policy tab names where its settings come from once and
  colours a value red only when it is the less safe choice; Remove buttons in the platform's
  destructive style.

## [4.3.1] - 2026-11-11

### Security
- Testing a remote on the Versioning page followed an HTTP redirect, credential and all, to
  whichever host the server named. It no longer follows redirects, like every other remote
  operation since 4.3.0.
- A project's delivery could be saved under a name that is not a project name (`..`, `a/b`);
  it is now refused.

### Fixed
- Versioning page: the Configure Versioning drawer lost all its spacing (hints ran into the next
  label, Test connection touched Remove remote); the Branches graph cut off each commit's hash,
  author and age on a laptop screen instead of shortening the message; the layout drawer's
  restore-history tick stayed active when the policy refuses a layout switch; the checked-out
  branch's row now says Checked out instead of a greyed Switch button.
- Shorter page text: the header's "Push off in Prod", and the History, Credentials, Policy,
  credential and Configure Versioning hints.

### Added
- A regression suite (`test/regression/run.sh`, docs/TESTING.md) that runs the module on a
  throwaway gateway against TLS git servers in both layouts and three deployment modes.

## [4.3.0] - 2026-11-11

### Security
- **Designer calls act as the signed-in Designer user on the open project.** The user and project
  names a call carries are no longer trusted: credentials, ownership and commit authors come from
  the Designer session, and a Designer can only act on its own project. Attaching a credential to
  a remote (Designer, Projects tab, project setup) requires it to be your own.
- **Project names and file paths are checked.** A project name must be an Ignition project name
  and the project must exist; file paths in diffs, discards and conflict views must stay inside
  the project and repository, cannot name `.git`, and a symbolic link cannot lead outside. A
  working-tree diff reads at most 5 MB of a regular file, and the Versioning page only shows files
  the repository versions, never a key, certificate or local-config file even from history. In the Combined layout a path outside the project is accepted only for
  a file in merge conflict.
- **TLS certificates are verified.** Earlier versions turned certificate checks off in every
  repository they created. They are back on, and start-up turns them on in existing repositories
  (logged). A git server with a private CA needs that CA in the gateway's Java truststore
  (docs/TROUBLESHOOTING.md).
- **HTTPS credentials go only to their own host.** The host field is required and always binds
  the credential. A credential from an earlier version whose field was a label is bound at
  start-up to the one host its remotes use; otherwise it is refused until its host is set, and
  the gateway log says which. Moving a project remote to another host detaches its credential.
  The remote test only resolves a Secret Provider reference that a saved credential for that host
  already uses, and which provider secret a reference names is shown only with WRITE permission
  (`POST /secret-ref`). The GitHub token check only runs for credentials bound to github.com.
- **Remote URLs must be HTTPS or SSH.** Local folders, `file://`, `git://`, `http://` and targets on
  this machine or its link-local network (`localhost`, `127.x`, `169.254.x`) need the new policy
  setting **Insecure remotes** (off by default). A URL with a password in it is refused
  everywhere, and start-up removes such passwords from existing remotes (logged as a warning:
  enter them again as credentials).
- Remote URLs are read the way JGit reads them (`file:/x` is a local folder, `host:path` is SSH),
  and a host that is not a valid host name or IP address, or a URL an HTTP client would read
  differently, is refused. The allowed-hosts list and credential binding use the same reading.
- HTTP redirects are not followed, so a credential only reaches the remote's own host.
- A Git policy that exists but cannot be read is treated as locked, not as the permissive default.
  A delivery, restore, override or mode switch that loosens the effective policy is logged as a
  warning on the Logs tab and in the gateway log.
- Only a Designer session can make the module's Designer calls.
- Checkouts write symbolic links as plain files (`core.symlinks=false`), set on new and existing
  repositories.
- Legacy plaintext SSH keys are re-saved encrypted at start-up and the plaintext is no longer
  read.
- The data directory's `.gitignore` always ends with a fixed block that keeps keystores,
  certificates, `config/local`, `config/resources/local`, `ignition.conf` and key files out of
  the repository; no edit can re-include them. Tracked files it covers are untracked at start-up
  (earlier commits still hold them).
- Runner release: unpacks to at most 1 GB and 50,000 entries, and the `version` label is limited
  to 64 letters, digits and `. _ + -`. A bad runner token is logged once a minute per address.
- Listing Secret Provider secrets needs WRITE permission (`POST /secret-providers`, was `GET`). Errors shown on the page and in the Designer no
  longer name the gateway's install folders; the gateway log keeps the detail.
- History pages return at most 500 commits; fetch, push, pull and ls-remote time out after 60 s.
  In the Combined layout the Designer's pull fetches before taking the gateway repository's lock;
  in the Separate layout each project repository has its own lock.

### Changed
- Dependencies: JGit 7.8.1, Apache MINA sshd 2.20.1, slf4j 2.0.20 (and jcl-over-slf4j to match),
  commons-codec 1.23.0; web-ui React pins 18.3.1.
- Docs: a production checklist (docs/MODES.md) and why branch protection on the remote is the
  control for delivered branches (docs/AUTOMATION.md).

## [4.2.0] - 2026-11-10

### Changed
- **Overrides work like the platform's own resource pages.** Every overridable drawer (policy,
  config remote, credentials, a project's delivery, runner access) has the platform's kebab in its
  header: **Create Override** into any deployment mode created on the gateway, not only the active
  one, and **Remove Override**. Once a record has more than one definition, **Select Definition to
  Configure** picks which one the drawer edits and Save writes; the definition in use is marked
  "(active)". Lists say which modes override each record ("Overridden in Prod"), and a credential
  that only a mode has is listed too. Gateway: `POST /mode-override`, `GET /definition`,
  `/mode-reset` takes any mode, and `?saveTo=` any mode. The REST `resources/copy` path still works.
- **Projects: a Branches button on each versioned project's row** opens its branch graph
  directly. The Branches tab inside the Edit drawer is gone, so there is one way in.
- New repositories (the gateway repository, a project's local repository, the Combined →
  Separate split) start on the configured remote branch, else `main`, never JGit's `master`.
- Repository layout card: the restore-history option is the platform checkbox on its own row.

### Added
- **Rename local master to main**: a repository from before 4.2.0 whose one local branch is
  `master`, behind a remote whose branch is `main`, offers the rename (Versioning header for the
  gateway repository, the Projects Branch column for a project). Same commits, upstream kept.
- Branches with no remote say so, with a button to where the remote is set.
- **Existing repositories laid out another way are refused, not merged.** Before the gateway
  repository pushes or pulls (Remote Sync, Update from remote, the config follow, a Combined
  Designer push or pull), a branch with no `config/` at the top or with history unrelated to this
  gateway's is refused with the restructure steps; see docs/LAYOUT.md, "Using an existing
  repository". Nothing is pushed over it.

### Fixed
- **Pulling a branch whose remote branch was deleted** (merged on GitHub, then deleted) showed
  JGit's `RefNotAdvertisedException`. The Designer's pull now fetches with prune first and says
  "feature-1's branch on origin was deleted — usually because it was merged", offers **Switch to
  main and pull** (the remote's default branch, else the configured one, else main/master), and
  afterwards offers to delete the local branch when it is merged, or says how many commits it
  would lose. The sync timer, the runner and the gateway repository's follow log a plain warning
  and stay on their branch.
- Other raw JGit failures on pull, push and fetch read as plain sentences (credential refused,
  repository not found, host unreachable, …); the original is kept under Details in the Designer
  and in the browser console on the page.

## [4.1.0] - 2026-11-10

### Added
- **Git policy, per deployment mode.** A new `git-policy` resource (Versioning › Policy) says
  whether this gateway may push, force push, commit from the Designer, create/switch/delete
  branches and switch the layout, which deliveries it allows (Sync — pull, Sync — replace, Runner;
  Off always), and which remote hosts it may contact. The default is earlier versions' behaviour.
  Every path asks it: Designer RPCs, the page's routes (403), the sync timer, the config follow and
  the runner. Refused controls stay visible, disabled, with the reason. See docs/MODES.md.
- **Per-mode records.** The config remote, credentials, sync deliveries, runner access and the
  policy can be overridden per mode — from the page (**Save to: core | <mode>**, **Reset to
  core**, a "from core / from Prod" tag) or from Platform › Modes and `resources/copy`, which
  answered "COPY operation not allowed" before.
- The page header shows the deployment mode, and commits made by the gateway or the Designer
  while a mode is active end with a `Gateway-Mode: <mode>` trailer.

### Changed
- The Git policy is versioned with the config; every other record of this module still is not.
  New repositories ignore `**/com.operametrix.ignition.git/*` with
  `!**/com.operametrix.ignition.git/git-policy/`; an existing `.gitignore` has its one
  `**/com.operametrix.ignition.git/` line rewritten into those two once (marker
  `.git-module-policy-versioned`) and nothing else touched.

### Fixed
- The config repository pushed and fetched through `origin` in `data/.git/config`, set only when
  the remote was saved, while authenticating with the remote record the active mode resolved: after
  a mode change one mode's credential was sent to the other mode's URL. Origin is now set from the
  effective record (URL, branch, no push URL) before every push, fetch and pull.
- A credential is no longer sent to a host other than its own: the gateway remote's credential in
  Combined to a Designer-added remote elsewhere, an HTTPS credential to a host its host field does
  not name, or a saved credential tested against a URL on another host.
- The credential check no longer contacts a host the Git policy does not allow, nor sends an HTTPS
  credential to a host its host field does not name; saving the config remote checks its credential
  at once.
- Commit and revert emails come from the user's contact info again: on 8.3 the user-source lookup
  read an empty legacy table, so every Designer commit had no email.
- The Combined pull-guard refusal shows its whole file list in the Designer (the error dialog cut it
  off). The Credentials table scrolls in place so the tab fits 1366×640.
- A revert from the Designer is authored by the Designer user (with their email) instead of "ignition". The revert commit is rewritten in place with the same tree, parent and message, so nothing staged or dirty is touched in either layout.

## [4.0.0] - 2026-11-10

**Type:** MAJOR

### Added
- **Branches on the gateway page.** A commit graph (lanes, ref chips, HEAD, gone/merged/ahead/behind
  badges) beside a branch list, for each project (Projects tab, project drawer) and for the gateway
  config (Versioning page). In Combined it shows the gateway repository and dims commits that leave
  the project. The Projects list has a Branch column with ↑/↓. **Switch to this branch** changes the
  branch from the page: refused with the file list when there is uncommitted work, or when a sync or
  delivery follows another branch; it then loads the result and logs a `checkout` event with the
  signed-in user. An open Designer reloads the project within ten seconds, or, with unsaved edits,
  says to save or discard them and update.
- **Branch clean-up in the Designer.** The local branch list marks branches `[gone]` (deleted on
  the remote), `[merged]` and `↑N` (commits on no remote), and the sync branch shows as protected.
  **Clean up…** fetches, then offers every gone or merged branch, ticked, and deletes the ones you
  keep ticked.
- **Repository layout: Separate or Combined.** Separate is every earlier version's layout and stays
  the default. Combined keeps config and every project in one repository at the data directory.
  Designer commits, diffs, history, reverts and badges stay limited to the project's folder;
  branches, pull, push and the remote become gateway-wide, and a checkout reloads config and every
  changed project. Switch either way from **Configure Versioning › Repository layout**; refused
  while anything is uncommitted. Going Combined archives each project's `.git` under
  `var/git-archive`; going back can restore it.
- **Gateway delivery: Sync — pull and Runner — repo updates** (Combined only), beside Sync — replace.
  In Combined a project's own delivery is Off or Runner — release; a release and a project delete
  are committed for that project's folder.
- **Remote Sync pushes the checked-out branch** to its upstream — the first time, the home branch to
  the configured branch and any other to its own name — never another branch onto the configured
  one. The button and the result name both branches.
- **RPC:** `getRepositoryLayout`. **REST:** `POST /layout`; `/status` and `/projects` carry `layout`.

### Changed
- **Delete is safe by default.** An unmerged or unpushed branch is refused with the commit count;
  **Delete anyway** overrides that. The checked-out branch and the branch a scheduled sync follows
  are never deleted (in Combined, the branch the gateway delivery follows). Before, anything but
  the current branch was force-deleted after one prompt.
- **Fetch prunes.** Branches deleted on the remote leave the remote list on the next fetch (Designer
  fetch, scheduled sync and the config repo's fetches).
- **RPC:** `deleteBranch` takes a `force` flag and returns a refusal as text; new
  `getLocalBranchInfo` and `cleanupBranches`. `getLocalBranches` is unchanged.

### Fixed
- **A scheduled or runner pull that hits a merge conflict is undone.** It used to leave conflict
  markers in the project's files and the repository mid-merge, so every later sync refused.
  `/runner-sync` now answers 500 with `ok: false` for a failed pull, as it does in Combined, so the
  workflow step fails.

## [3.11.3] - 2026-11-04

**Type:** PATCH

### Fixed
- **Deleting a project now removes the module's records for it**: its repo, user and remote
  credential records, its scheduled sync and its runner delivery. They used to stay behind, so the
  sync failed on every tick, the Credentials tab reported the credential's link to the project as
  broken, and a project later created under the same name inherited the delivery and credential.
  Projects deleted while the module was not running are cleaned up at its next startup.
- **Renaming a project is handled as a delete.** Ignition's rename builds the project in a new
  folder and deletes the old one, `.git` included, so the renamed project shows as not versioned
  and has to be linked again from the Projects tab.
- **Linking a project from the Projects tab is one request.** The drawer used to clone, then save
  the delivery in a second call, so leaving the page while it said "Saving…" left the project
  linked with Delivery Off. The gateway now sets the delivery as part of the init.

## [3.11.2] - 2026-11-04

**Type:** PATCH

### Fixed
- **Putting a project under version control from the Projects tab now clones the Branch you set.**
  It always cloned the remote's default branch and only recorded the Branch afterwards, for the
  sync. A branch that is not on the remote now fails with the list of branches that are.
- **A branch without `project.json` at its root is refused before anything on disk changes.** The
  clone cleans and hard-resets the project folder, so such a branch wiped the gateway's project,
  dropped it from the Projects list and left no way to edit it. The project and its records are
  now left as they were.
- **Saving a pulling delivery for a folder with no root `project.json` says so,** instead of
  reporting that the project has no remote.

## [3.11.1] - 2026-11-03

**Type:** PATCH

### Security
- **SSH host keys are now checked (trust on first use).** Every SSH connection used to accept any
  host key, so a server could be impersonated without a trace. The first connection to a host and
  port now records its key in `<data folder>/var/git-module/known_hosts` (outside the config
  repository, so it is never committed); a later connection that presents a different key is
  refused, with an error naming the host and both SHA256 fingerprints. The Configure drawer's
  connection test shows the server's fingerprint so it can be checked against the server. Existing
  SSH remotes record their key on their next connection, so that first connection is still
  unverified. To accept a rebuilt server's new key, delete its line from the `known_hosts` file.

## [3.11.0] - 2026-11-03

**Type:** MINOR

### Security
- **Ed25519 signature-malleability advisory (GHSA-p53j-g8pw-4w5f) no longer applies.** The module
  bundled `net.i2p.crypto:eddsa` 0.3.0 through `org.eclipse.jgit.ssh.apache` 6.10.1, and eddsa has
  no patched release. JGit 7.8's SSH artefact does not depend on it, so the jar is gone from the
  `.modl`.

### Fixed
- **The "Remote" chip on the History tab failed WCAG AA contrast.** Its text was dark blue on a
  solid blue fill (1.49:1); it is now white (4.62:1). The same fix applies to the rename and copy
  chips in an expanded commit.

### Changed
- **JGit 6.10.1 to 7.8.0** (`org.eclipse.jgit` and `org.eclipse.jgit.ssh.apache`), with Apache MINA
  sshd 2.14.0 to 2.19.0. No source changes were needed. With eddsa gone, Ed25519 SSH keys are
  handled by the JDK; no BouncyCastle jar is bundled. Tested on an 8.3.10 gateway against Gitea
  28.3.0: init, commit, push and pull over HTTP with a password, and push and pull over SSH with
  Ed25519, RSA and ECDSA keys, all succeed; an unregistered key and a wrong password are refused.
  SSH host keys are still accepted without verification, as before.

## [3.10.2] - 2026-11-03

**Type:** PATCH

### Security
- **Bundled web dependencies updated for Dependabot alerts.** The Versioning page bundles `qs`
  (6.17.1; GHSA-4mjr-xmp4-gh2g, GHSA-x5fp-wj9c-mxmx, GHSA-6pq8-jhm2-2vcw) and `react-router-dom`
  (6.30.6; GHSA-jjmj-jmhj-qwj2), both now past their medium advisories. The webpack build tooling
  moved to current majors (webpack 5.112.2, webpack-dev-server 6.1.0, webpack-cli 7.3.1), and a full
  `yarn upgrade` cleared the other build-time alerts. The web build now downloads Node 24.22.2
  (was 18.0.0), which the updated tooling needs. No behaviour change.
- **Still open:** two medium react-router advisories (GHSA-wrjc-x8rr-h8h6, GHSA-337j-9hxr-rhxg) are
  fixed only in react-router 7. `@inductiveautomation/ignition-web-ui` pins `react-router-dom` at
  `^6.30.4`, so the page stays on 6.30.6 until Inductive Automation moves. Also open: minimatch
  (GHSA-g3hv-75wg-m249) and deepmerge (GHSA-gcqx-w48m-w2h4), build-time only.

## [3.10.1] - 2026-10-13

**Type:** PATCH

### Fixed
- **The Git Ignore tab showed everything under `config/` as excluded.** Its rule matcher tested
  the root rule `/*` against each file's own name as well as its path, so every file at every
  depth matched it and `!/config/` never re-included them. Only the tab was wrong: the repository
  went on versioning `config/` as before. A rule that starts with `/` now applies at the root only.

## [3.10.0] - 2026-10-13 — withdrawn, use 3.10.1

**Type:** MINOR

### Added
- **The gateway config repository can follow a branch.** In Configure Versioning, Delivery is Off
  (the default) or Sync — replace, with a branch and a check interval (30 seconds or more, 300
  by default). On each interval the gateway fetches the branch and, if it moved or the config no
  longer matches it, makes the config match it exactly: local commits and uncommitted changes are
  discarded, files the branch dropped are removed, a branch moved backwards is followed, and a
  settings rescan applies the result with no restart. Gitignored runtime files are never touched.
  Each run is a Logs entry with the commit applied and how many local commits and changes were
  discarded; Sync now runs it on demand. The auto-commit is held while it runs, so nothing is
  committed on top of the branch. Needs a config remote; the setting is kept in the
  repository's `.git/config`, outside the versioned files.
- A new config repository ignores this module's own records (credentials, remotes, deliveries),
  which belong to the gateway they were set on. An existing repository keeps its own `.gitignore`.

## [3.9.12] - 2026-10-12 — withdrawn, use 3.10.1

**Type:** PATCH

### Fixed
- **The config repository versions only `config/` by default.** 3.8.0 staged everything
  `.gitignore` did not exclude and added a fixed list of data-root files, which missed what other
  modules keep there — upgrading a gateway with the Python3 and Playwright modules committed
  29,000 files (their CPython and Chromium installs). `.gitignore` now excludes the data root
  apart from `config/`; tick a root path on the Git Ignore tab to version it. On upgrade the rules
  are added above the Versioning page's own section, so paths already ticked on stay versioned,
  and whatever they exclude is untracked in one commit. History keeps those files' objects; a
  repository that needs the space back has to be rewritten.

## [3.9.10] - 2026-10-12

**Type:** PATCH

### Changed
- The Projects drawer's Delivery list shows every option. Without a remote, Runner —
  repo updates, Sync — pull and Sync — replace are listed but disabled rather than
  hidden, so it is clear they exist.

## [3.9.9] - 2026-09-25

**Type:** PATCH — accessibility (WCAG 2.1 AA)

### Changed
- The Versioning page and its drawers now meet WCAG 2.1 AA: every field's visible
  label is programmatically associated with its control (Search, Jump to,
  Credentials and Project forms, the raw `.gitignore` editor); a visible focus
  ring reaches every control, including the Configure Versioning and per-item
  settings drawers; the Remote/Local and per-file-change chips, and the outlined
  and link-styled buttons, now meet 4.5:1 text contrast; a locked row in the Git
  Ignore tree dims its icon and checkbox rather than its already-legible text.
  A handful of platform-drawn controls with no naming prop of their own (the
  gateway's header logo, the History table's page-size selector and row-expand
  button, the raw `.gitignore` editor's resize handle) are recorded as
  exceptions in `a11y.json`.
- The Designer's git popups gained keyboard mnemonics on their buttons, and the
  status bar's branch button gained a tooltip.

## [3.9.8] - 2026-09-21

### Added
- **Navigation for the Git Ignore tree.** A search box finds a file or folder anywhere under the
  data directory (a walk, capped, that says so when it stops early); **Jump to** opens one
  top-level folder on its own; **Show excluded** hides everything that is not versioned; and
  **Expand** / **Collapse** open three levels of versioned folders or shut them all. Expand skips
  excluded folders, so it never fetches `logs/` or `db/`.

- **A help button on Git Ignore** explains what is left out of the repository and why — runtime
  state, anything particular to one machine, and the project folders. It describes kinds of file
  rather than naming them, so an Ignition upgrade cannot make it wrong.

### Changed
- **Credentials has its own Last checked column.** It was squeezed under the expiry date, where it
  read as part of it. It shows the date too once the check is older than today.
- **The Git Ignore page leads with one line.** The legend moved under the tree and shows the marks
  themselves — a tick, an empty box, a dash — instead of naming them, and the explanation moved
  into the help button. The tree, not the prose, now fills the page.
- **Long lists scroll in their own box, sized to the window.** Gateway History and Projects ran the
  gateway's content pane off the bottom of a laptop screen; both now keep their page header and
  actions in place, and a bigger screen gets more rows rather than more empty space. Table headers
  stay put while the rows scroll.
- **Table action buttons are spaced.** Check, Edit and Remove were touching.

## [3.8.0] - 2026-09-21

### Changed
- **`.gitignore` is the only thing deciding what the config repository versions.** The module also
  staged a hard-coded scope of `config/`, so a data-root file nothing ignored — `gateway.xml`,
  `ignition.conf`, `modules.json` — was silently never committed, and the tree had to hide it.
  Staging is now plain git. Upgrading adds explicit rules for those paths, so **the committed set
  does not change**; tick any of them on the Git Ignore tab to start versioning it.
- **The Git Ignore tree shows the whole data directory**, rooted where the repository is, with
  `config/` expanded. Every row can be ticked.
- **No more strikethrough.** A path that is not versioned is unticked and greyed, with its reason
  on the right.
- **Saving on the Git Ignore tab commits straight away.** The auto-committer only listens for
  config *resource* changes, so a `.gitignore` edit used to sit uncommitted until something else
  happened to commit.

### Fixed
- **A fine-grained token's scope is no longer guessed from `GET /user/repos`.** That endpoint
  returns every public repository the account can see plus the granted private ones, so a token
  scoped to one repository was reported as fifteen. The row now reports only what GitHub will
  vouch for, and **Reaches** carries the measured truth.

## [3.7.0] - 2026-09-21

### Changed
- **A delivery is only ever what someone chose.** 3.5.0's upgrade handed Runner — release to every
  project folder on a gateway whose runner was on, including projects that were not versioned, so
  the Projects tab showed a delivery for everything. Upgrading to 3.7.0 clears them once — every
  runner mode forgotten, every scheduled sync disabled, reported in the gateway log and on the Logs
  tab — and nothing is ever assigned again. Re-pick each project's delivery on the Projects tab
  after upgrading. Gateways that never had runner access configured are left alone: nothing could
  have been assigned on them.
- **The Git Ignore tab says what it is showing.** A legend for the marks the tree uses, and every
  struck-through row now gives its reason — "excluded here", "excluded by <rule>", "excluded with
  its parent" or "everything inside is excluded". Before, a row excluded by its own `.gitignore`
  line showed no reason at all. The heading matches the tab, and an empty folder says so.
- **Credentials**: the "Repositories" sub-heading is gone, Add credential sits in the page head.

### Added
- **The module version is on the page**, under the title on every tab, so a screenshot says which
  build a gateway runs.
- **Credential scope.** Each GitHub credential says what its token may touch at all: a classic
  token reports its scopes and is flagged as reaching every repository its account can, a
  fine-grained token reports the repositories it was granted. That is a different question from
  Reaches, which is what this gateway uses it for.
- **The check reports failures.** A refused or unreachable host, a timeout or a broken remote is
  shown in place of the expiry instead of the same dash that means "not asked", Check gives a
  toast and a per-row spinner, the time of the last check is shown, and network calls time out
  after 10 seconds. An unused credential reads "No project uses this yet" and its token is still
  tested.

## [3.6.0] - 2026-09-18

### Added
- **Credentials show when a token expires and what it can reach.** For each repository
  credential: the GitHub token's expiry date (amber within 14 days, red once expired or refused),
  the account it belongs to, and each project — and the gateway config repository — it can read
  or push. A fine-grained token carries none of this, so the gateway asks the host: on save, when
  attached to a project, daily, and on **Check**. The push test only asks whether a push would be
  accepted; nothing is sent.
- **Edit a credential in place** — replace an expiring token, or change the username or host,
  without re-pointing the projects that use it. A blank secret keeps the stored one.
- **The Projects tab flags a credential problem** in the State column: expired, refused, cannot
  read the remote, or expiring within 14 days.

## [3.5.0] - 2026-09-18

### Changed
- **Delivery is set per project, on the Projects tab, and is opt-in.** Each project has one
  delivery — Off, Runner release, Runner repo updates, Sync pull or Sync replace — chosen in its
  drawer with Save. **Off refuses the runner**: a release or repo update for a project not set to
  it, or for a project that does not exist on the gateway, is answered 409. Before, the tick box
  and token let a workflow install any project name it sent, including creating new ones.
- **Upgrading keeps existing deliveries working:** once, projects the runner could already
  deliver to (runner on, no choice made, no sync) are set to Runner release.
- **The Automation tab is gone.** Runner access (the tick box and token) is a section of
  Credentials; the event log is the Logs tab. The runner test command and the push-or-pull
  comparison are in the README. History is now **Gateway History**, Excluded files **Git Ignore**.
- Every edit opens a side drawer with Save and Cancel; nothing saves on a click.

### Removed
- The runner setup checklist, the workflow scan and "runner last called".

## [3.4.2] - 2026-09-18

### Fixed
- **Ignition's own reformatting no longer counts as local changes.** Importing a project makes
  the gateway rewrite every `project.json` and `resource.json` in its own format — no final
  newline, an apostrophe escaped, `"parent": ""` added, a resource's file list reordered — with
  identical content. A repository written by anything but Ignition then showed every such file
  modified straight after a clone or sync: the Projects tab reported dozens of uncommitted
  changes, Replace reported overwriting them, and **Pull refused every sync from then on**. A
  modified JSON file whose parsed content equals the commit's is now not a change, and Pull
  restores those files before it merges.

## [3.4.1] - 2026-09-18

### Added
- **Scheduled sync has a Replace mode.** Pull (the default, and what every existing sync keeps)
  fast-forwards and refuses while anyone has local changes. Replace makes the project match the
  branch exactly, as a release does: files the branch dropped disappear, uncommitted edits are
  overwritten and reported in the Event log, a branch moved backwards is followed — a rollback —
  and the gateway's own project properties (`ignition/global-props/data.bin`) are kept. Pointed at
  a branch that holds built releases, it installs a release with no runner.

### Removed
- **The runner tab no longer saves a gateway address.** The gateway never used it — it only
  filled in the check command — while deploys go wherever the workflow, or the promotion tool
  that starts it, says. Two places holding one address let a changed setting look like it
  steered a deploy when it did not. The check now has its own unsaved address field, starting
  at the one the page is open on. A settings resource saved by an earlier version loads with
  the old address ignored.

### Fixed
- **Scheduled sync set to a branch other than the one checked out** pulled that branch into the
  checked-out one, and — because it compared against a local branch that never existed — pulled,
  imported and rescanned the project on every interval, logging a sync each time with nothing
  changed. Sync now switches the project to the branch it is set to follow (only ever with no
  uncommitted changes, which it already refused) and fast-forwards it from there. This is what
  lets a gateway follow a branch of its own that a promotion tool moves.
- A remote branch that moved **backwards** (force-pushed, e.g. a rolled-back promotion) no longer
  counts as a sync on every interval. Sync reports it as not applied — it never resets a project.

## [3.3.0] - 2026-09-18

### Changed
- **One look across every tab.** The page now takes colour and weight from the gateway's own
  tokens and declares its type scale, spacing, radius and monospace stack once. Headings, hints,
  tables, button rows and status colours are one style each, where there were up to four. Hints
  are 13px everywhere (some were 11px), secondary grey text meets WCAG AA contrast, and every
  table scrolls in place rather than widening the page. History gained the same header as the
  other tabs.
- **The runner tab has one Save.** The gateway address sits in step 1 with *Accept requests*;
  the check at the bottom uses the saved address.
- The Help tab says how to promote to a gateway **without a runner**: give it a branch of its own
  and point Scheduled sync at it. Its credentials table no longer lists committing a workflow.

### Removed
- Everything 3.2.4 stopped showing: the runner install-script and example-workflow generators,
  the `POST /runner-workflow` route that committed a workflow, and nine unread fields of
  `GET /runner`. Only the check command is still generated.
- The runner's `labels` setting. The gateway never read it; a runner resource saved by an
  earlier version still loads, with that field ignored.

## [3.2.4] - 2026-09-17

### Changed
- **Actions runner steps 4 and 5 are now checklists.** Installing a runner and writing a workflow
  happen on GitHub, not in this module, so the tab says what each needs — a runner that can reach
  the gateway with a label of its own; a workflow whose `runs-on` names it, sending the token to
  the release or sync route — and leaves the commands to GitHub. The scope choice, the generated
  install scripts, the example workflow, the commit-the-workflow button and the labels field are
  gone. Runner and workflow detection stay. The gateway address now sits with the check command,
  the only generated text left.

## [3.2.3] - 2026-09-16

### Fixed
- **Changing a project's delivery left the Projects tab showing the old one** until the whole page
  was reloaded: switching tabs is not a remount, and the runner save invalidated only its own
  cache. It now invalidates the projects cache too, and giving a project a repository or a remote
  invalidates the runner's, since that is what gates Repo updates.

### Changed
- The Projects tab's Automation column reads `Runner · not chosen`, greyed, where it previously
  said `Runner · either`. The column describes the project's own configuration, and an enabled
  runner with no delivery chosen is something still to set up, not a setting.

## [3.2.2] - 2026-09-16

### Fixed
- **The delivery radio showed a default as though it were a choice.** A project nobody had chosen
  for rendered with *Release* selected, so it looked settled — and because clicking the option
  already shown fires no change event, the setting could not be reached at all. Both the radio and
  the project table now show what was actually chosen, with *Not chosen* and a note saying both
  routes are accepted until one is picked. The Projects tab was already reporting this correctly
  as `Runner · either`, which is how the discrepancy surfaced.

## [3.2.1] - 2026-09-16

### Added
- **An Edge section in the help tab**: what to do where this module cannot be installed — the runner
  is unchanged, but the release is copied into `data/projects/<project>/` under the name Edge
  itself carries, owned by the gateway user, and applied by a restart, since Edge has no project
  import.
- **An Automation column on the Projects tab**: whether a runner delivers to each project and as
  what (`Runner · Release`, `Runner · Repo updates`), plus any scheduled sync and its interval.
  A delivery chosen while the runner is switched off reads as `Runner off (…)`, and a project on
  an enabled runner that nobody has chosen a delivery for reads as `Runner · either`, because
  both routes answer for it.

## [3.2.0] - 2026-09-16

The Actions runner tab stops asking for work that is already done, and says which values the
gateway actually acts on.

### Added
- **A "Which should I use?" tab** on Automation: push (a runner) against pull (git-sync, which
  this module already provides as Scheduled sync and Repo updates); which delivery modes need git
  credentials on the gateway and which need none; and why a job with the wrong labels queues for
  ever without erroring.
- **Runner scope.** The install commands can now register a runner against the whole
  organisation, not only one repository — the right answer whenever more than one repository
  deploys to a gateway. Previously only the repository form was generated.
- **Detection instead of instructions.** Step 4 reports when a runner last called this gateway and
  collapses the install material; step 5 lists the workflows already in the project's repository
  and says whether any of them already calls a gateway, so a second workflow is not added beside
  one that works.
- Live preview: the generated commands follow the address and labels as they are typed.
- **The delivery choice is now enforced.** A release upload to a project set to *Repo updates* is
  refused with 409, and a pull request to one set to *Release* likewise, instead of quietly doing
  the other thing. A project nobody has chosen for still accepts either, so an upgrade changes
  nothing until a choice is made.
- **A table of every project and its delivery**, so a configured gateway looks configured. The
  project select chooses what to edit and is deliberately not remembered, which read as a setting
  that had been lost.

### Changed
- **Linux, macOS and Windows snippets are tabs**, opening on the platform the page is being read
  on, instead of three stacked blocks.
- **The gateway address and runner labels moved out of step 1** and are labelled as values used
  only to generate the commands. The gateway reads neither when a runner calls; the whole of what
  it acts on is *Accept requests from a runner* and the token.
- The example workflow is collapsed behind a disclosure and carries comments naming the three
  values that must agree, because a repository that already deploys should gain one step rather
  than a second workflow.

## [3.1.0] - 2026-09-15

The Actions runner can now install releases, not only pull a branch.

### Added
- **Release delivery.** A workflow uploads a project export zip to the new
  `POST /runner-release?project=<name>&version=<v>` route, authenticated by the runner token. The
  gateway replaces the whole project with it (files dropped from the release disappear), keeps the
  project's git repository and its project properties, and applies it without a restart. The
  project needs no repository on the gateway. Uploads are capped at 256 MB, and a zip with an entry
  outside the project folder or without `project.json` at its root is refused.
- A per-project delivery choice on the Actions runner tab: **Release** or **Repo updates**.
- A generated release workflow (`.github/workflows/ignition-release.yml`, on a `v*` tag) with Linux,
  macOS and Windows steps, and a release-mode reachability check that installs nothing.
- A macOS runner install snippet (the Apple-silicon build).

### Changed
- **Repo updates no longer needs a Scheduled sync record.** Without one it pulls the project's
  checked-out branch from its remote, with the credential that remote already uses.
- **No project is pre-selected.** Until one is chosen every snippet shows placeholders, so an
  example never carries a real project name or repository.
- The gateway address starts as the address the page is open on.

## [3.0.1] - 2026-09-15

### Fixed
- History tab footer no longer shows "Showing 0 of 0 items" beside a full commit list.

## [3.0.0] - 2026-09-14

### Removed
- Event delivery (project-library/Gateway-Event dispatch of git operations) and outbound triggers (HTTP calls on a matching event, with GitHub presets) — both were a second channel for information the Designer and a GitHub remote already report.
- Routes `POST /automation`, `/automation-test`, `/trigger`, `/trigger-remove`; the `fetch`/`checkout`/`branch`/`revert` event types, which were advertised but never fired.

### Changed
- The Automation page states plainly that everything on it pulls changes in; pushing happens in the Designer or via Remote Sync.
- Event log's Delivery column is replaced by Details, which carries the remote name; Clear now also resets the event/failure counts.
- The Actions runner tab warns when the selected project has no Scheduled sync record, and disables *Commit the workflow* until one exists.
- The runner tab and generated workflow support Windows (PowerShell) runners alongside Linux; runner version is 2.337.0.
- Runner labels with spaces are normalised before reaching `config.sh`/`config.cmd`.

### Upgrade
- On first start, the gateway deletes the retired `git-automation`, `git-trigger` and `git-webhook` resources as one config-repository commit. Rotate any token ever typed into a trigger's headers — it remains readable in that repository's history.

### Breaking
- Any saved trigger or event-delivery handler stops working; there is no migration.

## [2.18.0] - 2026-09-10

### Fixed
- The generated workflow trigger now reads the project's own branch instead of hardcoding `main` (project-init creates `master`), which previously produced a workflow that never fired and never errored.

### Added
- A credential can be attached to a project's remote from the gateway page (`POST /project-credential`), not only from the Designer's Remotes popup.

## [2.17.0] - 2026-09-10

### Added
- *Commit the workflow to the repository* writes, commits and pushes `.github/workflows/ignition-sync.yml` itself; it refuses to overwrite a differing existing workflow and reports `unchanged` rather than making an empty commit.

## [2.16.0] - 2026-09-10

### Added
- Actions runner tab: generates the `config.sh` registration command, workflow YAML and reachability check for a GitHub Actions self-hosted runner, and opens `POST /runner-sync` (bearer-token authenticated, 64 KB body cap, 404 until a token is generated) for the runner to call. Runs even when the project's scheduled sync is off.

## [2.15.0] - 2026-09-10

### Fixed
- Form fields on the Versioning page had no visible label (the platform's `TextInput`/`SelectInput`/`TextArea` render `label` into an opacity-0 legend); `web-ui/src/pages/GitConfig/fields.tsx` paints the label above the control instead.

### Documentation
- Recaptured the Automation, Projects and Excluded files screenshots, and brought `CLAUDE.md` back in line with the current resource types, routes and automation feature.

## [2.14.0] - 2026-09-09

### Removed
- The inbound GitHub webhook added one release ago: it authenticated and pulled correctly but could never receive a delivery from GitHub on a gateway GitHub cannot reach. Scheduled sync is again the only inbound path; see `docs/AUTOMATION.md`.
- The `details` dictionary on events, which only the webhook ever populated.

### Kept from 2.13.0
- Non-ASCII in an event no longer stops delivery; script and trigger delivery no longer take each other down; opening *Add credential* no longer crashes the page; the image tree-walk export and per-project image folder.

## [2.13.0] - 2026-09-09

### Added
- Inbound GitHub webhooks: HMAC-authenticated, replay-rejected, fast-forwarding the matching project on `push`/`workflow_run`.
- Events carry a `details` dictionary for fields without a column of their own.

### Changed
- A project versions one named image folder; export now walks the full image-store tree instead of writing one empty file (the store is a tree, and the old code only read its top level). Import still merges.
- Images can be snapshotted from the gateway page, not only from the Designer's Commit panel.

### Fixed
- A non-ASCII character (accented letter, curly quote, em dash) in a commit message no longer stops event delivery.
- A failure in one delivery path (script vs. outbound trigger) no longer takes the other down.
- Opening *Add credential* no longer crashes the page (the platform's `Radio` is a radio group, not a single control).
- `${…}` placeholders now accept dots, so `${details.conclusion}` resolves.

### Known
- Field labels on these tabs are not painted (platform `TextInput`/`SelectInput` render `label` into an invisible legend); recorded in `docs/TROUBLESHOOTING.md`, along with a macOS JDK accessibility bug that can crash the Designer during a pull.

## [2.12.6] - 2026-09-09

### Changed
- Importing images now merges instead of clearing the gateway's whole image store first, and skips an image already present with identical bytes.

## [2.12.5] - 2026-09-09

### Fixed
- Cloning a project with no `images/` folder no longer wipes the gateway's image library; the import now no-ops in that case, matching tag/theme import.

## [2.12.4] - 2026-09-09

### Fixed
- Cloning a project new to this gateway no longer fails with "exists but is not empty"; it is now adopted from disk by a scan instead of an import call that refuses a non-empty directory.

## [2.12.3] - 2026-09-09

### Fixed
- A resource deleted on the remote no longer survives a clone; checkout cleanup now sets `setCleanDirectories(true)`.

## [2.12.2] - 2026-09-08

### Fixed
- Dropdown selections now save correctly (`SelectInput.onChange` returns MUI's event, not the chosen value); a malformed request now produces a useful error instead of an opaque 500.

## [2.12.1] - 2026-09-08

### Fixed
- Dropdowns render instead of blanking the page (`SelectInput` takes `values`, not `options`), including the Credentials and Projects tabs' secret/credential pickers.

## [2.12.0] - 2026-09-08

### Added
- Automation tab: git events (commit/push/pull/checkout/branch/revert/auto-commit) delivered to a project-library function or Gateway Event handler; outbound triggers with GitHub presets; scheduled sync with a dirty-tree refusal; an event log.

### Fixed
- `checkoutRemote` now honours the remote it was given instead of hardcoding `origin`.

## [2.11.1] - 2026-09-08

### Fixed
- An init that failed part-way no longer strands a project on an unborn branch; a `.git` with no HEAD is now completed or cleaned up, and Pull on such a repository finishes the clone instead of attempting a merge.

## [2.11.0] - 2026-09-08

### Added
- Credentials tab (SSH keys, HTTPS credentials) and Projects tab (every project's git state, initialise/clone/remote without a Designer), both usable before any project versioning is set up.

### Fixed
- The page no longer hides the Credentials/Projects tabs behind "config versioning is not initialized".

## [2.10.0] - 2026-09-08

### Changed
- The Changes list and Project Browser badges refresh on save instead of waiting for the next poll tick.

## [2.9.0] - 2026-09-08

### Fixed
- Change badges no longer overlap the resource name.

## [2.8.0] - 2026-09-07

### Fixed
- A nested git repository under `config/` is no longer reported as a config change.

## [2.7.0] - 2026-09-07

### Changed
- Excluded files tree is rooted at `config/`, sized to its content; module renamed to "Git Integration".

### Fixed
- Commits stage exactly the paths the change list reports, not the whole data directory.

## [2.5.0] - 2026-09-07

### Fixed
- Badges keep rendering after the first commit of a Designer session (drawn by a border instead of the platform's badge collection).

## [2.4.0] - 2026-09-07

### Added
- Deleted resources show as a red badge rolled up onto the ancestor folder.

## [2.3.0] - 2026-09-07

### Added
- Change badges in the Designer's Project Browser; Excluded files tab on the gateway Versioning page.

### Fixed
- `initRepo` no longer races the tag value store (`*-wal`/`*-shm` now ignored).

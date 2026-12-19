import { GitCmd } from "./gitCommand";
import { ResetMode, UncommittedChange } from "./GitConfig.service";

// The git commands that do what each page action does, typed at the repository's root. Traced from
// the gateway's JGit calls (4.11.0); where the gateway does more than git
// would, the note says what. Paths are the repository's own: in Combined a project's resources sit
// under projects/<name>/.

export const repoPrefix = (combined: boolean, project?: string) =>
  combined && project ? `projects/${project}/` : "";

// The practice project is always its own repository, in either layout.
export const PRACTICE = "Git_Practice";

// Whether a project (or, with none, the config) is in the gateway repository.
export const combinedFor = (layout: string | undefined, project?: string) =>
  layout === "combined" && project !== PRACTICE;

const withPrefix = (prefix: string, paths: string[]) =>
  paths.map((p) => prefix + p);

export const fetchCmd = (remote: string, pruneMerged = false): GitCmd => ({
  lines: [["fetch", "--prune", remote]],
  note: pruneMerged
    ? "Then deletes each local branch the remote deleted whose commits are already in the default branch (git branch -d <branch>)."
    : undefined,
});

export const pullCmd = (
  remote: string,
  branch: string,
  ffOnly: boolean,
  resolve = false,
): GitCmd => ({
  lines: [
    ["fetch", remote, branch],
    ["merge", ...(ffOnly ? ["--ff-only"] : []), `${remote}/${branch}`],
  ],
  note: resolve
    ? "Refused while anything is uncommitted. A conflict leaves the merge open to resolve on this page."
    : "Refused while anything is uncommitted. A conflict is undone (git merge --abort) and nothing changes.",
});

export const pushCmd = (
  remote: string,
  local: string,
  upstream: string,
  tracking: boolean,
  tags: string[] | null,
  pending = 0,
): GitCmd => ({
  lines: [
    ...(pending > 0
      ? [
          ["add", "-A"],
          ["commit", "-m", "Config changes before remote sync"],
        ]
      : []),
    [
      "push",
      ...(tracking ? [] : ["-u"]),
      remote,
      local === upstream ? local : `${local}:${upstream}`,
      ...(tags ?? []),
    ],
  ],
  note:
    tags === null
      ? "The gateway also pushes each tag on these commits that the remote does not have, by name. It never force-pushes."
      : "It never force-pushes.",
});

export const matchRemoteCmd = (branch: string): GitCmd => ({
  lines: [
    ["fetch", "origin", branch],
    ["reset", "--hard", `origin/${branch}`],
    ["clean", "-fd"],
  ],
  note: "Nothing is pushed. The clean leaves ignored files alone.",
});

export const updateFromCmd = (source: string): GitCmd => ({
  lines: [
    ["fetch", "origin", source],
    ["merge", `origin/${source}`],
  ],
  note: "Refused while anything is uncommitted. A conflict is undone (git merge --abort) and nothing changes.",
});

export const switchCmd = (branch: string, remoteOnly: boolean): GitCmd => ({
  lines: [remoteOnly ? ["switch", "--track", branch] : ["switch", branch]],
  note: "Refused while anything is uncommitted.",
});

// Check out after creating is the Switch dialog's own step, with its own command.
export const branchAtCmd = (name: string, sha: string): GitCmd => ({
  lines: [["branch", name || "<name>", sha.slice(0, 7)]],
});

export const tagAtCmd = (
  name: string,
  sha: string,
  message: string,
): GitCmd => ({
  lines: [
    message.trim()
      ? ["tag", "-a", name || "<name>", "-m", message.trim(), sha.slice(0, 7)]
      : ["tag", name || "<name>", sha.slice(0, 7)],
  ],
  note: "The tag stays on this gateway until pushed.",
});

export const deleteTagCmd = (name: string): GitCmd => ({
  lines: [["tag", "-d", name]],
});

export const deleteBranchCmd = (name: string, force: boolean): GitCmd => ({
  lines: [["branch", force ? "-D" : "-d", name]],
});

export const revertCmd = (sha: string): GitCmd => ({
  lines: [["revert", "--no-edit", sha.slice(0, 7)]],
  note: "The gateway records you as the new commit's author. A conflict is undone (git revert --abort).",
});

export const pickCmd = (sha: string): GitCmd => ({
  lines: [["cherry-pick", sha.slice(0, 7)]],
  note: "git keeps the original author; the gateway records you as the author. A conflict is undone (git cherry-pick --abort).",
});

export const resetCmd = (sha: string, mode: ResetMode): GitCmd => ({
  lines: [["reset", `--${mode}`, sha.slice(0, 7)]],
  note:
    mode === "hard"
      ? "git keeps no copy of the uncommitted changes it overwrites; the gateway keeps them in a backup for 7 days, which Undo uses."
      : undefined,
});

export const commitCmd = (
  prefix: string,
  changes: UncommittedChange[],
  message: string,
  amend: boolean,
): GitCmd => {
  const paths = withPrefix(
    prefix,
    changes.map((c) => c.path),
  );
  const msg = message.trim() || "<message>";
  if (!paths.length) {
    return {
      lines: [["commit", "--amend", "--only", "-m", msg]],
      note: "Changes the last commit's message only.",
    };
  }
  return {
    lines: [
      ["add", "-A", "--", ...paths],
      [
        "commit",
        ...(amend ? ["--amend", "--reset-author"] : []),
        "--only",
        "-m",
        msg,
        "--",
        ...paths,
      ],
    ],
    note: "--only commits just these resources, so other people's changes on this gateway stay out of it. The gateway records you as the author.",
  };
};

export const discardCmd = (
  prefix: string,
  changes: UncommittedChange[],
): GitCmd => {
  const tracked = withPrefix(
    prefix,
    changes.filter((c) => c.kind !== "added").map((c) => c.path),
  );
  const added = withPrefix(
    prefix,
    changes.filter((c) => c.kind === "added").map((c) => c.path),
  );
  return {
    lines: [
      ...(tracked.length
        ? [
            [
              "restore",
              "--source=HEAD",
              "--staged",
              "--worktree",
              "--",
              ...tracked,
            ],
          ]
        : []),
      ...(added.length ? [["clean", "-fd", "--", ...added]] : []),
    ],
    note: "git keeps no copy; the gateway first saves these changes in a backup, which Undo uses.",
  };
};

// What the gateway's stash takes: the picked repository's files only, with untracked ones.
// files: what the stash takes, project-relative as the commit panel lists them. Named one by one,
// because the gateway leaves a file Ignition only reformatted where it is and git stash would not.
export const stashCmd = (
  scope: { combined: boolean; project?: string; config?: boolean },
  message: string,
  files: string[],
): GitCmd => {
  const msg = message.trim();
  const prefix = repoPrefix(scope.combined, scope.project);
  const paths = files
    .map((f) => (f.startsWith("/") ? f.slice(1) : prefix + f))
    .filter((p) => !(scope.config && p.startsWith("projects/")));
  return {
    lines: [
      ["stash", "push", "-u", ...(msg ? ["-m", msg] : []), "--", ...paths],
    ],
    note: "Names the files with real changes: the gateway leaves a file Ignition only reformatted where it is, where a plain git stash would take it too.",
  };
};

export const stashActionCmd = (
  action: "apply" | "pop" | "drop",
  ref: string,
): GitCmd => ({
  lines: [["stash", action, ref]],
  note:
    action === "drop"
      ? undefined
      : "The gateway checks first and refuses, writing nothing, where git would stop part-way with conflicts.",
});

// Conflict paths: project-relative, or repo-relative with a leading "/" (a config file in conflict
// seen from a project in Combined).
export const conflictPaths = (prefix: string, files: string[]) =>
  files.map((f) => (f.startsWith("/") ? f.slice(1) : prefix + f));

export const resolveCmd = (
  paths: string[],
  side: "ours" | "theirs" | "merged",
): GitCmd => ({
  lines:
    side === "merged"
      ? [["add", "--", ...paths]]
      : [
          ["checkout", `--${side}`, "--", ...paths],
          ["add", "--", ...paths],
        ],
  note:
    side === "merged"
      ? "After writing the edited text to the file."
      : "A file that side deleted is removed instead (git rm -- <path>).",
});

export const finishMergeCmd = (): GitCmd => ({
  lines: [["commit", "--no-edit"]],
  note: "The gateway records you as the merge commit's author.",
});

export const abortMergeCmd = (): GitCmd => ({
  lines: [["merge", "--abort"]],
  note: "The gateway puts back only the merge's files, not the whole repository, and keeps the resolutions in a backup.",
});

export const joinCmd = (branch: string): GitCmd => ({
  lines: [
    ["fetch", "origin", branch],
    ["reset", "--soft", `origin/${branch}`],
    ["add", "-A"],
    ["commit", "-m", `This gateway's config on top of origin/${branch}`],
  ],
  note: "The gateway first keeps the old branch tip at refs/git-module/before-join.",
});

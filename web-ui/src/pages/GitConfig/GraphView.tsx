import React from "react";
import { createPortal } from "react-dom";
import {
  Button,
  Checkbox,
  Chip,
  Loading,
  Modal,
  useToastNotifications,
} from "../../webui";
import {
  BranchGraphResp,
  GraphEdge,
  GraphRef,
  PullRequestInfo,
  useCheckoutBranchMutation,
  useCherryPickMutation,
  useCreateBranchAtMutation,
  useCreateTagAtMutation,
  useDeleteBranchMutation,
  useDeleteTagMutation,
  SearchField,
  useGetBranchGraphQuery,
  useGetBranchPrsQuery,
  useGetCommitFilesQuery,
  useGetProjectsQuery,
  useGetRemoteQuery,
  useGetStashesQuery,
  useGetStatusQuery,
  useGetUncommittedQuery,
  useLogSearchQuery,
  useProjectFetchMutation,
  useProjectPullMutation,
  useProjectPushMutation,
  useRevertCommitMutation,
  useUpdateFromBranchMutation,
  ResetMode,
  useResetPreviewQuery,
  useResetMutation,
  useRestoreMutation,
  useGetUndoStateQuery,
  useUndoMutation,
  Stash,
  useStashMutation,
  useStashActionMutation,
  useGetConflictsQuery,
  usePullConfigMutation,
} from "./GitConfig.service";
import CommitPanel, {
  ShortList,
  useCommitDraft,
  useCommitHold,
  useTicksGone,
} from "./CommitPanel";
import { useFillHeight } from "./fillHeight";
import { useDismiss } from "./dismiss";
import { ConflictsPanel, ConflictView } from "./ConflictPanel";
import { useConfigRemoteActions } from "./ConfigRemoteActions";
import { HelpButton, SelectInput, TextInput } from "./fields";
import CommitResources from "./CommitResources";
import { CONFIG_REPO, useOpenTab } from "./tabs";
import { selectValue } from "./selectValue";
import { errorMessage, errorToast } from "./errors";
import ConfigDrawer from "./ConfigDrawer";
import ScrollBox from "./ScrollBox";
import {
  GitCmd,
  GitCommand,
  GitCommandLog,
  useRecordCommand,
} from "./gitCommand";
import { CommandPalette, PaletteItem, usePaletteKey } from "./palette";
import { FileFlowView } from "./fileFlow";
import {
  branchAtCmd,
  deleteBranchCmd,
  combinedFor,
  deleteTagCmd,
  fetchCmd,
  pickCmd,
  pullCmd,
  pushCmd,
  resetCmd,
  revertCmd,
  stashActionCmd,
  stashCmd,
  switchCmd,
  tagAtCmd,
  updateFromCmd,
} from "./commands";

const ROW = 26;
const LANE = 16;
const R = 4.5;

// One colour per lane, from the platform's tokens. Lane 0 is the main line.
const LANE_COLOURS = [
  "var(--primary)",
  "var(--success)",
  "var(--warning-dark)",
  "var(--error)",
  "var(--neutral-70)",
  "var(--primary-70)",
];
const colour = (lane: number) => LANE_COLOURS[lane % LANE_COLOURS.length];

const x = (lane: number) => lane * LANE + LANE / 2 + 2;
const y = (row: number) => row * ROW + ROW / 2;

// A line leaves its commit, runs down its own column and joins the parent's.
const edgePath = (e: GraphEdge): string => {
  const x1 = x(e.fromLane);
  const y1 = y(e.from);
  const x2 = x(e.toLane);
  const y2 = y(e.to);
  if (e.fromLane === e.toLane && e.lane === e.fromLane) {
    return `M${x1} ${y1}V${y2}`;
  }
  const xl = x(e.lane);
  if (e.to === e.from + 1) {
    return `M${x1} ${y1}C${x1} ${y1 + ROW / 2} ${x2} ${
      y2 - ROW / 2
    } ${x2} ${y2}`;
  }
  return (
    `M${x1} ${y1}C${x1} ${y1 + ROW / 2} ${xl} ${y1 + ROW / 2} ${xl} ${
      y1 + ROW
    }` +
    `V${y2 - ROW}` +
    `C${xl} ${y2 - ROW / 2} ${x2} ${y2 - ROW / 2} ${x2} ${y2}`
  );
};

const age = (iso: string): string => {
  const t = Date.parse(iso);
  if (isNaN(t)) return "";
  const s = Math.max(0, (Date.now() - t) / 1000);
  if (s < 3600) return `${Math.max(1, Math.round(s / 60))} min ago`;
  if (s < 86400) return `${Math.round(s / 3600)} h ago`;
  if (s < 86400 * 60) return `${Math.round(s / 86400)} d ago`;
  return `${Math.round(s / (86400 * 30))} mo ago`;
};

const headline = (g: BranchGraphResp, project?: string): React.ReactNode => {
  const b = <strong>{g.branch || "a detached commit"}</strong>;
  if (g.layout === "combined") {
    return (
      <>Branches are gateway-wide: every project and the config are on {b}.</>
    );
  }
  if (g.scope === "config") {
    return <>The gateway repository is on {b}.</>;
  }
  return (
    <>
      {project ? "This project" : "It"} is on {b} for everyone editing it.
    </>
  );
};

// Changes: what is uncommitted or in conflict, and the remote's buttons. History: the graph.
type Mode = "changes" | "history";

interface Props {
  project?: string;
  config?: boolean;
  mode?: Mode;
  // The repository picker, which Changes puts in its tools row.
  picker?: React.ReactNode;
}

// Says so when the checked-out branch is one the host protects: nothing to set, the gateway asks.
const ProtectedBranches = () => {
  const { data: remote } = useGetRemoteQuery();
  if (!remote?.autoCommitHeld) {
    return null;
  }
  return (
    <span
      className="gitcfg-hint"
      title="The gateway asks the remote host, and learns from a push it refuses. It does not auto-commit onto such a branch, and Pull only fast-forwards it."
    >
      This branch is protected ({remote.protectedReason}): changes stay pending
      until you switch to another branch.
    </span>
  );
};

const SEARCH_FIELDS: { label: string; value: SearchField }[] = [
  { label: "Message", value: "message" },
  { label: "Author", value: "author" },
  { label: "SHA", value: "sha" },
  { label: "Resource", value: "resource" },
];

type Toasts = ReturnType<typeof useToastNotifications>;
const copySha = (toasts: Toasts, sha: string) =>
  navigator.clipboard
    ?.writeText(sha)
    .then(() => toasts.notifySuccess("SHA copied"))
    .catch(() =>
      toasts.notifyError("Could not copy — select the text instead"),
    );

interface MenuItem {
  text: string;
  onSelect: () => void;
  disabled?: boolean;
  title?: string;
}

// A commit's menu, at the pointer for a right-click or under the Actions button. It renders on
// the page's body so no pane clips it, and is moved back inside the window if it would cross an
// edge. Arrow keys move between items, Escape closes and gives focus back.
const CommitMenu = ({
  at,
  items,
  onClose,
  label = "Commit actions",
}: {
  at: { x: number; y: number };
  items: MenuItem[];
  onClose: () => void;
  label?: string;
}) => {
  const ref = React.useRef<HTMLUListElement>(null);
  const [pos, setPos] = React.useState(at);
  React.useLayoutEffect(() => {
    const el = ref.current;
    if (!el) return;
    const r = el.getBoundingClientRect();
    setPos({
      x: Math.max(4, Math.min(at.x, window.innerWidth - r.width - 4)),
      y: Math.max(4, Math.min(at.y, window.innerHeight - r.height - 4)),
    });
    el.querySelector<HTMLButtonElement>("button:not(:disabled)")?.focus();
  }, [at.x, at.y]);
  React.useEffect(() => {
    const away = (e: MouseEvent) => {
      if (!ref.current?.contains(e.target as Node)) onClose();
    };
    document.addEventListener("mousedown", away);
    window.addEventListener("resize", onClose);
    return () => {
      document.removeEventListener("mousedown", away);
      window.removeEventListener("resize", onClose);
    };
  }, [onClose]);
  const onKeyDown = (e: React.KeyboardEvent) => {
    const buttons = Array.from(
      ref.current?.querySelectorAll<HTMLButtonElement>(
        "button:not(:disabled)",
      ) ?? [],
    );
    const i = buttons.indexOf(document.activeElement as HTMLButtonElement);
    if (e.key === "ArrowDown" || e.key === "ArrowUp") {
      e.preventDefault();
      const step = e.key === "ArrowDown" ? 1 : -1;
      buttons[(i + step + buttons.length) % buttons.length]?.focus();
    } else if (e.key === "Escape" || e.key === "Tab") {
      e.preventDefault();
      onClose();
    }
  };
  return createPortal(
    <div className="gitcfg">
      <ul
        ref={ref}
        role="menu"
        aria-label={label}
        className="gitcfg-ctxmenu"
        style={{ left: pos.x, top: pos.y }}
        onKeyDown={onKeyDown}
      >
        {items.map((it) => (
          <li key={it.text} role="none">
            <button
              type="button"
              role="menuitem"
              disabled={it.disabled}
              title={it.title}
              onClick={() => {
                onClose();
                it.onSelect();
              }}
            >
              {it.text}
            </button>
          </li>
        ))}
      </ul>
    </div>,
    document.body,
  );
};

// One commit: what it says, who and when, its SHA to copy, and the resources it changed.
const CommitDetail = ({
  hash,
  project,
  onClose,
  onActions,
}: {
  hash: string;
  project?: string;
  onClose: () => void;
  onActions: (at: HTMLElement) => void;
}) => {
  const { data } = useGetCommitFilesQuery({ hash, project });
  const toasts = useToastNotifications();
  const c = data?.commit;
  return (
    <div className="gitcfg-commit-detail-body">
      <div className="gitcfg-commit-detail-head">
        <h4>Commit</h4>
        <span>
          <button
            type="button"
            className="gitcfg-linkbtn"
            aria-haspopup="menu"
            onClick={(e) => onActions(e.currentTarget)}
          >
            Actions
          </button>{" "}
          <button type="button" className="gitcfg-linkbtn" onClick={onClose}>
            Close
          </button>
        </span>
      </div>
      {c ? (
        <>
          <pre className="gitcfg-commit-message">{c.message.trim()}</pre>
          <p className="gitcfg-meta">
            {c.author} &lt;{c.email}&gt; · {new Date(c.time).toLocaleString()}
          </p>
          <p className="gitcfg-commit-sha">
            <code>{c.sha}</code>{" "}
            <Button
              colorClass="secondary"
              onClick={() => copySha(toasts, c.sha)}
            >
              Copy SHA
            </Button>
          </p>
        </>
      ) : null}
      <CommitResources key={hash} hash={hash} project={project} />
    </div>
  );
};

const commits = (n: number) => `${n} commit${n === 1 ? "" : "s"}`;

// One bar a day for the last 12 weeks, so a quiet or busy stretch shows at a glance. Each bar's title
// gives its day and count; empty days are a faint tick so the timeline stays readable.
const Activity = ({ days }: { days: number[] }) => {
  const total = days.reduce((a, b) => a + b, 0);
  const max = Math.max(1, ...days);
  const w = 3;
  const h = 24;
  return (
    <div className="gitcfg-activity">
      <h4>Activity</h4>
      <svg
        role="img"
        aria-label={`Commits in the last 12 weeks: ${total}`}
        viewBox={`0 0 ${days.length * w} ${h}`}
        preserveAspectRatio="none"
        height={h}
      >
        {days.map((n, i) => {
          const ago = days.length - 1 - i;
          const bar = n ? Math.max(3, Math.round((n / max) * h)) : 1;
          return (
            <rect
              key={i}
              className={n ? "has-commits" : undefined}
              x={i * w}
              y={h - bar}
              width={w - 1}
              height={bar}
            >
              <title>{`${ago === 0 ? "Today" : ago === 1 ? "1 day ago" : `${ago} days ago`} · ${commits(n)}`}</title>
            </rect>
          );
        })}
      </svg>
      <span className="gitcfg-hint">{`12 weeks · ${commits(total)}`}</span>
    </div>
  );
};

// The current branch's ↑ commits not on its upstream and ↓ commits on it not here, as of the last
// Fetch: the graph's own counts, so they move when the graph reloads after each action.
const AheadBehind = ({ g }: { g: BranchGraphResp }) => {
  const b = g.branches.find((x) => x.name === g.branch);
  if (!b) return null;
  return (
    <span
      className="gitcfg-graph-ab"
      title={`${b.name} against ${b.upstream || "the remote"}, as of the last Fetch`}
    >
      ↑{b.ahead} ↓{b.behind}
    </span>
  );
};

// Fetch, Pull and Push for the gateway repository: the header's own actions, placed again here.
const GatewayRemoteToolbar = ({
  g,
  project,
  onPullConflict,
}: {
  g: BranchGraphResp;
  project?: string;
  onPullConflict: (message: string, files: string[]) => void;
}) => {
  const a = useConfigRemoteActions(onPullConflict);
  return (
    <div className="gitcfg-graph-toolbar" role="toolbar" aria-label="Remote">
      <AheadBehind g={g} />
      {a.fetchButton}
      {a.pullButton}
      {a.matchButton}
      {a.pushButton}
      {project ? (
        <span className="gitcfg-hint">
          {project} is in the gateway repository, so these act on all of it:
          config and every project.
        </span>
      ) : null}
      {a.modals}
    </div>
  );
};

// Fetch, Pull and Push for a project's own repository (Separate), with the project's credential.
const ProjectRemoteToolbar = ({
  g,
  project,
  onPullConflict,
}: {
  g: BranchGraphResp;
  project: string;
  onPullConflict: (message: string, files: string[]) => void;
}) => {
  const { data: projects } = useGetProjectsQuery();
  const { data: status } = useGetStatusQuery();
  const toasts = useToastNotifications();
  const [doFetch, { isLoading: fetching }] = useProjectFetchMutation();
  const [doPull, { isLoading: pulling }] = useProjectPullMutation();
  const [doPush, { isLoading: pushing }] = useProjectPushMutation();
  const [confirmPush, setConfirmPush] = React.useState(false);
  const record = useRecordCommand();
  const p = projects?.projects.find((x) => x.name === project);
  const current = g.branches.find((b) => b.name === g.branch);
  const remoteName = p?.remoteName || "origin";
  // The upstream as remote/branch; a branch with none pushes to the same name.
  const upstreamBranch =
    current?.upstream?.replace(/^[^/]+\//, "") || g.branch || "";
  // Why none of the three can run, said once beside them.
  const blocked = !p?.remoteUrl
    ? "No remote is set for this project. Set one in Projects › Edit."
    : p.remoteUserIssue || (!g.branch ? "HEAD is not on a branch." : "");
  const pushRefused = status?.policy?.refused?.PUSH;
  const pullRefused = status?.policy?.refused?.["delivery:pull"];
  return (
    <div className="gitcfg-graph-toolbar" role="toolbar" aria-label="Remote">
      <AheadBehind g={g} />
      <Button
        colorClass="secondary"
        disabled={!!blocked || fetching}
        title={
          blocked ||
          "Fetches every branch and tag from the remote. Changes no files."
        }
        onClick={() =>
          doFetch({ project })
            .unwrap()
            .then((r) => {
              record(fetchCmd(remoteName));
              toasts.notifySuccess(`Fetched: ↑${r.ahead} ↓${r.behind}`);
            })
            .catch(errorToast(toasts, "Fetch failed"))
        }
      >
        {fetching ? "Fetching…" : "Fetch"}
      </Button>
      <Button
        colorClass={(current?.behind ?? 0) > 0 ? "primary" : "secondary"}
        disabled={!!blocked || !!pullRefused || pulling}
        title={
          blocked ||
          pullRefused ||
          `Merges the remote copy of ${g.branch} into this project; fast-forward only when the Git policy says so. Refused while anything is uncommitted.`
        }
        onClick={() =>
          doPull({ project })
            .unwrap()
            .then((r) => {
              record(
                pullCmd(
                  remoteName,
                  upstreamBranch,
                  !!status?.policy?.pullFastForwardOnly,
                ),
              );
              toasts.notifySuccess(
                r.changed ? r.message : "Already up to date",
              );
            })
            .catch((e) => {
              const files: string[] = e?.data?.conflicts ?? [];
              if (files.length) onPullConflict(errorMessage(e), files);
              else errorToast(toasts, "Pull failed")(e);
            })
        }
      >
        {pulling ? "Pulling…" : "Pull"}
      </Button>
      <Button
        colorClass={(current?.ahead ?? 0) > 0 ? "primary" : "secondary"}
        disabled={!!blocked || !!pushRefused || pushing}
        title={blocked || pushRefused || undefined}
        onClick={() => setConfirmPush(true)}
      >
        {pushing ? "Pushing…" : "Push…"}
      </Button>
      {blocked ? (
        <span className="gitcfg-hint" role="note">
          {blocked}
        </span>
      ) : p?.practice ? (
        <span className="gitcfg-hint">
          origin is a folder on this gateway, so no credential is needed.
        </span>
      ) : p?.remoteUser ? (
        <span className="gitcfg-hint">
          As {p.remoteUser}&apos;s stored credential, the one this project
          delivers with.
        </span>
      ) : null}
      <Modal
        open={confirmPush}
        type="confirm"
        title={`Push ${g.branch ?? ""}`}
        modalConfig={{
          confirmationText: (
            <>
              {`Pushes ${g.branch} to ${current?.upstream || `${remoteName}/${g.branch}`}, with the tags on its commits that the remote does not have, as ${p?.remoteUser ?? "the project"}'s stored credential. A tag the remote has at another commit stops the push. It never force-pushes.`}
              <GitCommand
                cmd={pushCmd(
                  remoteName,
                  g.branch ?? "",
                  upstreamBranch,
                  !!current?.upstream,
                  null,
                )}
              />
            </>
          ),
          primaryText: "Push",
          secondaryText: "Cancel",
        }}
        onClose={() => setConfirmPush(false)}
        onConfirm={() => {
          setConfirmPush(false);
          const tracking = !!current?.upstream;
          doPush({ project })
            .unwrap()
            .then((r) => {
              record(
                pushCmd(
                  remoteName,
                  g.branch ?? "",
                  upstreamBranch,
                  tracking,
                  r.tags,
                ),
              );
              toasts.notifySuccess(
                `Pushed ${r.from} to ${r.to}${r.tags.length ? ` with tags ${r.tags.join(", ")}` : ""}`,
              );
            })
            .catch(errorToast(toasts, "Push failed"));
        }}
      />
    </div>
  );
};

const MODES: { value: ResetMode; label: string; help: string }[] = [
  {
    value: "soft",
    label: "Soft",
    help: "Moves the branch only. What those commits changed stays, staged.",
  },
  {
    value: "mixed",
    label: "Mixed",
    help: "Moves the branch; what those commits changed stays on disk as uncommitted changes.",
  },
  {
    value: "hard",
    label: "Hard",
    help: "Moves the branch and makes the files match that commit. The current state is kept in a backup for 7 days.",
  },
];

// Reset <branch> to a commit: the mode, then what it would do, from the gateway, before Reset.
const ResetDialog = ({
  repo,
  branch,
  sha,
  onClose,
  onConfirm,
}: {
  repo: { project?: string; config?: boolean };
  branch: string;
  sha: string | null;
  onClose: () => void;
  onConfirm: (sha: string, mode: ResetMode) => void;
}) => {
  // Hard by default: "back to how it was then", with the current state kept in a backup. Soft and
  // Mixed leave the work as staged or uncommitted changes, which needs git to make sense of, so
  // they wait behind Advanced.
  const [mode, setMode] = React.useState<ResetMode>("hard");
  const [advanced, setAdvanced] = React.useState(false);
  const { data: p, isFetching } = useResetPreviewQuery(
    { ...repo, sha: sha ?? "", mode },
    { skip: !sha },
  );
  const fresh = p && !isFetching && p.mode === mode;
  return (
    <Modal
      open={sha !== null}
      type="confirm"
      title={`Reset ${branch} to ${sha?.slice(0, 7) ?? ""}`}
      modalConfig={{
        confirmationText: (
          <div className="gitcfg gitcfg-reset">
            {advanced ? (
              <div role="radiogroup" aria-label="Reset mode">
                {MODES.map((m) => (
                  <label key={m.value} className="gitcfg-check" title={m.help}>
                    <input
                      type="radio"
                      name="gitcfg-reset-mode"
                      value={m.value}
                      checked={mode === m.value}
                      onChange={() => setMode(m.value)}
                    />
                    <span>{m.label}</span>
                  </label>
                ))}
              </div>
            ) : (
              <button
                type="button"
                className="gitcfg-linkbtn"
                aria-expanded={false}
                onClick={() => setAdvanced(true)}
              >
                Advanced: keep the changes (Soft, Mixed)
              </button>
            )}
            <p className="gitcfg-hint">
              {MODES.find((m) => m.value === mode)?.help}
            </p>
            {sha ? <GitCommand cmd={resetCmd(sha, mode)} compact /> : null}
            {!fresh ? (
              <p className="gitcfg-hint">Working out what it would do…</p>
            ) : (
              <div className="gitcfg-reset-preview" aria-label="Reset preview">
                {p.wholeGateway ? (
                  <p className="gitcfg-reset-whole">
                    This is the gateway repository: the reset moves the whole
                    gateway, its config and every project, not only this view.
                  </p>
                ) : null}
                <p>
                  {p.leavingCount} commit(s) leave {branch}:
                </p>
                <ShortList
                  label="Commits leaving the branch"
                  items={p.leaving.map((c) => (
                    <span key={c.sha} data-sha={c.sha}>
                      <code>{c.sha.slice(0, 7)}</code> {c.subject}
                    </span>
                  ))}
                  total={p.leavingCount}
                  max={2}
                />
                {mode === "hard" ? (
                  <>
                    <p>{p.files.length} file(s) change on disk:</p>
                    <ShortList
                      label="Files that change"
                      items={p.files}
                      max={2}
                    />
                    {p.uncommitted.length ? (
                      <>
                        <p>
                          {p.uncommitted.length} uncommitted change(s) are
                          overwritten and kept in the backup:
                        </p>
                        <ShortList
                          label="Uncommitted changes overwritten"
                          items={p.uncommitted}
                          max={2}
                        />
                      </>
                    ) : null}
                  </>
                ) : null}
                {p.refused ? (
                  <p className="gitcfg-dialog-error" role="alert">
                    {p.refused}
                  </p>
                ) : null}
              </div>
            )}
          </div>
        ),
        primaryText: "Reset",
        secondaryText: "Cancel",
        primaryDisabled: !fresh || !!p?.refused,
        warningGeneral: true,
      }}
      onClose={onClose}
      onConfirm={() => sha && onConfirm(sha, mode)}
    />
  );
};

// Undo of the last action this page took on the repository: offered while nothing has moved
// since, with what it will do shown before it runs.
const UndoButton = ({
  repo,
  onRefused,
}: {
  repo: { project?: string; config?: boolean };
  onRefused: (message: string) => void;
}) => {
  const toasts = useToastNotifications();
  const { data: status } = useGetStatusQuery();
  const refused = status?.policy?.refused?.RESET_UNDO;
  const { data: u } = useGetUndoStateQuery(repo, { pollingInterval: 15000 });
  const [undo, { isLoading }] = useUndoMutation();
  const record = useRecordCommand();
  const [open, setOpen] = React.useState(false);
  const why = refused || (u && !u.available ? u.reason : null) || "";
  const what = u?.kind ? ` ${u.kind}` : "";
  return (
    <span className="gitcfg-undo" title={why || u?.will || undefined}>
      <Button
        colorClass="secondary"
        disabled={!u || !!why || isLoading}
        onClick={() => setOpen(true)}
      >
        {isLoading ? "Undoing…" : `Undo${what}…`}
      </Button>
      <Modal
        open={open}
        type="confirm"
        title={`Undo the${what}`}
        modalConfig={{
          confirmationText: (
            <>
              {`${u?.will ?? ""}${u?.user ? ` It was done by ${u.user}.` : ""}`}
              <p className="gitcfg-hint gitcfg-undo-nogit">
                Git has no undo command: it keeps no record of the last action.
                The gateway kept one, and the backup it saved, so it can put
                things back.
              </p>
            </>
          ),
          primaryText: "Undo",
          secondaryText: "Cancel",
          warningGeneral: true,
        }}
        onClose={() => setOpen(false)}
        onConfirm={() => {
          setOpen(false);
          undo({ ...repo, id: u?.id })
            .unwrap()
            .then((r) => {
              record({ lines: [] });
              toasts.notifySuccess(r.message);
            })
            .catch((e) => onRefused(errorMessage(e)));
        }}
      />
    </span>
  );
};

// Stash (with an optional message) and Pop of the newest stash this repository pick may take: in
// Combined the stash list is the whole gateway's, so an entry holding other projects' files is
// skipped here, and refused by the gateway.
const StashButtons = ({
  repo,
  stashes,
  changeCount,
  files,
  onRefused,
}: {
  repo: { project?: string; config?: boolean };
  stashes: Stash[];
  changeCount: number;
  // The uncommitted files, project-relative, as the commit panel has them.
  files: string[];
  onRefused: (message: string | null) => void;
}) => {
  const toasts = useToastNotifications();
  const record = useRecordCommand();
  const { data: status } = useGetStatusQuery();
  const refused = status?.policy?.refused?.DESIGNER_COMMIT;
  const scope = {
    combined: combinedFor(status?.layout, repo.project),
    project: repo.project,
    config: repo.config,
  };
  const [stash, { isLoading: stashing }] = useStashMutation();
  const [act, { isLoading: popping }] = useStashActionMutation();
  const [open, setOpen] = React.useState(false);
  const [message, setMessage] = React.useState("");
  const top = stashes.find((s) => s.inScope);
  const where = repo.config ? "the gateway repository" : repo.project;
  return (
    <>
      <Button
        colorClass="secondary"
        disabled={!!refused || !changeCount || stashing}
        title={
          refused ||
          (changeCount
            ? `Saves the uncommitted changes of ${where} and puts its files back as committed.`
            : "Nothing uncommitted to stash.")
        }
        onClick={() => {
          setMessage("");
          setOpen(true);
        }}
      >
        {stashing ? "Stashing…" : "Stash…"}
      </Button>
      <Button
        colorClass="secondary"
        disabled={!!refused || !top || popping}
        title={
          refused ||
          (top
            ? `Puts "${top.message}" back and takes it off the list.`
            : "No stash to pop here.")
        }
        onClick={() => {
          if (!top) return;
          onRefused(null);
          act({ ...repo, sha: top.sha, action: "pop" })
            .unwrap()
            .then((r) => {
              record(stashActionCmd("pop", top.ref));
              toasts.notifySuccess(r.message);
            })
            .catch((e) => onRefused(errorMessage(e)));
        }}
      >
        {popping ? "Popping…" : "Pop"}
      </Button>
      <Modal
        open={open}
        type="confirm"
        title="Stash uncommitted changes"
        modalConfig={{
          confirmationText: (
            <div className="gitcfg gitcfg-form">
              <TextInput
                label="Message (optional)"
                value={message}
                autoFocus
                onChange={(e: React.ChangeEvent<HTMLInputElement>) =>
                  setMessage(e.target.value)
                }
              />
              <p className="gitcfg-hint">
                Saves the {changeCount} uncommitted change(s) of {where} on the
                stash list and puts those files back as committed. Pop puts them
                back.
              </p>
              <GitCommand cmd={stashCmd(scope, message, files)} />
            </div>
          ),
          primaryText: "Stash",
          secondaryText: "Cancel",
        }}
        onClose={() => setOpen(false)}
        onConfirm={() => {
          setOpen(false);
          onRefused(null);
          const cmd = stashCmd(scope, message, files);
          stash({ ...repo, message: message.trim() })
            .unwrap()
            .then((r) => {
              record(cmd);
              toasts.notifySuccess(r.message);
            })
            .catch((e) => onRefused(errorMessage(e)));
        }}
      />
    </>
  );
};

// One repository's commit graph with search, its branches, tags and stashes beside it, and the
// commit picked. The lanes come from the gateway, so this only draws.
const RepoGraph = ({ project, config, mode = "history", picker }: Props) => {
  // History draws the latest 200 commits; Show older commits adds 200 at a time, up to the
  // gateway's 500 (the Gateway history tab's Load older commits, folded in here in 4.12.0).
  const [limit, setLimit] = React.useState(200);
  const {
    data: g,
    isFetching,
    error,
  } = useGetBranchGraphQuery({
    project,
    config,
    limit,
  });
  const [checkout, { isLoading: switching }] = useCheckoutBranchMutation();
  const [deleteBranch, { isLoading: deleting }] = useDeleteBranchMutation();
  const [updateFrom, { isLoading: updating }] = useUpdateFromBranchMutation();
  const openTab = useOpenTab();
  const { data: status } = useGetStatusQuery();
  // Update-from, pull request state and prune act on the gateway repository only.
  const gatewayScope = !!config || combinedFor(status?.layout, project);
  const { data: prs } = useGetBranchPrsQuery(undefined, {
    skip: !gatewayScope,
    pollingInterval: 120000,
  });
  const [updateSource, setUpdateSource] = React.useState<string | null>(null);
  const [deleteTarget, setDeleteTarget] = React.useState<string | null>(null);
  const [deleteRefusal, setDeleteRefusal] = React.useState<{
    branch: string;
    message: string;
  } | null>(null);
  const [helpOpen, setHelpOpen] = React.useState(false);
  // The Git policy can turn branch switching off; the buttons stay, disabled, with the reason.
  const switchRefused = status?.policy?.refused?.BRANCH_SWITCH;
  // Merging a remote branch in is a pull, so the policy that refuses Pull refuses it.
  const pullRefused = status?.policy?.refused?.["delivery:pull"];
  const toasts = useToastNotifications();
  const { data: remote } = useGetRemoteQuery();
  const { data: projects } = useGetProjectsQuery(undefined, {
    skip: !project,
  });
  const [configOpen, setConfigOpen] = React.useState(false);
  const [target, setTarget] = React.useState<string | null>(null);
  const [restore, { isLoading: restoring }] = useRestoreMutation();
  const [restoreSha, setRestoreSha] = React.useState<string | null>(null);
  // resolve: a pull refused on conflicts, which the person may pull again leaving the merge open.
  const [refusal, setRefusal] = React.useState<{
    message: string;
    files: string[];
    resolve?: boolean;
  } | null>(null);
  // The Conflicts state's detail (which resources, what to do), opened over the page.
  const [conflictsOpen, setConflictsOpen] = React.useState(false);
  const conflictsRef = React.useRef<HTMLElement>(null);
  const shutConflicts = React.useCallback(() => setConflictsOpen(false), []);
  useDismiss(conflictsRef, conflictsOpen, shutConflicts);
  const onPullConflict = (message: string, files: string[]) =>
    setRefusal({ message, files, resolve: true });
  const [confirmResolve, setConfirmResolve] = React.useState(false);
  const [pullConfig] = usePullConfigMutation();
  const [pullProject] = useProjectPullMutation();
  // A merge open in this repository (a pull left it to resolve here, or a Designer's pull).
  const { data: conflicts } = useGetConflictsQuery(
    { project, config },
    { pollingInterval: 15000 },
  );
  const [openConflict, setOpenConflict] = React.useState<string | null>(null);
  const { data: stashData } = useGetStashesQuery({ project, config });
  const [typed, setTyped] = React.useState("");
  const [query, setQuery] = React.useState("");
  const [field, setField] = React.useState<SearchField>("message");
  React.useEffect(() => {
    const t = setTimeout(() => setQuery(typed.trim()), 300);
    return () => clearTimeout(t);
  }, [typed]);
  const { data: found, isFetching: searching } = useLogSearchQuery(
    { project, config, q: query, field },
    { skip: !query },
  );
  const [selected, setSelected] = React.useState<string | null>(null);
  const [createBranch, { isLoading: creatingBranch }] =
    useCreateBranchAtMutation();
  const [createTag, { isLoading: creatingTag }] = useCreateTagAtMutation();
  const [deleteTag, { isLoading: deletingTag }] = useDeleteTagMutation();
  // The commit menu: which commit, where, and what to give focus back to when it closes.
  const [menu, setMenu] = React.useState<{
    sha: string;
    x: number;
    y: number;
  } | null>(null);
  const [making, setMaking] = React.useState<{
    kind: "branch" | "tag";
    sha: string;
  } | null>(null);
  const [refName, setRefName] = React.useState("");
  const [tagMessage, setTagMessage] = React.useState("");
  const [checkoutAfter, setCheckoutAfter] = React.useState(false);
  const [makeError, setMakeError] = React.useState<string | null>(null);
  const [tagDelete, setTagDelete] = React.useState<string | null>(null);
  // Revert or cherry-pick a commit, after a confirm.
  const [applying, setApplying] = React.useState<{
    kind: "revert" | "pick";
    sha: string;
  } | null>(null);
  const [revert, { isLoading: reverting }] = useRevertCommitMutation();
  const [pick, { isLoading: picking }] = useCherryPickMutation();
  const [resetting, setResetting] = React.useState<string | null>(null);
  const [reset] = useResetMutation();
  // A stash entry's menu, and the entry waiting for Drop's confirm.
  const [stashMenu, setStashMenu] = React.useState<{
    stash: Stash;
    x: number;
    y: number;
    back: HTMLElement;
  } | null>(null);
  const [dropping, setDropping] = React.useState<Stash | null>(null);
  const [stashAct] = useStashActionMutation();
  // Designers edit the project meanwhile, so the list is asked for again every 15 s.
  const {
    data: uncommitted,
    currentData: uncommittedNow,
    startedTimeStamp: uncommittedAsked,
  } = useGetUncommittedQuery({ project, config }, { pollingInterval: 15000 });
  // The commit being written, held here so opening a commit (which puts the detail in the panel's
  // place) does not throw it away; the panel also stays while a message is typed, even when a
  // poll finds the changes committed elsewhere.
  const draft = useCommitDraft();
  const drafting = !!draft.message.trim();
  useCommitHold(!!config, draft, uncommitted);
  useTicksGone(
    config ? "config" : `project:${project}`,
    draft,
    uncommittedNow,
    uncommittedAsked,
  );
  const menuBack = React.useRef<HTMLElement | null>(null);
  const closeMenu = React.useCallback(() => {
    setMenu(null);
    menuBack.current?.focus();
  }, []);
  const bodyRef = React.useRef<HTMLDivElement>(null);
  const bodyHeight = useFillHeight(bodyRef);
  // The last action taken here, as the git command that does the same.
  const [last, setLast] = React.useState<GitCmd | null>(null);
  const rootRef = React.useRef<HTMLDivElement>(null);
  const [paletteOpen, setPaletteOpen] = React.useState(false);
  const openPalette = React.useCallback(() => setPaletteOpen(true), []);
  // The middle pane: the commit graph, or where each changed resource's versions are.
  const [view, setView] = React.useState<"graph" | "flow">("graph");
  usePaletteKey(openPalette);
  // A conflict view that closes (Back, or its last file resolved) takes the focused control with
  // it: the focus goes to the conflict list that replaces it.
  const openPath = conflicts?.merging
    ? conflicts.conflicts.find((c) => c.path === openConflict)?.path
    : undefined;
  const wasOpen = React.useRef(openPath);
  React.useEffect(() => {
    const was = wasOpen.current;
    wasOpen.current = openPath;
    if (!was || openPath || document.activeElement !== document.body) {
      return;
    }
    rootRef.current
      ?.querySelector<HTMLElement>(
        '[aria-label="Conflicts"] button:not([disabled])',
      )
      ?.focus();
  }, [openPath]);

  // The picker stays while a graph loads or after one fails, so another repository can be picked.
  // It sits at the same place in the tree as in the drawn graph below (Provider > div > div, first
  // child), so React keeps it mounted when the graph arrives: a remount closed a menu opened during
  // the load, and the choice in it was lost.
  if (!g) {
    return (
      <GitCommandLog.Provider value={setLast}>
        <div>
          <div>{picker}</div>
          {isFetching ? (
            <Loading isLoading={true} />
          ) : (
            <p className="gitcfg-empty">
              {(error as any)?.data?.error ||
                "No branch graph for this repository."}
            </p>
          )}
        </div>
      </GitCommandLog.Provider>
    );
  }

  const combined = g.layout === "combined";
  const byCommit = new Map<string, GraphRef[]>();
  g.refs.forEach((r) => {
    byCommit.set(r.sha, [...(byCommit.get(r.sha) || []), r]);
  });
  const localNames = new Set(
    g.refs.filter((r) => r.type === "local").map((r) => r.name),
  );
  const width = Math.max(1, g.lanes) * LANE + 6;
  const height = g.commits.length * ROW;
  // Non-matches are dimmed, not hidden, so every lane still runs where it did.
  const matches = query && found ? new Set(found.shas) : null;
  const shown = matches
    ? g.commits.filter((c) => matches.has(c.sha)).length
    : 0;
  const lit = (c: { sha: string; touches: boolean }) =>
    c.touches && (!matches || matches.has(c.sha));

  // A remote branch with no local twin: the switch makes a tracking branch.
  const remoteOnly = (name: string) =>
    g.refs.some((r) => r.type === "remote" && r.name === name) &&
    !localNames.has(name);
  const doSwitch = () => {
    const branch = target;
    setTarget(null);
    if (!branch) return;
    setRefusal(null);
    const cmd = switchCmd(branch, remoteOnly(branch));
    checkout({ project, config, branch })
      .unwrap()
      .then((r) => {
        if (r.ok) {
          setLast(cmd);
          toasts.notifySuccess(r.message);
        } else setRefusal({ message: r.message, files: r.files || [] });
      })
      .catch(errorToast(toasts, "Could not switch branch"));
  };

  // A remote branch with a local twin is the same switch; its chip stays a label.
  const switchable = (r: GraphRef) =>
    r.type !== "tag" &&
    !r.head &&
    !(r.type === "remote" && localNames.has(r.name.replace(/^[^/]+\//, "")));

  const chip = (r: GraphRef) => {
    const canSwitch = switchable(r);
    const label = `${r.head ? "HEAD › " : ""}${r.name}`;
    return (
      <span key={`${r.type}-${r.name}`} className="gitcfg-ref-chip">
        {canSwitch ? (
          <button
            type="button"
            className={`gitcfg-ref gitcfg-ref-${r.type}`}
            disabled={switching || !!switchRefused}
            onClick={(e) => {
              e.stopPropagation();
              setTarget(r.name);
            }}
          >
            {label}
          </button>
        ) : (
          <span
            className={`gitcfg-ref gitcfg-ref-${r.type}${
              r.head ? " is-head" : ""
            }`}
          >
            {label}
          </span>
        )}
      </span>
    );
  };

  // MERGED means the branch tip is already in the remote default branch (origin/<default>), found
  // by history, so a squash or rebase merge is only seen through its pull request. A branch with
  // an open pull request is never shown as merged.
  const badges = (b: BranchGraphResp["branches"][number]) => {
    const pr = prs?.byBranch?.[b.name];
    const merged = pr ? pr.state === "merged" : !!b.mergedInto;
    return (
      <>
        {b.gone ? (
          <span title="The remote no longer has this branch (usually deleted after a merge).">
            <Chip colorClass="error">remote deleted</Chip>
          </span>
        ) : null}
        {merged ? (
          <span
            title={
              pr
                ? `Pull request #${pr.number} was merged into ${pr.base}.`
                : `Already in ${b.mergedInto}.`
            }
          >
            <Chip colorClass="success">{`merged into ${pr ? pr.base : (b.mergedInto || "").replace(/^origin\//, "")}`}</Chip>
          </span>
        ) : null}
        {pr && pr.state !== "merged" ? prChip(pr) : null}
        {!pr &&
        !merged &&
        prs &&
        !prs.error &&
        b.upstream &&
        !b.gone &&
        b.name !== defaultName ? (
          <span title="No pull request from this branch was found on the host.">
            <Chip alt>no PR yet</Chip>
          </span>
        ) : null}
        {b.ahead > 0 ? <Chip alt>{`↑${b.ahead}`}</Chip> : null}
        {b.behind > 0 ? <Chip colorClass="info">{`↓${b.behind}`}</Chip> : null}
        {b.protectedReason && b.protectedReason !== "current" ? (
          <Chip alt>{b.protectedReason}</Chip>
        ) : null}
      </>
    );
  };

  const prChip = (pr: PullRequestInfo) => {
    const checks =
      pr.state === "open" && pr.checks !== "none"
        ? ` · checks ${pr.checks}`
        : "";
    const label = `PR #${pr.number} ${pr.draft && pr.state === "open" ? "draft" : pr.state}${checks}`;
    return (
      <a
        href={pr.url}
        target="_blank"
        rel="noopener noreferrer"
        title={pr.title}
      >
        <Chip
          colorClass={
            pr.checks === "failing"
              ? "error"
              : pr.state === "open"
                ? "info"
                : undefined
          }
          alt={pr.state === "closed"}
        >
          {label}
        </Chip>
      </a>
    );
  };

  const remoteBranches = g.refs
    .filter((r) => r.type === "remote" && !/\/HEAD$/.test(r.name))
    .map((r) => r.name.replace(/^[^/]+\//, ""))
    .filter((n) => n !== g.branch);
  const defaultName = (g.defaultBase || "").replace(/^origin\//, "");
  const sourceChoice =
    updateSource ??
    (remoteBranches.includes(defaultName) ? defaultName : remoteBranches[0]) ??
    "";

  const doUpdate = () => {
    setRefusal(null);
    const cmd = updateFromCmd(sourceChoice);
    updateFrom({ branch: sourceChoice })
      .unwrap()
      .then((r) => {
        if (r.kind === "conflict") {
          setRefusal({ message: r.message, files: r.files });
        } else {
          setLast(cmd);
          toasts.notifySuccess(r.message);
        }
      })
      .catch(errorToast(toasts, "Update failed"));
  };

  const doDelete = (branch: string, force: boolean) => {
    deleteBranch({ project, config, branch, force })
      .unwrap()
      .then((r) => {
        if (r.ok) {
          setLast(deleteBranchCmd(branch, force));
          toasts.notifySuccess(r.message);
          setDeleteRefusal(null);
        } else if (r.kind === "protected") {
          toasts.notifyError(r.message);
        } else {
          // Unmerged or unpushed work: say what would be lost and offer to go ahead.
          setDeleteRefusal({ branch, message: r.message });
        }
      })
      .catch(errorToast(toasts, "Could not delete the branch"));
  };

  // The gateway repository's remote (config, or everything in Combined), else the project's own.
  const gatewayRepo = config || combined;
  const hasRemote = gatewayRepo
    ? !!remote?.configured
    : !!projects?.projects.find((p) => p.name === project)?.remoteUrl;
  // A project's own remote is set on the Projects tab (Edit).
  const configureRemote = gatewayRepo
    ? () => setConfigOpen(true)
    : () => openTab("projects");
  const localRefs = g.branches;
  const remoteRefs = g.refs.filter(
    (r) => r.type === "remote" && !/\/HEAD$/.test(r.name),
  );
  const tags = g.refs.filter((r) => r.type === "tag");
  const stashes = stashData?.stashes ?? [];
  // A double-click (or Enter) on a sidebar row checks that branch out, after the confirm.
  const activate = (branch: string) => (e: React.SyntheticEvent) => {
    // Enter on the row's own Delete button is that button's, not a checkout.
    if (
      "key" in e &&
      ((e as React.KeyboardEvent).key !== "Enter" ||
        e.target !== e.currentTarget)
    )
      return;
    if (switching || switchRefused) return;
    setTarget(branch);
  };

  const openMenu = (sha: string, el: HTMLElement, x?: number, y?: number) => {
    const r = el.getBoundingClientRect();
    setSelected(sha);
    menuBack.current = el;
    setMenu({ sha, x: x ?? r.left, y: y ?? r.bottom });
  };
  const startMaking = (kind: "branch" | "tag", sha: string) => {
    setRefName("");
    setTagMessage("");
    setCheckoutAfter(false);
    setMakeError(null);
    setMaking({ kind, sha });
  };
  const doMake = () => {
    if (!making) return;
    const name = refName.trim();
    const cmd =
      making.kind === "branch"
        ? branchAtCmd(name, making.sha)
        : tagAtCmd(name, making.sha, tagMessage);
    const done = (r: { message: string }) => {
      setMaking(null);
      setLast(cmd);
      toasts.notifySuccess(r.message);
      // The same confirm, dirty-tree refusal and switch as a double-click on the new branch.
      if (making.kind === "branch" && checkoutAfter) setTarget(name);
    };
    const failed = (e: unknown) => setMakeError(errorMessage(e));
    setMakeError(null);
    if (making.kind === "branch") {
      createBranch({ project, config, sha: making.sha, name })
        .unwrap()
        .then(done, failed);
    } else {
      createTag({
        project,
        config,
        sha: making.sha,
        name,
        message: tagMessage.trim() || undefined,
      })
        .unwrap()
        .then(done, failed);
    }
  };
  const commitRefused = status?.policy?.refused?.DESIGNER_COMMIT;
  const resetRefused = status?.policy?.refused?.RESET_UNDO;
  const doReset = (sha: string, mode: ResetMode) => {
    setResetting(null);
    setRefusal(null);
    reset({ project, config, sha, mode })
      .unwrap()
      .then((r) => {
        setLast(resetCmd(sha, mode));
        toasts.notifySuccess(r.message);
      })
      .catch((e) => setRefusal({ message: errorMessage(e), files: [] }));
  };
  const changeCount = uncommitted?.changes.length ?? 0;
  const commitShown = !!uncommitted && !!(changeCount || drafting);
  const merging = !!conflicts?.merging;
  const conflictGroup = merging
    ? conflicts?.conflicts.find((c) => c.path === openConflict)
    : undefined;
  // Pull and resolve, as git: the same pull with the merge left open.
  const resolvePullCmd = () => {
    const ffOnly =
      !!status?.policy?.pullFastForwardOnly ||
      (gatewayRepo && !!remote?.autoCommitHeld);
    if (gatewayRepo) {
      return pullCmd("origin", remote?.pushTo || g.branch || "", ffOnly, true);
    }
    const up = g.branches.find((b) => b.name === g.branch)?.upstream;
    const remoteName =
      projects?.projects.find((x) => x.name === project)?.remoteName ||
      "origin";
    return pullCmd(
      remoteName,
      up?.replace(/^[^/]+\//, "") || g.branch || "",
      ffOnly,
      true,
    );
  };
  const doResolvePull = () => {
    setConfirmResolve(false);
    setRefusal(null);
    const cmd = resolvePullCmd();
    (gatewayRepo
      ? pullConfig({ resolve: true })
      : pullProject({ project: project ?? "", resolve: true })
    )
      .unwrap()
      .then((r) => {
        setLast(cmd);
        toasts.notifySuccess(
          r.merging ? r.message : r.changed ? r.message : "Already up to date",
        );
      })
      .catch((e) => setRefusal({ message: errorMessage(e), files: [] }));
  };
  const doStash = (
    sha: string,
    action: "apply" | "pop" | "drop",
    ref: string,
  ) => {
    setRefusal(null);
    stashAct({ project, config, sha, action })
      .unwrap()
      .then((r) => {
        setLast(stashActionCmd(action, ref));
        toasts.notifySuccess(r.message);
      })
      .catch((e) => setRefusal({ message: errorMessage(e), files: [] }));
  };
  const stashItems = (st: Stash): MenuItem[] => {
    const outside = st.inScope
      ? ""
      : `It also holds files outside ${config ? "the gateway repository" : project}; pick that in the Repository list to use it.`;
    const off = commitRefused || outside;
    return [
      {
        text: "Apply",
        disabled: !!off,
        title: off || "Puts these changes back; the stash stays on the list.",
        onSelect: () => doStash(st.sha, "apply", st.ref),
      },
      {
        text: "Pop",
        disabled: !!off,
        title:
          off || "Puts these changes back and takes the stash off the list.",
        onSelect: () => doStash(st.sha, "pop", st.ref),
      },
      {
        text: "Drop…",
        disabled: !!(resetRefused || outside),
        title: resetRefused || outside || "Throws this stash away.",
        onSelect: () => setDropping(st),
      },
    ];
  };
  const doApply = () => {
    const a = applying;
    setApplying(null);
    if (!a) return;
    setRefusal(null);
    (a.kind === "pick" ? pick : revert)({ project, config, sha: a.sha })
      .unwrap()
      .then((r) => {
        setLast(a.kind === "pick" ? pickCmd(a.sha) : revertCmd(a.sha));
        toasts.notifySuccess(r.message);
      })
      .catch((e) => setRefusal({ message: errorMessage(e), files: [] }));
  };
  const doRestore = () => {
    const hash = restoreSha;
    setRestoreSha(null);
    if (!hash) return;
    restore({ hash })
      .unwrap()
      .then(() =>
        toasts.notifySuccess(
          `Restored the gateway's config to ${hash.slice(0, 7)}`,
        ),
      )
      .catch(errorToast(toasts, "Restore failed"));
  };
  const menuItems = (sha: string): MenuItem[] => {
    const merge =
      (g.commits.find((c) => c.sha === sha)?.parents.length ?? 0) > 1
        ? "A merge commit: this page does not pick which parent to keep."
        : "";
    const off = commitRefused || merge;
    return [
      {
        text: "Create branch here…",
        disabled: !!switchRefused,
        title: switchRefused || undefined,
        onSelect: () => startMaking("branch", sha),
      },
      {
        text: "Create tag here…",
        disabled: !!switchRefused,
        title: switchRefused || undefined,
        onSelect: () => startMaking("tag", sha),
      },
      {
        text: "Revert…",
        disabled: !!off || reverting,
        title: off || "Makes a new commit that undoes this one.",
        onSelect: () => setApplying({ kind: "revert", sha }),
      },
      {
        text: `Cherry-pick onto ${g.branch ?? "this branch"}…`,
        disabled: !!off || !g.branch || picking,
        title: off || `Applies this commit's change onto ${g.branch}.`,
        onSelect: () => setApplying({ kind: "pick", sha }),
      },
      {
        text: `Reset ${g.branch ?? "the branch"} to here…`,
        disabled: !!resetRefused || !g.branch || sha === g.headSha,
        title:
          resetRefused ||
          (!g.branch
            ? "HEAD is not on a branch."
            : sha === g.headSha
              ? `${g.branch} is already here.`
              : `Moves ${g.branch} to this commit: soft, mixed or hard. Shows what it would do first.`),
        onSelect: () => setResetting(sha),
      },
      ...(config
        ? [
            {
              // The Gateway history tab's Restore (4.12.0 folded it in here): this commit's config,
              // applied to the running gateway and committed on top, so nothing is rewritten.
              text: "Restore this version…",
              disabled: restoring,
              title:
                "Makes the gateway's config exactly as it was in this commit and applies it without a restart, recorded as a new commit on the branch you are on. The history before it stays.",
              onSelect: () => setRestoreSha(sha),
            },
          ]
        : []),
      { text: "Copy SHA", onSelect: () => copySha(toasts, sha) },
    ];
  };

  const at = g.branch ?? "HEAD";
  const paletteExtra: PaletteItem[] = [
    {
      label: view === "graph" ? "Show File flow" : "Show the graph",
      group: "Graph",
      run: () => setView(view === "graph" ? "flow" : "graph"),
    },
    {
      label: "Search commits",
      group: "Graph",
      run: () =>
        rootRef.current
          ?.querySelector<HTMLInputElement>(".gitcfg-graph-search input")
          ?.focus(),
    },
    ...(g.headSha
      ? (["branch", "tag"] as const).map((kind) => ({
          label: `Create ${kind} at ${at}…`,
          group: kind === "branch" ? "Branches" : "Tags",
          why: switchRefused || null,
          run: () => startMaking(kind, g.headSha as string),
        }))
      : []),
    ...g.refs.filter(switchable).map((r) => ({
      label: `Switch to ${r.name}`,
      group: "Branches",
      why: switchRefused || null,
      run: () => setTarget(r.name),
    })),
  ];
  // The branch line: on Changes under the tools row, on History beside the repository picker.
  const headP =
    hasRemote || g.filtered ? (
      <p className="gitcfg-branches-head">
        {hasRemote ? headline(g, project) : null}
        {g.filtered ? (
          <span className="gitcfg-hint">
            {" "}
            Commits that leave {project} alone are dimmed; they are the
            gateway&apos;s history.
          </span>
        ) : null}
      </p>
    ) : null;
  // Actions, Undo, Stash and Pop. On Changes the repository picker leads it, at the top: one row
  // for what the two took apart, so the commit panel keeps the room at 1366x640.
  const toolsRow = (
    <div className="gitcfg-graph-search">
      {mode === "changes" ? picker : null}
      {mode === "history" ? (
        <>
          <TextInput
            label="Search commits"
            placeholder="Text to find"
            value={typed}
            onChange={(e: React.ChangeEvent<HTMLInputElement>) =>
              setTyped(e.target.value)
            }
          />
          <SelectInput
            label="Search in"
            value={field}
            values={SEARCH_FIELDS}
            onChange={(e: unknown) =>
              setField((selectValue(e) as SearchField) || "message")
            }
          />
        </>
      ) : null}
      <span className="gitcfg-palette-open">
        <button
          type="button"
          className="gitcfg-linkbtn"
          title="Every action on this tab, found by typing. Ctrl K opens it too."
          onClick={openPalette}
        >
          Actions (Ctrl K)
        </button>
      </span>
      <UndoButton
        repo={{ project, config }}
        onRefused={(message) => setRefusal({ message, files: [] })}
      />
      <StashButtons
        repo={{ project, config }}
        stashes={stashes}
        changeCount={changeCount}
        files={(uncommitted?.changes ?? []).reduce<string[]>(
          (all, c) => all.concat(c.files),
          [],
        )}
        onRefused={(message) =>
          setRefusal(message ? { message, files: [] } : null)
        }
      />
      {mode === "history" && changeCount > 0 && selected ? (
        <Button colorClass="secondary" onClick={() => setSelected(null)}>
          {`${changeCount} uncommitted — Commit…`}
        </Button>
      ) : null}
      {mode === "history" && query ? (
        <span className="gitcfg-hint" role="status">
          {searching
            ? "Searching…"
            : `${shown} of ${g.commits.length} shown commits match`}
        </span>
      ) : null}
    </div>
  );
  return (
    <GitCommandLog.Provider value={setLast}>
      <div className="gitcfg-branches" ref={rootRef}>
        {mode === "changes" ? (
          toolsRow
        ) : (
          <div className="gitcfg-graph-headrow">
            {picker}
            {headP}
          </div>
        )}
        {/* With no remote, the branch and the notice share one row: at 1366x640 the two rows they
            took pushed the commit panel below the fold. */}
        {!hasRemote ? (
          <div className="gitcfg-no-remote">
            <p>
              <span className="gitcfg-branches-head">
                {headline(g, project)}
              </span>{" "}
              No remote is set, so there are no remote branches here, and
              nothing to pull or push.
            </p>
            <Button colorClass="secondary" onClick={configureRemote}>
              {gatewayRepo
                ? "Set the gateway remote"
                : "Set this project's remote"}
            </Button>
          </div>
        ) : null}
        {gatewayRepo ? (
          <ConfigDrawer
            open={configOpen}
            onClose={() => setConfigOpen(false)}
          />
        ) : null}
        {mode === "changes" ? headP : null}
        {switchRefused ? <p className="gitcfg-hint">{switchRefused}</p> : null}
        {gatewayRepo ? (
          hasRemote ? (
            <GatewayRemoteToolbar
              g={g}
              project={project}
              onPullConflict={onPullConflict}
            />
          ) : null
        ) : project ? (
          <ProjectRemoteToolbar
            g={g}
            project={project}
            onPullConflict={onPullConflict}
          />
        ) : null}

        {mode === "history" && gatewayScope && hasRemote && g.branch ? (
          <div className="gitcfg-branch-tools">
            <div className="gitcfg-branch-tool-row">
              {remoteBranches.length ? (
                <>
                  <SelectInput
                    label={`Merge into ${g.branch} from`}
                    value={sourceChoice}
                    values={remoteBranches.map((n) => ({
                      label: `origin/${n}`,
                      value: n,
                    }))}
                    onChange={(e: unknown) => setUpdateSource(selectValue(e))}
                  />
                  <Button
                    colorClass="secondary"
                    disabled={updating || !sourceChoice || !!pullRefused}
                    title={pullRefused || undefined}
                    onClick={doUpdate}
                  >
                    {updating ? "Merging…" : "Merge this branch in"}
                  </Button>
                </>
              ) : (
                <span className="gitcfg-hint">
                  No other remote branch to update from. Fetch to look again.
                </span>
              )}
              {g.compare?.url &&
              !(g.branch && prs?.byBranch?.[g.branch]?.state === "open") ? (
                <span title="Opens the host's new pull request page with the title and description filled in from this branch's commits. Nothing is created until you confirm there.">
                  <Button
                    colorClass="secondary"
                    onClick={() =>
                      window.open(
                        g.compare?.url ?? "",
                        "_blank",
                        "noopener,noreferrer",
                      )
                    }
                  >
                    Open pull request
                  </Button>
                </span>
              ) : null}
              <ProtectedBranches />
              {prs?.error ? (
                <button
                  type="button"
                  className="gitcfg-linkbtn"
                  title={prs.error}
                  onClick={() => openTab("credentials")}
                >
                  Set up pull request status
                </button>
              ) : null}
              <HelpButton
                label="branch actions"
                open={helpOpen}
                onToggle={() => setHelpOpen(!helpOpen)}
              />
            </div>
            {helpOpen ? (
              <div className="gitcfg-hint">
                <p>
                  <strong>Merge into {g.branch} from</strong> is not a branch
                  switcher: it merges the last fetched copy of that branch into{" "}
                  {g.branch}. To work on a branch that exists only on the
                  remote, use its Switch button in the list. The merge is: a
                  fast-forward when {g.branch} has nothing of its own, otherwise
                  a merge commit. Refused while anything is uncommitted; a
                  conflict changes nothing and lists the files. Fetch first to
                  see the latest. Pull, by contrast, only merges the remote copy
                  of {g.branch} itself.
                </p>
                <p>
                  <strong>merged</strong> means the branch is already in the
                  remote&apos;s default branch
                  {g.defaultBase ? ` (${g.defaultBase})` : ""}. Squash and
                  rebase merges leave no trace in the history, so they only show
                  once pull request state is set up.
                </p>
                <p>
                  <strong>Delete merged branches</strong> (Settings › Policy, on
                  unless you turn it off) removes, after Fetch, a local branch
                  only when the remote no longer has it and its commits are
                  already in the remote&apos;s default branch. A branch with
                  unmerged commits is never deleted.
                </p>
              </div>
            ) : null}
          </div>
        ) : null}

        {refusal?.resolve ? (
          // A pull refused on conflicts is a state to act on, not a passing error: it says what
          // collides and offers the way through. One line, so the graph and the panel keep their
          // room at 1366x640; which resources, and the gateway's words, open over the page.
          <section
            ref={conflictsRef}
            className="gitcfg-conflicts-state"
            role="alert"
            aria-label="Pull stopped on conflicts"
          >
            <div className="gitcfg-conflicts-line">
              <h4>Conflicts: Pull stopped</h4>
              <span>
                {refusal.files.length === 1
                  ? "1 resource was"
                  : `${refusal.files.length} resources were`}{" "}
                changed both here and on the remote; nothing was pulled.
              </span>
              <button
                type="button"
                className="gitcfg-linkbtn"
                aria-expanded={conflictsOpen}
                onClick={() => setConflictsOpen(!conflictsOpen)}
              >
                {conflictsOpen ? "Hide" : "Which, and what to do"}
              </button>
              <span className="gitcfg-actions">
                <Button
                  colorClass="primary"
                  disabled={!!commitRefused}
                  title={commitRefused || undefined}
                  onClick={() => setConfirmResolve(true)}
                >
                  Resolve conflicts…
                </Button>
                <Button colorClass="secondary" onClick={() => setRefusal(null)}>
                  Not now
                </Button>
              </span>
            </div>
            {conflictsOpen ? (
              <div className="gitcfg-conflicts-pop">
                <p>
                  {refusal.files.length === 1
                    ? "This resource was"
                    : `These ${refusal.files.length} resources were`}{" "}
                  changed both here and on the remote, so nothing was pulled and
                  nothing changed. Resolve conflicts pulls again and leaves the
                  merge open: for each one, Take ours, Take theirs or edit it,
                  then Finish merge. Abort merge puts everything back.
                </p>
                <ul className="gitcfg-conflicts-files">
                  {refusal.files.map((f) => (
                    <li key={f}>
                      <code>{f}</code>
                    </li>
                  ))}
                </ul>
                <p className="gitcfg-hint">{refusal.message}</p>
              </div>
            ) : null}
          </section>
        ) : refusal ? (
          <div className="gitcfg-refusal" role="alert">
            <p>{refusal.message}</p>
            {refusal.files.length ? (
              <ul>
                {refusal.files.map((f) => (
                  <li key={f}>
                    <code>{f}</code>
                  </li>
                ))}
              </ul>
            ) : null}
          </div>
        ) : null}

        {mode === "history" ? toolsRow : null}

        <div
          ref={bodyRef}
          className="gitcfg-graph-body"
          style={bodyHeight ? { height: bodyHeight } : undefined}
        >
          <GitCommand cmd={last} label="Last action as a git command" compact />
          <div className={`gitcfg-graph-cols is-${mode}`}>
            {mode === "history" ? (
              <ScrollBox
                className="gitcfg-side"
                wrapClassName="gitcfg-side-wrap"
              >
                <div
                  className="gitcfg-view-switch"
                  role="group"
                  aria-label="View"
                >
                  {(["graph", "flow"] as const).map((v) => (
                    <button
                      key={v}
                      type="button"
                      className={`gitcfg-linkbtn${view === v ? " is-on" : ""}`}
                      aria-pressed={view === v}
                      onClick={() => setView(v)}
                    >
                      {v === "graph" ? "Graph" : "File flow"}
                    </button>
                  ))}
                </div>
                {g.activity?.length ? <Activity days={g.activity} /> : null}
                <h4>Local branches</h4>
                <ul className="gitcfg-side-list" aria-label="Local branches">
                  {localRefs.map((b) => {
                    const current = b.name === g.branch;
                    return (
                      <li
                        key={b.name}
                        data-ref={`local:${b.name}`}
                        className={current ? "is-current" : ""}
                        tabIndex={current ? -1 : 0}
                        title={`${b.upstream || "no upstream"} · ${b.subject}${
                          current ? "" : " — Switch, or double-click"
                        }`}
                        onDoubleClick={current ? undefined : activate(b.name)}
                        onKeyDown={current ? undefined : activate(b.name)}
                      >
                        <span className="gitcfg-side-name">
                          {current ? "● " : ""}
                          {b.name}
                        </span>
                        {current ? null : (
                          <button
                            type="button"
                            className="gitcfg-linkbtn"
                            disabled={switching || !!switchRefused}
                            title={
                              switchRefused ||
                              `Switches to ${b.name}: its files replace the ones here. Asks first.`
                            }
                            aria-label={`Switch to ${b.name}`}
                            onClick={() => setTarget(b.name)}
                          >
                            Switch
                          </button>
                        )}
                        {!current && !b.protectedReason ? (
                          <button
                            type="button"
                            className="gitcfg-linkbtn"
                            disabled={deleting || !!switchRefused}
                            title={
                              switchRefused ||
                              "Deletes the local branch only; the remote is not touched."
                            }
                            onClick={() => setDeleteTarget(b.name)}
                          >
                            Delete
                          </button>
                        ) : null}
                        <span className="gitcfg-badges">{badges(b)}</span>
                      </li>
                    );
                  })}
                </ul>
                <h4>Remote branches</h4>
                <ul className="gitcfg-side-list" aria-label="Remote branches">
                  {remoteRefs.map((r) => {
                    const short = r.name.replace(/^[^/]+\//, "");
                    const twin = localNames.has(short);
                    const current = twin && short === g.branch;
                    // Its local twin is the same switch; a remote-only one gets a tracking branch.
                    const branch = twin ? short : r.name;
                    return (
                      <li
                        key={r.name}
                        data-ref={`remote:${r.name}`}
                        tabIndex={current ? -1 : 0}
                        title={
                          current
                            ? "The branch you are on"
                            : twin
                              ? `Switch (or double-click) to switch to ${short}`
                              : "Switch (or double-click) to create a local branch that tracks it and switch to it. Nothing is merged."
                        }
                        onDoubleClick={current ? undefined : activate(branch)}
                        onKeyDown={current ? undefined : activate(branch)}
                      >
                        <span className="gitcfg-side-name">{r.name}</span>
                        {current ? null : (
                          <button
                            type="button"
                            className="gitcfg-linkbtn"
                            disabled={switching || !!switchRefused}
                            title={switchRefused || undefined}
                            aria-label={`Switch to ${r.name}`}
                            onClick={() => setTarget(branch)}
                          >
                            Switch
                          </button>
                        )}
                        {twin ? null : (
                          <span className="gitcfg-badges">
                            <Chip alt>remote only</Chip>
                          </span>
                        )}
                      </li>
                    );
                  })}
                </ul>
                <h4>Tags</h4>
                <ul className="gitcfg-side-list" aria-label="Tags">
                  {tags.map((t) => (
                    <li key={t.name} data-ref={`tag:${t.name}`}>
                      <span className="gitcfg-side-name">{t.name}</span>
                      <button
                        type="button"
                        className="gitcfg-linkbtn"
                        disabled={deletingTag || !!switchRefused}
                        title={
                          switchRefused ||
                          "Deletes the tag here; a copy already pushed stays on the remote."
                        }
                        onClick={() => setTagDelete(t.name)}
                      >
                        Delete
                      </button>
                    </li>
                  ))}
                </ul>
                <h4>Stashes</h4>
                <ul className="gitcfg-side-list" aria-label="Stashes">
                  {stashes.map((st) => (
                    <li
                      key={st.ref}
                      data-ref={`stash:${st.ref}`}
                      className={st.inScope ? "" : "is-dim"}
                      title={`${st.ref} · ${st.files} file(s) · ${age(st.time)}`}
                    >
                      <span className="gitcfg-side-name">{st.message}</span>
                      <button
                        type="button"
                        className="gitcfg-linkbtn"
                        aria-haspopup="menu"
                        onClick={(e) => {
                          const r = e.currentTarget.getBoundingClientRect();
                          setStashMenu({
                            stash: st,
                            x: r.left,
                            y: r.bottom,
                            back: e.currentTarget,
                          });
                        }}
                      >
                        Actions
                      </button>
                    </li>
                  ))}
                </ul>
              </ScrollBox>
            ) : null}

            {conflictGroup ? (
              <ConflictView
                key={conflictGroup.path}
                repo={{ project, config }}
                group={conflictGroup}
                onClose={() => setOpenConflict(null)}
                onRefused={(message) =>
                  setRefusal(message ? { message, files: [] } : null)
                }
              />
            ) : mode === "changes" ? null : view === "flow" ? (
              <ScrollBox
                className="gitcfg-graph-pane"
                wrapClassName="gitcfg-graph-wrap"
              >
                <FileFlowView project={project} config={config} />
              </ScrollBox>
            ) : (
              <ScrollBox
                className="gitcfg-graph-pane"
                wrapClassName="gitcfg-graph-wrap"
              >
                <div className="gitcfg-graph" style={{ height }}>
                  <svg width={width} height={height} aria-hidden="true">
                    {g.edges.map((e, i) => (
                      <path
                        key={i}
                        d={edgePath(e)}
                        fill="none"
                        strokeWidth={2}
                        style={{
                          stroke: colour(e.lane),
                          opacity: lit(g.commits[e.from]) ? 1 : 0.3,
                        }}
                      />
                    ))}
                    {g.commits.map((c, i) => (
                      <circle
                        key={c.sha}
                        cx={x(c.lane)}
                        cy={y(i)}
                        r={c.sha === g.headSha ? R + 1.5 : R}
                        strokeWidth={c.sha === g.headSha ? 2 : 0}
                        style={{
                          fill: colour(c.lane),
                          stroke: "var(--neutral-100)",
                          opacity: lit(c) ? 1 : 0.3,
                        }}
                      />
                    ))}
                  </svg>
                  <ol
                    className="gitcfg-graph-rows"
                    style={{ marginLeft: width }}
                  >
                    {g.commits.map((c) => (
                      <li
                        key={c.sha}
                        data-sha={c.sha}
                        className={[
                          c.touches ? "" : "is-dim",
                          matches
                            ? matches.has(c.sha)
                              ? "is-match"
                              : "is-nomatch"
                            : "",
                          c.sha === selected ? "is-selected" : "",
                        ].join(" ")}
                        style={{ height: ROW }}
                        tabIndex={0}
                        aria-selected={c.sha === selected}
                        onClick={() => setSelected(c.sha)}
                        onKeyDown={(e) => {
                          if (e.key === "Enter") setSelected(c.sha);
                        }}
                        onContextMenu={(e) => {
                          e.preventDefault();
                          // The menu key reports no pointer position: open it under the row.
                          const pointer = e.clientX || e.clientY;
                          openMenu(
                            c.sha,
                            e.currentTarget,
                            pointer ? e.clientX : undefined,
                            pointer ? e.clientY : undefined,
                          );
                        }}
                      >
                        {(byCommit.get(c.sha) || []).map(chip)}
                        <span className="gitcfg-graph-subject">
                          {c.subject}
                        </span>
                        <span className="gitcfg-meta">
                          {c.shortSha} · {c.author} · {age(c.time)}
                        </span>
                      </li>
                    ))}
                  </ol>
                </div>
                {g.truncated ? (
                  <p className="gitcfg-hint">
                    Showing the latest {g.commits.length} commits.{" "}
                    {limit < 500 ? (
                      <button
                        type="button"
                        className="gitcfg-linkbtn"
                        disabled={isFetching}
                        onClick={() => setLimit(Math.min(500, limit + 200))}
                      >
                        Show older commits
                      </button>
                    ) : (
                      "Search finds older ones."
                    )}
                  </p>
                ) : null}
              </ScrollBox>
            )}

            {conflictGroup ? null : selected && mode === "history" ? (
              <ScrollBox
                className="gitcfg-commit-detail"
                wrapClassName="gitcfg-detail-wrap"
              >
                <CommitDetail
                  hash={selected}
                  project={project}
                  onClose={() => setSelected(null)}
                  onActions={(el) => openMenu(selected, el)}
                />
              </ScrollBox>
            ) : merging && conflicts ? (
              <ScrollBox
                className="gitcfg-commit-detail"
                wrapClassName="gitcfg-detail-wrap"
              >
                <ConflictsPanel
                  repo={{ project, config }}
                  data={conflicts}
                  onOpen={setOpenConflict}
                  onRefused={(message) =>
                    setRefusal(message ? { message, files: [] } : null)
                  }
                />
              </ScrollBox>
            ) : uncommitted && commitShown ? (
              <ScrollBox
                className="gitcfg-commit-detail"
                wrapClassName="gitcfg-detail-wrap"
              >
                <CommitPanel
                  repo={{ project, config }}
                  data={uncommitted}
                  draft={draft}
                />
              </ScrollBox>
            ) : mode === "changes" ? (
              <div className="gitcfg-commit-detail gitcfg-nothing">
                <p>
                  Nothing to commit: every change{" "}
                  {gatewayRepo ? "on this gateway" : `to ${project}`} is in a
                  commit. History shows them.
                </p>
              </div>
            ) : null}
          </div>
        </div>

        <Modal
          open={target !== null}
          type="confirm"
          title={`Switch to ${target ?? ""}`}
          modalConfig={{
            confirmationText: (
              <>
                {combined
                  ? "Switches the whole gateway: config and every project. Open Designers pick it up on their next refresh."
                  : config
                    ? "Switches the gateway repository (the gateway's config)."
                    : `Switches ${project} for everyone editing it on this gateway. Open Designers pick it up on their next refresh.`}
                {target ? (
                  <GitCommand cmd={switchCmd(target, remoteOnly(target))} />
                ) : null}
              </>
            ),
            primaryText: "Switch",
            secondaryText: "Cancel",
            warningGeneral: true,
          }}
          onClose={() => setTarget(null)}
          onConfirm={doSwitch}
        />
        <Modal
          open={deleteTarget !== null}
          type="confirm"
          title={`Delete ${deleteTarget ?? ""}`}
          modalConfig={{
            confirmationText: (
              <>
                Deletes this local branch. The remote is not touched. Refused
                when it holds commits that are not merged or not on any remote;
                you are then asked again.
                {deleteTarget ? (
                  <GitCommand cmd={deleteBranchCmd(deleteTarget, false)} />
                ) : null}
              </>
            ),
            primaryText: "Delete",
            secondaryText: "Cancel",
            warningGeneral: true,
          }}
          onClose={() => setDeleteTarget(null)}
          onConfirm={() => {
            const b = deleteTarget;
            setDeleteTarget(null);
            if (b) doDelete(b, false);
          }}
        />
        <Modal
          open={deleteRefusal !== null}
          type="confirm"
          title={`Delete ${deleteRefusal?.branch ?? ""} anyway?`}
          modalConfig={{
            confirmationText: (
              <>
                {`${deleteRefusal?.message ?? ""} Deleting it loses those commits.`}
                {deleteRefusal ? (
                  <GitCommand
                    cmd={deleteBranchCmd(deleteRefusal.branch, true)}
                  />
                ) : null}
              </>
            ),
            primaryText: "Delete anyway",
            secondaryText: "Keep it",
            warningGeneral: true,
          }}
          onClose={() => setDeleteRefusal(null)}
          onConfirm={() => {
            const b = deleteRefusal?.branch;
            setDeleteRefusal(null);
            if (b) doDelete(b, true);
          }}
        />
        {menu ? (
          <CommitMenu
            at={{ x: menu.x, y: menu.y }}
            items={menuItems(menu.sha)}
            onClose={closeMenu}
          />
        ) : null}
        <Modal
          open={making !== null}
          type="confirm"
          title={
            making?.kind === "tag"
              ? `Create tag at ${making.sha.slice(0, 7)}`
              : `Create branch at ${making?.sha.slice(0, 7) ?? ""}`
          }
          modalConfig={{
            confirmationText: (
              <div className="gitcfg gitcfg-form">
                <TextInput
                  label={making?.kind === "tag" ? "Tag name" : "Branch name"}
                  value={refName}
                  autoFocus
                  onChange={(e: React.ChangeEvent<HTMLInputElement>) =>
                    setRefName(e.target.value)
                  }
                />
                {making?.kind === "tag" ? (
                  <>
                    <TextInput
                      label="Message (optional)"
                      value={tagMessage}
                      onChange={(e: React.ChangeEvent<HTMLInputElement>) =>
                        setTagMessage(e.target.value)
                      }
                    />
                    <p className="gitcfg-hint">
                      With a message the tag is annotated (it records who and
                      when); without one it is a plain name for the commit. The
                      tag stays on this gateway until pushed.
                    </p>
                  </>
                ) : (
                  <Checkbox
                    defaultValue={false}
                    onChange={(_e: unknown, checked: boolean) =>
                      setCheckoutAfter(checked)
                    }
                    label="Switch to it after creating"
                  />
                )}
                {making ? (
                  <GitCommand
                    cmd={
                      making.kind === "tag"
                        ? tagAtCmd(refName.trim(), making.sha, tagMessage)
                        : branchAtCmd(refName.trim(), making.sha)
                    }
                  />
                ) : null}
                {makeError ? (
                  <p className="gitcfg-dialog-error" role="alert">
                    {makeError}
                  </p>
                ) : null}
              </div>
            ),
            primaryText:
              making?.kind === "tag" ? "Create tag" : "Create branch",
            secondaryText: "Cancel",
            primaryDisabled: !refName.trim() || creatingBranch || creatingTag,
          }}
          onClose={() => setMaking(null)}
          onConfirm={doMake}
        />
        <Modal
          open={applying !== null}
          type="confirm"
          title={
            applying?.kind === "pick"
              ? `Cherry-pick ${applying.sha.slice(0, 7)} onto ${g.branch ?? ""}`
              : `Revert ${applying?.sha.slice(0, 7) ?? ""}`
          }
          modalConfig={{
            confirmationText: (
              <>
                {applying?.kind === "pick"
                  ? `Applies this commit's change onto ${g.branch} as a new commit by you. Refused while anything is uncommitted; a conflict is undone and nothing changes.`
                  : `Makes a new commit on ${g.branch ?? "the current branch"} that undoes this one, by you. Refused while anything is uncommitted; a conflict is undone and nothing changes.`}
                {applying ? (
                  <GitCommand
                    cmd={
                      applying.kind === "pick"
                        ? pickCmd(applying.sha)
                        : revertCmd(applying.sha)
                    }
                  />
                ) : null}
              </>
            ),
            primaryText: applying?.kind === "pick" ? "Cherry-pick" : "Revert",
            secondaryText: "Cancel",
          }}
          onClose={() => setApplying(null)}
          onConfirm={doApply}
        />
        <Modal
          open={confirmResolve}
          type="confirm"
          title="Resolve conflicts"
          modalConfig={{
            confirmationText: (
              <>
                {`Pulls again and leaves the merge open with its conflicts, so you can keep one side of each resource or edit it on this page. Nothing reaches the gateway until you Finish merge; Abort merge puts every file back. While it is open nothing else can be committed in ${gatewayRepo ? "the gateway repository (the config auto-commit waits)" : project}.`}
                {confirmResolve ? <GitCommand cmd={resolvePullCmd()} /> : null}
              </>
            ),
            primaryText: "Resolve conflicts",
            secondaryText: "Cancel",
            warningGeneral: true,
          }}
          onClose={() => setConfirmResolve(false)}
          onConfirm={doResolvePull}
        />
        <Modal
          open={!!restoreSha}
          type="confirm"
          title="Restore this version"
          modalConfig={{
            confirmationText: restoreSha
              ? `Restore the gateway's config to ${restoreSha.slice(0, 7)}? This rewrites config on disk to exactly this version — any uncommitted config changes (including new, untracked files) are discarded — and applies it to the running gateway immediately, so live resources (database/device connections, etc.) may briefly drop. Inline encrypted secrets are tied to this gateway's encryption key.`
              : "",
            primaryText: "Restore",
            secondaryText: "Cancel",
            warningGeneral: true,
          }}
          onClose={() => setRestoreSha(null)}
          onConfirm={doRestore}
        />
        <ResetDialog
          key={resetting ?? ""}
          repo={{ project, config }}
          branch={g.branch ?? ""}
          sha={resetting}
          onClose={() => setResetting(null)}
          onConfirm={doReset}
        />
        {stashMenu ? (
          <CommitMenu
            at={{ x: stashMenu.x, y: stashMenu.y }}
            items={stashItems(stashMenu.stash)}
            label="Stash actions"
            onClose={() => {
              stashMenu.back.focus();
              setStashMenu(null);
            }}
          />
        ) : null}
        <Modal
          open={dropping !== null}
          type="confirm"
          title={`Drop stash "${dropping?.message ?? ""}"`}
          modalConfig={{
            confirmationText: (
              <>
                {`Throws away this stash and its ${dropping?.files ?? 0} file change(s). It cannot be undone from this page.`}
                {dropping ? (
                  <GitCommand cmd={stashActionCmd("drop", dropping.ref)} />
                ) : null}
              </>
            ),
            primaryText: "Drop",
            secondaryText: "Cancel",
            warningGeneral: true,
          }}
          onClose={() => setDropping(null)}
          onConfirm={() => {
            const st = dropping;
            setDropping(null);
            if (st) doStash(st.sha, "drop", st.ref);
          }}
        />
        <Modal
          open={tagDelete !== null}
          type="confirm"
          title={`Delete tag ${tagDelete ?? ""}`}
          modalConfig={{
            confirmationText: (
              <>
                Deletes the tag on this gateway. A copy already pushed stays on
                the remote.
                {tagDelete ? (
                  <GitCommand cmd={deleteTagCmd(tagDelete)} />
                ) : null}
              </>
            ),
            primaryText: "Delete",
            secondaryText: "Cancel",
            warningGeneral: true,
          }}
          onClose={() => setTagDelete(null)}
          onConfirm={() => {
            const name = tagDelete;
            setTagDelete(null);
            if (name)
              deleteTag({ project, config, name })
                .unwrap()
                .then((r) => {
                  setLast(deleteTagCmd(name));
                  toasts.notifySuccess(r.message);
                })
                .catch(errorToast(toasts, "Could not delete the tag"));
          }}
        />
      </div>
      {paletteOpen ? (
        <CommandPalette
          root={rootRef.current}
          extra={paletteExtra}
          onClose={() => setPaletteOpen(false)}
        />
      ) : null}
    </GitCommandLog.Provider>
  );
};

export { CONFIG_REPO };

// Changes and History: the gateway repository or any versioned project, picked at the top. Changes
// shows what is uncommitted (or in conflict) and the remote's buttons; History the graph.
const GraphView = ({
  repo,
  onRepo,
  mode,
}: {
  repo: string;
  onRepo: (repo: string) => void;
  mode: Mode;
}) => {
  const { data: projects, isFetching: projectsFetching } =
    useGetProjectsQuery();
  const versioned = (projects?.projects ?? []).filter((p) => p.versioned);
  const project = repo === CONFIG_REPO ? undefined : repo;
  // Whether the last list read to the end has the picked project unversioned: kept through a
  // reread (many actions reload the list), so the picker's label does not flicker meanwhile.
  const settled = React.useRef<{ project?: string; unversioned: boolean }>({
    unversioned: false,
  });
  if (projects && !projectsFetching) {
    settled.current = {
      project,
      unversioned: projects.projects.some(
        (p) => p.name === project && !p.versioned,
      ),
    };
  }
  const unversioned =
    settled.current.project === project && settled.current.unversioned;
  // A pick remounts RepoGraph (keyed by repository) and the picker inside it, so focus would fall
  // to the page's start: once the new picker is drawn, it gets focus back.
  const pickerRef = React.useRef<HTMLDivElement>(null);
  const picked = React.useRef(false);
  React.useEffect(() => {
    if (!picked.current) return;
    picked.current = false;
    pickerRef.current?.querySelector<HTMLElement>('[role="combobox"]')?.focus();
  }, [repo]);
  const picker = (
    <div className="gitcfg-graph-picker" ref={pickerRef}>
      <SelectInput
        label="Repository"
        value={repo}
        values={[
          { label: "Gateway repository", value: CONFIG_REPO },
          ...versioned.map((p) => ({ label: p.name, value: p.name })),
          // A project a drawer opened before the list has it (still loading, or not versioned)
          // is listed too: a value with no option draws a blank picker.
          ...(project && !versioned.some((p) => p.name === project)
            ? [
                {
                  // Said only when a list read to the end has it unversioned: a project the list
                  // does not have (gone, or newer than the list) gets no label.
                  label: unversioned ? `${project} (not versioned)` : project,
                  value: project,
                },
              ]
            : []),
        ]}
        onChange={(e: unknown) => {
          const next = selectValue(e) || CONFIG_REPO;
          if (next !== repo) picked.current = true;
          onRepo(next);
        }}
      />
    </div>
  );
  return (
    <section className="gitcfg-graph-tab">
      <RepoGraph
        key={repo}
        project={project}
        config={!project}
        mode={mode}
        picker={picker}
      />
    </section>
  );
};

export default GraphView;

import React from "react";
import {
  Button,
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
  useDeleteBranchMutation,
  useGetBranchGraphQuery,
  useGetBranchPrsQuery,
  useGetProjectsQuery,
  useGetRemoteQuery,
  useGetStatusQuery,
  useSetProtectedBranchesMutation,
  useUpdateFromBranchMutation,
} from "./GitConfig.service";
import { HelpButton, SelectInput } from "./fields";
import { useOpenTab } from "./tabs";
import { selectValue } from "./selectValue";
import { errorToast } from "./errors";
import ConfigDrawer from "./ConfigDrawer";
import ScrollBox from "./ScrollBox";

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
    return <>The gateway config is on {b}.</>;
  }
  return (
    <>
      {project ? "This project" : "It"} is on {b} for everyone editing it.
    </>
  );
};

interface Props {
  project?: string;
  config?: boolean;
  // In a drawer: less height to spare than on the page.
  compact?: boolean;
  // Opens where this project's own remote is set (Separate); the gateway's is opened here.
  onConfigureRemote?: () => void;
}

// Read-only commit graph and branch list for one repository, plus a switch for admins. The lanes
// come from the gateway, so this only draws.
// Branches the gateway never auto-commits onto: changes made there stay pending until the user
// switches to a branch of their own. Empty for a repository whose default branch is not protected.
const ProtectedBranches = () => {
  const { data: remote } = useGetRemoteQuery();
  const [save, { isLoading }] = useSetProtectedBranchesMutation();
  const toasts = useToastNotifications();
  const [text, setText] = React.useState<string | null>(null);
  const shown = text ?? remote?.protectedBranches ?? "";
  return (
    <span
      className="gitcfg-check"
      title="Branches that need a pull request. The gateway does not auto-commit onto them: its changes stay pending until you switch to another branch, and Pull only fast-forwards them. Comma separated; leave empty if none."
    >
      Protected branches
      <input
        type="text"
        value={shown}
        placeholder="none"
        onChange={(e) => setText(e.target.value)}
      />
      <Button
        colorClass="secondary"
        disabled={
          isLoading ||
          text === null ||
          text === (remote?.protectedBranches ?? "")
        }
        onClick={() =>
          save({ branches: shown })
            .unwrap()
            .then(() => {
              setText(null);
              toasts.notifySuccess("Saved");
            })
            .catch(errorToast(toasts, "Could not save"))
        }
      >
        Save
      </Button>
    </span>
  );
};

const BranchesView = ({
  project,
  config,
  compact,
  onConfigureRemote,
}: Props) => {
  const {
    data: g,
    isFetching,
    error,
  } = useGetBranchGraphQuery({
    project,
    config,
  });
  const [checkout, { isLoading: switching }] = useCheckoutBranchMutation();
  const [deleteBranch, { isLoading: deleting }] = useDeleteBranchMutation();
  const [updateFrom, { isLoading: updating }] = useUpdateFromBranchMutation();
  const openTab = useOpenTab();
  const { data: status } = useGetStatusQuery();
  // Update-from, pull request state and prune act on the gateway repository only.
  const gatewayScope = !!config || status?.layout === "combined";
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
  const toasts = useToastNotifications();
  const { data: remote } = useGetRemoteQuery();
  const { data: projects } = useGetProjectsQuery(undefined, {
    skip: !project,
  });
  const [configOpen, setConfigOpen] = React.useState(false);
  const [target, setTarget] = React.useState<string | null>(null);
  const [refusal, setRefusal] = React.useState<{
    message: string;
    files: string[];
  } | null>(null);

  if (isFetching && !g) return <Loading isLoading={true} />;
  if (!g) {
    return (
      <p className="gitcfg-empty">
        {(error as any)?.data?.error || "No branch graph for this repository."}
      </p>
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

  const doSwitch = () => {
    const branch = target;
    setTarget(null);
    if (!branch) return;
    setRefusal(null);
    checkout({ project, config, branch })
      .unwrap()
      .then((r) => {
        if (r.ok) toasts.notifySuccess(r.message);
        else setRefusal({ message: r.message, files: r.files || [] });
      })
      .catch(errorToast(toasts, "Could not switch branch"));
  };

  const chip = (r: GraphRef) => {
    // A remote branch with a local twin is the same switch; keep the chip a label.
    const canSwitch =
      r.type !== "tag" &&
      !r.head &&
      !(r.type === "remote" && localNames.has(r.name.replace(/^[^/]+\//, "")));
    const label = `${r.head ? "HEAD › " : ""}${r.name}`;
    return (
      <span key={`${r.type}-${r.name}`} className="gitcfg-ref-chip">
        {canSwitch ? (
          <button
            type="button"
            className={`gitcfg-ref gitcfg-ref-${r.type}`}
            disabled={switching || !!switchRefused}
            onClick={() => setTarget(r.name)}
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
  // A branch that exists only on the remote has no local row to switch from.
  const remoteOnly = g.refs.filter(
    (r) =>
      r.type === "remote" &&
      !/\/HEAD$/.test(r.name) &&
      !localNames.has(r.name.replace(/^[^/]+\//, "")),
  );
  const defaultName = (g.defaultBase || "").replace(/^origin\//, "");
  const sourceChoice =
    updateSource ??
    (remoteBranches.includes(defaultName) ? defaultName : remoteBranches[0]) ??
    "";

  const doUpdate = () => {
    setRefusal(null);
    updateFrom({ branch: sourceChoice })
      .unwrap()
      .then((r) => {
        if (r.kind === "conflict") {
          setRefusal({ message: r.message, files: r.files });
        } else {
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
  const configureRemote =
    gatewayRepo || !onConfigureRemote
      ? () => setConfigOpen(true)
      : onConfigureRemote;

  return (
    <div className="gitcfg-branches">
      {!hasRemote ? (
        <div className="gitcfg-no-remote">
          <p>
            No remote is set, so there are no remote branches here, and nothing
            to pull or push.
          </p>
          <Button colorClass="secondary" onClick={configureRemote}>
            {gatewayRepo
              ? "Set the gateway remote"
              : "Set this project's remote"}
          </Button>
        </div>
      ) : null}
      {gatewayRepo ? (
        <ConfigDrawer open={configOpen} onClose={() => setConfigOpen(false)} />
      ) : null}
      <p className="gitcfg-branches-head">
        {headline(g, project)}
        {g.filtered ? (
          <span className="gitcfg-hint">
            {" "}
            Commits that leave {project} alone are dimmed; they are the
            gateway&apos;s history.
          </span>
        ) : null}
      </p>
      {switchRefused ? <p className="gitcfg-hint">{switchRefused}</p> : null}

      {gatewayScope && hasRemote && g.branch ? (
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
                  disabled={updating || !sourceChoice}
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
                {g.branch}. To work on a branch that exists only on the remote,
                use its Check out button in the list. The merge is: a
                fast-forward when {g.branch} has nothing of its own, otherwise a
                merge commit. Refused while anything is uncommitted; a conflict
                changes nothing and lists the files. Fetch first to see the
                latest. Pull, by contrast, only merges the remote copy of{" "}
                {g.branch} itself.
              </p>
              <p>
                <strong>merged</strong> means the branch is already in the
                remote&apos;s default branch
                {g.defaultBase ? ` (${g.defaultBase})` : ""}. Squash and rebase
                merges leave no trace in the history, so they only show once
                pull request state is set up.
              </p>
              <p>
                <strong>Delete merged branches on Fetch</strong> (next to Fetch,
                on unless you turn it off) removes a local branch only when the
                remote no longer has it and its commits are already in the
                remote&apos;s default branch. A branch with unmerged commits is
                never deleted.
              </p>
            </div>
          ) : null}
        </div>
      ) : null}

      {refusal ? (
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

      <div className={`gitcfg-branches-body${compact ? " is-compact" : ""}`}>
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
                    opacity: g.commits[e.from].touches ? 1 : 0.3,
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
                    opacity: c.touches ? 1 : 0.3,
                  }}
                />
              ))}
            </svg>
            <ol className="gitcfg-graph-rows" style={{ marginLeft: width }}>
              {g.commits.map((c) => (
                <li
                  key={c.sha}
                  className={c.touches ? "" : "is-dim"}
                  style={{ height: ROW }}
                >
                  {(byCommit.get(c.sha) || []).map(chip)}
                  <span className="gitcfg-graph-subject">{c.subject}</span>
                  <span className="gitcfg-meta">
                    {c.shortSha} · {c.author} · {age(c.time)}
                  </span>
                </li>
              ))}
            </ol>
          </div>
          {g.truncated ? (
            <p className="gitcfg-hint">
              Showing the latest {g.commits.length} commits.
            </p>
          ) : null}
        </ScrollBox>

        <ScrollBox
          className="gitcfg-branch-list"
          wrapClassName="gitcfg-branch-wrap"
        >
          <table className="gitcfg-table">
            <thead>
              <tr>
                <th>Branch</th>
                <th>Last commit</th>
                <th />
              </tr>
            </thead>
            <tbody>
              {g.branches.map((b) => {
                const current = b.name === g.branch;
                return (
                  <tr key={b.name}>
                    <td>
                      <span className="gitcfg-proj-name">
                        {current ? "● " : ""}
                        {b.name}
                      </span>
                      <span className="gitcfg-proj-title">
                        {b.upstream || "no upstream"}
                      </span>
                      <span className="gitcfg-badges">{badges(b)}</span>
                    </td>
                    <td>
                      <span className="gitcfg-graph-subject">{b.subject}</span>
                      <span className="gitcfg-proj-title">{age(b.time)}</span>
                    </td>
                    <td className="gitcfg-table-act">
                      <Button
                        colorClass="secondary"
                        disabled={current || switching || !!switchRefused}
                        onClick={() => setTarget(b.name)}
                      >
                        {current
                          ? "Checked out"
                          : switchRefused
                            ? "Switch (not allowed by policy)"
                            : "Switch to this branch"}
                      </Button>
                      {!current && !b.protectedReason ? (
                        <Button
                          colorClass="secondary"
                          disabled={deleting || !!switchRefused}
                          title={
                            switchRefused ||
                            "Deletes the local branch only; the remote is not touched."
                          }
                          onClick={() => setDeleteTarget(b.name)}
                        >
                          Delete
                        </Button>
                      ) : null}
                    </td>
                  </tr>
                );
              })}
              {remoteOnly.map((r) => {
                const c = g.commits.find((x) => x.sha === r.sha);
                return (
                  <tr key={r.name}>
                    <td>
                      <span className="gitcfg-proj-name">
                        {r.name.replace(/^[^/]+\//, "")}
                      </span>
                      <span className="gitcfg-proj-title">{r.name}</span>
                      <span className="gitcfg-badges">
                        <Chip alt>remote only</Chip>
                      </span>
                    </td>
                    <td>
                      <span className="gitcfg-graph-subject">
                        {c?.subject ?? ""}
                      </span>
                      <span className="gitcfg-proj-title">
                        {c ? age(c.time) : ""}
                      </span>
                    </td>
                    <td className="gitcfg-table-act">
                      <Button
                        colorClass="secondary"
                        disabled={switching || !!switchRefused}
                        title="Creates a local branch that tracks it and checks it out. Nothing is merged."
                        onClick={() => setTarget(r.name)}
                      >
                        {switchRefused
                          ? "Check out (not allowed by policy)"
                          : "Check out"}
                      </Button>
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </ScrollBox>
      </div>

      <Modal
        open={target !== null}
        type="confirm"
        title={`Switch to ${target ?? ""}`}
        modalConfig={{
          confirmationText: combined
            ? "Switches the whole gateway: config and every project. Open Designers pick it up on their next refresh."
            : config
              ? "Switches the gateway config."
              : `Switches ${project} for everyone editing it on this gateway. Open Designers pick it up on their next refresh.`,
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
          confirmationText:
            "Deletes this local branch. The remote is not touched. Refused when it holds commits that are not merged or not on any remote; you are then asked again.",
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
          confirmationText: `${deleteRefusal?.message ?? ""} Deleting it loses those commits.`,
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
    </div>
  );
};

export default BranchesView;

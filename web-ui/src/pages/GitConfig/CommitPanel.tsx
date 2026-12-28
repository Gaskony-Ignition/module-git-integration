import React from "react";
import { useSelector } from "react-redux";
import { Button, Modal, useToastNotifications } from "../../webui";
import {
  RepoArg,
  UncommittedResp,
  useCommitChangesMutation,
  useCommitHoldMutation,
  useDiscardMutation,
  useGetStatusQuery,
  useLazyGetFileDiffQuery,
} from "./GitConfig.service";
import DiffViewer from "./DiffViewer";
import { TextArea } from "./fields";
import { errorMessage } from "./errors";
import { GitCommand, useRecordCommand } from "./gitCommand";
import { combinedFor, commitCmd, discardCmd, repoPrefix } from "./commands";

// The message without the gateway's own Gateway-Mode trailer, which the commit adds back.
const withoutTrailer = (m: string) =>
  m.replace(/\n+Gateway-Mode: .*\s*$/, "").trim();

// A dialog's list, cut short so the dialog fits a laptop screen with no scroll bar inside it.
export const ShortList = ({
  label,
  items,
  total,
  max = 6,
}: {
  label: string;
  items: React.ReactNode[];
  total?: number;
  max?: number;
}) => {
  const more = (total ?? items.length) - Math.min(items.length, max);
  return (
    <ul className="gitcfg-short-list" aria-label={label}>
      {items.slice(0, max).map((it, i) => (
        <li key={i}>{typeof it === "string" ? <code>{it}</code> : it}</li>
      ))}
      {more > 0 ? <li className="gitcfg-hint">and {more} more</li> : null}
    </ul>
  );
};

// How often the panel renews the gateway's 45 s hold on the config auto-commit: one renewal can be
// missed before the hold lapses.
const HOLD_RENEW_MS = 20000;
// The hold a hidden tab asks for, longer than its timers' once-a-minute run (the gateway's longest).
const HIDDEN_HOLD_MS = 120000;

// Ticks whole resources (or files) of the picked repository to commit, a message, Amend. The
// gateway commits only the ticked ones, with --only, as the signed-in user.
// The ticks, message and Amend of a commit being written, held by the page so they outlive the panel.
export const useCommitDraft = () => {
  const [ticked, setTicked] = React.useState<Set<string>>(new Set());
  const [message, setMessage] = React.useState("");
  const [amend, setAmend] = React.useState(false);
  return { ticked, setTicked, message, setMessage, amend, setAmend };
};
export type CommitDraft = ReturnType<typeof useCommitDraft>;

// The auto-commit sweeps every 15 s and would commit the ticked files and the rest under the
// user, so it is held while something is ticked or typed, and only then: an open tab alone never
// stops it. Run by the page with the draft, so it also holds while a commit is open in its place.
export const useCommitHold = (
  config: boolean,
  draft: CommitDraft,
  data?: UncommittedResp,
) => {
  const { data: status } = useGetStatusQuery();
  const refused = status?.policy?.refused?.DESIGNER_COMMIT;
  const [hold] = useCommitHoldMutation();
  const chosen = (data?.changes ?? []).some((c) => draft.ticked.has(c.path));
  const composing = config && !refused && (chosen || !!draft.message.trim());
  React.useEffect(() => {
    if (!composing) return undefined;
    // A hidden tab's timers can run once a minute (Chrome, after 5 minutes hidden), so while it is
    // hidden each renewal asks for the gateway's longer hold; it renews as the tab is hidden and
    // shown again too, so neither starts on a lease that is nearly spent.
    const renew = () =>
      hold(document.hidden ? { ms: HIDDEN_HOLD_MS } : undefined);
    renew();
    const t = window.setInterval(renew, HOLD_RENEW_MS);
    document.addEventListener("visibilitychange", renew);
    return () => {
      window.clearInterval(t);
      document.removeEventListener("visibilitychange", renew);
    };
  }, [composing, hold]);
};

type MutationEntry = {
  status?: string;
  endpointName?: string;
  startedTimeStamp?: number;
  fulfilledTimeStamp?: number;
};

// The last moment one of the page's own operations (commit, discard, stash, reset, undo, …) was
// running, from the API's mutation state. The hold's renewal changes nothing in the list.
const usePageBusy = () => {
  const mutations = useSelector(
    (s: { gitConfigApi?: { mutations?: Record<string, MutationEntry> } }) =>
      s.gitConfigApi?.mutations,
  );
  let pending = false;
  let ended = 0;
  for (const m of Object.values(mutations ?? {})) {
    if (!m || m.endpointName === "commitHold") continue;
    if (m.status === "pending") pending = true;
    else ended = Math.max(ended, m.fulfilledTimeStamp ?? 0);
  }
  const last = React.useRef(0);
  const was = React.useRef(false);
  // A refused one leaves no end time: it ended when it was last seen running.
  if (pending || was.current) last.current = Math.max(last.current, Date.now());
  was.current = pending;
  last.current = Math.max(last.current, ended);
  return { pending, last: last.current };
};

// A ticked file can leave the uncommitted list without the page doing it: the gateway's
// auto-commit once its hold is gone (a frozen tab renews nothing; a module restart drops the
// hold), or a commit made elsewhere. The ticks would then just vanish, so each list read is
// compared with the one before and the page says so. A list read while one of the page's own
// operations ran, or the first one after, only becomes the new baseline. Ticks are kept to what
// the list has, so a file that comes back is not silently ticked again.
export const useTicksGone = (
  repoKey: string,
  draft: CommitDraft,
  data?: UncommittedResp,
  startedAt?: number,
) => {
  const toasts = useToastNotifications();
  const busy = usePageBusy();
  const busyRef = React.useRef(busy);
  busyRef.current = busy;
  const before = React.useRef<{
    key: string;
    paths: Set<string>;
    at: number;
  } | null>(null);
  const ticked = React.useRef(draft.ticked);
  ticked.current = draft.ticked;
  // When the request for the list just read started (read with the list, not on its own: a new
  // request starting must not move the baseline).
  const started = React.useRef(startedAt);
  started.current = startedAt;
  const { setTicked } = draft;
  React.useEffect(() => {
    if (!data) return;
    const paths = new Set(data.changes.map((c) => c.path));
    const was = before.current;
    before.current = { key: repoKey, paths, at: started.current ?? Date.now() };
    if (!was || was.key !== repoKey) return;
    const kept = [...ticked.current].filter((p) => paths.has(p));
    if (kept.length !== ticked.current.size) setTicked(new Set(kept));
    const { pending, last } = busyRef.current;
    if (pending || last >= was.at) return;
    const gone = [...ticked.current].filter(
      (p) => was.paths.has(p) && !paths.has(p),
    );
    if (gone.length) {
      const why = repoKey.startsWith("config")
        ? "probably the gateway's auto-commit"
        : "committed or put back elsewhere, in the Designer or another page";
      toasts.notifyError(
        `${gone.length} ticked file(s) no longer uncommitted, though not committed from this panel (${why}): ${gone.join(", ")}`,
      );
    }
  }, [data, repoKey, setTicked, toasts]);
};

const CommitPanel = ({
  repo,
  data,
  draft,
}: {
  repo: RepoArg;
  data: UncommittedResp;
  draft: CommitDraft;
}) => {
  const toasts = useToastNotifications();
  const { data: status } = useGetStatusQuery();
  const refused = status?.policy?.refused?.DESIGNER_COMMIT;
  const [commit, { isLoading: committing }] = useCommitChangesMutation();
  const discardRefused = status?.policy?.refused?.RESET_UNDO;
  const [discard, { isLoading: discarding }] = useDiscardMutation();
  const [confirmDiscard, setConfirmDiscard] = React.useState(false);
  const { ticked, setTicked, message, setMessage, amend, setAmend } = draft;
  const [error, setError] = React.useState<string | null>(null);
  const record = useRecordCommand();
  // The change to one resource, uncommitted against the last commit: the no-hash file diff.
  const [showDiff, { data: diff, isFetching: diffLoading, error: diffError }] =
    useLazyGetFileDiffQuery();
  const [diffOf, setDiffOf] = React.useState<string | null>(null);
  const openDiff = (c: UncommittedResp["changes"][number]) => {
    if (diffOf === c.path) {
      setDiffOf(null);
      return;
    }
    // A resource's data file, not its resource.json, as a commit's diff shows it.
    const file =
      c.files.find(
        (f) => !/\/(resource|unary-resource)\.json$|\/thumbnail\.png$/.test(f),
      ) ?? c.files[0];
    setDiffOf(c.path);
    showDiff({ path: file, project: repo.project });
  };
  const paths = data.changes.map((c) => c.path);
  // A resource that is no longer changed drops out of the ticks.
  const chosen = paths.filter((p) => ticked.has(p));
  const chosenChanges = data.changes.filter((c) => ticked.has(c.path));
  const prefix = repoPrefix(
    combinedFor(status?.layout, repo.project),
    repo.project,
  );
  const pushed = data.head?.pushed;
  const noHead = !data.head;
  const toggle = (p: string, on: boolean) => {
    const next = new Set(ticked);
    if (on) next.add(p);
    else next.delete(p);
    setTicked(next);
  };
  const doCommit = () => {
    setError(null);
    const cmd = commitCmd(prefix, chosenChanges, message, amend);
    commit({ ...repo, paths: chosen, message: message.trim(), amend })
      .unwrap()
      .then((r) => {
        record(cmd);
        toasts.notifySuccess(r.message);
        setTicked(new Set());
        setMessage("");
        setAmend(false);
      })
      .catch((e) => setError(errorMessage(e)));
  };
  const doDiscard = () => {
    setConfirmDiscard(false);
    setError(null);
    const cmd = discardCmd(prefix, chosenChanges);
    discard({ ...repo, paths: chosen })
      .unwrap()
      .then((r) => {
        record(cmd);
        toasts.notifySuccess(r.message);
        setTicked(new Set());
      })
      .catch((e) => setError(errorMessage(e)));
  };
  return (
    <div className="gitcfg-commit-panel" aria-label="Commit changes">
      {/* The changes (and a change's diff) scroll in their own area; the message, Amend, Commit
          and Discard stay at the panel's foot, so Commit is on screen at 1366x640 however many
          resources changed. */}
      <div className="gitcfg-commit-detail-head">
        <h4>Uncommitted changes ({data.changes.length})</h4>
        <label className="gitcfg-check">
          <input
            type="checkbox"
            aria-label="Tick all"
            checked={chosen.length === paths.length && paths.length > 0}
            onChange={(e) => setTicked(new Set(e.target.checked ? paths : []))}
          />
          <span>All</span>
        </label>
      </div>
      <div className="gitcfg-commit-scroll">
        {data.changes.length === 0 ? (
          <p className="gitcfg-hint" role="status">
            Nothing left to commit: these changes were committed meanwhile. Your
            message is kept.
          </p>
        ) : null}
        <ul className="gitcfg-commit-list" aria-label="Uncommitted changes">
          {data.changes.map((c) => (
            <li key={c.path} data-path={c.path} title={c.files.join("\n")}>
              <label className="gitcfg-check">
                <input
                  type="checkbox"
                  checked={ticked.has(c.path)}
                  onChange={(e) => toggle(c.path, e.target.checked)}
                />
                <span className="gitcfg-commit-path">{c.path}</span>
                <span className={`gitcfg-commit-kind is-${c.kind}`}>
                  {c.kind}
                </span>
              </label>
              <button
                type="button"
                className="gitcfg-linkbtn"
                aria-expanded={diffOf === c.path}
                aria-label={`What changed in ${c.path}`}
                onClick={() => openDiff(c)}
              >
                {diffOf === c.path ? "Hide" : "What changed"}
              </button>
            </li>
          ))}
        </ul>
        {diffOf ? (
          <div
            className="gitcfg-commit-diff"
            aria-label={`Change to ${diffOf}`}
          >
            {diffLoading ? (
              <p className="gitcfg-hint">Reading the change…</p>
            ) : diffError ? (
              <p className="gitcfg-dialog-error" role="alert">
                {errorMessage(diffError)}
              </p>
            ) : diff ? (
              <DiffViewer
                path={diffOf}
                oldText={diff.old}
                newText={diff.new}
                components={diff.components}
                fixedMode="inline"
              />
            ) : null}
          </div>
        ) : null}
      </div>
      <div className="gitcfg-commit-foot">
        <TextArea
          label="Commit message"
          rows={2}
          value={message}
          onChange={(e: React.ChangeEvent<HTMLTextAreaElement>) =>
            setMessage(e.target.value)
          }
        />
        {pushed ? (
          <p className="gitcfg-hint">
            Amend is off: the last commit is already on {pushed}.
          </p>
        ) : null}
        {refused ? <p className="gitcfg-hint">{refused}</p> : null}
        {error ? (
          <p className="gitcfg-dialog-error" role="alert">
            {error}
          </p>
        ) : null}
        <div className="gitcfg-commit-actions">
          <label
            className="gitcfg-check"
            title={
              noHead
                ? "There is no commit to amend yet."
                : pushed
                  ? `The last commit is already on ${pushed}; amending it would rewrite history others may have.`
                  : "Rewrites the last commit with this message and the ticked resources added to it."
            }
          >
            <input
              type="checkbox"
              aria-label="Amend the last commit"
              checked={amend}
              disabled={noHead || !!pushed}
              onChange={(e) => {
                setAmend(e.target.checked);
                if (e.target.checked && !message.trim() && data.head)
                  setMessage(withoutTrailer(data.head.message));
              }}
            />
            <span>Amend the last commit</span>
          </label>
          <Button
            colorClass="primary"
            disabled={
              !!refused ||
              committing ||
              !message.trim() ||
              (!amend && chosen.length === 0)
            }
            title={refused || undefined}
            onClick={doCommit}
          >
            {committing
              ? "Committing…"
              : amend
                ? "Amend"
                : `Commit ${chosen.length || ""}`.trim()}
          </Button>
          <Button
            colorClass="secondary"
            disabled={!!discardRefused || discarding || chosen.length === 0}
            title={
              discardRefused ||
              "Throws away the uncommitted changes to the ticked resources. They are kept in a backup, so Undo can put them back."
            }
            onClick={() => setConfirmDiscard(true)}
          >
            {discarding ? "Discarding…" : "Discard…"}
          </Button>
        </div>
        {chosen.length || amend ? (
          <GitCommand cmd={commitCmd(prefix, chosenChanges, message, amend)} />
        ) : null}
      </div>
      <Modal
        open={confirmDiscard}
        type="confirm"
        title={`Discard ${chosen.length} change(s)`}
        modalConfig={{
          confirmationText: (
            <div className="gitcfg">
              <p>
                Puts these back as they are in the last commit, for everyone
                using this gateway. Open Designers pick it up on their next
                refresh. What is thrown away is kept in a backup for 7 days;
                Undo puts it back.
              </p>
              <ShortList label="To discard" items={chosen} />
              <GitCommand cmd={discardCmd(prefix, chosenChanges)} />
            </div>
          ),
          primaryText: "Discard",
          secondaryText: "Cancel",
          warningGeneral: true,
        }}
        onClose={() => setConfirmDiscard(false)}
        onConfirm={doDiscard}
      />
    </div>
  );
};

export default CommitPanel;

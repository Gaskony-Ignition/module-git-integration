import React from "react";
import { Button, useToastNotifications } from "../../webui";
import {
  RepoArg,
  UncommittedResp,
  useCommitChangesMutation,
  useGetStatusQuery,
} from "./GitConfig.service";
import { TextArea } from "./fields";
import { errorMessage } from "./errors";

// The message without the gateway's own Gateway-Mode trailer, which the commit adds back.
const withoutTrailer = (m: string) =>
  m.replace(/\n+Gateway-Mode: .*\s*$/, "").trim();

// Ticks whole resources (or files) of the picked repository to commit, a message, Amend. The
// gateway commits only the ticked ones, with --only, as the signed-in user.
const CommitPanel = ({
  repo,
  data,
}: {
  repo: RepoArg;
  data: UncommittedResp;
}) => {
  const toasts = useToastNotifications();
  const { data: status } = useGetStatusQuery();
  const refused = status?.policy?.refused?.DESIGNER_COMMIT;
  const [commit, { isLoading: committing }] = useCommitChangesMutation();
  const [ticked, setTicked] = React.useState<Set<string>>(new Set());
  const [message, setMessage] = React.useState("");
  const [amend, setAmend] = React.useState(false);
  const [error, setError] = React.useState<string | null>(null);
  const paths = data.changes.map((c) => c.path);
  // A resource that is no longer changed drops out of the ticks.
  const chosen = paths.filter((p) => ticked.has(p));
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
    commit({ ...repo, paths: chosen, message: message.trim(), amend })
      .unwrap()
      .then((r) => {
        toasts.notifySuccess(r.message);
        setTicked(new Set());
        setMessage("");
        setAmend(false);
      })
      .catch((e) => setError(errorMessage(e)));
  };
  return (
    <div className="gitcfg-commit-panel" aria-label="Commit changes">
      <div className="gitcfg-commit-detail-head">
        <h4>Uncommitted changes ({data.changes.length})</h4>
      </div>
      <label className="gitcfg-check">
        <input
          type="checkbox"
          aria-label="Tick all"
          checked={chosen.length === paths.length && paths.length > 0}
          onChange={(e) => setTicked(new Set(e.target.checked ? paths : []))}
        />
        <span>All</span>
      </label>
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
          </li>
        ))}
      </ul>
      <TextArea
        label="Commit message"
        rows={3}
        value={message}
        onChange={(e: React.ChangeEvent<HTMLTextAreaElement>) =>
          setMessage(e.target.value)
        }
      />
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
    </div>
  );
};

export default CommitPanel;

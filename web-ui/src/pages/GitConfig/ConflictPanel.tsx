import React from "react";
import { Button, Loading, Modal, useToastNotifications } from "../../webui";
import {
  ConflictsResp,
  ConflictTake,
  RepoArg,
  useGetConflictFileQuery,
  useGetStatusQuery,
  useMergeEndMutation,
  useResolveConflictMutation,
} from "./GitConfig.service";
import DiffViewer from "./DiffViewer";
import { doneToast, errorMessage } from "./errors";
import { GitCommand, useRecordCommand } from "./gitCommand";
import {
  abortMergeCmd,
  combinedFor,
  conflictPaths,
  finishMergeCmd,
  repoPrefix,
  resolveCmd,
} from "./commands";

const usePolicy = () => {
  const { data: status } = useGetStatusQuery();
  return {
    commitRefused: status?.policy?.refused?.DESIGNER_COMMIT,
    resetRefused: status?.policy?.refused?.RESET_UNDO,
    layout: status?.layout,
  };
};

// The merge open in this repository: each resource still in conflict, then Finish or Abort.
export const ConflictsPanel = ({
  repo,
  data,
  onOpen,
  onRefused,
}: {
  repo: RepoArg;
  data: ConflictsResp;
  onOpen: (path: string) => void;
  onRefused: (message: string | null) => void;
}) => {
  const toasts = useToastNotifications();
  const record = useRecordCommand();
  const { commitRefused, resetRefused } = usePolicy();
  const [end, { isLoading }] = useMergeEndMutation();
  const [confirmAbort, setConfirmAbort] = React.useState(false);
  const left = data.conflicts.length;
  const run = (action: "finish" | "abort") => {
    onRefused(null);
    end({ ...repo, action })
      .unwrap()
      .then((r) => {
        record(action === "finish" ? finishMergeCmd() : abortMergeCmd());
        doneToast(toasts, r, r.message);
      })
      .catch((e) => onRefused(errorMessage(e)));
  };
  return (
    <div className="gitcfg-commit-panel" aria-label="Conflicts">
      <div className="gitcfg-commit-detail-head">
        <h4>Conflicts ({left})</h4>
      </div>
      <p className="gitcfg-hint">
        {data.message ? `${data.message.split("\n")[0]}: ` : "A merge "}
        {left
          ? "these resources changed on both sides. Open each, keep one side or edit the result, then Finish merge. Nothing reaches the gateway until then."
          : "every conflict is resolved. Finish merge commits it and the gateway loads the result."}
      </p>
      <ul className="gitcfg-commit-list" aria-label="Resources in conflict">
        {data.conflicts.map((c) => (
          <li key={c.path} data-path={c.path} title={c.files.join("\n")}>
            <button
              type="button"
              className="gitcfg-linkbtn gitcfg-commit-path"
              onClick={() => onOpen(c.path)}
            >
              {c.path}
            </button>
            <span className="gitcfg-commit-kind is-modified">
              {c.files.length} file(s)
            </span>
          </li>
        ))}
      </ul>
      {commitRefused ? <p className="gitcfg-hint">{commitRefused}</p> : null}
      <div className="gitcfg-commit-actions">
        <Button
          colorClass="primary"
          disabled={!!commitRefused || isLoading || left > 0}
          title={
            commitRefused ||
            (left
              ? `${left} resource(s) are still in conflict.`
              : "Commits the merge as you; the gateway loads the result.")
          }
          onClick={() => run("finish")}
        >
          {isLoading ? "Working…" : "Finish merge"}
        </Button>
        <Button
          colorClass="secondary"
          disabled={!!resetRefused || isLoading}
          title={resetRefused || undefined}
          onClick={() => setConfirmAbort(true)}
        >
          Abort merge…
        </Button>
      </div>
      {left ? null : <GitCommand cmd={finishMergeCmd()} />}
      <Modal
        open={confirmAbort}
        type="confirm"
        title="Abort merge"
        modalConfig={{
          confirmationText: (
            <>
              Puts every file the merge changed back as it was before the pull,
              and drops the conflicts resolved so far. They are kept in a backup
              for 7 days. Other uncommitted work is left alone.
              <GitCommand cmd={abortMergeCmd()} />
            </>
          ),
          primaryText: "Abort merge",
          secondaryText: "Cancel",
          warningGeneral: true,
        }}
        onClose={() => setConfirmAbort(false)}
        onConfirm={() => {
          setConfirmAbort(false);
          run("abort");
        }}
      />
    </div>
  );
};

const Side = ({
  title,
  old,
  text,
  components,
  none = "No file on this side: taking it deletes it.",
}: {
  title: string;
  old: string | null;
  text: string | null;
  components?: React.ComponentProps<typeof DiffViewer>["components"];
  none?: string;
}) => (
  <section className="gitcfg-conflict-pane" aria-label={title}>
    {text === null ? (
      // DiffViewer heads its pane with the title; with no file there is no viewer to do it.
      <>
        <h5>{title}</h5>
        <p className="gitcfg-hint">{none}</p>
      </>
    ) : (
      <DiffViewer
        path={title}
        oldText={old ?? ""}
        newText={text}
        components={components}
        fixedMode="inline"
      />
    )}
  </section>
);

// One resource in conflict: base, ours and theirs of each of its files side by side, each side's
// change from the base marked; keep ours, keep theirs, or edit a text file's result.
export const ConflictView = ({
  repo,
  group,
  onClose,
  onRefused,
}: {
  repo: RepoArg;
  group: { path: string; files: string[] };
  onClose: () => void;
  onRefused: (message: string | null) => void;
}) => {
  const toasts = useToastNotifications();
  const record = useRecordCommand();
  const { commitRefused, layout } = usePolicy();
  const prefix = repoPrefix(combinedFor(layout, repo.project), repo.project);
  const [file, setFile] = React.useState(group.files[0]);
  const current = group.files.includes(file) ? file : group.files[0];
  // currentData: a refetch (any resolve invalidates it) keeps the merge editor mounted, with its
  // caret and focus; another file still loads afresh.
  const {
    currentData: f,
    error: readError,
    isFetching,
    refetch,
  } = useGetConflictFileQuery({
    ...repo,
    path: current,
  });
  const [resolve, { isLoading }] = useResolveConflictMutation();
  // The text being written, with the file it is for: a poll that drops the open file (resolved
  // elsewhere) moves `current` to another file, and the text must never be shown as, or saved
  // into, that one.
  const [editing, setEditing] = React.useState<{
    path: string;
    text: string;
  } | null>(null);
  const draft = editing && editing.path === current ? editing.text : null;
  React.useEffect(() => {
    if (editing && editing.path !== current) {
      setEditing(null);
    }
  }, [editing, current]);
  const viewRef = React.useRef<HTMLDivElement>(null);
  const textRef = React.useRef<HTMLTextAreaElement>(null);
  // The pressed button is disabled while the resolve runs, which drops focus to the page: once it
  // is enabled again, a refusal goes back to where the user was, a success to the next file.
  const [after, setAfter] = React.useState<{
    to: HTMLElement | null;
    done: string[] | null;
  } | null>(null);
  React.useEffect(() => {
    if (!after || isLoading) {
      return;
    }
    // After a success, wait for the conflicts that no longer list the resolved files: the file
    // buttons change with them (and go when one file is left), so focus on one before would be lost.
    if (after.done && after.done.some((p) => group.files.includes(p))) {
      return;
    }
    setAfter(null);
    const view = viewRef.current;
    // Only focus that was lost: by the time a slow (or failed and re-polled) list arrives the user
    // may be typing somewhere, and taking focus from there would send their next key to a button.
    const at = document.activeElement as HTMLButtonElement | null;
    if (at && at !== document.body && !(view?.contains(at) && at.disabled)) {
      return;
    }
    const first = () =>
      view?.querySelector<HTMLElement>("button:not([disabled])");
    if (after.done) {
      (view?.querySelector<HTMLElement>("[data-file]") ?? first())?.focus();
    } else if (after.to?.isConnected) {
      after.to.focus();
    } else {
      (textRef.current ?? first())?.focus();
    }
  }, [after, isLoading, group.files]);
  const take = (t: ConflictTake, paths: string[], content?: string) => {
    onRefused(null);
    // A click that does not focus its button (Safari, Firefox on macOS) leaves the page focused:
    // a refusal then goes to the view's first button instead.
    const active = document.activeElement as HTMLElement | null;
    const pressed = active && viewRef.current?.contains(active) ? active : null;
    const cmd = resolveCmd(conflictPaths(prefix, paths), t);
    resolve({ ...repo, paths, take: t, content })
      .unwrap()
      .then((r) => {
        setEditing(null);
        setAfter({ to: null, done: paths });
        record(cmd);
        toasts.notifySuccess(r.message);
      })
      .catch((e) => {
        setAfter({
          to: t === "merged" ? textRef.current : pressed,
          done: null,
        });
        onRefused(errorMessage(e));
      });
  };
  const off = commitRefused || isLoading;
  // A click or focus in the view once the resolve is over is the user moving on: drop the focus
  // still waiting for the list.
  const moveOn = () => {
    if (after && !isLoading) {
      setAfter(null);
    }
  };
  return (
    <div
      className="gitcfg-conflict-view"
      aria-label="Conflict"
      ref={viewRef}
      onMouseDownCapture={moveOn}
      onFocusCapture={moveOn}
    >
      <div className="gitcfg-conflict-head">
        <strong>{group.path}</strong>
        {group.files.length > 1 ? (
          <span role="group" aria-label="Files in conflict">
            {group.files.map((p) => (
              <button
                key={p}
                type="button"
                data-file={p}
                aria-pressed={p === current}
                className="gitcfg-linkbtn"
                onClick={() => {
                  setEditing(null);
                  setFile(p);
                }}
              >
                {p.slice(p.lastIndexOf("/") + 1)}
              </button>
            ))}
          </span>
        ) : null}
        <span className="gitcfg-conflict-actions">
          <Button
            colorClass="secondary"
            disabled={!!off}
            title={
              commitRefused ||
              `Keeps this gateway's version of all ${group.files.length} file(s).`
            }
            onClick={() => take("ours", group.files)}
          >
            Take ours
          </Button>
          <Button
            colorClass="secondary"
            disabled={!!off}
            title={
              commitRefused ||
              `Takes the incoming version of all ${group.files.length} file(s).`
            }
            onClick={() => take("theirs", group.files)}
          >
            Take theirs
          </Button>
          <Button
            colorClass="secondary"
            disabled={!!off || !f || f.binary || draft !== null}
            title={
              commitRefused ||
              (f?.binary
                ? "A binary file: take one side."
                : `Write ${current.slice(current.lastIndexOf("/") + 1)} yourself, starting from the file with its conflict markers.`)
            }
            onClick={() => setEditing({ path: current, text: f?.merged ?? "" })}
          >
            Edit merged…
          </Button>
          <Button colorClass="secondary" onClick={onClose}>
            Back
          </Button>
        </span>
      </div>
      {!f && readError && !isFetching ? (
        <div role="alert">
          <p className="gitcfg-dialog-error">
            Could not read {current}: {errorMessage(readError)}
          </p>
          <Button colorClass="secondary" onClick={() => refetch()}>
            Try again
          </Button>
        </div>
      ) : !f ? (
        <Loading isLoading={true} />
      ) : draft !== null ? (
        <div className="gitcfg-conflict-edit">
          <textarea
            ref={textRef}
            aria-label="Merged result"
            className="gitcfg-conflict-text"
            spellCheck={false}
            value={draft}
            onChange={(e) =>
              setEditing({ path: current, text: e.target.value })
            }
          />
          <span className="gitcfg-conflict-actions">
            <Button
              colorClass="primary"
              disabled={!!off}
              onClick={() => take("merged", [current], draft)}
            >
              Save merged
            </Button>
            <Button colorClass="secondary" onClick={() => setEditing(null)}>
              Cancel
            </Button>
          </span>
        </div>
      ) : f.binary ? (
        <p className="gitcfg-hint">
          {current} is a binary file: take ours or theirs.
        </p>
      ) : (
        <div className="gitcfg-conflict-panes">
          <Side
            title="Base"
            old={f.base}
            text={f.base}
            none="No common version: both sides added this file."
          />
          <Side
            title="Ours (this gateway)"
            old={f.base}
            text={f.ours}
            components={f.oursComponents}
          />
          <Side
            title="Theirs (incoming)"
            old={f.base}
            text={f.theirs}
            components={f.theirsComponents}
          />
        </div>
      )}
    </div>
  );
};

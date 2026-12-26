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
import { errorMessage } from "./errors";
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
        toasts.notifySuccess(r.message);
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
  const { currentData: f } = useGetConflictFileQuery({
    ...repo,
    path: current,
  });
  const [resolve, { isLoading }] = useResolveConflictMutation();
  const [editing, setEditing] = React.useState<string | null>(null);
  const take = (t: ConflictTake, paths: string[], content?: string) => {
    onRefused(null);
    const cmd = resolveCmd(conflictPaths(prefix, paths), t);
    resolve({ ...repo, paths, take: t, content })
      .unwrap()
      .then((r) => {
        setEditing(null);
        record(cmd);
        toasts.notifySuccess(r.message);
      })
      .catch((e) => onRefused(errorMessage(e)));
  };
  const off = commitRefused || isLoading;
  return (
    <div className="gitcfg-conflict-view" aria-label="Conflict">
      <div className="gitcfg-conflict-head">
        <strong>{group.path}</strong>
        {group.files.length > 1 ? (
          <span role="group" aria-label="Files in conflict">
            {group.files.map((p) => (
              <button
                key={p}
                type="button"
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
            disabled={!!off || !f || f.binary || editing !== null}
            title={
              commitRefused ||
              (f?.binary
                ? "A binary file: take one side."
                : `Write ${current.slice(current.lastIndexOf("/") + 1)} yourself, starting from the file with its conflict markers.`)
            }
            onClick={() => setEditing(f?.merged ?? "")}
          >
            Edit merged…
          </Button>
          <Button colorClass="secondary" onClick={onClose}>
            Back
          </Button>
        </span>
      </div>
      {!f ? (
        <Loading isLoading={true} />
      ) : editing !== null ? (
        <div className="gitcfg-conflict-edit">
          <textarea
            aria-label="Merged result"
            className="gitcfg-conflict-text"
            spellCheck={false}
            value={editing}
            onChange={(e) => setEditing(e.target.value)}
          />
          <span className="gitcfg-conflict-actions">
            <Button
              colorClass="primary"
              disabled={!!off}
              onClick={() => take("merged", [current], editing)}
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

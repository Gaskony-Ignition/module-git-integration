import React, { useState } from "react";
import { SettingsGw } from "@inductiveautomation/ignition-icons";
import { Button, Modal, PageHeader, useToastNotifications } from "../../webui";
import {
  useAbortMergeMutation,
  useGetRemoteQuery,
  useGetStatusQuery,
  useRenameMasterMutation,
} from "./GitConfig.service";
import { doneToast, errorToast } from "./errors";
import ConfigDrawer from "./ConfigDrawer";

// The Versioning page header: where the gateway repository stands against its remote (↑ ahead,
// ↓ behind, pending changes), an open merge to abort, and "Configure versioning", which opens the
// set-up drawer. Fetch, Pull and Push are on the Changes tab's toolbar, not repeated here (4.12.0).
// The remote query polls so the counts stay current as config auto-commits happen.
const RemoteSync = ({ initialized }: { initialized: boolean }) => {
  const [fastPoll, setFastPoll] = useState(false);
  const { data: remote } = useGetRemoteQuery(undefined, {
    skip: !initialized,
    // Quicker while a change waits to be committed, so the countdown and the count stay true.
    pollingInterval: fastPoll ? 3000 : 15000,
  });
  React.useEffect(() => {
    setFastPoll((remote?.pending ?? 0) > 0);
  }, [remote?.pending]);
  const { data: status } = useGetStatusQuery();
  // Shown disabled with the reason, never hidden, when the Git policy turns pushing off.
  const pushRefused = status?.policy?.refused?.PUSH;
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [rename, { isLoading: renaming }] = useRenameMasterMutation();
  const switchRefused = status?.policy?.refused?.BRANCH_SWITCH;
  const resetRefused = status?.policy?.refused?.RESET_UNDO;
  const toasts = useToastNotifications();
  const [abortMerge, { isLoading: aborting }] = useAbortMergeMutation();
  const [confirmAbort, setConfirmAbort] = useState(false);

  const configured = !!(remote && remote.configured);
  const ahead = remote?.ahead ?? 0;
  const unsynced = configured && ahead > 0;
  const behind = remote?.behind ?? 0;
  const pending = remote?.pending ?? 0;

  const headerActions = initialized ? (
    <div className="gitcfg-header-actions">
      {status?.midOperation ? (
        <>
          <span
            className="gitcfg-sync-status gitcfg-sync-off"
            title={status.midOperation}
          >
            Merge in progress
          </span>
          <Button
            colorClass="secondary"
            disabled={!!resetRefused || aborting}
            title={resetRefused || undefined}
            onClick={() => setConfirmAbort(true)}
          >
            {aborting ? "Aborting…" : "Abort merge…"}
          </Button>
        </>
      ) : null}
      {configured ? (
        <>
          {unsynced || behind > 0 || pending > 0 ? (
            <span
              className="gitcfg-sync-status gitcfg-sync-off"
              title={`↑ commits on this gateway's ${remote?.pushFrom ?? "branch"} that are not on ${remote?.pushTo ? `origin/${remote.pushTo}` : "the remote"}. ↓ commits on the remote this gateway does not have. Pending: changes the gateway has made that are not committed yet.${remote?.autoCommitHeld ? " The host protects this branch, so they stay pending until you switch to another branch." : ` They are committed ${remote?.quietSeconds ?? 2} s after the last change (Policy), and Push commits them first.`}`}
            >
              ↑{ahead} ↓{behind}
              {pending > 0
                ? ` · ${pending} pending${
                    remote?.autoCommitHeld
                      ? " (held: protected branch)"
                      : (remote?.commitInMs ?? -1) >= 0
                        ? `, committing in ${Math.ceil((remote?.commitInMs ?? 0) / 1000)} s`
                        : ", committing"
                  }`
                : ""}
            </span>
          ) : (
            <span className="gitcfg-sync-status gitcfg-sync-ok">
              ✓ Up to date
            </span>
          )}
          {pushRefused ? (
            // The short form: the full refusal text squeezed the buttons into four lines.
            <span className="gitcfg-sync-status gitcfg-sync-off">
              Push off{" "}
              {status?.policy?.mode
                ? `in ${status.policy.mode}`
                : "on this gateway"}
            </span>
          ) : null}
          {remote?.renameMaster ? (
            // A repository from before 4.2.0 sits on master while the remote's branch is main.
            <Button
              colorClass="secondary"
              disabled={renaming || !!switchRefused}
              onClick={() =>
                rename({ repo: "config" })
                  .unwrap()
                  .then((r) =>
                    toasts.notifySuccess(`Local master is now ${r.branch}`),
                  )
                  .catch(errorToast(toasts, "Could not rename the branch"))
              }
            >
              {`Rename local master to ${remote.renameMaster}`}
            </Button>
          ) : null}
        </>
      ) : null}
      <Button
        colorClass="primary"
        endIcon={<SettingsGw width={18} height={18} />}
        onClick={() => setDrawerOpen(true)}
      >
        Configure versioning
      </Button>
    </div>
  ) : null;

  return (
    <>
      <PageHeader pageTitle="Versioning" customContent={headerActions} />
      {initialized ? (
        <ConfigDrawer open={drawerOpen} onClose={() => setDrawerOpen(false)} />
      ) : null}
      <Modal
        open={confirmAbort}
        type="confirm"
        title="Abort merge"
        modalConfig={{
          confirmationText:
            "A pull stopped on conflicts and its merge is still open in the gateway repository, so config is not being committed. Aborting puts back the files the merge changed, as they were before it, and drops any conflict resolutions made so far. They are kept in a backup for 7 days. Other uncommitted work is kept. To finish the merge instead, use Changes: resolve each conflict, then Finish merge.",
          primaryText: "Abort merge",
          secondaryText: "Cancel",
          warningGeneral: true,
        }}
        onClose={() => setConfirmAbort(false)}
        onConfirm={() => {
          setConfirmAbort(false);
          abortMerge()
            .unwrap()
            .then((r) => doneToast(toasts, r, "Merge aborted"))
            .catch(errorToast(toasts, "Could not abort the merge"));
        }}
      />
    </>
  );
};

export default RemoteSync;

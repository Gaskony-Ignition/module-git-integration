import React, { useState } from "react";
import { SettingsGw } from "@inductiveautomation/ignition-icons";
import { Button, Modal, PageHeader, useToastNotifications } from "../../webui";
import {
  useAbortMergeMutation,
  useSetBranchPruneMutation,
  useGetRemoteQuery,
  useGetStatusQuery,
  useRenameMasterMutation,
} from "./GitConfig.service";
import { errorToast } from "./errors";
import { useConfigRemoteActions } from "./ConfigRemoteActions";
import ConfigDrawer from "./ConfigDrawer";

// The Versioning page header. A primary "Configure versioning" button (trailing cog) opens the
// lateral configuration drawer; "Remote sync" pushes to the remote, with bold text showing how
// many local commits are not yet on the remote. The Sync button is primary only when diverged,
// secondary when up to date. Syncing is strictly manual. The remote query polls so the unsynced
// count stays current as config auto-commits happen.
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
  const toasts = useToastNotifications();
  const [setPrune] = useSetBranchPruneMutation();
  const [abortMerge, { isLoading: aborting }] = useAbortMergeMutation();
  const [confirmAbort, setConfirmAbort] = useState(false);
  const actions = useConfigRemoteActions();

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
            disabled={aborting}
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
              title={`↑ commits on this gateway's ${remote?.pushFrom ?? "branch"} that are not on ${remote?.pushTo ? `origin/${remote.pushTo}` : "the remote"}. ↓ commits on the remote this gateway does not have. Pending: changes the gateway has made that are not committed yet.${remote?.autoCommitHeld ? " The host protects this branch, so they stay pending until you switch to another branch." : ` They are committed ${remote?.quietSeconds ?? 2} s after the last change (Policy), and Remote sync commits them first.`}`}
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
          {actions.fetchButton}
          <label
            className="gitcfg-check"
            title="After Fetch, deletes a local branch that is merged into the remote's default branch and no longer exists on the remote. A branch with unmerged commits is never deleted."
          >
            <input
              type="checkbox"
              checked={remote?.pruneMergedOnFetch !== false}
              onChange={(e) =>
                setPrune({ on: e.target.checked })
                  .unwrap()
                  .catch(errorToast(toasts, "Could not save"))
              }
            />
            Delete merged branches
          </label>
          {actions.pullButton}
          {actions.matchButton}
          {actions.pushButton}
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
      {initialized ? actions.modals : null}
      <Modal
        open={confirmAbort}
        type="confirm"
        title="Abort merge"
        modalConfig={{
          confirmationText:
            "A pull stopped on conflicts and its merge is still open in the gateway repository, so config is not being committed. Aborting puts back the files the merge changed, as they were before it, and drops any conflict resolutions made so far. Other uncommitted work is kept. To finish the merge instead, open the project in the Designer and pull again.",
          primaryText: "Abort merge",
          secondaryText: "Cancel",
          warningGeneral: true,
        }}
        onClose={() => setConfirmAbort(false)}
        onConfirm={() => {
          setConfirmAbort(false);
          abortMerge()
            .unwrap()
            .then(() => toasts.notifySuccess("Merge aborted"))
            .catch(errorToast(toasts, "Could not abort the merge"));
        }}
      />
    </>
  );
};

export default RemoteSync;

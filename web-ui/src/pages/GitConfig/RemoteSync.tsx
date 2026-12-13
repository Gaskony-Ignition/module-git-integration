import React, { useState } from "react";
import { SettingsGw, Refresh } from "@inductiveautomation/ignition-icons";
import { Button, Modal, PageHeader, useToastNotifications } from "../../webui";
import {
  MatchRemoteResp,
  useAbortMergeMutation,
  useFetchConfigMutation,
  useSetBranchPruneMutation,
  useJoinConfigMutation,
  useMatchRemoteMutation,
  usePullConfigMutation,
  useGetRemoteQuery,
  useGetStatusQuery,
  usePushMutation,
  useRenameMasterMutation,
} from "./GitConfig.service";
import { errorToast } from "./errors";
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
  const [push, { isLoading: pushing }] = usePushMutation();
  const { data: status } = useGetStatusQuery();
  const layoutCombined = status?.layout === "combined";
  // Shown disabled with the reason, never hidden, when the Git policy turns pushing off.
  const pushRefused = status?.policy?.refused?.PUSH;
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [rename, { isLoading: renaming }] = useRenameMasterMutation();
  const switchRefused = status?.policy?.refused?.BRANCH_SWITCH;
  const toasts = useToastNotifications();
  const [fetchConfig, { isLoading: fetching }] = useFetchConfigMutation();
  const [pull, { isLoading: pulling }] = usePullConfigMutation();
  const [setPrune] = useSetBranchPruneMutation();
  const [join, { isLoading: joining }] = useJoinConfigMutation();
  const [confirmJoin, setConfirmJoin] = useState(false);
  const pullRefused = status?.policy?.refused?.["delivery:pull"];
  // Match remote replaces the branch's files, so the policy's replace delivery gates it.
  const replaceRefused = status?.policy?.refused?.["delivery:replace"];
  const [matchRemote, { isLoading: matching }] = useMatchRemoteMutation();
  const [matchPreview, setMatchPreview] = useState<MatchRemoteResp | null>(
    null,
  );
  const [confirmPush, setConfirmPush] = useState(false);
  const [abortMerge, { isLoading: aborting }] = useAbortMergeMutation();
  const [confirmAbort, setConfirmAbort] = useState(false);

  const configured = !!(remote && remote.configured);
  const ahead = remote?.ahead ?? 0;
  const unsynced = configured && ahead > 0;
  const behind = remote?.behind ?? 0;
  const pending = remote?.pending ?? 0;

  const pushSummary = `Pushes ${remote?.pushFrom ?? "this branch"} to origin/${remote?.pushTo ?? "the remote branch"}: ${ahead} commit${ahead === 1 ? "" : "s"}${pending > 0 ? `, after committing ${pending} pending change${pending === 1 ? "" : "s"}` : ""}.${behind > 0 ? ` The remote has ${behind} commit${behind === 1 ? "" : "s"} this gateway does not, so the push will be refused: Pull first.` : ""} It never force-pushes${remote?.autoCommitHeld ? ", and the host protects this branch, so it may refuse the push" : ""}.`;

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
          <Button
            colorClass="secondary"
            disabled={fetching}
            title="Fetches every branch from the remote and drops ones deleted there. Changes no files."
            onClick={() =>
              fetchConfig()
                .unwrap()
                .then((r) => {
                  // Expected after a pull request merge: say so, not "Fetch failed".
                  if (r.goneBranch) {
                    toasts.notifySuccess(
                      `Fetched. '${r.goneBranch}' is no longer on the remote (deleted there, usually after a merge). Switch to another branch, then delete it under Branches.`,
                    );
                  } else if (r.pruned.length) {
                    toasts.notifySuccess(
                      `Fetched. Removed merged local branch${r.pruned.length === 1 ? "" : "es"}: ${r.pruned.join(", ")}`,
                    );
                  }
                })
                .catch(errorToast(toasts, "Fetch failed"))
            }
          >
            {fetching ? "Fetching…" : "Fetch"}
          </Button>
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
          {remote?.unrelated ? (
            <Button
              colorClass="primary"
              disabled={joining || !!switchRefused}
              title={switchRefused || undefined}
              onClick={() => setConfirmJoin(true)}
            >
              Join remote history…
            </Button>
          ) : (
            <Button
              colorClass={(remote?.behind ?? 0) > 0 ? "primary" : "secondary"}
              disabled={pulling || !!pullRefused}
              title={
                pullRefused ||
                `Merges the remote copy of the checked-out branch (${remote?.pushTo ?? "its upstream"}) into this gateway. To bring in a different branch, use Merge this branch in on the Graph tab.`
              }
              onClick={() =>
                pull()
                  .unwrap()
                  .then((r) =>
                    toasts.notifySuccess(
                      r.changed ? `Pulled: ${r.message}` : "Already up to date",
                    ),
                  )
                  .catch(errorToast(toasts, "Pull failed"))
              }
            >
              {pulling
                ? "Pulling…"
                : (remote?.behind ?? 0) > 0
                  ? `Pull (${remote?.behind})`
                  : "Pull"}
            </Button>
          )}
          {!remote?.unrelated ? (
            <Button
              colorClass="secondary"
              disabled={matching || !!replaceRefused || !!switchRefused}
              title={
                replaceRefused ||
                switchRefused ||
                "Makes this gateway's branch the same as the remote's. Shows what it discards first. Never pushes."
              }
              onClick={() =>
                matchRemote({ confirm: false })
                  .unwrap()
                  .then(setMatchPreview)
                  .catch(
                    errorToast(toasts, "Could not compare with the remote"),
                  )
              }
            >
              Match remote…
            </Button>
          ) : null}
          <Button
            colorClass={unsynced && !pushRefused ? "primary" : "secondary"}
            startIcon={<Refresh width={18} height={18} />}
            disabled={pushing || !!pushRefused}
            onClick={() => setConfirmPush(true)}
          >
            {pushing
              ? "Syncing…"
              : remote?.pushFrom && remote.pushTo
                ? `Remote sync (${remote.pushFrom} → ${remote.pushTo})`
                : "Remote sync"}
          </Button>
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
        open={confirmPush}
        type="confirm"
        title="Remote sync"
        modalConfig={{
          confirmationText: pushSummary,
          primaryText: ahead + pending > 0 ? "Push" : "Push anyway",
          secondaryText: "Cancel",
        }}
        onClose={() => setConfirmPush(false)}
        onConfirm={() => {
          setConfirmPush(false);
          push()
            .unwrap()
            .then((r) => toasts.notifySuccess(`Pushed ${r.from} to ${r.to}`))
            .catch(errorToast(toasts, "Remote sync failed"));
        }}
      />
      <Modal
        open={matchPreview !== null}
        type="confirm"
        title="Match remote"
        modalConfig={{
          confirmationText: (
            <div className="gitcfg gitcfg-modal-text">
              {matchPreview?.sameContents
                ? `${matchPreview.local} has the same files as ${matchPreview.remote}; only the history differs. Matching moves it onto the remote's history.`
                : `${matchPreview?.local} will be reset to ${matchPreview?.remote}: ${matchPreview?.differingFiles ?? 0} file(s) change.`}
              {matchPreview?.ahead ? (
                <>
                  <p className="gitcfg-join-head">
                    {matchPreview.ahead} commit
                    {matchPreview.ahead === 1 ? "" : "s"} on this gateway, not
                    on the remote, are discarded:
                  </p>
                  <ul>
                    {(matchPreview.commits ?? []).map((c, i) => (
                      <li key={i}>{c}</li>
                    ))}
                    {matchPreview.ahead >
                    (matchPreview.commits?.length ?? 0) ? (
                      <li>
                        … and{" "}
                        {matchPreview.ahead -
                          (matchPreview.commits?.length ?? 0)}{" "}
                        more
                      </li>
                    ) : null}
                  </ul>
                </>
              ) : null}
              {matchPreview?.uncommitted ? (
                <p className="gitcfg-join-head">
                  {matchPreview.uncommitted} uncommitted change
                  {matchPreview.uncommitted === 1 ? "" : "s"} are discarded too.
                </p>
              ) : null}
              <p>
                The remote is not touched. The config is re-applied to the
                running gateway.
              </p>
            </div>
          ),
          primaryText: "Match remote",
          secondaryText: "Cancel",
          warningGeneral: true,
        }}
        onClose={() => setMatchPreview(null)}
        onConfirm={() => {
          setMatchPreview(null);
          matchRemote({ confirm: true, head: matchPreview?.head })
            .unwrap()
            .then((r) =>
              toasts.notifySuccess(
                r.changed
                  ? `Matched the remote: ${r.discardedCommits ?? 0} commit(s) discarded`
                  : "Already the same as the remote",
              ),
            )
            .catch(errorToast(toasts, "Match remote failed"));
        }}
      />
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
      <Modal
        open={confirmJoin}
        type="confirm"
        title="Join remote history"
        modalConfig={{
          confirmationText: (
            <div className="gitcfg gitcfg-modal-text">
              {`The remote branch ${
                remote?.pushTo ?? ""
              } started from another gateway, so it shares no history with this one and push and pull refuse it. Joining moves this gateway's branch onto the remote's latest commit and records this gateway's config, exactly as it is now, as one commit on top. Nothing on this gateway changes; the next push sends that commit. Refused if the remote's layout does not match.`}
              {remote?.joinDeletesCount || remote?.joinUnversionedCount ? (
                <>
                  <p className="gitcfg-join-head">
                    The commit also deletes these files from the remote branch:
                  </p>
                  <div className="gitcfg-join-list">
                    <JoinGroup
                      title={`Not on this gateway (outside config/${
                        layoutCombined ? " and projects/" : ""
                      })`}
                      files={remote.joinDeletes}
                      count={remote.joinDeletesCount}
                    />
                    <JoinGroup
                      title="On this gateway but not versioned"
                      files={remote.joinUnversioned}
                      count={remote.joinUnversionedCount}
                    />
                  </div>
                </>
              ) : null}
            </div>
          ),
          primaryText: joining ? "Joining…" : "Join",
          secondaryText: "Cancel",
          warningGeneral: true,
        }}
        onClose={() => setConfirmJoin(false)}
        onConfirm={() => {
          setConfirmJoin(false);
          join()
            .unwrap()
            .then((r) =>
              toasts.notifySuccess(`Joined: ${r.commit.slice(0, 7)} on top`),
            )
            .catch(errorToast(toasts, "Could not join the remote history"));
        }}
      />
    </>
  );
};

export default RemoteSync;

// One group of files in the Join confirmation; the gateway sends at most 20 of each.
function JoinGroup({
  title,
  files,
  count,
}: {
  title: string;
  files?: string[];
  count?: number;
}) {
  const shown = files ?? [];
  if (!count) {
    return null;
  }
  return (
    <>
      <div className="gitcfg-join-title">{title}</div>
      <ul>
        {shown.map((f) => (
          <li key={f} className="gitcfg-mono">
            {f}
          </li>
        ))}
        {count > shown.length ? (
          <li>… and {count - shown.length} more</li>
        ) : null}
      </ul>
    </>
  );
}

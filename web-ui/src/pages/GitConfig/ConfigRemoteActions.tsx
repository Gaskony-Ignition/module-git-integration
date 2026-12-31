import React, { useState } from "react";
import { Refresh } from "@inductiveautomation/ignition-icons";
import { Button, Modal, useToastNotifications } from "../../webui";
import {
  MatchRemoteResp,
  useFetchConfigMutation,
  useJoinConfigMutation,
  useMatchRemoteMutation,
  usePullConfigMutation,
  useGetRemoteQuery,
  useGetStatusQuery,
  usePushMutation,
} from "./GitConfig.service";
import { doneToast, errorMessage, errorToast } from "./errors";
import { GitCommand, useRecordCommand } from "./gitCommand";
import {
  fetchCmd,
  joinCmd,
  matchRemoteCmd,
  pullCmd,
  pushCmd,
} from "./commands";
import { ShortList } from "./CommitPanel";

// Fetch, Pull (or Join remote history), Match remote and Push for the gateway repository,
// with their refusals and confirm dialogs. The page header and History's toolbar both place
// these, so each is one implementation; `modals` must be rendered wherever the buttons are.
// onPullConflict: a pull refused because its merge conflicts, with the files; History offers
// to pull again leaving the merge open to resolve there. Without it the refusal is a toast.
export const useConfigRemoteActions = (
  onPullConflict?: (message: string, files: string[]) => void,
) => {
  const { data: remote } = useGetRemoteQuery();
  const { data: status } = useGetStatusQuery();
  const toasts = useToastNotifications();
  const record = useRecordCommand();
  const [push, { isLoading: pushing }] = usePushMutation();
  const [fetchConfig, { isLoading: fetching }] = useFetchConfigMutation();
  const [pull, { isLoading: pulling }] = usePullConfigMutation();
  const [join, { isLoading: joining }] = useJoinConfigMutation();
  const [matchRemote, { isLoading: matching }] = useMatchRemoteMutation();
  const [confirmJoin, setConfirmJoin] = useState(false);
  const [matchPreview, setMatchPreview] = useState<MatchRemoteResp | null>(
    null,
  );
  const [showAllFiles, setShowAllFiles] = useState(false);
  const [confirmPush, setConfirmPush] = useState(false);

  const layoutCombined = status?.layout === "combined";
  // Shown disabled with the reason, never hidden, when the Git policy turns pushing off.
  const pushRefused = status?.policy?.refused?.PUSH;
  const switchRefused = status?.policy?.refused?.BRANCH_SWITCH;
  const pullRefused = status?.policy?.refused?.["delivery:pull"];
  // Match remote replaces the branch's files, so the policy's replace delivery gates it; being a
  // hard reset, so does Reset and undo.
  const replaceRefused =
    status?.policy?.refused?.["delivery:replace"] ??
    status?.policy?.refused?.MATCH_REMOTE;

  const configured = !!(remote && remote.configured);
  const ahead = remote?.ahead ?? 0;
  const unsynced = configured && ahead > 0;
  const behind = remote?.behind ?? 0;
  const pending = remote?.pending ?? 0;
  // The branch pull and push use on the remote, and whether pull may only fast-forward.
  const remoteBranch = remote?.pushTo ?? remote?.branch ?? "";
  const ffOnly =
    !!status?.policy?.pullFastForwardOnly || !!remote?.autoCommitHeld;
  const pushLine = (tags: string[] | null) =>
    pushCmd(
      "origin",
      remote?.pushFrom ?? remoteBranch,
      remoteBranch,
      true,
      tags,
      pending,
    );

  const pushSummary = `Pushes ${remote?.pushFrom ?? "this branch"} to origin/${remote?.pushTo ?? "the remote branch"}: ${ahead} commit${ahead === 1 ? "" : "s"}${pending > 0 ? `, after committing ${pending} pending change${pending === 1 ? "" : "s"}` : ""}, and the tags on those commits that the remote does not have. A tag the remote has at another commit stops the push.${behind > 0 ? ` The remote has ${behind} commit${behind === 1 ? "" : "s"} this gateway does not, so the push will be refused: Pull first.` : ""} It never force-pushes${remote?.autoCommitHeld ? ", and the host protects this branch, so it may refuse the push" : ""}.`;

  const fetchButton = (
    <Button
      colorClass="secondary"
      disabled={fetching}
      title="Fetches every branch from the remote and drops ones deleted there. Changes no files."
      onClick={() =>
        fetchConfig()
          .unwrap()
          .then((r) => {
            record(fetchCmd("origin", !!remote?.pruneMergedOnFetch));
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
  );

  const pullButton = remote?.unrelated ? (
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
      colorClass={behind > 0 ? "primary" : "secondary"}
      disabled={pulling || !!pullRefused}
      title={
        pullRefused ||
        `Merges the remote copy of the branch you are on (${remote?.pushTo ?? "its upstream"}) into this gateway. To bring in a different branch, use Merge this branch in on the History tab.`
      }
      onClick={() =>
        pull()
          .unwrap()
          .then((r) => {
            record(pullCmd("origin", remoteBranch, ffOnly));
            doneToast(
              toasts,
              r,
              r.changed ? `Pulled: ${r.message}` : "Already up to date",
            );
          })
          .catch((e) => {
            const files: string[] = e?.data?.conflicts ?? [];
            if (onPullConflict && files.length) {
              onPullConflict(errorMessage(e), files);
            } else {
              errorToast(toasts, "Pull failed")(e);
            }
          })
      }
    >
      {pulling ? "Pulling…" : behind > 0 ? `Pull (${behind})` : "Pull"}
    </Button>
  );

  const matchButton = !remote?.unrelated ? (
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
          .then((p) => {
            setShowAllFiles(false);
            setMatchPreview(p);
          })
          .catch(errorToast(toasts, "Could not compare with the remote"))
      }
    >
      Match remote…
    </Button>
  ) : null;

  const pushButton = (
    <Button
      colorClass={unsynced && !pushRefused ? "primary" : "secondary"}
      startIcon={<Refresh width={18} height={18} />}
      disabled={pushing || !!pushRefused}
      title={pushRefused || undefined}
      onClick={() => setConfirmPush(true)}
    >
      {pushing
        ? "Pushing…"
        : remote?.pushFrom && remote.pushTo
          ? `Push (${remote.pushFrom} → ${remote.pushTo})`
          : "Push"}
    </Button>
  );

  const modals = (
    <>
      <Modal
        open={confirmPush}
        type="confirm"
        title="Push"
        modalConfig={{
          confirmationText: (
            <>
              {pushSummary}
              <GitCommand cmd={pushLine(null)} />
            </>
          ),
          primaryText: ahead + pending > 0 ? "Push" : "Push anyway",
          secondaryText: "Cancel",
        }}
        onClose={() => setConfirmPush(false)}
        onConfirm={() => {
          setConfirmPush(false);
          const before = pending;
          push()
            .unwrap()
            .then((r) => {
              record(
                pushCmd(
                  "origin",
                  remote?.pushFrom ?? remoteBranch,
                  remoteBranch,
                  true,
                  r.tags ?? [],
                  before,
                ),
              );
              toasts.notifySuccess(
                `Pushed ${r.from} to ${r.to}${r.tags?.length ? ` with tags ${r.tags.join(", ")}` : ""}`,
              );
            })
            .catch(errorToast(toasts, "Push failed"));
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
                    on the remote, {matchPreview.ahead === 1 ? "is" : "are"}{" "}
                    discarded:
                  </p>
                  <ShortList
                    label="Commits discarded"
                    items={matchPreview.commits ?? []}
                    total={matchPreview.ahead}
                    max={3}
                  />
                </>
              ) : null}
              {matchPreview?.uncommitted ? (
                <>
                  <p className="gitcfg-join-head">
                    {matchPreview.uncommitted} uncommitted change
                    {matchPreview.uncommitted === 1 ? "" : "s"}{" "}
                    {matchPreview.uncommitted === 1 ? "is" : "are"} discarded
                    too:{" "}
                    {!showAllFiles &&
                    (matchPreview.uncommittedFiles?.length ?? 0) > 3 ? (
                      <button
                        type="button"
                        className="gitcfg-linkbtn"
                        onClick={() => setShowAllFiles(true)}
                      >
                        {`Show all ${matchPreview.uncommittedFiles?.length}`}
                      </button>
                    ) : null}
                  </p>
                  {/* Three, then "and N more", so the dialog fits 1366×640; Show all lists every
                      one in a box that scrolls inside the dialog. */}
                  {showAllFiles ? (
                    <ul
                      className="gitcfg-short-list gitcfg-scroll-list"
                      aria-label="Uncommitted changes discarded"
                    >
                      {(matchPreview.uncommittedFiles ?? []).map((f) => (
                        <li key={f}>
                          <code>{f}</code>
                        </li>
                      ))}
                    </ul>
                  ) : (
                    <>
                      <ShortList
                        label="Uncommitted changes discarded"
                        items={matchPreview.uncommittedFiles ?? []}
                        total={matchPreview.uncommitted}
                        max={3}
                      />
                    </>
                  )}
                </>
              ) : null}
              <p>
                The remote is not touched. The config is re-applied to the
                running gateway. What is discarded is kept in a backup for 7
                days.
              </p>
              <GitCommand cmd={matchRemoteCmd(remoteBranch)} />
            </div>
          ),
          primaryText: "Match remote",
          secondaryText: "Cancel",
          warningGeneral: true,
        }}
        onClose={() => setMatchPreview(null)}
        onConfirm={() => {
          setMatchPreview(null);
          matchRemote({
            confirm: true,
            head: matchPreview?.head,
            previewId: matchPreview?.previewId,
          })
            .unwrap()
            .then((r) => {
              record(matchRemoteCmd(remoteBranch));
              doneToast(
                toasts,
                r,
                r.changed
                  ? `Matched the remote: ${r.discardedCommits ?? 0} commit(s) and ${r.discardedChanges ?? 0} uncommitted change(s) discarded${r.backup ? `, kept for 7 days as ${r.backup}` : ""}`
                  : "Already the same as the remote",
              );
            })
            .catch(errorToast(toasts, "Match remote failed"));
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
              <GitCommand cmd={joinCmd(remoteBranch)} />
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
            .then((r) => {
              record(joinCmd(remoteBranch));
              doneToast(toasts, r, `Joined: ${r.commit.slice(0, 7)} on top`);
            })
            .catch(errorToast(toasts, "Could not join the remote history"));
        }}
      />
    </>
  );

  return { fetchButton, pullButton, matchButton, pushButton, modals };
};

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

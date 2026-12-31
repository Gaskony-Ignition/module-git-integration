import React from "react";
import { Button, Loading, Modal, useToastNotifications } from "../../webui";
import {
  useCreatePracticeMutation,
  useGetPracticeQuery,
  usePracticeTeammateMutation,
} from "./GitConfig.service";
import { doneToast, errorToast } from "./errors";
import { useOpenTab } from "./tabs";

// The practice project: create it, have Grace push, start over, and the coach's steps, each read
// off the repository so it ticks itself off as the learner works on the Changes and History tabs.
const Practice = () => {
  const { data, isLoading } = useGetPracticeQuery(undefined, {
    pollingInterval: 10000,
  });
  const [create, { isLoading: creating }] = useCreatePracticeMutation();
  const [teammate, { isLoading: pushing }] = usePracticeTeammateMutation();
  const [confirm, setConfirm] = React.useState(false);
  const toasts = useToastNotifications();
  const openTab = useOpenTab();
  if (isLoading || !data) return <Loading isLoading={true} />;

  const build = (startOver: boolean) =>
    create({ startOver })
      .unwrap()
      .then((r) => doneToast(toasts, r, r.message))
      .catch(
        errorToast(
          toasts,
          startOver ? "Start over failed" : "Could not create it",
        ),
      );
  const next = data.steps.find((s) => !s.done);

  return (
    <section className="gitcfg-practice" aria-label="Practice">
      <p className="gitcfg-practice-intro">
        {data.project} is a small Perspective project with a made-up history:
        commits by Ada and Grace, a v1.0 tag, and Grace&apos;s blue-header
        branch. Its origin is a folder on this gateway, so Push and Pull need no
        credential. Change it in the Designer, then do each step on the Changes
        tab; a step ticks itself off when git shows it done.
      </p>
      {!data.exists ? (
        data.foreign ? (
          <p className="gitcfg-dialog-error" role="alert">
            A project named {data.project} is already on this gateway and is not
            the practice project. Rename or delete it to practise here.
          </p>
        ) : (
          <Button
            colorClass="primary"
            disabled={creating}
            onClick={() => build(false)}
          >
            {creating ? "Creating…" : "Create the practice project"}
          </Button>
        )
      ) : (
        <>
          <div className="gitcfg-actions" role="toolbar" aria-label="Practice">
            <Button
              colorClass="primary"
              onClick={() => openTab("changes", data.project)}
            >
              Open in Changes
            </Button>
            <Button
              colorClass="secondary"
              disabled={pushing}
              title="Grace adds a shift note and pushes it to origin, as a teammate would."
              onClick={() =>
                teammate()
                  .unwrap()
                  .then((r) => toasts.notifySuccess(r.message))
                  .catch(errorToast(toasts, "Grace could not push"))
              }
            >
              {pushing ? "Pushing…" : "Have Grace push a change"}
            </Button>
            <Button
              colorClass="secondary"
              disabled={creating}
              onClick={() => setConfirm(true)}
            >
              {creating ? "Starting over…" : "Start over…"}
            </Button>
          </div>
          <ol className="gitcfg-practice-steps" aria-label="Steps">
            {data.steps.map((s) => (
              <li
                key={s.id}
                data-step={s.id}
                data-done={s.done}
                className={s.done ? "is-done" : s === next ? "is-next" : ""}
              >
                <span className="gitcfg-practice-mark" aria-hidden="true">
                  {s.done ? "✓" : ""}
                </span>
                <div>
                  <div className="gitcfg-practice-head">
                    <strong>{s.title}</strong>
                    {s.done ? <span className="gitcfg-hint">Done</span> : null}
                    <code>{s.command}</code>
                  </div>
                  {/* Only the step to do now explains itself: five at once do not fit 640 high. */}
                  {s === next ? (
                    <span className="gitcfg-hint gitcfg-practice-how">
                      {s.how}
                    </span>
                  ) : null}
                </div>
              </li>
            ))}
          </ol>
          <Modal
            open={confirm}
            type="confirm"
            title="Start over"
            modalConfig={{
              confirmationText: `${data.project} and its origin go back to the made-up history: your commits, branches and Grace's pushes are deleted.`,
              primaryText: "Start over",
              secondaryText: "Cancel",
              warningGeneral: true,
            }}
            onClose={() => setConfirm(false)}
            onConfirm={() => {
              setConfirm(false);
              build(true);
            }}
          />
        </>
      )}
    </section>
  );
};

export default Practice;

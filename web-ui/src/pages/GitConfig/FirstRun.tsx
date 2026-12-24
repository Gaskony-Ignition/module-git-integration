import React from "react";
import { Button } from "../../webui";
import { useGetRemoteQuery, useGetStatusQuery } from "./GitConfig.service";
import { CONFIG_REPO, useOpenTab } from "./tabs";
import { useDismiss } from "./dismiss";

// Setting up versioning, in the order it has to happen, each step ticking itself off from what the
// gateway reports; gone once all four are done. In Configure versioning, the four steps. On Changes
// (`line`), one line: the next step and its link, the four steps folded under it, so the changes
// and the commit panel keep the room at 1366x640.
const FirstRun = ({ onGo, line }: { onGo?: () => void; line?: boolean }) => {
  const { data: status } = useGetStatusQuery();
  const initialised = !!status?.initialized;
  const { data: remote } = useGetRemoteQuery(undefined, {
    skip: !initialised,
  });
  const openTab = useOpenTab();
  const [open, setOpen] = React.useState(false);
  const lineRef = React.useRef<HTMLElement>(null);
  const shut = React.useCallback(() => setOpen(false), []);
  useDismiss(lineRef, open, shut);
  const configured = !!remote?.configured;
  const credential = configured && !!remote?.credential;
  const pushed =
    configured &&
    (remote?.lastPush?.ok === true ||
      (!remote?.unrelated && (remote?.ahead ?? 1) === 0));
  // The first push is the gateway repository's, whichever repository Changes showed last.
  const go = (tab: string) => {
    setOpen(false);
    onGo?.();
    if (tab === "changes") openTab(tab, CONFIG_REPO);
    else openTab(tab);
  };
  const link = (tab: string, label: string) => (
    <Button colorClass="link" onClick={() => go(tab)}>
      {label}
    </Button>
  );
  // Each step: its title, whether it is done, what it does, and where it is done.
  const steps: [string, boolean, string, React.ReactNode][] = [
    [
      "Initialize versioning",
      initialised,
      "Creates the gateway repository and commits the gateway's config as it is now.",
      null,
    ],
    [
      "Set the remote",
      configured,
      "The Repository URL of the shared repository (on GitHub, GitLab or a server of your own).",
      link("remote", "Settings › Remote"),
    ],
    [
      "Add its credential",
      credential,
      "The username and token (or SSH key) the gateway signs in with. Test connection checks it.",
      link("remote", "Settings › Remote"),
    ],
    [
      "Push for the first time",
      pushed,
      "Sends the gateway's commits to the remote.",
      link("changes", "Changes › Push"),
    ],
  ];
  if (!status || steps.every(([, done]) => done)) return null;
  const next = steps.findIndex(([, done]) => !done);
  const list = (
    <ol>
      {steps.map(([title, done, what, where], i) => (
        <li
          key={title}
          className={done ? "is-done" : i === next ? "is-next" : ""}
          aria-current={i === next ? "step" : undefined}
        >
          <span className="gitcfg-firstrun-mark" aria-hidden="true">
            {done ? "✓" : i + 1}
          </span>
          <span>
            <strong>{title}</strong>
            {done ? null : (
              <span className="gitcfg-hint">
                {" "}
                {what}
                {where ? " " : null}
                {where}
              </span>
            )}
          </span>
        </li>
      ))}
    </ol>
  );
  if (line) {
    const done = steps.filter(([, d]) => d).length;
    const [title, , , where] = steps[next];
    return (
      <section
        ref={lineRef}
        className="gitcfg-firstrun gitcfg-setup-line"
        aria-label="Set up versioning"
      >
        <strong>Set up versioning</strong>
        <span className="gitcfg-hint">
          {done} of {steps.length} done · next:
        </span>
        <span className="gitcfg-setup-next">{title}</span>
        {where}
        <button
          type="button"
          className="gitcfg-linkbtn gitcfg-setup-all"
          aria-expanded={open}
          onClick={() => setOpen(!open)}
        >
          {open ? "Hide the steps" : "All four steps"}
        </button>
        {open ? (
          <div className="gitcfg-setup-pop" role="group" aria-label="Steps">
            {list}
          </div>
        ) : (
          <div hidden>{list}</div>
        )}
      </section>
    );
  }
  return (
    <section className="gitcfg-firstrun" aria-label="Set up versioning">
      <h4>Set up versioning</h4>
      {list}
    </section>
  );
};

export default FirstRun;

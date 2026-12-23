import React from "react";
import { Button } from "../../webui";
import { useGetRemoteQuery, useGetStatusQuery } from "./GitConfig.service";
import { useOpenTab } from "./tabs";

// Setting up versioning, in the order it has to happen, each step ticking itself off from what the
// gateway reports; gone once all four are done. Shown on Changes and in Configure versioning.
const FirstRun = ({ onGo }: { onGo?: () => void }) => {
  const { data: status } = useGetStatusQuery();
  const initialised = !!status?.initialized;
  const { data: remote } = useGetRemoteQuery(undefined, {
    skip: !initialised,
  });
  const openTab = useOpenTab();
  const configured = !!remote?.configured;
  const uri = remote?.uri ?? "";
  // A remote with a way in: a stored secret, an HTTPS username (its token is never returned), or
  // SSH, which takes its key with the URL.
  const credential =
    configured &&
    (remote?.secretMode === "reference" ||
      !!remote?.username ||
      /^(ssh:\/\/|git@)/.test(uri));
  const pushed =
    configured &&
    (remote?.lastPush?.ok === true ||
      (!remote?.unrelated && (remote?.ahead ?? 1) === 0));
  const go = (tab: string) => {
    onGo?.();
    openTab(tab);
  };
  const steps: [string, boolean, React.ReactNode][] = [
    [
      "Initialise versioning",
      initialised,
      "Creates the gateway repository and commits the gateway's config as it is now.",
    ],
    [
      "Set the remote",
      configured,
      <>
        The Repository URL of the shared repository (on GitHub, GitLab or a
        server of your own).{" "}
        <Button colorClass="link" onClick={() => go("remote")}>
          Settings › Remote
        </Button>
      </>,
    ],
    [
      "Add its credential",
      credential,
      <>
        The username and token (or SSH key) the gateway signs in with. Test
        connection checks it.{" "}
        <Button colorClass="link" onClick={() => go("remote")}>
          Settings › Remote
        </Button>
      </>,
    ],
    [
      "Push for the first time",
      pushed,
      <>
        Sends the gateway&apos;s commits to the remote.{" "}
        <Button colorClass="link" onClick={() => go("changes")}>
          Changes › Push
        </Button>
      </>,
    ],
  ];
  if (!status || steps.every(([, done]) => done)) return null;
  const next = steps.findIndex(([, done]) => !done);
  return (
    <section className="gitcfg-firstrun" aria-label="Set up versioning">
      <h4>Set up versioning</h4>
      <ol>
        {steps.map(([title, done, how], i) => (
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
              {done ? null : <span className="gitcfg-hint"> {how}</span>}
            </span>
          </li>
        ))}
      </ol>
    </section>
  );
};

export default FirstRun;

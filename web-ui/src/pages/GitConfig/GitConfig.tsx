import React from "react";
import {
  BlankState,
  Button,
  Loading,
  useToastNotifications,
} from "../../webui";
import {
  useGetStatusQuery,
  useGetRemoteQuery,
  useInitMutation,
  useUpdateFromRemoteMutation,
} from "./GitConfig.service";
import { doneToast, errorToast } from "./errors";
import RemoteSync from "./RemoteSync";
import IgnoredChangesNotice from "./IgnoredChangesNotice";
import Projects from "./Projects";
import Credentials from "./Credentials";
import Logs from "./Logs";
import ExcludedFiles from "./ExcludedFiles";
import GraphView, { CONFIG_REPO } from "./GraphView";
import Policy from "./Policy";
import Remote from "./Remote";
import Runner from "./Runner";
import Help from "./Help";
import FirstRun from "./FirstRun";
import { OpenTabContext } from "./tabs";
import { useFillHeight } from "./fillHeight";
import "./_styles.scss";

type Tab = "changes" | "history" | "projects" | "settings" | "logs" | "help";
type SettingsTab = "remote" | "credentials" | "policy" | "runner" | "excluded";

// Five tabs for the five things people come for: what changed, what was recorded, which projects
// are versioned, how it is set up, and what happened. Help is apart, at the end.
const TABS: [Tab, string][] = [
  ["changes", "Changes"],
  ["history", "History"],
  ["projects", "Projects"],
  ["settings", "Settings"],
  ["logs", "Logs"],
];
// Set up once, then rarely opened: one tab, in the order setup needs them.
const SETTINGS: [SettingsTab, string][] = [
  ["remote", "Remote"],
  ["credentials", "Credentials"],
  ["policy", "Policy"],
  ["runner", "Runner"],
  ["excluded", "Git ignore"],
];
const isSettings = (t: string): t is SettingsTab =>
  SETTINGS.some(([k]) => k === t);

// The not-initialised card (or the loading spinner), centred in the room left under the tabs (and the set-up line), which is
// measured: a height from the window alone left out the trial banner and scrolled the page.
const BlankWrap = ({ children }: { children: React.ReactNode }) => {
  const ref = React.useRef<HTMLDivElement>(null);
  const height = useFillHeight(ref);
  return (
    <div
      ref={ref}
      className="gitcfg-blank-wrap"
      style={height ? { height } : undefined}
    >
      {children}
    </div>
  );
};

const GitConfig = () => {
  const [tab, setTab] = React.useState<Tab>("changes");
  const [settingsTab, setSettingsTab] = React.useState<SettingsTab>("remote");
  // The repository Changes and History show (CONFIG_REPO for the gateway's), kept across both.
  const [repo, setRepo] = React.useState<string>(CONFIG_REPO);
  // Opens a tab by name; the five settings by their own name too (a drawer sends people there).
  const openTab = (t: string, r?: string) => {
    if (r) setRepo(r);
    if (isSettings(t)) {
      setSettingsTab(t);
      setTab("settings");
    } else if (t === "graph") {
      setTab("history");
    } else {
      setTab(t as Tab);
    }
  };
  const { data, isLoading } = useGetStatusQuery();
  const [init, { isLoading: initing }] = useInitMutation();
  const { data: remote } = useGetRemoteQuery();
  const [updateFromRemote, { isLoading: updating }] =
    useUpdateFromRemoteMutation();
  const toasts = useToastNotifications();

  const initialized = !!(data && data.initialized);
  // A remote record survives a gateway-backup restore even though .git does not, so its presence
  // on the uninitialized screen means "re-attach + recover from the remote" is possible.
  const remoteConfigured = !!(remote && remote.configured);

  const renderBody = () => {
    if (isLoading) {
      // In the room there is: at its own height it scrolled the page until the status came.
      return (
        <BlankWrap>
          <Loading isLoading={true} />
        </BlankWrap>
      );
    }

    // Only the two config-repo tabs depend on the data-dir repository existing. Projects and
    // Credentials do not, and gating them on it put the credentials someone needs BEFORE setting
    // anything up behind the setup they cannot do without them.
    // A project's own repository needs none: Changes and History opened on one show it either way.
    const needsRepo =
      ((tab === "history" || tab === "changes") && repo === CONFIG_REPO) ||
      (tab === "settings" && settingsTab === "excluded");

    const notInitialised = () => {
      return (
        <BlankWrap>
          <BlankState
            className="gitcfg-blank"
            icon={
              <svg
                xmlns="http://www.w3.org/2000/svg"
                viewBox="0 -960 960 960"
                width="64"
                height="64"
                style={{ display: "block", fill: "var(--neutral-50)" }}
              >
                <path d="M480-120q-138 0-240.5-91.5T122-440h82q14 104 92.5 172T480-200q117 0 198.5-81.5T760-480q0-117-81.5-198.5T480-760q-69 0-129 32t-101 88h110v80H120v-240h80v94q51-64 124.5-99T480-840q75 0 140.5 28.5t114 77q48.5 48.5 77 114T840-480q0 75-28.5 140.5t-77 114q-48.5 48.5-114 77T480-120Zm112-192L440-464v-216h80v184l128 128-56 56Z" />
              </svg>
            }
            label="Config versioning is not initialized"
            content={
              remoteConfigured
                ? "A remote is configured but the local repository is missing (e.g. after a gateway-backup restore). Update from remote to re-attach and bring config to the latest committed version, or initialize a fresh repository from the current on-disk configuration."
                : "Track and restore gateway configuration changes in git. Initializing creates a repository in the data directory and commits the current configuration."
            }
            primaryButton={
              <div className="gitcfg-actions">
                {remoteConfigured ? (
                  <Button
                    colorClass="primary"
                    size="large"
                    disabled={updating}
                    onClick={() =>
                      updateFromRemote()
                        .unwrap()
                        .then((r) =>
                          doneToast(toasts, r, "Updated from the remote"),
                        )
                        .catch(errorToast(toasts, "Update from remote failed"))
                    }
                  >
                    {updating ? "Updating…" : "Update from remote"}
                  </Button>
                ) : null}
                <Button
                  colorClass={remoteConfigured ? "secondary" : "primary"}
                  size="large"
                  disabled={initing}
                  onClick={() =>
                    init()
                      .unwrap()
                      .catch(errorToast(toasts, "Initialize failed"))
                  }
                >
                  {initing ? "Initializing…" : "Initialize versioning"}
                </Button>
              </div>
            }
          />
        </BlankWrap>
      );
    };

    return (
      <>
        {/* Which build this gateway runs — the first thing any bug report needs. */}
        {data && data.version ? (
          <p className="gitcfg-version">
            Git Integration {data.version} · Deployment mode:{" "}
            <strong>{data.policy?.mode || "core"}</strong>
          </p>
        ) : null}
        {/* Only where it is acted on: above Help, Logs or Projects it pushed the tab past 1366×640. */}
        {initialized &&
        (tab === "changes" ||
          (tab === "settings" && settingsTab === "excluded")) ? (
          <IgnoredChangesNotice />
        ) : null}
        <div className="gitcfg-tabs" role="tablist">
          {TABS.map(([key, label]) => (
            <button
              key={key}
              role="tab"
              aria-selected={tab === key}
              className={tab === key ? "is-active" : ""}
              onClick={() => setTab(key)}
            >
              {label}
            </button>
          ))}
          <button
            role="tab"
            aria-selected={tab === "help"}
            className={`gitcfg-tab-help${tab === "help" ? " is-active" : ""}`}
            onClick={() => setTab("help")}
          >
            Help
          </button>
        </div>
        {tab === "settings" ? (
          <div
            className="gitcfg-tabs gitcfg-subtabs"
            role="tablist"
            aria-label="Settings"
          >
            {SETTINGS.map(([key, label]) => (
              <button
                key={key}
                role="tab"
                aria-selected={settingsTab === key}
                className={settingsTab === key ? "is-active" : ""}
                onClick={() => setSettingsTab(key)}
              >
                {label}
              </button>
            ))}
          </div>
        ) : null}
        {tab === "changes" ? <FirstRun line /> : null}
        {needsRepo && !initialized ? (
          notInitialised()
        ) : tab === "changes" || tab === "history" ? (
          <GraphView
            repo={repo}
            onRepo={setRepo}
            mode={tab === "changes" ? "changes" : "history"}
          />
        ) : tab === "help" ? (
          <Help />
        ) : tab === "projects" ? (
          <Projects />
        ) : tab === "logs" ? (
          <Logs />
        ) : settingsTab === "credentials" ? (
          <Credentials />
        ) : settingsTab === "remote" ? (
          <Remote />
        ) : settingsTab === "runner" ? (
          <Runner />
        ) : settingsTab === "policy" ? (
          <Policy />
        ) : (
          <ExcludedFiles />
        )}
      </>
    );
  };

  return (
    <OpenTabContext.Provider value={openTab}>
      <div className="gitcfg">
        <RemoteSync initialized={initialized} />
        <div className="gitcfg-content">{renderBody()}</div>
      </div>
    </OpenTabContext.Provider>
  );
};

export default GitConfig;

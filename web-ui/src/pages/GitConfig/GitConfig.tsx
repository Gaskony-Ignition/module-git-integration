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
import { errorToast } from "./errors";
import RemoteSync from "./RemoteSync";
import IgnoredChangesNotice from "./IgnoredChangesNotice";
import HistoryList from "./HistoryList";
import Projects from "./Projects";
import Credentials from "./Credentials";
import Logs from "./Logs";
import ExcludedFiles from "./ExcludedFiles";
import GraphView from "./GraphView";
import Policy from "./Policy";
import Remote from "./Remote";
import Runner from "./Runner";
import Practice from "./practice";
import { OpenTabContext } from "./tabs";
import "./_styles.scss";

type Tab =
  | "history"
  | "graph"
  | "practice"
  | "excluded"
  | "projects"
  | "credentials"
  | "remote"
  | "runner"
  | "policy"
  | "logs";

// Credentials sit on the far right because they are set up once; Projects answers the question
// people arrive with, which is whether a given project is in git at all.
const TABS: [Tab, string][] = [
  ["history", "Gateway history"],
  ["graph", "Graph"],
  ["practice", "Practice"],
  ["excluded", "Git ignore"],
  ["projects", "Projects"],
  ["credentials", "Credentials"],
  ["remote", "Remote"],
  ["runner", "Runner"],
  ["policy", "Policy"],
  ["logs", "Logs"],
];

const GitConfig = () => {
  const [tab, setTab] = React.useState<Tab>("history");
  // The Graph tab's repository when another tab opened it on one (the practice project).
  const [graphRepo, setGraphRepo] = React.useState<string | undefined>();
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
      return <Loading isLoading={true} />;
    }

    // Only the two config-repo tabs depend on the data-dir repository existing. Projects and
    // Credentials do not, and gating them on it put the credentials someone needs BEFORE setting
    // anything up behind the setup they cannot do without them.
    // A project's own repository needs none: the Graph tab opened on one shows it either way.
    const needsRepo =
      tab === "history" ||
      (tab === "graph" && !graphRepo) ||
      tab === "excluded";

    const notInitialised = () => {
      return (
        <div className="gitcfg-blank-wrap">
          <BlankState
            className="gitcfg-blank"
            icon={
              <svg
                xmlns="http://www.w3.org/2000/svg"
                viewBox="0 -960 960 960"
                width="120"
                height="120"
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
        </div>
      );
    };

    // Four views: what HAS been recorded, what is allowed to be, which projects are versioned at
    // all, and the credentials any of it authenticates with.
    return (
      <>
        {/* Which build this gateway runs — the first thing any bug report needs. */}
        {data && data.version ? (
          <p className="gitcfg-version">
            Git Integration {data.version} · Deployment mode:{" "}
            <strong>{data.policy?.mode || "core"}</strong>
          </p>
        ) : null}
        {initialized ? <IgnoredChangesNotice /> : null}
        <div className="gitcfg-tabs" role="tablist">
          {TABS.map(([key, label]) => (
            <button
              key={key}
              role="tab"
              aria-selected={tab === key}
              className={tab === key ? "is-active" : ""}
              onClick={() => {
                setGraphRepo(undefined);
                setTab(key);
              }}
            >
              {label}
            </button>
          ))}
        </div>
        {needsRepo && !initialized ? (
          notInitialised()
        ) : tab === "history" ? (
          <HistoryList />
        ) : tab === "graph" ? (
          <GraphView key={graphRepo ?? ""} initialRepo={graphRepo} />
        ) : tab === "practice" ? (
          <Practice />
        ) : tab === "excluded" ? (
          <ExcludedFiles />
        ) : tab === "projects" ? (
          <Projects />
        ) : tab === "credentials" ? (
          <Credentials />
        ) : tab === "remote" ? (
          <Remote />
        ) : tab === "runner" ? (
          <Runner />
        ) : tab === "policy" ? (
          <Policy />
        ) : (
          <Logs />
        )}
      </>
    );
  };

  return (
    <OpenTabContext.Provider
      value={(t, repo) => {
        setGraphRepo(repo);
        setTab(t as Tab);
      }}
    >
      <div className="gitcfg">
        <RemoteSync initialized={initialized} />
        <div className="gitcfg-content">{renderBody()}</div>
      </div>
    </OpenTabContext.Provider>
  );
};

export default GitConfig;

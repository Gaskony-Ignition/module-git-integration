import React from "react";
import { Loading } from "../../webui";
import { FileFlowRow, useGetFileFlowQuery } from "./GitConfig.service";
import { errorMessage } from "./errors";

// What a resource needs next to be the same everywhere, and the git command that does it.
const nextStep = (
  r: FileFlowRow,
  upstream: string | null,
): [string, string[]] | null => {
  if (r.uncommitted !== r.local) return ["Commit", ["git commit"]];
  if (!upstream || r.local === r.remote) return null;
  if (r.remote === r.base) return ["Push", ["git push"]];
  if (r.local === r.base) return ["Pull", ["git pull"]];
  return ["Pull, then Push", ["git pull", "git push"]];
};

// The pane is narrow beside the commit panel: a resource reads by its last two path parts, the
// whole path in its title.
const shortPath = (path: string) => path.split("/").slice(-2).join("/");

const Version = ({ v, where }: { v: string | null; where: string }) =>
  v ? (
    <span
      className={`gitcfg-ver is-${["v1", "v2", "v3"].includes(v) ? v : "vn"}`}
      title={`${v} ${where}`}
    >
      {v}
    </span>
  ) : (
    <span className="gitcfg-ver is-none" title={`Not ${where}`}>
      —
    </span>
  );

// The File flow: each resource that differs anywhere, and which version of it is uncommitted,
// committed on the branch and on the remote copy, so Commit, Push and Pull read as moving a version
// one column along.
export const FileFlowView = ({
  project,
  config,
}: {
  project?: string;
  config?: boolean;
}) => {
  // Designers edit the project meanwhile, as for the commit panel.
  const { data, error } = useGetFileFlowQuery(
    { project, config },
    { pollingInterval: 15000 },
  );
  if (!data) {
    return error ? (
      <p className="gitcfg-empty">{errorMessage(error)}</p>
    ) : (
      <Loading isLoading={true} />
    );
  }
  const branch = data.branch ?? "HEAD";
  const remote = data.upstream ?? "the remote";
  return (
    <div className="gitcfg-flow">
      <p className="gitcfg-hint">
        {`Commit moves a resource's version from Uncommitted into ${branch}; Push sends it on to ${remote}; Pull brings ${remote}'s here. v1 is the version both last agreed on.`}
      </p>
      <p className="gitcfg-hint" role="note">
        {data.upstream
          ? `↑${data.ahead} to push, ↓${data.behind} to pull, as of the last Fetch.`
          : `The remote has no copy of ${branch} yet: Push… makes one.`}
      </p>
      {data.rows.length ? (
        <table className="gitcfg-flow-table" aria-label="File flow">
          <thead>
            <tr>
              <th scope="col">Uncommitted</th>
              <th scope="col">{`In ${branch}`}</th>
              <th scope="col">{`On ${remote}`}</th>
              <th scope="col">Next</th>
            </tr>
          </thead>
          {data.rows.map((r) => {
            const step = nextStep(r, data.upstream);
            // A resource is a group of two rows: its name across the table, then its versions and
            // next step, so the four columns keep their width in the narrow pane.
            return (
              <tbody key={r.path} data-path={r.path}>
                <tr>
                  <th scope="rowgroup" colSpan={4}>
                    <code title={r.path}>{shortPath(r.path)}</code>
                  </th>
                </tr>
                <tr>
                  <td data-col="uncommitted">
                    <Version v={r.uncommitted} where="uncommitted" />
                  </td>
                  <td data-col="local">
                    <Version v={r.local} where={`in ${branch}`} />
                  </td>
                  <td data-col="remote">
                    <Version
                      v={data.upstream ? r.remote : null}
                      where={`on ${remote}`}
                    />
                  </td>
                  <td data-col="next" className="gitcfg-hint">
                    {step ? (
                      <>
                        {step[0]}
                        {step[1].map((c) => (
                          <code key={c} className="gitcfg-flow-cmd">
                            {c}
                          </code>
                        ))}
                      </>
                    ) : null}
                  </td>
                </tr>
              </tbody>
            );
          })}
        </table>
      ) : (
        <p className="gitcfg-empty">
          Every resource is the same uncommitted, in {branch} and on {remote}.
        </p>
      )}
      {data.truncated ? (
        <p className="gitcfg-hint">Only the first 500 are listed.</p>
      ) : null}
    </div>
  );
};

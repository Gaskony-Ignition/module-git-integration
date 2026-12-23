import React from "react";
import Practice from "./practice";
import { useOpenTab } from "./tabs";

// Where each everyday job is on this page, for someone who does not know git, then the practice
// project to try them on without touching real work.
const JOBS: [string, string, string][] = [
  [
    "See what changed",
    "changes",
    "Changes lists every resource changed since the last commit. What changed shows the change line by line.",
  ],
  [
    "Commit",
    "changes",
    "On Changes, tick the resources, write what you did and why, then Commit. The gateway's own config is also committed by itself a few seconds after each change.",
  ],
  [
    "Get others' changes",
    "changes",
    "Pull, on Changes, brings in what others pushed. Push sends your commits to the remote for them.",
  ],
  [
    "Undo",
    "changes",
    "Discard puts ticked resources back as they were in the last commit, and Undo brings them back again. History has Restore and Reset for older versions. Anything thrown away is kept for 7 days.",
  ],
  [
    "Resolve a conflict",
    "changes",
    "When Pull stops on conflicts, Changes says so: Resolve conflicts, then for each resource Take ours, Take theirs or edit it, and Finish merge.",
  ],
];

const Help = () => {
  const openTab = useOpenTab();
  // Two parts, one at a time, so each fits a laptop screen without a page scroll.
  const [part, setPart] = React.useState<"practice" | "jobs">("practice");
  return (
    <section className="gitcfg-helptab" aria-label="Help">
      <div
        className="gitcfg-tabs gitcfg-subtabs"
        role="tablist"
        aria-label="Help"
      >
        {(
          [
            ["practice", "Practice"],
            ["jobs", "Five everyday jobs"],
          ] as const
        ).map(([key, label]) => (
          <button
            key={key}
            role="tab"
            aria-selected={part === key}
            className={part === key ? "is-active" : ""}
            onClick={() => setPart(key)}
          >
            {label}
          </button>
        ))}
      </div>
      {part === "practice" ? (
        <Practice />
      ) : (
        <ul className="gitcfg-help-jobs" aria-label="Five everyday jobs">
          {JOBS.map(([job, tab, how]) => (
            <li key={job}>
              <button
                type="button"
                className="gitcfg-linkbtn"
                onClick={() => openTab(tab)}
              >
                {job}
              </button>
              <span>{how}</span>
            </li>
          ))}
        </ul>
      )}
    </section>
  );
};

export default Help;

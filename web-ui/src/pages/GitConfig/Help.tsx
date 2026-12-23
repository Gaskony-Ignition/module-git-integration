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
  return (
    <section className="gitcfg-help" aria-label="Help">
      <h3>Five everyday jobs</h3>
      <ul className="gitcfg-help-jobs">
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
      <h3>Practice</h3>
      <Practice />
    </section>
  );
};

export default Help;

import React from "react";
import { Button, useToastNotifications } from "../../webui";

// The git commands a person would type at the repository's root for the same result as a page
// action, so the page teaches the command line as it is used. Each line is one argv after "git".
export interface GitCmd {
  lines: string[][];
  // What the gateway does around the command that a terminal would not (refusals, backups).
  note?: string;
}

// Windows viewers are most likely in PowerShell, where a quote inside single quotes is doubled;
// everyone else gets POSIX shell quoting.
const windows = () => /win/i.test(navigator.platform || "");
const SAFE = /^[A-Za-z0-9_./:@%+=,^~-]+$/;
export const shellWord = (s: string, win = windows()): string =>
  SAFE.test(s)
    ? s
    : win
      ? `'${s.replace(/'/g, "''")}'`
      : `'${s.replace(/'/g, `'\\''`)}'`;
export const cliLine = (args: string[], win = windows()): string =>
  ["git", ...args].map((a) => shellWord(a, win)).join(" ");

// Context for actions placed outside the Graph tab's own component (the remote toolbars) to report
// the command they ran. The default does nothing, so the page header's copies of them are unchanged.
export const GitCommandLog = React.createContext<(cmd: GitCmd) => void>(
  () => undefined,
);
export const useRecordCommand = () => React.useContext(GitCommandLog);

// compact: one row with no note, the lines joined with && (a one-row block would otherwise run
// them together); Copy still copies one command per line.
export const GitCommand = ({
  cmd,
  label = "Git command",
  compact = false,
}: {
  cmd: GitCmd | null | undefined;
  label?: string;
  compact?: boolean;
}) => {
  const toasts = useToastNotifications();
  if (!cmd || !cmd.lines.length) return null;
  const lines = cmd.lines.map((l) => cliLine(l));
  const text = lines.join("\n");
  const shown = compact ? lines.join(" && ") : text;
  return (
    <div
      className={`gitcfg gitcfg-gitcmd${compact ? " is-compact" : ""}`}
      role="group"
      aria-label={label}
    >
      <div className="gitcfg-gitcmd-row">
        <span className="gitcfg-gitcmd-head">{label}</span>
        <pre className="gitcfg-gitcmd-text" title={compact ? shown : undefined}>
          <code>{shown}</code>
        </pre>
        <Button
          colorClass="secondary"
          onClick={() =>
            navigator.clipboard
              ?.writeText(text)
              .then(() => toasts.notifySuccess("Command copied"))
              .catch(() =>
                toasts.notifyError("Could not copy — select the text instead"),
              )
          }
        >
          Copy command
        </Button>
      </div>
      {cmd.note && !compact ? <p className="gitcfg-hint">{cmd.note}</p> : null}
    </div>
  );
};

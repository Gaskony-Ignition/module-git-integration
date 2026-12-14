import React, { useMemo, useState } from "react";
import { Chip } from "../../webui";
import type { ViewComponentChange } from "./GitConfig.service";

interface Props {
  path: string;
  oldText: string;
  newText: string;
  components?: ViewComponentChange[];
  // Drawn only this way, with no Split / Inline switch (a narrow pane).
  fixedMode?: Mode;
}

type Mode = "split" | "inline";
type Kind = "same" | "del" | "add";
interface Op {
  kind: Kind;
  a?: number; // old line number
  b?: number; // new line number
  text: string;
}

const MODE_KEY = "gitcfg.diffMode";
// Past these the browser would stall: lines beyond MAX_ROWS are not drawn, and a changed block
// bigger than MAX_CELLS (old × new lines) is shown as removed then added rather than lined up.
export const MAX_ROWS = 1000;
const MAX_CELLS = 4_000_000;
const MAX_COMPONENTS = 200;

const lines = (t: string) => (t ? t.replace(/\n$/, "").split("\n") : []);

// Line diff: common head and tail, then a longest-common-subsequence table over the middle.
const lineDiff = (a: string[], b: string[]): Op[] => {
  let p = 0;
  while (p < a.length && p < b.length && a[p] === b[p]) p++;
  let s = 0;
  while (
    s < a.length - p &&
    s < b.length - p &&
    a[a.length - 1 - s] === b[b.length - 1 - s]
  )
    s++;
  const ops: Op[] = [];
  for (let i = 0; i < p; i++)
    ops.push({ kind: "same", a: i + 1, b: i + 1, text: a[i] });
  const am = a.slice(p, a.length - s);
  const bm = b.slice(p, b.length - s);
  const n = am.length;
  const m = bm.length;
  if (n * m > MAX_CELLS) {
    am.forEach((t, i) => ops.push({ kind: "del", a: p + i + 1, text: t }));
    bm.forEach((t, j) => ops.push({ kind: "add", b: p + j + 1, text: t }));
  } else {
    // n * m <= MAX_CELLS keeps min(n, m), and so every entry, within 16 bits.
    const w = m + 1;
    const t = new Uint16Array((n + 1) * w);
    for (let i = n - 1; i >= 0; i--)
      for (let j = m - 1; j >= 0; j--)
        t[i * w + j] =
          am[i] === bm[j]
            ? t[(i + 1) * w + j + 1] + 1
            : Math.max(t[(i + 1) * w + j], t[i * w + j + 1]);
    let i = 0;
    let j = 0;
    while (i < n || j < m) {
      if (i < n && j < m && am[i] === bm[j]) {
        ops.push({ kind: "same", a: p + i + 1, b: p + j + 1, text: am[i] });
        i++;
        j++;
      } else if (i < n && (j === m || t[(i + 1) * w + j] >= t[i * w + j + 1])) {
        // Removed before added, as git shows a changed block.
        ops.push({ kind: "del", a: p + i + 1, text: am[i] });
        i++;
      } else {
        ops.push({ kind: "add", b: p + j + 1, text: bm[j] });
        j++;
      }
    }
  }
  for (let k = s; k > 0; k--)
    ops.push({
      kind: "same",
      a: a.length - k + 1,
      b: b.length - k + 1,
      text: a[a.length - k],
    });
  return ops;
};

// Side by side: a changed block's removed and added lines paired in order, the shorter side blank.
const splitRows = (ops: Op[]): [Op | null, Op | null][] => {
  const rows: [Op | null, Op | null][] = [];
  let i = 0;
  while (i < ops.length) {
    if (ops[i].kind === "same") {
      rows.push([ops[i], ops[i]]);
      i++;
      continue;
    }
    const dels: Op[] = [];
    const adds: Op[] = [];
    while (i < ops.length && ops[i].kind !== "same") {
      (ops[i].kind === "del" ? dels : adds).push(ops[i]);
      i++;
    }
    for (let k = 0; k < Math.max(dels.length, adds.length); k++)
      rows.push([dels[k] ?? null, adds[k] ?? null]);
  }
  return rows;
};

const readMode = (): Mode => {
  try {
    return localStorage.getItem(MODE_KEY) === "inline" ? "inline" : "split";
  } catch {
    return "split";
  }
};

const changeColor = (c: string) =>
  c === "added" ? "success" : c === "removed" ? "error" : "warning";

// A Perspective view's change by component: path, what happened, and each value that differs.
const ComponentChanges = ({ list }: { list: ViewComponentChange[] }) => (
  <div className="gitcfg-viewdiff">
    <div className="gitcfg-viewdiff-head">Components</div>
    {list.length === 0 ? (
      <p className="gitcfg-meta">
        No component changed; only the view&apos;s own settings.
      </p>
    ) : (
      <ul>
        {list.slice(0, MAX_COMPONENTS).map((c) => (
          <li key={c.path} data-path={c.path} data-change={c.change}>
            <div className="gitcfg-viewdiff-comp">
              <Chip colorClass={changeColor(c.change)}>{c.change}</Chip>
              <code>{c.path}</code>
              <span className="gitcfg-meta">{c.type}</span>
            </div>
            {c.values.length ? (
              <table className="gitcfg-viewdiff-values">
                <tbody>
                  {c.values.map((v) => (
                    <tr key={v.key} data-key={v.key}>
                      <th scope="row">{v.key}</th>
                      <td className="old">{v.old ?? "—"}</td>
                      <td className="new">{v.new ?? "—"}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            ) : null}
          </li>
        ))}
      </ul>
    )}
    {list.length > MAX_COMPONENTS ? (
      <p className="gitcfg-diff-capped">
        Showing the first {MAX_COMPONENTS} of {list.length} components.
      </p>
    ) : null}
  </div>
);

// A file's old vs new content at a commit, side by side or as one column, with line numbers.
const DiffViewer = ({
  path,
  oldText,
  newText,
  components,
  fixedMode,
}: Props) => {
  const [chosen, setMode] = useState<Mode>(readMode);
  const mode = fixedMode ?? chosen;
  const ops = useMemo(
    () => lineDiff(lines(oldText), lines(newText)),
    [oldText, newText],
  );
  const pick = (m: Mode) => {
    setMode(m);
    try {
      localStorage.setItem(MODE_KEY, m);
    } catch {
      // A browser that refuses storage still switches; the choice is just not kept.
    }
  };
  const split = useMemo(
    () => (mode === "split" ? splitRows(ops) : []),
    [mode, ops],
  );
  const total = mode === "split" ? split.length : ops.length;
  const cell = (o: Op | null, side: "old" | "new") => {
    const n = o ? (side === "old" ? o.a : o.b) : undefined;
    const kind = o ? o.kind : "none";
    return [
      <span
        key={side + "n"}
        className={`gitcfg-diff-num is-${kind}`}
        aria-hidden="true"
      >
        {n ?? ""}
      </span>,
      <span
        key={side + "t"}
        className={`gitcfg-diff-text ${side} is-${kind}`}
        data-line={n}
      >
        {o ? o.text : ""}
      </span>,
    ];
  };
  return (
    <div className="gitcfg-diff" data-mode={mode}>
      <div className="gitcfg-diff-title">
        <span>{path}</span>
        {fixedMode ? null : (
          <span
            className="gitcfg-diff-modes"
            role="group"
            aria-label="Diff layout"
          >
            {(["split", "inline"] as Mode[]).map((m) => (
              <button
                key={m}
                type="button"
                aria-pressed={mode === m}
                onClick={() => pick(m)}
              >
                {m === "split" ? "Split" : "Inline"}
              </button>
            ))}
          </span>
        )}
      </div>
      {components ? <ComponentChanges list={components} /> : null}
      <div className={`gitcfg-diff-rows ${mode}`}>
        {ops.length === 0 ? (
          <span className="gitcfg-meta">(empty)</span>
        ) : mode === "split" ? (
          split.slice(0, MAX_ROWS).map(([o, n], i) => (
            <div className="gitcfg-diff-row" key={i}>
              {cell(o, "old")}
              {cell(n, "new")}
            </div>
          ))
        ) : (
          ops.slice(0, MAX_ROWS).map((o, i) => (
            <div className="gitcfg-diff-row" data-kind={o.kind} key={i}>
              <span className={`gitcfg-diff-num is-${o.kind}`}>
                {o.a ?? ""}
              </span>
              <span className={`gitcfg-diff-num is-${o.kind}`}>
                {o.b ?? ""}
              </span>
              <span className={`gitcfg-diff-sign is-${o.kind}`}>
                {o.kind === "add" ? "+" : o.kind === "del" ? "−" : " "}
              </span>
              <span
                className={`gitcfg-diff-text is-${o.kind}`}
                data-line={o.b ?? o.a}
              >
                {o.text}
              </span>
            </div>
          ))
        )}
      </div>
      {total > MAX_ROWS ? (
        <p className="gitcfg-diff-capped" role="status">
          Showing the first {MAX_ROWS} of {total} lines; the rest is not drawn.
        </p>
      ) : null}
    </div>
  );
};

export default DiffViewer;

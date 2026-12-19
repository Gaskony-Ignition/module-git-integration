import React from "react";
import { createPortal } from "react-dom";

export interface PaletteItem {
  label: string;
  group: string;
  // Why it cannot run now; shown in place of the group and the item is not chosen.
  why?: string | null;
  run: () => void;
}

// The buttons on these rows are offered as they stand: the same label and disabled reason, and
// choosing one clicks it, so it opens the same dialog as the button does.
const BUTTON_ROWS =
  '[role="toolbar"] button, .gitcfg-graph-search button, .gitcfg-branch-tools button';

const fromButtons = (root: HTMLElement | null): PaletteItem[] =>
  Array.from(root?.querySelectorAll<HTMLButtonElement>(BUTTON_ROWS) ?? [])
    .filter((b) => !b.closest(".gitcfg-palette-open"))
    .map((b) => ({
      label: (b.textContent || "").trim(),
      group:
        b.closest('[role="toolbar"]')?.getAttribute("aria-label") ||
        "This repository",
      why: b.disabled
        ? b.title || b.parentElement?.title || "Not available now."
        : null,
      run: () => b.click(),
    }))
    .filter((it) => it.label);

// Ctrl K (⌘K on a Mac) opens the palette, unless a dialog is already open.
export const usePaletteKey = (open: () => void) => {
  React.useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (
        (e.ctrlKey || e.metaKey) &&
        !e.altKey &&
        !e.shiftKey &&
        e.key.toLowerCase() === "k" &&
        !document.querySelector('[role="dialog"]')
      ) {
        e.preventDefault();
        open();
      }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [open]);
};

const matches = (label: string, q: string) => {
  const l = label.toLowerCase();
  return q
    .toLowerCase()
    .split(/\s+/)
    .every((w) => l.includes(w));
};

// Every action of the tab, found by typing part of its name. Arrows move, Enter runs, Escape closes.
export const CommandPalette = ({
  root,
  extra,
  onClose,
}: {
  root: HTMLElement | null;
  extra: PaletteItem[];
  onClose: () => void;
}) => {
  const [items] = React.useState(() => [...fromButtons(root), ...extra]);
  const [q, setQ] = React.useState("");
  const [at, setAt] = React.useState(0);
  const back = React.useRef(document.activeElement as HTMLElement | null);
  const shown = items.filter((it) => matches(it.label, q.trim()));
  const active = Math.min(at, shown.length - 1);
  const close = () => {
    onClose();
    back.current?.focus();
  };
  const choose = (it?: PaletteItem) => {
    if (!it || it.why) return;
    close();
    it.run();
  };
  const onKeyDown = (e: React.KeyboardEvent) => {
    if (e.key === "ArrowDown" || e.key === "ArrowUp") {
      e.preventDefault();
      if (!shown.length) return;
      const step = e.key === "ArrowDown" ? 1 : -1;
      setAt((active + step + shown.length) % shown.length);
    } else if (e.key === "Enter") {
      e.preventDefault();
      choose(shown[active]);
    } else if (e.key === "Escape") {
      e.preventDefault();
      close();
    } else if (e.key === "Tab") {
      e.preventDefault();
    }
  };
  const id = (k: number) => `gitcfg-palette-${k}`;
  return createPortal(
    <div className="gitcfg">
      <div className="gitcfg-palette-backdrop" onMouseDown={close}>
        <div
          role="dialog"
          aria-modal="true"
          aria-label="Actions"
          className="gitcfg-palette"
          onMouseDown={(e) => e.stopPropagation()}
        >
          <input
            role="combobox"
            aria-label="Find an action"
            aria-expanded="true"
            aria-controls="gitcfg-palette-list"
            aria-activedescendant={shown.length ? id(active) : undefined}
            placeholder="Type to find an action"
            autoFocus
            value={q}
            onChange={(e) => {
              setQ(e.target.value);
              setAt(0);
            }}
            onKeyDown={onKeyDown}
          />
          {/* A click on a row keeps the caret in the search box, where the keys are handled. */}
          <ul
            id="gitcfg-palette-list"
            role="listbox"
            aria-label="Actions"
            onMouseDown={(e) => e.preventDefault()}
          >
            {shown.map((it, k) => (
              <li
                key={`${it.group}-${it.label}-${k}`}
                id={id(k)}
                role="option"
                aria-selected={k === active}
                aria-disabled={it.why ? true : undefined}
                className={k === active ? "is-active" : undefined}
                onMouseEnter={() => setAt(k)}
                onClick={() => choose(it)}
              >
                <span>{it.label}</span>
                <span className="gitcfg-hint">{it.why || it.group}</span>
              </li>
            ))}
          </ul>
          {shown.length ? null : (
            <p className="gitcfg-hint">No action matches.</p>
          )}
        </div>
      </div>
    </div>,
    document.body,
  );
};

import React from "react";
import { Button, Loading, Modal, useToastNotifications } from "../../webui";
import { SelectInput, TextArea, TextInput } from "./fields";
import {
  TreeEntry,
  useGetTreeQuery,
  useGetIgnoreQuery,
  useGetStatusQuery,
  useSaveIgnoreMutation,
  useSearchTreeQuery,
} from "./GitConfig.service";
import { errorToast } from "./errors";
import { selectValue } from "./selectValue";
import ScrollBox, { RowCount } from "./ScrollBox";

// A tick means "versioned". Pending edits are held here and sent as ONE request on Save, so a
// session of ticking produces a single .gitignore write and a single auto-commit rather than one
// per checkbox.
type Pending = Map<string, boolean>; // path -> versioned?

// Which folders are open, the filter, and the pending ticks — shared through context rather than
// threaded down every level, because the tree is recursive and Expand/Collapse reach all of it.
interface TreeState {
  pending: Pending;
  onToggle: (entry: TreeEntry, versioned: boolean) => void;
  open: Set<string>;
  setFolder: (path: string, open: boolean) => void;
  openMany: (paths: string[]) => void;
  showExcluded: boolean;
  // Bumped by Expand. Each level opens its own folders once per bump, and the newly mounted
  // children do the same, so one click cascades down to EXPAND_DEPTH.
  expandGen: number;
}

const Ctx = React.createContext<TreeState>(null as unknown as TreeState);

// How deep Expand goes. Every folder it opens is a request, and a data directory is deep — three
// levels is enough to see the shape of config/ without fetching the whole gateway.
const EXPAND_DEPTH = 3;

// Below this a search matches most of the directory and is slower than scrolling.
const MIN_QUERY = 2;

const Chevron = ({ open }: { open: boolean }) => (
  <svg
    viewBox="0 -960 960 960"
    width="16"
    height="16"
    fill="currentColor"
    style={{
      transform: open ? "rotate(90deg)" : "none",
      transition: "transform 120ms",
      display: "block",
    }}
  >
    <path d="M400-280v-400l200 200-200 200Z" />
  </svg>
);

const FolderIcon = () => (
  <svg viewBox="0 -960 960 960" width="16" height="16" fill="currentColor">
    <path d="M160-160q-33 0-56.5-23.5T80-240v-480q0-33 23.5-56.5T160-800h240l80 80h320q33 0 56.5 23.5T880-640v400q0 33-23.5 56.5T800-160H160Z" />
  </svg>
);

const FileIcon = () => (
  <svg viewBox="0 -960 960 960" width="16" height="16" fill="currentColor">
    <path d="M320-240h320v-80H320v80Zm0-160h320v-80H320v80ZM240-80q-33 0-56.5-23.5T160-160v-640q0-33 23.5-56.5T240-880h320l240 240v480q0 33-23.5 56.5T720-80H240Zm280-520v-200H240v640h480v-440H520Z" />
  </svg>
);

// Rooted at the data directory: .gitignore alone decides what is versioned, so the tree is the
// gateway's real shape and every row can be ticked.
const TREE_ROOT = "";

interface RowProps {
  entry: TreeEntry;
  depth: number;
  // Search results are a flat list: the row shows the full path and never expands.
  flat?: boolean;
}

/** One row plus, when expanded, its children. */
const Row = ({ entry, depth, flat }: RowProps) => {
  const { pending, onToggle, open, setFolder } = React.useContext(Ctx);
  const isOpen = !flat && open.has(entry.path);
  const box = React.useRef<HTMLInputElement>(null);

  const pendingState = pending.get(entry.path);
  // A folder can be included itself while every file under it is excluded — `**/db/*` excludes the
  // contents, not the directory. Showing that folder fully ticked would be a lie, so the roll-up
  // decides the folder's tick, not its own flag.
  const selfVersioned =
    !entry.excluded && !(entry.directory && entry.childState === "EXCLUDED");
  const versioned = pendingState !== undefined ? pendingState : selfVersioned;
  // A folder whose children disagree shows a partial tick, the way a file picker does — but only
  // while the user has not overridden it.
  const mixed =
    pendingState === undefined &&
    entry.directory &&
    entry.childState === "MIXED";
  // Git will not re-include anything below an excluded directory, so offering the tick would be
  // offering an edit that silently does nothing.
  const locked = entry.excluded && !entry.reincludable;

  React.useEffect(() => {
    if (box.current) {
      box.current.indeterminate = mixed;
    }
  }, [mixed]);

  // Every unticked row says why. Showing the rule only when it was inherited left a row excluded
  // by its own line looking arbitrary — half the tree with no reason given at all.
  const reason = locked
    ? "excluded with its parent"
    : entry.excluded && !entry.ownRule && entry.rule
      ? `excluded by ${entry.rule}`
      : entry.excluded
        ? "excluded here"
        : entry.directory && entry.childState === "EXCLUDED"
          ? "everything inside is excluded"
          : null;

  const hint = locked
    ? `Excluded with its parent folder (${entry.rule || "inherited rule"})`
    : entry.excluded && !entry.ownRule
      ? `Excluded by ${entry.rule}`
      : entry.excluded
        ? "Excluded"
        : entry.directory && entry.childState === "EXCLUDED"
          ? "Everything inside is excluded"
          : entry.directory && entry.childState === "UNKNOWN"
            ? "Too large to summarise — open it to see"
            : entry.tracked
              ? "Versioned"
              : "Not yet versioned";

  const toggleOpen = () => entry.directory && setFolder(entry.path, !isOpen);

  return (
    <>
      <div
        className={`gitcfg-tree-row${locked ? " is-locked" : ""}`}
        style={{ paddingLeft: `${depth * 1.25 + 0.5}rem` }}
      >
        <span className="gitcfg-tree-twisty" onClick={toggleOpen}>
          {entry.directory && !flat ? <Chevron open={isOpen} /> : null}
        </span>
        <input
          type="checkbox"
          ref={box}
          checked={versioned}
          disabled={locked}
          title={hint}
          onChange={(e) => onToggle(entry, e.target.checked)}
        />
        <span className="gitcfg-tree-icon">
          {entry.directory ? <FolderIcon /> : <FileIcon />}
        </span>
        <span
          className={`gitcfg-tree-name${versioned ? "" : " is-muted"}`}
          onClick={toggleOpen}
        >
          {flat ? entry.path : entry.name}
        </span>
        {reason ? (
          <span className="gitcfg-tree-rule" title={hint}>
            {reason}
          </span>
        ) : null}
        {selfVersioned && !entry.tracked ? (
          <span className="gitcfg-tree-rule">not yet committed</span>
        ) : null}
      </div>
      {isOpen ? <Children path={entry.path} depth={depth + 1} /> : null}
    </>
  );
};

const Note = ({
  depth,
  error,
  children,
}: {
  depth: number;
  error?: boolean;
  children: React.ReactNode;
}) => (
  <div
    className={`gitcfg-tree-note${error ? " is-error" : ""}`}
    style={{ paddingLeft: `${depth * 1.25 + 2.25}rem` }}
  >
    {children}
  </div>
);

/**
 * One directory level. Each expanded folder runs its own query, so the tree loads a level at a
 * time — a data directory carries history, logs and caches, and the biggest directories in it are
 * exactly the excluded ones.
 */
const Children = ({ path, depth }: { path: string; depth: number }) => {
  const { showExcluded, expandGen, openMany } = React.useContext(Ctx);
  const { data, isFetching, error } = useGetTreeQuery(path);

  // Expand opens this level's folders, and each one that mounts repeats it — a cascade that stops
  // at EXPAND_DEPTH. Excluded folders are skipped: logs/ and db/ are the large ones, and nothing
  // in them can be re-included anyway.
  React.useEffect(() => {
    if (expandGen === 0 || !data || depth >= EXPAND_DEPTH) return;
    openMany(
      data.entries.filter((e) => e.directory && !e.excluded).map((e) => e.path),
    );
  }, [expandGen, data, depth, openMany]);

  // Only the first load: Save refetches every open level, which kept the tree open and in place.
  if (isFetching && !data) return <Note depth={depth}>Loading…</Note>;
  if (error)
    return (
      <Note depth={depth} error>
        Could not read this folder
      </Note>
    );

  const all = data ? data.entries : [];
  if (!all.length) return <Note depth={depth}>Empty folder</Note>;
  const entries = showExcluded ? all : all.filter((e) => !e.excluded);
  if (!entries.length)
    return <Note depth={depth}>Nothing versioned in this folder</Note>;
  return (
    <>
      {entries.map((e) => (
        <Row key={e.path} entry={e} depth={depth} />
      ))}
    </>
  );
};

/** Search results: a flat list of full paths, ticked the same way as the tree. */
const SearchResults = ({ query }: { query: string }) => {
  const { showExcluded } = React.useContext(Ctx);
  // currentData: a Save's refetch keeps the results, a new search still says Searching….
  const { currentData: data, isFetching, error } = useSearchTreeQuery(query);
  if (isFetching && !data) return <Note depth={0}>Searching…</Note>;
  if (error)
    return (
      <Note depth={0} error>
        Could not search
      </Note>
    );
  const all = data ? data.entries : [];
  const entries = showExcluded ? all : all.filter((e) => !e.excluded);
  if (!entries.length) return <Note depth={0}>Nothing matches “{query}”</Note>;
  return (
    <>
      {entries.map((e) => (
        <Row key={e.path} entry={e} depth={0} flat />
      ))}
      {data && data.truncated ? (
        <Note depth={0}>
          Showing the first {all.length} matches — narrow the search to see the
          rest.
        </Note>
      ) : null}
    </>
  );
};

/**
 * A checkbox drawn purely as a picture of one. `readOnly` does nothing to a checkbox — the box
 * still ticks on click — so these are taken out of the tab order and out of the accessibility
 * tree, and `.gitcfg-legend` refuses them pointer events. `disabled` would have done it, but it
 * greys the box, and then the legend no longer looks like the rows it explains.
 */
const LegendBox = ({ state }: { state: "on" | "off" | "partly" }) => {
  const box = React.useRef<HTMLInputElement>(null);
  React.useEffect(() => {
    if (box.current) box.current.indeterminate = state === "partly";
  }, [state]);
  return (
    <input
      type="checkbox"
      ref={box}
      checked={state === "on"}
      readOnly
      tabIndex={-1}
      aria-hidden="true"
    />
  );
};

/**
 * Under the tree, not above it: the marks mean nothing until you have seen a row carrying them,
 * and at the top the legend pushed the tree itself off a laptop screen.
 */
const Legend = () => (
  <ul className="gitcfg-legend">
    <li>
      <LegendBox state="on" /> Versioned
    </li>
    <li>
      <LegendBox state="off" /> Not versioned
    </li>
    <li>
      <LegendBox state="partly" /> Partly versioned
    </li>
    <li>
      <span className="gitcfg-tree-rule">not yet committed</span> — versioned,
      not in a commit yet
    </li>
  </ul>
);

/**
 * What is left out of the repository and why. Deliberately about kinds of file, not a list of
 * names: the data directory's contents change with every Ignition release, and a list would be
 * wrong within a version.
 */
const Help = ({ combined }: { combined: boolean }) => {
  const [open, setOpen] = React.useState(false);
  const ref = React.useRef<HTMLSpanElement>(null);

  React.useEffect(() => {
    if (!open) return;
    const away = (e: MouseEvent) => {
      if (ref.current && !ref.current.contains(e.target as Node))
        setOpen(false);
    };
    const esc = (e: KeyboardEvent) => {
      if (e.key === "Escape") setOpen(false);
    };
    document.addEventListener("mousedown", away);
    document.addEventListener("keydown", esc);
    return () => {
      document.removeEventListener("mousedown", away);
      document.removeEventListener("keydown", esc);
    };
  }, [open]);

  return (
    <span className="gitcfg-help" ref={ref}>
      <button
        type="button"
        className="gitcfg-help-btn"
        aria-label="What is not versioned by default"
        aria-expanded={open}
        onClick={() => setOpen(!open)}
      >
        ?
      </button>
      {open ? (
        <span className="gitcfg-help-pop">
          <strong>What is not versioned by default</strong>
          <p>
            The repository sits in the gateway&rsquo;s data directory, which
            holds a good deal more than configuration. Three kinds of thing are
            left out of it:
          </p>
          <ul>
            <li>
              <strong>Runtime state</strong> — the gateway&rsquo;s internal
              databases, logs, caches and temporary files. They change
              constantly, and some are being written while git reads them.
            </li>
            <li>
              <strong>Anything particular to one machine</strong> — its
              identity, keys and certificates, and the record of what is
              installed and licensed on it. Restoring those onto a different
              gateway would break it.
            </li>
            <li>
              {combined ? (
                <>
                  <strong>Per-gateway project properties</strong> — in the
                  Combined layout the projects are in this repository under{" "}
                  <code>projects/</code>, so they are versioned here and a rule
                  under <code>projects/</code> applies to them. Each
                  project&rsquo;s <code>global-props/data.bin</code> is left out
                  by an ordinary line: tick it to share it.
                </>
              ) : (
                <>
                  <strong>The project folders</strong> — each project has its
                  own repository, set up on the Projects tab.
                </>
              )}
            </li>
          </ul>
          <p>
            Everything else is yours to choose. Ticking a row starts versioning
            it; unticking one stops, and removes it from the repository without
            deleting it from disk.
          </p>
        </span>
      ) : null}
    </span>
  );
};

const ExcludedFiles = () => {
  const [pending, setPending] = React.useState<Pending>(new Map());
  const [source, setSource] = React.useState(false);
  const [draft, setDraft] = React.useState<string | null>(null);
  // config/ is opened for you: collapsed, the page hides the folder it exists for.
  const [open, setOpen] = React.useState<Set<string>>(new Set(["config"]));
  const [showExcluded, setShowExcluded] = React.useState(true);
  const [expandGen, setExpandGen] = React.useState(0);
  const [typed, setTyped] = React.useState("");
  const [query, setQuery] = React.useState("");
  // Read again every 10 s while an edit is open: a pull, a delivery or another user can change the
  // file underneath it (Pull is no longer in the header beside this tab, 4.12.0).
  const { data: ignore } = useGetIgnoreQuery(undefined, {
    pollingInterval: draft !== null ? 10000 : 0,
  });
  const { data: status } = useGetStatusQuery();
  // The text the draft started from: if the gateway's file moves on under an unsaved edit,
  // saving would overwrite that change with stale text.
  const [draftBase, setDraftBase] = React.useState<string | null>(null);
  const [confirmSwitch, setConfirmSwitch] = React.useState(false);
  const { data: root } = useGetTreeQuery(TREE_ROOT);
  const [save, { isLoading: saving }] = useSaveIgnoreMutation();
  const toasts = useToastNotifications();

  // Debounced: every keystroke would otherwise walk the data directory.
  React.useEffect(() => {
    const t = setTimeout(() => setQuery(typed.trim()), 300);
    return () => clearTimeout(t);
  }, [typed]);

  const setFolder = React.useCallback((path: string, isOpen: boolean) => {
    setOpen((prev) => {
      const next = new Set(prev);
      if (isOpen) next.add(path);
      else next.delete(path);
      return next;
    });
  }, []);

  const openMany = React.useCallback((paths: string[]) => {
    setOpen((prev) => {
      // Only a real change may set state here: this runs from an effect, and returning a new Set
      // every time would re-render for ever.
      if (paths.every((p) => prev.has(p))) return prev;
      const next = new Set(prev);
      paths.forEach((p) => next.add(p));
      return next;
    });
  }, []);

  const onToggle = React.useCallback((entry: TreeEntry, versioned: boolean) => {
    setPending((prev) => {
      const next = new Map(prev);
      // Ticking a row back to the state git is already in is not an edit — drop it, so Save
      // never sends a no-op and the button honestly reflects whether anything changed.
      const current =
        !entry.excluded &&
        !(entry.directory && entry.childState === "EXCLUDED");
      if (versioned === current) {
        next.delete(entry.path);
      } else {
        next.set(entry.path, versioned);
      }
      return next;
    });
  }, []);

  const exclude: string[] = [];
  const include: string[] = [];
  pending.forEach((versioned, path) =>
    (versioned ? include : exclude).push(path),
  );
  const dirty = source
    ? draft !== null && draft !== (ignore ? ignore.text : "")
    : pending.size > 0;

  const commit = () => {
    const body = source ? { text: draft || "" } : { exclude, include };
    save(body)
      .unwrap()
      .then((res) => {
        setPending(new Map());
        setDraft(null);
        setDraftBase(null);
        const n = res && res.untracked ? res.untracked : 0;
        toasts.notifySuccess(
          n > 0
            ? `Exclusions saved. ${n} file${
                n === 1 ? "" : "s"
              } removed from version control.`
            : "Exclusions saved.",
        );
      })
      .catch(errorToast(toasts, "Could not save exclusions"));
  };

  // Pending ticks and a raw draft are each only meaningful in their own view, so leaving one
  // drops it: the caller confirms first when there is something unsaved.
  const switchView = () => {
    setSource(!source);
    setDraft(null);
    setDraftBase(null);
    setPending(new Map());
  };

  const staleDraft =
    source &&
    draft !== null &&
    draftBase !== null &&
    !!ignore &&
    ignore.text !== draftBase;

  const folders = (root ? root.entries : []).filter((e) => e.directory);
  const searching = query.length >= MIN_QUERY;
  // Rows on screen in the tree: open folders add theirs.
  const [shown, setShown] = React.useState(0);

  const state: TreeState = {
    pending,
    onToggle,
    open,
    setFolder,
    openMany,
    showExcluded,
    expandGen,
  };

  return (
    <div>
      <div className="gitcfg-page-head">
        <div>
          <h3>
            Git ignore
            {!source ? <RowCount n={shown} noun="row" /> : null}
          </h3>
          {/* A div, not a <p>: the help popover contains paragraphs and a list, and a browser
              hoists those out of a <p>, which tears the layout apart. */}
          <div className="gitcfg-page-desc">
            Ticking a path versions it in the gateway repository; unticking it
            adds a line to <code>.gitignore</code>.
            <Help combined={status?.layout === "combined"} />
          </div>
        </div>
        <div className="gitcfg-actions">
          <Button
            colorClass="secondary"
            onClick={() => (dirty ? setConfirmSwitch(true) : switchView())}
          >
            {source ? "Tree" : "Edit .gitignore"}
          </Button>
          <Button
            colorClass="primary"
            disabled={!dirty || saving}
            onClick={commit}
          >
            {saving ? "Saving…" : "Save"}
          </Button>
        </div>
      </div>

      {source ? (
        ignore ? (
          <>
            {staleDraft ? (
              <p className="gitcfg-hint">
                The gateway&apos;s .gitignore changed since you started editing;
                saving replaces that change with your text.{" "}
                <Button
                  colorClass="secondary"
                  onClick={() => {
                    setDraft(null);
                    setDraftBase(null);
                  }}
                >
                  Discard my edit and reload
                </Button>
              </p>
            ) : null}
            <TextArea
              label="Raw .gitignore"
              className="gitcfg-ignore-source"
              rows={24}
              value={draft !== null ? draft : ignore.text}
              onChange={(e: React.ChangeEvent<HTMLTextAreaElement>) => {
                const text = e.target.value;
                if (draft === null) setDraftBase(ignore.text);
                // Back to the file's own text is no edit: follow the gateway again.
                if (text === ignore.text) {
                  setDraft(null);
                  setDraftBase(null);
                } else {
                  setDraft(text);
                }
              }}
            />
          </>
        ) : (
          <Loading isLoading={true} />
        )
      ) : (
        <Ctx.Provider value={state}>
          <div className="gitcfg-tree-bar">
            <TextInput
              label="Search"
              placeholder="Name of a file or folder"
              value={typed}
              onChange={(e: React.ChangeEvent<HTMLInputElement>) =>
                setTyped(e.target.value)
              }
            />
            <SelectInput
              label="Jump to"
              value=""
              values={folders.map((f) => ({ label: f.name, value: f.path }))}
              onChange={(e: unknown) => {
                const path = selectValue(e);
                if (!path) return;
                setTyped("");
                setQuery("");
                setOpen(new Set([path]));
              }}
            />
            <label className="gitcfg-check">
              <input
                type="checkbox"
                checked={showExcluded}
                onChange={(e) => setShowExcluded(e.target.checked)}
              />
              <span>Show excluded</span>
            </label>
            <div className="gitcfg-actions">
              <Button
                colorClass="secondary"
                disabled={searching}
                title={`Opens the versioned folders, ${EXPAND_DEPTH} levels deep`}
                onClick={() => setExpandGen((g) => g + 1)}
              >
                Expand
              </Button>
              <Button
                colorClass="secondary"
                disabled={searching}
                onClick={() => setOpen(new Set())}
              >
                Collapse
              </Button>
            </div>
          </div>
          <ScrollBox
            className="gitcfg-tree"
            rowSelector=".gitcfg-tree-row"
            onCount={setShown}
          >
            {searching ? (
              <SearchResults query={query} />
            ) : (
              <Children path={TREE_ROOT} depth={0} />
            )}
          </ScrollBox>
          <Legend />
        </Ctx.Provider>
      )}
      <Modal
        open={confirmSwitch}
        type="confirm"
        title="Discard unsaved changes"
        modalConfig={{
          confirmationText: source
            ? "The edit to the raw .gitignore is not saved. Switching to the tree discards it."
            : "The ticks you changed are not saved. Switching to the raw .gitignore discards them.",
          primaryText: "Discard",
          secondaryText: "Keep editing",
          warningGeneral: true,
        }}
        onClose={() => setConfirmSwitch(false)}
        onConfirm={() => {
          setConfirmSwitch(false);
          switchView();
        }}
      />
    </div>
  );
};

export default ExcludedFiles;

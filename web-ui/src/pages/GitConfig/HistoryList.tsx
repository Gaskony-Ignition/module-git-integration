import React, { useCallback, useEffect, useMemo, useState } from "react";
import {
  Button,
  DataGrid,
  Modal,
  Chip,
  useToastNotifications,
} from "../../webui";
import {
  Commit,
  useGetHistoryQuery,
  useLazyGetHistoryQuery,
  useRestoreMutation,
} from "./GitConfig.service";
import { errorToast } from "./errors";
import CommitResources from "./CommitResources";
import ScrollBox, { RowCount } from "./ScrollBox";

// DataGrid custom cell: short hash (monospace) plus local/remote pointer chips — shown only on
// the two tip commits the branch pointers reference (like git's `main` / `origin/main`), not on
// every row. `_local` / `_remote` are stamped onto the row in HistoryList.
const HashCell = ({ row, cell }: any) => {
  const ov = row && row.originalValue ? row.originalValue : {};
  return (
    <span className="gitcfg-mono">
      {cell.getValue()}
      {ov._local ? (
        <>
          {" "}
          <Chip alt>Local</Chip>
        </>
      ) : null}
      {ov._remote ? (
        <>
          {" "}
          <Chip colorClass="info">Remote</Chip>
        </>
      ) : null}
    </span>
  );
};

// One line, full name on hover: gateway authors ("Gateway (<system name>)") are long.
const AuthorCell = ({ cell }: any) => (
  <span className="gitcfg-cell-oneline" title={cell.getValue()}>
    {cell.getValue()}
  </span>
);

const COLUMNS = [
  { fieldName: "shortHash", header: "Commit", width: 220, cell: HashCell },
  { fieldName: "author", header: "Author", width: 160, cell: AuthorCell },
  { fieldName: "date", header: "Date", width: 160, sortable: true },
  { fieldName: "message", header: "Message" },
];

// DataGrid invokes rowExpand as rowExpand({ rowData: <originalRow> }); read the hash from there
// (with defensive fallbacks for other shapes).
const resolveHash = (props: any): string =>
  (props && props.rowData && props.rowData.hash) ||
  (props && props.originalValue && props.originalValue.hash) ||
  (props && props.hash) ||
  "";

// One request's worth. The polled first page is this many; "Load older commits" adds the same
// again, by skip.
const PAGE = 200;

const HistoryList = () => {
  // Commits now happen gateway-side (auto-commit), so poll to notice them. Subscribe to `data`
  // only: a poll returning identical content keeps the same reference (structural sharing) and
  // must not re-render — the hook's isFetching flips would otherwise re-render the grid every
  // cycle, and DataGrid resets its row model when callback props change identity (the flicker).
  const { data } = useGetHistoryQuery(
    { skip: 0, limit: PAGE },
    {
      pollingInterval: 15000,
      selectFromResult: ({ data: d }) => ({ data: d }),
    },
  );
  const [loadOlder, { isFetching: loadingOlder }] = useLazyGetHistoryQuery();
  // Pages beyond the polled first one, and whether the last of them was full.
  const [older, setOlder] = useState<Commit[]>([]);
  const [olderMore, setOlderMore] = useState(false);
  // A new commit shifts every offset, so older pages fetched before it would leave a gap.
  const head = data?.commits[0]?.hash;
  useEffect(() => {
    setOlder([]);
    setOlderMore(false);
  }, [head]);
  const hasMore = older.length > 0 ? olderMore : !!data?.hasMore;
  const [restore, { isLoading: restoring }] = useRestoreMutation();
  const toasts = useToastNotifications();
  // The grid filters nothing itself: it hands its search box to us as "?…&search=<text>".
  const [query, setQuery] = useState("");
  const search = (
    new URLSearchParams(query.replace(/^\?/, "")).get("search") ?? ""
  ).toLowerCase();
  const [confirm, setConfirm] = useState<{
    hash: string;
    shortHash: string;
  } | null>(null);

  // Stamp the two pointer commits (local tip / remote tip) so HashCell can badge just those.
  // Memoized on `data` so unrelated re-renders (opening the restore dialog) don't rebuild the
  // rows and reset the grid.
  const commits = useMemo(() => {
    if (!data) {
      return [];
    }
    return [...data.commits, ...older].map((c) => ({
      ...c,
      _local: !!data.localHead && c.hash === data.localHead,
      _remote: !!data.remoteHead && c.hash === data.remoteHead,
    }));
  }, [data, older]);

  const shown = useMemo(
    () =>
      search
        ? commits.filter((c) =>
            [c.shortHash, c.hash, c.author, c.date, c.message].some((v) =>
              String(v ?? "")
                .toLowerCase()
                .includes(search),
            ),
          )
        : commits,
    [commits, search],
  );

  const pagination = useMemo(
    () => ({
      matching: shown.length,
      total: shown.length,
      limit: Math.max(shown.length, 1),
      offset: 0,
    }),
    [shown],
  );

  // Stable identities so re-renders (restore dialog, real data changes) don't reset the grid.
  const showMore = useMemo(
    () => [
      {
        text: "Restore this version",
        onClick: (rowData: any) =>
          setConfirm({ hash: rowData.hash, shortHash: rowData.shortHash }),
      },
    ],
    [],
  );

  const rowExpand = useCallback(
    (props: any) => <CommitResources hash={resolveHash(props)} />,
    [],
  );

  const showOlder = () =>
    loadOlder({ skip: (data?.commits.length ?? 0) + older.length, limit: PAGE })
      .unwrap()
      .then((r) => {
        setOlder((o) => [...o, ...r.commits]);
        setOlderMore(r.hasMore);
      })
      .catch(errorToast(toasts, "Could not load older commits"));

  const doRestore = () => {
    if (!confirm) {
      return;
    }
    const hash = confirm.hash;
    setConfirm(null);
    restore({ hash }).unwrap().catch(errorToast(toasts, "Restore failed"));
  };

  return (
    <section>
      <div className="gitcfg-page-head">
        <div>
          <h3>
            History
            <RowCount n={commits.length} noun="commit" />
          </h3>
          <p>
            Config commits, newest first. Restore applies a commit without a
            restart.
          </p>
        </div>
      </div>
      {/* Loading older commits grows the list without limit, which pushed the whole page into a scroll. */}
      <ScrollBox className="gitcfg-grid-scroll">
        <DataGrid
          id="git-config-history"
          itemName="Commit"
          columnDefs={COLUMNS}
          data={shown}
          uniqueDataKey="hash"
          globalSearch
          denseRows
          // The grid's footer counts from paginationParams, not from data, and defaults it to
          // zero — so it read "0 of 0 items" beside a full list. One page holds every commit
          // loaded, so the footer carries no information and stays hidden.
          paginationParams={pagination}
          showPagination={false}
          setTableQueryParams={setQuery}
          rowExpand={rowExpand}
          showMore={showMore}
          noResultsText="No commits yet."
        />
      </ScrollBox>
      {hasMore ? (
        <div className="gitcfg-actions">
          <Button
            colorClass="secondary"
            disabled={loadingOlder}
            onClick={showOlder}
          >
            {loadingOlder ? "Loading…" : "Load older commits"}
          </Button>
        </div>
      ) : null}
      <Modal
        open={!!confirm}
        type="confirm"
        title="Restore configuration"
        modalConfig={{
          confirmationText: confirm
            ? `Restore the gateway configuration to ${confirm.shortHash}? This rewrites config on disk to exactly this version — any uncommitted config changes (including new, untracked files) are discarded — and applies it to the running gateway immediately, so live resources (database/device connections, etc.) may briefly drop. Inline encrypted secrets are tied to this gateway's encryption key.`
            : "",
          primaryText: restoring ? "Restoring…" : "Restore",
          secondaryText: "Cancel",
          warningGeneral: true,
          primaryDisabled: restoring,
        }}
        onClose={() => setConfirm(null)}
        onConfirm={doRestore}
      />
    </section>
  );
};

export default HistoryList;

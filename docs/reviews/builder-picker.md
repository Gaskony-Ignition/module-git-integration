# Builder report: the repository picker (GAS-487)

24/12/2026, branch `cloud/git-4.12`, from c6dac18. The re-review held on the repository picker on
the Changes and History tabs, which was missing while a graph loaded or after one failed.

## The change

`web-ui/src/pages/GitConfig/GraphView.tsx` (commit 20002b1): `RepoGraph`'s two early returns, the
loading spinner and the error / no-graph message, now render `{picker}` above what they showed.
Loaded and empty graphs already drew it (the tools row on Changes, the head row on History). Nothing
else changed; Prettier passes on `web-ui/src`.

## The test

`test/regression/web.js` (commit 208e235), "Changes and History › the repository picker is there
and switches repository while a graph loads and after one fails". For each of Changes and History,
on a freshly loaded page:

- **Loading:** a Playwright route holds every `branch-graph` read. The check needs the picker on
  screen with no graph drawn, picks the run's project in it, and needs the page to send a
  `branch-graph` request for that project and the picker to show it while still loading. The held
  reads are then released and the project's graph must draw with the picker on it.
- **Failed:** the route answers every `branch-graph` read with a 500 and an error text. The check
  needs that error on screen and the picker beside it; with the route removed it picks the project
  in the picker and the project's graph must draw.

The routes only hold or fail the graph read; the picker is clicked, and the outcome is the request
sent and the graph drawn. Inventory row added to docs/TESTING.md; `test/inventory-check.py`: 571
rows, 0 missing. CHANGELOG: a Fixed entry and a Tests entry.

## Break-check

The fix reverted (GraphView.tsx as at c6dac18) and built unsigned: the web phase gave 247 passed,
1 failed, the failure being this check only, with on both tabs `loadingPicker:false`,
`loadingAsked:false`, `errorShown:true`, `errorPicker:false` (the loading and error states drawn,
no picker in either). Restored to the fix: the check passes.

## The runs

All with `test/regression/docker.sh --only web --modl <unsigned build>`, each on its own throwaway
`inductiveautomation/ignition:8.3.10` gateway (gitreg-gateway image), removed afterwards.

| Run | Build | Result |
|---|---|---|
| 1 | fixed | 248 passed, 0 failed |
| break-check | fix reverted | 247 passed, 1 failed (the new check) |
| 2 | fixed | 248 passed, 0 failed |
| 3 | fixed | 248 passed, 0 failed |

Runs 2 and 3 back to back, after the break-check. `./gradlew test` (in the runner image, JDK 17):
BUILD SUCCESSFUL, 378 tests (gateway and Designer), 0 failures.

Sandbox notes: this session reaches the internet only through an egress proxy, so the three
`gitreg-*` images were built from the repo's own Dockerfiles with the proxy's CA and https package
mirrors added for the build (labelled with the same Dockerfile hash, so `docker.sh` used them as
they were), and the module was built in the runner image with `-Punsigned` and handed over with
`--modl`. No repo file was changed for that.

## Not done

The Designer phase: there is no Designer here. Nothing in the Designer changed; it runs on the
workstation later as planned.

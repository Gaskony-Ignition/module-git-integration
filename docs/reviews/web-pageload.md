# Web phase: the page that never loads

Applies to Git Integration 4.12.0: its web phase and failure capture (`test/regression/web.js`) are the
ones these runs used. The runs used the unsigned 4.11.1 build of `b0e0372` and one 4.12.0 build (below).
Cause not found: the fault does not occur on the Docker gateway `test/regression/docker.sh` starts, so
this records what the capture holds and what was ruled out, for the next run on a rig.

## The fault

In about one run in two of the web phase (233 checks) on the oci and win rigs, one check fails
because `open()` waits 60 s for `getByText(/^Git Integration \d/)` and the page's text is only
Ignition's "Browser Not Supported" block. It has hit "Configure versioning › Delete › Cancel keeps
versioning" (after "Layout › Restore history unticked", a layout switch that re-creates every
project's repository) and "Git ignore › Collapse shows only the top level" (after "Discard my edit
and reload", a config Pull). The gateway log shows only "Restarting gateway scripts" for every
project, which a project re-import or scan writes.

## What "Browser Not Supported" text means

`/app/<page>` is one static HTML page. Its body always holds `<div id="unsupported-browser">` with
that text; `index-page.css` hides it with `clip`, not `display: none` (`unsupported-browser.js`
adds `visible` only for Internet Explorer). A clipped element's text is still in `innerText`, so a
body whose text is only that block means `#gateway-root` is empty: the gateway app
(`System.import('@inductiveautomation/ignition-gateway-app')`) has not rendered, or rendered and
was unmounted. It is not a browser check failing. The module's page is never reached; nothing in
`web-ui/src` navigates or reloads the page.

## The capture

`failShot` writes `<n>.log` beside the screenshot and text in the run's `gitreg-web-fail-*` folder:
console messages, uncaught page errors, failed requests, requests still waiting for a reply (one
sent by an earlier document is marked), and every script, stylesheet, `/app/` and `/res/` response
and non-2xx reply since the main frame last started loading a document (a `history.pushState`
keeps it). For this fault it will show which of these
holds: a page error (the app unmounted), a failed or pending `/res/` script (the module graph never
finished), or a pending `/data/app/*` read (the app waiting on the gateway).

## Runs on the Docker gateway

14 full web runs on `inductiveautomation/ignition:8.3.10` (`docker.sh --modl`, the unsigned 4.11.1
build of `b0e0372`, with the capture), three at a time on a 4-core machine (load 4 to 8): five at
full speed, nine with the gateway held to one CPU (`docker update --cpus 1`), five of those also with
the browser's container held to half a CPU. 12 passed 233 of 233; the other two are below. The fault
occurred in none. The last eight ran with two test changes aimed at those two faults, which are not in
the suite (neither was shown to be their cause); they touch no page load. One web run of the 4.12.0 build
(`cloud/git-4.12-next`) passed 248 of 248. At the rigs' rate, no fault in 14 runs has a chance
below one in ten thousand: whatever triggers it is in the rigs' setup (their load, file system or
network), not in the suite's order of checks.

Three probes on a kept gateway, loading `/app/config-versioning` and waiting 20 s for the header,
found no miss: 15 loads straight after a synchronous project and config scan, 40 straight after
every project's `project.json` changed and a project scan was started without waiting for it (20 with
the gateway unlimited, 20 at half a CPU), and 12 loads 300 ms after a layout switch (Separate and
Combined in turn, with Archive and Restore history) was started.

## Other faults the runs showed

Two of the 14 runs failed on other checks, each once, neither reproduced:

- "Projects › Edit › Delivery refused by the policy is listed disabled and cannot be picked":
  `disabled=true shown "Off"→"Sync — pull"`. The forced click on the disabled Sync — replace option
  picked the option above it, and the project kept Sync — pull, which failed three later Graph and
  Git command checks ("An enabled delivery follows 'main'"). 30 forced clicks on a probe gateway,
  at once and after the option stopped moving, all left Off.
- "Header › Rename local master to main (offered when the automatic rename failed)":
  `button=false branch=main logged=false`. The branch was main again before the page could offer
  the button, and not by a click. A page poll of `/remote` between `branch -m main master` and the
  stale `main.lock` would do that; one `GET /remote` on a probe gateway with no remote configured
  left master as it was, so this is not shown.

## Next run on a rig

`test/regression/run.sh <rig-name> --only web` with this capture. The `.log` of the failed check
answers the three questions above; the gateway's `wrapper.log` at that minute and the rig's load
and memory (`docker stats`) are the rest.

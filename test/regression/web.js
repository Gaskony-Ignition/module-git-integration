// The `web` phase: the Versioning page (/app/config-versioning) driven in headless Chromium. Every
// check clicks the page itself — tabs, buttons, drawers, forms, confirm dialogs — and then looks for
// the result where it lands: the gateway's repositories (git in the container), the suite's git
// servers and their request log, files on disk, or the record a route returns afterwards. Routes are
// called only to set a check up or to read the outcome, never in place of the click.
// Run alone on a fresh gateway: run.sh --local --only web. WEB_BUNDLE=<gitConfig.js> serves that
// bundle in place of the installed one (how each check was shown to fail against a broken page).
const fs = require('fs');
const path = require('path');
const { spawnSync } = require('child_process');

module.exports = (h) => {
  const { E, GW, SRV, BR, D, DATA, srv, fromSrv, CODE, VIEW, api, plat, ok, check: hcheck, pass, until, sleep, rsh, cgit, dexec,
    plainSession, remoteCommit, bareRev, logLines, events, project, topCommit, q, commitFiles, remoteFiles, viewText, parentsOf } = h;
  // A failed check leaves a screenshot and the page's text behind, outside the state folder the run
  // removes, for the cause of a miss the detail only shows the effect of.
  const FAILS = path.join(process.env.TMPDIR || '/tmp', `gitreg-web-fail-${Date.now().toString(36)}`);
  let fails = 0;
  async function failShot(name) {
    if (!pg) return;
    fs.mkdirSync(FAILS, { recursive: true });
    const base = path.join(FAILS, String(++fails).padStart(2, '0'));
    await pg.screenshot({ path: `${base}.png` }).catch(() => {});
    // What a role query sees, which a screenshot does not: hidden subtrees, open dialogs, the tabs.
    const a11y = await pg.evaluate(() => ({
      ariaHidden: [...document.querySelectorAll('[aria-hidden="true"], [inert]')].filter((e) => e.querySelector('[role="tab"]')).map((e) => e.outerHTML.slice(0, 120)),
      dialogs: [...document.querySelectorAll('[role="dialog"], [role="presentation"], [aria-modal="true"]')].map((e) => e.outerHTML.slice(0, 120)),
      tabs: [...document.querySelectorAll('[role="tab"]')].map((e) => e.textContent),
      url: location.href,
    })).catch((e) => e.message);
    fs.writeFileSync(`${base}.txt`, `${name}\n\n${JSON.stringify(a11y)}\n\n${await pg.locator('body').innerText().catch((e) => e.message)}`);
    // What the browser saw since the check's last page load: console messages, page errors, failed
    // requests and those still waiting for a reply (the cause of a page that never rendered).
    const now = Date.now();
    // A request an earlier document sent and the browser never reported ended is listed apart.
    const pending = [...netlog.pending.values()].map((r) => `${now - r.t} ms  ${r.method} ${r.url}${r.t < netlog.since ? '  (an earlier document)' : ''}`);
    fs.writeFileSync(`${base}.log`, [
      `# ${name}`, `# since the last document load, ${new Date(netlog.since).toISOString()}`,
      '', '## console', ...netlog.console, '', '## page errors', ...netlog.errors,
      '', '## failed requests', ...netlog.failed, '', '## pending requests', ...pending,
      '', '## responses', ...netlog.responses, ''].join('\n'));
  }
  // The browser's own record of the page since its last document load, for failShot (netlog.js).
  const netlog = require('./netlog')();
  // The README's and docs' pictures (test/regression/shots.sh): with SHOTS naming a folder, the page
  // as it is at that moment of a check, at 1366 wide and `height` high (the viewport goes back to
  // what it was), into SHOTS/<file>. Off without SHOTS; never fails a check.
  async function shot(file, { height = 900, full = false } = {}) {
    if (!E.SHOTS || !pg) return;
    const was = pg.viewportSize();
    try {
      fs.mkdirSync(E.SHOTS, { recursive: true });
      if (!was || was.height !== height) await pg.setViewportSize({ width: 1366, height });
      await sleep(1200);
      // A success toast from the check's own click is not part of the picture: up to 8 s for it to go.
      await until(async () => ((await pg.getByText(/^Success/).count()) === 0 ? true : null), 8000, 400).catch(() => {});
      await pg.screenshot({ path: path.join(E.SHOTS, file), fullPage: full, animations: 'disabled' });
      console.log(`shot ${file}`);
    } catch (e) {
      console.log(`shot ${file} failed: ${e.message.split('\n')[0]}`);
    } finally {
      if (was && was.height !== height) await pg.setViewportSize(was).catch(() => {});
    }
  }
  const check = (name, fn) => hcheck(name, async () => {
    let r;
    try {
      r = await fn();
    } catch (e) {
      await failShot(name);
      throw e;
    }
    if (!(r === true || (r && r.pass))) await failShot(name);
    return r;
  });
  const PORT = +E.GIT_PORT;
  const WRITER = `${BR} — writer`;
  let pg;
  const id = {};
  // Copies of the fixtures under this run's own names, so the phase runs again on a used gateway.
  const RUN = Date.now().toString(36).slice(-5);
  const PA = `WebA_${RUN}`;
  const PB = `WebB_${RUN}`;
  const PADD = `WebAdd_${RUN}`;

  // Where open() goes: the gateway under test, or the same one as onPlain's browser names it.
  let base = GW;
  // ── page helpers ─────────────────────────────────────────────────────────────────────────────
  async function open(tabName, ctx = h.ctx()) {
    if (!pg || pg.isClosed()) {
      pg = await ctx.newPage();
      netlog.watch(pg);
      await pg.setViewportSize({ width: 1366, height: 640 });
      if (E.WEB_BUNDLE) {
        await pg.route('**/res/git-config/gitConfig.js', (r) =>
          r.fulfill({ path: E.WEB_BUNDLE, contentType: 'application/javascript' }));
      }
    }
    await pg.goto(base + '/app/config-versioning', { waitUntil: 'domcontentloaded', timeout: 60000 });
    await pg.getByText(/^Git Integration \d/).first().waitFor({ timeout: 60000 });
    if (tabName) await tab(tabName);
    return pg;
  }
  // Runs fn with the page open on plain HTTP in a browser of its own (plainSession), where a browser
  // gives a page no navigator.clipboard, then goes back to the suite's page.
  async function onPlain(fn) {
    const was = pg;
    const plain = await plainSession();
    try {
      base = plain.gw;
      pg = null;
      await open(null, plain.ctx);
      if (await pg.evaluate(() => isSecureContext || !!navigator.clipboard)) throw new Error(`${base} is a secure context: this check needs one that is not`);
      return await fn();
    } catch (e) {
      e.message = `${e.message} (toasts: ${await toastText()})`;
      throw e;
    } finally {
      base = GW;
      pg = was;
      await plain.close();
    }
  }
  // What the browser's own paste puts in a text box: the clipboard, without the page API that reads it.
  async function pasted() {
    await open('History');
    const box = pg.getByLabel('Search commits', { exact: true });
    await box.fill('');
    await box.press('Control+V');
    return box.inputValue();
  }
  // A top tab, or 'Settings › Remote' for one of Settings' own tabs.
  const SETTINGS_TABS = ['Remote', 'Credentials', 'Policy', 'Runner', 'Git ignore'];
  const tab = async (name) => {
    // A Settings tab named alone (as the Policy, Remote and Runner loops do) is under Settings.
    const path = SETTINGS_TABS.includes(name) ? `Settings › ${name}` : name;
    for (const part of path.split(' › ')) await pg.getByRole('tab', { name: part, exact: true }).first().click();
  };
  const button = (name, scope = pg) => scope.getByRole('button', { name, exact: true });
  const modal = () => pg.locator('[data-component="web-ui.modal"]');
  async function confirm(text) {
    await modal().getByRole('button', { name: text, exact: true }).click();
  }
  const drawer = () => pg.locator('.MuiDrawer-paper').last();
  // A platform menu's item (the History row menu, the Resource definitions menu): plain <li>s.
  const menuItem = (text) => pg.locator('[data-component="web-ui.menu"] li').filter({ hasText: text }).first();
  async function drawerSave() {
    await button('Save', drawer()).click();
  }
  // A platform SelectInput: its combobox carries the field's name.
  async function choose(scope, label, option) {
    await scope.getByRole('combobox', { name: label, exact: true }).click();
    await pg.getByRole('option', { name: option, exact: true }).first().click();
  }
  // A list moves as it opens, and a forced click does not wait for that: it landed on the option beside.
  async function still(loc) {
    let last = '';
    const at = await until(async () => {
      const b = JSON.stringify(await loc.boundingBox());
      const same = b === last;
      last = b;
      return same || null;
    }, 5000, 150);
    if (!at) throw new Error('the option never stopped moving');
  }
  // The text of any error toast on screen, for a failing check's detail.
  const toastText = async () => (await pg.locator('body').innerText().catch(() => ''))
    .split('\n').filter((l) => /failed|Could not|refused|error/i.test(l)).slice(0, 3).join(' / ');
  const tabSelected = async (name) =>
    (await pg.getByRole('tab', { name, exact: true }).first().getAttribute('aria-selected')) === 'true';
  // A row (<tr>) of one of the page's tables, by text in it.
  const row = (text) => pg.locator('tr').filter({ hasText: text }).first();
  // Cancel on a confirm dialog or a drawer, then time for anything it wrongly sent to land.
  async function cancelModal(text = 'Cancel') {
    await button(text, modal()).click();
    await sleep(4000);
  }
  async function cancelDrawer() {
    await button('Cancel', drawer()).click();
    await sleep(4000);
  }
  // The page's GET reads of one route, answered from the last real reply once frozen. The gateway
  // renames a lone master itself on any read of /remote or /projects, so once the stale lock that
  // made that fail is gone, only the click may reach it.
  async function freezeReads(glob) {
    let last = null;
    let frozen = false;
    const handler = async (r) => {
      if (r.request().method() !== 'GET') return r.continue();
      if (frozen && last) return r.fulfill(last);
      const resp = await r.fetch();
      last = { status: resp.status(), headers: resp.headers(), body: await resp.body() };
      return r.fulfill(last);
    };
    await pg.route(glob, handler);
    return { freeze: () => { frozen = true; }, release: () => pg.unroute(glob, handler).catch(() => {}) };
  }
  // The Graph tab on one repository (the picker's label: 'Gateway repository' or a project's
  // name), once the commit at tip is drawn.
  async function graph(repoName, tip) {
    await open('History');
    if (repoName) await choose(pg, 'Repository', repoName);
    await pg.locator(`.gitcfg-graph-rows li${tip ? `[data-sha="${tip}"]` : ''}`).first().waitFor({ timeout: 30000 });
  }
  // The Graph tab's Fetch / Pull / Push toolbar, and the ↑↓ it shows.
  const toolbar = () => pg.getByRole('toolbar', { name: 'Remote' });
  const aheadBehind = () => toolbar().locator('.gitcfg-graph-ab').innerText().catch(() => '');
  // A sidebar row: kind local, remote, tag or stash, by its ref name.
  const side = (kind, name) => pg.locator(`.gitcfg-side li[data-ref="${kind}:${name}"]`);
  const sideNames = (kind) => pg.locator(`.gitcfg-side li[data-ref^="${kind}:"]`)
    .evaluateAll((els, k) => els.map((e) => e.dataset.ref.slice(k.length + 1)), kind);
  // A commit row of the graph, and the ref labels drawn on it.
  const commitRow = (sha) => pg.locator(`.gitcfg-graph-rows li[data-sha="${sha}"]`);
  const rowLabels = (sha) => commitRow(sha).locator('.gitcfg-ref').allInnerTexts();
  const ctxMenu = () => pg.locator('ul.gitcfg-ctxmenu[role="menu"]');
  // Right-click a commit row's subject and pick an item from the menu that opens there.
  async function rowMenu(sha, item) {
    await commitRow(sha).locator('.gitcfg-graph-subject').click({ button: 'right' });
    await ctxMenu().getByRole('menuitem', { name: item, exact: true }).click();
  }
  // The create dialog: the name typed, a message or the checkout tick, then its primary button.
  async function fillCreate(name, { message, checkout, submit } = {}) {
    const m = modal();
    await m.getByLabel(/^(Branch|Tag) name$/).fill(name);
    if (message) await m.getByLabel('Message (optional)').fill(message);
    if (checkout) await m.getByLabel('Switch to it after creating').check();
    if (submit) await button(submit, m).click();
  }
  // A ref in a repository: the commit it names, peeled; '' when there is none.
  const refAt = (rel, ref) => rsh(`docker exec -u 2003 ${E.CONTAINER} git -c safe.directory='*' -C ${DATA}/${rel} rev-parse -q --verify '${ref}^{commit}' || true`);
  const refType = (rel, ref) => rsh(`docker exec -u 2003 ${E.CONTAINER} git -c safe.directory='*' -C ${DATA}/${rel} cat-file -t '${ref}' 2>/dev/null || true`);
  // Double-clicks a sidebar branch: the name, not the row's Delete button.
  const dbl = (kind, name) => side(kind, name).locator('.gitcfg-side-name').dblclick();
  // Searches the graph and answers the SHAs it shows as matching, once the count is in.
  async function search(field, text) {
    await choose(pg, 'Search in', field);
    await pg.getByLabel('Search commits', { exact: true }).fill(text);
    const status = pg.locator('.gitcfg-graph-search [role="status"]');
    await until(async () => /shown commits match/.test(await status.innerText().catch(() => '')), 20000, 300);
    const lit = await pg.locator('.gitcfg-graph-rows li.is-match').evaluateAll((els) => els.map((e) => e.dataset.sha));
    const dim = await pg.locator('.gitcfg-graph-rows li.is-nomatch').count();
    const all = await pg.locator('.gitcfg-graph-rows li').count();
    return { lit, dimmedRest: lit.length + dim === all };
  }
  // As the gateway's own user, so the gateway can later change or delete what it writes.
  const asGw = (cmd) => rsh(`docker exec -u 2003 ${E.CONTAINER} sh -c ${JSON.stringify(cmd)}`);
  // The same, through a quoted heredoc: asGw's double quotes let the rig's shell expand every $, so
  // a script that needs its own variables or $? runs here.
  const inGw = (script) => rsh(`docker exec -i -u 2003 ${E.CONTAINER} sh -s <<'GWEOF'\n${script}\nGWEOF`);
  // ── 12-week activity chart and Ctrl K palette; both layouts use these ──
  // The chart's bars as commits a day (index 0 is today), read from their titles.
  async function chartDays() {
    const titles = await pg.locator('.gitcfg-activity rect title').allTextContents();
    const days = new Array(84).fill(0);
    const bad = titles.filter((x) => !/^(Today|1 day ago|\d+ days ago) · \d+ commits?$/.test(x));
    for (const x of titles) {
      const m = /^(?:(Today)|(\d+) days? ago) · (\d+)/.exec(x);
      if (m) days[m[1] ? 0 : Number(m[2])] = Number(m[3]);
    }
    const label = await pg.locator('.gitcfg-activity > .gitcfg-hint').innerText().catch(() => '');
    return { days, bars: titles.length, bad, label };
  }
  // git's own count, by 24 hours before now: commits on every branch, remote branch and tag,
  // touching path when one is given.
  function gitDays(rel, path = '') {
    const out = inGw(`cd ${DATA}/${rel} && date +%s && git -c safe.directory='*' log --branches --remotes --tags --format=%ct${path ? ` -- ${path}` : ''}`).split('\n');
    const now = Number(out[0]);
    const days = new Array(84).fill(0);
    for (const ct of out.slice(1).filter(Boolean)) {
      const age = Math.floor((now - Number(ct)) / 86400);
      if (age >= 0 && age < 84) days[age] += 1;
    }
    return days;
  }
  // Commits on a new branch from start, never checked out, each an hour into the day it is dated:
  // [daysAgo, file or ''] pairs, a file written with a temporary index so nothing on disk moves.
  function backdated(rel, branch, start, commits) {
    const steps = commits.map(([d, f]) => (f
      ? `b=$(echo ${d} | g hash-object -w --stdin) && tree=$(export GIT_INDEX_FILE=$i; rm -f $i; g read-tree "$p" && g update-index --add --cacheinfo "100644,$b,${f}" && g write-tree)`
      : 'tree=$(g rev-parse "$p^{tree}")')
      + ` && t=$((now - ${d} * 86400 - 3600)) && p=$(export GIT_AUTHOR_DATE="@$t +0000" GIT_COMMITTER_DATE="@$t +0000"; g commit-tree "$tree" -p "$p" -m "act ${d}")`);
    inGw(`set -e
cd ${DATA}/${rel}
g() { git -c safe.directory='*' "$@"; }
export GIT_AUTHOR_NAME=eq GIT_AUTHOR_EMAIL=eq@example.com GIT_COMMITTER_NAME=eq GIT_COMMITTER_EMAIL=eq@example.com
now=$(date +%s); i=/tmp/eq-idx-$$; p=$(g rev-parse ${start})
${steps.join('\n')}
rm -f "$i"
g update-ref refs/heads/${branch} "$p"`);
  }
  const total = (days) => days.reduce((a, b) => a + b, 0);
  const weeksLabel = (n) => `12 weeks · ${n} commit${n === 1 ? '' : 's'}`;
  const palette = () => pg.getByRole('dialog', { name: 'Actions' });
  const options = () => palette().getByRole('option');
  // Ctrl K on the page, then the text typed into the palette's find box.
  async function paletteFind(text) {
    await pg.keyboard.press('Control+K');
    await palette().waitFor({ timeout: 5000 });
    await palette().getByRole('combobox', { name: 'Find an action' }).fill(text);
  }
  // Ctrl K, text typed, then a click on the option labelled label (a RegExp for a label carrying a
  // count); when it is missing or off, the labels listed and its reason instead.
  async function paletteChoose(text, label) {
    await paletteFind(text);
    const labels = await options().evaluateAll((els) => els.map((e) => e.firstElementChild.textContent));
    const i = labels.findIndex((l) => (label instanceof RegExp ? label.test(l) : l === label));
    if (i < 0 || (await options().nth(i).getAttribute('aria-disabled')) === 'true') {
      const why = i < 0 ? '' : await options().nth(i).locator('span').nth(1).innerText();
      await pg.keyboard.press('Escape');
      return { chose: false, listed: labels, why };
    }
    await options().nth(i).click();
    return { chose: true };
  }
  // File flow: a resource's rows (its name, then its versions), as "uncommitted local remote | next
  // step"; the step and its command are on two lines, read as "Push · git push".
  const flowRow = (path) => pg.locator(`.gitcfg-flow-table tbody[data-path="${path}"]`);
  async function flowOf(path) {
    const r = flowRow(path);
    if (!(await r.count())) return null;
    const cell = async (c) => (await r.locator(`td[data-col="${c}"]`).innerText()).trim().replace(/\s*\n\s*/g, ' · ');
    return `${await cell('uncommitted')} ${await cell('local')} ${await cell('remote')} | ${await cell('next')}`;
  }
  // The commit panel, when a picked commit's detail has the column.
  async function showPanel() {
    const back = pg.getByRole('button', { name: /uncommitted — Commit…$/ });
    if (await back.count()) await back.click();
  }
  // Page scroll or a scroll bar on anything but the panes allowed one, at the size given.
  async function scrolls(width, height) {
    await pg.setViewportSize({ width, height });
    await sleep(800);
    const r = await pg.evaluate(() => {
      const scrolling = (el) => {
        const cs = getComputedStyle(el);
        return (/(auto|scroll)/.test(cs.overflowY) && el.scrollHeight > el.clientHeight + 1)
          || (/(auto|scroll)/.test(cs.overflowX) && el.scrollWidth > el.clientWidth + 1);
      };
      const root = document.querySelector('.gitcfg');
      const page = [];
      const se = document.scrollingElement;
      if (se.scrollHeight > se.clientHeight + 1 || se.scrollWidth > se.clientWidth + 1) page.push('document');
      for (let el = root && root.parentElement; el && el !== document.documentElement; el = el.parentElement) {
        if (el !== document.body && scrolling(el)) page.push(el.tagName + '.' + el.className);
      }
      const panes = ['gitcfg-side', 'gitcfg-graph-pane', 'gitcfg-commit-detail', 'gitcfg-commit-scroll', 'gitcfg-conflicts-files', 'gitcfg-conflict-pane', 'gitcfg-conflict-text'];
      const stray = [...root.querySelectorAll('*')].filter((el) => scrolling(el)
        && !panes.some((c) => el.classList.contains(c))).map((el) => el.tagName + '.' + el.className);
      return { page, stray };
    });
    await pg.setViewportSize({ width: 1366, height: 640 });
    return r;
  }
  // One side of the diff open in scope, its lines joined (Split; the blank side of a pair left out).
  async function diffSide(scope, side) {
    const d = scope.locator('.gitcfg-diff').first();
    await d.locator('.gitcfg-diff-rows').waitFor({ timeout: 15000 });
    if ((await d.getAttribute('data-mode')) !== 'split') await button('Split', d).click();
    return (await d.locator(`.gitcfg-diff-text.${side}[data-line]`).allInnerTexts()).join('\n');
  }
  // A commit's detail on the Graph tab of a project, with one of its resources' diff open.
  async function openDiff(sha, resource) {
    await graph(PA, sha);
    await pg.locator(`.gitcfg-graph-rows li[data-sha="${sha}"] .gitcfg-graph-subject`).click();
    const d = pg.locator('.gitcfg-commit-detail');
    await button(resource, d).click();
    await d.locator('.gitcfg-diff-rows').waitFor({ timeout: 15000 });
    return d;
  }
  // Each drawn diff row as text: Split 'oldNo|old text|newNo|new text', a removed text marked -
  // and an added one +; Inline 'oldNo|newNo|sign|text|kind'.
  const diffRows = (d) => d.locator('.gitcfg-diff-rows .gitcfg-diff-row').evaluateAll((rows) => rows.map((r) => {
    const c = [...r.children];
    const mark = (e) => e.textContent + (e.classList.contains('is-del') ? '-' : e.classList.contains('is-add') ? '+' : '');
    return r.dataset.kind ? c.map((e) => e.textContent).join('|') + '|' + r.dataset.kind
      : [c[0].textContent, mark(c[1]), c[2].textContent, mark(c[3])].join('|');
  }));
  // Local branches other than keep, deleted: master is renamed only when it is the only one.
  function onlyBranch(rel, keep) {
    for (const b of cgit(rel, "for-each-ref --format='%(refname:short)' refs/heads").split('\n')) {
      if (b && b !== keep) cgit(rel, `branch -D ${b}`);
    }
  }
  const renamedByClick = (e, proj) => e.message === 'Renamed local master to main' && e.user !== 'gateway'
    && (e.project || '') === proj;

  // The Graph tab's commit panel, one of its rows by path, and its tick.
  const panel = () => pg.locator('.gitcfg-commit-panel');
  const panelRow = (path) => panel().locator(`li[data-path="${path}"]`);
  // The Graph tab's Conflicts panel (a merge open), one of its rows by resource, and the open conflict.
  const conflicts = () => pg.locator('.gitcfg-commit-panel[aria-label="Conflicts"]');
  const conflictRow = (path) => conflicts().locator(`li[data-path="${path}"]`);
  const cview = () => pg.locator('.gitcfg-conflict-view');
  // Pull on the toolbar, refused into the Conflicts state with the files; then Resolve conflicts…,
  // confirmed, until the Conflicts panel lists them.
  async function pullToResolve(pullButton) {
    await pullButton.click();
    // A Conflicts state (4.12.0), not a passing refusal: its heading, the resources and the gateway's words.
    const state = pg.getByRole('alert', { name: 'Pull stopped on conflicts' });
    // One line (4.12.0); which resources and the gateway's words open under it, over the page.
    const which = state.getByRole('button', { name: 'Which, and what to do', exact: true });
    await which.waitFor({ timeout: 30000 }).then(() => which.click(), () => {});
    const said = await until(async () => {
      const t = await state.innerText().catch(() => '');
      return /^Conflicts: Pull stopped/.test(t) && /Not pulled: the merge conflicts/.test(t) ? t : null;
    }, 30000, 500);
    if (!said) return { said: null, listed: false };
    // While the state shows: no page scroll at 1366x640, and its file list in a box of its own that
    // scrolls, so a pull conflicting on many resources does not push the page down.
    const stateFit = await scrolls(1366, 640);
    const box = await state.locator('ul.gitcfg-conflicts-files').evaluate((e) => {
      const cs = getComputedStyle(e);
      return { max: parseFloat(cs.maxHeight) || null, overflow: cs.overflowY };
    }).catch((e) => ({ error: e.message.split('\n')[0] }));
    const stateOk = !stateFit.page.length && !stateFit.stray.length && box.max !== null && box.max <= 96 && /auto|scroll/.test(box.overflow || '');
    await button('Resolve conflicts…', state).click();
    await confirm('Resolve conflicts');
    const listed = await conflicts().waitFor({ timeout: 30000 }).then(() => true, () => false);
    return { said, listed, stateOk, stateFit: { ...stateFit, box } };
  }
  async function openConflict(path) {
    await conflictRow(path).getByRole('button').click();
    await cview().waitFor({ timeout: 15000 });
  }
  // A resource opened, one of its buttons clicked, until it leaves the list.
  async function takeSide(path, name) {
    await openConflict(path);
    await button(name, cview()).click();
    return !!(await until(async () => (await conflictRow(path).count()) === 0, 20000, 500));
  }
  // A commit in a repository: its parent, its files and 'author|subject'.
  const parentOf = (rel, ref) => cgit(rel, `rev-parse ${ref}~1`);
  const filesOf = (rel, ref) => cgit(rel, `show --name-only --format= ${ref}`).split('\n').filter(Boolean).sort().join(',');
  const metaOf = (rel, ref) => cgit(rel, `log -1 --format='%an|%s' ${ref}`);
  // HEAD once it has moved off from, and the graph has drawn it. HEAD is read again each time: a revert
  // is committed and then amended to its author, and a read between the two is of a commit soon replaced.
  async function movedOff(rel, from) {
    let h = await until(async () => { const x = head(rel); return x !== from ? x : null; }, 30000, 500);
    const drawn = h ? await until(async () => { h = head(rel); return (await commitRow(h).count()) > 0; }, 20000, 500) : false;
    return { h, drawn: !!drawn };
  }
  // ── state helpers (routes and git, for set-up and for reading outcomes) ───────────────────────
  const status = async () => (await api('GET', '/status')).json;
  const remote = async () => (await api('GET', '/remote')).json;
  const creds = async () => (await api('GET', '/credentials')).json.credentials || [];
  const head = (rel = '.') => cgit(rel, 'rev-parse HEAD');
  const branchOf = (rel = '.') => cgit(rel, 'rev-parse --abbrev-ref HEAD');
  // The Reset dialog for a commit of the repository at rel, at a mode, once its preview for that mode is drawn.
  const advancedReset = () => button('Advanced: keep the changes (Soft, Mixed)', modal()).click();
  // Every tab and Settings' and Help's own tabs at 1366×640, each opened by its tab: those whose
  // content pane (the gateway's main section) scrolls, with what scrolls. Run in each state a new
  // user meets (not initialised, initialised with the set-up line, set up). A click scrolls its
  // target into view, so the checks that click Commit or Initialize pass on a page that scrolls;
  // only this measures it (4.12.0 review, GAS-487).
  const SWEEP = ['Changes', 'History', 'Projects', 'Settings › Remote', 'Settings › Credentials', 'Settings › Policy',
    'Settings › Runner', 'Settings › Git ignore', 'Logs', 'Help › Practice', 'Help › Five everyday jobs'];
  async function sweep() {
    const scrolled = {};
    await open();
    for (const t of SWEEP) {
      const [top, sub] = t.split(' › ');
      await pg.getByRole('tab', { name: top, exact: true }).first().click();
      if (sub) await pg.getByRole('tab', { name: sub, exact: true }).first().click();
      await sleep(1500);
      const r = await scrolls(1366, 640);
      if (r.page.length) scrolled[t] = r.page.join(' ');
    }
    return scrolled;
  }
  // A control on screen at 1366×640 and not under anything: inside the window and inside every box
  // that clips it (a scrolling pane), and the point at its middle is the control or, for a disabled
  // one (which takes no pointer events), a box holding it, never something laid over it (the trial
  // banner, a pop-up).
  const onScreen = (loc) => loc.first().evaluate((el) => {
    const r = el.getBoundingClientRect();
    let clipped = '';
    for (let a = el.parentElement; a && a !== document.documentElement; a = a.parentElement) {
      const cs = getComputedStyle(a);
      if (/(auto|scroll|hidden|clip)/.test(cs.overflowY + cs.overflowX)) {
        const b = a.getBoundingClientRect();
        if (r.top < b.top - 1 || r.bottom > b.bottom + 1) { clipped = a.tagName + '.' + a.className; break; }
      }
    }
    const hit = document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2);
    const mine = !!hit && (hit === el || el.contains(hit) || hit.contains(el));
    return { top: Math.round(r.top), bottom: Math.round(r.bottom), clipped, over: mine || !hit ? '' : hit.tagName + '.' + hit.className,
      shown: r.top >= 0 && r.bottom <= innerHeight && !clipped && mine };
  }).catch((e) => ({ shown: false, error: e.message.split('\n')[0] }));
  // Uncommitted files in the gateway repository, kept from the auto-commit by its hold; gone again with clear().
  async function uncommittedFiles(n) {
    await api('POST', '/commit-hold', { repo: 'config' });
    const files = Array.from({ length: n }, (_, i) => `config/zz-web-fit-${RUN}-${i + 1}.txt`);
    const abs = files.map((f) => `${DATA}/${f}`);
    dexec(`${abs.map((f) => `echo fit > ${f}`).join(' && ')} && chown 2003:2003 ${abs.join(' ')}`);
    return { files, clear: () => dexec(`rm -f ${abs.join(' ')}`) };
  }
  // On Changes at 1366×640, with those files listed: the commit panel's Commit on screen, and the page not scrolling.
  async function commitFits(files) {
    await open('Changes');
    await panel().locator(`li[data-path="${files[0]}"]`).waitFor({ timeout: 30000 }).catch(() => {});
    const listed = await panel().locator('li[data-path]').count();
    const commit = await onScreen(panel().getByRole('button', { name: /^Commit/ }));
    const page = (await scrolls(1366, 640)).page;
    return { listed, commit, page };
  }
  // The Set up versioning card: its steps by title, which are ticked and which is next.
  const setupCard = () => pg.getByRole('region', { name: 'Set up versioning' });
  let stepsBeforePush = null;
  const setupSteps = async (scope = pg) => scope.getByRole('region', { name: 'Set up versioning' }).locator('li')
    .evaluateAll((els) => els.map((e) => `${e.querySelector('strong').textContent}:${e.classList.contains('is-done') ? 'done' : e.getAttribute('aria-current') === 'step' ? 'next' : 'todo'}`).join(', '));
  async function resetDialogIn(rel, sha, mode, wait = /commit\(s\) leave/) {
    await rowMenu(sha, `Reset ${branchOf(rel)} to here…`);
    await modal().waitFor({ timeout: 10000 });
    // Hard is the default and the only mode shown; Soft and Mixed are behind Advanced (4.12.0).
    if (mode && mode !== 'Hard') await advancedReset();
    if (mode && mode !== 'Hard') await modal().getByRole('radio', { name: mode, exact: true }).check();
    await until(async () => wait.test(await modal().innerText().catch(() => '')), 20000, 300);
    return modal().innerText();
  }
  const onDisk = (rel) => dexec(`test -e ${DATA}/${rel} && echo yes || echo no`) === 'yes';
  // The git command an action shows: in a dialog or panel (scope), and the Graph tab's last-action
  // line, once it shows want (it follows the gateway's reply).
  const cmdIn = (scope) => scope.locator('.gitcfg-gitcmd:not([aria-label="Last action as a git command"]) .gitcfg-gitcmd-text');
  const shownIn = async (scope) => (await cmdIn(scope).first().innerText({ timeout: 15000 })).trim();
  const lastLine = () => pg.getByRole('group', { name: 'Last action as a git command' }).locator('.gitcfg-gitcmd-text');
  // The one-row line joins a command's lines with &&.
  const lastShows = (want) => until(async () => (await lastLine().innerText().catch(() => '')).trim()
    === want.split('\n').join(' && '), 20000, 300);
  // The remote branch Pull, Push, Match and Join use, read from git: the checked-out branch's
  // upstream; with none, the gateway repository's configured branch on origin (a project's own name).
  async function upstreamOf(rel = '.') {
    const up = cgit(rel, `for-each-ref --format='%(upstream:short)' refs/heads/${branchOf(rel)}`);
    if (up) return { remote: up.slice(0, up.indexOf('/')), branch: up.slice(up.indexOf('/') + 1) };
    return { remote: 'origin', branch: rel === '.' ? (await remote()).branch : branchOf(rel) };
  }
  // Pull as git: fast-forward only when the policy says so or, on the gateway repository, when the
  // host keeps auto-commits off the branch.
  async function pullText(rel = '.') {
    const u = await upstreamOf(rel);
    const ff = (await status()).policy.pullFastForwardOnly || (rel === '.' && (await remote()).autoCommitHeld);
    return `git fetch ${u.remote} ${u.branch}\ngit merge ${ff ? '--ff-only ' : ''}${u.remote}/${u.branch}`;
  }
  // The files of a resource in conflict, from git, in the order the page holds them (sorted), and
  // a side taken as git does it: that side's copy, then add; Save merged only adds.
  const unmergedIn = (rel, dir) => cgit(rel, `diff --name-only --diff-filter=U -- ${dir}`).split('\n').filter(Boolean).sort();
  const takeText = (paths, side) => (side === 'merged' ? '' : `git checkout --${side} -- ${paths.join(' ')}\n`)
    + `git add -- ${paths.join(' ')}`;
  // true when nothing in loc scrolls or is off screen; otherwise the first element that does, to say which.
  // allowed: a selector for an element meant to scroll inside the dialog (a long list in its box).
  const inside = (loc, allowed = '') => loc.evaluate((root, ok) => {
    for (const el of [root, ...root.querySelectorAll('*')]) {
      const r = el.getBoundingClientRect();
      const cs = getComputedStyle(el);
      // The allowed box and what scrolls inside it (rows below its fold sit past the window).
      if (ok && el.closest(ok)) continue;
      const scrolls = /(auto|scroll)/.test(cs.overflowY + cs.overflowX)
        && (el.scrollHeight > el.clientHeight + 1 || el.scrollWidth > el.clientWidth + 1);
      const on = !r.width || !r.height || (r.left >= 0 && r.top >= 0 && r.right <= window.innerWidth && r.bottom <= window.innerHeight);
      if (scrolls || !on) {
        return `${el.tagName.toLowerCase()}.${[...el.classList].join('.')} ${scrolls ? `scrolls ${el.scrollHeight}/${el.clientHeight}`
          : `at ${Math.round(r.left)},${Math.round(r.top)} to ${Math.round(r.right)},${Math.round(r.bottom)}`}`;
      }
    }
    return true;
  }, allowed);
  // The practice project, its origin, and the Practice tab's steps ("edit=true commit=false …").
  const PR = 'projects/Git_Practice';
  const PO = 'git-practice/origin.git';
  const MAINV = `${PR}/com.inductiveautomation.perspective/views/Main/view.json`;
  const practiceStep = (stepId) => pg.locator(`.gitcfg-practice-steps li[data-step="${stepId}"]`);
  const stepsDone = () => pg.locator('.gitcfg-practice-steps li')
    .evaluateAll((els) => els.map((e) => `${e.dataset.step}=${e.dataset.done}`).join(' ')).catch(() => '');
  const NONE_DONE = 'edit=false commit=false push=false pull=false branch=false';
  // The Practice tab, until the step shows done (it reads the repository every 10 s).
  const stepDone = async (stepId) => {
    await open('Help');
    return until(async () => (await practiceStep(stepId).getAttribute('data-done').catch(() => '')) === 'true', 30000, 1000);
  };
  const practice = {};
  const tracked = (rel) => cgit('.', `ls-files -- ${rel}`) !== '';
  const newLog = (n) => logLines().slice(n);
  async function ensureCred(user, pw) {
    const c = (await creds()).find((x) => x.type === 'HTTPS' && x.host === BR && x.username === user);
    if (c) return c.id;
    const r = await api('POST', '/credentials', { type: 'HTTPS', host: BR, username: user, mode: 'inline', password: pw });
    return r.json.id;
  }
  async function ensureInit() {
    if (!(await status()).initialized) await api('POST', '/init', {});
  }
  async function ensureRemote(uri = `${SRV.dev}/gateway.git`) {
    await ensureInit();
    const r = await remote();
    if (r.configured && r.uri === uri) return;
    const s = await api('POST', '/remote', { uri, branch: 'main', mode: 'inline', username: 'writer', password: E.W_PW });
    if (!ok(s)) throw new Error('remote save ' + s.text.slice(0, 200));
  }
  // The gateway repository the same as dev's main: pushed when only ahead, matched otherwise.
  async function inSync() {
    await ensureRemote();
    await api('POST', '/config-fetch', {});
    await waitSettled();
    const r = await remote();
    if (r.unrelated) {
      const p = await api('POST', '/config-match-remote', { confirm: false });
      await api('POST', '/config-match-remote', { confirm: true, head: p.json.head, previewId: p.json.previewId });
    } else if (r.behind > 0) {
      await api('POST', '/config-pull', {});
    }
    if ((await remote()).ahead > 0) await api('POST', '/push', {});
    return head();
  }
  // No change waiting for the auto-commit.
  async function waitSettled() {
    await until(async () => (await remote()).pending === 0 || !(await status()).initialized, 30000, 1000);
  }
  let hol = 0;
  async function holiday() {
    const before = await topCommit();
    const name = `web-${Date.now()}-${++hol}`;
    const r = await plat('POST', '/resources/ignition/holiday', [{ name, enabled: true, config: { date: '2026-12-24T00:00:00Z', repeatAnnually: true } }]);
    if (!ok(r)) throw new Error('holiday ' + r.text.slice(0, 200));
    const c = await until(async () => { const t = await topCommit(); return t && (!before || t.hash !== before.hash) ? t : null; }, 40000);
    if (!c) throw new Error('no auto-commit for holiday ' + name);
    return { name, commit: c };
  }
  const HOL = (n) => `config/resources/core/ignition/holiday/${n}`;
  async function delHoliday(name) {
    const f = await plat('GET', `/resources/find/ignition/holiday/${name}`);
    return plat('POST', '/resources/delete/ignition/holiday?confirm=true', [{ name, signature: f.json.signature }]);
  }

  // ── the checks ───────────────────────────────────────────────────────────────────────────────
  async function separate() {
    h.setPhase('web');
    // A fresh start: no gateway repository, no remote, no credentials.
    if ((await status()).initialized) await api('POST', '/deinit', { removeRemote: true });
    else if ((await remote()).configured) await api('POST', '/remote-remove', {});
    for (const c of await creds()) await api('POST', '/credential-remove', { type: c.type, id: c.id });
    dexec(`rm -f ${DATA}/config/zz-web-*.txt`);
    // An earlier run's projects: a dirty one refuses the layout switch.
    dexec(`rm -rf ${DATA}/projects/WebA_* ${DATA}/projects/WebB_* ${DATA}/projects/WebAdd_*`);
    srv(`cd ${D} && for r in dev prod; do rm -rf $r/gateway.git && git init -q --bare -b main $r/gateway.git && git -C $r/gateway.git config http.receivepack true; done && chmod -R a+rwX dev prod`);
    // From the fixtures rig-servers.sh unpacked beside the git servers.
    rsh(`${fromSrv(`${D}/work/Example_A`, `${DATA}/projects/${PA}`)}
${fromSrv(`${D}/work/Example_B`, `${DATA}/projects/${PB}`)}
docker exec -u 0 ${E.CONTAINER} chown -R 2003:2003 ${DATA}/projects/${PA} ${DATA}/projects/${PB}`);
    await plat('POST', '/scan/projects');
    if (!(await until(async () => (await project(PA)) && (await project(PB)), 60000, 2000))) throw new Error(`${PA}/${PB} not picked up`);

    await check('Set up versioning › before anything, Changes shows the checklist with Initialize versioning next', async () => {
      await open('Changes');
      await setupCard().waitFor({ timeout: 15000 });
      const steps = await setupSteps();
      return pass(!(await status()).initialized && steps === 'Initialize versioning:next, Set the remote:todo, Add its credential:todo, Push for the first time:todo', steps);
    });

    await check('Layout › at 1366×640, not initialised: no tab or sub-tab scrolls the page (Changes with its set-up line), and Initialize versioning is on screen', async () => {
      const scrolled = await sweep();
      await open('Changes');
      const init = await onScreen(button('Initialize versioning'));
      const line = await setupCard().count();
      return pass(!(await status()).initialized && !Object.keys(scrolled).length && init.shown && line === 1,
        `scrolled ${JSON.stringify(scrolled)}; Initialize ${JSON.stringify(init)}; set-up line ${line}`);
    });

    await check('Initialize versioning (blank page)', async () => {
      await open('Changes');
      await button('Initialize versioning').click();
      const s = await until(async () => { const j = await status(); return j.initialized ? j : null; }, 60000);
      const count = s ? +cgit('.', 'rev-list --count HEAD') : 0;
      return pass(s && count >= 1 && tracked('config/'), `initialized=${!!s} commits=${count} ${await toastText()}`);
    });

    await check('Layout › at 1366×640, initialised with the set-up line: no tab or sub-tab scrolls the page; on Changes, with 12 uncommitted files, Commit is on screen; All four steps opens over the page without a scroll', async () => {
      const dirty = await uncommittedFiles(12);
      try {
        const scrolled = await sweep();
        const fit = await commitFits(dirty.files);
        await button('All four steps', setupCard()).click();
        const steps = await setupCard().getByRole('group', { name: 'Steps' }).locator('li').count();
        const open4 = (await scrolls(1366, 640)).page;
        const stillCommit = await onScreen(panel().getByRole('button', { name: /^Commit/ }));
        await button('Hide the steps', setupCard()).click();
        return pass(!Object.keys(scrolled).length && fit.listed === 12 && fit.commit.shown && !fit.page.length && steps === 4 && !open4.length,
          `scrolled ${JSON.stringify(scrolled)}; changes ${JSON.stringify(fit)}; steps ${steps} open ${JSON.stringify(open4)} commit under the steps ${JSON.stringify(stillCommit)}`);
      } finally {
        dirty.clear();
      }
    });

    await check('History › Set the gateway remote opens Configure versioning', async () => {
      await open('History');
      await button('Set the gateway remote').click();
      const d = drawer();
      await d.getByText('Configure versioning').first().waitFor({ timeout: 10000 });
      return pass(await d.getByText('No remote yet.').first().isVisible(), 'drawer opened without the no-remote hint');
    });

    await check('Set up versioning › Configure versioning starts with the checklist, initialise ticked and the remote next; its link opens Settings › Remote', async () => {
      await open('Changes');
      await button('Configure versioning').click();
      await setupCard().first().waitFor({ timeout: 15000 });
      const steps = await setupSteps(drawer());
      await drawer().getByRole('region', { name: 'Set up versioning' }).getByRole('button', { name: 'Settings › Remote' }).first().click();
      const opened = await pg.locator('#cfg-uri-input').waitFor({ timeout: 15000 }).then(() => true, () => false);
      return pass(steps === 'Initialize versioning:done, Set the remote:next, Add its credential:todo, Push for the first time:todo'
        && opened && await tabSelected('Settings') && await tabSelected('Remote'), `steps "${steps}" opened=${opened}`);
    });

    await check('Set up versioning › on Changes, the credential step\'s Settings › Remote link opens Settings › Remote', async () => {
      await open('Changes');
      const card = setupCard().first();
      await card.waitFor({ timeout: 15000 });
      // On Changes the checklist is one line; its four steps open in a pop-up (4.12.0).
      await button('All four steps', card).click();
      const steps = card.getByRole('group', { name: 'Steps' });
      // The second step's link (Set the remote) and the third's (Add its credential) read the same.
      const links = steps.getByRole('button', { name: 'Settings › Remote', exact: true });
      const count = await links.count();
      await steps.locator('li').filter({ hasText: 'Add its credential' }).getByRole('button', { name: 'Settings › Remote', exact: true }).click();
      const opened = await pg.locator('#cfg-uri-input').waitFor({ timeout: 15000 }).then(() => true, () => false);
      return pass(count === 2 && opened && await tabSelected('Settings') && await tabSelected('Remote'), `links=${count} opened=${opened}`);
    });

    await check('Set up versioning › Configure versioning\'s Changes › Push link closes the drawer and opens Changes', async () => {
      await open('Logs');
      await button('Configure versioning').click();
      const region = drawer().getByRole('region', { name: 'Set up versioning' });
      await region.waitFor({ timeout: 15000 });
      await region.getByRole('button', { name: 'Changes › Push', exact: true }).click();
      const closed = await pg.locator('.MuiDrawer-paper').waitFor({ state: 'detached', timeout: 10000 }).then(() => true, () => false);
      const onChanges = await until(async () => ((await tabSelected('Changes')) ? true : null), 10000, 500);
      return pass(closed && !!onChanges && !(await tabSelected('Logs')), `drawer closed=${closed} changes=${!!onChanges}`);
    });

    await check('Configure versioning › Open Settings › Remote', async () => {
      await open('Changes');
      await button('Configure versioning').click();
      await button('Open Settings › Remote', drawer()).click();
      await pg.locator('#cfg-uri-input').waitFor({ timeout: 15000 });
      return pass(await tabSelected('Remote'), 'Remote tab not selected');
    });

    await check('Credentials › Add credential (HTTPS, typed token)', async () => {
      // Only a credential this click made counts: one may already exist (a saved remote keeps its own).
      const before = new Set((await creds()).map((x) => x.id));
      await open('Settings › Credentials');
      await button('Add credential').click();
      const d = drawer();
      await d.getByLabel('HTTPS username and token').check();
      await d.getByLabel('Host', { exact: true }).fill(BR);
      await d.getByLabel('Username', { exact: true }).fill('writer');
      await d.getByLabel('Password or token', { exact: true }).fill(E.W_PW);
      await drawerSave();
      const c = await until(async () => (await creds()).find((x) => !before.has(x.id) && x.type === 'HTTPS' && x.host === BR && x.username === 'writer'), 20000);
      if (c) id.writer = c.id;
      return pass(c, `credentials=${JSON.stringify(await creds()).slice(0, 200)} ${await toastText()}`);
    });
    // A stock File secret provider (one of the three types 8.3 ships: internal, file, remote) reading
    // the two server passwords from files in the container, outside the data folder.
    const SECRETS = '/tmp/web-secrets';
    dexec(`mkdir -p ${SECRETS} && chmod 700 ${SECRETS} && printf %s '${E.R_PW}' > ${SECRETS}/reader && printf %s '${E.W_PW}' > ${SECRETS}/writer`);
    const providers = async () => (await api('POST', '/secret-providers', {})).json.providers || [];
    if (!(await providers()).some((p) => p.name === 'web-files')) {
      const fileSecret = (f) => ({ filePath: `${SECRETS}/${f}`, fileType: 'CLEARTEXT', description: 'web phase' });
      const r = await plat('POST', '/resources/ignition/secret-provider', [{ name: 'web-files', enabled: true,
        config: { profile: { type: 'file' }, settings: { files: { 'web-reader': fileSecret('reader'), 'web-writer': fileSecret('writer') } } } }]);
      if (!ok(r)) throw new Error('secret provider ' + r.text.slice(0, 300));
      await until(async () => (await providers()).some((p) => p.name === 'web-files' && p.secrets.length === 2), 20000, 1000);
    }

    await check('Credentials › Add credential (HTTPS, stored secret) authenticates with the provider\'s secret', async () => {
      const before = new Set((await creds()).map((x) => x.id));
      await open('Settings › Credentials');
      await button('Add credential').click();
      const d = drawer();
      await d.getByLabel('HTTPS username and token').check();
      await d.getByLabel('Host', { exact: true }).fill(BR);
      await d.getByLabel('Username', { exact: true }).fill('reader');
      await d.getByLabel('Use a stored secret').check();
      await choose(d, 'Secret provider', 'web-files');
      await choose(d, 'Secret', 'web-reader');
      await drawerSave();
      const c = await until(async () => (await creds()).find((x) => !before.has(x.id) && x.type === 'HTTPS' && x.username === 'reader'), 20000);
      // Its use: reading a repository with it reaches the server as reader.
      const n = logLines().length;
      const peek = c ? await api('POST', '/project-add-peek', { url: `${SRV.dev}/example-a.git`, httpsCredentialId: c.id }) : { status: 0, text: '' };
      const lines = newLog(n);
      return pass(c && ok(peek) && lines.some((l) => /-dev reader .*example-a.* 200$/.test(l)),
        `cred=${JSON.stringify(c || null).slice(0, 200)} peek ${peek.status} ${peek.text.slice(0, 120)} log=${lines.join(' | ').slice(0, 200)} ${await toastText()}`);
    });
    id.writer = await ensureCred('writer', E.W_PW);
    id.reader = await ensureCred('reader', E.R_PW);

    const keyFile = path.join(E.STATE_DIR, 'web-ssh-key');
    fs.rmSync(keyFile, { force: true }); fs.rmSync(keyFile + '.pub', { force: true });
    spawnSync('ssh-keygen', ['-q', '-t', 'ed25519', '-N', '', '-C', 'web-phase', '-f', keyFile]);
    await check('Credentials › Add credential (SSH key, typed)', async () => {
      await open('Settings › Credentials');
      await button('Add credential').click();
      const d = drawer();
      await d.getByLabel('SSH key').check();
      await d.getByLabel('Key name', { exact: true }).fill('web-ssh');
      await d.getByLabel('Private key').fill(fs.readFileSync(keyFile, 'utf8'));
      await drawerSave();
      const c = await until(async () => (await creds()).find((x) => x.type === 'SSH' && x.name === 'web-ssh'), 20000);
      if (c) id.ssh = c.id;
      return pass(c, `credentials=${JSON.stringify((await creds()).map((x) => x.label))} ${await toastText()}`);
    });
    fs.rmSync(keyFile, { force: true }); fs.rmSync(keyFile + '.pub', { force: true });

    await check('Credentials › Edit keeps the credential and renames it', async () => {
      const before = (await creds()).filter((x) => x.type === 'SSH').length;
      await open('Settings › Credentials');
      await button('Edit', row('web-ssh')).click();
      await drawer().getByLabel('Key name', { exact: true }).fill('web-ssh-renamed');
      await drawerSave();
      const c = await until(async () => (await creds()).find((x) => x.type === 'SSH' && x.name === 'web-ssh-renamed'), 20000);
      const after = (await creds()).filter((x) => x.type === 'SSH').length;
      return pass(c && c.id === id.ssh && after === before, `id ${c && c.id} vs ${id.ssh}, SSH count ${before}→${after}`);
    });

    await check('Credentials › Edit › Cancel keeps the name', async () => {
      await open('Settings › Credentials');
      await button('Edit', row('web-ssh-renamed')).click();
      await drawer().getByLabel('Key name', { exact: true }).fill('web-ssh-cancelled');
      await cancelDrawer();
      const names = (await creds()).filter((x) => x.type === 'SSH').map((x) => x.name);
      return pass(names.includes('web-ssh-renamed') && !names.includes('web-ssh-cancelled'), `SSH keys ${names.join(',')}`);
    });

    await check('Credentials › Add credential › Cancel stores nothing', async () => {
      const before = (await creds()).length;
      await open('Settings › Credentials');
      await button('Add credential').click();
      const d = drawer();
      await d.getByLabel('HTTPS username and token').check();
      await d.getByLabel('Host', { exact: true }).fill('cancel.example.com');
      await d.getByLabel('Username', { exact: true }).fill('nobody');
      await d.getByLabel('Password or token', { exact: true }).fill('not-a-token');
      await cancelDrawer();
      const list = await creds();
      return pass(list.length === before && !list.some((x) => x.host === 'cancel.example.com'), `credentials ${before}→${list.length}`);
    });

    await check('Credentials › Remove › Cancel keeps it', async () => {
      await open('Settings › Credentials');
      await button('Remove', row('web-ssh')).click();
      await cancelModal();
      return pass((await creds()).some((x) => x.type === 'SSH' && x.id === id.ssh), `gone: ${JSON.stringify((await creds()).map((x) => x.label))}`);
    });

    await check('Credentials › Remove (confirmed)', async () => {
      await open('Settings › Credentials');
      await button('Remove', row('web-ssh')).click();
      await confirm('Remove');
      const gone = await until(async () => !(await creds()).some((x) => x.type === 'SSH' && /^web-ssh/.test(x.name || '')), 20000);
      return pass(gone, `still there: ${JSON.stringify((await creds()).map((x) => x.label))}`);
    });

    await check('Remote › Save Changes stores the URI, branch, username and token', async () => {
      await open('Settings › Remote');
      await pg.locator('#cfg-uri-input').fill(`${SRV.dev}/gateway.git`);
      await pg.locator('#cfg-branch-input').fill('main');
      await pg.locator('#cfg-custom-user-input').check();
      await pg.locator('#cfg-username-input').fill('writer');
      await pg.locator('#cfg-secret-input').fill(E.W_PW);
      await button('Save Changes').click();
      const r = await until(async () => { const j = await remote(); return j.configured && j.uri === `${SRV.dev}/gateway.git` ? j : null; }, 20000);
      // The token: a fetch with the saved record authenticates as writer.
      const n = logLines().length;
      await api('POST', '/config-fetch', {});
      const lines = newLog(n);
      // The checklist now has the remote and its credential ticked, the first push next (read by
      // the checklist check after the push).
      await open('Changes');
      await setupCard().first().waitFor({ timeout: 15000 }).catch(() => {});
      stepsBeforePush = await until(async () => {
        const t = await setupSteps().catch(() => '');
        return /Add its credential:done/.test(t) ? t : null;
      }, 20000, 1000) || await setupSteps().catch((e) => e.message);
      return pass(r && r.branch === 'main' && r.username === 'writer' && lines.some((l) => / writer .*upload-pack.* 200$/.test(l)),
        `remote=${JSON.stringify(r || {}).slice(0, 200)} log=${lines.join(' | ').slice(0, 200)} ${await toastText()}`);
    });
    await ensureRemote();

    await check('Remote › Test connection reaches the server with the token', async () => {
      await open('Settings › Remote');
      await pg.locator('#cfg-uri-input').waitFor();
      await until(async () => (await pg.locator('#cfg-uri-input').inputValue()) !== '', 15000, 500);
      const n = logLines().length;
      await button('Test connection').click();
      const okText = await pg.getByText(/^Connection OK/).first().waitFor({ timeout: 30000 }).then(() => true, () => false);
      const lines = newLog(n);
      return pass(okText && lines.some((l) => /-dev writer .* 200$/.test(l)), `ok=${okText} log=${lines.join(' | ').slice(0, 200)}`);
    });

    await check('Remote › Save Changes with a Referenced secret authenticates with the provider\'s secret', async () => {
      await open('Settings › Remote');
      // The saved username fills in after the URI; saved before that, the record would say "git".
      if (!await until(async () => (await pg.locator('#cfg-uri-input').inputValue()) !== ''
        && (await pg.locator('#cfg-username-input').inputValue()) === 'writer', 15000, 500)) throw new Error('the saved remote never filled in');
      await pg.getByLabel('Use a stored secret', { exact: true }).check();
      await pg.locator('#cfg-provider-input').fill('web-files');
      await pg.getByRole('option', { name: 'web-files', exact: true }).first().click({ timeout: 15000 }).catch(async (e) => {
        // What the form showed instead, so a failure names its cause.
        const referenced = await pg.getByLabel('Use a stored secret', { exact: true }).isChecked().catch(() => 'gone');
        const input = await pg.locator('#cfg-provider-input').inputValue().catch(() => 'gone');
        const options = await pg.getByRole('option').allInnerTexts().catch(() => []);
        throw new Error(`no web-files option: referenced=${referenced} input=${JSON.stringify(input)} options=${JSON.stringify(options)} (${e.message.split('\n')[0]})`);
      });
      await pg.locator('#cfg-secretname-input').fill('web-writer');
      await pg.getByRole('option', { name: 'web-writer', exact: true }).first().click();
      await button('Save Changes').click();
      const r = await until(async () => { const j = await remote(); return j.secretMode === 'reference' ? j : null; }, 20000);
      const n = logLines().length;
      const f = await api('POST', '/config-fetch', {});
      const lines = newLog(n);
      // Back to the typed token the later checks expect.
      await api('POST', '/remote', { uri: `${SRV.dev}/gateway.git`, branch: 'main', mode: 'inline', username: 'writer', password: E.W_PW });
      return pass(r && ok(f) && lines.some((l) => /-dev writer .*upload-pack.* 200$/.test(l)),
        `remote=${JSON.stringify(r || {}).slice(0, 200)} fetch ${f.status} ${f.text.slice(0, 120)} log=${lines.join(' | ').slice(0, 200)} ${await toastText()}`);
    });

    await check('Remote › Use a different username: unticked sends "git", ticked sends the name typed', async () => {
      // Ticked or not is set when the saved definition arrives, after the URI shows: wait for its username.
      const loaded = async (user) => {
        await open('Settings › Remote');
        await until(async () => (await pg.locator('#cfg-uri-input').inputValue()) !== ''
          && (await pg.locator('#cfg-username-input').inputValue()) === user, 15000, 500);
      };
      const fetchLog = async () => { const n = logLines().length; await api('POST', '/config-fetch', {}); return newLog(n); };
      await loaded('writer');
      await pg.locator('#cfg-custom-user-input').uncheck();
      await button('Save Changes').click();
      const off = await until(async () => { const j = await remote(); return j.username === 'git' ? j : null; }, 20000);
      // The suite's server knows no "git", so the fetch reaches it as that name and is refused.
      const asGit = (await fetchLog()).some((l) => /-dev !git .* 401$/.test(l));
      await loaded('git');
      await pg.locator('#cfg-custom-user-input').check();
      await pg.locator('#cfg-username-input').fill('writer');
      await shot('versioning-remote.png', { height: 1150 });
      await button('Save Changes').click();
      const on = await until(async () => { const j = await remote(); return j.username === 'writer' ? j : null; }, 20000);
      const asWriter = (await fetchLog()).some((l) => /-dev writer .*upload-pack.* 200$/.test(l));
      await api('POST', '/remote', { uri: `${SRV.dev}/gateway.git`, branch: 'main', mode: 'inline', username: 'writer', password: E.W_PW });
      return pass(off && asGit && on && asWriter, `unticked: username=${off ? off.username : (await remote()).username} sentAsGit=${asGit}; ticked: ${!!on} sentAsWriter=${asWriter} ${await toastText()}`);
    });

    await check('Remote › Create token on GitHub opens the host\'s token page', async () => {
      await open('Settings › Remote');
      await until(async () => (await pg.locator('#cfg-uri-input').inputValue()) !== '', 15000, 500);
      const [pop] = await Promise.all([pg.waitForEvent('popup', { timeout: 15000 }), button('Create token on GitHub').click()]);
      const url = pop.url();
      await pop.close();
      return pass(url.startsWith(`https://${BR}:${PORT}/settings/personal-access-tokens/new?`) && /contents=write/.test(url), url);
    });

    await check('Changes › toolbar Push sends the branch as writer', async () => {
      await inSync();
      await holiday();
      await open();
      const local = head();
      const n = logLines().length;
      await toolbar().getByRole('button', { name: /^Push/ }).click();
      await confirm('Push');
      const pushed = await until(async () => bareRev('dev', 'gateway', 'main') === local, 30000);
      const lines = newLog(n);
      return pass(pushed && lines.some((l) => /-dev writer POST .*git-receive-pack 200/.test(l)), `remote=${bareRev('dev', 'gateway', 'main')} local=${local} ${await toastText()}`);
    });

    await check('Changes › toolbar Push › Cancel pushes nothing', async () => {
      await holiday();
      await open();
      const before = bareRev('dev', 'gateway', 'main');
      await toolbar().getByRole('button', { name: /^Push/ }).click();
      await button('Cancel', modal()).click();
      await sleep(5000);
      return pass(bareRev('dev', 'gateway', 'main') === before && head() !== before, 'the remote moved');
    });

    let fetched;
    await check('Set up versioning › the checklist ticks off initialise, remote, credential and first push, and goes once all four are done', async () => {
      // Before the push (read when Remote › Save Changes stored the remote): three ticked, the push next.
      const before = stepsBeforePush === 'Initialize versioning:done, Set the remote:done, Add its credential:done, Push for the first time:next';
      await inSync();
      await open('Changes');
      await toolbar().waitFor({ timeout: 15000 });
      const onChanges = await setupCard().count();
      await button('Configure versioning').click();
      await drawer().getByRole('tab', { name: 'Delivery' }).waitFor({ timeout: 15000 });
      const inDrawer = await drawer().getByRole('region', { name: 'Set up versioning' }).count();
      const r = await remote();
      return pass(before && onChanges === 0 && inDrawer === 0 && r.configured && r.ahead === 0, `before the push "${stepsBeforePush}"; card on Changes ${onChanges}, in the drawer ${inDrawer}; remote ${JSON.stringify({ c: r.configured, a: r.ahead })}`);
    });

    await check('Layout › at 1366×640, set up (remote pushed, no set-up line): no tab or sub-tab scrolls the page; on Changes, with 12 uncommitted files, Commit is on screen', async () => {
      const dirty = await uncommittedFiles(12);
      try {
        const scrolled = await sweep();
        const fit = await commitFits(dirty.files);
        const line = await setupCard().count();
        return pass(line === 0 && !Object.keys(scrolled).length && fit.listed === 12 && fit.commit.shown && !fit.page.length,
          `set-up line ${line}; scrolled ${JSON.stringify(scrolled)}; changes ${JSON.stringify(fit)}`);
      } finally {
        dirty.clear();
      }
    });

    await check('Layout › at 1366×640, the trial banner arriving after the page\'s last draw leaves no tab or sub-tab with a scroll, and the page does not overflow while its status is loading', async () => {
      const over = () => pg.evaluate(() => {
        let box = document.querySelector('.gitcfg');
        while (box && !/(auto|scroll)/.test(getComputedStyle(box).overflowY)) box = box.parentElement;
        return box ? box.scrollHeight - box.clientHeight : null;
      });
      // One answer of the gateway's kept back until let() is called.
      const held = async (url) => {
        let go;
        const wait = new Promise((done) => { go = done; });
        await pg.route((u) => u.pathname === url, async (rt) => { await wait; await rt.continue().catch(() => {}); });
        return { let: async () => { go(); await sleep(50); await pg.unrouteAll({ behavior: 'wait' }); } };
      };
      const banner = pg.getByText(/^Trial Mode/).first();
      const scrolled = {};
      let came = 0;
      for (const t of SWEEP) {
        const late = await held('/data/api/v1/overview/banners');
        try {
          await open(t);
          await sleep(1200);
          if (await banner.count()) throw new Error(`the banner was there before its answer, on ${t}`);
        } finally { await late.let(); }
        came += await banner.waitFor({ timeout: 15000 }).then(() => 1, () => 0);
        await sleep(500);
        const px = await over();
        if (px > 1) scrolled[t] = px;
      }
      const slow = await held('/data/git-config/status');
      const loading = [];
      try {
        await pg.goto(base + '/app/config-versioning', { waitUntil: 'domcontentloaded', timeout: 60000 });
        await pg.locator('.gitcfg').waitFor({ timeout: 60000 });
        await banner.waitFor({ timeout: 30000 });
        for (let i = 0; i < 10; i++) { await sleep(100); loading.push(await over()); }
      } finally { await slow.let(); }
      return pass(came === SWEEP.length && !Object.keys(scrolled).length && loading.every((px) => px !== null && px <= 1),
        `banner came late ${came} of ${SWEEP.length}; overflow px left ${JSON.stringify(scrolled)}; while loading ${JSON.stringify(loading)}`);
    });

    await check('Header › only the state, Abort merge and Configure versioning: no Fetch, Pull, Match remote or Push', async () => {
      await open('Changes');
      await toolbar().waitFor({ timeout: 15000 });
      const head = pg.locator('.gitcfg-header-actions');
      const inHeader = await head.getByRole('button', { name: /^(Fetch|Pull|Match remote|Push|Remote sync)/ }).count();
      const box = await head.getByLabel('Delete merged branches').count();
      const onToolbar = await toolbar().getByRole('button', { name: /^(Fetch|Pull|Match remote…|Push)/ }).count();
      const cfg = await head.getByRole('button', { name: 'Configure versioning' }).count();
      await shot('versioning-sync.png', { height: 640 });
      return pass(inHeader === 0 && box === 0 && onToolbar === 4 && cfg === 1, `header buttons ${inHeader}, tick ${box}, toolbar ${onToolbar}, configure ${cfg}`);
    });

    await check('Tabs › Changes, History, Projects, Settings, Logs and Help; Settings holds Remote, Credentials, Policy, Runner and Git ignore', async () => {
      await open('Changes');
      const top = await pg.locator('.gitcfg-tabs:not(.gitcfg-subtabs)').first().getByRole('tab').allInnerTexts();
      await tab('Settings');
      const sub = await pg.getByRole('tablist', { name: 'Settings' }).getByRole('tab').allInnerTexts();
      const seen = {};
      for (const [name, sel] of [['Remote', '#cfg-uri-input'], ['Credentials', 'text=Add credential'], ['Policy', 'text=Delete merged branches'], ['Runner', 'text=RUNNER ACCESS'], ['Git ignore', '.gitcfg-legend']]) {
        await tab(`Settings › ${name}`);
        seen[name] = await pg.locator(sel).first().waitFor({ timeout: 15000 }).then(() => true, () => false);
      }
      await tab('Help');
      seen.help = await pg.getByRole('tab', { name: 'Practice', exact: true }).waitFor({ timeout: 15000 }).then(() => true, () => false);
      return pass(top.join() === 'Changes,History,Projects,Settings,Logs,Help' && sub.join() === 'Remote,Credentials,Policy,Runner,Git ignore'
        && Object.values(seen).every(Boolean), `top ${top} sub ${sub} ${JSON.stringify(seen)}`);
    });

    await check('Changes › toolbar Fetch updates origin and changes no files', async () => {
      await inSync();
      fetched = remoteCommit('dev', 'gateway', 'mkdir -p config && echo fetch > config/zz-web-fetch.txt && git add -A && git commit -qm "web fetch"');
      await open();
      await button('Fetch', toolbar()).click();
      const got = await until(async () => cgit('.', 'rev-parse refs/remotes/origin/main') === fetched, 30000);
      return pass(got && !onDisk('config/zz-web-fetch.txt'), `origin/main=${cgit('.', 'rev-parse refs/remotes/origin/main')} want ${fetched}`);
    });

    await check('Changes › toolbar Pull merges the remote branch in', async () => {
      if (!fetched) throw new Error('no fetched commit');
      await open();
      await toolbar().getByRole('button', { name: /^Pull/ }).click();
      const got = await until(async () => onDisk('config/zz-web-fetch.txt'), 30000);
      const anc = rsh(`docker exec -u 2003 ${E.CONTAINER} git -c safe.directory='*' -C ${DATA} merge-base --is-ancestor ${fetched} HEAD && echo y || echo n`);
      return pass(got && anc === 'y', `file=${got} ancestor=${anc} ${await toastText()}`);
    });

    await check('Changes › What changed shows an uncommitted resource\'s change line by line and Hide closes it; Commit there records it; then Nothing to commit', async () => {
      await inSync();
      const { name } = await holiday();
      await waitSettled();
      // Past the auto-commit, which the hold keeps off the edit until the panel commits it.
      await api('POST', '/commit-hold', { repo: 'config' });
      const f = `${HOL(name)}/config.json`;
      dexec(`sed -i 's/2026-12-24/2026-10-31/' ${DATA}/${f}`);
      await open('Changes');
      await panelRow(HOL(name)).waitFor({ timeout: 30000 });
      await panelRow(HOL(name)).getByRole('button', { name: `What changed in ${HOL(name)}` }).click();
      const d = pg.getByLabel(`Change to ${HOL(name)}`);
      await d.locator('.gitcfg-diff-rows').waitFor({ timeout: 15000 });
      const shown = await d.innerText();
      const diff = /2026-12-24/.test(shown) && /2026-10-31/.test(shown);
      await shot('versioning-changes.png');
      // The same button, reading Hide while the change is open, closes it.
      const toggle = panelRow(HOL(name)).getByRole('button', { name: `What changed in ${HOL(name)}` });
      const hideLabel = (await toggle.innerText()).trim();
      await toggle.click();
      const hidden = await d.waitFor({ state: 'detached', timeout: 10000 }).then(() => true, () => false);
      const again = (await toggle.innerText()).trim();
      await panelRow(HOL(name)).locator('input[type="checkbox"]').check();
      await panel().getByLabel('Commit message').fill(`web changes ${RUN}`);
      await panel().getByRole('button', { name: /^Commit \d/ }).click();
      const done = await until(async () => cgit('.', 'log -1 --format=%s') === `web changes ${RUN}`
        && /2026-10-31/.test(cgit('.', `show HEAD:${f}`)), 30000);
      const nothing = await pg.getByText(/^Nothing to commit/).waitFor({ timeout: 30000 }).then(() => true, () => false);
      // The 45 s hold outlasts this check: the next one needs the auto-commit back.
      await until(async () => (await remote()).holdMs === 0, 60000, 1000);
      return pass(diff && hideLabel === 'Hide' && hidden && again === 'What changed' && done && nothing,
        `diff=${diff} button "${hideLabel}"→"${again}" hidden=${hidden} committed=${!!done} nothing=${nothing} ${await toastText()}`);
    });

    await check('Settings › Policy › Delete merged branches tick is saved both ways', async () => {
      await open('Settings › Policy');
      // The box follows the saved record, so it changes only once the gateway has it.
      const box = pg.getByLabel('Delete merged branches');
      const was = await box.isChecked();
      await box.click();
      const off = await until(async () => (await remote()).pruneMergedOnFetch === false && !(await box.isChecked()), 15000);
      await box.click();
      const on = await until(async () => (await remote()).pruneMergedOnFetch === true && (await box.isChecked()), 15000);
      return pass(was && off && on, `was=${was} off=${off} on=${on}`);
    });

    await check('Changes › toolbar Match remote… discards local commits after the preview', async () => {
      await inSync();
      await holiday(); // a local commit the remote does not have
      const tip = remoteCommit('dev', 'gateway', 'echo match > config/zz-web-match.txt && git add -A && git commit -qm "web match"');
      await api('POST', '/config-fetch', {});
      await open();
      await button('Match remote…', toolbar()).click();
      await modal().getByText(/(is|are) discarded/).first().waitFor({ timeout: 15000 });
      await confirm('Match remote');
      const got = await until(async () => head() === tip, 30000);
      return pass(got && onDisk('config/zz-web-match.txt'), `head=${head()} want ${tip} ${await toastText()}`);
    });

    await check('Changes › toolbar Match remote… names each uncommitted file it discards (one reads in the singular), and keeps them in a backup', async () => {
      await inSync();
      await holiday();
      const tip = remoteCommit('dev', 'gateway', `echo m > config/zz-web-mdirty-r-${RUN}.txt && git add -A && git commit -qm "web match dirty"`);
      await api('POST', '/config-fetch', {});
      // Past the auto-commit, which the hold keeps off the file.
      await api('POST', '/commit-hold', { repo: 'config' });
      const f = `config/zz-web-mdirty-${RUN}.txt`;
      dexec(`echo unsaved > ${DATA}/${f} && chown 2003:2003 ${DATA}/${f}`);
      const refs = () => cgit('.', "for-each-ref --format='%(refname)' refs/gitcfg/backup/").split('\n').filter((r) => /-match-remote(-\d+)?$/.test(r));
      const before = refs();
      await open();
      await button('Match remote…', toolbar()).click();
      const named = await modal().getByText(f, { exact: true }).waitFor({ timeout: 15000 }).then(() => true, () => false);
      // One file: "1 uncommitted change is discarded", not "are".
      const said = (await modal().innerText()).replace(/\s+/g, ' ');
      const singular = /\b1 uncommitted change is discarded\b/.test(said) && !/\b1 (uncommitted change|commit\b[^.:]*) are discarded/.test(said);
      await shot('versioning-match-remote.png', { height: 768 });
      await confirm('Match remote');
      const got = await until(async () => head() === tip, 30000);
      const made = refs().filter((r) => !before.includes(r));
      const kept = made.length === 1 ? cgit('.', `show ${made[0]}:${f}`) : '';
      // The 45 s hold outlasts this check: the next one needs the auto-commit back.
      await until(async () => (await remote()).holdMs === 0, 60000, 1000);
      return pass(named && singular && got && !onDisk(f) && kept === 'unsaved',
        `named=${named} singular=${singular} head=${head()} want ${tip} gone=${!onDisk(f)} backup=${made} kept="${kept}" ${await toastText()}`);
    });

    await check('Changes › toolbar Match remote… with 20 uncommitted files fits 1366×640 with no page scroll: three named, and 17 more, Show all lists the 20 in a box that scrolls; Cancel keeps them', async () => {
      await inSync();
      await holiday();
      remoteCommit('dev', 'gateway', `echo m > config/zz-web-m20-r-${RUN}.txt && git add -A && git commit -qm "web match twenty"`);
      await api('POST', '/config-fetch', {});
      await api('POST', '/commit-hold', { repo: 'config' });
      let out = {};
      try {
        const dir = `${DATA}/config/zz-web-m20-${RUN}`;
        dexec(`mkdir -p ${dir} && ${Array.from({ length: 20 }, (_, i) => `echo ${i + 1} > ${dir}/f${i + 1}.txt`).join(' && ')} && chown -R 2003:2003 ${dir}`);
        await open();
        await pg.setViewportSize({ width: 1366, height: 640 });
        await button('Match remote…', toolbar()).click();
        const list = modal().getByRole('list', { name: 'Uncommitted changes discarded' });
        await list.waitFor({ timeout: 15000 });
        out = { named: await list.locator('code').count(), more: await list.getByText('and 17 more').count(), inside: await inside(modal()), ...(await scrolls(1366, 640)) };
        // Show all: every file, in a box that scrolls inside the dialog, which still fits.
        await button('Show all 20', modal()).click();
        const all = modal().getByRole('list', { name: 'Uncommitted changes discarded' });
        out.all = await all.locator('code').count();
        out.boxScrolls = await all.evaluate((e) => e.scrollHeight > e.clientHeight && getComputedStyle(e).overflowY === 'auto');
        // The list scrolls by design here; everything else in the dialog must sit inside the window.
        out.insideAll = await inside(modal(), '.gitcfg-scroll-list');
        out.pageAll = (await scrolls(1366, 640)).page;
        await cancelModal();
        out.kept = dexec(`ls ${DATA}/config/zz-web-m20-${RUN} | wc -l`) === '20';
      } finally {
        dexec(`rm -rf ${DATA}/config/zz-web-m20-${RUN}`);
        await until(async () => (await remote()).holdMs === 0, 60000, 1000);
      }
      // The page behind (the history grid) may scroll on its own; the dialog must fit and the page not scroll.
      return pass(out.named === 3 && out.more === 1 && out.inside === true && !out.page.length
        && out.all === 20 && out.boxScrolls && out.insideAll === true && !out.pageAll.length && out.kept, JSON.stringify(out));
    });

    await check('History › toolbar Match remote… (gateway repository) discards local commits after the preview', async () => {
      await inSync();
      await holiday();
      const tip = remoteCommit('dev', 'gateway', `echo match > config/zz-web-tbmatch-${RUN}.txt && git add -A && git commit -qm "web toolbar match"`);
      await api('POST', '/config-fetch', {});
      await graph(undefined, head());
      const { branch: b } = await upstreamOf();
      const want = `git fetch origin ${b}\ngit reset --hard origin/${b}\ngit clean -fd`;
      await button('Match remote…', toolbar()).click();
      await modal().getByText(/(is|are) discarded/).first().waitFor({ timeout: 15000 });
      await confirm('Match remote');
      const got = await until(async () => head() === tip, 30000);
      const last = await lastShows(want);
      return pass(got && onDisk(`config/zz-web-tbmatch-${RUN}.txt`) && last,
        `head=${head()} want ${tip}; last "${await lastLine().innerText().catch(() => '')}" want "${want}" ${await toastText()}`);
    });

    await check('Header › Abort merge… puts the files back and keeps the merge in a backup ref', async () => {
      await inSync();
      remoteCommit('dev', 'gateway', 'echo remote > config/zz-web-conflict.txt && git add -A && git commit -qm "web conflict remote"');
      dexec(`echo local > ${DATA}/config/zz-web-conflict.txt`);
      rsh(`docker exec -u 2003 ${E.CONTAINER} sh -c "cd ${DATA} && git -c safe.directory='*' -c user.name=regtest -c user.email=r@example.com add config/zz-web-conflict.txt && git -c safe.directory='*' -c user.name=regtest -c user.email=r@example.com commit -qm 'web conflict local'"`, { allowFail: true });
      await api('POST', '/config-fetch', {});
      rsh(`docker exec -u 2003 ${E.CONTAINER} git -c safe.directory='*' -c user.name=regtest -c user.email=r@example.com -C ${DATA} merge origin/main`, { allowFail: true });
      const mid = (await status()).midOperation;
      const backups = () => cgit('.', "for-each-ref --format='%(refname)' refs/gitcfg/backup/").split('\n').filter((r) => /-merge-abort(-\d+)?$/.test(r));
      const before = backups();
      await open();
      await button('Abort merge…', pg.locator('.gitcfg-header-actions')).click();
      await confirm('Abort merge');
      const done = await until(async () => !(await status()).midOperation, 30000);
      const content = dexec(`cat ${DATA}/config/zz-web-conflict.txt`);
      // As /merge-abort: the merge's state, markers included, kept in a backup ref.
      const added = backups().filter((b) => !before.includes(b));
      const kept = added.length === 1 && /<<<<<<< /.test(cgit('.', `show ${added[0]}:config/zz-web-conflict.txt`));
      return pass(mid && done && content === 'local' && kept, `mid=${mid} after=${!done} content=${content} backups added=${JSON.stringify(added)} kept=${kept}`);
    });

    await check('Changes › toolbar Match remote… › Cancel keeps the local commits', async () => {
      await inSync();
      await holiday();
      remoteCommit('dev', 'gateway', 'echo match > config/zz-web-match-cancel.txt && git add -A && git commit -qm "web match cancel"');
      await api('POST', '/config-fetch', {});
      const before = head();
      await open();
      await button('Match remote…', toolbar()).click();
      await modal().getByText(/(is|are) discarded/).first().waitFor({ timeout: 15000 });
      await cancelModal();
      return pass(head() === before && !onDisk('config/zz-web-match-cancel.txt'), `head ${before}→${head()} file=${onDisk('config/zz-web-match-cancel.txt')}`);
    });

    await check('Changes › toolbar Match remote… is off with Reset and undo off in the Git policy, and says why', async () => {
      const r = await api('POST', '/policy', { resetUndo: false });
      let off = false, why = '';
      try {
        await open();
        const b = button('Match remote…', toolbar());
        await b.waitFor({ timeout: 15000 });
        off = !!(await until(async () => b.isDisabled(), 15000, 500));
        why = (await b.getAttribute('title')) || '';
      } finally { await api('POST', '/policy', {}); }
      return pass(ok(r) && off && /^Match remote .*off/.test(why), `policy ${r.status}; off=${off} "${why}"`);
    });

    await check('Header › Abort merge… › Cancel leaves the merge open', async () => {
      await inSync();
      remoteCommit('dev', 'gateway', 'echo remote > config/zz-web-conflict2.txt && git add -A && git commit -qm "web conflict2 remote"');
      dexec(`echo local > ${DATA}/config/zz-web-conflict2.txt`);
      cgit('.', 'add config/zz-web-conflict2.txt');
      cgit('.', 'commit -qm "web conflict2 local"');
      await api('POST', '/config-fetch', {});
      rsh(`docker exec -u 2003 ${E.CONTAINER} git -c safe.directory='*' -c user.name=regtest -c user.email=r@example.com -C ${DATA} merge origin/main`, { allowFail: true });
      const mid = (await status()).midOperation;
      await open();
      await button('Abort merge…', pg.locator('.gitcfg-header-actions')).click();
      const said = await modal().getByText(/kept in a backup for 7 days/).first().waitFor({ timeout: 15000 }).then(() => true, () => false);
      await cancelModal();
      const still = (await status()).midOperation;
      const markers = dexec(`cat ${DATA}/config/zz-web-conflict2.txt`).includes('<<<<<<<');
      await api('POST', '/abort-merge', {});
      return pass(mid && said && still && markers, `mid=${mid} backup named=${said} after Cancel=${still} markers=${markers}`);
    });

    await check('Header › Abort merge… is off with Reset and undo off in the Git policy, and says why', async () => {
      await inSync();
      remoteCommit('dev', 'gateway', 'echo remote > config/zz-web-conflict3.txt && git add -A && git commit -qm "web conflict3 remote"');
      dexec(`echo local > ${DATA}/config/zz-web-conflict3.txt`);
      cgit('.', 'add config/zz-web-conflict3.txt');
      cgit('.', 'commit -qm "web conflict3 local"');
      await api('POST', '/config-fetch', {});
      rsh(`docker exec -u 2003 ${E.CONTAINER} git -c safe.directory='*' -c user.name=regtest -c user.email=r@example.com -C ${DATA} merge origin/main`, { allowFail: true });
      const mid = (await status()).midOperation;
      const r = await api('POST', '/policy', { resetUndo: false });
      let off = false, why = '';
      try {
        await open();
        const b = button('Abort merge…', pg.locator('.gitcfg-header-actions'));
        await b.waitFor({ timeout: 15000 });
        off = !!(await until(async () => b.isDisabled(), 15000, 500));
        why = (await b.getAttribute('title')) || '';
      } finally {
        await api('POST', '/policy', {});
        await api('POST', '/abort-merge', {});
      }
      return pass(mid && ok(r) && off && /^Reset, discard and undo are off/.test(why), `mid=${mid} policy ${r.status}; off=${off} "${why}"`);
    });

    await check('Header › Rename local master to main (offered when the automatic rename failed)', async () => {
      await inSync();
      await waitSettled();
      // No page polling the remote while master is set up: each read renames master on sight, and
      // one between the rename and the lock below once put main back before the page could offer it.
      await pg.goto('about:blank');
      onlyBranch('.', 'main');
      cgit('.', 'branch -m main master');
      // A stale lock on the new name, so the gateway's own rename on the page's first read fails.
      dexec(`touch ${DATA}/.git/refs/heads/main.lock`);
      const before = (await events()).filter((e) => renamedByClick(e, '')).length;
      await open();
      const reads = await freezeReads('**/data/git-config/remote');
      let shown = false;
      try {
        await open();
        const btn = button('Rename local master to main');
        shown = await btn.waitFor({ timeout: 30000 }).then(() => true, () => false);
        reads.freeze();
        dexec(`rm -f ${DATA}/.git/refs/heads/main.lock`);
        if (shown) await btn.click();
        const got = await until(async () => branchOf() === 'main', 20000);
        const logged = (await events()).filter((e) => renamedByClick(e, '')).length > before;
        return pass(shown && got && logged, `button=${shown} branch=${branchOf()} logged=${logged} ${await toastText()}`);
      } finally {
        await reads.release();
        dexec(`rm -f ${DATA}/.git/refs/heads/main.lock`);
        if (branchOf() === 'master') cgit('.', 'branch -m master main');
      }
    });

    let deliveryOn = 0;
    await check('Configure versioning › Delivery saved (Sync — replace, branch, interval)', async () => {
      await inSync();
      deliveryOn = Date.now();
      await open();
      await button('Configure versioning').click();
      const d = drawer();
      await choose(d, 'How changes reach this gateway', 'Sync — replace (overwrites local edits)');
      await d.getByLabel('Branch', { exact: true }).fill('main');
      await d.getByLabel('Every (seconds, minimum 30)', { exact: true }).fill('3600');
      await drawerSave();
      const r = await until(async () => { const j = await remote(); return j.delivery && j.delivery.mode === 'replace' ? j.delivery : null; }, 20000);
      return pass(r && r.branch === 'main' && r.intervalSeconds === 3600, `delivery=${JSON.stringify((await remote()).delivery)} ${await toastText()}`);
    });

    // The drawer once filled its delivery fields only from a remote record already loaded when it
    // opened; one arriving later left the defaults (Off, every 300 s) on screen.
    await check('Configure versioning › opened before the remote record has loaded, the delivery fields fill in when it arrives', async () => {
      const want = (await remote()).delivery || {};
      const GLOB = '**/data/git-config/remote';
      const held = [];
      const hold = (r) => (r.request().method() === 'GET' ? held.push(r) : r.continue());
      const d = drawer();
      const mode = () => d.getByRole('combobox', { name: 'How changes reach this gateway', exact: true });
      const o = {};
      await pg.route(GLOB, hold);
      try {
        await open();
        await button('Configure versioning').click();
        // Open on its Delivery tab, which shows its fields only once the record says a remote is set.
        await d.getByRole('tab', { name: 'Delivery', exact: true }).waitFor({ timeout: 15000 });
        o.held = held.length > 0 && (await mode().count()) === 0;
      } finally {
        await pg.unroute(GLOB, hold).catch(() => {});
        for (const r of held) await r.continue().catch(() => {});
      }
      const fields = async () => ({ mode: (await mode().innerText({ timeout: 2000 }).catch(() => '')).trim(),
        branch: await d.getByLabel('Branch', { exact: true }).inputValue({ timeout: 2000 }).catch(() => null),
        every: await d.getByLabel('Every (seconds, minimum 30)', { exact: true }).inputValue({ timeout: 2000 }).catch(() => null) });
      const wanted = (f) => f.mode === 'Sync — replace (overwrites local edits)' && f.branch === 'main' && f.every === '3600';
      o.shown = await until(async () => { const f = await fields(); return wanted(f) ? f : null; }, 15000, 300) || await fields();
      await cancelDrawer();
      return pass(want.mode === 'replace' && want.branch === 'main' && want.intervalSeconds === 3600 && o.held && wanted(o.shown),
        `saved ${JSON.stringify(want)} ${JSON.stringify(o)}`);
    });

    await check('Configure versioning › Sync now brings the branch in', async () => {
      if (((await remote()).delivery || {}).mode !== 'replace') {
        deliveryOn = Date.now();
        await api('POST', '/config-delivery', { mode: 'replace', branch: 'main', intervalSeconds: 3600 });
      }
      // The timer's first run comes within a tick of turning delivery on (when it has not run in the
      // last interval): let it pass, so only the button can bring in the commit below.
      await until(async () => { const l = ((await remote()).delivery || {}).last; return l && l.time >= deliveryOn - 1000; }, 20000);
      const tip = remoteCommit('dev', 'gateway', 'echo sync > config/zz-web-sync.txt && git add -A && git commit -qm "web sync"');
      await open();
      await button('Configure versioning').click();
      await button('Sync now', drawer()).click();
      const got = await until(async () => onDisk('config/zz-web-sync.txt') && head() === tip, 40000);
      await api('POST', '/config-delivery', { mode: 'off', branch: 'main', intervalSeconds: 300 });
      return pass(got, `head=${head()} want ${tip} ${await toastText()}`);
    });

    await check('Configure versioning › Cancel saves nothing', async () => {
      const before = JSON.stringify((await remote()).delivery || null);
      await open();
      await button('Configure versioning').click();
      const d = drawer();
      await choose(d, 'How changes reach this gateway', 'Sync — replace (overwrites local edits)');
      await d.getByLabel('Branch', { exact: true }).fill('main');
      await d.getByLabel('Every (seconds, minimum 30)', { exact: true }).fill('1234');
      await cancelDrawer();
      const after = JSON.stringify((await remote()).delivery || null);
      return pass(after === before && !/replace/.test(after), `delivery ${before} → ${after}`);
    });

    await check('Configure versioning › Delivery refused by the policy is listed disabled and cannot be picked', async () => {
      const before = JSON.stringify((await remote()).delivery || null);
      const pol = await api('POST', '/policy', { deliveryModes: ['off', 'pull', 'runner'] });
      try {
        await open();
        await button('Configure versioning').click();
        const d = drawer();
        const box = d.getByRole('combobox', { name: 'How changes reach this gateway', exact: true });
        const was = (await box.innerText()).trim();
        await box.click();
        const opt = pg.getByRole('option', { name: 'Sync — replace (not allowed by policy)', exact: true });
        const disabled = (await opt.getAttribute('aria-disabled', { timeout: 10000 })) === 'true';
        await shot('versioning-policy-refused.png', { height: 640 });
        // Clicked anyway: a disabled option takes no pointer events, so force the click through.
        await still(opt);
        await opt.click({ force: true });
        await pg.keyboard.press('Escape');
        const now = (await box.innerText()).trim();
        await drawerSave();
        await sleep(3000);
        const after = JSON.stringify((await remote()).delivery || null);
        return pass(ok(pol) && disabled && now === was && !/replace/.test(after), `policy ${pol.status} disabled=${disabled} shown "${was}"→"${now}" delivery ${before}→${after}`);
      } finally {
        await api('POST', '/policy', {});
      }
    });

    // The Gateway history tab is folded into History (4.12.0): a commit's resources, their diff and
    // Restore this version are on a commit of the gateway repository's graph.
    await check('History › a gateway commit lists its resources', async () => {
      const { name, commit } = await holiday();
      await graph(undefined, commit.hash);
      await commitRow(commit.hash).locator('.gitcfg-graph-subject').click();
      const listed = await pg.locator('.gitcfg-commit-detail .gitcfg-files').getByRole('button', { name: new RegExp(name) }).first()
        .waitFor({ timeout: 15000 }).then(() => true, () => false);
      return pass(listed, `${name} not listed under ${commit.shortHash}`);
    });

    await check('History › a gateway commit\'s resource opens its diff', async () => {
      const { name, commit } = await holiday();
      const files = (await api('GET', '/commit-files?hash=' + commit.hash)).json.files || [];
      const f = files.find((x) => x.path.includes(name) && x.path.endsWith('config.json'));
      const want = (await api('GET', `/file-diff?hash=${commit.hash}&path=${q(f.path)}`)).json.new;
      await graph(undefined, commit.hash);
      await commitRow(commit.hash).locator('.gitcfg-graph-subject').click();
      await pg.locator('.gitcfg-commit-detail .gitcfg-files').getByRole('button', { name: new RegExp(name) }).first().click();
      const shown = await diffSide(pg.locator('.gitcfg-commit-detail'), 'new').catch(() => '');
      return pass(want && shown.trim() === want.trim() && /repeatAnnually/.test(shown), `shown ${shown.length} chars, want ${(want || '').length}`);
    });

    await check('History › right-click › Restore this version… brings a deleted resource back, as a new commit on the branch', async () => {
      const { name, commit } = await holiday();
      // Another resource's commit in between: a delete straight after the add folds into it
      // (the auto-committer's fold window), and the commit to restore would be gone.
      await holiday();
      const del = await delHoliday(name);
      const gone = await until(async () => !onDisk(HOL(name)), 20000);
      await until(async () => (await topCommit()).hash !== commit.hash, 40000);
      await waitSettled();
      const before = head();
      await graph(undefined, commit.hash);
      await rowMenu(commit.hash, 'Restore this version…');
      await confirm('Restore');
      const back = await until(async () => onDisk(HOL(name)), 30000);
      // A new commit: HEAD moves on from the old tip, which is still in the branch (nothing rewritten).
      const moved = await until(async () => (head() !== before ? head() : null), 20000, 500);
      const kept = cgit('.', `merge-base --is-ancestor ${before} HEAD && echo y || echo n`) === 'y';
      return pass(ok(del) && gone && back && !!moved && kept && branchOf() === 'main', `delete ${del.status} gone=${gone} back=${back} new commit ${moved || 'none'} (was ${before}) kept=${kept} branch=${branchOf()} ${await toastText()}`);
    });

    await check('History › Show older commits draws the next 200 (the Gateway history tab\'s Load older commits)', async () => {
      rsh(`docker exec -u 2003 ${E.CONTAINER} sh -c "cd ${DATA} && for i in \\$(seq 205); do git -c safe.directory='*' -c user.name=regtest -c user.email=r@example.com commit -q --allow-empty -m \\"web filler \\$i\\"; done"`);
      // What the graph draws: commits reachable from the branches, remote branches, tags and HEAD
      // (not the backup and stash refs --all would add).
      const total = +cgit('.', 'rev-list --count --branches --remotes --tags HEAD');
      await graph(undefined, head());
      const rows = pg.locator('.gitcfg-graph-rows li');
      const first = await until(async () => (await rows.count()) === 200, 20000, 500);
      await pg.getByRole('button', { name: 'Show older commits', exact: true }).click();
      const want = Math.min(total, 400);
      const got = await until(async () => (await rows.count()) === want, 30000, 500);
      // The oldest filler commit, beyond the first 200, is now drawn and can be clicked.
      const oldest = cgit('.', "log -1 --format=%H --grep='^web filler 1$'");
      const drawn = await commitRow(oldest).count();
      return pass(first && got && drawn === 1, `first 200=${!!first} after ${await rows.count()} want ${want} oldest filler drawn=${drawn}`);
    });

    await check('History › right-click › Restore this version… › Cancel changes nothing', async () => {
      const { name, commit } = await holiday();
      await holiday();
      const del = await delHoliday(name);
      const gone = await until(async () => !onDisk(HOL(name)), 20000);
      await graph(undefined, commit.hash);
      await rowMenu(commit.hash, 'Restore this version…');
      await button('Cancel', modal()).click();
      await sleep(5000);
      return pass(ok(del) && gone && !onDisk(HOL(name)), `delete ${del.status} gone=${gone}; after Cancel on disk=${onDisk(HOL(name))}`);
    });

    await inSync();

    // ── Graph tab (gateway repository) ──
    await check('History › double-click a branch only on the remote switches to it', async () => {
      remoteCommit('dev', 'gateway', 'git checkout -qb web-remote && echo r > config/zz-web-remote.txt && git add -A && git commit -qm "web remote branch"', 'git push -q origin web-remote');
      await api('POST', '/config-fetch', {});
      await graph();
      await dbl('remote', 'origin/web-remote');
      await confirm('Switch');
      const got = await until(async () => branchOf() === 'web-remote' && onDisk('config/zz-web-remote.txt'), 30000);
      return pass(got, `branch=${branchOf()} ${await toastText()}`);
    });

    await check('History › double-click a local branch switches to it (gateway repository)', async () => {
      if (branchOf() === 'main') await api('POST', '/branch-checkout', { repo: 'config', branch: 'web-remote' });
      await graph();
      await dbl('local', 'main');
      await confirm('Switch');
      const got = await until(async () => branchOf() === 'main', 30000);
      return pass(got, `branch=${branchOf()} ${await toastText()}`);
    });

    await check('History › Switch on a local branch row switches to it (gateway repository); Switch on a remote-only row makes a tracking branch', async () => {
      if (branchOf() === 'main') await api('POST', '/branch-checkout', { repo: 'config', branch: 'web-remote' });
      await graph();
      await button('Switch to main', side('local', 'main')).click();
      await confirm('Switch');
      const local = await until(async () => branchOf() === 'main', 30000);
      remoteCommit('dev', 'gateway', `git checkout -qb web-sw-${RUN} && echo s > config/zz-web-sw-${RUN}.txt && git add -A && git commit -qm "web switch button"`, `git push -q origin web-sw-${RUN}`);
      await api('POST', '/config-fetch', {});
      await graph();
      await button(`Switch to origin/web-sw-${RUN}`, side('remote', `origin/web-sw-${RUN}`)).click();
      await confirm('Switch');
      const tracked = await until(async () => branchOf() === `web-sw-${RUN}` && onDisk(`config/zz-web-sw-${RUN}.txt`)
        && cgit('.', `rev-parse --abbrev-ref web-sw-${RUN}@{upstream}`) === `origin/web-sw-${RUN}`, 30000);
      // Back on main, as the double-click check before this one left it, for the checks after.
      await api('POST', '/branch-checkout', { repo: 'config', branch: 'main' });
      return pass(local && tracked, `local=${!!local} tracked=${!!tracked} branch=${branchOf()} ${await toastText()}`);
    });

    await check('History › a branch label in the graph switches to it', async () => {
      await graph();
      await pg.locator('button.gitcfg-ref', { hasText: /^web-remote$/ }).first().click();
      await confirm('Switch');
      const got = await until(async () => branchOf() === 'web-remote', 30000);
      await api('POST', '/branch-checkout', { repo: 'config', branch: 'main' });
      return pass(got, `branch=${branchOf()}`);
    });

    await check('History › Switch to a branch with no history in common is refused and deletes nothing', async () => {
      // As a branch cut from an empty remote: switching the gateway to it made Ignition delete
      // every resource and the never-versioned users.json and config/local with them.
      const users = 'config/resources/core/ignition/user-source/default/users.json';
      const before = { users: onDisk(users), local: onDisk('config/local'), head: head() };
      remoteCommit('dev', 'gateway', 'git checkout -q --orphan web-orphan && git rm -rqf . && echo o > README.md && git add -A && git commit -qm "web orphan"', 'git push -q origin web-orphan');
      await api('POST', '/config-fetch', {});
      await graph();
      await dbl('remote', 'origin/web-orphan');
      await confirm('Switch');
      const refused = await pg.getByText(/shares no history/).first().waitFor({ timeout: 30000 }).then(() => true, () => false);
      const after = { users: onDisk(users), local: onDisk('config/local'), head: head(), branch: branchOf() };
      srv(`git -C ${D}/dev/gateway.git branch -qD web-orphan`);
      await api('POST', '/config-fetch', {});
      return pass(refused && before.users && before.local && after.users && after.local
        && after.head === before.head && after.branch === 'main', `before=${JSON.stringify(before)} after=${JSON.stringify(after)} ${await toastText()}`);
    });

    await check('History › Delete a merged branch', async () => {
      cgit('.', 'branch -f web-merged HEAD');
      await graph();
      await button('Delete', side('local', 'web-merged')).click();
      await confirm('Delete');
      const gone = await until(async () => cgit('.', 'branch --list web-merged') === '', 20000);
      return pass(gone, 'web-merged still there');
    });

    await check('History › Delete anyway removes an unmerged branch', async () => {
      const tree = cgit('.', 'rev-parse HEAD^{tree}');
      const c = cgit('.', `commit-tree ${tree} -p HEAD -m "web unmerged"`);
      cgit('.', `branch -f web-unmerged ${c}`);
      await graph();
      await button('Delete', side('local', 'web-unmerged')).click();
      await confirm('Delete');
      const anyway = modal().filter({ hasText: 'Delete web-unmerged anyway?' });
      await anyway.waitFor({ timeout: 15000 });
      const shown = await shownIn(anyway);
      const still = cgit('.', 'branch --list web-unmerged') !== '';
      await confirm('Delete anyway');
      const gone = await until(async () => cgit('.', 'branch --list web-unmerged') === '', 20000);
      const last = await lastShows('git branch -D web-unmerged');
      return pass(still && gone && shown === 'git branch -D web-unmerged' && last,
        `kept after first ask=${still} gone=${gone} shown "${shown}" last "${await lastLine().innerText().catch(() => '')}"`);
    });

    await check('History › Switch › Cancel stays on the branch', async () => {
      remoteCommit('dev', 'gateway', 'git checkout -qb web-nocheckout && echo n > config/zz-web-nocheckout.txt && git add -A && git commit -qm "web no checkout"', 'git push -q origin web-nocheckout');
      await api('POST', '/config-fetch', {});
      const before = { head: head(), branch: branchOf() };
      await graph();
      await dbl('remote', 'origin/web-nocheckout');
      await cancelModal();
      const local = cgit('.', 'branch --list web-nocheckout');
      return pass(head() === before.head && branchOf() === before.branch && local === '' && !onDisk('config/zz-web-nocheckout.txt'),
        `before=${JSON.stringify(before)} now ${branchOf()} ${head()} local=${local}`);
    });

    await check('History › Delete › Cancel keeps the branch', async () => {
      cgit('.', 'branch -f web-keep HEAD');
      await graph();
      await button('Delete', side('local', 'web-keep')).click();
      await cancelModal();
      const kept = cgit('.', 'branch --list web-keep') !== '';
      if (kept) cgit('.', 'branch -D web-keep');
      return pass(kept, 'web-keep was deleted');
    });

    await check('History › Delete anyway? › Keep it keeps the unmerged branch', async () => {
      const tree = cgit('.', 'rev-parse HEAD^{tree}');
      const c = cgit('.', `commit-tree ${tree} -p HEAD -m "web keep unmerged"`);
      cgit('.', `branch -f web-keep2 ${c}`);
      await graph();
      await button('Delete', side('local', 'web-keep2')).click();
      await confirm('Delete');
      await modal().getByText('Delete web-keep2 anyway?').waitFor({ timeout: 15000 });
      await cancelModal('Keep it');
      const at = rsh(`docker exec -u 2003 ${E.CONTAINER} git -c safe.directory='*' -C ${DATA} rev-parse --verify -q refs/heads/web-keep2 || true`);
      if (at) cgit('.', 'branch -D web-keep2');
      return pass(at === c, `web-keep2 at "${at}", want ${c}`);
    });

    await check('History › Merge this branch in', async () => {
      await inSync();
      const tip = remoteCommit('dev', 'gateway', 'git checkout -qb web-feature && echo m > config/zz-web-merge.txt && git add -A && git commit -qm "web feature"', 'git push -q origin web-feature');
      await api('POST', '/config-fetch', {});
      await waitSettled();
      const before = head();
      const want = 'git fetch origin web-feature\ngit merge origin/web-feature';
      await open('History');
      await choose(pg, 'Merge into main from', 'origin/web-feature');
      await button('Merge this branch in').click();
      const got = await until(async () => onDisk('config/zz-web-merge.txt'), 30000);
      const anc = rsh(`docker exec -u 2003 ${E.CONTAINER} git -c safe.directory='*' -C ${DATA} merge-base --is-ancestor ${tip} HEAD && echo y || echo n`);
      const last = await lastShows(want);
      // git running it in a clone of the repository as it was, its origin a bare holding the copy of
      // web-feature the gateway fetched: the same tree and parents as the gateway's HEAD.
      const eqo = `/tmp/eqo-${RUN}`;
      const eqm = `/tmp/eqm-${RUN}`;
      // set -e: a failed set-up must stop before the shown command could run anywhere but the clone.
      const git = inGw(`set -e
g() { git -c safe.directory='*' "$@"; }
rm -rf ${eqo} ${eqm}
g init -q --bare ${eqo}
g -C ${DATA} push -q ${eqo} refs/remotes/origin/web-feature:refs/heads/web-feature
g clone -q -n ${DATA} ${eqm}
cd ${eqm}
g checkout -q -B main ${before}
g remote set-url origin ${eqo}
export GIT_AUTHOR_NAME=eq GIT_AUTHOR_EMAIL=eq@example.com GIT_COMMITTER_NAME=eq GIT_COMMITTER_EMAIL=eq@example.com
if ( ${want.split('\n').join(' && ')} ) >/dev/null 2>&1; then echo rc=0; else echo rc=$?; fi
g rev-parse 'HEAD^{tree}'
g log -1 --format=%P
cd /
rm -rf ${eqo} ${eqm}`);
      const page = ['rc=0', cgit('.', "rev-parse 'HEAD^{tree}'"), cgit('.', 'log -1 --format=%P')].join('\n');
      return pass(got && anc === 'y' && branchOf() === 'main' && last && git === page,
        `file=${got} ancestor=${anc} last "${await lastLine().innerText().catch(() => '')}" want "${want}"; git [${git.replace(/\n/g, ' | ')}] page [${page.replace(/\n/g, ' | ')}] ${await toastText()}`);
    });

    await check('History › toolbar Push (gateway repository) pushes the branch and a new tag as writer', async () => {
      await inSync();
      await holiday();
      // Nothing pending, so the push is the whole command (no commit of pending changes first).
      await waitSettled();
      const local = head();
      cgit('.', `tag web-cfg-tag-${RUN}`);
      const br = branchOf();
      const { branch: up } = await upstreamOf();
      const remoteTags = () => srv(`git -C ${D}/dev/gateway.git for-each-ref --format='%(refname:short)' refs/tags`).split('\n').filter(Boolean);
      const tagsBefore = new Set(remoteTags());
      await graph(undefined, local);
      const n = logLines().length;
      await toolbar().getByRole('button', { name: /^Push/ }).click();
      await confirm('Push');
      const pushed = await until(async () => bareRev('dev', 'gateway', 'refs/heads/main') === local
        && bareRev('dev', 'gateway', `refs/tags/web-cfg-tag-${RUN}`) === local, 30000);
      const lines = newLog(n);
      // The last action names each tag the remote received, after the branch.
      const head4 = `git push origin ${br === up ? br : `${br}:${up}`}`;
      const sent = remoteTags().filter((x) => !tagsBefore.has(x)).sort();
      await until(async () => (await lastLine().innerText().catch(() => '')).trim().startsWith(head4 + ' '), 20000, 300);
      const words = (await lastLine().innerText().catch(() => '')).trim().split(' ');
      const named = words.slice(4).sort();
      return pass(pushed && lines.some((l) => /-dev writer POST .*gateway.*git-receive-pack 200/.test(l))
        && words.slice(0, 4).join(' ') === head4 && JSON.stringify(named) === JSON.stringify(sent) && sent.includes(`web-cfg-tag-${RUN}`),
        `remote main=${bareRev('dev', 'gateway', 'refs/heads/main')} local=${local} tag=${bareRev('dev', 'gateway', `refs/tags/web-cfg-tag-${RUN}`)}; last "${words.join(' ')}" want "${head4}" + ${JSON.stringify(sent)} ${await toastText()}`);
    });

    await check('History › toolbar Push (gateway repository) with a change still pending shows git add -A and git commit before the push, and pushes that commit', async () => {
      await inSync();
      await waitSettled();
      // A long quiet period keeps the auto-commit off the new holiday, so it is still pending at the push.
      const pol = await api('POST', '/policy', { commitQuietSeconds: 300 });
      try {
        // The policy save commits itself ("Git policy changed"); that commit can land after the
        // reply, so the pending holiday is measured from it.
        await until(async () => cgit('.', 'log -1 --format=%s') === 'Git policy changed' && (await remote()).pending === 0, 20000, 500);
        const before = head();
        const name = `web-pending-${RUN}`;
        const r = await plat('POST', '/resources/ignition/holiday', [{ name, enabled: true, config: { date: '2026-12-26T00:00:00Z', repeatAnnually: true } }]);
        const waiting = await until(async () => (await remote()).pending >= 1, 20000, 500);
        const br = branchOf();
        const { branch: up } = await upstreamOf();
        const push = `git push origin ${br === up ? br : `${br}:${up}`}`;
        const want = `git add -A\ngit commit -m 'Config changes before remote sync'\n${push}`;
        await graph(undefined, before);
        await toolbar().getByRole('button', { name: /^Push/ }).click();
        const shown = await shownIn(modal()).catch(() => '');
        await confirm('Push');
        // The policy commit is local only, so the remote is behind before; done when it has the new head.
        const pushed = await until(async () => { const t = bareRev('dev', 'gateway', 'refs/heads/main'); return t && t !== before && t === head() ? t : null; }, 30000);
        const local = head();
        const msg = cgit('.', 'log -1 --format=%s');
        const parent = cgit('.', 'rev-parse HEAD^');
        const inTree = cgit('.', `ls-tree -r --name-only HEAD -- ${HOL(name)}`) !== '';
        const last = await lastShows(want);
        return pass(ok(pol) && ok(r) && waiting && shown === want && pushed === local && parent === before
          && msg === 'Config changes before remote sync' && inTree && last,
          `policy=${pol.status} holiday=${r.status} pending=${waiting} dialog [${shown.replace(/\n/g, ' | ')}] want [${want.replace(/\n/g, ' | ')}]; remote=${pushed} local=${local} parent ok=${parent === before} msg "${msg}" inTree=${inTree}; log [${cgit('.', 'log -4 --format=%h:%s').replace(/\n/g, ' | ')}]; last "${await lastLine().innerText().catch(() => '')}" ${await toastText()}`);
      } finally {
        await api('POST', '/policy', {});
        await waitSettled();
      }
    });

    await check('History › toolbar Fetch (gateway repository) shows ↓1 and changes no files; Pull brings the commit in and draws it', async () => {
      await inSync();
      const tip = remoteCommit('dev', 'gateway', `echo t > config/zz-web-tb-${RUN}.txt && git add -A && git commit -qm "web toolbar ${RUN}"`);
      await graph(undefined, head());
      await button('Fetch', toolbar()).click();
      const shown = await until(async () => (await aheadBehind()) === '↑0 ↓1', 30000, 500);
      const fetched = cgit('.', 'rev-parse refs/remotes/origin/main') === tip && !onDisk(`config/zz-web-tb-${RUN}.txt`);
      const lastFetch = await lastShows('git fetch --prune origin');
      const wantPull = await pullText();
      await toolbar().getByRole('button', { name: /^Pull/ }).click();
      const pulled = await until(async () => onDisk(`config/zz-web-tb-${RUN}.txt`), 30000);
      const drawn = await commitRow(tip).first().waitFor({ timeout: 20000 }).then(() => true, () => false);
      const after = await until(async () => (await aheadBehind()) === '↑0 ↓0', 15000, 500);
      const lastPull = await lastShows(wantPull);
      return pass(shown && fetched && pulled && drawn && after && lastFetch && lastPull,
        `↑↓ after Fetch "${await aheadBehind()}" (${!!shown}); origin/main ${cgit('.', 'rev-parse refs/remotes/origin/main')} want ${tip}, file before pull=${!fetched}; pulled=${pulled} drawn=${drawn} ↑↓ after=${!!after}; last after Fetch ${!!lastFetch}, after Pull "${await lastLine().innerText().catch(() => '')}" want "${wantPull}" ${await toastText()}`);
    });

    await check('History › Conflicts (gateway repository) › toolbar Pull refused into the Conflicts state with the file; Resolve conflicts…, Take theirs on a holiday and Finish merge commit as the signed-in user and the gateway loads the incoming holiday', async () => {
      await inSync();
      const { name } = await holiday();
      await api('POST', '/push', {});
      const HP = `${HOL(name)}/config.json`;
      const cfg0 = cgit('.', `show HEAD:${HP}`);
      const tip = remoteFiles('dev', 'gateway', { [HP]: cfg0.replace(/2026-12-24/, '2026-11-01') }, `web cfg theirs ${RUN}`);
      const ours = commitFiles('.', { [HP]: cfg0.replace(/2026-12-24/, '2026-11-02') }, `web cfg ours ${RUN}`);
      await api('POST', '/config-fetch', {});
      await graph(undefined, ours);
      const wantPull = await pullText();
      const { said, listed } = await pullToResolve(toolbar().getByRole('button', { name: /^Pull/ }));
      const cmds = { pull: !!(await lastShows(wantPull)) };
      const theirs = takeText(unmergedIn('.', HOL(name)), 'theirs');
      const took = await takeSide(HOL(name), 'Take theirs');
      cmds.theirs = !!(await lastShows(theirs));
      await button('Finish merge', conflicts()).click();
      const { h: m } = await movedOff('.', ours);
      cmds.finish = !!(await lastShows('git commit --no-edit'));
      const done = m ? { parents: parentsOf('.', m).join(',') === `${ours},${tip}`, meta: metaOf('.', m), disk: /2026-11-01/.test(dexec(`cat ${DATA}/${HP}`)) } : {};
      const loaded = await until(async () => /2026-11-01/.test(JSON.stringify((await plat('GET', `/resources/find/ignition/holiday/${name}`)).json)), 30000, 1000);
      await delHoliday(name);
      await inSync();
      return pass(said && said.includes(HP) && listed && took && m && done.parents && done.meta === 'admin|Merge origin/main' && done.disk && loaded
        && cmds.pull && cmds.theirs && cmds.finish,
        `said "${(said || '').replace(/\n/g, ' ')}" listed=${listed} took=${took} merge ${m} ${JSON.stringify(done)} loaded=${!!loaded}; last action ${JSON.stringify(cmds)} want "${wantPull}", "${theirs}", "git commit --no-edit" ${await toastText()}`);
    });

    await check('History › Open pull request opens the host\'s compare page', async () => {
      // A GitHub-shaped remote (owner/repo) on a host the policy names as GitHub.
      srv(`ln -sfn . ${D}/dev/web`);
      const synced = await inSync();
      await ensureRemote(`${SRV.dev}/web/gateway.git`);
      // A branch cut from an empty remote holds no config at all: switching the gateway to it makes
      // Ignition delete every resource, never-versioned files (users.json) included.
      if (!synced || bareRev('dev', 'gateway', 'main') !== synced) throw new Error('the remote main is not the gateway\'s; not cutting a branch from it');
      remoteCommit('dev', 'gateway', 'git checkout -qb web-pr && echo p > config/zz-web-pr.txt && git add -A && git commit -qm "web pr subject"', 'git push -q origin web-pr');
      await api('POST', '/config-fetch', {});
      await api('POST', '/branch-checkout', { repo: 'config', branch: 'origin/web-pr' });
      // After the checkout: the policy is versioned config, so the branch's own copy replaces it.
      const pol = await api('POST', '/policy', { githubHosts: [BR] });
      await open('History');
      const compare = (await api('GET', '/branch-graph?repo=config')).json.compare;
      let url = '';
      try {
        // The host is not a real GitHub: answer its page here, so the popup keeps the URL it was sent to.
        await pg.context().route(`https://${BR}/**`, (r) => r.fulfill({ contentType: 'text/html', body: 'compare' }));
        const [pop] = await Promise.all([pg.waitForEvent('popup', { timeout: 15000 }), button('Open pull request').click()]);
        await pop.waitForLoadState().catch(() => {});
        url = pop.url();
        await pop.close();
      } catch (e) { url = `no popup (policy ${pol.status} ${pol.text.slice(0, 100)}; compare ${JSON.stringify(compare)})`; }
      await api('POST', '/branch-checkout', { repo: 'config', branch: 'main' });
      await api('POST', '/policy', {});
      await ensureRemote();
      return pass(url.startsWith(`https://${BR}/web/gateway/compare/main...web-pr?expand=1&title=web%20pr%20subject`) ||
        url.startsWith(`https://${BR}/web/gateway/compare/main...web-pr?expand=1&title=web+pr+subject`), url);
    });

    await check('History › Set up pull request status opens Credentials', async () => {
      await open('History');
      await pg.getByRole('button', { name: 'Set up pull request status' }).click();
      return pass(await until(async () => tabSelected('Credentials'), 5000, 300), 'Credentials tab not selected');
    });

    await check('History › ? shows the branch actions help', async () => {
      await open('History');
      await pg.getByRole('button', { name: 'About branch actions' }).click();
      return pass(await pg.getByText(/is not a branch switcher/).first().isVisible(), 'help not shown');
    });

    await check('History › right-click › Create branch here… with Check out after creating switches the gateway to it', async () => {
      const at = head();
      await graph('Gateway repository', at);
      await rowMenu(at, 'Create branch here…');
      await fillCreate(`web-here-${RUN}`, { checkout: true, submit: 'Create branch' });
      // The same confirm as a double-click, then the switch.
      await modal().getByText(`Switch to web-here-${RUN}`).waitFor({ timeout: 15000 });
      await confirm('Switch');
      const got = await until(async () => branchOf() === `web-here-${RUN}`, 30000);
      await until(async () => (await rowLabels(at)).includes(`HEAD › web-here-${RUN}`), 15000, 500);
      const labels = await rowLabels(at);
      const ref = refAt('.', `refs/heads/web-here-${RUN}`);
      await api('POST', '/branch-checkout', { repo: 'config', branch: 'main' });
      cgit('.', `branch -D web-here-${RUN}`);
      return pass(got && ref === at && labels.includes(`HEAD › web-here-${RUN}`), `branch=${got} ref=${ref} want ${at} labels=${JSON.stringify(labels)} ${await toastText()}`);
    });

    // ── Projects tab ──
    await check('Projects › Edit › version a project local-only', async () => {
      await open('Projects');
      await button('Edit', row(PB)).click();
      await drawer().getByLabel('Put this project under version control').check();
      await drawerSave();
      const p = await until(async () => { const x = await project(PB); return x && x.versioned ? x : null; }, 30000);
      return pass(p && !p.remoteUrl && onDisk(`projects/${PB}/.git`), `${JSON.stringify(p || {}).slice(0, 200)} ${await toastText()}`);
    });

    await check('History › Set this project\'s remote opens the Projects tab', async () => {
      await graph(PB, head(`projects/${PB}`));
      await button('Set this project\'s remote').click();
      return pass(await until(async () => tabSelected('Projects'), 5000, 300), 'Projects tab not selected');
    });

    await check('History › a project with no remote: Fetch, Pull and Push… are disabled and say why', async () => {
      await graph(PB, head(`projects/${PB}`));
      const tb = toolbar();
      const off = [];
      for (const b of ['Fetch', 'Pull', 'Push…']) off.push(await button(b, tb).isDisabled());
      const note = await tb.getByRole('note').innerText().catch(() => '');
      return pass(off.every(Boolean) && /No remote is set for this project/.test(note), `disabled ${JSON.stringify(off)} note "${note}"`);
    });

    await check('Projects › Edit › a repository URL on an unversioned project warns that a remote with commits replaces its files, a copy of the folder kept first every time', async () => {
      await open('Projects');
      await button('Edit', row(PA)).click();
      const d = drawer();
      await d.getByLabel('Put this project under version control').check();
      const note = () => d.getByRole('note').filter({ hasText: 'already has commits' });
      const before = await note().count();
      await d.getByLabel('Repository URL — empty for a local-only repository').fill(`${SRV.dev}/example-a.git`);
      const text = await note().innerText().catch(() => '');
      await d.getByLabel('Repository URL — empty for a local-only repository').fill('');
      const after = await note().count();
      await cancelDrawer();
      const p = await project(PA);
      return pass(before === 0 && after === 0 && text.includes(`${PA}'s files are replaced by the remote's`)
        && text.includes(`every time, a copy of the project folder is kept on the gateway in var/git-release/kept/${PA}/<time>, for 7 days`) && p && !p.versioned,
      `before=${before} after=${after} note="${text}" versioned=${p && p.versioned}`);
    });

    await check('Projects › Edit › version a project with a remote and credential', async () => {
      const n = logLines().length;
      await open('Projects');
      await button('Edit', row(PA)).click();
      const d = drawer();
      await d.getByLabel('Put this project under version control').check();
      await d.getByLabel('Repository URL — empty for a local-only repository').fill(`${SRV.dev}/example-a.git`);
      await choose(d, 'Credential', `HTTPS — ${WRITER}`);
      await drawerSave();
      // The drawer closes when the clone is done. .git exists from its first step, so "versioned"
      // alone can be read before the repository has a commit.
      const closed = await d.waitFor({ state: 'hidden', timeout: 60000 }).then(() => true, () => false);
      const p = await until(async () => { const x = await project(PA); return x && x.versioned ? x : null; }, 5000);
      const lines = newLog(n);
      return pass(closed && p && p.remoteUrl === `${SRV.dev}/example-a.git` && p.credentialId === id.writer
        && head(`projects/${PA}`) === bareRev('dev', 'example-a', 'main') && lines.some((l) => /-dev writer .*example-a.*upload-pack 200/.test(l)),
      `${JSON.stringify(p || {}).slice(0, 250)} ${await toastText()}`);
    });

    await check('Projects › Edit › change a project\'s remote URL and credential', async () => {
      await open('Projects');
      await button('Edit', row(PB)).click();
      const d = drawer();
      await d.getByLabel('Repository URL', { exact: true }).fill(`${SRV.dev}/example-b.git`);
      await choose(d, 'Credential', `HTTPS — ${BR} — reader`);
      await drawerSave();
      const p = await until(async () => { const x = await project(PB); return x && x.remoteUrl && x.credentialId === id.reader ? x : null; }, 20000);
      const url = cgit(`projects/${PB}`, 'remote get-url origin');
      return pass(p && url === `${SRV.dev}/example-b.git`, `${JSON.stringify(await project(PB)).slice(0, 250)} url=${url}`);
    });

    await check('Projects › Edit › Cancel keeps the remote URL', async () => {
      const before = await project(PB);
      await open('Projects');
      await button('Edit', row(PB)).click();
      await drawer().getByLabel('Repository URL', { exact: true }).fill(`${SRV.dev}/example-a.git`);
      await cancelDrawer();
      const p = await project(PB);
      const url = cgit(`projects/${PB}`, 'remote get-url origin');
      return pass(p.remoteUrl === before.remoteUrl && url === `${SRV.dev}/example-b.git`, `record ${before.remoteUrl}→${p.remoteUrl} origin=${url}`);
    });

    await check('Projects › Edit › Delivery: Sync — pull with branch, interval and user', async () => {
      await open('Projects');
      await button('Edit', row(PA)).click();
      const d = drawer();
      await d.getByRole('tab', { name: 'Delivery' }).click();
      await choose(d, 'How changes reach this project', 'Sync — pull');
      await d.getByLabel('Branch', { exact: true }).fill('main');
      await d.getByLabel('Every (seconds, minimum 30)', { exact: true }).fill('3600');
      await d.locator('#gitcfg-field-authenticate-as').fill('admin');
      await shot('versioning-project-drawer.png', { height: 1100 });
      await drawerSave();
      const p = await until(async () => { const x = await project(PA); return x.delivery === 'sync-pull' ? x : null; }, 20000);
      return pass(p && p.syncBranch === 'main' && p.syncIntervalSeconds === 3600 && p.syncUser === 'admin', `${JSON.stringify(await project(PA)).slice(0, 300)} ${await toastText()}`);
    });

    await check('Projects › Edit › Authenticate as another user is refused and saves nothing', async () => {
      const before = await project(PA);
      await open('Projects');
      await button('Edit', row(PA)).click();
      const d = drawer();
      await d.getByRole('tab', { name: 'Delivery' }).click();
      await d.getByLabel('Every (seconds, minimum 30)', { exact: true }).fill('1800');
      await d.locator('#gitcfg-field-authenticate-as').fill('web-someone-else');
      await drawerSave();
      // The refusal names the user the field held; the record keeps its interval and user.
      const said = await until(async () => /web-someone-else/.test(await pg.locator('body').innerText()), 15000, 500);
      const p = await project(PA);
      return pass(before.delivery === 'sync-pull' && said && p.syncIntervalSeconds === before.syncIntervalSeconds && p.syncUser === before.syncUser,
        `refusal shown=${said}; interval ${before.syncIntervalSeconds}→${p.syncIntervalSeconds} user ${before.syncUser}→${p.syncUser} ${await toastText()}`);
    });

    await check('Projects › Sync now pulls the project\'s branch', async () => {
      if ((await project(PA)).delivery !== 'sync-pull') {
        await api('POST', '/delivery', { project: PA, delivery: 'sync-pull', branch: 'main', intervalSeconds: 3600 });
      }
      remoteCommit('dev', 'example-a', `printf "def hello():\\n\\treturn 'web-sync-${RUN}'\\n" > ${h.CODE} && git commit -qam "web sync"`);
      await open('Projects');
      await button('Sync now', row(PA)).click();
      const got = await until(async () => dexec(`cat ${DATA}/projects/${PA}/${h.CODE}`).includes(`web-sync-${RUN}`), 30000);
      await shot('versioning-projects.png');
      return pass(got, `code.py=${dexec(`cat ${DATA}/projects/${PA}/${h.CODE}`).slice(0, 80)} ${await toastText()}`);
    });

    await check('Projects › Edit › Sync — replace with project properties taken from the branch', async () => {
      await open('Projects');
      await button('Edit', row(PA)).click();
      const d = drawer();
      await d.getByRole('tab', { name: 'Delivery' }).click();
      await choose(d, 'How changes reach this project', 'Sync — replace (overwrites local edits)');
      await d.locator('label.gitcfg-check', { hasText: 'Keep this gateway' }).locator('input').uncheck();
      await drawerSave();
      const p = await until(async () => { const x = await project(PA); return x.delivery === 'sync-replace' ? x : null; }, 20000);
      await api('POST', '/delivery', { project: PA, delivery: 'off' });
      return pass(p && p.keepProjectProperties === false, JSON.stringify(p || {}).slice(0, 300));
    });

    await check('Projects › Edit › Runner — release: Keep this gateway\'s project properties unticked takes them from the release', async () => {
      const PROPS = `projects/${PB}/ignition/global-props/data.bin`;
      const fx = (n) => path.join(__dirname, '../../gateway/src/test/resources/global-props', n);
      const md5 = () => dexec(`md5sum ${DATA}/${PROPS} | cut -c1-32`);
      // The gateway's properties name no identity provider; the release's name 'default'.
      rsh(`docker exec -u 0 ${E.CONTAINER} mkdir -p ${DATA}/projects/${PB}/ignition/global-props
echo ${fs.readFileSync(fx('no-idp.bin')).toString('base64')} | base64 -d | docker exec -i -u 0 ${E.CONTAINER} sh -c 'cat > ${DATA}/${PROPS}'
docker exec -u 0 ${E.CONTAINER} chown -R 2003:2003 ${DATA}/projects/${PB}/ignition`);
      const ours = md5();
      const theirs = require('crypto').createHash('md5').update(fs.readFileSync(fx('idp-default.bin'))).digest('hex');
      const zipFile = path.join(E.STATE_DIR, 'web-release.zip');
      const z = spawnSync('python3', ['-I', '-c', `
import os, sys, zipfile
src, out, props = sys.argv[1:4]
with zipfile.ZipFile(out, 'w') as z:
    for d, _, fs in os.walk(src):
        for f in fs:
            p = os.path.join(d, f); z.write(p, os.path.relpath(p, src))
    z.write(props, 'ignition/global-props/data.bin')
`, path.join(__dirname, 'fixtures', 'Example_B'), zipFile, fx('idp-default.bin')], { encoding: 'utf8' });
      if (z.status !== 0) throw new Error('zip: ' + z.stderr);
      const runnerWas = (await api('GET', '/definition?type=runner&collection=core')).json.enabled === true;
      const tok = (await api('POST', '/runner', { enabled: true, generateToken: true })).json.token;
      try {
        await open('Projects');
        await button('Edit', row(PB)).click();
        const d = drawer();
        await d.getByRole('tab', { name: 'Delivery' }).click();
        await choose(d, 'How changes reach this project', 'Runner — release');
        await d.locator('label.gitcfg-check', { hasText: 'Keep this gateway' }).locator('input').uncheck();
        await drawerSave();
        const p = await until(async () => { const x = await project(PB); return x.delivery === 'runner-release' ? x : null; }, 20000);
        const r = await h.call('POST', `${GW}/data/git-config/runner-release?project=${PB}&version=1.0.1`, fs.readFileSync(zipFile),
          { Authorization: 'Bearer ' + tok, 'Content-Type': 'application/zip' });
        const took = md5();
        return pass(p && p.keepProjectProperties === false && ok(r) && took === theirs && took !== ours,
          `keep=${p && p.keepProjectProperties} release ${r.status} ${r.text.slice(0, 120)} data.bin ${ours}→${took} (release ${theirs}) ${await toastText()}`);
      } finally {
        await api('POST', '/delivery', { project: PB, delivery: 'off', keepProjectProperties: true });
        await api('POST', '/runner', { enabled: runnerWas, clearToken: true });
        // A release leaves its files uncommitted, and a dirty project refuses the later layout switch.
        cgit(`projects/${PB}`, 'add -A');
        cgit(`projects/${PB}`, 'commit -q --allow-empty -m "web release"');
      }
    });

    await check('Projects › Edit › Delivery refused by the policy is listed disabled and cannot be picked', async () => {
      const before = (await project(PA)).delivery;
      const pol = await api('POST', '/policy', { deliveryModes: ['off', 'pull', 'runner'] });
      try {
        await open('Projects');
        await button('Edit', row(PA)).click();
        const d = drawer();
        await d.getByRole('tab', { name: 'Delivery' }).click();
        const box = d.getByRole('combobox', { name: 'How changes reach this project', exact: true });
        const was = (await box.innerText()).trim();
        await box.click();
        const opt = pg.getByRole('option', { name: 'Sync — replace (not allowed by policy)', exact: true });
        const disabled = (await opt.getAttribute('aria-disabled', { timeout: 10000 })) === 'true';
        // Clicked anyway: a disabled option takes no pointer events, so force the click through.
        await still(opt);
        await opt.click({ force: true });
        await pg.keyboard.press('Escape');
        const now = (await box.innerText()).trim();
        await drawerSave();
        await sleep(3000);
        const after = (await project(PA)).delivery;
        return pass(ok(pol) && disabled && now === was && after === before, `policy ${pol.status} disabled=${disabled} shown "${was}"→"${now}" delivery ${before}→${after}`);
      } finally {
        await api('POST', '/policy', {});
      }
    });

    await check('Projects › Edit › Images folder, then Snapshot images now', async () => {
      await open('Projects');
      await button('Edit', row(PA)).click();
      await choose(drawer(), 'Images folder this project versions', 'Builtin/icons/24');
      await drawerSave();
      const set = await until(async () => (await project(PA)).imagePrefix === 'Builtin/icons/24', 20000);
      await open('Projects');
      await button('Edit', row(PA)).click();
      await button('Snapshot images now', drawer()).click();
      const wrote = await until(async () => dexec(`find ${DATA}/projects/${PA} -name camera2.png | head -1`) !== '', 30000);
      const toast = await toastText();
      // The snapshot is left uncommitted; a dirty project refuses a branch or layout switch later on.
      dexec(`rm -rf ${DATA}/projects/${PA}/images`);
      return pass(set && wrote, `prefix=${(await project(PA)).imagePrefix} wrote=${wrote} ${toast}`);
    });

    // ── Graph tab on a project (Separate): two commits of its own, a tag, a stash ──
    const RA = `projects/${PA}`;
    const gc = {};
    await check('History › the repository picker loads the gateway repository, then a project', async () => {
      asGw(`cd ${DATA}/${RA} && mkdir -p web-graph/alpha && printf 'alpha one\n' > web-graph/alpha/data.txt`);
      cgit(RA, 'add web-graph');
      cgit(RA, `commit -qm "graph alpha ${RUN}" --author="Graph Author ${RUN} <ga@example.com>"`);
      gc.c1 = head(RA);
      asGw(`cd ${DATA}/${RA} && mkdir -p web-graph/beta-${RUN} && printf 'beta\n' > web-graph/beta-${RUN}/data.txt && printf 'alpha two\n' > web-graph/alpha/data.txt`);
      cgit(RA, 'add web-graph');
      cgit(RA, `commit -qm "graph beta ${RUN}"`);
      gc.c2 = head(RA);
      const gw = head();
      await graph('Gateway repository', gw);
      const cfgShown = await pg.locator(`.gitcfg-graph-rows li[data-sha="${gw}"]`).count();
      await choose(pg, 'Repository', PA);
      const projShown = await pg.locator(`.gitcfg-graph-rows li[data-sha="${gc.c2}"]`).first().waitFor({ timeout: 30000 }).then(() => true, () => false);
      const cfgGone = await pg.locator(`.gitcfg-graph-rows li[data-sha="${gw}"]`).count();
      return pass(cfgShown === 1 && projShown && cfgGone === 0, `config head shown=${cfgShown} project head shown=${projShown} config head after=${cfgGone}`);
    });

    // GAS-487: the graph's loading and error states once dropped the picker, so a repository whose
    // graph was slow or failed left no way to pick another. The routes only hold or fail the graph
    // read; the picker is clicked, and the outcome is the request it sends and the graph it draws.
    await check('Changes and History › the repository picker is there and switches repository while a graph loads and after one fails', async () => {
      const GLOB = '**/branch-graph?*';
      const picker = () => pg.getByRole('combobox', { name: 'Repository', exact: true });
      const pickerText = async () => (await picker().innerText().catch(() => '')).trim();
      const drawn = () => pg.locator('.gitcfg-branches').first();
      const out = {};
      if (!pg || pg.isClosed()) await open();
      for (const t of ['Changes', 'History']) {
        const o = (out[t] = {});
        // Loading: every graph read held until the end of this part.
        const held = [];
        const asked = [];
        const hold = (r) => { asked.push(r.request().url()); held.push(r); };
        await pg.route(GLOB, hold);
        try {
          await open(t);
          o.loadingPicker = await picker().waitFor({ timeout: 30000 }).then(() => true, () => false);
          o.loadingHeld = held.length > 0 && (await drawn().count()) === 0;
          if (o.loadingPicker) await choose(pg, 'Repository', PA);
          o.loadingAsked = !!(await until(async () => asked.some((u) => u.includes(`project=${encodeURIComponent(PA)}`)), 10000, 200));
          o.loadingShows = await pickerText();
          o.stillLoading = (await drawn().count()) === 0;
        } finally {
          await pg.unroute(GLOB, hold).catch(() => {});
          for (const r of held) await r.continue().catch(() => {});
        }
        o.loadedAfter = await drawn().waitFor({ timeout: 30000 }).then(() => true, () => false) && (await pickerText()) === PA;
        // Failed: every graph read answered with an error, then the picker used to leave it.
        const fail = (r) => r.fulfill({ status: 500, contentType: 'application/json', body: JSON.stringify({ error: `graph refused ${RUN}` }) });
        await pg.route(GLOB, fail);
        try {
          await open(t);
          o.errorShown = await pg.getByText(`graph refused ${RUN}`).first().waitFor({ timeout: 30000 }).then(() => true, () => false);
          o.errorPicker = await picker().isVisible().catch(() => false);
        } finally {
          await pg.unroute(GLOB, fail).catch(() => {});
        }
        if (o.errorPicker) await choose(pg, 'Repository', PA);
        o.errorAfter = await drawn().waitFor({ timeout: 30000 }).then(() => true, () => false) && (await pickerText()) === PA;
      }
      const ok = Object.values(out).every((o) => o.loadingPicker && o.loadingHeld && o.loadingAsked && o.loadingShows === PA
        && o.stillLoading && o.loadedAfter && o.errorShown && o.errorPicker && o.errorAfter);
      return pass(ok, JSON.stringify(out));
    });

    // The picker's menu opened while a graph loads stays open when the graph arrives, and the
    // repository picked in it is the one shown. The picker once moved in the page as the graph drew,
    // which closed the menu; on a large repository the load outlasted the click and History never
    // reached the project.
    await check('Changes and History › the repository picker\'s menu opened while a graph loads stays open when it arrives, and picks the repository', async () => {
      const GLOB = '**/branch-graph?*';
      const picker = () => pg.getByRole('combobox', { name: 'Repository', exact: true });
      const option = () => pg.getByRole('option', { name: PA, exact: true }).first();
      const drawn = () => pg.locator('.gitcfg-branches').first();
      // Where keyboard focus is: in the open menu, or on the Repository picker itself.
      const inMenu = () => pg.evaluate(() => !!document.activeElement?.closest('[role="listbox"]'));
      const onPicker = () => pg.evaluate(() => {
        const a = document.activeElement;
        return !!a && a.getAttribute('role') === 'combobox' && a.getAttribute('aria-label') === 'Repository';
      });
      const out = {};
      for (const t of ['Changes', 'History']) {
        const o = (out[t] = {});
        const held = [];
        const hold = (r) => held.push(r);
        await pg.route(GLOB, hold);
        try {
          await open(t);
          await picker().waitFor({ timeout: 30000 });
          o.held = (await until(async () => held.length > 0, 10000, 200)) === true && (await drawn().count()) === 0;
          await picker().click();
          o.openBefore = await option().waitFor({ timeout: 10000 }).then(() => true, () => false);
          o.focusBefore = await inMenu();
        } finally {
          await pg.unroute(GLOB, hold).catch(() => {});
          for (const r of held) await r.continue().catch(() => {});
        }
        o.drawn = await drawn().waitFor({ timeout: 30000 }).then(() => true, () => false);
        o.openAfter = await option().isVisible().catch(() => false);
        o.focusAfterLoad = await inMenu();
        const asked = pg.waitForRequest((r) => r.url().includes('branch-graph?') && r.url().includes(`project=${encodeURIComponent(PA)}`), { timeout: 15000 })
          .then(() => true, () => false);
        o.picked = o.openAfter && await option().click({ timeout: 5000 }).then(() => true, () => false);
        o.asked = await asked;
        o.shows = o.picked && await until(async () => (await picker().innerText().catch(() => '')).trim() === PA, 15000, 300) === true
          && (t === 'Changes' || await pg.locator(`.gitcfg-graph-rows li[data-sha="${gc.c2}"]`).first().waitFor({ timeout: 30000 }).then(() => true, () => false));
        // The pick redraws the tab for the new repository; focus stays on the picker, not the page's start.
        o.focusPicked = await onPicker();
        if (!o.picked) await pg.keyboard.press('Escape');
      }
      return pass(Object.values(out).every((o) => o.held && o.openBefore && o.focusBefore && o.drawn && o.openAfter && o.focusAfterLoad
        && o.picked && o.asked && o.shows && o.focusPicked), JSON.stringify(out));
    });

    for (const [field, label, text, want] of [
      ['message', 'Message', () => `graph alpha ${RUN}`, () => [gc.c1]],
      ['author', 'Author', () => `Graph Author ${RUN}`, () => [gc.c1]],
      ['SHA', 'SHA', () => gc.c2.slice(0, 12), () => [gc.c2]],
      ['resource', 'Resource', () => `beta-${RUN}`, () => [gc.c2]],
    ]) {
      await check(`History › search by ${field} shows exactly the commits that match`, async () => {
        await graph(PA, gc.c2);
        const r = await search(label, text());
        return pass(r.dimmedRest && JSON.stringify(r.lit) === JSON.stringify(want()), `matching=${JSON.stringify(r.lit)} want ${JSON.stringify(want())} rest dimmed=${r.dimmedRest}`);
      });
    }

    await check('History › the sidebar lists the branches, tags and stashes on disk', async () => {
      cgit(RA, `tag web-tag-${RUN} ${gc.c1}`);
      asGw(`printf 'stashed\n' > ${DATA}/${RA}/web-graph/alpha/data.txt`);
      cgit(RA, `stash push -q -m "web stash ${RUN}"`);
      const want = {
        local: cgit(RA, "for-each-ref --format='%(refname:short)' refs/heads").split('\n').filter(Boolean).sort(),
        remote: cgit(RA, "for-each-ref --format='%(refname:short)' refs/remotes").split('\n').filter((n) => n && !/\/HEAD$|^origin$/.test(n)).sort(),
        tag: cgit(RA, "for-each-ref --format='%(refname:short)' refs/tags").split('\n').filter(Boolean).sort(),
        stash: cgit(RA, "stash list --format='%gs'").split('\n').filter(Boolean),
      };
      await graph(PA, gc.c2);
      const got = { local: (await sideNames('local')).sort(), remote: (await sideNames('remote')).sort(), tag: (await sideNames('tag')).sort(),
        stash: await pg.locator('.gitcfg-side li[data-ref^="stash:"] .gitcfg-side-name').allInnerTexts() };
      cgit(RA, 'stash drop -q');
      const same = (a, b) => JSON.stringify(a) === JSON.stringify(b);
      return pass(same(got.local, want.local) && same(got.remote, want.remote) && want.remote.length > 0 && same(got.tag, want.tag)
        && got.tag.includes(`web-tag-${RUN}`) && same(got.stash, want.stash) && got.stash.some((t) => t.includes(`web stash ${RUN}`)),
      `got ${JSON.stringify(got)} want ${JSON.stringify(want)}`);
    });

    await check('History › a commit opens its detail; Copy SHA puts the SHA on the clipboard', async () => {
      await h.ctx().grantPermissions(['clipboard-read', 'clipboard-write'], { origin: GW });
      await graph(PA, gc.c2);
      await pg.locator(`.gitcfg-graph-rows li[data-sha="${gc.c2}"] .gitcfg-graph-subject`).click();
      const sha = pg.locator('.gitcfg-commit-detail .gitcfg-commit-sha code');
      await sha.waitFor({ timeout: 15000 });
      const shown = await sha.innerText();
      const msg = await pg.locator('.gitcfg-commit-detail .gitcfg-commit-message').innerText();
      await button('Copy SHA').click();
      const clip = await until(async () => pg.evaluate(() => navigator.clipboard.readText()).then((t) => t === gc.c2 ? t : null), 5000, 300);
      return pass(shown === gc.c2 && msg.includes(`graph beta ${RUN}`) && clip === gc.c2, `shown=${shown} message="${msg}" clipboard=${clip} want ${gc.c2}`);
    });

    await check('History › a changed resource in the commit detail shows its old and new content', async () => {
      await graph(PA, gc.c2);
      await pg.locator(`.gitcfg-graph-rows li[data-sha="${gc.c2}"] .gitcfg-graph-subject`).click();
      const d = pg.locator('.gitcfg-commit-detail');
      await button('web-graph/alpha', d).click();
      const t = { old: await diffSide(d, 'old'), now: await diffSide(d, 'new'), title: await d.locator('.gitcfg-diff-title > span').first().innerText() };
      return pass(t.title === 'web-graph/alpha/data.txt' && t.old.trim() === 'alpha one' && t.now.trim() === 'alpha two', JSON.stringify(t));
    });

    await check('History › Inline shows one column with − and + rows and both line numbers, Split pairs them, and the choice is kept', async () => {
      asGw(`mkdir -p ${DATA}/${RA}/web-lines && printf 'a\nb\nc\n' > ${DATA}/${RA}/web-lines/data.txt`);
      cgit(RA, 'add web-lines');
      cgit(RA, `commit -qm "web lines one ${RUN}"`);
      asGw(`printf 'a\nB\nc\nd\n' > ${DATA}/${RA}/web-lines/data.txt`);
      cgit(RA, `commit -qam "web lines two ${RUN}"`);
      gc.lines = head(RA);
      let d = await openDiff(gc.lines, 'web-lines');
      if ((await d.locator('.gitcfg-diff').getAttribute('data-mode')) !== 'split') await button('Split', d).click();
      await button('Inline', d).click();
      const inline = await diffRows(d);
      d = await openDiff(gc.lines, 'web-lines');
      const kept = await d.locator('.gitcfg-diff').getAttribute('data-mode');
      await button('Split', d).click();
      const split = await diffRows(d);
      d = await openDiff(gc.lines, 'web-lines');
      const keptSplit = await d.locator('.gitcfg-diff').getAttribute('data-mode');
      const wantInline = ['1|1| |a|same', '2||−|b|del', '|2|+|B|add', '3|3| |c|same', '|4|+|d|add'];
      const wantSplit = ['1|a|1|a', '2|b-|2|B+', '3|c|3|c', '||4|d+'];
      return pass(JSON.stringify(inline) === JSON.stringify(wantInline) && kept === 'inline' && JSON.stringify(split) === JSON.stringify(wantSplit) && keptSplit === 'split',
        `inline=${JSON.stringify(inline)} after reload=${kept} split=${JSON.stringify(split)} after reload=${keptSplit}`);
    });

    await check('History › a view.json change lists the component changed and the one added, with the old and new value', async () => {
      const VR = 'com.inductiveautomation.perspective/views/Main';
      const v = JSON.parse(dexec(`cat ${DATA}/${RA}/${VR}/view.json`));
      const first = v.root.children[0];
      const was = first.props.text;
      first.props.text = `web view ${RUN}`;
      v.root.children.push({ type: 'ia.display.label', meta: { name: `Added_${RUN}` }, props: { text: 'new' } });
      asGw(`echo ${Buffer.from(JSON.stringify(v, null, 2)).toString('base64')} | base64 -d > ${DATA}/${RA}/${VR}/view.json`);
      cgit(RA, `add ${VR}/view.json`);
      cgit(RA, `commit -qm "web view ${RUN}"`);
      gc.view = head(RA);
      const d = await openDiff(gc.view, VR);
      await d.locator('.gitcfg-viewdiff').waitFor({ timeout: 15000 });
      const got = await d.locator('.gitcfg-viewdiff li').evaluateAll((els) => els.map((li) => ({ path: li.dataset.path, change: li.dataset.change,
        values: [...li.querySelectorAll('tr')].map((tr) => [...tr.children].map((c) => c.textContent)) })));
      const want = [{ path: `root/${first.meta.name}`, change: 'changed', values: [['props.text', was, `web view ${RUN}`]] },
        { path: `root/Added_${RUN}`, change: 'added', values: [] }];
      return pass(JSON.stringify(got) === JSON.stringify(want), `shown ${JSON.stringify(got)} want ${JSON.stringify(want)}`);
    });

    await check('History › a diff over 1000 lines draws the first 1000 and says how many there are', async () => {
      asGw(`mkdir -p ${DATA}/${RA}/web-big && seq 1 3000 > ${DATA}/${RA}/web-big/data.txt`);
      cgit(RA, 'add web-big');
      cgit(RA, `commit -qm "web big ${RUN}"`);
      gc.big = head(RA);
      const d = await openDiff(gc.big, 'web-big');
      if ((await d.locator('.gitcfg-diff').getAttribute('data-mode')) !== 'split') await button('Split', d).click();
      const note = await d.locator('.gitcfg-diff-capped').innerText({ timeout: 15000 }).catch(() => '');
      const rows = await d.locator('.gitcfg-diff-rows .gitcfg-diff-row').count();
      const last = await d.locator('.gitcfg-diff-rows .gitcfg-diff-row').last().locator('.gitcfg-diff-text.new').innerText();
      return pass(rows === 1000 && last === '1000' && /first 1000 of 3000 lines/.test(note), `rows=${rows} last=${last} note="${note}"`);
    });

    await check('History › no page scroll and no stray scroll bars at 1366×640', async () => {
      await graph(PA, gc.c2);
      await pg.locator(`.gitcfg-graph-rows li[data-sha="${gc.c2}"] .gitcfg-graph-subject`).click();
      await button('web-graph/alpha', pg.locator('.gitcfg-commit-detail')).click();
      await pg.locator('.gitcfg-commit-detail .gitcfg-diff-rows').waitFor({ timeout: 15000 });
      const proj = await scrolls(1366, 640);
      // A view's component list, then a diff far taller than the pane, in each layout.
      const views = {};
      let d = await openDiff(gc.view, 'com.inductiveautomation.perspective/views/Main');
      await d.locator('.gitcfg-viewdiff').waitFor({ timeout: 15000 });
      for (const m of ['Split', 'Inline']) {
        await button(m, d).click();
        views['view ' + m] = await scrolls(1366, 640);
      }
      d = await openDiff(gc.big, 'web-big');
      for (const m of ['Inline', 'Split']) {
        await button(m, d).click();
        views['big ' + m] = await scrolls(1366, 640);
      }
      const projBar = await toolbar().isVisible();
      await button('Push…', toolbar()).click();
      const pushDialog = await scrolls(1366, 640);
      await cancelModal();
      await graph('Gateway repository', head());
      const cfgBar = await toolbar().isVisible();
      const cfg = await scrolls(1366, 640);
      const all = [proj, cfg, pushDialog, ...Object.values(views)];
      return pass(projBar && cfgBar && all.every((r) => !r.page.length && !r.stray.length),
        `toolbar shown: project ${projBar} config ${cfgBar}; project ${JSON.stringify(proj)} config ${JSON.stringify(cfg)} push dialog ${JSON.stringify(pushDialog)} ${JSON.stringify(views)}`);
    });

    await check('History › double-click a local branch switches to it (project)', async () => {
      cgit(RA, `branch -f web-gb ${gc.c1}`);
      await graph(PA, gc.c2);
      await dbl('local', 'web-gb');
      await confirm('Switch');
      const got = await until(async () => branchOf(RA) === 'web-gb' && head(RA) === gc.c1 && !onDisk(`${RA}/web-graph/beta-${RUN}`), 30000);
      await api('POST', '/branch-checkout', { project: PA, branch: 'main' });
      return pass(got, `branch=${branchOf(RA)} head=${head(RA)} want ${gc.c1} ${await toastText()}`);
    });

    await check('History › double-click › Cancel stays on the branch', async () => {
      const before = { branch: branchOf(RA), head: head(RA) };
      await graph(PA, before.head);
      await dbl('local', 'web-gb');
      await cancelModal();
      return pass(before.branch === 'main' && branchOf(RA) === 'main' && head(RA) === before.head, `branch ${before.branch}→${branchOf(RA)}`);
    });

    await check('History › double-click on a dirty tree is refused with the files and moves nothing', async () => {
      asGw(`printf 'dirty\n' > ${DATA}/${RA}/web-graph/alpha/data.txt`);
      const before = { branch: branchOf(RA), head: head(RA) };
      let shown = '';
      let after = {};
      // A dirty tree left behind would refuse the later layout switches.
      try {
        await graph(PA, before.head);
        await dbl('local', 'web-gb');
        await confirm('Switch');
        const ref = pg.locator('.gitcfg-refusal');
        shown = await ref.waitFor({ timeout: 30000 }).then(() => ref.innerText(), () => '');
        after = { branch: branchOf(RA), head: head(RA), file: asGw(`cat ${DATA}/${RA}/web-graph/alpha/data.txt`) };
      } finally {
        cgit(RA, 'checkout -q -- web-graph/alpha/data.txt');
      }
      return pass(/Uncommitted changes/.test(shown) && shown.includes('web-graph/alpha/data.txt') && after.branch === before.branch
        && after.head === before.head && after.file === 'dirty', `refusal="${shown}" before=${JSON.stringify(before)} after=${JSON.stringify(after)}`);
    });

    await check('History › right-click › Create branch here… makes the branch at that commit and labels its row (project)', async () => {
      const before = { branch: branchOf(RA), head: head(RA) };
      await graph(PA, gc.c2);
      await rowMenu(gc.c1, 'Create branch here…');
      await fillCreate(`web-br-${RUN}`, { submit: 'Create branch' });
      const shown = await until(async () => (await rowLabels(gc.c1)).includes(`web-br-${RUN}`), 15000, 500);
      const ref = refAt(RA, `refs/heads/web-br-${RUN}`);
      return pass(shown && ref === gc.c1 && branchOf(RA) === before.branch && head(RA) === before.head,
        `label on row=${!!shown} ${JSON.stringify(await rowLabels(gc.c1))} ref=${ref} want ${gc.c1} branch ${branchOf(RA)} ${await toastText()}`);
    });

    await check('History › Create branch here… with a name already taken says so and creates nothing', async () => {
      const refs = cgit(RA, "for-each-ref --format='%(refname) %(objectname)'");
      await graph(PA, gc.c2);
      await rowMenu(gc.c2, 'Create branch here…');
      await fillCreate(`web-br-${RUN}`, { submit: 'Create branch' });
      const err = modal().locator('.gitcfg-dialog-error');
      const said = await err.waitFor({ timeout: 15000 }).then(() => err.innerText(), () => '');
      await fillCreate('has space', { submit: 'Create branch' });
      const said2 = await until(async () => { const t = await err.innerText(); return /not a valid/.test(t) ? t : null; }, 15000, 300);
      await cancelModal();
      const same = cgit(RA, "for-each-ref --format='%(refname) %(objectname)'") === refs;
      return pass(/already exists/.test(said) && said2 && same && refAt(RA, `refs/heads/web-br-${RUN}`) === gc.c1,
        `taken="${said}" invalid="${said2}" refs unchanged=${same}`);
    });

    await check('History › Create branch here… › Cancel creates nothing', async () => {
      await graph(PA, gc.c2);
      await rowMenu(gc.c1, 'Create branch here…');
      await fillCreate(`web-nobr-${RUN}`);
      await cancelModal();
      return pass(refAt(RA, `refs/heads/web-nobr-${RUN}`) === '', 'the branch was created');
    });

    await check('History › keyboard: a row, Enter, Actions › Create tag here… with a message makes an annotated tag', async () => {
      await graph(PA, gc.c2);
      await commitRow(gc.c1).focus();
      await pg.keyboard.press('Enter');
      const actions = button('Actions', pg.locator('.gitcfg-commit-detail'));
      await actions.focus();
      await pg.keyboard.press('Enter');
      await ctxMenu().waitFor({ timeout: 10000 });
      await pg.keyboard.press('ArrowDown');
      const focused = await pg.evaluate(() => document.activeElement && document.activeElement.textContent);
      await pg.keyboard.press('Enter');
      const m = modal();
      await m.getByLabel('Tag name').focus();
      await pg.keyboard.type(`web-ann-${RUN}`);
      await m.getByLabel('Message (optional)').focus();
      await pg.keyboard.type(`web annotated ${RUN}`);
      await button('Create tag', m).focus();
      await pg.keyboard.press('Enter');
      const shown = await until(async () => (await rowLabels(gc.c1)).includes(`web-ann-${RUN}`), 15000, 500);
      const t = { at: refAt(RA, `refs/tags/web-ann-${RUN}`), type: refType(RA, `refs/tags/web-ann-${RUN}`),
        msg: cgit(RA, `for-each-ref --format='%(contents:subject)' refs/tags/web-ann-${RUN}`) };
      return pass(focused === 'Create tag here…' && shown && t.at === gc.c1 && t.type === 'tag' && t.msg === `web annotated ${RUN}`,
        `focused="${focused}" label=${!!shown} tag=${JSON.stringify(t)} want ${gc.c1} ${await toastText()}`);
    });

    await check('History › right-click › Create tag here… without a message makes a lightweight tag', async () => {
      await graph(PA, gc.c2);
      await rowMenu(gc.c2, 'Create tag here…');
      await fillCreate(`web-light-${RUN}`, { submit: 'Create tag' });
      const shown = await until(async () => (await rowLabels(gc.c2)).includes(`web-light-${RUN}`), 15000, 500);
      const t = { at: refAt(RA, `refs/tags/web-light-${RUN}`), type: refType(RA, `refs/tags/web-light-${RUN}`) };
      return pass(shown && t.at === gc.c2 && t.type === 'commit', `label=${!!shown} tag=${JSON.stringify(t)} want ${gc.c2}`);
    });

    await check('History › right-click › Copy SHA puts that commit\'s SHA on the clipboard', async () => {
      await h.ctx().grantPermissions(['clipboard-read', 'clipboard-write'], { origin: GW });
      await pg.evaluate(() => navigator.clipboard.writeText(''));
      await graph(PA, gc.c2);
      await rowMenu(gc.c1, 'Copy SHA');
      const clip = await until(async () => pg.evaluate(() => navigator.clipboard.readText()).then((t) => t === gc.c1 ? t : null), 5000, 300);
      return pass(clip === gc.c1, `clipboard=${clip} want ${gc.c1}`);
    });

    await check('History › sidebar › Delete a tag › Cancel keeps it', async () => {
      await graph(PA, gc.c2);
      await button('Delete', side('tag', `web-light-${RUN}`)).click();
      await cancelModal();
      return pass(refAt(RA, `refs/tags/web-light-${RUN}`) === gc.c2, 'the tag was deleted');
    });

    await check('History › sidebar › Delete a tag (confirmed) deletes only that tag; the confirm says a pushed copy stays on the remote', async () => {
      await graph(PA, gc.c2);
      await button('Delete', side('tag', `web-light-${RUN}`)).click();
      const text = await modal().innerText();
      await confirm('Delete');
      const gone = await until(async () => refAt(RA, `refs/tags/web-light-${RUN}`) === '', 15000, 500);
      const off = await until(async () => (await side('tag', `web-light-${RUN}`).count()) === 0 && !(await rowLabels(gc.c2)).includes(`web-light-${RUN}`), 15000, 500);
      return pass(gone && off && /already pushed stays on the remote/.test(text) && refAt(RA, `refs/tags/web-ann-${RUN}`) === gc.c1,
        `gone=${gone} off the page=${off} confirm="${text.replace(/\n/g, ' ')}"`);
    });

    await check('History › the commit menu and the create and delete dialogs fit at 1366×640 with no page scroll', async () => {
      await graph(PA, gc.c2);
      await pg.setViewportSize({ width: 1366, height: 640 });
      await sleep(800);
      // Every drawn box in it (the dialog's fields and buttons too) lies inside the window, and
      // nothing in it scrolls.
      const out = {};
      // At the right-hand end of a row, by the window's edge: the menu must move back inside it.
      const rb = await commitRow(gc.c2).boundingBox();
      await commitRow(gc.c2).click({ button: 'right', position: { x: rb.width - 3, y: rb.height / 2 } });
      await ctxMenu().waitFor({ timeout: 10000 });
      await shot('versioning-graph-menu.png', { height: 640 });
      out.menu = { inside: await inside(ctxMenu()), items: await ctxMenu().getByRole('menuitem').count(), ...(await scrolls(1366, 640)) };
      await pg.setViewportSize({ width: 1366, height: 640 });
      for (const [item, kind] of [['Create branch here…', 'branch'], ['Create tag here…', 'tag']]) {
        await sleep(500);
        await rowMenu(gc.c2, item);
        await modal().getByLabel(/^(Branch|Tag) name$/).waitFor({ timeout: 10000 });
        out[kind] = { inside: await inside(modal()), ...(await scrolls(1366, 640)) };
        await pg.setViewportSize({ width: 1366, height: 640 });
        await cancelModal();
      }
      await button('Delete', side('tag', `web-ann-${RUN}`)).click();
      out.deleteTag = { inside: await inside(modal()), ...(await scrolls(1366, 640)) };
      await cancelModal();
      const all = Object.values(out);
      return pass(out.menu.items === 6 && all.every((r) => r.inside === true && !r.page.length && !r.stray.length), JSON.stringify(out));
    });

    await check('History › commit panel (project) › tick one resource, a message, Commit: only it is committed, as the signed-in user', async () => {
      const base = head(RA);
      asGw(`mkdir -p ${DATA}/${RA}/web-cp-${RUN} && echo a > ${DATA}/${RA}/web-cp-${RUN}/a.txt && echo b > ${DATA}/${RA}/web-cp-${RUN}/b.txt`);
      await graph(PA, base);
      await panelRow(`web-cp-${RUN}/a.txt`).waitFor({ timeout: 30000 });
      await panelRow(`web-cp-${RUN}/a.txt`).locator('input[type="checkbox"]').check();
      await panel().getByLabel('Commit message').fill(`web panel ${RUN}`);
      await button('Commit 1', panel()).click();
      const { h, drawn } = await movedOff(RA, base);
      const off = await until(async () => (await panelRow(`web-cp-${RUN}/a.txt`).count()) === 0, 20000, 500);
      const left = cgit(RA, `status --porcelain -- web-cp-${RUN}`);
      return pass(h && parentOf(RA, h) === base && filesOf(RA, h) === `web-cp-${RUN}/a.txt` && metaOf(RA, h) === `admin|web panel ${RUN}`
        && left === `?? web-cp-${RUN}/b.txt` && drawn && off,
      `head ${h} files=${h && filesOf(RA, h)} meta=${h && metaOf(RA, h)} left=${JSON.stringify(left)} drawn=${drawn} row gone=${!!off} ${await toastText()}`);
    });

    await check('History › commit panel (project) › Amend the last commit: message prefilled, the ticked file goes into it', async () => {
      const prev = head(RA);
      const before = parentOf(RA, prev);
      await graph(PA, prev);
      // With a commit open the panel gives way to its detail; the button brings it back.
      await commitRow(prev).locator('.gitcfg-graph-subject').click();
      await pg.locator('.gitcfg-commit-detail-body').waitFor({ timeout: 15000 });
      const hidden = (await panel().count()) === 0;
      const where = await pg.evaluate(() => [...document.querySelectorAll('.gitcfg-commit-panel')].map((e) => { const a = []; for (let p = e; p && a.length < 6; p = p.parentElement) a.push(p.className); return a.join(' < '); }).join(' | ') + ' sel=' + document.querySelectorAll('.gitcfg-graph-rows li[aria-selected="true"]').length + ' bodies=' + document.querySelectorAll('.gitcfg-commit-detail-body').length);
      await pg.getByRole('button', { name: '1 uncommitted — Commit…', exact: true }).click();
      await panelRow(`web-cp-${RUN}/b.txt`).locator('input[type="checkbox"]').check();
      await panel().getByLabel('Amend the last commit').check();
      const prefilled = await panel().getByLabel('Commit message').inputValue();
      await panel().getByLabel('Commit message').fill(`web panel ${RUN} amended`);
      await button('Amend', panel()).click();
      const { h, drawn } = await movedOff(RA, prev);
      // Ignition's own rewrite of project.json and the stylesheet shows in status too; only this folder counts.
      const st = cgit(RA, `status --porcelain -- web-cp-${RUN}`);
      return pass(hidden && prefilled === `web panel ${RUN}` && h && parentOf(RA, h) === before && filesOf(RA, h) === `web-cp-${RUN}/a.txt,web-cp-${RUN}/b.txt`
        && metaOf(RA, h) === `admin|web panel ${RUN} amended` && st === '' && drawn,
      `panels: ${where}; panel hidden by the detail=${hidden}; prefilled "${prefilled}"; head ${h} parent ok=${h && parentOf(RA, h) === before} files=${h && filesOf(RA, h)} meta=${h && metaOf(RA, h)} status=${JSON.stringify(st)} drawn=${drawn} ${await toastText()}`);
    });

    // The panel once went as soon as the 15 s poll found nothing uncommitted (someone else committed
    // meanwhile), and the message typed into it with it.
    await check('History › commit panel (project) › a typed message survives the changes being committed elsewhere: the panel stays, says nothing is left to commit, and keeps the text and focus', async () => {
      const base = head(RA);
      const msg = `web kept ${RUN}`;
      asGw(`mkdir -p ${DATA}/${RA}/web-cm-${RUN} && echo k > ${DATA}/${RA}/web-cm-${RUN}/k.txt`);
      await graph(PA, base);
      await panelRow(`web-cm-${RUN}/k.txt`).waitFor({ timeout: 30000 });
      const box = panel().getByLabel('Commit message');
      await box.fill(msg);
      const el = await box.elementHandle();
      // The poll that finds nothing uncommitted, after a commit made outside the page.
      const none = pg.waitForResponse(async (r) => r.url().includes('/data/git-config/uncommitted?') && r.request().method() === 'GET'
        && ((await r.json().catch(() => ({}))).changes || [1]).length === 0, { timeout: 60000 });
      const o = {};
      try {
        cgit(RA, `add -- web-cm-${RUN}/k.txt`);
        cgit(RA, `commit -q -m "web elsewhere ${RUN}" --only -- web-cm-${RUN}/k.txt`);
        o.committed = head(RA) !== base;
        o.polled = await none.then(() => true, () => false);
        await pg.evaluate(() => new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(() => r()))));
        o.kept = await el.evaluate((e) => e.isConnected && e === document.activeElement);
        o.text = await box.inputValue().catch(() => null);
        o.says = await panel().getByRole('status').filter({ hasText: 'Nothing left to commit' }).isVisible().catch(() => false);
      } finally {
        // That commit undone and its file gone, so HEAD and the files are as the checks after this expect.
        cgit(RA, `reset -q --mixed ${base}`);
        asGw(`rm -rf ${DATA}/${RA}/web-cm-${RUN}`);
      }
      return pass(o.committed && o.polled && o.kept && o.text === msg && o.says, JSON.stringify(o));
    });

    // Opening a commit puts its detail in the panel's place, and the message and ticks being written
    // once went with the panel.
    await check('History › commit panel (project) › a message and ticks being written survive opening a commit: back from it with "uncommitted — Commit…", both are still there', async () => {
      const base = head(RA);
      const msg = `web draft ${RUN}`;
      const P = `web-cd-${RUN}/d.txt`;
      asGw(`mkdir -p ${DATA}/${RA}/web-cd-${RUN} && echo d > ${DATA}/${RA}/${P}`);
      const o = {};
      try {
        await graph(PA, base);
        await panelRow(P).waitFor({ timeout: 30000 });
        await panelRow(P).locator('input[type="checkbox"]').check();
        await panel().getByLabel('Commit message').fill(msg);
        await commitRow(base).locator('.gitcfg-graph-subject').click();
        o.detail = await pg.locator('.gitcfg-commit-detail-body').waitFor({ timeout: 15000 }).then(() => true, () => false);
        o.hidden = (await panel().count()) === 0;
        await pg.getByRole('button', { name: /uncommitted — Commit…$/ }).click();
        await panelRow(P).waitFor({ timeout: 15000 });
        o.text = await panel().getByLabel('Commit message').inputValue();
        o.ticked = await panelRow(P).locator('input[type="checkbox"]').isChecked();
        o.head = head(RA) === base;
      } finally {
        asGw(`rm -rf ${DATA}/${RA}/web-cd-${RUN}`);
      }
      return pass(o.detail && o.hidden && o.text === msg && o.ticked && o.head, JSON.stringify(o));
    });

    await check('History › right-click › Revert… with uncommitted work shows the refusal and changes nothing', async () => {
      const at = head(RA);
      asGw(`echo dirty > ${DATA}/${RA}/web-cp-${RUN}/dirty.txt`);
      await graph(PA, at);
      await rowMenu(at, 'Revert…');
      await confirm('Revert');
      const alert = pg.locator('.gitcfg-refusal[role="alert"]');
      await alert.waitFor({ timeout: 30000 });
      const text = await alert.innerText();
      const kept = head(RA) === at;
      asGw(`rm -f ${DATA}/${RA}/web-cp-${RUN}/dirty.txt`);
      return pass(/uncommitted change/.test(text) && kept, `alert "${text}" HEAD kept=${kept}`);
    });

    await check('History › right-click › Revert… (project) makes a commit undoing it, as the signed-in user', async () => {
      const at = head(RA);
      await graph(PA, at);
      await rowMenu(at, 'Revert…');
      await confirm('Revert');
      const { h, drawn } = await movedOff(RA, at);
      return pass(h && parentOf(RA, h) === at && filesOf(RA, h) === `web-cp-${RUN}/a.txt,web-cp-${RUN}/b.txt`
        && metaOf(RA, h) === `admin|Revert "web panel ${RUN} amended"` && !onDisk(`${RA}/web-cp-${RUN}/a.txt`) && drawn,
      `head ${h} files=${h && filesOf(RA, h)} meta=${h && metaOf(RA, h)} drawn=${drawn} ${await toastText()}`);
    });

    await check('History › commit panel (gateway configuration) open with nothing ticked or typed: the auto-commit still commits', async () => {
      await waitSettled();
      const f = `config/zz-web-auto-${RUN}.txt`;
      // Held first so the sweep cannot take the file before the panel lists it; with nothing
      // ticked the panel must not renew the hold, so the auto-commit takes it once it lapses.
      const held = await api('POST', '/commit-hold', { repo: 'config' });
      if (!ok(held)) throw new Error('commit-hold ' + held.status);
      asGw(`echo e > ${DATA}/${f}`);
      await graph('Gateway repository', head());
      await panelRow(f).waitFor({ timeout: 30000 });
      // 45 s hold, then the 15 s sweep and its 2 s quiet; an earlier operation's hold can add 30 s.
      const c = await until(async () => cgit('.', `log -1 --format=%H -- ${f}`), 120000, 2000);
      const meta = c ? metaOf('.', c) : '';
      return pass(c && !meta.startsWith('admin|'), `committed=${c || 'no'} meta=${meta}`);
    });

    await check('History › commit panel (gateway configuration) commits the ticked file only, after the auto-commit\'s sweeps and its first hold have run out', async () => {
      await waitSettled();
      const base = head();
      const f = `config/zz-web-cp-${RUN}.txt`;
      const g2 = `config/zz-web-cp2-${RUN}.txt`;
      // Held before the files exist, or a sweep can take them before the tick below; the wait after
      // the tick outlasts this hold and the panel's first one.
      const held = await api('POST', '/commit-hold', { repo: 'config' });
      if (!ok(held)) throw new Error('commit-hold ' + held.status);
      asGw(`echo c > ${DATA}/${f} && echo d > ${DATA}/${g2}`);
      await graph('Gateway repository', base);
      await panelRow(f).waitFor({ timeout: 30000 });
      await panelRow(f).locator('input[type="checkbox"]').check();
      // Past the panel's first 45 s hold and a whole 15 s sweep after it: only its renewals keep the
      // sweep off.
      await sleep(65000);
      const kept = head() === base;
      await panel().getByLabel('Commit message').fill(`web config panel ${RUN}`);
      // The commit's reply held back past a 15 s list read, so a read lands while the commit is
      // still running: it no longer lists the file, and must not call it gone.
      const glob = '**/data/git-config/commit-changes';
      let polled = 0;
      const onPoll = (r) => { if (r.url().includes('/data/git-config/uncommitted') && r.request().method() === 'GET') polled += 1; };
      await pg.route(glob, async (r) => {
        const resp = await r.fetch();
        pg.on('response', onPoll);
        await sleep(16000);
        pg.off('response', onPoll);
        await r.fulfill({ response: resp });
      });
      await button('Commit 1', panel()).click();
      const { h, drawn } = await movedOff('.', base);
      const left = cgit('.', `status --porcelain -- ${g2}`);
      // Committed from the panel: the list read after it does not call the file gone.
      await panelRow(f).waitFor({ state: 'detached', timeout: 40000 });
      await pg.unroute(glob);
      await sleep(2000);
      const quiet = !(await pg.locator('body').innerText()).includes('no longer uncommitted');
      asGw(`rm -f ${DATA}/${g2}`);
      return pass(kept && h && parentOf('.', h) === base && filesOf('.', h) === f && metaOf('.', h) === `admin|web config panel ${RUN}` && left === `?? ${g2}` && drawn && polled > 0 && quiet,
        `HEAD kept while ticked=${kept} head ${h} files=${h && filesOf('.', h)} meta=${h && metaOf('.', h)} left=${JSON.stringify(left)} drawn=${drawn} polled=${polled} quiet=${quiet} ${await toastText()}`);
    });

    // The ticks and message outlive the panel while a commit is open, and the hold that keeps the
    // auto-commit off them once stopped with the panel.
    await check('History › commit panel (gateway configuration) ticked and typed, then a commit opened: the auto-commit stays off the ticked file until the panel commits it', async () => {
      await waitSettled();
      const base = head();
      const f = `config/zz-web-ch-${RUN}.txt`;
      const g2 = `config/zz-web-ch2-${RUN}.txt`;
      const held = await api('POST', '/commit-hold', { repo: 'config' });
      if (!ok(held)) throw new Error('commit-hold ' + held.status);
      asGw(`echo c > ${DATA}/${f} && echo d > ${DATA}/${g2}`);
      const o = {};
      try {
        await graph('Gateway repository', base);
        await panelRow(f).waitFor({ timeout: 30000 });
        await panelRow(f).locator('input[type="checkbox"]').check();
        await panel().getByLabel('Commit message').fill(`web config held ${RUN}`);
        await commitRow(base).locator('.gitcfg-graph-subject').click();
        o.detail = await pg.locator('.gitcfg-commit-detail-body').waitFor({ timeout: 15000 }).then(() => true, () => false);
        o.hidden = (await panel().count()) === 0;
        // Past the 45 s hold and a whole 15 s sweep after it, with the panel not on the page.
        await sleep(65000);
        o.kept = head() === base;
        await pg.getByRole('button', { name: /uncommitted — Commit…$/ }).click();
        await button('Commit 1', panel()).click();
        const { h, drawn } = await movedOff('.', base);
        o.commit = h ? { parent: parentOf('.', h) === base, files: filesOf('.', h), meta: metaOf('.', h) } : null;
        o.drawn = drawn;
        o.left = cgit('.', `status --porcelain -- ${g2}`);
      } finally {
        // The committed file out of the gateway's configuration again (the auto-commit records it).
        asGw(`rm -f ${DATA}/${g2} ${DATA}/${f}`);
      }
      return pass(o.detail && o.hidden && o.kept && o.commit && o.commit.parent && o.commit.files === f
        && o.commit.meta === `admin|web config held ${RUN}` && o.left === `?? ${g2}` && o.drawn, `${JSON.stringify(o)} ${await toastText()}`);
    });

    // A hidden tab's timers run once a minute (Chrome, after 5 minutes hidden) and the 45 s hold
    // they renew lapsed in between: hidden, the page asks for the gateway's longer hold, at once.
    await check('History › commit panel (gateway configuration) with a file ticked, the tab being hidden asks the gateway at once for its longer hold', async () => {
      await waitSettled();
      const f = `config/zz-web-hid-${RUN}.txt`;
      const held = await api('POST', '/commit-hold', { repo: 'config' });
      if (!ok(held)) throw new Error('commit-hold ' + held.status);
      asGw(`echo h > ${DATA}/${f}`);
      const o = {};
      try {
        await graph('Gateway repository', head());
        await panelRow(f).waitFor({ timeout: 30000 });
        await panelRow(f).locator('input[type="checkbox"]').check();
        const asked = pg.waitForRequest((r) => r.url().endsWith('/data/git-config/commit-hold') && r.method() === 'POST'
          && JSON.parse(r.postData() || '{}').ms > 0, { timeout: 5000 }).then((r) => JSON.parse(r.postData()).ms, () => null);
        await pg.evaluate(() => {
          Object.defineProperty(document, 'hidden', { configurable: true, get: () => true });
          Object.defineProperty(document, 'visibilityState', { configurable: true, get: () => 'hidden' });
          document.dispatchEvent(new Event('visibilitychange'));
        });
        o.asked = await asked;
        o.holdMs = await until(async () => { const m = (await api('GET', '/remote')).json.holdMs; return m > 60000 ? m : null; }, 5000, 500);
      } finally {
        await pg.goto('about:blank');
        asGw(`rm -f ${DATA}/${f}`);
        // The longer hold outlasts this check: the checks after it need the auto-commit back.
        o.lapsed = !!(await until(async () => (await api('GET', '/remote')).json.holdMs === 0, 150000, 1000));
      }
      return pass(o.asked === 120000 && o.holdMs > 60000 && o.lapsed, JSON.stringify(o));
    });

    // A frozen tab (Chrome freezes background tabs) renews nothing: the sweep committed the ticked
    // file under the gateway's name and, back again, the panel dropped the tick without a word.
    await check('History › commit panel (gateway configuration) with a file ticked, a tab frozen past its hold says when it wakes that the ticked file is no longer uncommitted', async () => {
      await waitSettled();
      const f = `config/zz-web-frz-${RUN}.txt`;
      const held = await api('POST', '/commit-hold', { repo: 'config' });
      if (!ok(held)) throw new Error('commit-hold ' + held.status);
      asGw(`echo z > ${DATA}/${f}`);
      const o = {};
      const cdp = await pg.context().newCDPSession(pg);
      try {
        await graph('Gateway repository', head());
        await panelRow(f).waitFor({ timeout: 30000 });
        const renewed = pg.waitForResponse((r) => r.url().endsWith('/data/git-config/commit-hold') && r.request().method() === 'POST',
          { timeout: 10000 }).then(() => true, () => false);
        await panelRow(f).locator('input[type="checkbox"]').check();
        o.renewed = await renewed;
        // Frozen as the debugger pauses it: headless Chromium does not freeze a page it shows
        // (Page.setWebLifecycleState left its timers running), and paused, it runs none either.
        await cdp.send('Debugger.enable');
        const paused = new Promise((r) => { cdp.once('Debugger.paused', () => r(true)); setTimeout(() => r(false), 25000); });
        await cdp.send('Debugger.pause');
        o.paused = await paused;
        // The page's 45 s hold and the one above run out, and a sweep commits the file.
        o.swept = !!(await until(async () => cgit('.', `status --porcelain -- ${f}`) === '' && cgit('.', `log -1 --format=%H -- ${f}`) !== '', 120000, 2000));
        await cdp.send('Debugger.resume');
        await cdp.send('Debugger.disable');
        o.said = !!(await until(async () => {
          const t = await pg.locator('body').innerText().catch(() => '');
          return t.includes('no longer uncommitted, though not committed from this panel') && t.includes(f);
        }, 30000, 500));
      } finally {
        await cdp.send('Debugger.resume').catch(() => {});
        await cdp.send('Debugger.disable').catch(() => {});
        await cdp.detach().catch(() => {});
        await pg.goto('about:blank');
        asGw(`rm -f ${DATA}/${f}`);
        await until(async () => (await api('GET', '/remote')).json.holdMs === 0, 60000, 1000);
      }
      return pass(o.renewed && o.paused && o.swept && o.said, `${JSON.stringify(o)} ${await toastText()}`);
    });

    // A module restart drops the gateway's hold (it is held in memory) and its leftover sweep then
    // commits the ticked file while the page sees nothing lapse: committed here behind the panel's
    // back, as that sweep would, the next list read names it.
    await check('History › commit panel (gateway configuration) with a file ticked, the file committed behind the panel\'s back is named as no longer uncommitted', async () => {
      await waitSettled();
      const f = `config/zz-web-bk-${RUN}.txt`;
      const held = await api('POST', '/commit-hold', { repo: 'config' });
      if (!ok(held)) throw new Error('commit-hold ' + held.status);
      asGw(`echo b > ${DATA}/${f}`);
      const o = {};
      try {
        await graph('Gateway repository', head());
        await panelRow(f).waitFor({ timeout: 30000 });
        await panelRow(f).locator('input[type="checkbox"]').check();
        cgit('.', `add -- ${f}`);
        cgit('.', `commit -q -m "web behind the panel ${RUN}" --only -- ${f}`);
        o.committed = cgit('.', `status --porcelain -- ${f}`) === '';
        // The list is read every 15 s.
        o.said = !!(await until(async () => {
          const t = await pg.locator('body').innerText().catch(() => '');
          return t.includes('no longer uncommitted, though not committed from this panel') && t.includes(f);
        }, 40000, 500));
        o.row = await panelRow(f).count();
      } finally {
        await pg.goto('about:blank');
        asGw(`rm -f ${DATA}/${f}`);
        await until(async () => (await api('GET', '/remote')).json.holdMs === 0, 60000, 1000);
      }
      return pass(o.committed && o.said && o.row === 0, `${JSON.stringify(o)} ${await toastText()}`);
    });

    // After a page operation only the list read it sets off is passed over: a check that also
    // passed over the read after that would leave a file taken in between unsaid.
    await check('History › commit panel (gateway configuration) after the panel\'s own commit, a ticked file committed behind its back is named on the next list read', async () => {
      await waitSettled();
      const f = `config/zz-web-nx-${RUN}.txt`;
      const g = `config/zz-web-ng-${RUN}.txt`;
      const held = await api('POST', '/commit-hold', { repo: 'config' });
      if (!ok(held)) throw new Error('commit-hold ' + held.status);
      asGw(`echo n > ${DATA}/${f} && echo m > ${DATA}/${g}`);
      // List reads and the commit's reply, in the order the browser saw them: the first read after
      // the reply is the one the commit sets off.
      const seen = [];
      const onReq = (q) => { if (q.url().includes('/data/git-config/uncommitted') && q.method() === 'GET') seen.push(q); };
      const onResp = (r) => { if (r.url().endsWith('/data/git-config/commit-changes')) seen.push(r.ok() ? 'ok' : 'failed'); };
      const readAfter = async (i) => {
        const q = await until(async () => seen.slice(i).find((x) => typeof x !== 'string') || null, 20000, 100);
        return q ? q.response() : null;
      };
      const painted = () => pg.evaluate(() => new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(r))));
      const o = {};
      try {
        await graph('Gateway repository', head());
        await panelRow(f).waitFor({ timeout: 30000 });
        await panelRow(g).locator('input[type="checkbox"]').check();
        await panel().getByLabel('Commit message').fill(`web next read ${RUN}`);
        pg.on('request', onReq);
        pg.on('response', onResp);
        await button('Commit 1', panel()).click();
        await until(async () => seen.some((x) => typeof x === 'string'), 30000, 100);
        const at = seen.findIndex((x) => typeof x === 'string');
        o.commitOk = seen[at] === 'ok';
        // The read the commit sets off: once drawn, it is the baseline and still lists f.
        o.r1 = !!(await readAfter(at + 1));
        await painted();
        o.listed = (await panelRow(f).count()) === 1 && (await panelRow(g).count()) === 0;
        await panelRow(f).locator('input[type="checkbox"]').check();
        cgit('.', `add -- ${f}`);
        cgit('.', `commit -q -m "web behind after commit ${RUN}" --only -- ${f}`);
        // The next read started after that (the 15 s poll) is compared with that baseline and
        // names f once its reply is drawn; a read passed over never does.
        o.r2 = !!(await readAfter(seen.length));
        o.said = !!(await until(async () => {
          const t = await pg.locator('body').innerText().catch(() => '');
          return t.includes('no longer uncommitted, though not committed from this panel') && t.includes(f);
        }, 3000, 100));
      } finally {
        pg.off('request', onReq);
        pg.off('response', onResp);
        await pg.goto('about:blank');
        asGw(`rm -f ${DATA}/${f} ${DATA}/${g}`);
        await until(async () => (await api('GET', '/remote')).json.holdMs === 0, 60000, 1000);
      }
      return pass(o.commitOk && o.r1 && o.listed && o.r2 && o.said, `${JSON.stringify(o)} ${await toastText()}`);
    });

    // The tick once outlived its file: committed elsewhere and then changed again, the file came
    // back to the list still ticked, and the panel held the auto-commit off it again unasked.
    await check('History › commit panel (gateway configuration) a ticked file that leaves the list and comes back is unticked, and the page asks for no hold for it', async () => {
      await waitSettled();
      const f = `config/zz-web-rt-${RUN}.txt`;
      const held = await api('POST', '/commit-hold', { repo: 'config' });
      if (!ok(held)) throw new Error('commit-hold ' + held.status);
      asGw(`echo r > ${DATA}/${f}`);
      const o = {};
      const holds = [];
      const onReq = (r) => { if (r.url().endsWith('/data/git-config/commit-hold') && r.method() === 'POST') holds.push(Date.now()); };
      try {
        await graph('Gateway repository', head());
        await panelRow(f).waitFor({ timeout: 30000 });
        await panelRow(f).locator('input[type="checkbox"]').check();
        cgit('.', `add -- ${f}`);
        cgit('.', `commit -q -m "web gone and back ${RUN}" --only -- ${f}`);
        await panelRow(f).waitFor({ state: 'detached', timeout: 40000 });
        pg.on('request', onReq);
        asGw(`echo back > ${DATA}/${f}`);
        await panelRow(f).waitFor({ timeout: 40000 });
        o.ticked = await panelRow(f).locator('input[type="checkbox"]').isChecked();
        // Past a whole 20 s renewal period from its return.
        await sleep(22000);
        o.holds = holds.length;
      } finally {
        pg.off('request', onReq);
        await pg.goto('about:blank');
        asGw(`rm -f ${DATA}/${f}`);
        await until(async () => (await api('GET', '/remote')).json.holdMs === 0, 60000, 1000);
      }
      return pass(o.ticked === false && o.holds === 0, `${JSON.stringify(o)} ${await toastText()}`);
    });

    // The page's own operations take ticked files off the list too: Stash once set off the
    // "no longer uncommitted" toast, as if someone else had taken them.
    await check('History › commit panel (project) with a file ticked, the page\'s own Stash takes it off the list without calling it gone', async () => {
      const f = `web-tk-${RUN}.txt`;
      const before = refAt(RA, 'refs/stash');
      asGw(`echo t > ${DATA}/${RA}/${f}`);
      const o = {};
      try {
        await graph(PA, head(RA));
        await panelRow(f).waitFor({ timeout: 30000 });
        await panelRow(f).locator('input[type="checkbox"]').check();
        const stashed = pg.waitForResponse((r) => r.url().endsWith('/data/git-config/stash') && r.request().method() === 'POST',
          { timeout: 30000 }).then((r) => r.ok(), () => false);
        await button('Stash…', pg.locator('.gitcfg-graph-search')).click();
        await confirm('Stash');
        o.stashOk = await stashed;
        o.stash = refAt(RA, 'refs/stash') !== before;
        await panelRow(f).waitFor({ state: 'detached', timeout: 20000 });
        // The list read after the stash, and a 15 s poll after that.
        await sleep(17000);
        o.quiet = !(await pg.locator('body').innerText()).includes('no longer uncommitted');
      } finally {
        if (refAt(RA, 'refs/stash') !== before) cgit(RA, 'stash drop -q');
        asGw(`rm -f ${DATA}/${RA}/${f}`);
      }
      return pass(o.stashOk && o.stash && o.quiet, `${JSON.stringify(o)} ${await toastText()}`);
    });

    // The page keeps its CSRF token; after the session was renewed without a reload, the gateway
    // refused every operation with the old one until the page was reloaded.
    await check('Changes › toolbar Fetch sent with a stale CSRF token asks for the current one and sends again once', async () => {
      const glob = '**/data/git-config/csrf';
      const o = { sent: [] };
      let asked = 0;
      const onResp = (r) => { if (r.url().endsWith('/data/git-config/config-fetch') && r.request().method() === 'POST') o.sent.push(r.status()); };
      try {
        await open();
        // The first token the page gets is one the gateway does not take, as after a renewal.
        await pg.route(glob, (r) => (++asked === 1
          ? r.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ token: 'stale-token' }) })
          : r.continue()));
        pg.on('response', onResp);
        await button('Fetch', toolbar()).click();
        await until(async () => (o.sent.length >= 2 || (o.sent.length === 1 && asked >= 2 && o.sent[0] < 300)) || null, 60000, 500);
        await sleep(3000);
        o.asked = asked;
      } finally {
        pg.off('response', onResp);
        await pg.unroute(glob).catch(() => {});
        await pg.goto('about:blank');
      }
      return pass(o.sent.length === 2 && o.sent[0] >= 400 && o.sent[1] === 200 && o.asked === 2, JSON.stringify(o));
    });

    // A refusal for another reason (a permission, the Git policy) keeps its token: asking again
    // gets the same one, and the operation must not be sent a second time.
    await check('Changes › toolbar Fetch refused with 403 while the CSRF token stays the same is sent once', async () => {
      const csrf = '**/data/git-config/csrf';
      const op = '**/data/git-config/config-fetch';
      const o = { sent: 0, asked: 0 };
      try {
        await open();
        await pg.route(csrf, (r) => { o.asked++; return r.continue(); });
        await pg.route(op, (r) => {
          if (r.request().method() !== 'POST') { return r.continue(); }
          o.sent++;
          return r.fulfill({ status: 403, contentType: 'application/json', body: JSON.stringify({ error: 'refused by the test' }) });
        });
        await button('Fetch', toolbar()).click();
        // The refusal asks for the token again; a second send would follow straight after that.
        await until(async () => (o.asked >= 2 || null), 60000, 250);
        await sleep(5000);
      } finally {
        await pg.unroute(op).catch(() => {});
        await pg.unroute(csrf).catch(() => {});
        await pg.goto('about:blank');
      }
      return pass(o.sent === 1 && o.asked === 2, JSON.stringify(o));
    });

    // Two operations out with the same stale token: the first one's resend renewed the page's token
    // before the second's refusal came back, and the second was compared with the renewed token
    // instead of the one it carried, so it was never sent again.
    await check('Changes › two operations refused for a stale CSRF token, the second refusal landing after the first one\'s resend: each is sent again once with the current token and succeeds', async () => {
      await waitSettled();
      const f = `config/zz-web-csrf2-${RUN}.txt`;
      const held = await api('POST', '/commit-hold', { repo: 'config' });
      if (!ok(held)) throw new Error('commit-hold ' + held.status);
      asGw(`echo r > ${DATA}/${f}`);
      const csrf = '**/data/git-config/csrf';
      const fetchOp = '**/data/git-config/config-fetch';
      const holdOp = '**/data/git-config/commit-hold';
      // Per operation: the token each request carried and the status it got back.
      const o = { fetch: [], hold: [], asked: 0 };
      let bothOut = false;
      const seen = (list) => async (r) => {
        if (r.request().method() !== 'POST') return r.continue();
        const i = list.length;
        list.push({ stale: r.request().headers()['x-csrf-token'] === 'stale-token' });
        // The Fetch's first request waits until the hold's first is out too, so both carry the stale
        // token; the hold's first waits until the Fetch has been sent again, with the current one.
        if (i === 0 && list === o.fetch) await until(async () => o.hold.length >= 1 || null, 30000, 100);
        if (i === 0 && list === o.hold) { bothOut = true; await until(async () => o.fetch.length >= 2 || null, 30000, 100); }
        const resp = await r.fetch();
        list[i].status = resp.status();
        list[i].at = Date.now();
        return r.fulfill({ response: resp });
      };
      try {
        await graph('Gateway repository', head());
        await panelRow(f).waitFor({ timeout: 30000 });
        await pg.route(csrf, (r) => {
          o.asked++;
          return bothOut ? r.continue()
            : r.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ token: 'stale-token' }) });
        });
        await pg.route(fetchOp, seen(o.fetch));
        await pg.route(holdOp, seen(o.hold));
        await button('Fetch', toolbar()).click();
        await panelRow(f).locator('input[type="checkbox"]').check();
        // Both resends follow straight after their refusals; the panel's own renewal is 20 s off.
        await until(async () => (o.hold[0] && o.hold[0].status && o.fetch.length >= 2 && o.fetch[1].status) || null, 60000, 250);
        await sleep(5000);
        await panelRow(f).locator('input[type="checkbox"]').uncheck().catch(() => {});
      } finally {
        await pg.unroute(fetchOp).catch(() => {});
        await pg.unroute(holdOp).catch(() => {});
        await pg.unroute(csrf).catch(() => {});
        await pg.goto('about:blank');
        asGw(`rm -f ${DATA}/${f}`);
      }
      const resent = (l) => l.length >= 2 && l[0].stale && l[0].status === 403 && !l[1].stale && l[1].status === 200;
      // Only requests within 5 s of the hold's refusal: the panel renews its hold every 20 s.
      const holdSoon = o.hold.filter((x) => !x.at || x.at - o.hold[0].at < 5000);
      return pass(o.fetch.length === 2 && resent(o.fetch) && holdSoon.length === 2 && resent(holdSoon), JSON.stringify(o));
    });

    // Two refusals back together share one /csrf request: the second asks while the first's is
    // still out (held 2 s here) and waits for that one instead of sending its own.
    await check('Changes › two operations refused together for a stale CSRF token ask for the current token once and are each sent again once', async () => {
      await waitSettled();
      const f = `config/zz-web-csrf3-${RUN}.txt`;
      const held = await api('POST', '/commit-hold', { repo: 'config' });
      if (!ok(held)) throw new Error('commit-hold ' + held.status);
      asGw(`echo r > ${DATA}/${f}`);
      const csrf = '**/data/git-config/csrf';
      const fetchOp = '**/data/git-config/config-fetch';
      const holdOp = '**/data/git-config/commit-hold';
      const o = { fetch: [], hold: [], askedAfter: 0 };
      let bothOut = false;
      const seen = (list, other) => async (r) => {
        if (r.request().method() !== 'POST') return r.continue();
        const i = list.length;
        list.push({ stale: r.request().headers()['x-csrf-token'] === 'stale-token' });
        // Each first request waits for the other's, so both refusals come back together.
        if (i === 0) {
          await until(async () => other().length >= 1 || null, 30000, 100);
          bothOut = true;
        }
        const resp = await r.fetch();
        list[i].status = resp.status();
        list[i].at = Date.now();
        return r.fulfill({ response: resp });
      };
      try {
        await graph('Gateway repository', head());
        await panelRow(f).waitFor({ timeout: 30000 });
        await pg.route(csrf, async (r) => {
          if (!bothOut) {
            return r.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ token: 'stale-token' }) });
          }
          o.askedAfter++;
          // Held open so the second refusal lands while this request is still out.
          await sleep(2000);
          return r.continue();
        });
        await pg.route(fetchOp, seen(o.fetch, () => o.hold));
        await pg.route(holdOp, seen(o.hold, () => o.fetch));
        await button('Fetch', toolbar()).click();
        await panelRow(f).locator('input[type="checkbox"]').check();
        await until(async () => (o.hold.length >= 2 && o.hold[1].status && o.fetch.length >= 2 && o.fetch[1].status) || null, 60000, 250);
        await sleep(3000);
        await panelRow(f).locator('input[type="checkbox"]').uncheck().catch(() => {});
      } finally {
        await pg.unroute(fetchOp).catch(() => {});
        await pg.unroute(holdOp).catch(() => {});
        await pg.unroute(csrf).catch(() => {});
        await pg.goto('about:blank');
        asGw(`rm -f ${DATA}/${f}`);
      }
      const resent = (l) => l.length >= 2 && l[0].stale && l[0].status === 403 && !l[1].stale && l[1].status === 200;
      // Only requests within 5 s of the hold's refusal: the panel renews its hold every 20 s.
      const holdSoon = o.hold.filter((x) => !x.at || x.at - o.hold[0].at < 5000);
      // The two refusals must have landed while the first one's /csrf was still held (2 s), or a
      // second /csrf request would not have been needed even without the sharing.
      const together = o.fetch.length >= 1 && o.hold.length >= 1 && o.fetch[0].at && o.hold[0].at && Math.abs(o.fetch[0].at - o.hold[0].at) < 2000;
      return pass(together && o.askedAfter === 1 && o.fetch.length === 2 && resent(o.fetch) && holdSoon.length === 2 && resent(holdSoon), JSON.stringify(o));
    });

    // An operation first asks the gateway for its CSRF token; one that never answered held the
    // operation open for good, and with it the commit panel's check for ticked files that left.
    await check('Changes › toolbar Fetch with the CSRF token request never answering gives up on it within the minute and sends the operation', async () => {
      const glob = '**/data/git-config/csrf';
      const o = {};
      let sentAt = 0;
      const onReq = (q) => { if (q.url().endsWith('/data/git-config/config-fetch') && q.method() === 'POST') sentAt = Date.now(); };
      try {
        await open();
        // Never answered: the handler neither continues nor fulfils.
        await pg.route(glob, () => {});
        pg.on('request', onReq);
        const t0 = Date.now();
        await button('Fetch', toolbar()).click();
        o.sent = !!(await until(async () => sentAt || null, 90000, 500));
        o.afterMs = sentAt ? sentAt - t0 : null;
      } finally {
        pg.off('request', onReq);
        await pg.unroute(glob).catch(() => {});
        await pg.goto('about:blank');
      }
      // Sent once the token request is given up at 60 s, without a token (the gateway refuses it).
      return pass(o.sent && o.afterMs >= 55000, JSON.stringify(o));
    });

    await check('History › right-click › Cherry-pick onto the branch… (gateway configuration) applies a side branch\'s commit as the signed-in user', async () => {
      await waitSettled();
      const base = head();
      const f = `config/zz-web-pick-${RUN}.txt`;
      asGw(`echo p > ${DATA}/${f}`);
      cgit('.', `add ${f}`);
      cgit('.', `commit -q -m "web pick ${RUN}" --only ${f}`);
      const side = head();
      cgit('.', `branch web-pick-${RUN} ${side}`);
      cgit('.', `reset -q --keep ${base}`);
      const br = branchOf();
      await graph('Gateway repository', side);
      await rowMenu(side, `Cherry-pick onto ${br}…`);
      await confirm('Cherry-pick');
      const { h, drawn } = await movedOff('.', base);
      cgit('.', `branch -D web-pick-${RUN}`);
      return pass(h && h !== side && parentOf('.', h) === base && filesOf('.', h) === f && metaOf('.', h) === `admin|web pick ${RUN}` && onDisk(f) && drawn,
        `head ${h} files=${h && filesOf('.', h)} meta=${h && metaOf('.', h)} drawn=${drawn} ${await toastText()}`);
    });

    await check('History › the commit panel and the Revert and Cherry-pick confirms fit at 1366×640 with no page scroll', async () => {
      asGw(`mkdir -p ${DATA}/${RA}/web-sc-${RUN} && ${Array.from({ length: 15 }, (_, i) => `echo ${i + 1} > ${DATA}/${RA}/web-sc-${RUN}/f${i + 1}.txt`).join(' && ')}`);
      const at = head(RA);
      await graph(PA, at);
      await panelRow(`web-sc-${RUN}/f9.txt`).waitFor({ timeout: 30000 });
      const out = { panel: await scrolls(1366, 640) };
      for (const [item, kind] of [['Revert…', 'revert'], [`Cherry-pick onto ${branchOf(RA)}…`, 'pick']]) {
        await pg.setViewportSize({ width: 1366, height: 640 });
        await sleep(500);
        await rowMenu(at, item);
        await modal().waitFor({ timeout: 10000 });
        out[kind] = { inside: await inside(modal()), ...(await scrolls(1366, 640)) };
        await cancelModal();
      }
      asGw(`rm -rf ${DATA}/${RA}/web-sc-${RUN}`);
      const kept = head(RA) === at;
      return pass(!out.panel.page.length && !out.panel.stray.length && ['revert', 'pick'].every((k) => out[k].inside === true && !out[k].page.length && !out[k].stray.length) && kept,
        `${JSON.stringify(out)} HEAD kept=${kept}`);
    });

    await check('History › toolbar Push… on a project sends the branch and its new tag as the project\'s credential', async () => {
      if (branchOf(RA) !== 'main') cgit(RA, 'checkout -q main');
      await api('POST', '/project-pull', { project: PA });
      cgit(RA, `commit -q --allow-empty -m "web project push ${RUN}"`);
      cgit(RA, `tag -a web-pt-${RUN} -m "web project tag"`);
      const local = head(RA);
      await graph(PA, local);
      const who = await toolbar().getByText(/stored credential/).innerText().catch(() => '');
      const n = logLines().length;
      await button('Push…', toolbar()).click();
      await confirm('Push');
      const pushed = await until(async () => bareRev('dev', 'example-a', 'refs/heads/main') === local
        && bareRev('dev', 'example-a', `refs/tags/web-pt-${RUN}`) === cgit(RA, `rev-parse refs/tags/web-pt-${RUN}`), 30000);
      const lines = newLog(n);
      return pass(/As admin's stored credential/.test(who) && pushed && lines.some((l) => /-dev writer POST .*example-a.*git-receive-pack 200/.test(l)),
        `hint "${who}"; remote main=${bareRev('dev', 'example-a', 'refs/heads/main')} want ${local}; tag=${bareRev('dev', 'example-a', `refs/tags/web-pt-${RUN}`)} ${await toastText()}`);
    });

    await check('History › commit panel › Amend is off once the last commit is on the remote, and says so', async () => {
      asGw(`echo a > ${DATA}/${RA}/web-ap-${RUN}.txt`);
      await graph(PA, head(RA));
      await panelRow(`web-ap-${RUN}.txt`).waitFor({ timeout: 30000 });
      const off = await panel().getByLabel('Amend the last commit').isDisabled();
      const text = await panel().innerText();
      asGw(`rm -f ${DATA}/${RA}/web-ap-${RUN}.txt`);
      return pass(off && /Amend is off: the last commit is already on origin\/main/.test(text), `disabled=${off} panel "${text.replace(/\n/g, ' ').slice(0, 300)}"`);
    });

    await check('History › toolbar Push… › Cancel on a project pushes nothing', async () => {
      cgit(RA, `commit -q --allow-empty -m "web project cancel ${RUN}"`);
      const before = bareRev('dev', 'example-a', 'refs/heads/main');
      await graph(PA, head(RA));
      await button('Push…', toolbar()).click();
      await cancelModal();
      return pass(bareRev('dev', 'example-a', 'refs/heads/main') === before && head(RA) !== before, 'the remote moved');
    });

    await check('History › toolbar Fetch on a project shows ↓1 and changes no files', async () => {
      gc.remote = remoteCommit('dev', 'example-a', `echo t > web-pf-${RUN}.txt && git add -A && git commit -qm "web project fetch ${RUN}"`);
      await graph(PA, head(RA));
      await button('Fetch', toolbar()).click();
      const shown = await until(async () => /↓1$/.test(await aheadBehind()), 30000, 500);
      return pass(shown && cgit(RA, 'rev-parse refs/remotes/origin/main') === gc.remote && !onDisk(`${RA}/web-pf-${RUN}.txt`),
        `↑↓ "${await aheadBehind()}"; origin/main ${cgit(RA, 'rev-parse refs/remotes/origin/main')} want ${gc.remote} ${await toastText()}`);
    });

    await check('History › toolbar Pull on a project brings the remote commit in and the graph reloads (↓0)', async () => {
      if (!gc.remote) throw new Error('no fetched commit');
      await graph(PA, head(RA));
      const want = await pullText(RA);
      await button('Pull', toolbar()).click();
      const pulled = await until(async () => onDisk(`${RA}/web-pf-${RUN}.txt`), 30000);
      const anc = rsh(`docker exec -u 2003 ${E.CONTAINER} git -c safe.directory='*' -C ${DATA}/${RA} merge-base --is-ancestor ${gc.remote} HEAD && echo y || echo n`);
      const drawn = await commitRow(gc.remote).first().waitFor({ timeout: 20000 }).then(() => true, () => false);
      // Fetch already drew the commit (on origin/main); only a graph reloaded after the Pull shows ↓0.
      const after = await until(async () => /↓0$/.test(await aheadBehind()), 15000, 500);
      const ab = await aheadBehind();
      const last = await lastShows(want);
      // Back in step with the remote for the checks after these.
      await api('POST', '/project-push', { project: PA });
      return pass(pulled && anc === 'y' && drawn && after && last,
        `file=${pulled} ancestor=${anc} drawn=${drawn} ↑↓ after "${ab}"; last "${await lastLine().innerText().catch(() => '')}" want "${want}" ${await toastText()}`);
    });

    await check('History › toolbar Pull that would bring an unreadable project.json is refused in words, and changes nothing', async () => {
      const good = cgit(RA, 'show HEAD:project.json');
      const at = head(RA);
      remoteFiles('dev', 'example-a', { 'project.json': '{ not json\n' }, `web broken ${RUN}`);
      let said, plain, same;
      try {
        await api('POST', '/project-fetch', { project: PA });
        await graph(PA, at);
        await button('Pull', toolbar()).click();
        said = await pg.getByText(/Nothing was changed: \S+'s project\.json in origin\/main cannot be read/).first().waitFor({ timeout: 30000 }).then(() => true, () => false);
        plain = await pg.getByText(/^Success/).count();
        same = head(RA) === at && dexec(`cat ${DATA}/${RA}/project.json`).trim() === good.trim() && cgit(RA, 'status --porcelain') === '';
      } finally {
        remoteFiles('dev', 'example-a', { 'project.json': good + '\n' }, `web mended ${RUN}`);
        await api('POST', '/project-pull', { project: PA });
      }
      const mended = dexec(`cat ${DATA}/${RA}/project.json`).trim() === good.trim() && head(RA) !== at;
      return pass(said && plain === 0 && same && mended, `said=${said}; success toasts ${plain}; unchanged=${same}; mended=${mended} ${await toastText()}`);
    });

    await check('History › toolbar Pull while the project.json on disk is unreadable says it pulled and that the gateway still runs the version before, in a warning that stays, not as success', async () => {
      const good = cgit(RA, 'show HEAD:project.json');
      // By hand: the module refuses to bring one in.
      asGw(`echo '{ not json' > ${DATA}/${RA}/project.json`);
      cgit(RA, `commit -q -m "web broken by hand ${RUN}" -- project.json`);
      await api('POST', '/project-push', { project: PA });
      remoteFiles('dev', 'example-a', { [`web-nl-${RUN}.txt`]: 'n\n' }, `web other ${RUN}`);
      let warned, plain;
      try {
        await api('POST', '/project-fetch', { project: PA });
        await graph(PA, head(RA));
        await button('Pull', toolbar()).click();
        const note = pg.getByText(/project\.json cannot be read \(.+\), so the gateway still runs the version before/).first();
        warned = await note.waitFor({ timeout: 30000 }).then(() => true, () => false);
        await sleep(7000);
        warned = warned && await note.isVisible() && await pg.getByText(/^Pulled origin\/main into main/).first().isVisible();
        plain = await pg.getByText(/^Success/).count();
      } finally {
        remoteFiles('dev', 'example-a', { 'project.json': good + '\n' }, `web mended by hand ${RUN}`);
        await api('POST', '/project-pull', { project: PA });
      }
      const mended = dexec(`cat ${DATA}/${RA}/project.json`).trim() === good.trim();
      return pass(warned && plain === 0 && mended, `warning stays=${warned}; success toasts ${plain}; mended=${mended} ${await toastText()}`);
    });

    // ── Reset, Discard and Undo on a project (Separate) ──
    const undoBtn = () => pg.locator('.gitcfg-undo button');
    const undoWhy = async () => (await pg.locator('.gitcfg-undo').getAttribute('title').catch(() => '')) || '';
    const catIn = (rel) => dexec(`cat ${DATA}/${rel} 2>/dev/null || true`).trim();
    const backupsIn = (rel) => cgit(rel, "for-each-ref --format='%(refname)' refs/gitcfg/backup/").split('\n').filter(Boolean);
    const RS = `web-rs-${RUN}`;
    const resetDialog = (sha, mode, wait) => resetDialogIn(RA, sha, mode, wait);
    // The toolbar's Undo once it offers kind (or is disabled, with its reason, when kind is null).
    async function undoOffered(kind) {
      return until(async () => {
        const t = await undoBtn().innerText().catch(() => '');
        const on = await undoBtn().isEnabled().catch(() => false);
        // Off counts only once it says why: the button is also off while its state is loading.
        return kind ? t === `Undo ${kind}…` && on : !on && !!(await undoWhy());
      }, 30000, 500);
    }
    // ── Conflicts on a project (Separate) ──
    const VG = 'com.inductiveautomation.perspective/views/Main';
    const UG = 'ignition/script-python/util';
    await check('History › Conflicts (project) › toolbar Pull refused into the Conflicts state with the files, which fits 1366×640 with its list in a box of its own; Resolve conflicts… lists them; a view opens with Base, Ours and Theirs and the page fits 1366×640; Take theirs, Take ours and Edit merged… resolve them; Finish merge commits as the signed-in user', async () => {
      const T = `${RUN}c`;
      const MF = `web-mf-${RUN}.txt`;
      const view0 = cgit(RA, `show HEAD:${VIEW}`);
      const code0 = cgit(RA, `show HEAD:${CODE}`) + '\n';
      const tip = remoteFiles('dev', 'example-a', { [VIEW]: viewText(view0, `theirs ${T}`), [CODE]: code0 + `# theirs ${T}\n`, [MF]: 'theirs\n' }, `web theirs ${T}`);
      const ours = commitFiles(RA, { [VIEW]: viewText(view0, `ours ${T}`), [CODE]: code0 + `# ours ${T}\n`, [MF]: 'ours\n' }, `web ours ${T}`);
      await api('POST', '/project-fetch', { project: PA });
      await graph(PA, ours);
      const wantPull = await pullText(RA);
      const { said, listed, stateOk, stateFit } = await pullToResolve(button('Pull', toolbar()));
      const open = refAt(RA, 'MERGE_HEAD') === tip;
      // Each take's command, from the files git has unmerged before any is resolved.
      const want = { pull: wantPull, theirs: takeText(unmergedIn(RA, VG), 'theirs'), ours: takeText(unmergedIn(RA, UG), 'ours'),
        merged: takeText(unmergedIn(RA, MF), 'merged'), finish: 'git commit --no-edit' };
      const cmds = { pull: !!(await lastShows(want.pull)) };
      const rows = await conflicts().locator('li[data-path]').evaluateAll((els) => els.map((e) => e.dataset.path).sort().join(','));
      await openConflict(VG);
      const pane = (n) => cview().locator(`section.gitcfg-conflict-pane[aria-label="${n}"]`).innerText().catch(() => '');
      const sides = { base: await pane('Base'), ours: await pane('Ours (this gateway)'), theirs: await pane('Theirs (incoming)') };
      await shot('versioning-conflicts.png');
      // Each pane is headed once: the title, not a second copy above the diff's own header.
      const once = ['Base', 'Ours (this gateway)', 'Theirs (incoming)'].every((t, i) => [sides.base, sides.ours, sides.theirs][i].split(t).length === 2);
      const fit = await scrolls(1366, 640);
      const viewTook = await (async () => { await button('Take theirs', cview()).click();
        return !!(await until(async () => (await conflictRow(VG).count()) === 0, 20000, 500)); })();
      cmds.theirs = !!(await lastShows(want.theirs));
      const codeTook = await takeSide(UG, 'Take ours');
      cmds.ours = !!(await lastShows(want.ours));
      await openConflict(MF);
      await button('Edit merged…', cview()).click();
      const text = cview().getByLabel('Merged result');
      const markers = /<<<<<<< /.test(await text.inputValue());
      const editFit = await scrolls(1366, 640);
      await text.fill(`merged ${T}\n`);
      await button('Save merged', cview()).click();
      const mfTook = !!(await until(async () => (await conflictRow(MF).count()) === 0, 20000, 500));
      cmds.merged = !!(await lastShows(want.merged));
      await button('Finish merge', conflicts()).click();
      const { h: m, drawn } = await movedOff(RA, ours);
      cmds.finish = !!(await lastShows(want.finish));
      const done = m ? { parents: parentsOf(RA, m).join(',') === `${ours},${tip}`, meta: metaOf(RA, m),
        view: JSON.parse(catIn(`${RA}/${VIEW}`)).root.children[0].props.text, code: catIn(`${RA}/${CODE}`).split('\n').includes(`# ours ${T}`) && !catIn(`${RA}/${CODE}`).includes(`# theirs ${T}`),
        mf: catIn(`${RA}/${MF}`), merge: refAt(RA, 'MERGE_HEAD'), st: cgit(RA, `status --porcelain -- ${VIEW} ${CODE} ${MF}`) } : {};
      const panelGone = !!(await until(async () => (await conflicts().count()) === 0, 30000, 500));
      // Back in step with the remote for the checks after these.
      await api('POST', '/project-push', { project: PA });
      return pass(said && said.includes(CODE) && said.includes(VIEW) && said.includes(MF) && stateOk && listed && open && rows === [MF, UG, VG].sort().join(',')
        && once && sides.ours.includes(`ours ${T}`) && sides.theirs.includes(`theirs ${T}`) && !sides.base.includes(`ours ${T}`) && !sides.base.includes(`theirs ${T}`)
        && !fit.page.length && !fit.stray.length && markers && !editFit.page.length && !editFit.stray.length
        && viewTook && codeTook && mfTook && m && drawn && done.parents && done.meta === 'admin|Merge origin/main' && done.view === `theirs ${T}` && done.code
        && done.mf === `merged ${T}` && done.merge === '' && done.st === '' && panelGone
        && Object.keys(want).every((k) => cmds[k]),
      `said "${(said || '').replace(/\n/g, ' ')}" state ${JSON.stringify(stateFit)} listed=${listed} open=${open} rows ${rows}; once=${once} sides ${JSON.stringify(sides).slice(0, 300)}; fit ${JSON.stringify(fit)} edit ${JSON.stringify(editFit)} markers=${markers}; took ${viewTook} ${codeTook} ${mfTook}; merge ${m} ${JSON.stringify(done)} panel gone=${panelGone}; last action ${JSON.stringify(cmds)} want ${JSON.stringify(want)} ${await toastText()}`);
    });

    // The Designer's dialog keeps a resolved file's row, so there the other side can be taken after the
    // first (suite.js, by its call). The page drops the resource once its list is read again: until
    // then the other button is still there, and what it says must be what happened.
    await check('History › Conflicts (project) › Take ours then Take theirs on the same resource before the list is read again, and the reverse: the second is refused and says so, the file and the index keep the first, and the resource then leaves the list', async () => {
      const T = `${RUN}t`;
      const view0 = cgit(RA, `show HEAD:${VIEW}`);
      const code0 = cgit(RA, `show HEAD:${CODE}`) + '\n';
      const tip = remoteFiles('dev', 'example-a', { [VIEW]: viewText(view0, `theirs ${T}`), [CODE]: code0 + `# theirs ${T}\n` }, `web theirs ${T}`);
      const ours = commitFiles(RA, { [VIEW]: viewText(view0, `ours ${T}`), [CODE]: code0 + `# ours ${T}\n` }, `web ours ${T}`);
      const LIST = /\/data\/git-config\/conflicts\?/;
      const index = (f) => cgit(RA, `ls-files -s -- ${f}`).split('\n').map((l) => l.split(/\s+/).slice(1, 3).join(':')).join(',');
      const o = {};
      try {
        await api('POST', '/project-fetch', { project: PA });
        await graph(PA, ours);
        o.listed = (await pullToResolve(button('Pull', toolbar()))).listed;
        for (const [group, f, first, then, side] of [[UG, CODE, 'Take ours', 'Take theirs', ours], [VG, VIEW, 'Take theirs', 'Take ours', tip]]) {
          const r = o[f === CODE ? 'code' : 'view'] = {};
          await openConflict(group);
          // The list's reads wait here, as on a slow gateway, until the second button has been pressed.
          let release;
          const go = new Promise((done) => { release = done; });
          await pg.route(LIST, async (route) => { await go; await route.continue().catch(() => {}); });
          const posted = () => pg.waitForResponse((x) => x.url().includes('/data/git-config/resolve-conflict'), { timeout: 30000 }).then((x) => x.status());
          try {
            const one = posted(); await button(first, cview()).click(); r.first = await one;
            const two = posted(); await button(then, cview()).click(); r.second = await two;
            r.said = await pg.getByText('is not in conflict (it may have been resolved already)').first().waitFor({ timeout: 15000 }).then(() => true, () => false);
          } finally { release(); await pg.unroute(LIST); }
          r.disk = catIn(`${RA}/${f}`).trim() === cgit(RA, `show ${side}:${f}`).trim();
          r.index = index(f) === `${cgit(RA, `rev-parse ${side}:${f}`)}:0`;
          r.left = !!(await until(async () => (await conflictRow(group).count()) === 0, 30000, 500));
        }
      } finally {
        // Ends the merge (git merge --abort can refuse here) and levels with the remote again.
        cgit(RA, 'reset -q --hard origin/main');
        await plat('POST', '/scan/projects');
      }
      return pass(o.listed && ['code', 'view'].every((k) => o[k].first === 200 && o[k].second === 409 && o[k].said && o[k].disk && o[k].index && o[k].left),
        `${JSON.stringify(o)} ${await toastText()}`);
    });

    await check('History › Conflicts (project) › Finish merge is off with Commits off and Abort merge… with Reset and undo off, each saying why; Abort merge… › Cancel leaves it open; Abort merge puts HEAD and the files back and keeps the merge in a backup', async () => {
      const T = `${RUN}a`;
      const code0 = cgit(RA, `show HEAD:${CODE}`) + '\n';
      remoteFiles('dev', 'example-a', { [CODE]: code0 + `# theirs ${T}\n`, [`web-in-${RUN}.txt`]: 'in\n' }, `web theirs ${T}`);
      const ours = commitFiles(RA, { [CODE]: code0 + `# ours ${T}\n` }, `web ours ${T}`);
      const backups0 = backupsIn(RA);
      // A throw anywhere below would leave the merge open, and every check after this would run
      // against it: the finally aborts it and levels the branch with the remote on every path.
      try {
        await api('POST', '/project-fetch', { project: PA });
        await graph(PA, ours);
        const { listed } = await pullToResolve(button('Pull', toolbar()));
        const finishBtn = () => button('Finish merge', conflicts());
        const abortBtn = () => button('Abort merge…', conflicts());
        let commitsOff, resetOff;
        // Put the policy back even when a step throws: left off, every commit check after this fails.
        // api() does not throw on an HTTP error, so a refused restore fails the check here.
        try {
          await api('POST', '/policy', { designerCommit: false });
          await graph(PA, ours);
          await conflicts().waitFor({ timeout: 30000 });
          commitsOff = { finish: await finishBtn().isDisabled(), why: await finishBtn().getAttribute('title') };
          await api('POST', '/policy', { resetUndo: false });
          await graph(PA, ours);
          await conflicts().waitFor({ timeout: 30000 });
          resetOff = { abort: await abortBtn().isDisabled(), why: await abortBtn().getAttribute('title') };
        } finally {
          const restored = await api('POST', '/policy', {});
          if (!ok(restored)) throw new Error(`the policy was not put back: ${restored.status} ${restored.text.slice(0, 200)}`);
        }
        await graph(PA, ours);
        await conflicts().waitFor({ timeout: 30000 });
        await abortBtn().click();
        await cancelModal();
        const keptOpen = refAt(RA, 'MERGE_HEAD') !== '';
        await abortBtn().click();
        await confirm('Abort merge');
        const ended = !!(await until(async () => refAt(RA, 'MERGE_HEAD') === '', 30000, 500));
        const lastAbort = !!(await lastShows('git merge --abort'));
        const panelGone = !!(await until(async () => (await conflicts().count()) === 0, 30000, 500));
        const added = backupsIn(RA).filter((b) => !backups0.includes(b));
        const out = { head: head(RA) === ours, code: catIn(`${RA}/${CODE}`).split('\n').includes(`# ours ${T}`) && !catIn(`${RA}/${CODE}`).includes(`# theirs ${T}`),
          incoming: onDisk(`${RA}/web-in-${RUN}.txt`), st: cgit(RA, `status --porcelain -- ${CODE} web-in-${RUN}.txt`), added,
          kept: added.length === 1 && /<<<<<<< /.test(cgit(RA, `show ${added[0]}:${CODE}`)) };
        return pass(listed && commitsOff.finish && /^Commits are off/.test(commitsOff.why || '') && resetOff.abort && /^Reset, discard and undo are off/.test(resetOff.why || '')
          && keptOpen && ended && lastAbort && panelGone && out.head && out.code && !out.incoming && out.st === '' && out.kept,
        `listed=${listed} commits off ${JSON.stringify(commitsOff)} reset off ${JSON.stringify(resetOff)} cancel kept open=${keptOpen} ended=${ended} last git merge --abort=${lastAbort} panel gone=${panelGone} ${JSON.stringify(out)} ${await toastText()}`);
      } finally {
        // Ends the merge and levels with the remote again for the checks after these. Not git merge
        // --abort: with the merge left open by a throw it refused ("Entry … not uptodate. Cannot merge.").
        cgit(RA, 'reset -q --hard origin/main');
        await plat('POST', '/scan/projects');
      }
    });

    // A resolve refetches the open file even when the gateway refuses it, and the merge editor once
    // gave way to "Loading" for it: the textarea came back new, its caret and focus gone. Save merged
    // is disabled while the resolve runs, which drops focus to the page whatever it was.
    await check('History › Conflicts (project) › a refused Save merged keeps the merge editor and puts focus back in the text with its caret where it was; a Save merged that resolves the last file puts focus on the Conflicts list', async () => {
      const T = `${RUN}e`;
      const code0 = cgit(RA, `show HEAD:${CODE}`) + '\n';
      remoteFiles('dev', 'example-a', { [CODE]: code0 + `# theirs ${T}\n` }, `web theirs ${T}`);
      const ours = commitFiles(RA, { [CODE]: code0 + `# ours ${T}\n` }, `web ours ${T}`);
      const o = {};
      try {
        await api('POST', '/project-fetch', { project: PA });
        await graph(PA, ours);
        o.listed = (await pullToResolve(button('Pull', toolbar()))).listed;
        await openConflict(UG);
        await button('Edit merged…', cview()).click();
        const text = cview().getByLabel('Merged result');
        await text.waitFor({ timeout: 15000 });
        const el = await text.elementHandle();
        const value = await text.inputValue();
        // The caret on the line between the two sides, which still has the markers round it.
        const at = value.indexOf('=======');
        await text.focus();
        await el.evaluate((e, n) => e.setSelectionRange(n, n), at);
        const save = button('Save merged', cview());
        const saveEl = await save.elementHandle();
        const reread = pg.waitForResponse((r) => r.url().includes('/data/git-config/conflict-file?') && r.request().method() === 'GET', { timeout: 30000 });
        await pg.keyboard.press('Tab');
        o.tabbed = await saveEl.evaluate((e) => e === document.activeElement);
        await pg.keyboard.press('Enter');
        o.refused = await pg.getByText('The merged text still has conflict markers').first().waitFor({ timeout: 30000 }).then(() => true, () => false);
        o.reread = await reread.then(() => true, () => false);
        await pg.evaluate(() => new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(() => r()))));
        o.kept = await el.evaluate((e) => e.isConnected);
        o.back = await until(() => el.evaluate((e, n) => (e === document.activeElement && e.selectionStart === n && e.selectionEnd === n
          ? { focused: true, caret: true } : null), at), 5000, 100)
          || await el.evaluate((e, n) => ({ focused: e === document.activeElement, caret: e.selectionStart === n && e.selectionEnd === n, on: document.activeElement?.outerHTML.slice(0, 80) }), at);
        o.text = (await text.inputValue()) === value;
        o.open = refAt(RA, 'MERGE_HEAD') !== '';
        // Now a text git takes, saved from the keyboard: the view closes with the last file, and
        // focus goes to the list in its place, not to the page.
        await el.evaluate((e) => { e.select(); });
        await pg.keyboard.type(`merged ${T}\n`);
        await pg.keyboard.press('Tab');
        o.tabbed2 = await saveEl.evaluate((e) => e === document.activeElement);
        await pg.keyboard.press('Enter');
        o.closed = !!(await until(async () => (await cview().count()) === 0, 30000, 500));
        o.listFocus = await until(() => pg.evaluate(() => !!document.activeElement?.closest('[aria-label="Conflicts"]')), 5000, 100)
          || await pg.evaluate(() => document.activeElement?.outerHTML.slice(0, 80) || 'none');
      } finally {
        // Ends the merge (git merge --abort can refuse here) and levels with the remote again.
        cgit(RA, 'reset -q --hard origin/main');
        await plat('POST', '/scan/projects');
      }
      return pass(o.listed && o.tabbed && o.refused && o.reread && o.kept && o.back.focused && o.back.caret && o.text && o.open
        && o.tabbed2 && o.closed && o.listFocus === true,
        `${JSON.stringify(o)} ${await toastText()}`);
    });

    // The merge editor's text once outlived its file: with the open file resolved elsewhere, the
    // poll moved the view to the resource's other file and Save merged wrote the text into that one.
    // The util resource in conflict with two files, code.py and a text file beside it; dropTwo ends
    // the merge and takes the text file out of the project and its remote again.
    async function twoFileConflict(T) {
      const TWO = `${UG}/web-two-${T}.txt`;
      commitFiles(RA, { [TWO]: 'base\n' }, `web two base ${T}`);
      await api('POST', '/project-push', { project: PA });
      const code0 = cgit(RA, `show HEAD:${CODE}`) + '\n';
      remoteFiles('dev', 'example-a', { [CODE]: code0 + `# theirs ${T}\n`, [TWO]: `theirs ${T}\n` }, `web theirs ${T}`);
      const ours = commitFiles(RA, { [CODE]: code0 + `# ours ${T}\n`, [TWO]: `ours ${T}\n` }, `web ours ${T}`);
      await api('POST', '/project-fetch', { project: PA });
      return { TWO, ours, name: `web-two-${T}.txt` };
    }
    async function dropTwo(TWO) {
      cgit(RA, 'reset -q --hard origin/main');
      if (cgit(RA, `ls-files -- ${TWO}`)) {
        cgit(RA, `rm -q -- ${TWO}`);
        cgit(RA, `commit -q -m "web two gone ${RUN}" --only -- ${TWO}`);
        await api('POST', '/project-push', { project: PA });
      }
      await plat('POST', '/scan/projects');
    }
    await check('History › Conflicts (project) › text typed for one file is never saved into another: the open file resolved outside the page closes its merge editor, and the other file stays in conflict and untouched', async () => {
      const T = `${RUN}f`;
      const { TWO, ours, name } = await twoFileConflict(T);
      const o = {};
      try {
        await graph(PA, ours);
        o.listed = (await pullToResolve(button('Pull', toolbar()))).listed;
        await openConflict(UG);
        const files = cview().getByRole('group', { name: 'Files in conflict' });
        await files.getByRole('button', { name, exact: true }).click();
        await button('Edit merged…', cview()).click();
        const text = cview().getByLabel('Merged result');
        await text.fill(`typed for two ${T}\n`);
        // Resolved by someone else; the next conflicts poll drops it from the resource.
        cgit(RA, `checkout -q --theirs -- ${TWO}`);
        cgit(RA, `add -- ${TWO}`);
        o.dropped = !!(await until(async () => (await files.count()) === 0, 40000, 500));
        // The other file loaded: its panes, or (the fault) the editor with the typed text.
        o.loaded = !!(await until(async () => (await text.count()) + (await cview().locator('.gitcfg-conflict-panes').count()) > 0, 15000, 200));
        await pg.evaluate(() => new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(() => r()))));
        o.editor = await text.count();
        const save = button('Save merged', cview());
        if (await save.count()) {
          const posted = pg.waitForResponse((r) => r.url().includes('/data/git-config/resolve-conflict'), { timeout: 30000 });
          await save.click();
          await posted.catch(() => null);
        }
        o.codeUnmerged = cgit(RA, `ls-files -u -- ${CODE}`) !== '';
        o.codeClean = !catIn(`${RA}/${CODE}`).includes(`typed for two ${T}`);
        o.open = refAt(RA, 'MERGE_HEAD') !== '';
      } finally {
        await dropTwo(TWO);
      }
      o.gone = cgit(RA, `ls-files -- ${TWO}`) === '' && !onDisk(`${RA}/${TWO}`) && cgit(RA, 'rev-parse HEAD') === cgit(RA, 'rev-parse origin/main');
      return pass(o.listed && o.dropped && o.loaded && o.editor === 0 && o.codeUnmerged && o.codeClean && o.open && o.gone,
        `${JSON.stringify(o)} ${await toastText()}`);
    });

    // Focus after a resolve: a refusal of a button the click did not focus (Safari, Firefox on
    // macOS), and a success that leaves the resource one file, whose file buttons then go.
    await check('History › Conflicts (project) › a refused Take ours clicked without focus leaves focus in the conflict view; Save merged on one of two files leaves focus in the view once the resource is down to one file', async () => {
      const T = `${RUN}h`;
      const WHY = `web resolve refused ${RUN}`;
      const { TWO, ours, name } = await twoFileConflict(T);
      const isResolve = (u) => u.pathname.endsWith('/data/git-config/resolve-conflict');
      const refuse = (r) => r.fulfill({ status: 500, contentType: 'application/json', body: JSON.stringify({ error: WHY }) });
      const inView = () => pg.evaluate(() => { const a = document.activeElement;
        return a && a.tagName === 'BUTTON' && !!a.closest('.gitcfg-conflict-view') ? a.textContent.trim() : null; });
      const where = () => pg.evaluate(() => document.activeElement?.outerHTML.slice(0, 80) || 'none');
      const o = {};
      try {
        await graph(PA, ours);
        o.listed = (await pullToResolve(button('Pull', toolbar()))).listed;
        await openConflict(UG);
        const files = cview().getByRole('group', { name: 'Files in conflict' });
        await files.waitFor({ timeout: 15000 });
        await pg.route(isResolve, refuse);
        try {
          await pg.evaluate(() => document.activeElement?.blur());
          const said = pg.getByText(WHY).first().waitFor({ timeout: 30000 }).then(() => true, () => false);
          await button('Take ours', cview()).evaluate((b) => b.click());
          o.refused = await said;
          o.refusedFocus = await until(inView, 5000, 100);
          if (!o.refusedFocus) o.refusedAt = await where();
        } finally {
          await pg.unroute(isResolve, refuse).catch(() => {});
        }
        await files.getByRole('button', { name, exact: true }).click();
        await button('Edit merged…', cview()).click();
        const text = cview().getByLabel('Merged result');
        await text.fill(`merged two ${T}\n`);
        await pg.keyboard.press('Tab');
        await pg.keyboard.press('Enter');
        o.one = !!(await until(async () => (await files.count()) === 0, 30000, 200));
        o.savedFocus = await until(inView, 5000, 100);
        if (!o.savedFocus) o.savedAt = await where();
        o.twoResolved = cgit(RA, `ls-files -u -- ${TWO}`) === '' && catIn(`${RA}/${TWO}`) === `merged two ${T}`;
        o.codeUnmerged = cgit(RA, `ls-files -u -- ${CODE}`) !== '';
      } finally {
        await pg.unroute(isResolve, refuse).catch(() => {});
        await dropTwo(TWO);
      }
      return pass(o.listed && o.refused && !!o.refusedFocus && o.one && !!o.savedFocus && o.twoResolved && o.codeUnmerged,
      `${JSON.stringify(o)} ${await toastText()}`);
    });

    // The focus a resolve leaves for the list once waited for it whatever the user did meanwhile:
    // with the list slow or failing, it took focus from the text being typed when the list came.
    await check('History › Conflicts (project) › with the conflicts list failing after a resolve, the user goes on to the other file and types: focus stays in the text when the list arrives', async () => {
      const T = `${RUN}j`;
      const { TWO, ours, name } = await twoFileConflict(T);
      const isList = (u) => u.pathname.endsWith('/data/git-config/conflicts');
      const failList = (r) => (r.request().method() === 'GET'
        ? r.fulfill({ status: 500, contentType: 'application/json', body: JSON.stringify({ error: `web list refused ${RUN}` }) }) : r.continue());
      const o = {};
      try {
        await graph(PA, ours);
        o.listed = (await pullToResolve(button('Pull', toolbar()))).listed;
        await openConflict(UG);
        const files = cview().getByRole('group', { name: 'Files in conflict' });
        await files.getByRole('button', { name, exact: true }).click();
        await button('Edit merged…', cview()).click();
        await cview().getByLabel('Merged result').fill(`merged two ${T}\n`);
        await pg.route(isList, failList);
        try {
          const failed = pg.waitForResponse((r) => isList(new URL(r.url())) && r.status() === 500, { timeout: 30000 }).then(() => true, () => false);
          await pg.keyboard.press('Tab');
          await pg.keyboard.press('Enter');
          o.listFailed = await failed;
          o.resolved = !!(await until(async () => cgit(RA, `ls-files -u -- ${TWO}`) === '', 15000, 500));
          // The list still shows both files: the user opens the other one and types.
          await files.getByRole('button', { name: 'code.py', exact: true }).click();
          await button('Edit merged…', cview()).click();
          const text = cview().getByLabel('Merged result');
          await text.click();
          // The click puts the caret where it lands, in the middle of the text: type at its end.
          await pg.keyboard.press('Control+End');
          await pg.keyboard.type(`typing ${T}`);
          o.typing = await text.evaluate((e) => e === document.activeElement);
        } finally {
          await pg.unroute(isList, failList).catch(() => {});
        }
        // The next poll brings the list without the resolved file.
        o.arrived = !!(await until(async () => (await files.count()) === 0, 40000, 200));
        await pg.evaluate(() => new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(() => r()))));
        o.stillTyping = await pg.evaluate(() => document.activeElement?.getAttribute('aria-label') || document.activeElement?.tagName || 'none');
        const typed = await cview().getByLabel('Merged result').inputValue().catch(() => '');
        o.text = typed.endsWith(`typing ${T}`);
        if (!o.text) o.typed = typed.slice(-80);
      } finally {
        await pg.unroute(isList, failList).catch(() => {});
        await dropTwo(TWO);
      }
      return pass(o.listed && o.listFailed && o.resolved && o.typing && o.arrived && o.stillTyping === 'Merged result' && o.text,
        `${JSON.stringify(o)} ${await toastText()}`);
    });

    // A conflict file that could not be read once showed Loading for ever.
    await check('History › Conflicts (project) › a conflict file that cannot be read says so with the gateway\'s words and a Try again, which then shows its sides', async () => {
      const T = `${RUN}g`;
      const WHY = `web conflict read refused ${RUN}`;
      const code0 = cgit(RA, `show HEAD:${CODE}`) + '\n';
      remoteFiles('dev', 'example-a', { [CODE]: code0 + `# theirs ${T}\n` }, `web theirs ${T}`);
      const ours = commitFiles(RA, { [CODE]: code0 + `# ours ${T}\n` }, `web ours ${T}`);
      const isFile = (u) => u.pathname.endsWith('/data/git-config/conflict-file');
      const fail = (r) => r.fulfill({ status: 500, contentType: 'application/json', body: JSON.stringify({ error: WHY }) });
      const o = {};
      try {
        await api('POST', '/project-fetch', { project: PA });
        await graph(PA, ours);
        o.listed = (await pullToResolve(button('Pull', toolbar()))).listed;
        await pg.route(isFile, fail);
        try {
          await openConflict(UG);
          const alert = cview().getByRole('alert').filter({ hasText: WHY });
          o.said = await alert.waitFor({ timeout: 30000 }).then(() => true, () => false);
          o.panesWhileFailing = await cview().locator('.gitcfg-conflict-panes').count();
        } finally {
          await pg.unroute(isFile, fail).catch(() => {});
        }
        await button('Try again', cview()).click().catch(() => {});
        o.sides = await cview().locator('.gitcfg-conflict-panes').waitFor({ timeout: 30000 }).then(() => true, () => false);
        o.gone = await cview().getByRole('alert').filter({ hasText: WHY }).count();
      } finally {
        await pg.unroute(isFile, fail).catch(() => {});
        cgit(RA, 'reset -q --hard origin/main');
        await plat('POST', '/scan/projects');
      }
      return pass(o.listed && o.said && o.panesWhileFailing === 0 && o.sides && o.gone === 0, `${JSON.stringify(o)} ${await toastText()}`);
    });

    await check('History › right-click › Reset main to here… (project) lists the commits leaving; Mixed moves the branch and keeps the files as uncommitted changes', async () => {
      const base = head(RA);
      asGw(`mkdir -p ${DATA}/${RA}/${RS} && echo 1 > ${DATA}/${RA}/${RS}/one.txt && echo 2 > ${DATA}/${RA}/${RS}/two.txt`);
      cgit(RA, `add ${RS}/one.txt`);
      cgit(RA, `commit -q -m "web reset one ${RUN}" --only ${RS}/one.txt`);
      cgit(RA, `add ${RS}/two.txt`);
      cgit(RA, `commit -q -m "web reset two ${RUN}" --only ${RS}/two.txt`);
      gc.rsBase = base;
      gc.rsTip = head(RA);
      await graph(PA, gc.rsTip);
      // Hard is the default since 4.12.0; Mixed is behind Advanced.
      const text = await resetDialog(base, 'Mixed');
      await button('Reset', modal()).click();
      const moved = await until(async () => head(RA) === base, 30000, 500);
      const st = cgit(RA, `status --porcelain -uall -- ${RS}`);
      return pass(/2 commit\(s\) leave main/.test(text) && text.includes(`web reset one ${RUN}`) && text.includes(`web reset two ${RUN}`) && moved
        && st === `?? ${RS}/one.txt\n?? ${RS}/two.txt`,
      `dialog "${text.replace(/\n/g, ' ').slice(0, 300)}"; moved=${moved} status ${JSON.stringify(st)} ${await toastText()}`);
    });

    await check('History › toolbar Undo reset… says what it will do, then puts the branch back', async () => {
      await graph(PA, gc.rsBase);
      const offered = await undoOffered('reset');
      await undoBtn().click();
      const will = await modal().innerText();
      await confirm('Undo');
      const back = await until(async () => head(RA) === gc.rsTip, 30000, 500);
      const st = cgit(RA, `status --porcelain -uall -- ${RS}`);
      return pass(offered && /Moves main back to/.test(will) && will.includes(gc.rsTip.slice(0, 7)) && back && st === '',
        `offered=${!!offered} will "${will.replace(/\n/g, ' ')}" back=${back} status ${JSON.stringify(st)} ${await toastText()}`);
    });

    await check('History › Reset… Hard previews the files and the uncommitted edit, keeps them in a backup, and moves the branch', async () => {
      asGw(`echo dirty > ${DATA}/${RA}/${RS}/one.txt`);
      await graph(PA, gc.rsTip);
      const text = await resetDialog(gc.rsBase, 'Hard', /uncommitted change\(s\) are overwritten/);
      const before = backupsIn(RA);
      await button('Reset', modal()).click();
      const moved = await until(async () => head(RA) === gc.rsBase, 30000, 500);
      const b = backupsIn(RA).filter((x) => !before.includes(x));
      gc.rsBackup = b[0];
      const kept = b[0] ? cgit(RA, `show ${b[0]}:${RS}/one.txt`) : '';
      return pass(/2 file\(s\) change on disk/.test(text) && text.includes(`${RS}/one.txt`) && text.includes(`${RS}/two.txt`) && moved
        && !onDisk(`${RA}/${RS}/one.txt`) && !onDisk(`${RA}/${RS}/two.txt`) && b.length === 1 && kept === 'dirty'
        && cgit(RA, `rev-parse ${b[0]}~1`) === gc.rsTip,
      `dialog "${text.replace(/\n/g, ' ').slice(0, 400)}"; moved=${moved} backups ${b.join(' ')} kept "${kept}" ${await toastText()}`);
    });

    await check('History › toolbar Undo reset… after a hard reset puts the commits, the files and the uncommitted edit back', async () => {
      await graph(PA, gc.rsBase);
      const offered = await undoOffered('reset');
      await undoBtn().click();
      const will = await modal().innerText();
      await confirm('Undo');
      const back = await until(async () => head(RA) === gc.rsTip, 30000, 500);
      const one = catIn(`${RA}/${RS}/one.txt`);
      const two = catIn(`${RA}/${RS}/two.txt`);
      cgit(RA, `checkout -q -- ${RS}/one.txt`);
      return pass(offered && will.includes(gc.rsBackup || '-') && back && one === 'dirty' && two === '2',
        `offered=${!!offered} will "${will.replace(/\n/g, ' ')}" back=${back} one="${one}" two="${two}" ${await toastText()}`);
    });

    await check('History › Reset… below the upstream is refused in the dialog with the reason; Reset is off and nothing moves', async () => {
      const at = head(RA);
      const below = cgit(RA, 'rev-parse origin/main~1');
      await graph(PA, at);
      const text = await resetDialog(below, null, /below origin\/main/);
      const alert = await modal().locator('[role="alert"]').innerText().catch(() => '');
      const off = await button('Reset', modal()).isDisabled();
      await cancelModal();
      return pass(/Refused: this would move main below origin\/main/.test(alert) && off && head(RA) === at,
        `alert "${alert}" disabled=${off} dialog "${text.replace(/\n/g, ' ').slice(0, 200)}" HEAD kept=${head(RA) === at}`);
    });

    await check('History › commit panel › Discard… puts the ticked resource back and keeps the change in a backup; Undo discard… restores it', async () => {
      asGw(`echo changed > ${DATA}/${RA}/${RS}/two.txt && echo new > ${DATA}/${RA}/web-dc-${RUN}.txt`);
      const at = head(RA);
      await graph(PA, at);
      await panelRow(`${RS}/two.txt`).waitFor({ timeout: 30000 });
      await panelRow(`${RS}/two.txt`).locator('input[type="checkbox"]').check();
      await button('Discard…', panel()).click();
      const said = await modal().innerText();
      const before = backupsIn(RA);
      await confirm('Discard');
      const put = await until(async () => catIn(`${RA}/${RS}/two.txt`) === '2', 30000, 500);
      const b = backupsIn(RA).filter((x) => !before.includes(x));
      const kept = b[0] ? cgit(RA, `show ${b[0]}:${RS}/two.txt`) : '';
      const other = onDisk(`${RA}/web-dc-${RUN}.txt`);
      await graph(PA, at);
      const offered = await undoOffered('discard');
      await undoBtn().click();
      await confirm('Undo');
      const back = await until(async () => catIn(`${RA}/${RS}/two.txt`) === 'changed', 30000, 500);
      cgit(RA, `checkout -q -- ${RS}/two.txt`);
      return pass(said.includes(`${RS}/two.txt`) && put && b.length === 1 && kept === 'changed' && other && head(RA) === at && offered && back,
        `confirm "${said.replace(/\n/g, ' ').slice(0, 200)}" put back=${put} backup ${b.join(' ')} kept "${kept}" untouched other=${other} undo offered=${!!offered} back=${back} ${await toastText()}`);
    });

    await check('History › toolbar Undo commit… after a panel commit puts the change back as uncommitted', async () => {
      const at = head(RA);
      await graph(PA, at);
      await panelRow(`web-dc-${RUN}.txt`).waitFor({ timeout: 30000 });
      await panelRow(`web-dc-${RUN}.txt`).locator('input[type="checkbox"]').check();
      await panel().getByLabel('Commit message').fill(`web undo commit ${RUN}`);
      await button('Commit 1', panel()).click();
      const { h } = await movedOff(RA, at);
      // The commit's own command first, so the line going away below is Undo's doing.
      const committed = !!(await lastShows(`git add -A -- web-dc-${RUN}.txt\ngit commit --only -m 'web undo commit ${RUN}' -- web-dc-${RUN}.txt`));
      const offered = await undoOffered('commit');
      await undoBtn().click();
      const note = await modal().locator('.gitcfg-undo-nogit').innerText().catch(() => '');
      await confirm('Undo');
      const back = await until(async () => head(RA) === at, 30000, 500);
      const st = cgit(RA, `status --porcelain -- web-dc-${RUN}.txt`);
      const noLine = !!(await until(async () => (await lastLine().count()) === 0, 20000, 300));
      return pass(h && offered && back && st === `?? web-dc-${RUN}.txt` && committed
        && note === 'Git has no undo command: it keeps no record of the last action. The gateway kept one, and the backup it saved, so it can put things back.' && noLine,
        `commit ${h} offered=${!!offered} back=${back} status ${JSON.stringify(st)}; last after commit=${committed}, note "${note}", no last action after Undo=${noLine} (now "${await lastLine().innerText().catch(() => '')}") ${await toastText()}`);
    });

    await check('History › toolbar Undo is off once a newer commit is made, and says why', async () => {
      const at = head(RA);
      await graph(PA, at);
      await panelRow(`web-dc-${RUN}.txt`).waitFor({ timeout: 30000 });
      await panelRow(`web-dc-${RUN}.txt`).locator('input[type="checkbox"]').check();
      await panel().getByLabel('Commit message').fill(`web undo moved ${RUN}`);
      await button('Commit 1', panel()).click();
      const { h } = await movedOff(RA, at);
      const was = await undoOffered('commit');
      cgit(RA, `commit -q --allow-empty -m "web later ${RUN}"`);
      await graph(PA, head(RA));
      const off = await undoOffered(null);
      const why = await undoWhy();
      return pass(h && was && off && /HEAD has moved since/.test(why), `commit ${h} offered first=${!!was} off after=${!!off} title "${why}"`);
    });

    await check('History › while the toolbar\'s Push is sending a commit, Undo commit… is refused, saying so, and Amend is off with the reason; the commit stays and arrives', async () => {
      asGw(`echo p > ${DATA}/${RA}/web-uf-${RUN}.txt`);
      const at = head(RA);
      await graph(PA, at);
      await panelRow(`web-uf-${RUN}.txt`).waitFor({ timeout: 30000 });
      await panelRow(`web-uf-${RUN}.txt`).locator('input[type="checkbox"]').check();
      await panel().getByLabel('Commit message').fill(`web in flight ${RUN}`);
      await button('Commit 1', panel()).click();
      const { h } = await movedOff(RA, at);
      const offered = await undoOffered('commit');
      // Something still to commit: the panel, and its Amend box, show only then.
      const left = `${DATA}/${RA}/web-ug-${RUN}.txt`;
      asGw(`echo q > ${left}`);
      const n = logLines().length;
      srv(`touch ${D}/hold-example-a`);
      let held, said, hint, amendOff, kept;
      try {
        await button('Push…', toolbar()).click();
        await confirm('Push');
        held = !!(await until(async () => logLines().slice(n).some((l) => / HOLD .*example-a/.test(l)), 20000, 200));
        await undoBtn().click();
        await confirm('Undo');
        said = await pg.getByText('The commit cannot be undone now: it is being pushed. Wait for the push to end.').first().waitFor({ timeout: 15000 }).then(() => true, () => false);
        await graph(PA, h);
        hint = await panel().getByText('Amend is off: the last commit is being pushed.').waitFor({ timeout: 15000 }).then(() => true, () => false);
        amendOff = await panel().getByLabel('Amend the last commit').isDisabled();
        kept = head(RA) === h;
      } finally { srv(`rm -f ${D}/hold-example-a`); asGw(`rm -f ${left}`); }
      const arrived = await until(async () => bareRev('dev', 'example-a', 'refs/heads/main') === h, 60000);
      return pass(h && offered && held && said && hint && amendOff && kept && arrived,
        `commit ${h} offered=${!!offered} push held=${held}; Undo refused=${said}; Amend hint=${hint} off=${amendOff}; HEAD kept=${kept}; arrived=${!!arrived} ${await toastText()}`);
    });

    await check('History › toolbar Undo is off once the commit is pushed, and says why', async () => {
      asGw(`echo p > ${DATA}/${RA}/web-up-${RUN}.txt`);
      const at = head(RA);
      await graph(PA, at);
      await panelRow(`web-up-${RUN}.txt`).waitFor({ timeout: 30000 });
      await panelRow(`web-up-${RUN}.txt`).locator('input[type="checkbox"]').check();
      await panel().getByLabel('Commit message').fill(`web undo pushed ${RUN}`);
      await button('Commit 1', panel()).click();
      const { h } = await movedOff(RA, at);
      const was = await undoOffered('commit');
      await button('Push…', toolbar()).click();
      await confirm('Push');
      const pushed = await until(async () => bareRev('dev', 'example-a', 'refs/heads/main') === h, 30000);
      const off = await undoOffered(null);
      const why = await undoWhy();
      return pass(h && was && pushed && off && /already on origin\/main/.test(why), `commit ${h} offered first=${!!was} pushed=${!!pushed} off=${!!off} title "${why}" ${await toastText()}`);
    });

    await check('History › with Reset and undo off in the Git policy, Reset…, Discard… and Undo are off and say why', async () => {
      asGw(`echo off > ${DATA}/${RA}/web-off-${RUN}.txt`);
      const r = await api('POST', '/policy', { resetUndo: false });
      const at = head(RA);
      await graph(PA, at);
      await panelRow(`web-off-${RUN}.txt`).waitFor({ timeout: 30000 });
      await panelRow(`web-off-${RUN}.txt`).locator('input[type="checkbox"]').check();
      const discardOff = await button('Discard…', panel()).isDisabled();
      const discardWhy = await button('Discard…', panel()).getAttribute('title');
      const undoOff = await undoOffered(null);
      const why = await undoWhy();
      await commitRow(cgit(RA, 'rev-parse HEAD~1')).locator('.gitcfg-graph-subject').click({ button: 'right' });
      const item = ctxMenu().getByRole('menuitem', { name: 'Reset main to here…', exact: true });
      const itemOff = await item.isDisabled();
      const itemWhy = await item.getAttribute('title');
      await pg.keyboard.press('Escape');
      await api('POST', '/policy', {});
      asGw(`rm -f ${DATA}/${RA}/web-off-${RUN}.txt`);
      const re = /^Reset, discard and undo are off/;
      return pass(ok(r) && discardOff && re.test(discardWhy || '') && undoOff && re.test(why) && itemOff && re.test(itemWhy || '') && head(RA) === at,
        `policy ${r.status}; discard off=${discardOff} "${discardWhy}"; undo off=${!!undoOff} "${why}"; menu off=${itemOff} "${itemWhy}"`);
    });

    await check('History › the Reset dialog, the Discard and Undo confirms fit at 1366×640 with no page scroll; Cancel changes nothing', async () => {
      asGw(`mkdir -p ${DATA}/${RA}/web-rf-${RUN} && ${Array.from({ length: 12 }, (_, i) => `echo ${i + 1} > ${DATA}/${RA}/web-rf-${RUN}/f${i + 1}.txt`).join(' && ')}`);
      cgit(RA, `add web-rf-${RUN}`);
      cgit(RA, `commit -q -m "web reset fit ${RUN}" --only web-rf-${RUN}`);
      for (let i = 0; i < 6; i++) cgit(RA, `commit -q --allow-empty -m "web reset fit ${i} ${RUN}"`);
      const at = head(RA);
      const target = cgit(RA, 'rev-parse HEAD~7');
      asGw(`echo dirty > ${DATA}/${RA}/web-rf-${RUN}/f1.txt && echo dirty > ${DATA}/${RA}/web-rf-${RUN}/f2.txt && echo new > ${DATA}/${RA}/web-rf-new-${RUN}.txt`);
      await graph(PA, at);
      const out = {};
      let kept = false;
      try {
        await pg.setViewportSize({ width: 1366, height: 640 });
        await sleep(500);
        await resetDialog(target, 'Hard', /uncommitted change\(s\) are overwritten/);
        out.reset = { inside: await inside(modal()), more: /and \d+ more/.test(await modal().innerText()), ...(await scrolls(1366, 640)) };
        await cancelModal();
        // The right-click selected the target commit; the commit panel is HEAD's.
        await graph(PA, at);
        await pg.setViewportSize({ width: 1366, height: 640 });
        await sleep(500);
        await panelRow(`web-rf-new-${RUN}.txt`).waitFor({ timeout: 30000 });
        await panel().getByLabel('Tick all').check();
        await button('Discard…', panel()).click();
        out.discard = { inside: await inside(modal()), ...(await scrolls(1366, 640)) };
        await cancelModal();
        await api('POST', '/create-tag-at', { project: PA, sha: at, name: `web-rf-${RUN}` });
        await graph(PA, at);
        await pg.setViewportSize({ width: 1366, height: 640 });
        await sleep(500);
        await undoOffered('tag');
        await undoBtn().click();
        out.undo = { inside: await inside(modal()), ...(await scrolls(1366, 640)) };
        await cancelModal();
        kept = head(RA) === at && catIn(`${RA}/web-rf-${RUN}/f1.txt`) === 'dirty' && onDisk(`${RA}/web-rf-new-${RUN}.txt`) && refAt(RA, `refs/tags/web-rf-${RUN}`) === at;
      } finally {
        // What this check made, gone whether it passed or not, so the layout switch later is not refused.
        if (refAt(RA, `refs/tags/web-rf-${RUN}`)) cgit(RA, `tag -d web-rf-${RUN}`);
        cgit(RA, `checkout -q -- web-rf-${RUN}`);
        asGw(`rm -f ${DATA}/${RA}/web-rf-new-${RUN}.txt`);
      }
      return pass(out.reset.more && ['reset', 'discard', 'undo'].every((k) => out[k].inside === true && !out[k].page.length && !out[k].stray.length) && kept,
        `${JSON.stringify(out)} kept (HEAD, files, tag)=${kept}`);
    });

    // Stash and Pop beside Undo; a sidebar stash row's Actions menu.
    const graphTools = () => pg.locator('.gitcfg-graph-search');
    const stashMenu = () => pg.locator('ul.gitcfg-ctxmenu[role="menu"][aria-label="Stash actions"]');
    const ST = `web-st-${RUN}`;
    const stashRef = () => refAt(RA, 'refs/stash');
    async function stashActions(message, item) {
      const li = pg.locator('.gitcfg-side li[data-ref^="stash:"]').filter({ hasText: message }).first();
      await li.waitFor({ timeout: 30000 });
      await button('Actions', li).click();
      if (item) await stashMenu().getByRole('menuitem', { name: item, exact: true }).click();
    }
    await check('History › toolbar Stash… with a message stashes the uncommitted change and puts the file back; the sidebar lists it; Pop puts it back and takes it off', async () => {
      asGw(`mkdir -p ${DATA}/${RA}/${ST} && echo base > ${DATA}/${RA}/${ST}/f.txt`);
      cgit(RA, `add ${ST}`);
      cgit(RA, `commit -q -m "web stash base ${RUN}" --only ${ST}`);
      asGw(`echo mine > ${DATA}/${RA}/${ST}/f.txt && echo new > ${DATA}/${RA}/${ST}/n.txt`);
      const at = head(RA);
      await graph(PA, at);
      await panelRow(`${ST}/f.txt`).waitFor({ timeout: 30000 });
      await button('Stash…', graphTools()).click();
      const said = await modal().innerText();
      await modal().getByLabel('Message (optional)').fill(`web stash ${RUN}`);
      await confirm('Stash');
      const stashed = await until(async () => stashRef() !== '', 30000, 500);
      const after = { f: catIn(`${RA}/${ST}/f.txt`), n: onDisk(`${RA}/${ST}/n.txt`), list: cgit(RA, 'stash list') };
      const listed = await until(async () => (await pg.locator('.gitcfg-side li[data-ref^="stash:"]').allInnerTexts()).join('|').includes(`On main: web stash ${RUN}`), 30000, 500);
      await button('Pop', graphTools()).click();
      const popped = await until(async () => stashRef() === '', 30000, 500);
      const back = { f: catIn(`${RA}/${ST}/f.txt`), n: catIn(`${RA}/${ST}/n.txt`) };
      const gone = await until(async () => (await pg.locator('.gitcfg-side li[data-ref^="stash:"]').count()) === 0, 30000, 500);
      return pass(/Saves the 2 uncommitted change\(s\)/.test(said) && stashed && after.f === 'base' && !after.n && /On main: web stash /.test(after.list) && listed
        && popped && back.f === 'mine' && back.n === 'new' && gone && head(RA) === at,
      `confirm "${said.replace(/\n/g, ' ').slice(0, 200)}"; stashed=${!!stashed} after ${JSON.stringify(after)} listed=${!!listed}; popped=${!!popped} back ${JSON.stringify(back)} gone=${!!gone} ${await toastText()}`);
    });

    await check('History › toolbar Undo stash… puts the stashed changes back and takes the stash off; Undo pop… puts the stash back', async () => {
      const at = head(RA);
      await graph(PA, at);
      await panelRow(`${ST}/f.txt`).waitFor({ timeout: 30000 });
      await button('Stash…', graphTools()).click();
      await confirm('Stash');
      const stashed = await until(async () => stashRef(), 30000, 500);
      const offered = await undoOffered('stash');
      await undoBtn().click();
      const will = await modal().innerText();
      await confirm('Undo');
      const undone = await until(async () => stashRef() === '' && catIn(`${RA}/${ST}/f.txt`) === 'mine', 30000, 500);
      await button('Stash…', graphTools()).click();
      await modal().getByLabel('Message (optional)').fill(`web stash ${RUN}`);
      await confirm('Stash');
      const s2 = await until(async () => stashRef(), 30000, 500);
      await button('Pop', graphTools()).click();
      await until(async () => stashRef() === '', 30000, 500);
      const offered2 = await undoOffered('pop');
      await undoBtn().click();
      await confirm('Undo');
      const undone2 = await until(async () => stashRef() === s2 && catIn(`${RA}/${ST}/f.txt`) === 'base' && !onDisk(`${RA}/${ST}/n.txt`), 30000, 500);
      return pass(stashed && offered && /Puts the 2 stashed file change\(s\) back/.test(will) && undone && s2 && offered2 && undone2,
        `stashed=${!!stashed} offered=${!!offered} will "${will.replace(/\n/g, ' ')}" undone=${!!undone}; second ${s2} offered pop=${!!offered2} undone=${!!undone2} ${await toastText()}`);
    });

    await check('History › sidebar stash › Actions › Apply keeps the entry; Pop takes it off; Drop… › Cancel keeps it; Drop… (confirmed) removes it', async () => {
      const at = head(RA);
      const s = stashRef();
      await graph(PA, at);
      await stashActions(`web stash ${RUN}`, 'Apply');
      const applied = await until(async () => catIn(`${RA}/${ST}/f.txt`) === 'mine' && catIn(`${RA}/${ST}/n.txt`) === 'new', 30000, 500);
      const kept = stashRef() === s;
      cgit(RA, `checkout -q -- ${ST}/f.txt`);
      asGw(`rm -f ${DATA}/${RA}/${ST}/n.txt`);
      await graph(PA, at);
      await stashActions(`web stash ${RUN}`, 'Pop');
      const popped = await until(async () => stashRef() === '' && catIn(`${RA}/${ST}/f.txt`) === 'mine' && catIn(`${RA}/${ST}/n.txt`) === 'new', 30000, 500);
      const s2 = (await api('POST', '/stash', { project: PA, message: `web stash ${RUN}` })).json.sha;
      await graph(PA, at);
      await stashActions(`web stash ${RUN}`, 'Drop…');
      const said = await modal().innerText();
      await cancelModal();
      const cancelled = stashRef() === s2;
      await stashActions(`web stash ${RUN}`, 'Drop…');
      await confirm('Drop');
      const dropped = await until(async () => stashRef() === '', 30000, 500);
      return pass(s && applied && kept && popped && s2 && /Throws away this stash and its 2 file change\(s\)/.test(said) && cancelled && dropped
        && catIn(`${RA}/${ST}/f.txt`) === 'base' && !onDisk(`${RA}/${ST}/n.txt`) && head(RA) === at,
      `stash ${s} applied=${!!applied} kept=${kept} popped=${!!popped} restashed ${s2} confirm "${said.replace(/\n/g, ' ')}" cancel kept=${cancelled} dropped=${!!dropped} ${await toastText()}`);
    });

    await check('History › Pop of a stash that conflicts is refused on the page with the reason; the file and the stash stay', async () => {
      asGw(`echo mine > ${DATA}/${RA}/${ST}/f.txt`);
      const s = (await api('POST', '/stash', { project: PA, message: `web conflict ${RUN}` })).json.sha;
      asGw(`echo theirs > ${DATA}/${RA}/${ST}/f.txt`);
      cgit(RA, `commit -q -m "web stash theirs ${RUN}" --only ${ST}/f.txt`);
      const at = head(RA);
      await graph(PA, at);
      await button('Pop', graphTools()).click();
      const alert = await until(async () => {
        const t = await pg.locator('.gitcfg-refusal[role="alert"]').innerText().catch(() => '');
        return /conflicts with main/.test(t) ? t : null;
      }, 30000, 500);
      const kept = stashRef() === s && catIn(`${RA}/${ST}/f.txt`) === 'theirs' && cgit(RA, `status --porcelain -- ${ST}`) === '' && head(RA) === at;
      await api('POST', '/stash-drop', { project: PA, sha: s });
      return pass(s && alert && alert.includes(`${ST}/f.txt`) && /the stash is kept/.test(alert) && kept,
        `stash ${s}; alert "${alert}"; kept=${kept} ${await toastText()}`);
    });

    await check('History › with Commits off, Stash… and Pop are off and say why; with Reset and undo off, the stash menu\'s Drop… is off', async () => {
      asGw(`echo mine > ${DATA}/${RA}/${ST}/f.txt`);
      const s = (await api('POST', '/stash', { project: PA, message: `web policy ${RUN}` })).json.sha;
      asGw(`echo other > ${DATA}/${RA}/${ST}/f.txt`);
      const at = head(RA);
      const r1 = await api('POST', '/policy', { designerCommit: false });
      await graph(PA, at);
      await panelRow(`${ST}/f.txt`).waitFor({ timeout: 30000 });
      const stashBtn = button('Stash…', graphTools());
      const popBtn = button('Pop', graphTools());
      const off1 = { stash: await stashBtn.isDisabled(), stashWhy: await stashBtn.getAttribute('title'), pop: await popBtn.isDisabled(), popWhy: await popBtn.getAttribute('title') };
      await stashActions(`web policy ${RUN}`);
      const items1 = await stashMenu().getByRole('menuitem').evaluateAll((els) => els.map((e) => `${e.textContent}:${e.disabled}:${e.title}`));
      await pg.keyboard.press('Escape');
      const r2 = await api('POST', '/policy', { resetUndo: false });
      await graph(PA, at);
      await stashActions(`web policy ${RUN}`);
      const items2 = await stashMenu().getByRole('menuitem').evaluateAll((els) => els.map((e) => `${e.textContent}:${e.disabled}:${e.title}`));
      await pg.keyboard.press('Escape');
      await api('POST', '/policy', {});
      const kept = stashRef() === s && catIn(`${RA}/${ST}/f.txt`) === 'other';
      cgit(RA, `checkout -q -- ${ST}/f.txt`);
      await api('POST', '/stash-drop', { project: PA, sha: s });
      const c = /^Commits are off/;
      return pass(ok(r1) && off1.stash && c.test(off1.stashWhy || '') && off1.pop && c.test(off1.popWhy || '')
        && /^Apply:true:Commits are off/.test(items1[0]) && /^Pop:true:Commits are off/.test(items1[1]) && /^Drop…:false:/.test(items1[2])
        && ok(r2) && /^Apply:false:/.test(items2[0]) && /^Drop…:true:Reset, discard and undo are off/.test(items2[2]) && kept,
      `commits off ${JSON.stringify(off1)} menu ${JSON.stringify(items1)}; reset off menu ${JSON.stringify(items2)}; kept=${kept}`);
    });

    await check('History › the Stash dialog, the stash menu and the Drop confirm fit at 1366×640 with no page scroll', async () => {
      asGw(`echo mine > ${DATA}/${RA}/${ST}/f.txt`);
      const s = (await api('POST', '/stash', { project: PA, message: `web fit ${RUN}` })).json.sha;
      asGw(`echo fit > ${DATA}/${RA}/${ST}/f.txt`);
      const at = head(RA);
      const out = {};
      try {
        await graph(PA, at);
        await pg.setViewportSize({ width: 1366, height: 640 });
        await sleep(500);
        out.row = { ...(await scrolls(1366, 640)) };
        await pg.setViewportSize({ width: 1366, height: 640 });
        await sleep(500);
        out.buttons = await graphTools().evaluate((el) => [...el.querySelectorAll('button')].every((b) => {
          const r = b.getBoundingClientRect();
          return r.right <= window.innerWidth && r.bottom <= window.innerHeight;
        }));
        await button('Stash…', graphTools()).click();
        out.stash = { inside: await inside(modal()), ...(await scrolls(1366, 640)) };
        await cancelModal();
        await pg.setViewportSize({ width: 1366, height: 640 });
        await sleep(500);
        await stashActions(`web fit ${RUN}`);
        out.menu = { inside: await inside(stashMenu()) };
        await stashMenu().getByRole('menuitem', { name: 'Drop…', exact: true }).click();
        out.drop = { inside: await inside(modal()), ...(await scrolls(1366, 640)) };
        await cancelModal();
      } finally {
        await pg.setViewportSize({ width: 1366, height: 640 });
      }
      const kept = stashRef() === s && catIn(`${RA}/${ST}/f.txt`) === 'fit';
      cgit(RA, `checkout -q -- ${ST}/f.txt`);
      await api('POST', '/stash-drop', { project: PA, sha: s });
      return pass(!out.row.page.length && !out.row.stray.length && out.buttons && out.menu.inside === true
        && ['stash', 'drop'].every((k) => out[k].inside === true && !out[k].page.length && !out[k].stray.length) && kept,
      `${JSON.stringify(out)} kept=${kept}`);
    });

    // ── Git commands ──
    // Every action shows the git command that does the same. Each check takes a copy of the project's
    // repository just before the click, runs the command the page showed in that copy with git, as a
    // person at a terminal would, and compares the two repositories afterwards: HEAD's tree and
    // parent, the refs the action touches, and git status in the check's own folder.
    const EQ = `/tmp/eq-${RUN}`;
    const EQD = `web-eq-${RUN}`;
    const snap = () => asGw(`rm -rf ${EQ} && cp -a ${DATA}/${RA} ${EQ}`);
    const runShown = (text) => inGw(`cd ${EQ} && export GIT_AUTHOR_NAME=eq GIT_AUTHOR_EMAIL=eq@example.com GIT_COMMITTER_NAME=eq GIT_COMMITTER_EMAIL=eq@example.com && ( ${text.split('\n').join(' && ')} ) >/dev/null 2>&1; echo rc=$?`);
    // The state an action is judged by, in the gateway's repository or the copy.
    const stateOf = (dir, refs = []) => asGw(`cd ${dir} && { git rev-parse 'HEAD^{tree}'; git rev-parse -q --verify 'HEAD~1' || echo no-parent; git rev-parse --abbrev-ref HEAD;`
      + ` git status --porcelain -uall -- ${EQD}; ${refs.map((r) => `git rev-parse -q --verify '${r}' || echo no-${r}`).join('; ')}${refs.length ? ';' : ''} } 2>&1`);
    // Runs what the page showed in the copy and compares; detail for a failing check.
    function sameAsGit(shown, refs = []) {
      const rc = runShown(shown);
      const page = stateOf(`${DATA}/${RA}`, refs);
      const git = stateOf(EQ, refs);
      return { same: rc === 'rc=0' && page === git, detail: `ran "${shown}" -> ${rc}; page [${page.replace(/\n/g, ' | ')}] git [${git.replace(/\n/g, ' | ')}]` };
    }
    const short = (sha) => sha.slice(0, 7);

    await check('Git command › commit panel shows git add and git commit --only for the ticked resource; git running it gives the same commit', async () => {
      if (branchOf(RA) !== 'main') cgit(RA, 'checkout -q main');
      asGw(`mkdir -p ${DATA}/${RA}/${EQD} && echo one > ${DATA}/${RA}/${EQD}/a.txt && echo two > ${DATA}/${RA}/${EQD}/b.txt`);
      const base = head(RA);
      await graph(PA, base);
      await panelRow(`${EQD}/a.txt`).waitFor({ timeout: 30000 });
      await panelRow(`${EQD}/a.txt`).locator('input[type="checkbox"]').check();
      await panel().getByLabel('Commit message').fill(`eq commit ${RUN}`);
      const shown = await shownIn(panel());
      const want = `git add -A -- ${EQD}/a.txt\ngit commit --only -m 'eq commit ${RUN}' -- ${EQD}/a.txt`;
      snap();
      await button('Commit 1', panel()).click();
      const { h } = await movedOff(RA, base);
      const last = await lastShows(want);
      const eq = sameAsGit(shown);
      return pass(shown === want && h && last && eq.same, `shown "${shown}" want "${want}" last=${!!last} ${eq.detail} ${await toastText()}`);
    });

    await check('Git command › Amend shows git commit --amend --reset-author --only; git running it gives the same commit', async () => {
      const prev = head(RA);
      await graph(PA, prev);
      await panelRow(`${EQD}/b.txt`).waitFor({ timeout: 30000 });
      await panelRow(`${EQD}/b.txt`).locator('input[type="checkbox"]').check();
      await panel().getByLabel('Amend the last commit').check();
      await panel().getByLabel('Commit message').fill(`eq amended ${RUN}`);
      const shown = await shownIn(panel());
      const want = `git add -A -- ${EQD}/b.txt\ngit commit --amend --reset-author --only -m 'eq amended ${RUN}' -- ${EQD}/b.txt`;
      snap();
      await button('Amend', panel()).click();
      const { h } = await movedOff(RA, prev);
      const last = await lastShows(want);
      const eq = sameAsGit(shown);
      return pass(shown === want && h && last && eq.same, `shown "${shown}" want "${want}" last=${!!last} ${eq.detail} ${await toastText()}`);
    });

    await check('Git command › Revert… shows git revert --no-edit <sha>; git running it gives the same tree', async () => {
      const at = head(RA);
      await graph(PA, at);
      await rowMenu(at, 'Revert…');
      const shown = await shownIn(modal());
      const want = `git revert --no-edit ${short(at)}`;
      snap();
      await confirm('Revert');
      const { h } = await movedOff(RA, at);
      const last = await lastShows(want);
      const eq = sameAsGit(shown);
      return pass(shown === want && h && last && eq.same, `shown "${shown}" want "${want}" last=${!!last} ${eq.detail} ${await toastText()}`);
    });

    await check('Git command › Cherry-pick… shows git cherry-pick <sha>; git running it gives the same tree', async () => {
      const at = head(RA);
      cgit(RA, `checkout -q -b eq-side-${RUN}`);
      asGw(`mkdir -p ${DATA}/${RA}/${EQD} && echo side > ${DATA}/${RA}/${EQD}/side.txt`);
      cgit(RA, `add ${EQD}/side.txt`);
      cgit(RA, `commit -q -m "eq side ${RUN}"`);
      const side = head(RA);
      cgit(RA, 'checkout -q main');
      await graph(PA, side);
      await rowMenu(side, 'Cherry-pick onto main…');
      const shown = await shownIn(modal());
      const want = `git cherry-pick ${short(side)}`;
      snap();
      await confirm('Cherry-pick');
      const { h } = await movedOff(RA, at);
      const last = await lastShows(want);
      const eq = sameAsGit(shown);
      return pass(shown === want && h && last && eq.same, `shown "${shown}" want "${want}" last=${!!last} ${eq.detail} ${await toastText()}`);
    });

    for (const mode of ['Soft', 'Mixed', 'Hard']) {
      await check(`Git command › Reset… ${mode} shows git reset --${mode.toLowerCase()} <sha>; git running it leaves the same branch, index and files`, async () => {
        const at = head(RA);
        const target = parentOf(RA, at);
        // side.txt is in HEAD and not in the target, so the three modes leave it differently.
        asGw(`echo edit-${mode} > ${DATA}/${RA}/${EQD}/side.txt`);
        await graph(PA, at);
        await resetDialog(target, mode);
        const shown = await shownIn(modal());
        const want = `git reset --${mode.toLowerCase()} ${short(target)}`;
        snap();
        await confirm('Reset');
        const moved = await until(async () => head(RA) === target, 30000, 500);
        const last = await lastShows(want);
        const eq = sameAsGit(shown);
        // Back to where it was for the next mode, the edit gone.
        cgit(RA, `reset -q --hard ${at}`);
        return pass(shown === want && moved && last && eq.same, `shown "${shown}" want "${want}" moved=${!!moved} last=${!!last} ${eq.detail} ${await toastText()}`);
      });
    }

    await check('History › Reset… opens on Hard, saying what it keeps in a backup; Soft and Mixed are only behind Advanced; Cancel changes nothing', async () => {
      const at = head(RA);
      const target = parentOf(RA, at);
      await graph(PA, at);
      const text = await resetDialogIn(RA, target, null);
      const radiosBefore = await modal().getByRole('radio').count();
      const cmd = await shownIn(modal());
      await advancedReset();
      const radios = await modal().getByRole('radio').evaluateAll((els) => els.map((e) => `${e.value}:${e.checked}`).join());
      await cancelModal();
      return pass(radiosBefore === 0 && /backup for 7 days/.test(text) && cmd === `git reset --hard ${short(target)}`
        && radios === 'soft:false,mixed:false,hard:true' && head(RA) === at,
      `radios before ${radiosBefore} after "${radios}" command "${cmd}" head ${head(RA) === at ? 'kept' : 'moved'}`);
    });

    await check('Git command › Discard… shows git restore for the edited resource and git clean for the new one; git running them leaves the same files', async () => {
      asGw(`echo changed > ${DATA}/${RA}/${EQD}/side.txt && echo fresh > ${DATA}/${RA}/${EQD}/fresh.txt`);
      await graph(PA, head(RA));
      await panelRow(`${EQD}/side.txt`).waitFor({ timeout: 30000 });
      await panelRow(`${EQD}/side.txt`).locator('input[type="checkbox"]').check();
      await panelRow(`${EQD}/fresh.txt`).locator('input[type="checkbox"]').check();
      await button('Discard…', panel()).click();
      const shown = await shownIn(modal());
      const want = `git restore --source=HEAD --staged --worktree -- ${EQD}/side.txt\ngit clean -fd -- ${EQD}/fresh.txt`;
      snap();
      await confirm('Discard');
      const done = await until(async () => !onDisk(`${RA}/${EQD}/fresh.txt`), 30000, 500);
      const last = await lastShows(want);
      const eq = sameAsGit(shown);
      return pass(shown === want && done && last && eq.same, `shown "${shown}" want "${want}" last=${!!last} ${eq.detail} ${await toastText()}`);
    });

    await check('Git command › Create branch here… and Create tag here… (with a message) show git branch and git tag -a; git running them makes the same refs', async () => {
      const at = head(RA);
      // A commit already on the remote, so the gateway's Delete takes the branch without asking again.
      const target = refAt(RA, 'refs/remotes/origin/main');
      const B = `eq-b-${RUN}`;
      const T = `eq-t-${RUN}`;
      await graph(PA, at);
      await rowMenu(target, 'Create branch here…');
      await fillCreate(B);
      const shownB = await shownIn(modal());
      snap();
      await button('Create branch', modal()).click();
      const madeB = await until(async () => refAt(RA, `refs/heads/${B}`) === target, 20000, 500);
      const lastB = await lastShows(shownB);
      const eqB = sameAsGit(shownB, [`refs/heads/${B}`]);
      await rowMenu(target, 'Create tag here…');
      await fillCreate(T, { message: `eq tag ${RUN}` });
      const shownT = await shownIn(modal());
      snap();
      await button('Create tag', modal()).click();
      const madeT = await until(async () => refAt(RA, `refs/tags/${T}`) === target, 20000, 500);
      const lastT = await lastShows(shownT);
      // An annotated tag in both: a tag object, the same message, at the same commit.
      const tagIn = (dir) => asGw(`cd ${dir} && git cat-file -t refs/tags/${T} && git tag -l --format='%(contents:subject)' ${T} && git rev-parse 'refs/tags/${T}^{commit}'`);
      const eqT = sameAsGit(shownT);
      const tags = { page: tagIn(`${DATA}/${RA}`), git: tagIn(EQ) };
      const wantB = `git branch ${B} ${short(target)}`;
      const wantT = `git tag -a ${T} -m 'eq tag ${RUN}' ${short(target)}`;
      return pass(shownB === wantB && madeB && lastB && eqB.same && shownT === wantT && madeT && lastT && eqT.same && tags.page === tags.git,
        `branch "${shownB}" want "${wantB}" made=${!!madeB} last=${!!lastB} ${eqB.detail}; tag "${shownT}" want "${wantT}" made=${!!madeT} last=${!!lastT} ${eqT.detail} tags ${JSON.stringify(tags)}`);
    });

    await check('Git command › Delete a tag and Delete a branch show git tag -d and git branch -d; git running them removes the same refs', async () => {
      const B = `eq-b-${RUN}`;
      const T = `eq-t-${RUN}`;
      await graph(PA, head(RA));
      await button('Delete', side('tag', T)).click();
      const shownT = await shownIn(modal());
      snap();
      await confirm('Delete');
      const goneT = await until(async () => refAt(RA, `refs/tags/${T}`) === '', 20000, 500);
      const eqT = sameAsGit(shownT, [`refs/tags/${T}`]);
      await button('Delete', side('local', B)).click();
      const shownB = await shownIn(modal());
      snap();
      await confirm('Delete');
      const goneB = await until(async () => refAt(RA, `refs/heads/${B}`) === '', 20000, 500);
      const lastB = await lastShows(shownB);
      const eqB = sameAsGit(shownB, [`refs/heads/${B}`]);
      return pass(shownT === `git tag -d ${T}` && goneT && eqT.same && shownB === `git branch -d ${B}` && goneB && lastB && eqB.same,
        `tag "${shownT}" gone=${!!goneT} ${eqT.detail}; branch "${shownB}" gone=${!!goneB} last=${!!lastB} ${eqB.detail} ${await toastText()}`);
    });

    await check('Git command › Stash… shows git stash push -u -m; Pop shows git stash pop; git running each gives the same stash and files', async () => {
      asGw(`echo stash-edit > ${DATA}/${RA}/${EQD}/side.txt && echo stash-new > ${DATA}/${RA}/${EQD}/s.txt`);
      await graph(PA, head(RA));
      await panelRow(`${EQD}/s.txt`).waitFor({ timeout: 30000 });
      await button('Stash…', graphTools()).click();
      await modal().getByLabel('Message (optional)').fill(`eq stash ${RUN}`);
      const shown = await shownIn(modal());
      // The files one by one: the gateway leaves a file Ignition only reformatted, git stash would not.
      const want = `git stash push -u -m 'eq stash ${RUN}' -- ${EQD}/s.txt ${EQD}/side.txt`;
      snap();
      await confirm('Stash');
      const stashed = await until(async () => stashRef() !== '', 30000, 500);
      const last = await lastShows(want);
      // The stash itself: the tracked edit's tree, the untracked file's tree, the message.
      const stashOf = (dir) => asGw(`cd ${dir} && git rev-parse 'stash@{0}^{tree}' 'stash@{0}^3^{tree}' && git stash list --format=%gs`);
      const eq = sameAsGit(shown);
      const st = { page: stashOf(`${DATA}/${RA}`), git: stashOf(EQ) };
      await until(async () => (await button('Pop', graphTools()).isEnabled()), 20000, 500);
      snap();
      await button('Pop', graphTools()).click();
      const popped = await until(async () => stashRef() === '', 30000, 500);
      // Quoted: in PowerShell @{ starts a hashtable.
      const lastPop = await lastShows("git stash pop 'stash@{0}'");
      const eqPop = sameAsGit("git stash pop 'stash@{0}'");
      cgit(RA, `checkout -q -- ${EQD}`);
      asGw(`rm -f ${DATA}/${RA}/${EQD}/s.txt`);
      return pass(shown === want && stashed && last && eq.same && st.page === st.git && popped && lastPop && eqPop.same,
        `shown "${shown}" want "${want}" last=${!!last} ${eq.detail} stash ${JSON.stringify(st)}; popped=${!!popped} lastPop=${!!lastPop} ${eqPop.detail} ${await toastText()}`);
    });

    await check('Git command › sidebar stash › Actions › Apply shows git stash apply and Drop… shows git stash drop; git running each gives the same files and stash', async () => {
      const msg = `eq apply ${RUN}`;
      asGw(`echo apply-edit > ${DATA}/${RA}/${EQD}/side.txt && echo apply-new > ${DATA}/${RA}/${EQD}/s.txt`);
      const s = (await api('POST', '/stash', { project: PA, message: msg })).json.sha;
      // The entry as git names it, quoted: in PowerShell @{ starts a hashtable.
      const ref = cgit(RA, 'stash list --format=%gd').split('\n')[0];
      const wantApply = `git stash apply '${ref}'`;
      await graph(PA, head(RA));
      snap();
      await stashActions(msg, 'Apply');
      const applied = await until(async () => catIn(`${RA}/${EQD}/side.txt`) === 'apply-edit' && catIn(`${RA}/${EQD}/s.txt`) === 'apply-new', 30000, 500);
      const lastApply = await lastShows(wantApply);
      const eqApply = sameAsGit(wantApply, ['refs/stash']);
      cgit(RA, `checkout -q -- ${EQD}`);
      asGw(`rm -f ${DATA}/${RA}/${EQD}/s.txt`);
      const wantDrop = `git stash drop '${cgit(RA, 'stash list --format=%gd').split('\n')[0]}'`;
      await graph(PA, head(RA));
      await stashActions(msg, 'Drop…');
      const shownDrop = await shownIn(modal());
      snap();
      await confirm('Drop');
      const dropped = await until(async () => stashRef() === '', 30000, 500);
      const lastDrop = await lastShows(wantDrop);
      const eqDrop = sameAsGit(wantDrop, ['refs/stash']);
      return pass(s && applied && lastApply && eqApply.same && shownDrop === wantDrop && dropped && lastDrop && eqDrop.same,
        `stash ${s} applied=${!!applied} last=${!!lastApply} want "${wantApply}" ${eqApply.detail}; drop shown "${shownDrop}" want "${wantDrop}" dropped=${!!dropped} last=${!!lastDrop} ${eqDrop.detail} ${await toastText()}`);
    });

    await check('Git command › Switch to a branch shows git switch; git running it checks out the same branch', async () => {
      const at = head(RA);
      await graph(PA, at);
      await dbl('local', `eq-side-${RUN}`);
      const shown = await shownIn(modal());
      snap();
      await confirm('Switch');
      const on = await until(async () => branchOf(RA) === `eq-side-${RUN}`, 30000, 500);
      const last = await lastShows(shown);
      const eq = sameAsGit(shown);
      cgit(RA, 'checkout -q main');
      cgit(RA, `branch -D eq-side-${RUN}`);
      return pass(shown === `git switch eq-side-${RUN}` && on && last && eq.same, `shown "${shown}" on=${!!on} last=${!!last} ${eq.detail} ${await toastText()}`);
    });

    await check('Git command › toolbar Push… shows git push to the upstream; the last action names the tag the remote received', async () => {
      if (branchOf(RA) !== 'main') cgit(RA, 'checkout -q main');
      await api('POST', '/project-pull', { project: PA });
      cgit(RA, `commit -q --allow-empty -m "eq push ${RUN}"`);
      cgit(RA, `tag eq-pt-${RUN}`);
      const local = head(RA);
      const remoteTags = () => srv(`git -C ${D}/dev/example-a.git for-each-ref --format='%(refname:short)' refs/tags`).split('\n').filter(Boolean);
      const before = new Set(remoteTags());
      await graph(PA, local);
      await button('Push…', toolbar()).click();
      const shown = await shownIn(modal());
      await shot('versioning-push-confirm.png', { height: 640 });
      await confirm('Push');
      const pushed = await until(async () => bareRev('dev', 'example-a', 'refs/heads/main') === local
        && bareRev('dev', 'example-a', `refs/tags/eq-pt-${RUN}`) === local, 30000);
      const sent = remoteTags().filter((x) => !before.has(x)).sort();
      await until(async () => /^git push origin main /.test((await lastLine().innerText().catch(() => '')).trim()), 20000, 300);
      const words = (await lastLine().innerText().catch(() => '')).trim().split(' ');
      const named = words.slice(4).sort();
      return pass(shown === 'git push origin main' && pushed && words.slice(0, 4).join(' ') === 'git push origin main'
        && JSON.stringify(named) === JSON.stringify(sent) && sent.includes(`eq-pt-${RUN}`),
        `shown "${shown}" pushed=${!!pushed} last names ${JSON.stringify(named)} remote received ${JSON.stringify(sent)} ${await toastText()}`);
    });

    await check('Git command › toolbar Fetch shows git fetch --prune origin as the last action', async () => {
      await graph(PA, head(RA));
      await button('Fetch', toolbar()).click();
      const last = await lastShows('git fetch --prune origin');
      return pass(last, `last "${await lastLine().innerText().catch(() => '')}" ${await toastText()}`);
    });

    await check('Git command › Copy command puts the shown command on the clipboard', async () => {
      await h.ctx().grantPermissions(['clipboard-read', 'clipboard-write'], { origin: GW });
      const at = head(RA);
      await graph(PA, at);
      await rowMenu(at, 'Revert…');
      const shown = await shownIn(modal());
      await button('Copy command', modal()).click();
      const clip = await until(async () => pg.evaluate(() => navigator.clipboard.readText()).then((t) => t === shown ? t : null), 5000, 300);
      await cancelModal();
      return pass(shown === `git revert --no-edit ${short(at)}` && clip === shown && head(RA) === at, `shown "${shown}" clipboard "${clip}"`);
    });

    await check('Copy on plain HTTP › Copy SHA and, in a dialog, Copy command say they copied, and a paste gives the text', () => onPlain(async () => {
      const at = head(RA);
      await graph(PA, at);
      await rowMenu(at, 'Copy SHA');
      const saidSha = await until(() => pg.getByText('SHA copied').count(), 5000, 200);
      const sha = await pasted();
      await graph(PA, at);
      await rowMenu(at, 'Revert…');
      const shown = await shownIn(modal());
      await button('Copy command', modal()).click();
      const saidCmd = await until(() => pg.getByText('Command copied').count(), 5000, 200);
      const cmd = await pasted();
      return pass(saidSha && sha === at && saidCmd && cmd === shown && shown === `git revert --no-edit ${short(at)}`,
        `SHA said=${!!saidSha} pasted "${sha}" want ${at}; command said=${!!saidCmd} pasted "${cmd}" want "${shown}"`);
    }));

    await check('Copy on plain HTTP › a browser that refuses the copy: the page says it could not', () => onPlain(async () => {
      const at = head(RA);
      await graph(PA, at);
      await pg.evaluate(() => { document.execCommand = () => false; });
      await rowMenu(at, 'Copy SHA');
      const said = await until(() => pg.getByText('Could not copy').count(), 5000, 200);
      return pass(said && !(await pg.getByText('SHA copied').count()), `said=${!!said}`);
    }));

    await check('Git command › the dialogs with a command fit at 1366×640 with no page scroll', async () => {
      const at = head(RA);
      const out = {};
      try {
        await graph(PA, at);
        await pg.setViewportSize({ width: 1366, height: 640 });
        await sleep(500);
        out.graph = await scrolls(1366, 640);
        await resetDialog(parentOf(RA, at), 'Hard');
        out.reset = { cmd: await cmdIn(modal()).count(), ...(await scrolls(1366, 640)) };
        await cancelModal();
        await rowMenu(at, 'Create tag here…');
        await fillCreate(`eq-fit-${RUN}`, { message: 'fit' });
        out.tag = { cmd: await cmdIn(modal()).count(), ...(await scrolls(1366, 640)) };
        await cancelModal();
        await button('Push…', toolbar()).click();
        out.push = { cmd: await cmdIn(modal()).count(), ...(await scrolls(1366, 640)) };
        await cancelModal();
      } finally {
        await pg.setViewportSize({ width: 1366, height: 640 });
      }
      return pass(['reset', 'tag', 'push'].every((k) => out[k].cmd === 1 && !out[k].page.length && !out[k].stray.length)
        && !out.graph.page.length && !out.graph.stray.length && head(RA) === at, JSON.stringify(out));
    });

    // ── 12-week activity chart and Ctrl K palette ──
    await check('Activity › the 12-week chart counts commits a day on every branch and tag as git does, with backdated commits on a branch not checked out', async () => {
      if (branchOf(RA) !== 'main') cgit(RA, 'checkout -q main');
      const ACT = `eq-act-${RUN}`;
      backdated(RA, ACT, 'main', [[40, ''], [10, ''], [10, '']]);
      try {
        await graph(PA, head(RA));
        await side('local', ACT).waitFor({ timeout: 30000 });
        const page = await chartDays();
        const git = gitDays(RA);
        return pass(page.bars === 84 && !page.bad.length && JSON.stringify(page.days) === JSON.stringify(git)
          && git[10] >= 2 && git[40] >= 1 && page.label === weeksLabel(total(git)),
        `page ${JSON.stringify(page)} git ${JSON.stringify(git)}`);
      } finally {
        cgit(RA, `branch -D ${ACT}`);
      }
    });

    await check('Actions palette › Ctrl K, "create branch", Enter: the Create branch dialog for HEAD; creating makes the branch at HEAD', async () => {
      if (branchOf(RA) !== 'main') cgit(RA, 'checkout -q main');
      const at = head(RA);
      const B = `eq-pal-${RUN}`;
      await graph(PA, at);
      await paletteFind('create branch');
      const listed = await options().allInnerTexts();
      await pg.keyboard.press('Enter');
      await fillCreate(B);
      const closed = !(await palette().count());
      const shown = await shownIn(modal());
      await button('Create branch', modal()).click();
      const made = await until(async () => refAt(RA, `refs/heads/${B}`) === at, 20000, 500);
      if (made) cgit(RA, `branch -D ${B}`);
      return pass(listed.length === 1 && /^Create branch at main…/.test(listed[0]) && closed
        && shown === `git branch ${B} ${short(at)}` && made,
      `listed ${JSON.stringify(listed)} closed=${closed} shown "${shown}" made=${!!made} ${await toastText()}`);
    });

    await check('Actions palette › Pop with no stash is listed with its reason and choosing it does nothing; Fetch chosen runs the toolbar Fetch', async () => {
      cgit(RA, 'stash clear');
      await graph(PA, head(RA));
      const before = (await lastLine().innerText().catch(() => '')).trim();
      await paletteFind('pop');
      const pop = options().filter({ hasText: 'Pop' }).first();
      const popText = await pop.innerText();
      const disabled = await pop.getAttribute('aria-disabled');
      await shot('versioning-palette.png', { height: 640 });
      // A person can still click it; Playwright waits for aria-disabled to clear unless forced.
      await pop.click({ force: true });
      const stayed = await palette().isVisible();
      await pg.keyboard.press('Escape');
      const gone = await until(async () => !(await palette().count()), 3000, 200);
      await paletteFind('fetch');
      await pg.keyboard.press('Enter');
      const last = await lastShows('git fetch --prune origin');
      return pass(/No stash to pop here\./.test(popText) && disabled === 'true' && stayed && gone
        && before !== 'git fetch --prune origin' && last,
      `pop "${popText}" disabled=${disabled} stayed=${stayed} gone=${!!gone} before "${before}" last=${!!last} ${await toastText()}`);
    });

    await check('Actions palette › the Actions (Ctrl K) link opens it; at 1366×640 it is on screen with no page scroll, and Escape gives focus back', async () => {
      await graph(PA, head(RA));
      const out = {};
      try {
        await pg.setViewportSize({ width: 1366, height: 640 });
        await sleep(500);
        await button('Actions (Ctrl K)').click();
        await palette().waitFor({ timeout: 5000 });
        const b = await palette().boundingBox();
        out.box = b && b.y >= 0 && b.x >= 0 && b.y + b.height <= 640 && b.x + b.width <= 1366;
        out.items = await options().count();
        Object.assign(out, await scrolls(1366, 640));
        await pg.keyboard.press('Escape');
        out.gone = !!(await until(async () => !(await palette().count()), 3000, 200));
        out.focus = await pg.evaluate(() => (document.activeElement?.textContent || '').trim());
      } finally {
        await pg.setViewportSize({ width: 1366, height: 640 });
      }
      return pass(out.box && out.items > 3 && !out.page.length && !out.stray.length && out.gone && out.focus === 'Actions (Ctrl K)',
        JSON.stringify(out));
    });

    await check('Actions palette › chosen on a project: Create tag at main…, Search commits, Push…, Pull, Stash… and Undo stash… each do what their own control does', async () => {
      if (branchOf(RA) !== 'main') cgit(RA, 'checkout -q main');
      const out = {};
      const T = `eq-palt-${RUN}`;
      const word = `palfind${RUN}`;
      const PF = `web-palpull-${RUN}.txt`;
      const SF = `web-palst-${RUN}.txt`;
      try {
        // Create tag at main…: the tag dialog for HEAD; creating makes the tag there.
        const at = head(RA);
        await graph(PA, at);
        out.tag = await paletteChoose('create tag', 'Create tag at main…');
        out.tagField = await modal().getByLabel('Tag name').count();
        await fillCreate(T, { submit: 'Create tag' });
        out.tagged = !!(await until(async () => refAt(RA, `refs/tags/${T}`) === at, 20000, 500));
        if (refAt(RA, `refs/tags/${T}`)) cgit(RA, `tag -d ${T}`);
        // Search commits: the caret goes to the search box; what is typed there finds what git finds.
        cgit(RA, `commit -q --allow-empty -m "eq ${word}"`);
        const c = head(RA);
        await graph(PA, c);
        out.search = await paletteChoose('search', 'Search commits');
        out.focused = await pg.getByLabel('Search commits', { exact: true }).evaluate((el) => el === document.activeElement);
        await pg.keyboard.type(word);
        await until(async () => /shown commits match/.test(await pg.locator('.gitcfg-graph-search [role="status"]').innerText().catch(() => '')), 20000, 300);
        const lit = (await pg.locator('.gitcfg-graph-rows li.is-match').evaluateAll((els) => els.map((e) => e.dataset.sha))).sort();
        const git = cgit(RA, `log --all --format=%H --grep=${word}`).split('\n').filter(Boolean).sort();
        out.found = git.length === 1 && JSON.stringify(lit) === JSON.stringify(git);
        // Push…: the toolbar's confirm; the remote's main becomes that commit.
        await graph(PA, c);
        out.push = await paletteChoose('push', 'Push…');
        await confirm('Push');
        out.pushed = !!(await until(async () => bareRev('dev', 'example-a', 'refs/heads/main') === c, 30000));
        // Pull: a commit made on the remote comes in.
        const rc = remoteCommit('dev', 'example-a', `echo p > ${PF} && git add -A && git commit -qm "web palette pull ${RUN}"`);
        await api('POST', '/project-fetch', { project: PA });
        await graph(PA, head(RA));
        out.pull = await paletteChoose('pull', 'Pull');
        out.pulled = !!(await until(async () => onDisk(`${RA}/${PF}`), 30000))
          && rsh(`docker exec -u 2003 ${E.CONTAINER} git -c safe.directory='*' -C ${DATA}/${RA} merge-base --is-ancestor ${rc} HEAD && echo y || echo n`) === 'y';
        // Stash…: the toolbar's dialog; the change goes onto the stash and off the disk.
        asGw(`echo palette > ${DATA}/${RA}/${SF}`);
        const s0 = stashRef();
        await graph(PA, head(RA));
        await panelRow(SF).waitFor({ timeout: 30000 });
        out.stash = await paletteChoose('stash', 'Stash…');
        await confirm('Stash');
        out.stashed = !!(await until(async () => stashRef() !== s0 && !onDisk(`${RA}/${SF}`), 30000, 500));
        // Undo stash…: the toolbar's Undo; the stash comes off and the change is back.
        await graph(PA, head(RA));
        out.offered = !!(await undoOffered('stash'));
        out.undo = await paletteChoose('undo', 'Undo stash…');
        await confirm('Undo');
        out.undone = !!(await until(async () => stashRef() === s0 && catIn(`${RA}/${SF}`) === 'palette', 30000, 500));
      } catch (e) {
        out.error = e.message.slice(0, 300);
      } finally {
        if (refAt(RA, `refs/tags/${T}`)) cgit(RA, `tag -d ${T}`);
        asGw(`rm -f ${DATA}/${RA}/${SF}`);
      }
      const chose = ['tag', 'search', 'push', 'pull', 'stash', 'undo'].every((k) => out[k] && out[k].chose);
      return pass(!out.error && chose && out.tagField === 1 && out.tagged && out.focused && out.found && out.pushed && out.pulled
        && out.stashed && out.offered && out.undone, `${JSON.stringify(out)} ${await toastText()}`);
    });

    await check('File flow › each resource shows its version uncommitted, in main and on origin/main, and the next step; a commit on the panel moves it along', async () => {
      if (branchOf(RA) !== 'main') cgit(RA, 'checkout -q main');
      const F = `web-ff-${RUN}`;
      const base = head(RA);
      const om = refAt(RA, 'refs/remotes/origin/main');
      // X holds a, b and c; origin/main becomes X with c changed, as after a Fetch of someone
      // else's push; Y changes b here; a is edited and d is new, both uncommitted.
      inGw(`set -e
cd ${DATA}/${RA}
g() { git -c safe.directory='*' -c user.name=ff -c user.email=ff@example.com "$@"; }
mkdir -p ${F} && echo 1 > ${F}/a.txt && echo 1 > ${F}/b.txt && echo 1 > ${F}/c.txt
g add -- ${F} && g commit -q -m "ff base ${RUN}" -- ${F}
x=$(g rev-parse HEAD); i=/tmp/ff-idx-$$
c=$(echo theirs | g hash-object -w --stdin)
tree=$(export GIT_INDEX_FILE=$i; rm -f $i; g read-tree "$x" && g update-index --cacheinfo "100644,$c,${F}/c.txt" && g write-tree)
rm -f $i
g update-ref refs/remotes/origin/main $(g commit-tree "$tree" -p "$x" -m "ff theirs ${RUN}")
echo 2 > ${F}/b.txt && g commit -q -m "ff ours ${RUN}" -- ${F}/b.txt
echo 2 > ${F}/a.txt && echo 1 > ${F}/d.txt`);
      try {
        await graph(PA, head(RA));
        await button('File flow').click();
        await flowRow(`${F}/d.txt`).waitFor({ timeout: 30000 });
        await shot('versioning-file-flow.png');
        const rows = {};
        for (const f of ['a', 'b', 'c', 'd']) rows[f] = await flowOf(`${F}/${f}.txt`);
        const note = (await pg.locator('.gitcfg-flow [role="note"]').innerText()).trim();
        const pressed = await button('File flow').getAttribute('aria-pressed');
        await showPanel();
        await panelRow(`${F}/a.txt`).locator('input[type="checkbox"]').check();
        await panel().getByLabel('Commit message').fill(`ff commit ${RUN}`);
        await button('Commit 1', panel()).click();
        const moved = await until(async () => (await flowOf(`${F}/a.txt`)) === 'v2 v2 v1 | Push · git push', 30000, 500);
        const want = {
          a: 'v2 v1 v1 | Commit · git commit',
          b: 'v2 v2 v1 | Push · git push',
          c: 'v1 v1 v2 | Pull · git pull',
          d: 'v1 — — | Commit · git commit',
        };
        return pass(JSON.stringify(rows) === JSON.stringify(want) && pressed === 'true'
          && note === '↑1 to push, ↓1 to pull, as of the last Fetch.' && moved,
        `rows ${JSON.stringify(rows)} pressed=${pressed} note "${note}" moved=${!!moved} ${await toastText()}`);
      } finally {
        cgit(RA, `update-ref refs/remotes/origin/main ${om}`);
        cgit(RA, `reset -q --hard ${base}`);
        asGw(`rm -rf ${DATA}/${RA}/${F}`);
        await button('Graph').click().catch(() => {});
      }
    });

    await check('File flow › at 1366×640, with more rows than fit, it scrolls down in its pane, never sideways, and the page does not', async () => {
      // A dozen new files: more rows than the pane has room for at 640 high.
      const F = `web-fff-${RUN}`;
      inGw(`mkdir -p ${DATA}/${RA}/${F} && for n in 01 02 03 04 05 06 07 08 09 10 11 12; do echo fit > ${DATA}/${RA}/${F}/$n.txt; done`);
      let out = {};
      try {
        await graph(PA, head(RA));
        await button('File flow').click();
        await flowRow(`${F}/12.txt`).waitFor({ timeout: 30000 });
        out = await scrolls(1366, 640);
        await pg.setViewportSize({ width: 1366, height: 640 });
        await sleep(500);
        out.paneScrolls = await pg.locator('.gitcfg-graph-pane').evaluate((el) => el.scrollHeight > el.clientHeight);
        // Beside the commit panel the pane is narrow: every column, Next included, stays in sight.
        out.sideways = await pg.locator('.gitcfg-graph-pane').evaluate((el) => el.scrollWidth - el.clientWidth);
        await pg.setViewportSize({ width: 1366, height: 640 });
      } finally {
        asGw(`rm -rf ${DATA}/${RA}/${F}`);
        await button('Graph').click().catch(() => {});
      }
      return pass(out.page && !out.page.length && !out.stray.length && out.paneScrolls && out.sideways === 0, JSON.stringify(out));
    });

    await check('History › the pane fills the window as it grows from 640 to 768 and 900 high, in Graph and File flow, with no page scroll', async () => {
      // How far the pane's bottom is from the window's (or the gateway's trial banner's) top, and
      // whether the gateway's main section scrolls.
      const fit = () => pg.evaluate(() => {
        const box = document.querySelector('[class*="mainSection"]');
        const banner = document.querySelector('[data-component="web-ui.multi-banner"]');
        const floor = banner && banner.getBoundingClientRect().height ? banner.getBoundingClientRect().top : window.innerHeight;
        const p = document.querySelector('.gitcfg-graph-pane').getBoundingClientRect();
        return { h: Math.round(p.height), gap: Math.round(floor - p.bottom), over: box ? box.scrollHeight - box.clientHeight : -1 };
      });
      const out = {};
      try {
        await pg.setViewportSize({ width: 1366, height: 640 });
        await graph(PA, head(RA));
        for (const view of ['Graph', 'File flow']) {
          await button(view).click();
          for (const H of [640, 768, 900]) {
            await pg.setViewportSize({ width: 1366, height: H });
            await sleep(700);
            out[`${view} ${H}`] = await fit();
            if (H === 900 && view === 'Graph') await shot('versioning-graph.png');
          }
          await pg.setViewportSize({ width: 1366, height: 640 });
          await sleep(500);
        }
      } finally {
        await pg.setViewportSize({ width: 1366, height: 640 });
        await button('Graph').click().catch(() => {});
      }
      const rows = Object.values(out);
      // 48 px is the page's own padding and margins under the pane, with room to spare.
      return pass(rows.length === 6 && rows.every((r) => r.over === 0 && r.gap >= 0 && r.gap <= 48)
        && out['Graph 900'].h > out['Graph 768'].h && out['File flow 900'].h > out['File flow 768'].h, JSON.stringify(out));
    });

    await check('Git command › a confirm dialog\'s command wraps between words, never inside one', async () => {
      await pg.setViewportSize({ width: 1366, height: 640 });
      let out = {};
      try {
        await graph(undefined, head());
        await toolbar().getByRole('button', { name: /^Push/ }).click();
        const code = cmdIn(modal()).first();
        await code.waitFor({ timeout: 15000 });
        out = await code.evaluate((el) => {
          // Narrowed so the command must wrap whatever the dialog's width; the rule under test is
          // where it breaks.
          el.style.maxWidth = '9rem';
          const text = el.textContent;
          const lines = text.split('\n').length;
          const all = document.createRange();
          all.selectNodeContents(el);
          const rows = new Set([...all.getClientRects()].map((r) => Math.round(r.top))).size;
          const split = [];
          const walker = document.createTreeWalker(el, NodeFilter.SHOW_TEXT);
          for (let n = walker.nextNode(); n; n = walker.nextNode()) {
            for (const m of n.textContent.matchAll(/\S+/g)) {
              const r = document.createRange();
              r.setStart(n, m.index);
              r.setEnd(n, m.index + m[0].length);
              const tops = new Set([...r.getClientRects()].map((x) => Math.round(x.top)));
              if (tops.size > 1 && r.getBoundingClientRect().width < el.clientWidth) split.push(m[0]);
            }
          }
          el.style.maxWidth = '';
          return { text, lines, rows, split };
        });
      } finally {
        await button('Cancel', modal()).click().catch(() => {});
        await pg.setViewportSize({ width: 1366, height: 640 });
      }
      // rows > lines: the command did wrap, so there was something to break.
      return pass(out.rows > out.lines && out.split && !out.split.length, JSON.stringify(out));
    });

    await check('Projects › Rename to main (offered when the automatic rename failed)', async () => {
      const rel = `projects/${PA}`;
      onlyBranch(rel, 'main');
      cgit(rel, 'branch -m main master');
      // A stale lock on the new name, so the gateway's own rename on the page's first read fails.
      dexec(`touch ${DATA}/${rel}/.git/refs/heads/main.lock`);
      const before = (await events()).filter((e) => renamedByClick(e, PA)).length;
      await open('Projects');
      const reads = await freezeReads('**/data/git-config/projects');
      let shown = false;
      try {
        await open('Projects');
        const btn = button('Rename to main', row(PA));
        shown = await btn.waitFor({ timeout: 30000 }).then(() => true, () => false);
        reads.freeze();
        dexec(`rm -f ${DATA}/${rel}/.git/refs/heads/main.lock`);
        if (shown) await btn.click();
        const got = await until(async () => branchOf(rel) === 'main', 20000);
        const logged = (await events()).filter((e) => renamedByClick(e, PA)).length > before;
        return pass(shown && got && logged, `button=${shown} branch=${branchOf(rel)} logged=${logged} ${await toastText()}`);
      } finally {
        await reads.release();
        dexec(`rm -f ${DATA}/${rel}/.git/refs/heads/main.lock`);
        if (branchOf(rel) === 'master') cgit(rel, 'branch -m master main');
      }
    });

    await check('Projects › Add from repository › Cancel adds nothing', async () => {
      const name = `WebCancel_${RUN}`;
      await open('Projects');
      await button('Add from repository').click();
      const d = drawer();
      await d.getByLabel('Repository URL', { exact: true }).fill(`${SRV.dev}/example-b.git`);
      await choose(d, 'Credential', `HTTPS — ${WRITER}`);
      await button('Read repository', d).click();
      await d.getByLabel('Project name', { exact: true }).waitFor({ timeout: 30000 });
      await d.getByLabel('Project name', { exact: true }).fill(name);
      await cancelDrawer();
      return pass(!(await project(name)) && !onDisk(`projects/${name}`), `project=${!!(await project(name))} folder=${onDisk(`projects/${name}`)}`);
    });

    await check('Projects › Add from repository clones a new project', async () => {
      await open('Projects');
      await button('Add from repository').click();
      const d = drawer();
      await d.getByLabel('Repository URL', { exact: true }).fill(`${SRV.dev}/example-b.git`);
      await choose(d, 'Credential', `HTTPS — ${WRITER}`);
      await button('Read repository', d).click();
      await d.getByLabel('Project name', { exact: true }).waitFor({ timeout: 30000 });
      await d.getByLabel('Project name', { exact: true }).fill(PADD);
      await shot('versioning-add-project.png', { height: 1100 });
      await drawerSave();
      const p = await until(async () => { const x = await project(PADD); return x && x.versioned ? x : null; }, 60000);
      return pass(p && onDisk(`projects/${PADD}/project.json`) && head(`projects/${PADD}`) === bareRev('dev', 'example-b', 'main'),
        `${JSON.stringify(p || {}).slice(0, 200)} ${await toastText()}`);
    });

    // A project that stops being versioned while History shows it was still offered as one.
    await check('History › a project that stops being versioned while picked is shown in the picker as not versioned; one that no longer exists is shown by its name alone', async () => {
      const picker = () => pg.getByRole('combobox', { name: 'Repository', exact: true });
      const pickerText = async () => (await picker().innerText().catch(() => '')).trim();
      // Fetch reloads the projects list: what the reread said of the project ('versioned',
      // 'unversioned', 'absent'), or null when none came.
      const reload = async () => {
        const listed = pg.waitForResponse((r) => /\/data\/git-config\/projects$/.test(r.url()) && r.request().method() === 'GET', { timeout: 30000 })
          .then(async (r) => { const p = ((await r.json()).projects || []).find((x) => x.name === PADD); return p ? (p.versioned ? 'versioned' : 'unversioned') : 'absent'; },
            () => null);
        await button('Fetch', toolbar()).click();
        const said = await listed;
        await pg.evaluate(() => new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(() => r()))));
        return said;
      };
      const ASIDE = `${DATA}/web-aside-${RUN}`;
      const GIT_ASIDE = `${DATA}/projects/${PADD}/.git-aside-${RUN}`;
      const o = {};
      try {
        await graph(PADD);
        o.before = await pickerText();
        asGw(`mv ${DATA}/projects/${PADD}/.git ${GIT_ASIDE}`);
        o.reloaded = await reload();
        o.after = await pickerText();
        asGw(`mv ${GIT_ASIDE} ${DATA}/projects/${PADD}/.git`);
        // While the list is read again (Stash reloads it; Fetch is off with no remote listed), the
        // label once went bare until the reply came: it keeps what the last list said.
        const STF = `web-padd-st-${RUN}.txt`;
        const stashBefore = refAt(`projects/${PADD}`, 'refs/stash');
        asGw(`echo s > ${DATA}/projects/${PADD}/${STF}`);
        // The stash's own reply, so the clean-up below never runs before a stash still landing.
        let stashDone = Promise.resolve();
        try {
          await panelRow(STF).waitFor({ timeout: 40000 });
          const isList = (u) => u.pathname.endsWith('/data/git-config/projects');
          const heldList = [];
          const holdList = (r) => (r.request().method() === 'GET' ? heldList.push(r) : r.continue());
          await pg.route(isList, holdList);
          try {
            stashDone = pg.waitForResponse((r) => r.url().endsWith('/data/git-config/stash') && r.request().method() === 'POST',
              { timeout: 60000 }).then(() => undefined, () => undefined);
            await button('Stash…', pg.locator('.gitcfg-graph-search')).click();
            await confirm('Stash');
            o.listHeld = !!(await until(async () => heldList.length > 0, 15000, 100));
            await pg.evaluate(() => new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(() => r()))));
            o.during = await pickerText();
          } finally {
            await pg.unroute(isList, holdList).catch(() => {});
            for (const r of heldList) await r.continue().catch(() => {});
          }
          // This check's own stash: a new top entry, holding the file written above.
          const top = await until(async () => { const s = refAt(`projects/${PADD}`, 'refs/stash'); return s && s !== stashBefore ? s : null; }, 15000, 500);
          o.stashed = !!top && cgit(`projects/${PADD}`, `show --name-only --format= ${top}^3`).split('\n').includes(STF);
        } finally {
          await stashDone;
          const s = refAt(`projects/${PADD}`, 'refs/stash');
          if (s && s !== stashBefore) cgit(`projects/${PADD}`, 'stash drop -q');
          asGw(`rm -f ${DATA}/projects/${PADD}/${STF}`);
        }
        // Picked again, versioned, then gone from the gateway altogether: not "not versioned",
        // just its name.
        await graph(PADD);
        o.before2 = await pickerText();
        asGw(`mv ${DATA}/projects/${PADD} ${ASIDE}`);
        await plat('POST', '/scan/projects');
        o.gone = !!(await until(async () => !(await project(PADD)), 30000, 1000));
        o.reloadedGone = await reload();
        o.goneShows = await pickerText();
      } finally {
        asGw(`if [ -d ${ASIDE} ]; then mv ${ASIDE} ${DATA}/projects/${PADD}; fi; if [ -d ${GIT_ASIDE} ]; then mv ${GIT_ASIDE} ${DATA}/projects/${PADD}/.git; fi`);
        await plat('POST', '/scan/projects');
      }
      o.back = !!(await until(async () => { const x = await project(PADD); return x && x.versioned; }, 30000, 1000));
      return pass(o.before === PADD && o.reloaded === 'unversioned' && o.after === `${PADD} (not versioned)`
        && o.listHeld && o.during === `${PADD} (not versioned)` && o.stashed
        && o.before2 === PADD && o.gone && o.reloadedGone === 'absent' && o.goneShows === PADD && o.back, `${JSON.stringify(o)} ${await toastText()}`);
    });

    // ── Credentials tab, continued ──
    await check('Credentials › Check asks the remote with the stored token', async () => {
      const before = ((await creds()).find((x) => x.id === id.writer && x.type === 'HTTPS').check || {}).checkedAt || 0;
      const n = logLines().length;
      await open('Settings › Credentials');
      await button('Check', row(WRITER)).click();
      const after = await until(async () => { const c = (await creds()).find((x) => x.id === id.writer && x.type === 'HTTPS'); return c.check && c.check.checkedAt > before ? c : null; }, 30000);
      const lines = newLog(n);
      await shot('versioning-credentials.png');
      return pass(after && lines.some((l) => /-dev writer .*example-a.* 200$/.test(l)), `checkedAt ${before}→${after && after.check.checkedAt} log=${lines.join(' | ').slice(0, 200)}`);
    });

    // The table once gave way to "Loading" on every reload of the list (after Check, and every 3 s
    // while a check was pending), and its buttons and keyboard focus went with it. The check's
    // request is held until focus is on the row's Edit button, so the reload measured is the one
    // that follows it.
    await check('Credentials › the list reloading after Check keeps the table in place: the row\'s Edit button keeps keyboard focus', async () => {
      const before = ((await creds()).find((x) => x.id === id.writer && x.type === 'HTTPS').check || {}).checkedAt || 0;
      await open('Settings › Credentials');
      const edit = button('Edit', row(WRITER));
      await edit.waitFor({ timeout: 30000 });
      const el = await edit.elementHandle();
      const GLOB = '**/data/git-config/credential-check';
      const held = [];
      const hold = (r) => held.push(r);
      const o = {};
      let reloaded;
      await pg.route(GLOB, hold);
      try {
        await button('Check', row(WRITER)).click();
        o.held = (await until(async () => held.length > 0, 10000, 200)) === true;
        await edit.focus();
        o.focused = await el.evaluate((e) => e === document.activeElement);
        reloaded = pg.waitForResponse((r) => /\/data\/git-config\/credentials$/.test(r.url()) && r.request().method() === 'GET', { timeout: 30000 });
      } finally {
        await pg.unroute(GLOB, hold).catch(() => {});
        for (const r of held) await r.continue().catch(() => {});
      }
      o.reloaded = await reloaded.then(() => true, () => false);
      await pg.evaluate(() => new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(() => r()))));
      o.kept = await el.evaluate((e) => e.isConnected && e === document.activeElement);
      o.checked = !!(await until(async () => { const c = (await creds()).find((x) => x.id === id.writer && x.type === 'HTTPS'); return c.check && c.check.checkedAt > before ? c : null; }, 30000));
      return pass(o.held && o.focused && o.reloaded && o.kept && o.checked, JSON.stringify(o));
    });

    // A failed read once showed "None yet", inviting a credential that is already there.
    await check('Credentials › a list that cannot be read says so with the gateway\'s words, not "None yet"; Try again then shows the table', async () => {
      const WHY = `web credentials read refused ${RUN}`;
      const isList = (u) => u.pathname.endsWith('/data/git-config/credentials');
      const fail = (r) => (r.request().method() === 'GET'
        ? r.fulfill({ status: 500, contentType: 'application/json', body: JSON.stringify({ error: WHY }) }) : r.continue());
      const o = {};
      await pg.route(isList, fail);
      try {
        await open('Settings › Credentials');
        const alert = pg.getByRole('alert').filter({ hasText: WHY });
        o.said = await alert.waitFor({ timeout: 30000 }).then(() => true, () => false);
        o.noneYet = await pg.getByText('None yet.').count();
      } finally {
        await pg.unroute(isList, fail).catch(() => {});
      }
      await button('Try again', pg.getByRole('alert').filter({ hasText: WHY })).click().catch(() => {});
      o.table = await row(WRITER).waitFor({ timeout: 30000 }).then(() => true, () => false);
      return pass(o.said && o.noneYet === 0 && o.table, JSON.stringify(o));
    });

    await check('Credentials › Pull request status saved', async () => {
      await open('Settings › Credentials');
      await pg.locator('.gitcfg-prs-details summary').click();
      await pg.getByLabel('API base URL (blank: github.com; Enterprise: https://host/api/v3)').fill('https://ghe.example.com/api/v3');
      await choose(pg, 'Token', `${WRITER} (${BR})`);
      await button('Save', pg.locator('.gitcfg-prs-details')).click();
      const r = await until(async () => { const j = (await api('GET', '/branch-prs')).json; return j.apiBase === 'https://ghe.example.com/api/v3' ? j : null; }, 20000);
      return pass(r && r.credentialId === id.writer, `${JSON.stringify((await api('GET', '/branch-prs')).json).slice(0, 200)} ${await toastText()}`);
    });

    // ── Runner tab ──
    let token = '';
    await check('Runner › Save Changes turns deliveries on and issues a token that works', async () => {
      await open('Settings › Runner');
      await pg.locator('#git-runner-enabled-input').check();
      await pg.locator('#git-runner-token-input').check();
      await button('Save Changes').click();
      const shown = await pg.locator('.gitcfg-token-once pre').first().innerText({ timeout: 20000 }).catch(() => '');
      token = shown.trim();
      const def = (await api('GET', '/definition?type=runner&collection=core')).json;
      const call = async (t) => (await h.call('POST', `${GW}/data/git-config/runner-sync`, { project: 'Nope_None' }, { Authorization: 'Bearer ' + t })).status;
      const good = token ? await call(token) : 0;
      const bad = await call('not-the-token');
      return pass(token && def.enabled === true && good !== 401 && good !== 403 && (bad === 401 || bad === 403), `token=${!!token} enabled=${def.enabled} good=${good} bad=${bad}`);
    });

    await check('Runner › Copy puts the token on the clipboard', async () => {
      await h.ctx().grantPermissions(['clipboard-read', 'clipboard-write'], { origin: GW });
      await open('Settings › Runner');
      await pg.locator('#git-runner-token-input').check();
      await button('Save Changes').click();
      const pre = pg.locator('.gitcfg-token-once pre').first();
      const shown = (await pre.innerText({ timeout: 20000 })).trim();
      await button('Copy').click();
      const clip = await until(async () => pg.evaluate(() => navigator.clipboard.readText()).then((t) => t === shown ? t : null), 5000, 300);
      return pass(shown && clip === shown, `clipboard ${clip ? 'matches' : 'differs'}`);
    });

    await check('Copy on plain HTTP › Runner › Copy says it copied, and a paste gives the token', () => onPlain(async () => {
      await open('Settings › Runner');
      await pg.locator('#git-runner-token-input').check();
      await button('Save Changes').click();
      const shown = (await pg.locator('.gitcfg-token-once pre').first().innerText({ timeout: 20000 })).trim();
      await button('Copy').click();
      const said = await until(() => pg.getByText(/\bCopied\b/).count(), 5000, 200);
      return pass(said && shown && (await pasted()) === shown, `said=${!!said} token shown=${!!shown}, the paste differs or nothing was said`);
    }));

    // ── Policy tab ──
    await check('Policy › Save Changes stores every setting', async () => {
      await open('Settings › Policy');
      const box = (f) => pg.locator(`#git-policy-${f}-input`);
      for (const f of ['pushAllowed', 'forcePushAllowed', 'designerCommit', 'resetUndo', 'branchSwitch', 'layoutSwitch', 'delivery_replace']) await box(f).uncheck();
      for (const f of ['pullFastForwardOnly', 'allowInsecureRemotes']) await box(f).check();
      await box('commitQuietSeconds').fill('7');
      await box('githubHosts').fill('github.com, ghe.example.com');
      await box('allowedRemoteHosts').fill(`${BR}, *.example.com`);
      if (E.SHOTS) await box('pullFastForwardOnly').scrollIntoViewIfNeeded().catch(() => {});
      await shot('versioning-policy-branches.png', { height: 1100 });
      await button('Save Changes').click();
      const d = await until(async () => { const j = (await api('GET', '/definition?type=policy&collection=core')).json; return j.commitQuietSeconds === 7 ? j : null; }, 20000);
      const s = await status();
      await api('POST', '/policy', {});
      const want = d && d.pushAllowed === false && d.forcePushAllowed === false && d.designerCommit === false && d.resetUndo === false && d.branchSwitch === false
        && d.layoutSwitch === false && d.pullFastForwardOnly === true && d.allowInsecureRemotes === true
        && JSON.stringify(d.deliveryModes) === JSON.stringify(['off', 'pull', 'runner'])
        && JSON.stringify(d.githubHosts) === JSON.stringify(['github.com', 'ghe.example.com'])
        && JSON.stringify(d.allowedRemoteHosts) === JSON.stringify([BR, '*.example.com']) && s.policy.refused.PUSH;
      return pass(want, `${JSON.stringify(d || {}).slice(0, 400)} ${await toastText()}`);
    });

    await check('Policy › ? shows what a setting allows', async () => {
      await open('Settings › Policy');
      await pg.getByRole('button', { name: 'About Push to remotes' }).click();
      const shown = await pg.getByText(/Sending commits to a remote, from a Designer or this page/).first().isVisible();
      await shot('versioning-policy.png', { height: 1950 });
      return pass(shown, 'help not shown');
    });

    await check('Policy › Audit log › Edit saves the profile choice', async () => {
      await api('POST', '/audit', { enabled: true, profile: '' });
      await open('Settings › Policy');
      await button('Edit', row('Audit log')).click();
      await choose(drawer(), 'Audit profile', 'Off');
      await drawerSave();
      const r = await until(async () => (await api('GET', '/audit')).json.enabled === false, 20000);
      await api('POST', '/audit', { enabled: true, profile: '' });
      return pass(r, JSON.stringify((await api('GET', '/audit')).json).slice(0, 200));
    });

    await check('Policy › Audit log › Edit › Cancel keeps the profile choice', async () => {
      await api('POST', '/audit', { enabled: true, profile: '' });
      const before = JSON.stringify((await api('GET', '/audit')).json);
      await open('Settings › Policy');
      await button('Edit', row('Audit log')).click();
      await choose(drawer(), 'Audit profile', 'Off');
      await cancelDrawer();
      const after = (await api('GET', '/audit')).json;
      return pass(after.enabled === true && JSON.stringify(after) === before, `${before} → ${JSON.stringify(after)}`);
    });

    // ── Git ignore tab ──
    await inSync();
    if (!tracked('config/zz-web-fetch.txt')) {
      dexec(`echo fetch > ${DATA}/config/zz-web-fetch.txt`);
      cgit('.', 'add config/zz-web-fetch.txt'); cgit('.', 'commit -qm "web ignore target"');
    }
    const searchRow = async (text) => {
      await pg.getByLabel('Search', { exact: true }).fill(text);
      const r = pg.locator('.gitcfg-tree-row').filter({ hasText: `config/${text}` }).first();
      await r.waitFor({ timeout: 15000 });
      return r;
    };
    await check('Git ignore › the ? button beside the description opens its explanation beside it, not over the page\'s title and tabs', async () => {
      await open('Settings › Git ignore');
      const q = pg.getByRole('button', { name: 'What is not versioned by default', exact: true });
      await q.click();
      const popup = pg.locator('.gitcfg-help-pop').first();
      await popup.waitFor({ timeout: 10000 });
      const b = await q.boundingBox();
      const p = await popup.boundingBox();
      const tabs = await pg.locator('.gitcfg-tabs').first().boundingBox();
      await q.click();
      // Below the button, starting at its left edge (within a few pixels), and below the tab row.
      const beside = !!(b && p && tabs) && p.y >= b.y + b.height - 2 && p.y <= b.y + b.height + 40
        && Math.abs(p.x - b.x) <= 8 && p.y > tabs.y + tabs.height;
      return pass(beside, `button ${JSON.stringify(b)} pop-up ${JSON.stringify(p)} tabs ${JSON.stringify(tabs)}`);
    });

    await check('Git ignore › unticking a file and Save stops versioning it', async () => {
      await open('Settings › Git ignore');
      await (await searchRow('zz-web-fetch.txt')).locator('input[type=checkbox]').uncheck();
      await button('Save').click();
      const got = await until(async () => !tracked('config/zz-web-fetch.txt'), 30000);
      const line = dexec(`cat ${DATA}/.gitignore`).split('\n').some((l) => l.trim() === '/config/zz-web-fetch.txt');
      return pass(got && line && onDisk('config/zz-web-fetch.txt'), `untracked=${got} line=${line} ${await toastText()}`);
    });

    await check('Git ignore › ticking it again and Save versions it', async () => {
      await open('Settings › Git ignore');
      await (await searchRow('zz-web-fetch.txt')).locator('input[type=checkbox]').check();
      await button('Save').click();
      const got = await until(async () => tracked('config/zz-web-fetch.txt'), 30000);
      return pass(got, `tracked=${got} ${await toastText()}`);
    });

    // Save reloads every open level of the tree, and each once collapsed to "Loading…" for it: its
    // rows were drawn afresh, the tree's scroll went to the top and focus on a tick was lost.
    await check('Git ignore › Save keeps the open tree in place: config stays open, its rows are the same ones, not redrawn, the tree keeps its scroll and a focused tick keeps focus', async () => {
      const f = 'config/zz-web-fetch.txt';
      await open('Settings › Git ignore');
      await button('Collapse').click();
      // Three levels open, so the tree scrolls in its box.
      await button('Expand').click();
      const r = pg.locator('.gitcfg-tree-row').filter({ hasText: 'zz-web-fetch.txt' }).first();
      await r.waitFor({ timeout: 15000 });
      const el = await r.elementHandle();
      const tick = await r.locator('input[type=checkbox]').elementHandle();
      const box = pg.locator('.gitcfg-tree').first();
      const isRead = (u) => u.pathname.endsWith('/data/git-config/tree') && u.searchParams.get('path') === 'config';
      const held = [];
      const hold = (x) => (x.request().method() === 'GET' ? held.push(x) : x.continue());
      const o = {};
      try {
        await r.locator('input[type=checkbox]').uncheck();
        o.scrollable = await box.evaluate((e) => e.scrollHeight > e.clientHeight + 40);
        await pg.route(isRead, hold);
        try {
          await button('Save').click();
          o.untracked = !!(await until(async () => !tracked(f), 30000));
          o.held = !!(await until(async () => held.length > 0, 10000, 200));
          // Focus on the tick while its folder is being read again, then the tree scrolled (after
          // the focus, which scrolls the tick into view).
          await tick.focus().catch(() => {});
          o.top = await box.evaluate((e) => { e.scrollTop = 40; return e.scrollTop; });
        } finally {
          await pg.unroute(isRead, hold).catch(() => {});
        }
        const reread = pg.waitForResponse((x) => isRead(new URL(x.url())) && x.request().method() === 'GET', { timeout: 30000 });
        for (const x of held) await x.continue().catch(() => {});
        o.reread = await reread.then(() => true, () => false);
        await pg.evaluate(() => new Promise((res) => requestAnimationFrame(() => requestAnimationFrame(() => res()))));
        o.kept = await el.evaluate((e) => e.isConnected);
        o.focused = await tick.evaluate((e) => e.isConnected && e === document.activeElement);
        o.scroll = await box.evaluate((e) => e.scrollTop);
      } finally {
        // Versioned again, as the checks after this expect.
        if (!tracked(f)) {
          await open('Settings › Git ignore');
          await (await searchRow('zz-web-fetch.txt')).locator('input[type=checkbox]').check();
          await button('Save').click();
          o.restored = !!(await until(async () => tracked(f), 30000));
        }
      }
      return pass(o.untracked && o.held && o.reread && o.kept && o.restored && o.focused && o.scrollable && o.top === 40 && o.scroll === o.top,
        `${JSON.stringify(o)} ${await toastText()}`);
    });

    await check('Git ignore › Edit .gitignore saves the raw text', async () => {
      const mark = `# web-raw-${Date.now()}`;
      await open('Settings › Git ignore');
      await button('Edit .gitignore').click();
      const ta = pg.getByLabel('Raw .gitignore');
      await ta.fill((await ta.inputValue()) + '\n' + mark + '\n');
      await button('Save').click();
      const got = await until(async () => dexec(`cat ${DATA}/.gitignore`).includes(mark), 20000);
      return pass(got, `${mark} not in .gitignore ${await toastText()}`);
    });

    await check('Git ignore › switching view with unsaved ticks › Discard drops them', async () => {
      const before = dexec(`md5sum ${DATA}/.gitignore`);
      await open('Settings › Git ignore');
      await (await searchRow('zz-web-fetch.txt')).locator('input[type=checkbox]').uncheck();
      await button('Edit .gitignore').click();
      await confirm('Discard');
      await pg.getByLabel('Raw .gitignore').waitFor({ timeout: 10000 });
      await button('Tree').click();
      const ticked = await (await searchRow('zz-web-fetch.txt')).locator('input[type=checkbox]').isChecked();
      const saveOff = await button('Save').isDisabled();
      return pass(ticked && saveOff && dexec(`md5sum ${DATA}/.gitignore`) === before, `ticked=${ticked} saveDisabled=${saveOff}`);
    });

    await check('Git ignore › switching view with unsaved ticks › Keep editing keeps them', async () => {
      const before = dexec(`md5sum ${DATA}/.gitignore`);
      await open('Settings › Git ignore');
      await (await searchRow('zz-web-fetch.txt')).locator('input[type=checkbox]').uncheck();
      await button('Edit .gitignore').click();
      await cancelModal('Keep editing');
      const raw = await pg.getByLabel('Raw .gitignore').isVisible();
      const ticked = await (await searchRow('zz-web-fetch.txt')).locator('input[type=checkbox]').isChecked();
      const saveOn = await button('Save').isEnabled();
      const same = dexec(`md5sum ${DATA}/.gitignore`) === before;
      // The draft undone, so the next page load has nothing unsaved.
      await (await searchRow('zz-web-fetch.txt')).locator('input[type=checkbox]').check();
      return pass(!raw && !ticked && saveOn && same && tracked('config/zz-web-fetch.txt'), `raw view=${raw} ticked=${ticked} saveEnabled=${saveOn} .gitignore same=${same}`);
    });

    await check('Git ignore › an open edit notices the gateway\'s .gitignore changed by a pull elsewhere; Discard my edit and reload follows it', async () => {
      await inSync();
      const mark = `# web-remote-${Date.now()}`;
      remoteCommit('dev', 'gateway', `echo '${mark}' >> .gitignore && git commit -qam "web remote ignore"`);
      await api('POST', '/config-fetch', {});
      await open('Settings › Git ignore');
      await button('Edit .gitignore').click();
      const ta = pg.getByLabel('Raw .gitignore');
      await ta.fill((await ta.inputValue()) + '\n# my draft\n');
      // The pull happens elsewhere (Changes, another user, a delivery): the open editor notices.
      await api('POST', '/config-pull', {});
      await button('Discard my edit and reload').click({ timeout: 30000 });
      const shown = await ta.inputValue();
      const file = dexec(`cat ${DATA}/.gitignore`);
      return pass(shown.includes(mark) && !shown.includes('# my draft') && shown.trim() === file.trim(), `mark=${shown.includes(mark)} draft=${shown.includes('# my draft')}`);
    });

    const rowNames = async () => (await pg.locator('.gitcfg-tree-row .gitcfg-tree-name').allInnerTexts()).map((s) => s.trim());
    const rootEntries = async () => (await api('GET', '/tree?path=')).json.entries || [];
    await check('Git ignore › Collapse shows only the top level', async () => {
      await open('Settings › Git ignore');
      await pg.locator('.gitcfg-tree-row').first().waitFor();
      await button('Collapse').click();
      const want = (await rootEntries()).map((e) => e.name);
      const got = await until(async () => { const n = await rowNames(); return n.length === want.length ? n : null; }, 10000, 300);
      return pass(got && want.every((w) => got.includes(w)), `rows ${got ? got.length : (await rowNames()).length}, want ${want.length}`);
    });

    await check('Git ignore › a folder opens to its contents', async () => {
      await open('Settings › Git ignore');
      await button('Collapse').click();
      await pg.locator('.gitcfg-tree-row').filter({ has: pg.getByText('config', { exact: true }) }).first().locator('.gitcfg-tree-twisty').click();
      const want = ((await api('GET', '/tree?path=config')).json.entries || []).map((e) => e.name);
      const got = await until(async () => { const n = await rowNames(); return want.every((w) => n.includes(w)) ? n : null; }, 10000, 300);
      return pass(got && want.length > 0, `want ${want.join(',')}`);
    });

    await check('Git ignore › Expand opens three levels', async () => {
      await open('Settings › Git ignore');
      await button('Collapse').click();
      await button('Expand').click();
      const deep = ((await api('GET', '/tree?path=config/resources')).json.entries || []).map((e) => e.name);
      const got = await until(async () => { const n = await rowNames(); return deep.every((w) => n.includes(w)) ? n : null; }, 20000, 500);
      await shot('excluded-files.png', { height: 1100 });
      return pass(got && deep.length > 0, `config/resources children ${deep.join(',')} not all shown`);
    });

    await check('Git ignore › Show excluded off hides excluded rows', async () => {
      await open('Settings › Git ignore');
      // Collapse works before the tree is read; the rows are read once below, so they must be there.
      await pg.locator('.gitcfg-tree-row').first().waitFor();
      await button('Collapse').click();
      const excluded = (await rootEntries()).filter((e) => e.excluded).map((e) => e.name);
      const before = await rowNames();
      await pg.getByLabel('Show excluded').uncheck();
      const after = await until(async () => { const n = await rowNames(); return excluded.every((x) => !n.includes(x)) ? n : null; }, 10000, 300);
      return pass(excluded.length && excluded.every((x) => before.includes(x)) && after,
        `excluded ${excluded.join(',')}; before, ${before.length} rows without ${excluded.filter((x) => !before.includes(x)).join(',') || 'none of them missing'}; hidden after=${!!after}`);
    });

    await check('Git ignore › Jump to opens just that folder', async () => {
      await open('Settings › Git ignore');
      await button('Collapse').click();
      await choose(pg, 'Jump to', 'config');
      const want = ((await api('GET', '/tree?path=config')).json.entries || []).map((e) => e.name);
      const got = await until(async () => { const n = await rowNames(); return want.every((w) => n.includes(w)) ? n : null; }, 10000, 300);
      return pass(got, `config's children not shown: ${want.join(',')}`);
    });

    await check('Git ignore › ? explains what is not versioned', async () => {
      await open('Settings › Git ignore');
      await pg.getByRole('button', { name: 'What is not versioned by default' }).click();
      return pass(await pg.getByText('Three kinds of thing are left out of it', { exact: false }).first().isVisible(), 'help not shown');
    });

    // ── Ignored changes notice ──
    await check('Ignored changes › shown on Changes and Git ignore only; Git ignore link and Dismiss', async () => {
      const { name } = await holiday();
      await waitSettled();
      await api('POST', '/ignore', { exclude: [HOL(name)], include: [] });
      const listed = await until(async () => ((await api('GET', '/ignored-changes')).json.items || []).some((i) => i.resource.endsWith(`holiday/${name}`)), 40000, 5000);
      await open('Changes');
      await pg.locator('.gitcfg-ignored-notice summary').click();
      await shot('versioning-ignored-changes.png');
      await pg.locator('.gitcfg-ignored-notice').getByRole('button', { name: 'Git ignore' }).click();
      const onTab = await tabSelected('Git ignore');
      // Shown on Git ignore too, and on no other tab: above Help it pushed Practice past 1366×640.
      const onIgnore = await pg.locator('.gitcfg-ignored-notice').count();
      const elsewhere = {};
      for (const t of ['History', 'Projects', 'Logs', 'Help']) {
        await tab(t);
        await sleep(500);
        elsewhere[t] = await pg.locator('.gitcfg-ignored-notice').count();
      }
      const only = onIgnore === 1 && Object.values(elsewhere).every((n) => n === 0);
      await open('Changes');
      await pg.locator('.gitcfg-ignored-notice summary').click();
      const acked = pg.waitForResponse((r) => r.url().includes('/ignored-changes-ack'), { timeout: 15000 }).then((r) => r.status(), () => 'no request');
      await button('Dismiss').click();
      const ackStatus = await acked;
      const gone = await until(async () => (await api('GET', '/ignored-changes')).json.count === 0, 20000);
      // On a miss: whether the click reached the gateway, and what is still listed (with change times).
      const left = gone ? [] : ((await api('GET', '/ignored-changes')).json.items || []).map((i) => `${i.resource}@${i.time} by ${i.actor}`);
      await api('POST', '/ignore', { exclude: [], include: [HOL(name)] });
      return pass(listed && onTab && only && gone, `listed=${listed} tab=${onTab} on Git ignore ${onIgnore}, elsewhere ${JSON.stringify(elsewhere)} ack=${ackStatus} dismissed=${gone} left=${JSON.stringify(left)}`);
    });

    // ── Logs ──
    await check('Logs › lists the events and Clear empties them', async () => {
      const ev = await events();
      await open('Logs');
      const first = await pg.locator('table.gitcfg-table tbody tr').first().innerText();
      await shot('versioning-logs.png', { height: 1000 });
      await button('Clear').click();
      const gone = await until(async () => (await events()).length === 0, 15000);
      const empty = await pg.getByText('Nothing yet.').waitFor({ timeout: 15000 }).then(() => true, () => false);
      return pass(ev.length && first.includes(ev[0].type) && gone && empty, `events=${ev.length} first row "${first.slice(0, 80)}" cleared=${gone}`);
    });

    // ── Join and remove remote ──
    await check('Changes › toolbar Join remote history… › Cancel changes nothing', async () => {
      await inSync();
      remoteCommit('prod', 'gateway', 'mkdir -p config && echo p > config/zz-web-prod0.txt && git add -A && git commit -qm "prod gateway 0"', 'git push -q origin HEAD:main');
      await ensureRemote(`${SRV.prod}/gateway.git`);
      await api('POST', '/config-fetch', {});
      const unrelated = await until(async () => (await remote()).unrelated, 20000);
      const before = head();
      await open();
      await button('Join remote history…', toolbar()).click();
      await cancelModal();
      const still = (await remote()).unrelated;
      const after = head();
      await ensureRemote();
      return pass(unrelated && still && after === before && !onDisk('config/zz-web-prod0.txt'), `unrelated=${unrelated} after=${still} head ${before}→${after}`);
    });

    await check('Changes › toolbar Join remote history… puts this gateway on top of an unrelated remote', async () => {
      await inSync();
      const tip = remoteCommit('prod', 'gateway', 'mkdir -p config && echo p > config/zz-web-prod.txt && git add -A && git commit -qm "prod gateway"', 'git push -q origin HEAD:main');
      await ensureRemote(`${SRV.prod}/gateway.git`);
      await api('POST', '/config-fetch', {});
      const unrelated = await until(async () => (await remote()).unrelated, 20000);
      await open();
      await button('Join remote history…', toolbar()).click();
      await confirm('Join');
      const got = await until(async () => cgit('.', 'rev-parse HEAD~1') === tip, 30000);
      await ensureRemote();
      await inSync();
      return pass(unrelated && got, `unrelated=${unrelated} HEAD~1=${cgit('.', 'rev-parse HEAD~1')} want ${tip} ${await toastText()}`);
    });

    await check('History › toolbar Join remote history… (gateway repository) puts this gateway on top of an unrelated remote', async () => {
      await inSync();
      const tip = remoteCommit('prod', 'gateway', `echo p > config/zz-web-tbjoin-${RUN}.txt && git add -A && git commit -qm "prod gateway again"`, 'git push -q origin HEAD:main');
      await ensureRemote(`${SRV.prod}/gateway.git`);
      await api('POST', '/config-fetch', {});
      const unrelated = await until(async () => (await remote()).unrelated, 20000);
      await graph(undefined, head());
      const { branch: b } = await upstreamOf();
      const want = `git fetch origin ${b}\ngit reset --soft origin/${b}\ngit add -A\ngit commit -m 'This gateway'\\''s config on top of origin/${b}'`;
      await button('Join remote history…', toolbar()).click();
      await confirm('Join');
      const got = await until(async () => cgit('.', 'rev-parse HEAD~1') === tip, 30000);
      const last = await lastShows(want);
      const lastText = await lastLine().innerText().catch(() => '');
      await ensureRemote();
      await inSync();
      return pass(unrelated && got && last, `unrelated=${unrelated} HEAD~1=${cgit('.', 'rev-parse HEAD~1')} want ${tip}; last "${lastText}" want "${want}" ${await toastText()}`);
    });

    await check('Actions palette › chosen on the gateway repository: Pull, Merge this branch in, Push, Match remote… and Join remote history… each do what their own button does', async () => {
      const out = {};
      const anc = (sha) => rsh(`docker exec -u 2003 ${E.CONTAINER} git -c safe.directory='*' -C ${DATA} merge-base --is-ancestor ${sha} HEAD && echo y || echo n`) === 'y';
      // The palette lists the buttons there are when it opens, and the toolbar's come once the page has read the remote.
      const chooseShown = async (text, label) => {
        await toolbar().getByRole('button', { name: label, exact: true }).first().waitFor({ timeout: 15000 });
        return paletteChoose(text, label);
      };
      try {
        // Pull: a commit made on the remote comes in.
        await inSync();
        const pt = remoteCommit('dev', 'gateway', `echo p > config/zz-web-palpull-${RUN}.txt && git add -A && git commit -qm "web palette pull ${RUN}"`);
        await api('POST', '/config-fetch', {});
        await graph(undefined, head());
        out.pull = await chooseShown('pull', /^Pull( \(\d+\))?$/);
        out.pulled = !!(await until(async () => onDisk(`config/zz-web-palpull-${RUN}.txt`), 30000)) && anc(pt);
        // Merge this branch in: the branch picked beside it is merged.
        const fb = `web-palfeat-${RUN}`;
        const ft = remoteCommit('dev', 'gateway', `git checkout -qb ${fb} && echo m > config/zz-web-palmerge-${RUN}.txt && git add -A && git commit -qm "web palette feature"`, `git push -q origin ${fb}`);
        await api('POST', '/config-fetch', {});
        await graph(undefined, head());
        await choose(pg, 'Merge into main from', `origin/${fb}`);
        out.merge = await paletteChoose('merge this', 'Merge this branch in');
        out.merged = !!(await until(async () => onDisk(`config/zz-web-palmerge-${RUN}.txt`), 30000)) && anc(ft);
        // Push: the confirm, then the remote's main is this gateway's.
        await holiday();
        await waitSettled();
        const local = head();
        await graph(undefined, local);
        out.sync = await chooseShown('push', /^Push \(/);
        await confirm('Push');
        out.synced = !!(await until(async () => bareRev('dev', 'gateway', 'refs/heads/main') === local, 30000));
        // Match remote…: the preview, then this gateway's branch is the remote's.
        await holiday();
        const mt = remoteCommit('dev', 'gateway', `echo match > config/zz-web-palmatch-${RUN}.txt && git add -A && git commit -qm "web palette match"`);
        await api('POST', '/config-fetch', {});
        await graph(undefined, head());
        out.match = await chooseShown('match', 'Match remote…');
        await modal().getByText(/(is|are) discarded/).first().waitFor({ timeout: 15000 });
        await confirm('Match remote');
        out.matched = !!(await until(async () => head() === mt, 30000));
        // Join remote history…: on a remote that shares no history, this gateway goes on top.
        const jt = remoteCommit('prod', 'gateway', `echo p > config/zz-web-paljoin-${RUN}.txt && git add -A && git commit -qm "prod palette join"`, 'git push -q origin HEAD:main');
        await ensureRemote(`${SRV.prod}/gateway.git`);
        await api('POST', '/config-fetch', {});
        out.unrelated = !!(await until(async () => (await remote()).unrelated, 20000));
        await graph(undefined, head());
        out.join = await chooseShown('join', 'Join remote history…');
        await confirm('Join');
        out.joined = !!(await until(async () => cgit('.', 'rev-parse HEAD~1') === jt, 30000));
      } catch (e) {
        out.error = e.message.slice(0, 300);
      } finally {
        await ensureRemote();
        await inSync();
      }
      const chose = ['pull', 'merge', 'sync', 'match', 'join'].every((k) => out[k] && out[k].chose);
      return pass(!out.error && chose && out.pulled && out.merged && out.synced && out.matched && out.unrelated && out.joined,
        `${JSON.stringify(out)} ${await toastText()}`);
    });

    await check('Remote › Remove remote… › Cancel keeps the remote', async () => {
      const before = await remote();
      await open('Settings › Remote');
      await button('Remove remote…').click();
      await cancelModal();
      const r = await remote();
      return pass(before.configured && r.configured && r.uri === before.uri, `before ${before.uri} after ${r.configured} ${r.uri}`);
    });

    await check('Remote › Remove remote… (confirmed)', async () => {
      await open('Settings › Remote');
      await button('Remove remote…').click();
      await confirm('Remove');
      const gone = await until(async () => !(await remote()).configured, 20000);
      await ensureRemote();
      return pass(gone, 'remote still configured');
    });

    // ── Deployment modes: definitions from the page's own menus ──
    await check('(set-up) deployment modes Dev and Prod exist', async () => {
      const made = [];
      // A collection folder left by an override on a gateway without the mode blocks creating it.
      for (const m of ['Dev', 'Prod']) if (!((await status()).modes || []).includes(m)) dexec(`rm -rf ${DATA}/config/resources/${m}`);
      for (const m of ['Dev', 'Prod']) made.push((await plat('POST', '/mode', { name: m, title: m, description: 'web phase' })).text.slice(0, 120));
      const s = await status();
      return pass((s.modes || []).includes('Dev') && (s.modes || []).includes('Prod'), `modes=${s.modes} ${made.join(' | ')}`);
    });
    const credDef = async (c) => (await api('GET', `/definition?type=credential&id=${id.writer}&credType=HTTPS&collection=${c}`)).json.defined || [];
    const defMenu = () => drawer().locator('[data-label="Resource definitions"], [id^="gitcfg-definition-menu"]').first();
    await check('Credentials › Edit › ⋮ Create Override › Cancel creates nothing', async () => {
      const before = await credDef('Dev');
      await open('Settings › Credentials');
      await button('Edit', row(WRITER)).click();
      await defMenu().click();
      await menuItem('Create Override').click();
      await cancelModal();
      const after = await credDef('Dev');
      return pass(!before.includes('Dev') && !after.includes('Dev'), `defined ${before} → ${after}`);
    });

    await check('Credentials › Edit › ⋮ Create Override in Dev', async () => {
      await open('Settings › Credentials');
      await button('Edit', row(WRITER)).click();
      await drawer().locator('[data-label="Resource definitions"], #gitcfg-definition-menu').first().click();
      await menuItem('Create Override').click();
      await confirm('Create Override');
      const got = await until(async () => (await credDef('Dev')).includes('Dev'), 20000);
      return pass(got, `defined=${await credDef('Dev')} ${await toastText()}`);
    });

    await check('Credentials › Edit › pick the Dev definition › ⋮ Remove Override › Cancel keeps it', async () => {
      if (!(await credDef('Dev')).includes('Dev')) await api('POST', '/mode-override', { type: 'credential', id: id.writer, credType: 'HTTPS', mode: 'Dev' });
      const before = await credDef('core');
      await open('Settings › Credentials');
      await button('Edit', row(WRITER)).click();
      await choose(drawer(), 'Select Definition to Configure', 'Dev');
      await defMenu().click();
      await menuItem('Remove Override').click();
      await cancelModal();
      const after = await credDef('core');
      return pass(before.includes('Dev') && after.includes('Dev'), `defined ${before} → ${after}`);
    });

    await check('Credentials › Edit › pick the Dev definition › ⋮ Remove Override', async () => {
      if (!(await credDef('Dev')).includes('Dev')) await api('POST', '/mode-override', { type: 'credential', id: id.writer, credType: 'HTTPS', mode: 'Dev' });
      await open('Settings › Credentials');
      await button('Edit', row(WRITER)).click();
      await choose(drawer(), 'Select Definition to Configure', 'Dev');
      await drawer().locator('[data-label="Resource definitions"], #gitcfg-definition-menu').first().click();
      await menuItem('Remove Override').click();
      await confirm('Remove Override');
      const got = await until(async () => !(await credDef('core')).includes('Dev'), 20000);
      return pass(got, `defined=${await credDef('core')} ${await toastText()}`);
    });

    // The Policy, Remote and Runner tabs are the platform's singleton page: its ⋮ (#resource-action-menu)
    // holds the Resource Definitions actions, its modals a Collection picker, and with more than one
    // definition its Deployment Modes bar a Select Definition to Configure picker.
    const platItem = (t) => pg.locator(`[data-component="web-ui.menu"] [data-label="${t}"]`).first();
    const singletonDef = async (type, c) => (await api('GET', `/definition?type=${type}&collection=${c}`)).json.defined || [];
    // The platform's Collection picker is labelled by its own value, not by "Collection".
    async function pickCollection(name) {
      await modal().locator('#collection-input').click();
      await pg.getByRole('option', { name, exact: true }).first().click();
    }
    async function singletonTab(tabName, defName) {
      await open(tabName);
      await pg.locator('#resource-action-menu').waitFor({ timeout: 20000 });
      if (defName) {
        await pg.locator('#deployment-modes-select').click();
        await pg.getByRole('option', { name: defName, exact: true }).click();
        await until(async () => (await pg.locator('#deployment-modes-select').innerText()).trim() === defName, 10000, 500);
      }
      await pg.locator('#resource-action-menu').click();
    }
    await ensureRemote();
    if (!(await singletonDef('runner', 'core')).includes('core')) await api('POST', '/runner', { enabled: false });
    for (const [tabName, type] of [['Policy', 'policy'], ['Remote', 'remote'], ['Runner', 'runner']]) {
      for (const m of ['Dev', 'Prod']) await api('POST', '/mode-reset', { type, mode: m });
      await check(`${tabName} › ⋮ Create Override, Collection Dev`, async () => {
        const before = await singletonDef(type, 'core');
        await singletonTab(tabName);
        if (tabName === 'Policy') {
          await platItem('Create Override').waitFor({ timeout: 10000 }).catch(() => {});
          await shot('versioning-definition-menu.png', { height: 640 });
        }
        await platItem('Create Override').click();
        await pickCollection('Dev');
        await confirm('Create Override');
        const got = await until(async () => (await singletonDef(type, 'Dev')).includes('Dev'), 20000);
        return pass(before.join() === 'core' && got, `defined ${before} → ${await singletonDef(type, 'core')} ${await toastText()}`);
      });
      await check(`${tabName} › Select Definition Dev › ⋮ Move Definition, Collection Prod`, async () => {
        if (!(await singletonDef(type, 'Dev')).includes('Dev')) await api('POST', '/mode-override', { type, mode: 'Dev' });
        await singletonTab(tabName, 'Dev');
        await platItem('Move Definition').click();
        await pickCollection('Prod');
        await confirm('Move Definition');
        const got = await until(async () => { const x = await singletonDef(type, 'core'); return x.includes('Prod') && !x.includes('Dev') ? x : null; }, 20000);
        return pass(got, `defined ${await singletonDef(type, 'core')} ${await toastText()}`);
      });
      await check(`${tabName} › Select Definition Prod › ⋮ Remove Override`, async () => {
        try {
          if (!(await singletonDef(type, 'Prod')).includes('Prod')) await api('POST', '/mode-override', { type, mode: 'Prod' });
          await singletonTab(tabName, 'Prod');
          await platItem('Remove Override').click();
          await confirm('Remove Override');
          const got = await until(async () => (await singletonDef(type, 'core')).join() === 'core', 20000);
          return pass(got, `defined ${await singletonDef(type, 'core')} ${await toastText()}`);
        } finally {
          for (const m of ['Dev', 'Prod']) await api('POST', '/mode-reset', { type, mode: m });
        }
      });
    }

    await check('Projects › ⋮ Move Definition › Cancel leaves it in Dev', async () => {
      await api('POST', '/delivery', { project: PB, delivery: 'sync-pull', branch: 'main', intervalSeconds: 3600 });
      const syncDef = async (c) => (await api('GET', `/definition?type=sync&project=${PB}&collection=${c}`)).json.defined || [];
      await api('POST', '/mode-override', { type: 'sync', project: PB, mode: 'Dev' });
      const had = await syncDef('Dev');
      await open('Projects');
      await button('Edit', row(PB)).click();
      const d = drawer();
      await d.getByRole('tab', { name: 'Delivery' }).click();
      await choose(d, 'Select Definition to Configure', 'Dev');
      await defMenu().click();
      await menuItem('Move Definition').click();
      await choose(modal(), 'Collection', 'Prod');
      await cancelModal();
      const now = await syncDef('Dev');
      return pass(had.includes('Dev') && now.includes('Dev') && !now.includes('Prod'), `defined ${had} → ${now}`);
    });

    await check('Projects › row ⋮ Move Definition moves a delivery from Dev to Prod', async () => {
      // A sync record in core to override: delivery off leaves no record at all.
      await api('POST', '/delivery', { project: PB, delivery: 'sync-pull', branch: 'main', intervalSeconds: 3600 });
      const syncDef = async (c) => (await api('GET', `/definition?type=sync&project=${PB}&collection=${c}`)).json.defined || [];
      await api('POST', '/mode-override', { type: 'sync', project: PB, mode: 'Dev' });
      const had = (await syncDef('Dev')).includes('Dev');
      await open('Projects');
      await button('Edit', row(PB)).click();
      const d = drawer();
      await d.getByRole('tab', { name: 'Delivery' }).click();
      await choose(d, 'Select Definition to Configure', 'Dev');
      await d.locator('[data-label="Resource definitions"], [id^="gitcfg-definition-menu"]').first().click();
      await menuItem('Move Definition').click();
      await choose(modal(), 'Collection', 'Prod');
      await confirm('Move Definition');
      const got = await until(async () => { const x = await syncDef('Prod'); return x.includes('Prod') && !x.includes('Dev') ? x : null; }, 20000);
      const why = `before Dev=${had} now=${await syncDef('Prod')} ${await toastText()}`;
      await api('POST', '/delivery', { project: PB, delivery: 'off' });
      return pass(had && got, why);
    });

    // ── Practice: Git_Practice, its own origin on the gateway, and the coach's steps ──
    await check('Practice › with a project named Git_Practice that is not the practice project, the tab says so and offers no Create, POST /practice/create is refused, and the folder is left as it was', async () => {
      // Someone else's project under the name: Example_B's copy, no repository, no practice origin.
      asGw(`rm -rf ${DATA}/${PR} ${DATA}/git-practice`);
      rsh(`${fromSrv(`${D}/work/Example_B`, `${DATA}/${PR}`)}
docker exec -u 0 ${E.CONTAINER} chown -R 2003:2003 ${DATA}/${PR}`);
      await plat('POST', '/scan/projects');
      const out = {};
      out.loaded = !!(await until(async () => /Git_Practice/.test((await plat('GET', '/projects/list')).text), 60000, 3000));
      const sum = () => inGw(`cd ${DATA}/${PR} && find . -type f -print0 | LC_ALL=C sort -z | xargs -0 md5sum | md5sum`);
      // Judged from once the gateway has finished loading it, in case loading rewrites a file.
      let before = sum();
      out.settled = !!(await until(async () => { await sleep(3000); const s = sum(); const same = s === before; before = s; return same; }, 60000, 0));
      await open('Help');
      out.said = await pg.locator('.gitcfg-practice [role="alert"]').innerText({ timeout: 30000 }).catch(() => '');
      out.create = await button('Create the practice project').count();
      const r = await api('POST', '/practice/create', {});
      out.status = r.status;
      out.error = r.json.error;
      out.same = sum() === before;
      out.repo = onDisk(`${PR}/.git`);
      out.origin = onDisk('git-practice');
      // Gone from the gateway again, so the next check's wait for the practice project to load means it.
      await plat('DELETE', '/projects/Git_Practice');
      asGw(`rm -rf ${DATA}/${PR} ${DATA}/git-practice`);
      await plat('POST', '/scan/projects');
      out.gone = !!(await until(async () => !/Git_Practice/.test((await plat('GET', '/projects/list')).text), 60000, 3000));
      return pass(out.loaded && out.settled
        && out.said === 'A project named Git_Practice is already on this gateway and is not the practice project. Rename or delete it to practise here.'
        && out.create === 0 && out.status === 409
        && out.error === 'A project named Git_Practice is already on this gateway and is not the practice project. Rename or delete it first.'
        && out.same && !out.repo && !out.origin && out.gone, JSON.stringify(out));
    });

    await check('Practice › Create the practice project makes Git_Practice with Ada and Grace\'s history and its own origin; the gateway loads it with nothing to commit and no step done', async () => {
      // Left by an earlier run on a used gateway.
      asGw(`rm -rf ${DATA}/${PR} ${DATA}/git-practice`);
      await plat('POST', '/scan/projects');
      await open('Help');
      await button('Create the practice project').click();
      await practiceStep('edit').waitFor({ timeout: 60000 });
      const log = cgit(PR, "log --format='%an: %s' main").split('\n').join(' / ');
      const refs = cgit(PO, "for-each-ref --format='%(refname:short)' refs/heads refs/tags").split('\n').join(' ');
      const url = cgit(PR, 'config remote.origin.url');
      const loaded = await until(async () => /Git_Practice/.test((await plat('GET', '/projects/list')).text), 60000, 3000);
      // Once loaded, what the gateway rewrote is not a change.
      await sleep(5000);
      const p = await until(async () => { const x = await project('Git_Practice'); return x && x.versioned ? x : null; }, 30000);
      await open('History');
      await open('Help');
      const steps = await until(async () => (await stepsDone()) === NONE_DONE, 20000, 1000);
      return pass(log === 'Ada: Name the station North / Grace: Show whether pump 1 is running / Ada: Start the practice project'
        && refs === 'blue-header main v1.0' && url === `${DATA}/${PO}` && loaded && p && p.changes === 0 && p.practice === true && steps,
      `log "${log}" origin "${refs}" url ${url} loaded=${!!loaded} row ${JSON.stringify(p || {}).slice(0, 160)} steps "${await stepsDone()}" ${await toastText()}`);
    });

    // The picker once drew blank when a drawer or button opened Changes on a project the
    // repository list did not have yet. The list's read is held until the picker has been read.
    await check('Practice › Open in Changes while the repository list is still loading shows Git_Practice in the picker', async () => {
      const GLOB = '**/data/git-config/projects';
      const picker = pg.getByRole('combobox', { name: 'Repository', exact: true });
      const held = [];
      const hold = (r) => (r.request().method() === 'GET' ? held.push(r) : r.continue());
      const o = {};
      await pg.route(GLOB, hold);
      try {
        await open('Help');
        await button('Open in Changes').click();
        await toolbar().waitFor({ timeout: 30000 });
        o.held = held.length > 0;
        o.loading = (await picker.innerText().catch((e) => e.message)).trim();
      } finally {
        await pg.unroute(GLOB, hold).catch(() => {});
        for (const r of held) await r.continue().catch(() => {});
      }
      o.loaded = await until(async () => { const t = (await picker.innerText()).trim(); return t === 'Git_Practice' ? t : null; }, 15000, 300)
        || (await picker.innerText()).trim();
      await open('Help');
      return pass(o.held && o.loading === 'Git_Practice' && o.loaded === 'Git_Practice', JSON.stringify(o));
    });

    await check('Practice › each step ticks itself off as it is done: edit, Commit on the Changes tab, Push…, Have Grace push a change then Fetch and Pull, Switch to origin/blue-header', async () => {
      const out = {};
      try {
        // As a save in the Designer writes it.
        asGw(`sed -i 's/North pump station/South pump station/' ${DATA}/${MAINV}`);
        out.edit = !!(await stepDone('edit'));
        await button('Open in Changes').click();
        await toolbar().waitFor({ timeout: 30000 });
        // The toolbar can draw before the repository list has loaded into the picker.
        const repoPicker = pg.getByRole('combobox', { name: 'Repository', exact: true });
        out.picked = await until(async () => {
          const t = (await repoPicker.innerText()).trim();
          return t === 'Git_Practice' ? t : null;
        }, 15000) || (await repoPicker.innerText()).trim();
        out.credential = await toolbar().getByText('origin is a folder on this gateway, so no credential is needed.')
          .waitFor({ timeout: 15000 }).then(() => true, () => false);
        const base = head(PR);
        await showPanel();
        await panel().getByLabel('Tick all').check();
        await panel().getByLabel('Commit message').fill(`practice ${RUN}`);
        await panel().getByRole('button', { name: /^Commit \d/ }).click();
        const { h: c } = await movedOff(PR, base);
        out.commit = !!c && metaOf(PR, c) === `admin|practice ${RUN}`;
        await button('Push…', toolbar()).click();
        await confirm('Push');
        out.push = !!(await until(async () => cgit(PO, 'rev-parse main') === c, 30000, 1000));
        out.commitStep = !!(await stepDone('commit'));
        out.pushStep = !!(await stepDone('push'));
        await shot('versioning-practice.png');
        await button('Have Grace push a change').click();
        out.grace = !!(await until(async () => cgit(PO, "log -1 --format='%an|%s' main") === 'Grace|Add shift note 1', 30000, 1000));
        await button('Open in Changes').click();
        await toolbar().waitFor({ timeout: 30000 });
        await button('Fetch', toolbar()).click();
        out.behind = !!(await until(async () => (await aheadBehind()) === '↑0 ↓1', 30000, 500));
        await button('Pull', toolbar()).click();
        out.pull = !!(await until(async () => cgit(PR, "log -1 --format='%an|%s' main") === 'Grace|Add shift note 1', 30000, 1000))
          && onDisk(`${PR}/com.inductiveautomation.perspective/views/Notes/view.json`);
        await paletteFind('Switch to origin/blue-header');
        await pg.keyboard.press('Enter');
        await confirm('Switch');
        out.branch = !!(await until(async () => branchOf(PR) === 'blue-header'
          && cgit(PR, 'rev-parse --abbrev-ref blue-header@{upstream}') === 'origin/blue-header', 30000, 1000));
        await open('Help');
        out.steps = await until(async () => (await stepsDone()) === NONE_DONE.replace(/false/g, 'true'), 30000, 1000);
      } finally {
        if (branchOf(PR) !== 'main') cgit(PR, 'checkout -q main');
      }
      return pass(out.edit && out.picked === 'Git_Practice' && out.credential && out.commit && out.push && out.commitStep
        && out.pushStep && out.grace && out.behind && out.pull && out.branch && out.steps,
      `${JSON.stringify(out)} steps "${await stepsDone()}" ${await toastText()}`);
    });

    await check('Practice › Start over… › Cancel changes nothing; confirmed, Git_Practice and its origin go back to the made-up history and no step is done', async () => {
      const before = head(PR);
      const ob = cgit(PO, 'rev-parse main');
      await open('Help');
      await button('Start over…').click();
      await cancelModal();
      const kept = head(PR) === before && cgit(PO, 'rev-parse main') === ob;
      await button('Start over…').click();
      await confirm('Start over');
      const back = await until(async () => cgit(PR, "log -1 --format='%an|%s'") === 'Ada|Name the station North'
        && cgit(PO, "log -1 --format='%an|%s' main") === 'Ada|Name the station North', 60000, 1000);
      const branches = cgit(PR, "for-each-ref --format='%(refname:short)' refs/heads");
      const text = dexec(`cat ${DATA}/${MAINV}`);
      const steps = await until(async () => (await stepsDone()) === NONE_DONE, 30000, 1000);
      return pass(kept && back && branches === 'main' && /North pump station/.test(text) && steps,
        `kept=${kept} back=${!!back} branches "${branches}" steps "${await stepsDone()}" ${await toastText()}`);
    });

    await check('Help › Five everyday jobs: each names its job and opens the tab that does it', async () => {
      await open('Help');
      await tab('Five everyday jobs');
      const jobs = pg.getByRole('list', { name: 'Five everyday jobs' });
      const names = await jobs.getByRole('button').allInnerTexts();
      // Each of the five, from Help again each time: every one opens Changes, where its job is done.
      const opened = {};
      for (const job of names) {
        await tab('Help');
        await tab('Five everyday jobs');
        await button(job, jobs).click();
        opened[job] = await tabSelected('Changes') && !(await tabSelected('Help'));
      }
      return pass(names.join() === 'See what changed,Commit,Get others\' changes,Undo,Resolve a conflict' && names.every((j) => opened[j]),
        `jobs ${names}; opened Changes ${JSON.stringify(opened)}`);
    });

    await check('Practice › at 1366×640 the tab shows every step with no page scroll', async () => {
      await open('Help');
      await practiceStep('branch').waitFor({ timeout: 15000 });
      const out = await scrolls(1366, 640);
      await pg.setViewportSize({ width: 1366, height: 640 });
      await sleep(500);
      out.last = await inside(practiceStep('branch'));
      out.actions = await inside(pg.getByRole('toolbar', { name: 'Practice' }));
      // After Start over the first step is next, and only it explains itself.
      out.how = await pg.locator('.gitcfg-practice-how').evaluateAll((els) => els.map((e) => e.closest('li').dataset.step));
      await pg.setViewportSize({ width: 1366, height: 640 });
      practice.beforeCombined = head(PR);
      return pass(!out.page.length && !out.stray.length && out.last === true && out.actions === true
        && out.how.join() === 'edit', JSON.stringify(out));
    });
  }

  async function combined() {
    h.setPhase('web comb');
    const preA = head(`projects/${PA}`);
    await check('Configure versioning › Layout › Switch to Combined…', async () => {
      await inSync();
      await open();
      await button('Configure versioning').click();
      await drawer().getByRole('tab', { name: 'Layout' }).click();
      await button('Switch to Combined…', drawer()).click();
      await confirm('Switch');
      const got = await until(async () => (await status()).layout === 'combined', 60000);
      return pass(got && tracked(`projects/${PA}/project.json`), `layout=${(await status()).layout} ${await toastText()}`);
    });

    await check('Projects (Combined) › Add from repository is off', async () => {
      await open('Projects');
      await pg.getByText('Every project is in the gateway repository (Combined layout)').waitFor({ timeout: 15000 });
      return pass(await button('Add from repository').isDisabled(), 'enabled in Combined');
    });

    await check('Projects (Combined) › Edit › Runner — release with properties from the branch', async () => {
      await open('Projects');
      await button('Edit', row(PA)).click();
      const d = drawer();
      await d.getByRole('tab', { name: 'Delivery' }).click();
      await choose(d, 'How changes reach this project', 'Runner — release');
      await d.locator('label.gitcfg-check', { hasText: 'Keep this gateway' }).locator('input').uncheck();
      await drawerSave();
      const p = await until(async () => { const x = await project(PA); return x.delivery === 'runner-release' ? x : null; }, 20000);
      await api('POST', '/delivery', { project: PA, delivery: 'off' });
      return pass(p && p.keepProjectProperties === false, JSON.stringify(await project(PA)).slice(0, 300));
    });

    await check('Configure versioning (Combined) › Delivery Sync — pull saved', async () => {
      await open();
      await button('Configure versioning').click();
      const d = drawer();
      await choose(d, 'How changes reach this gateway', 'Sync — pull');
      await d.getByLabel('Branch', { exact: true }).fill('main');
      await d.getByLabel('Every (seconds, minimum 30)', { exact: true }).fill('1800');
      await drawerSave();
      const r = await until(async () => { const j = (await remote()).delivery; return j && j.mode === 'pull' ? j : null; }, 20000);
      await api('POST', '/config-delivery', { mode: 'off', branch: 'main', intervalSeconds: 300 });
      return pass(r && r.intervalSeconds === 1800, JSON.stringify((await remote()).delivery));
    });

    await check('History (Combined) › checking out a branch switches every project', async () => {
      await inSync();
      remoteCommit('dev', 'gateway', `git checkout -qb web-comb && printf "def hello():\\n\\treturn 'web-comb'\\n" > projects/${PA}/${h.CODE} && git commit -qam "web comb"`, 'git push -q origin web-comb');
      await api('POST', '/config-fetch', {});
      await graph();
      await dbl('remote', 'origin/web-comb');
      await confirm('Switch');
      const got = await until(async () => branchOf() === 'web-comb' && dexec(`cat ${DATA}/projects/${PA}/${h.CODE}`).includes('web-comb'), 30000);
      await api('POST', '/branch-checkout', { repo: 'config', branch: 'main' });
      return pass(got, `branch=${branchOf()} ${await toastText()}`);
    });

    await check('History (Combined) › a project\'s search and commit detail see only that project, paths project-relative', async () => {
      const dirA = `projects/${PA}/web-comb-${RUN}`;
      const dirB = `projects/${PB}/web-comb-${RUN}`;
      asGw(`mkdir -p ${DATA}/${dirA} ${DATA}/${dirB} && printf 'a\n' > ${DATA}/${dirA}/data.txt && printf 'b\n' > ${DATA}/${dirB}/data.txt`);
      cgit('.', `add ${dirB}`);
      cgit('.', `commit -q -m "web comb B ${RUN}" --only ${dirB}`);
      const cB = head();
      cgit('.', `add ${dirA}`);
      cgit('.', `commit -q -m "web comb A ${RUN}" --only ${dirA}`);
      const cA = head();
      await graph(PA, cA);
      const r = await search('Resource', `web-comb-${RUN}`);
      await pg.locator(`.gitcfg-graph-rows li[data-sha="${cA}"] .gitcfg-graph-subject`).click();
      const d = pg.locator('.gitcfg-commit-detail');
      await button(`web-comb-${RUN}`, d).click();
      const t = { now: (await diffSide(d, 'new')).trim(), title: await d.locator('.gitcfg-diff-title > span').first().innerText() };
      return pass(JSON.stringify(r.lit) === JSON.stringify([cA]) && r.dimmedRest && t.title === `web-comb-${RUN}/data.txt` && t.now === 'a',
        `matching=${JSON.stringify(r.lit)} want [${cA}] (not ${cB}) detail=${JSON.stringify(t)}`);
    });

    await check('History (Combined) › right-click › Create tag here… on a project tags the gateway repository at that commit', async () => {
      const at = head();
      await graph(PA, at);
      await rowMenu(at, 'Create tag here…');
      await fillCreate(`web-comb-tag-${RUN}`, { message: 'combined tag', submit: 'Create tag' });
      const shown = await until(async () => (await rowLabels(at)).includes(`web-comb-tag-${RUN}`), 15000, 500);
      const t = { at: refAt('.', `refs/tags/web-comb-tag-${RUN}`), type: refType('.', `refs/tags/web-comb-tag-${RUN}`), own: onDisk(`projects/${PA}/.git`) };
      cgit('.', `tag -d web-comb-tag-${RUN}`);
      return pass(shown && t.at === at && t.type === 'tag' && !t.own, `label=${!!shown} tag=${JSON.stringify(t)} want ${at} ${await toastText()}`);
    });

    await check('History (Combined) › commit panel on a project commits only its ticked file; Revert… undoes it', async () => {
      await waitSettled();
      const base = head();
      asGw(`echo a > ${DATA}/projects/${PA}/web-cpc-${RUN}.txt && echo b > ${DATA}/projects/${PB}/web-cpc-${RUN}.txt`);
      await graph(PA, base);
      await panelRow(`web-cpc-${RUN}.txt`).waitFor({ timeout: 30000 });
      const listed = await panel().locator('li[data-path]').evaluateAll((els) => els.map((e) => e.dataset.path));
      await panelRow(`web-cpc-${RUN}.txt`).locator('input[type="checkbox"]').check();
      await panel().getByLabel('Commit message').fill(`web combined panel ${RUN}`);
      await button('Commit 1', panel()).click();
      const c = await movedOff('.', base);
      const files = c.h ? filesOf('.', c.h) : '';
      const left = cgit('.', `status --porcelain -- projects/${PB}/web-cpc-${RUN}.txt`);
      let r = { h: null, drawn: false };
      if (c.h) {
        await rowMenu(c.h, 'Revert…');
        await confirm('Revert');
        r = await movedOff('.', c.h);
      }
      asGw(`rm -f ${DATA}/projects/${PB}/web-cpc-${RUN}.txt`);
      return pass(!listed.some((x) => x.startsWith('/') || x.includes(PB)) && c.h && parentOf('.', c.h) === base && files === `projects/${PA}/web-cpc-${RUN}.txt`
        && metaOf('.', c.h) === `admin|web combined panel ${RUN}` && left === `?? projects/${PB}/web-cpc-${RUN}.txt` && c.drawn
        && r.h && parentOf('.', r.h) === c.h && filesOf('.', r.h) === files && /^admin\|Revert/.test(metaOf('.', r.h)) && !onDisk(`projects/${PA}/web-cpc-${RUN}.txt`) && r.drawn,
      `listed ${JSON.stringify(listed)}; commit ${c.h} files=${files} meta=${c.h && metaOf('.', c.h)} left=${JSON.stringify(left)}; revert ${r.h} ${r.h && metaOf('.', r.h)} ${await toastText()}`);
    });

    await check('Git command (Combined) › the commit panel shows the project\'s paths under projects/<name>/, and the commit holds exactly those', async () => {
      await waitSettled();
      const base = head();
      const F = `web-eqc-${RUN}.txt`;
      asGw(`echo c > ${DATA}/projects/${PA}/${F}`);
      await graph(PA, base);
      await panelRow(F).waitFor({ timeout: 30000 });
      await panelRow(F).locator('input[type="checkbox"]').check();
      await panel().getByLabel('Commit message').fill(`eq combined ${RUN}`);
      const shown = await shownIn(panel());
      const want = `git add -A -- projects/${PA}/${F}\ngit commit --only -m 'eq combined ${RUN}' -- projects/${PA}/${F}`;
      await button('Commit 1', panel()).click();
      const c = await movedOff('.', base);
      const files = c.h ? filesOf('.', c.h) : '';
      const last = await lastShows(want);
      return pass(shown === want && files === `projects/${PA}/${F}` && last,
        `shown "${shown}" want "${want}" commit ${c.h} files=${files} last=${!!last} ${await toastText()}`);
    });

    await check('Activity (Combined) › a project\'s chart counts only commits touching projects/<name>/, as git log -- that path does', async () => {
      await waitSettled();
      const ACT = `eq-actc-${RUN}`;
      backdated('.', ACT, 'HEAD', [[20, `projects/${PA}/web-act-${RUN}.txt`], [20, `projects/${PB}/web-act-${RUN}.txt`]]);
      try {
        await graph(PA, head());
        await side('local', ACT).waitFor({ timeout: 30000 });
        const page = await chartDays();
        const mine = gitDays('.', `projects/${PA}`);
        const all = gitDays('.');
        return pass(page.bars === 84 && JSON.stringify(page.days) === JSON.stringify(mine)
          && mine[20] >= 1 && all[20] > mine[20] && page.label === weeksLabel(total(mine)),
        `page ${JSON.stringify(page)} git -- projects/${PA} ${JSON.stringify(mine)} all ${JSON.stringify(all)}`);
      } finally {
        cgit('.', `branch -D ${ACT}`);
      }
    });

    await check('File flow (Combined) › a project\'s File flow, opened from the palette, lists only its own resources, project-relative', async () => {
      await waitSettled();
      const F = `web-ffc-${RUN}.txt`;
      asGw(`echo a > ${DATA}/projects/${PA}/${F} && echo b > ${DATA}/projects/${PB}/${F}`);
      try {
        await graph(PA, head());
        await paletteFind('file flow');
        await pg.keyboard.press('Enter');
        await flowRow(F).waitFor({ timeout: 30000 });
        const paths = await pg.locator('.gitcfg-flow-table tbody[data-path]').evaluateAll((els) => els.map((e) => e.dataset.path));
        const mine = await flowOf(F);
        return pass(/^v1 — — \| Commit · git commit$/.test(mine || '') && paths.filter((p) => p === F).length === 1
          && !paths.some((p) => p.startsWith('/') || p.startsWith('projects/')),
        `row "${mine}" paths ${JSON.stringify(paths)}`);
      } finally {
        asGw(`rm -f ${DATA}/projects/${PA}/${F} ${DATA}/projects/${PB}/${F}`);
        await button('Graph').click().catch(() => {});
      }
    });

    await check('History (Combined) › Reset… on a project says it moves the whole gateway; Hard with another project\'s uncommitted change is refused in the dialog', async () => {
      await waitSettled();
      const base = head();
      const f = `projects/${PB}/web-rsc-${RUN}.txt`;
      asGw(`echo 1 > ${DATA}/${f}`);
      cgit('.', `add ${f}`);
      cgit('.', `commit -q -m "web comb reset ${RUN}" --only ${f}`);
      const top = head();
      asGw(`echo dirty > ${DATA}/${f}`);
      let hard = '', alert = '', off = false, soft = '', softOn = false, kept = false;
      try {
        await graph(PA, top);
        hard = await resetDialogIn('.', base, 'Hard', /outside this project/);
        alert = await modal().locator('[role="alert"]').innerText().catch(() => '');
        off = await button('Reset', modal()).isDisabled();
        await advancedReset();
        await modal().getByRole('radio', { name: 'Soft', exact: true }).check();
        await until(async () => /commit\(s\) leave/.test(await modal().innerText()) && !(await modal().locator('[role="alert"]').count()), 20000, 300);
        soft = await modal().innerText();
        softOn = await button('Reset', modal()).isEnabled();
        await cancelModal();
        kept = head() === top && dexec(`cat ${DATA}/${f}`).trim() === 'dirty';
      } finally {
        // The dirty file would refuse the layout switches that follow.
        cgit('.', `checkout -q -- ${f}`);
      }
      return pass(/moves the whole\s+gateway/.test(hard) && /outside this project/.test(alert) && off && /moves the whole\s+gateway/.test(soft) && softOn && kept,
        `hard "${hard.replace(/\n/g, ' ').slice(0, 300)}" alert "${alert}" off=${off}; soft enabled=${softOn}; kept=${kept}`);
    });

    await check('History (Combined) › Stash… on a project takes only its files (another project\'s edit stays); from that project the entry\'s Apply, Pop and Drop… are off; Pop puts it back', async () => {
      await waitSettled();
      const at = head();
      const mine = `projects/${PA}/web-stc-${RUN}.txt`;
      const theirs = `projects/${PB}/web-stc-${RUN}.txt`;
      const stashRef = () => refAt('.', 'refs/stash');
      asGw(`echo a > ${DATA}/${mine} && echo b > ${DATA}/${theirs}`);
      let s = '', files = '', menuB = [], popped = false, left = '';
      try {
        await graph(PA, at);
        await panelRow(`web-stc-${RUN}.txt`).waitFor({ timeout: 30000 });
        await button('Stash…', pg.locator('.gitcfg-graph-search')).click();
        await modal().getByLabel('Message (optional)').fill(`web comb stash ${RUN}`);
        await confirm('Stash');
        s = await until(async () => stashRef(), 30000, 500);
        files = s ? cgit('.', 'stash show --include-untracked --name-only stash@{0}') : '';
        left = `${onDisk(mine)}|${dexec(`cat ${DATA}/${theirs}`).trim()}`;
        await graph(PB, at);
        const li = pg.locator('.gitcfg-side li[data-ref^="stash:"]').filter({ hasText: `web comb stash ${RUN}` }).first();
        await li.waitFor({ timeout: 30000 });
        await button('Actions', li).click();
        menuB = await pg.locator('ul.gitcfg-ctxmenu[aria-label="Stash actions"]').getByRole('menuitem')
          .evaluateAll((els) => els.map((e) => `${e.textContent}:${e.disabled}`));
        await pg.keyboard.press('Escape');
        await graph(PA, at);
        await button('Pop', pg.locator('.gitcfg-graph-search')).click();
        popped = await until(async () => stashRef() === '' && onDisk(mine), 30000, 500);
      } finally {
        asGw(`rm -f ${DATA}/${mine} ${DATA}/${theirs}`);
        if (stashRef()) cgit('.', 'stash drop -q');
      }
      return pass(s && files === `projects/${PA}/web-stc-${RUN}.txt` && left === 'false|b' && menuB.join(',') === 'Apply:true,Pop:true,Drop…:true' && popped && head() === at,
        `stash ${s} files "${files}" left ${left}; menu from ${PB} ${JSON.stringify(menuB)}; popped=${!!popped} ${await toastText()}`);
    });

    await check('History (Combined) › a project\'s toolbar says it acts on the gateway repository; Push pushes it as writer', async () => {
      await inSync();
      await holiday();
      const local = head();
      await graph(PA, local);
      const said = await toolbar().getByText(/is in the gateway repository/).innerText().catch(() => '');
      const n = logLines().length;
      await toolbar().getByRole('button', { name: /^Push/ }).click();
      await confirm('Push');
      const pushed = await until(async () => bareRev('dev', 'gateway', 'refs/heads/main') === local, 30000);
      const lines = newLog(n);
      return pass(said.includes(PA) && pushed && lines.some((l) => /-dev writer POST .*gateway.*git-receive-pack 200/.test(l)),
        `said "${said}"; remote main=${bareRev('dev', 'gateway', 'refs/heads/main')} want ${local} ${await toastText()}`);
    });

    await check('History (Combined) › Conflicts › toolbar Pull on a project refused into the Conflicts state with the file; Resolve conflicts… lists the project\'s resource project-relative; Take ours and Finish merge commit the gateway repository as the signed-in user', async () => {
      await inSync();
      const PC = `projects/${PA}/${CODE}`;
      const code0 = cgit('.', `show HEAD:${PC}`) + '\n';
      const tip = remoteFiles('dev', 'gateway', { [PC]: code0 + `# theirs ${RUN}\n` }, `web comb theirs ${RUN}`);
      const ours = commitFiles('.', { [PC]: code0 + `# ours ${RUN}\n` }, `web comb ours ${RUN}`);
      await api('POST', '/config-fetch', {});
      await graph(PA, ours);
      const wantPull = await pullText();
      const { said, listed } = await pullToResolve(toolbar().getByRole('button', { name: /^Pull/ }));
      const cmds = { pull: !!(await lastShows(wantPull)) };
      // The gateway repository's own paths, under projects/<name>/, as git lists them.
      const ours2 = takeText(unmergedIn('.', `projects/${PA}/ignition/script-python/util`), 'ours');
      const rows = await conflicts().locator('li[data-path]').evaluateAll((els) => els.map((e) => e.dataset.path).join(','));
      const took = await takeSide('ignition/script-python/util', 'Take ours');
      cmds.ours = !!(await lastShows(ours2));
      await button('Finish merge', conflicts()).click();
      const { h: m } = await movedOff('.', ours);
      cmds.finish = !!(await lastShows('git commit --no-edit'));
      const done = m ? { parents: parentsOf('.', m).join(',') === `${ours},${tip}`, meta: metaOf('.', m),
        code: dexec(`cat ${DATA}/${PC}`).split('\n').includes(`# ours ${RUN}`) && !dexec(`cat ${DATA}/${PC}`).split('\n').includes(`# theirs ${RUN}`) } : {};
      await inSync();
      return pass(said && said.includes(PC) && listed && rows === 'ignition/script-python/util' && took && m && done.parents && done.meta === 'admin|Merge origin/main' && done.code
        && cmds.pull && cmds.ours && cmds.finish && ours2.includes(`projects/${PA}/`),
        `said "${(said || '').replace(/\n/g, ' ')}" listed=${listed} rows ${rows} took=${took} merge ${m} ${JSON.stringify(done)}; last action ${JSON.stringify(cmds)} want "${wantPull}", "${ours2}", "git commit --no-edit" ${await toastText()}`);
    });

    await check('Practice (Combined) › Git_Practice stays its own repository: the gateway repository leaves it out, its panel commits project paths into its own history, and Push… needs no credential', async () => {
      const out = {};
      out.survived = head(PR) === practice.beforeCombined && !onDisk('var/git-archive/Git_Practice');
      out.ignored = cgit('.', 'ls-files -- projects/Git_Practice') === '';
      asGw(`sed -i 's/Pump 1: running/Pump 1: stopped/' ${DATA}/${MAINV}`);
      await graph('Git_Practice');
      const base = head(PR);
      await showPanel();
      await panel().getByLabel('Tick all').check();
      await panel().getByLabel('Commit message').fill(`practice comb ${RUN}`);
      out.shown = await shownIn(panel());
      // What git has changed in the resource: the edit, and whatever Ignition rewrote beside it.
      // (Names only: the output comes back trimmed, which would cut a porcelain line's status column.)
      out.want = cgit(PR, 'diff --name-only HEAD -- com.inductiveautomation.perspective/views/Main').split('\n')
        .filter(Boolean).sort().join(',');
      await panel().getByRole('button', { name: /^Commit \d/ }).click();
      const { h: c } = await movedOff(PR, base);
      out.files = c ? filesOf(PR, c) : '';
      out.gatewayClean = cgit('.', 'log --format=%H -- projects/Git_Practice') === ''
        && cgit('.', 'status --porcelain -- projects/Git_Practice') === '';
      await button('Push…', toolbar()).click();
      await confirm('Push');
      out.pushed = !!(await until(async () => cgit(PO, 'rev-parse main') === c, 30000, 1000));
      practice.afterCombined = c;
      return pass(out.survived && out.ignored && !/projects\//.test(out.shown) && /views\/Main/.test(out.shown)
        && out.files === out.want && out.want.split(',').includes('com.inductiveautomation.perspective/views/Main/view.json') && out.gatewayClean && out.pushed,
      `${JSON.stringify(out)} ${await toastText()}`);
    });

    await check('Practice (Combined) › Create, on a gateway whose Combined ignore block predates the practice project, adds its rule first, so the gateway repository never takes it', async () => {
      const RULE = /^\/projects\/Git_Practice$/m;
      // A gateway switched to Combined before the practice project existed: no rule, and no project.
      asGw(`rm -rf ${DATA}/${PR} ${DATA}/git-practice`);
      inGw(`set -e
cd ${DATA}
sed -i '\\#^/projects/Git_Practice$#d' .gitignore
git -c safe.directory='*' -c user.name=t -c user.email=t@example.com commit -q -m "old block ${RUN}" -- .gitignore`);
      const removed = !RULE.test(dexec(`cat ${DATA}/.gitignore`));
      await plat('POST', '/scan/projects');
      await open('Help');
      await button('Create the practice project').click();
      await practiceStep('edit').waitFor({ timeout: 60000 });
      const rule = RULE.test(dexec(`cat ${DATA}/.gitignore`));
      const subject = cgit('.', 'log -1 --format=%s -- .gitignore');
      // Past an auto-commit sweep of the gateway repository.
      await sleep(20000);
      const out = cgit('.', 'ls-files -- projects/Git_Practice') === '' && cgit('.', 'status --porcelain -- projects/Git_Practice') === ''
        && cgit('.', 'log --format=%H -- projects/Git_Practice') === '';
      const built = cgit(PR, "log -1 --format='%an|%s'") === 'Ada|Name the station North';
      practice.afterCombined = head(PR);
      return pass(removed && rule && subject === 'Keep the practice project out of the gateway repository' && out && built,
        `removed=${removed} rule=${rule} subject "${subject}" out=${out} built=${built} ${await toastText()}`);
    });

    await check('Configure versioning › Layout › Switch to Separate… with earlier history restored', async () => {
      await inSync();
      await open();
      await button('Configure versioning').click();
      const d = drawer();
      await d.getByRole('tab', { name: 'Layout' }).click();
      await button('Switch to Separate…', d).click();
      await confirm('Switch');
      const got = await until(async () => (await status()).layout === 'separate', 60000);
      const kept = got && rsh(`docker exec -u 2003 ${E.CONTAINER} git -c safe.directory='*' -C ${DATA}/projects/${PA} cat-file -e ${preA} && echo y || echo n`, { allowFail: true });
      return pass(got && kept === 'y', `layout=${(await status()).layout} earlier ${preA} kept=${kept} ${await toastText()}`);
    });

    await check('Practice › the switch back to Separate leaves Git_Practice\'s own repository and history as they were', async () => {
      const at = head(PR);
      const archived = dexec(`ls -d ${DATA}/var/git-archive/Git_Practice* 2>/dev/null | wc -l`);
      return pass(at === practice.afterCombined && archived === '0' && branchOf(PR) === 'main', `HEAD ${at} want ${practice.afterCombined} archived ${archived}`);
    });

    const layoutTab = async () => {
      await open();
      await button('Configure versioning').click();
      const d = drawer();
      await d.getByRole('tab', { name: 'Layout' }).click();
      return d;
    };
    const toCombined = async () => {
      await inSync();
      await api('POST', '/layout', { layout: 'combined', restoreHistory: true });
      return until(async () => (await status()).layout === 'combined', 60000);
    };
    const ARCHIVE_BOX = 'Archive leftover .git folders in project folders (to var/git-archive)';
    const RESTORE_BOX = 'Restore each project\'s earlier history, where one was kept';
    const leftovers = () => dexec(`ls -d ${DATA}/var/git-archive/${PB}-leftover-* 2>/dev/null | wc -l`);

    await check('Configure versioning › Layout › Switch to Combined… › Cancel keeps the layout', async () => {
      await inSync();
      const before = head();
      const d = await layoutTab();
      await shot('versioning-layout.png');
      await button('Switch to Combined…', d).click();
      await cancelModal();
      return pass((await status()).layout === 'separate' && head() === before && !tracked(`projects/${PA}/project.json`),
        `layout=${(await status()).layout} head ${before}→${head()}`);
    });

    await check('Configure versioning › Layout › Archive leftovers unticked: a project\'s own .git refuses the switch and stays', async () => {
      const comb = await toCombined();
      // A project folder with its own .git again, marked so it can be found wherever it ends up.
      cgit(`projects/${PB}`, 'init -q');
      dexec(`echo ${RUN} > ${DATA}/projects/${PB}/.git/web-leftover`);
      const n = leftovers();
      const d = await layoutTab();
      const unticked = !(await d.getByLabel(ARCHIVE_BOX).isChecked());
      await button('Switch to Separate…', d).click();
      await confirm('Switch');
      const refused = await pg.getByText(/already has its own \.git folder/).first().waitFor({ timeout: 30000 }).then(() => true, () => false);
      const layout = (await status()).layout;
      return pass(comb && unticked && refused && layout === 'combined' && onDisk(`projects/${PB}/.git/web-leftover`) && leftovers() === n,
        `combined=${comb} unticked=${unticked} refused=${refused} layout=${layout} archived ${n}→${leftovers()} ${await toastText()}`);
    });

    await check('Configure versioning › Layout › Archive leftovers ticked moves a project\'s own .git to var/git-archive', async () => {
      if ((await status()).layout !== 'combined') await toCombined();
      if (!onDisk(`projects/${PB}/.git/web-leftover`)) {
        cgit(`projects/${PB}`, 'init -q');
        dexec(`echo ${RUN} > ${DATA}/projects/${PB}/.git/web-leftover`);
      }
      const d = await layoutTab();
      await d.getByLabel(ARCHIVE_BOX).check();
      await button('Switch to Separate…', d).click();
      await confirm('Switch');
      const got = await until(async () => (await status()).layout === 'separate', 60000);
      const moved = dexec(`cat ${DATA}/var/git-archive/${PB}-leftover-*/web-leftover 2>/dev/null || true`);
      return pass(got && moved.split('\n').includes(RUN) && !onDisk(`projects/${PB}/.git/web-leftover`) && onDisk(`projects/${PB}/.git/HEAD`),
        `layout=${(await status()).layout} archived marker=${JSON.stringify(moved)} ${await toastText()}`);
    });

    await check('Configure versioning › Layout › Restore history unticked gives each project a new repository', async () => {
      const comb = await toCombined();
      // The project's own history from before Combined: the newest archived copy holds it.
      const kept = rsh(`docker exec -u 2003 ${E.CONTAINER} sh -c 'g=$(ls -td ${DATA}/var/git-archive/${PA}-*.git | head -1); git -c safe.directory="*" --git-dir=$g rev-parse HEAD'`);
      const d = await layoutTab();
      await d.getByLabel(RESTORE_BOX).uncheck();
      await button('Switch to Separate…', d).click();
      await confirm('Switch');
      const got = await until(async () => (await status()).layout === 'separate', 60000);
      const rel = `projects/${PA}`;
      const count = got ? cgit(rel, 'rev-list --count HEAD') : '';
      const subject = got ? cgit(rel, 'log -1 --format=%s') : '';
      const has = rsh(`docker exec -u 2003 ${E.CONTAINER} git -c safe.directory='*' -C ${DATA}/${rel} cat-file -e ${kept} && echo y || echo n`, { allowFail: true });
      return pass(comb && got && count === '1' && /^Initial commit/.test(subject) && has === 'n',
        `combined=${comb} layout=${(await status()).layout} commits=${count} "${subject}" has earlier ${kept}=${has} ${await toastText()}`);
    });

    await check('Configure versioning › Delete › Cancel keeps versioning', async () => {
      await open();
      await button('Configure versioning').click();
      await drawer().getByRole('tab', { name: 'Delete' }).click();
      await button('Delete versioning', drawer()).click();
      await button('Cancel', modal()).click();
      await sleep(4000);
      return pass((await status()).initialized && onDisk('.git'), 'versioning was deleted');
    });

    await check('Configure versioning › Delete versioning keeps the saved remote', async () => {
      await inSync();
      await open();
      await button('Configure versioning').click();
      await drawer().getByRole('tab', { name: 'Delete' }).click();
      await button('Delete versioning', drawer()).click();
      await confirm('Delete versioning');
      const gone = await until(async () => !(await status()).initialized, 30000);
      return pass(gone && !onDisk('.git') && (await remote()).configured, `initialized=${!gone} .git=${onDisk('.git')} remote=${(await remote()).configured}`);
    });

    await check('Remote › Remove remote… on the blank page (remote kept by Delete versioning)', async () => {
      if ((await status()).initialized) await api('POST', '/deinit', { removeRemote: false });
      if (!(await remote()).configured) {
        await api('POST', '/remote', { uri: `${SRV.dev}/gateway.git`, branch: 'main', mode: 'inline', username: 'writer', password: E.W_PW });
      }
      const had = (await remote()).configured;
      await open('Settings › Remote');
      await button('Remove remote…').click();
      await confirm('Remove');
      const gone = await until(async () => !(await remote()).configured, 20000);
      // With no repository there is no origin to drop; removing it must not write a .git.
      const noRepo = !onDisk('.git') && !(await status()).initialized;
      return pass(had && gone && noRepo, `before=${had} after=${(await remote()).configured} .git=${onDisk('.git')} ${await toastText()}`);
    });

    await check('Update from remote (blank page) re-attaches to the remote', async () => {
      if ((await status()).initialized) await api('POST', '/deinit', { removeRemote: false });
      // Not ensureRemote: it initialises, and the blank page is what this needs.
      if (!(await remote()).configured) {
        await api('POST', '/remote', { uri: `${SRV.dev}/gateway.git`, branch: 'main', mode: 'inline', username: 'writer', password: E.W_PW });
      }
      const tip = bareRev('dev', 'gateway', 'main');
      await open('Changes');
      await button('Update from remote').click();
      const got = await until(async () => (await status()).initialized && head() === tip, 60000);
      return pass(got, `initialized=${(await status()).initialized} head=${onDisk('.git') ? head() : '-'} want ${tip} ${await toastText()}`);
    });

    await check('Configure versioning › Delete versioning with Also remove the saved remote', async () => {
      await ensureInit();
      await open();
      await button('Configure versioning').click();
      const d = drawer();
      await d.getByRole('tab', { name: 'Delete' }).click();
      await d.getByLabel(/Also remove the saved remote/).check();
      await button('Delete versioning', d).click();
      await confirm('Delete versioning');
      const gone = await until(async () => !(await status()).initialized && !(await remote()).configured, 30000);
      return pass(gone && !onDisk('.git'), `initialized=${(await status()).initialized} remote=${(await remote()).configured}`);
    });
  }

  return async function web() {
    try {
      await separate();
      await combined();
    } finally {
      if (pg && !pg.isClosed()) await pg.close().catch(() => {});
    }
  };
};

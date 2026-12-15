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
  const { E, GW, SRV, BR, D, DATA, CODE, VIEW, api, plat, ok, check, pass, until, sleep, rsh, cgit, dexec,
    remoteCommit, bareRev, logLines, events, project, topCommit, q, commitFiles, remoteFiles, viewText, parentsOf } = h;
  const PORT = +E.GIT_PORT;
  const WRITER = `${BR} — writer`;
  let pg;
  const id = {};
  // Copies of the fixtures under this run's own names, so the phase runs again on a used gateway.
  const RUN = Date.now().toString(36).slice(-5);
  const PA = `WebA_${RUN}`;
  const PB = `WebB_${RUN}`;
  const PADD = `WebAdd_${RUN}`;

  // ── page helpers ─────────────────────────────────────────────────────────────────────────────
  async function open(tabName) {
    if (!pg || pg.isClosed()) {
      pg = await h.ctx().newPage();
      await pg.setViewportSize({ width: 1440, height: 900 });
      if (E.WEB_BUNDLE) {
        await pg.route('**/res/git-config/gitConfig.js', (r) =>
          r.fulfill({ path: E.WEB_BUNDLE, contentType: 'application/javascript' }));
      }
    }
    await pg.goto(GW + '/app/config-versioning', { waitUntil: 'domcontentloaded', timeout: 60000 });
    await pg.getByText(/^Git Integration \d/).first().waitFor({ timeout: 60000 });
    if (tabName) await tab(tabName);
    return pg;
  }
  const tab = async (name) => {
    await pg.getByRole('tab', { name, exact: true }).first().click();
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
  // The Graph tab on one repository (the picker's label: 'Gateway configuration' or a project's
  // name), once the commit at tip is drawn.
  async function graph(repoName, tip) {
    await open('Graph');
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
    if (checkout) await m.getByLabel('Check out after creating').check();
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
      const panes = ['gitcfg-side', 'gitcfg-graph-pane', 'gitcfg-commit-detail', 'gitcfg-conflict-pane', 'gitcfg-conflict-text'];
      const stray = [...root.querySelectorAll('*')].filter((el) => scrolling(el)
        && !panes.some((c) => el.classList.contains(c))).map((el) => el.tagName + '.' + el.className);
      return { page, stray };
    });
    await pg.setViewportSize({ width: 1440, height: 900 });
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
  // Pull on the toolbar, refused on the page with the files; then Pull and resolve conflicts…,
  // confirmed, until the Conflicts panel lists them.
  async function pullToResolve(pullButton) {
    await pullButton.click();
    const said = await until(async () => {
      const t = await pg.locator('.gitcfg-refusal[role="alert"]').innerText().catch(() => '');
      return /Not pulled: the merge conflicts/.test(t) ? t : null;
    }, 30000, 500);
    if (!said) return { said: null, listed: false };
    await button('Pull and resolve conflicts…').click();
    await confirm('Pull and resolve');
    const listed = await conflicts().waitFor({ timeout: 30000 }).then(() => true, () => false);
    return { said, listed };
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
  // HEAD once it has moved off from, and the graph has drawn it.
  async function movedOff(rel, from) {
    const h = await until(async () => { const x = head(rel); return x !== from ? x : null; }, 30000, 500);
    const drawn = h ? await until(async () => (await commitRow(h).count()) > 0, 20000, 500) : false;
    return { h, drawn: !!drawn };
  }
  // ── state helpers (routes and git, for set-up and for reading outcomes) ───────────────────────
  const status = async () => (await api('GET', '/status')).json;
  const remote = async () => (await api('GET', '/remote')).json;
  const creds = async () => (await api('GET', '/credentials')).json.credentials || [];
  const head = (rel = '.') => cgit(rel, 'rev-parse HEAD');
  const branchOf = (rel = '.') => cgit(rel, 'rev-parse --abbrev-ref HEAD');
  // The Reset dialog for a commit of the repository at rel, at a mode, once its preview for that mode is drawn.
  async function resetDialogIn(rel, sha, mode, wait = /commit\(s\) leave/) {
    await rowMenu(sha, `Reset ${branchOf(rel)} to here…`);
    await modal().waitFor({ timeout: 10000 });
    if (mode) await modal().getByRole('radio', { name: mode, exact: true }).check();
    await until(async () => wait.test(await modal().innerText().catch(() => '')), 20000, 300);
    return modal().innerText();
  }
  const onDisk = (rel) => dexec(`test -e ${DATA}/${rel} && echo yes || echo no`) === 'yes';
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
      await api('POST', '/config-match-remote', { confirm: true, head: p.json.head });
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
    rsh(`cd ${D} && for r in dev prod; do rm -rf $r/gateway.git && git init -q --bare -b main $r/gateway.git && git -C $r/gateway.git config http.receivepack true; done && chmod -R a+rwX dev prod`);
    // From the fixtures rig-servers.sh unpacked beside the git servers.
    rsh(`docker cp ${D}/work/Example_A ${E.CONTAINER}:${DATA}/projects/${PA} && docker cp ${D}/work/Example_B ${E.CONTAINER}:${DATA}/projects/${PB}
docker exec -u 0 ${E.CONTAINER} chown -R 2003:2003 ${DATA}/projects/${PA} ${DATA}/projects/${PB}`);
    await plat('POST', '/scan/projects');
    if (!(await until(async () => (await project(PA)) && (await project(PB)), 60000, 2000))) throw new Error(`${PA}/${PB} not picked up`);

    await check('Initialize versioning (blank page)', async () => {
      await open('Gateway history');
      await button('Initialize versioning').click();
      const s = await until(async () => { const j = await status(); return j.initialized ? j : null; }, 60000);
      const count = s ? +cgit('.', 'rev-list --count HEAD') : 0;
      return pass(s && count >= 1 && tracked('config/'), `initialized=${!!s} commits=${count} ${await toastText()}`);
    });

    await check('Graph › Set the gateway remote opens Configure versioning', async () => {
      await open('Graph');
      await button('Set the gateway remote').click();
      const d = drawer();
      await d.getByText('Configure versioning').first().waitFor({ timeout: 10000 });
      return pass(await d.getByText('No remote yet.').first().isVisible(), 'drawer opened without the no-remote hint');
    });

    await check('Configure versioning › Open the Remote tab', async () => {
      await open('Gateway history');
      await button('Configure versioning').click();
      await button('Open the Remote tab', drawer()).click();
      await pg.locator('#cfg-uri-input').waitFor({ timeout: 15000 });
      return pass(await tabSelected('Remote'), 'Remote tab not selected');
    });

    await check('Credentials › Add credential (HTTPS, typed token)', async () => {
      // Only a credential this click made counts: one may already exist (a saved remote keeps its own).
      const before = new Set((await creds()).map((x) => x.id));
      await open('Credentials');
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
      await open('Credentials');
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
      await open('Credentials');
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
      await open('Credentials');
      await button('Edit', row('web-ssh')).click();
      await drawer().getByLabel('Key name', { exact: true }).fill('web-ssh-renamed');
      await drawerSave();
      const c = await until(async () => (await creds()).find((x) => x.type === 'SSH' && x.name === 'web-ssh-renamed'), 20000);
      const after = (await creds()).filter((x) => x.type === 'SSH').length;
      return pass(c && c.id === id.ssh && after === before, `id ${c && c.id} vs ${id.ssh}, SSH count ${before}→${after}`);
    });

    await check('Credentials › Edit › Cancel keeps the name', async () => {
      await open('Credentials');
      await button('Edit', row('web-ssh-renamed')).click();
      await drawer().getByLabel('Key name', { exact: true }).fill('web-ssh-cancelled');
      await cancelDrawer();
      const names = (await creds()).filter((x) => x.type === 'SSH').map((x) => x.name);
      return pass(names.includes('web-ssh-renamed') && !names.includes('web-ssh-cancelled'), `SSH keys ${names.join(',')}`);
    });

    await check('Credentials › Add credential › Cancel stores nothing', async () => {
      const before = (await creds()).length;
      await open('Credentials');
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
      await open('Credentials');
      await button('Remove', row('web-ssh')).click();
      await cancelModal();
      return pass((await creds()).some((x) => x.type === 'SSH' && x.id === id.ssh), `gone: ${JSON.stringify((await creds()).map((x) => x.label))}`);
    });

    await check('Credentials › Remove (confirmed)', async () => {
      await open('Credentials');
      await button('Remove', row('web-ssh')).click();
      await confirm('Remove');
      const gone = await until(async () => !(await creds()).some((x) => x.type === 'SSH' && /^web-ssh/.test(x.name || '')), 20000);
      return pass(gone, `still there: ${JSON.stringify((await creds()).map((x) => x.label))}`);
    });

    await check('Remote › Save Changes stores the URI, branch, username and token', async () => {
      await open('Remote');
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
      return pass(r && r.branch === 'main' && r.username === 'writer' && lines.some((l) => / writer .*upload-pack.* 200$/.test(l)),
        `remote=${JSON.stringify(r || {}).slice(0, 200)} log=${lines.join(' | ').slice(0, 200)} ${await toastText()}`);
    });
    await ensureRemote();

    await check('Remote › Test connection reaches the server with the token', async () => {
      await open('Remote');
      await pg.locator('#cfg-uri-input').waitFor();
      await until(async () => (await pg.locator('#cfg-uri-input').inputValue()) !== '', 15000, 500);
      const n = logLines().length;
      await button('Test connection').click();
      const okText = await pg.getByText(/^Connection OK/).first().waitFor({ timeout: 30000 }).then(() => true, () => false);
      const lines = newLog(n);
      return pass(okText && lines.some((l) => /-dev writer .* 200$/.test(l)), `ok=${okText} log=${lines.join(' | ').slice(0, 200)}`);
    });

    await check('Remote › Save Changes with a Referenced secret authenticates with the provider\'s secret', async () => {
      await open('Remote');
      await until(async () => (await pg.locator('#cfg-uri-input').inputValue()) !== '', 15000, 500);
      await pg.getByLabel('Referenced', { exact: true }).check();
      await pg.locator('#cfg-provider-input').fill('web-files');
      await pg.getByRole('option', { name: 'web-files', exact: true }).first().click({ timeout: 15000 }).catch(async (e) => {
        // What the form showed instead, so a failure names its cause.
        const referenced = await pg.getByLabel('Referenced', { exact: true }).isChecked().catch(() => 'gone');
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
        await open('Remote');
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
      await button('Save Changes').click();
      const on = await until(async () => { const j = await remote(); return j.username === 'writer' ? j : null; }, 20000);
      const asWriter = (await fetchLog()).some((l) => /-dev writer .*upload-pack.* 200$/.test(l));
      await api('POST', '/remote', { uri: `${SRV.dev}/gateway.git`, branch: 'main', mode: 'inline', username: 'writer', password: E.W_PW });
      return pass(off && asGit && on && asWriter, `unticked: username=${off ? off.username : (await remote()).username} sentAsGit=${asGit}; ticked: ${!!on} sentAsWriter=${asWriter} ${await toastText()}`);
    });

    await check('Remote › Create token on GitHub opens the host\'s token page', async () => {
      await open('Remote');
      await until(async () => (await pg.locator('#cfg-uri-input').inputValue()) !== '', 15000, 500);
      const [pop] = await Promise.all([pg.waitForEvent('popup', { timeout: 15000 }), button('Create token on GitHub').click()]);
      const url = pop.url();
      await pop.close();
      return pass(url.startsWith(`https://${BR}:${PORT}/settings/personal-access-tokens/new?`) && /contents=write/.test(url), url);
    });

    await check('Header › Remote sync › Push sends the branch as writer', async () => {
      await inSync();
      await holiday();
      await open();
      const local = head();
      const n = logLines().length;
      await pg.getByRole('button', { name: /^Remote sync/ }).click();
      await confirm('Push');
      const pushed = await until(async () => bareRev('dev', 'gateway', 'main') === local, 30000);
      const lines = newLog(n);
      return pass(pushed && lines.some((l) => /-dev writer POST .*git-receive-pack 200/.test(l)), `remote=${bareRev('dev', 'gateway', 'main')} local=${local} ${await toastText()}`);
    });

    await check('Header › Remote sync › Cancel pushes nothing', async () => {
      await holiday();
      await open();
      const before = bareRev('dev', 'gateway', 'main');
      await pg.getByRole('button', { name: /^Remote sync/ }).click();
      await button('Cancel', modal()).click();
      await sleep(5000);
      return pass(bareRev('dev', 'gateway', 'main') === before && head() !== before, 'the remote moved');
    });

    let fetched;
    await check('Header › Fetch updates origin and changes no files', async () => {
      await inSync();
      fetched = remoteCommit('dev', 'gateway', 'mkdir -p config && echo fetch > config/zz-web-fetch.txt && git add -A && git commit -qm "web fetch"');
      await open();
      await button('Fetch').click();
      const got = await until(async () => cgit('.', 'rev-parse refs/remotes/origin/main') === fetched, 30000);
      return pass(got && !onDisk('config/zz-web-fetch.txt'), `origin/main=${cgit('.', 'rev-parse refs/remotes/origin/main')} want ${fetched}`);
    });

    await check('Header › Pull merges the remote branch in', async () => {
      if (!fetched) throw new Error('no fetched commit');
      await open();
      await pg.getByRole('button', { name: /^Pull/ }).click();
      const got = await until(async () => onDisk('config/zz-web-fetch.txt'), 30000);
      const anc = rsh(`docker exec -u 2003 ${E.CONTAINER} git -c safe.directory='*' -C ${DATA} merge-base --is-ancestor ${fetched} HEAD && echo y || echo n`);
      return pass(got && anc === 'y', `file=${got} ancestor=${anc} ${await toastText()}`);
    });

    await check('Header › Delete merged branches tick is saved both ways', async () => {
      await open();
      // The box follows the saved record, so it changes only once the gateway has it.
      const box = pg.getByLabel('Delete merged branches');
      const was = await box.isChecked();
      await box.click();
      const off = await until(async () => (await remote()).pruneMergedOnFetch === false && !(await box.isChecked()), 15000);
      await box.click();
      const on = await until(async () => (await remote()).pruneMergedOnFetch === true && (await box.isChecked()), 15000);
      return pass(was && off && on, `was=${was} off=${off} on=${on}`);
    });

    await check('Header › Match remote… discards local commits after the preview', async () => {
      await inSync();
      await holiday(); // a local commit the remote does not have
      const tip = remoteCommit('dev', 'gateway', 'echo match > config/zz-web-match.txt && git add -A && git commit -qm "web match"');
      await api('POST', '/config-fetch', {});
      await open();
      await button('Match remote…').click();
      await modal().getByText(/are discarded/).first().waitFor({ timeout: 15000 });
      await confirm('Match remote');
      const got = await until(async () => head() === tip, 30000);
      return pass(got && onDisk('config/zz-web-match.txt'), `head=${head()} want ${tip} ${await toastText()}`);
    });

    await check('Graph › toolbar Match remote… (gateway repository) discards local commits after the preview', async () => {
      await inSync();
      await holiday();
      const tip = remoteCommit('dev', 'gateway', `echo match > config/zz-web-tbmatch-${RUN}.txt && git add -A && git commit -qm "web toolbar match"`);
      await api('POST', '/config-fetch', {});
      await graph(undefined, head());
      await button('Match remote…', toolbar()).click();
      await modal().getByText(/are discarded/).first().waitFor({ timeout: 15000 });
      await confirm('Match remote');
      const got = await until(async () => head() === tip, 30000);
      return pass(got && onDisk(`config/zz-web-tbmatch-${RUN}.txt`), `head=${head()} want ${tip} ${await toastText()}`);
    });

    await check('Header › Abort merge… puts the files back', async () => {
      await inSync();
      remoteCommit('dev', 'gateway', 'echo remote > config/zz-web-conflict.txt && git add -A && git commit -qm "web conflict remote"');
      dexec(`echo local > ${DATA}/config/zz-web-conflict.txt`);
      rsh(`docker exec -u 2003 ${E.CONTAINER} sh -c "cd ${DATA} && git -c safe.directory='*' -c user.name=regtest -c user.email=r@example.com add config/zz-web-conflict.txt && git -c safe.directory='*' -c user.name=regtest -c user.email=r@example.com commit -qm 'web conflict local'"`, { allowFail: true });
      await api('POST', '/config-fetch', {});
      rsh(`docker exec -u 2003 ${E.CONTAINER} git -c safe.directory='*' -c user.name=regtest -c user.email=r@example.com -C ${DATA} merge origin/main`, { allowFail: true });
      const mid = (await status()).midOperation;
      await open();
      await button('Abort merge…').click();
      await confirm('Abort merge');
      const done = await until(async () => !(await status()).midOperation, 30000);
      const content = dexec(`cat ${DATA}/config/zz-web-conflict.txt`);
      return pass(mid && done && content === 'local', `mid=${mid} after=${!done} content=${content}`);
    });

    await check('Header › Match remote… › Cancel keeps the local commits', async () => {
      await inSync();
      await holiday();
      remoteCommit('dev', 'gateway', 'echo match > config/zz-web-match-cancel.txt && git add -A && git commit -qm "web match cancel"');
      await api('POST', '/config-fetch', {});
      const before = head();
      await open();
      await button('Match remote…').click();
      await modal().getByText(/are discarded/).first().waitFor({ timeout: 15000 });
      await cancelModal();
      return pass(head() === before && !onDisk('config/zz-web-match-cancel.txt'), `head ${before}→${head()} file=${onDisk('config/zz-web-match-cancel.txt')}`);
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
      await button('Abort merge…').click();
      await cancelModal();
      const still = (await status()).midOperation;
      const markers = dexec(`cat ${DATA}/config/zz-web-conflict2.txt`).includes('<<<<<<<');
      await api('POST', '/abort-merge', {});
      return pass(mid && still && markers, `mid=${mid} after Cancel=${still} markers=${markers}`);
    });

    await check('Header › Rename local master to main (offered when the automatic rename failed)', async () => {
      await inSync();
      await waitSettled();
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
        // Clicked anyway: a disabled option takes no pointer events, so force the click through.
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

    await check('History › expanding a commit lists its resources', async () => {
      const { name, commit } = await holiday();
      await open('Gateway history');
      await pg.locator(`[data-row-id="${commit.hash}"][data-column-id="ia-table-select-expand"] button`).click();
      const listed = await pg.locator('.gitcfg-files').getByRole('button', { name: new RegExp(name) }).first()
        .waitFor({ timeout: 15000 }).then(() => true, () => false);
      return pass(listed, `${name} not listed under ${commit.shortHash}`);
    });

    await check('History › a resource opens its diff', async () => {
      const { name, commit } = await holiday();
      const files = (await api('GET', '/commit-files?hash=' + commit.hash)).json.files || [];
      const f = files.find((x) => x.path.includes(name) && x.path.endsWith('config.json'));
      const want = (await api('GET', `/file-diff?hash=${commit.hash}&path=${q(f.path)}`)).json.new;
      await open('Gateway history');
      await pg.locator(`[data-row-id="${commit.hash}"][data-column-id="ia-table-select-expand"] button`).click();
      await pg.locator('.gitcfg-files').getByRole('button', { name: new RegExp(name) }).first().click();
      const shown = await diffSide(pg, 'new').catch(() => '');
      return pass(want && shown.trim() === want.trim() && /repeatAnnually/.test(shown), `shown ${shown.length} chars, want ${(want || '').length}`);
    });

    await check('History › Restore this version brings a deleted resource back', async () => {
      const { name, commit } = await holiday();
      // Another resource's commit in between: a delete straight after the add folds into it
      // (the auto-committer's fold window), and the commit to restore would be gone.
      await holiday();
      const del = await delHoliday(name);
      const gone = await until(async () => !onDisk(HOL(name)), 20000);
      await until(async () => (await topCommit()).hash !== commit.hash, 40000);
      await waitSettled();
      await open('Gateway history');
      await pg.locator(`[data-row-id="${commit.hash}"] [aria-label="show-more-button"]`).click();
      await menuItem('Restore this version').click();
      await confirm('Restore');
      const back = await until(async () => onDisk(HOL(name)), 30000);
      return pass(ok(del) && gone && back && branchOf() === 'main', `delete ${del.status} gone=${gone} back=${back} branch=${branchOf()} ${await toastText()}`);
    });

    await check('History › Restore › Cancel changes nothing', async () => {
      const { name, commit } = await holiday();
      // Another resource's commit in between: a delete straight after the add folds into it
      // (the auto-committer's fold window), and the commit to restore would be gone.
      await holiday();
      const del = await delHoliday(name);
      const gone = await until(async () => !onDisk(HOL(name)), 20000);
      await open('Gateway history');
      await pg.locator(`[data-row-id="${commit.hash}"] [aria-label="show-more-button"]`).click();
      await menuItem('Restore this version').click();
      await button('Cancel', modal()).click();
      await sleep(5000);
      return pass(ok(del) && gone && !onDisk(HOL(name)), `delete ${del.status} gone=${gone}; after Cancel on disk=${onDisk(HOL(name))}`);
    });

    await check('History › Load older commits shows the rest', async () => {
      rsh(`docker exec -u 2003 ${E.CONTAINER} sh -c "cd ${DATA} && for i in \\$(seq 205); do git -c safe.directory='*' -c user.name=regtest -c user.email=r@example.com commit -q --allow-empty -m \\"web filler \\$i\\"; done"`);
      const total = +cgit('.', 'rev-list --count HEAD');
      await open('Gateway history');
      const count = pg.locator('.gitcfg-row-count').first();
      await until(async () => /^200 /.test(await count.innerText()), 20000, 500);
      const first = await count.innerText();
      await button('Load older commits').click();
      const want = `${Math.min(total, 400)} commits`;
      const got = await until(async () => (await count.innerText()) === want, 20000, 500);
      return pass(first.startsWith('200 ') && got, `before "${first}" after "${await count.innerText()}" want "${want}"`);
    });

    await check('History › the search box filters the commits', async () => {
      await open('Gateway history');
      await pg.locator('#git-config-history-global-search').fill('web filler 117');
      const rows = pg.locator('#git-config-history [data-component="web-ui.data-grid.table-data-row"]');
      const one = await until(async () => (await rows.count()) === 1, 15000, 500);
      const text = one ? await rows.first().innerText() : '';
      return pass(one && /web filler 117/.test(text), `rows=${await rows.count()}`);
    });
    await inSync();

    // ── Graph tab (gateway repository) ──
    await check('Graph › double-click a branch only on the remote checks it out', async () => {
      remoteCommit('dev', 'gateway', 'git checkout -qb web-remote && echo r > config/zz-web-remote.txt && git add -A && git commit -qm "web remote branch"', 'git push -q origin web-remote');
      await api('POST', '/config-fetch', {});
      await graph();
      await dbl('remote', 'origin/web-remote');
      await confirm('Switch');
      const got = await until(async () => branchOf() === 'web-remote' && onDisk('config/zz-web-remote.txt'), 30000);
      return pass(got, `branch=${branchOf()} ${await toastText()}`);
    });

    await check('Graph › double-click a local branch checks it out (gateway repository)', async () => {
      if (branchOf() === 'main') await api('POST', '/branch-checkout', { repo: 'config', branch: 'web-remote' });
      await graph();
      await dbl('local', 'main');
      await confirm('Switch');
      const got = await until(async () => branchOf() === 'main', 30000);
      return pass(got, `branch=${branchOf()} ${await toastText()}`);
    });

    await check('Graph › a branch label in the graph switches to it', async () => {
      await graph();
      await pg.locator('button.gitcfg-ref', { hasText: /^web-remote$/ }).first().click();
      await confirm('Switch');
      const got = await until(async () => branchOf() === 'web-remote', 30000);
      await api('POST', '/branch-checkout', { repo: 'config', branch: 'main' });
      return pass(got, `branch=${branchOf()}`);
    });

    await check('Graph › Check out a branch with no history in common is refused and deletes nothing', async () => {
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
      rsh(`git -C ${D}/dev/gateway.git branch -qD web-orphan`);
      await api('POST', '/config-fetch', {});
      return pass(refused && before.users && before.local && after.users && after.local
        && after.head === before.head && after.branch === 'main', `before=${JSON.stringify(before)} after=${JSON.stringify(after)} ${await toastText()}`);
    });

    await check('Graph › Delete a merged branch', async () => {
      cgit('.', 'branch -f web-merged HEAD');
      await graph();
      await button('Delete', side('local', 'web-merged')).click();
      await confirm('Delete');
      const gone = await until(async () => cgit('.', 'branch --list web-merged') === '', 20000);
      return pass(gone, 'web-merged still there');
    });

    await check('Graph › Delete anyway removes an unmerged branch', async () => {
      const tree = cgit('.', 'rev-parse HEAD^{tree}');
      const c = cgit('.', `commit-tree ${tree} -p HEAD -m "web unmerged"`);
      cgit('.', `branch -f web-unmerged ${c}`);
      await graph();
      await button('Delete', side('local', 'web-unmerged')).click();
      await confirm('Delete');
      await modal().getByText('Delete web-unmerged anyway?').waitFor({ timeout: 15000 });
      const still = cgit('.', 'branch --list web-unmerged') !== '';
      await confirm('Delete anyway');
      const gone = await until(async () => cgit('.', 'branch --list web-unmerged') === '', 20000);
      return pass(still && gone, `kept after first ask=${still} gone=${gone}`);
    });

    await check('Graph › Check out › Cancel stays on the branch', async () => {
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

    await check('Graph › Delete › Cancel keeps the branch', async () => {
      cgit('.', 'branch -f web-keep HEAD');
      await graph();
      await button('Delete', side('local', 'web-keep')).click();
      await cancelModal();
      const kept = cgit('.', 'branch --list web-keep') !== '';
      if (kept) cgit('.', 'branch -D web-keep');
      return pass(kept, 'web-keep was deleted');
    });

    await check('Graph › Delete anyway? › Keep it keeps the unmerged branch', async () => {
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

    await check('Graph › Merge this branch in', async () => {
      await inSync();
      const tip = remoteCommit('dev', 'gateway', 'git checkout -qb web-feature && echo m > config/zz-web-merge.txt && git add -A && git commit -qm "web feature"', 'git push -q origin web-feature');
      await api('POST', '/config-fetch', {});
      await open('Graph');
      await choose(pg, 'Merge into main from', 'origin/web-feature');
      await button('Merge this branch in').click();
      const got = await until(async () => onDisk('config/zz-web-merge.txt'), 30000);
      const anc = rsh(`docker exec -u 2003 ${E.CONTAINER} git -c safe.directory='*' -C ${DATA} merge-base --is-ancestor ${tip} HEAD && echo y || echo n`);
      return pass(got && anc === 'y' && branchOf() === 'main', `file=${got} ancestor=${anc} ${await toastText()}`);
    });

    await check('Graph › toolbar Remote sync (gateway repository) pushes the branch and a new tag as writer', async () => {
      await inSync();
      await holiday();
      const local = head();
      cgit('.', `tag web-cfg-tag-${RUN}`);
      await graph(undefined, local);
      const n = logLines().length;
      await toolbar().getByRole('button', { name: /^Remote sync/ }).click();
      await confirm('Push');
      const pushed = await until(async () => bareRev('dev', 'gateway', 'refs/heads/main') === local
        && bareRev('dev', 'gateway', `refs/tags/web-cfg-tag-${RUN}`) === local, 30000);
      const lines = newLog(n);
      return pass(pushed && lines.some((l) => /-dev writer POST .*gateway.*git-receive-pack 200/.test(l)),
        `remote main=${bareRev('dev', 'gateway', 'refs/heads/main')} local=${local} tag=${bareRev('dev', 'gateway', `refs/tags/web-cfg-tag-${RUN}`)} ${await toastText()}`);
    });

    await check('Graph › toolbar Fetch (gateway repository) shows ↓1 and changes no files; Pull brings the commit in and draws it', async () => {
      await inSync();
      const tip = remoteCommit('dev', 'gateway', `echo t > config/zz-web-tb-${RUN}.txt && git add -A && git commit -qm "web toolbar ${RUN}"`);
      await graph(undefined, head());
      await button('Fetch', toolbar()).click();
      const shown = await until(async () => (await aheadBehind()) === '↑0 ↓1', 30000, 500);
      const fetched = cgit('.', 'rev-parse refs/remotes/origin/main') === tip && !onDisk(`config/zz-web-tb-${RUN}.txt`);
      await toolbar().getByRole('button', { name: /^Pull/ }).click();
      const pulled = await until(async () => onDisk(`config/zz-web-tb-${RUN}.txt`), 30000);
      const drawn = await commitRow(tip).first().waitFor({ timeout: 20000 }).then(() => true, () => false);
      const after = await until(async () => (await aheadBehind()) === '↑0 ↓0', 15000, 500);
      return pass(shown && fetched && pulled && drawn && after,
        `↑↓ after Fetch "${await aheadBehind()}" (${!!shown}); origin/main ${cgit('.', 'rev-parse refs/remotes/origin/main')} want ${tip}, file before pull=${!fetched}; pulled=${pulled} drawn=${drawn} ↑↓ after=${!!after} ${await toastText()}`);
    });

    await check('Graph › Conflicts (gateway repository) › toolbar Pull refused with the file; Pull and resolve conflicts…, Take theirs on a holiday and Finish merge commit as the signed-in user and the gateway loads the incoming holiday', async () => {
      await inSync();
      const { name } = await holiday();
      await api('POST', '/push', {});
      const HP = `${HOL(name)}/config.json`;
      const cfg0 = cgit('.', `show HEAD:${HP}`);
      const tip = remoteFiles('dev', 'gateway', { [HP]: cfg0.replace(/2026-12-24/, '2026-11-01') }, `web cfg theirs ${RUN}`);
      const ours = commitFiles('.', { [HP]: cfg0.replace(/2026-12-24/, '2026-11-02') }, `web cfg ours ${RUN}`);
      await api('POST', '/config-fetch', {});
      await graph(undefined, ours);
      const { said, listed } = await pullToResolve(toolbar().getByRole('button', { name: /^Pull/ }));
      const took = await takeSide(HOL(name), 'Take theirs');
      await button('Finish merge', conflicts()).click();
      const { h: m } = await movedOff('.', ours);
      const done = m ? { parents: parentsOf('.', m).join(',') === `${ours},${tip}`, meta: metaOf('.', m), disk: /2026-11-01/.test(dexec(`cat ${DATA}/${HP}`)) } : {};
      const loaded = await until(async () => /2026-11-01/.test(JSON.stringify((await plat('GET', `/resources/find/ignition/holiday/${name}`)).json)), 30000, 1000);
      await delHoliday(name);
      await inSync();
      return pass(said && said.includes(HP) && listed && took && m && done.parents && done.meta === 'admin|Merge origin/main' && done.disk && loaded,
        `said "${(said || '').replace(/\n/g, ' ')}" listed=${listed} took=${took} merge ${m} ${JSON.stringify(done)} loaded=${!!loaded} ${await toastText()}`);
    });

    await check('Graph › Open pull request opens the host\'s compare page', async () => {
      // A GitHub-shaped remote (owner/repo) on a host the policy names as GitHub.
      rsh(`ln -sfn . ${D}/dev/web`);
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
      await open('Graph');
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

    await check('Graph › Set up pull request status opens Credentials', async () => {
      await open('Graph');
      await pg.getByRole('button', { name: 'Set up pull request status' }).click();
      return pass(await until(async () => tabSelected('Credentials'), 5000, 300), 'Credentials tab not selected');
    });

    await check('Graph › ? shows the branch actions help', async () => {
      await open('Graph');
      await pg.getByRole('button', { name: 'About branch actions' }).click();
      return pass(await pg.getByText(/is not a branch switcher/).first().isVisible(), 'help not shown');
    });

    await check('Graph › right-click › Create branch here… with Check out after creating switches the gateway to it', async () => {
      const at = head();
      await graph('Gateway configuration', at);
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

    await check('Graph › Set this project\'s remote opens the Projects tab', async () => {
      await graph(PB, head(`projects/${PB}`));
      await button('Set this project\'s remote').click();
      return pass(await until(async () => tabSelected('Projects'), 5000, 300), 'Projects tab not selected');
    });

    await check('Graph › a project with no remote: Fetch, Pull and Push… are disabled and say why', async () => {
      await graph(PB, head(`projects/${PB}`));
      const tb = toolbar();
      const off = [];
      for (const b of ['Fetch', 'Pull', 'Push…']) off.push(await button(b, tb).isDisabled());
      const note = await tb.getByRole('note').innerText().catch(() => '');
      return pass(off.every(Boolean) && /No remote is set for this project/.test(note), `disabled ${JSON.stringify(off)} note "${note}"`);
    });

    await check('Projects › Edit › version a project with a remote and credential', async () => {
      const n = logLines().length;
      await open('Projects');
      await button('Edit', row(PA)).click();
      const d = drawer();
      await d.getByLabel('Put this project under version control').check();
      await d.getByLabel('Remote URL — empty for a local-only repository').fill(`${SRV.dev}/example-a.git`);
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
      await d.getByLabel('Remote URL', { exact: true }).fill(`${SRV.dev}/example-b.git`);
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
      await drawer().getByLabel('Remote URL', { exact: true }).fill(`${SRV.dev}/example-a.git`);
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
    await check('Graph › the repository picker loads the gateway repository, then a project', async () => {
      asGw(`cd ${DATA}/${RA} && mkdir -p web-graph/alpha && printf 'alpha one\n' > web-graph/alpha/data.txt`);
      cgit(RA, 'add web-graph');
      cgit(RA, `commit -qm "graph alpha ${RUN}" --author="Graph Author ${RUN} <ga@example.com>"`);
      gc.c1 = head(RA);
      asGw(`cd ${DATA}/${RA} && mkdir -p web-graph/beta-${RUN} && printf 'beta\n' > web-graph/beta-${RUN}/data.txt && printf 'alpha two\n' > web-graph/alpha/data.txt`);
      cgit(RA, 'add web-graph');
      cgit(RA, `commit -qm "graph beta ${RUN}"`);
      gc.c2 = head(RA);
      const gw = head();
      await graph('Gateway configuration', gw);
      const cfgShown = await pg.locator(`.gitcfg-graph-rows li[data-sha="${gw}"]`).count();
      await choose(pg, 'Repository', PA);
      const projShown = await pg.locator(`.gitcfg-graph-rows li[data-sha="${gc.c2}"]`).first().waitFor({ timeout: 30000 }).then(() => true, () => false);
      const cfgGone = await pg.locator(`.gitcfg-graph-rows li[data-sha="${gw}"]`).count();
      return pass(cfgShown === 1 && projShown && cfgGone === 0, `config head shown=${cfgShown} project head shown=${projShown} config head after=${cfgGone}`);
    });

    for (const [field, label, text, want] of [
      ['message', 'Message', () => `graph alpha ${RUN}`, () => [gc.c1]],
      ['author', 'Author', () => `Graph Author ${RUN}`, () => [gc.c1]],
      ['SHA', 'SHA', () => gc.c2.slice(0, 12), () => [gc.c2]],
      ['resource', 'Resource', () => `beta-${RUN}`, () => [gc.c2]],
    ]) {
      await check(`Graph › search by ${field} shows exactly the commits that match`, async () => {
        await graph(PA, gc.c2);
        const r = await search(label, text());
        return pass(r.dimmedRest && JSON.stringify(r.lit) === JSON.stringify(want()), `matching=${JSON.stringify(r.lit)} want ${JSON.stringify(want())} rest dimmed=${r.dimmedRest}`);
      });
    }

    await check('Graph › the sidebar lists the branches, tags and stashes on disk', async () => {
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

    await check('Graph › a commit opens its detail; Copy SHA puts the SHA on the clipboard', async () => {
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

    await check('Graph › a changed resource in the commit detail shows its old and new content', async () => {
      await graph(PA, gc.c2);
      await pg.locator(`.gitcfg-graph-rows li[data-sha="${gc.c2}"] .gitcfg-graph-subject`).click();
      const d = pg.locator('.gitcfg-commit-detail');
      await button('web-graph/alpha', d).click();
      const t = { old: await diffSide(d, 'old'), now: await diffSide(d, 'new'), title: await d.locator('.gitcfg-diff-title > span').first().innerText() };
      return pass(t.title === 'web-graph/alpha/data.txt' && t.old.trim() === 'alpha one' && t.now.trim() === 'alpha two', JSON.stringify(t));
    });

    await check('Graph › Inline shows one column with − and + rows and both line numbers, Split pairs them, and the choice is kept', async () => {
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

    await check('Graph › a view.json change lists the component changed and the one added, with the old and new value', async () => {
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

    await check('Graph › a diff over 1000 lines draws the first 1000 and says how many there are', async () => {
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

    await check('Graph › no page scroll and no stray scroll bars at 1366×640', async () => {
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
      await graph('Gateway configuration', head());
      const cfgBar = await toolbar().isVisible();
      const cfg = await scrolls(1366, 640);
      const all = [proj, cfg, pushDialog, ...Object.values(views)];
      return pass(projBar && cfgBar && all.every((r) => !r.page.length && !r.stray.length),
        `toolbar shown: project ${projBar} config ${cfgBar}; project ${JSON.stringify(proj)} config ${JSON.stringify(cfg)} push dialog ${JSON.stringify(pushDialog)} ${JSON.stringify(views)}`);
    });

    await check('Graph › double-click a local branch checks it out (project)', async () => {
      cgit(RA, `branch -f web-gb ${gc.c1}`);
      await graph(PA, gc.c2);
      await dbl('local', 'web-gb');
      await confirm('Switch');
      const got = await until(async () => branchOf(RA) === 'web-gb' && head(RA) === gc.c1 && !onDisk(`${RA}/web-graph/beta-${RUN}`), 30000);
      await api('POST', '/branch-checkout', { project: PA, branch: 'main' });
      return pass(got, `branch=${branchOf(RA)} head=${head(RA)} want ${gc.c1} ${await toastText()}`);
    });

    await check('Graph › double-click › Cancel stays on the branch', async () => {
      const before = { branch: branchOf(RA), head: head(RA) };
      await graph(PA, before.head);
      await dbl('local', 'web-gb');
      await cancelModal();
      return pass(before.branch === 'main' && branchOf(RA) === 'main' && head(RA) === before.head, `branch ${before.branch}→${branchOf(RA)}`);
    });

    await check('Graph › double-click on a dirty tree is refused with the files and moves nothing', async () => {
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

    await check('Graph › right-click › Create branch here… makes the branch at that commit and labels its row (project)', async () => {
      const before = { branch: branchOf(RA), head: head(RA) };
      await graph(PA, gc.c2);
      await rowMenu(gc.c1, 'Create branch here…');
      await fillCreate(`web-br-${RUN}`, { submit: 'Create branch' });
      const shown = await until(async () => (await rowLabels(gc.c1)).includes(`web-br-${RUN}`), 15000, 500);
      const ref = refAt(RA, `refs/heads/web-br-${RUN}`);
      return pass(shown && ref === gc.c1 && branchOf(RA) === before.branch && head(RA) === before.head,
        `label on row=${!!shown} ${JSON.stringify(await rowLabels(gc.c1))} ref=${ref} want ${gc.c1} branch ${branchOf(RA)} ${await toastText()}`);
    });

    await check('Graph › Create branch here… with a name already taken says so and creates nothing', async () => {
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

    await check('Graph › Create branch here… › Cancel creates nothing', async () => {
      await graph(PA, gc.c2);
      await rowMenu(gc.c1, 'Create branch here…');
      await fillCreate(`web-nobr-${RUN}`);
      await cancelModal();
      return pass(refAt(RA, `refs/heads/web-nobr-${RUN}`) === '', 'the branch was created');
    });

    await check('Graph › keyboard: a row, Enter, Actions › Create tag here… with a message makes an annotated tag', async () => {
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

    await check('Graph › right-click › Create tag here… without a message makes a lightweight tag', async () => {
      await graph(PA, gc.c2);
      await rowMenu(gc.c2, 'Create tag here…');
      await fillCreate(`web-light-${RUN}`, { submit: 'Create tag' });
      const shown = await until(async () => (await rowLabels(gc.c2)).includes(`web-light-${RUN}`), 15000, 500);
      const t = { at: refAt(RA, `refs/tags/web-light-${RUN}`), type: refType(RA, `refs/tags/web-light-${RUN}`) };
      return pass(shown && t.at === gc.c2 && t.type === 'commit', `label=${!!shown} tag=${JSON.stringify(t)} want ${gc.c2}`);
    });

    await check('Graph › right-click › Copy SHA puts that commit\'s SHA on the clipboard', async () => {
      await h.ctx().grantPermissions(['clipboard-read', 'clipboard-write'], { origin: GW });
      await pg.evaluate(() => navigator.clipboard.writeText(''));
      await graph(PA, gc.c2);
      await rowMenu(gc.c1, 'Copy SHA');
      const clip = await until(async () => pg.evaluate(() => navigator.clipboard.readText()).then((t) => t === gc.c1 ? t : null), 5000, 300);
      return pass(clip === gc.c1, `clipboard=${clip} want ${gc.c1}`);
    });

    await check('Graph › sidebar › Delete a tag › Cancel keeps it', async () => {
      await graph(PA, gc.c2);
      await button('Delete', side('tag', `web-light-${RUN}`)).click();
      await cancelModal();
      return pass(refAt(RA, `refs/tags/web-light-${RUN}`) === gc.c2, 'the tag was deleted');
    });

    await check('Graph › sidebar › Delete a tag (confirmed) deletes only that tag; the confirm says a pushed copy stays on the remote', async () => {
      await graph(PA, gc.c2);
      await button('Delete', side('tag', `web-light-${RUN}`)).click();
      const text = await modal().innerText();
      await confirm('Delete');
      const gone = await until(async () => refAt(RA, `refs/tags/web-light-${RUN}`) === '', 15000, 500);
      const off = await until(async () => (await side('tag', `web-light-${RUN}`).count()) === 0 && !(await rowLabels(gc.c2)).includes(`web-light-${RUN}`), 15000, 500);
      return pass(gone && off && /already pushed stays on the remote/.test(text) && refAt(RA, `refs/tags/web-ann-${RUN}`) === gc.c1,
        `gone=${gone} off the page=${off} confirm="${text.replace(/\n/g, ' ')}"`);
    });

    await check('Graph › the commit menu and the create and delete dialogs fit at 1366×640 with no page scroll', async () => {
      await graph(PA, gc.c2);
      await pg.setViewportSize({ width: 1366, height: 640 });
      await sleep(800);
      // Every drawn box in it (the dialog's fields and buttons too) lies inside the window, and
      // nothing in it scrolls.
      const inside = (loc) => loc.evaluate((root) => [root, ...root.querySelectorAll('*')].every((el) => {
        const r = el.getBoundingClientRect();
        const cs = getComputedStyle(el);
        const scrolls = /(auto|scroll)/.test(cs.overflowY + cs.overflowX)
          && (el.scrollHeight > el.clientHeight + 1 || el.scrollWidth > el.clientWidth + 1);
        return !scrolls && (!r.width || !r.height || (r.left >= 0 && r.top >= 0 && r.right <= window.innerWidth && r.bottom <= window.innerHeight));
      }));
      const out = {};
      // At the right-hand end of a row, by the window's edge: the menu must move back inside it.
      const rb = await commitRow(gc.c2).boundingBox();
      await commitRow(gc.c2).click({ button: 'right', position: { x: rb.width - 3, y: rb.height / 2 } });
      await ctxMenu().waitFor({ timeout: 10000 });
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
      return pass(out.menu.items === 6 && all.every((r) => r.inside && !r.page.length && !r.stray.length), JSON.stringify(out));
    });

    await check('Graph › commit panel (project) › tick one resource, a message, Commit: only it is committed, as the signed-in user', async () => {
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

    await check('Graph › commit panel (project) › Amend the last commit: message prefilled, the ticked file goes into it', async () => {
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

    await check('Graph › right-click › Revert… with uncommitted work shows the refusal and changes nothing', async () => {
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

    await check('Graph › right-click › Revert… (project) makes a commit undoing it, as the signed-in user', async () => {
      const at = head(RA);
      await graph(PA, at);
      await rowMenu(at, 'Revert…');
      await confirm('Revert');
      const { h, drawn } = await movedOff(RA, at);
      return pass(h && parentOf(RA, h) === at && filesOf(RA, h) === `web-cp-${RUN}/a.txt,web-cp-${RUN}/b.txt`
        && metaOf(RA, h) === `admin|Revert "web panel ${RUN} amended"` && !onDisk(`${RA}/web-cp-${RUN}/a.txt`) && drawn,
      `head ${h} files=${h && filesOf(RA, h)} meta=${h && metaOf(RA, h)} drawn=${drawn} ${await toastText()}`);
    });

    await check('Graph › commit panel (gateway configuration) open with nothing ticked or typed: the auto-commit still commits', async () => {
      await waitSettled();
      const f = `config/zz-web-auto-${RUN}.txt`;
      // Held first so the sweep cannot take the file before the panel lists it; with nothing
      // ticked the panel must not renew the hold, so the auto-commit takes it once it lapses.
      const held = await api('POST', '/commit-hold', { repo: 'config' });
      if (!ok(held)) throw new Error('commit-hold ' + held.status);
      asGw(`echo e > ${DATA}/${f}`);
      await graph('Gateway configuration', head());
      await panelRow(f).waitFor({ timeout: 30000 });
      // 45 s hold, then the 15 s sweep and its 2 s quiet; an earlier operation's hold can add 30 s.
      const c = await until(async () => cgit('.', `log -1 --format=%H -- ${f}`), 120000, 2000);
      const meta = c ? metaOf('.', c) : '';
      return pass(c && !meta.startsWith('admin|'), `committed=${c || 'no'} meta=${meta}`);
    });

    await check('Graph › commit panel (gateway configuration) commits the ticked file only, after the auto-commit\'s sweeps and its first hold have run out', async () => {
      await waitSettled();
      const base = head();
      const f = `config/zz-web-cp-${RUN}.txt`;
      const g2 = `config/zz-web-cp2-${RUN}.txt`;
      asGw(`echo c > ${DATA}/${f} && echo d > ${DATA}/${g2}`);
      await graph('Gateway configuration', base);
      await panelRow(f).waitFor({ timeout: 30000 });
      await panelRow(f).locator('input[type="checkbox"]').check();
      // Past three 15 s sweeps and the panel's first 45 s hold: only its renewals keep the sweep off.
      await sleep(50000);
      const kept = head() === base;
      await panel().getByLabel('Commit message').fill(`web config panel ${RUN}`);
      await button('Commit 1', panel()).click();
      const { h, drawn } = await movedOff('.', base);
      const left = cgit('.', `status --porcelain -- ${g2}`);
      asGw(`rm -f ${DATA}/${g2}`);
      return pass(kept && h && parentOf('.', h) === base && filesOf('.', h) === f && metaOf('.', h) === `admin|web config panel ${RUN}` && left === `?? ${g2}` && drawn,
        `HEAD kept while ticked=${kept} head ${h} files=${h && filesOf('.', h)} meta=${h && metaOf('.', h)} left=${JSON.stringify(left)} drawn=${drawn} ${await toastText()}`);
    });

    await check('Graph › right-click › Cherry-pick onto the branch… (gateway configuration) applies a side branch\'s commit as the signed-in user', async () => {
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
      await graph('Gateway configuration', side);
      await rowMenu(side, `Cherry-pick onto ${br}…`);
      await confirm('Cherry-pick');
      const { h, drawn } = await movedOff('.', base);
      cgit('.', `branch -D web-pick-${RUN}`);
      return pass(h && h !== side && parentOf('.', h) === base && filesOf('.', h) === f && metaOf('.', h) === `admin|web pick ${RUN}` && onDisk(f) && drawn,
        `head ${h} files=${h && filesOf('.', h)} meta=${h && metaOf('.', h)} drawn=${drawn} ${await toastText()}`);
    });

    await check('Graph › the commit panel and the Revert and Cherry-pick confirms fit at 1366×640 with no page scroll', async () => {
      asGw(`mkdir -p ${DATA}/${RA}/web-sc-${RUN} && ${Array.from({ length: 15 }, (_, i) => `echo ${i + 1} > ${DATA}/${RA}/web-sc-${RUN}/f${i + 1}.txt`).join(' && ')}`);
      const at = head(RA);
      await graph(PA, at);
      await panelRow(`web-sc-${RUN}/f9.txt`).waitFor({ timeout: 30000 });
      const inside = (loc) => loc.evaluate((root) => [root, ...root.querySelectorAll('*')].every((el) => {
        const r = el.getBoundingClientRect();
        const cs = getComputedStyle(el);
        const scrolls = /(auto|scroll)/.test(cs.overflowY + cs.overflowX)
          && (el.scrollHeight > el.clientHeight + 1 || el.scrollWidth > el.clientWidth + 1);
        return !scrolls && (!r.width || !r.height || (r.left >= 0 && r.top >= 0 && r.right <= window.innerWidth && r.bottom <= window.innerHeight));
      }));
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
      return pass(!out.panel.page.length && !out.panel.stray.length && ['revert', 'pick'].every((k) => out[k].inside && !out[k].page.length && !out[k].stray.length) && kept,
        `${JSON.stringify(out)} HEAD kept=${kept}`);
    });

    await check('Graph › toolbar Push… on a project sends the branch and its new tag as the project\'s credential', async () => {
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

    await check('Graph › commit panel › Amend is off once the last commit is on the remote, and says so', async () => {
      asGw(`echo a > ${DATA}/${RA}/web-ap-${RUN}.txt`);
      await graph(PA, head(RA));
      await panelRow(`web-ap-${RUN}.txt`).waitFor({ timeout: 30000 });
      const off = await panel().getByLabel('Amend the last commit').isDisabled();
      const text = await panel().innerText();
      asGw(`rm -f ${DATA}/${RA}/web-ap-${RUN}.txt`);
      return pass(off && /Amend is off: the last commit is already on origin\/main/.test(text), `disabled=${off} panel "${text.replace(/\n/g, ' ').slice(0, 300)}"`);
    });

    await check('Graph › toolbar Push… › Cancel on a project pushes nothing', async () => {
      cgit(RA, `commit -q --allow-empty -m "web project cancel ${RUN}"`);
      const before = bareRev('dev', 'example-a', 'refs/heads/main');
      await graph(PA, head(RA));
      await button('Push…', toolbar()).click();
      await cancelModal();
      return pass(bareRev('dev', 'example-a', 'refs/heads/main') === before && head(RA) !== before, 'the remote moved');
    });

    await check('Graph › toolbar Fetch on a project shows ↓1 and changes no files', async () => {
      gc.remote = remoteCommit('dev', 'example-a', `echo t > web-pf-${RUN}.txt && git add -A && git commit -qm "web project fetch ${RUN}"`);
      await graph(PA, head(RA));
      await button('Fetch', toolbar()).click();
      const shown = await until(async () => /↓1$/.test(await aheadBehind()), 30000, 500);
      return pass(shown && cgit(RA, 'rev-parse refs/remotes/origin/main') === gc.remote && !onDisk(`${RA}/web-pf-${RUN}.txt`),
        `↑↓ "${await aheadBehind()}"; origin/main ${cgit(RA, 'rev-parse refs/remotes/origin/main')} want ${gc.remote} ${await toastText()}`);
    });

    await check('Graph › toolbar Pull on a project brings the remote commit in and the graph reloads (↓0)', async () => {
      if (!gc.remote) throw new Error('no fetched commit');
      await graph(PA, head(RA));
      await button('Pull', toolbar()).click();
      const pulled = await until(async () => onDisk(`${RA}/web-pf-${RUN}.txt`), 30000);
      const anc = rsh(`docker exec -u 2003 ${E.CONTAINER} git -c safe.directory='*' -C ${DATA}/${RA} merge-base --is-ancestor ${gc.remote} HEAD && echo y || echo n`);
      const drawn = await commitRow(gc.remote).first().waitFor({ timeout: 20000 }).then(() => true, () => false);
      // Fetch already drew the commit (on origin/main); only a graph reloaded after the Pull shows ↓0.
      const after = await until(async () => /↓0$/.test(await aheadBehind()), 15000, 500);
      const ab = await aheadBehind();
      // Back in step with the remote for the checks after these.
      await api('POST', '/project-push', { project: PA });
      return pass(pulled && anc === 'y' && drawn && after, `file=${pulled} ancestor=${anc} drawn=${drawn} ↑↓ after "${ab}" ${await toastText()}`);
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
    await check('Graph › Conflicts (project) › toolbar Pull refused with the files; Pull and resolve conflicts… lists them; a view opens with Base, Ours and Theirs and the page fits 1366×640; Take theirs, Take ours and Edit merged… resolve them; Finish merge commits as the signed-in user', async () => {
      const T = `${RUN}c`;
      const MF = `web-mf-${RUN}.txt`;
      const view0 = cgit(RA, `show HEAD:${VIEW}`);
      const code0 = cgit(RA, `show HEAD:${CODE}`) + '\n';
      const tip = remoteFiles('dev', 'example-a', { [VIEW]: viewText(view0, `theirs ${T}`), [CODE]: code0 + `# theirs ${T}\n`, [MF]: 'theirs\n' }, `web theirs ${T}`);
      const ours = commitFiles(RA, { [VIEW]: viewText(view0, `ours ${T}`), [CODE]: code0 + `# ours ${T}\n`, [MF]: 'ours\n' }, `web ours ${T}`);
      await api('POST', '/project-fetch', { project: PA });
      await graph(PA, ours);
      const { said, listed } = await pullToResolve(button('Pull', toolbar()));
      const open = refAt(RA, 'MERGE_HEAD') === tip;
      const rows = await conflicts().locator('li[data-path]').evaluateAll((els) => els.map((e) => e.dataset.path).sort().join(','));
      await openConflict(VG);
      const pane = (n) => cview().locator(`section.gitcfg-conflict-pane[aria-label="${n}"]`).innerText().catch(() => '');
      const sides = { base: await pane('Base'), ours: await pane('Ours (this gateway)'), theirs: await pane('Theirs (incoming)') };
      // Each pane is headed once: the title, not a second copy above the diff's own header.
      const once = ['Base', 'Ours (this gateway)', 'Theirs (incoming)'].every((t, i) => [sides.base, sides.ours, sides.theirs][i].split(t).length === 2);
      const fit = await scrolls(1366, 640);
      const viewTook = await (async () => { await button('Take theirs', cview()).click();
        return !!(await until(async () => (await conflictRow(VG).count()) === 0, 20000, 500)); })();
      const codeTook = await takeSide(UG, 'Take ours');
      await openConflict(MF);
      await button('Edit merged…', cview()).click();
      const text = cview().getByLabel('Merged result');
      const markers = /<<<<<<< /.test(await text.inputValue());
      const editFit = await scrolls(1366, 640);
      await text.fill(`merged ${T}\n`);
      await button('Save merged', cview()).click();
      const mfTook = !!(await until(async () => (await conflictRow(MF).count()) === 0, 20000, 500));
      await button('Finish merge', conflicts()).click();
      const { h: m, drawn } = await movedOff(RA, ours);
      const done = m ? { parents: parentsOf(RA, m).join(',') === `${ours},${tip}`, meta: metaOf(RA, m),
        view: JSON.parse(catIn(`${RA}/${VIEW}`)).root.children[0].props.text, code: catIn(`${RA}/${CODE}`).split('\n').includes(`# ours ${T}`) && !catIn(`${RA}/${CODE}`).includes(`# theirs ${T}`),
        mf: catIn(`${RA}/${MF}`), merge: refAt(RA, 'MERGE_HEAD'), st: cgit(RA, `status --porcelain -- ${VIEW} ${CODE} ${MF}`) } : {};
      const panelGone = !!(await until(async () => (await conflicts().count()) === 0, 30000, 500));
      // Back in step with the remote for the checks after these.
      await api('POST', '/project-push', { project: PA });
      return pass(said && said.includes(CODE) && said.includes(VIEW) && said.includes(MF) && listed && open && rows === [MF, UG, VG].sort().join(',')
        && once && sides.ours.includes(`ours ${T}`) && sides.theirs.includes(`theirs ${T}`) && !sides.base.includes(`ours ${T}`) && !sides.base.includes(`theirs ${T}`)
        && !fit.page.length && !fit.stray.length && markers && !editFit.page.length && !editFit.stray.length
        && viewTook && codeTook && mfTook && m && drawn && done.parents && done.meta === 'admin|Merge origin/main' && done.view === `theirs ${T}` && done.code
        && done.mf === `merged ${T}` && done.merge === '' && done.st === '' && panelGone,
      `said "${(said || '').replace(/\n/g, ' ')}" listed=${listed} open=${open} rows ${rows}; once=${once} sides ${JSON.stringify(sides).slice(0, 300)}; fit ${JSON.stringify(fit)} edit ${JSON.stringify(editFit)} markers=${markers}; took ${viewTook} ${codeTook} ${mfTook}; merge ${m} ${JSON.stringify(done)} panel gone=${panelGone} ${await toastText()}`);
    });

    await check('Graph › Conflicts (project) › Finish merge is off with Commits off and Abort merge… with Reset and undo off, each saying why; Abort merge… › Cancel leaves it open; Abort merge puts HEAD and the files back and keeps the merge in a backup', async () => {
      const T = `${RUN}a`;
      const code0 = cgit(RA, `show HEAD:${CODE}`) + '\n';
      remoteFiles('dev', 'example-a', { [CODE]: code0 + `# theirs ${T}\n`, [`web-in-${RUN}.txt`]: 'in\n' }, `web theirs ${T}`);
      const ours = commitFiles(RA, { [CODE]: code0 + `# ours ${T}\n` }, `web ours ${T}`);
      const backups0 = backupsIn(RA);
      await api('POST', '/project-fetch', { project: PA });
      await graph(PA, ours);
      const { listed } = await pullToResolve(button('Pull', toolbar()));
      const finishBtn = () => button('Finish merge', conflicts());
      const abortBtn = () => button('Abort merge…', conflicts());
      await api('POST', '/policy', { designerCommit: false });
      await graph(PA, ours);
      await conflicts().waitFor({ timeout: 30000 });
      const commitsOff = { finish: await finishBtn().isDisabled(), why: await finishBtn().getAttribute('title') };
      await api('POST', '/policy', { resetUndo: false });
      await graph(PA, ours);
      await conflicts().waitFor({ timeout: 30000 });
      const resetOff = { abort: await abortBtn().isDisabled(), why: await abortBtn().getAttribute('title') };
      await api('POST', '/policy', {});
      await graph(PA, ours);
      await conflicts().waitFor({ timeout: 30000 });
      await abortBtn().click();
      await cancelModal();
      const keptOpen = refAt(RA, 'MERGE_HEAD') !== '';
      await abortBtn().click();
      await confirm('Abort merge');
      const ended = !!(await until(async () => refAt(RA, 'MERGE_HEAD') === '', 30000, 500));
      const panelGone = !!(await until(async () => (await conflicts().count()) === 0, 30000, 500));
      const added = backupsIn(RA).filter((b) => !backups0.includes(b));
      const out = { head: head(RA) === ours, code: catIn(`${RA}/${CODE}`).split('\n').includes(`# ours ${T}`) && !catIn(`${RA}/${CODE}`).includes(`# theirs ${T}`),
        incoming: onDisk(`${RA}/web-in-${RUN}.txt`), st: cgit(RA, `status --porcelain -- ${CODE} web-in-${RUN}.txt`), added,
        kept: added.length === 1 && /<<<<<<< /.test(cgit(RA, `show ${added[0]}:${CODE}`)) };
      // Level with the remote again for the checks after these.
      cgit(RA, 'reset -q --hard origin/main');
      await plat('POST', '/scan/projects');
      return pass(listed && commitsOff.finish && /^Commits are off/.test(commitsOff.why || '') && resetOff.abort && /^Reset, discard and undo are off/.test(resetOff.why || '')
        && keptOpen && ended && panelGone && out.head && out.code && !out.incoming && out.st === '' && out.kept,
      `listed=${listed} commits off ${JSON.stringify(commitsOff)} reset off ${JSON.stringify(resetOff)} cancel kept open=${keptOpen} ended=${ended} panel gone=${panelGone} ${JSON.stringify(out)} ${await toastText()}`);
    });

    await check('Graph › right-click › Reset main to here… (project) lists the commits leaving; Mixed moves the branch and keeps the files as uncommitted changes', async () => {
      const base = head(RA);
      asGw(`mkdir -p ${DATA}/${RA}/${RS} && echo 1 > ${DATA}/${RA}/${RS}/one.txt && echo 2 > ${DATA}/${RA}/${RS}/two.txt`);
      cgit(RA, `add ${RS}/one.txt`);
      cgit(RA, `commit -q -m "web reset one ${RUN}" --only ${RS}/one.txt`);
      cgit(RA, `add ${RS}/two.txt`);
      cgit(RA, `commit -q -m "web reset two ${RUN}" --only ${RS}/two.txt`);
      gc.rsBase = base;
      gc.rsTip = head(RA);
      await graph(PA, gc.rsTip);
      const text = await resetDialog(base);
      await button('Reset', modal()).click();
      const moved = await until(async () => head(RA) === base, 30000, 500);
      const st = cgit(RA, `status --porcelain -uall -- ${RS}`);
      return pass(/2 commit\(s\) leave main/.test(text) && text.includes(`web reset one ${RUN}`) && text.includes(`web reset two ${RUN}`) && moved
        && st === `?? ${RS}/one.txt\n?? ${RS}/two.txt`,
      `dialog "${text.replace(/\n/g, ' ').slice(0, 300)}"; moved=${moved} status ${JSON.stringify(st)} ${await toastText()}`);
    });

    await check('Graph › toolbar Undo reset… says what it will do, then puts the branch back', async () => {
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

    await check('Graph › Reset… Hard previews the files and the uncommitted edit, keeps them in a backup, and moves the branch', async () => {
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

    await check('Graph › toolbar Undo reset… after a hard reset puts the commits, the files and the uncommitted edit back', async () => {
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

    await check('Graph › Reset… below the upstream is refused in the dialog with the reason; Reset is off and nothing moves', async () => {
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

    await check('Graph › commit panel › Discard… puts the ticked resource back and keeps the change in a backup; Undo discard… restores it', async () => {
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

    await check('Graph › toolbar Undo commit… after a panel commit puts the change back as uncommitted', async () => {
      const at = head(RA);
      await graph(PA, at);
      await panelRow(`web-dc-${RUN}.txt`).waitFor({ timeout: 30000 });
      await panelRow(`web-dc-${RUN}.txt`).locator('input[type="checkbox"]').check();
      await panel().getByLabel('Commit message').fill(`web undo commit ${RUN}`);
      await button('Commit 1', panel()).click();
      const { h } = await movedOff(RA, at);
      const offered = await undoOffered('commit');
      await undoBtn().click();
      await confirm('Undo');
      const back = await until(async () => head(RA) === at, 30000, 500);
      const st = cgit(RA, `status --porcelain -- web-dc-${RUN}.txt`);
      return pass(h && offered && back && st === `?? web-dc-${RUN}.txt`, `commit ${h} offered=${!!offered} back=${back} status ${JSON.stringify(st)} ${await toastText()}`);
    });

    await check('Graph › toolbar Undo is off once a newer commit is made, and says why', async () => {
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

    await check('Graph › toolbar Undo is off once the commit is pushed, and says why', async () => {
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

    await check('Graph › with Reset and undo off in the Git policy, Reset…, Discard… and Undo are off and say why', async () => {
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

    await check('Graph › the Reset dialog, the Discard and Undo confirms fit at 1366×640 with no page scroll; Cancel changes nothing', async () => {
      asGw(`mkdir -p ${DATA}/${RA}/web-rf-${RUN} && ${Array.from({ length: 12 }, (_, i) => `echo ${i + 1} > ${DATA}/${RA}/web-rf-${RUN}/f${i + 1}.txt`).join(' && ')}`);
      cgit(RA, `add web-rf-${RUN}`);
      cgit(RA, `commit -q -m "web reset fit ${RUN}" --only web-rf-${RUN}`);
      for (let i = 0; i < 6; i++) cgit(RA, `commit -q --allow-empty -m "web reset fit ${i} ${RUN}"`);
      const at = head(RA);
      const target = cgit(RA, 'rev-parse HEAD~7');
      asGw(`echo dirty > ${DATA}/${RA}/web-rf-${RUN}/f1.txt && echo dirty > ${DATA}/${RA}/web-rf-${RUN}/f2.txt && echo new > ${DATA}/${RA}/web-rf-new-${RUN}.txt`);
      await graph(PA, at);
      const inside = (loc) => loc.evaluate((root) => [root, ...root.querySelectorAll('*')].every((el) => {
        const r = el.getBoundingClientRect();
        const cs = getComputedStyle(el);
        const scrolls = /(auto|scroll)/.test(cs.overflowY + cs.overflowX)
          && (el.scrollHeight > el.clientHeight + 1 || el.scrollWidth > el.clientWidth + 1);
        return !scrolls && (!r.width || !r.height || (r.left >= 0 && r.top >= 0 && r.right <= window.innerWidth && r.bottom <= window.innerHeight));
      }));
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
      return pass(out.reset.more && ['reset', 'discard', 'undo'].every((k) => out[k].inside && !out[k].page.length && !out[k].stray.length) && kept,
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
    await check('Graph › toolbar Stash… with a message stashes the uncommitted change and puts the file back; the sidebar lists it; Pop puts it back and takes it off', async () => {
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

    await check('Graph › toolbar Undo stash… puts the stashed changes back and takes the stash off; Undo pop… puts the stash back', async () => {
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

    await check('Graph › sidebar stash › Actions › Apply keeps the entry; Pop takes it off; Drop… › Cancel keeps it; Drop… (confirmed) removes it', async () => {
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

    await check('Graph › Pop of a stash that conflicts is refused on the page with the reason; the file and the stash stay', async () => {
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

    await check('Graph › with Commits off, Stash… and Pop are off and say why; with Reset and undo off, the stash menu\'s Drop… is off', async () => {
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
      const re = /^Reset, discard and undo are off/;
      return pass(ok(r1) && off1.stash && c.test(off1.stashWhy || '') && off1.pop && c.test(off1.popWhy || '')
        && /^Apply:true:Commits are off/.test(items1[0]) && /^Pop:true:Commits are off/.test(items1[1]) && /^Drop…:false:/.test(items1[2])
        && ok(r2) && /^Apply:false:/.test(items2[0]) && /^Drop…:true:Reset, discard and undo are off/.test(items2[2]) && kept,
      `commits off ${JSON.stringify(off1)} menu ${JSON.stringify(items1)}; reset off menu ${JSON.stringify(items2)}; kept=${kept}`);
    });

    await check('Graph › the Stash dialog, the stash menu and the Drop confirm fit at 1366×640 with no page scroll', async () => {
      asGw(`echo mine > ${DATA}/${RA}/${ST}/f.txt`);
      const s = (await api('POST', '/stash', { project: PA, message: `web fit ${RUN}` })).json.sha;
      asGw(`echo fit > ${DATA}/${RA}/${ST}/f.txt`);
      const at = head(RA);
      const inside = (loc) => loc.evaluate((root) => [root, ...root.querySelectorAll('*')].every((el) => {
        const r = el.getBoundingClientRect();
        const cs = getComputedStyle(el);
        const scrolls = /(auto|scroll)/.test(cs.overflowY + cs.overflowX)
          && (el.scrollHeight > el.clientHeight + 1 || el.scrollWidth > el.clientWidth + 1);
        return !scrolls && (!r.width || !r.height || (r.left >= 0 && r.top >= 0 && r.right <= window.innerWidth && r.bottom <= window.innerHeight));
      }));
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
        await pg.setViewportSize({ width: 1440, height: 900 });
      }
      const kept = stashRef() === s && catIn(`${RA}/${ST}/f.txt`) === 'fit';
      cgit(RA, `checkout -q -- ${ST}/f.txt`);
      await api('POST', '/stash-drop', { project: PA, sha: s });
      return pass(!out.row.page.length && !out.row.stray.length && out.buttons && out.menu.inside
        && ['stash', 'drop'].every((k) => out[k].inside && !out[k].page.length && !out[k].stray.length) && kept,
      `${JSON.stringify(out)} kept=${kept}`);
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
      await drawerSave();
      const p = await until(async () => { const x = await project(PADD); return x && x.versioned ? x : null; }, 60000);
      return pass(p && onDisk(`projects/${PADD}/project.json`) && head(`projects/${PADD}`) === bareRev('dev', 'example-b', 'main'),
        `${JSON.stringify(p || {}).slice(0, 200)} ${await toastText()}`);
    });

    // ── Credentials tab, continued ──
    await check('Credentials › Check asks the remote with the stored token', async () => {
      const before = ((await creds()).find((x) => x.id === id.writer && x.type === 'HTTPS').check || {}).checkedAt || 0;
      const n = logLines().length;
      await open('Credentials');
      await button('Check', row(WRITER)).click();
      const after = await until(async () => { const c = (await creds()).find((x) => x.id === id.writer && x.type === 'HTTPS'); return c.check && c.check.checkedAt > before ? c : null; }, 30000);
      const lines = newLog(n);
      return pass(after && lines.some((l) => /-dev writer .*example-a.* 200$/.test(l)), `checkedAt ${before}→${after && after.check.checkedAt} log=${lines.join(' | ').slice(0, 200)}`);
    });

    await check('Credentials › Pull request status saved', async () => {
      await open('Credentials');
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
      await open('Runner');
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
      await open('Runner');
      await pg.locator('#git-runner-token-input').check();
      await button('Save Changes').click();
      const pre = pg.locator('.gitcfg-token-once pre').first();
      const shown = (await pre.innerText({ timeout: 20000 })).trim();
      await button('Copy').click();
      const clip = await until(async () => pg.evaluate(() => navigator.clipboard.readText()).then((t) => t === shown ? t : null), 5000, 300);
      return pass(shown && clip === shown, `clipboard ${clip ? 'matches' : 'differs'}`);
    });

    // ── Policy tab ──
    await check('Policy › Save Changes stores every setting', async () => {
      await open('Policy');
      const box = (f) => pg.locator(`#git-policy-${f}-input`);
      for (const f of ['pushAllowed', 'forcePushAllowed', 'designerCommit', 'resetUndo', 'branchSwitch', 'layoutSwitch', 'delivery_replace']) await box(f).uncheck();
      for (const f of ['pullFastForwardOnly', 'allowInsecureRemotes']) await box(f).check();
      await box('commitQuietSeconds').fill('7');
      await box('githubHosts').fill('github.com, ghe.example.com');
      await box('allowedRemoteHosts').fill(`${BR}, *.example.com`);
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
      await open('Policy');
      await pg.getByRole('button', { name: 'About Push to remotes' }).click();
      return pass(await pg.getByText(/Sending commits to a remote, from a Designer or this page/).first().isVisible(), 'help not shown');
    });

    await check('Policy › Audit log › Edit saves the profile choice', async () => {
      await api('POST', '/audit', { enabled: true, profile: '' });
      await open('Policy');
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
      await open('Policy');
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
    await check('Git ignore › unticking a file and Save stops versioning it', async () => {
      await open('Git ignore');
      await (await searchRow('zz-web-fetch.txt')).locator('input[type=checkbox]').uncheck();
      await button('Save').click();
      const got = await until(async () => !tracked('config/zz-web-fetch.txt'), 30000);
      const line = dexec(`cat ${DATA}/.gitignore`).split('\n').some((l) => l.trim() === '/config/zz-web-fetch.txt');
      return pass(got && line && onDisk('config/zz-web-fetch.txt'), `untracked=${got} line=${line} ${await toastText()}`);
    });

    await check('Git ignore › ticking it again and Save versions it', async () => {
      await open('Git ignore');
      await (await searchRow('zz-web-fetch.txt')).locator('input[type=checkbox]').check();
      await button('Save').click();
      const got = await until(async () => tracked('config/zz-web-fetch.txt'), 30000);
      return pass(got, `tracked=${got} ${await toastText()}`);
    });

    await check('Git ignore › Edit .gitignore saves the raw text', async () => {
      const mark = `# web-raw-${Date.now()}`;
      await open('Git ignore');
      await button('Edit .gitignore').click();
      const ta = pg.getByLabel('Raw .gitignore');
      await ta.fill((await ta.inputValue()) + '\n' + mark + '\n');
      await button('Save').click();
      const got = await until(async () => dexec(`cat ${DATA}/.gitignore`).includes(mark), 20000);
      return pass(got, `${mark} not in .gitignore ${await toastText()}`);
    });

    await check('Git ignore › switching view with unsaved ticks › Discard drops them', async () => {
      const before = dexec(`md5sum ${DATA}/.gitignore`);
      await open('Git ignore');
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
      await open('Git ignore');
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

    await check('Git ignore › Discard my edit and reload follows the gateway\'s new .gitignore', async () => {
      await inSync();
      const mark = `# web-remote-${Date.now()}`;
      remoteCommit('dev', 'gateway', `echo '${mark}' >> .gitignore && git commit -qam "web remote ignore"`);
      await api('POST', '/config-fetch', {});
      await open('Git ignore');
      await button('Edit .gitignore').click();
      const ta = pg.getByLabel('Raw .gitignore');
      await ta.fill((await ta.inputValue()) + '\n# my draft\n');
      await pg.getByRole('button', { name: /^Pull/ }).click();
      await button('Discard my edit and reload').click({ timeout: 30000 });
      const shown = await ta.inputValue();
      const file = dexec(`cat ${DATA}/.gitignore`);
      return pass(shown.includes(mark) && !shown.includes('# my draft') && shown.trim() === file.trim(), `mark=${shown.includes(mark)} draft=${shown.includes('# my draft')}`);
    });

    const rowNames = async () => (await pg.locator('.gitcfg-tree-row .gitcfg-tree-name').allInnerTexts()).map((s) => s.trim());
    const rootEntries = async () => (await api('GET', '/tree?path=')).json.entries || [];
    await check('Git ignore › Collapse shows only the top level', async () => {
      await open('Git ignore');
      await pg.locator('.gitcfg-tree-row').first().waitFor();
      await button('Collapse').click();
      const want = (await rootEntries()).map((e) => e.name);
      const got = await until(async () => { const n = await rowNames(); return n.length === want.length ? n : null; }, 10000, 300);
      return pass(got && want.every((w) => got.includes(w)), `rows ${got ? got.length : (await rowNames()).length}, want ${want.length}`);
    });

    await check('Git ignore › a folder opens to its contents', async () => {
      await open('Git ignore');
      await button('Collapse').click();
      await pg.locator('.gitcfg-tree-row').filter({ has: pg.getByText('config', { exact: true }) }).first().locator('.gitcfg-tree-twisty').click();
      const want = ((await api('GET', '/tree?path=config')).json.entries || []).map((e) => e.name);
      const got = await until(async () => { const n = await rowNames(); return want.every((w) => n.includes(w)) ? n : null; }, 10000, 300);
      return pass(got && want.length > 0, `want ${want.join(',')}`);
    });

    await check('Git ignore › Expand opens three levels', async () => {
      await open('Git ignore');
      await button('Collapse').click();
      await button('Expand').click();
      const deep = ((await api('GET', '/tree?path=config/resources')).json.entries || []).map((e) => e.name);
      const got = await until(async () => { const n = await rowNames(); return deep.every((w) => n.includes(w)) ? n : null; }, 20000, 500);
      return pass(got && deep.length > 0, `config/resources children ${deep.join(',')} not all shown`);
    });

    await check('Git ignore › Show excluded off hides excluded rows', async () => {
      await open('Git ignore');
      await button('Collapse').click();
      const excluded = (await rootEntries()).filter((e) => e.excluded).map((e) => e.name);
      const before = await rowNames();
      await pg.getByLabel('Show excluded').uncheck();
      const after = await until(async () => { const n = await rowNames(); return excluded.every((x) => !n.includes(x)) ? n : null; }, 10000, 300);
      return pass(excluded.length && excluded.every((x) => before.includes(x)) && after, `excluded ${excluded.join(',')}`);
    });

    await check('Git ignore › Jump to opens just that folder', async () => {
      await open('Git ignore');
      await button('Collapse').click();
      await choose(pg, 'Jump to', 'config');
      const want = ((await api('GET', '/tree?path=config')).json.entries || []).map((e) => e.name);
      const got = await until(async () => { const n = await rowNames(); return want.every((w) => n.includes(w)) ? n : null; }, 10000, 300);
      return pass(got, `config's children not shown: ${want.join(',')}`);
    });

    await check('Git ignore › ? explains what is not versioned', async () => {
      await open('Git ignore');
      await pg.getByRole('button', { name: 'What is not versioned by default' }).click();
      return pass(await pg.getByText('Three kinds of thing are left out of it', { exact: false }).first().isVisible(), 'help not shown');
    });

    // ── Ignored changes notice ──
    await check('Ignored changes › Git ignore link and Dismiss', async () => {
      const { name } = await holiday();
      await waitSettled();
      await api('POST', '/ignore', { exclude: [HOL(name)], include: [] });
      const listed = await until(async () => ((await api('GET', '/ignored-changes')).json.items || []).some((i) => i.resource.endsWith(`holiday/${name}`)), 40000, 5000);
      await open('Gateway history');
      await pg.locator('.gitcfg-ignored-notice summary').click();
      await pg.locator('.gitcfg-ignored-notice').getByRole('button', { name: 'Git ignore' }).click();
      const onTab = await tabSelected('Git ignore');
      await open('Gateway history');
      await pg.locator('.gitcfg-ignored-notice summary').click();
      const acked = pg.waitForResponse((r) => r.url().includes('/ignored-changes-ack'), { timeout: 15000 }).then((r) => r.status(), () => 'no request');
      await button('Dismiss').click();
      const ackStatus = await acked;
      const gone = await until(async () => (await api('GET', '/ignored-changes')).json.count === 0, 20000);
      // On a miss: whether the click reached the gateway, and what is still listed (with change times).
      const left = gone ? [] : ((await api('GET', '/ignored-changes')).json.items || []).map((i) => `${i.resource}@${i.time} by ${i.actor}`);
      await api('POST', '/ignore', { exclude: [], include: [HOL(name)] });
      return pass(listed && onTab && gone, `listed=${listed} tab=${onTab} ack=${ackStatus} dismissed=${gone} left=${JSON.stringify(left)}`);
    });

    // ── Logs ──
    await check('Logs › lists the events and Clear empties them', async () => {
      const ev = await events();
      await open('Logs');
      const first = await pg.locator('table.gitcfg-table tbody tr').first().innerText();
      await button('Clear').click();
      const gone = await until(async () => (await events()).length === 0, 15000);
      const empty = await pg.getByText('Nothing yet.').waitFor({ timeout: 15000 }).then(() => true, () => false);
      return pass(ev.length && first.includes(ev[0].type) && gone && empty, `events=${ev.length} first row "${first.slice(0, 80)}" cleared=${gone}`);
    });

    // ── Join and remove remote ──
    await check('Header › Join remote history… › Cancel changes nothing', async () => {
      await inSync();
      remoteCommit('prod', 'gateway', 'mkdir -p config && echo p > config/zz-web-prod0.txt && git add -A && git commit -qm "prod gateway 0"', 'git push -q origin HEAD:main');
      await ensureRemote(`${SRV.prod}/gateway.git`);
      await api('POST', '/config-fetch', {});
      const unrelated = await until(async () => (await remote()).unrelated, 20000);
      const before = head();
      await open();
      await button('Join remote history…').click();
      await cancelModal();
      const still = (await remote()).unrelated;
      const after = head();
      await ensureRemote();
      return pass(unrelated && still && after === before && !onDisk('config/zz-web-prod0.txt'), `unrelated=${unrelated} after=${still} head ${before}→${after}`);
    });

    await check('Header › Join remote history… puts this gateway on top of an unrelated remote', async () => {
      await inSync();
      const tip = remoteCommit('prod', 'gateway', 'mkdir -p config && echo p > config/zz-web-prod.txt && git add -A && git commit -qm "prod gateway"', 'git push -q origin HEAD:main');
      await ensureRemote(`${SRV.prod}/gateway.git`);
      await api('POST', '/config-fetch', {});
      const unrelated = await until(async () => (await remote()).unrelated, 20000);
      await open();
      await button('Join remote history…').click();
      await confirm('Join');
      const got = await until(async () => cgit('.', 'rev-parse HEAD~1') === tip, 30000);
      await ensureRemote();
      await inSync();
      return pass(unrelated && got, `unrelated=${unrelated} HEAD~1=${cgit('.', 'rev-parse HEAD~1')} want ${tip} ${await toastText()}`);
    });

    await check('Graph › toolbar Join remote history… (gateway repository) puts this gateway on top of an unrelated remote', async () => {
      await inSync();
      const tip = remoteCommit('prod', 'gateway', `echo p > config/zz-web-tbjoin-${RUN}.txt && git add -A && git commit -qm "prod gateway again"`, 'git push -q origin HEAD:main');
      await ensureRemote(`${SRV.prod}/gateway.git`);
      await api('POST', '/config-fetch', {});
      const unrelated = await until(async () => (await remote()).unrelated, 20000);
      await graph(undefined, head());
      await button('Join remote history…', toolbar()).click();
      await confirm('Join');
      const got = await until(async () => cgit('.', 'rev-parse HEAD~1') === tip, 30000);
      await ensureRemote();
      await inSync();
      return pass(unrelated && got, `unrelated=${unrelated} HEAD~1=${cgit('.', 'rev-parse HEAD~1')} want ${tip} ${await toastText()}`);
    });

    await check('Remote › Remove remote… › Cancel keeps the remote', async () => {
      const before = await remote();
      await open('Remote');
      await button('Remove remote…').click();
      await cancelModal();
      const r = await remote();
      return pass(before.configured && r.configured && r.uri === before.uri, `before ${before.uri} after ${r.configured} ${r.uri}`);
    });

    await check('Remote › Remove remote… (confirmed)', async () => {
      await open('Remote');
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
      await open('Credentials');
      await button('Edit', row(WRITER)).click();
      await defMenu().click();
      await menuItem('Create Override').click();
      await cancelModal();
      const after = await credDef('Dev');
      return pass(!before.includes('Dev') && !after.includes('Dev'), `defined ${before} → ${after}`);
    });

    await check('Credentials › Edit › ⋮ Create Override in Dev', async () => {
      await open('Credentials');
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
      await open('Credentials');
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
      await open('Credentials');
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

    await check('Graph (Combined) › checking out a branch switches every project', async () => {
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

    await check('Graph (Combined) › a project\'s search and commit detail see only that project, paths project-relative', async () => {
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

    await check('Graph (Combined) › right-click › Create tag here… on a project tags the gateway repository at that commit', async () => {
      const at = head();
      await graph(PA, at);
      await rowMenu(at, 'Create tag here…');
      await fillCreate(`web-comb-tag-${RUN}`, { message: 'combined tag', submit: 'Create tag' });
      const shown = await until(async () => (await rowLabels(at)).includes(`web-comb-tag-${RUN}`), 15000, 500);
      const t = { at: refAt('.', `refs/tags/web-comb-tag-${RUN}`), type: refType('.', `refs/tags/web-comb-tag-${RUN}`), own: onDisk(`projects/${PA}/.git`) };
      cgit('.', `tag -d web-comb-tag-${RUN}`);
      return pass(shown && t.at === at && t.type === 'tag' && !t.own, `label=${!!shown} tag=${JSON.stringify(t)} want ${at} ${await toastText()}`);
    });

    await check('Graph (Combined) › commit panel on a project commits only its ticked file; Revert… undoes it', async () => {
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

    await check('Graph (Combined) › Reset… on a project says it moves the whole gateway; Hard with another project\'s uncommitted change is refused in the dialog', async () => {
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

    await check('Graph (Combined) › Stash… on a project takes only its files (another project\'s edit stays); from that project the entry\'s Apply, Pop and Drop… are off; Pop puts it back', async () => {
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

    await check('Graph (Combined) › a project\'s toolbar says it acts on the gateway repository; Remote sync pushes it as writer', async () => {
      await inSync();
      await holiday();
      const local = head();
      await graph(PA, local);
      const said = await toolbar().getByText(/is in the gateway repository/).innerText().catch(() => '');
      const n = logLines().length;
      await toolbar().getByRole('button', { name: /^Remote sync/ }).click();
      await confirm('Push');
      const pushed = await until(async () => bareRev('dev', 'gateway', 'refs/heads/main') === local, 30000);
      const lines = newLog(n);
      return pass(said.includes(PA) && pushed && lines.some((l) => /-dev writer POST .*gateway.*git-receive-pack 200/.test(l)),
        `said "${said}"; remote main=${bareRev('dev', 'gateway', 'refs/heads/main')} want ${local} ${await toastText()}`);
    });

    await check('Graph (Combined) › Conflicts › toolbar Pull on a project refused with the file; Pull and resolve conflicts… lists the project\'s resource project-relative; Take ours and Finish merge commit the gateway repository as the signed-in user', async () => {
      await inSync();
      const PC = `projects/${PA}/${CODE}`;
      const code0 = cgit('.', `show HEAD:${PC}`) + '\n';
      const tip = remoteFiles('dev', 'gateway', { [PC]: code0 + `# theirs ${RUN}\n` }, `web comb theirs ${RUN}`);
      const ours = commitFiles('.', { [PC]: code0 + `# ours ${RUN}\n` }, `web comb ours ${RUN}`);
      await api('POST', '/config-fetch', {});
      await graph(PA, ours);
      const { said, listed } = await pullToResolve(toolbar().getByRole('button', { name: /^Pull/ }));
      const rows = await conflicts().locator('li[data-path]').evaluateAll((els) => els.map((e) => e.dataset.path).join(','));
      const took = await takeSide('ignition/script-python/util', 'Take ours');
      await button('Finish merge', conflicts()).click();
      const { h: m } = await movedOff('.', ours);
      const done = m ? { parents: parentsOf('.', m).join(',') === `${ours},${tip}`, meta: metaOf('.', m),
        code: dexec(`cat ${DATA}/${PC}`).split('\n').includes(`# ours ${RUN}`) && !dexec(`cat ${DATA}/${PC}`).split('\n').includes(`# theirs ${RUN}`) } : {};
      await inSync();
      return pass(said && said.includes(PC) && listed && rows === 'ignition/script-python/util' && took && m && done.parents && done.meta === 'admin|Merge origin/main' && done.code,
        `said "${(said || '').replace(/\n/g, ' ')}" listed=${listed} rows ${rows} took=${took} merge ${m} ${JSON.stringify(done)} ${await toastText()}`);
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
      await open('Remote');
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
      await open('Gateway history');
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

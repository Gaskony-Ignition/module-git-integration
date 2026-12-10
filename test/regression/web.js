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
  const { E, GW, SRV, BR, D, DATA, api, plat, ok, check, pass, until, sleep, rsh, cgit, dexec,
    remoteCommit, bareRev, logLines, events, project, topCommit, q } = h;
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

  // ── state helpers (routes and git, for set-up and for reading outcomes) ───────────────────────
  const status = async () => (await api('GET', '/status')).json;
  const remote = async () => (await api('GET', '/remote')).json;
  const creds = async () => (await api('GET', '/credentials')).json.credentials || [];
  const head = (rel = '.') => cgit(rel, 'rev-parse HEAD');
  const branchOf = (rel = '.') => cgit(rel, 'rev-parse --abbrev-ref HEAD');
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

    await check('Branches › Set the gateway remote opens Configure versioning', async () => {
      await open('Branches');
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
      const shown = await pg.locator('.gitcfg-diff-new').first().innerText({ timeout: 15000 }).catch(() => '');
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

    // ── Branches tab (gateway config) ──
    await check('Branches › Check out a branch only on the remote', async () => {
      remoteCommit('dev', 'gateway', 'git checkout -qb web-remote && echo r > config/zz-web-remote.txt && git add -A && git commit -qm "web remote branch"', 'git push -q origin web-remote');
      await api('POST', '/config-fetch', {});
      await open('Branches');
      await button('Check out', row('remote only')).click();
      await confirm('Switch');
      const got = await until(async () => branchOf() === 'web-remote' && onDisk('config/zz-web-remote.txt'), 30000);
      return pass(got, `branch=${branchOf()} ${await toastText()}`);
    });

    await check('Branches › Switch to this branch', async () => {
      if (branchOf() === 'main') await api('POST', '/branch-checkout', { repo: 'config', branch: 'web-remote' });
      await open('Branches');
      await button('Switch to this branch', row('origin/main')).click();
      await confirm('Switch');
      const got = await until(async () => branchOf() === 'main', 30000);
      return pass(got, `branch=${branchOf()} ${await toastText()}`);
    });

    await check('Branches › a branch label in the graph switches to it', async () => {
      await open('Branches');
      await pg.locator('button.gitcfg-ref', { hasText: /^web-remote$/ }).first().click();
      await confirm('Switch');
      const got = await until(async () => branchOf() === 'web-remote', 30000);
      await api('POST', '/branch-checkout', { repo: 'config', branch: 'main' });
      return pass(got, `branch=${branchOf()}`);
    });

    await check('Branches › Check out a branch with no history in common is refused and deletes nothing', async () => {
      // As a branch cut from an empty remote: switching the gateway to it made Ignition delete
      // every resource and the never-versioned users.json and config/local with them.
      const users = 'config/resources/core/ignition/user-source/default/users.json';
      const before = { users: onDisk(users), local: onDisk('config/local'), head: head() };
      remoteCommit('dev', 'gateway', 'git checkout -q --orphan web-orphan && git rm -rqf . && echo o > README.md && git add -A && git commit -qm "web orphan"', 'git push -q origin web-orphan');
      await api('POST', '/config-fetch', {});
      await open('Branches');
      await button('Check out', row('web-orphan')).click();
      await confirm('Switch');
      const refused = await pg.getByText(/shares no history/).first().waitFor({ timeout: 30000 }).then(() => true, () => false);
      const after = { users: onDisk(users), local: onDisk('config/local'), head: head(), branch: branchOf() };
      rsh(`git -C ${D}/dev/gateway.git branch -qD web-orphan`);
      await api('POST', '/config-fetch', {});
      return pass(refused && before.users && before.local && after.users && after.local
        && after.head === before.head && after.branch === 'main', `before=${JSON.stringify(before)} after=${JSON.stringify(after)} ${await toastText()}`);
    });

    await check('Branches › Delete a merged branch', async () => {
      cgit('.', 'branch -f web-merged HEAD');
      await open('Branches');
      await button('Delete', row('web-merged')).click();
      await confirm('Delete');
      const gone = await until(async () => cgit('.', 'branch --list web-merged') === '', 20000);
      return pass(gone, 'web-merged still there');
    });

    await check('Branches › Delete anyway removes an unmerged branch', async () => {
      const tree = cgit('.', 'rev-parse HEAD^{tree}');
      const c = cgit('.', `commit-tree ${tree} -p HEAD -m "web unmerged"`);
      cgit('.', `branch -f web-unmerged ${c}`);
      await open('Branches');
      await button('Delete', row('web-unmerged')).click();
      await confirm('Delete');
      await modal().getByText('Delete web-unmerged anyway?').waitFor({ timeout: 15000 });
      const still = cgit('.', 'branch --list web-unmerged') !== '';
      await confirm('Delete anyway');
      const gone = await until(async () => cgit('.', 'branch --list web-unmerged') === '', 20000);
      return pass(still && gone, `kept after first ask=${still} gone=${gone}`);
    });

    await check('Branches › Merge this branch in', async () => {
      await inSync();
      const tip = remoteCommit('dev', 'gateway', 'git checkout -qb web-feature && echo m > config/zz-web-merge.txt && git add -A && git commit -qm "web feature"', 'git push -q origin web-feature');
      await api('POST', '/config-fetch', {});
      await open('Branches');
      await choose(pg, 'Merge into main from', 'origin/web-feature');
      await button('Merge this branch in').click();
      const got = await until(async () => onDisk('config/zz-web-merge.txt'), 30000);
      const anc = rsh(`docker exec -u 2003 ${E.CONTAINER} git -c safe.directory='*' -C ${DATA} merge-base --is-ancestor ${tip} HEAD && echo y || echo n`);
      return pass(got && anc === 'y' && branchOf() === 'main', `file=${got} ancestor=${anc} ${await toastText()}`);
    });

    await check('Branches › Open pull request opens the host\'s compare page', async () => {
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
      await open('Branches');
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

    await check('Branches › Set up pull request status opens Credentials', async () => {
      await open('Branches');
      await pg.getByRole('button', { name: 'Set up pull request status' }).click();
      return pass(await until(async () => tabSelected('Credentials'), 5000, 300), 'Credentials tab not selected');
    });

    await check('Branches › ? shows the branch actions help', async () => {
      await open('Branches');
      await pg.getByRole('button', { name: 'About branch actions' }).click();
      return pass(await pg.getByText(/is not a branch switcher/).first().isVisible(), 'help not shown');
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

    await check('Projects › Branches › Set this project\'s remote opens its Edit drawer', async () => {
      await open('Projects');
      await button('Branches', row(PB)).click();
      await button('Set this project\'s remote', drawer()).click();
      const d = drawer();
      const ok2 = await d.getByLabel('Remote URL', { exact: true }).waitFor({ timeout: 10000 }).then(() => true, () => false);
      return pass(ok2 && await d.getByRole('heading', { name: PB, exact: true }).isVisible(), 'Edit drawer for the project not open');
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
      const p = await until(async () => { const x = await project(PA); return x && x.versioned ? x : null; }, 60000);
      const lines = newLog(n);
      return pass(p && p.remoteUrl === `${SRV.dev}/example-a.git` && p.credentialId === id.writer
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

    await check('Projects › Branches › switch the project\'s branch', async () => {
      cgit(`projects/${PA}`, 'branch -f web-pb HEAD');
      await open('Projects');
      await button('Branches', row(PA)).click();
      await button('Switch to this branch', drawer().locator('tr').filter({ hasText: 'web-pb' })).click();
      await confirm('Switch');
      const got = await until(async () => branchOf(`projects/${PA}`) === 'web-pb', 30000);
      await api('POST', '/branch-checkout', { project: PA, branch: 'main' });
      return pass(got, `branch=${branchOf(`projects/${PA}`)} ${await toastText()}`);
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
      for (const f of ['pushAllowed', 'forcePushAllowed', 'designerCommit', 'branchSwitch', 'layoutSwitch', 'delivery_replace']) await box(f).uncheck();
      for (const f of ['pullFastForwardOnly', 'allowInsecureRemotes']) await box(f).check();
      await box('commitQuietSeconds').fill('7');
      await box('githubHosts').fill('github.com, ghe.example.com');
      await box('allowedRemoteHosts').fill(`${BR}, *.example.com`);
      await button('Save Changes').click();
      const d = await until(async () => { const j = (await api('GET', '/definition?type=policy&collection=core')).json; return j.commitQuietSeconds === 7 ? j : null; }, 20000);
      const s = await status();
      await api('POST', '/policy', {});
      const want = d && d.pushAllowed === false && d.forcePushAllowed === false && d.designerCommit === false && d.branchSwitch === false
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
      await button('Dismiss').click();
      const gone = await until(async () => (await api('GET', '/ignored-changes')).json.count === 0, 20000);
      await api('POST', '/ignore', { exclude: [], include: [HOL(name)] });
      return pass(listed && onTab && gone, `listed=${listed} tab=${onTab} dismissed=${gone}`);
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
    await check('Credentials › Edit › ⋮ Create Override in Dev', async () => {
      await open('Credentials');
      await button('Edit', row(WRITER)).click();
      await drawer().locator('[data-label="Resource definitions"], #gitcfg-definition-menu').first().click();
      await menuItem('Create Override').click();
      await confirm('Create Override');
      const got = await until(async () => (await credDef('Dev')).includes('Dev'), 20000);
      return pass(got, `defined=${await credDef('Dev')} ${await toastText()}`);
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

    await check('Branches (Combined) › checking out a branch switches every project', async () => {
      await inSync();
      remoteCommit('dev', 'gateway', `git checkout -qb web-comb && printf "def hello():\\n\\treturn 'web-comb'\\n" > projects/${PA}/${h.CODE} && git commit -qam "web comb"`, 'git push -q origin web-comb');
      await api('POST', '/config-fetch', {});
      await open('Branches');
      await button('Check out', row('remote only')).click();
      await confirm('Switch');
      const got = await until(async () => branchOf() === 'web-comb' && dexec(`cat ${DATA}/projects/${PA}/${h.CODE}`).includes('web-comb'), 30000);
      await api('POST', '/branch-checkout', { repo: 'config', branch: 'main' });
      return pass(got, `branch=${branchOf()} ${await toastText()}`);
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
      return pass(had && gone, `before=${had} after=${(await remote()).configured} ${await toastText()}`);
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

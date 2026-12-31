// The `designer` phase: the real Ignition Designer (8.3, Swing) in the designer-drive container,
// opened on this run's gateway. Every check clicks or types into the Designer itself with xdotool
// (real X input) and then looks for the result where it lands: the project's repository in the
// gateway container, the suite's git servers, files on disk, or the gateway's records. Routes and
// git are used only to set a check up or to read its outcome.
//
// Finding things: designer-probe/Probe.java is a Java agent loaded into the Designer that reports
// where each window, button, table row, list item, tab and Project Browser row is on screen and
// what it says. It reads; it never presses anything. Each click goes to the place it reports.
//
// Run alone on a fresh gateway: run.sh <rig-name> --only designer (any rig; --local only when every rig is full). Needs the designer-drive
// container (ignition-designer-web) up, with a Designer runtime already cached from any 8.3.10
// gateway. DESIGNER_DRIVE=<skill tool dir> picks the login.sh to use.
// The container on another Docker engine (this machine too loaded for the UI's timings):
// DESIGNER_DOCKER_HOST=ssh://win-host sends every container command there, and
// DESIGNER_FORWARD_SSH=win-host forwards an oci rig's gateway onto that host for it.
const fs = require('fs');
const path = require('path');
const { spawnSync } = require('child_process');

module.exports = (h) => {
  const { E, GW, SRV, BR, D, DATA, srv, fromSrv, api, plat, call, session, ok, check, pass, until, sleep, rsh, cgit, dexec,
    remoteCommit, bareRev, logLines, project } = h;
  const C = E.DESIGNER_CONTAINER || 'ignition-designer-web';
  const TOOL = E.DESIGNER_DRIVE || '/Home-Claude/ignition-claude-toolkit/plugins/ignition/skills/designer-drive/tool';
  const PROBE_PORT = 47999;
  const RUN = E.DZ_RUN || Date.now().toString(36).slice(-5);
  const P = (base) => `Dz${base}_${RUN}`;
  // designer-ssh/ssh first on PATH: that engine's docker commands and the gateway forward ride an
  // ssh connection of their own (why: its header).
  const DENV = E.DESIGNER_DOCKER_HOST
    ? { ...process.env, DOCKER_HOST: E.DESIGNER_DOCKER_HOST, PATH: `${path.join(__dirname, 'designer-ssh')}:${process.env.PATH}` }
    : process.env;

  // ── the container and X ────────────────────────────────────────────────────────────────────
  function dk(args, input) {
    const r = spawnSync('docker', args, { input, encoding: 'utf8', maxBuffer: 64 << 20, env: DENV });
    if (r.status !== 0) throw new Error(`docker ${args.slice(0, 4).join(' ')}: ${(r.stderr || r.stdout || '').slice(0, 300)}`);
    return (r.stdout || '').trim();
  }
  let xauth;
  function xenv() {
    if (!xauth) {
      xauth = dk(['exec', C, 'sh', '-c',
        'for f in /config/.XDG/Xauthority /config/.Xauthority; do [ -s "$f" ] && { echo "$f"; break; }; done']);
    }
    return ['-u', 'abc', '-e', 'DISPLAY=:1', '-e', 'HOME=/config', '-e', `XAUTHORITY=${xauth}`];
  }
  const xdo = (...args) => dk(['exec', ...xenv(), C, 'xdotool', ...args.map(String)]);
  const nap = (ms) => Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, ms);
  // Before every mouse press: nothing in front of the point that would take it instead. A click
  // sent while a progress dialog is up, or while a modal it does not land in is showing, is
  // swallowed or hits the wrong thing. Waits on what the probe reports; throws, naming what was in
  // the way, if it never clears. (Focus is left to the callers' activate: raising the window
  // under the point from here put the main frame over a non-modal dialog being clicked.)
  function clickReady(x, y) {
    const end = Date.now() + 30000;
    let why = '';
    while (Date.now() < end) {
      let ws = null;
      try { ws = windows(); } catch (e) { why = e.message; }
      if (ws) {
        const inside = (w) => x >= w.x && x < w.x + w.w && y >= w.y && y < w.y + w.h;
        const busy = ws.find((w) => /InitProgressDialog/.test(w.cls));
        const modals = ws.filter((w) => w.modal);
        if (busy) why = `progress dialog ${busy.cls}`;
        else if (modals.length && !modals.some(inside)) why = `modal ${modals.map((w) => w.title).join(',')} in front`;
        else return;
      }
      nap(200);
    }
    throw new Error(`click at ${x},${y} never clear: ${why}`);
  }
  const click = (x, y) => { clickReady(x, y); xdo('mousemove', x, y, 'click', '1'); };
  const dblclick = (x, y) => { clickReady(x, y); xdo('mousemove', x, y, 'click', '--repeat', '2', '--delay', '120', '1'); };
  const rclick = (x, y) => { clickReady(x, y); xdo('mousemove', x, y, 'click', '3'); };
  const key = (k) => xdo('key', '--', k);
  const type = (text) => xdo('type', '--delay', '30', '--', text);
  // A password or key reaches xdotool on stdin, never in argv (a key's newlines type as Return).
  const typeSecret = (text) => dk(['exec', '-i', ...xenv(), C, 'xdotool', 'type', '--delay', '20', '--file', '-'], text);
  const wm = (...args) => spawnSync('docker', ['exec', ...xenv(), C, 'wmctrl', ...args], { encoding: 'utf8', env: DENV });
  // A window's X id by its exact title; null when there is none. wmctrl finds a title by reading every
  // window the window manager lists, and fails on one that is gone but still listed (openbox can keep one
  // for the rest of the session), so it is only ever given an id.
  const winId = (title) => (spawnSync('docker', ['exec', ...xenv(), C, 'xdotool', 'search', '--onlyvisible', '--name', exact(title)],
    { encoding: 'utf8', env: DENV }).stdout || '').trim().split('\n').pop() || null;
  // Raise a window by its title before clicking in it, so a click never lands on another. Callers pass a
  // window's exact title or a pattern for it (rowMenu, choose, menu); a pattern is first matched to the
  // open window it names.
  const activate = (title) => {
    if (!title) return;
    let t = title;
    try {
      const ws = windows();
      if (!ws.some((w) => w.title === title)) t = (ws.find((w) => new RegExp(title).test(w.title)) || {}).title || title;
    } catch (e) { /* probe busy: try the title as given */ }
    const id = winId(t);
    if (id) wm('-i', '-a', id);
  };
  const closeWin = (title) => { const id = winId(title); if (id) wm('-i', '-c', id); };

  // ── the probe ──────────────────────────────────────────────────────────────────────────────
  function probe(...args) {
    const line = args.map((a) => String(a ?? '')).join('\t');
    const out = dk(['exec', '-i', C, 'bash', '-c', `exec 3<>/dev/tcp/127.0.0.1/${PROBE_PORT}; cat >&3; cat <&3`], line + '\n');
    const j = JSON.parse(out);
    if (j && j.error) throw new Error('probe: ' + j.error);
    return j;
  }
  const windows = () => probe('windows');
  // The README's Designer pictures (shots.sh --designer): with SHOTS naming a folder, a region of the
  // Designer's screen is saved there as <file>, taken from inside the check that sets its state up.
  // Off without SHOTS; never fails a check.
  function shotRegion(file, x, y, w, h) {
    if (!E.SHOTS) return;
    try {
      fs.mkdirSync(E.SHOTS, { recursive: true });
      const r = [x, y, w, h].map((n) => Math.max(0, Math.round(n))).join(',');
      dk(['exec', ...xenv(), C, 'scrot', '-o', '-z', '-a', r, '/tmp/dz-shot.png']);
      const out = spawnSync('docker', ['cp', `${C}:/tmp/dz-shot.png`, path.join(E.SHOTS, file)], { env: DENV, encoding: 'utf8' });
      if (out.status !== 0) throw new Error(out.stderr);
      console.log(`  shot ${file}`);
    } catch (e) { console.log(`  shot ${file} failed: ${String(e.message).slice(0, 200)}`); }
  }
  // The Commit panel's Discard Changes with Reset and undo off (CommitPanel.discardItem, PolicyGate.refusals).
  const DISCARD_OFF = /^Discard Changes \(off (on this gateway|in [^)]+)\)$/;
  const esc = (s) => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  const exact = (s) => `^${esc(s)}$`;
  const find = (win, cls, text = '', tip = '') => probe('find', win, cls, text, tip);
  async function waitFor(fn, ms = 20000, what = 'condition', step = 400) {
    const end = Date.now() + ms;
    let last;
    while (Date.now() < end) {
      // An empty list (a find() with no match) is not there yet.
      try { last = await fn(); if (last && !(Array.isArray(last) && !last.length)) return last; } catch (e) { last = null; }
      await sleep(step);
    }
    throw new Error(`timed out waiting for ${what}`);
  }
  const hasWin = (re) => windows().find((w) => new RegExp(re).test(w.title));
  const waitWin = (re, ms = 20000) => waitFor(() => hasWin(re), ms, `window ${re}`);
  const waitGone = (re, ms = 20000) => waitFor(() => !hasWin(re), ms, `window ${re} to close`);
  // One showing, enabled component; clicked in its middle.
  async function comp(win, cls, text = '', tip = '', ms = 15000) {
    return waitFor(() => find(win, cls, text, tip).find((c) => c.showing && c.enabled && c.w > 0), ms,
      `${cls} ${text || tip} in ${win}`);
  }
  const centre = (c) => [Math.round(c.x + Math.min(c.w, c.visW || c.w) / 2), Math.round(c.y + Math.min(c.h, c.visH || c.h) / 2)];
  async function press(win, text, { cls = 'AbstractButton', tip = '' } = {}) {
    const c = await comp(win, cls, text ? exact(text) : '', tip);
    activate(c.window);
    click(...centre(c));
    await sleep(500);
    return c;
  }
  const pressTip = (win, tip) => press(win, '', { tip: exact(tip) });
  // A JOptionPane: its button by label.
  async function answer(title, button) {
    await waitWin(exact(title));
    return press(exact(title), button);
  }
  const texts = (win) => probe('texts', win);
  const tables = (win) => probe('tables', win);
  async function typeInto(win, cls, idx, text) {
    const f = await waitFor(() => find(win, cls).filter((c) => c.showing)[idx], 10000, `${cls}#${idx} in ${win}`);
    activate(f.window);
    click(...centre(f));
    key('ctrl+a');
    if (text) type(text);
  }

  const tabsOf = (win) => probe('tabs', win);
  const lists = (win) => probe('lists', win);
  const combos = (win) => probe('combos', win);
  const trees = (win) => probe('trees', win);
  // A table by its column names, e.g. '|Resource|Type'.
  const tableWith = (win, cols) => tables(win).find((t) => t.columns.map((c) => c.name).join('|') === cols);
  const cell = (t, row, colName) => row.cells[t.columns.findIndex((c) => c.name === colName)];
  const colX = (t, colName) => { const c = t.columns.find((x) => x.name === colName); return c.x + Math.min(40, Math.round(c.w / 2)); };
  // A right-click on a row, then the menu item: popup menus are their own untitled windows or sit
  // in the owner's layered pane, so the item is looked for in every window.
  async function rowMenu(win, x, y, item) {
    activate(win);
    rclick(x, y);
    // A popup menu item: not a menu bar's JMenu of the same name (the Designer has an Edit menu).
    const m = await waitFor(() => find('', 'JMenuItem', exact(item)).find((c) => c.showing && c.enabled && c.cls !== 'JMenu'),
      8000, `menu item ${item}`);
    click(...centre(m));
    await sleep(500);
    return m;
  }
  // A combo box's item, picked from its open list with the mouse.
  async function choose(win, comboIdx, itemRe) {
    // A card just shown can still be laying out: a combo read mid-layout sits where another
    // control lands, so wait until it is in the same place on two looks.
    let last = null;
    const cb = await waitFor(() => {
      const c = combos(win)[comboIdx];
      const same = c && last && c.x === last.x && c.y === last.y && c.w === last.w;
      last = c;
      return same && c;
    }, 10000, `combo ${comboIdx} in ${win}`);
    activate(win);
    click(cb.x + Math.round(cb.w / 2), cb.y + Math.round(cb.h / 2));
    const it = await waitFor(() => {
      for (const l of lists('')) {
        const i = l.items.find((x) => new RegExp(itemRe).test(x.text) && x.y > cb.y);
        if (i) return i;
      }
      return null;
    }, 10000, `combo item ${itemRe}`);
    click(it.x, it.y);
    await sleep(400);
    return waitFor(() => new RegExp(itemRe).test(combos(win)[comboIdx].selected) && combos(win)[comboIdx], 5000, `combo set to ${itemRe}`);
  }
  // A menu bar path, e.g. ['File', 'Update Project'].
  async function menu(win, ...items) {
    activate(win);
    for (let i = 0; i < items.length; i++) {
      const c = await comp(i === 0 ? win : '', i === 0 ? 'JMenu' : 'JMenuItem|JMenu', `^${esc(items[i])}`);
      click(...centre(c));
      await sleep(500);
    }
  }

  // ── the Designer session ───────────────────────────────────────────────────────────────────
  // The gateway's address as the container reaches it, and any ssh forward that takes (designer-reach.js).
  const { designerUrl, cancelForwards } = require('./designer-reach.js')({ E, GW, C, DENV });
  let gwForDesigner;
  let user = 'admin';
  let mainTitle;
  function buildProbe() {
    const out = path.join(E.STATE_DIR, 'dprobe');
    const jar = path.join(out, 'dprobe.jar');
    fs.rmSync(out, { recursive: true, force: true });
    fs.mkdirSync(path.join(out, 'c'), { recursive: true });
    const src = path.join(__dirname, 'designer-probe', 'Probe.java');
    let r = spawnSync('javac', ['--release', '17', '-encoding', 'UTF-8', '-d', path.join(out, 'c'), src], { encoding: 'utf8' });
    if (r.status !== 0) throw new Error('probe compile: ' + r.stderr.slice(0, 400));
    fs.writeFileSync(path.join(out, 'manifest'), 'Premain-Class: dprobe.Probe\nAgent-Class: dprobe.Probe\n');
    r = spawnSync('jar', ['cfm', jar, path.join(out, 'manifest'), '-C', path.join(out, 'c'), '.'], { encoding: 'utf8' });
    if (r.status !== 0) throw new Error('probe jar: ' + r.stderr.slice(0, 400));
    return jar;
  }
  // Starts the Designer the way the launcher does (same JVM, classpath and flags, read off a
  // launcher-started Designer), plus the probe agent, without clicking through the launcher.
  async function launch(newLayouts) {
    dk(['exec', '-u', 'abc', C, 'sh', '-c', 'pkill -f [B]ootstrapSwing; true']);
    await sleep(2000);
    // The window manager can go on listing a window of the last Designer that is gone (winId says more), and
    // login.sh, which waits for its window in that list, then never sees one. Started afresh it lists what is there.
    if (wm('-l').status !== 0) {
      dk(['exec', ...xenv(), C, 'openbox', '--restart']);
      await waitFor(() => wm('-l').status === 0, 10000, 'the window list after openbox --restart');
    }
    // The Designer keeps each workspace's panels in ~/.ignition/<workspace>.layout from one session to the next.
    if (newLayouts) dk(['exec', '-u', 'abc', C, 'sh', '-c', 'rm -f /config/.ignition/*.layout']);
    const jar = buildProbe();
    dk(['exec', '-u', 'abc', C, 'mkdir', '-p', '/config/dprobe']);
    dk(['cp', '-q', jar, `${C}:/config/dprobe/dprobe.jar`]);
    dk(['exec', '-u', '0', C, 'chown', 'abc:abc', '/config/dprobe/dprobe.jar']);
    const info = spawnSync('curl', ['-s', '-m6', GW + '/system/gwinfo'], { encoding: 'utf8' }).stdout;
    const rt = (/RuntimeVersion=([^;]+)/.exec(info) || [])[1];
    const java = `/config/.ignition/cache/resources/runtimes/${rt}/bin/java`;
    const lc = dk(['exec', C, 'sh', '-c', 'ls -t /config/.ignition/cache/resources/platform/launchclient.jar/*/launchclient.jar 2>/dev/null | head -1']);
    if (!lc || !dk(['exec', C, 'sh', '-c', `test -x ${java} && echo y || true`])) {
      throw new Error(`no cached Designer runtime ${rt} or launch client: open any 8.3 Designer once from the launcher`);
    }
    const opens = ['java.desktop/java.awt', 'java.desktop/java.awt.event', 'java.desktop/javax.swing',
      'java.desktop/javax.swing.tree', 'java.desktop/javax.swing.plaf', 'java.desktop/javax.swing.plaf.basic',
      'java.desktop/javax.swing.plaf.synth', 'java.base/java.lang', 'java.base/java.util'].map((m) => `--add-opens=${m}=ALL-UNNAMED`);
    const exportsList = ['java.desktop/com.apple.eawt', 'java.desktop/com.sun.java.swing.plaf.windows', 'java.desktop/sun.awt',
      'java.desktop/sun.awt.image', 'java.desktop/sun.awt.shell', 'java.desktop/sun.awt.windows', 'java.desktop/sun.swing',
      'java.desktop/sun.swing.plaf.synth', 'java.desktop/sun.swing.table', 'java.desktop/sun.print',
      'java.base/sun.security.action'].map((m) => `--add-exports=${m}=ALL-UNNAMED`);
    const argv = [java, `-javaagent:/config/dprobe/dprobe.jar=${PROBE_PORT}`, '-classpath', lc,
      `-Dignition.gateway.addr.0=${gwForDesigner}`, `-Dignition.launchts=${Date.now()}`,
      '-Dignition.main=com.inductiveautomation.ignition.designer.DesignerStartupHook', '-Dignition.edition=',
      '-Dignition.plugins=', '-Xms128M', '-Xmx1024M', '-Dignition.memory.init=128M', '-Dignition.memory.max=1024M',
      ...opens, ...exportsList, '-Dsun.java2d.d3d=false', '-Dsun.java2d.noddraw=false', '-Dignition.screen=0',
      '-Dignition.scope=D', 'com.inductiveautomation.ignition.client.launch.BootstrapSwing'];
    dk(['exec', '-d', ...xenv(), '-w', '/config', C, 'sh', '-c', 'exec "$@" > /tmp/designer-under-test.log 2>&1', 'sh', ...argv]);
    await waitFor(() => { try { return probe('ping').ok; } catch (e) { return false; } }, 60000, 'the probe');
  }
  // login.sh reads a 0600 credentials file; this run's admin password goes only into that file.
  function loginFiles() {
    const dir = path.join(E.STATE_DIR, 'designer-login');
    fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
    const creds = path.join(dir, 'creds');
    fs.writeFileSync(creds, `gw.user=${user}\ngw.password=${E.GW_PASS}\n`, { mode: 0o600 });
    fs.chmodSync(creds, 0o600);
    const cfg = path.join(dir, 'config.json');
    fs.writeFileSync(cfg, JSON.stringify({ scan_credentials_file: creds, designer_web: { container: C,
      gateways: [{ name: 'gateway-under-test', url: gwForDesigner, credentials_stanza: 'gw' }] } }), { mode: 0o600 });
    return cfg;
  }
  // newLayouts: every workspace opens as in a Designer never used before.
  async function openProject(name, { newLayouts } = {}) {
    if (E.DZ_REUSE) {
      // Development only: carry on in a Designer an earlier run left open on this project.
      try {
        const w = hasWin(`^${esc(name)} - .*Ignition Designer$`);
        if (w) { mainTitle = w.title; return; }
      } catch (e) { /* no probe: launch */ }
    }
    gwForDesigner = gwForDesigner || designerUrl();
    await launch(newLayouts);
    const r = spawnSync('bash', [path.join(TOOL, 'login.sh'), 'gateway-under-test'],
      { env: { ...DENV, DESIGNER_CONFIG: loginFiles(), DESIGNER_CONTAINER: C }, encoding: 'utf8', timeout: 300000 });
    if (r.status !== 0) throw new Error('login.sh: ' + (r.stderr || r.stdout).slice(0, 300));
    await waitWin('Open/Create Project', 60000);
    await pickProject(name);
    const w = await waitWin(`^${esc(name)} - .*Ignition Designer$`, 240000);
    mainTitle = w.title;
    // The module's status bar is built once the gateway has answered.
    await waitFor(() => find(exact(mainTitle), 'JButton', '', 'Manage Git Credentials').length, 90000, 'the Git status bar');
    // A dock frame an earlier session left floating (the Translation Manager, say) covers the
    // middle of the screen; put it away.
    for (const b of find('class:DialogFloatingContainer', 'AbstractButton', '', '^Close$').filter((x) => x.w > 0 && x.visW > 0)) {
      click(...centre(b));
      await sleep(300);
    }
    activate(mainTitle);
  }
  // Open/Create Project lists the gateway's projects in a table; a double-click on a row opens it.
  async function pickProject(name) {
    const row = await waitFor(() => {
      const t = tables('Open/Create Project')[0];
      const col = t && t.columns.findIndex((c) => c.name === 'Name');
      const r = t && t.rows.find((x) => x.cells[col] === name);
      return r && { x: t.columns[col].x + 40, y: r.y };
    }, 60000, `${name} in Open/Create Project`);
    dblclick(row.x, row.y);
  }


  // ── state helpers (git, files and routes: for set-up and for reading outcomes) ─────────────
  const MAIN = () => exact(mainTitle);
  const PC = P('C');
  const PL = P('L');
  const g = (p, args) => cgit(`projects/${p}`, args);
  const gq = (p, args) => { try { return g(p, args); } catch (e) { return ''; } };
  const headOf = (p) => gq(p, 'rev-parse HEAD');
  const branchOf = (p) => gq(p, 'rev-parse --abbrev-ref HEAD');
  const fileOf = (p, rel) => dexec(`cat '${DATA}/projects/${p}/${rel}' 2>/dev/null || true`);
  const exists = (p, rel) => dexec(`test -e '${DATA}/projects/${p}/${rel}' && echo y || echo n`) === 'y';
  function writeFile(p, rel, content) {
    const b64 = Buffer.from(content).toString('base64');
    dexec(`mkdir -p "$(dirname '${DATA}/projects/${p}/${rel}')" && echo ${b64} | base64 -d > '${DATA}/projects/${p}/${rel}' && chown -R 2003:2003 '${DATA}/projects/${p}'`);
  }
  const CODE = 'ignition/script-python/util/code.py';
  const CSS = 'com.inductiveautomation.perspective/stylesheet/stylesheet.css';
  const VIEW = 'com.inductiveautomation.perspective/views/Main/view.json';
  const creds = async () => (await api('GET', '/credentials')).json.credentials || [];
  const credLike = (list, re) => list.find((c) => re.test(JSON.stringify(c)));
  function bareRepo(server, name) {
    srv(`cd ${D} && rm -rf ${server}/${name}.git && git init -q --bare -b main ${server}/${name}.git && git -C ${server}/${name}.git config http.receivepack true && chmod -R a+rwX ${server}/${name}.git`);
  }
  const newLog = (n) => logLines().slice(n);
  // A branch tip on a server's bare repository, '' when the branch is not there (bareRev echoes
  // the ref name back for a missing branch).
  const tip = (server, name, branch) => srv(`git -C ${D}/${server}/${name}.git rev-parse --verify -q refs/heads/${branch} || true`);
  const only = E.DZ_ONLY ? new RegExp(E.DZ_ONLY) : null;
  // DZ_STOP (development only): end the phase after the first check it matches, leaving the
  // Designer and the projects as they are, to look at.
  const stop = E.DZ_STOP ? new RegExp(E.DZ_STOP) : null;
  // keep: a window the next check goes on in, left open when this one passes.
  const dz = async (name, fn, { keep } = {}) => {
    if (only && !only.test(name)) return;
    // Keeps the suite's own gateway session alive: the default identity provider ends a session idle
    // for 30 min (sessionInactivityTimeout), and most checks here act through the Designer and docker
    // only, so on a slow run the session lapsed and every later route call got 401. A platform
    // request every minute kept a session alive past 32 min; one left idle 31 min got 401.
    await plat('GET', '/projects/list').catch(() => {});
    let passed = false;
    // On a failure, the last mouse presses the Designer received (where each landed), from the probe.
    // and the windows then open.
    const lastClicks = () => {
      try {
        return ' clicks=' + JSON.stringify(probe('clicks').slice(-5)) + ' windows=' + JSON.stringify(windows().map((w) => w.title));
      } catch (e) { return ''; }
    };
    await check(name, async () => {
      try {
        const r = await fn();
        passed = !!(r && r.pass);
        return r && !r.pass ? { ...r, detail: (r.detail || '') + lastClicks() } : r;
      } catch (e) {
        e.message += lastClicks();
        throw e;
      } finally {
        // A check that failed half way leaves its dialogs open; the next one starts clean. Closing
        // Merge Conflicts asks Abort merge, whose modal prompt then takes every click: it opens
        // after the close, so it is waited for and answered, ending the merge.
        let closedMerge = false;
        for (const w of windows()) {
          if (!w.title || w.title === mainTitle || /Ignition Designer$/.test(w.title)) continue;
          if (passed && keep && keep.test(w.title)) continue;
          if (w.title === 'Merge Conflicts') closedMerge = true;
          closeWin(w.title);
        }
        if (closedMerge && await waitWin('^Abort merge$', 5000).catch(() => null)) {
          await press('^Abort merge$', 'Yes').catch(() => {});
          await waitGone('^Merge Conflicts$', 30000).catch(() => {});
        }
      }
    });
    if (stop && stop.test(name)) throw new Error(`stopped after "${name}" (DZ_STOP)`);
  };

  // Status bar, panels and their parts.
  const statusTip = (tip) => press(MAIN(), '', { cls: 'JButton', tip: exact(tip) });
  async function dockTab(title) {
    // Straight after Init the module rebuilds the dock frames, and a click landing mid-rebuild
    // selects nothing; the rebuilt tab can also sit elsewhere, so it is looked up again each time.
    let t, sel = null;
    for (let i = 0; i < 3 && !sel; i++) {
      t = await waitFor(() => tabsOf(MAIN()).find((x) => x.title === title), 30000, `dock tab ${title}`);
      activate(mainTitle);
      click(t.x, t.y);
      sel = await waitFor(() => tabsOf(MAIN()).find((x) => x.title === title && x.selected), 4000, `tab ${title} selected`).catch(() => null);
    }
    if (!sel) throw new Error(`dock tab ${title} never selected: ${JSON.stringify(tabsOf(MAIN()))}`);
    await sleep(600);
    return t;
  }
  // The Project Browser's rows (its tree carries the module's renderer once the project is versioned), and a
  // click down to one, opening each on the way.
  const browserRows = () => (trees(MAIN()).find((t) => /Wrapper/.test(t.renderer) || t.rows.some((r) => r.text === 'Perspective')) || { rows: [] }).rows;
  async function reveal(...labels) {
    await dockTab('Project');
    for (const l of labels) {
      const r = await waitFor(() => browserRows().find((x) => x.text === l), 10000, `tree row ${l}`);
      if (!r.expanded) { activate(mainTitle); click(r.x, r.y); key('Right'); await sleep(500); }
    }
  }
  // A click on one of its rows, which opens that row's workspace.
  async function openWorkspace(label) {
    await dockTab('Project');
    const r = await waitFor(() => browserRows().find((x) => x.text === label), 10000, `tree row ${label}`);
    activate(mainTitle);
    click(r.x, r.y);
  }
  const changesTable = () => tableWith(MAIN(), '|Resource|Type');
  const historyTable = () => tableWith(MAIN(), 'Message|Author|Refs');
  const changeRow = (re) => { const t = changesTable(); return t && t.rows.find((r) => re.test(cell(t, r, 'Resource'))); };
  const historyRow = (re) => { const t = historyTable(); return t && t.rows.find((r) => re.test(cell(t, r, 'Message'))); };
  // The probe lists every row, scrolled out of sight or not. A click at the y of a row below the
  // viewport lands on what is drawn there, the dock's tab strip, where a double-click floats the
  // Project Browser and History is no longer shown. The table is wheeled until the row is in view.
  async function historyRowInView(re) {
    await waitFor(() => historyRow(re), 10000, `history row ${re}`);
    for (let i = 0; i < 60; i++) {
      const t = historyTable();
      const r = t && t.rows.find((x) => re.test(cell(t, x, 'Message')));
      if (!r) throw new Error(`history row ${re} gone`);
      const top = t.visY + 8, bottom = t.visY + t.visH - 8;
      if (r.y >= top && r.y <= bottom) return { t, r };
      activate(mainTitle);
      xdo('mousemove', t.visX + Math.round(t.visW / 2), t.visY + Math.round(t.visH / 2), 'click', r.y > bottom ? '5' : '4');
      await sleep(200);
    }
    throw new Error(`history row ${re} never scrolled into view`);
  }
  async function messageArea() {
    const amend = await comp(MAIN(), 'JCheckBox', '^Amend last commit$');
    const areas = find(MAIN(), '^JTextArea ').filter((a) => a.showing && a.y < amend.y && a.x <= amend.x + 20 && a.x + a.w >= amend.x);
    areas.sort((a, b) => b.y - a.y);
    if (!areas.length) throw new Error('no commit message area');
    return areas[0];
  }
  async function typeMessage(text) {
    const a = await messageArea();
    activate(mainTitle);
    click(...centre(a));
    key('ctrl+a');
    key('BackSpace');
    type(text);
  }
  async function tick(re) {
    const t = changesTable();
    const r = t.rows.find((x) => re.test(cell(t, x, 'Resource')));
    if (!r) throw new Error('no change row ' + re);
    if (!r.cells[0]) { activate(mainTitle); click(t.columns[0].x + Math.round(t.columns[0].w / 2), r.y); }
    await waitFor(() => changeRow(re).cells[0], 5000, 'row ticked');
  }
  async function untickAll() {
    for (let i = 0; i < 3; i++) {
      const t = changesTable();
      const on = t.rows.filter((r) => r.cells[0]);
      if (!on.length) return;
      for (const r of on) click(t.columns[0].x + Math.round(t.columns[0].w / 2), r.y);
      await sleep(400);
    }
  }
  const statusText = () => find(MAIN(), '^JButton ', '', '^Manage Branches$')[0]?.text;
  async function historyRefresh() {
    await dockTab('History');
    await press(MAIN(), '', { cls: 'JButton', tip: '^Refresh$' });
  }

  // Credentials popup.
  const UC = exact('User Credentials');
  async function addHttps(host, username, password) {
    await pressTip(UC, 'Add HTTPS Credential');
    const W = exact('Add HTTPS Credential');
    await waitWin(W);
    await typeInto(W, '^JTextField ', 0, host);
    await typeInto(W, '^JTextField ', 1, username);
    await typeInto(W, '^JPasswordField ', 0, '');
    typeSecret(password);
    await press(W, 'OK');
    await waitGone(W);
  }
  const sshTable = () => tableWith(UC, 'Key Name');
  const httpsTable = () => tableWith(UC, 'Host|Username');

  // ── the checks ─────────────────────────────────────────────────────────────────────────────
  return async function designer() {
    // The -R forward rides DESIGNER_DOCKER_HOST's ssh connection (designer-ssh/ssh): without it the forward would go
    // through the shared ~/.ssh master and the container would still be on this machine's engine.
    if (E.DESIGNER_FORWARD_SSH && !E.DESIGNER_DOCKER_HOST) {
      throw new Error('DESIGNER_FORWARD_SSH needs DESIGNER_DOCKER_HOST (the engine the Designer container runs on), e.g. DESIGNER_DOCKER_HOST=ssh://win-host DESIGNER_FORWARD_SSH=win-host');
    }
    try {
      return await designerChecks();
    } finally {
      cancelForwards();
    }
  };
  async function designerChecks() {
    h.setPhase('designer');
    for (const [p, fx] of [[PC, 'Example_B'], [PL, 'Example_A']]) {
      rsh(`${fromSrv(`${D}/work/${fx}`, `${DATA}/projects/${p}`)}
docker exec -u 0 ${E.CONTAINER} chown -R 2003:2003 ${DATA}/projects/${p}`);
    }
    await plat('POST', '/scan/projects');
    if (!(await until(async () => (await project(PC)) && (await project(PL)), 60000, 2000))) throw new Error(`${PC}/${PL} not picked up`);
    // The Designer saves one HTTPS credential per user and host, so one an earlier phase left for
    // the git servers' host would stand in for the one these checks add. It is set aside here and
    // put back at the end, with everything else this phase made.
    const startCreds = new Set((await creds()).map((c) => c.id));
    const setAside = (await creds()).filter((c) => c.type === 'HTTPS' && c.host === BR);
    for (const c of setAside) { await api('POST', '/credential-remove', { type: 'HTTPS', id: c.id }); startCreds.delete(c.id); }
    const keyFile = path.join(E.STATE_DIR, 'designer-ssh-key');
    fs.rmSync(keyFile, { force: true }); fs.rmSync(keyFile + '.pub', { force: true });
    spawnSync('ssh-keygen', ['-q', '-t', 'ed25519', '-N', '', '-C', 'designer-phase', '-f', keyFile]);

    // ── session 1: an unversioned project (Example_B's copy), set up by cloning ──────────────
    await openProject(PC);

    await dz('Status bar › user button opens User Credentials', async () => {
      await statusTip('Manage Git Credentials');
      await waitWin(UC);
      return pass(sshTable() && httpsTable(), JSON.stringify(windows().map((w) => w.title)));
    });

    await dz('Credentials › Add HTTPS Credential saves it for this user', async () => {
      if (!hasWin(UC)) { await statusTip('Manage Git Credentials'); await waitWin(UC); }
      const before = new Set((await creds()).map((c) => c.id));
      await addHttps(BR, 'writer', E.W_PW);
      const c = await until(async () => (await creds()).find((x) => !before.has(x.id) && x.type === 'HTTPS' && /writer/.test(JSON.stringify(x))), 20000, 1000);
      const shown = await waitFor(() => httpsTable().rows.some((r) => r.cells.includes(BR) && r.cells.includes('writer')), 10000, 'row').catch(() => false);
      // Its use: the saved token reads a repository on the dev server as writer.
      const n = logLines().length;
      const peek = c ? await api('POST', '/project-add-peek', { url: `${SRV.dev}/example-a.git`, httpsCredentialId: c.id }) : { status: 0 };
      return pass(c && shown && ok(peek) && newLog(n).some((l) => /-dev writer .*example-a.* 200$/.test(l)),
        `cred=${JSON.stringify(c || null).slice(0, 160)} shown=${shown} peek=${peek.status} ${(peek.text || '').slice(0, 200)}`);
    });

    await dz('Credentials › Add SSH Key saves it for this user', async () => {
      if (!hasWin(UC)) { await statusTip('Manage Git Credentials'); await waitWin(UC); }
      await pressTip(UC, 'Add SSH Key');
      const W = exact('Add SSH Key');
      await waitWin(W);
      await typeInto(W, '^JTextField ', 0, 'dz-ssh');
      await typeInto(W, '^JTextArea ', 0, '');
      typeSecret(fs.readFileSync(keyFile, 'utf8').trim());
      await press(W, 'OK');
      await waitGone(W);
      const c = await until(async () => credLike(await creds(), /dz-ssh/), 20000, 1000);
      const shown = await waitFor(() => sshTable().rows.some((r) => r.cells[0] === 'dz-ssh'), 10000, 'row').catch(() => false);
      return pass(c && /SSH/i.test(c.type) && shown, `cred=${JSON.stringify(c || null).slice(0, 160)} shown=${shown}`);
    });

    await dz('Credentials › Remove (row menu) deletes the SSH key', async () => {
      if (!hasWin(UC)) { await statusTip('Manage Git Credentials'); await waitWin(UC); }
      const t = sshTable();
      const r = t.rows.find((x) => x.cells[0] === 'dz-ssh');
      await rowMenu(t.window, colX(t, 'Key Name'), r.y, 'Remove');
      await answer('Confirm Remove', 'Yes');
      const gone = await until(async () => !credLike(await creds(), /dz-ssh/), 20000, 1000);
      const unlisted = await waitFor(() => !sshTable().rows.some((x) => x.cells[0] === 'dz-ssh'), 10000, 'row gone').catch(() => false);
      return pass(gone && unlisted, `gone=${gone} unlisted=${unlisted}`);
    });

    await dz('Credentials › Remove (row menu) deletes an HTTPS credential and keeps the other', async () => {
      if (!hasWin(UC)) { await statusTip('Manage Git Credentials'); await waitWin(UC); }
      // One HTTPS credential per user and host: a second one for the same host replaces the first.
      await addHttps('git.dz.example', 'reader', 'not-a-secret');
      await waitFor(() => httpsTable().rows.some((x) => x.cells[1] === 'reader'), 15000, 'reader row');
      const t = httpsTable();
      const r = t.rows.find((x) => x.cells[1] === 'reader');
      await rowMenu(t.window, colX(t, 'Host'), r.y, 'Remove');
      await answer('Confirm Remove', 'Yes');
      const list = await until(async () => { const l = await creds(); return l.some((c) => /"reader"/.test(JSON.stringify(c)) && c.type === 'HTTPS') ? null : l; }, 20000, 1000);
      return pass(list && list.some((c) => c.type === 'HTTPS' && /writer/.test(JSON.stringify(c))), JSON.stringify(list || []).slice(0, 300));
    });
    closeWin('User Credentials');

    const IR = exact('Initialize Git Repository');
    // The popup is kept between openings and comes back on the card it was left on.
    const configure = async () => {
      await press(MAIN(), 'Configure', { cls: '^JButton ' });
      await waitWin(IR);
      await sleep(500);
      if (find(IR, 'AbstractButton', '^Back$').some((c) => c.showing)) await press(IR, 'Back');
    };
    await dz('Status bar › Configure opens Initialize Git Repository', async () => {
      await configure();
      return pass(find(IR, 'AbstractButton', '^Yes, clone from remote$').length === 1, 'no choice card');
    });

    await dz('Init Repo › Cancel closes it and sets nothing up', async () => {
      if (!hasWin(IR)) await configure();
      await press(IR, 'Cancel');
      await waitGone(IR);
      await sleep(2000);
      const p = await project(PC);
      return pass(!exists(PC, '.git') && !(p && p.registered), JSON.stringify(p).slice(0, 200));
    });

    await dz('Init Repo › Yes, clone from remote, then Back returns to the choice', async () => {
      await configure();
      await press(IR, 'Yes, clone from remote');
      await comp(IR, 'JLabel', '^Repository URL:$');
      await press(IR, 'Back');
      const back = await waitFor(() => find(IR, 'AbstractButton', '^No, initialize locally$').length, 5000, 'choice card').catch(() => false);
      const form = find(IR, 'JLabel', '^Repository URL:$').length;
      return pass(back && !form, `choice=${back} formShowing=${form}`);
    });

    await dz('Init Repo › Configure… opens User Credentials from the remote form', async () => {
      if (!hasWin(IR)) await configure();
      await press(IR, 'Yes, clone from remote');
      await typeInto(IR, '^JTextField ', 0, `${SRV.dev}/example-b.git`);
      await press(IR, 'Configure...');
      const opened = await waitWin(UC).catch(() => null);
      closeWin('User Credentials');
      await sleep(800);
      const listed = combos(IR)[0];
      return pass(opened && listed && listed.items.some((i) => i.includes('writer')), `opened=${!!opened} combo=${JSON.stringify(listed)}`);
    });

    await dz('Init Repo › Yes, clone from remote › Initialize warns first that a remote with commits replaces the project\'s files, a copy of the folder kept first every time; Cancel links nothing', async () => {
      if (!find(IR, 'JLabel', '^Repository URL:$').length) {
        if (!hasWin(IR)) await configure();
        await press(IR, 'Yes, clone from remote');
        await typeInto(IR, '^JTextField ', 0, `${SRV.dev}/example-b.git`);
      }
      await choose(IR, 0, 'writer');
      await press(IR, 'Initialize');
      const shown = await waitWin('^Link to a remote$').then(() => texts('^Link to a remote$').join(' '), () => '');
      if (shown) await answer('Link to a remote', 'Cancel');
      await sleep(1500);
      const still = !!hasWin(IR) && find(IR, 'AbstractButton', '^Initialize$').some((c) => c.enabled);
      return pass(/this project's files are replaced by the remote's/.test(shown)
        && /every time, a copy of the project folder is kept on the gateway in\s+var\/git-release\/kept\/<project>\/<time>, for 7 days/.test(shown) && still && !exists(PC, '.git'),
      `warning="${shown.slice(0, 200)}" wizardBack=${still} git=${exists(PC, '.git')}`);
    });

    await dz('Init Repo › Yes, clone from remote › Initialize clones it, behind the progress dialog', async () => {
      if (!find(IR, 'JLabel', '^Repository URL:$').length) {
        if (!hasWin(IR)) await configure();
        await press(IR, 'Yes, clone from remote');
        await typeInto(IR, '^JTextField ', 0, `${SRV.dev}/example-b.git`);
      }
      await choose(IR, 0, 'writer');
      const remoteHead = bareRev('dev', 'example-b', 'main');
      const n = logLines().length;
      probe('seen');
      await press(IR, 'Initialize');
      // The warning before the link (the check above), answered OK.
      await answer('Link to a remote', 'OK');
      await waitGone(IR, 60000).catch(() => {});
      // The folder backup made before the checkout is named; closed as a person would.
      const named = await waitWin('^Project files replaced$', 30000)
        .then(() => texts('^Project files replaced$').join(' '), () => '');
      if (named) await answer('Project files replaced', 'OK');
      // A local clone is over before a poll could catch the dialog, so the probe's record of
      // opened windows says whether it was shown.
      const progress = probe('seen').includes('Cloning Repository');
      const origin = gq(PC, 'remote get-url origin');
      const bar = await waitFor(() => statusText(), 30000, 'branch button').catch(() => null);
      return pass(progress && exists(PC, '.git') && origin === `${SRV.dev}/example-b.git` && headOf(PC) === remoteHead
        && newLog(n).some((l) => /-dev writer .*example-b.* 200$/.test(l)) && bar === 'main'
        && /for 7 days at\s+var\/git-release\/kept\/[^/]+\/\d{8}T\d{6}Z/.test(named),
        `progress=${progress} origin=${origin} head=${headOf(PC).slice(0, 7)} remote=${remoteHead.slice(0, 7)} bar=${bar} backup="${named.slice(0, 160)}"`);
    });

    // ── session 2: an unversioned project (Example_A's copy), set up locally, then every panel ─
    await openProject(PL, { newLayouts: true });
    // Opening a project the Designer did not make adds its default resources (Vision client tags,
    // Perspective page config and session props) as unsaved edits, and every action that reloads
    // the project refuses while they stand. A person saves them; so does this.
    // Which defaults it adds varies, so there is no one file to wait for: Save All, then a pause
    // for the save to land.
    const saveDefaults = async () => { await menu(MAIN(), 'File', 'Save All'); await sleep(5000); };
    await saveDefaults();

    await dz('Init Repo › No, initialize locally › Initialize makes the repository and its first commit', async () => {
      await configure();
      await press(IR, 'No, initialize locally');
      await press(IR, 'Initialize');
      await waitGone(IR, 60000);
      const bar = await waitFor(() => statusText(), 30000, 'branch button').catch(() => null);
      // The first commit lands after the dialog closes.
      const log = await until(async () => gq(PL, 'log --format=%s') || null, 60000, 1000) || '';
      return pass(exists(PL, '.git') && log === 'Initial commit' && branchOf(PL) === 'main' && bar === 'main'
        && gq(PL, 'ls-files').includes(CODE), `log=${JSON.stringify(log)} branch=${branchOf(PL)} bar=${bar}`);
    });

    await dz('Commit dock frame opens and docks beside the Project Browser', async () => {
      const tabs = await waitFor(() => { const t = tabsOf(MAIN()); return t.some((x) => x.title === 'Commit') && t; }, 30000, 'Commit tab');
      const pb = tabs.find((x) => x.title === 'Project');
      const cm = tabs.find((x) => x.title === 'Commit');
      await dockTab('Commit');
      // Commit is disabled while nothing has changed, so only its being shown is asked for here.
      const panel = await waitFor(() => find(MAIN(), '^JButton ', '^Commit$').find((c) => c.showing && c.w > 0), 15000, 'Commit button').catch(() => null);
      const table = changesTable();
      // Docked as a tab of the Project Browser's pane: same row of tabs, not floating.
      return pass(pb && cm && Math.abs(pb.y - cm.y) < 4 && panel && table,
        `panel=${!!panel} table=${!!table} ${JSON.stringify(tabs.filter((t) => /Project|Commit|History/.test(t.title)))}`);
    });

    await dz('History dock frame opens and docks beside the Project Browser', async () => {
      const tabs = tabsOf(MAIN());
      const pb = tabs.find((x) => x.title === 'Project');
      const hi = tabs.find((x) => x.title === 'History');
      await dockTab('History');
      const row = await waitFor(() => historyRow(/^Initial commit/), 20000, 'Initial commit row').catch(() => null);
      return pass(pb && hi && Math.abs(pb.y - hi.y) < 4 && row, JSON.stringify(tabs));
    });

    await dz('Project Browser › stays the front tab when a workspace is opened for the first time and gets the Commit and History panels', async () => {
      const front = [];
      for (const w of ['Scripting', 'Perspective']) {
        await openWorkspace(w);
        // The panels are added within a second or two of the workspace being shown.
        const end = Date.now() + 5000;
        const seen = new Set();
        while (Date.now() < end) {
          for (const t of tabsOf(MAIN())) if (t.selected && /^(Project|Commit|History)$/.test(t.title)) seen.add(t.title);
          await sleep(200);
        }
        front.push(`${w}: ${[...seen].join(', then ')}`);
      }
      const tabs = tabsOf(MAIN()).map((t) => t.title);
      return pass(front.every((f) => /: Project$/.test(f)) && tabs.includes('Commit') && tabs.includes('History'), `in front, ${front.join('; ')}; tabs ${tabs.join(', ')}`);
    });
    // Perspective adds its session props when its workspace is first opened: saved, and committed so
    // that the checks after these start with nothing changed.
    await saveDefaults();
    g(PL, 'add -A');
    if (gq(PL, 'status --porcelain')) g(PL, 'commit -q -m "dz perspective defaults"');

    await dz('Commit panel › Refresh lists a change made on the gateway at once', async () => {
      await dockTab('Commit');
      // The panel also refreshes itself every 15 s. A first change marks when that happened, so the
      // second, made straight after, can only reach the list inside 13 s by the click.
      writeFile(PL, CODE, fileOf(PL, CODE) + '\n# dz-a\n');
      await waitFor(() => changesTable().rows.length >= 1, 20000, 'the first change listed');
      const t0 = Date.now();
      writeFile(PL, CSS, fileOf(PL, CSS) + '\n/* dz-b */\n');
      await press(MAIN(), '', { cls: '^JButton ', tip: '^Refresh$' });
      const seen = await waitFor(() => changeRow(/stylesheet/), 8000, 'stylesheet row').catch(() => null);
      const took = Date.now() - t0;
      return pass(seen && took < 13000, `rows=${JSON.stringify(changesTable().rows.map((r) => r.cells[1]))} took=${took}`);
    });

    await dz('Commit panel › select-all header tick ticks every row, a second click unticks them', async () => {
      const t = changesTable();
      const hx = t.columns[0].x + Math.round(t.columns[0].w / 2);
      activate(mainTitle);
      click(hx, t.headerY);
      const all = await waitFor(() => { const x = changesTable(); return x.rows.length >= 2 && x.rows.every((r) => r.cells[0]); }, 5000, 'all ticked').catch(() => false);
      click(hx, t.headerY);
      const none = await waitFor(() => changesTable().rows.every((r) => !r.cells[0]), 5000, 'none ticked').catch(() => false);
      return pass(all && none, `all=${all} none=${none}`);
    });

    let oneHash;
    await dz('Commit panel › Commit commits only the ticked file, with the message typed', async () => {
      await untickAll();
      await tick(/stylesheet/);
      await typeMessage('dz commit one');
      const before = headOf(PL);
      await press(MAIN(), 'Commit', { cls: '^JButton ' });
      const after = await until(async () => (headOf(PL) !== before ? headOf(PL) : null), 30000, 1000);
      oneHash = after;
      const files = gq(PL, 'show --name-only --format= HEAD').split('\n').filter(Boolean);
      const subject = gq(PL, 'log -1 --format=%s');
      const left = gq(PL, 'status --porcelain');
      // A commit that worked clears the message box; that also marks the panel finished with it.
      const cleared = await waitFor(async () => (await messageArea()).text === '', 20000, 'message cleared').catch(() => false);
      return pass(after && subject === 'dz commit one' && files.length === 1 && files[0] === CSS && left.includes('code.py') && cleared,
        `subject=${subject} files=${files} status=${left} cleared=${cleared}`);
    });

    await dz('Commit panel › Amend last commit fills in the last message, then replaces that commit', async () => {
      const parent = gq(PL, 'rev-parse HEAD^');
      const count = gq(PL, 'rev-list --count HEAD');
      await press(MAIN(), 'Amend last commit', { cls: 'JCheckBox' });
      const filled = await waitFor(async () => (await messageArea()).text === 'dz commit one', 10000, 'message filled').catch(() => false);
      await typeMessage('dz commit one, amended');
      await press(MAIN(), 'Commit', { cls: '^JButton ' });
      const done = await until(async () => (gq(PL, 'log -1 --format=%s') === 'dz commit one, amended' ? true : null), 30000, 1000);
      oneHash = headOf(PL);
      const amend = find(MAIN(), 'JCheckBox', '^Amend last commit$')[0];
      if (amend && amend.selected) await press(MAIN(), 'Amend last commit', { cls: 'JCheckBox' });
      return pass(filled && done && gq(PL, 'rev-parse HEAD^') === parent && gq(PL, 'rev-list --count HEAD') === count,
        `filled=${filled} subject=${gq(PL, 'log -1 --format=%s')} parent kept=${gq(PL, 'rev-parse HEAD^') === parent} count ${count}→${gq(PL, 'rev-list --count HEAD')}`);
    });

    await dz('Commit panel › View Diff (row menu) shows the change', async () => {
      const t = changesTable();
      const r = await waitFor(() => changeRow(/util/), 20000, 'code.py row');
      await rowMenu(mainTitle, colX(t, 'Resource'), r.y, 'View Diff');
      const w = await waitWin('^Diff: ');
      const shown = texts(exact(w.title)).join('\n');
      closeWin(w.title);
      return pass(shown.includes('dz-a'), `title=${w.title} text=${shown.slice(0, 200)}`);
    });

    await dz('Diff viewer popup opens on a double-click of a change', async () => {
      const t = changesTable();
      const r = changeRow(/util/);
      activate(mainTitle);
      dblclick(colX(t, 'Resource'), r.y);
      const w = await waitWin('^Diff: ');
      const shown = texts(exact(w.title)).join('\n');
      closeWin(w.title);
      return pass(shown.includes('dz-a'), `title=${w.title}`);
    });

    // The discard backups on the gateway, refs/gitcfg/backup/<time>-discard.
    const discardBackups = () => gq(PL, "for-each-ref --format='%(refname)' refs/gitcfg/backup/").split('\n').filter((x) => /-discard(-\d+)?$/.test(x));
    await dz('Commit panel › Discard Changes (row menu) puts the file back, keeping a backup ref, and offers Undo', async () => {
      const t = changesTable();
      const r = changeRow(/util/);
      const before = discardBackups().length;
      await rowMenu(mainTitle, colX(t, 'Resource'), r.y, 'Discard Changes');
      await answer('Discard Changes', 'Yes');
      // Only the discarded resource: Ignition rewrites other resources' JSON on its own (CLAUDE.md).
      const clean = await until(async () => (gq(PL, 'status --porcelain -- ignition/script-python/util') === '' ? true : null), 20000, 1000);
      // The outcome, in the gateway's words, with Undo beside OK; OK keeps the discard.
      const undo = await waitFor(() => find(exact('Discard Changes'), 'AbstractButton', '^Undo$').some((c) => c.showing), 15000, 'Undo offered').then(() => true, () => false);
      const said = hasWin('^Discard Changes$') ? texts('^Discard Changes$').join(' ') : '';
      await answer('Discard Changes', 'OK');
      const gone = await waitFor(() => !changeRow(/util/), 20000, 'row gone').catch(() => false);
      return pass(clean && !fileOf(PL, CODE).includes('dz-a') && gone && undo && discardBackups().length === before + 1
        && /Discarded 1 resource\(s\); Undo puts them back/.test(said),
        `status=${gq(PL, 'status --porcelain')} gone=${gone} Undo offered=${undo} backups ${before}→${discardBackups().length} said=${said}`);
    });

    await dz('Commit panel › Undo after Discard Changes puts the change back from the backup, with no commit', async () => {
      const head = headOf(PL);
      const before = discardBackups().length;
      writeFile(PL, CODE, fileOf(PL, CODE) + '\n# dz-u\n');
      await dockTab('Commit');
      await press(MAIN(), '', { cls: '^JButton ', tip: '^Refresh$' });
      const r = await waitFor(() => changeRow(/util/), 20000, 'code.py row');
      await rowMenu(mainTitle, colX(changesTable(), 'Resource'), r.y, 'Discard Changes');
      await answer('Discard Changes', 'Yes');
      const gone = await until(async () => (!fileOf(PL, CODE).includes('dz-u') ? true : null), 20000, 1000);
      await answer('Discard Changes', 'Undo');
      const back = await until(async () => (fileOf(PL, CODE).includes('dz-u') ? true : null), 20000, 1000);
      const shown = await waitWin('^Undo$', 15000).catch(() => null);
      const said = shown ? texts('^Undo$').join(' ') : '';
      if (shown) await answer('Undo', 'OK');
      const listed = await waitFor(() => changeRow(/util/), 20000, 'code.py row back').catch(() => null);
      const passed = gone && back && discardBackups().length === before + 1 && headOf(PL) === head
        && /Undid the discard/.test(said) && listed;
      const detail = `gone=${gone} back=${back} backups ${before}→${discardBackups().length} head kept=${headOf(PL) === head} said=${said} listed=${!!listed}`;
      // Put back as the checks after this expect it: code.py as committed.
      g(PL, `checkout -q -- ${CODE}`);
      return pass(passed, detail);
    });

    // Review 4.12 r2 finding 1: the panel lists project.json after Ignition's "parent": "" rewrite
    // (a plain JSON comparison), so its Discard Changes must check it out, not refuse it.
    await dz('Commit panel › Discard Changes on a project.json Ignition only rewrote (parent added) checks it out', async () => {
      const head = headOf(PL);
      const committed = JSON.parse(gq(PL, 'show HEAD:project.json') || '{}');
      delete committed.parent;
      writeFile(PL, 'project.json', JSON.stringify(committed, null, 2) + '\n');
      gq(PL, 'add project.json');
      gq(PL, 'commit -qm "dz project.json without parent" -- project.json');
      writeFile(PL, 'project.json', JSON.stringify({ ...committed, parent: '' }, null, 2));
      await dockTab('Commit');
      await press(MAIN(), '', { cls: '^JButton ', tip: '^Refresh$' });
      const r = await waitFor(() => changeRow(/project\.json/), 20000, 'project.json row').catch(() => null);
      let said = '';
      if (r) {
        await rowMenu(mainTitle, colX(changesTable(), 'Resource'), r.y, 'Discard Changes');
        await answer('Discard Changes', 'Yes');
        await waitWin('^Discard Changes$', 15000).catch(() => null);
        said = hasWin('^Discard Changes$') ? texts('^Discard Changes$').join(' ') : '';
        await answer('Discard Changes', 'OK');
      }
      // Ignition may write "parent" back on the import that follows; the discard itself must succeed.
      const passed = !!r && /Discarded 1 resource\(s\)/.test(said) && !/Failed to discard/.test(said);
      const detail = `listed=${!!r} said=${said} status=${gq(PL, 'status --porcelain -- project.json')}`;
      // Put back as the checks after this expect it: HEAD as it was, project.json as committed there.
      g(PL, `reset -q ${head}`);
      g(PL, 'checkout -q -- project.json');
      return pass(passed, detail);
    });

    await dz('Commit panel › Discard Changes is off with Reset and undo off in the Git policy, saying why, and changes nothing', async () => {
      writeFile(PL, CODE, fileOf(PL, CODE) + '\n# dz-policy\n');
      const pol = await api('POST', '/policy', { resetUndo: false });
      let item = null, label = '';
      try {
        // Refresh reads the policy again (PolicyRefusals.refresh), so the row menu is built from the
        // policy as it is now, not whenever the 15 s poll last ran.
        await dockTab('Commit');
        await press(MAIN(), '', { cls: '^JButton ', tip: '^Refresh$' });
        const r = await waitFor(() => changeRow(/util/), 20000, 'util listed');
        item = await waitFor(async () => {
          activate(mainTitle);
          rclick(colX(changesTable(), 'Resource'), r.y);
          const m = await waitFor(() => find('', 'JMenuItem', '^Discard Changes').find((c) => c.showing && c.cls !== 'JMenu'), 5000, 'the Discard Changes item').catch(() => null);
          if (m && !m.enabled) return m;
          key('Escape');
          await sleep(1000);
          await press(MAIN(), '', { cls: '^JButton ', tip: '^Refresh$' });
          await sleep(2000);
          return null;
        }, 40000, 'Discard Changes disabled').catch(() => null);
        label = item ? item.text : '';
        key('Escape');
        await sleep(500);
      } finally {
        await api('POST', '/policy', {});
      }
      const still = fileOf(PL, CODE).includes('dz-policy');
      const asked = hasWin('^Discard Changes$');
      if (asked) await answer('Discard Changes', 'No');
      g(PL, `checkout -- ${CODE}`);
      // The item names the policy's short reason (PolicyRefusals.label: "Discard Changes (off on this
      // gateway)", "(off in <mode>)"); the full sentence is the gateway's refusal message, not the label.
      return pass(ok(pol) && !!item && !item.enabled && DISCARD_OFF.test(label) && still && !asked,
        `policy ${pol.status} item ${JSON.stringify(item && { text: item.text, enabled: item.enabled })} still edited=${still} confirm shown=${!!asked}`);
    });

    await dz('Commit panel › Themes snapshots the project\'s theme into the project', async () => {
      // The project's own theme, as the Designer saved it at the start (light-cool when unset).
      // Session props are not edited behind the Designer's back: a Designer that also holds them
      // then reports a conflict, or an unsaved edit that blocks every later checkout.
      const SP = 'com.inductiveautomation.perspective/session-props/props.json';
      const theme = ((JSON.parse(fileOf(PL, SP) || '{}').props || {}).theme) || 'light-cool';
      dexec(`rm -rf '${DATA}/projects/${PL}/themes'`);
      await press(MAIN(), 'Themes', { cls: '^JButton ' });
      const wrote = await until(async () => (exists(PL, `themes/${theme}/index.css`) ? true : null), 30000, 1000);
      // On a miss, whether the Designer showed anything (an error, a progress dialog left up).
      const seen = wrote ? '' : ` theme=${theme} windows=${JSON.stringify(windows().map((w) => w.title))}`;
      return pass(wrote, dexec(`ls -R '${DATA}/projects/${PL}/themes' 2>&1 | head -5`) + seen);
    });

    await dz('Commit panel › Tags snapshots the gateway tag providers into the project', async () => {
      dexec(`rm -rf '${DATA}/projects/${PL}/tags'`);
      await press(MAIN(), 'Tags', { cls: '^JButton ' });
      const wrote = await until(async () => (exists(PL, 'tags/default.json') ? true : null), 30000, 1000);
      const listed = await waitFor(() => changeRow(/^tags/), 20000, 'tags row').catch(() => false);
      return pass(wrote && listed, `wrote=${wrote} listed=${!!listed} rows=${JSON.stringify(changesTable().rows.map((x) => x.cells[1]))}`);
    });

    await dz('Commit panel › Images snapshots the project\'s images folder into the project', async () => {
      const set = await api('POST', '/project-images', { project: PL, imagePrefix: 'Builtin/icons/24' });
      await press(MAIN(), 'Images', { cls: '^JButton ' });
      const wrote = await until(async () => (dexec(`find '${DATA}/projects/${PL}/images' -name camera2.png | head -1`) ? true : null), 30000, 1000);
      return pass(ok(set) && wrote, `set=${set.status} ${set.text.slice(0, 100)} wrote=${wrote}`);
    });
    // The snapshots are kept, committed, so later pulls do not refuse over them.
    gq(PL, 'add -A');
    gq(PL, 'commit -qm "dz snapshots"');

    await dz('History › Refresh lists a commit made on the gateway', async () => {
      gq(PL, 'commit -q --allow-empty -m "dz gateway commit"');
      await historyRefresh();
      const r = await waitFor(() => historyRow(/^dz gateway commit/), 10000, 'row').catch(() => null);
      return pass(r, JSON.stringify(historyTable().rows.slice(0, 4).map((x) => x.cells[0])));
    });

    const openDetail = async (re) => {
      await dockTab('History');
      const { t, r } = await historyRowInView(re);
      activate(mainTitle);
      dblclick(colX(t, 'Message'), r.y);
      return waitWin('^Commit: ');
    };
    await dz('History › double-click a commit opens Commit Detail with the files it changed', async () => {
      const w = await openDetail(/^dz commit one, amended/);
      const t = tables(exact(w.title))[0];
      const files = t ? t.rows.map((r) => r.cells[1]) : [];
      return pass(w.title === `Commit: ${oneHash.slice(0, 7)}` && files.includes(CSS), `title=${w.title} files=${files}`);
    });

    await dz('Commit Detail › double-click a file shows its diff at that commit', async () => {
      let w = hasWin('^Commit: ') || await openDetail(/^dz commit one, amended/);
      const t = tables(exact(w.title))[0];
      const r = t.rows.find((x) => x.cells[1] === CSS);
      activate(w.title);
      dblclick(t.columns[1].x + 40, r.y);
      const d = await waitWin(' @ ');
      const shown = texts(exact(d.title)).join('\n');
      closeWin(d.title);
      return pass(d.title.startsWith('Diff: ') && shown.includes('dz-b'), `title=${d.title}`);
    });

    // HEAD moves while the Revert is still running in the Designer: the project reload
    // (updateProject, on the EDT) and the History refresh come after. History lists the revert on
    // top only once both are done; until then the next check's clicks and reads land mid-reload.
    const revertShown = () => waitFor(() => {
      const t = historyTable();
      return t && t.rows.length && /^Revert/.test(cell(t, t.rows[0], 'Message'));
    }, 60000, 'the revert at the top of History').catch(() => false);
    await dz('Commit Detail › Revert Commit makes a commit that undoes it', async () => {
      const w = hasWin('^Commit: ') || await openDetail(/^dz commit one, amended/);
      const before = headOf(PL);
      await press(exact(w.title), 'Revert Commit');
      await answer('Revert Commit', 'Yes');
      const after = await until(async () => (headOf(PL) !== before ? headOf(PL) : null), 30000, 1000);
      const shown = await revertShown();
      return pass(after && shown && gq(PL, 'rev-parse HEAD^') === before && /^Revert/.test(gq(PL, 'log -1 --format=%s'))
        && !fileOf(PL, CSS).includes('dz-b'), `shown=${shown} subject=${gq(PL, 'log -1 --format=%s')}`);
    });

    await dz('Commit Detail › offers Revert Commit and no Checkout, and opening it moves nothing', async () => {
      closeWin(hasWin('^Commit: ')?.title || '');
      const head = headOf(PL);
      const w = await openDetail(/^Initial commit/);
      const revert = find(exact(w.title), 'AbstractButton', '^Revert Commit').filter((c) => c.showing).length;
      const checkout = find(exact(w.title), 'AbstractButton', '^Checkout').filter((c) => c.showing).length;
      closeWin(w.title);
      return pass(revert === 1 && checkout === 0 && headOf(PL) === head && branchOf(PL) === 'main',
        `revert=${revert} checkout=${checkout} branch=${branchOf(PL)}`);
    });

    await dz('History row menu › Revert Commit makes a commit that undoes it', async () => {
      writeFile(PL, 'dz-x.txt', 'x\n');
      gq(PL, 'add dz-x.txt');
      gq(PL, 'commit -qm "dz add x"');
      await historyRefresh();
      const { t, r } = await historyRowInView(/^dz add x/);
      const before = headOf(PL);
      await rowMenu(mainTitle, colX(t, 'Message'), r.y, 'Revert Commit');
      await answer('Revert Commit', 'Yes');
      const after = await until(async () => (headOf(PL) !== before ? headOf(PL) : null), 30000, 1000);
      const shown = await revertShown();
      return pass(after && shown && !exists(PL, 'dz-x.txt') && /^Revert/.test(gq(PL, 'log -1 --format=%s')), `shown=${shown} subject=${gq(PL, 'log -1 --format=%s')}`);
    });

    await dz('History row menu › offers Revert Commit and no Checkout Commit', async () => {
      await historyRefresh();
      const r = await waitFor(() => historyRow(/^Initial commit/), 10000, 'row');
      activate(mainTitle);
      rclick(colX(historyTable(), 'Message'), r.y);
      const revert = await waitFor(() => find('', 'JMenuItem', '^Revert Commit').find((c) => c.showing), 8000, 'the row menu').catch(() => null);
      const checkout = find('', 'JMenuItem', '^Checkout').filter((c) => c.showing).length;
      key('Escape');
      await sleep(500);
      return pass(revert && checkout === 0, `revert=${!!revert} checkout=${checkout}`);
    });

    await dz('History › Load More loads the next page of commits', async () => {
      g(PL, 'config user.name regtest');
      rsh(`docker exec -u 2003 ${E.CONTAINER} sh -c 'cd ${DATA}/projects/${PL} && for i in $(seq 1 55); do git -c user.name=regtest -c user.email=regtest@example.com commit -q --allow-empty -m "dz bulk $i"; done'`);
      await historyRefresh();
      const first = await waitFor(() => historyRow(/^dz bulk 55$/) && historyTable().rows.length, 10000, 'first page');
      await press(MAIN(), 'Load More', { cls: '^JButton ' });
      const more = await waitFor(() => { const n = historyTable().rows.length; return n > first && n; }, 15000, 'second page').catch(() => 0);
      const total = +gq(PL, 'rev-list --count HEAD');
      return pass(first === 50 && more === Math.min(100, total),
        `first=${first} after=${more} total=${total}`);
    });

    // Remotes.
    const MR = exact('Manage Remotes');
    const RL = `dzl-${RUN}`;
    const URL1 = `${SRV.dev}/${RL}.git`;
    const URL2 = `${SRV.dev}/${RL}-moved.git`;
    bareRepo('dev', RL);
    bareRepo('prod', RL);
    bareRepo('dev', `${RL}-moved`);
    const remotesTable = () => tableWith(MR, 'Name|Repository URL');
    const openRemotes = async () => {
      if (!hasWin(MR)) await statusTip('Manage Remotes');
      await waitWin(MR);
      return waitFor(() => remotesTable(), 10000, 'remotes table');
    };
    async function addRemote(name, url) {
      await openRemotes();
      await pressTip(MR, 'Add Remote');
      await typeInto(MR, '^JTextField ', 0, name);
      await typeInto(MR, '^JTextField ', 1, url);
      await choose(MR, 0, 'writer');
      await press(MR, 'Save');
    }
    await dz('Status bar › Remotes opens Manage Remotes', async () => {
      const t = await openRemotes();
      return pass(t && t.rows.length === 0, JSON.stringify(t));
    });

    await dz('Remotes › Add Remote (+) saves the remote with the credential picked', async () => {
      await addRemote('origin', URL1);
      const listed = await waitFor(() => remotesTable() && remotesTable().rows.some((r) => r.cells[0] === 'origin'), 15000, 'origin row').catch(() => false);
      // On a miss, what the dialog showed instead: the list's rows, or the form still up, and any other window.
      const seen = listed ? '' : ` table=${JSON.stringify(remotesTable() && remotesTable().rows.map((r) => r.cells))} windows=${JSON.stringify(windows().map((w) => w.title))}`;
      return pass(listed && gq(PL, 'remote get-url origin') === URL1, `url=${gq(PL, 'remote get-url origin')} listed=${listed}${seen}`);
    });

    // The credential it keeps is proved by the push below, which goes through as writer.
    await dz('Remotes › Edit (row menu) changes the URL', async () => {
      const t = await openRemotes();
      const r = t.rows.find((x) => x.cells[0] === 'origin');
      await rowMenu(t.window, colX(t, 'Name'), r.y, 'Edit');
      await waitFor(() => combos(MR)[0], 10000, 'the edit form');
      await typeInto(MR, '^JTextField ', 1, URL2);
      await press(MR, 'Save');
      const moved = await until(async () => (gq(PL, 'remote get-url origin') === URL2 ? true : null), 15000, 1000);
      g(PL, `remote set-url origin ${URL1}`);
      return pass(moved, `url=${gq(PL, 'remote get-url origin')}`);
    });

    await dz('Remotes › Configure… opens User Credentials, Back returns to the list', async () => {
      closeWin('Manage Remotes');
      await openRemotes();
      await pressTip(MR, 'Add Remote');
      await typeInto(MR, '^JTextField ', 1, URL1);
      await press(MR, 'Configure...');
      const opened = await waitWin(UC).catch(() => null);
      closeWin('User Credentials');
      await sleep(800);
      await press(MR, 'Back');
      const list = await waitFor(() => remotesTable(), 5000, 'list card').catch(() => null);
      return pass(opened && list, `opened=${!!opened} list=${!!list}`);
    });

    await dz('Remotes › Remove (row menu) deletes the remote', async () => {
      g(PL, `remote add scratch ${SRV.dev}/scratch.git`);
      closeWin('Manage Remotes');
      const t = await openRemotes();
      const r = await waitFor(() => remotesTable().rows.find((x) => x.cells[0] === 'scratch'), 10000, 'scratch row');
      await rowMenu(t.window, colX(t, 'Name'), r.y, 'Remove');
      await answer('Confirm Remove', 'Yes');
      const gone = await until(async () => (!gq(PL, 'remote').split('\n').includes('scratch') ? true : null), 15000, 1000);
      return pass(gone && gq(PL, 'remote').split('\n').includes('origin'), `remotes=${gq(PL, 'remote')}`);
    });
    closeWin('Manage Remotes');

    await dz('Commit panel › Pull, Push and Fetch are labelled buttons there, and History has none of them', async () => {
      await dockTab('Commit');
      const labelled = ['Pull', 'Push', 'Fetch'].filter((b) => find(MAIN(), '^JButton ', exact(b)).some((c) => c.showing && c.w > 0));
      await dockTab('History');
      await waitFor(() => find(MAIN(), 'JButton', '', '^Refresh$').some((c) => c.showing), 10000, 'History showing');
      const onHistory = find(MAIN(), 'AbstractButton', '', '^(Pull|Push|Fetch)$').filter((c) => c.showing).length;
      return pass(labelled.length === 3 && onHistory === 0, `labelled=${labelled} history icons=${onHistory}`);
    });

    await dz('Commit panel › Push (one remote) pushes the branch, as the remote\'s saved credential', async () => {
      await dockTab('Commit');
      const n = logLines().length;
      await press(MAIN(), 'Push', { cls: '^JButton ' });
      const pushed = await until(async () => (tip('dev', RL, 'main') === headOf(PL) ? true : null), 30000, 1000);
      const lines = newLog(n);
      return pass(pushed && lines.some((l) => new RegExp(`-dev writer POST /${RL}.git/git-receive-pack 200$`).test(l)),
        `remote=${tip('dev', RL, 'main').slice(0, 7)} local=${headOf(PL).slice(0, 7)} log=${lines.join(' | ').slice(0, 300)}`);
    });

    await dz('Commit panel › Fetch (one remote) brings the remote branch in without asking which, and changes no files', async () => {
      const remote = remoteCommit('dev', RL, 'echo one > dz-fetch-one.txt && git add dz-fetch-one.txt && git commit -qm "dz fetch one"').split('\n').pop();
      const head = headOf(PL);
      await dockTab('Commit');
      await press(MAIN(), 'Fetch', { cls: '^JButton ' });
      const done = await until(async () => (gq(PL, 'rev-parse refs/remotes/origin/main') === remote ? true : null), 30000, 1000);
      return pass(done && !hasWin('^Fetch$') && headOf(PL) === head && !exists(PL, 'dz-fetch-one.txt'),
        `origin/main=${gq(PL, 'rev-parse refs/remotes/origin/main').slice(0, 7)} remote=${remote.slice(0, 7)} popup=${!!hasWin('^Fetch$')}`);
    });

    // A second remote, so Push and Fetch ask which one.
    if (!only || only.test('Push popup') || only.test('Fetch popup') || only.test('Pull popup')) {
      await addRemote('prod', `${SRV.prod}/${RL}.git`);
      await until(async () => (gq(PL, 'remote').includes('prod') ? true : null), 15000, 1000);
      closeWin('Manage Remotes');
    }
    await dz('Push popup › Cancel pushes nothing', async () => {
      await dockTab('Commit');
      await press(MAIN(), 'Push', { cls: '^JButton ' });
      await waitWin('^Push$');
      const cb = combos('^Push$')[0];
      await press('^Push$', 'Cancel');
      await sleep(3000);
      return pass(cb && cb.items.includes('origin') && cb.items.includes('prod') && !tip('prod', RL, 'main'), JSON.stringify(cb));
    });

    await dz('Push popup › Push sends the branch to the remote picked', async () => {
      await dockTab('Commit');
      await press(MAIN(), 'Push', { cls: '^JButton ' });
      await waitWin('^Push$');
      await choose('^Push$', 0, '^prod$');
      await press('^Push$', 'Push');
      const pushed = await until(async () => (tip('prod', RL, 'main') === headOf(PL) ? true : null), 30000, 1000);
      return pass(pushed, `prod=${tip('prod', RL, 'main').slice(0, 7)} local=${headOf(PL).slice(0, 7)}`);
    });

    let fetched;
    await dz('Fetch popup › Cancel fetches nothing', async () => {
      fetched = remoteCommit('dev', RL, 'echo fetched > dz-fetched.txt && git add dz-fetched.txt && git commit -qm "dz remote commit"').split('\n').pop();
      await dockTab('Commit');
      await press(MAIN(), 'Fetch', { cls: '^JButton ' });
      await waitWin('^Fetch$');
      await press('^Fetch$', 'Cancel');
      await sleep(3000);
      return pass(gq(PL, 'rev-parse refs/remotes/origin/main') !== fetched, 'origin/main moved');
    });

    await dz('Fetch popup › Fetch brings the remote branch in and changes no files', async () => {
      const head = headOf(PL);
      await dockTab('Commit');
      await press(MAIN(), 'Fetch', { cls: '^JButton ' });
      await waitWin('^Fetch$');
      await choose('^Fetch$', 0, '^origin$');
      await press('^Fetch$', 'Fetch');
      const done = await until(async () => (gq(PL, 'rev-parse refs/remotes/origin/main') === fetched ? true : null), 30000, 1000);
      return pass(done && headOf(PL) === head && !exists(PL, 'dz-fetched.txt'), `origin/main=${gq(PL, 'rev-parse refs/remotes/origin/main').slice(0, 7)} remote=${(fetched || '').slice(0, 7)}`);
    });

    // The Pull popup (4.12.0: titled Pull, as the pull's outcome is) is told apart from the outcome
    // by its Images, Themes and Tags boxes. Its Pull closes it before the pull starts (PullPopup).
    const PS = '^Pull$';
    const pullPopupOpen = () => { try { return find(PS, 'JCheckBox', '^Images$').some((c) => c.showing); } catch (e) { return false; } };
    const pullOutcome = () => (!pullPopupOpen() && hasWin(PS)) || null;
    const openPull = async () => {
      await dockTab('Commit');
      await press(MAIN(), 'Pull', { cls: '^JButton ' });
      await waitWin(PS);
      await waitFor(() => pullPopupOpen(), 10000, 'the Pull popup\'s Images, Themes and Tags');
    };
    const pullFromPopup = async () => {
      await press(PS, 'Pull');
      await waitFor(() => !pullPopupOpen(), 15000, 'the Pull popup to close');
    };
    await dz('Pull popup › titled Pull, with the remote and Images, Themes and Tags; Cancel pulls nothing', async () => {
      const head = headOf(PL);
      await openPull();
      const boxes = ['Images', 'Themes', 'Tags'].filter((b) => find(PS, 'JCheckBox', exact(b)).some((c) => c.showing));
      const remotes = combos(PS).length;
      await press(PS, 'Cancel');
      const closed = await waitGone(PS, 10000).then(() => true, () => false);
      await sleep(3000);
      return pass(boxes.length === 3 && remotes >= 1 && closed && headOf(PL) === head && !exists(PL, 'dz-fetched.txt'),
        `boxes ${boxes} remote combos ${remotes} closed=${closed} head moved=${headOf(PL) !== head}`);
    });

    await dz('Pull popup › Pull merges the remote branch and imports the ticked tags, theme and images', async () => {
      const TAG = `DzTag_${RUN}`;
      const THEME = `dz-theme-${RUN}`;
      const IMG = `dz-${RUN}`;
      const png = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==';
      // Builtin/icons/24 is already in the store: a pull must import into a folder that exists.
      const remoteHead = remoteCommit('dev', RL, `mkdir -p tags themes/${THEME} images/${IMG} images/Builtin/icons/24
printf '%s' '{"tags":[{"name":"${TAG}","tagType":"AtomicTag","valueSource":"memory","dataType":"Int4","value":7}]}' > tags/default.json
for f in resource.json config.json index.css variables.css; do printf '/* dz */\\n' > themes/${THEME}/$f; done
printf '%s' '{"scope":"A","version":1,"restricted":false,"overridable":true,"files":["config.json","index.css","variables.css"],"attributes":{}}' > themes/${THEME}/resource.json
printf '%s' '{}' > themes/${THEME}/config.json
echo ${png} | base64 -d > images/${IMG}/dz.png
echo ${png} | base64 -d > images/Builtin/icons/24/${IMG}-in.png
git add -A && git commit -qm "dz tags theme images"`).split('\n').pop();
      await openPull();
      await choose(PS, 0, '^origin$');
      for (const b of ['Images', 'Themes', 'Tags']) {
        const c = find(PS, 'JCheckBox', exact(b))[0];
        if (!c.selected) await press(PS, b, { cls: 'JCheckBox' });
      }
      await pullFromPopup();
      const merged = await until(async () => (gq(PL, `merge-base --is-ancestor ${remoteHead} HEAD && echo y`) === 'y' ? true : null), 60000, 1000);
      // The imports land after the merge: wait for all four, not a fixed time.
      let tagged = '', themed = '', imaged = '', intoExisting = '';
      await until(async () => {
        tagged = tagged || dexec(`grep -rl '${TAG}' ${DATA}/config/resources/core/ignition/tag-definition 2>/dev/null | head -1`);
        themed = themed || dexec(`ls -d ${DATA}/config/resources/core/com.inductiveautomation.perspective/themes/${THEME} 2>/dev/null || true`);
        imaged = imaged || dexec(`find ${DATA}/config/resources/core/ignition/images -path '*${IMG}*' 2>/dev/null | head -1`);
        intoExisting = intoExisting || dexec(`find ${DATA}/config/resources/core/ignition/images -name '${IMG}-in.png*' 2>/dev/null | head -1`);
        return tagged && themed && imaged && intoExisting ? true : null;
      }, 30000, 1000);
      return pass(merged && exists(PL, 'dz-fetched.txt') && tagged && themed && imaged && intoExisting,
        `merged=${merged} tag=${tagged} theme=${themed} image=${imaged} existing-folder=${intoExisting}`);
    });

    // Merge conflicts. Each round makes the local and remote branches change the same two files.
    const MC = exact('Merge Conflicts');
    // Merge checks share one open popup, so these do not close windows when they end.
    const dzk = (name, fn) => (only && !only.test(name) ? Promise.resolve() : check(name, fn));
    const unmerged = () => gq(PL, 'diff --name-only --diff-filter=U').split('\n').filter(Boolean);
    const mergeHead = () => dexec(`test -f '${DATA}/projects/${PL}/.git/MERGE_HEAD' && echo y || echo n`) === 'y';
    const conflictRows = () => tableWith(MC, 'File Path|Status');
    function diverge(tag) {
      writeFile(PL, 'dz-a.txt', `ours ${tag} a\n`);
      writeFile(PL, 'dz-b.txt', `ours ${tag} b\n`);
      g(PL, `add dz-a.txt dz-b.txt`);
      g(PL, `commit -qm "dz ours ${tag}"`);
      remoteCommit('dev', RL, `printf 'theirs ${tag} a\\n' > dz-a.txt; printf 'theirs ${tag} b\\n' > dz-b.txt; git add dz-a.txt dz-b.txt; git commit -qm "dz theirs ${tag}"`);
    }
    async function pullIntoConflict() {
      await openPull();
      await choose(PS, 0, '^origin$');
      await pullFromPopup();
      await waitWin(MC, 60000);
      return waitFor(() => { const t = conflictRows(); return t && t.rows.length === 2 && t; }, 10000, 'conflict rows');
    }
    async function selectConflict(file) {
      const t = conflictRows();
      const r = t.rows.find((x) => x.cells[0] === file);
      activate('Merge Conflicts');
      click(colX(t, 'File Path'), r.y);
      await sleep(300);
    }
    const statusOf = (file) => { const t = conflictRows(); const r = t && t.rows.find((x) => x.cells[0] === file); return r && r.cells[1]; };
    const MERGE = !only || only.test('Merge Conflict');
    let preMerge;

    if (MERGE) diverge('r1');
    await dzk('Merge Conflict › Pull into a conflict opens the popup listing both files', async () => {
      const t = await pullIntoConflict();
      return pass(mergeHead() && unmerged().length === 2 && t.rows.every((r) => r.cells[1] === 'Unresolved'), JSON.stringify(t.rows.map((r) => r.cells)));
    });
    await dzk('Merge Conflict › View Diff shows ours and theirs side by side', async () => {
      await selectConflict('dz-a.txt');
      await press(MC, 'View Diff');
      const w = await waitWin('^Diff: dz-a\\.txt', 15000).catch(() => null);
      const all = w ? JSON.stringify(texts('^Diff: dz-a\\.txt')) : '';
      if (w) closeWin(w.title);
      return pass(w && /ours r1 a/.test(all) && /theirs r1 a/.test(all), `window=${w && w.title} ours=${/ours r1 a/.test(all)} theirs=${/theirs r1 a/.test(all)}`);
    });
    await dzk('Merge Conflict › Take ours resolves the file to our side', async () => {
      await selectConflict('dz-a.txt');
      await press(MC, 'Take ours');
      const done = await until(async () => (!unmerged().includes('dz-a.txt') ? true : null), 15000, 500);
      return pass(done && fileOf(PL, 'dz-a.txt') === 'ours r1 a' && unmerged().includes('dz-b.txt') && statusOf('dz-a.txt') === 'Took ours',
        `a=${fileOf(PL, 'dz-a.txt')} unmerged=${unmerged()} status=${statusOf('dz-a.txt')}`);
    });
    await dzk('Merge Conflict › Take theirs resolves the file to their side', async () => {
      await selectConflict('dz-b.txt');
      await press(MC, 'Take theirs');
      const done = await until(async () => (!unmerged().length ? true : null), 15000, 500);
      return pass(done && fileOf(PL, 'dz-b.txt') === 'theirs r1 b' && statusOf('dz-b.txt') === 'Took theirs',
        `b=${fileOf(PL, 'dz-b.txt')} unmerged=${unmerged()}`);
    });
    await dzk('Merge Conflict › one side taken and then the other on the same file, in both orders: file, index and row show the side taken last', async () => {
      // Each ends as the two checks above left it, which Finish merge below reads.
      const blob = (ref, file) => gq(PL, `rev-parse ${ref}:${file}`);
      const bad = [];
      for (const [file, sides] of [['dz-a.txt', ['theirs', 'ours']], ['dz-b.txt', ['ours', 'theirs']]]) {
        for (const side of sides) {
          await selectConflict(file);
          await press(MC, `Take ${side}`);
          const want = `${side} r1 ${file[3]}`;
          const index = `100644 ${blob(side === 'ours' ? 'HEAD' : 'MERGE_HEAD', file)} 0`;
          const state = () => ({ disk: fileOf(PL, file), index: gq(PL, `ls-files -s -- ${file}`).split('\t')[0], row: statusOf(file) });
          const good = () => { const s = state(); return s.disk === want && s.index === index && s.row === `Took ${side}`; };
          if (!await until(async () => good() || null, 15000, 500)) bad.push(`${file} take ${side}: ${JSON.stringify(state())} want ${want}, ${index}`);
        }
      }
      return pass(!bad.length && mergeHead(), bad.join('; ') || `merging=${mergeHead()}`);
    });
    await dzk('Merge Conflict › Finish merge commits a merge with both parents', async () => {
      await press(MC, 'Finish merge');
      const gone = await waitGone(MC, 30000).catch(() => false);
      const parents = gq(PL, 'rev-list --parents -n1 HEAD').split(' ').length - 1;
      return pass(gone && parents === 2 && !mergeHead() && fileOf(PL, 'dz-a.txt') === 'ours r1 a' && fileOf(PL, 'dz-b.txt') === 'theirs r1 b',
        `parents=${parents} merging=${mergeHead()}`);
    });

    if (MERGE) { diverge('r2'); preMerge = headOf(PL); }
    await dzk('Merge Conflict › Take theirs for all resolves every file to their side', async () => {
      await pullIntoConflict();
      await press(MC, 'Take theirs for all');
      const done = await until(async () => (!unmerged().length ? true : null), 15000, 500);
      return pass(done && fileOf(PL, 'dz-a.txt') === 'theirs r2 a' && fileOf(PL, 'dz-b.txt') === 'theirs r2 b',
        `a=${fileOf(PL, 'dz-a.txt')} b=${fileOf(PL, 'dz-b.txt')}`);
    });
    await dzk('Merge Conflict › Abort merge (confirmed) puts the branch back as it was', async () => {
      await press(MC, 'Abort merge');
      await answer('Abort merge', 'Yes');
      const gone = await waitGone(MC, 30000).catch(() => false);
      return pass(gone && !mergeHead() && headOf(PL) === preMerge && fileOf(PL, 'dz-a.txt') === 'ours r2 a' && !gq(PL, 'status --porcelain -- dz-a.txt dz-b.txt'),
        `merging=${mergeHead()} head=${headOf(PL) === preMerge} a=${fileOf(PL, 'dz-a.txt')}`);
    });
    await dzk('Merge Conflict › Take ours for all resolves every file to our side', async () => {
      await pullIntoConflict();
      await press(MC, 'Take ours for all');
      const done = await until(async () => (!unmerged().length ? true : null), 15000, 500);
      const ok1 = done && fileOf(PL, 'dz-a.txt') === 'ours r2 a' && fileOf(PL, 'dz-b.txt') === 'ours r2 b';
      await press(MC, 'Finish merge');
      await waitGone(MC, 30000).catch(() => false);
      return pass(ok1 && !mergeHead(), `a=${fileOf(PL, 'dz-a.txt')} b=${fileOf(PL, 'dz-b.txt')} merging=${mergeHead()}`);
    });
    if (hasWin(MC)) { closeWin('Merge Conflicts'); await sleep(800); if (hasWin('^Abort merge$')) await answer('Abort merge', 'Yes'); }

    // Branches.
    const BM = exact('Branch Management');
    const branchLists = () => lists(BM).sort((a, b) => a.x - b.x);
    const localItem = (re) => branchLists()[0]?.items.find((i) => re.test(i.text));
    const remoteItem = (re) => branchLists()[1]?.items.find((i) => re.test(i.text));
    const branches = () => gq(PL, "for-each-ref --format='%(refname:short)' refs/heads").split('\n');
    async function openBranches() {
      if (!hasWin(BM)) await statusTip('Manage Branches');
      await waitWin(BM);
      // A popup just opened can still be moving into place: its rows are read once the lists hold
      // still between two looks, or a row menu lands where the row was.
      let last = '';
      return waitFor(() => {
        const l = branchLists();
        const at = l.length === 2 ? l.map((x) => `${x.x},${x.y}`).join(' ') : '';
        const still = at && at === last;
        last = at;
        return still && l;
      }, 10000, 'branch lists, in place');
    }
    const refreshButtons = () => find(BM, 'AbstractButton', '', '^Refresh$').sort((a, b) => a.x - b.x);
    // Branch Management raised first, as every other click here: with the main frame in front the
    // press lands on the main frame where the probe places the button.
    const refreshList = (i) => { activate(BM); click(...centre(refreshButtons()[i])); };
    await dz('Status bar › branch button opens Branch Management listing the branches', async () => {
      const l = await openBranches();
      return pass(l[0].items.some((i) => /^main/.test(i.text)) && statusText() === 'main', JSON.stringify(l[0].items.map((i) => i.text)));
    });
    await dz('Branch popup › Create Branch Cancel creates nothing', async () => {
      await openBranches();
      await pressTip(BM, 'Create Branch...');
      await waitWin('^Create New Branch$');
      await typeInto('^Create New Branch$', '^JTextField ', 0, 'dz-cancelled');
      await press('^Create New Branch$', 'Cancel');
      await sleep(2000);
      return pass(!branches().includes('dz-cancelled') && branchOf(PL) === 'main', branches().join(','));
    });
    await dz('Branch popup › Create Branch creates the branch and checks it out', async () => {
      await openBranches();
      await pressTip(BM, 'Create Branch...');
      await waitWin('^Create New Branch$');
      await typeInto('^Create New Branch$', '^JTextField ', 0, 'dz-feature');
      await press('^Create New Branch$', 'Create');
      const on = await until(async () => (branchOf(PL) === 'dz-feature' ? true : null), 30000, 1000);
      const listed = await waitFor(() => localItem(/^dz-feature/), 10000, 'listed').catch(() => null);
      const label = await waitFor(() => statusText() === 'dz-feature', 15000, 'branch label').catch(() => false);
      return pass(on && listed && label, `branch=${branchOf(PL)} listed=${!!listed} label=${statusText()}`);
    });
    await dz('Branch popup › local Refresh lists a branch made on the gateway', async () => {
      await openBranches();
      g(PL, 'branch dz-gw main');
      const before = !!localItem(/^dz-gw/);
      refreshList(0);
      const after = await waitFor(() => localItem(/^dz-gw/), 10000, 'dz-gw').catch(() => null);
      return pass(!before && after, `before=${before} after=${!!after}`);
    });
    await dz('Branch popup › local Switch (row menu) switches branch', async () => {
      await openBranches();
      const from = branchOf(PL);
      const it = localItem(/^main/);
      await rowMenu(BM, it.x, it.y, 'Switch');
      const on = await until(async () => (branchOf(PL) === 'main' ? true : null), 30000, 1000);
      return pass(from !== 'main' && on, `from=${from} now=${branchOf(PL)}`);
    });
    // Separate: a switch stashes the branch's uncommitted edit as auto-stash: <branch> and the switch
    // back applies it. One file at the project root, outside any resource, so Ignition leaves it be.
    const STASHED = `dz-stash-${RUN}.txt`;
    const autoStashes = (b) => gq(PL, 'stash list --format=%gd%x09%s').split('\n').filter((l) => l.endsWith(`auto-stash: ${b}`));
    const switchIn = async (re, to) => {
      await openBranches();
      const it = await waitFor(() => localItem(re), 10000, `${to} row`);
      await rowMenu(BM, it.x, it.y, 'Switch');
      return until(async () => (branchOf(PL) === to ? true : null), 30000, 1000);
    };
    await dz('Branch popup › local Switch with an uncommitted edit stashes it, and the Switch back applies it with no note', async () => {
      g(PL, 'checkout -q main');
      writeFile(PL, STASHED, 'base\n');
      g(PL, `add ${STASHED}`);
      g(PL, `commit -q -m "dz stash base" -- ${STASHED}`);
      writeFile(PL, STASHED, 'edited\n');
      const kept = autoStashes('main').length;
      const away = await switchIn(/^dz-feature/, 'dz-feature');
      const stashed = autoStashes('main').length === kept + 1;
      const onFeature = fileOf(PL, STASHED);
      const back = await switchIn(/^main/, 'main');
      await sleep(3000);
      const note = hasWin('^Switch branch$') ? texts('^Switch branch$').join(' ') : '';
      const after = fileOf(PL, STASHED);
      return pass(away && stashed && onFeature !== 'edited' && back && after === 'edited' && autoStashes('main').length === kept && !note,
        `away=${away} stashed=${stashed} on dz-feature=${JSON.stringify(onFeature)} back=${back} file=${JSON.stringify(after)} stashes=${autoStashes('main').length}/${kept} note=${note}`);
    });
    await dz('Branch popup › local Switch back to a branch its saved stash conflicts with keeps the stash, and the Switch branch note names the branch route', async () => {
      g(PL, `commit -q -m "dz stash edited" -- ${STASHED}`);
      writeFile(PL, STASHED, 'stashed\n');
      const base = headOf(PL);
      const away = await switchIn(/^dz-feature/, 'dz-feature');
      const saved = autoStashes('main');
      // main moves on under the stash: the same line changed, so applying it conflicts.
      g(PL, 'checkout -q main');
      writeFile(PL, STASHED, 'moved\n');
      g(PL, `commit -q -m "dz stash moved" -- ${STASHED}`);
      g(PL, 'checkout -q dz-feature');
      const back = await switchIn(/^main/, 'main');
      const shown = await waitWin('^Switch branch$', 20000).then(() => true, () => false);
      const said = shown ? texts('^Switch branch$').join(' ').replace(/\s+/g, ' ') : '';
      if (shown) await answer('Switch branch', 'OK');
      const left = autoStashes('main');
      const file = fileOf(PL, STASHED);
      for (const l of left) g(PL, `stash drop -q ${l.split('\t')[0]}`);
      return pass(away && saved.length === 1 && back && shown && left.length === 1 && file === 'moved'
        && said.includes('saved for main were not applied, so nothing on disk was overwritten')
        && said.includes(`pick commit ${base.slice(0, 7)}, Actions › Create branch here…`)
        && said.includes('apply the stash from the sidebar (Actions › Pop)')
        && !/committed or discarded|Nothing on disk was changed/.test(said),
      `away=${away} saved=${saved.length} back=${back} note=${shown} stashes left=${left.length} file=${JSON.stringify(file)} said=${said.slice(0, 600)}`);
    });
    await dz('Branch popup › remote Refresh fetches and lists a new remote branch', async () => {
      remoteCommit('dev', RL, 'echo r > dz-remote.txt && git add dz-remote.txt && git commit -qm "dz remote branch"', 'git push -q origin HEAD:dz-remote');
      await openBranches();
      const before = !!remoteItem(/dz-remote/);
      const n = logLines().length;
      refreshList(1);
      const after = await waitFor(() => remoteItem(/origin\/dz-remote/), 30000, 'origin/dz-remote').catch(() => null);
      // On a miss: did the fetch reach the git server, did the gateway get the ref, what was on screen.
      const seen = after ? '' : ` fetches=${newLog(n).length} ref=${!!gq(PL, 'rev-parse --verify -q refs/remotes/origin/dz-remote')} windows=${JSON.stringify(windows().map((w) => w.title))}`;
      return pass(!before && after && gq(PL, 'rev-parse --verify -q refs/remotes/origin/dz-remote'), `before=${before} after=${!!after}${seen}`);
    });
    await dz('Branch popup › remote Switch (row menu) switches to a tracking branch', async () => {
      await openBranches();
      const it = await waitFor(() => remoteItem(/origin\/dz-remote/), 10000, 'remote row');
      await rowMenu(BM, it.x, it.y, 'Switch');
      const on = await until(async () => (branchOf(PL) === 'dz-remote' ? true : null), 30000, 1000);
      const content = on && exists(PL, 'dz-remote.txt');
      return pass(on && content, `branch=${branchOf(PL)} file=${content}`);
    });
    await dz('Branch popup › Delete (row menu, confirmed) deletes the branch', async () => {
      g(PL, 'checkout -q main');
      // The status bar's 10 s poll renames its branch button from dz-remote to main; until it has,
      // the button is about to shrink, and a press aimed at its old middle lands beside it.
      await waitFor(() => statusText() === 'main', 15000, 'branch label main');
      // Delete refuses a branch with commits on no remote; the merge rounds left main unpushed.
      g(PL, 'branch -f dz-gw refs/remotes/origin/main');
      await openBranches();
      refreshList(0);
      const it = await waitFor(() => localItem(/^dz-gw/), 10000, 'dz-gw row');
      await rowMenu(BM, it.x, it.y, 'Delete');
      await answer('Confirm Delete', 'Yes');
      const gone = await until(async () => (!branches().includes('dz-gw') ? true : null), 20000, 1000);
      return pass(gone && branches().includes('main'), branches().join(','));
    });
    await dz('Branch popup › Clean up… deletes the merged branches ticked', async () => {
      g(PL, 'checkout -q main');
      // Merged into main and already on the remote, so Clean up may delete it.
      g(PL, 'branch -f dz-merged refs/remotes/origin/main');
      await openBranches();
      if (E.SHOTS) {
        // A branch whose remote branch is gone, beside the merged one, for the picture.
        g(PL, 'branch -f dz-gone refs/remotes/origin/main');
        g(PL, 'config branch.dz-gone.remote origin');
        g(PL, 'config branch.dz-gone.merge refs/heads/dz-gone');
        refreshList(0);
        await sleep(2500);
        activate(BM);
        await sleep(800);
        const bw = windows().find((w) => new RegExp(BM).test(w.title));
        if (bw) shotRegion('designer-branch-cleanup.png', bw.x, bw.y, bw.w, bw.h);
      }
      await press(BM, 'Clean up...');
      await waitWin('^Clean Up Branches$', 60000);
      const offered = JSON.stringify(texts('^Clean Up Branches$'));
      await answer('Clean Up Branches', 'Delete selected');
      await waitWin('^Clean Up Branches$', 30000);
      const summary = JSON.stringify(texts('^Clean Up Branches$'));
      await answer('Clean Up Branches', 'OK');
      return pass(/dz-merged/.test(offered) && !branches().includes('dz-merged') && /Deleted \d+ of/.test(summary),
        `offered=${offered.slice(0, 200)} summary=${summary.slice(0, 200)} branches=${branches().join(',')}`);
    });
    closeWin('Branch Management');

    // Project Browser change badges.
    const rowAt = (p) => browserRows().find((r) => r.path === p);
    async function updateProject() {
      await menu(MAIN(), 'File', 'Update Project');
      await sleep(1500);
      for (const w of windows()) if (/Update/.test(w.title || '')) await answer(w.title, 'OK').catch(() => {});
    }
    await dz('Project Browser › a changed view gets an amber dot that is really painted', async () => {
      g(PL, 'checkout -q main');
      const v = JSON.parse(fileOf(PL, VIEW));
      v.custom = { dz: RUN };
      writeFile(PL, VIEW, JSON.stringify(v, null, 2));
      await plat('POST', '/scan/projects'); await sleep(3000);
      await updateProject();
      await reveal('Perspective', 'Views');
      const r = await waitFor(() => { const x = rowAt('com.inductiveautomation.perspective/views/Main'); return x && x.dot && x; }, 25000, 'dot on Main').catch(() => null);
      // The dot sits on the bottom-left of the row's leading icon.
      const px = r ? probe('pixels', r.rx, r.ry, 14, r.rh, 'e2a03f', 12).count : 0;
      if (E.SHOTS && r) {
        // The whole Project Browser panel at its own width, from its title bar to just past the last row.
        const p = find(MAIN(), '^NavTreePanel ').find((c) => c.name === 'Project Browser');
        const end = Math.max(...browserRows().map((q) => q.ry + q.rh)) + 12;
        if (p) shotRegion('project-browser-badges.png', p.x, p.y, p.w, Math.min(end, p.y + p.h) - p.y);
        else console.log('  shot project-browser-badges.png failed: no Project Browser panel');
      }
      g(PL, `checkout -q -- ${VIEW}`);
      return pass(r && r.dot === '#e2a03f' && px > 10, `dot=${r && r.dot} painted=${px}`);
    });
    await dz('Project Browser › a stylesheet changed on the gateway is badged after one Update Project', async () => {
      writeFile(PL, CSS, `${fileOf(PL, CSS)}\n/* dz ${RUN} */\n`);
      await plat('POST', '/scan/projects'); await sleep(3000);
      await updateProject();
      await reveal('Perspective');
      // The stylesheet is listed inside the Styles node (style-classes).
      const styles = await waitFor(() => rowAt('com.inductiveautomation.perspective/style-classes'), 10000, 'Styles row');
      if (!styles.expanded) { activate(mainTitle); click(styles.x, styles.y); key('Right'); await sleep(800); }
      const r = await waitFor(() => { const x = browserRows().find((y) => /stylesheet/i.test(y.path || '') || /stylesheet/i.test(y.text)); return x && x.dot && x; }, 25000, 'dot on stylesheet').catch(() => null);
      const seen = browserRows().filter((x) => /perspective/i.test(x.path || '') || x.depth > 3).map((x) => `${x.text}|${x.path}|${x.dot}`);
      g(PL, `checkout -q -- ${CSS}`);
      return pass(r && r.dot === '#e2a03f', `dot=${r && r.dot} rows=${seen.join(' ; ')}`);
    });

    // A layout change made on the gateway shows in the status bar.
    await dz('Status bar › layout notice appears when the gateway switches layout', async () => {
      // Combined needs config versioning; set it up for this check alone when the gateway has none.
      const inited = !(await api('GET', '/status')).json.initialized;
      if (inited) {
        await api('POST', '/init', {});
        await until(async () => ((await api('GET', '/status')).json.initialized ? true : null), 60000, 1000);
      }
      const r = await api('POST', '/layout', { layout: 'combined', restoreHistory: false });
      const shown = r.status === 200 && await waitFor(() => find(MAIN(), '^JLabel ', '^Layout is now Combined').filter((c) => c.showing), 30000, 'notice').catch(() => null);
      const back = await api('POST', '/layout', { layout: 'separate', restoreHistory: true, archiveLeftovers: true });
      const again = back.status === 200 && await waitFor(() => find(MAIN(), '^JLabel ', '^Layout is now Separate').filter((c) => c.showing), 30000, 'notice').catch(() => null);
      if (inited) await api('POST', '/deinit', { removeRemote: true });
      const labels = find(MAIN(), '^JLabel ').filter((c) => c.showing && /Layout/.test(c.text || '')).map((c) => c.text);
      return pass(shown && shown.length && again && again.length, `combined=${r.status} ${r.text.slice(0, 120)} separate=${back.status} shown=${!!(shown && shown.length)} again=${!!(again && again.length)} labels=${JSON.stringify(labels)} windows=${JSON.stringify(windows().map((w) => w.title))}`);
    });

    // ── Combined: a Designer's branch switch, create and delete act on the whole gateway repository,
    // so they need the gateway's config write permission as well as the policy's (4.11.1). The
    // Designer and the suite's own session are both admin, so withholding the permission from admin
    // also refuses the suite's config scan, and with it the scan that would give it back. It is
    // withheld by pointing it at a role only a second user, dz-gwwrite, has; that user's session
    // runs the scans and reads the record back.
    const SECP = `${DATA}/config/resources/core/ignition/security-properties/config.json`;
    const USERS = `${DATA}/config/resources/core/ignition/user-source/default/users.json`;
    const GWW = 'dz-gwwrite', GWW_ROLE = 'DzGatewayWrite';
    let writeWas = null, writer = null;
    const writeFileAsRoot = (f, text) => dexec(`echo ${Buffer.from(text).toString('base64')} | base64 -d > ${f}`);
    const writerPlat = (m, p, b) => call(m, GW + '/data/api/v1' + p, b, {}, writer);
    async function gatewayWriter() {
      if (writer) return writer;
      const u = JSON.parse(dexec(`cat ${USERS}`));
      let role = u.roles.find((r) => r.rolename === GWW_ROLE);
      if (!role) {
        const admin = u.roles.find((r) => r.rolename === 'Administrator');
        role = { ...admin, uuid: require('crypto').randomUUID(), rolename: GWW_ROLE };
        u.roles.push(role);
      }
      if (!u.users.some((x) => x.username === GWW)) {
        const copy = JSON.parse(JSON.stringify(u.users.find((x) => x.username === 'admin')));
        Object.assign(copy, { username: GWW, uuid: require('crypto').randomUUID(), roles: [...copy.roles, role.uuid] });
        u.users.push(copy);
      }
      writeFileAsRoot(USERS, JSON.stringify(u, null, 2) + '\n');
      const s = await plat('POST', '/scan/config');
      if (!ok(s)) throw new Error(`scan for ${GWW}: ${s.status}`);
      // The user is there once it can sign in; session() throws until then.
      writer = await until(async () => session(GWW, E.GW_PASS).catch(() => null), 30000, 2000);
      if (!writer) throw new Error(`${GWW} could not sign in`);
      return writer;
    }
    // withheld: true points the write permission at GWW_ROLE (admin lacks it); false puts it back.
    async function gatewayWrite(withheld) {
      await gatewayWriter();
      const j = JSON.parse(dexec(`cat ${SECP}`));
      if (writeWas === null) writeWas = j.writePermissions;
      const want = withheld
        ? { type: 'AnyOf', securityLevels: [{ name: 'Authenticated', children: [{ name: 'Roles', children: [{ name: GWW_ROLE, children: [] }] }] }] }
        : writeWas;
      j.writePermissions = want;
      writeFileAsRoot(SECP, JSON.stringify(j, null, 2) + '\n');
      const s = await writerPlat('POST', '/scan/config');
      if (!ok(s)) throw new Error(`config scan as ${GWW}: ${s.status}`);
      // In force once the gateway's own record reads back as written. The scan route returns
      // before the scan has applied, and a read while it applies can come back 200 with no
      // config at all (the gateway logs NoSuchFileException on the outgoing version's
      // .resources blob): that is not in force yet, so poll on.
      // Keys sorted: the file on disk and the API order them differently.
      const sorted = (v) => (Array.isArray(v) ? v.map(sorted) : v && typeof v === 'object'
        ? Object.fromEntries(Object.keys(v).sort().map((k) => [k, sorted(v[k])])) : v);
      const roles = (p) => JSON.stringify(sorted(p && p.securityLevels));
      const live = await until(async () => {
        const r = await writerPlat('GET', '/resources/singleton/ignition/security-properties');
        return ok(r) && r.json.config && roles(r.json.config.writePermissions) === roles(want) ? true : null;
      }, 30000, 1000);
      if (!live) throw new Error(`write permission not ${withheld ? 'withheld' : 'restored'} after the scan`);
      // An open merge holds back every commit but its own.
      if (dexec(`test -f ${DATA}/.git/MERGE_HEAD && echo y || echo n`) === 'y') return;
      // The record change is config, and the auto-commit of it waits up to 2 minutes for config to
      // be quiet after a branch switch, so it could land inside the next check. Committed here
      // instead. Its answer is not the test: a sweep may have taken the change first. Without
      // --no-optional-locks each poll takes .git/index.lock, and the gateway's own add or branch
      // switch then fails on it.
      const made = await call('POST', GW + '/data/git-config/commit-changes',
        { repo: 'config', paths: ['config/resources/core/ignition/security-properties'], message: `dz write permission ${withheld ? 'withheld' : 'restored'}` }, {}, writer);
      const landed = await until(async () => (cgit('.', '--no-optional-locks status --porcelain -- config/resources/core/ignition/security-properties') === '' ? true : null), 20000, 1000);
      if (!landed) throw new Error(`the write permission change was not committed: ${made.status} ${JSON.stringify(made.json).slice(0, 200)}`);
    }
    const saidWrite = () => texts('').join(' ').replace(/\s+/g, ' ');
    // A refusal's dialog is answered with its OK, as a user would.
    async function closeErrors() {
      for (const w of windows().filter((x) => /error/i.test(x.title))) {
        await press(exact(w.title), 'OK').catch(() => closeWin(w.title));
        await waitGone(exact(w.title), 5000).catch(() => {});
      }
    }
    let combInited = false;
    async function toCombined() {
      if ((await api('GET', '/status')).json.layout === 'combined') return true;
      if (!(await api('GET', '/status')).json.initialized) {
        combInited = true;
        await api('POST', '/init', {});
        await until(async () => ((await api('GET', '/status')).json.initialized ? true : null), 60000, 1000);
      }
      const r = await api('POST', '/layout', { layout: 'combined', restoreHistory: false });
      const done = r.status === 200 && !!(await until(async () => ((await api('GET', '/status')).json.layout === 'combined' ? true : null), 60000, 1000));
      // The Designer says so in its status bar a few seconds later, and that moves the bar's buttons.
      if (done) await waitFor(() => find(MAIN(), '^JLabel ', '^Layout is now Combined').some((c) => c.showing), 30000, 'the layout notice');
      return done;
    }
    // A loose file at the project root, as a real project's README: with the merge and fetch
    // checks' dz-*.txt it stays through the Combined checks below, and the last one checks it.
    const README = '# DzL\n';
    if (!only || only.test('Combined')) {
      writeFile(PL, 'README.md', README);
      g(PL, 'add README.md');
      g(PL, 'commit -qm "dz: a README at the project root"');
    }
    await dz('Combined › Branch popup › local Switch without the gateway\'s config write permission is refused, saying so, and moves nothing', async () => {
      const comb = await toCombined();
      // Made before the permission is withheld: the gateway repository versions the security
      // properties, so a branch made after would carry the withheld permission to whoever checks it out.
      g(PL, 'branch -f dz-cw main');
      await gatewayWrite(true);
      const from = branchOf(PL);
      await openBranches();
      refreshList(0);
      const it = await waitFor(() => localItem(/^dz-cw/), 10000, 'dz-cw row');
      await rowMenu(BM, it.x, it.y, 'Switch');
      if (await waitWin('^Switch branch$', 5000).catch(() => null)) await answer('Switch branch', 'Yes');
      const said = await waitFor(() => /config write permission/.test(saidWrite()) && saidWrite(), 30000, 'the refusal').catch(() => '');
      await closeErrors();
      return pass(comb && /Not done: in the Combined layout a branch switch/.test(said) && branchOf(PL) === from,
        `combined=${comb} from=${from} now=${branchOf(PL)} said ${JSON.stringify(said.slice(0, 300))}`);
    });
    await dz('Combined › Branch popup › Create Branch without the gateway\'s config write permission is refused and creates nothing', async () => {
      await gatewayWrite(true);
      await openBranches();
      await pressTip(BM, 'Create Branch...');
      await waitWin('^Create New Branch$');
      await typeInto('^Create New Branch$', '^JTextField ', 0, 'dz-cw-new');
      await press('^Create New Branch$', 'Create');
      const said = await waitFor(() => /config write permission/.test(saidWrite()) && saidWrite(), 30000, 'the refusal').catch(() => '');
      await closeErrors();
      return pass(/creating a branch/.test(said) && !branches().includes('dz-cw-new'), `branches=${branches().join(',')} said ${JSON.stringify(said.slice(0, 300))}`);
    });
    await dz('Combined › Branch popup › Delete without the gateway\'s config write permission is refused and keeps the branch', async () => {
      await gatewayWrite(true);
      await openBranches();
      refreshList(0);
      const it = await waitFor(() => localItem(/^dz-cw/), 10000, 'dz-cw row');
      await rowMenu(BM, it.x, it.y, 'Delete');
      await answer('Confirm Delete', 'Yes');
      const said = await waitFor(() => /config write permission/.test(saidWrite()) && saidWrite(), 30000, 'the refusal').catch(() => '');
      await closeErrors();
      return pass(/deleting a branch/.test(said) && branches().includes('dz-cw'), `branches=${branches().join(',')} said ${JSON.stringify(said.slice(0, 300))}`);
    });
    await dz('Combined › with the gateway\'s config write permission, Switch, Create Branch and Delete in the Branch popup act on the gateway repository', async () => {
      await gatewayWrite(false);
      const out = {};
      try {
        await openBranches();
        refreshList(0);
        let it = await waitFor(() => localItem(/^dz-cw/), 10000, 'dz-cw row');
        await rowMenu(BM, it.x, it.y, 'Switch');
        if (await waitWin('^Switch branch$', 5000).catch(() => null)) await answer('Switch branch', 'Yes');
        out.switched = !!(await until(async () => (cgit('.', 'rev-parse --abbrev-ref HEAD') === 'dz-cw' ? true : null), 30000, 1000));
        // The Designer reloads every project after a Combined switch; typing into the next dialog
        // before it shows the new branch lost the keys.
        out.shown = !!(await waitFor(() => statusText() === 'dz-cw', 60000, 'dz-cw on the status bar').catch(() => null));
        await openBranches();
        await pressTip(BM, 'Create Branch...');
        await waitWin('^Create New Branch$');
        await typeInto('^Create New Branch$', '^JTextField ', 0, 'dz-cw-made');
        out.typed = find('^Create New Branch$', '^JTextField ').filter((c) => c.showing).map((c) => c.text).join(',');
        await press('^Create New Branch$', 'Create');
        out.created = !!(await until(async () => (cgit('.', "for-each-ref --format='%(refname:short)' refs/heads").split('\n').includes('dz-cw-made') ? true : null), 30000, 1000));
        // Create goes on to check the new branch out, asking first.
        if (await waitWin('^Switch branch$', 10000).catch(() => null)) await answer('Switch branch', 'Yes');
        out.onMade = !!(await until(async () => (cgit('.', 'rev-parse --abbrev-ref HEAD') === 'dz-cw-made' ? true : null), 30000, 1000));
        await waitFor(() => statusText() === 'dz-cw-made', 60000, 'dz-cw-made on the status bar').catch(() => null);
        cgit('.', 'checkout -q main');
        await openBranches();
        refreshList(0);
        it = await waitFor(() => localItem(/^dz-cw-made/), 10000, 'dz-cw-made row').catch(() => { throw new Error(`no dz-cw-made row; ${JSON.stringify(out)}`); });
        await rowMenu(BM, it.x, it.y, 'Delete');
        await answer('Confirm Delete', 'Yes');
        // Auto-commits made while it was checked out leave it unmerged: the delete asks again.
        if (await waitWin('^Delete Unmerged Branch$', 10000).catch(() => null)) await answer('Delete Unmerged Branch', 'Delete anyway');
        out.deleted = !!(await until(async () => (!cgit('.', "for-each-ref --format='%(refname:short)' refs/heads").split('\n').includes('dz-cw-made') ? true : null), 30000, 1000));
      } finally {
        await closeErrors();
        if (cgit('.', 'rev-parse --abbrev-ref HEAD') !== 'main') cgit('.', 'checkout -q main');
        cgit('.', 'branch -D dz-cw dz-cw-made 2>/dev/null || true');
      }
      return pass(out.switched && out.created && out.onMade && out.deleted, JSON.stringify(out));
    });
    await dz('Combined › Pull without the gateway\'s config write permission is refused, saying so, and moves nothing', async () => {
      // With the permission, a commit on the remote for the pull to bring in, were it allowed: the
      // gateway repository's remote set, this gateway's history pushed there, one commit more on top.
      await gatewayWrite(false);
      const set = await api('POST', '/remote', { uri: `${SRV.dev}/gateway.git`, branch: 'main', mode: 'inline', username: 'writer', password: E.W_PW });
      const pushed = await api('POST', '/push', {});
      if (!ok(set) || !ok(pushed)) throw new Error(`remote ${set.status} push ${pushed.status} ${pushed.text.slice(0, 200)}`);
      const incoming = remoteCommit('dev', 'gateway', `echo dz > config/dz-comb-pull.txt && git add -A && git commit -qm "dz comb pull"`).split('\n').pop();
      // Then without it.
      await gatewayWrite(true);
      const before = cgit('.', 'rev-parse HEAD');
      await dockTab('Commit');
      await openPull();
      await pullFromPopup();
      const said = await waitFor(() => /config write permission/.test(saidWrite()) && saidWrite(), 30000, 'the refusal').catch(() => '');
      await closeErrors();
      const pulled = cgit('.', `merge-base --is-ancestor ${incoming} HEAD && echo y || echo n`) === 'y';
      return pass(/Combined layout a pull/.test(said) && incoming && cgit('.', 'rev-parse HEAD') === before && !pulled,
        `head ${before.slice(0, 7)}→${cgit('.', 'rev-parse HEAD').slice(0, 7)} incoming ${incoming.slice(0, 7)} pulled=${pulled} said ${JSON.stringify(said.slice(0, 300))}`);
    });
    // One Designer pull into a conflict on two config files (outside the project, listed with a
    // leading /), made with the permission; the next two checks act on that merge without it.
    const CF1 = 'config/dz-cfl1.txt', CF2 = 'config/dz-cfl2.txt';
    const merging = () => cgit('.', 'rev-parse -q --verify MERGE_HEAD || true') !== '';
    const unmergedCfg = () => cgit('.', 'diff --name-only --diff-filter=U').split('\n').filter(Boolean);
    async function pullIntoConfigConflict() {
      await gatewayWrite(false);
      remoteCommit('dev', 'gateway', `echo theirs > ${CF1} && echo theirs > ${CF2} && git add -A && git commit -qm "dz cfl theirs"`);
      dexec(`echo ours > ${DATA}/${CF1} && echo ours > ${DATA}/${CF2} && chown 2003:2003 ${DATA}/${CF1} ${DATA}/${CF2}`);
      cgit('.', `add ${CF1} ${CF2}`);
      cgit('.', `commit -q -m "dz cfl ours" -- ${CF1} ${CF2}`);
      await openPull();
      await pullFromPopup();
      // The conflict popup, or the Pull message saying why there is none.
      const w = await waitFor(() => hasWin(MC) || pullOutcome(), 60000, 'the Merge Conflicts popup');
      if (!new RegExp(MC).test(w.title)) {
        const said = texts('^Pull$').join(' ').slice(0, 600);
        closeWin('Pull');
        throw new Error(`the pull said: ${said}`);
      }
      return !!(await waitFor(() => { const t = conflictRows(); return t && [CF1, CF2].every((f) => t.rows.some((r) => r.cells[0] === `/${f}`)) && t; }, 10000, 'the config rows').catch(() => null));
    }
    // Ends the merge as a user with the permission would: closing the popup offers Abort merge.
    async function endConfigConflict() {
      await gatewayWrite(false);
      await closeErrors();
      if (hasWin(MC)) {
        closeWin('Merge Conflicts');
        if (await waitWin('^Abort merge$', 5000).catch(() => null)) await answer('Abort merge', 'Yes');
        await waitGone(MC, 30000).catch(() => {});
      }
      await closeErrors();
      cgit('.', 'merge --abort 2>/dev/null || true');
    }
    await dz('Combined › Merge Conflicts › resolving a config file (outside the project) without the gateway\'s config write permission is refused and leaves it in conflict', async () => {
      const listed = await pullIntoConfigConflict();
      // Without it: Take ours on that row is refused. The merge stays open for the next check.
      await gatewayWrite(true);
      await selectConflict(`/${CF1}`);
      await press(MC, 'Take ours');
      const said = await waitFor(() => /config write permission/.test(saidWrite()) && saidWrite(), 30000, 'the refusal').catch(() => '');
      await closeErrors();
      const still = unmergedCfg().includes(CF1);
      return pass(listed && /resolving a conflict outside this project/.test(said) && still,
        `listed=${listed} still in conflict=${still} said ${JSON.stringify(said.slice(0, 300))}`);
    }, { keep: /^Merge Conflicts$/ });
    // On that merge with every file resolved (with the permission), neither Finish merge nor
    // Abort merge ends it without the permission.
    await dz('Combined › Merge Conflicts › Finish merge and Abort merge without the gateway\'s config write permission are refused, saying so, and leave the merge in progress', async () => {
      const out = { open: merging() && !!hasWin(MC) };
      try {
        if (!out.open) throw new Error('no merge open from the previous check');
        await gatewayWrite(false);
        // A row first: the refusal's dialog has just closed, and a first click only activates.
        await selectConflict(`/${CF2}`);
        await press(MC, 'Take ours for all');
        out.resolved = !!(await until(async () => (!unmergedCfg().length ? true : null), 15000, 500));
        if (!out.resolved) {
          out.said = windows().filter((w) => /error/i.test(w.title)).map((w) => texts(exact(w.title)).join(' ')).join(' | ');
          throw new Error(`Take ours for all left ${unmergedCfg().join(',')} in conflict; ${out.said.slice(0, 300)}`);
        }
        const head = cgit('.', 'rev-parse HEAD');
        await gatewayWrite(true);
        await press(MC, 'Finish merge');
        out.complete = await waitFor(() => /finishing a merge/.test(saidWrite()) && saidWrite(), 30000, 'the Complete refusal').catch(() => '');
        await closeErrors();
        out.afterComplete = { merging: merging(), head: cgit('.', 'rev-parse HEAD') === head };
        await press(MC, 'Abort merge');
        await answer('Abort merge', 'Yes');
        out.abort = await waitFor(() => /aborting a merge/.test(saidWrite()) && saidWrite(), 30000, 'the Abort refusal').catch(() => '');
        await closeErrors();
        // An abort drops MERGE_HEAD and puts the files back; refused, the merge is still open with
        // its resolutions staged.
        out.afterAbort = { merging: merging(), head: cgit('.', 'rev-parse HEAD') === head, staged: !unmergedCfg().length };
      } finally {
        await endConfigConflict();
      }
      const kept = (x) => x && x.merging && x.head;
      return pass(out.resolved && /Not done: in the Combined layout finishing a merge/.test(out.complete) && kept(out.afterComplete)
        && /Not done: in the Combined layout aborting a merge/.test(out.abort) && kept(out.afterAbort),
        JSON.stringify({ ...out, complete: (out.complete || '').slice(0, 200), abort: (out.abort || '').slice(0, 200) }));
    });
    // After the Designer branch switch (the check with the permission) and the Abort merge above, which
    // reload every project: the README is where it was, and the Designer, holding no unsaved edits,
    // pulls. Before 4.11.1 each loose root file came back as an unsaved edit and blocked this pull.
    await dz('Combined › a README at the project root stays put through a Designer branch switch and Abort merge, and the next Designer Pull goes through', async () => {
      await gatewayWrite(false);
      const incoming = remoteCommit('dev', 'gateway', `echo dz > config/dz-after.txt && git add -A && git commit -qm "dz after"`).split('\n').pop();
      const isIn = () => cgit('.', `merge-base --is-ancestor ${incoming} HEAD && echo y || echo n`) === 'y';
      await openPull();
      await pullFromPopup();
      // The remote still holds the conflict checks' commit, so the pull stops in the popup again:
      // with the permission, take theirs and complete it there.
      const w = await waitFor(() => hasWin(MC) || pullOutcome() || hasWin('^Error$') || (isIn() && { title: '' }), 60000, 'the pull').catch(() => null);
      let said = '';
      if (w && new RegExp(MC).test(w.title)) {
        await selectConflict(`/${CF1}`);
        await press(MC, 'Take theirs for all');
        await until(async () => (!unmergedCfg().length ? true : null), 15000, 500);
        await press(MC, 'Finish merge');
        await waitGone(MC, 30000).catch(() => {});
        await until(async () => (isIn() ? true : null), 30000, 1000);
      }
      said = windows().filter((x) => /^(Pull|Error)$/.test(x.title)).map((x) => texts(exact(x.title)).join(' ')).join(' | ').slice(0, 400);
      closeWin('Pull');
      await closeErrors();
      const pulled = isIn();
      const readme = fileOf(PL, 'README.md') === README.trim() && cgit('.', `--no-optional-locks status --porcelain -- projects/${PL}/README.md`) === '';
      return pass(pulled && readme && !said, `pulled=${pulled} readme=${readme} popup=${!!(w && w.title)} said ${JSON.stringify(said)}`);
    });
    // Back to Separate, and the permission given back, for the sessions that follow.
    if (writer || combInited || (await api('GET', '/status')).json.layout === 'combined') {
      if (writer) await gatewayWrite(false);
      if (merging() || hasWin(MC)) await endConfigConflict();
      await api('POST', '/layout', { layout: 'separate', restoreHistory: true, archiveLeftovers: true });
      if (combInited) await api('POST', '/deinit', { removeRemote: true });
    }

    // ── session 3: the practice project, its own repository and origin in either layout ────
    const PP = 'Git_Practice';
    const PO = 'git-practice/origin.git';
    const practiceRun = !only || only.test('Practice');
    let practiceInited = false;
    if (practiceRun) {
      const made = await api('POST', '/practice/create', { startOver: true });
      if (!ok(made)) throw new Error('practice create: ' + made.text.slice(0, 200));
      if (!(await until(async () => /Git_Practice/.test((await plat('GET', '/projects/list')).text), 60000, 2000))) {
        throw new Error('Git_Practice not loaded');
      }
      await openProject(PP);
    }
    // Edits the Main view's title as a save would, commits it from the Commit panel and pushes it
    // from there too; the commit and the origin's main, '' when either did not happen.
    async function practiceCommitPush(title, message) {
      const view = fileOf(PP, VIEW);
      writeFile(PP, VIEW, view.replace(/"text": "[^"]*station[^"]*"/, `"text": "${title}"`));
      await dockTab('Commit');
      await press(MAIN(), '', { cls: '^JButton ', tip: '^Refresh$' });
      await waitFor(() => changeRow(/Main/), 20000, 'the Main view listed');
      await untickAll();
      await tick(/Main/);
      await typeMessage(message);
      const before = headOf(PP);
      await press(MAIN(), 'Commit', { cls: '^JButton ' });
      const c = await until(async () => (headOf(PP) !== before ? headOf(PP) : null), 30000, 1000);
      if (!c) return { c: '', origin: '' };
      await press(MAIN(), 'Push', { cls: '^JButton ' });
      const origin = await until(async () => (cgit(PO, 'rev-parse main') === c ? c : null), 30000, 1000);
      return { c, origin: origin || '' };
    }

    await dz('Practice › Git_Practice opens set up in the Designer: its branch on the status bar and no Configure', async () => {
      const bar = await waitFor(() => statusText(), 30000, 'branch button').catch(() => null);
      const configure = find(MAIN(), '^JButton ', '^Configure$').filter((c) => c.showing).length;
      return pass(bar === 'main' && !configure, `bar=${bar} configure=${configure}`);
    });

    await dz('Practice › Commit from the Commit panel, then Push sends main to its own origin with no credential', async () => {
      const { c, origin } = await practiceCommitPush('Designer pump station', 'dz practice');
      const meta = c ? gq(PP, `log -1 --format='%an|%s' ${c}`) : '';
      const files = c ? gq(PP, `show --name-only --format= ${c}`) : '';
      return pass(c && origin === c && meta === `${user}|dz practice` && files === VIEW, `commit=${c} origin=${origin} meta=${meta} files=${files}`);
    });

    await dz('Practice (Combined) › the Designer keeps Git_Practice its own repository: no layout notice, and Commit and Push land in its history and origin, not the gateway repository', async () => {
      practiceInited = !(await api('GET', '/status')).json.initialized;
      if (practiceInited) {
        await api('POST', '/init', {});
        await until(async () => ((await api('GET', '/status')).json.initialized ? true : null), 60000, 1000);
      }
      const r = await api('POST', '/layout', { layout: 'combined', restoreHistory: false });
      const comb = r.status === 200 && await until(async () => ((await api('GET', '/status')).json.layout === 'combined' ? true : null), 60000, 1000);
      // Past two of the status bar's 10 s polls: a Designer that took the gateway's layout says so.
      await sleep(22000);
      const notice = find(MAIN(), '^JLabel ').filter((x) => x.showing && /Layout is now Combined/.test(x.text || '')).length;
      const { c, origin } = await practiceCommitPush('Combined pump station', 'dz practice comb');
      const gateway = cgit('.', 'log --format=%H -- projects/Git_Practice') === '' && cgit('.', 'ls-files -- projects/Git_Practice') === '';
      const back = await api('POST', '/layout', { layout: 'separate', restoreHistory: true, archiveLeftovers: true });
      const kept = back.status === 200 && headOf(PP) === c;
      return pass(comb && !notice && c && origin === c && gateway && kept,
        `combined=${r.status} ${r.text.slice(0, 120)} notice=${notice} commit=${c} origin=${origin} gateway-clean=${gateway} back=${back.status} kept=${kept}`);
    });

    await dz('Practice (Combined) › Remotes › Add Remote (+) on Git_Practice lands in its own .git/config with the credential picked, not in the gateway repository; a credential for its origin is refused, as that needs none', async () => {
      const name = `dzp-${RUN}`;
      const url = `${SRV.dev}/${name}.git`;
      const originUrl = gq(PP, 'remote get-url origin');
      const r = await api('POST', '/layout', { layout: 'combined', restoreHistory: false });
      const comb = r.status === 200 && await until(async () => ((await api('GET', '/status')).json.layout === 'combined' ? true : null), 60000, 1000);
      // Past two of the status bar's 10 s polls, so the Designer has the gateway's layout.
      await sleep(22000);
      // The message dialog wraps its text, so line breaks count as spaces.
      const failed = () => texts('').join('\n').replace(/([^\n])\n(?!Failed to )/g, '$1 ').match(/Failed to [^\n]*/g) || [];
      const startIds = new Set((await creds()).map((c) => c.id));
      let keyAdded = false;
      try {
        // An HTTPS credential for the git server, if an earlier check has not left one (as when only
        // these checks run), and an SSH key, which the origin's form lists, it being a folder path.
        await statusTip('Manage Git Credentials');
        await waitWin(UC);
        if (!(await creds()).some((c) => c.type === 'HTTPS' && c.host === BR)) await addHttps(BR, 'writer', E.W_PW);
        await pressTip(UC, 'Add SSH Key');
        const W = exact('Add SSH Key');
        await waitWin(W);
        await typeInto(W, '^JTextField ', 0, 'dzp-ssh');
        await typeInto(W, '^JTextArea ', 0, '');
        typeSecret(fs.readFileSync(path.join(E.STATE_DIR, 'designer-ssh-key'), 'utf8').trim());
        await press(W, 'OK');
        await waitGone(W);
        keyAdded = !!(await until(async () => credLike(await creds(), /dzp-ssh/), 20000, 1000));
        closeWin('User Credentials');
        // One HTTPS credential per user and host, so the list may hold one: the gateway's record of
        // the remote, read below, says which was attached.
        await openRemotes();
        await pressTip(MR, 'Add Remote');
        await typeInto(MR, '^JTextField ', 0, name);
        await typeInto(MR, '^JTextField ', 1, url);
        const offered = (await waitFor(() => combos(MR)[0], 10000, 'the credential list')).items;
        const picked = offered[0] || '';
        if (picked) await choose(MR, 0, exact(picked));
        const pickedCred = (await creds()).find((c) => c.type === 'HTTPS' && picked.endsWith(`(${c.username})`));
        await press(MR, 'Save');
        const listed = await waitFor(() => remotesTable() && remotesTable().rows.some((x) => x.cells[0] === name), 15000, `${name} row`).catch(() => false);
        const addFailed = failed();
        const own = gq(PP, `remote get-url ${name}`);
        const gateway = cgit('.', 'remote').split('\n');
        const record = dexec(`grep -rl '"remoteName": *"${name}"' '${DATA}/config/resources' 2>/dev/null | xargs -r cat`);
        const attached = !!pickedCred && /"projectId"/.test(record) && new RegExp(`"httpsCredentialId": *${pickedCred.id}\\b`).test(record);
        if (!listed) return pass(false, `listed=false addFailed=${JSON.stringify(addFailed)} own=${own} windows=${JSON.stringify(windows().map((w) => w.title))}`);
        let t = remotesTable();
        await rowMenu(t.window, colX(t, 'Name'), t.rows.find((x) => x.cells[0] === name).y, 'Edit');
        const form = await waitFor(() => combos(MR)[0], 10000, 'the edit form');
        const saved = !!picked && form.selected === picked;
        await press(MR, 'Back');
        await waitFor(() => remotesTable(), 5000, 'list card');

        // The practice origin, saved again with the SSH key picked: the URL saves, the credential is refused.
        t = remotesTable();
        await rowMenu(t.window, colX(t, 'Name'), t.rows.find((x) => x.cells[0] === 'origin').y, 'Edit');
        await waitFor(() => combos(MR)[0], 10000, 'the edit form');
        await choose(MR, 0, '^dzp-ssh$');
        await press(MR, 'Save');
        const said = await waitFor(() => { const m = failed(); return m.length && m.join(' | '); }, 30000, 'the refusal').catch(() => '');
        const kept = gq(PP, 'remote get-url origin') === originUrl;
        return pass(comb && listed && !addFailed.length && own === url && !gateway.includes(name) && saved && keyAdded
          && attached && /Failed to associate credential/.test(said) && !/Failed to update remote/.test(said)
          && said.replace(/\s+/g, ' ').includes("Git_Practice's origin is a folder on this gateway; it needs no credential.") && kept,
        `combined=${r.status} ${r.text.slice(0, 120)} offered=${JSON.stringify(offered)} picked=${picked} record=${record.replace(/\s+/g, ' ').slice(0, 200)} attached=${attached} listed=${!!listed} addFailed=${JSON.stringify(addFailed)} own=${own} gateway remotes=${JSON.stringify(gateway)} edit=${JSON.stringify(form)} key=${keyAdded} said ${JSON.stringify(said)} origin kept=${kept}`);
      } finally {
        for (const w of ['Manage Remotes', 'User Credentials']) closeWin(w);
        gq(PP, `remote remove ${name}`);
        for (const c of await creds()) if (!startIds.has(c.id)) await api('POST', '/credential-remove', { type: c.type, id: c.id });
        await api('POST', '/layout', { layout: 'separate', restoreHistory: true, archiveLeftovers: true });
      }
    });
    if (practiceInited) await api('POST', '/deinit', { removeRemote: true });

    // Leave the gateway as this phase found it.
    dk(['exec', '-u', 'abc', C, 'sh', '-c', 'pkill -f [B]ootstrapSwing; true']);
    await sleep(2000);
    for (const p of [PC, PL]) await plat('DELETE', `/projects/${p}`);
    if (practiceRun) {
      await plat('DELETE', '/projects/Git_Practice');
      dexec(`rm -rf ${DATA}/projects/Git_Practice ${DATA}/git-practice`);
    }
    for (const c of await creds()) if (!startCreds.has(c.id)) await api('POST', '/credential-remove', { type: c.type, id: c.id });
    for (const c of setAside) {
      await api('POST', '/credentials', { type: 'HTTPS', host: BR, username: c.username, mode: 'inline',
        password: c.username === 'writer' ? E.W_PW : E.R_PW });
    }
  }
};

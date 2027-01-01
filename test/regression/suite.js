// Git Integration regression checks, run by run.sh against one rig gateway. Phases run in order
// (sep1 → comb → sep2 → sep3 → audit → merged → modes → sync; ONLY=comma list picks some) and each check is one PASS/FAIL row.
// `web` (web.js, the Versioning page in a browser) and `designer` (designer.js, the real Designer) are
// not in that list: run each alone on a fresh gateway.
// Nor is `scheduled` (the module's timers and start-up migrations; it restarts this suite's gateway).
// Env from run.sh: GW_URL GW_PASS MODL CONTAINER LOCAL RIG_TOOL RIG_NAME RIG_RIG GIT_PORT BR W_PW R_PW STATE_DIR.
const path = require('path');
const fs = require('fs');
const { spawnSync } = require('child_process');
// PLAYWRIGHT_DIR names a Playwright install (docker.sh's runner image sets it); else the toolkit's.
const PW = process.env.PLAYWRIGHT_DIR ||
  '/Home-Claude/ignition-claude-toolkit/plugins/ignition/skills/verify-view/tool/node_modules/playwright';
const { chromium } = require(PW);
const { secureOriginLaunch } = require('./secure-origin');

const E = process.env;
const GW = E.GW_URL.replace(/\/+$/, '');
const NAME = E.RIG_NAME;
const PORT = +E.GIT_PORT;
const BR = E.BR;
const SRV = { dev: `https://${BR}:${PORT}`, prod: `https://${BR}:${PORT + 1}`,
  untrusted: `https://${BR}:${PORT + 2}`, redirect: `https://${BR}:${PORT + 3}` };
const D = `/tmp/gitreg-${NAME}`;
const DATA = '/usr/local/bin/ignition/data';
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// ── rig helpers ────────────────────────────────────────────────────────────────────────────────
function rsh(script, { allowFail = false } = {}) {
  const cmd = E.LOCAL ? ['bash', ['-s']] : [E.RIG_TOOL, ['sh', '--rig', E.RIG_RIG, 'bash', '-s']];
  const r = spawnSync(cmd[0], cmd[1], { input: 'set -e\n' + script, encoding: 'utf8' });
  if (r.status !== 0 && !allowFail) throw new Error(`rig sh failed (${r.status}): ${(r.stderr || '') + (r.stdout || '')}`.slice(0, 600));
  return (r.stdout || '').trim();
}
// A script run in the git servers' srv sidecar, where their repositories, log and signing key live
// (the Docker volume rig-servers.sh mounts at D): never on the docker host's own disk.
function srv(script, opts) {
  return rsh(`docker exec -i gitreg-${NAME}-srv bash -s <<'SRV_EOF'\nset -e\n${script}\nSRV_EOF`, opts);
}
// Shell that copies src (a path in the srv sidecar) into the gateway container as dest, replacing it.
function fromSrv(src, dest) {
  const dir = path.posix.dirname(src), base = path.posix.basename(src);
  return `set -o pipefail; docker exec gitreg-${NAME}-srv tar -C ${dir} -cf - ${base} | docker exec -i -u 0 ${E.CONTAINER} sh -c 'rm -rf ${dest} /tmp/xfer && mkdir -p /tmp/xfer ${path.posix.dirname(dest)} && tar -C /tmp/xfer -xf - && mv /tmp/xfer/${base} ${dest}'`;
}
// docker cp of a file from this machine: through the rig's shell, since a rig has no copy of the path.
function cpIn(local, dest) {
  const tmp = `${D}/cp-${path.basename(local)}`;
  rsh(`mkdir -p ${D} && echo ${fs.readFileSync(local).toString('base64')} | base64 -d > ${tmp} && docker cp ${tmp} ${E.CONTAINER}:${dest}`);
}
// git on a repository inside the running container (run.sh installs git there), as the gateway
// user. rel is relative to the data folder.
function cgit(rel, args) {
  return rsh(`docker exec -u 2003 ${E.CONTAINER} git -c safe.directory='*' -c user.name=regtest -c user.email=regtest@example.com -C ${DATA}/${rel} ${args}`);
}
// A copy of a bare repository from the host inside the container, for a fetch by path.
function bare(server, repo) {
  const c = `/tmp/bare/${server}/${repo}.git`;
  rsh(`${fromSrv(`${D}/${server}/${repo}.git`, c)}
docker exec -u 0 ${E.CONTAINER} chown -R 2003:2003 /tmp/bare`);
  return c;
}
const dexec = (cmd) => rsh(`docker exec ${E.CONTAINER} sh -c ${JSON.stringify(cmd)}`);
// Commit to a bare repository on the rig: clone, run script in the clone, push all branches.
// signed: commits are signed with run.sh's throwaway key, which the gateway trusts in place of
// GitHub's web-flow key.
function remoteCommit(server, repo, script, push = 'git push -q origin HEAD', signed = false) {
  const sign = signed ? `export GNUPGHOME=${D}/gnupg
git config user.signingkey "$(gpg --list-keys --with-colons | awk -F: '/^fpr/{print $10; exit}')"
git config commit.gpgsign true` : '';
  return srv(`W=$(mktemp -d); git clone -q ${D}/${server}/${repo}.git $W/c; cd $W/c
git config user.name remote-dev; git config user.email remote@example.com
${sign}
${script}
${push}
git rev-parse HEAD; rm -rf $W`);
}
const bareRev = (server, repo, ref) => srv(`git -C ${D}/${server}/${repo}.git rev-parse ${ref} 2>/dev/null || true`);
const logLines = () => srv(`cat ${D}/requests.log 2>/dev/null || true`).split('\n').filter(Boolean);

// ── gateway session ────────────────────────────────────────────────────────────────────────────
let browser, ctx, csrf;
async function login() {
  if (browser) await browser.close().catch(() => {});
  browser = await chromium.launch(secureOriginLaunch(GW));
  ({ ctx, csrf } = await session('admin', E.GW_PASS));
}
// A signed-in browser context of its own for one gateway user, and its CSRF token.
async function session(user, password, { on = browser, gw = GW } = {}) {
  // SHOTS (shots.sh): the pictures at twice the pixels, as the README's are.
  const ctx = await on.newContext({ ignoreHTTPSErrors: true, deviceScaleFactor: E.SHOTS ? 2 : 1 });
  // The Create token page is on the git server, which a rig keeps on its own docker network; the check is the URL the
  // button opens, so serve a stub for that path where this browser cannot reach the server, or is the full Chromium
  // (secureOriginLaunch), which shows the server's 401 as an error page of its own.
  if (!E.LOCAL || secureOriginLaunch(GW).channel) await ctx.route(`https://${BR}:${PORT}/settings/**`, (r) => r.fulfill({ status: 200, contentType: 'text/html', body: 'token page' }));
  const pg = await ctx.newPage();
  await pg.goto(gw + '/web/home', { waitUntil: 'load', timeout: 90000 });
  const btn = pg.locator('text=Log In').first();
  await btn.waitFor({ state: 'visible', timeout: 30000 }); await pg.waitForTimeout(1500); await btn.click();
  const u = pg.locator('input').first(); await u.waitFor({ timeout: 30000 }); await u.fill(user); await u.press('Enter');
  const p = pg.locator('input[type="password"]').first(); await p.waitFor({ timeout: 30000 }); await p.fill(password); await p.press('Enter');
  await pg.waitForLoadState('networkidle', { timeout: 30000 }).catch(() => {});
  await pg.waitForTimeout(2000);
  // Read in the page where gw is a name only that browser resolves (plainSession).
  const csrf = gw === GW ? (await (await ctx.request.get(GW + '/data/git-config/csrf')).json()).token
    : await pg.evaluate(async () => (await (await fetch('/data/git-config/csrf')).json()).token);
  if (!csrf) throw new Error(`login as ${user} failed: no CSRF token`);
  await pg.close();
  return { ctx, csrf };
}
// The gateway as a person meets it on plain HTTP: a browser of its own, without secureOriginLaunch, at a
// made-up name that resolves to the gateway's address, so no page of it is a secure context.
async function plainSession() {
  const u = new URL(GW);
  const gw = `http://gitreg-plain.test:${u.port || 80}`;
  const on = await chromium.launch({ args: [`--host-resolver-rules=MAP gitreg-plain.test ${u.hostname === 'localhost' ? '127.0.0.1' : u.hostname}`] });
  try {
    return { gw, ctx: (await session('admin', E.GW_PASS, { on, gw })).ctx, close: () => on.close() };
  } catch (e) {
    await on.close();
    throw e;
  }
}
async function call(method, url, body, headers = {}, as = { ctx, csrf }) {
  const opts = { method, headers: { 'X-CSRF-Token': as.csrf, 'Content-Type': 'application/json', ...headers }, timeout: 180000, failOnStatusCode: false };
  if (body !== undefined) opts.data = typeof body === 'string' || Buffer.isBuffer(body) ? body : JSON.stringify(body);
  const r = await as.ctx.request.fetch(url, opts);
  const text = await r.text();
  let json = null; try { json = JSON.parse(text); } catch (e) { /* not JSON */ }
  return { status: r.status(), json: json || {}, text };
}
const api = (m, p, b) => call(m, GW + '/data/git-config' + p, b);
// The same as another signed-in user (a session()).
const apiAs = (as, m, p, b) => call(m, GW + '/data/git-config' + p, b, {}, as);
const plat = (m, p, b, h) => call(m, GW + '/data/api/v1' + p, b, h);
const ok = (r) => r.status >= 200 && r.status < 300 && !r.json.error;
const refused = (r) => r.status >= 400;
const q = encodeURIComponent;

// The Designer's own calls, as a signed-in Designer session (designer-rpc.js).
const designerRpc = require('./designer-rpc.js')({ E, rsh });

// ── results ────────────────────────────────────────────────────────────────────────────────────
const rows = [];
let phase = '';
async function check(name, fn) {
  let res, detail = '';
  try {
    const out = await fn();
    res = out === true || (out && out.pass) ? 'PASS' : 'FAIL';
    detail = out && out.detail ? out.detail : (out === true ? '' : JSON.stringify(out).slice(0, 300));
  } catch (e) { res = 'FAIL'; detail = 'error: ' + e.message.slice(0, 1500); }
  rows.push({ phase, name, res, detail });
  console.log(`${res}  [${phase}] ${name}${res === 'FAIL' ? '  — ' + detail : ''}`);
}
const pass = (cond, detail) => ({ pass: !!cond, detail });
// The actor the platform records for a person's config change: the user name on 8.3, and on 2027
// idp:<provider>:<path>:<name> (run.sh exports IGNITION). The module reports it as the platform wrote it.
const personActor = (actor, user) => /^2027/.test(E.IGNITION || '')
  ? new RegExp(`^idp:[^:]+:[^:]*:${user}$`).test(actor || '') : actor === user;
async function until(fn, ms = 30000, step = 1500) {
  const end = Date.now() + ms; let v;
  while (Date.now() < end) { v = await fn(); if (v) return v; await sleep(step); }
  return v;
}

// ── shared steps ───────────────────────────────────────────────────────────────────────────────
let holiday = 0;
async function topCommit() { return ((await api('GET', '/history?skip=0&limit=3')).json.commits || [])[0]; }
async function configChange() {
  const before = await topCommit();
  const name = `regtest-${Date.now()}-${++holiday}`;
  const r = await plat('POST', '/resources/ignition/holiday', [{ name, enabled: true, config: { date: '2026-12-25T00:00:00Z', repeatAnnually: true } }]);
  if (!ok(r)) throw new Error('holiday create ' + r.status + ' ' + r.text.slice(0, 200));
  const c = await until(async () => { const t = await topCommit(); return t && (!before || t.hash !== before.hash) ? t : null; }, 40000);
  if (!c) throw new Error('no auto-commit after a config change');
  const files = (await api('GET', '/commit-files?hash=' + c.hash)).json.files || [];
  return { name, commit: c, files };
}
// The auto-committer has tried to commit since now: with no hold left, a flush was scheduled
// (commitInMs >= 0), then ran and either declined (-1: a protected branch, an open merge's retry
// unscheduled) or rescheduled itself (commitInMs grew). What it did is for the check to read.
async function flushRan(ms = 90000) {
  const rem = async () => (await api('GET', '/remote')).json;
  const scheduled = await until(async () => { const r = await rem(); return r.holdMs === 0 && r.commitInMs >= 0 ? r : null; }, ms, 500);
  if (!scheduled) return false;
  let last = scheduled.commitInMs;
  return !!(await until(async () => {
    const c = (await rem()).commitInMs;
    const ran = c === -1 || c > last;
    last = c;
    return ran;
  }, ms, 300));
}
async function project(name) { return ((await api('GET', '/projects')).json.projects || []).find((p) => p.name === name); }
const fileIn = (rel) => dexec(`cat ${DATA}/${rel} 2>/dev/null || true`);
// As the gateway's own user, so the gateway can later change or delete what it writes.
const asGw = (cmd) => rsh(`docker exec -u 2003 ${E.CONTAINER} sh -c ${JSON.stringify(cmd)}`);
// A script with variables of its own, which asGw's quoting would have the outer shell expand.
const asGwScript = (text) => rsh(`docker exec -i -u 2003 ${E.CONTAINER} bash -s <<'SCRIPT'
${text}
SCRIPT`);
const shasOf = async (query) => (await api('GET', '/log-search?' + query)).json.shas || [];
// A ref in a repository of the container: the commit it names (peeled), its object type, or ''.
const refAt = (rel, ref) => rsh(`docker exec -u 2003 ${E.CONTAINER} git -c safe.directory='*' -C ${DATA}/${rel} rev-parse -q --verify '${ref}^{commit}' || true`);
// Every file the commit panel's list read (GET /uncommitted) names, for qs 'project=…' or 'repo=config'.
const listedFiles = async (qs) => ((await api('GET', `/uncommitted?${qs}`)).json.changes || []).flatMap((c) => c.files);
const refType = (rel, ref) => rsh(`docker exec -u 2003 ${E.CONTAINER} git -c safe.directory='*' -C ${DATA}/${rel} cat-file -t '${ref}' 2>/dev/null || true`);
// The ref routes on one repository (body: project or repo), each refusal checked to leave the refs
// as they were. rel is that repository's folder under the data directory.
async function refRoutes(rel, body, tag) {
  const refs = () => cgit(rel, "for-each-ref --format='%(refname) %(objectname)'");
  const old = cgit(rel, 'rev-parse HEAD~1');
  const before = { head: cgit(rel, 'rev-parse HEAD'), branch: cgit(rel, 'rev-parse --abbrev-ref HEAD') };
  const br = await api('POST', '/create-branch-at', { ...body, sha: old, name: `rb-${tag}` });
  const ann = await api('POST', '/create-tag-at', { ...body, sha: old, name: `rt-${tag}-ann`, message: `route tag ${tag}` });
  const light = await api('POST', '/create-tag-at', { ...body, sha: old, name: `rt-${tag}-light` });
  const made = { branch: refAt(rel, `refs/heads/rb-${tag}`), ann: refAt(rel, `refs/tags/rt-${tag}-ann`), annType: refType(rel, `refs/tags/rt-${tag}-ann`),
    tagger: cgit(rel, `for-each-ref --format='%(taggername)|%(contents:subject)' refs/tags/rt-${tag}-ann`),
    light: refAt(rel, `refs/tags/rt-${tag}-light`), lightType: refType(rel, `refs/tags/rt-${tag}-light`),
    head: cgit(rel, 'rev-parse HEAD'), on: cgit(rel, 'rev-parse --abbrev-ref HEAD') };
  const snap = refs();
  const no = {
    takenBranch: await api('POST', '/create-branch-at', { ...body, sha: before.head, name: `rb-${tag}` }),
    takenMain: await api('POST', '/create-branch-at', { ...body, sha: old, name: before.branch }),
    takenTag: await api('POST', '/create-tag-at', { ...body, sha: before.head, name: `rt-${tag}-light`, message: 'again' }),
    space: await api('POST', '/create-branch-at', { ...body, sha: old, name: 'has space' }),
    dots: await api('POST', '/create-tag-at', { ...body, sha: old, name: 'a..b' }),
    lock: await api('POST', '/create-branch-at', { ...body, sha: old, name: 'x.lock' }),
    nosha: await api('POST', '/create-branch-at', { ...body, sha: '0'.repeat(40), name: `rb-${tag}-nosha` }),
    short: await api('POST', '/create-tag-at', { ...body, sha: old.slice(0, 10), name: `rt-${tag}-short` }),
    delMissing: await api('POST', '/delete-tag', { ...body, name: `rt-${tag}-none` }),
    delOut: await api('POST', '/delete-tag', { ...body, name: `../heads/${before.branch}` }),
  };
  const unchanged = refs() === snap;
  const bad = Object.entries(no).filter(([, r]) => r.status !== 400).map(([k, r]) => `${k} ${r.status}`);
  const words = /already exists/.test(no.takenBranch.json.error) && /already exists/.test(no.takenTag.json.error) && /not a valid/.test(no.space.json.error);
  const del = await api('POST', '/delete-tag', { ...body, name: `rt-${tag}-light` });
  const after = { light: refAt(rel, `refs/tags/rt-${tag}-light`), ann: refAt(rel, `refs/tags/rt-${tag}-ann`), branch: refAt(rel, `refs/heads/rb-${tag}`) };
  cgit(rel, `branch -D rb-${tag}`);
  cgit(rel, `tag -d rt-${tag}-ann`);
  return pass(ok(br) && ok(ann) && ok(light) && ok(del) && made.branch === old && made.ann === old && made.annType === 'tag'
    && made.tagger === `admin|route tag ${tag}` && made.light === old && made.lightType === 'commit' && made.head === before.head && made.on === before.branch
    && !bad.length && words && unchanged && after.light === '' && after.ann === old && after.branch === old,
  `made ${JSON.stringify(made)} want ${old}; not refused with 400: ${bad.join(', ') || 'none'}; messages ok=${words} (${no.takenBranch.json.error} / ${no.space.json.error}); refs unchanged by refusals=${unchanged}; after delete ${JSON.stringify(after)}`);
}
// Sync now pressed while a sync of the same repository is in flight. The git server holds that run's
// fetch (hold-<repo>, gitserver.py); a second Sync now goes in once the hold has started, and the hold
// ends only when the gateway logs that a Sync now is waiting for it, or when both have answered (which
// is the race: one answered "already running" without a run of its own). The timer may be the run held,
// which only adds a third run. Answers both results and the fetches the server saw after the hold.
async function heldSyncNow(repo, route, body, waitLine) {
  const waits = () => +rsh(`docker logs ${E.CONTAINER} 2>&1 | grep -cF ${JSON.stringify(waitLine)} || true`);
  const w0 = waits(); const n0 = logLines().length;
  const fetches = () => logLines().slice(n0).filter((l) => l.includes(`/${repo}.git/info/refs?service=git-upload-pack`) && / GET .* 200$/.test(l));
  srv(`touch ${D}/hold-${repo}`);
  let r1, r2, p1, p2, held = false, before = '';
  try {
    p1 = api('POST', route, body).then((r) => (r1 = r));
    held = !!await until(async () => logLines().slice(n0).some((l) => l.includes(' HOLD ') && l.includes(`/${repo}.git/`)), 60000, 500);
    if (held) {
      p2 = api('POST', route, body).then((r) => (r2 = r));
      await until(async () => (r1 && r2) || waits() > w0, 60000, 500);
      before = `answered while held: ${[r1 && 'first', r2 && 'second'].filter(Boolean).join(', ') || 'none'}`;
    }
  } finally { srv(`rm -f ${D}/hold-${repo}`); }
  await p1; if (p2) await p2;
  const results = [r1, r2].map((r) => r && (r.json.result || r.text.slice(0, 160)));
  return { held, r1, r2, results, waited: waits() - w0, fetches: fetches().length, before,
    good: held && [r1, r2].every((r) => r && ok(r) && r.json.outcome === 'ok' && !/already running/.test(r.json.result || '')) };
}
// The commit panel's routes on one repository (body: project or repo). rel is the repository's folder
// under the data directory, pre where the project sits in it ('' or 'projects/X/'), dir a fresh folder
// for this run's files as the route names it. Lists (a resource by its folder, a file alone, a JSON
// file Ignition only reformatted left out), commits one resource, amends the other into it, reverts
// that, then cherry-picks a commit from a side branch; each checked with git for its parent, files,
// author and message.
async function commitRoutes(rel, pre, dir, body, tag) {
  const relp = rel === '.' ? '' : `${rel}/`;
  const qs = body.project ? `project=${body.project}` : 'repo=config';
  const head = () => cgit(rel, 'rev-parse HEAD');
  const parent = (ref) => cgit(rel, `rev-parse ${ref}~1`);
  const filesOf = (ref) => cgit(rel, `show --name-only --format= ${ref}`).split('\n').filter(Boolean).sort().join(',');
  const meta = (ref) => cgit(rel, `log -1 --format='%an|%s' ${ref}`);
  const R = (x) => `${pre}${dir}/${x}`;
  const put = (x, text) => { asGw(`mkdir -p $(dirname ${DATA}/${relp}${R(x)})`); writeIn(`${relp}${R(x)}`, text); };
  const exists = (x) => dexec(`test -e ${DATA}/${relp}${R(x)} && echo y || echo n`) === 'y';
  const json = pre ? 'project.json' : rel === '.' ? cgit(rel, "ls-files 'config/*resource.json' | head -1") : 'project.json';
  const base = head();
  // Config files stay uncommitted for a while here: hold the auto-commit, as the page's panel does.
  if (!body.project) await api('POST', '/commit-hold', { repo: 'config' });
  put('resA/resource.json', '{"scope":"A","version":1,"restricted":false,"overridable":true,"files":["code.py"],"attributes":{}}\n');
  put('resA/code.py', 'x = 1\n');
  put('b.txt', 'b\n');
  const orig = dexec(`base64 -w0 ${DATA}/${relp}${pre}${json}`);
  writeIn(`${relp}${pre}${json}`, JSON.stringify(JSON.parse(Buffer.from(orig, 'base64').toString()), null, 5) + '\n');
  const listed = (await api('GET', `/uncommitted?${qs}`)).json.changes || [];
  const mine = listed.filter((c) => c.path.startsWith(dir + '/')).map((c) => `${c.path}:${c.kind}:${c.files.length}`).sort().join(',');
  const reformatListed = listed.some((c) => c.path === json || c.files.includes(json));
  const c1 = await api('POST', '/commit-changes', { ...body, paths: [`${dir}/resA`], message: `page commit ${tag}` });
  const h1 = head();
  const one = { parent: parent(h1) === base, files: filesOf(h1), meta: meta(h1),
    bLeft: cgit(rel, `status --porcelain -- ${R('b.txt')}`) !== '', jsonLeft: cgit(rel, `status --porcelain -- ${pre}${json}`) !== '' };
  const c2 = await api('POST', '/commit-changes', { ...body, paths: [`${dir}/b.txt`], message: `page commit ${tag} amended`, amend: true });
  const h2 = head();
  const two = { parent: parent(h2) === base, files: filesOf(h2), meta: meta(h2) };
  writeB64(`${relp}${pre}${json}`, orig);
  const rv = await api('POST', '/revert-commit', { ...body, sha: h2 });
  const h3 = head();
  const three = { parent: parent(h3) === h2, files: filesOf(h3), meta: meta(h3), gone: !exists('b.txt') && !exists('resA/code.py') };
  // A commit on a side branch only: made on HEAD, kept by the branch, then HEAD moved back.
  put('c.txt', 'c\n');
  cgit(rel, `add ${R('c.txt')}`);
  cgit(rel, `commit -q -m "side ${tag}" --only ${R('c.txt')}`);
  const side = head();
  cgit(rel, `branch pc-side-${tag} ${side}`);
  cgit(rel, `reset -q --keep ${h3}`);
  const cp = await api('POST', '/cherry-pick', { ...body, sha: side });
  const h4 = head();
  const four = { parent: parent(h4) === h3, files: filesOf(h4), meta: meta(h4), there: exists('c.txt'), notSide: h4 !== side };
  cgit(rel, `branch -D pc-side-${tag}`);
  const res = [`${R('resA/code.py')},${R('resA/resource.json')}`, `${R('b.txt')},${R('resA/code.py')},${R('resA/resource.json')}`];
  return pass(mine === `${dir}/b.txt:added:1,${dir}/resA:added:2` && !reformatListed && ok(c1) && ok(c2) && ok(rv) && ok(cp)
    && one.parent && one.files === res[0] && one.meta === `admin|page commit ${tag}` && one.bLeft && one.jsonLeft
    && two.parent && two.files === res[1] && two.meta === `admin|page commit ${tag} amended`
    && three.parent && three.files === res[1] && /^admin\|Revert "page commit/.test(three.meta) && three.gone
    && four.parent && four.files === R('c.txt') && four.meta === `admin|side ${tag}` && four.there && four.notSide,
  `listed ${mine} (reformatted ${json} listed=${reformatListed}); commit ${c1.status} ${JSON.stringify(one)}; amend ${c2.status} ${JSON.stringify(two)}; revert ${rv.status} ${rv.text.slice(0, 120)} ${JSON.stringify(three)}; cherry-pick ${cp.status} ${cp.text.slice(0, 120)} ${JSON.stringify(four)}`);
}
// The backup refs of a repository (refs/gitcfg/backup/…), by name.
const backups = (rel) => cgit(rel, "for-each-ref --format='%(refname)' refs/gitcfg/backup/").split('\n').filter(Boolean);
// A commit on HEAD made with git plumbing (same tree), so nothing staged rides along; answers its SHA.
const emptyCommit = (rel, msg) => { const c = cgit(rel, `commit-tree HEAD^{tree} -p HEAD -m "${msg}"`); cgit(rel, `update-ref HEAD ${c}`); return c; };
// Reset on one repository (body: project or repo; rel its folder under the data directory, pre the
// project's prefix there, dir a fresh folder): three commits, then each mode in modes previewed, run
// and undone. Soft leaves the third file staged, mixed untracked; hard (with a tracked file edited and
// an untracked one, when dirty) removes the later files, keeps the edit in a new backup commit on the
// old HEAD, and Undo puts both back. Checked with git: HEAD, status, files and the backup's content.
async function resetRoutes(rel, pre, dir, body, tag, { dirty = true, modes = ['soft', 'mixed', 'hard'] } = {}) {
  const relp = rel === '.' ? '' : `${rel}/`;
  const qs = body.project ? `project=${body.project}` : 'repo=config';
  const head = () => cgit(rel, 'rev-parse HEAD');
  const R = (x) => `${pre}${dir}/${x}`;
  const at = (x) => `${relp}${R(x)}`;
  const exists = (x) => dexec(`test -e ${DATA}/${at(x)} && echo y || echo n`) === 'y';
  const st = () => cgit(rel, `status --porcelain -- ${pre}${dir}`);
  asGw(`mkdir -p ${DATA}/${relp}${pre}${dir}`);
  const c = [];
  for (const n of [1, 2, 3]) {
    writeIn(at(`f${n}.txt`), `${n}\n`);
    cgit(rel, `add ${R(`f${n}.txt`)}`);
    cgit(rel, `commit -q -m "reset ${tag} ${n}" --only ${R(`f${n}.txt`)}`);
    c.push(head());
  }
  const pv = async (sha, mode) => (await api('GET', `/reset-preview?${qs}&sha=${sha}&mode=${mode}`)).json;
  const out = {};
  const good = [];
  const p0 = await pv(c[0], 'soft');
  out.preview = { leaving: (p0.leaving || []).map((x) => x.sha).join(',') === `${c[2]},${c[1]}`, count: p0.leavingCount, refused: p0.refused || null };
  good.push(out.preview.leaving && out.preview.count === 2 && !out.preview.refused);
  for (const mode of modes.filter((m) => m !== 'hard')) {
    const r = await api('POST', '/reset', { ...body, sha: c[1], mode });
    const after = { ok: ok(r), head: head() === c[1], st: st() };
    const u = await api('POST', '/undo', body);
    out[mode] = { ...after, undo: ok(u), back: head() === c[2], stAfter: st() };
    good.push(after.ok && after.head && after.st === (mode === 'soft' ? 'A  ' : '?? ') + R('f3.txt') && ok(u) && head() === c[2] && st() === '');
  }
  if (modes.includes('hard')) {
    if (dirty) {
      writeIn(at('f1.txt'), 'dirty\n');
      writeIn(at('u.txt'), 'untracked\n');
    }
    const ph = await pv(c[0], 'hard');
    out.hardPreview = { files: (ph.files || []).join(','), uncommitted: (ph.uncommitted || []).join(','), refused: ph.refused || null };
    const before = backups(rel);
    const r = await api('POST', '/reset', { ...body, sha: c[0], mode: 'hard' });
    const made = backups(rel).filter((x) => !before.includes(x));
    const b = made[0];
    out.hard = { ok: ok(r), head: head() === c[0], gone: !exists('f2.txt') && !exists('f3.txt'), f1: fileIn(at('f1.txt')).trim(),
      untracked: dirty ? fileIn(at('u.txt')).trim() : '-', made: made.length, said: r.json.backup === b,
      parent: !!b && cgit(rel, `rev-parse ${b}~1`) === c[2], kept: b ? cgit(rel, `show ${b}:${R('f1.txt')}`) : '' };
    const s = (await api('GET', `/undo-state?${qs}`)).json;
    const u = await api('POST', '/undo', { ...body, id: s.id });
    out.hardUndo = { state: s.available && s.kind === 'reset' && (s.will || '').includes(b), ok: ok(u), head: head() === c[2],
      back: exists('f2.txt') && exists('f3.txt'), f1: fileIn(at('f1.txt')).trim(), st: st() };
    const rp = (x) => (pre ? R(x).slice(pre.length) : R(x));
    good.push(out.hardPreview.files === `${rp('f2.txt')},${rp('f3.txt')}` && out.hardPreview.uncommitted === (dirty ? rp('f1.txt') : '') && !out.hardPreview.refused
      && out.hard.ok && out.hard.head && out.hard.gone && out.hard.f1 === '1' && out.hard.untracked === (dirty ? 'untracked' : '-') && out.hard.made === 1
      && out.hard.said && out.hard.parent && out.hard.kept === (dirty ? 'dirty' : '1')
      && out.hardUndo.state && out.hardUndo.ok && out.hardUndo.head && out.hardUndo.back && out.hardUndo.f1 === (dirty ? 'dirty' : '1')
      && out.hardUndo.st === (dirty ? `M ${R('f1.txt')}\n?? ${R('u.txt')}` : ''));  // cgit trims the leading space of ' M'
    if (dirty) {
      cgit(rel, `checkout -q -- ${R('f1.txt')}`);
      asGw(`rm -f ${DATA}/${at('u.txt')}`);
    }
  }
  return pass(good.every(Boolean), `${good.map((g) => (g ? 'y' : 'n')).join('')} ${JSON.stringify(out)}`);
}
const ls = {};
// The fixtures' Main view, edited as the Designer would save it: the Title label's text changed
// and given a position, a label added. Answers the original bytes (base64), for a restore.
const VIEW = 'com.inductiveautomation.perspective/views/Main/view.json';
function editView(rel, text) {
  const orig = dexec(`base64 -w0 ${DATA}/${rel}`);
  const v = JSON.parse(Buffer.from(orig, 'base64').toString());
  v.root.children[0].props.text = text;
  v.root.children[0].position = { basis: '40px' };
  v.root.children.push({ type: 'ia.display.label', meta: { name: 'DiffAdded' }, position: { basis: '20px' }, props: { text: 'added' } });
  writeIn(rel, JSON.stringify(v, null, 2) + '\n');
  return orig;
}
const writeB64 = (rel, b64) => asGw(`echo ${b64} | base64 -d > ${DATA}/${rel}`);
const writeIn = (rel, text) => writeB64(rel, Buffer.from(text).toString('base64'));
// What /file-diff must answer for editView's change.
const viewWant = (was, text) => JSON.stringify([
  { path: 'root/Title', type: 'ia.display.label', change: 'changed', values: [
    { key: 'position.basis', old: null, new: '40px' }, { key: 'props.text', old: was, new: text }] },
  { path: 'root/DiffAdded', type: 'ia.display.label', change: 'added', values: [] }]);
const CODE = 'ignition/script-python/util/code.py';
// A script-python resource's resource.json, for a new resource written to disk.
const RES_JSON = '{"scope":"A","version":1,"restricted":false,"overridable":true,"files":["code.py"],"attributes":{}}\n';
// Whether the running gateway holds a project file: the platform's project export, which is built
// from the project as the gateway has it loaded, not from the folder on disk.
async function gwHas(project, rel) {
  const r = await ctx.request.get(`${GW}/data/api/v1/projects/export/${project}`, { failOnStatusCode: false, timeout: 60000 });
  if (r.status() !== 200) return false;
  const f = path.join(E.STATE_DIR, 'export.zip');
  fs.writeFileSync(f, await r.body());
  return (spawnSync('unzip', ['-Z1', f], { encoding: 'utf8' }).stdout || '').split('\n').includes(rel);
}
async function scanProjects() { await plat('POST', '/scan/projects'); await sleep(3000); }
async function events() { return (await api('GET', '/events')).json.log || []; }
async function restart(mode) {
  // A mode is set only in ignition.conf; the restart is of this suite's own rig gateway.
  dexec(`sed -i '/ignition.config.mode/d' ${DATA}/ignition.conf` + (mode ? ` && echo 'wrapper.java.additional.90=-Dignition.config.mode=${mode}' >> ${DATA}/ignition.conf` : ''));
  await bounce();
}
// Restarts this suite's own gateway; offline() runs while it is stopped.
async function bounce(offline) {
  if (offline) {
    rsh(`docker stop ${E.CONTAINER} >/dev/null`);
    offline();
    rsh(`docker start ${E.CONTAINER} >/dev/null`);
  } else {
    rsh(`docker restart ${E.CONTAINER} >/dev/null`);
  }
  const up = await until(async () => {
    const r = spawnSync('curl', ['-s', '-m3', GW + '/system/gwinfo'], { encoding: 'utf8' });
    return /ContextStatus=RUNNING/.test(r.stdout || '');
  }, 300000, 5000);
  if (!up) throw new Error('gateway did not come back');
  await sleep(8000);
  await login();
}
const credId = {};
// Times compared with the gateway's own timestamps (Logs events, audit rows) come from the
// gateway's clock: a rig VM's clock can drift minutes from this machine's. The reading is taken
// over SSH, so it is placed mid-way through the call and ignored below a few seconds, where the
// call's own latency would matter more than the drift.
let skew = 0;
const gwNow = () => Date.now() + skew;
function measureSkew() {
  const before = Date.now();
  const t = +dexec('date +%s%3N');
  const s = t ? t - (before + Date.now()) / 2 : 0;
  skew = Math.abs(s) > 5000 ? Math.round(s) : 0;
  if (skew) console.log(`gateway clock is ${Math.round(skew / 1000)} s from this machine's; times follow the gateway`);
}

// ── phases ─────────────────────────────────────────────────────────────────────────────────────
async function sep1() {
  phase = 'sep1';
  await check('init config versioning', async () => {
    const r = await api('POST', '/init', {});
    const s = (await api('GET', '/status')).json;
    return pass(ok(r) && s.initialized && s.layout === 'separate', `init ${r.status} ${r.text.slice(0, 120)} layout=${s.layout}`);
  });
  await check('config change auto-commits only config/', async () => {
    const { files } = await configChange();
    return pass(files.length > 0 && files.every((f) => f.path.startsWith('config/')), files.map((f) => f.path).join(','));
  });
  await check('Changes settle, History lists it, file diff reads it', async () => {
    const { name, commit, files } = await configChange();
    const f = files.find((x) => x.path.includes(name)) || files[0];
    const d = (await api('GET', `/file-diff?hash=${commit.hash}&path=${q(f.path)}`)).json;
    const s = await until(async () => { const j = (await api('GET', '/status')).json; return j.dirty === false ? j : null; }, 20000);
    const h = (await api('GET', '/history?skip=0&limit=50')).json.commits || [];
    return pass(s && h.length >= 3 && (d.new || '').includes('repeatAnnually'), `history=${h.length} dirty=${s ? s.dirty : '?'} diff=${(d.new || '').length}`);
  });
  await check('Git ignore tree below the root', async () => {
    const root = (await api('GET', '/tree?path=')).json.entries || [];
    const cfg = (await api('GET', '/tree?path=config')).json.entries || [];
    const c = root.find((e) => e.name === 'config');
    const res = cfg.find((e) => e.name === 'resources');
    return pass(c && !c.excluded && res && !res.excluded && root.some((e) => e.excluded),
      `config=${c && c.excluded} config/resources=${res && res.excluded} rootExcluded=${root.filter((e) => e.excluded).length}`);
  });
  await check('never-versioned block cannot be undone', async () => {
    const before = (await api('GET', '/ignore')).json.text;
    const r = await api('POST', '/ignore', { text: before + '\n!**/config/local/\n!/ignition.conf\n' });
    const after = (await api('GET', '/ignore')).json.text;
    const tail = after.trim().split('\n').slice(-13).map((l) => l.trim());
    const loc = ((await api('GET', '/tree?path=config')).json.entries || []).find((e) => e.name === 'local');
    await api('POST', '/ignore', { text: before });
    return pass(ok(r) && tail[0] === '**/config/local/' && tail[11] === '*.keystore'
      && tail[12] === '# <<< Git Integration: never versioned' && (!loc || loc.excluded),
      `save ${r.status}; tail=${tail.join(' ')}; config/local excluded=${loc && loc.excluded}`);
  });
  await check('Git ignore tab writes only inside the managed block', async () => {
    const before = (await api('GET', '/ignore')).json.text;
    await api('POST', '/ignore', { text: '# mine\n*.mine\n' + before + '\n!/mine-after/\n' });
    const r = await api('POST', '/ignore', { exclude: ['config/zz-regression-tick.txt'] });
    const lines = (await api('GET', '/ignore')).json.text.split('\n').map((l) => l.trim());
    await api('POST', '/ignore', { text: before });
    const end = lines.indexOf('# <<< Git Integration');
    const tick = lines.indexOf('/config/zz-regression-tick.txt');
    return pass(ok(r) && lines[0] === '# mine' && lines[1] === '*.mine' && tick > 0 && tick < end
      && lines.indexOf('!/mine-after/') > end && lines.indexOf('!/mine-after/') < lines.indexOf('*.keystore'),
      `tick@${tick} end@${end} mine-after@${lines.indexOf('!/mine-after/')}`);
  });
  await check('HTTPS credentials saved (writer, reader)', async () => {
    const w = await api('POST', '/credentials', { type: 'HTTPS', host: BR, username: 'writer', mode: 'inline', password: E.W_PW });
    const rd = await api('POST', '/credentials', { type: 'HTTPS', host: BR, username: 'reader', mode: 'inline', password: E.R_PW });
    credId.writer = w.json.id; credId.reader = rd.json.id;
    // GET /credentials lists both, by id, with no secret in the answer.
    const list = await api('GET', '/credentials');
    const listed = (list.json.credentials || []).filter((c) => c.id === credId.writer || c.id === credId.reader);
    const secret = list.text.includes(E.W_PW) || list.text.includes(E.R_PW);
    return pass(ok(w) && ok(rd) && credId.writer && credId.reader && ok(list) && listed.length === 2
      && listed.every((c) => c.type === 'HTTPS' && /writer|reader/.test(JSON.stringify(c))) && !secret,
      `${w.status} ${rd.status}; GET ${list.status} listed ${JSON.stringify(listed).slice(0, 200)} secret shown=${secret}`);
  });
  await check('config remote: push goes main → main, as writer, to dev', async () => {
    const n = logLines().length;
    const s = await api('POST', '/remote', { uri: `${SRV.dev}/gateway.git`, branch: 'main', mode: 'inline', username: 'writer', password: E.W_PW });
    const p = await api('POST', '/push', {});
    const local = cgit('.', 'rev-parse HEAD');
    const lines = logLines().slice(n);
    return pass(ok(s) && ok(p) && p.json.from === 'main' && p.json.to === 'main' && bareRev('dev', 'gateway', 'main') === local
      && lines.some((l) => /-dev writer POST .*git-receive-pack 200/.test(l)),
    `save ${s.status} ${s.text.slice(0, 150)} push ${p.status} ${p.text.slice(0, 150)}`);
  });
  await check("an internal user source never commits its users' password hashes", async () => {
    const before = await topCommit();
    const r = await plat('POST', '/resources/ignition/user-source', [{ name: 'RegtestUsers', enabled: true,
      config: { profile: { type: 'INTERNAL' }, settings: {} } }]);
    const base = `${DATA}/config/resources/core/ignition/user-source`;
    dexec(`cp ${base}/default/users.json ${base}/RegtestUsers/users.json && sed -i 's/"admin"/"regtest"/' ${base}/RegtestUsers/users.json`);
    await plat('POST', '/scan/config');
    const c = await until(async () => { const t = await topCommit(); return t && (!before || t.hash !== before.hash) ? t : null; }, 40000);
    await sleep(5000);
    const tracked = cgit('.', 'ls-files').split('\n').filter((f) => /user-source\/[^/]+\/users\.json$/.test(f));
    const files = c ? ((await api('GET', '/commit-files?hash=' + c.hash)).json.files || []).map((f) => f.path) : [];
    const users = dexec(`test -f ${base}/RegtestUsers/users.json && echo yes || echo no`);
    return pass(ok(r) && c && files.some((f) => f.includes('RegtestUsers')) && !files.some((f) => f.endsWith('users.json'))
      && !tracked.length && users === 'yes', `create ${r.status}; commit files=${files.join(',')}; tracked=${tracked.join(',')}`);
  });
  await check('config remote: branch cfg-main pushes main → cfg-main', async () => {
    const s = await api('POST', '/remote', { uri: `${SRV.dev}/gateway.git`, branch: 'cfg-main', mode: 'inline', username: 'writer' });
    const p = await api('POST', '/push', {});
    const ok2 = ok(p) && p.json.to === 'cfg-main' && bareRev('dev', 'gateway', 'cfg-main') === cgit('.', 'rev-parse HEAD');
    await api('POST', '/remote', { uri: `${SRV.dev}/gateway.git`, branch: 'main', mode: 'inline', username: 'writer' });
    return pass(ok(s) && ok2, `save ${s.status} ${s.text.slice(0, 120)}; push ${p.status} ${JSON.stringify(p.json).slice(0, 150)}`);
  });

  await check('config push sends the tags on the pushed commits; a tag the remote has elsewhere refuses it and changes nothing', async () => {
    const T = Date.now().toString(36).slice(-5);
    const refs = () => srv(`git -C ${D}/dev/gateway.git for-each-ref --format='%(refname) %(objectname)'`);
    await configChange();
    cgit('.', `tag cfg-t-${T}`);
    const old = cgit('.', 'rev-parse HEAD~1');
    cgit('.', `tag cfg-old-${T} ${old}`);
    const p = await api('POST', '/push', {});
    const sent = { t: bareRev('dev', 'gateway', `refs/tags/cfg-t-${T}`), old: bareRev('dev', 'gateway', `refs/tags/cfg-old-${T}`) };
    srv(`git -C ${D}/dev/gateway.git tag cfg-clash-${T} ${old}`);
    await configChange();
    cgit('.', `tag cfg-clash-${T}`);
    const before = refs();
    const clash = await api('POST', '/push', {});
    const unchanged = refs() === before;
    cgit('.', `tag -d cfg-clash-${T}`);
    const after = await api('POST', '/push', {});
    return pass(ok(p) && JSON.stringify(p.json.tags) === JSON.stringify([`cfg-old-${T}`, `cfg-t-${T}`]) && sent.t === cgit('.', `rev-parse cfg-t-${T}`) && sent.old === old
      && clash.status === 409 && new RegExp(`tag cfg-clash-${T} is already on origin`).test(clash.json.error) && unchanged
      && ok(after) && bareRev('dev', 'gateway', 'refs/heads/main') === cgit('.', 'rev-parse HEAD'),
    `push ${p.status} ${p.text.slice(0, 160)} remote ${JSON.stringify(sent)}; clash ${clash.status} ${clash.text.slice(0, 200)} unchanged=${unchanged}; after ${after.status} ${after.text.slice(0, 100)}`);
  });

  await check('gateway repository: a lone master behind a remote main is renamed by itself', async () => {
    cgit('.', 'branch -m main master');
    const offer = (await api('GET', '/remote')).json.renameMaster;
    const b = cgit('.', 'rev-parse --abbrev-ref HEAD');
    const logged = (await events()).some((e) => /Renamed local master to main to match the remote/.test(JSON.stringify(e)));
    return pass(!offer && b === 'main' && logged, `offer=${offer} now=${b} logged=${logged}`);
  });

  let linkReply = null;
  await check('link Example_A to its remote (Separate)', async () => {
    // A file only this gateway has: the remote's files replace the project's, so it goes from disk.
    asGw(`mkdir -p ${DATA}/projects/Example_A/link-only && printf 'kept by the link\\n' > ${DATA}/projects/Example_A/link-only/data.txt`);
    const r = await api('POST', '/project-init', { project: 'Example_A', url: `${SRV.dev}/example-a.git`, httpsCredentialId: credId.writer, branch: 'main' });
    linkReply = r;
    const p = await project('Example_A');
    // credentialId: the drawer shows the credential the project was linked with.
    return pass(ok(r) && p && p.versioned && p.branch === 'main' && p.remoteUrl && p.credentialId === credId.writer, `${r.status} ${r.text.slice(0, 200)} ${JSON.stringify(p || {}).slice(0, 200)}`);
  });
  await check('link to a remote with commits: a copy of the project folder is kept in the backup the reply names, and a file is recovered from it', async () => {
    const backup = (linkReply && linkReply.json && linkReply.json.backup) || '';
    const onGw = (rel) => asGw(`test -f ${DATA}/${rel} && echo yes || echo no`) === 'yes';
    const gone = !onGw('projects/Example_A/link-only/data.txt');
    // Below the data folder: the page never names where the gateway is installed.
    const named = backup.startsWith('var/git-release/kept/Example_A/') && /\/\d{8}T\d{6}Z$/.test(backup);
    const kept = named ? asGw(`cat ${DATA}/${backup}/link-only/data.txt`) : '';
    // Recovered as the docs say: copied back from the backup into the project.
    if (named) asGw(`mkdir -p ${DATA}/projects/Example_A/link-only && cp ${DATA}/${backup}/link-only/data.txt ${DATA}/projects/Example_A/link-only/`);
    const back = onGw('projects/Example_A/link-only/data.txt');
    if (back) asGw(`rm -rf ${DATA}/projects/Example_A/link-only`);
    return pass(named && gone && kept.trim() === 'kept by the link' && back,
      `backup=${backup} gone=${gone} kept="${kept}" recovered=${back} ${linkReply ? linkReply.text.slice(0, 200) : ''}`);
  });
  await check('init Example_B locally, starts on main', async () => {
    const r = await api('POST', '/project-init', { project: 'Example_B' });
    const p = await project('Example_B');
    return pass(ok(r) && p && p.versioned && p.branch === 'main', `${r.status} ${r.text.slice(0, 150)} branch=${p && p.branch}`);
  });
  await check('Branch column ↑1 ↓1', async () => {
    remoteCommit('dev', 'example-a', 'echo note > NOTES.md && git add NOTES.md && git commit -qm "Remote note"');
    cgit('projects/Example_A', 'commit -q --allow-empty -m "Local only"');
    cgit('projects/Example_A', `fetch -q ${bare('dev', 'example-a')} +refs/heads/*:refs/remotes/origin/*`);
    const p = await project('Example_A');
    cgit('projects/Example_A', 'reset -q --hard origin/main');
    const p2 = await project('Example_A');
    return pass(p && p.ahead === 1 && p.behind === 1 && p2.ahead === 0 && p2.behind === 0, `ahead=${p && p.ahead} behind=${p && p.behind}; after reset ${p2 && p2.ahead}/${p2 && p2.behind}`);
  });
  await check('Branches graph for a project', async () => {
    const g = (await api('GET', '/branch-graph?project=Example_A&limit=200')).json;
    return pass(g.scope === 'project' && (g.commits || []).length >= 2 && (g.branches || []).some((b) => b.name === 'main') && g.lanes >= 1,
      `scope=${g.scope} commits=${(g.commits || []).length} lanes=${g.lanes} ${g.error || ''}`);
  });
  await check('log-search: message, author, SHA and resource each find exactly their commits (project, Separate)', async () => {
    const R = 'projects/Example_B';
    asGw(`cd ${DATA}/${R} && mkdir -p ls-one && printf 'one\n' > ls-one/data.txt`);
    cgit(R, 'add ls-one');
    cgit(R, 'commit -qm "Lookup Alpha.x" --author="Search Person <sp@example.com>"');
    ls.a = cgit(R, 'rev-parse HEAD');
    asGw(`cd ${DATA}/${R} && mkdir -p ls-two && printf 'two\n' > ls-two/data.txt && printf 'one more\n' > ls-one/data.txt`);
    cgit(R, 'add ls-one ls-two');
    cgit(R, 'commit -qm "second lookup"');
    ls.b = cgit(R, 'rev-parse HEAD');
    const P = 'project=Example_B';
    const got = {
      message: await shasOf(`${P}&field=message&q=${q('lookup alpha.x')}`),
      author: await shasOf(`${P}&field=author&q=${q('SEARCH PERSON')}`),
      sha: await shasOf(`${P}&field=sha&q=${ls.b.slice(0, 9)}`),
      resource: await shasOf(`${P}&field=resource&q=ls-two`),
      both: await shasOf(`${P}&field=resource&q=ls-one`),
    };
    const bad = await api('GET', `/log-search?${P}&field=committer&q=x`);
    const want = { message: [ls.a], author: [ls.a], sha: [ls.b], resource: [ls.b], both: [ls.b, ls.a] };
    return pass(JSON.stringify(got) === JSON.stringify(want) && bad.status === 400, `got ${JSON.stringify(got)} want ${JSON.stringify(want)} bad field ${bad.status}`);
  });
  await check('log-search: resource on the gateway repository finds the commit of a config change', async () => {
    const { name, commit } = await configChange();
    // A file name: the commit message names the resource's folder, never its files.
    const file = `${name}/resource.json`;
    const got = await shasOf(`repo=config&field=resource&q=${q(file)}`);
    const inMessage = await shasOf(`repo=config&field=message&q=${q(file)}`);
    return pass(JSON.stringify(got) === JSON.stringify([commit.hash]) && inMessage.length === 0,
      `got ${JSON.stringify(got)} want [${commit.hash}]; as a message ${JSON.stringify(inMessage)}`);
  });
  await check('stashes: lists a stash made on disk', async () => {
    const R = 'projects/Example_B';
    asGw(`printf 'stashed\n' > ${DATA}/${R}/ls-one/data.txt`);
    cgit(R, 'stash push -q -m "route stash"');
    const sha = cgit(R, 'rev-parse stash@{0}');
    const r = (await api('GET', '/stashes?project=Example_B')).json.stashes || [];
    cgit(R, 'stash drop -q');
    const after = (await api('GET', '/stashes?project=Example_B')).json.stashes;
    return pass(r.length === 1 && r[0].sha === sha && r[0].ref === 'stash@{0}' && /route stash/.test(r[0].message) && after && after.length === 0,
      `listed ${JSON.stringify(r)} want ${sha}; after drop ${JSON.stringify(after)}`);
  });
  await check('create-branch-at, create-tag-at, delete-tag on a project (Separate): refs at the commit, refusals change nothing', async () =>
    refRoutes('projects/Example_B', { project: 'Example_B' }, 'sep'));
  await check('create-branch-at, create-tag-at, delete-tag on the gateway config repository', async () =>
    refRoutes('.', { repo: 'config' }, 'cfg'));
  await check('ref routes refuse a request with no session, one with no CSRF token, and one the Git policy forbids', async () => {
    const R = 'projects/Example_B';
    const sha = cgit(R, 'rev-parse HEAD');
    const routes = [['/create-branch-at', { project: 'Example_B', sha, name: 'perm-b' }], ['/create-tag-at', { project: 'Example_B', sha, name: 'perm-t' }],
      ['/delete-tag', { project: 'Example_B', name: 'perm-keep' }]];
    cgit(R, `tag perm-keep ${sha}`);
    const got = [];
    for (const [r, b] of routes) {
      const anon = spawnSync('curl', ['-s', '-o', '/dev/null', '-w', '%{http_code}', '-X', 'POST', '-H', 'Content-Type: application/json', '-d', JSON.stringify(b), `${GW}/data/git-config${r}`], { encoding: 'utf8' }).stdout;
      const nocsrf = await ctx.request.fetch(`${GW}/data/git-config${r}`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, data: JSON.stringify(b), failOnStatusCode: false });
      got.push([r, +anon, nocsrf.status()]);
    }
    const lock = await api('POST', '/policy', { ...OPEN_POLICY, branchSwitch: false });
    const pol = [];
    for (const [r, b] of routes) pol.push([r, (await api('POST', r, b)).status]);
    await api('POST', '/policy', OPEN_POLICY);
    const refs = { b: refAt(R, 'refs/heads/perm-b'), t: refAt(R, 'refs/tags/perm-t'), keep: refAt(R, 'refs/tags/perm-keep') };
    cgit(R, 'tag -d perm-keep');
    return pass(got.every(([, a, n]) => a >= 400 && n >= 400) && ok(lock) && pol.every(([, st]) => st === 403) && refs.b === '' && refs.t === '' && refs.keep === sha,
      `no session/no CSRF ${JSON.stringify(got)}; policy ${lock.status} → ${JSON.stringify(pol)}; refs ${JSON.stringify(refs)}`);
  });
  await projectRemote();
  await conflictsSeparate();
  await editsDuringPull();
  await meanwhileSeparate();
  await unreadableProjectFile();
  await check('history, commit-files and file-diff take ?project= (Separate)', async () => {
    const h = (await api('GET', '/history?project=Example_B&skip=0&limit=5')).json.commits || [];
    const f = (await api('GET', `/commit-files?project=Example_B&hash=${ls.b}`)).json;
    const d = (await api('GET', `/file-diff?project=Example_B&hash=${ls.b}&path=${q('ls-one/data.txt')}`)).json;
    const paths = (f.files || []).map((x) => x.path).sort();
    return pass(h[0] && h[0].hash === ls.b && h[1] && h[1].hash === ls.a && JSON.stringify(paths) === '["ls-one/data.txt","ls-two/data.txt"]'
      && f.commit && f.commit.sha === ls.b && /^second lookup/.test(f.commit.message) && (d.old || '').trim() === 'one' && (d.new || '').trim() === 'one more',
    `history=${h.slice(0, 2).map((c) => c.hash).join(',')} files=${paths.join(',')} commit=${JSON.stringify(f.commit)} diff=${JSON.stringify(d)}`);
  });
  await check('file-diff of a view.json lists the components changed and added, with each value (project, Separate)', async () => {
    const R = 'projects/Example_B';
    const was = JSON.parse(fileIn(`${R}/${VIEW}`)).root.children[0].props.text;
    const orig = editView(`${R}/${VIEW}`, 'view diff sep');
    cgit(R, `add ${VIEW}`);
    cgit(R, 'commit -qm "view diff"');
    const c = cgit(R, 'rev-parse HEAD');
    writeIn(`${R}/${VIEW}`, '{ "root": not json');
    cgit(R, `commit -qm "broken view" -- ${VIEW}`);
    const c2 = cgit(R, 'rev-parse HEAD');
    const d = (await api('GET', `/file-diff?project=Example_B&hash=${c}&path=${q(VIEW)}`)).json;
    const bad = (await api('GET', `/file-diff?project=Example_B&hash=${c2}&path=${q(VIEW)}`)).json;
    const txt = (await api('GET', `/file-diff?project=Example_B&hash=${ls.b}&path=${q('ls-one/data.txt')}`)).json;
    cgit(R, `reset -q --keep ${ls.b}`);
    const back = dexec(`base64 -w0 ${DATA}/${R}/${VIEW}`) === orig;
    const want = viewWant(was, 'view diff sep');
    return pass(JSON.stringify(d.components) === want && /view diff sep/.test(d.new) && !('components' in bad) && /not json/.test(bad.new)
      && !('components' in txt) && (txt.new || '').trim() === 'one more' && back,
    `components=${JSON.stringify(d.components)} want ${want}; broken has components=${'components' in bad}; text file has components=${'components' in txt}; restored=${back}`);
  });
  await check('commit-changes, revert-commit, cherry-pick on a project (Separate): listed by resource, each commit checked with git', async () =>
    commitRoutes('projects/Example_B', '', 'pc-sep', { project: 'Example_B' }, 'sep'));
  await check('commit-changes, revert-commit, cherry-pick on the gateway config repository', async () => {
    // As the page does while someone composes: otherwise the 15 s sweep commits what is left unticked.
    await api('POST', '/commit-hold', { repo: 'config' });
    return commitRoutes('.', '', 'config/pc-cfg', { repo: 'config' }, 'cfg');
  });
  await check('commit-hold keeps a dirty config file from the auto-commit past its 15 s sweep, and once the 45 s hold lapses the sweep commits it', async () => {
    const rel = `config/regtest-hold-${Date.now().toString(36)}.txt`;
    const gwMs = () => +dexec('date +%s%3N');
    const notProject = await api('POST', '/commit-hold', { project: 'Example_B' });
    // Held before the write, so neither a sweep nor an auto-commit already pending can take the file.
    const t0 = gwMs();
    const h = await api('POST', '/commit-hold', { repo: 'config' });
    // The hold the request set, as the gateway reports it: the normal 45 s.
    const startMs = (await api('GET', '/remote')).json.holdMs;
    asGw(`echo hold > ${DATA}/${rel}`);
    // Two sweeps and their 2 s quiet period, with the hold still on: 32 s of the 45 s by the gateway's clock.
    await until(async () => (await api('GET', '/remote')).json.holdMs <= 13000, 40000, 1000);
    const held = cgit('.', `status --porcelain -- ${rel}`) === `?? ${rel}` && cgit('.', `log --format=%H -- ${rel}`) === '';
    const at = await until(async () => +(cgit('.', `log -1 --diff-filter=A --format=%ct -- ${rel}`) || 0) * 1000, 60000, 1000);
    const by = at ? cgit('.', `log -1 --diff-filter=A --format=%an -- ${rel}`) : '';
    // %ct drops the milliseconds, so a commit at the hold's end can read up to 1 s before it.
    return pass(refused(notProject) && ok(h) && startMs > 40000 && startMs <= 45000 && held && at && at >= t0 + 44000 && at - t0 <= 70000 && by !== 'admin',
      `project hold ${notProject.status}; hold ${h.status} ${h.text.slice(0, 100)} ${startMs} ms; uncommitted after 32 s=${held}; committed ${at ? (at - t0) / 1000 + ' s after the hold' : 'never'} by ${by}`);
  });
  await check('commit routes refuse: a dirty tree, a merge commit, a conflict (undone, tree clean, HEAD kept), bad names and paths', async () => {
    const R = 'projects/Example_B';
    const B = { project: 'Example_B' };
    const head = () => cgit(R, 'rev-parse HEAD');
    const step = (text, msg) => { writeIn(`${R}/pcx/f.txt`, text + '\n'); cgit(R, 'add pcx'); cgit(R, `commit -qm "${msg}"`); return head(); };
    asGw(`mkdir -p ${DATA}/${R}/pcx`);
    const br = cgit(R, 'rev-parse --abbrev-ref HEAD');
    const base = step('zero', 'pcx base');
    const X = step('one', 'pcx one');
    const Y = step('two', 'pcx two');
    // A side commit from base changing the same line, for a conflicting cherry-pick.
    cgit(R, `checkout -q -b pcx-side ${base}`);
    const S = step('three', 'pcx three');
    cgit(R, `checkout -q ${br}`);
    // As it was before the attempts: Ignition's own rewrite of project.json after an import shows in raw status.
    const st0 = cgit(R, 'status --porcelain');
    const clean = () => cgit(R, 'status --porcelain') === st0 && dexec(`ls ${DATA}/${R}/.git/REVERT_HEAD ${DATA}/${R}/.git/CHERRY_PICK_HEAD ${DATA}/${R}/.git/MERGE_MSG 2>/dev/null || true`) === '';
    const r = {};
    r.revertConflict = await api('POST', '/revert-commit', { ...B, sha: X });
    const afterRevert = { head: head() === Y, clean: clean(), f: fileIn(`${R}/pcx/f.txt`).trim() };
    r.pickConflict = await api('POST', '/cherry-pick', { ...B, sha: S });
    const afterPick = { head: head() === Y, clean: clean(), f: fileIn(`${R}/pcx/f.txt`).trim() };
    const M = cgit(R, `commit-tree ${Y}^{tree} -p ${Y} -p ${S} -m pcx-merge`);
    r.revertMerge = await api('POST', '/revert-commit', { ...B, sha: M });
    r.pickMerge = await api('POST', '/cherry-pick', { ...B, sha: M });
    r.pickOnBranch = await api('POST', '/cherry-pick', { ...B, sha: X });
    writeIn(`${R}/pcx/dirty.txt`, 'dirty\n');
    r.revertDirty = await api('POST', '/revert-commit', { ...B, sha: Y });
    r.pickDirty = await api('POST', '/cherry-pick', { ...B, sha: S });
    asGw(`rm -f ${DATA}/${R}/pcx/dirty.txt`);
    const bad = {
      badProject: await api('POST', '/commit-changes', { project: '../Example_B', paths: ['pcx/f.txt'], message: 'm' }),
      badProjectRevert: await api('POST', '/revert-commit', { project: 'Ex ample', sha: Y }),
      unknownSha: await api('POST', '/revert-commit', { ...B, sha: '0'.repeat(40) }),
      shortSha: await api('POST', '/cherry-pick', { ...B, sha: S.slice(0, 10) }),
      nothing: await api('POST', '/commit-changes', { ...B, paths: [], message: 'm' }),
      unchanged: await api('POST', '/commit-changes', { ...B, paths: ['pcx/f.txt'], message: 'm' }),
      dotdot: await api('POST', '/commit-changes', { ...B, paths: ['pcx/../../Example_A/project.json'], message: 'm' }),
      noMessage: await api('POST', '/commit-changes', { ...B, paths: ['pcx/f.txt'], message: ' ' }),
    };
    const kept = head() === Y && clean();
    cgit(R, 'branch -D pcx-side');
    const conflict = (x) => x.status === 409 && /undone|aborted/.test(x.json.error || '') && /nothing was changed/i.test(x.json.error || '');
    const want409 = ['revertMerge', 'pickMerge', 'pickOnBranch', 'revertDirty', 'pickDirty'];
    const wrong = want409.filter((k) => r[k].status !== 409).map((k) => `${k} ${r[k].status}`)
      .concat(Object.entries(bad).filter(([, x]) => x.status !== 400).map(([k, x]) => `${k} ${x.status}`));
    return pass(conflict(r.revertConflict) && conflict(r.pickConflict) && afterRevert.head && afterRevert.clean && afterRevert.f === 'two'
      && afterPick.head && afterPick.clean && afterPick.f === 'two' && /merge commit/.test(r.revertMerge.json.error) && /merge commit/.test(r.pickMerge.json.error)
      && r.pickOnBranch.json.error === `Commit ${X.slice(0, 7)} is already on ${br}.` && /uncommitted/.test(r.revertDirty.json.error) && /uncommitted/.test(r.pickDirty.json.error) && !wrong.length && kept,
    `conflicts: revert ${r.revertConflict.status} "${r.revertConflict.json.error}" ${JSON.stringify(afterRevert)}; pick ${r.pickConflict.status} "${r.pickConflict.json.error}" ${JSON.stringify(afterPick)}; merge "${r.revertMerge.json.error}"; wrong status: ${wrong.join(', ') || 'none'}; HEAD kept and clean=${kept}`);
  });
  await check('commit routes refuse with no session, no CSRF token, and with Commits off in the Git policy', async () => {
    const R = 'projects/Example_B';
    const head = cgit(R, 'rev-parse HEAD');
    writeIn(`${R}/pcx/perm.txt`, 'perm\n');
    const routes = [['/commit-changes', { project: 'Example_B', paths: ['pcx/perm.txt'], message: 'perm' }],
      ['/revert-commit', { project: 'Example_B', sha: head }], ['/cherry-pick', { project: 'Example_B', sha: cgit(R, 'rev-parse HEAD~3') }]];
    const got = [];
    for (const [r, b] of routes) {
      const anon = spawnSync('curl', ['-s', '-o', '/dev/null', '-w', '%{http_code}', '-X', 'POST', '-H', 'Content-Type: application/json', '-d', JSON.stringify(b), `${GW}/data/git-config${r}`], { encoding: 'utf8' }).stdout;
      const nocsrf = await ctx.request.fetch(`${GW}/data/git-config${r}`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, data: JSON.stringify(b), failOnStatusCode: false });
      got.push([r, +anon, nocsrf.status()]);
    }
    const lock = await api('POST', '/policy', { ...OPEN_POLICY, designerCommit: false });
    const said = ((await api('GET', '/status')).json.policy || {}).refused || {};
    const pol = [];
    for (const [r, b] of routes) { const x = await api('POST', r, b); pol.push([r, x.status, x.json.error]); }
    await api('POST', '/policy', OPEN_POLICY);
    const kept = cgit(R, 'rev-parse HEAD') === head && cgit(R, 'status --porcelain -- pcx/perm.txt') === '?? pcx/perm.txt';
    asGw(`rm -f ${DATA}/${R}/pcx/perm.txt`);
    return pass(got.every(([, a, n]) => a >= 400 && n >= 400) && ok(lock) && pol.every(([, st, e]) => st === 403 && /^Commits are off/.test(e))
      && /^Commits are off/.test(said.DESIGNER_COMMIT || '') && kept,
    `no session/no CSRF ${JSON.stringify(got)}; policy ${lock.status} → ${JSON.stringify(pol)}; status says "${said.DESIGNER_COMMIT}"; HEAD and file kept=${kept}`);
  });
  await check('reset-preview and reset on a project (Separate): soft, mixed and hard each move the branch and are undone; hard keeps the uncommitted edit in a backup', async () =>
    resetRoutes('projects/Example_B', '', 'rs-sep', { project: 'Example_B' }, 'sep'));
  await check('reset hard on the gateway config repository, and undone', async () =>
    resetRoutes('.', '', 'config/rs-cfg', { repo: 'config' }, 'cfg', { dirty: false, modes: ['hard'] }));
  await check('a hard reset prunes backups older than 7 days and keeps newer ones', async () => {
    const R = 'projects/Example_B';
    const now = +dexec('date +%s');
    const stamp = (sec) => new Date(sec * 1000).toISOString().replace(/[-:]/g, '').replace(/\.\d+Z$/, 'Z');
    const old = `refs/gitcfg/backup/${stamp(now - 8 * 86400)}-reset`;
    const recent = `refs/gitcfg/backup/${stamp(now - 6 * 86400)}-discard`;
    cgit(R, `update-ref ${old} HEAD`);
    cgit(R, `update-ref ${recent} HEAD`);
    const base = cgit(R, 'rev-parse HEAD');
    emptyCommit(R, 'prune me');
    const r = await api('POST', '/reset', { project: 'Example_B', sha: base, mode: 'hard' });
    const refs = backups(R);
    cgit(R, `update-ref -d ${recent}`);
    return pass(ok(r) && cgit(R, 'rev-parse HEAD') === base && !refs.includes(old) && refs.includes(recent) && refs.includes(r.json.backup),
      `${r.status} ${r.text.slice(0, 160)}; backups ${refs.join(' ')}; old ${old} recent ${recent}`);
  });
  await check('discard puts the ticked resources back as committed, keeping them in a backup; undo restores them', async () => {
    const R = 'projects/Example_B';
    const B = { project: 'Example_B' };
    const ex = (x) => dexec(`test -e ${DATA}/${R}/${x} && echo y || echo n`) === 'y';
    asGw(`mkdir -p ${DATA}/${R}/dd`);
    writeIn(`${R}/dd/a.txt`, 'a\n');
    writeIn(`${R}/dd/b.txt`, 'b\n');
    cgit(R, 'add dd');
    cgit(R, 'commit -q -m "discard base" --only dd');
    const head0 = cgit(R, 'rev-parse HEAD');
    writeIn(`${R}/dd/a.txt`, 'changed\n');
    asGw(`rm ${DATA}/${R}/dd/b.txt && mkdir -p ${DATA}/${R}/dd/resX`);
    writeIn(`${R}/dd/resX/resource.json`, '{"scope":"A","version":1,"restricted":false,"overridable":true,"files":["code.py"],"attributes":{}}\n');
    writeIn(`${R}/dd/resX/code.py`, 'x = 2\n');
    writeIn(`${R}/dd/c.txt`, 'keep\n');
    const listed = ((await api('GET', '/uncommitted?project=Example_B')).json.changes || []).filter((x) => x.path.startsWith('dd/'))
      .map((x) => `${x.path}:${x.kind}`).sort().join(',');
    const before = backups(R);
    const r = await api('POST', '/discard', { ...B, paths: ['dd/a.txt', 'dd/b.txt', 'dd/resX'] });
    const b = backups(R).filter((x) => !before.includes(x))[0];
    const after = { head: cgit(R, 'rev-parse HEAD') === head0, a: fileIn(`${R}/dd/a.txt`).trim(), b: ex('dd/b.txt'), resX: ex('dd/resX'), c: ex('dd/c.txt'),
      st: cgit(R, 'status --porcelain -- dd') };
    const kept = b ? { a: cgit(R, `show ${b}:dd/a.txt`), b: cgit(R, `ls-tree ${b} dd/b.txt`), code: cgit(R, `show ${b}:dd/resX/code.py`), parent: cgit(R, `rev-parse ${b}~1`) === head0 } : {};
    const s = (await api('GET', '/undo-state?project=Example_B')).json;
    const u = await api('POST', '/undo', { ...B, id: s.id });
    const undone = { a: fileIn(`${R}/dd/a.txt`).trim(), b: ex('dd/b.txt'), code: fileIn(`${R}/dd/resX/code.py`).trim(), c: ex('dd/c.txt') };
    const again = await api('POST', '/undo', B);
    asGw(`rm -rf ${DATA}/${R}/dd/resX ${DATA}/${R}/dd/c.txt`);
    cgit(R, 'checkout -q -- dd');
    return pass(listed === 'dd/a.txt:modified,dd/b.txt:deleted,dd/c.txt:added,dd/resX:added' && ok(r) && r.json.backup === b
      && after.head && after.a === 'a' && after.b && !after.resX && after.c && after.st === '?? dd/c.txt'
      && kept.a === 'changed' && kept.b === '' && kept.code === 'x = 2' && kept.parent
      && s.available && s.kind === 'discard' && /Puts back the 4 discarded/.test(s.will || '') && ok(u)
      && undone.a === 'changed' && !undone.b && undone.code === 'x = 2' && undone.c && again.status === 409 && /Nothing to undo/.test(again.json.error || ''),
    `listed ${listed}; discard ${r.status} ${r.text.slice(0, 120)}; after ${JSON.stringify(after)}; backup ${b} ${JSON.stringify(kept)}; state ${JSON.stringify(s)}; undo ${u.status} ${JSON.stringify(undone)}; again ${again.status} ${again.json.error}`);
  });
  await check('undo takes back a commit, an amend, a revert, a cherry-pick, a branch and a tag made on the page, one level each', async () => {
    const R = 'projects/Example_B';
    const B = { project: 'Example_B' };
    const head = () => cgit(R, 'rev-parse HEAD');
    const st = (p) => cgit(R, `status --porcelain -uall -- ${p}`);
    const ex = (x) => dexec(`test -e ${DATA}/${R}/${x} && echo y || echo n`) === 'y';
    const state = async () => (await api('GET', '/undo-state?project=Example_B')).json;
    asGw(`mkdir -p ${DATA}/${R}/ud`);
    const out = {};
    const h0 = head();
    writeIn(`${R}/ud/c1.txt`, 'c1\n');
    await api('POST', '/commit-changes', { ...B, paths: ['ud/c1.txt'], message: 'undo c1' });
    let s = await state();
    let u = await api('POST', '/undo', { ...B, id: s.id });
    const why = { s, u: `${u.status} ${u.text.slice(0, 120)}`, head: head() === h0, st: st('ud') };
    out.commit = s.kind === 'commit' && s.available && /become uncommitted/.test(s.will) && ok(u) && head() === h0 && st('ud') === '?? ud/c1.txt'
      && (await api('POST', '/undo', B)).status === 409;
    await api('POST', '/commit-changes', { ...B, paths: ['ud/c1.txt'], message: 'undo c1' });
    const h1 = head();
    writeIn(`${R}/ud/c2.txt`, 'c2\n');
    await api('POST', '/commit-changes', { ...B, paths: ['ud/c2.txt'], message: 'undo amended', amend: true });
    const amended = head() !== h1 && cgit(R, `rev-parse ${head()}~1`) === h0;
    s = await state();
    u = await api('POST', '/undo', { ...B, id: s.id });
    out.amend = amended && s.kind === 'amend' && ok(u) && head() === h1 && st('ud') === '?? ud/c2.txt';
    asGw(`rm -f ${DATA}/${R}/ud/c2.txt`);
    await api('POST', '/revert-commit', { ...B, sha: h1 });
    const reverted = head() !== h1 && !ex('ud/c1.txt');
    s = await state();
    u = await api('POST', '/undo', { ...B, id: s.id });
    out.revert = reverted && s.kind === 'revert' && ok(u) && head() === h1 && ex('ud/c1.txt') && st('ud') === '';
    writeIn(`${R}/ud/p.txt`, 'p\n');
    cgit(R, 'add ud/p.txt');
    cgit(R, 'commit -q -m "undo side" --only ud/p.txt');
    const side = head();
    cgit(R, `branch ud-side ${side}`);
    cgit(R, `reset -q --keep ${h1}`);
    await api('POST', '/cherry-pick', { ...B, sha: side });
    const picked = head() !== h1 && ex('ud/p.txt');
    s = await state();
    u = await api('POST', '/undo', { ...B, id: s.id });
    out.pick = picked && s.kind === 'cherry-pick' && ok(u) && head() === h1 && !ex('ud/p.txt') && st('ud') === '';
    await api('POST', '/create-branch-at', { ...B, sha: h0, name: 'ud-b' });
    const madeB = refAt(R, 'refs/heads/ud-b') === h0;
    s = await state();
    u = await api('POST', '/undo', { ...B, id: s.id });
    out.branch = madeB && s.kind === 'branch' && /Deletes branch ud-b/.test(s.will) && ok(u) && refAt(R, 'refs/heads/ud-b') === '' && head() === h1;
    await api('POST', '/create-tag-at', { ...B, sha: h0, name: 'ud-t', message: 'undo tag' });
    const madeT = refAt(R, 'refs/tags/ud-t') === h0;
    s = await state();
    u = await api('POST', '/undo', { ...B, id: s.id });
    out.tag = madeT && s.kind === 'tag' && ok(u) && refAt(R, 'refs/tags/ud-t') === '' && head() === h1;
    cgit(R, 'branch -D ud-side');
    return pass(Object.values(out).every(Boolean), `${JSON.stringify(out)} commit: ${JSON.stringify(why)}`);
  });
  await check('reset, discard and undo refuse with no session, no CSRF token, and with Reset and undo off in the Git policy', async () => {
    const R = 'projects/Example_B';
    const head = cgit(R, 'rev-parse HEAD');
    emptyCommit(R, 'policy undo');
    const top = cgit(R, 'rev-parse HEAD');
    await api('POST', '/create-tag-at', { project: 'Example_B', sha: top, name: 'rp-undo' });
    asGw(`mkdir -p ${DATA}/${R}/pcx`);
    writeIn(`${R}/pcx/rp.txt`, 'rp\n');
    const routes = [['/reset', { project: 'Example_B', sha: head, mode: 'hard' }], ['/discard', { project: 'Example_B', paths: ['pcx/rp.txt'] }],
      ['/undo', { project: 'Example_B' }]];
    const got = [];
    for (const [r, b] of routes) {
      const anon = spawnSync('curl', ['-s', '-o', '/dev/null', '-w', '%{http_code}', '-X', 'POST', '-H', 'Content-Type: application/json', '-d', JSON.stringify(b), `${GW}/data/git-config${r}`], { encoding: 'utf8' }).stdout;
      const nocsrf = await ctx.request.fetch(`${GW}/data/git-config${r}`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, data: JSON.stringify(b), failOnStatusCode: false });
      got.push([r, +anon, nocsrf.status()]);
    }
    const lock = await api('POST', '/policy', { ...OPEN_POLICY, resetUndo: false });
    const said = ((await api('GET', '/status')).json.policy || {}).refused || {};
    const pol = [];
    for (const [r, b] of routes) { const x = await api('POST', r, b); pol.push([r, x.status, x.json.error]); }
    await api('POST', '/policy', OPEN_POLICY);
    const kept = cgit(R, 'rev-parse HEAD') === top && cgit(R, 'status --porcelain -- pcx/rp.txt') === '?? pcx/rp.txt' && refAt(R, 'refs/tags/rp-undo') === top;
    asGw(`rm -f ${DATA}/${R}/pcx/rp.txt`);
    cgit(R, 'tag -d rp-undo');
    return pass(got.every(([, a, n]) => a >= 400 && n >= 400) && ok(lock) && pol.every(([, st, e]) => st === 403 && /^Reset, discard and undo are off/.test(e))
      && /^Reset, discard and undo are off/.test(said.RESET_UNDO || '') && kept,
    `no session/no CSRF ${JSON.stringify(got)}; policy ${lock.status} → ${JSON.stringify(pol)}; status says "${said.RESET_UNDO}"; HEAD, file and tag kept=${kept}`);
  });
  await check('stash and pop on a project (Separate): stash takes the edit and the new resource onto refs/stash, puts the files back and the gateway drops the resource; pop puts both back, the gateway loads it, the entry is dropped', async () => {
    const R = 'projects/Example_B';
    const B = { project: 'Example_B' };
    const res = 'ignition/script-python/stashmod';
    const ex = (x) => dexec(`test -e ${DATA}/${R}/${x} && echo y || echo n`) === 'y';
    const st = () => cgit(R, `status --porcelain -uall -- ${CODE} ${res}`);
    const head0 = cgit(R, 'rev-parse HEAD');
    const codeWas = fileIn(`${R}/${CODE}`);
    asGw(`mkdir -p ${DATA}/${R}/${res}`);
    writeIn(`${R}/${res}/resource.json`, RES_JSON);
    writeIn(`${R}/${res}/code.py`, 'x = 1\n');
    asGw(`echo '# stash edit' >> ${DATA}/${R}/${CODE}`);
    await scanProjects();
    const loaded0 = await until(() => gwHas('Example_B', `${res}/code.py`), 30000);
    const s = await api('POST', '/stash', { ...B, message: 'reg stash sep' });
    const after = { head: cgit(R, 'rev-parse HEAD') === head0, st: st(), code: fileIn(`${R}/${CODE}`) === codeWas, res: ex(res),
      list: cgit(R, 'stash list'), sha: refAt(R, 'refs/stash') === s.json.sha,
      files: cgit(R, 'stash show --include-untracked --name-only stash@{0}').split('\n').sort().join(',') };
    const unloaded = await until(async () => !(await gwHas('Example_B', `${res}/code.py`)), 30000);
    const listed = ((await api('GET', '/stashes?project=Example_B')).json.stashes || [])[0] || {};
    const p = await api('POST', '/stash-pop', { ...B, sha: s.json.sha });
    const back = { st: st(), code: /# stash edit/.test(fileIn(`${R}/${CODE}`)), res: fileIn(`${R}/${res}/code.py`).trim(), stash: refAt(R, 'refs/stash'),
      head: cgit(R, 'rev-parse HEAD') === head0 };
    const reloaded = await until(() => gwHas('Example_B', `${res}/code.py`), 30000);
    asGw(`rm -rf ${DATA}/${R}/${res}`);
    cgit(R, `checkout -q -- ${CODE}`);
    await scanProjects();
    return pass(loaded0 && ok(s) && after.head && after.st === '' && after.code && !after.res && /^stash@\{0\}: On main: reg stash sep$/.test(after.list) && after.sha
      && after.files === [CODE, `${res}/code.py`, `${res}/resource.json`].sort().join(',') && unloaded
      && listed.sha === s.json.sha && listed.inScope === true && listed.files === 3
      && ok(p) && back.st === ` M ${CODE}\n?? ${res}/code.py\n?? ${res}/resource.json`.trim() && back.code && back.res === 'x = 1' && back.stash === '' && back.head && reloaded,
    `loaded ${!!loaded0}; stash ${s.status} ${s.text.slice(0, 160)}; after ${JSON.stringify(after)}; unloaded ${!!unloaded}; listed ${JSON.stringify(listed)}; pop ${p.status} ${p.text.slice(0, 160)}; back ${JSON.stringify(back)}; reloaded ${!!reloaded}`);
  });
  await check('stash pop that conflicts is refused (409) with nothing changed and the stash kept; apply keeps the entry; drop removes it', async () => {
    const R = 'projects/Example_B';
    const B = { project: 'Example_B' };
    const f = 'stc/f.txt';
    const g = 'stc/g.txt';
    asGw(`mkdir -p ${DATA}/${R}/stc`);
    writeIn(`${R}/${f}`, 'base\n');
    writeIn(`${R}/${g}`, 'base\n');
    cgit(R, 'add stc');
    cgit(R, 'commit -q -m "stash conflict base" --only stc');
    writeIn(`${R}/${f}`, 'mine\n');
    const s1 = await api('POST', '/stash', { ...B, message: 'conflicting' });
    writeIn(`${R}/${f}`, 'theirs\n');
    cgit(R, `commit -q -m "stash conflict theirs" --only ${f}`);
    const head1 = cgit(R, 'rev-parse HEAD');
    const p = await api('POST', '/stash-pop', { ...B, sha: s1.json.sha });
    const kept = { f: fileIn(`${R}/${f}`).trim(), st: cgit(R, 'status --porcelain -- stc'), stash: refAt(R, 'refs/stash') === s1.json.sha,
      head: cgit(R, 'rev-parse HEAD') === head1, merge: dexec(`ls ${DATA}/${R}/.git | grep -c MERGE || true`) };
    const d = await api('POST', '/stash-drop', { ...B, sha: s1.json.sha });
    const dropped = refAt(R, 'refs/stash') === '' && fileIn(`${R}/${f}`).trim() === 'theirs';
    writeIn(`${R}/${g}`, 'applied\n');
    const s2 = await api('POST', '/stash', { ...B, message: 'to apply' });
    const clean = fileIn(`${R}/${g}`).trim() === 'base';
    const a = await api('POST', '/stash-apply', { ...B, sha: s2.json.sha });
    const applied = fileIn(`${R}/${g}`).trim() === 'applied' && refAt(R, 'refs/stash') === s2.json.sha;
    cgit(R, `checkout -q -- ${g}`);
    const d2 = await api('POST', '/stash-drop', { ...B, sha: s2.json.sha });
    const gone = await api('POST', '/stash-drop', { ...B, sha: s2.json.sha });
    return pass(ok(s1) && p.status === 409 && /conflicts with main at stc\/f\.txt/.test(p.json.error || '') && /the stash is kept/.test(p.json.error || '')
      && kept.f === 'theirs' && kept.st === '' && kept.stash && kept.head && kept.merge === '0'
      && ok(d) && dropped && ok(s2) && clean && ok(a) && applied && ok(d2) && refAt(R, 'refs/stash') === '' && gone.status === 409,
    `stash ${s1.status}; pop ${p.status} "${p.json.error}"; kept ${JSON.stringify(kept)}; drop ${d.status} dropped=${dropped}; stash2 ${s2.status} clean=${clean}; apply ${a.status} ${a.text.slice(0, 120)} applied=${applied}; drop2 ${d2.status}; again ${gone.status} ${gone.json.error}`);
  });
  await check('stash pop onto an uncommitted edit of the same file is refused (409) with the edit and the stash kept', async () => {
    const R = 'projects/Example_B';
    const B = { project: 'Example_B' };
    const g = 'stc/g.txt';
    writeIn(`${R}/${g}`, 'stashed\n');
    const s = await api('POST', '/stash', { ...B, message: 'over local' });
    writeIn(`${R}/${g}`, 'local\n');
    const p = await api('POST', '/stash-pop', { ...B, sha: s.json.sha });
    const local = fileIn(`${R}/${g}`).trim();
    const kept = refAt(R, 'refs/stash') === s.json.sha;
    cgit(R, `checkout -q -- ${g}`);
    const d = await api('POST', '/stash-drop', { ...B, sha: s.json.sha });
    return pass(ok(s) && p.status === 409 && /would overwrite 1 uncommitted change/.test(p.json.error || '') && local === 'local' && kept && ok(d),
      `stash ${s.status}; pop ${p.status} "${p.json.error}"; file "${local}" stash kept=${kept}; drop ${d.status}`);
  });
  await check('undo takes back a stash (the changes come back, the entry goes) and a pop (the changes go, the entry comes back)', async () => {
    const R = 'projects/Example_B';
    const B = { project: 'Example_B' };
    const f = 'stu/f.txt';
    asGw(`mkdir -p ${DATA}/${R}/stu`);
    writeIn(`${R}/${f}`, 'base\n');
    cgit(R, 'add stu');
    cgit(R, 'commit -q -m "stash undo base" --only stu');
    writeIn(`${R}/${f}`, 'work\n');
    const s = await api('POST', '/stash', { ...B, message: 'undo me' });
    const st1 = (await api('GET', '/undo-state?project=Example_B')).json;
    const u1 = await api('POST', '/undo', { ...B, id: st1.id });
    const one = { f: fileIn(`${R}/${f}`).trim(), stash: refAt(R, 'refs/stash') };
    const s2 = await api('POST', '/stash', { ...B, message: 'pop me' });
    const p = await api('POST', '/stash-pop', { ...B, sha: s2.json.sha });
    const popped = fileIn(`${R}/${f}`).trim() === 'work' && refAt(R, 'refs/stash') === '';
    const st2 = (await api('GET', '/undo-state?project=Example_B')).json;
    const u2 = await api('POST', '/undo', { ...B, id: st2.id });
    const two = { f: fileIn(`${R}/${f}`).trim(), stash: refAt(R, 'refs/stash') === s2.json.sha, msg: cgit(R, 'stash list') };
    await api('POST', '/stash-drop', { ...B, sha: s2.json.sha });
    return pass(ok(s) && st1.available && st1.kind === 'stash' && /Puts the 1 stashed/.test(st1.will || '') && ok(u1) && one.f === 'work' && one.stash === ''
      && ok(s2) && ok(p) && popped && st2.available && st2.kind === 'pop' && /puts the stash back/.test(st2.will || '') && ok(u2)
      && two.f === 'base' && two.stash && /On main: pop me/.test(two.msg),
    `stash ${s.status}; state ${JSON.stringify(st1)}; undo ${u1.status} ${JSON.stringify(one)}; pop ${p.status} popped=${popped}; state ${JSON.stringify(st2)}; undo ${u2.status} ${JSON.stringify(two)}`);
  });
  await check('stash routes refuse no session, no CSRF token; Stash, Apply and Pop with Commits off, Drop with Reset and undo off', async () => {
    const R = 'projects/Example_B';
    const B = { project: 'Example_B' };
    asGw(`mkdir -p ${DATA}/${R}/stp`);
    writeIn(`${R}/stp/a.txt`, 'a\n');
    const s = await api('POST', '/stash', { ...B, message: 'policy' });
    // The stash put stp/ back as committed: gone, as it never was.
    asGw(`mkdir -p ${DATA}/${R}/stp`);
    writeIn(`${R}/stp/b.txt`, 'b\n');
    const routes = [['/stash', B], ['/stash-apply', { ...B, sha: s.json.sha }], ['/stash-pop', { ...B, sha: s.json.sha }], ['/stash-drop', { ...B, sha: s.json.sha }]];
    const got = [];
    for (const [r, b] of routes) {
      const anon = spawnSync('curl', ['-s', '-o', '/dev/null', '-w', '%{http_code}', '-X', 'POST', '-H', 'Content-Type: application/json', '-d', JSON.stringify(b), `${GW}/data/git-config${r}`], { encoding: 'utf8' }).stdout;
      const nocsrf = await ctx.request.fetch(`${GW}/data/git-config${r}`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, data: JSON.stringify(b), failOnStatusCode: false });
      got.push([r, +anon, nocsrf.status()]);
    }
    const pol = [];
    await api('POST', '/policy', { ...OPEN_POLICY, designerCommit: false });
    for (const [r, b] of routes.slice(0, 3)) { const x = await api('POST', r, b); pol.push([r, x.status, x.json.error]); }
    const dropOn = await api('POST', '/stash-drop', routes[3][1]);
    const dropKept = refAt(R, 'refs/stash') === '';
    // The drop just went through with Commits off; a new stash for the Reset and undo check.
    await api('POST', '/policy', OPEN_POLICY);
    const s2 = await api('POST', '/stash', { ...B, message: 'policy 2' });
    await api('POST', '/policy', { ...OPEN_POLICY, resetUndo: false });
    const d = await api('POST', '/stash-drop', { ...B, sha: s2.json.sha });
    await api('POST', '/policy', OPEN_POLICY);
    const kept = refAt(R, 'refs/stash') === s2.json.sha && cgit(R, 'stash list').split('\n').length === 1 && !/b\.txt/.test(cgit(R, 'status --porcelain -- stp'));
    await api('POST', '/stash-drop', { ...B, sha: s2.json.sha });
    asGw(`rm -rf ${DATA}/${R}/stp`);
    return pass(ok(s) && got.every(([, a, n]) => a >= 400 && n >= 400) && pol.every(([, st, e]) => st === 403 && /^Commits are off/.test(e))
      && ok(dropOn) && dropKept && ok(s2) && d.status === 403 && /^Reset, discard and undo are off/.test(d.json.error || '') && kept,
    `no session/no CSRF ${JSON.stringify(got)}; commits off ${JSON.stringify(pol)}; drop with commits off ${dropOn.status}; reset off drop ${d.status} ${d.json.error}; kept=${kept}`);
  });
  await check('Sync — pull brings a remote commit in', async () => {
    const d = await api('POST', '/delivery', { project: 'Example_A', delivery: 'sync-pull', branch: 'main', intervalSeconds: 3600 });
    remoteCommit('dev', 'example-a', `printf "def hello():\\n\\treturn 'v2'\\n" > ${CODE} && git commit -qam "v2"`);
    const s = await api('POST', '/sync-now', { project: 'Example_A' });
    return pass(ok(d) && ok(s) && fileIn(`projects/Example_A/${CODE}`).includes("'v2'"), `delivery ${d.status} ${d.text.slice(0, 120)} sync ${s.text.slice(0, 200)}`);
  });
  await check('a delivery cannot authenticate as another user', async () => {
    const r = await api('POST', '/delivery', { project: 'Example_A', delivery: 'sync-pull', branch: 'main', intervalSeconds: 3600, ignitionUser: 'someone-else' });
    return pass(r.status === 403 && /someone-else/.test(r.text), `${r.status} ${r.text.slice(0, 150)}`);
  });
  await check('switch branch refused against the followed branch', async () => {
    remoteCommit('dev', 'example-a', `git checkout -qb feature-1 && printf "def hello():\\n\\treturn 'feature'\\n" > ${CODE} && git commit -qam feature`, 'git push -q origin feature-1');
    const s = await api('POST', '/sync-now', { project: 'Example_A' });
    const r = await api('POST', '/branch-checkout', { project: 'Example_A', branch: 'origin/feature-1' });
    return pass(r.json.ok === false && r.json.refused === 'followed', `sync: ${s.json.result}; switch: ${r.text.slice(0, 200)}`);
  });
  await check('switch branch refused while dirty', async () => {
    await api('POST', '/delivery', { project: 'Example_A', delivery: 'off' });
    dexec(`echo '# local edit' >> ${DATA}/projects/Example_A/${CODE}`);
    const r = await api('POST', '/branch-checkout', { project: 'Example_A', branch: 'origin/feature-1' });
    cgit('projects/Example_A', `checkout -q -- ${CODE}`);
    return pass(r.json.ok === false && r.json.refused === 'dirty' && (r.json.files || []).some((f) => f.includes('code.py')), r.text.slice(0, 250));
  });
  await check('switch branch succeeds and the content changes', async () => {
    const r = await api('POST', '/branch-checkout', { project: 'Example_A', branch: 'origin/feature-1' });
    const p = await project('Example_A');
    return pass(r.json.ok && p.branch === 'feature-1' && fileIn(`projects/Example_A/${CODE}`).includes("'feature'"), r.text.slice(0, 200));
  });
  await check('pull of a deleted remote branch says so', async () => {
    await api('POST', '/delivery', { project: 'Example_A', delivery: 'sync-pull', branch: 'feature-1', intervalSeconds: 3600 });
    srv(`git -C ${D}/dev/example-a.git branch -D feature-1 >/dev/null`);
    const s = await api('POST', '/sync-now', { project: 'Example_A' });
    await api('POST', '/delivery', { project: 'Example_A', delivery: 'off' });
    const b = await api('POST', '/branch-checkout', { project: 'Example_A', branch: 'main' });
    return pass(/deleted there/.test(s.json.result || '') && b.json.ok, `sync: ${s.text.slice(0, 250)}; back to main: ${b.text.slice(0, 100)}`);
  });
  await check('Sync now while a sync of the project is running waits for it, then runs its own (Separate)', async () => {
    remoteCommit('dev', 'example-a', `printf "def hello():\\n\\treturn 'held'\\n" > ${CODE} && git commit -qam "held sync"`);
    const d = await api('POST', '/delivery', { project: 'Example_A', delivery: 'sync-pull', branch: 'main', intervalSeconds: 3600 });
    const h = await heldSyncNow('example-a', '/sync-now', { project: 'Example_A' }, "Sync now for project 'Example_A' waits");
    await api('POST', '/delivery', { project: 'Example_A', delivery: 'off' });
    return pass(ok(d) && h.good && h.waited >= 1 && h.fetches >= 2 && fileIn(`projects/Example_A/${CODE}`).includes("'held'"),
      `held=${h.held} results=${JSON.stringify(h.results)} waited=${h.waited} fetches=${h.fetches} ${h.before}`);
  });
  await check('amend is refused once HEAD is on the remote (Separate project, synced from it)', async () => {
    const R = 'projects/Example_A';
    const head = cgit(R, 'rev-parse HEAD');
    const onRemote = cgit(R, 'branch -r --contains HEAD');
    writeIn(`${R}/pc-amend.txt`, 'a\n');
    const u = (await api('GET', '/uncommitted?project=Example_A')).json;
    const r = await api('POST', '/commit-changes', { project: 'Example_A', paths: ['pc-amend.txt'], message: 'amend pushed', amend: true });
    const kept = cgit(R, 'rev-parse HEAD') === head && cgit(R, 'status --porcelain -- pc-amend.txt') === '?? pc-amend.txt';
    asGw(`rm -f ${DATA}/${R}/pc-amend.txt`);
    return pass(/origin\/main/.test(onRemote) && u.head && u.head.sha === head && u.head.pushed === 'origin/main'
      && r.status === 409 && /already on origin\/main/.test(r.json.error) && kept,
    `on remote: ${onRemote}; head ${JSON.stringify(u.head)}; amend ${r.status} ${r.json.error}; HEAD and file kept=${kept}`);
  });
  await check('reset refuses to move a branch below its upstream, with the reason; back to the upstream itself it goes', async () => {
    const R = 'projects/Example_A';
    const head0 = cgit(R, 'rev-parse HEAD');
    const onRemote = cgit(R, 'branch -r --contains HEAD');
    const below = cgit(R, 'rev-parse HEAD~1');
    const p = (await api('GET', `/reset-preview?project=Example_A&sha=${below}&mode=mixed`)).json;
    const r = await api('POST', '/reset', { project: 'Example_A', sha: below, mode: 'mixed' });
    const r2 = await api('POST', '/reset', { project: 'Example_A', sha: below, mode: 'hard' });
    const kept = cgit(R, 'rev-parse HEAD') === head0;
    const L = emptyCommit(R, 'local only, above the upstream');
    const p2 = (await api('GET', `/reset-preview?project=Example_A&sha=${head0}&mode=mixed`)).json;
    const r3 = await api('POST', '/reset', { project: 'Example_A', sha: head0, mode: 'mixed' });
    return pass(/origin\/main/.test(onRemote) && /below origin\/main/.test(p.refused || '') && r.status === 409 && r.json.error === p.refused
      && r2.status === 409 && kept && !p2.refused && p2.leavingCount === 1 && p2.leaving[0].sha === L && ok(r3) && cgit(R, 'rev-parse HEAD') === head0,
    `on remote: ${onRemote}; preview "${p.refused}"; reset ${r.status} "${r.json.error}"; hard ${r2.status}; kept=${kept}; to upstream: ${JSON.stringify(p2).slice(0, 200)} reset ${r3.status} ${r3.text.slice(0, 100)}`);
  });
  await check('undo is refused once HEAD has moved (a new commit) or the commit is on the remote (pushed)', async () => {
    const RB = 'projects/Example_B';
    writeIn(`${RB}/ud-moved.txt`, 'm\n');
    const c = await api('POST', '/commit-changes', { project: 'Example_B', paths: ['ud-moved.txt'], message: 'undo moved' });
    const later = emptyCommit(RB, 'a later commit');
    const s = (await api('GET', '/undo-state?project=Example_B')).json;
    const u = await api('POST', '/undo', { project: 'Example_B' });
    const keptB = cgit(RB, 'rev-parse HEAD') === later;
    const RA = 'projects/Example_A';
    writeIn(`${RA}/ud-pushed.txt`, 'p\n');
    const c2 = await api('POST', '/commit-changes', { project: 'Example_A', paths: ['ud-pushed.txt'], message: 'undo pushed' });
    const before = (await api('GET', '/undo-state?project=Example_A')).json;
    const push = await api('POST', '/project-push', { project: 'Example_A' });
    const s2 = (await api('GET', '/undo-state?project=Example_A')).json;
    const u2 = await api('POST', '/undo', { project: 'Example_A' });
    const keptA = cgit(RA, 'rev-parse HEAD') === c2.json.sha && bareRev('dev', 'example-a', 'refs/heads/main') === c2.json.sha;
    return pass(ok(c) && !s.available && /HEAD has moved/.test(s.reason || '') && u.status === 409 && u.json.error === s.reason && keptB
      && ok(c2) && before.available && ok(push) && !s2.available && /already on origin\/main/.test(s2.reason || '') && u2.status === 409 && keptA,
    `moved: ${JSON.stringify(s)} undo ${u.status}; pushed: before ${JSON.stringify(before)} push ${push.status} after ${JSON.stringify(s2)} undo ${u2.status}; kept B=${keptB} A=${keptA}`);
  });
  await check('a project scan does not make the next import delete the tags snapshot', async () => {
    const TAGS = '{"tags":[{"name":"snapTag","tagType":"AtomicTag","valueSource":"memory","dataType":"Int4","value":3}]}';
    // Two branches that both carry the snapshot: only the import itself could take it away.
    remoteCommit('dev', 'example-a', `git checkout -qb snap-a && mkdir -p tags && printf '%s' '${TAGS}' > tags/default.json && git add -A && git commit -qm "snap a"`, 'git push -q origin snap-a');
    remoteCommit('dev', 'example-a', `git checkout -qb snap-b origin/snap-a && printf "def hello():\\n\\treturn 'snap-b'\\n" > ${CODE} && git commit -qam "snap b"`, 'git push -q origin snap-b');
    // A sync fetches the new branches, as in 'switch branch refused against the followed branch'.
    await api('POST', '/delivery', { project: 'Example_A', delivery: 'sync-pull', branch: 'main', intervalSeconds: 3600 });
    await api('POST', '/sync-now', { project: 'Example_A' });
    await api('POST', '/delivery', { project: 'Example_A', delivery: 'off' });
    const a = await api('POST', '/branch-checkout', { project: 'Example_A', branch: 'origin/snap-a' });
    const afterA = dexec(`test -f ${DATA}/projects/Example_A/tags/default.json && echo y || echo n`);
    await scanProjects();
    const b = await api('POST', '/branch-checkout', { project: 'Example_A', branch: 'origin/snap-b' });
    await sleep(3000);
    const afterB = dexec(`test -f ${DATA}/projects/Example_A/tags/default.json && echo y || echo n`);
    const st = cgit('projects/Example_A', 'status --porcelain -- tags');
    const back = await api('POST', '/branch-checkout', { project: 'Example_A', branch: 'main' });
    return pass(a.json.ok && b.json.ok && afterA === 'y' && afterB === 'y' && st === '' && back.json.ok,
      `snap-a ${a.text.slice(0, 80)} tags=${afterA}; snap-b ${b.text.slice(0, 80)} tags=${afterB} status=${JSON.stringify(st)}; main ${back.json.ok}`);
  });
  await check("Sync — replace keeps or takes the project properties", async () => {
    const PROPS = `projects/Example_A/ignition/global-props/data.bin`;
    const fx = (n) => fs.readFileSync(path.join(__dirname, '../../gateway/src/test/resources/global-props', n)).toString('base64');
    const md5 = () => dexec(`md5sum ${DATA}/${PROPS} | cut -c1-32`);
    // The gateway's names no identity provider; the branch's names 'default', so keeping warns.
    dexec(`mkdir -p ${DATA}/projects/Example_A/ignition/global-props && echo ${fx('no-idp.bin')} | base64 -d > ${DATA}/${PROPS}`);
    const ours = md5();
    remoteCommit('dev', 'example-a', `mkdir -p ignition/global-props && echo ${fx('idp-default.bin')} | base64 -d > ignition/global-props/data.bin && git add -A && git commit -qm "props"`);
    const d1 = await api('POST', '/delivery', { project: 'Example_A', delivery: 'sync-replace', branch: 'main', intervalSeconds: 3600 });
    const keep1 = (await project('Example_A')).keepProjectProperties;
    const s1 = await api('POST', '/sync-now', { project: 'Example_A' });
    const kept = md5();
    const e1 = (await events()).slice(0, 4).map((e) => e.message || '');
    const d2 = await api('POST', '/delivery', { project: 'Example_A', delivery: 'sync-replace', branch: 'main', intervalSeconds: 3600, keepProjectProperties: false });
    remoteCommit('dev', 'example-a', 'echo again >> NOTES.md && git add NOTES.md && git commit -qm "move branch"');
    const s2 = await api('POST', '/sync-now', { project: 'Example_A' });
    const took = md5();
    const theirs = srv(`git -C ${D}/dev/example-a.git show main:ignition/global-props/data.bin | md5sum | cut -c1-32`);
    const e2 = ((await events())[0] || {}).message || '';
    const keep2 = (await project('Example_A')).keepProjectProperties;
    await api('POST', '/delivery', { project: 'Example_A', delivery: 'off', keepProjectProperties: true });
    return pass(ok(d1) && ok(d2) && keep1 === true && keep2 === false && kept === ours && took === theirs && took !== ours
      && e1.some((m) => /^Kept this gateway's project properties/.test(m))
      && e1.some((m) => /name no identity provider; the branch's name 'default'/.test(m))
      && /took the project properties from the branch/i.test(e2),
    `sync1 ${s1.text.slice(0, 80)} md5 ${ours}/${kept}; sync2 ${s2.text.slice(0, 80)} md5 ${took}/${theirs}; keep ${keep1}/${keep2}; events ${JSON.stringify(e1).slice(0, 300)} | ${e2.slice(0, 120)}`);
  });
  await check('Sync — replace on a project keeps the local commit and the uncommitted edit it discards in a backup ref', async () => {
    const R = 'projects/Example_A';
    const T = Date.now();
    const tip = remoteCommit('dev', 'example-a', `echo theirs > NOTES-repl-${T}.md && git add -A && git commit -qm "replace over local work"`);
    const mine = commitFiles(R, { [`NOTES-mine-${T}.md`]: 'local only\n' }, `local only ${T}`);
    dexec(`echo unsaved >> ${DATA}/${R}/NOTES-mine-${T}.md`);
    const refs = () => cgit(R, "for-each-ref --format='%(refname)' refs/gitcfg/backup/").split('\n').filter((r) => /-sync-replace(-\d+)?$/.test(r));
    const before = refs();
    const d = await api('POST', '/delivery', { project: 'Example_A', delivery: 'sync-replace', branch: 'main', intervalSeconds: 3600 });
    const s = await api('POST', '/sync-now', { project: 'Example_A' });
    await api('POST', '/delivery', { project: 'Example_A', delivery: 'off', keepProjectProperties: true });
    const made = refs().filter((r) => !before.includes(r));
    const parent = made.length === 1 ? cgit(R, `rev-parse ${made[0]}^`) : '';
    const edit = made.length === 1 ? cgit(R, `show ${made[0]}:NOTES-mine-${T}.md`) : '';
    const head = cgit(R, 'rev-parse HEAD');
    return pass(ok(d) && ok(s) && made.length === 1 && parent === mine && /local only\nunsaved/.test(edit) && head === tip,
      `sync ${s.text.slice(0, 120)} backups ${made} parent ${parent.slice(0, 7)}/${mine.slice(0, 7)} edit ${JSON.stringify(edit)} head ${head.slice(0, 7)}/${tip.slice(0, 7)}`);
  });
  await check('a project on a lone master behind a remote main is renamed by itself', async () => {
    cgit('projects/Example_B', 'branch -m main master');
    const rr = await api('POST', '/project-remote', { project: 'Example_B', url: `${SRV.dev}/example-b.git` });
    cgit('projects/Example_B', `fetch -q ${bare('dev', 'example-b')} +refs/heads/*:refs/remotes/origin/*`);
    const p = await project('Example_B');
    const b = cgit('projects/Example_B', 'rev-parse --abbrev-ref HEAD');
    return pass(ok(rr) && !p.renameMaster && b === 'main', `remote ${rr.status}; offer=${p.renameMaster} branch=${b}`);
  });
  await check('runner release replaces the project, keeps .git', async () => {
    const t = await api('POST', '/runner', { enabled: true, generateToken: true });
    E.RUNNER_TOKEN = t.json.token;
    await api('POST', '/delivery', { project: 'Example_B', delivery: 'runner-release' });
    const zip = makeZip('Example_B', 'Example_B release 2');
    const r = await call('POST', `${GW}/data/git-config/runner-release?project=Example_B&version=1.0.1`, zip,
      { Authorization: 'Bearer ' + E.RUNNER_TOKEN, 'Content-Type': 'application/zip' });
    const bad = await call('POST', `${GW}/data/git-config/runner-release?project=Example_B`, zip, { Authorization: 'Bearer nope', 'Content-Type': 'application/zip' });
    const v = fileIn('projects/Example_B/com.inductiveautomation.perspective/views/Main/view.json');
    const git = dexec(`test -d ${DATA}/projects/Example_B/.git && echo yes || echo no`);
    return pass(ok(r) && v.includes('release 2') && git === 'yes' && bad.status === 401, `release ${r.status} ${r.text.slice(0, 150)} bad=${bad.status} .git=${git}`);
  });
  await check('runner release over an uncommitted edit keeps the replaced project folder in the backup the reply names', async () => {
    const R = 'projects/Example_B';
    const T = Date.now();
    const head = cgit(R, 'rev-parse HEAD');
    dexec(`echo "unsaved ${T}" > ${DATA}/${R}/NOTES-release-${T}.md`);
    const r = await call('POST', `${GW}/data/git-config/runner-release?project=Example_B&version=1.0.1b`,
      makeZip('Example_B', 'Example_B release 2b'), { Authorization: 'Bearer ' + E.RUNNER_TOKEN, 'Content-Type': 'application/zip' });
    const backup = (r.json && r.json.backup) || '';
    const named = backup.startsWith('var/git-release/kept/Example_B/');
    const kept = named ? dexec(`cat ${DATA}/${backup}/NOTES-release-${T}.md`) : '';
    const keptHead = named ? dexec(`git -C ${DATA}/${backup} rev-parse HEAD`) : '';
    const gone = dexec(`test -e ${DATA}/${R}/NOTES-release-${T}.md && echo there || echo gone`);
    const after = cgit(R, 'rev-parse HEAD');
    return pass(ok(r) && kept === `unsaved ${T}` && keptHead === head && gone === 'gone' && after === head,
      `release ${r.status} ${r.text.slice(0, 150)} backup ${backup} kept ${JSON.stringify(kept)} keptHead ${keptHead.slice(0, 7)}/${head.slice(0, 7)} file ${gone}`);
  });
  await check('runner release that fails to unpack answers 500 without naming where the gateway is installed, and leaves the project alone', async () => {
    const V = 'projects/Example_B/com.inductiveautomation.perspective/views/Main/view.json';
    const before = fileIn(V);
    // A file `a`, then a file inside a folder `a`: the unpack stops on the staged file's own path.
    const out = path.join(E.STATE_DIR, 'clash.zip');
    const z = spawnSync('python3', ['-I', '-c', `
import sys, zipfile
with zipfile.ZipFile(sys.argv[1], 'w') as z:
    for n in ('project.json', 'a', 'a/b'):
        z.writestr(n, '{}')
`, out], { encoding: 'utf8' });
    if (z.status !== 0) throw new Error('zip: ' + z.stderr);
    const r = await call('POST', `${GW}/data/git-config/runner-release?project=Example_B&version=1.0.1c`, fs.readFileSync(out),
      { Authorization: 'Bearer ' + E.RUNNER_TOKEN, 'Content-Type': 'application/zip' });
    const said = r.json.error || '';
    return pass(r.status === 500 && /^var\/git-release\/Example_B-[^/]+\/project\/a$/.test(said) && !r.text.includes(DATA)
      && before.includes('release 2b') && fileIn(V) === before,
    `release ${r.status} ${r.text.slice(0, 300)} view unchanged=${fileIn(V) === before}`);
  });
  await check('runner repo update pulls the branch', async () => {
    await api('POST', '/delivery', { project: 'Example_A', delivery: 'runner-repo', branch: 'main' });
    remoteCommit('dev', 'example-a', `printf "def hello():\\n\\treturn 'v3'\\n" > ${CODE} && git commit -qam v3`);
    const r = await call('POST', `${GW}/data/git-config/runner-sync`, { project: 'Example_A' }, { Authorization: 'Bearer ' + E.RUNNER_TOKEN });
    return pass(ok(r) && fileIn(`projects/Example_A/${CODE}`).includes("'v3'"), `${r.status} ${r.text.slice(0, 200)}`);
  });
  await check('delivery blocked by policy answers 403; loosening it logs a warning', async () => {
    const lock = await api('POST', '/policy', { ...OPEN_POLICY, deliveryModes: ['replace'] });
    const r = await api('POST', '/delivery', { project: 'Example_A', delivery: 'sync-pull', branch: 'main' });
    const t0 = gwNow();
    await api('POST', '/policy', OPEN_POLICY);
    const w = await until(async () => (await events()).find((e) => e.type === 'policy' && e.outcome === 'warning' && Date.parse(e.timestamp) >= t0 - 5000), 20000);
    return pass(ok(lock) && r.status === 403 && w, `lock ${lock.status}; delivery ${r.status} ${r.text.slice(0, 150)}; warn=${w ? w.message.slice(0, 120) : 'none'}`);
  });
  await api('POST', '/delivery', { project: 'Example_A', delivery: 'off' });
  await security('sep1');
  phase = 'sep1';
  // A Separate release leaves its files uncommitted (a Designer commits them); the layout switch
  // that follows refuses uncommitted work, so commit as a Designer user would.
  await check('commit what the release left, both projects clean', async () => {
    for (const p of ['Example_A', 'Example_B']) cgit(`projects/${p}`, 'add -A');
    for (const p of ['Example_A', 'Example_B']) cgit(`projects/${p}`, 'commit -q -m "Designer commit" --allow-empty');
    const a = await project('Example_A'); const b = await project('Example_B');
    return pass(a.changes === 0 && b.changes === 0, `changes A=${a.changes} B=${b.changes}`);
  });
}

const OPEN_POLICY = { pushAllowed: true, designerCommit: true, branchSwitch: true, layoutSwitch: true, forcePushAllowed: true,
  allowInsecureRemotes: false, deliveryModes: ['pull', 'replace', 'runner'], allowedRemoteHosts: [] };
const LOCKED_POLICY = { pushAllowed: false, designerCommit: false, branchSwitch: false, layoutSwitch: false, forcePushAllowed: false,
  allowInsecureRemotes: false, deliveryModes: ['replace'], allowedRemoteHosts: [BR] };

// A project export zip of a fixture (project.json at the root) with its Main view's label set.
function makeZip(fixture, label) {
  const src = path.join(__dirname, 'fixtures', fixture);
  const out = path.join(E.STATE_DIR, fixture + '.zip');
  const r = spawnSync('python3', ['-I', '-c', `
import os, sys, zipfile
fixture_label = 'Example_B main view'
src, out, label = sys.argv[1], sys.argv[2], sys.argv[3]
with zipfile.ZipFile(out, 'w') as z:
    for d, _, fs in os.walk(src):
        for f in fs:
            p = os.path.join(d, f); rel = os.path.relpath(p, src)
            z.writestr(rel, open(p).read().replace(fixture_label, label))
`, src, out, label], { encoding: 'utf8' });
  if (r.status !== 0) throw new Error('zip: ' + r.stderr);
  return fs.readFileSync(out);
}

// The Graph tab's Fetch, Pull and Push on a project's own repository (Separate): Example_A, linked to
// dev/example-a with admin's writer credential; Example_B, local-only.
async function projectRemote() {
  const R = 'projects/Example_A';
  const remoteRefs = () => srv(`git -C ${D}/dev/example-a.git for-each-ref --format='%(refname) %(objectname)'`);
  const localTag = (t) => cgit(R, `rev-parse refs/tags/${t}`);
  const T = Date.now().toString(36).slice(-5);
  await check('project-push sends the branch and the tags on its commits the remote lacks, as the project\'s credential', async () => {
    cgit(R, `commit -q --allow-empty -m "pp one ${T}"`);
    cgit(R, `tag pp-light-${T}`);
    cgit(R, `commit -q --allow-empty -m "pp two ${T}"`);
    cgit(R, `tag -a pp-ann-${T} -m "annotated ${T}"`);
    cgit(R, `branch pp-side-${T} HEAD~1`);
    cgit(R, `checkout -q pp-side-${T}`);
    cgit(R, `commit -q --allow-empty -m "pp side ${T}"`);
    cgit(R, `tag pp-off-${T}`);
    cgit(R, 'checkout -q main');
    const n = logLines().length;
    const r = await api('POST', '/project-push', { project: 'Example_A' });
    const lines = logLines().slice(n);
    const got = { main: bareRev('dev', 'example-a', 'refs/heads/main'), light: bareRev('dev', 'example-a', `refs/tags/pp-light-${T}`),
      ann: bareRev('dev', 'example-a', `refs/tags/pp-ann-${T}`),
      off: srv(`git -C ${D}/dev/example-a.git rev-parse -q --verify refs/tags/pp-off-${T} || true`) };
    const again = await api('POST', '/project-push', { project: 'Example_A' });
    cgit(R, `branch -D pp-side-${T}`);
    cgit(R, `tag -d pp-off-${T}`);
    return pass(ok(r) && r.json.from === 'main' && r.json.to === 'main'
      && JSON.stringify(r.json.tags) === JSON.stringify([`pp-ann-${T}`, `pp-light-${T}`])
      && got.main === cgit(R, 'rev-parse HEAD') && got.light === localTag(`pp-light-${T}`) && got.ann === localTag(`pp-ann-${T}`) && got.off === ''
      && lines.some((l) => /-dev writer POST .*example-a.*git-receive-pack 200/.test(l))
      && ok(again) && JSON.stringify(again.json.tags) === '[]',
    `push ${r.status} ${r.text.slice(0, 200)}; remote ${JSON.stringify(got)} local main ${cgit(R, 'rev-parse HEAD')}; again ${again.text.slice(0, 120)}; log ${lines.join(' / ').slice(0, 300)}`);
  });
  await check('project-push refuses a tag the remote has at another commit and changes nothing on the remote', async () => {
    const old = cgit(R, 'rev-parse HEAD~1');
    srv(`git -C ${D}/dev/example-a.git tag pp-clash-${T} ${old}`);
    cgit(R, `commit -q --allow-empty -m "pp three ${T}"`);
    cgit(R, `tag pp-clash-${T}`);
    cgit(R, `tag pp-new-${T}`);
    const before = remoteRefs();
    const r = await api('POST', '/project-push', { project: 'Example_A' });
    const unchanged = remoteRefs() === before;
    cgit(R, `tag -d pp-clash-${T}`);
    const after = await api('POST', '/project-push', { project: 'Example_A' });
    return pass(r.status === 409 && new RegExp(`tag pp-clash-${T} is already on origin at another commit`).test(r.json.error) && unchanged
      && ok(after) && JSON.stringify(after.json.tags) === JSON.stringify([`pp-new-${T}`]) && bareRev('dev', 'example-a', `refs/tags/pp-clash-${T}`) === old
      && bareRev('dev', 'example-a', 'refs/heads/main') === cgit(R, 'rev-parse HEAD'),
    `push ${r.status} ${r.text.slice(0, 220)}; remote unchanged=${unchanged}; after deleting the tag here ${after.status} ${after.text.slice(0, 150)}`);
  });
  await check('project-fetch moves origin and reports ↑↓; project-pull fast-forwards, then says up to date', async () => {
    const tip = remoteCommit('dev', 'example-a', `echo pf > pf-${T}.txt && git add -A && git commit -qm "pf ${T}"`);
    const f = await api('POST', '/project-fetch', { project: 'Example_A' });
    const fetched = { origin: cgit(R, 'rev-parse refs/remotes/origin/main'), file: fileIn(`${R}/pf-${T}.txt`) };
    const p = await api('POST', '/project-pull', { project: 'Example_A' });
    const pulled = { head: cgit(R, 'rev-parse HEAD'), file: fileIn(`${R}/pf-${T}.txt`).trim() };
    const p2 = await api('POST', '/project-pull', { project: 'Example_A' });
    return pass(ok(f) && f.json.branch === 'main' && f.json.behind === 1 && f.json.ahead === 0 && fetched.origin === tip && fetched.file === ''
      && ok(p) && p.json.changed && /fast-forward/.test(p.json.message) && pulled.head === tip && pulled.file === 'pf'
      && ok(p2) && !p2.json.changed && /up to date/.test(p2.json.message),
    `fetch ${f.text.slice(0, 120)} origin ${fetched.origin} want ${tip}; pull ${p.text.slice(0, 150)} ${JSON.stringify(pulled)}; again ${p2.text.slice(0, 100)}`);
  });
  await check('project-pull: fast-forward-only refuses a diverged branch, uncommitted work refuses, then a merge pulls', async () => {
    const tip = remoteCommit('dev', 'example-a', `echo pd > pd-${T}.txt && git add -A && git commit -qm "pd ${T}"`);
    cgit(R, `commit -q --allow-empty -m "pd local ${T}"`);
    const mine = cgit(R, 'rev-parse HEAD');
    const pol = await api('POST', '/policy', { ...OPEN_POLICY, pullFastForwardOnly: true });
    const ff = await api('POST', '/project-pull', { project: 'Example_A' });
    const afterFf = cgit(R, 'rev-parse HEAD');
    await api('POST', '/policy', OPEN_POLICY);
    dexec(`echo '# pd edit' >> ${DATA}/${R}/${CODE}`);
    const dirty = await api('POST', '/project-pull', { project: 'Example_A' });
    const afterDirty = cgit(R, 'rev-parse HEAD');
    cgit(R, `checkout -q -- ${CODE}`);
    const m = await api('POST', '/project-pull', { project: 'Example_A' });
    const parents = cgit(R, 'rev-list --parents -n1 HEAD').split(' ').slice(1).sort();
    const back = await api('POST', '/project-push', { project: 'Example_A' });
    return pass(ok(pol) && ff.status === 409 && /only fast-forwards/.test(ff.json.error) && afterFf === mine
      && dirty.status === 409 && /uncommitted/.test(dirty.json.error) && /code\.py/.test(dirty.json.error) && afterDirty === mine
      && ok(m) && m.json.changed && /merge/.test(m.json.message) && JSON.stringify(parents) === JSON.stringify([mine, tip].sort()) && ok(back),
    `ff-only ${ff.status} ${ff.text.slice(0, 160)} head kept=${afterFf === mine}; dirty ${dirty.status} ${dirty.text.slice(0, 160)}; merge ${m.text.slice(0, 120)} parents ${parents}; push back ${back.status}`);
  });
  await check('project routes refuse: no remote, no credential, bad or unknown project, push and pull the policy forbids — the remote unchanged', async () => {
    const routes = ['/project-fetch', '/project-pull', '/project-push'];
    const out = {};
    for (const r of routes) out['noRemote ' + r] = await api('POST', r, { project: 'Example_B' });
    const add = await api('POST', '/project-remote', { project: 'Example_B', url: `${SRV.dev}/example-b.git` });
    const issue = (await project('Example_B')).remoteUserIssue || '';
    for (const r of routes) out['noCred ' + r] = await api('POST', r, { project: 'Example_B' });
    const bBefore = srv(`git -C ${D}/dev/example-b.git for-each-ref --format='%(refname) %(objectname)'`);
    cgit('projects/Example_B', 'remote remove origin');
    for (const r of routes) {
      out['bad ' + r] = await api('POST', r, { project: '../Example_A' });
      out['unknown ' + r] = await api('POST', r, { project: 'No_Such_Project' });
      out['none ' + r] = await api('POST', r, {});
    }
    const before = remoteRefs();
    cgit(R, `commit -q --allow-empty -m "policy ${T}"`);
    cgit(R, `tag pp-policy-${T}`);
    await api('POST', '/policy', { ...OPEN_POLICY, pushAllowed: false });
    out['policy /project-push'] = await api('POST', '/project-push', { project: 'Example_A' });
    const pushKept = remoteRefs() === before;
    await api('POST', '/policy', { ...OPEN_POLICY, deliveryModes: ['replace'] });
    remoteCommit('dev', 'example-a', `echo pp > pp-pol-${T}.txt && git add -A && git commit -qm "policy remote ${T}"`);
    const remoteBefore = remoteRefs();
    out['policy /project-pull'] = await api('POST', '/project-pull', { project: 'Example_A' });
    await api('POST', '/policy', OPEN_POLICY);
    const unchanged = pushKept && remoteRefs() === remoteBefore;
    const notPulled = fileIn(`${R}/pp-pol-${T}.txt`) === '';
    const want = (k) => k.startsWith('noRemote') || k.startsWith('noCred') ? 409 : k.startsWith('policy') ? 403 : 400;
    const wrong = Object.entries(out).filter(([k, r]) => r.status !== want(k)).map(([k, r]) => `${k} ${r.status} ${r.text.slice(0, 80)}`);
    const words = /has no remote/.test(out['noRemote /project-push'].json.error) && /No credential is attached/.test(out['noCred /project-push'].json.error)
      && /No credential is attached/.test(issue);
    // Leave Example_A in step with its remote for the checks after these.
    cgit(R, `tag -d pp-policy-${T}`);
    const sync = await api('POST', '/project-pull', { project: 'Example_A' });
    const push = await api('POST', '/project-push', { project: 'Example_A' });
    return pass(ok(add) && !wrong.length && words && unchanged && notPulled
      && srv(`git -C ${D}/dev/example-b.git for-each-ref --format='%(refname) %(objectname)'`) === bBefore && ok(sync) && ok(push),
    `not as expected: ${wrong.join('; ') || 'none'}; messages ok=${words} (issue "${issue}"); remote unchanged by refusals=${unchanged}; pulled anyway=${!notPulled}; tidy ${sync.status} ${push.status}`);
  });
  await check('project routes refuse a request with no session and one with no CSRF token', async () => {
    const before = remoteRefs();
    const head = cgit(R, 'rev-parse HEAD');
    cgit(R, `commit -q --allow-empty -m "anon ${T}"`);
    const got = [];
    for (const r of ['/project-fetch', '/project-pull', '/project-push']) {
      const b = JSON.stringify({ project: 'Example_A' });
      const anon = spawnSync('curl', ['-s', '-o', '/dev/null', '-w', '%{http_code}', '-X', 'POST', '-H', 'Content-Type: application/json', '-d', b, `${GW}/data/git-config${r}`], { encoding: 'utf8' }).stdout;
      const nocsrf = await ctx.request.fetch(`${GW}/data/git-config${r}`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, data: b, failOnStatusCode: false });
      got.push([r, +anon, nocsrf.status()]);
    }
    const unchanged = remoteRefs() === before;
    cgit(R, `reset -q --hard ${head}`);
    return pass(got.every(([, a, n]) => a >= 400 && n >= 400) && unchanged, `${JSON.stringify(got)}; remote unchanged=${unchanged}`);
  });
  await check('project-push from another signed-in user with no credential of their own uses the project\'s (writer)', async () => {
    const other = await secondUser();
    const mine = (await apiAs(other, 'GET', '/credentials')).json.credentials || [];
    const seen = ((await apiAs(other, 'GET', '/projects')).json.projects || []).find((x) => x.name === 'Example_A') || {};
    cgit(R, `commit -q --allow-empty -m "other user ${T}"`);
    const n = logLines().length;
    const r = await apiAs(other, 'POST', '/project-push', { project: 'Example_A' });
    const lines = logLines().slice(n);
    return pass(!mine.length && seen.remoteUser === 'admin' && ok(r) && bareRev('dev', 'example-a', 'refs/heads/main') === cgit(R, 'rev-parse HEAD')
      && lines.some((l) => /-dev writer POST .*example-a.*git-receive-pack 200/.test(l)),
    `${OTHER} has ${mine.length} credential(s); remoteUser=${seen.remoteUser} issue=${seen.remoteUserIssue}; push ${r.status} ${r.text.slice(0, 200)}; log ${lines.join(' / ').slice(0, 200)}`);
  });
}

// ── merge conflicts (the Graph tab's conflict view) ──
// A file of a project as the running gateway has it loaded (the platform's project export), or null.
async function gwFile(project, rel) {
  const r = await ctx.request.get(`${GW}/data/api/v1/projects/export/${project}`, { failOnStatusCode: false, timeout: 60000 });
  if (r.status() !== 200) return null;
  const f = path.join(E.STATE_DIR, 'export.zip');
  fs.writeFileSync(f, await r.body());
  const out = spawnSync('unzip', ['-p', f, rel], { encoding: 'utf8' });
  return out.status === 0 ? out.stdout : null;
}
const b64 = (text) => Buffer.from(text).toString('base64');
// Writes files (path → text) in a repository of the container and commits them, in one shell, so the
// config auto-commit's sweep cannot take them in between. rel is the repository's folder.
function commitFiles(rel, files, msg) {
  const relp = rel === '.' ? '' : `${rel}/`;
  const writes = Object.entries(files).map(([f, t]) => `mkdir -p $(dirname ${DATA}/${relp}${f}) && echo ${b64(t)} | base64 -d > ${DATA}/${relp}${f}`).join(' && ');
  const names = Object.keys(files).join(' ');
  rsh(`docker exec -u 2003 ${E.CONTAINER} sh -c "${writes} && cd ${DATA}/${relp} && git -c safe.directory='*' add ${names} && git -c safe.directory='*' -c user.name=regtest -c user.email=regtest@example.com commit -q -m '${msg}' -- ${names}"`);
  return cgit(rel, 'rev-parse HEAD');
}
// The same files written in a clone of a bare repository on the git server, committed and pushed.
const remoteFiles = (server, repo, files, msg) => remoteCommit(server, repo,
  Object.entries(files).map(([f, t]) => `mkdir -p $(dirname ${f}) && echo ${b64(t)} | base64 -d > ${f}`).join(' && ')
  + ` && git add -A && git commit -qm "${msg}"`);
// A Perspective view's JSON with its Title label's text set.
const viewText = (json, text) => { const v = JSON.parse(json); v.root.children[0].props.text = text; return JSON.stringify(v, null, 2) + '\n'; };
const parentsOf = (rel, ref = 'HEAD') => cgit(rel, `rev-list --parents -n1 ${ref}`).split(' ').slice(1);

async function conflictsSeparate() {
  const R = 'projects/Example_A';
  const A = { project: 'Example_A' };
  const T = Date.now().toString(36).slice(-5);
  const MF = `mf-${T}.txt`;
  await check('pull and resolve conflicts on a project (Separate): a plain Pull refuses naming the files; with resolve the merge stays open, listed by resource with base, ours and theirs (a view by component); theirs, a merged text and ours resolve it; Finish makes the merge commit as the signed-in user and the gateway loads it', async () => {
    const view0 = cgit(R, `show HEAD:${VIEW}`);
    const code0 = cgit(R, `show HEAD:${CODE}`) + '\n';
    const was = JSON.parse(view0).root.children[0].props.text;
    const tip = remoteFiles('dev', 'example-a', { [VIEW]: viewText(view0, `theirs ${T}`), [CODE]: code0 + `# theirs ${T}\n`, [MF]: 'theirs\n' }, `theirs ${T}`);
    const ours = commitFiles(R, { [VIEW]: viewText(view0, `ours ${T}`), [CODE]: code0 + `# ours ${T}\n`, [MF]: 'ours\n' }, `ours ${T}`);
    const plain = await api('POST', '/project-pull', A);
    const plainLeft = { head: cgit(R, 'rev-parse HEAD') === ours, merge: refAt(R, 'MERGE_HEAD'), st: cgit(R, 'status --porcelain'),
      listed: (await listedFiles('project=Example_A')).filter((x) => [CODE, VIEW, MF].includes(x)).join(',') };
    const p = await api('POST', '/project-pull', { ...A, resolve: true });
    const open = { merge: refAt(R, 'MERGE_HEAD'), head: cgit(R, 'rev-parse HEAD') === ours,
      listed: (await listedFiles('project=Example_A')).filter((x) => [CODE, VIEW, MF].includes(x)).sort().join(',') };
    const c = (await api('GET', '/conflicts?project=Example_A')).json;
    const groups = (c.conflicts || []).map((g) => `${g.path}:${g.files.join('+')}`).join(',');
    const v = (await api('GET', `/conflict-file?project=Example_A&path=${q(VIEW)}`)).json;
    const m = (await api('GET', `/conflict-file?project=Example_A&path=${q(MF)}`)).json;
    const vt = (j) => j && JSON.parse(j).root.children[0].props.text;
    const comp = (list) => JSON.stringify((list || []).map((x) => [x.path, x.change, x.values.map((y) => `${y.key}=${y.new}`).join(';')]));
    const commitIn = await api('POST', '/commit-changes', { ...A, paths: [MF], message: 'during merge' });
    const early = await api('POST', '/merge-finish', A);
    const notIn = await api('POST', '/resolve-conflict', { ...A, paths: ['project.json'], take: 'ours' });
    const markers = await api('POST', '/resolve-conflict', { ...A, paths: [CODE], take: 'merged', content: code0 + '<<<<<<< HEAD\n' });
    const r1 = await api('POST', '/resolve-conflict', { ...A, paths: [VIEW], take: 'theirs' });
    const r2 = await api('POST', '/resolve-conflict', { ...A, paths: [CODE], take: 'merged', content: code0 + `# merged ${T}\n` });
    const after2 = ((await api('GET', '/conflicts?project=Example_A')).json.conflicts || []).map((g) => g.path).join(',');
    const r3 = await api('POST', '/resolve-conflict', { ...A, paths: [MF], take: 'ours' });
    const f = await api('POST', '/merge-finish', A);
    const head = cgit(R, 'rev-parse HEAD');
    const done = { parents: parentsOf(R).join(',') === `${ours},${tip}`, sha: f.json.sha === head, meta: cgit(R, "log -1 --format='%an|%s'"),
      view: vt(fileIn(`${R}/${VIEW}`)), code: fileIn(`${R}/${CODE}`).split('\n').includes(`# merged ${T}`) && !fileIn(`${R}/${CODE}`).split('\n').includes(`# ours ${T}`) && !fileIn(`${R}/${CODE}`).split('\n').includes(`# theirs ${T}`),
      mf: fileIn(`${R}/${MF}`).trim(), merge: refAt(R, 'MERGE_HEAD'), st: cgit(R, `status --porcelain -- ${VIEW} ${CODE} ${MF}`) };
    const loaded = await until(async () => vt(await gwFile('Example_A', VIEW)) === `theirs ${T}`
      && ((await gwFile('Example_A', CODE)) || '').split('\n').includes(`# merged ${T}`), 30000);
    const back = await api('POST', '/project-push', A);
    return pass(plain.status === 409 && /the merge conflicts in/.test(plain.json.error || '') && JSON.stringify(plain.json.conflicts) === JSON.stringify([CODE, VIEW, MF].sort())
      && plainLeft.head && plainLeft.merge === '' && plainLeft.st === '' && plainLeft.listed === ''
      && ok(p) && p.json.merging === true && (p.json.conflicts || []).length === 3 && open.merge === tip && open.head
      && open.listed === [CODE, VIEW, MF].sort().join(',')
      && c.merging && c.theirs === tip && groups === [`com.inductiveautomation.perspective/views/Main:${VIEW}`, `ignition/script-python/util:${CODE}`, `${MF}:${MF}`].sort().join(',')
      && vt(v.base) === was && vt(v.ours) === `ours ${T}` && vt(v.theirs) === `theirs ${T}` && /<<<<<<</.test(v.merged || '') && v.binary === false
      && comp(v.oursComponents) === JSON.stringify([['root/Title', 'changed', `props.text=ours ${T}`]])
      && comp(v.theirsComponents) === JSON.stringify([['root/Title', 'changed', `props.text=theirs ${T}`]])
      && m.base === null && m.ours === 'ours\n' && m.theirs === 'theirs\n'
      && commitIn.status === 409 && /merge is in progress/.test(commitIn.json.error || '') && early.status === 409 && /still in conflict/.test(early.json.error || '')
      && notIn.status === 409 && markers.status === 409 && /conflict markers/.test(markers.json.error || '')
      && ok(r1) && ok(r2) && after2 === MF && ok(r3) && ok(f)
      && done.parents && done.sha && done.meta === `admin|Merge origin/main` && done.view === `theirs ${T}` && done.code && done.mf === 'ours' && done.merge === '' && done.st === ''
      && loaded && ok(back),
    `plain ${plain.status} ${plain.text.slice(0, 200)} left ${JSON.stringify(plainLeft)}; resolve-pull ${p.status} ${p.text.slice(0, 160)} ${JSON.stringify(open)} want ${tip}; groups ${groups}; view ${vt(v.base)}/${vt(v.ours)}/${vt(v.theirs)} ours ${comp(v.oursComponents)} theirs ${comp(v.theirsComponents)}; mf ${JSON.stringify([m.base, m.ours, m.theirs])}; commit during ${commitIn.status} early finish ${early.status} not-in ${notIn.status} markers ${markers.status}; resolves ${r1.status} ${r2.status} ${r3.status} left after two ${after2}; finish ${f.status} ${f.text.slice(0, 120)} ${JSON.stringify(done)}; loaded ${!!loaded}; push ${back.status}`);
  });
  let open = null;
  await check('conflict routes refuse no session, no CSRF token; resolve and Finish with Commits off, Abort with Reset and undo off; nothing changes', async () => {
    const code0 = cgit(R, `show HEAD:${CODE}`) + '\n';
    const tip = remoteFiles('dev', 'example-a', { [CODE]: code0 + `# theirs2 ${T}\n`, [`in-${T}.txt`]: 'incoming\n' }, `theirs2 ${T}`);
    const ours = commitFiles(R, { [CODE]: code0 + `# ours2 ${T}\n` }, `ours2 ${T}`);
    const p = await api('POST', '/project-pull', { ...A, resolve: true });
    open = { tip, ours, code0 };
    const routes = [['/resolve-conflict', { ...A, paths: [CODE], take: 'theirs' }], ['/merge-finish', A], ['/merge-abort', A]];
    const got = [];
    for (const [r, b] of routes) {
      const anon = spawnSync('curl', ['-s', '-o', '/dev/null', '-w', '%{http_code}', '-X', 'POST', '-H', 'Content-Type: application/json', '-d', JSON.stringify(b), `${GW}/data/git-config${r}`], { encoding: 'utf8' }).stdout;
      const nocsrf = await ctx.request.fetch(`${GW}/data/git-config${r}`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, data: JSON.stringify(b), failOnStatusCode: false });
      got.push([r, +anon, nocsrf.status()]);
    }
    await api('POST', '/policy', { ...OPEN_POLICY, designerCommit: false });
    const pol = [];
    for (const [r, b] of routes.slice(0, 2)) { const x = await api('POST', r, b); pol.push([r, x.status, x.json.error]); }
    await api('POST', '/policy', { ...OPEN_POLICY, resetUndo: false });
    const ab = await api('POST', '/merge-abort', A);
    await api('POST', '/policy', OPEN_POLICY);
    const still = { merge: refAt(R, 'MERGE_HEAD'), head: cgit(R, 'rev-parse HEAD'), conflicted: cgit(R, 'diff --name-only --diff-filter=U') };
    return pass(ok(p) && p.json.merging && got.every(([, a, n]) => a >= 400 && n >= 400)
      && pol.every(([, st, e]) => st === 403 && /^Commits are off/.test(e || '')) && ab.status === 403 && /^Reset, discard and undo are off/.test(ab.json.error || '')
      && still.merge === tip && still.head === ours && still.conflicted === CODE,
    `pull ${p.status} ${p.text.slice(0, 120)}; no session/no CSRF ${JSON.stringify(got)}; commits off ${JSON.stringify(pol)}; abort with reset off ${ab.status} ${ab.json.error}; still ${JSON.stringify(still)}`);
  });
  await check('Abort merge on a project (Separate) puts HEAD and every file back as before the pull, keeps the resolutions in a backup ref, and the gateway keeps its own version', async () => {
    if (!open) throw new Error('no open merge from the check before');
    const r = await api('POST', '/resolve-conflict', { ...A, paths: [CODE], take: 'theirs' });
    const resolved = /# theirs2 /.test(fileIn(`${R}/${CODE}`));
    const before = backups(R);
    const a = await api('POST', '/merge-abort', A);
    const made = backups(R).filter((x) => !before.includes(x));
    const out = { head: cgit(R, 'rev-parse HEAD') === open.ours, merge: refAt(R, 'MERGE_HEAD'), code: /# ours2 /.test(fileIn(`${R}/${CODE}`)) && !/# theirs2 /.test(fileIn(`${R}/${CODE}`)),
      incoming: dexec(`test -e ${DATA}/${R}/in-${T}.txt && echo y || echo n`), st: cgit(R, `status --porcelain -- ${CODE} in-${T}.txt`), made: made.length, said: a.json.backup === made[0],
      kept: made[0] ? /# theirs2 /.test(cgit(R, `show ${made[0]}:${CODE}`)) : false, merging: (await api('GET', '/conflicts?project=Example_A')).json.merging };
    const gw = await until(async () => /# ours2 /.test((await gwFile('Example_A', CODE)) || ''), 30000);
    // Back level with the remote for the checks after these.
    cgit(R, 'reset -q --hard origin/main');
    await scanProjects();
    return pass(ok(r) && resolved && ok(a) && out.head && out.merge === '' && out.code && out.incoming === 'n' && out.st === '' && out.made === 1 && out.said && out.kept
      && out.merging === false && gw,
    `resolve ${r.status} on disk=${resolved}; abort ${a.status} ${a.text.slice(0, 160)}; ${JSON.stringify(out)}; gateway has ours2=${!!gw}`);
  });
  await check('Take ours then Take theirs on the same file, and the reverse, by the Designer\'s call (Separate): each leaves the side taken last on disk and in the index, a side that deleted the file leaves none, and the merge commit holds them', async () => {
    try {
      return await retakeByDesigner(R, '', (f) => f, `${T}s`, (F) => retakeMerge(R, 'dev', 'example-a', F,
        () => api('POST', '/project-push', A), () => api('POST', '/project-pull', { ...A, resolve: true })));
    } finally {
      // Level with the remote, and no merge open, for the checks after, whatever happened above.
      cgit(R, 'reset -q --hard origin/main');
      await scanProjects();
    }
  });
}

// A resource saved while a pull is finishing (the merge is made, the gateway not yet loaded): by the
// Designer's own File > Save (the platform's projects RPC) and by a write to the file, each starting the moment
// the pull moves the branch (designer-rpc's platform:edit and disk:edit). A pull that hands the whole
// project back to Ignition puts such a file back to what it read a moment before.
async function editsDuringPull(combined = false) {
  const mode = combined ? 'Combined' : 'Separate';
  const [repo, bareName, inRepo] = combined ? ['.', 'gateway', 'projects/Example_A/'] : ['projects/Example_A', 'example-a', ''];
  const R = 'projects/Example_A';
  const A = { project: 'Example_A' };
  const RD = 'ignition/script-python';
  const T = Date.now().toString(36).slice(-5);
  const P = `${RD}/edp-${T}`;
  const REF = `${DATA}/${combined ? '' : `${R}/`}.git/refs/heads/main`;
  const RP = `${inRepo}${P}`;
  const ours = combined ? R : '.';
  const read = (f) => ['platform:read', `${P}/${f}`, 'code.py'];
  const make = (f, text) => `mkdir -p ${RP}/${f} && printf '${text}\\n' > ${RP}/${f}/code.py && printf '%s' '${RES_JSON.trim()}' > ${RP}/${f}/resource.json`;
  const count = (text, what) => ((text || '').match(new RegExp(`^${what} = `, 'gm')) || []).length;
  const pulls = {
    'The Designer\'s Pull': async () => (await designerRpc('Example_A', [['pull', 'Example_A', 'admin', 'origin', false, false, false]]))[0],
    'The page\'s Pull': async () => { const r = await (combined ? api('POST', '/config-pull', {}) : api('POST', '/project-pull', A)); return ok(r) && r.json.changed ? { value: true } : { error: `${r.status} ${r.text.slice(0, 200)}` }; },
  };
  // The edits, waiting for the branch to move; then the pull.
  const during = async (edits, pull) => {
    const ready = edits.map((e, i) => `/tmp/edp-ready-${T}-${i}`);
    dexec(`rm -f ${ready.join(' ')}`);
    const going = edits.map(([fn, ...args], i) => designerRpc('Example_A', [[fn, REF, ready[i], ...args]]).then((r) => r[0], (e) => ({ error: e.message })));
    if (!await until(async () => dexec(`ls ${ready.join(' ')} 2>/dev/null | wc -l`) === String(edits.length), 40000, 200)) throw new Error('the edits never got ready');
    const p = await pull();
    return { p, made: await Promise.all(going) };
  };
  const clean = async () => { cgit(repo, `checkout -q -- ${ours}`); await scanProjects(); };
  if (combined) await until(async () => cgit('.', 'status --porcelain') === '', 60000, 1000);
  await (combined ? api('POST', '/push', {}) : api('POST', '/project-push', A));
  // A few hundred resources, so reading the project takes a real one's time.
  remoteCommit('dev', bareName, `for i in $(seq 300); do ${make('many$i', 'x = 1')}; done; ${make('disk', 'x = 1')}; ${make('saved', 'x = 1')}; ${make('pulled', 'p = 0')}; ${make('old0', 'x = 1')}; git add -A; git commit -qm "edp start"`);
  await pulls['The page\'s Pull']();
  let round = 0;
  for (const [who, pull] of Object.entries(pulls)) {
    await check(`${who} (${mode}) while a resource it does not touch is saved from a Designer and another written on disk: every save and write is kept, on disk and in the gateway; what the pull changed, added and deleted is so in both as it answers, and no other file differs`, async () => {
      const bad = [];
      const sum = { writes: 0, saves: 0 };
      for (let k = 0; k < 5; k++) {
        round++;
        remoteCommit('dev', bareName, `printf 'p = ${round}\\n' > ${RP}/pulled/code.py; git rm -rq ${RP}/old${round - 1}; ${make(`old${round}`, `x = ${round}`)}; git add -A; git commit -qm "edp ${round}"`);
        let live;
        const { p, made } = await during([['disk:edit', '800', `${DATA}/${R}/${P}/disk/code.py`], ['platform:edit', '800', `${P}/saved`, 'code.py']], async () => {
          const r = await pull();
          live = await designerRpc('Example_A', [read('pulled'), read(`old${round}`), read(`old${round - 1}`)]);
          return r;
        });
        const [w, s] = made;
        const disk = { w: count(fileIn(`${R}/${P}/disk/code.py`), 'write'), s: count(fileIn(`${R}/${P}/saved/code.py`), 'save'), p: fileIn(`${R}/${P}/pulled/code.py`).trim(),
          old: dexec(`ls -d ${DATA}/${R}/${P}/old${round - 1} 2>/dev/null || echo gone`) };
        const gone = await until(async () => count((await designerRpc('Example_A', [read('saved')]))[0].value, 'save') === s.value, 5000, 500);
        const st = cgit(repo, `status --porcelain -- ${ours}`).split('\n').map((l) => l.trim().split(/\s+/)[1]).filter((f) => f && !f.startsWith(`${RP}/disk/`) && !f.startsWith(`${RP}/saved/`));
        sum.writes += w.value || 0; sum.saves += s.value || 0;
        if (p.value !== true || !(w.value > 5) || !(s.value >= 3) || w.error || s.error) bad.push(`round ${k}: pull ${p.error || p.value} writes ${w.error || w.value} saves ${s.error || s.value}`);
        if (disk.w !== w.value || disk.s !== s.value || !gone) bad.push(`round ${k}: writes ${w.value} on disk ${disk.w}; Designer saves ${s.value} on disk ${disk.s}, all in the gateway=${!!gone}`);
        if (live[0].value !== `p = ${round}\n` || live[1].value !== `x = ${round}\n` || live[2].value !== null || disk.p !== `p = ${round}` || disk.old !== 'gone') bad.push(`round ${k}: in the gateway as it answered ${JSON.stringify(live.map((x) => x.value))}, on disk ${disk.p}, ${disk.old}`);
        if (st.length) bad.push(`round ${k}: also differs ${st.slice(0, 3).join(', ')} (${st.length})`);
        // The next round starts clean: the edits go, and the page's Pull refuses uncommitted work.
        await clean();
      }
      return pass(!bad.length, `${sum.writes} writes and ${sum.saves} Designer saves over 5 pulls; ${bad.join(' | ')}`);
    });
    await check(`${who} (${mode}) with a resource it changed written again while it finishes keeps that edit, uncommitted, over the pulled version, and an event names the file`, async () => {
      round++;
      remoteCommit('dev', bareName, `printf 'p = ${round}\\n' > ${RP}/pulled/code.py; git rm -rq ${RP}/old${round - 1}; ${make(`old${round}`, `x = ${round}`)}; git add -A; git commit -qm "edp ${round}"`);
      const t0 = gwNow();
      const { p, made } = await during([['disk:edit', '800', `${DATA}/${R}/${P}/pulled/code.py`]], pull);
      const text = fileIn(`${R}/${P}/pulled/code.py`);
      const head = cgit(repo, `show HEAD:${RP}/pulled/code.py`);
      const listed = ((await api('GET', '/uncommitted?project=Example_A')).json.changes || []).map((c) => c.path);
      const ev = await until(async () => (await events()).find((e) => e.type === 'pull' && e.outcome === 'warning' && Date.parse(e.timestamp) >= t0 - 1000 && e.message.includes(`${P}/pulled/code.py`)), 10000);
      await clean();
      return pass(p.value === true && made[0].value > 5 && text.startsWith(`p = ${round}\n`) && count(text, 'write') === made[0].value && head === `p = ${round}` && listed.includes(`${P}/pulled`) && ev,
        `pull ${p.error || p.value}; writes ${made[0].error || made[0].value}, kept ${count(text, 'write')}; starts "${text.split('\n')[0]}" HEAD "${head}"; uncommitted ${listed.join(',')}; event ${ev ? ev.message.slice(0, 160) : 'none'}`);
    });
  }
  remoteCommit('dev', bareName, `git rm -rq ${RP} && git commit -qm "edp end"`);
  await pulls['The page\'s Pull']();
}

// A side taken and then the other, on the same file, by the call the Designer's Merge Conflicts dialog
// makes (it keeps every row, so a choice can be changed until Finish merge). f1 and f2 are edited on
// both sides, taken in both orders; d1 and d2 are deleted by ours and edited by theirs, so taking ours is
// no file at all. rel: the repository's folder; named: a file's path there as the Designer names it.
async function retakeByDesigner(rel, dir, named, T, openMerge) {
  const F = ['f1', 'f2', 'd1', 'd2'].map((n) => `${dir}rt-${n}-${T}.txt`);
  const [f1, f2, d1, d2] = F;
  const blob = (text) => text === null ? '' : cgit(rel, `rev-parse ${text}`);
  const relp = rel === '.' ? '' : `${rel}/`;
  // On disk, and every stage of the index: "ours" or "theirs" is that side's file, at stage 0 alone.
  const state = (f) => {
    const disk = dexec(`cat ${DATA}/${relp}${f} 2>/dev/null || echo none`);
    const index = cgit(rel, `ls-files -s -- ${f}`).split('\n').filter(Boolean).map((l) => l.split(/\s+/).slice(1, 3).join(':'));
    return { disk, index: index.join(',') };
  };
  const { ours, tip, error } = await openMerge(F);
  if (error) return pass(false, error);
  const want = (f, side) => {
    const gone = side === 'OURS' && (f === d1 || f === d2);
    return JSON.stringify(gone ? { disk: 'none', index: '' }
      : { disk: `${side.toLowerCase()} ${path.basename(f)}`, index: `${blob(`${side === 'OURS' ? ours : tip}:${f}`)}:0` });
  };
  const bad = [];
  for (const [f, first, then] of [[f1, 'OURS', 'THEIRS'], [f2, 'THEIRS', 'OURS'], [d1, 'OURS', 'THEIRS'], [d2, 'THEIRS', 'OURS']]) {
    for (const side of [first, then]) {
      const [a] = await designerRpc('Example_A', [['resolveConflict', 'Example_A', named(f), side]]);
      const got = JSON.stringify(state(f));
      if (a.value !== true || got !== want(f, side)) bad.push(`${path.basename(f)} ${side === first ? first : `${first} then ${then}`}: answered ${a.error || a.value}, ${got} want ${want(f, side)}`);
    }
  }
  const [m] = await designerRpc('Example_A', [['completeMergeCommit', 'Example_A', 'admin']]);
  const head = cgit(rel, 'rev-parse HEAD');
  const inCommit = F.map((f) => cgit(rel, `ls-tree -r HEAD -- ${f}`).split(/\s+/)[2] || '').join(',');
  const wantCommit = [blob(`${tip}:${f1}`), blob(`${ours}:${f2}`), blob(`${tip}:${d1}`), ''].join(',');
  const parents = parentsOf(rel, head).join(',') === `${ours},${tip}`;
  return pass(!bad.length && m.value === true && parents && inCommit === wantCommit,
    `${bad.join('; ') || 'every take right'}; finish ${m.error || m.value} parents=${parents}; the merge holds ${inCommit} want ${wantCommit}`);
}
// The merge those files conflict in: a base pushed, theirs committed on the server, ours in the container.
async function retakeMerge(rel, server, repo, F, push, pull) {
  const text = (side, f) => `${side} ${path.basename(f)}\n`;
  const all = (side, list) => Object.fromEntries(list.map((f) => [f, text(side, f)]));
  commitFiles(rel, all('base', F), 'retake base');
  const pushed = await push();
  const tip = remoteFiles(server, repo, all('theirs', F), 'retake theirs');
  commitFiles(rel, all('ours', F.slice(0, 2)), 'retake ours');
  cgit(rel, `rm -q -- ${F[2]} ${F[3]}`);
  cgit(rel, `commit -q -m "retake ours deletes" -- ${F[2]} ${F[3]}`);
  const ours = cgit(rel, 'rev-parse HEAD');
  const p = await pull();
  return ok(pushed) && ok(p) && p.json.merging ? { ours, tip } : { error: `push ${pushed.status} ${pushed.text.slice(0, 160)}; pull ${p.status} ${p.text.slice(0, 200)}` };
}

// ── what a push, a scan and a pull say when something goes on meanwhile (4.12.1) ──
const PJ = (title, { parent = '', inheritable = false } = {}) => JSON.stringify({ title, description: '', parent, enabled: true, inheritable });
const RDIR = 'ignition/script-python';
const resource = (name, text) => ({ [`${RDIR}/${name}/code.py`]: `${text}\n`, [`${RDIR}/${name}/resource.json`]: RES_JSON });
const platRead = (name) => ['platform:read', `${RDIR}/${name}`, 'code.py'];
const inGateway = async (p, name) => { const [r] = await designerRpc(p, [platRead(name)]); return r.error ? `error ${r.error}` : r.value; };
const titleOf = async (p) => (await plat('GET', `/projects/find/${p}`)).json.title;
const pullArgs = (p) => ['pull', p, 'admin', 'origin', false, false, false];
const amendArgs = (p) => ['commit', p, 'admin', [], 'amended by a Designer', true];
const eventsSince = async (t0, type) => (await events()).filter((e) => e.type === type && Date.parse(e.timestamp) >= t0 - 1000);
// A project of the check's own, linked to a repository of its own on dev that holds files.
async function ownProject(p, files) {
  srv(`cd ${D}/dev && rm -rf ${p}.git && git init -q --bare -b main ${p}.git && git -C ${p}.git config http.receivepack true && W=$(mktemp -d) && cd $W && git init -q -b main && ${
    Object.entries(files).map(([f, t]) => `mkdir -p $(dirname ${f}) && echo ${b64(t)} | base64 -d > ${f}`).join(' && ')} && git add -A && git -c user.name=remote-dev -c user.email=remote@example.com commit -qm start && git push -q ${D}/dev/${p}.git main && chmod -R a+rwX ${D}/dev/${p}.git && rm -rf $W`);
  asGw(`mkdir -p ${DATA}/projects/${p}`);
  writeIn(`projects/${p}/project.json`, PJ(p));
  if (!await until(async () => { await plat('POST', '/scan/projects'); return (await titleOf(p)) === p; }, 30000, 1000)) throw new Error(`the gateway never listed ${p}`);
  const r = await api('POST', '/project-init', { project: p, url: `${SRV.dev}/${p}.git`, httpsCredentialId: credId.writer, branch: 'main' });
  if (!ok(r)) throw new Error(`link ${p}: ${r.status} ${r.text.slice(0, 200)}`);
  return r;
}
async function dropProjects(names) {
  asGw(`rm -rf ${names.map((p) => `${DATA}/projects/${p}`).join(' ')}`);
  await scanProjects();
}
// What the module may not change when it refuses: files, index, branches, stashes and HEAD of a repository.
function treeOf(dir) {
  const state = { head: cgit(dir, 'symbolic-ref HEAD'), refs: cgit(dir, "for-each-ref --format='%(refname) %(objectname)' refs/heads refs/stash refs/tags"),
    index: cgit(dir, 'ls-files -s'), status: cgit(dir, 'status --porcelain'), files: dexec(`cd ${DATA}/${dir} && find . -path ./.git -prune -o -type f -exec md5sum {} +`).split('\n').sort(),
    open: dexec(`cd ${DATA}/${dir} && ls .git/MERGE_HEAD .git/info/attributes 2>/dev/null || true`) };
  if (!/project\.json/.test(state.index) || !state.files.some((f) => f.endsWith(' ./project.json')) || !state.refs) throw new Error(`state of ${dir} not read: ${JSON.stringify(state).slice(0, 300)}`);
  return JSON.stringify(state);
}
// A folder whose name Ignition cannot decode stops its scan for every project, and its start.
const NAMED = (p, f = 'Load %') => new RegExp(`Nothing was changed: ${p}'s folder ignition/script-python/${f} in \\S.* has a name Ignition cannot read\\.`);
const loadPercent = (v, n = 'Load %') => `mkdir -p "${RDIR}/${n}" && echo "${v}" > "${RDIR}/${n}/code.py" && echo ${b64(RES_JSON)} | base64 -d > "${RDIR}/${n}/resource.json"`;
// The project as Ignition itself exports it.
async function exportTo(project, file) {
  const r = await ctx.request.get(`${GW}/data/api/v1/projects/export/${project}`, { failOnStatusCode: false, timeout: 60000 });
  fs.writeFileSync(file, await r.body());
  const z = spawnSync('python3', ['-I', '-c', 'import sys, zipfile; print("\\n".join(zipfile.ZipFile(sys.argv[1]).namelist()))', file], { encoding: 'utf8' });
  return z.stdout.split('\n').filter(Boolean);
}
const REFUSED = (p) => new RegExp(`Nothing was changed: ${p}'s project\\.json in \\S.* cannot be read \\(.+\\)`);
// A project.json Ignition cannot read stops it from starting: no way into a project's folder may bring one.
// Each surface has a project of its own; the gateway is then restarted with all of them.
async function unreadableProjectFile() {
  const T = Date.now().toString(36).slice(-5);
  const [P, Q, S, B, C] = ['page', 'des', 'rel', 'upd', 'timer'].map((n) => `up_${n}_${T}`);
  const all = [P, Q, S, B, C];
  const BAD = '{ not json\n';
  for (const p of all) {
    await ownProject(p, { 'project.json': PJ(p), ...resource('m', 'x = 0') });
    // A branch with another fault: an empty file.
    remoteCommit('dev', p, 'git checkout -q -b broken && : > project.json && git commit -qam empty && git push -q origin broken');
    if (p !== S) remoteFiles('dev', p, { 'project.json': BAD, ...resource('m', 'x = 1') }, 'broken');
  }
  if (!E.RUNNER_TOKEN) E.RUNNER_TOKEN = (await api('POST', '/runner', { enabled: true, generateToken: true })).json.token;
  const runner = { Authorization: 'Bearer ' + E.RUNNER_TOKEN };
  const still = async (p, before) => treeOf(`projects/${p}`) === before && (await inGateway(p, 'm')) === 'x = 0\n' && (await titleOf(p)) === p;

  await check('An unreadable project.json is refused by the page (Pull, Pull and resolve, a branch switch): it says which project and that nothing was changed, and nothing is', async () => {
    const before = treeOf(`projects/${P}`);
    await api('POST', '/project-fetch', { project: P });
    const got = { pull: await api('POST', '/project-pull', { project: P }), resolve: await api('POST', '/project-pull', { project: P, resolve: true }),
      switch: await api('POST', '/branch-checkout', { project: P, branch: 'origin/broken' }) };
    const same = await still(P, before);
    return pass(Object.values(got).every((r) => r.status === 409 && REFUSED(P).test(r.json.error)) && /Commit a corrected projects\/\S+\/project\.json to that branch in the remote/.test(got.pull.json.error) && same,
      `unchanged=${same}; ${Object.entries(got).map(([k, r]) => `${k} ${r.status} ${r.text.slice(0, 300)}`).join('; ')}`);
  });
  await check('An unreadable project.json is refused to a Designer (Pull, Pull with commits of its own, Pull with pull.rebase, a branch switch): it says so and nothing is changed', async () => {
    const before = treeOf(`projects/${Q}`);
    const got = [];
    const one = async (what, args, was) => {
      const [r] = await designerRpc(Q, [args]);
      got.push([what, REFUSED(Q).test(r.error || ''), await still(Q, was), JSON.stringify(r).slice(0, 200)]);
    };
    await one('pull', pullArgs(Q), before);
    await one('switch', ['checkoutBranch', Q, 'origin/broken'], before);
    writeIn(`projects/${Q}/own.txt`, 'own\n');
    cgit(`projects/${Q}`, 'add own.txt'); cgit(`projects/${Q}`, 'commit -q -m own');
    const own = treeOf(`projects/${Q}`);
    await one('merge', pullArgs(Q), own);
    cgit(`projects/${Q}`, 'config pull.rebase true');
    await one('rebase', pullArgs(Q), own);
    cgit(`projects/${Q}`, 'config --unset pull.rebase');
    return pass(got.every((g) => g[1] && g[2]), got.map((g) => `${g[0]} refused=${g[1]} unchanged=${g[2]} ${g[3]}`).join('; '));
  });
  await check('What the refusal of a switch says to do can be done: a local branch that ends with an unreadable project.json is corrected in the remote, deleted here and taken from there', async () => {
    const W = `projects/${P}`;
    cgit(W, 'branch broken refs/remotes/origin/broken');
    remoteCommit('dev', P, `git checkout -q broken && git reset -q --hard HEAD~1 && git commit -q --allow-empty -m other && git push -q -f origin broken`);
    await api('POST', '/project-fetch', { project: P });
    const no = await api('POST', '/branch-checkout', { project: P, branch: 'broken' });
    const del = await api('POST', '/branch-delete', { project: P, branch: 'broken', force: true });
    const yes = await api('POST', '/branch-checkout', { project: P, branch: 'origin/broken' });
    const on = cgit(W, 'rev-parse --abbrev-ref HEAD');
    const back = await api('POST', '/branch-checkout', { project: P, branch: 'main' });
    return pass(no.status === 409 && REFUSED(P).test(no.json.error) && /choose another one.*in the remote, delete the branch here and switch to the remote's/.test(no.json.error) && ok(del) && ok(yes) && on === 'broken' && ok(back),
      `switch ${no.status} ${no.text.slice(0, 420)}; delete ${del.status} ${del.text.slice(0, 120)}; switch ${yes.status} ${yes.text.slice(0, 160)} on ${on}; back ${back.status}`);
  });
  await check('Two readable project.json files that merge into an unreadable one are refused before anything changes, by the page and to a Designer', async () => {
    const M = `up_merge_${T}`;
    all.push(M);
    // Lines of spaces, each its own length, keep the two changes apart.
    const base = `{\n"title": "${M}"\n \n  \n   \n    \n,"enabled": true\n}\n`;
    await ownProject(M, { 'project.json': base, ...resource('m', 'x = 0') });
    const W = `projects/${M}`;
    writeIn(`${W}/project.json`, base);
    remoteFiles('dev', M, { 'project.json': base.replace('  \n   \n', '  \n,"parent": ""\n   \n'), ...resource('m', 'x = 1') }, 'theirs');
    writeIn(`${W}/project.json`, base.replace(`"title": "${M}"\n`, '').replace(',"enabled"', '"enabled"'));
    cgit(W, 'commit -q -m ours -- project.json');
    await scanProjects();
    const before = treeOf(W);
    const page = await api('POST', '/project-pull', { project: M });
    const [des] = await designerRpc(M, [pullArgs(M)]);
    const same = treeOf(W) === before && (await inGateway(M, 'm')) === 'x = 0\n';
    // Git itself merges the two without a conflict, into text that is no JSON.
    const merged = cgit(W, 'merge-tree --write-tree HEAD refs/remotes/origin/main').split('\n')[0];
    let json = true;
    try { JSON.parse(cgit(W, `show ${merged}:project.json`)); } catch (e) { json = false; }
    asGw(`cd ${DATA}/${W} && git -c safe.directory='*' reset -q --hard HEAD~1`);
    await scanProjects();
    return pass(page.status === 409 && REFUSED(M).test(page.json.error) && REFUSED(M).test(des.error || '') && same && !json,
      `page ${page.status} ${page.text.slice(0, 250)}; Designer ${JSON.stringify(des).slice(0, 200)}; unchanged=${same}; git's merge is JSON=${json}`);
  });
  await check('An unreadable project.json is refused to the runner: a release and a repo update answer a failure with live false or nothing installed, and nothing is changed', async () => {
    await api('POST', '/delivery', { project: S, delivery: 'runner-release' });
    await api('POST', '/delivery', { project: B, delivery: 'runner-repo', branch: 'main' });
    const [s0, b0] = [treeOf(`projects/${S}`), treeOf(`projects/${B}`)];
    const t0 = gwNow();
    const out = path.join(E.STATE_DIR, 'up.zip');
    const z = spawnSync('python3', ['-I', '-c', 'import sys, json, zipfile\nwith zipfile.ZipFile(sys.argv[1], "w") as z:\n    [z.writestr(n, t) for n, t in json.loads(sys.argv[2]).items()]',
      out, JSON.stringify({ 'project.json': BAD, ...resource('m', 'x = 1') })], { encoding: 'utf8' });
    if (z.status !== 0) throw new Error('zip: ' + z.stderr);
    const rel = await call('POST', `${GW}/data/git-config/runner-release?project=${S}&version=1`, fs.readFileSync(out), { ...runner, 'Content-Type': 'application/zip' });
    const upd = await call('POST', `${GW}/data/git-config/runner-sync`, { project: B }, runner);
    const same = [await still(S, s0), await still(B, b0)];
    const ev = (await events()).filter((e) => e.outcome === 'failure' && Date.parse(e.timestamp) >= t0 - 1000);
    const said = [S, B].map((p) => ev.some((e) => e.project === p && REFUSED(p).test(e.message)));
    return pass(rel.status >= 400 && REFUSED(S).test(rel.json.error) && rel.json.installed !== true && upd.status === 500 && upd.json.ok === false && upd.json.live === false
      && REFUSED(B).test(upd.json.result) && same.every(Boolean) && said.every(Boolean),
    `unchanged ${same}; events ${said}; release ${rel.status} ${rel.text.slice(0, 300)}; update ${upd.status} ${upd.text.slice(0, 300)}`);
  });
  await check('An unreadable project.json is refused to the sync timer: an event says so, on its own, and nothing is changed', async () => {
    const before = treeOf(`projects/${C}`);
    const t0 = gwNow();
    const bad = [];
    for (const delivery of ['sync-pull', 'sync-replace']) {
      const t = gwNow();
      await api('POST', '/delivery', { project: C, delivery, branch: 'main', intervalSeconds: 30 });
      const ev = await until(async () => (await eventsSince(t, 'sync')).find((e) => e.project === C && e.outcome === 'failure' && REFUSED(C).test(e.message)), 90000, 2000);
      const same = await still(C, before);
      if (!ev || !same) bad.push(`${delivery}: event ${ev ? 'yes' : 'none'}, unchanged ${same}`);
    }
    await api('POST', '/delivery', { project: C, delivery: 'off' });
    return pass(!bad.length, `${bad.join('; ')} events ${JSON.stringify((await eventsSince(t0, 'sync')).filter((e) => e.project === C).map((e) => e.message)).slice(0, 400)}`);
  });
  await check('An unreadable project.json is refused to a delivery that would also switch branch (Sync - pull and Sync - replace): still on its branch, no branch made, nothing changed', async () => {
    const before = treeOf(`projects/${C}`);
    const bad = [];
    for (const delivery of ['sync-pull', 'sync-replace']) {
      await api('POST', '/delivery', { project: C, delivery, branch: 'broken', intervalSeconds: 3600 });
      const r = await api('POST', '/sync-now', { project: C });
      const same = await still(C, before);
      if (!REFUSED(C).test(r.text) || !same) bad.push(`${delivery}: ${r.status} ${r.text.slice(0, 300)}, unchanged ${same}, on ${cgit(`projects/${C}`, 'rev-parse --abbrev-ref HEAD')}`);
    }
    await api('POST', '/delivery', { project: C, delivery: 'off' });
    return pass(!bad.length, bad.join('; '));
  });
  const named = ['src', 'dst', 'own', 'oth', 'git'].map((n) => `nm_${n}_${T}`);
  const kept = [];
  await check('Ignition\'s own export of a project with a % in names goes live: released into another project and into its own, each folder in the form Ignition stores, and another project\'s Pull is live after it; a zip with both forms of a name is refused', async () => {
    const [SRC, DST, , OTH] = named;
    for (const p of [SRC, DST, OTH]) await ownProject(p, { 'project.json': PJ(p), ...resource('m', 'x = 0') });
    remoteCommit('dev', SRC, `${loadPercent('v = 7', 'Load %25')} && ${loadPercent('v = 8', '50%25/in %25')} && git add -A && git commit -qm names`);
    const src = await api('POST', '/project-pull', { project: SRC });
    const zip = path.join(E.STATE_DIR, 'export.zip');
    const has = await exportTo(SRC, zip);
    const raw = has.includes(`${RDIR}/Load %/code.py`);
    const release = (p, f) => call('POST', `${GW}/data/git-config/runner-release?project=${p}&version=1`, fs.readFileSync(f), { ...runner, 'Content-Type': 'application/zip' });
    const bad = [];
    for (const p of [DST, SRC]) {
      await api('POST', '/delivery', { project: p, delivery: 'runner-release' });
      for (const n of ['', ' again']) {
        const r = await release(p, zip);
        const runs = [await inGateway(p, 'Load %'), await inGateway(p, '50%/in %')].join('');
        const onDisk = asGwScript(`cd ${DATA}/projects/${p}/${RDIR}; find . -type d | sort | tr '\\n' ,`).trim();
        if (r.status !== 200 || r.json.live !== true || runs !== 'v = 7\nv = 8\n' || onDisk !== '.,./50%25,./50%25/in %25,./Load %25,./m,') bad.push(`${p}${n}: ${r.status} ${r.text.slice(0, 260)} runs ${JSON.stringify(runs)} on disk ${onDisk}`);
      }
      remoteFiles('dev', OTH, resource('m', `x = ${p}`), 'next');
      const o = await api('POST', '/project-pull', { project: OTH });
      if (!ok(o) || o.json.live === false || (await inGateway(OTH, 'm')) !== `x = ${p}\n`) bad.push(`another project after ${p}: ${o.text.slice(0, 300)}`);
    }
    const both = path.join(E.STATE_DIR, 'both.zip');
    spawnSync('python3', ['-I', '-c', 'import sys, shutil, zipfile\nshutil.copy(sys.argv[1], sys.argv[2])\nwith zipfile.ZipFile(sys.argv[2], "a") as z: z.writestr(sys.argv[3], "v = 9")', zip, both, `${RDIR}/Load %25/code.py`]);
    const before = treeOf(`projects/${DST}`);
    const two = await release(DST, both);
    if (two.status !== 400 || !/has both the folder ignition\/script-python\/Load % and Load %25/.test(two.json.error) || treeOf(`projects/${DST}`) !== before) bad.push(`both forms: ${two.status} ${two.text.slice(0, 260)}`);
    for (const p of [DST, SRC]) kept.push([p, 'Load %', 'v = 7\n'], [p, '50%/in %', 'v = 8\n']);
    return pass(ok(src) && raw && !bad.length, `export has Load %=${raw}; ${bad.join('; ')}`);
  });
  await check('A folder with such a name already on disk: a Pull of another project is not said to be live, twice, and names the project, the folder and the name it should have; a release that replaces it goes live, and the next Pull too', async () => {
    const [, , OWN, OTH] = named;
    await ownProject(OWN, { 'project.json': PJ(OWN), ...resource('m', 'x = 0') });
    await api('POST', '/delivery', { project: OWN, delivery: 'runner-release' });
    asGwScript(`cd ${DATA}/projects/${OWN} && ${loadPercent('v = 1')}`);
    remoteFiles('dev', OTH, resource('m', 'x = held'), 'held');
    const said = [await api('POST', '/project-pull', { project: OTH }), await api('POST', '/project-pull', { project: OTH })];
    const WHY = `Ignition loads no project while ${OWN} has the folder ${RDIR}/Load %, whose name it cannot read, and does not start with it either. Rename it to Load %25`;
    const not = said.every((r) => ok(r) && r.json.live === false && r.json.note.includes(WHY));
    const rel = await call('POST', `${GW}/data/git-config/runner-release?project=${OWN}&version=1`, fs.readFileSync(path.join(E.STATE_DIR, 'export.zip')), { ...runner, 'Content-Type': 'application/zip' });
    const then = await api('POST', '/project-pull', { project: OTH });
    const runs = [await inGateway(OWN, 'Load %'), await inGateway(OTH, 'm')].join('');
    kept.push([OWN, 'Load %', 'v = 7\n'], [OTH, 'm', 'x = held\n']);
    return pass(not && rel.status === 200 && rel.json.live === true && ok(then) && then.json.live !== false && runs === 'v = 7\nx = held\n',
      `${said.map((r) => `${r.status} ${r.text.slice(0, 420)}`).join('; ')}; release ${rel.status} ${rel.text.slice(0, 200)}; then ${then.text.slice(0, 160)}; runs ${JSON.stringify(runs)}`);
  });
  await check('A folder whose name Ignition cannot decode is refused by every way in from git, named with its project and nothing changed: the page (Pull, Pull and resolve, a switch, a reset, a cherry-pick, a link, Add from repository), a Designer (Pull, with commits of its own, with pull.rebase, a switch), a runner repo update, and a delivery (pull and replace, also to another branch); renamed in the remote as the refusal says, it goes live', async () => {
    const G = named[4];
    const W = `projects/${G}`;
    await ownProject(G, { 'project.json': PJ(G), ...resource('m', 'x = 0') });
    remoteCommit('dev', G, `git checkout -q -b named && ${loadPercent('v = 2')} && git add -A && git commit -qm branch && git push -q origin named`);
    remoteCommit('dev', G, `${loadPercent('v = 1')} && git add -A && git commit -qm percent`);
    await api('POST', '/project-fetch', { project: G });
    let before = treeOf(W);
    const bad = [];
    const one = async (what, text) => { if (!NAMED(G).test(text || '') || !/ame that folder to Load %25/.test(text || '') || !(await still(G, before))) bad.push(`${what}: ${String(text).slice(0, 300)} unchanged=${treeOf(W) === before}`); };
    const tip = cgit(W, 'rev-parse refs/remotes/origin/main');
    await one('pull', (await api('POST', '/project-pull', { project: G })).json.error);
    await one('pull and resolve', (await api('POST', '/project-pull', { project: G, resolve: true })).json.error);
    await one('switch', (await api('POST', '/branch-checkout', { project: G, branch: 'origin/named' })).json.error);
    await one('reset', (await api('POST', '/reset', { project: G, sha: tip, mode: 'hard' })).json.error);
    await one('cherry-pick', (await api('POST', '/cherry-pick', { project: G, sha: tip })).json.error);
    const des = async (args) => (await designerRpc(G, [args]))[0].error;
    await one('Designer pull', await des(pullArgs(G)));
    await one('Designer switch', await des(['checkoutBranch', G, 'origin/named']));
    await api('POST', '/delivery', { project: G, delivery: 'runner-repo', branch: 'main' });
    await one('runner', (await call('POST', `${GW}/data/git-config/runner-sync`, { project: G }, runner)).text.replace(/\\n/g, '\n'));
    for (const delivery of ['sync-pull', 'sync-replace']) {
      for (const branch of ['main', 'named']) {
        await api('POST', '/delivery', { project: G, delivery, branch, intervalSeconds: 3600 });
        await one(`${delivery} ${branch}`, (await api('POST', '/sync-now', { project: G })).text.replace(/\\n/g, '\n'));
      }
    }
    await api('POST', '/delivery', { project: G, delivery: 'off' });
    writeIn(`${W}/own.txt`, 'own\n');
    cgit(W, 'add own.txt'); cgit(W, 'commit -q -m own');
    before = treeOf(W);
    await one('merge', (await api('POST', '/project-pull', { project: G })).json.error);
    await one('Designer merge', await des(pullArgs(G)));
    cgit(W, 'config pull.rebase true');
    await one('Designer rebase', await des(pullArgs(G)));
    cgit(W, 'config --unset pull.rebase');
    // A project that is not linked yet keeps its folder without a repository; one added is not made.
    const LN = `nm_link_${T}`;
    named.push(LN, `nm_add_${T}`);
    asGw(`mkdir -p ${DATA}/projects/${LN}`);
    writeIn(`projects/${LN}/project.json`, PJ(LN));
    await until(async () => { await plat('POST', '/scan/projects'); return (await titleOf(LN)) === LN; }, 30000, 1000);
    const link = await api('POST', '/project-init', { project: LN, url: `${SRV.dev}/${G}.git`, httpsCredentialId: credId.writer, branch: 'main' });
    const add = await api('POST', '/project-add', { name: `nm_add_${T}`, url: `${SRV.dev}/${G}.git`, httpsCredentialId: credId.writer, branch: 'main' });
    const left = asGwScript(`cd ${DATA}/projects; ls -A ${LN} | tr '\\n' ,; ls -d nm_add_${T} 2>/dev/null || true`).trim();
    if (!NAMED(LN).test(link.json.error) || !NAMED(`nm_add_${T}`).test(add.json.error) || left !== 'project.json,') bad.push(`link ${link.status} ${link.text.slice(0, 260)}; add ${add.status} ${add.text.slice(0, 260)}; left ${left}`);
    remoteCommit('dev', G, `git mv "${RDIR}/Load %" "${RDIR}/Load %25" && git commit -qm renamed`);
    const then = await api('POST', '/project-pull', { project: G });
    const runs = await inGateway(G, 'Load %');
    kept.push([G, 'Load %', 'v = 1\n']);
    return pass(!bad.length && ok(then) && then.json.live !== false && runs === 'v = 1\n', `${bad.join('; ')}; then ${then.status} ${then.text.slice(0, 200)} runs ${JSON.stringify(runs)}`);
  });
  await check('After every one of those refusals the gateway restarts, with each project as it was; put right in the remote, the next Pull brings it in', async () => {
    rsh(`docker restart ${E.CONTAINER} >/dev/null`);
    const status = () => (spawnSync('curl', ['-s', '-m3', GW + '/StatusPing'], { encoding: 'utf8' }).stdout || '');
    const state = await until(async () => { const x = status(); return /RUNNING|FAULTED/.test(x) ? x : null; }, 300000, 3000);
    if (!/RUNNING/.test(state || '')) {
      // The files as the remote had them first, so that the rest of the suite has a gateway.
      for (const p of all) writeIn(`projects/${p}/project.json`, PJ(p));
      asGw(`rm -rf ${named.map((p) => `${DATA}/projects/${p}`).join(' ')}`);
      await bounce();
      return pass(false, `the gateway did not start: ${(state || 'no answer').slice(0, 300)}`);
    }
    await bounce();
    const then = [];
    for (const p of all) then.push(`${await titleOf(p)} ${await inGateway(p, 'm')}`);
    const lost = [];
    for (const [p, name, text] of kept) if ((await inGateway(p, name)) !== text) lost.push(`${p} ${name}`);
    for (const p of [P, Q, B, C]) remoteFiles('dev', p, { 'project.json': PJ(`${p} fixed`) }, 'mended');
    const pulled = [];
    for (const p of [P, Q, B, C]) {
      const r = p === Q ? (await designerRpc(Q, [pullArgs(Q)]))[0] : await api('POST', '/project-pull', { project: p });
      pulled.push((p === Q ? r.value === true : ok(r)) && (await titleOf(p)) === `${p} fixed` && (await inGateway(p, 'm')) === 'x = 1\n');
    }
    return pass(then.every((x, i) => x === `${all[i]} x = 0\n`) && !lost.length && kept.length === 7 && pulled.every(Boolean), `after the restart ${JSON.stringify(then)}; not running ${lost} of ${kept.length}; then pulled ${pulled}`);
  });
  await dropProjects([...all, ...named]);
}
// op while the git server holds it at file (hold-<repo>: its first fetch; hold-push-<repo>: the push itself);
// meanwhile() runs once it is held, and the hold ends when that has answered. sending, for a push: the
// repository as /uncommitted names it, whose head must be on its way first (the check of a credential asks
// the server the same questions as a push, so a held request alone may be the check's).
async function whileHeld(file, op, meanwhile, sending) {
  const n = logLines().length;
  srv(`touch ${D}/${file}`);
  let done = null, held = false, got, going;
  try {
    going = op().then((r) => { done = r; }, (e) => { done = { status: 0, text: e.message, json: {} }; });
    held = !!await until(async () => logLines().slice(n).some((l) => l.includes(' HOLD ')), 20000, 200);
    if (sending) held = !!await until(async () => (await api('GET', `/uncommitted?${sending}`)).json.head.pushing, 20000, 200) && held;
    got = await meanwhile();
    held = held && !done;
  } finally { srv(`rm -f ${D}/${file}`); }
  await going;
  return { held, done, got };
}
// A push, and what may not happen to the commit it sends. rel: the repository's folder; body: how the page
// names it; bareName its repository on dev; push the push; designer the project a Designer has open there.
async function amendAndUndoDuring(rel, body, bareName, hold, push, designer) {
  const T = Date.now().toString(36).slice(-6);
  const f = `${body.project ? '' : 'config/'}inflight-${T}.txt`;
  // The auto-commit's commits would move HEAD.
  if (rel === '.') await api('POST', '/commit-hold', { repo: 'config' });
  // In Combined the page names a project's file from the project's folder.
  writeIn(`${body.project ? `projects/${body.project}/` : ''}${f}`, 'one\n');
  const c = await api('POST', '/commit-changes', { ...body, paths: [f], message: `in flight ${T}` });
  const sha = c.json.sha;
  const qs = body.project ? `project=${body.project}` : 'repo=config';
  const r = await whileHeld(hold, push, async () => ({
    list: (await api('GET', `/uncommitted?${qs}`)).json.head,
    amend: await api('POST', '/commit-changes', { ...body, paths: [], message: 'amended by the page', amend: true }),
    undo: await api('POST', '/undo', body),
    reset: await api('POST', '/reset', { ...body, sha: cgit(rel, `rev-parse ${sha}~1`), mode: 'soft' }),
    designer: (await designerRpc(designer, [amendArgs(designer)]))[0],
    head: cgit(rel, 'rev-parse HEAD'),
  }), qs);
  const g = r.got;
  const sent = bareRev('dev', bareName, 'refs/heads/main');
  const after = await api('POST', '/undo', body);
  const said = [g.amend, g.undo, g.reset].every((x) => x.status === 409 && /being pushed/.test(x.json.error || '')) && /being pushed/.test(g.designer.error || '');
  const pushed = r.done.value === undefined ? ok(r.done) : r.done.value === true;
  return pass(ok(c) && r.held && said && g.list.pushing === true && g.head === sha && pushed && sent === sha && after.status === 409 && /already on origin/.test(after.json.error || ''),
  `commit ${c.status}; held=${r.held}; meanwhile amend ${g.amend.status} ${g.amend.text.slice(0, 120)} undo ${g.undo.status} ${g.undo.text.slice(0, 120)} reset ${g.reset.status} ${g.reset.text.slice(0, 120)} Designer ${JSON.stringify(g.designer).slice(0, 140)} listed ${JSON.stringify(g.list).slice(0, 120)}; HEAD ${g.head.slice(0, 7)} want ${String(sha).slice(0, 7)}; push ${JSON.stringify(r.done).slice(0, 140)} sent ${sent.slice(0, 7)}; undo after ${after.status} ${after.text.slice(0, 100)}`);
}

async function meanwhileSeparate() {
  const T = Date.now().toString(36).slice(-5);
  const [P, Q, S] = [`mw_p_${T}`, `mw_q_${T}`, `mw_s_${T}`];
  const made = [P, Q, S];
  for (const p of made) await ownProject(p, { 'project.json': PJ(`${p} 0`), ...resource('m', 'x = 0') });
  const R = `projects/${P}`;
  await check('A commit cannot be amended, undone or reset away while the page\'s Push sends it (Separate), by the page or by a Designer: each says it is being pushed, and the remote gets it as it was', async () =>
    amendAndUndoDuring(R, { project: P }, P, `hold-${P}`, () => api('POST', '/project-push', { project: P }), P));
  await check('A commit cannot be amended, undone or reset away while a Designer\'s Push sends it (Separate), by the page or by a Designer: each says it is being pushed, and the remote gets it as it was', async () => {
    const r = await amendAndUndoDuring(R, { project: P }, P, `hold-push-${P}`, async () => (await designerRpc(P, [['push', P, 'admin', 'origin', false, false, false]]))[0], P);
    // The Designer's push moves the tracking ref itself: the page then says it is on the remote.
    const tracked = cgit(R, 'rev-parse refs/remotes/origin/main') === cgit(R, 'rev-parse HEAD');
    return pass(r.pass && tracked, `tracking ref moved=${tracked}; ${r.detail}`);
  });
  await check('A project\'s remote changed, then removed, while the page\'s Push runs (Separate) is not put back, no tracking ref or upstream of the old one is written, and the event names the one it went to', async () => {
    const conf = (k) => cgit(R, `config --get-all ${k} || true`);
    const commit = (n) => { writeIn(`${R}/rm-${n}.txt`, `${n}\n`); cgit(R, `add rm-${n}.txt`); cgit(R, `commit -qm rm-${n}`); };
    const refs = () => cgit(R, "for-each-ref --format='%(refname)' refs/remotes/");
    commit('a');
    const sentA = cgit(R, 'rev-parse HEAD');
    const t0 = gwNow();
    const other = `${SRV.dev}/${Q}.git`;
    const q0 = bareRev('dev', Q, 'refs/heads/main');
    const a = await whileHeld(`hold-${P}`, () => api('POST', '/project-push', { project: P }), () => api('POST', '/project-remote', { project: P, url: other }), `project=${P}`);
    const changed = { url: conf('remote.origin.url'), refs: refs(), got: bareRev('dev', Q, 'refs/heads/main') === q0, arrived: bareRev('dev', P, 'refs/heads/main') === cgit(R, 'rev-parse HEAD') };
    const ev = (await eventsSince(t0, 'push')).find((e) => e.project === P) || {};
    await api('POST', '/project-remote', { project: P, url: `${SRV.dev}/${P}.git` });
    commit('b');
    const b = await whileHeld(`hold-${P}`, () => api('POST', '/project-push', { project: P }), async () => {
      cgit(R, 'config --remove-section branch.main');
      return (await designerRpc(P, [['removeRemote', P, 'origin', 'admin']]))[0];
    }, `project=${P}`);
    const removed = { url: conf('remote.origin.url'), up: conf('branch.main.remote'), refs: refs() };
    await designerRpc(P, [['addRemote', P, 'origin', `${SRV.dev}/${P}.git`, 'admin']]);
    await api('POST', '/project-credential', { project: P, remoteName: 'origin', httpsCredentialId: credId.writer });
    return pass(a.held && ok(a.got) && ok(a.done) && ev.outcome === 'success' && ev.commit === sentA && (ev.remote || '').endsWith(`/${P}.git`) && changed.url === other && changed.refs === '' && changed.got && changed.arrived && b.held && b.got.value === true && ok(b.done) && !removed.url && !removed.up && !removed.refs,
      `held ${a.held} ${b.held}; changed: save ${a.got.status} push ${a.done.status} ${a.done.text.slice(0, 120)} now ${JSON.stringify(changed)}, event ${ev.remote} ${ev.commit} sent ${sentA}; removed: ${JSON.stringify(b.got)} push ${b.done.status} ${b.done.text.slice(0, 120)} now ${JSON.stringify(removed)}`);
  });
  await check('While a project scan is held up, a Pull, a Designer\'s Pull, a runner release and a runner repo update each say the files are in place and the gateway is still reading its projects, never plain success; the release and the update fail their step with live false; once the scan ends all of it is live by itself', async () => {
    const B = `mw_b_${T}`;
    made.push(B);
    await ownProject(B, { 'project.json': PJ(`${B} 0`), ...resource('m', 'x = 0') });
    await api('POST', '/delivery', { project: S, delivery: 'runner-release' });
    await api('POST', '/delivery', { project: B, delivery: 'runner-repo', branch: 'main' });
    for (const p of [P, Q, B]) remoteFiles('dev', p, resource('m', 'x = 1'), 'one');
    const out = path.join(E.STATE_DIR, 'mw.zip');
    const z = spawnSync('python3', ['-I', '-c', 'import sys, json, zipfile\nwith zipfile.ZipFile(sys.argv[1], "w") as z:\n    [z.writestr(n, t) for n, t in json.loads(sys.argv[2]).items()]',
      out, JSON.stringify({ 'project.json': PJ(`${S} 9`), ...resource('m', 'x = 9') })], { encoding: 'utf8' });
    if (z.status !== 0) throw new Error('zip: ' + z.stderr);
    // A project whose file never answers, as slow or hung storage: the scan reads every project, and waits here.
    const stuck = `${DATA}/projects/mw_stuck_${T}`;
    asGw(`mkdir -p ${stuck}/${RDIR}/p && mkfifo ${stuck}/${RDIR}/p/code.py`);
    writeIn(`projects/mw_stuck_${T}/${RDIR}/p/resource.json`, RES_JSON);
    writeIn(`projects/mw_stuck_${T}/project.json`, PJ('stuck'));
    if (!E.RUNNER_TOKEN) E.RUNNER_TOKEN = (await api('POST', '/runner', { enabled: true, generateToken: true })).json.token;
    const runner = { Authorization: 'Bearer ' + E.RUNNER_TOKEN };
    const t0 = gwNow();
    let page, des, rel, upd, again, before;
    try {
      [page, des, rel, upd] = await Promise.all([api('POST', '/project-pull', { project: P }),
        designerRpc(Q, [pullArgs(Q), ['takeLoadNote', Q], ['takeLoadNote', Q]]),
        call('POST', `${GW}/data/git-config/runner-release?project=${S}&version=9`, fs.readFileSync(out), { ...runner, 'Content-Type': 'application/zip' }),
        call('POST', `${GW}/data/git-config/runner-sync`, { project: B }, runner)]);
      // As a workflow's retry: nothing is new, and nothing is live either.
      again = await call('POST', `${GW}/data/git-config/runner-sync`, { project: B }, runner);
      before = await Promise.all([P, Q, S, B].map((p) => inGateway(p, 'm')));
    } finally {
      // Whoever reads the pipe gets an end of file; without the folder the next scan meets nothing.
      asGw(`mv ${stuck} /tmp/mw_stuck_${T}; for i in 1 2 3; do timeout 2 sh -c 'echo x > /tmp/mw_stuck_${T}/${RDIR}/p/code.py' || true; done; rm -rf /tmp/mw_stuck_${T}`);
    }
    const want = ['x = 1\n', 'x = 1\n', 'x = 9\n', 'x = 1\n'].join();
    let live;
    const all = await until(async () => { live = await Promise.all([P, Q, S, B].map((p) => inGateway(p, 'm'))); return live.join() === want; }, 30000, 1000);
    const READING = /files are in place, but the gateway is still reading its projects/;
    const warned = (await events()).filter((e) => e.outcome === 'warning' && Date.parse(e.timestamp) >= t0 - 1000 && READING.test(e.message));
    const release = warned.find((e) => e.type === 'release');
    const audit = { page: ok(page) && page.json.live === false && READING.test(page.json.note), designer: des[0].value === true && READING.test(des[1].value) && des[2].value === '',
      release: rel.status === 500 && rel.json.ok === false && rel.json.installed === true && rel.json.live === false && READING.test(rel.json.error),
      update: upd.status === 500 && upd.json.ok === false && upd.json.live === false && READING.test(upd.json.error),
      again: again.status === 500 && again.json.ok === false && again.json.live === false && READING.test(again.json.error) };
    return pass(Object.values(audit).every(Boolean) && before.join() === ['x = 0\n', 'x = 0\n', 'x = 0\n', 'x = 0\n'].join() && release && [P, Q, B].every((p) => warned.some((e) => e.type === 'load' && e.project === p)) && all,
      `${JSON.stringify(audit)}; page ${page.status} ${page.text.slice(0, 260)}; Designer ${JSON.stringify(des).slice(0, 260)}; release ${rel.status} ${rel.text.slice(0, 260)}; update ${upd.status} ${upd.text.slice(0, 200)}; in the gateway then ${JSON.stringify(before)}, after ${JSON.stringify(live)}; events ${warned.map((e) => `${e.type} ${e.project}`)}`);
  });
  await check('With a project scan held up, a Pull that only removes a resource is not said to be live while the gateway still has it, nor one that only adds a resource whose name Ignition runs but would not take for a new one; the same Pulls again neither; once the scan ends both are live', async () => {
    const [U, V] = [`mw_hu_${T}`, `mw_hv_${T}`];
    made.push(U, V);
    await ownProject(U, { 'project.json': PJ(U), ...resource('m', 'x = 0'), ...resource('gone', 'x = 5') });
    await ownProject(V, { 'project.json': PJ(V), ...resource('m', 'x = 0') });
    remoteCommit('dev', U, `git rm -rq ${RDIR}/gone && git commit -qm gone`);
    remoteCommit('dev', V, `${loadPercent('x = 6', 'a%3ab')} && git add -A && git commit -qm colon`);
    const had = await inGateway(U, 'gone');
    const stuck = `${DATA}/projects/mw_stuck_${T}`;
    let got, before;
    try {
      asGw(`mkdir -p ${stuck}/${RDIR}/p && mkfifo ${stuck}/${RDIR}/p/code.py`);
      writeIn(`projects/mw_stuck_${T}/${RDIR}/p/resource.json`, RES_JSON);
      writeIn(`projects/mw_stuck_${T}/project.json`, PJ('stuck'));
      got = await Promise.all([U, V].map((p) => api('POST', '/project-pull', { project: p })));
      got.push(...await Promise.all([U, V].map((p) => api('POST', '/project-pull', { project: p }))));
      before = await inGateway(U, 'gone');
    } finally {
      asGw(`mv ${stuck} /tmp/mw_stuck_${T}; for i in 1 2 3; do timeout 2 sh -c 'echo x > /tmp/mw_stuck_${T}/${RDIR}/p/code.py' || true; done; rm -rf /tmp/mw_stuck_${T}`);
    }
    const READING = /files are in place, but the gateway is still reading its projects/;
    const gone = await until(async () => (await inGateway(U, 'gone')) !== 'x = 5\n', 30000, 1000);
    const then = await Promise.all([U, V].map((p) => api('POST', '/project-pull', { project: p })));
    return pass(had === 'x = 5\n' && before === 'x = 5\n' && got.every((r) => ok(r) && r.json.live === false && READING.test(r.json.note)) && gone && then.every((r) => ok(r) && r.json.live !== false),
      `had ${JSON.stringify(had)}, held ${JSON.stringify(before)}; ${got.map((r) => `${r.status} ${r.text.slice(0, 200)}`).join('; ')}; gone ${!!gone}; then ${then.map((r) => r.text.slice(0, 160)).join('; ')}`);
  });
  await check('A release and a runner repo update that are live say so: live true, ok true, and the gateway runs what each brought', async () => {
    const runner = { Authorization: 'Bearer ' + E.RUNNER_TOKEN };
    const rel = await call('POST', `${GW}/data/git-config/runner-release?project=${S}&version=10`, fs.readFileSync(path.join(E.STATE_DIR, 'mw.zip')), { ...runner, 'Content-Type': 'application/zip' });
    remoteFiles('dev', made[3], resource('m', 'x = 3'), 'three');
    const upd = await call('POST', `${GW}/data/git-config/runner-sync`, { project: made[3] }, runner);
    const runs = [await inGateway(S, 'm'), await inGateway(made[3], 'm')].join('');
    return pass(ok(rel) && rel.json.ok === true && rel.json.live === true && ok(upd) && upd.json.ok === true && upd.json.live === true && !upd.json.error && runs === 'x = 9\nx = 3\n',
      `release ${rel.status} ${rel.text.slice(0, 200)}; update ${upd.status} ${upd.text.slice(0, 200)}; the gateway runs ${JSON.stringify(runs)}`);
  });
  await check('A project with every character Ignition encodes in a name, a name it takes for none, and JSON that is not UTF-8 is live when it is: Pull, a Pull with nothing new, a Designer\'s Pull, a release and a runner repo update, each sent twice; a resource of such a name that a Pull removes is gone', async () => {
    const N = `mw_enc_${T}`;
    made.push(N);
    await ownProject(N, { 'project.json': PJ(N), ...resource('m', 'x = 0') });
    const names = ['Load %25', 'a%22b', 'a%2ab', 'a%2fb', 'c%2Fd', 'a%3ab', 'a%3cb', 'a%3eb', 'a%3fb', 'a%5cb', 'a%7cb', '50%25/in a folder', '100 %25 %2525', '.hidden', 'Grün'];
    const put = names.map((n) => `mkdir -p "${RDIR}/${n}" && echo "v = 1" > "${RDIR}/${n}/code.py" && echo ${b64(RES_JSON)} | base64 -d > "${RDIR}/${n}/resource.json"`).join(' && ');
    // Latin-1, as an editor outside Ignition may write it.
    const latin = (text) => Buffer.from(text, 'latin1').toString('base64');
    const pj = `echo ${latin(JSON.stringify({ title: N, description: 'f\u00fcr', enabled: true, inheritable: false }))} | base64 -d > project.json`;
    const rj = `mkdir -p "${RDIR}/latin" && echo "v = 1" > "${RDIR}/latin/code.py" && echo ${latin(RES_JSON.replace('"attributes":{}', '"attributes":{"note":"f\u00fcr"}'))} | base64 -d > "${RDIR}/latin/resource.json"`;
    remoteCommit('dev', N, `${put} && ${pj} && ${rj} && git add -A && git commit -qm names`);
    const bad = [];
    const live = (what, r, runs) => { if (!ok(r) || r.json.live === false || r.json.note) bad.push(`${what} ${r.status} ${r.text.slice(0, 260)}`); if (runs !== undefined) bad.push(...runs); };
    const at = async (v) => { const x = await inGateway(N, 'm'); return x === `x = ${v}\n` ? undefined : [`m is ${x}, want ${v}`]; };
    live('Pull', await api('POST', '/project-pull', { project: N }), await at(0));
    const shown = [await inGateway(N, 'Load %'), await inGateway(N, '50%/in a folder'), await inGateway(N, 'latin')];
    if (shown.join('') !== 'v = 1\n'.repeat(3)) bad.push(`the gateway runs ${JSON.stringify(shown)}`);
    live('Pull again', await api('POST', '/project-pull', { project: N }));
    remoteFiles('dev', N, resource('m', 'x = 1'), 'one');
    const des = await designerRpc(N, [pullArgs(N), ['takeLoadNote', N]]);
    if (des[0].value !== true || des[1].value || await at(1)) bad.push(`Designer ${JSON.stringify(des).slice(0, 300)}`);
    const runner = { Authorization: 'Bearer ' + E.RUNNER_TOKEN };
    await api('POST', '/delivery', { project: N, delivery: 'runner-repo', branch: 'main' });
    remoteFiles('dev', N, resource('m', 'x = 2'), 'two');
    for (const n of ['', ' again']) live(`update${n}`, await call('POST', `${GW}/data/git-config/runner-sync`, { project: N }, runner), await at(2));
    remoteCommit('dev', N, `git rm -rq "${RDIR}/Load %25" && git commit -qm gone`);
    live('update that removes', await call('POST', `${GW}/data/git-config/runner-sync`, { project: N }, runner));
    if ((await inGateway(N, 'Load %')) === 'v = 1\n') bad.push('Load % is still there');
    await api('POST', '/delivery', { project: N, delivery: 'runner-release' });
    const zip = path.join(E.STATE_DIR, 'enc.zip');
    srv(`W=$(mktemp -d) && git clone -q ${D}/dev/${N}.git $W/r && cd $W/r && rm -rf .git "${RDIR}/Gr"* && echo 'x = 3' > ${RDIR}/m/code.py && rm -f /tmp/enc.zip && python3 -c "import shutil; shutil.make_archive('/tmp/enc', 'zip', '.')" && rm -rf $W`);
    fs.writeFileSync(zip, Buffer.from(srv('base64 -w0 /tmp/enc.zip && rm /tmp/enc.zip'), 'base64'));
    for (const n of ['', ' again']) live(`release${n}`, await call('POST', `${GW}/data/git-config/runner-release?project=${N}&version=1`, fs.readFileSync(zip), { ...runner, 'Content-Type': 'application/zip' }), await at(3));
    return pass(!bad.length, bad.join('; '));
  });
  await check('While the project.json of another project cannot be read, Ignition loads none: a Pull, a Designer\'s Pull, a release, a repo update and the same update sent again each name that project and never say live; once it is put right, the next of each is live', async () => {
    const [X, B] = [`mw_x_${T}`, made[3]];
    made.push(X);
    const runner = { Authorization: 'Bearer ' + E.RUNNER_TOKEN };
    asGw(`mkdir -p ${DATA}/projects/${X}`);
    writeIn(`projects/${X}/project.json`, '{"title":"T","parent":5,"enabled":1}');
    for (const p of [P, Q, B]) remoteFiles('dev', p, resource('m', 'x = 4'), 'four');
    const release = () => call('POST', `${GW}/data/git-config/runner-release?project=${S}&version=12`, fs.readFileSync(path.join(E.STATE_DIR, 'mw4.zip')), { ...runner, 'Content-Type': 'application/zip' });
    const z = spawnSync('python3', ['-I', '-c', 'import sys, json, zipfile\nwith zipfile.ZipFile(sys.argv[1], "w") as z:\n    [z.writestr(n, t) for n, t in json.loads(sys.argv[2]).items()]',
      path.join(E.STATE_DIR, 'mw4.zip'), JSON.stringify({ 'project.json': PJ(`${S} 4`), ...resource('m', 'x = 4') })], { encoding: 'utf8' });
    if (z.status !== 0) throw new Error('zip: ' + z.stderr);
    const before = (await Promise.all([P, Q, S, B].map((p) => inGateway(p, 'm')))).join('');
    const update = () => call('POST', `${GW}/data/git-config/runner-sync`, { project: B }, runner);
    const WHY = new RegExp(`Ignition loads no project while the project\\.json of ${X} cannot be read`);
    let page, des, rel, upd, again, then;
    try {
      page = await api('POST', '/project-pull', { project: P });
      des = await designerRpc(Q, [pullArgs(Q), ['takeLoadNote', Q]]);
      rel = await release();
      upd = await update();
      again = await update();
      then = (await Promise.all([P, Q, S, B].map((p) => inGateway(p, 'm')))).join('');
    } finally { asGw(`rm -rf ${DATA}/projects/${X}`); }
    const fixed = [await api('POST', '/project-pull', { project: P }), await update(), await release()];
    const [d2, n2] = await designerRpc(Q, [pullArgs(Q), ['takeLoadNote', Q]]);
    const now = (await Promise.all([P, Q, S, B].map((p) => inGateway(p, 'm')))).join('');
    const bad = (r) => r.status === 500 && r.json.ok === false && r.json.live === false && WHY.test(r.json.error);
    return pass(ok(page) && page.json.live === false && WHY.test(page.json.note) && des[0].value === true && WHY.test(des[1].value) && bad(rel) && bad(upd) && bad(again) && then === before
      && ok(fixed[0]) && fixed[0].json.live === undefined && fixed[1].json.live === true && fixed[2].json.live === true && d2.value === true && n2.value === '' && now === 'x = 4\n'.repeat(4),
    `page ${page.status} ${page.text.slice(0, 300)}; Designer ${JSON.stringify(des).slice(0, 250)}; release ${rel.status} ${rel.text.slice(0, 200)}; update ${upd.status} ${upd.text.slice(0, 200)}; again ${again.status} ${again.text.slice(0, 200)}; ran ${JSON.stringify(then)}; fixed ${fixed.map((r) => r.text.slice(0, 100))} ${JSON.stringify(n2)} now ${JSON.stringify(now)}`);
  });
  await check('A project whose project.json on disk was already unreadable: a Pull of something else says that the gateway still runs the version before, by the page and by a Designer, with an event; the next Pull brings the good one in and all of it is live', async () => {
    const t0 = gwNow();
    for (const p of [P, Q]) {
      // By hand on the gateway, as nothing of the module writes one, and in the remote's history too.
      writeIn(`projects/${p}/project.json`, '{ not json\n');
      cgit(`projects/${p}`, 'commit -q -m "broken by hand" -- project.json');
      await api('POST', '/project-push', { project: p });
      remoteFiles('dev', p, resource('m', 'x = 2'), 'two');
    }
    const page = await api('POST', '/project-pull', { project: P });
    const des = await designerRpc(Q, [pullArgs(Q), ['takeLoadNote', Q]]);
    const then = [await inGateway(P, 'm'), await inGateway(Q, 'm'), await titleOf(P)];
    for (const p of [P, Q]) remoteFiles('dev', p, { 'project.json': PJ(`${p} 3`) }, 'mended');
    const ev = (await eventsSince(t0, 'load')).filter((e) => /project\.json cannot be read/.test(e.message)).map((e) => e.project);
    const NOTE = new RegExp(`^${P}'s project\\.json cannot be read \\(.+\\), so the gateway still runs the version before\\..*does not start`);
    // P's file is good now, but Q's still keeps Ignition from loading anything; with both right, the next Pull of P is live.
    const half = await api('POST', '/project-pull', { project: P });
    const fixed = [await api('POST', '/project-pull', { project: Q }), await api('POST', '/project-pull', { project: P })];
    const now = [await inGateway(P, 'm'), await inGateway(Q, 'm'), await titleOf(P)];
    return pass(ok(page) && page.json.changed === true && /^Pulled /.test(page.json.message) && page.json.live === false && NOTE.test(page.json.note)
      && des[0].value === true && /still runs the version before/.test(des[1].value) && then.join() === `x = 4\n,x = 4\n,${P} 0` && ev.includes(P) && ev.includes(Q)
      && half.json.live === false && half.json.note.includes(`the project.json of ${Q} cannot be read`) && fixed.every((r) => ok(r) && r.json.live === undefined) && now.join() === `x = 2\n,x = 2\n,${P} 3`,
    `page ${page.status} ${page.text.slice(0, 400)}; Designer ${JSON.stringify(des).slice(0, 300)}; in the gateway ${JSON.stringify(then)}; events ${ev}; mended ${fixed.map((r) => r.text.slice(0, 120))} ${JSON.stringify(now)}`);
  });
  await check('Folders that hold a resource.json of their own, whose contents Ignition drops, are named in a warning event after a page\'s Pull, a Designer\'s Pull, a link and a release; a folder without one is not', async () => {
    const L = `mw_l_${T}`;
    made.push(L);
    const own = '{"scope":"A","version":1,"restricted":false,"overridable":true,"files":[],"attributes":{}}\n';
    const nested = { ...resource('fold/leaf', 'l = 1'), [`${RDIR}/fold/resource.json`]: own, ...resource('plain/leaf', 'l = 1') };
    const t0 = gwNow();
    await ownProject(L, { 'project.json': PJ(L), ...nested });
    for (const p of [P, Q]) remoteFiles('dev', p, nested, 'folders');
    const page = await api('POST', '/project-pull', { project: P });
    const [des] = await designerRpc(Q, [pullArgs(Q)]);
    const out = path.join(E.STATE_DIR, 'mw-fold.zip');
    spawnSync('python3', ['-I', '-c', 'import sys, json, zipfile\nwith zipfile.ZipFile(sys.argv[1], "w") as z:\n    [z.writestr(n, t) for n, t in json.loads(sys.argv[2]).items()]',
      out, JSON.stringify({ 'project.json': PJ(`${S} 11`), ...nested })]);
    const rel = await call('POST', `${GW}/data/git-config/runner-release?project=${S}&version=11`, fs.readFileSync(out), { Authorization: 'Bearer ' + E.RUNNER_TOKEN, 'Content-Type': 'application/zip' });
    const shown = await Promise.all([P, Q, S, L].map(async (p) => [await inGateway(p, 'fold/leaf'), await inGateway(p, 'plain/leaf')].join('/')));
    const ev = (await eventsSince(t0, 'load')).filter((e) => e.outcome === 'warning' && /does not show what is inside/.test(e.message));
    const named = [P, Q, S, L].map((p) => ev.filter((e) => e.project === p).map((e) => (/of its own: (.*?)\. Delete/.exec(e.message) || [])[1]).join(';'));
    return pass(ok(page) && des.value === true && ok(rel) && shown.every((x) => x === '/l = 1\n' || x === 'null/l = 1\n') && named.every((x) => x === `${RDIR}/fold`),
      `pull ${page.status} Designer ${des.error || des.value} release ${rel.status}; in the gateway (inside the folder/plain) ${JSON.stringify(shown)}; events name ${JSON.stringify(named)}`);
  });
  await check('A pulled change to a project another inherits from is live in the child as the Pull answers: changed, added and deleted, by the page and by a Designer', async () => {
    const [F, K] = [`mw_f_${T}`, `mw_k_${T}`];
    made.push(F, K);
    const bad = [];
    await ownProject(F, { 'project.json': PJ(F, { inheritable: true }), ...resource('shared', 'parent 0'), ...resource('gone0', 'parent') });
    await ownProject(K, { 'project.json': PJ(K, { parent: F }), ...resource('own', 'child') });
    const pulls = { page: async () => { const r = await api('POST', '/project-pull', { project: F }); return ok(r) && r.json.changed; },
      Designer: async () => (await designerRpc(F, [pullArgs(F)]))[0].value === true };
    let n = 0;
    for (const [who, pull] of Object.entries(pulls)) {
      n++;
      remoteCommit('dev', F, `echo 'parent ${n}' > ${RDIR}/shared/code.py; git rm -rq ${RDIR}/gone${n - 1}; mkdir -p ${RDIR}/gone${n}; cp ${RDIR}/shared/* ${RDIR}/gone${n}/; git add -A; git commit -qm "parent ${n}"`);
      const good = await pull();
      const got = (await designerRpc(K, ['shared', `gone${n}`, `gone${n - 1}`, 'own'].map(platRead))).map((x) => x.error || x.value);
      if (!good || JSON.stringify(got) !== JSON.stringify([`parent ${n}\n`, `parent ${n}\n`, null, 'child\n'])) bad.push(`${who}: pull ${good}, the child sees ${JSON.stringify(got)}`);
    }
    return pass(!bad.length, bad.join('; '));
  });
  await check('The Designer\'s Pull follows pull.rebase (Separate), and branch.main.rebase over it: the project\'s own commits go on top with no merge commit; a conflict names the file and changes nothing', async () => {
    cgit(R, 'config pull.rebase true');
    cgit(R, 'config --unset-all branch.main.rebase || true');
    const ours = (name, text) => { for (const [f, t] of Object.entries(resource(name, text))) { asGw(`mkdir -p $(dirname ${DATA}/${R}/${f})`); writeIn(`${R}/${f}`, t); } cgit(R, 'add -A'); cgit(R, `commit -qm "ours ${name} ${text}"`); };
    const pull = async () => (await designerRpc(P, [pullArgs(P)]))[0];
    const tip = remoteFiles('dev', P, resource('t1', 't = 1'), 'theirs 1');
    ours('o1', 'o = 1');
    const a = await pull();
    const rebased = { on: cgit(R, `merge-base --is-ancestor ${tip} HEAD && echo y || echo n`) === 'y', merges: cgit(R, `rev-list --merges ${tip}..HEAD`), last: cgit(R, 'log -1 --format=%s'), live: [await inGateway(P, 't1'), await inGateway(P, 'o1')].join('') };
    remoteFiles('dev', P, resource('m', 'x = 7'), 'theirs 2');
    ours('m', 'x = 8');
    const head = cgit(R, 'rev-parse HEAD');
    const b = await pull();
    const undone = { head: cgit(R, 'rev-parse HEAD') === head, on: cgit(R, 'rev-parse --abbrev-ref HEAD'), dirty: cgit(R, 'status --porcelain'), rebasing: dexec(`ls -d ${DATA}/${R}/.git/rebase-* 2>/dev/null || true`), live: await inGateway(P, 'm') };
    cgit(R, 'reset -q --hard HEAD~1');
    cgit(R, 'config branch.main.rebase false');
    ours('o2', 'o = 2');
    const c = await pull();
    const merged = parentsOf(R, 'HEAD').length;
    cgit(R, 'config --unset pull.rebase');
    return pass(a.value === true && rebased.on && rebased.merges === '' && rebased.last === 'ours o1 o = 1' && rebased.live === 't = 1\no = 1\n' && /set to rebase/.test(b.error || '') && b.error.includes(`${RDIR}/m/code.py`) && /Nothing was changed/.test(b.error)
      && undone.head && undone.on === 'main' && undone.dirty === '' && undone.rebasing === '' && c.value === true && merged === 2,
    `rebase ${JSON.stringify(a)} ${JSON.stringify(rebased)}; conflict ${JSON.stringify(b).slice(0, 300)} ${JSON.stringify(undone)}; branch.main.rebase=false ${JSON.stringify(c)} parents ${merged}`);
  });
  await check('A rebase that conflicts never writes the working files (Separate): one that the remote changed too, saved while the Designer\'s Pull works through 60 commits, keeps the edit', async () => {
    const V = `mw_v_${T}`;
    made.push(V);
    await ownProject(V, { 'project.json': PJ(V), ...resource('m1', 'x = 0'), ...resource('m2', 'y = 0') });
    const W = `projects/${V}`;
    const m2 = `${DATA}/${W}/${RDIR}/m2/code.py`;
    cgit(W, 'config pull.rebase true');
    cgit(W, 'config --unset-all branch.main.rebase || true');
    asGwScript(`cd ${DATA}/${W} && mkdir -p ${RDIR}/w && cp ${RDIR}/m1/resource.json ${RDIR}/w/ && git config user.name t && git config user.email t@example.com && for i in $(seq 60); do echo w = $i > ${RDIR}/w/code.py; git add -A; git commit -qm w$i; done; echo x = 8 > ${RDIR}/m1/code.py; git commit -qam last`);
    remoteFiles('dev', V, { ...resource('m1', 'x = 7'), ...resource('m2', 'y = 7') }, 'theirs');
    const head = cgit(W, 'rev-parse HEAD');
    // Edits m2 the moment the rebase has written the remote's version of it, if it ever does.
    const going = designerRpc(V, [pullArgs(V)]);
    const seen = asGwScript(`for i in $(seq 2000); do grep -q 'y = 7' ${m2} && { echo 'y = MY EDIT' > ${m2}; echo written; break; }; sleep 0.005; done`);
    const [r] = await going;
    const now = { m2: fileIn(`${W}/${RDIR}/m2/code.py`).trim(), head: cgit(W, 'rev-parse HEAD') === head, dirty: cgit(W, 'status --porcelain') };
    return pass(/Nothing was changed/.test(r.error || '') && r.error.includes(`${RDIR}/m1/code.py`) && seen === '' && now.m2 === 'y = 0' && now.head && now.dirty === '',
      `${JSON.stringify(r).slice(0, 300)}; the remote's version on disk meanwhile: ${seen || 'never'}; after ${JSON.stringify(now)}`);
  });
  await check('A push goes to every address of a remote as git does: two addresses both get it, a push address alone gets it, by the page and by a Designer, and the event names them; a new Repository URL on the page leaves that one address; when one address of two fails the other has the commit, which then counts as sent', async () => {
    const [A2, B2, C2] = ['a', 'b', 'c'].map((n) => `mw_ad${n}_${T}`);
    made.push(A2);
    await ownProject(A2, { 'project.json': PJ(A2), ...resource('m', 'x = 0') });
    const W = `projects/${A2}`;
    for (const b of [B2, C2]) srv(`cd ${D}/dev && git clone -q --bare ${A2}.git ${b}.git && git -C ${b}.git config http.receivepack true && chmod -R a+rwX ${b}.git`);
    const at = (b) => bareRev('dev', b, 'refs/heads/main');
    const commit = (n) => { writeIn(`${W}/${n}.txt`, `${n}\n`); cgit(W, `add ${n}.txt`); cgit(W, `commit -qm ${n}`); return cgit(W, 'rev-parse HEAD'); };
    const url = (b) => `${SRV.dev}/${b}.git`;
    const bad = [];
    for (const [who, push] of [['page', async () => ok(await api('POST', '/project-push', { project: A2 }))], ['Designer', async () => (await designerRpc(A2, [['push', A2, 'admin', 'origin', false, false, false]]))[0].value === true]]) {
      cgit(W, `config --replace-all remote.origin.url ${url(A2)}`);
      cgit(W, `config --add remote.origin.url ${url(B2)}`);
      let t0 = gwNow();
      let h = commit(`two-${who}`);
      const two = await push();
      const ev = (await eventsSince(t0, 'push')).find((e) => e.project === A2) || {};
      if (!two || at(A2) !== h || at(B2) !== h || ev.commit !== h || !(ev.remote || '').includes(A2) || !ev.remote.includes(B2)) bad.push(`${who} two addresses: ok=${two} a=${at(A2) === h} b=${at(B2) === h} event ${ev.remote} ${ev.commit === h}`);
      cgit(W, `config --replace-all remote.origin.url ${url(A2)}`);
      cgit(W, `config remote.origin.pushurl ${url(C2)}`);
      t0 = gwNow();
      const was = at(A2);
      h = commit(`pushurl-${who}`);
      const one = await push();
      const ev2 = (await eventsSince(t0, 'push')).find((e) => e.project === A2) || {};
      if (!one || at(C2) !== h || at(A2) !== was || !(ev2.remote || '').includes(C2)) bad.push(`${who} push address: ok=${one} c=${at(C2) === h} a untouched=${at(A2) === was} event ${ev2.remote}`);
      cgit(W, 'config --unset-all remote.origin.pushurl');
      await api('POST', '/project-push', { project: A2 });
    }
    // One address of two fails: the other gets the commit whichever comes first, the message names both, and what
    // went counts as sent: the tracking ref moves, no amend, undo or reset takes it away, and the next push goes in.
    const NONE = `none_${T}`;
    for (const [who, push] of [['page', async () => (await api('POST', '/project-push', { project: A2 })).json.error], ['Designer', async () => (await designerRpc(A2, [['push', A2, 'admin', 'origin', false, false, false]]))[0].error]]) {
      for (const [what, urls, dead] of [['the second takes no push', [A2, B2], B2], ['the first takes no push', [B2, A2], B2], ['the second is not there', [A2, NONE], NONE], ['the first is not there', [NONE, A2], NONE]]) {
        srv(`git -C ${D}/dev/${B2}.git config http.receivepack false`);
        cgit(W, `config --replace-all remote.origin.url ${url(urls[0])}`);
        cgit(W, `config --add remote.origin.url ${url(urls[1])}`);
        const h = commit(`partly-${who}-${urls.indexOf(dead)}-${dead === B2 ? 'refuses' : 'gone'}`);
        const said = ((await push()) || '').split('\n\nDetails')[0];
        const tracked = cgit(W, 'rev-parse refs/remotes/origin/main') === h;
        const after = [await api('POST', '/commit-changes', { project: A2, paths: [], message: 'amended', amend: true }), await api('POST', '/undo', { project: A2 }), await api('POST', '/reset', { project: A2, sha: cgit(W, `rev-parse ${h}~1`), mode: 'soft' })];
        const kept = after[0].status === 409 && after[1].status === 409 && cgit(W, 'rev-parse HEAD') === h;
        srv(`git -C ${D}/dev/${B2}.git config http.receivepack true`);
        cgit(W, `config --replace-all remote.origin.url ${url(A2)}`);
        cgit(W, `config --add remote.origin.url ${url(B2)}`);
        const next = await push();
        if (at(A2) !== h || !said.includes(`The push did reach ${url(A2)}.`) || !said.includes(`the answer of ${url(dead)}.`) || !tracked || !kept || next || at(B2) !== h) bad.push(`${who}, ${what}: a=${at(A2) === h} tracked=${tracked} kept=${kept} ${after.map((r) => `${r.status} ${r.text.slice(0, 90)}`)} said ${said.slice(0, 300)}; next push ${next} b=${at(B2) === h}`);
      }
    }
    // A first push of a branch that no address takes sets no upstream; the one that goes in does.
    cgit(W, 'checkout -q -b first');
    commit('first');
    cgit(W, `config --replace-all remote.origin.url ${url(NONE)}`);
    cgit(W, `config --add remote.origin.url ${url(`${NONE}b`)}`);
    const upstream = () => cgit(W, 'config --get-regexp ^branch.first. || true');
    const nowhere = await api('POST', '/project-push', { project: A2 });
    const unset = upstream();
    cgit(W, `config --replace-all remote.origin.url ${url(A2)}`);
    const went = await api('POST', '/project-push', { project: A2 });
    if (ok(nowhere) || unset || !ok(went) || !/branch.first.merge refs\/heads\/first/.test(upstream())) bad.push(`no address took it: ${nowhere.status} ${nowhere.text.slice(0, 200)} upstream "${unset}"; then ${went.status} "${upstream()}"`);
    cgit(W, 'checkout -q main');
    // A tag the second address has at another commit: the first one got the push, so nothing says it did not.
    cgit(W, `config --add remote.origin.url ${url(B2)}`);
    srv(`git -C ${D}/dev/${B2}.git tag clash refs/heads/main~1`);
    commit('tagged');
    cgit(W, 'tag clash');
    const clash = (await api('POST', '/project-push', { project: A2 })).json.error || '';
    if (!/tag clash is already on/.test(clash) || /Nothing was pushed/.test(clash) || !clash.includes(`The push did reach ${url(A2)}.`)) bad.push(`tag in conflict: ${clash}`);
    cgit(W, 'tag -d clash');
    srv(`git -C ${D}/dev/${B2}.git tag -d clash; git -C ${D}/dev/${A2}.git tag -d clash`);
    cgit(W, `config --replace-all remote.origin.url ${url(A2)}`);
    cgit(W, `config --add remote.origin.url ${url(B2)}`);
    cgit(W, `config remote.origin.pushurl ${url(C2)}`);
    const set = await api('POST', '/project-remote', { project: A2, url: url(B2) });
    const left = cgit(W, "config --get-regexp '^remote.origin.(url|pushurl)'");
    if (!ok(set) || left !== `remote.origin.url ${url(B2)}`) bad.push(`new URL ${set.status} ${set.text.slice(0, 160)}: ${left}`);
    // A project whose only remote has another name: that one is changed, no origin is added.
    cgit(W, 'remote rename origin hub');
    const named = await api('POST', '/project-remote', { project: A2, url: url(A2) });
    const names = cgit(W, 'remote').split('\n').join();
    if (!ok(named) || names !== 'hub' || cgit(W, 'config --get remote.hub.url') !== url(A2)) bad.push(`another name ${named.status}: remotes ${names}`);
    return pass(!bad.length, bad.join('; '));
  });
  await check('A Designer\'s Push says what it sent and where, though a commit is made and the remote changed while it runs; two pushes at once both succeed (Separate)', async () => {
    const N = `mw_n_${T}`;
    made.push(N);
    await ownProject(N, { 'project.json': PJ(N), ...resource('m', 'x = 0') });
    const W = `projects/${N}`;
    const commit = (n) => { writeIn(`${W}/${n}.txt`, `${n}\n`); cgit(W, `add ${n}.txt`); cgit(W, `commit -qm ${n}`); return cgit(W, 'rev-parse HEAD'); };
    const desPush = async () => (await designerRpc(N, [['push', N, 'admin', 'origin', false, false, false]]))[0];
    let t0 = gwNow();
    const sent = commit('sent');
    const a = await whileHeld(`hold-push-${N}`, desPush, async () => { commit('later'); return api('POST', '/project-remote', { project: N, url: `${SRV.dev}/${Q}.git` }); }, `project=${N}`);
    const ev = (await eventsSince(t0, 'push')).find((e) => e.project === N) || {};
    await api('POST', '/project-remote', { project: N, url: `${SRV.dev}/${N}.git` });
    await api('POST', '/project-fetch', { project: N });
    // The page's push waits on the server; a Designer pushes a later commit meanwhile.
    t0 = gwNow();
    const first = commit('first');
    let second, des;
    const b = await whileHeld(`hold-${N}`, () => api('POST', '/project-push', { project: N }), async () => { second = commit('second'); des = desPush(); await sleep(1500); }, `project=${N}`);
    des = await des;
    const failed = (await eventsSince(t0, 'push')).filter((e) => e.project === N && e.outcome === 'failure').map((e) => e.message);
    const end = { remote: bareRev('dev', N, 'refs/heads/main') === second, tracking: cgit(W, 'rev-parse refs/remotes/origin/main') === second };
    return pass(a.held && a.done.value === true && ok(a.got) && ev.commit === sent && (ev.remote || '').includes(`/${N}.git`) && !ev.remote.includes(Q) && first !== second
      && b.held && ok(b.done) && des.value === true && !failed.length && end.remote && end.tracking,
    `event ${JSON.stringify({ remote: ev.remote, commit: ev.commit, sent })}; page ${b.done.status} ${b.done.text.slice(0, 160)}; Designer ${JSON.stringify(des)}; failures ${JSON.stringify(failed)}; ${JSON.stringify(end)}`);
  });
  await check('A note that a project is not live is dropped by the next operation that is: the Designer is not told of the one before', async () => {
    remoteCommit('dev', Q, 'git checkout -q -b fine && git commit -q --allow-empty -m fine && git push -q origin fine');
    await api('POST', '/project-fetch', { project: Q });
    const good = cgit(`projects/${Q}`, 'show HEAD:project.json') + '\n';
    remoteCommit('dev', Q, `git checkout -q fine && echo ${b64(PJ('fine'))} | base64 -d > project.json && git commit -qam fine2 && git push -q origin fine`);
    await api('POST', '/project-fetch', { project: Q });
    writeIn(`projects/${Q}/project.json`, '{ not json\n');
    cgit(`projects/${Q}`, 'commit -q -m "by hand" -- project.json');
    remoteFiles('dev', Q, resource('n', 'n = 1'), 'n');
    const r = await designerRpc(Q, [pullArgs(Q), ['checkoutBranch', Q, 'origin/fine'], ['takeLoadNote', Q], ['checkoutBranch', Q, 'main']]);
    writeIn(`projects/${Q}/project.json`, good);
    cgit(`projects/${Q}`, 'commit -q -m "right again" -- project.json || true');
    await scanProjects();
    return pass(r[0].value === true && !r[1].error && r[2].value === '' && /Nothing was changed/.test(r[3].error || ''), JSON.stringify(r).slice(0, 700));
  });
  await check('A commit that meets a lock file names it, on the page and to a Designer, and works again once it is gone', async () => {
    const lock = `${DATA}/${R}/.git/index.lock`;
    asGw(`touch ${lock}`);
    writeIn(`${R}/locked-${T}.txt`, 'l\n');
    let page, des;
    const t0 = gwNow();
    try {
      page = await api('POST', '/commit-changes', { project: P, paths: [`locked-${T}.txt`], message: 'locked' });
      [des] = await designerRpc(P, [['commit', P, 'admin', [`locked-${T}.txt`], 'locked', false]]);
    } finally { asGw(`rm -f ${lock}`); }
    const ev = (await eventsSince(t0, 'commit')).filter((e) => e.outcome === 'failure').map((e) => e.message);
    const again = await api('POST', '/commit-changes', { project: P, paths: [`locked-${T}.txt`], message: 'locked' });
    const NAMED = `projects/${P}/.git/index.lock`;
    const says = (t) => (t || '').includes(NAMED) && !(t || '').split('Details:')[0].includes(DATA);
    return pass(page.status === 500 && says(page.json.error) && says(des.error) && ev.length >= 2 && ev.every(says) && ok(again),
      `page ${page.status} ${page.text.slice(0, 300)}; Designer ${JSON.stringify(des).slice(0, 300)}; events ${JSON.stringify(ev).slice(0, 300)}; again ${again.status}`);
  });
  await dropProjects(made);
}

// Combined: the same for the gateway repository, whose Push runs outside its lock.
// The gateway repository holds every project: one unreadable project.json refuses the whole operation.
async function unreadableProjectFileCombined() {
  await check('An unreadable project.json of any project is refused to the gateway repository (Combined): Pull, Pull and resolve, Match remote, Update from a branch, a branch switch and the Designer\'s Pull say which project, and nothing is changed; put right, the Pull goes in', async () => {
    const T = Date.now().toString(36).slice(-6);
    const quiet = () => until(async () => (await api('GET', '/remote')).json.holdMs === 0 && cgit('.', 'status --porcelain') === '', 90000, 1000);
    await quiet();
    const pushed = await api('POST', '/push', {});
    const f = 'projects/Example_B/project.json';
    const good = cgit('.', `show HEAD:${f}`) + '\n';
    remoteCommit('dev', 'gateway', `git checkout -q -b up-${T} && : > ${f} && git commit -qam empty && git push -q origin up-${T}`);
    remoteCommit('dev', 'gateway', `echo '[]' > ${f} && echo ${T} > projects/Example_A/up-${T}.txt && git add -A && git commit -qm "broken ${T}"`);
    await quiet();
    const state = () => cgit('.', "for-each-ref --format='%(refname) %(objectname)' refs/heads refs/stash refs/tags") + cgit('.', 'symbolic-ref HEAD') + cgit('.', 'ls-files -s | md5sum') + cgit('.', 'status --porcelain') + fileIn(f);
    await api('POST', '/config-fetch', {});
    const before = state();
    const got = {};
    got.pull = await api('POST', '/config-pull', {});
    got.resolve = await api('POST', '/config-pull', { resolve: true });
    const shown = await api('POST', '/config-match-remote', { confirm: false });
    got.match = await api('POST', '/config-match-remote', { confirm: true, head: shown.json.head, previewId: shown.json.previewId });
    got.switch = await api('POST', '/branch-checkout', { repo: 'config', branch: `origin/up-${T}` });
    got.update = await api('POST', '/config-update-from', { branch: 'main' });
    const [des] = await designerRpc('Example_A', [pullArgs('Example_A')]);
    const same = state() === before;
    remoteCommit('dev', 'gateway', `echo ${b64(good)} | base64 -d > ${f} && git commit -qam "mended ${T}"`);
    const then = await api('POST', '/config-pull', {});
    const inNow = fileIn(`projects/Example_A/up-${T}.txt`).trim() === T;
    return pass(ok(pushed) && Object.values(got).every((r) => r.status >= 400 && REFUSED('Example_B').test(r.json.error)) && REFUSED('Example_B').test(des.error || '') && same && ok(then) && inNow,
      `push ${pushed.status}; unchanged=${same}; ${Object.entries(got).map(([k, r]) => `${k} ${r.status} ${r.text.slice(0, 200)}`).join('; ')}; Designer ${JSON.stringify(des).slice(0, 200)}; then ${then.status} ${then.text.slice(0, 160)} in=${inNow}`);
  });
}
async function pushWithNoRepository() {
  await check('Push of the gateway repository before Initialize, with a remote saved, is refused and leaves no .git; Initialize then works', async () => {
    const gitDir = () => dexec(`ls -A ${DATA}/.git 2>/dev/null | tr '\\n' ' ' || true`).trim();
    const d = await api('POST', '/deinit', {});
    const saved = (await api('GET', '/remote')).json.configured;
    const p = await api('POST', '/push', {});
    const made = gitDir();
    if (made) dexec(`rm -rf ${DATA}/.git`);
    const i = await api('POST', '/init', {});
    const s = (await api('GET', '/status')).json;
    return pass(ok(d) && saved && !ok(p) && /not initiali[sz]ed/.test(p.json.error) && !made && ok(i) && s.initialized && cgit('.', 'rev-parse -q --verify HEAD || true') !== '',
      `deinit ${d.status} remote kept=${saved}; push ${p.status} ${p.text.slice(0, 200)} .git=[${made}]; init ${i.status} ${i.text.slice(0, 120)}`);
  });
}
async function undecodableNameCombined() {
  await check('A folder whose name Ignition cannot decode, in any project, is refused to the gateway repository (Combined): Pull, Pull and resolve, Match remote, Update from a branch, a branch switch and the Designer\'s Pull name the project and the folder, and nothing is changed; renamed, the Pull goes in', async () => {
    const T = Date.now().toString(36).slice(-6);
    const quiet = () => until(async () => (await api('GET', '/remote')).json.holdMs === 0 && cgit('.', 'status --porcelain') === '', 90000, 1000);
    await quiet();
    const pushed = await api('POST', '/push', {});
    remoteCommit('dev', 'gateway', `git checkout -q -b nm-${T} && cd projects/Example_B && ${loadPercent('v = 2')} && git add -A . && git commit -qm branch && git push -q origin nm-${T}`);
    remoteCommit('dev', 'gateway', `cd projects/Example_B && ${loadPercent('v = 1')} && git add -A . && git commit -qm "percent ${T}"`);
    await api('POST', '/config-fetch', {});
    const state = () => cgit('.', "for-each-ref --format='%(refname) %(objectname)' refs/heads refs/stash refs/tags") + cgit('.', 'symbolic-ref HEAD') + cgit('.', 'ls-files -s | md5sum') + cgit('.', 'status --porcelain') + asGwScript(`ls -A ${DATA}/projects/Example_B/${RDIR} 2>/dev/null || true`);
    await quiet();
    const before = state();
    const got = {};
    got.pull = await api('POST', '/config-pull', {});
    got.resolve = await api('POST', '/config-pull', { resolve: true });
    const shown = await api('POST', '/config-match-remote', { confirm: false });
    got.match = await api('POST', '/config-match-remote', { confirm: true, head: shown.json.head, previewId: shown.json.previewId });
    got.switch = await api('POST', '/branch-checkout', { repo: 'config', branch: `origin/nm-${T}` });
    got.update = await api('POST', '/config-update-from', { branch: 'main' });
    const [des] = await designerRpc('Example_A', [pullArgs('Example_A')]);
    const same = state() === before;
    remoteCommit('dev', 'gateway', `cd projects/Example_B/${RDIR} && git mv "Load %" "Load %25" && git commit -qm "renamed ${T}"`);
    const then = await api('POST', '/config-pull', {});
    const runs = await inGateway('Example_B', 'Load %');
    return pass(ok(pushed) && Object.values(got).every((r) => r.status >= 400 && NAMED('Example_B').test(r.json.error)) && NAMED('Example_B').test(des.error || '') && same && ok(then) && then.json.live !== false && runs === 'v = 1\n',
      `push ${pushed.status}; unchanged=${same}; ${Object.entries(got).map(([k, r]) => `${k} ${r.status} ${r.text.slice(0, 240)}`).join('; ')}; Designer ${JSON.stringify(des).slice(0, 240)}; then ${then.status} ${then.text.slice(0, 160)} runs ${JSON.stringify(runs)}`);
  });
}
// A project a Pull removes: the gateway runs it until its scan has ended.
async function removedProjectCombined() {
  await check('A project that a Pull of the gateway repository removes (Combined) is not said to be live while the gateway still runs it: with the scan held up the Pull, and the same Pull again, say so; once it ends the project is gone and a Pull says plain success', async () => {
    const T = Date.now().toString(36).slice(-6);
    const [G1, G2] = [`gone_${T}`, `bare_${T}`];
    const quiet = () => until(async () => (await api('GET', '/remote')).json.holdMs === 0 && cgit('.', 'status --porcelain') === '', 90000, 1000);
    await quiet();
    const pushed = await api('POST', '/push', {});
    const put = (p) => Object.entries({ 'project.json': PJ(p), ...resource('m', 'x = 0') }).map(([f, t]) => `mkdir -p "$(dirname projects/${p}/${f})" && echo ${b64(t)} | base64 -d > projects/${p}/${f}`).join(' && ');
    remoteCommit('dev', 'gateway', `${put(G1)} && ${put(G2)} && git add -A && git commit -qm "two projects ${T}"`);
    const came = await api('POST', '/config-pull', {});
    const had = [await inGateway(G1, 'm'), await inGateway(G2, 'm')];
    const stuck = `${DATA}/projects/mw_stuck_${T}`;
    asGw(`mkdir -p ${DATA}/.git/info; echo /projects/mw_stuck_${T}/ >> ${DATA}/.git/info/exclude`);
    let held, again, before;
    try {
      asGw(`mkdir -p ${stuck}/${RDIR}/p && mkfifo ${stuck}/${RDIR}/p/code.py`);
      writeIn(`projects/mw_stuck_${T}/${RDIR}/p/resource.json`, RES_JSON);
      writeIn(`projects/mw_stuck_${T}/project.json`, PJ('stuck'));
      // One goes whole, the other loses only its project.json.
      remoteCommit('dev', 'gateway', `git rm -rq projects/${G1} projects/${G2}/project.json && git commit -qm "one gone ${T}"`);
      held = await api('POST', '/config-pull', {});
      again = await api('POST', '/config-pull', {});
      before = await inGateway(G1, 'm');
    } finally {
      asGw(`mv ${stuck} /tmp/mw_stuck_${T}; for i in 1 2 3; do timeout 2 sh -c 'echo x > /tmp/mw_stuck_${T}/${RDIR}/p/code.py' || true; done; rm -rf /tmp/mw_stuck_${T}`);
    }
    const READING = /files are in place, but the gateway is still reading its projects/;
    let now;
    const gone = await until(async () => { now = [await inGateway(G1, 'm'), await inGateway(G2, 'm')]; return now.every((x) => x !== 'x = 0\n'); }, 30000, 1000);
    const after = await api('POST', '/config-pull', {});
    return pass(ok(pushed) && ok(came) && came.json.live === undefined && had.join() === 'x = 0\n,x = 0\n' && [held, again].every((r) => ok(r) && r.json.live === false && READING.test(r.json.note)) && before === 'x = 0\n' && gone && ok(after) && after.json.live === undefined,
      `first ${came.status} ${came.text.slice(0, 160)} had ${JSON.stringify(had)}; held ${held.status} ${held.text.slice(0, 240)}; again ${again.status} ${again.text.slice(0, 240)}; then ${JSON.stringify(before)}; after ${JSON.stringify(now)}, ${after.status} ${after.text.slice(0, 240)}`);
  });
}
async function meanwhileCombined() {
  const designerPush = async () => (await designerRpc('Example_A', [['push', 'Example_A', 'admin', 'origin', false, false, false]]))[0];
  const quiet = () => until(async () => (await api('GET', '/remote')).json.holdMs === 0 && cgit('.', 'status --porcelain') === '', 90000, 1000);
  await check('A commit cannot be amended, undone or reset away while the page\'s Push sends it (Combined), by the page or by a Designer: each says it is being pushed, and the remote gets it as it was', async () => {
    await quiet();
    await api('POST', '/push', {});
    return amendAndUndoDuring('.', { project: 'Example_A' }, 'gateway', 'hold-gateway', () => api('POST', '/push', {}), 'Example_A');
  });
  await check('A commit cannot be amended, undone or reset away while a Designer\'s Push sends it (Combined), by the page or by a Designer: each says it is being pushed, and the remote gets it as it was', async () => {
    await quiet();
    return amendAndUndoDuring('.', { project: 'Example_A' }, 'gateway', 'hold-gateway', designerPush, 'Example_A');
  });
  await check('The gateway\'s remote changed, then removed, while its Push runs is not put back, by the page\'s Push or a Designer\'s: origin stays what it was set to, no tracking ref is moved to what went to the old one, and the new remote gets nothing', async () => {
    const T = Date.now().toString(36).slice(-6);
    const other = `gateway-${T}`;
    srv(`cd ${D}/dev && git init -q --bare -b main ${other}.git && git -C ${other}.git config http.receivepack true && chmod -R a+rwX ${other}.git`);
    const set = (repo) => api('POST', '/remote', { uri: `${SRV.dev}/${repo}.git`, branch: 'main', mode: 'inline', username: 'writer', password: E.W_PW });
    const tracking = () => cgit('.', 'rev-parse -q --verify refs/remotes/origin/main || true');
    const now = () => ({ url: cgit('.', 'config --get remote.origin.url || true').replace(/.*\//, ''), tracking: tracking(), sent: srv(`git -C ${D}/dev/${other}.git rev-parse -q --verify refs/heads/main || true`) });
    const bad = [];
    for (const [who, push, good] of [['page', () => api('POST', '/push', {}), ok], ['Designer', designerPush, (r) => r.value === true]]) {
      await quiet();
      writeIn(`projects/Example_A/rmt-${who}-${T}.txt`, 'r\n');
      await api('POST', '/commit-changes', { project: 'Example_A', paths: [`rmt-${who}-${T}.txt`], message: `remote ${who} ${T}` });
      const head = cgit('.', 'rev-parse HEAD');
      const file = who === 'page' ? 'hold-gateway' : 'hold-push-gateway';
      const a = await whileHeld(file, push, () => set(other), 'project=Example_A');
      const changed = now();
      const arrived = bareRev('dev', 'gateway', 'refs/heads/main') === head;
      await set('gateway');
      await api('POST', '/config-fetch', {});
      writeIn(`projects/Example_A/rmt-${who}-${T}.txt`, 'r2\n');
      await api('POST', '/commit-changes', { project: 'Example_A', paths: [`rmt-${who}-${T}.txt`], message: `remote 2 ${who} ${T}` });
      const head2 = cgit('.', 'rev-parse HEAD');
      const b = await whileHeld(file, push, () => api('POST', '/remote-remove', {}), 'project=Example_A');
      const removed = now();
      await set('gateway');
      await api('POST', '/config-fetch', {});
      if (!a.held || !ok(a.got) || !good(a.done) || !arrived || changed.url !== `${other}.git` || changed.tracking || changed.sent) bad.push(`${who}, changed: held=${a.held} save ${a.got && a.got.status} push ${JSON.stringify(a.done).slice(0, 160)} arrived=${arrived} ${JSON.stringify(changed)}`);
      if (!b.held || !ok(b.got) || !good(b.done) || removed.url || removed.tracking === head2) bad.push(`${who}, removed: held=${b.held} remove ${b.got && b.got.status} push ${JSON.stringify(b.done).slice(0, 160)} ${JSON.stringify(removed)}`);
    }
    return pass(!bad.length, bad.join('; '));
  });
}

// The gateway repository's op while the git server holds its fetch: a commit by the page and, in Combined, one
// by a Designer, made meanwhile. late: those that came back only after the op did.
async function whileFetching(op, T, designer = true) {
  const n = logLines().length;
  srv(`touch ${D}/hold-gateway`);
  let did = null, held = false, going, late = '', made = true;
  const took = {};
  const timed = async (what, fn) => { const t0 = Date.now(); const good = await fn(); took[what] = Date.now() - t0; made = made && good; if (did) late += ` ${what}`; };
  try {
    going = op().then((r) => { did = r; });
    held = !!(await until(async () => logLines().slice(n).some((l) => / HOLD .*\/gateway\.git\//.test(l)), 20000, 200));
    await api('POST', '/commit-hold', { repo: 'config' });
    writeIn(`config/regtest-net-${T}.txt`, 'page\n');
    await timed('page commit', async () => ok(await api('POST', '/commit-changes', { repo: 'config', paths: [`config/regtest-net-${T}.txt`], message: `net page ${T}` })));
    if (designer) {
      writeIn(`projects/Example_A/net-${T}.txt`, 'designer\n');
      await timed('Designer commit', async () => (await designerRpc('Example_A', [['commit', 'Example_A', 'admin', [`net-${T}.txt`], `net designer ${T}`, 'false']]))[0].value === true);
    }
  } finally { srv(`rm -f ${D}/hold-gateway`); }
  await going;
  // The hold taken above keeps the auto-commit off for 45 s: not into the checks after this one.
  await until(async () => (await api('GET', '/remote')).json.holdMs === 0, 60000, 1000);
  return { did, held, late, made, said: `held=${held}; took ms ${JSON.stringify(took)}; answered only after it did:${late || ' none'}` };
}

// A second gateway user, a copy of admin with its password, signed in in a context of its own.
const OTHER = 'regtest-op';
let otherSession;
async function secondUser() {
  // A gateway restart (modes, scheduled) closes the session made before it: sign in again then.
  if (otherSession) {
    const alive = await apiAs(otherSession, 'GET', '/status').then((r) => r.status === 200, () => false);
    if (alive) return otherSession;
    otherSession = null;
  }
  const f = `${DATA}/config/resources/core/ignition/user-source/default/users.json`;
  const users = JSON.parse(dexec(`cat ${f}`));
  if (!users.users.some((u) => u.username === OTHER)) {
    const copy = JSON.parse(JSON.stringify(users.users.find((u) => u.username === 'admin')));
    copy.username = OTHER;
    copy.uuid = require('crypto').randomUUID();
    users.users.push(copy);
    writeIn(`config/resources/core/ignition/user-source/default/users.json`, JSON.stringify(users, null, 2) + '\n');
    await plat('POST', '/scan/config');
    await sleep(5000);
  }
  otherSession = await session(OTHER, E.GW_PASS);
  return otherSession;
}

async function security(tag) {
  phase = tag + ' security';
  await check('traversal project names refused', async () => {
    const bad = ['..', '../Example_A', 'Example_A/../Example_B', 'a/b', 'Example_A\\..', '.git', '~root'];
    const got = [];
    for (const n of bad) {
      got.push([n, (await api('POST', '/project-init', { project: n })).status]);
      got.push([n + '(graph)', (await api('GET', '/branch-graph?project=' + q(n))).status]);
      got.push([n + '(delivery)', (await api('POST', '/delivery', { project: n, delivery: 'off' })).status]);
      const sha = cgit('.', 'rev-parse HEAD');
      for (const [r, b] of [['/create-branch-at', { sha, name: 'trav-b' }], ['/create-tag-at', { sha, name: 'trav-t' }], ['/delete-tag', { name: 'trav-t' }]]) {
        got.push([n + `(${r})`, (await api('POST', r, { ...b, project: n })).status]);
      }
      for (const r of ['/log-search?field=message&q=x&', '/stashes?', '/history?', '/commit-files?hash=HEAD&', '/file-diff?hash=HEAD&path=x&']) {
        got.push([n + `(${r.split('?')[0]})`, (await api('GET', r + 'project=' + q(n))).status]);
      }
    }
    if (E.RUNNER_TOKEN) got.push(['release ../x', (await call('POST', `${GW}/data/git-config/runner-release?project=..%2Fx`, 'x', { Authorization: 'Bearer ' + E.RUNNER_TOKEN })).status]);
    const leaks = got.filter(([, s]) => s < 400);
    return pass(!leaks.length, leaks.length ? 'accepted: ' + JSON.stringify(leaks) : `${got.length} refused`);
  });
  await check('file-diff: absolute, .., .git and never-versioned paths refused (with and without hash)', async () => {
    const head = cgit('.', 'rev-parse HEAD');
    const paths = ['/etc/passwd', '../ignition.conf', 'config/../../ignition.conf', '.git/config', 'config/../.git/config',
      'ignition.conf', 'config/local/README', 'keystore/x', 'db/config.idb', 'projects/../../etc/passwd'];
    const leaks = [];
    for (const p of paths) {
      for (const h of ['', `hash=${head}&`]) {
        const r = await api('GET', `/file-diff?${h}path=${q(p)}`);
        if (!refused(r) && ((r.json.old || '') + (r.json.new || '')).length) leaks.push(`${h ? 'hash ' : ''}${p} → ${r.status} ${r.text.slice(0, 60)}`);
      }
    }
    // A project's file diff: the same paths, plus one leaving the project for another.
    const combined = (await api('GET', '/status')).json.layout === 'combined';
    const pHead = cgit(combined ? '.' : 'projects/Example_B', 'rev-parse HEAD');
    for (const p of [...paths, '../Example_A/project.json', '/projects/Example_A/project.json']) {
      const r = await api('GET', `/file-diff?project=Example_B&hash=${pHead}&path=${q(p)}`);
      if (!refused(r) && ((r.json.old || '') + (r.json.new || '')).length) leaks.push(`project ${p} → ${r.status} ${r.text.slice(0, 60)}`);
    }
    return pass(!leaks.length, leaks.join('; ') || `${paths.length * 2 + paths.length + 2} refused or empty`);
  });
  await check('remote URLs: local, plain, loopback, link-local, backslash and password URLs refused', async () => {
    const urls = ['file:/x', 'file:x', 'FILE:/x', 'file:///etc', '/tmp/repo', `http://${BR}:${PORT}/gateway.git`, `git://${BR}/gateway.git`,
      'https://127.0.0.1/x.git', 'https://localhost/x.git', 'https://169.254.169.254/x.git', 'https://[::1]/x.git',
      `https://evil.example\\@${BR}:${PORT}/gateway.git`, `https://${BR}:${PORT}\\evil.example/gateway.git`,
      `https://writer:${E.W_PW}@${BR}:${PORT}/gateway.git`, `https://ghp_${'a'.repeat(36)}@${BR}:${PORT}/gateway.git`];
    const leaks = [];
    for (const u of urls) {
      const t = await api('POST', '/remote-test', { uri: u, mode: 'inline', username: 'writer', password: 'x' });
      const pr = await api('POST', '/project-remote', { project: 'Example_B', name: 'evil', url: u });
      if (!refused(t)) leaks.push(`test ${u} → ${t.status}`);
      if (!refused(pr)) leaks.push(`project-remote ${u} → ${pr.status}`);
    }
    const shown = leaks.map((l) => l.replace(E.W_PW, '***'));
    return pass(!leaks.length, shown.join('; ') || `${urls.length * 2} refused`);
  });
  await check("another user's credential cannot be attached", async () => {
    const c = await api('POST', '/credentials', { type: 'HTTPS', host: BR, username: 'reader', mode: 'inline', password: E.R_PW });
    const id = c.json.id;
    const f = dexec(`grep -rl '"id": *${id}[,}]' ${DATA}/config/resources/core/com.operametrix.ignition.git/git-user-https-credential/ 2>/dev/null | head -1`);
    if (!f) return pass(false, 'credential file not found for id ' + id);
    dexec(`sed -i 's/"ignitionUser": *"[^"]*"/"ignitionUser": "someone-else"/' ${f}`);
    await plat('POST', '/scan/config'); await sleep(6000);
    const r = await api('POST', '/project-credential', { project: 'Example_A', httpsCredentialId: id });
    const i = await api('POST', '/project-init', { project: 'Example_B', url: `${SRV.dev}/example-b.git`, httpsCredentialId: id, branch: 'main' });
    return pass(refused(r) && refused(i), `attach ${r.status} ${r.text.slice(0, 120)}; init ${i.status} ${i.text.slice(0, 100)}`);
  });
  await check('secret reference tested against a foreign host refused', async () => {
    const r = await api('POST', '/remote-test', { uri: 'https://git.other.example/x.git', mode: 'reference', providerName: 'any', secretName: 'any' });
    return pass(r.status === 403, `${r.status} ${r.text.slice(0, 150)}`);
  });
  await check('untrusted TLS certificate refused, credential never sent', async () => {
    const n = logLines().length;
    const r = await api('POST', '/remote-test', { uri: `${SRV.untrusted}/gateway.git`, mode: 'inline', username: 'writer', password: E.W_PW });
    const hit = logLines().slice(n).filter((l) => l.includes('-untrusted '));
    return pass(refused(r) && !hit.length && /certif|PKIX|trust|SSL/i.test(r.text), `${r.status} ${r.text.slice(0, 160)} hits=${hit.length}`);
  });
  await check('redirect to another host not followed', async () => {
    const n = logLines().length;
    const r = await api('POST', '/remote-test', { uri: `${SRV.redirect}/gateway.git`, mode: 'inline', username: 'writer', password: E.W_PW });
    const lines = logLines().slice(n);
    const sink = lines.filter((l) => l.includes('-sink '));
    return pass(refused(r) && lines.some((l) => l.includes('-redirect ')) && !sink.length, `${r.status} ${r.text.slice(0, 160)} sink=${sink.length}`);
  });
  await check('unreadable policy reads as locked', async () => {
    const f = dexec(`find ${DATA}/config/resources/core/com.operametrix.ignition.git/git-policy -name config.json | head -1`);
    if (!f) return pass(false, 'no core policy file');
    const orig = dexec(`base64 -w0 ${f}`);
    dexec(`printf '{not json' > ${f}`);
    await plat('POST', '/scan/config');
    const s = await until(async () => { const p = (await api('GET', '/status')).json.policy; return p && p.pushAllowed === false ? p : null; }, 25000);
    dexec(`echo ${orig} | base64 -d > ${f}`);
    await plat('POST', '/scan/config');
    const back = await until(async () => { const p = (await api('GET', '/status')).json.policy; return p && p.pushAllowed ? p : null; }, 25000);
    return pass(s && !s.branchSwitch && !s.layoutSwitch && back, `locked=${!!s} restored=${!!back}`);
  });
}

async function comb() {
  phase = 'comb';
  await check('layout switch refused while a project is dirty', async () => {
    dexec(`echo '# dirty' >> ${DATA}/projects/Example_A/${CODE}`);
    const r = await api('POST', '/layout', { layout: 'combined', restoreHistory: false });
    cgit('projects/Example_A', `checkout -q -- ${CODE}`);
    const s = (await api('GET', '/status')).json;
    return pass(refused(r) && s.layout === 'separate', `${r.status} ${r.text.slice(0, 150)}`);
  });
  await check('switch to Combined', async () => {
    const r = await api('POST', '/layout', { layout: 'combined', restoreHistory: false });
    const s = (await api('GET', '/status')).json;
    const g = dexec(`test -d ${DATA}/projects/Example_A/.git && echo yes || echo no; ls ${DATA}/var/git-archive | wc -l`);
    return pass(ok(r) && s.layout === 'combined' && g.startsWith('no'), `${r.status} ${r.text.slice(0, 150)} ${g.replace('\n', ' archived=')}`);
  });
  await check('config change auto-commits only config/ (Combined)', async () => {
    const { files } = await configChange();
    return pass(files.length && files.every((f) => f.path.startsWith('config/')), files.map((f) => f.path).join(','));
  });
  await check('projects list the gateway repository branch; graph is filtered', async () => {
    const p = await project('Example_A');
    const g = (await api('GET', '/branch-graph?project=Example_A')).json;
    return pass(p && p.versioned && p.branch === 'main' && g.scope === 'gateway' && g.filtered, `branch=${p && p.branch} scope=${g.scope} filtered=${g.filtered} ${g.error || ''}`);
  });
  await check('?project= routes in Combined see only that project, paths project-relative', async () => {
    const commit = (dir, text, msg) => {
      asGw(`mkdir -p ${DATA}/${dir} && printf '${text}\n' > ${DATA}/${dir}/data.txt`);
      cgit('.', `add ${dir}`);
      cgit('.', `commit -q -m "${msg}" --only ${dir}`);
      return cgit('.', 'rev-parse HEAD');
    };
    const cA = commit('projects/Example_A/lsc', 'a', 'lsc A');
    const cB = commit('projects/Example_B/lsc', 'b', 'lsc B');
    asGw(`printf 'a2\n' > ${DATA}/projects/Example_A/lsc/data.txt && printf 'b2\n' > ${DATA}/projects/Example_B/lsc/data.txt`);
    cgit('.', 'commit -q -m "lsc both" --only projects/Example_A/lsc projects/Example_B/lsc');
    const both = cgit('.', 'rev-parse HEAD');
    const P = 'project=Example_A';
    const res = await shasOf(`${P}&field=resource&q=lsc`);
    const prefix = await shasOf(`${P}&field=resource&q=projects`);
    const files = ((await api('GET', `/commit-files?${P}&hash=${both}`)).json.files || []).map((f) => f.path);
    const d = (await api('GET', `/file-diff?${P}&hash=${both}&path=${q('lsc/data.txt')}`)).json;
    const out = await api('GET', `/file-diff?${P}&hash=${both}&path=${q('/projects/Example_B/lsc/data.txt')}`);
    const h = ((await api('GET', `/history?${P}&skip=0&limit=3`)).json.commits || []).map((c) => c.hash);
    return pass(JSON.stringify(res) === JSON.stringify([both, cA]) && prefix.length === 0 && JSON.stringify(files) === '["lsc/data.txt"]'
      && (d.old || '').trim() === 'a' && (d.new || '').trim() === 'a2' && out.status === 400 && h[0] === both && h[1] === cA && !h.includes(cB),
    `resource=${JSON.stringify(res)} want [${both},${cA}] prefix=${prefix.length} files=${JSON.stringify(files)} diff=${JSON.stringify(d)} outside=${out.status} history=${h.join(',')}`);
  });
  await check('create-branch-at, create-tag-at, delete-tag with a project in Combined act on the gateway repository', async () =>
    refRoutes('.', { project: 'Example_A' }, 'comb'));
  await check('commit-changes, revert-commit, cherry-pick on a project in Combined stay in the project', async () =>
    commitRoutes('.', 'projects/Example_A/', 'pc-comb', { project: 'Example_A' }, 'comb'));
  await check('commit-changes on the gateway repository in Combined', async () =>
    commitRoutes('.', '', 'config/pc-combcfg', { repo: 'config' }, 'combcfg'));
  await check('commit-changes for a project in Combined commits only that project, with --only; the others stay uncommitted', async () => {
    asGw(`mkdir -p ${DATA}/projects/Example_A/pco ${DATA}/projects/Example_B/pco ${DATA}/config/pco && echo a > ${DATA}/projects/Example_A/pco/a.txt && echo b > ${DATA}/projects/Example_B/pco/b.txt && echo c > ${DATA}/config/pco/c.txt`);
    // Staged beforehand: --only keeps it out of the commit.
    cgit('.', 'add projects/Example_B/pco/b.txt');
    const before = cgit('.', 'rev-parse HEAD');
    const listed = ((await api('GET', '/uncommitted?project=Example_A')).json.changes || []).map((c) => c.path).join(',');
    const out = await api('POST', '/commit-changes', { project: 'Example_A', paths: ['/projects/Example_B/pco/b.txt'], message: 'outside' });
    const r = await api('POST', '/commit-changes', { project: 'Example_A', paths: ['pco/a.txt'], message: 'only A' });
    const h = cgit('.', 'rev-parse HEAD');
    const files = cgit('.', 'show --name-only --format= HEAD');
    const left = cgit('.', 'status --porcelain -- projects/Example_B/pco config/pco');
    cgit('.', 'reset -q -- projects/Example_B/pco');
    asGw(`rm -rf ${DATA}/projects/Example_B/pco ${DATA}/config/pco`);
    return pass(listed === 'pco/a.txt' && out.status === 400 && ok(r) && cgit('.', `rev-parse ${h}~1`) === before && files === 'projects/Example_A/pco/a.txt'
      && /A  projects\/Example_B\/pco\/b.txt/.test(left) && /\?\? config\/pco\//.test(left),
    `listed ${listed}; outside path ${out.status}; commit ${r.status} ${r.text.slice(0, 100)} files=${files}; left ${JSON.stringify(left)}`);
  });
  await check('reset on a project in Combined: soft, mixed and hard each move the gateway repository and are undone', async () =>
    resetRoutes('.', 'projects/Example_A/', 'rs-comb', { project: 'Example_A' }, 'comb'));
  await check('reset in Combined: the preview says it moves the whole gateway; hard is refused while another project has uncommitted changes, soft is not', async () => {
    const out = `projects/Example_B/${CODE}`;
    const base = cgit('.', 'rev-parse HEAD');
    const top = emptyCommit('.', 'comb reset refusal');
    asGw(`echo '# reset dirty' >> ${DATA}/${out}`);
    const hard = (await api('GET', `/reset-preview?project=Example_A&sha=${base}&mode=hard`)).json;
    const soft = (await api('GET', `/reset-preview?project=Example_A&sha=${base}&mode=soft`)).json;
    const r = await api('POST', '/reset', { project: 'Example_A', sha: base, mode: 'hard' });
    const kept = cgit('.', 'rev-parse HEAD') === top && /reset dirty/.test(fileIn(out));
    cgit('.', `checkout -q -- ${out}`);
    return pass(hard.wholeGateway && /outside this project/.test(hard.refused || '') && (hard.refused || '').includes(out) && soft.wholeGateway && !soft.refused
      && r.status === 409 && r.json.error === hard.refused && kept,
    `hard ${JSON.stringify(hard).slice(0, 300)}; soft refused=${soft.refused} whole=${soft.wholeGateway}; reset ${r.status} "${r.json.error}"; kept=${kept}`);
  });
  await check('stash on a project in Combined takes only that project: another project\'s and the config\'s uncommitted files stay and are not in it; from another project it is refused; pop puts it back and the gateway loads it', async () => {
    const A = 'projects/Example_A';
    const Bp = 'projects/Example_B';
    const res = 'ignition/script-python/stashcomb';
    const cfg = `config/regtest-stash-${Date.now().toString(36)}.txt`;
    const hold = await api('POST', '/commit-hold', { repo: 'config' });
    asGw(`mkdir -p ${DATA}/${A}/${res}`);
    writeIn(`${A}/${res}/resource.json`, RES_JSON);
    writeIn(`${A}/${res}/code.py`, 'y = 1\n');
    asGw(`echo '# comb stash' >> ${DATA}/${A}/${CODE}`);
    asGw(`echo '# other project' >> ${DATA}/${Bp}/${CODE}`);
    asGw(`echo cfg > ${DATA}/${cfg}`);
    await scanProjects();
    const loaded0 = await until(() => gwHas('Example_A', `${res}/code.py`), 30000);
    const s = await api('POST', '/stash', { project: 'Example_A', message: 'comb A' });
    const files = cgit('.', 'stash show --include-untracked --name-only stash@{0}').split('\n').sort().join(',');
    const after = { a: !/# comb stash/.test(fileIn(`${A}/${CODE}`)), res: dexec(`test -e ${DATA}/${A}/${res} && echo y || echo n`),
      other: /# other project/.test(fileIn(`${Bp}/${CODE}`)), cfg: fileIn(cfg).trim(), st: cgit('.', `status --porcelain -uall -- ${A}`) };
    const unloaded = await until(async () => !(await gwHas('Example_A', `${res}/code.py`)), 30000);
    const fromB = ((await api('GET', '/stashes?project=Example_B')).json.stashes || []).find((x) => x.sha === s.json.sha) || {};
    const popB = await api('POST', '/stash-pop', { project: 'Example_B', sha: s.json.sha });
    const popCfg = await api('POST', '/stash-pop', { repo: 'config', sha: s.json.sha });
    const dropB = await api('POST', '/stash-drop', { project: 'Example_B', sha: s.json.sha });
    const stillThere = refAt('.', 'refs/stash') === s.json.sha;
    const p = await api('POST', '/stash-pop', { project: 'Example_A', sha: s.json.sha });
    const back = { a: /# comb stash/.test(fileIn(`${A}/${CODE}`)), res: fileIn(`${A}/${res}/code.py`).trim(), other: /# other project/.test(fileIn(`${Bp}/${CODE}`)),
      cfg: fileIn(cfg).trim(), stash: refAt('.', 'refs/stash') };
    const reloaded = await until(() => gwHas('Example_A', `${res}/code.py`), 30000);
    asGw(`rm -rf ${DATA}/${A}/${res} ${DATA}/${cfg}`);
    cgit('.', `checkout -q -- ${A}/${CODE} ${Bp}/${CODE}`);
    await scanProjects();
    return pass(ok(hold) && loaded0 && ok(s) && files === [`${A}/${CODE}`, `${A}/${res}/code.py`, `${A}/${res}/resource.json`].sort().join(',')
      && after.a && after.res === 'n' && after.other && after.cfg === 'cfg' && after.st === '' && unloaded
      && fromB.inScope === false && popB.status === 409 && /outside this project/.test(popB.json.error || '') && popCfg.status === 409
      && /outside the gateway configuration/.test(popCfg.json.error || '') && dropB.status === 409 && stillThere
      && ok(p) && back.a && back.res === 'y = 1' && back.other && back.cfg === 'cfg' && back.stash === '' && reloaded,
    `hold ${hold.status}; loaded ${!!loaded0}; stash ${s.status} ${s.text.slice(0, 120)} files ${files}; after ${JSON.stringify(after)}; unloaded ${!!unloaded}; from B ${JSON.stringify(fromB)} pop ${popB.status} "${popB.json.error}" config ${popCfg.status} "${popCfg.json.error}" drop ${dropB.status}; kept=${stillThere}; pop ${p.status} ${p.text.slice(0, 120)}; back ${JSON.stringify(back)}; reloaded ${!!reloaded}`);
  });
  await check('stash of the gateway configuration in Combined takes only config: a project\'s uncommitted edit stays; the gateway drops the stashed holiday and pop brings it back', async () => {
    const A = 'projects/Example_A';
    const name = `regstash-${Date.now().toString(36)}`;
    const holidays = async () => JSON.stringify((await plat('GET', '/resources/names/ignition/holiday')).json);
    const hold = await api('POST', '/commit-hold', { repo: 'config' });
    const c = await plat('POST', '/resources/ignition/holiday', [{ name, enabled: true, config: { date: '2026-12-25T00:00:00Z', repeatAnnually: true } }]);
    const made = await until(async () => cgit('.', `status --porcelain -uall -- config`).includes(`/holiday/${name}/`), 20000, 1000);
    asGw(`echo '# project during config stash' >> ${DATA}/${A}/${CODE}`);
    const s = await api('POST', '/stash', { repo: 'config', message: 'comb config' });
    const files = cgit('.', 'stash show --include-untracked --name-only stash@{0}').split('\n').filter(Boolean);
    const after = { project: /# project during config stash/.test(fileIn(`${A}/${CODE}`)), cfgClean: cgit('.', 'status --porcelain -uall -- config') };
    const dropped = await until(async () => !(await holidays()).includes(name), 30000, 1000);
    const fromA = await api('POST', '/stash-pop', { project: 'Example_A', sha: s.json.sha });
    const p = await api('POST', '/stash-pop', { repo: 'config', sha: s.json.sha });
    const back = await until(async () => (await holidays()).includes(name), 30000, 1000);
    const projectStill = /# project during config stash/.test(fileIn(`${A}/${CODE}`));
    asGw(`rm -rf ${DATA}/config/resources/core/ignition/holiday/${name}`);
    await plat('POST', '/scan/config');
    cgit('.', `checkout -q -- ${A}/${CODE}`);
    return pass(ok(hold) && ok(c) && made && ok(s) && files.length > 0 && files.every((f) => f.startsWith('config/')) && files.some((f) => f.includes(`/holiday/${name}/`))
      && after.project && after.cfgClean === '' && dropped && fromA.status === 409 && ok(p) && back && projectStill && refAt('.', 'refs/stash') === '',
    `hold ${hold.status}; holiday ${c.status} on disk=${!!made}; stash ${s.status} ${s.text.slice(0, 120)} files ${files.join(',')}; after ${JSON.stringify(after)}; gateway dropped it=${!!dropped}; from A ${fromA.status}; pop ${p.status} ${p.text.slice(0, 120)}; back=${!!back}; project edit kept=${projectStill}`);
  });
  await check('file-diff of a view.json lists its components with ?project= and on the gateway repository (Combined)', async () => {
    const rel = `projects/Example_A/${VIEW}`;
    const was = JSON.parse(fileIn(rel)).root.children[0].props.text;
    const orig = editView(rel, 'view diff comb');
    cgit('.', `commit -q -m "view diff comb" --only ${rel}`);
    const c = cgit('.', 'rev-parse HEAD');
    const p = (await api('GET', `/file-diff?project=Example_A&hash=${c}&path=${q(VIEW)}`)).json;
    const g = (await api('GET', `/file-diff?hash=${c}&path=${q(rel)}`)).json;
    writeB64(rel, orig);
    cgit('.', `commit -q -m "view diff comb undone" --only ${rel}`);
    const want = viewWant(was, 'view diff comb');
    return pass(JSON.stringify(p.components) === want && JSON.stringify(g.components) === want && dexec(`base64 -w0 ${DATA}/${rel}`) === orig,
      `project=${JSON.stringify(p.components)} gateway=${JSON.stringify(g.components)} want ${want}`);
  });
  await check('push the gateway repository main → main', async () => {
    const p = await api('POST', '/push', {});
    return pass(ok(p) && p.json.to === 'main' && bareRev('dev', 'gateway', 'main') === cgit('.', 'rev-parse HEAD'), `${p.status} ${p.text.slice(0, 200)}`);
  });
  // Example_A's script as Combined found it; put back after these checks, so the switch back to
  // Separate brings no change of it to merge with the remote's later edit.
  const combCode = cgit('.', `show HEAD:projects/Example_A/${CODE}`) + '\n';
  await check('pull and resolve conflicts with a project in Combined: the project view lists a config file in conflict with a leading /, resolves it and nothing else outside; Finish as the signed-in user, the gateway loads the project', async () => {
    const T = Date.now().toString(36).slice(-5);
    const PC = `projects/Example_A/${CODE}`;
    const CC = `config/regtest-cc-${T}.txt`;
    await until(async () => cgit('.', 'status --porcelain') === '', 40000, 1000);
    const code0 = cgit('.', `show HEAD:${PC}`) + '\n';
    const tip = remoteFiles('dev', 'gateway', { [PC]: code0 + `# theirs ${T}\n`, [CC]: 'theirs\n' }, `comb theirs ${T}`);
    const ours = commitFiles('.', { [PC]: code0 + `# ours ${T}\n`, [CC]: 'ours\n' }, `comb ours ${T}`);
    await api('POST', '/config-fetch', {});
    const p = await api('POST', '/config-pull', { resolve: true });
    const groups = ((await api('GET', '/conflicts?project=Example_A')).json.conflicts || []).map((g) => `${g.path}:${g.files.join('+')}`).join(',');
    const outside = await api('POST', '/resolve-conflict', { project: 'Example_A', paths: ['/config/regtest-none.txt'], take: 'ours' });
    const r1 = await api('POST', '/resolve-conflict', { project: 'Example_A', paths: [`/${CC}`], take: 'theirs' });
    const r2 = await api('POST', '/resolve-conflict', { project: 'Example_A', paths: [CODE], take: 'merged', content: code0 + `# merged ${T}\n` });
    const f = await api('POST', '/merge-finish', { project: 'Example_A' });
    const m = cgit('.', 'rev-parse HEAD');
    const done = { parents: parentsOf('.', m).join(',') === `${ours},${tip}`, meta: cgit('.', `log -1 --format='%an|%s' ${m}`), cc: fileIn(CC).trim(),
      code: fileIn(PC).split('\n').includes(`# merged ${T}`), merge: refAt('.', 'MERGE_HEAD') };
    const loaded = await until(async () => ((await gwFile('Example_A', CODE)) || '').split('\n').includes(`# merged ${T}`), 30000);
    const pushed = await api('POST', '/push', {});
    return pass(ok(p) && p.json.merging && groups === [`/${CC}:/${CC}`, `ignition/script-python/util:${CODE}`].join(',')
      && outside.status === 400 && ok(r1) && ok(r2) && ok(f) && done.parents && done.meta === 'admin|Merge origin/main' && done.cc === 'theirs' && done.code
      && done.merge === '' && loaded && ok(pushed),
    `pull ${p.status} ${p.text.slice(0, 160)}; groups ${groups}; outside ${outside.status} ${outside.json.error}; resolves ${r1.status} ${r2.status}; finish ${f.status} ${f.text.slice(0, 120)} ${JSON.stringify(done)}; loaded ${!!loaded}; push ${pushed.status}`);
  });
  // Work on a branch the gateway has never asked the host about, the git server holding the host's first
  // answer (hold-api) until a second after the work began. Asked before the repository lock, that
  // answer ("not protected") is waited for and the lock is free meanwhile. Asked under it, either the
  // lock is held for the wait (GET /status and the list read are slow) or the branch counts as
  // protected (a pull only fast-forwards, a switch does not commit). The branch is one commit ahead and
  // one behind. pre: an ask already under way when the work starts.
  const firstAsk = async (work, { pre } = {}) => {
    const T = Date.now().toString(36);
    const B = `ask-${T}`;
    await until(async () => cgit('.', 'status --porcelain') === '', 40000, 1000);
    srv(`ln -sfn . ${D}/dev/web && git -C ${D}/dev/gateway.git branch -f ${B} main`);
    const rem = await api('POST', '/remote', { uri: `${SRV.dev}/web/gateway.git`, branch: B, mode: 'inline', username: 'writer', password: E.W_PW });
    const prs = await api('POST', '/branch-prs-settings', { provider: 'github', apiBase: `${SRV.dev}/api/v3`, credentialId: credId.writer });
    await until(async () => cgit('.', 'status --porcelain') === '', 40000, 1000);
    const theirs = remoteCommit('dev', 'gateway', `git checkout -q ${B} && echo theirs > config/regtest-ask-theirs-${T}.txt && git add -A && git commit -qm "ask theirs"`, `git push -q origin HEAD:${B}`);
    const n = logLines().length;
    const asked = () => logLines().slice(n).some((l) => l.includes(' HOLD ') && l.includes(`/branches/${B} `));
    srv(`touch ${D}/hold-api`);
    try {
      cgit('.', `checkout -q -b ${B}`);
      const ours = commitFiles('.', { [`config/regtest-ask-ours-${T}.txt`]: 'ours\n' }, 'ask ours');
      const before = pre ? pre() : null;
      if (pre) await until(async () => asked(), 15000, 100);
      const going = work(T);
      const held = !!(await until(async () => asked(), 15000, 100));
      const t0 = Date.now();
      const st = await api('GET', '/status');
      const un = await api('GET', '/uncommitted?repo=config');
      const waited = Date.now() - t0;
      await sleep(Math.max(0, 1000 - waited));
      srv(`rm -f ${D}/hold-api`);
      const did = await going;
      if (before) await before;
      const head = cgit('.', `rev-parse ${B}`);
      return { B, T, ours, theirs, did, head, parents: parentsOf('.', head).join(','), free: ok(rem) && ok(prs) && held && ok(st) && ok(un) && waited < 1500,
        said: `remote ${rem.status} prs ${prs.status} asked=${held}; status and list took ${waited} ms while it was` };
    } finally {
      srv(`rm -f ${D}/hold-api`);
      if (refAt('.', 'MERGE_HEAD')) cgit('.', 'merge --abort');
      await until(async () => cgit('.', 'status --porcelain') === '', 20000, 1000);
      if (cgit('.', 'rev-parse --abbrev-ref HEAD') !== 'main') await api('POST', '/branch-checkout', { repo: 'config', branch: 'main' });
      cgit('.', `branch -D ${B}`);
      await api('POST', '/branch-prs-settings', { provider: 'github', apiBase: '', credentialId: 0 });
      await api('POST', '/remote', { uri: `${SRV.dev}/gateway.git`, branch: 'main', mode: 'inline', username: 'writer', password: E.W_PW });
      srv(`rm -f ${D}/dev/web && git -C ${D}/dev/gateway.git branch -D ${B} >/dev/null 2>&1 || true`);
    }
  };
  const designerPull = async () => (await designerRpc('Example_A', [['pull', 'Example_A', 'admin', 'origin', false, false, false]]))[0];
  const merged = (r) => r.parents === `${r.ours},${r.theirs}`;
  await check('The Designer\'s Pull (Combined) asks the host whether the branch is protected before taking the repository lock: a slow first answer holds nothing up, and the pull goes by it and merges', async () => {
    const r = await firstAsk(designerPull);
    return pass(r.free && r.did.value === true && merged(r), `${r.said}; pull ${r.did.error || r.did.value}; parents ${r.parents} want ${r.ours},${r.theirs}`);
  });
  await check('The Designer\'s Pull (Combined) while the page is already asking the host about the branch waits for that answer, and merges', async () => {
    const r = await firstAsk(designerPull, { pre: () => api('GET', '/remote') });
    return pass(r.free && r.did.value === true && merged(r), `${r.said}; pull ${r.did.error || r.did.value}; parents ${r.parents} want ${r.ours},${r.theirs}`);
  });
  await check('The page\'s Pull goes by the host\'s slow first answer, asked before the lock, and merges', async () => {
    const r = await firstAsk(() => api('POST', '/config-pull', {}));
    return pass(r.free && ok(r.did) && merged(r), `${r.said}; pull ${r.did.status} ${r.did.text.slice(0, 200)}; parents ${r.parents} want ${r.ours},${r.theirs}`);
  });
  await check('A branch switch goes by the host\'s slow first answer, asked before the lock, and commits the pending config change before it leaves', async () => {
    const r = await firstAsk(async (T) => {
      await api('POST', '/commit-hold', { repo: 'config' });
      writeIn(`config/regtest-ask-pending-${T}.txt`, 'pending\n');
      return api('POST', '/branch-checkout', { repo: 'config', branch: 'main' });
    });
    const last = cgit('.', `log -1 --format=%s ${r.head}`);
    const files = cgit('.', `show --name-only --format= ${r.head}`);
    const left = fileIn(`config/regtest-ask-pending-${r.T}.txt`);
    return pass(r.free && r.did.json.ok && last === 'Config changes before switching branch' && files === `config/regtest-ask-pending-${r.T}.txt` && r.parents === r.ours && left === '',
      `${r.said}; switch ${r.did.status} ${r.did.text.slice(0, 160)}; last commit "${last}" holds ${files}; still on main "${left}"`);
  });
  await check('A push waiting on a slow remote holds up no commit (Combined): the auto-commit\'s, the page\'s and the Designer\'s are made while it waits, and it sends what was there when it began', async () => {
    const T = Date.now().toString(36);
    // A check before this one may have held the auto-commit (45 s).
    await until(async () => (await api('GET', '/remote')).json.holdMs === 0, 60000, 1000);
    await until(async () => cgit('.', 'status --porcelain') === '', 40000, 1000);
    const first = await configChange();
    const head = cgit('.', 'rev-parse HEAD');
    const n = logLines().length;
    srv(`touch ${D}/hold-gateway`);
    let push = null, held = false, going, late = '';
    const took = {}, made = {};
    const timed = async (what, fn) => { const t0 = Date.now(); const r = await fn(); took[what] = Date.now() - t0; if (push) late += ` ${what}`; return r; };
    try {
      going = api('POST', '/push', {}).then((r) => { push = r; });
      held = !!(await until(async () => logLines().slice(n).some((l) => / HOLD .*\/gateway\.git\//.test(l)), 20000, 200));
      // One more file for the resource in the commit being sent, which an auto-commit would fold into it.
      asGw(`echo late > ${DATA}/config/resources/core/ignition/holiday/${first.name}/late-${T}.txt`);
      made.auto = await timed('auto-commit', async () => { try { return (await configChange()).commit.hash; } catch (e) { return ''; } });
      await api('POST', '/commit-hold', { repo: 'config' });
      writeIn(`config/regtest-slow-${T}.txt`, 'page\n');
      made.page = await timed('page commit', () => api('POST', '/commit-changes', { repo: 'config', paths: [`config/regtest-slow-${T}.txt`], message: `slow page ${T}` }));
      writeIn(`projects/Example_A/slow-${T}.txt`, 'designer\n');
      made.designer = (await timed('Designer commit', () => designerRpc('Example_A', [['commit', 'Example_A', 'admin', [`slow-${T}.txt`], `slow designer ${T}`, 'false']])))[0];
    } finally { srv(`rm -f ${D}/hold-gateway`); }
    await going;
    const sent = bareRev('dev', 'gateway', 'refs/heads/main');
    const log = cgit('.', `log --format=%s ${head}..HEAD`).split('\n');
    const kept = cgit('.', `merge-base --is-ancestor ${head} HEAD && echo y || echo n`) === 'y';
    const ahead = (await api('GET', '/remote')).json.ahead;
    const again = await api('POST', '/push', {});
    return pass(held && !late && ok(push) && sent === head && kept && made.auto && ok(made.page) && made.designer.value === true && log.length === 3
      && log[0] === `slow designer ${T}` && log[1] === `slow page ${T}` && ahead === 3 && ok(again) && bareRev('dev', 'gateway', 'refs/heads/main') === cgit('.', 'rev-parse HEAD'),
    `held=${held}; took ms ${JSON.stringify(took)}; answered only after the push did:${late || ' none'}; push ${push && push.status} ${push && push.text.slice(0, 160)} sent ${sent.slice(0, 7)} want ${head.slice(0, 7)}, still in the branch=${kept}; since: ${JSON.stringify(log)} ahead=${ahead}; page ${made.page && made.page.status} designer ${JSON.stringify(made.designer)}; again ${again.status} ${again.text.slice(0, 120)}`);
  });
  await editsDuringPull(true);
  await meanwhileCombined();
  await unreadableProjectFileCombined();
  await undecodableNameCombined();
  await removedProjectCombined();
  await check('Update from remote waiting on a slow remote holds up no commit (Combined): the page\'s and the Designer\'s are made while it waits, and it then refuses rather than discard them', async () => {
    const T = Date.now().toString(36);
    await until(async () => cgit('.', 'status --porcelain') === '', 60000, 1000);
    await api('POST', '/push', {});
    const r = await whileFetching(() => api('POST', '/update-from-remote', {}), T);
    const log = cgit('.', 'log -2 --format=%s').split('\n');
    const again = await api('POST', '/push', {});
    return pass(r.held && !r.late && r.made && r.did.status >= 400 && /commit\(s\) not on the remote/.test(r.did.text) && log[0] === `net designer ${T}` && log[1] === `net page ${T}` && ok(again),
      `${r.said}; update ${r.did.status} ${r.did.text.slice(0, 200)}; last two ${JSON.stringify(log)}; push ${again.status}`);
  });
  await check('Take ours then Take theirs on the same file, and the reverse, by the Designer\'s call (Combined, files of the config, outside the project): each leaves the side taken last on disk and in the index', async () => {
    await until(async () => cgit('.', 'status --porcelain') === '', 40000, 1000);
    try {
      return await retakeByDesigner('.', 'config/', (f) => `/${f}`, `${Date.now().toString(36).slice(-5)}c`, (F) => retakeMerge('.', 'dev', 'gateway', F,
        () => api('POST', '/push', {}), () => api('POST', '/config-pull', { resolve: true })));
    } finally {
      // Level with the remote, and no merge open, for the checks after, whatever happened above.
      if (refAt('.', 'MERGE_HEAD')) cgit('.', 'reset -q --hard origin/main');
      await api('POST', '/push', {});
    }
  });
  await check('Abort merge with a project in Combined puts the gateway repository\'s HEAD and files back and keeps the merge in a backup ref', async () => {
    const T = Date.now().toString(36).slice(-5);
    const PC = `projects/Example_A/${CODE}`;
    await until(async () => cgit('.', 'status --porcelain') === '', 40000, 1000);
    const code0 = cgit('.', `show HEAD:${PC}`) + '\n';
    remoteFiles('dev', 'gateway', { [PC]: code0 + `# theirs ${T}\n`, [`projects/Example_A/in-${T}.txt`]: 'in\n' }, `comb theirs2 ${T}`);
    const ours = commitFiles('.', { [PC]: code0 + `# ours ${T}\n` }, `comb ours2 ${T}`);
    await api('POST', '/config-fetch', {});
    const p = await api('POST', '/config-pull', { resolve: true });
    const a = await api('POST', '/merge-abort', { project: 'Example_A' });
    const out = { head: cgit('.', 'rev-parse HEAD') === ours, merge: refAt('.', 'MERGE_HEAD'), code: fileIn(PC).split('\n').includes(`# ours ${T}`) && !fileIn(PC).split('\n').includes(`# theirs ${T}`),
      incoming: dexec(`test -e ${DATA}/projects/Example_A/in-${T}.txt && echo y || echo n`), st: cgit('.', `status --porcelain -- ${PC} projects/Example_A/in-${T}.txt`),
      kept: a.json.backup ? /<<<<<<</.test(cgit('.', `show ${a.json.backup}:${PC}`)) : false, mid: (await api('GET', '/status')).json.midOperation || null };
    // Back level with the remote for the checks after these.
    cgit('.', 'reset -q --hard origin/main');
    commitFiles('.', { [PC]: combCode }, `comb put back ${T}`);
    await api('POST', '/push', {});
    await scanProjects();
    return pass(ok(p) && p.json.merging && ok(a) && out.head && out.merge === '' && out.code && out.incoming === 'n' && out.st === '' && out.kept && !out.mid,
      `pull ${p.status} ${p.text.slice(0, 120)}; abort ${a.status} ${a.text.slice(0, 160)}; ${JSON.stringify(out)}`);
  });
  await check('project-fetch, -pull and -push in Combined refuse, naming the gateway repository; nothing moves', async () => {
    const refs = () => srv(`git -C ${D}/dev/gateway.git for-each-ref --format='%(refname) %(objectname)'`) + srv(`git -C ${D}/dev/example-a.git for-each-ref --format='%(refname) %(objectname)'`);
    const before = refs();
    const out = [];
    for (const r of ['/project-fetch', '/project-pull', '/project-push']) out.push(await api('POST', r, { project: 'Example_A' }));
    return pass(out.every((r) => r.status === 409 && /in the gateway repository \(Combined layout\)/.test(r.json.error)) && refs() === before,
      out.map((r) => `${r.status} ${r.text.slice(0, 120)}`).join(' / '));
  });
  await check('gateway branch switch: refused dirty, then succeeds with content', async () => {
    remoteCommit('dev', 'gateway', `git checkout -qb gw-feature && printf "def hello():\\n\\treturn 'gw'\\n" > projects/Example_A/${CODE} && git commit -qam gw`, 'git push -q origin gw-feature');
    cgit('.', `fetch -q ${bare('dev', 'gateway')} +refs/heads/*:refs/remotes/origin/*`);
    dexec(`echo '# dirty' >> ${DATA}/projects/Example_A/${CODE}`);
    const d = await api('POST', '/branch-checkout', { project: 'Example_A', branch: 'origin/gw-feature' });
    cgit('.', `checkout -q -- projects/Example_A/${CODE}`);
    const r = await api('POST', '/branch-checkout', { project: 'Example_A', branch: 'origin/gw-feature' });
    const c = fileIn(`projects/Example_A/${CODE}`);
    const back = await api('POST', '/branch-checkout', { repo: 'config', branch: 'main' });
    return pass(d.json.refused === 'dirty' && r.json.ok && c.includes("'gw'") && back.json.ok, `dirty: ${d.text.slice(0, 120)}; switch: ${r.text.slice(0, 120)}; back: ${back.text.slice(0, 80)}`);
  });
  await check('Sync — replace keeps a gateway-only project and warns', async () => {
    dexec(`cp -r ${DATA}/projects/Example_B ${DATA}/projects/Example_C && sed -i 's/"Example_B"/"Example_C"/' ${DATA}/projects/Example_C/project.json`);
    await scanProjects();
    remoteCommit('dev', 'gateway', 'echo replaced > projects/Example_A/NOTES-replace.md && git add -A && git commit -qm "replace me"');
    const t0 = gwNow();
    const d = await api('POST', '/config-delivery', { mode: 'replace', branch: 'main', intervalSeconds: 3600 });
    const s = await api('POST', '/config-sync-now', {});
    const kept = dexec(`test -f ${DATA}/projects/Example_C/project.json && echo yes || echo no`);
    const got = fileIn('projects/Example_A/NOTES-replace.md');
    const w = (await events()).find((e) => e.outcome === 'warning' && /Example_C/.test(e.message) && Date.parse(e.timestamp) >= t0 - 5000);
    await api('POST', '/config-delivery', { mode: 'off', branch: 'main', intervalSeconds: 3600 });
    // Untracked, Example_C is uncommitted work: a later Sync — pull or layout switch refuses it.
    const del = await plat('DELETE', '/projects/Example_C');
    await sleep(4000);
    return pass(ok(d) && ok(s) && kept === 'yes' && got.includes('replaced') && w && del.status < 300, `delivery ${d.status} sync ${s.text.slice(0, 150)} kept=${kept} warn=${!!w}`);
  });
  await check('Sync — replace refuses a branch with no .gitignore and leaves the gateway\'s data alone', async () => {
    const BB = `no-ignore-${Date.now()}`;
    remoteCommit('dev', 'gateway', `git checkout -q --orphan ${BB} && git rm -rqf . && mkdir -p config && echo x > config/regtest-bare.txt && git add -A && git commit -qm "no .gitignore"`, `git push -q origin ${BB}`);
    const before = cgit('.', 'rev-parse HEAD');
    const d = await api('POST', '/config-delivery', { mode: 'replace', branch: BB, intervalSeconds: 3600 });
    const s = await api('POST', '/config-sync-now', {});
    const left = dexec(`cd ${DATA} && ls -d db ignition.conf .gitignore 2>/dev/null; true`).trim().split('\n').filter(Boolean);
    const after = cgit('.', 'rev-parse HEAD');
    await api('POST', '/config-delivery', { mode: 'off', branch: 'main', intervalSeconds: 3600 });
    srv(`git -C ${D}/dev/gateway.git branch -D ${BB} >/dev/null`);
    return pass(ok(d) && /no \.gitignore/.test(s.text) && left.length === 3 && after === before,
      `sync ${s.text.slice(0, 200)} left=${left.join(',')} head ${before.slice(0, 7)}→${after.slice(0, 7)}`);
  });
  await check('Update from remote refuses a branch with no .gitignore and leaves the gateway\'s data alone', async () => {
    const orig = srv(`git -C ${D}/dev/gateway.git rev-parse main`).trim();
    // A commit on main that deletes .gitignore: shared history, so only the guard stands in the way.
    remoteCommit('dev', 'gateway', `git rm -q .gitignore && git commit -qm "no .gitignore"`);
    const before = cgit('.', 'rev-parse HEAD');
    const u = await api('POST', '/update-from-remote', {});
    const left = dexec(`cd ${DATA} && ls -d db ignition.conf .gitignore config/resources/core/ignition/user-source/*/users.json 2>/dev/null; true`).trim().split('\n').filter(Boolean);
    const after = cgit('.', 'rev-parse HEAD');
    srv(`git -C ${D}/dev/gateway.git update-ref refs/heads/main ${orig}`);
    await api('POST', '/config-fetch', {});
    return pass(/no \.gitignore/.test(u.text) && ['db', 'ignition.conf', '.gitignore'].every((p) => left.includes(p)) && left.some((p) => p.endsWith('/users.json')) && after === before,
      `${u.status} ${u.text.slice(0, 200)} left=${left.join(',')} head ${before.slice(0, 7)}→${after.slice(0, 7)}`);
  });
  await check('Sync — pull merges the branch in (Combined)', async () => {
    remoteCommit('dev', 'gateway', 'echo pulled > projects/Example_A/NOTES-pull.md && git add -A && git commit -qm "pull me"');
    const d = await api('POST', '/config-delivery', { mode: 'pull', branch: 'main', intervalSeconds: 3600 });
    const s = await api('POST', '/config-sync-now', {});
    await api('POST', '/config-delivery', { mode: 'off', branch: 'main', intervalSeconds: 3600 });
    return pass(ok(d) && ok(s) && fileIn('projects/Example_A/NOTES-pull.md').includes('pulled'), `delivery ${d.status} ${d.text.slice(0, 100)} sync ${s.text.slice(0, 200)}`);
  });
  await check('config Sync now while a sync is running waits for it, then runs its own (Combined)', async () => {
    remoteCommit('dev', 'gateway', 'echo held > projects/Example_A/NOTES-held.md && git add -A && git commit -qm "held sync"');
    const d = await api('POST', '/config-delivery', { mode: 'pull', branch: 'main', intervalSeconds: 3600 });
    const h = await heldSyncNow('gateway', '/config-sync-now', {}, 'Sync now for the gateway repository waits');
    await api('POST', '/config-delivery', { mode: 'off', branch: 'main', intervalSeconds: 3600 });
    return pass(ok(d) && h.good && h.waited >= 1 && h.fetches >= 2 && fileIn('projects/Example_A/NOTES-held.md').includes('held'),
      `held=${h.held} results=${JSON.stringify(h.results)} waited=${h.waited} fetches=${h.fetches} ${h.before}`);
  });
  await check('runner release commits that project only (Combined)', async () => {
    const zip = makeZip('Example_B', 'Example_B release 3');
    const before = await topCommit();
    const r = await call('POST', `${GW}/data/git-config/runner-release?project=Example_B&version=1.0.2`, zip, { Authorization: 'Bearer ' + E.RUNNER_TOKEN, 'Content-Type': 'application/zip' });
    const c = await until(async () => { const t = await topCommit(); return t && t.hash !== before.hash ? t : null; }, 20000);
    const files = c ? (await api('GET', '/commit-files?hash=' + c.hash)).json.files || [] : [];
    return pass(ok(r) && files.length && files.every((f) => f.path.startsWith('projects/Example_B/')), `${r.status} ${r.text.slice(0, 120)} files=${files.map((f) => f.path).slice(0, 5).join(',')}`);
  });
  await check('project delivery other than Off / Runner — release refused in Combined', async () => {
    const r = await api('POST', '/delivery', { project: 'Example_A', delivery: 'sync-pull', branch: 'main' });
    return pass(refused(r), `${r.status} ${r.text.slice(0, 160)}`);
  });
  await check('Combined ignore rules: config globs scoped, projects/ rules apply, data.bin an ordinary tick', async () => {
    const text = (await api('GET', '/ignore')).json.text || '';
    dexec(`mkdir -p ${DATA}/projects/Example_A/ignition/script-python/db && printf 'x = 1\\n' > ${DATA}/projects/Example_A/ignition/script-python/db/code.py`);
    const db = ((await api('GET', '/tree?path=' + q('projects/Example_A/ignition/script-python/db'))).json.entries || []).find((e) => e.name === 'code.py');
    const gp = ((await api('GET', '/tree?path=' + q('projects/Example_A/ignition/global-props'))).json.entries || []).find((e) => e.name === 'data.bin');
    const lines = text.split('\n').map((l) => l.trim());
    const ok2 = lines.includes('!/projects/') && !lines.includes('!/projects/**') && lines.includes('/config/**/db/*')
      && lines.indexOf('/projects/*/ignition/global-props/data.bin') > lines.indexOf('# --- end of Combined layout ---');
    cgit('.', 'add projects/Example_A/ignition/script-python/db/code.py');
    cgit('.', 'commit -q -m "db package" --only projects/Example_A/ignition/script-python/db/code.py');
    return pass(ok2 && db && !db.excluded && (!gp || gp.excluded), `rules ok=${ok2} db/code.py excluded=${db && db.excluded} data.bin excluded=${gp && gp.excluded}`);
  });
  await check('switch to Separate refused for a project folder linked outside the data directory', async () => {
    dexec(`rm -rf /tmp/outside-project && mkdir -p /tmp/outside-project && cp ${DATA}/projects/Example_B/project.json /tmp/outside-project/ && ln -s /tmp/outside-project ${DATA}/projects/Linked`);
    const r = await api('POST', '/layout', { layout: 'separate', restoreHistory: true });
    dexec(`rm -f ${DATA}/projects/Linked; rm -rf /tmp/outside-project`);
    const s2 = (await api('GET', '/status')).json;
    const left = dexec(`test -d /tmp/outside-project/.git && echo yes || echo no`);
    return pass(refused(r) && /projects\/Linked/.test(r.text) && s2.layout === 'combined' && left === 'no', `${r.status} ${r.text.slice(0, 200)}`);
  });
  await check('switch to Separate refused for a leftover .git, naming the archive option', async () => {
    cgit('projects/Example_B', 'init -q');
    const r = await api('POST', '/layout', { layout: 'separate', restoreHistory: true });
    return pass(refused(r) && /Example_B already has its own .git/.test(r.text) && /Archive leftover/.test(r.text), `${r.status} ${r.text.slice(0, 220)}`);
  });
  await security('comb');
}

async function sep2() {
  phase = 'sep2';
  await check('switch back to Separate, restoring history', async () => {
    const r = await api('POST', '/layout', { layout: 'separate', restoreHistory: true, archiveLeftovers: true });
    const s = (await api('GET', '/status')).json;
    const g = (await api('GET', '/branch-graph?project=Example_A')).json;
    return pass(ok(r) && s.layout === 'separate' && r.json.restored >= 1 && (g.commits || []).some((c) => /Fixture example-a/.test(c.subject)),
      `${r.status} ${r.text.slice(0, 150)} scope=${g.scope}`);
  });
  await check('the leftover .git was archived, not lost', async () => {
    const a = dexec(`ls ${DATA}/var/git-archive | grep -c '^Example_B-leftover-' || true`);
    return pass(+a >= 1, `archived leftovers=${a}`);
  });
  await check('config change auto-commits only config/ (Separate again)', async () => {
    const { files } = await configChange();
    return pass(files.length && files.every((f) => f.path.startsWith('config/')), files.map((f) => f.path).join(','));
  });
  await check('Sync — pull works again with the kept credential', async () => {
    const d = await api('POST', '/delivery', { project: 'Example_A', delivery: 'sync-pull', branch: 'main', intervalSeconds: 3600 });
    remoteCommit('dev', 'example-a', `printf "def hello():\\n\\treturn 'v4'\\n" > ${CODE} && git commit -qam v4`);
    const s = await api('POST', '/sync-now', { project: 'Example_A' });
    await api('POST', '/delivery', { project: 'Example_A', delivery: 'off' });
    return pass(ok(d) && fileIn(`projects/Example_A/${CODE}`).includes("'v4'"), `delivery ${d.status} ${d.text.slice(0, 120)} sync ${s.text.slice(0, 200)}`);
  });
  await check('push again after the switch back', async () => {
    const p = await api('POST', '/push', {});
    return pass(ok(p) && p.json.to === 'main', `${p.status} ${p.text.slice(0, 200)}`);
  });
}

// Separate, 4.4.0: add a project from its repository; Fetch, Pull and Join for the gateway repository.
async function sep3() {
  phase = 'sep3';
  await check('read a repository: branches and a project name from its title', async () => {
    const r = await api('POST', '/project-add-peek', { url: `${SRV.dev}/example-b.git`, httpsCredentialId: credId.writer });
    return pass(ok(r) && (r.json.branches || []).includes('main') && r.json.defaultBranch === 'main' && r.json.suggestedName === 'Example_B',
      `${r.status} ${r.text.slice(0, 200)}`);
  });
  await check('add a project from its repository: it appears, loads and shows its branch', async () => {
    const r = await api('POST', '/project-add', { name: 'Example_D', url: `${SRV.dev}/example-b.git`, httpsCredentialId: credId.writer });
    const p = await until(async () => { const x = await project('Example_D'); return x && x.versioned ? x : null; }, 30000);
    const loaded = await until(async () => {
      const l = await plat('GET', '/projects/list');
      return /Example_D/.test(l.text) ? l : null;
    }, 60000, 3000);
    return pass(ok(r) && p && p.branch === 'main' && p.remoteUrl && loaded, `${r.status} ${r.text.slice(0, 160)} branch=${p && p.branch} loaded=${!!loaded}`);
  });
  await check('adding the same name again is refused', async () => {
    const r = await api('POST', '/project-add', { name: 'Example_D', url: `${SRV.dev}/example-b.git`, httpsCredentialId: credId.writer });
    return pass(refused(r) && /already a project/.test(r.text), `${r.status} ${r.text.slice(0, 160)}`);
  });
  await check('a branch with no project.json at its root is refused and leaves nothing behind', async () => {
    const r = await api('POST', '/project-add', { name: 'Example_E', url: `${SRV.dev}/gateway.git`, httpsCredentialId: credId.writer });
    const left = dexec(`test -e ${DATA}/projects/Example_E && echo yes || echo no; ls ${DATA}/var/git-module-add 2>/dev/null | wc -l`);
    return pass(refused(r) && /project.json/.test(r.text) && left.startsWith('no') && left.endsWith('0'), `${r.status} ${r.text.slice(0, 160)} left=${left.replace('\n', ' ')}`);
  });
  await check('Add from repository needs a pulling delivery in the policy', async () => {
    await api('POST', '/policy', { ...OPEN_POLICY, deliveryModes: ['off', 'runner'] });
    const r = await api('POST', '/project-add', { name: 'Example_G', url: `${SRV.dev}/example-b.git`, httpsCredentialId: credId.writer });
    await api('POST', '/policy', OPEN_POLICY);
    return pass(r.status === 403 && /Adding a project from its repository is off/.test(r.text), `${r.status} ${r.text.slice(0, 160)}`);
  });
  await check('a file: URL is refused', async () => {
    const r = await api('POST', '/project-add', { name: 'Example_F', url: 'file:///tmp/x.git', httpsCredentialId: credId.writer });
    return pass(r.status === 403, `${r.status} ${r.text.slice(0, 160)}`);
  });
  await plat('DELETE', '/projects/Example_D');
  await sleep(3000);

  await check('Fetch shows the remote ahead; Pull brings it in', async () => {
    await api('POST', '/push', {});
    remoteCommit('dev', 'gateway', 'echo pulled > config/regtest-pulled.md && git add -A && git commit -qm "pull me"');
    const f = await api('POST', '/config-fetch', {});
    const pl = await api('POST', '/config-pull', {});
    return pass(ok(f) && f.json.behind === 1 && !f.json.unrelated && ok(pl) && pl.json.changed && fileIn('config/regtest-pulled.md').includes('pulled'),
      `fetch ${f.text.slice(0, 120)}; pull ${pl.text.slice(0, 160)}`);
  });
  await check('pull and resolve conflicts on the gateway config repository: a plain Pull refuses with the files; with resolve the merge stays open; once resolved the auto-commit still commits nothing until Finish, which makes the merge commit, the gateway reloads the holiday, and the sweep then commits the waiting file', async () => {
    const T = Date.now().toString(36).slice(-5);
    const name = `regmerge-${T}`;
    const HP = `config/resources/core/ignition/holiday/${name}`;
    const MC = `config/regtest-mc-${T}.txt`;
    const MID = `config/regtest-mid-${T}.txt`;
    const c = await plat('POST', '/resources/ignition/holiday', [{ name, enabled: true, config: { date: '2026-12-25T00:00:00Z', repeatAnnually: true } }]);
    const committed = await until(async () => cgit('.', `ls-files ${HP}/config.json`) !== '' && cgit('.', `status --porcelain -- ${HP}`) === '', 40000, 1000);
    const pushed = await api('POST', '/push', {});
    const cfg0 = cgit('.', `show HEAD:${HP}/config.json`);
    const date = (d) => cfg0.replace(/2026-12-25/, d);
    const tip = remoteFiles('dev', 'gateway', { [`${HP}/config.json`]: date('2026-12-01'), [MC]: 'theirs\n' }, `theirs ${T}`);
    const ours = commitFiles('.', { [`${HP}/config.json`]: date('2026-12-02'), [MC]: 'ours\n' }, `ours ${T}`);
    await api('POST', '/config-fetch', {});
    const plain = await api('POST', '/config-pull', {});
    const theFiles = [`${HP}/config.json`, MC].sort();
    const plainLeft = { head: cgit('.', 'rev-parse HEAD') === ours, merge: refAt('.', 'MERGE_HEAD'), st: cgit('.', `status --porcelain -- ${HP} ${MC}`),
      listed: (await listedFiles('repo=config')).filter((x) => theFiles.includes(x)).join(',') };
    const p = await api('POST', '/config-pull', { resolve: true });
    const openListed = (await listedFiles('repo=config')).filter((x) => theFiles.includes(x)).sort().join(',');
    const mid = (await api('GET', '/status')).json.midOperation;
    const groups = ((await api('GET', '/conflicts?repo=config')).json.conflicts || []).map((g) => `${g.path}:${g.files.join('+')}`).join(',');
    const r1 = await api('POST', '/resolve-conflict', { repo: 'config', paths: [`${HP}/config.json`], take: 'theirs' });
    const r2 = await api('POST', '/resolve-conflict', { repo: 'config', paths: [MC], take: 'merged', content: 'both\n' });
    // Everything resolved: a commit now would complete the merge. The pull's own hold runs out and the
    // auto-committer tries the waiting change before this looks again.
    asGw(`echo waiting > ${DATA}/${MID}`);
    await flushRan();
    const held = { head: cgit('.', 'rev-parse HEAD') === ours, merge: refAt('.', 'MERGE_HEAD') === tip, mid: cgit('.', `status --porcelain -- ${MID}`) };
    const f = await api('POST', '/merge-finish', { repo: 'config' });
    const m = cgit('.', 'rev-parse HEAD');
    const done = { parents: parentsOf('.', m).join(',') === `${ours},${tip}`, meta: cgit('.', `log -1 --format='%an|%s' ${m}`),
      files: cgit('.', `diff --name-only ${ours} ${m}`).split('\n').sort().join(','), mc: fileIn(MC).trim(), cfg: /2026-12-01/.test(fileIn(`${HP}/config.json`)) };
    const reloaded = await until(async () => /2026-12-01/.test(JSON.stringify((await plat('GET', `/resources/find/ignition/holiday/${name}`)).json)), 30000, 1000);
    const swept = await until(async () => cgit('.', `ls-files ${MID}`) !== '' && cgit('.', 'rev-parse HEAD') !== m, 60000, 1000);
    asGw(`rm -rf ${DATA}/${HP} ${DATA}/${MID} ${DATA}/${MC}`);
    await plat('POST', '/scan/config');
    await until(async () => cgit('.', `status --porcelain -- ${HP} ${MID} ${MC}`) === '', 40000, 1000);
    await api('POST', '/push', {});
    return pass(ok(c) && committed && ok(pushed) && plain.status === 409 && JSON.stringify(plain.json.conflicts) === JSON.stringify([`${HP}/config.json`, MC].sort())
      && plainLeft.head && plainLeft.merge === '' && plainLeft.st === '' && plainLeft.listed === ''
      && ok(p) && p.json.merging && openListed === theFiles.join(',') && /merge is in progress/.test(mid || '')
      && groups === [`${HP}:${HP}/config.json`, `${MC}:${MC}`].sort().join(',') && ok(r1) && ok(r2)
      && held.head && held.merge && held.mid === `?? ${MID}` && ok(f) && done.parents && done.meta === 'admin|Merge origin/main'
      && done.files === [`${HP}/config.json`, MC].sort().join(',') && done.mc === 'both' && done.cfg && reloaded && swept,
    `holiday ${c.status} committed=${!!committed} push ${pushed.status}; plain ${plain.status} ${plain.text.slice(0, 200)} ${JSON.stringify(plainLeft)}; pull ${p.status} ${p.text.slice(0, 120)} listed open ${openListed} mid="${mid}"; groups ${groups}; resolves ${r1.status} ${r2.status}; held ${JSON.stringify(held)}; finish ${f.status} ${f.text.slice(0, 120)} ${JSON.stringify(done)}; reloaded ${!!reloaded}; swept after ${!!swept}`);
  });
  await check('Update from main: merge commit, up to date, conflict undone; Delete refuses unpushed work', async () => {
    remoteCommit('dev', 'gateway', 'git checkout -qb task-x && echo x > config/regtest-x.md && git add -A && git commit -qm "task x"');
    await api('POST', '/config-fetch', {});
    const sw = await api('POST', '/branch-checkout', { repo: 'config', branch: 'origin/task-x' });
    remoteCommit('dev', 'gateway', 'echo moved > config/regtest-moved.md && git add -A && git commit -qm "main moved"');
    const mainTip = bareRev('dev', 'gateway', 'main');
    const u1 = await api('POST', '/config-update-from', { branch: 'main' });
    const second = cgit('.', 'rev-parse HEAD^2');
    const u2 = await api('POST', '/config-update-from', { branch: 'main' });
    // A conflict: the same file changed on both sides. Nothing may be left half-merged.
    dexec(`echo local > ${DATA}/config/regtest-c.md`);
    cgit('.', 'add config/regtest-c.md');
    cgit('.', 'commit -q -m local-c');
    const head = cgit('.', 'rev-parse HEAD');
    remoteCommit('dev', 'gateway', 'echo remote > config/regtest-c.md && git add -A && git commit -qm "remote c"');
    const u3 = await api('POST', '/config-update-from', { branch: 'main' });
    const clean = cgit('.', 'status --porcelain').trim() === '';
    // The read itself must answer: a failed call lists nothing, and !listedC would pass on it.
    const listRead = await api('GET', '/uncommitted?repo=config');
    const listedC = (listRead.json.changes || []).flatMap((c) => c.files).includes('config/regtest-c.md');
    const mid = (await api('GET', '/status')).json.midOperation;
    const refusedUnpushed = await api('POST', '/branch-delete', { repo: 'config', branch: 'task-x' });
    const refusedCurrent = await api('POST', '/branch-delete', { repo: 'config', branch: 'task-x', force: true });
    return pass(ok(sw) && sw.json.ok && ok(u1) && u1.json.kind === 'merge' && second === mainTip
      && ok(u2) && u2.json.kind === 'up-to-date'
      && u3.json.kind === 'conflict' && u3.json.files.includes('config/regtest-c.md') && clean && ok(listRead) && !listedC && !mid && cgit('.', 'rev-parse HEAD') === head
      && refusedUnpushed.json.ok === false && refusedUnpushed.json.kind === 'protected' && refusedCurrent.json.kind === 'protected',
    `switch ${sw.text.slice(0, 80)}; merge ${u1.text.slice(0, 120)} p2=${second === mainTip}; again ${u2.text.slice(0, 80)}; conflict ${u3.text.slice(0, 160)} clean=${clean} listed=${listedC} mid=${mid}; delete-current ${refusedUnpushed.text.slice(0, 100)}`);
  });
  await check('Delete branch: unpushed refused then forced (its commits kept in a backup ref); merged + gone is pruned on Fetch; MERGED is against the default branch', async () => {
    await api('POST', '/branch-checkout', { repo: 'config', branch: 'main' });
    const byDefault = (await api('GET', '/branch-graph?repo=config')).json.pruneMergedOnFetch;
    await api('POST', '/branch-prune', { on: false });
    const unpushed = await api('POST', '/branch-delete', { repo: 'config', branch: 'task-x' });
    const taskTip = cgit('.', 'rev-parse task-x');
    const forced = await api('POST', '/branch-delete', { repo: 'config', branch: 'task-x', force: true });
    // The forced-away commits are kept: a backup ref on top of the old tip, named in the answer.
    const kept = cgit('.', "for-each-ref --format='%(refname)' refs/gitcfg/backup/").split('\n').filter((r) => /-delete-task-x(-\d+)?$/.test(r)).pop() || '';
    const keptTip = kept ? cgit('.', `rev-parse ${kept}^`) : '';
    remoteCommit('dev', 'gateway', 'git checkout -qb done-1 && echo d > config/regtest-d.md && git add -A && git commit -qm "done 1"', 'git push -q origin done-1');
    remoteCommit('dev', 'gateway', 'git merge -q --ff-only origin/done-1', 'git push -q origin HEAD:main');
    await api('POST', '/config-fetch', {});
    await api('POST', '/branch-checkout', { repo: 'config', branch: 'origin/done-1' });
    await api('POST', '/branch-checkout', { repo: 'config', branch: 'main' });
    const g1 = (await api('GET', '/branch-graph?repo=config')).json;
    const done = g1.branches.find((b) => b.name === 'done-1');
    const mainB = g1.branches.find((b) => b.name === 'main');
    remoteCommit('dev', 'gateway', 'true', 'git push -q origin :done-1');
    const f0 = await api('POST', '/config-fetch', {});
    const gone = (await api('GET', '/branch-graph?repo=config')).json.branches.find((b) => b.name === 'done-1');
    const set = await api('POST', '/branch-prune', { on: true });
    const f1 = await api('POST', '/config-fetch', {});
    const after = (await api('GET', '/branch-graph?repo=config')).json;
    await api('POST', '/branch-prune', { on: false });
    return pass(byDefault === true && unpushed.json.ok === false && unpushed.json.kind === 'unpushed' && forced.json.ok === true
      && kept && keptTip === taskTip && forced.json.message.includes(kept)
      && done && done.mergedInto === 'origin/main' && mainB && !mainB.mergedInto && g1.defaultBase === 'origin/main'
      && gone && gone.gone === true && f0.json.pruned.length === 0
      && ok(set) && f1.json.pruned.includes('done-1') && !after.branches.some((b) => b.name === 'done-1'),
    `unpushed ${unpushed.text.slice(0, 100)}; forced ${forced.text.slice(0, 160)} backup ${kept} on ${keptTip.slice(0, 7)}/${taskTip.slice(0, 7)}; done=${JSON.stringify(done && done.mergedInto)} default=${g1.defaultBase}; gone=${gone && gone.gone}; fetch ${f1.text.slice(0, 120)}`);
  });
  await check('Fetch reports a deleted checked-out branch as information; pull request state says why it is off', async () => {
    remoteCommit('dev', 'gateway', 'git checkout -qb vanish && echo v > config/regtest-v.md && git add -A && git commit -qm vanish', 'git push -q origin vanish');
    await api('POST', '/config-fetch', {});
    await api('POST', '/branch-checkout', { repo: 'config', branch: 'origin/vanish' });
    remoteCommit('dev', 'gateway', 'true', 'git push -q origin :vanish');
    const f = await api('POST', '/config-fetch', {});
    await api('POST', '/branch-checkout', { repo: 'config', branch: 'main' });
    await api('POST', '/branch-delete', { repo: 'config', branch: 'vanish', force: true });
    const prs = await api('GET', '/branch-prs');
    const bad = await api('POST', '/branch-prs-settings', { provider: 'github', apiBase: 'http://plain.example', credentialId: 0 });
    return pass(ok(f) && f.json.goneBranch === 'vanish' && prs.status === 200 && (prs.json.error || '').length > 0 && Object.keys(prs.json.byBranch).length === 0
      && bad.status >= 400,
    `fetch ${f.text.slice(0, 140)}; prs ${prs.text.slice(0, 200)}; http base ${bad.status}`);
  });
  await check('Delete versioning while the page reads the remote leaves no .git; Remove remote with no repository makes none', async () => {
    // The page reads /remote every few seconds. A read that passed its "initialised?" check and
    // then waited for the repository lock while the delete held it wrote origin into the .git the
    // delete had just removed: a .git holding only config, initialised with no commits.
    const gitDir = () => dexec(`ls -A ${DATA}/.git 2>/dev/null | tr '\\n' ' ' || true`).trim();
    const left = [];
    for (let round = 1; round <= 3; round++) {
      let reading = true;
      const readers = Array.from({ length: 6 }, async () => { while (reading) await api('GET', '/remote'); });
      await sleep(500);
      const d = await api('POST', '/deinit', {});
      reading = false;
      await Promise.all(readers);
      const there = gitDir();
      if (!ok(d) || there) left.push(`round ${round}: deinit ${d.status} .git=[${there}]`);
      if (there) dexec(`rm -rf ${DATA}/.git`);
      if (round < 3) await api('POST', '/init', {});
    }
    // The remote is kept; removing it must not make a repository either.
    const had = (await api('GET', '/remote')).json.configured;
    const rr = await api('POST', '/remote-remove', {});
    const made = gitDir();
    if (made) dexec(`rm -rf ${DATA}/.git`);
    const back = await api('POST', '/remote', { uri: `${SRV.dev}/gateway.git`, branch: 'main', mode: 'inline', username: 'writer', password: E.W_PW });
    const i = await api('POST', '/init', {});
    return pass(!left.length && had && ok(rr) && !made && ok(back) && ok(i),
      `${left.join('; ') || 'no .git after any delete'}; remote kept=${had}; remove ${rr.status} .git=[${made}]; remote again ${back.status} init ${i.status}`);
  });
  await pushWithNoRepository();
  await check('Delete versioning while fetches, pulls and merges are on the network leaves no .git', async () => {
    // Fetch, Pull, Merge this branch in and Match remote's preview fetch outside the repository lock,
    // so a slow remote holds nothing up. One still on the network when the delete removed .git
    // wrote FETCH_HEAD, refs and objects back into a new one.
    const gitDir = () => dexec(`ls -A ${DATA}/.git 2>/dev/null | tr '\\n' ' ' || true`).trim();
    const T = Date.now().toString(36).slice(-5);
    const calls = [['/config-fetch', {}], ['/config-pull', {}], ['/config-update-from', { branch: 'main' }], ['/config-match-remote', { confirm: false }]];
    const left = [];
    let sent = 0;
    for (let round = 1; round <= 3; round++) {
      remoteCommit('dev', 'gateway', `echo ${round} > config/zz-race-${T}-${round}.txt && git add -A && git commit -qm "race ${T} ${round}"`);
      let going = true;
      const loops = Array.from({ length: 8 }, async (_, i) => {
        for (let k = i; going; k++) { const [r, b] = calls[k % calls.length]; await api('POST', r, b); sent++; }
      });
      await sleep(1500);
      const d = await api('POST', '/deinit', {});
      going = false;
      await Promise.all(loops);
      await sleep(1000);
      const there = gitDir();
      if (!ok(d) || there) left.push(`round ${round}: deinit ${d.status} .git=[${there}]`);
      if (there) dexec(`rm -rf ${DATA}/.git`);
      const i = await api('POST', '/init', {});
      if (!ok(i)) left.push(`round ${round}: init ${i.status} ${i.text.slice(0, 120)}`);
    }
    return pass(!left.length && sent > 12, `${left.join('; ') || 'no .git after any delete'}; ${sent} requests sent`);
  });
  await check('Delete versioning keeps the remote; a new repository joins the remote history', async () => {
    const d = await api('POST', '/deinit', {});
    const kept = (await api('GET', '/remote')).json.configured;
    const i = await api('POST', '/init', {});
    const f = await api('POST', '/config-fetch', {});
    const refusedPush = await api('POST', '/push', {});
    const remoteTip = bareRev('dev', 'gateway', 'main');
    const j = await api('POST', '/config-join', {});
    const parent = cgit('.', 'rev-parse HEAD~1');
    const p = await api('POST', '/push', {});
    const again = await api('POST', '/config-join', {});
    return pass(ok(d) && kept && ok(i) && f.json.unrelated === true && refused(refusedPush) && ok(j) && parent === remoteTip
      && ok(p) && refused(again),
    `deinit ${d.status} kept=${kept} unrelated=${f.json.unrelated} push-before ${refusedPush.status} join ${j.status} ${j.text.slice(0, 120)} parent ok=${parent === remoteTip} push ${p.status} ${p.text.slice(0, 100)} again ${again.status}`);
  });
  await check('Join remote history waiting on a slow remote holds up no commit: one made meanwhile is kept, in what is committed on top and under the ref that keeps the old history', async () => {
    const T = Date.now().toString(36);
    await until(async () => cgit('.', 'status --porcelain') === '', 60000, 1000);
    await api('POST', '/push', {});
    await api('POST', '/deinit', {});
    await api('POST', '/init', {});
    const remoteTip = bareRev('dev', 'gateway', 'main');
    const r = await whileFetching(() => api('POST', '/config-join', {}), T, false);
    const parent = cgit('.', 'rev-parse HEAD~1');
    const kept = cgit('.', 'log --format=%s refs/git-module/before-join').split('\n').includes(`net page ${T}`);
    const file = cgit('.', `ls-tree -r --name-only HEAD -- config/regtest-net-${T}.txt`);
    const p = await api('POST', '/push', {});
    return pass(r.held && !r.late && r.made && ok(r.did) && parent === remoteTip && kept && !!file && ok(p),
      `${r.said}; join ${r.did.status} ${r.did.text.slice(0, 160)} parent ok=${parent === remoteTip} kept=${kept} file=${file}; push ${p.status} ${p.text.slice(0, 100)}`);
  });
}

// ── audit ─────────────────────────────────────────────────────────────────────────────────────
// A local audit profile set as the gateway's own (Security > General Settings); the module's
// default setting follows it, so this also proves the default.
const AUDIT = 'GitAudit';
async function auditSetup() {
  const names = (await plat('GET', '/resources/names/ignition/audit-profile')).json;
  if (!JSON.stringify(names).includes(AUDIT)) {
    const r = await plat('POST', '/resources/ignition/audit-profile', [{ name: AUDIT, enabled: true,
      config: { profile: { type: 'local', retentionDays: 1 }, settings: {} } }]);
    if (!ok(r)) throw new Error('audit profile ' + r.status + ' ' + r.text.slice(0, 200));
  }
  const sec = (await plat('GET', '/resources/singleton/ignition/security-properties')).json;
  if (sec.config.gatewayAuditProfile !== AUDIT) {
    const r = await plat('PUT', '/resources/ignition/security-properties', [{ name: 'security-properties',
      collection: 'core', signature: sec.signature, config: { ...sec.config, gatewayAuditProfile: AUDIT } }]);
    if (!ok(r)) throw new Error('gateway audit profile ' + r.status + ' ' + r.text.slice(0, 200));
  }
}
// The module's rows since t0 (its actions all start "git "). Writes are queued, so wait a moment.
async function auditRows(t0, settle = 2500) {
  await sleep(settle);
  const r = await plat('GET', `/audit/log/${AUDIT}?startTime=${t0 - 1000}&actionFilter=git%25&limit=1000`);
  return (r.json.items || []).filter((i) => i.action.startsWith('git '));
}
// The rows `fn` adds: a baseline taken once queued writes have drained, then what is new since it.
// Matching rows, not a time window, so the earlier checks' rows never count even when the
// gateway's clock runs at a different rate from this machine's.
async function newRows(fn) {
  const since = gwNow() - 60000;
  const key = (i) => JSON.stringify(i);
  const seen = new Set((await auditRows(since)).map(key));
  await fn();
  return (await auditRows(since)).filter((i) => !seen.has(key(i)));
}
// Exactly one row of `action` since t0, with `match` (a regexp) in its target + value.
async function oneRow(t0, action, fn, match) {
  const before = gwNow();
  const out = await fn();
  const rows = (await auditRows(Math.min(t0, before))).filter((i) => i.action === action);
  const text = rows.map((i) => `${i.actor} ${i.actionTarget} ${i.actionValue}`).join(' | ');
  return pass(rows.length === 1 && rows[0].actor && (!match || match.test(`${rows[0].actionTarget} ${rows[0].actionValue}`))
    && (out === undefined || out), `${rows.length} row(s): ${text.slice(0, 250)}`);
}

async function audit() {
  phase = 'audit';
  await check('gateway audit profile in use by default', async () => {
    await auditSetup();
    const a = (await api('GET', '/audit')).json;
    return pass(a.enabled && a.profile === '' && a.gatewayHasProfile && (a.profiles || []).includes(AUDIT), JSON.stringify(a));
  });
  await check('push writes one row (user, branch, commit)', async () => {
    await configChange();
    return oneRow(gwNow(), 'git push', async () => ok(await api('POST', '/push', {})), /branch=main; commit=[0-9a-f]{40}/);
  });
  await check('credential added and removed write one row each', async () => {
    const t0 = gwNow();
    const c = await api('POST', '/credentials', { type: 'HTTPS', host: 'audit.example.com', username: 'auditor', mode: 'inline', password: 'x' });
    await api('POST', '/credential-remove', { type: 'HTTPS', id: c.json.id });
    const rows = await auditRows(t0);
    const add = rows.filter((i) => i.action === 'git credential added');
    const rm = rows.filter((i) => i.action === 'git credential removed');
    return pass(add.length === 1 && rm.length === 1 && /auditor@audit.example.com/.test(add[0].actionValue) && add[0].actor === 'admin',
      rows.map((i) => `${i.action}: ${i.actionValue}`).join(' | '));
  });
  await check('policy change writes one row with the settings', async () =>
    oneRow(gwNow(), 'git policy change', async () => ok(await api('POST', '/policy', OPEN_POLICY)), /push on, .*GitHub-merged only off/));
  await check('branch switch writes one row', async () => {
    remoteCommit('dev', 'example-a', 'git checkout -qb audit-branch && git commit -q --allow-empty -m audit', 'git push -q origin audit-branch');
    cgit('projects/Example_A', `fetch -q ${bare('dev', 'example-a')} +refs/heads/*:refs/remotes/origin/*`);
    const r = await oneRow(gwNow(), 'git branch switch',
      async () => (await api('POST', '/branch-checkout', { project: 'Example_A', branch: 'origin/audit-branch' })).json.ok,
      /^Example_A branch=audit-branch; commit=[0-9a-f]{40}/);
    await api('POST', '/branch-checkout', { project: 'Example_A', branch: 'main' });
    return r;
  });
  await check('delivery installed (Sync — pull) writes one row', async () => {
    await api('POST', '/delivery', { project: 'Example_A', delivery: 'sync-pull', branch: 'main', intervalSeconds: 3600 });
    remoteCommit('dev', 'example-a', `printf "def hello():\\n\\treturn 'audit'\\n" > ${CODE} && git commit -qam audit`);
    return oneRow(gwNow(), 'git delivery installed', async () => /pulled/.test((await api('POST', '/sync-now', { project: 'Example_A' })).json.result || ''),
      /^Example_A branch=main; commit=[0-9a-f]{40}; Sync — pull/);
  });
  await check('Pull writes one row when commits come in, none when up to date', async () => {
    await api('POST', '/push', {});
    remoteCommit('dev', 'gateway', 'echo audit > config/regtest-audit-pull.md && git add -A && git commit -qm "audit pull"');
    const t0 = gwNow();
    await api('POST', '/config-fetch', {});
    const a = await api('POST', '/config-pull', {});
    const b = await api('POST', '/config-pull', {});
    const rows = (await auditRows(t0)).filter((i) => i.action === 'git pull');
    return pass(a.json.changed && !b.json.changed && rows.length === 1 && /commit=[0-9a-f]{40}/.test(rows[0].actionValue),
      `pull1 ${a.text.slice(0, 80)} pull2 ${b.text.slice(0, 60)} rows=${rows.length}`);
  });
  await check('a Designer\'s Push and the gateway repository\'s write the commit that went, and where, though another is made and the remote changed meanwhile', async () => {
    const R = 'projects/Example_A';
    await api('POST', '/project-pull', { project: 'Example_A' });
    cgit(R, 'commit -q --allow-empty -m "audit sent"');
    const sent = cgit(R, 'rev-parse HEAD');
    let t0 = gwNow();
    const a = await whileHeld('hold-push-example-a', async () => (await designerRpc('Example_A', [['push', 'Example_A', 'admin', 'origin', false, false, false]]))[0], async () => cgit(R, 'commit -q --allow-empty -m "audit later"'), 'project=Example_A');
    const des = (await auditRows(t0)).filter((i) => i.action === 'git push' && /^Example_A/.test(i.actionTarget)).map((i) => i.actionValue);
    await api('POST', '/project-push', { project: 'Example_A' });
    await configChange();
    await api('POST', '/push', {});
    await api('POST', '/commit-hold', { repo: 'config' });
    writeIn(`config/audit-sent.txt`, `${Date.now()}\n`);
    cgit('.', 'add config/audit-sent.txt'); cgit('.', 'commit -q -m "audit gw sent" -- config/audit-sent.txt');
    const gw = cgit('.', 'rev-parse HEAD');
    t0 = gwNow();
    const had = new Set((await auditRows(t0)).map((i) => JSON.stringify(i)));
    const b = await whileHeld('hold-push-gateway', () => api('POST', '/push', {}), async () => cgit('.', 'commit -q --allow-empty -m "audit gw later"'), 'repo=config');
    const page = (await auditRows(t0)).filter((i) => i.action === 'git push' && !had.has(JSON.stringify(i))).map((i) => i.actionValue);
    return pass(a.held && a.done.value === true && des.length === 1 && des[0].includes(sent) && /remote=\S*example-a/.test(des[0]) && b.held && ok(b.done) && page.length === 1 && page[0].includes(gw),
      `Designer sent ${sent}: ${JSON.stringify(des)}; page sent ${gw}: ${JSON.stringify(page)} ${b.done.status}`);
  });
  await check('project Push and Pull (Changes tab) write one row each, naming the credential; a Pull with nothing new writes none', async () => {
    const R = 'projects/Example_A';
    const sync = await api('POST', '/project-pull', { project: 'Example_A' });
    cgit(R, 'commit -q --allow-empty -m "audit project push"');
    const t0 = gwNow();
    const p = await api('POST', '/project-push', { project: 'Example_A' });
    remoteCommit('dev', 'example-a', 'git commit -q --allow-empty -m "audit project pull"');
    const a = await api('POST', '/project-pull', { project: 'Example_A' });
    const b = await api('POST', '/project-pull', { project: 'Example_A' });
    const rows = (await auditRows(t0)).map((i) => ({ action: i.action, actor: i.actor, text: `${i.actionTarget} ${i.actionValue}` }))
      .filter((i) => /^Example_A /.test(i.text));
    const push = rows.filter((i) => i.action === 'git push');
    const pull = rows.filter((i) => i.action === 'git pull');
    return pass(ok(sync) && ok(p) && a.json.changed && !b.json.changed && push.length === 1 && pull.length === 1 && push[0].actor === 'admin'
      && /commit=[0-9a-f]{40}.*credential of admin; from the Versioning page/.test(push[0].text) && /from the Versioning page/.test(pull[0].text),
    `push ${p.status} pull ${a.text.slice(0, 80)} / ${b.text.slice(0, 60)}; rows ${JSON.stringify(rows).slice(0, 400)}`);
  });
  await check('reset, discard and undo from the page write one row each', async () => {
    const R = 'projects/Example_A';
    const base = cgit(R, 'rev-parse HEAD');
    emptyCommit(R, 'audit reset');
    const t0 = gwNow();
    const r = await api('POST', '/reset', { project: 'Example_A', sha: base, mode: 'mixed' });
    const u = await api('POST', '/undo', { project: 'Example_A' });
    writeIn(`${R}/aud-discard.txt`, 'x\n');
    const d = await api('POST', '/discard', { project: 'Example_A', paths: ['aud-discard.txt'] });
    const rows = (await auditRows(t0)).map((i) => ({ action: i.action, actor: i.actor, text: `${i.actionTarget} ${i.actionValue}` }))
      .filter((i) => /^Example_A /.test(i.text));
    const one = (a, re) => { const x = rows.filter((i) => i.action === a); return x.length === 1 && x[0].actor === 'admin' && re.test(x[0].text); };
    return pass(ok(r) && ok(u) && ok(d) && one('git reset', /mixed reset from [0-9a-f]{40}; from the Versioning page/) && one('git undo', /undid the reset/)
      && one('git discard', /discarded 1 file\(s\) of 1 resource\(s\); backup refs\/gitcfg\/backup\//),
    `${r.status} ${u.status} ${d.status}; rows ${JSON.stringify(rows).slice(0, 500)}`);
  });
  await check('stash, pop, apply and drop from the page write one row each', async () => {
    const R = 'projects/Example_A';
    const A = { project: 'Example_A' };
    writeIn(`${R}/aud-stash.txt`, 'x\n');
    const t0 = gwNow();
    const s = await api('POST', '/stash', { ...A, message: 'aud one' });
    const p = await api('POST', '/stash-pop', { ...A, sha: s.json.sha });
    const s2 = await api('POST', '/stash', { ...A, message: 'aud two' });
    const a = await api('POST', '/stash-apply', { ...A, sha: s2.json.sha });
    const d = await api('POST', '/stash-drop', { ...A, sha: s2.json.sha });
    asGw(`rm -f ${DATA}/${R}/aud-stash.txt`);
    const rows = (await auditRows(t0)).map((i) => ({ action: i.action, actor: i.actor, text: `${i.actionTarget} ${i.actionValue}` }))
      .filter((i) => /^Example_A /.test(i.text));
    const one = (act, re) => { const x = rows.filter((i) => i.action === act); return x.length === 1 && x[0].actor === 'admin' && re.test(x[0].text); };
    const stashes = rows.filter((i) => i.action === 'git stash');
    return pass(ok(s) && ok(p) && ok(s2) && ok(a) && ok(d) && stashes.length === 2 && stashes.every((i) => i.actor === 'admin' && /stashed 1 file\(s\) as "On main: aud (one|two)"; from the Versioning page/.test(i.text))
      && one('git stash pop', /popped "On main: aud one", 1 file\(s\); from the Versioning page/) && one('git stash apply', /applied "On main: aud two", 1 file\(s\)/)
      && one('git stash drop', /dropped "On main: aud two"/),
    `${s.status} ${p.status} ${s2.status} ${a.status} ${d.status}; rows ${JSON.stringify(rows).slice(0, 700)}`);
  });
  await check('conflict resolve, merge finish and merge abort from the page write one row each', async () => {
    const R = 'projects/Example_B';
    const B = { project: 'Example_B' };
    const merge = (side) => rsh(`docker exec -u 2003 ${E.CONTAINER} git -c safe.directory='*' -c user.name=regtest -c user.email=r@example.com -C ${DATA}/${R} merge -q ${side}`, { allowFail: true });
    const conflict = (n) => {
      const main = cgit(R, 'rev-parse --abbrev-ref HEAD');
      cgit(R, `checkout -q -b aud-side-${n}`);
      commitFiles(R, { [`aud-m${n}.txt`]: 'side\n' }, `aud side ${n}`);
      cgit(R, `checkout -q ${main}`);
      commitFiles(R, { [`aud-m${n}.txt`]: 'main\n' }, `aud main ${n}`);
      merge(`aud-side-${n}`);
      return refAt(R, 'MERGE_HEAD');
    };
    const m1 = conflict(1);
    const t0 = gwNow();
    const r = await api('POST', '/resolve-conflict', { ...B, paths: ['aud-m1.txt'], take: 'ours' });
    const f = await api('POST', '/merge-finish', B);
    const m2 = conflict(2);
    const a = await api('POST', '/merge-abort', B);
    cgit(R, 'branch -D aud-side-1 aud-side-2');
    const rows = (await auditRows(t0)).map((i) => ({ action: i.action, actor: i.actor, text: `${i.actionTarget} ${i.actionValue}` }))
      .filter((i) => /^Example_B /.test(i.text));
    const one = (act, re) => { const x = rows.filter((i) => i.action === act); return x.length === 1 && x[0].actor === 'admin' && re.test(x[0].text); };
    return pass(m1 && m2 && ok(r) && ok(f) && ok(a) && one('git conflict resolve', /took ours for aud-m1\.txt; from the Versioning page/)
      && one('git merge finish', /merge commit over [0-9a-f]{40}, 0 file\(s\) changed; from the Versioning page/)
      && one('git merge abort', /aborted the merge, 1 file\(s\) put back; backup refs\/gitcfg\/backup\/.*-merge-abort; from the Versioning page/),
    `merges ${m1} ${m2}; ${r.status} ${f.status} ${a.status}; rows ${JSON.stringify(rows).slice(0, 700)}`);
  });
  await check('header Abort merge (POST /abort-merge) is refused with Reset and undo off and the merge stays open; then it writes one git merge abort row from the page header', async () => {
    const F = `config/aud-hm-${Date.now().toString(36).slice(-5)}.txt`;
    // Theirs is a commit off HEAD's line, made and stepped back from without a checkout.
    const side = commitFiles('.', { [F]: 'side\n' }, 'aud header side');
    cgit('.', 'reset -q --soft HEAD~1');
    commitFiles('.', { [F]: 'main\n' }, 'aud header main');
    rsh(`docker exec -u 2003 ${E.CONTAINER} git -c safe.directory='*' -c user.name=regtest -c user.email=r@example.com -C ${DATA} merge -q ${side}`, { allowFail: true });
    const open = refAt('.', 'MERGE_HEAD');
    await api('POST', '/policy', { ...OPEN_POLICY, resetUndo: false });
    const off = await api('POST', '/abort-merge', {});
    await api('POST', '/policy', OPEN_POLICY);
    const still = refAt('.', 'MERGE_HEAD');
    const t0 = gwNow();
    const a = await api('POST', '/abort-merge', {});
    const gone = refAt('.', 'MERGE_HEAD');
    const rows = (await auditRows(t0)).filter((i) => i.action === 'git merge abort')
      .map((i) => ({ actor: i.actor, text: `${i.actionTarget} ${i.actionValue}` }));
    cgit('.', `rm -q ${F}`);
    cgit('.', `commit -q -m 'aud header cleanup' -- ${F}`);
    return pass(open === side && off.status === 403 && /^Reset, discard and undo are off/.test(off.json.error || '') && still === side
      && ok(a) && /^refs\/gitcfg\/backup\/.*-merge-abort$/.test(a.json.backup || '') && gone === ''
      && rows.length === 1 && rows[0].actor === 'admin' && /aborted the merge, 1 file\(s\) put back; backup refs\/gitcfg\/backup\/.*-merge-abort; from the page header$/.test(rows[0].text),
    `merge ${open} want ${side}; reset off ${off.status} ${off.json.error}; still ${still}; abort ${a.status} ${a.text.slice(0, 160)}; after ${gone}; rows ${JSON.stringify(rows).slice(0, 500)}`);
  });
  await check('project added from repository writes one row', async () => {
    const r = await oneRow(gwNow(), 'git project added from repository', async () =>
      ok(await api('POST', '/project-add', { name: 'Example_D', url: `${SRV.dev}/example-b.git`, httpsCredentialId: credId.writer })),
    /^Example_D branch=main; commit=[0-9a-f]{40}/);
    await plat('DELETE', '/projects/Example_D');
    // The module drops a deleted project's records 5 s later; let that land before the next check.
    await sleep(9000);
    return r;
  });
  await check('a busy sync loop with nothing to install writes no rows', async () => {
    const t0 = gwNow();
    const rows = await newRows(async () => {
      // Each sync-now fetches; with nothing new it installs nothing.
      for (let i = 0; i < 12; i++) await api('POST', '/sync-now', { project: 'Example_A' });
      await configChange(); // an auto-commit
      await configChange();
    });
    // Nor any of the platform's own rows for this module's records (none was saved).
    const ours = (await plat('GET', `/audit/log/${AUDIT}?startTime=${t0}&targetFilter=%25com.operametrix%25&limit=1000`)).json.items || [];
    await api('POST', '/delivery', { project: 'Example_A', delivery: 'off' });
    return pass(rows.length === 0 && ours.length === 0, `git rows=${rows.map((i) => i.action).join(',')} module-resource rows=${ours.length}`);
  });
  await check('runner release writes one row', async () => {
    await api('POST', '/delivery', { project: 'Example_B', delivery: 'runner-release' });
    return oneRow(gwNow(), 'git delivery installed', async () => ok(await call('POST', `${GW}/data/git-config/runner-release?project=Example_B&version=9.9.9`,
      makeZip('Example_B', 'Example_B audit release'), { Authorization: 'Bearer ' + E.RUNNER_TOKEN, 'Content-Type': 'application/zip' })), /^Example_B .*Runner — release 9\.9\.9/);
  });
  await check('restore writes one row', async () => {
    const h = (await api('GET', '/history?skip=0&limit=3')).json.commits[1];
    return oneRow(gwNow(), 'git restore', async () => ok(await api('POST', '/restore', { hash: h.hash })), new RegExp(`commit=${h.hash}`));
  });
  await check('mode override created and removed write one row each', async () => {
    await plat('POST', '/mode', { name: 'Dev', title: 'Dev', description: 'regression suite' });
    const t0 = gwNow();
    const c = await api('POST', '/mode-override', { type: 'policy', mode: 'Dev' });
    const r = await api('POST', '/mode-reset', { type: 'policy', mode: 'Dev' });
    const rows = await auditRows(t0);
    const made = rows.filter((i) => i.action === 'git mode override created');
    const gone = rows.filter((i) => i.action === 'git mode override removed');
    return pass(ok(c) && ok(r) && made.length === 1 && gone.length === 1 && /policy in Dev/.test(made[0].actionValue),
      rows.map((i) => `${i.action}: ${i.actionValue}`).join(' | '));
  });
  await check('layout switch writes one row each way', async () => {
    for (const p of ['Example_A', 'Example_B']) { cgit(`projects/${p}`, 'add -A'); cgit(`projects/${p}`, 'commit -q -m "Designer commit" --allow-empty'); }
    const t0 = gwNow();
    const a = await api('POST', '/layout', { layout: 'combined', restoreHistory: false });
    const b = await api('POST', '/layout', { layout: 'separate', restoreHistory: true });
    const rows = (await auditRows(t0)).filter((i) => i.action === 'git layout switch');
    return pass(ok(a) && ok(b) && rows.length === 2 && rows.some((i) => /to combined/.test(i.actionValue))
      && rows.some((i) => /to separate/.test(i.actionValue)), `${a.status} ${b.status} ${rows.map((i) => i.actionValue).join(' | ')}`);
  });
  await check('audit set to Off writes the change, then nothing', async () => {
    let off;
    const rows = await newRows(async () => {
      off = await api('POST', '/audit', { enabled: false, profile: '' });
      await api('POST', '/push', {});
    });
    await api('POST', '/audit', { enabled: true, profile: '' });
    return pass(ok(off) && rows.length === 1 && rows[0].action === 'git audit setting change', rows.map((i) => i.action).join(','));
  });
}

// Only deliver commits merged on GitHub: run.sh's throwaway key stands in for GitHub's web-flow
// key (-Dgitmodule.trustedSigningKeys), so "signed by it" is what GitHub's merge button would give.
async function merged() {
  phase = 'merged';
  // The suite's git server stands in for GitHub: its host is listed as a GitHub (Enterprise) host.
  const MERGED = { ...OPEN_POLICY, githubMergedOnly: true, githubHosts: [BR] };
  const warnings = async (t0) => (await events()).filter((e) => e.outcome === 'warning'
    && /Not merged through GitHub/.test(e.message) && Date.parse(e.timestamp) >= t0 - 5000);
  await check('policy option saved and shown, off by default', async () => {
    const before = (await api('GET', '/status')).json.policy.githubMergedOnly;
    const r = await api('POST', '/policy', MERGED);
    const after = (await api('GET', '/status')).json.policy.githubMergedOnly;
    return pass(before === false && ok(r) && after === true, `before=${before} save ${r.status} after=${after}`);
  });
  await check('Sync — pull refuses an unsigned tip, warns once, leaves the project as it was', async () => {
    const t0 = gwNow();
    const d = await api('POST', '/delivery', { project: 'Example_A', delivery: 'sync-pull', branch: 'main', intervalSeconds: 3600 });
    const was = fileIn(`projects/Example_A/${CODE}`);
    remoteCommit('dev', 'example-a', `printf "def hello():\\n\\treturn 'unsigned'\\n" > ${CODE} && git commit -qam unsigned`);
    const s1 = await api('POST', '/sync-now', { project: 'Example_A' });
    const s2 = await api('POST', '/sync-now', { project: 'Example_A' });
    const w = await warnings(t0);
    return pass(ok(d) && /Not merged through GitHub/.test(s1.json.result || '') && fileIn(`projects/Example_A/${CODE}`) === was
      && w.length === 1, `sync1 ${s1.text.slice(0, 160)}; sync2 ${(s2.json.result || '').slice(0, 60)}; warnings=${w.length}`);
  });
  await check('a remote that is not a listed GitHub host is refused', async () => {
    await api('POST', '/policy', { ...OPEN_POLICY, githubMergedOnly: true });
    remoteCommit('dev', 'example-a', `printf "def hello():\\n\\treturn 'not-github'\\n" > ${CODE} && git commit -qam ng`, undefined, true);
    const s1 = await api('POST', '/sync-now', { project: 'Example_A' });
    await api('POST', '/policy', MERGED);
    return pass(/isn't GitHub/.test(s1.json.result || '') && !fileIn(`projects/Example_A/${CODE}`).includes('not-github'), (s1.json.result || s1.text).slice(0, 200));
  });
  await check('Sync — pull installs a signed tip', async () => {
    remoteCommit('dev', 'example-a', `printf "def hello():\\n\\treturn 'signed'\\n" > ${CODE} && git commit -qam signed`, undefined, true);
    const s = await api('POST', '/sync-now', { project: 'Example_A' });
    await api('POST', '/delivery', { project: 'Example_A', delivery: 'off' });
    return pass(ok(s) && fileIn(`projects/Example_A/${CODE}`).includes("'signed'"), `sync ${s.text.slice(0, 200)}`);
  });
  await check('runner repo update refuses an unsigned tip', async () => {
    await api('POST', '/delivery', { project: 'Example_A', delivery: 'runner-repo', branch: 'main' });
    remoteCommit('dev', 'example-a', `printf "def hello():\\n\\treturn 'runner-unsigned'\\n" > ${CODE} && git commit -qam ru`);
    const r = await call('POST', `${GW}/data/git-config/runner-sync`, { project: 'Example_A' }, { Authorization: 'Bearer ' + E.RUNNER_TOKEN });
    await api('POST', '/delivery', { project: 'Example_A', delivery: 'off' });
    return pass(/Not merged through GitHub/.test(r.text) && !fileIn(`projects/Example_A/${CODE}`).includes('runner-unsigned'),
      `${r.status} ${r.text.slice(0, 200)}`);
  });
  await check('config Sync — replace refuses an unsigned tip, installs a signed one', async () => {
    // The branch starts from the gateway's own state, so a replace changes one file only.
    const p = await api('POST', '/push', {});
    remoteCommit('dev', 'gateway', 'git checkout -qb merged-test', 'git push -q origin merged-test');
    remoteCommit('dev', 'gateway', 'git checkout -q merged-test && echo unsigned > config/unsigned.md && git add -A && git commit -qm unsigned', 'git push -q origin merged-test');
    await api('POST', '/config-delivery', { mode: 'replace', branch: 'merged-test', intervalSeconds: 3600 });
    const s1 = await api('POST', '/config-sync-now', {});
    const refusedOk = /Not merged through GitHub/.test(s1.text) && !fileIn('config/unsigned.md');
    remoteCommit('dev', 'gateway', 'git checkout -q merged-test && echo signed > config/signed.md && git add -A && git commit -qm signed', 'git push -q origin merged-test', true);
    const s2 = await api('POST', '/config-sync-now', {});
    const got = fileIn('config/signed.md');
    await api('POST', '/config-delivery', { mode: 'off', branch: 'main', intervalSeconds: 3600 });
    // Back to main, for the phases after this one.
    const back = await api('POST', '/branch-checkout', { repo: 'config', branch: 'main' });
    return pass(ok(p) && back.json.ok && refusedOk && ok(s2) && got.includes('signed'), `unsigned: ${s1.text.slice(0, 160)}; signed: ${s2.text.slice(0, 160)}`);
  });
  await check('Add from repository refuses an unsigned head and leaves nothing', async () => {
    const r = await api('POST', '/project-add', { name: 'Example_G', url: `${SRV.dev}/example-b.git`, httpsCredentialId: credId.writer });
    const left = dexec(`test -e ${DATA}/projects/Example_G && echo yes || echo no`);
    return pass(refused(r) && /Not merged through GitHub/.test(r.text) && left === 'no', `${r.status} ${r.text.slice(0, 160)} left=${left}`);
  });
  await check('turning the option off logs the loosening', async () => {
    const t0 = gwNow();
    const r = await api('POST', '/policy', OPEN_POLICY);
    const w = await until(async () => (await events()).find((e) => e.type === 'policy' && e.outcome === 'warning'
      && /not merged on GitHub/.test(e.message) && Date.parse(e.timestamp) >= t0 - 5000), 20000);
    return pass(ok(r) && w && /^Policy now allows more/.test(w.message), `${r.status} ${w ? w.message : 'no warning'}`);
  });
}

async function modes() {
  phase = 'modes core';
  await check('modes Dev and Prod created and listed', async () => {
    for (const m of ['Dev', 'Prod']) await plat('POST', '/mode', { name: m, title: m, description: 'regression suite' });
    const s = (await api('GET', '/status')).json;
    return pass((s.modes || []).includes('Dev') && (s.modes || []).includes('Prod') && s.policy.from === 'core', `modes=${s.modes} from=${s.policy.from}`);
  });
  await check('Create Override for Prod from core (page route)', async () => {
    const r = await api('POST', '/mode-override', { type: 'policy', mode: 'Prod' });
    const d = (await api('GET', '/definition?type=policy&collection=Prod')).json;
    return pass(ok(r) && (d.defined || []).includes('Prod'), `${r.status} ${r.text.slice(0, 120)} defined=${d.defined}`);
  });
  await check('Save to Prod changes only Prod; Remove Override deletes it', async () => {
    const s = await api('POST', '/policy?saveTo=Prod', LOCKED_POLICY);
    const d = (await api('GET', '/definition?type=policy&collection=Prod')).json;
    const eff = (await api('GET', '/status')).json.policy;
    const rm = await api('POST', '/mode-reset', { type: 'policy', mode: 'Prod' });
    const d2 = (await api('GET', '/definition?type=policy&collection=Prod')).json;
    return pass(ok(s) && d.pushAllowed === false && eff.pushAllowed === true && ok(rm) && !(d2.defined || []).includes('Prod'),
      `save ${s.status}; prod push=${d.pushAllowed}; core push=${eff.pushAllowed}; reset ${rm.status}; defined=${d2.defined}`);
  });
  // 4.5.0: the policy, remote and runner are platform singletons, so the gateway's own Resource
  // Definitions panel (resources/singleton, copy, move, delete) works on them.
  const PT = 'com.operametrix.ignition.git/git-policy';
  const single = async (c) => (await plat('GET', `/resources/singleton/${PT}${c ? `?collection=${c}` : ''}`)).json;
  await check('platform singleton route serves the policy; Create Override, Move, Remove through it', async () => {
    const core = await single();
    const cp = await plat('POST', `/resources/copy?resourceType=${q(PT)}&signature=${core.signature}&fromCollection=core&toCollection=Dev`);
    const aud = await api('POST', '/override-audit', { type: 'policy', action: 'create', from: 'core', to: 'Dev' });
    const d1 = (await api('GET', '/definition?type=policy&collection=Dev')).json.defined || [];
    const dev = await single('Dev');
    const mv = await plat('POST', `/resources/move?resourceType=${q(PT)}&signature=${dev.signature}&fromCollection=Dev&toCollection=Prod`);
    const d2 = (await api('GET', '/definition?type=policy&collection=Prod')).json.defined || [];
    const prod = await single('Prod');
    const del = await plat('DELETE', `/resources/${PT}/${prod.signature}?confirm=false&collection=Prod`);
    const d3 = (await api('GET', '/definition?type=policy&collection=Prod')).json.defined || [];
    const bogus = await api('POST', '/override-audit', { type: 'policy', action: 'create', from: 'core', to: 'Prod' });
    return pass(core.collection === 'core' && core.config && ok(cp) && ok(aud) && d1.includes('Dev') && ok(mv)
      && d2.includes('Prod') && !d2.includes('Dev') && ok(del) && d3.join() === 'core' && refused(bogus),
      `core=${core.collection} copy ${cp.status} audit ${aud.status} d1=${d1} move ${mv.status} d2=${d2} delete ${del.status} d3=${d3} bogus ${bogus.status}`);
  });
  await check('a named runner left in Dev by 4.4 is moved to the singleton layout at the next start', async () => {
    const base = `${DATA}/config/resources`;
    dexec(`mkdir -p ${base}/Dev/com.operametrix.ignition.git/git-runner/runner && cp ${base}/core/com.operametrix.ignition.git/git-runner/config.json ${base}/core/com.operametrix.ignition.git/git-runner/resource.json ${base}/Dev/com.operametrix.ignition.git/git-runner/runner/`);
    return pass(dexec(`test -f ${base}/Dev/com.operametrix.ignition.git/git-runner/runner/config.json && echo y`) === 'y', 'planted');
  });
  await check('per-mode remotes saved to Dev and Prod; policy override saved to Prod', async () => {
    const dv = await api('POST', '/remote?saveTo=Dev', { uri: `${SRV.dev}/gateway.git`, branch: 'main', mode: 'inline', username: 'writer', password: E.W_PW });
    const pr = await api('POST', '/remote?saveTo=Prod', { uri: `${SRV.prod}/gateway.git`, branch: 'main', mode: 'inline', username: 'reader', password: E.R_PW });
    const po = await api('POST', '/policy?saveTo=Prod', LOCKED_POLICY);
    srv(`git -C ${D}/dev/gateway.git push -q ${D}/prod/gateway.git main`);
    const r = (await api('GET', '/remote')).json;
    return pass(ok(dv) && ok(pr) && ok(po) && r.from === 'core' && (r.defined || []).includes('Prod'), `dev ${dv.status} prod ${pr.status} ${pr.text.slice(0, 100)} policy ${po.status} from=${r.from} defined=${r.defined}`);
  });

  phase = 'modes Dev';
  await restart('Dev');
  await check('Dev: mode shown, remote from Dev, policy from core', async () => {
    const s = (await api('GET', '/status')).json;
    const r = (await api('GET', '/remote')).json;
    return pass(s.policy.mode === 'Dev' && s.policy.from === 'core' && r.from === 'Dev' && s.policy.pushAllowed, `mode=${s.policy.mode} policyFrom=${s.policy.from} remoteFrom=${r.from}`);
  });
  await check('Dev: the planted named runner was moved and is served as Dev\'s definition', async () => {
    const base = `${DATA}/config/resources/Dev/com.operametrix.ignition.git/git-runner`;
    const moved = dexec(`test -f ${base}/config.json && test ! -e ${base}/runner && echo y || echo n`);
    const r = (await plat('GET', '/resources/singleton/com.operametrix.ignition.git/git-runner?collection=Dev')).json;
    const del = r.signature ? await plat('DELETE', `/resources/com.operametrix.ignition.git/git-runner/${r.signature}?confirm=false&collection=Dev`) : { status: 0, json: {} };
    return pass(moved === 'y' && r.collection === 'Dev' && ok(del), `moved=${moved} served=${r.collection} cleanup ${del.status}`);
  });
  await check('Dev: push uses the Dev credential on the dev server only', async () => {
    await configChange();
    const n = logLines().length;
    const p = await api('POST', '/push', {});
    const lines = logLines().slice(n);
    return pass(ok(p) && lines.some((l) => /-dev writer POST .*receive-pack 200/.test(l)) && !lines.some((l) => l.includes('-prod ')), `${p.status} ${p.text.slice(0, 120)} ${lines.map((l) => l.split(' ').slice(0, 3).join(' ')).join('|')}`);
  });
  await check('Dev: commits carry the Gateway-Mode: Dev trailer', async () => {
    await configChange();
    const msg = cgit('.', 'log -1 --format=%B');
    return pass(/Gateway-Mode: Dev/.test(msg), msg.slice(-120));
  });

  phase = 'modes Prod';
  await restart('Prod');
  await check('Prod: locked policy from Prod', async () => {
    const p = (await api('GET', '/status')).json.policy;
    return pass(p.mode === 'Prod' && p.from === 'Prod' && !p.pushAllowed && !p.branchSwitch && Object.keys(p.refused).includes('PUSH'), `mode=${p.mode} from=${p.from} push=${p.pushAllowed}`);
  });
  await check('Prod: push, branch switch, layout switch, blocked delivery all 403', async () => {
    const r = [await api('POST', '/push', {}), await api('POST', '/branch-checkout', { project: 'Example_A', branch: 'main' }),
      await api('POST', '/layout', { layout: 'combined' }), await api('POST', '/delivery', { project: 'Example_A', delivery: 'sync-pull', branch: 'main' }),
      await api('POST', '/config-delivery', { mode: 'pull', branch: 'main' })];
    return pass(r.every((x) => x.status === 403), r.map((x) => x.status).join(','));
  });
  await check('Prod: update from remote uses the Prod reader on the prod server only', async () => {
    const n = logLines().length;
    const u = await api('POST', '/update-from-remote', {});
    const lines = logLines().slice(n);
    // Local config commits made since the seed are not on prod, so the update itself may refuse;
    // what matters here is which credential reached which server. Only the config repository counts:
    // the daily credential check runs 30 s after the restart and probes Example_A on dev.
    return pass((ok(u) || /not on the remote/.test(u.text)) && lines.some((l) => /-prod reader .* 200$/.test(l)) && !lines.some((l) => /-dev .*\/gateway\.git/.test(l)), `${u.status} ${u.text.slice(0, 150)} ${lines.map((l) => l.split(' ').slice(0, 2).join(' ')).join('|')}`);
  });
  await check('Prod: commits carry the Gateway-Mode: Prod trailer', async () => {
    await configChange();
    return pass(/Gateway-Mode: Prod/.test(cgit('.', 'log -1 --format=%B')), '');
  });
  await check('Prod: removing the override loosens the policy and logs a warning', async () => {
    const t0 = gwNow();
    const r = await api('POST', '/mode-reset', { type: 'policy', mode: 'Prod' });
    const w = await until(async () => (await events()).find((e) => e.type === 'policy' && e.outcome === 'warning' && Date.parse(e.timestamp) >= t0 - 5000), 20000);
    const p = (await api('GET', '/status')).json.policy;
    return pass(ok(r) && w && p.pushAllowed && p.from === 'core', `${r.status} warn=${w ? w.message.slice(0, 140) : 'none'} from=${p.from}`);
  });
}

// A gateway that is ahead of, or behind, a protected main: Pull and Remote sync say what they do,
// Match remote resets to the remote, auto-commit holds on a protected branch, generated files fold
// into the commit they belong to, a switch settles before commits, a remote-only branch can be
// checked out, and a person's change to an ignored resource is reported.
async function sync() {
  phase = 'sync';
  const CW = `colleague-${Date.now()}`;
  const heads = () => ({ local: cgit('.', 'rev-parse HEAD'), remote: bareRev('dev', 'gateway', 'refs/heads/main') });
  const setPolicy = (o) => api('POST', '/policy', { pullFastForwardOnly: false, commitQuietSeconds: 2, ...o });
  const holidayNow = async (date) => {
    const name = `regtest-${Date.now()}-${++holiday}`;
    const r = await plat('POST', '/resources/ignition/holiday', [{ name, enabled: true, config: { date, repeatAnnually: true } }]);
    if (!ok(r)) throw new Error('holiday create ' + r.status);
    return name;
  };
  const rem = async () => (await api('GET', '/remote')).json;
  // Match remote as the page does it: list, then confirm with the list's head.
  const matchRemote = async () => {
    const pv = await api('POST', '/config-match-remote', { confirm: false });
    return api('POST', '/config-match-remote', { confirm: true, head: pv.json.head, previewId: pv.json.previewId });
  };
  const waitHead = async (before, ms = 40000) => until(async () => { const t = await topCommit(); return t && t.hash !== before.hash ? t : null; }, ms);
  await setPolicy({});
  // The host refuses direct pushes to main while the flag file says "on", as a protected branch does.
  const FLAG = `${D}/dev/protect-main`;
  const hook = (on) => srv(`H=${D}/dev/gateway.git/hooks/pre-receive
cat > $H <<'EOF'
#!/bin/sh
while read o n ref; do
  if [ "$ref" = refs/heads/main ] && [ "$(cat ${FLAG})" = on ]; then echo "GH006: Protected branch update failed for $ref" >&2; exit 1; fi
done
exit 0
EOF
chmod +x $H; echo ${on ? 'on' : 'off'} > ${FLAG}`);
  // What the gateway remembers of a refused push: written directly, where the push itself is not the point.
  const learned = (on) => { try { dexec(`if [ -d ${DATA}/.git ]; then echo '${on ? `{"main": ${Date.now()}}` : '{}'}' > ${DATA}/.git/git-module-protected.json; fi`); } catch (e) { /* not initialised yet */ } };
  const asColleague = (script) => { srv(`echo off > ${FLAG}`); const r = remoteCommit('dev', 'gateway', script); srv(`echo on > ${FLAG}`); return r; };
  hook(false);
  learned(false);

  await check('remote set, first push', async () => {
    await api('POST', '/init', {});
    const r = await api('POST', '/remote', { uri: `${SRV.dev}/gateway.git`, branch: 'main', mode: 'inline', username: 'writer', password: E.W_PW });
    // A kept gateway has earlier runs' commits on both sides: start level with the remote.
    await api('POST', '/config-fetch', {});
    await matchRemote();
    // Match remote brings back what the remote's history holds, including the Prod policy override
    // the modes phase committed and later removed. Left in place, every policy save after this phase
    // (the web page's included) lands in that override, not in core.
    const back = (await api('GET', '/status')).json.policy;
    if (back.from && back.from !== 'core') await api('POST', '/mode-reset', { type: 'policy' });
    // The remote's policy (versioned) may still protect main from an earlier run.
    await setPolicy({});
    await sleep(4000);
    const c = await configChange();
    const pr = await api('POST', '/push', {});
    const h = heads();
    return pass(ok(r) && ok(pr) && h.local === h.remote, `remote ${r.status} push ${pr.status} ${pr.text.slice(0, 100)} ${h.local.slice(0, 7)}/${h.remote.slice(0, 7)} ${c.commit.hash.slice(0, 7)}`);
  });
  await check('Pull asks the host whether the branch is protected before taking the repository lock: a slow first answer does not hold up other config work', async () => {
    // A GitHub-shaped remote (owner/repo) on a branch never asked about, the branch API on the git
    // server, and that API holding its answer: the first ask waits up to 3 s for it.
    const B = `prot-${Date.now().toString(36)}`;
    srv(`ln -sfn . ${D}/dev/web && git -C ${D}/dev/gateway.git branch -f ${B} main`);
    const rem0 = await api('POST', '/remote', { uri: `${SRV.dev}/web/gateway.git`, branch: B, mode: 'inline', username: 'writer', password: E.W_PW });
    const prs = await api('POST', '/branch-prs-settings', { provider: 'github', apiBase: `${SRV.dev}/api/v3`, credentialId: credId.writer });
    const n = logLines().length;
    srv(`touch ${D}/hold-api`);
    let waited = -1, held = false, st = null, p = null;
    try {
      const pull = api('POST', '/config-pull', {});
      held = !!(await until(async () => logLines().slice(n).some((l) => / HOLD \/api\/v3\/repos\/web\/gateway\/branches\//.test(l)), 15000, 100));
      const s0 = Date.now();
      st = await api('GET', '/status');
      waited = Date.now() - s0;
      srv(`rm -f ${D}/hold-api`);
      p = await pull;
    } finally {
      srv(`rm -f ${D}/hold-api`);
      await api('POST', '/branch-prs-settings', { provider: 'github', apiBase: '', credentialId: 0 });
      await api('POST', '/remote', { uri: `${SRV.dev}/gateway.git`, branch: 'main', mode: 'inline', username: 'writer', password: E.W_PW });
      // What this check made on the git server goes too: the GitHub-shaped path and the branch.
      srv(`rm -f ${D}/dev/web && git -C ${D}/dev/gateway.git branch -D ${B} >/dev/null 2>&1 || true`);
    }
    return pass(ok(rem0) && ok(prs) && held && ok(st) && waited < 1500,
      `remote ${rem0.status} prs ${prs.status} ${prs.text.slice(0, 100)} held=${held} status took ${waited} ms; pull ${p && p.status} ${p && p.text.slice(0, 100)}`);
  });
  await check('ahead: Pull says nothing to pull and offers Remote sync or Match remote', async () => {
    await configChange();
    const p = await api('POST', '/config-pull', {});
    const r = await rem();
    return pass(p.status === 409 && /ahead of origin\/main/.test(p.text) && /Match remote/.test(p.text) && r.ahead === 1 && r.behind === 0,
      `${p.status} ${p.text.slice(0, 220)} ahead=${r.ahead} behind=${r.behind}`);
  });
  await check('Match remote lists what it discards, then makes local equal the remote', async () => {
    const pv = await api('POST', '/config-match-remote', { confirm: false });
    const before = heads();
    const stillAhead = (await rem()).ahead;
    const noHead = await api('POST', '/config-match-remote', { confirm: true });
    const m = await api('POST', '/config-match-remote', { confirm: true, head: pv.json.head, previewId: pv.json.previewId });
    const after = heads();
    const r = await rem();
    return pass(ok(pv) && noHead.status >= 400 && pv.json.ahead === 1 && (pv.json.commits || []).length === 1 && pv.json.sameContents === false && stillAhead === 1
      && ok(m) && m.json.changed && m.json.discardedCommits === 1 && after.local === after.remote && before.remote === after.remote && r.ahead === 0,
      `preview ${pv.text.slice(0, 200)} match ${m.text.slice(0, 120)} ${after.local.slice(0, 7)}/${after.remote.slice(0, 7)} ahead=${r.ahead}`);
  });
  await check('Match remote refuses when a commit landed after its list was shown', async () => {
    await configChange();
    const pv = await api('POST', '/config-match-remote', { confirm: false });
    await holidayNow('2026-12-23T00:00:00Z');
    await waitHead(await topCommit(), 40000);
    const late = await api('POST', '/config-match-remote', { confirm: true, head: pv.json.head, previewId: pv.json.previewId });
    const again = await matchRemote();
    return pass(late.status >= 400 && /changed since|again/i.test(late.text) && ok(again), `late ${late.status} ${late.text.slice(0, 160)} again ${again.status}`);
  });
  // Uncommitted files for Match remote to discard: written past the auto-commit, which the hold keeps off them.
  // The hold lasts 45 s (COMMIT_HOLD_MS); a check after these waits until GET /remote says it is over,
  // or its change is never committed.
  const hold = () => api('POST', '/commit-hold', { repo: 'config' });
  const holdLapsed = () => until(async () => (await api('GET', '/remote')).json.holdMs === 0, 60000, 1000);
  const dirty = async (name, text) => { await hold(); writeIn(`config/${name}`, text); };
  const backups = () => cgit('.', "for-each-ref --format='%(refname)' refs/gitcfg/backup/").split('\n').filter((r) => /-match-remote/.test(r));
  await check('Match remote with uncommitted changes: lists them, keeps the old HEAD and the files in a backup ref, then discards them', async () => {
    const T2 = Date.now();
    await configChange();
    await dirty(`zz-match-${T2}.txt`, `kept ${T2}\n`);
    const before = backups();
    const head = cgit('.', 'rev-parse HEAD');
    const pv = await api('POST', '/config-match-remote', { confirm: false });
    const m = await api('POST', '/config-match-remote', { confirm: true, head: pv.json.head, previewId: pv.json.previewId });
    const made = backups().filter((r) => !before.includes(r));
    const b = made[0] || 'none';
    const parent = made.length ? cgit('.', `rev-parse ${b}^`) : '';
    const saved = made.length ? cgit('.', `show ${b}:config/zz-match-${T2}.txt`) : '';
    const gone = fileIn(`config/zz-match-${T2}.txt`) === '';
    const h = heads();
    return pass(ok(pv) && pv.json.uncommitted >= 1 && ok(m) && m.json.discardedChanges >= 1 && made.length === 1 && parent === head
      && saved === `kept ${T2}` && gone && h.local === h.remote,
      `preview ${pv.text.slice(0, 160)} match ${m.text.slice(0, 160)} backups ${made} parent ${parent.slice(0, 7)}/${head.slice(0, 7)} saved "${saved}" gone=${gone}`);
  });
  await check('Match remote refuses when the uncommitted files differ from its list, even at the same count, and discards nothing', async () => {
    const T2 = Date.now();
    await dirty(`zz-shown-${T2}.txt`, 'shown\n');
    const pv = await api('POST', '/config-match-remote', { confirm: false });
    dexec(`rm -f ${DATA}/config/zz-shown-${T2}.txt`);
    await dirty(`zz-unseen-${T2}.txt`, 'unseen\n');
    const late = await api('POST', '/config-match-remote', { confirm: true, head: pv.json.head, previewId: pv.json.previewId });
    const kept = fileIn(`config/zz-unseen-${T2}.txt`).trim() === 'unseen';
    dexec(`rm -f ${DATA}/config/zz-unseen-${T2}.txt`);
    return pass(pv.json.uncommitted === 1 && late.status >= 400 && /uncommitted changes differ/.test(late.text) && kept,
      `preview ${pv.json.uncommitted} confirm ${late.status} ${late.text.slice(0, 160)} kept=${kept}`);
  });
  await check('Match remote refuses when the remote moved after its list was shown, and leaves the branch where it was', async () => {
    const pv = await api('POST', '/config-match-remote', { confirm: false });
    const head = cgit('.', 'rev-parse HEAD');
    // A plain remote commit: asColleague would leave the host's protection on for the checks after.
    remoteCommit('dev', 'gateway', `echo moved-${Date.now()} > config/regtest-moved.txt && git add -A && git commit -qm "remote moved"`);
    const late = await api('POST', '/config-match-remote', { confirm: true, head: pv.json.head, previewId: pv.json.previewId });
    const after = cgit('.', 'rev-parse HEAD');
    const again = await matchRemote();
    return pass(ok(pv) && late.status >= 400 && /moved since the list was shown/.test(late.text) && after === head && ok(again),
      `confirm ${late.status} ${late.text.slice(0, 160)} head ${after.slice(0, 7)}/${head.slice(0, 7)} again ${again.status}`);
  });
  await check('Match remote: another user\'s list does not stand in for this user\'s (a file they never saw is not discarded)', async () => {
    const other = await secondUser();
    const T2 = Date.now();
    await hold();
    const mine = await api('POST', '/config-match-remote', { confirm: false });
    await dirty(`zz-theirs-${T2}.txt`, 'theirs\n');
    const theirs = await apiAs(other, 'POST', '/config-match-remote', { confirm: false });
    const late = await api('POST', '/config-match-remote', { confirm: true, head: mine.json.head, previewId: mine.json.previewId });
    const kept = fileIn(`config/zz-theirs-${T2}.txt`).trim() === 'theirs';
    dexec(`rm -f ${DATA}/config/zz-theirs-${T2}.txt`);
    return pass(mine.json.uncommitted === 0 && theirs.json.uncommitted === 1 && late.status >= 400 && kept,
      `mine ${mine.json.uncommitted} theirs ${theirs.json.uncommitted} confirm ${late.status} ${late.text.slice(0, 160)} kept=${kept}`);
  });
  await check('Match remote: two sessions of the same user each confirm their own list (a file only the second saw is not discarded by the first\'s confirm), and a refused list cannot be confirmed again', async () => {
    const tab2 = await session('admin', E.GW_PASS);
    const T2 = Date.now();
    await hold();
    const first = await api('POST', '/config-match-remote', { confirm: false });
    await dirty(`zz-tab2-${T2}.txt`, 'tab two\n');
    const second = await apiAs(tab2, 'POST', '/config-match-remote', { confirm: false });
    const late = await api('POST', '/config-match-remote', { confirm: true, head: first.json.head, previewId: first.json.previewId });
    const kept = fileIn(`config/zz-tab2-${T2}.txt`).trim() === 'tab two';
    // The refused list is gone: the same id again is not taken.
    const again = await api('POST', '/config-match-remote', { confirm: true, head: first.json.head, previewId: first.json.previewId });
    // Without an id, nothing is confirmed.
    const none = await api('POST', '/config-match-remote', { confirm: true, head: second.json.head });
    const keptStill = fileIn(`config/zz-tab2-${T2}.txt`).trim() === 'tab two';
    dexec(`rm -f ${DATA}/config/zz-tab2-${T2}.txt`);
    await tab2.ctx.close();
    return pass(first.json.uncommitted === 0 && second.json.uncommitted === 1 && first.json.previewId && second.json.previewId
      && first.json.previewId !== second.json.previewId && late.status >= 400 && /uncommitted changes differ/.test(late.text) && kept
      && again.status >= 400 && /Open Match remote again/.test(again.text) && none.status >= 400 && keptStill,
    `first ${first.json.uncommitted} second ${second.json.uncommitted} ids ${first.json.previewId}/${second.json.previewId}; confirm ${late.status} ${late.text.slice(0, 120)} kept=${kept}; again ${again.status} ${again.text.slice(0, 80)}; no id ${none.status}; kept=${keptStill}`);
  });
  await check('Sync — replace keeps the local commit it discards in a backup ref', async () => {
    const T = Date.now();
    const tip = remoteCommit('dev', 'gateway', `echo theirs > config/regtest-repl-theirs-${T}.txt && git add -A && git commit -qm "replace over a local commit"`);
    const mine = commitFiles('.', { [`config/regtest-repl-${T}.txt`]: 'local only\n' }, `local only ${T}`);
    const refs = () => cgit('.', "for-each-ref --format='%(refname)' refs/gitcfg/backup/").split('\n').filter((r) => /-sync-replace(-\d+)?$/.test(r));
    const before = refs();
    const d = await api('POST', '/config-delivery', { mode: 'replace', branch: 'main', intervalSeconds: 3600 });
    const s = await api('POST', '/config-sync-now', {});
    await api('POST', '/config-delivery', { mode: 'off', branch: 'main', intervalSeconds: 3600 });
    const made = refs().filter((r) => !before.includes(r));
    const parent = made.length === 1 ? cgit('.', `rev-parse ${made[0]}^`) : '';
    // The branch is the remote's now (an auto-commit may follow the rescan), and the local commit left it.
    const onTip = cgit('.', `merge-base --is-ancestor ${tip} HEAD && echo y || echo n`) === 'y';
    const mineGone = cgit('.', `merge-base --is-ancestor ${mine} HEAD && echo y || echo n`) === 'n';
    return pass(ok(d) && ok(s) && made.length === 1 && parent === mine && onTip && mineGone,
      `sync ${s.text.slice(0, 160)} backups ${made} parent ${parent.slice(0, 7)} want ${mine.slice(0, 7)} on tip=${onTip} local gone=${mineGone}`);
  });
  await check('Match remote is refused while the "Reset and undo" policy is off, the local commit stays, and the refused list is gone', async () => {
    await holdLapsed();
    await configChange();
    const head = cgit('.', 'rev-parse HEAD');
    const pv = await api('POST', '/config-match-remote', { confirm: false });
    await setPolicy({ resetUndo: false });
    const off = await api('POST', '/config-match-remote', { confirm: true, head: pv.json.head, previewId: pv.json.previewId });
    const after = cgit('.', 'rev-parse HEAD');
    // Saving the policy is itself a config commit, so the branch moves on; the local commit is still in it.
    const kept = cgit('.', `merge-base --is-ancestor ${head} HEAD && echo y || echo n`) === 'y';
    await setPolicy({});
    // The policy's refusal dropped the list as well: with the policy back on, it is not taken.
    const stale = await api('POST', '/config-match-remote', { confirm: true, head: pv.json.head, previewId: pv.json.previewId });
    const on = await matchRemote();
    // Refused as an unknown list, not for the branch having moved since (saving the policy moved it).
    return pass(off.status >= 400 && /Match remote.*off/.test(off.text) && kept && stale.status >= 400
      && stale.json.error === 'Open Match remote again to see what it would discard.' && ok(on),
      `off ${off.status} ${off.text.slice(0, 160)} stale ${stale.status} ${stale.text.slice(0, 80)} head ${after.slice(0, 7)}/${head.slice(0, 7)} on ${on.status} ${on.text.slice(0, 100)}`);
  });
  await check('a change shows as pending at once, with the seconds until it is committed, and the delay is the policy\'s', async () => {
    const sv = await setPolicy({ commitQuietSeconds: 8 });
    await sleep(500);
    const top = await topCommit();
    await holidayNow('2026-12-24T00:00:00Z');
    await sleep(1500);
    const r = await rem();
    const early = await topCommit();
    const c = await waitHead(top, 30000);
    const st = (await api('GET', '/status')).json.policy;
    await setPolicy({});
    return pass(ok(sv) && r.pending >= 1 && r.quietSeconds === 8 && r.commitInMs > 0 && r.commitInMs <= 8000 && early.hash === top.hash && c
      && st.commitQuietSeconds === 8, `pending=${r.pending} in=${r.commitInMs} quiet=${r.quietSeconds} waited=${!!c} policy=${st.commitQuietSeconds}`);
  });
  await check('Remote sync commits a change still inside the quiet period, then pushes it', async () => {
    await api('POST', '/push', {});
    await holidayNow('2026-12-26T00:00:00Z');
    const pr = await api('POST', '/push', {});
    const h = heads();
    const r = await rem();
    return pass(ok(pr) && h.local === h.remote && r.pending === 0 && r.ahead === 0,
      `push ${pr.status} ${pr.text.slice(0, 100)} ${h.local.slice(0, 7)}/${h.remote.slice(0, 7)} pending=${r.pending}`);
  });
  await check('protected branch: a push the host refuses is remembered, changes stay pending, Pull fast-forwards over them', async () => {
    hook(true);
    await api('POST', '/push', {});
    const c0 = await topCommit();
    await holidayNow('2026-12-27T00:00:00Z');
    const made = await waitHead(c0, 30000);
    const refused = await api('POST', '/push', {});
    // The refused commit leaves this gateway ahead; level with the remote, then change something.
    await matchRemote();
    const top = await topCommit();
    await holidayNow('2026-12-27T00:00:00Z');
    // The auto-committer has looked at the change (and, the branch held, left it).
    await flushRan();
    const r = await rem();
    const still = await topCommit();
    asColleague('mkdir -p config; echo hi > config/remote-note.txt; git add -A; git commit -qm "remote change"');
    await api('POST', '/config-fetch', {});
    const pull = await api('POST', '/config-pull', {});
    const r2 = await rem();
    return pass(made && refused.status >= 400 && r.autoCommitHeld && /refused/.test(r.protectedReason || '') && r.pending >= 1 && still.hash === top.hash
      && ok(pull) && r2.behind === 0 && r2.pending >= 1,
      `committed=${!!made} push ${refused.status} ${refused.text.slice(0, 120)} pending=${r.pending} held=${r.autoCommitHeld} why=${r.protectedReason} same=${still.hash === top.hash} pull ${pull.status} ${pull.text.slice(0, 160)} pending after=${r2.pending}`);
  });
  await check('protected branch: pending changes carry to another branch and are committed there; a diverged Pull is refused', async () => {
    const BR = `work-${Date.now()}`;
    cgit('.', `branch ${BR}`);
    const co = await api('POST', '/branch-checkout', { repo: 'config', branch: BR });
    const top = await topCommit();
    const c = await waitHead(top, 90000);
    const back = await api('POST', '/branch-checkout', { repo: 'config', branch: 'main' });
    // Diverge main: a local commit (while it is not protected), then a remote one, then protected again.
    learned(false);
    hook(false);
    await holidayNow('2026-12-28T00:00:00Z');
    // Right after a switch the auto-commit waits for config to settle, so give it time.
    const local = await waitHead(await topCommit(), 60000);
    remoteCommit('dev', 'gateway', 'echo two >> config/remote-note.txt; git add -A; git commit -qm "remote change 2"');
    await api('POST', '/config-fetch', {});
    learned(true);
    const pull = await api('POST', '/config-pull', {});
    const r = await rem();
    learned(false);
    return pass(ok(co) && c && local && ok(back) && pull.status === 409 && /only fast-forwards/.test(pull.text) && /Match remote/.test(pull.text) && r.ahead >= 1 && r.behind >= 1,
      `checkout ${co.status} committedOnBranch=${!!c} back ${back.status} pull ${pull.status} ${pull.text.slice(0, 260)} ahead=${r.ahead} behind=${r.behind}`);
  });
  await check('Policy "Pull only fast-forwards" applies to any branch', async () => {
    learned(false);
    hook(false);
    const m = await matchRemote();
    await setPolicy({});
    await holidayNow('2026-12-29T00:00:00Z');
    await sleep(6000);
    await setPolicy({ pullFastForwardOnly: true });
    remoteCommit('dev', 'gateway', 'echo three >> config/remote-note.txt; git add -A; git commit -qm "remote change 3"');
    await api('POST', '/config-fetch', {});
    const pull = await api('POST', '/config-pull', {});
    await setPolicy({});
    const m2 = await matchRemote();
    return pass(ok(m) && pull.status === 409 && /Git policy/.test(pull.text) && ok(m2), `match ${m.status} pull ${pull.status} ${pull.text.slice(0, 220)} match2 ${m2.status}`);
  });
  await check('generated files for a resource just committed are folded into that commit, never one already pushed', async () => {
    await setPolicy({});
    await sleep(4000);
    await api('POST', '/push', {});
    const prov = `Fold${Date.now() % 100000}`;
    const before = await topCommit();
    const mk = await plat('POST', '/resources/ignition/tag-provider', [{ name: prov, enabled: true, config: { profile: { allowBackfill: false, enableTagReferenceStore: true, type: 'STANDARD' },
      settings: { defaultDatasourceName: null, editPermissions: { securityLevels: [], type: 'AllOf' }, readOnly: false, readPermissions: { securityLevels: [], type: 'AllOf' }, valuePersistence: 'Database', writePermissions: { securityLevels: [], type: 'AllOf' } } } }]);
    const first = await waitHead(before, 40000);
    const countBefore = +cgit('.', 'rev-list --count HEAD');
    // A file the gateway writes later, with no change event, for the same provider.
    const dirp = `${DATA}/config/resources/core/ignition/tag-group/${prov}/Late`;
    dexec(`mkdir -p '${dirp}' && printf '{}' > '${dirp}/config.json' && printf '{"scope":"A","version":1,"files":["config.json"],"attributes":{}}' > '${dirp}/resource.json' && chown -R 2003:2003 '${DATA}/config/resources/core/ignition/tag-group/${prov}'`);
    const folded = await until(async () => cgit('.', `show --stat --format=%s HEAD`).includes(`tag-group/${prov}/Late`) ? true : null, 50000);
    const countAfter = +cgit('.', 'rev-list --count HEAD');
    // Pushed: a further late file is a separate commit.
    await api('POST', '/push', {});
    const dir2 = `${DATA}/config/resources/core/ignition/tag-group/${prov}/Later`;
    dexec(`mkdir -p '${dir2}' && printf '{}' > '${dir2}/config.json' && printf '{"scope":"A","version":1,"files":["config.json"],"attributes":{}}' > '${dir2}/resource.json' && chown -R 2003:2003 '${dir2}'`);
    const sep = await until(async () => +cgit('.', 'rev-list --count HEAD') > countAfter ? true : null, 50000);
    await plat('DELETE', `/resources/ignition/tag-provider/${(await plat('GET', `/resources/list/ignition/tag-provider`)).json.items.find((i) => i.name === prov).signature}?confirm=false`);
    return pass(ok(mk) && first && folded && countAfter === countBefore && sep && +cgit('.', 'rev-list --count HEAD') === countAfter + 1,
      `create ${mk.status} first=${first && first.hash.slice(0, 7)} folded=${!!folded} commits ${countBefore}->${countAfter} separateAfterPush=${!!sep}`);
  });
  await check('after a branch switch the auto-commit waits for config to be quiet', async () => {
    await api('POST', '/push', {});
    const BR = `settle-${Date.now()}`;
    cgit('.', `branch ${BR}`);
    const co = await api('POST', '/branch-checkout', { repo: 'config', branch: BR });
    const top = await topCommit();
    const t0 = Date.now();
    await holidayNow('2026-12-30T00:00:00Z');
    await sleep(7000);
    const early = await topCommit();
    const c = await waitHead(top, 60000);
    const waited = (Date.now() - t0) / 1000;
    await api('POST', '/branch-checkout', { repo: 'config', branch: 'main' });
    await sleep(2000);
    return pass(ok(co) && early.hash === top.hash && c && waited >= 10, `checkout ${co.status} early=${early.hash === top.hash} committed after ${waited}s`);
  });
  await check('a branch only on the remote is listed and can be checked out', async () => {
    remoteCommit('dev', 'gateway', `git checkout -q -b ${CW}; mkdir -p config; echo c > config/colleague.txt; git add -A; git commit -qm "colleague work"`, `git push -q origin ${CW}`);
    await api('POST', '/config-fetch', {});
    const g = (await api('GET', '/branch-graph?repo=config')).json;
    const remoteOnly = (g.refs || []).some((r) => r.type === 'remote' && r.name === `origin/${CW}`) && !(g.branches || []).some((b) => b.name === CW);
    const co = await api('POST', '/branch-checkout', { repo: 'config', branch: `origin/${CW}` });
    const g2 = (await api('GET', '/branch-graph?repo=config')).json;
    const back = await api('POST', '/branch-checkout', { repo: 'config', branch: 'main' });
    return pass(remoteOnly && ok(co) && g2.branch === CW && ok(back), `${co.status} ${co.text.slice(0, 160)} branch=${g2.branch}`);
  });
  await check('a person\'s change to an ignored resource is reported, and dismissed until changed again', async () => {
    const name = await holidayNow('2026-12-31T00:00:00Z');
    await waitHead(await topCommit(), 1); // let the auto-commit land
    await sleep(6000);
    const ex = await api('POST', '/ignore', { exclude: [`config/resources/core/ignition/holiday/${name}`], include: [] });
    await sleep(1000);
    // The cache is 20 s.
    const listed = await until(async () => {
      const r = (await api('GET', '/ignored-changes')).json;
      return (r.items || []).find((i) => i.resource.endsWith(`holiday/${name}`)) || null;
    }, 30000, 5000);
    const ack = await api('POST', '/ignored-changes-ack', {});
    const gone = !((await api('GET', '/ignored-changes')).json.items || []).some((i) => i.resource.endsWith(`holiday/${name}`));
    await api('POST', '/ignore', { exclude: [], include: [`config/resources/core/ignition/holiday/${name}`] });
    return pass(ok(ex) && listed && personActor(listed.actor, 'admin') && ok(ack) && gone, `exclude ${ex.status} listed=${JSON.stringify(listed)} ack ${ack.status} gone=${gone}`);
  });
}

// The module's own timers and start-up work, each left to run by itself: no *-now route is called.
// The config auto-commit's sweeps, the project and gateway deliveries' timer, the credential check
// at start, on add and on attach, and the one-time start-up migrations on an older repository
// (seeded, then this suite's gateway restarted).
async function scheduled() {
  phase = 'scheduled';
  const T = Date.now().toString(36).slice(-6);
  const gwMs = () => +dexec('date +%s%3N');
  // Commit time (ms) of the commit that added rel to the gateway repository, or 0.
  const addedAt = (rel) => +(cgit('.', `log -1 --diff-filter=A --format=%ct -- ${rel}`) || 0) * 1000;
  const asGw = (cmd) => rsh(`docker exec -u 2003 ${E.CONTAINER} sh -c ${JSON.stringify(cmd)}`);
  const creds = async () => (await api('GET', '/credentials')).json.credentials || [];
  const clean = () => until(async () => (await api('GET', '/status')).json.dirty === false, 60000, 2000);
  // When the module last started, from its own log line, on the gateway's clock.
  const startupAt = () => {
    const line = rsh(`docker logs ${E.CONTAINER} 2>&1 | grep 'c.o.i.g.GatewayHook' | grep 'startup()' | tail -1`);
    const m = /\| (\d{4})\/(\d\d)\/(\d\d) [\d:]+ \|.*\[(\d\d:\d\d:\d\d\.\d{3})\]/.exec(line);
    if (!m) throw new Error('no startup() line in the gateway log: ' + line.slice(0, 200));
    return +dexec(`date -d '${m[1]}-${m[2]}-${m[3]} ${m[4]}' +%s%3N`);
  };

  // ── set-up: Separate, a remote, the writer credential, Example_A linked to dev ──
  await api('POST', '/policy', OPEN_POLICY);
  if (!(await api('GET', '/status')).json.initialized) await api('POST', '/init', {});
  if ((await api('GET', '/status')).json.layout !== 'separate') throw new Error('the scheduled phase needs the Separate layout');
  dexec(`echo '{}' > ${DATA}/.git/git-module-protected.json`);
  if (!credId.writer) {
    const w = await api('POST', '/credentials', { type: 'HTTPS', host: BR, username: 'writer', mode: 'inline', password: E.W_PW });
    credId.writer = w.json.id;
  }
  const rem = (await api('GET', '/remote')).json;
  if (!rem.configured || rem.uri !== `${SRV.dev}/gateway.git`) {
    await api('POST', '/remote', { uri: `${SRV.dev}/gateway.git`, branch: 'main', mode: 'inline', username: 'writer', password: E.W_PW });
  }
  await api('POST', '/config-delivery', { mode: 'off', branch: '', intervalSeconds: 300 });
  const A = await project('Example_A');
  if (!A || !A.versioned) {
    await api('POST', '/project-init', { project: 'Example_A', url: `${SRV.dev}/example-a.git`, httpsCredentialId: credId.writer, branch: 'main' });
  } else if (A.remoteUrl !== `${SRV.dev}/example-a.git`) {
    await api('POST', '/project-remote', { project: 'Example_A', url: `${SRV.dev}/example-a.git` });
  }
  await api('POST', '/project-credential', { project: 'Example_A', remoteName: 'origin', httpsCredentialId: credId.writer });
  await api('POST', '/delivery', { project: 'Example_A', delivery: 'off' });
  if (cgit('projects/Example_A', 'rev-parse --abbrev-ref HEAD') !== 'main') await api('POST', '/branch-checkout', { project: 'Example_A', branch: 'main' });

  await check('periodic sweep commits a file no listener reports (15 s timer)', async () => {
    await clean();
    // Wait until no auto-commit is pending (init and set-up leave one), or that commit takes the file.
    let quiet = 0;
    const idle = await until(async () => { quiet = (await api('GET', '/remote')).json.commitInMs < 0 ? quiet + 1 : 0; return quiet >= 3; }, 60000, 1000);
    const rel = `config/regtest-sweep-${T}.txt`;
    const t0 = gwMs();
    asGw(`echo sweep > ${DATA}/${rel}`);
    const at = await until(async () => addedAt(rel), 50000, 2000);
    // The sweep runs every 15 s and then waits the 2 s quiet period.
    return pass(idle && at && at >= t0 - 1000 && at - t0 <= 35000, `idle=${!!idle} committed ${at ? (at - t0) / 1000 + ' s after the write' : 'never'}`);
  });

  await check('Sync — replace: the timer runs a due project replace by itself', async () => {
    const mark = `sched-replace-${T}`;
    remoteCommit('dev', 'example-a', `printf "def hello():\\n\\treturn '${mark}'\\n" > ${CODE} && git commit -qam "${mark}"`);
    const d = await api('POST', '/delivery', { project: 'Example_A', delivery: 'sync-replace', branch: 'main', intervalSeconds: 30 });
    const got = await until(async () => fileIn(`projects/Example_A/${CODE}`).includes(mark), 90000, 3000);
    const same = cgit('projects/Example_A', 'rev-parse HEAD') === bareRev('dev', 'example-a', 'main');
    await api('POST', '/delivery', { project: 'Example_A', delivery: 'off' });
    return pass(ok(d) && got && same, `delivery ${d.status} ${d.text.slice(0, 100)}; replaced=${!!got} head=remote:${same}`);
  });

  await check('Sync — pull: the timer runs a due project pull by itself', async () => {
    const mark = `sched-pull-${T}`;
    remoteCommit('dev', 'example-a', `printf "def hello():\\n\\treturn '${mark}'\\n" > ${CODE} && git commit -qam "${mark}"`);
    const d = await api('POST', '/delivery', { project: 'Example_A', delivery: 'sync-pull', branch: 'main', intervalSeconds: 30 });
    const got = await until(async () => fileIn(`projects/Example_A/${CODE}`).includes(mark), 90000, 3000);
    const same = cgit('projects/Example_A', 'rev-parse HEAD') === bareRev('dev', 'example-a', 'main');
    await api('POST', '/delivery', { project: 'Example_A', delivery: 'off' });
    return pass(ok(d) && got && same, `delivery ${d.status} ${d.text.slice(0, 100)}; pulled=${!!got} head=remote:${same}`);
  });

  await check('Configure versioning delivery: the timer replaces the config from the branch, and again on its interval', async () => {
    await clean();
    // The followed branch starts as this gateway's own HEAD, so following it changes nothing else.
    const FB = `follow-${T}`;
    cgit('.', 'bundle create /tmp/sched.bundle HEAD');
    rsh(`docker exec ${E.CONTAINER} cat /tmp/sched.bundle | docker exec -i gitreg-${NAME}-srv sh -c 'cat > ${D}/sched.bundle'`);
    srv(`git -C ${D}/dev/gateway.git fetch -q ${D}/sched.bundle HEAD:refs/heads/${FB} && rm -f ${D}/sched.bundle`);
    const f = `config/regtest-follow-${T}.txt`;
    remoteCommit('dev', 'gateway', `git checkout -q ${FB} && echo one > ${f} && git add -A && git commit -qm "follow one"`, `git push -q origin ${FB}`);
    const s = await api('POST', '/config-delivery', { mode: 'replace', branch: FB, intervalSeconds: 30 });
    const one = await until(async () => fileIn(f).trim() === 'one', 60000, 2000);
    remoteCommit('dev', 'gateway', `git checkout -q ${FB} && echo two > ${f} && git commit -qam "follow two"`, `git push -q origin ${FB}`);
    const t1 = Date.now();
    const two = await until(async () => fileIn(f).trim() === 'two', 90000, 2000);
    const waited = Math.round((Date.now() - t1) / 1000);
    const last = (await api('GET', '/remote')).json.delivery || {};
    await api('POST', '/config-delivery', { mode: 'off', branch: '', intervalSeconds: 300 });
    const back = await api('POST', '/branch-checkout', { repo: 'config', branch: 'main' });
    return pass(ok(s) && one && two && ok(back), `save ${s.status} ${s.text.slice(0, 100)}; first=${!!one} second=${!!two} after ${waited} s; back ${back.status}; delivery=${JSON.stringify(last).slice(0, 200)}`);
  });

  await check('a credential is checked when it is added, and again when it is attached to a project', async () => {
    const t0 = gwMs();
    const add = await api('POST', '/credentials', { type: 'HTTPS', host: BR, username: 'reader', mode: 'inline', password: E.R_PW });
    const cid = add.json.id;
    const mine = async () => (await creds()).find((c) => c.type === 'HTTPS' && c.id === cid);
    const added = await until(async () => { const c = await mine(); return c && c.check && c.check.checkedAt >= t0 - 1000 ? c.check : null; }, 30000, 1000);
    const n = logLines().length;
    const at = await api('POST', '/project-credential', { project: 'Example_A', remoteName: 'origin', httpsCredentialId: cid });
    const attached = await until(async () => {
      const c = await mine();
      return c && c.check && added && c.check.checkedAt > added.checkedAt && (c.check.reach || []).some((r) => r.target === 'Example_A') ? c.check : null;
    }, 30000, 1000);
    const lines = logLines().slice(n);
    await api('POST', '/project-credential', { project: 'Example_A', remoteName: 'origin', httpsCredentialId: credId.writer });
    await api('POST', '/credential-remove', { type: 'HTTPS', id: cid });
    const reach = attached ? attached.reach.find((r) => r.target === 'Example_A') : null;
    return pass(ok(add) && added && (added.reach || []).length === 0 && ok(at) && reach && reach.read && !reach.push
      && lines.some((l) => /-dev reader .*example-a.* 200$/.test(l)),
    `add ${add.status}; on add ${JSON.stringify(added).slice(0, 150)}; attach ${at.status}; on attach ${JSON.stringify(attached).slice(0, 200)}`);
  });

  // ── an older gateway: seeded, then restarted ──
  await clean();
  const ignoreBefore = fileIn('.gitignore');
  const RECORDS = ['**/com.operametrix.ignition.git/*', '!**/com.operametrix.ignition.git/git-policy/'];
  const ROOT_RULES = ['/*', '!/config/', '!/.gitignore', '# Only config/ is versioned by default; tick a data-root path on the Git ignore tab to add it.'];
  const rootFile = `regtest-root-${T}.txt`;
  // Before 3.9.12 there were no root rules (each other root entry is listed here so nothing else
  // turns up untracked); before 4.1.0 one line kept every record of this module out, the policy too.
  const others = dexec(`ls -A ${DATA}`).split('\n').filter((x) => x && !['.git', '.gitignore', 'config'].includes(x));
  const older = ignoreBefore.split('\n').filter((l) => !ROOT_RULES.includes(l.trim()))
    .map((l) => (l.trim() === RECORDS[0] ? '**/com.operametrix.ignition.git/' : l)).filter((l) => l.trim() !== RECORDS[1])
    .concat(others.map((x) => `/${x}`)).join('\n') + '\n';
  fs.writeFileSync(path.join(E.STATE_DIR, 'older.gitignore'), older);
  cpIn(path.join(E.STATE_DIR, 'older.gitignore'), '/tmp/older.gitignore');
  dexec(`cp /tmp/older.gitignore ${DATA}/.gitignore && echo root > ${DATA}/${rootFile} && chown 2003:2003 ${DATA}/.gitignore ${DATA}/${rootFile}`);
  cgit('.', `add -f .gitignore ${rootFile}`);
  cgit('.', 'commit -q -m "an older repository"');
  // A certificate the repository tracks, as one from before the never-versioned paths can.
  const cert = `config/regtest-${T}.pem`;
  asGw(`echo not-a-key > ${DATA}/${cert}`);
  cgit('.', `add -f ${cert}`);
  cgit('.', 'commit -q -m "a tracked certificate"');
  dexec(`rm -f ${DATA}/.git-module-root-denied ${DATA}/.git-module-policy-versioned ${DATA}/.git-module-legacy-migrated`);
  // A resource of a type retired in 3.0.0, with what one could hold: a token in a header.
  const RET = `${DATA}/config/resources/core/com.operametrix.ignition.git/git-trigger/regtest-${T}`;
  asGw(`mkdir -p ${RET} && printf '{"headers":"Authorization: Bearer regtest-not-a-token"}' > ${RET}/config.json && printf '{"scope":"A","version":1,"files":["config.json"],"attributes":{}}' > ${RET}/resource.json`);
  // A pre-8.3 SimpleORM row: an SSH key, in the internal database's legacy table.
  rsh(`docker exec -u 0 ${E.CONTAINER} sh -c 'command -v sqlite3 >/dev/null || { apt-get update -qq >/dev/null; DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends sqlite3 >/dev/null 2>&1; }'`);
  const IDB = `${DATA}/db/config.idb`;
  const sql = (s) => rsh(`docker exec -u 2003 ${E.CONTAINER} sqlite3 ${IDB} ${JSON.stringify(s)}`);
  const table = sql("SELECT name FROM sqlite_master WHERE type='table' AND lower(name)='gitusersshkeyrecord'");
  if (!table) throw new Error('no legacy GitUserSshKeyRecord table in ' + IDB);
  const info = sql(`PRAGMA table_info(${table})`).split('\n').map((l) => l.split('|'));
  const col = (n) => { const c = info.find((x) => x[1].toLowerCase() === n.toLowerCase()); if (!c) throw new Error(`no ${n} column in ${table}: ${info.map((x) => x[1])}`); return c[1]; };
  const idCol = (info.find((x) => x[5] === '1') || [])[1];
  const LID = 900000 + Math.floor(Math.random() * 90000);
  const KEY_TEXT = `regtest-legacy-key-${T}`;
  sql(`INSERT INTO ${table} (${idCol}, ${col('IgnitionUser')}, ${col('KeyName')}, ${col('SSHKey')}) VALUES (${LID}, 'admin', 'legacy-${T}', '${KEY_TEXT}')`);
  // Changed while the gateway is down: only the start-up sweep can see it.
  const offline = `config/regtest-offline-${T}.txt`;
  fs.writeFileSync(path.join(E.STATE_DIR, 'offline.txt'), 'offline\n');
  await bounce(() => cpIn(path.join(E.STATE_DIR, 'offline.txt'), `${DATA}/${offline}`));
  const up = startupAt();

  await check('start-up sweep commits a change made while the gateway was down (10 s after start)', async () => {
    const at = await until(async () => addedAt(offline), 60000, 2000);
    // Before the first periodic sweep could (15 s, then the quiet period).
    return pass(at && at - up >= -1000 && at - up < 14000, `committed ${at ? (at - up) / 1000 + ' s after startup()' : 'never'}`);
  });

  await check('denyRootOnce: an older repository gets the root rules, and a tracked data-root file is untracked', async () => {
    const lines = fileIn('.gitignore').split('\n').map((l) => l.trim());
    const tracked = cgit('.', `ls-files -- ${rootFile}`);
    const msg = cgit('.', `log --format=%s -n 30`).split('\n').find((s) => /^Only config\/ is versioned by default \(\d+ data-root files untracked\)/.test(s));
    const marker = dexec(`test -f ${DATA}/.git-module-root-denied && echo y || echo n`);
    const ev = (await events()).find((e) => /^Only config\/ is versioned by default/.test(e.message || ''));
    return pass(lines.includes('/*') && lines.includes('!/config/') && !tracked && fileIn(rootFile).trim() === 'root' && msg && marker === 'y' && ev,
      `rules=${lines.includes('/*')} tracked=${!!tracked} commit=${msg} marker=${marker} event=${ev ? ev.message.slice(0, 80) : 'none'}`);
  });

  await check('a certificate the repository tracks is taken out at start-up, in a commit that says so, and stays on disk', async () => {
    const msg = cgit('.', `log -1 --diff-filter=D --format=%s -- ${cert}`);
    // Nothing else goes with it: the change made while the gateway was down is the sweep's, in its own commit.
    const held = cgit('.', `show --name-only --format= ${cgit('.', `log -1 --diff-filter=D --format=%H -- ${cert}`)}`).split('\n').filter((f) => f && f !== '.gitignore').join(',');
    const tracked = cgit('.', `ls-files -- ${cert}`);
    const disk = fileIn(cert).trim();
    dexec(`rm -f ${DATA}/${cert}`);
    return pass(msg === 'Never version keys, certificates or local config' && held === cert && !tracked && disk === 'not-a-key', `commit holds ${held}; removed by "${msg}" tracked=${!!tracked} on disk="${disk}"`);
  });

  await check('versionPolicyOnce: the 3.10 records rule is rewritten so the Git policy is versioned', async () => {
    const lines = fileIn('.gitignore').split('\n').map((l) => l.trim());
    const msg = cgit('.', `log --format=%s -n 30`).split('\n').includes('Version the Git policy with the config');
    const marker = dexec(`test -f ${DATA}/.git-module-policy-versioned && echo y || echo n`);
    return pass(RECORDS.every((r) => lines.includes(r)) && !lines.includes('**/com.operametrix.ignition.git/') && msg && marker === 'y',
      `records=${RECORDS.map((r) => lines.includes(r))} old=${lines.includes('**/com.operametrix.ignition.git/')} commit=${msg} marker=${marker}`);
  });

  await check('GitLegacyImporter: a pre-8.3 SSH key row becomes an encrypted credential resource and leaves its table', async () => {
    const c = await until(async () => (await creds()).find((x) => x.type === 'SSH' && x.id === LID), 30000, 2000);
    const res = fileIn(`config/resources/core/com.operametrix.ignition.git/git-user-ssh-key/${LID}/config.json`);
    const left = sql(`SELECT COUNT(*) FROM ${table} WHERE ${idCol}=${LID}`);
    const marker = dexec(`test -f ${DATA}/.git-module-legacy-migrated && echo y || echo n`);
    if (c) await api('POST', '/credential-remove', { type: 'SSH', id: LID });
    return pass(c && c.name === `legacy-${T}` && res && !res.includes(KEY_TEXT) && left === '0' && marker === 'y',
      `credential=${JSON.stringify(c || null).slice(0, 120)} resource=${res.length}B plaintext=${res.includes(KEY_TEXT)} rows=${left} marker=${marker}`);
  });

  await check('RetiredResourceCleanup: a retired git-trigger resource is deleted at start', async () => {
    const gone = await until(async () => dexec(`test -e ${RET} && echo y || echo n`) === 'n', 20000, 2000);
    return pass(gone, gone ? '' : 'still on disk');
  });

  await check('credential check runs by itself 30 s after start', async () => {
    const c = await until(async () => { const x = (await creds()).find((y) => y.type === 'HTTPS' && y.id === credId.writer); return x && x.check ? x : null; }, 90000, 3000);
    const reach = c ? (c.check.reach || []).find((r) => r.target === 'Example_A') : null;
    const after = c ? c.check.checkedAt - up : 0;
    return pass(c && after >= 25000 && after < 120000 && reach && reach.read && reach.push, `checked ${c ? after / 1000 + ' s after startup()' : 'never'} reach=${JSON.stringify(reach)}`);
  });

  await check('credential check: its next (daily) run is scheduled', async () => {
    // The check's own thread, from a thread dump: a run waiting in the queue parks it with a timeout
    // (TIMED_WAITING); an empty queue parks it without one (WAITING). The one-day period itself is
    // not measured.
    await sleep(5000);
    const since = rsh('date +%s');
    // Single-quoted, so the container's shell expands the loop, not this host's.
    rsh(`docker exec ${E.CONTAINER} sh -c 'for d in /proc/[0-9]*; do [ "$(cat $d/comm 2>/dev/null)" = java ] && kill -3 \${d#/proc/}; done; true'`);
    await sleep(3000);
    const dump = rsh(`docker logs --since ${since} ${E.CONTAINER} 2>&1`).split('\n');
    const at = dump.findIndex((l) => l.includes('"git-credential-check"'));
    const state = at < 0 ? '' : (dump.slice(at, at + 3).find((l) => l.includes('java.lang.Thread.State:')) || '');
    return pass(/TIMED_WAITING/.test(state), at < 0 ? `no git-credential-check thread in ${dump.length} dump lines` : state.trim());
  });

  // After a restart: in the run that went through the commissioning screen (a module just accepted) Ignition
  // exits without shutting its modules down.
  await check('an auto-commit running when the gateway is told to stop is finished first: the commit is made before it stops, and no lock file is left', async () => {
    // Time to arm the filter between the change being seen and its commit.
    await api('POST', '/policy', { ...OPEN_POLICY, commitQuietSeconds: 8 });
    await clean();
    const file = `config/regtest-stop-${T}.txt`;
    // Tracked first, and changed to text of the same length below: only then does a status read a file's content.
    asGw(`echo before > ${DATA}/${file}`);
    cgit('.', `add ${file}`);
    cgit('.', `commit -q -m "to be stopped" -- ${file}`);
    // Git passes this file through a filter whenever it reads it: once armed, 2 s the first time (a status, in
    // which the gateway is told to stop) and 2 s the first time with the index locked. JGit lets go of the locks
    // it holds when the stop begins, so the lock file that can stay behind is one taken after that.
    fs.writeFileSync(path.join(E.STATE_DIR, 'slow-clean'), ['#!/bin/sh', 'S=/tmp/regtest-stop', `if [ -e $S/armed ]; then`,
      `  if [ -e ${DATA}/.git/index.lock ]; then [ -e $S/locked ] || { touch $S/locked; sleep 2; }`,
      '  else [ -e $S/reading ] || { touch $S/reading; sleep 2; }; fi', 'fi', 'cat', ''].join('\n'));
    cpIn(path.join(E.STATE_DIR, 'slow-clean'), '/tmp/regtest-slow-clean');
    asGw(`rm -rf /tmp/regtest-stop && mkdir -p /tmp/regtest-stop ${DATA}/.git/info && echo '${file} filter=regtestslow' > ${DATA}/.git/info/attributes`);
    cgit('.', "config filter.regtestslow.clean 'sh /tmp/regtest-slow-clean'");
    const there = (f) => dexec(`test -e /tmp/regtest-stop/${f} && echo y || echo n`) === 'y';
    let during, stopped, lock;
    try {
      asGw(`echo stopme > ${DATA}/${file}`);
      if (!await until(async () => (await api('GET', '/remote')).json.commitInMs > 2000, 60000, 300)) throw new Error('no auto-commit was scheduled');
      asGw('touch /tmp/regtest-stop/armed');
      during = await until(async () => there('reading'), 30000, 100);
      rsh(`docker stop -t 60 ${E.CONTAINER} >/dev/null`);
      // As it stands stopped: the next start removes a lock file left behind.
      stopped = Date.parse(rsh(`docker inspect -f '{{.State.FinishedAt}}' ${E.CONTAINER}`));
      lock = rsh(`docker cp ${E.CONTAINER}:${DATA}/.git/index.lock - 2>/dev/null | wc -c`);
    } finally {
      await bounce();
      asGw(`rm -f ${DATA}/.git/info/attributes`);
      cgit('.', 'config --remove-section filter.regtestslow');
      await api('POST', '/policy', { ...OPEN_POLICY, commitQuietSeconds: 2 });
    }
    const at = cgit('.', `show HEAD:${file}`) === 'stopme' ? +cgit('.', `log -1 --format=%ct -- ${file}`) * 1000 : 0;
    return pass(during && there('locked') && at && at <= stopped && lock === '0',
      `told to stop during the commit=${!!during}, before it locked the index; staged=${there('locked')}; committed ${at ? `${(stopped - at) / 1000} s before it had stopped` : 'never'}; index.lock ${lock === '0' ? 'gone' : 'left'}`);
  });

  await check('a lock file that is there when the gateway starts stays, as another git may be using it: an event names it and its age, in the gateway repository and in a project\'s own; once it is deleted both take commits', async () => {
    const LOCKS = ['.git/index.lock', 'projects/Example_A/.git/index.lock'];
    fs.writeFileSync(path.join(E.STATE_DIR, 'a.lock'), 'x\n');
    await bounce(() => LOCKS.forEach((f) => cpIn(path.join(E.STATE_DIR, 'a.lock'), `${DATA}/${f}`)));
    const there = () => LOCKS.filter((f) => dexec(`test -e ${DATA}/${f} && echo y || echo n`) === 'y').length;
    // Past the start-up sweep's own attempt at a commit.
    await sleep(20000);
    const left = there();
    const ev = (await events()).filter((e) => e.type === 'lock' && e.outcome === 'warning').map((e) => `${e.scope} ${e.project || ''} ${e.message}`);
    const named = ev.some((m) => /^config {2}\.git\/index\.lock is there, \d+ (minute|hours)/.test(m)) && ev.some((m) => /^project Example_A projects\/Example_A\/\.git\/index\.lock is there, \d+ (minute|hours)/.test(m));
    writeIn(`projects/Example_A/regtest-lock-${T}.txt`, 'l\n');
    const body = { project: 'Example_A', paths: [`regtest-lock-${T}.txt`], message: 'after a lock' };
    const met = await api('POST', '/commit-changes', body);
    dexec(`rm -f ${LOCKS.map((f) => `${DATA}/${f}`).join(' ')}`);
    const c = await api('POST', '/commit-changes', body);
    const rel = `config/regtest-lock-${T}.txt`;
    asGw(`echo l > ${DATA}/${rel}`);
    const at = await until(async () => addedAt(rel), 60000, 2000);
    dexec(`rm -f ${DATA}/${rel}`);
    return pass(left === 2 && named && !ok(met) && /projects\/Example_A\/\.git\/index\.lock/.test(met.json.error) && ok(c) && at,
      `still there ${left} of 2; events ${JSON.stringify(ev)}; met ${met.status} ${met.text.slice(0, 200)}; then ${c.status} ${c.text.slice(0, 120)}; config committed=${!!at}`);
  });

  // Back to how the repository was, apart from the commits.
  fs.writeFileSync(path.join(E.STATE_DIR, 'older.gitignore'), ignoreBefore.endsWith('\n') ? ignoreBefore : ignoreBefore + '\n');
  cpIn(path.join(E.STATE_DIR, 'older.gitignore'), '/tmp/older.gitignore');
  // The auto-commit's sweep commits these.
  dexec(`cp /tmp/older.gitignore ${DATA}/.gitignore && chown 2003:2003 ${DATA}/.gitignore && rm -f ${DATA}/${rootFile} ${DATA}/${offline} ${DATA}/config/regtest-sweep-${T}.txt`);
}

const web = require('./web.js')({ E, GW, SRV, BR, D, DATA, srv, fromSrv, CODE, VIEW, commitFiles, remoteFiles, viewText, parentsOf, api, plat, call, ok, check, pass, until, sleep, rsh, cgit,
  dexec, remoteCommit, bareRev, logLines, events, project, topCommit, q, ctx: () => ctx, plainSession, setPhase: (p) => { phase = p; } });
const designer = require('./designer.js')({ E, GW, SRV, BR, D, DATA, srv, fromSrv, CODE, api, plat, call, session, ok, check, pass, until, sleep, rsh,
  cgit, dexec, remoteCommit, bareRev, logLines, events, project, topCommit, q, setPhase: (p) => { phase = p; } });

(async () => {
  await login();
  measureSkew();
  const want = (E.ONLY || 'sep1,comb,sep2,sep3,audit,merged,modes,sync').split(',');
  if (!want.includes('sep1')) {
    // A re-run against a kept gateway: the credentials sep1 saved are still there.
    for (const c of (await api('GET', '/credentials')).json.credentials || []) {
      if (c.type === 'HTTPS' && /writer$/.test(c.label) && !credId.writer) credId.writer = c.id;
      if (c.type === 'HTTPS' && /reader$/.test(c.label) && !credId.reader) credId.reader = c.id;
    }
  }
  if (!E.RUNNER_TOKEN && !want.includes('sep1') && want.some((w) => w !== 'web' && w !== 'designer')) {
    const t = await api('POST', '/runner', { enabled: true, generateToken: true });
    E.RUNNER_TOKEN = t.json.token;
  }
  for (const [n, f] of [['sep1', sep1], ['comb', comb], ['sep2', sep2], ['sep3', sep3], ['audit', audit], ['merged', merged], ['modes', modes], ['sync', sync], ['scheduled', scheduled], ['web', web], ['designer', designer]]) {
    if (want.includes(n)) {
      try { await f(); } catch (e) { rows.push({ phase: n, name: 'phase aborted', res: 'FAIL', detail: e.message.slice(0, 300) }); console.log('FAIL phase ' + n + ': ' + e.message); }
    }
  }
  await browser.close();
  const w = Math.max(...rows.map((r) => (r.phase + '  ' + r.name).length));
  console.log('\n' + 'RESULT  ' + 'CHECK'.padEnd(w) + '\n' + '-'.repeat(w + 8));
  for (const r of rows) console.log(`${r.res.padEnd(6)}  ${(r.phase + '  ' + r.name).padEnd(w)}${r.res === 'FAIL' ? '\n        ' + r.detail : ''}`);
  const fails = rows.filter((r) => r.res === 'FAIL').length;
  console.log(`\n${rows.length - fails} passed, ${fails} failed`);
  fs.writeFileSync(path.join(E.STATE_DIR, 'results.json'), JSON.stringify(rows, null, 1));
  process.exit(fails ? 1 : 0);
})().catch((e) => { console.error('suite: ' + e.message); process.exit(1); });

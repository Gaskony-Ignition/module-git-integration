// What the gateway's Modules page (/app/platform/system/modules, 8.3 and 2027 alike) says of Git Integration,
// read signed in as admin from the routes that page lists its tables from (/data/api/v1/modules/healthy and
// /quarantined; the page shows 20 rows at a time). run.sh calls it after the install and stops unless the module is running; the
// refusal run (run.sh --refusal) needs the opposite.
// usage: node module-state.js <gateway url> <admin password>; prints the row; exit 0 running, 1 not, 2 no answer.
const PW = process.env.PLAYWRIGHT_DIR ||
  '/Home-Claude/ignition-claude-toolkit/plugins/ignition/skills/verify-view/tool/node_modules/playwright';
const { chromium } = require(PW);
const NAME = 'Git Integration';
const ID = 'com.operametrix.ignition.git';

(async () => {
  const url = process.argv[2].replace(/\/+$/, '');
  const b = await chromium.launch();
  try {
    const pg = await (await b.newContext()).newPage();
    // The same sign-in as suite.js: two steps (user name, then password) on both versions.
    await pg.goto(url + '/web/home', { waitUntil: 'load', timeout: 90000 });
    const btn = pg.locator('text=Log In').first();
    await btn.waitFor({ state: 'visible', timeout: 30000 }); await pg.waitForTimeout(1500); await btn.click();
    const u = pg.locator('input').first(); await u.waitFor({ timeout: 30000 }); await u.fill('admin'); await u.press('Enter');
    const p = pg.locator('input[type="password"]').first(); await p.waitFor({ timeout: 30000 }); await p.fill(process.argv[3]); await p.press('Enter');
    await pg.waitForLoadState('networkidle', { timeout: 30000 }).catch(() => {});
    const list = async (which) => {
      const r = await pg.request.get(`${url}/data/api/v1/modules/${which}?limit=-1&offset=0`, { failOnStatusCode: false });
      if (!r.ok()) throw new Error(`/data/api/v1/modules/${which} answered ${r.status()}`);
      return ((await r.json()).items || []).map((m) => ({ ...m, list: which }));
    };
    const all = [...await list('healthy'), ...await list('quarantined')];
    const m = all.find((x) => x.id === ID || x.name === NAME);
    console.log(m ? `Modules page: ${m.name} ${m.version} ${m.list} state=${m.state} onStartup=${m.onStartup}` : `Modules page: ${NAME} not listed (${all.length} modules listed)`);
    process.exitCode = m && m.list === 'healthy' && m.state === 'ACTIVE' ? 0 : 1;
  } finally { await b.close(); }
})().catch((e) => { console.error(e.message); process.exit(2); });

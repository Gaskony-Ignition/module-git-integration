// Checks web.js's failure capture (netlog.js) in headless Chromium against a local page, no gateway:
// a same-document navigation (history.pushState) keeps the record, and a new document starts a new
// one, marking a request the old document left pending. Run: node test/regression/netlog-probe.js
// (exit 1 on any FAIL).
const http = require('http');
const { chromium } = require('playwright');
const netlog = require('./netlog');

const page = (n) => `<!doctype html><title>${n}</title><script src="${n}.js"></script>`;
const server = http.createServer((req, res) => {
  if (req.url === '/slow') return; // never answered: stays pending
  if (req.url.endsWith('.js')) {
    res.writeHead(200, { 'content-type': 'application/javascript' });
    return res.end(`console.log('loaded ${req.url.slice(0, -3)}')`);
  }
  res.writeHead(200, { 'content-type': 'text/html' });
  res.end(page(req.url));
});

(async () => {
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  const base = `http://127.0.0.1:${server.address().port}`;
  const browser = await chromium.launch();
  let failed = 0;
  const check = (name, ok, detail) => {
    console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}  ${ok ? '' : JSON.stringify(detail)}`);
    if (!ok) failed++;
  };
  try {
    const pg = await browser.newPage();
    const log = netlog();
    log.watch(pg);
    await pg.goto(`${base}/a`, { waitUntil: 'load' });
    const loadedA = log.since;
    await pg.evaluate(() => { fetch('/slow').catch(() => {}); });
    await pg.waitForTimeout(300);
    await pg.evaluate(() => { history.pushState({}, '', '/b'); console.log('after pushState'); });
    await pg.waitForTimeout(300);
    const slow = [...log.pending.values()].find((r) => r.url.endsWith('/slow'));
    check('pushState keeps the record (since unchanged)', log.since === loadedA, { since: log.since, loadedA });
    check('pushState keeps the console from before it',
      log.console.some((l) => l.includes('loaded /a')) && log.console.some((l) => l.includes('after pushState')), log.console);
    check('pushState keeps the document\'s responses', log.responses.some((l) => l.includes(`${base}/a.js `)), log.responses);
    check('a request this document left pending is not marked earlier', !!slow && slow.t >= log.since, { slow, since: log.since });

    await pg.goto(`${base}/c`, { waitUntil: 'load' });
    check('a new document starts a new record', log.since > loadedA && !log.console.some((l) => l.includes('loaded /a'))
      && log.console.some((l) => l.includes('loaded /c')), { since: log.since, console: log.console });
    const left = [...log.pending.values()].find((r) => r.url.endsWith('/slow'));
    check('the old document\'s pending request is marked earlier (or ended)', !left || left.t < log.since, { left, since: log.since });
  } finally {
    await browser.close();
    server.close();
  }
  console.log(failed ? `${failed} failed` : 'all passed');
  process.exit(failed ? 1 : 0);
})().catch((e) => { console.error(e); process.exit(1); });

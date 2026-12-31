// Checks secure-origin.js in headless Chromium against a local page, no gateway: at this machine's own
// LAN address the page under test is a secure context with a clipboard, the same address on another
// port is not, and an address that is already secure gets no flag. Run:
// node test/regression/secure-origin-probe.js (PLAYWRIGHT_DIR as for the suite; exit 1 on any FAIL).
const http = require('http');
const os = require('os');
const { chromium } = require(process.env.PLAYWRIGHT_DIR || 'playwright');
const { secureOriginLaunch } = require('./secure-origin');

let failed = 0;
const check = (name, ok, detail) => {
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${ok ? '' : `  — ${JSON.stringify(detail)}`}`);
  if (!ok) failed++;
};
const serve = () => new Promise((r) => {
  const s = http.createServer((req, res) => { res.writeHead(200, { 'content-type': 'text/html' }); res.end('<!doctype html><title>x</title>'); });
  s.listen(0, '0.0.0.0', () => r(s));
});

(async () => {
  for (const url of ['https://10.0.0.5:8043', 'http://localhost:8098', 'http://127.0.0.1:8121', 'http://[::1]:8088']) {
    const a = secureOriginLaunch(url);
    check(`${url} is already secure: no flag`, Object.keys(a).length === 0, a);
  }
  const ip = Object.values(os.networkInterfaces()).flat().find((i) => i.family === 'IPv4' && !i.internal);
  if (!ip) throw new Error('this machine has no address but loopback');
  const [a, b] = [await serve(), await serve()];
  const under = `http://${ip.address}:${a.address().port}`;
  const other = `http://${ip.address}:${b.address().port}`;
  const browser = await chromium.launch(secureOriginLaunch(`${under}/some/path`));
  try {
    const pg = await browser.newPage();
    const seen = async (url) => {
      await pg.goto(url);
      return pg.evaluate(() => ({ secure: isSecureContext, clipboard: !!navigator.clipboard }));
    };
    const u = await seen(under);
    check('the page under test, plain HTTP on a LAN address, is secure and has a clipboard', u.secure && u.clipboard, u);
    const o = await seen(other);
    check('the same address on another port is not', !o.secure && !o.clipboard, o);
  } finally {
    await browser.close();
    a.close();
    b.close();
  }
  console.log(failed ? `${failed} failed` : 'all passed');
  process.exit(failed ? 1 : 0);
})().catch((e) => { console.error(e); process.exit(1); });

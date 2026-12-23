// Clicks through the commissioning screen an unsigned module raises on the gateway's first start
// with it (Trust Unsigned Module, then its licence), as run.sh --local does for an unsigned build.
// usage: node commission.js <gateway url>
const PW = process.env.PLAYWRIGHT_DIR || 'playwright';
const { chromium } = require(PW);

(async () => {
  const url = process.argv[2].replace(/\/+$/, '');
  const b = await chromium.launch();
  try {
    const p = await b.newPage({ viewport: { width: 1366, height: 640 } });
    await p.goto(`${url}/welcome`, { waitUntil: 'networkidle' });
    await p.getByText('Trust', { exact: true }).click();
    await p.getByRole('button', { name: 'Trust Unsigned Module' }).click();
    await p.getByText('Review', { exact: true }).click();
    await p.getByText('I accept the terms in the License Agreement.').click();
    await p.getByRole('button', { name: 'Accept License' }).click();
    await p.getByRole('button', { name: 'Finish Setup' }).click();
    await p.getByRole('button', { name: 'Start Gateway' }).click();
    await p.waitForTimeout(1500);
  } finally { await b.close(); }
})().catch((e) => { console.error(e.message); process.exit(1); });

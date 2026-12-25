// The browser's own record of a page for a failed check's .log (web.js failShot): console messages,
// page errors, failed requests, requests still waiting for a reply, and script, stylesheet, /app/,
// /res/ and non-2xx responses, kept from the start of the main frame's last document load. A
// same-document navigation (history.pushState/replaceState, a #hash) is not a new document, so it
// keeps the record; Playwright's 'framenavigated' fires for those too, and is not used.
module.exports = function netlog() {
  const log = { since: Date.now(), console: [], errors: [], failed: [], responses: [], pending: new Map() };
  const stamp = () => `+${Date.now() - log.since}ms`;
  log.watch = (page) => {
    page.on('request', (r) => {
      if (r.isNavigationRequest() && r.frame() === page.mainFrame()) {
        Object.assign(log, { since: Date.now(), console: [], errors: [], failed: [], responses: [] });
      }
      log.pending.set(r, { t: Date.now(), method: r.method(), url: r.url() });
    });
    page.on('console', (m) => log.console.push(`${stamp()} ${m.type()}: ${m.text()} ${m.location().url || ''}:${m.location().lineNumber ?? ''}`));
    page.on('pageerror', (e) => log.errors.push(`${stamp()} ${e.stack || e.message}`));
    page.on('requestfailed', (r) => {
      log.pending.delete(r);
      log.failed.push(`${stamp()} ${r.method()} ${r.url()} ${r.failure() && r.failure().errorText}`);
    });
    page.on('requestfinished', (r) => log.pending.delete(r));
    page.on('response', (r) => {
      if (r.status() >= 300 || /\.(js|mjs|css)(\?|$)|\/app\/|\/res\//.test(r.url())) {
        log.responses.push(`${stamp()} ${r.status()} ${r.request().method()} ${r.url()} ${r.headers()['content-type'] || ''}`);
      }
    });
  };
  return log;
};

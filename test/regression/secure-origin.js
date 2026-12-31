// Playwright launch options for a gateway met on plain HTTP at a LAN address (the Windows rig): a
// browser gives such a page no clipboard, so the web phase's Copy checks could not read it. Only that
// one origin is treated as secure, and only when the browser does not already count it as secure.
// Playwright's default headless shell ignores the flag, so this needs its full Chromium
// (`playwright install chromium` fetches both). What a person gets on plain HTTP, without the flag, is
// checked by web.js's "Copy on plain HTTP" checks.
function secureOriginLaunch(url) {
  const u = new URL(url);
  const secure = u.protocol === 'https:' || /(^|\.)localhost$/.test(u.hostname) || /^127\./.test(u.hostname) || u.hostname === '[::1]';
  return secure ? {} : { channel: 'chromium', args: [`--unsafely-treat-insecure-origin-as-secure=${u.origin}`] };
}
module.exports = { secureOriginLaunch };

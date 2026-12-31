// Checks what designer-reach.js says when the Designer container cannot reach the gateway, with a stub
// docker and ssh first on PATH: no container, no Designer, no gateway. Run: node
// test/regression/designer-reach-check.js (exit 1 on any FAIL).
const fs = require('fs');
const os = require('os');
const path = require('path');

const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'designer-reach-'));
const stub = (name, body) => fs.writeFileSync(path.join(dir, name), `#!/bin/sh\n${body}\n`, { mode: 0o755 });
const env = { ...process.env, PATH: `${dir}:${process.env.PATH}`, HOME: dir };
const E = { RIG_NAME: 'stub' };
const reach = (extra = {}) => {
  try {
    return require('./designer-reach.js')({ E: { ...E, ...extra }, GW: 'http://127.0.0.1:8120', C: 'ignition-designer-web', DENV: env }).designerUrl();
  } catch (e) { return `error: ${e.message}`; }
};
let failed = 0;
function check(name, got, want) {
  const good = got === want;
  if (!good) failed++;
  console.log(`${good ? 'PASS' : 'FAIL'}  ${name}\n      ${got}${good ? '' : `\n      want ${want}`}`);
}
// docker: the container's state, its network, and curl in it answering only while the file "up" exists.
const docker = (state) => stub('docker', `case "$1 $2" in
  "container inspect") ${state} ;;
  "inspect "*) echo '{"bridge":{"Gateway":"172.17.0.1"}}' ;;
  "exec "*) [ -f ${dir}/up ] && echo '{"state":"RUNNING"}' || exit 7 ;;
esac`);
try {
  stub('ssh', 'exit 0');
  docker('echo "Error response from daemon: No such container: ignition-designer-web" >&2; exit 1');
  check('no such container', reach(), 'error: the Designer container ignition-designer-web does not exist');
  check('no such container on another engine', reach({ DESIGNER_DOCKER_HOST: 'ssh://other' }), 'error: the Designer container ignition-designer-web does not exist on ssh://other');
  docker('echo exited');
  check('container stopped', reach(), 'error: the Designer container ignition-designer-web is not running (docker says exited): start it');
  docker('echo "Cannot connect to the Docker daemon" >&2; exit 1');
  check('no docker daemon', reach(), 'error: cannot look for the Designer container ignition-designer-web: Cannot connect to the Docker daemon');
  docker('echo running');
  stub('ssh', 'echo "Control socket connect(/x/stub.sock): No such file or directory" >&2; exit 255');
  check('ssh forward fails', reach(), 'error: the Designer container cannot reach http://172.17.0.1:8120; the ssh forward failed (ssh exited 255): Control socket connect(/x/stub.sock): No such file or directory');
  stub('ssh', 'exit 0');
  check('forward made, gateway silent', reach(), 'error: the Designer container cannot reach http://172.17.0.1:8120');
  stub('ssh', `touch ${dir}/up`);
  check('forward made, gateway answers', reach(), 'http://172.17.0.1:8120');
} finally {
  fs.rmSync(dir, { recursive: true, force: true });
}
process.exit(failed ? 1 : 0);

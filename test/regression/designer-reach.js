// The address of the gateway under test as the Designer container reaches it, for the `designer` phase,
// with the ssh forward it takes on a rig. Says which part is missing when it cannot be reached: the
// container, the forward (with ssh's own words) or the gateway. Checked, with a stub docker and ssh,
// by designer-reach-check.js.
const path = require('path');
const { spawnSync } = require('child_process');

module.exports = ({ E, GW, C, DENV }) => {
  const gwPort = new URL(GW).port;
  const docker = (...args) => spawnSync('docker', args, { encoding: 'utf8', env: DENV });
  function containerGateway() {
    const j = JSON.parse(docker('inspect', C, '--format', '{{json .NetworkSettings.Networks}}').stdout);
    return Object.values(j)[0].Gateway;
  }
  function reachable(url) {
    return (docker('exec', C, 'curl', '-s', '-m6', url + '/StatusPing').stdout || '').includes('RUNNING');
  }
  const forwards = [];
  function cancelForwards() {
    while (forwards.length) spawnSync('ssh', forwards.pop(), { encoding: 'utf8', env: DENV });
  }
  // An interrupted run (Ctrl-C, run.sh's trap, a kill) ends the forward too; 'exit' covers a crash.
  let onExit = false;
  function cancelOnExit() {
    if (onExit) return;
    onExit = true;
    process.once('exit', cancelForwards);
    for (const [sig, n] of [['SIGINT', 2], ['SIGTERM', 15], ['SIGHUP', 1]]) {
      process.once(sig, () => { cancelForwards(); process.exit(128 + n); });
    }
  }
  // Throws, saying which, when there is no such container or it is not running: every later docker
  // exec would fail, and read as a gateway it cannot reach.
  function checkContainer() {
    const on = E.DESIGNER_DOCKER_HOST ? ` on ${E.DESIGNER_DOCKER_HOST}` : '';
    const r = docker('container', 'inspect', '--format', '{{.State.Status}}', C);
    const err = r.error ? r.error.message : (r.stderr || '').trim();
    if (r.status !== 0 && /no such (container|object)/i.test(err)) throw new Error(`the Designer container ${C} does not exist${on}`);
    if (r.status !== 0) throw new Error(`cannot look for the Designer container ${C}${on}: ${err.slice(0, 400)}`);
    const state = r.stdout.trim();
    if (state !== 'running') throw new Error(`the Designer container ${C} is not running${on} (docker says ${state}): start it`);
  }
  function designerUrl() {
    checkContainer();
    // A win rig slot is on SERVER-PC's own address, which the Designer container reaches as this machine does.
    if (!/^(127\.|localhost)/.test(new URL(GW).hostname) && reachable(GW)) return GW;
    const host = E.DESIGNER_FORWARD_SSH ? 'host.docker.internal' : containerGateway();
    const url = `http://${host}:${gwPort}`;
    let forward = '';
    if (!E.LOCAL && !reachable(url)) {
      // A rig slot is forwarded to this machine's loopback only; add a forward on the container's
      // bridge through the same ssh master `rig up` opened. A container on another engine cannot
      // reach this machine (Docker Desktop's VM has no route to it), so the forward goes the other
      // way, onto that host's loopback, which its containers reach as host.docker.internal; it
      // rides the ssh master DESIGNER_DOCKER_HOST's commands already opened.
      const fwd = E.DESIGNER_FORWARD_SSH
        ? ['-O', 'forward', '-R', `${gwPort}:127.0.0.1:${gwPort}`, E.DESIGNER_FORWARD_SSH]
        : ['-S', path.join(process.env.HOME, '.cache/rig', `${E.RIG_NAME}.sock`), '-O', 'forward',
          '-L', `${host}:${gwPort}:127.0.0.1:${gwPort}`, 'rig'];
      const r = spawnSync('ssh', fwd, { encoding: 'utf8', env: DENV });
      // Cancelled when the phase ends, pass, fail or interrupted (cancelForwards): a -R forward
      // otherwise stays on the host's loopback for as long as the ssh master lives.
      if (r.status === 0) { forwards.push(fwd.map((a) => (a === 'forward' ? 'cancel' : a))); cancelOnExit(); }
      else {
        const said = r.error ? r.error.message : (r.stderr || r.stdout || '').trim() || 'nothing';
        forward = `; the ssh forward failed (${r.status === null ? 'ssh did not finish' : `ssh exited ${r.status}`}): ${said.slice(0, 600)}`;
        console.log(`  designer${forward.slice(1)}`);
      }
    }
    if (!reachable(url)) throw new Error(`the Designer container cannot reach ${url}${forward}`);
    return url;
  }
  return { designerUrl, cancelForwards };
};

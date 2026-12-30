// The Designer's calls to the module, made as a signed-in Designer session without a Designer
// (designer-rpc/DesignerRpc.java says how). rpc(project, calls, who) opens a session on the project,
// makes the calls in order ([method, ...args], GitScriptInterface's) and answers one {value|error, ms}
// per call. It is asynchronous, so a check can act while a call runs.
// Needs javac (JDK 17 or later) on this machine, as the designer phase does.
const fs = require('fs');
const path = require('path');
const { spawn, spawnSync } = require('child_process');

module.exports = ({ E, rsh }) => {
  const IGN = '/usr/local/bin/ignition';
  const DIR = '/tmp/designer-rpc';
  const b64 = (v) => Buffer.from(String(v)).toString('base64');
  let ready = false;
  function build() {
    if (ready) return;
    const out = path.join(E.STATE_DIR, 'designer-rpc');
    fs.mkdirSync(out, { recursive: true });
    const r = spawnSync('javac', ['-encoding', 'UTF-8', '--release', '17', '-d', out, path.join(__dirname, 'designer-rpc', 'DesignerRpc.java')], { encoding: 'utf8' });
    if (r.status !== 0) throw new Error('designer-rpc compile: ' + (r.error ? r.error.message : r.stderr.slice(-600)));
    const tar = spawnSync('tar', ['-C', out, '-cf', '-', '.']).stdout.toString('base64');
    rsh(`echo ${tar} | base64 -d | docker exec -i ${E.CONTAINER} sh -c 'mkdir -p ${DIR} && tar -xf - -C ${DIR}'`);
    ready = true;
  }
  return function rpc(project, calls, { user = 'admin', password = E.GW_PASS } = {}) {
    build();
    const lines = [[user, project, password].map(b64).join('\t'),
      ...calls.map(([fn, ...args]) => [b64(fn), ...args.map((a) => (Array.isArray(a) ? a.map(b64).join(',') : b64(a)))].join('\t'))].join('\n');
    // On the container's host: this machine, or a rig (suite.js's rsh, but not waited on).
    const [cmd, argv] = E.LOCAL ? ['bash', ['-s']] : [E.RIG_TOOL, ['sh', '--rig', E.RIG_RIG, 'bash', '-s']];
    return new Promise((resolve, reject) => {
      const p = spawn(cmd, argv);
      let out = '', err = '';
      p.stdout.on('data', (d) => { out += d; });
      p.stderr.on('data', (d) => { err += d; });
      p.on('error', reject);
      p.on('close', () => {
        const got = out.split('\n').filter((l) => l.startsWith('{')).map((l) => JSON.parse(l));
        const why = got[0] && got[0].error ? got[0].error : got.length !== calls.length + 1 ? `${got.length} answers to ${calls.length + 1} lines: ${err.slice(-300)}` : '';
        if (why) reject(new Error('designer-rpc: ' + why)); else resolve(got.slice(1));
      });
      p.stdin.end(`docker exec -i ${E.CONTAINER} sh -c 'I=${IGN}; $I/lib/runtime/jre/bin/java -cp "${DIR}:$I/lib/core/common/*" DesignerRpc http://localhost:8088 "$(ls $I/data/var/ignition/modl/${path.basename(E.MODL)} $I/user-lib/modules/${path.basename(E.MODL)} 2>/dev/null | head -1)"' <<'RPC_EOF'\n${lines}\nRPC_EOF\n`);
    });
  };
};

#!/usr/bin/env bash
# Regression suite for Git Integration on a throwaway gateway. See docs/TESTING.md.
#   test/regression/run.sh <rig-name> [--rig oci|win] [--only <phase>[,<phase>]] [--keep]
#   test/regression/run.sh --local [PORT]  [--only ...] [--keep]      (on cigate or a cloud session, never on nigel-VM: docs/TESTING.md)
#   test/regression/run.sh --local [PORT] --refusal                    (the gateway refuses the other version's file)
# IGNITION=<version> picks the gateway (default 8.3.10; IMAGE overrides the image, with that version in its tag).
# Two files per release: GitIntegration-<v>.modl for 8.3 and GitIntegration-<v>-ignition2027.modl for 2027
# (./gradlew build -Ptarget2027). A 2027 gateway gets the 2027 file, any other the 8.3 file, and run.sh stops before
# a gateway starts if the file's module.xml requires another major. --refusal installs the other version's file
# instead and passes only if the gateway does not run it and its log says why (--local only).
# A rig name takes rig-<name> if it exists, else schedules it with `rig up` (oci, then win, unless
# --rig names one); with every rig full it stops (exit 3) rather than start a gateway here. --local
# starts a stock inductiveautomation/ignition container gitreg-<LOCAL_NAME> on this machine (port 8097
# unless PORT is given). gitreg-local is only the default name, with no LOCAL_NAME: each suite in
# docs/TESTING.md has its own LOCAL_NAME and port, so runs never meet. A cloud session runs the same
# command as cigate.
# Either way it installs build/GitIntegration-<version>.modl (or $MODL) with the Example_A /
# Example_B fixtures, stands up the TLS git servers on the docker bridge of the gateway's host,
# adds their CA to the gateway's Java truststore, then runs suite.js. Prints a PASS/FAIL table;
# exits 1 on any FAIL. The gateway and the servers are always removed (--keep leaves both up,
# for a re-run with --only).
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$HERE/../.." && pwd)
RIG=${RIG_TOOL:-$HOME/Ignition-Work/tools/rig}
IGNITION=${IGNITION:-8.3.10}
IMAGE=${IMAGE:-inductiveautomation/ignition:$IGNITION}
case $IGNITION in 2027*) MAJOR=2027 ;; *) MAJOR=8 ;; esac
case ${IMAGE##*:} in "$IGNITION"*) ;; *) echo "IMAGE $IMAGE is not Ignition $IGNITION: set IGNITION to its version" >&2; exit 2 ;; esac
LOCAL=; LPORT=8097; NAME=; ONLY=; KEEP=; WANT=; REFUSAL=
while [ $# -gt 0 ]; do
  case $1 in
    --local) LOCAL=1; NAME=${LOCAL_NAME:-local}; if [[ ${2:-} =~ ^[0-9]+$ ]]; then LPORT=$2; shift; fi; shift ;;
    --only) ONLY=$2; shift 2 ;;
    --rig) WANT=$2; shift 2 ;;
    --keep) KEEP=1; shift ;;
    --refusal) REFUSAL=1; shift ;;
    -*) echo "unknown option $1" >&2; exit 2 ;;
    *) NAME=$1; shift ;;
  esac
done
[ -n "$NAME" ] || { echo "usage: run.sh <rig-name> | --local [PORT]  [--only phases] [--keep] [--refusal]" >&2; exit 2; }
if [ -n "$REFUSAL" ] && [ -z "$LOCAL" ]; then echo "--refusal runs with --local only" >&2; exit 2; fi
# A rig gateway is the rig's own image (tools/rig: 8.3.10); run.sh does not pick its version. Any other
# version (IGNITION, IMAGE), 2027 among them, runs with --local: no rig has run 2027 yet (docs/TESTING.md).
if [ -z "$LOCAL" ] && [ "$IMAGE" != inductiveautomation/ignition:8.3.10 ]; then
  echo "$IMAGE runs with --local only: a rig gateway is the rig's own image, 8.3.10" >&2; exit 2
fi
VER=$(sed -n 's/^version=//p' "$REPO/version.properties")
# The file this run installs is for the gateway's major (the other one with --refusal).
WANT_MAJOR=$MAJOR; [ -z "$REFUSAL" ] || { [ "$MAJOR" = 2027 ] && WANT_MAJOR=8 || WANT_MAJOR=2027; }
SUFFIX=; [ "$WANT_MAJOR" = 2027 ] && SUFFIX=-ignition2027
# A signed build, else the unsigned one (`./gradlew build -Punsigned`; --local only).
# MODL names the file to install; it is never swapped for another one.
if [ -z "${MODL:-}" ]; then
  MODL=$REPO/build/GitIntegration-$VER$SUFFIX.modl
  [ -f "$MODL" ] || MODL=$REPO/build/GitIntegration-$VER$SUFFIX.unsigned.modl
fi
[ -f "$MODL" ] || { echo "no $MODL — build first${SUFFIX:+ (./gradlew build -Ptarget2027)}" >&2; exit 2; }
GOT_MAJOR=$(python3 -I -c 'import sys, zipfile, re; m = re.search(r"<requiredIgnitionVersion>\s*([0-9]+)\.", zipfile.ZipFile(sys.argv[1]).read("module.xml").decode()); print(m.group(1) if m else "")' "$MODL")
if [ "$GOT_MAJOR" != "$WANT_MAJOR" ]; then
  echo "$(basename "$MODL") requires Ignition ${GOT_MAJOR:-?}.x but this run needs the file for ${WANT_MAJOR/#8/8.3} on $IMAGE${REFUSAL:+ (refusal run)}" >&2; exit 2
fi
UNSIGNED=; python3 -c 'import sys, zipfile; sys.exit("certificates.p7b" in zipfile.ZipFile(sys.argv[1]).namelist())' "$MODL" && UNSIGNED=1
if [ -n "$UNSIGNED" ] && [ -z "$LOCAL" ]; then echo "$MODL is unsigned: only --local installs it" >&2; exit 2; fi

ST=$HOME/.cache/rig/gitreg-$NAME; mkdir -p "$ST"; chmod 700 "$ST"
if [ -n "$LOCAL" ]; then
  CONTAINER=gitreg-$NAME   # LOCAL_NAME (docker.sh: docker) keeps two local runs apart
  hsh() { bash -s; }                       # commands for the gateway's host
  # LOCAL_ADDR: this machine's own LAN address, to meet the gateway as a rig's plain-HTTP address does (docs/TESTING.md).
  GW_URL=http://${LOCAL_ADDR:-localhost}:$LPORT; PORT=9480
else
  CONTAINER=rig-$NAME
  RIGNAME=
  hsh() { "$RIG" sh --rig "$RIGNAME" bash -s; }
fi

cleanup() {
  local rc=$?
  # --local never removes a gateway (or its git servers) this run did not start: it was kept by an
  # earlier run, or belongs to another one.
  if [ -n "$LOCAL" ] && [ -z "$fresh" ]; then
    echo "left $CONTAINER and its git servers as found (not started by this run)"
  elif [ -z "$KEEP" ]; then
    # A failed run's gateway log outlives the gateway, for the cause of a miss the suite only saw the effect of.
    if [ "$rc" -ne 0 ] && [ -n "$LOCAL" ]; then
      docker logs "$CONTAINER" > "${TMPDIR:-/tmp}/gitreg-$NAME-gateway-$(date +%Y%m%d-%H%M%S).log" 2>&1 || true
    fi
    echo "docker rm -f -v gitreg-$NAME-srv gitreg-$NAME-sink; docker volume rm -f gitreg-$NAME; true" | hsh >/dev/null 2>&1 || true
    if [ -n "$LOCAL" ]; then docker rm -f -v "$CONTAINER" >/dev/null 2>&1 || true; else "$RIG" down "$NAME" || true; fi
    rm -rf "$ST"
  else
    echo "kept $CONTAINER and its git servers (--keep); state in $ST"
  fi
  exit $rc
}

wait_running() {  # a pending module parks the gateway in commissioning while StatusPing says RUNNING
  local end=$(( $(date +%s) + 300 ))
  until curl -s -m3 "$GW_URL/system/gwinfo" | grep -q 'ContextStatus=RUNNING'; do
    [ "$(date +%s)" -lt "$end" ] || { echo "$CONTAINER not running after 300s" >&2; exit 6; }
    sleep 5
  done
}

# Same as `rig modl`: accepting the certificate and licence is writing both into modules.json.
# An unsigned build sits in user-lib/modules instead, and the gateway (started with
# -Dignition.allowunsignedmodules=true) asks on the commissioning screen, which commission.js clicks through.
install_local() {
  local d=/usr/local/bin/ignition/data entries dir=/usr/local/bin/ignition/data/var/ignition/modl
  [ -z "$UNSIGNED" ] || dir=/usr/local/bin/ignition/user-lib/modules
  entries=$(python3 -I - "$MODL" "$dir" <<'PY'
import sys, zipfile, zlib, hashlib, base64, re, json, os
m = sys.argv[1]; z = zipfile.ZipFile(m)
xml = z.read("module.xml").decode()
mid = re.search(r"<id>([^<]+)", xml).group(1)
e = {"filename": sys.argv[2] + "/" + os.path.basename(m), "onStartup": "enabled"}
if "certificates.p7b" in z.namelist():
    pem = z.read("certificates.p7b").decode()
    der = base64.b64decode("".join(pem.split("-----")[2].split()))
    e["certFingerprint"] = hashlib.sha1(der).hexdigest()
    lic = re.search(r"<license>([^<]+)", xml)
    if lic: e["licenseAgreementHash"] = zlib.crc32(z.read(lic.group(1)))
print(json.dumps({mid: e}))
PY
)
  docker exec "$CONTAINER" mkdir -p $dir $d/projects
  docker cp "$MODL" "$CONTAINER:$dir/"
  for p in Example_A Example_B; do docker cp "$HERE/fixtures/$p" "$CONTAINER:$d/projects/"; done
  docker cp "$CONTAINER:$d/modules.json" "$ST/modules.json"
  python3 -c 'import json,sys; p=sys.argv[1]; d=json.load(open(p)); d.update(json.loads(sys.argv[2])); json.dump(d, open(p,"w"), indent=2)' "$ST/modules.json" "$entries"
  docker cp "$ST/modules.json" "$CONTAINER:$d/modules.json"
  local u; u=$(docker exec "$CONTAINER" stat -c %u:%g $d)
  docker exec -u 0 "$CONTAINER" chown -R "$u" $d/modules.json $dir $d/projects
  docker restart "$CONTAINER" >/dev/null
  if [ -n "$UNSIGNED" ]; then
    local end=$(( $(date +%s) + 300 ))
    until curl -s -m3 "$GW_URL/StatusPing" | grep -q COMMISSIONING; do
      if [ -n "$REFUSAL" ] && curl -s -m3 "$GW_URL/system/gwinfo" | grep -q 'ContextStatus=RUNNING'; then break; fi
      [ "$(date +%s)" -lt "$end" ] || { echo "$CONTAINER never asked to trust the unsigned module" >&2; exit 6; }
      sleep 3
    done
    curl -s -m3 "$GW_URL/StatusPing" | grep -q COMMISSIONING && node "$HERE/commission.js" "$GW_URL"
  fi
  wait_running
}

# The module's row on the gateway's Modules page (module-state.js): exit 0 when it is ACTIVE.
module_state() { node "$HERE/module-state.js" "$GW_URL" "$GW_PASS"; }

fresh=
if [ -n "$LOCAL" ]; then
  trap cleanup EXIT INT TERM
  if docker ps -a --format '{{.Names}}' | grep -qx "$CONTAINER"; then
    # Reused (an earlier --keep): only on the port it publishes, or this run would talk to another gateway.
    had=$(docker port "$CONTAINER" 8088/tcp 2>/dev/null | sed -n '1s/.*://p')
    [ "$had" = "$LPORT" ] || { echo "$CONTAINER publishes port ${had:-none}, not $LPORT: give that port, or remove it" >&2; exit 2; }
  else
    umask 077; openssl rand -hex 12 > "$ST/admin"; umask 022
    docker run -d --name "$CONTAINER" -p "$LPORT:8088" --label com.gaskony.idle-stop=never --restart no \
      -e ACCEPT_IGNITION_EULA=Y -e IGNITION_EDITION=standard -e GATEWAY_ADMIN_USERNAME=admin \
      -e GATEWAY_ADMIN_PASSWORD="$(cat "$ST/admin")" -e GATEWAY_INIT_MEMORY=512m -e GATEWAY_MAX_MEMORY=2048m \
      -e MALLOC_ARENA_MAX=2 "$IMAGE" ${UNSIGNED:+-- -Dignition.allowunsignedmodules=true} >/dev/null
    end=$(( $(date +%s) + 300 ))
    until [ "$(curl -s -m3 "$GW_URL/StatusPing")" = '{"state":"RUNNING"}' ]; do
      [ "$(date +%s)" -lt "$end" ] || { echo "$CONTAINER not healthy" >&2; exit 6; }; sleep 5
    done
    fresh=1
  fi
  GW_PASS=$(cat "$ST/admin")
  if [ -n "$REFUSAL" ]; then
    install_local
    echo "installed $(basename "$MODL") on $IMAGE"
    state=$(module_state) && running=1 || running=
    echo "$state"
    said=$(docker logs "$CONTAINER" 2>&1 | grep -E 'Module "Git Integration" requires Ignition .* is not compatible with Ignition' | tail -2 | cut -c1-400)
    echo "gateway log lines refusing the module:"; echo "${said:-  (none)}" | sed 's/^/  /'
    if [ -z "$running" ] && [ -n "$said" ]; then
      echo "PASS  $IMAGE does not run the $(basename "$MODL") file; its log refuses it for its version"; exit 0
    fi
    echo "FAIL  $IMAGE ${running:+RUNS the wrong file}${running:-its log has no version refusal}"; exit 1
  fi
else
  # The git servers are sidecars beside the gateway on its docker host, reached only through docker
  # (exec, volumes): win's rig commands run on this machine with DOCKER_HOST, oci's on the rig itself.
  if ! "$RIG" pass "$NAME" >/dev/null 2>&1; then "$RIG" up "$NAME" ${WANT:+--rig "$WANT"} --wait 300; fresh=1; fi
  RIGNAME=$(cat "$HOME/.cache/rig/$NAME.rig")
  trap cleanup EXIT INT TERM
  SLOT=$("$RIG" sh --rig "$RIGNAME" "docker inspect -f '{{index .Config.Labels \"rig.slot\"}}' $CONTAINER")
  case $RIGNAME in
    oci) GW_URL=http://127.0.0.1:812$SLOT ;;   # the ssh forward `rig up` opened
    win)   # RIG_ADDR_win, else the default in the rig tool itself, so the address is written in one place
      RIG_ADDR_win=${RIG_ADDR_win:-$(sed -n 's/^RIG_ADDR_win=${RIG_ADDR_win:-\([^}]*\)}.*/\1/p' "$RIG")}
      GW_URL=http://${RIG_ADDR_win:?set RIG_ADDR_win to the address of the win rig host}:813$SLOT ;;
    *) echo "unknown rig $RIGNAME" >&2; exit 2 ;;
  esac
  PORT=$((9400 + SLOT * 10))
  GW_PASS=$("$RIG" pass "$NAME")
fi

if [ -n "$fresh" ] || [ ! -f "$ST/env" ]; then
  # Server passwords are made per run and live only in the 0700 state folder and the host's /tmp.
  umask 077
  printf 'W_PW=%s\nR_PW=%s\n' "$(openssl rand -hex 12)" "$(openssl rand -hex 12)" > "$ST/env"
  umask 022
  . "$ST/env"
  out=$({ printf 'NAME=%q PORT=%q W_PW=%q R_PW=%q\n' "$NAME" "$PORT" "$W_PW" "$R_PW"
          printf 'FIXTURES=%q\n' "$(tar -C "$HERE/fixtures" -cf - Example_A Example_B | base64 -w0)"
          printf 'GITSERVER=%q\n' "$(base64 -w0 < "$HERE/gitserver.py")"
          printf 'IMG=%q\n' "${GITSERVER_IMAGE:-}"
          cat "$HERE/rig-servers.sh"; } | hsh) || { echo "git servers failed: $out" >&2; exit 1; }
  grep '^BR=[0-9.]*$' <<<"$out" >> "$ST/env" || { echo "git servers failed: $out" >&2; exit 1; }
  sed -n '/^CA-BEGIN$/,/^CA-END$/p' <<<"$out" | sed '1d;$d' > "$ST/ca.crt"
  [ -s "$ST/ca.crt" ] || { echo "git servers failed: $out" >&2; exit 1; }
  # The test CA goes into the gateway JVM's truststore; the module install's restart loads it.
  K=/usr/local/bin/ignition/lib/runtime/jre   # links to jre-nix or jre-aarch64 (the oci rig is ARM)
  { echo "docker exec -i -u 0 $CONTAINER sh -c 'cat > /tmp/gitreg-ca.pem' <<'PEM'"; cat "$ST/ca.crt"; echo PEM
    echo "docker exec -u 0 $CONTAINER $K/bin/keytool -importcert -noprompt -alias gitreg-ca -file /tmp/gitreg-ca.pem -cacerts -storepass changeit"; } | hsh >/dev/null
  # A throwaway signing key (made by rig-servers.sh in the srv sidecar) stands in for GitHub's web-flow
  # key: the gateway trusts it instead (-Dgitmodule.trustedSigningKeys, read at start-up), and the
  # suite signs commits with it.
  { echo "set -e -o pipefail"
    echo "docker exec gitreg-$NAME-srv cat /tmp/gitreg-$NAME/signing.asc | docker exec -i -u 0 $CONTAINER sh -c 'cat > /usr/local/bin/ignition/gitreg-signing.asc'"
    echo "docker exec -u 0 $CONTAINER sh -c \"sed -i '/gitmodule.trustedSigningKeys/d' /usr/local/bin/ignition/data/ignition.conf; echo 'wrapper.java.additional.91=-Dgitmodule.trustedSigningKeys=/usr/local/bin/ignition/gitreg-signing.asc' >> /usr/local/bin/ignition/data/ignition.conf\""
  } | hsh >/dev/null
  if [ -n "$LOCAL" ]; then install_local
  else "$RIG" modl "$NAME" "$MODL" --project "$HERE/fixtures/Example_A" --project "$HERE/fixtures/Example_B"; fi
  # Running, not merely installed: the Modules page's row (a module that fails its startup is listed as faulted).
  if [ -n "$LOCAL" ]; then module_state || { echo "$(basename "$MODL") is not running on $IMAGE" >&2; exit 6; }; fi
  # git inside the throwaway container, so the suite can stage states (dirty files, a lone master,
  # fetched branches) in the gateway's own repositories.
  # The oci host's containers get no answer from the host's resolver; apt needs one.
  [ "${RIGNAME:-}" != oci ] || echo "docker exec -u 0 $CONTAINER sh -c 'echo nameserver 1.1.1.1 > /etc/resolv.conf'" | hsh >/dev/null
  # (docker.sh's gateway image has it already.)
  echo "docker exec $CONTAINER git --version >/dev/null 2>&1 || docker exec -u 0 $CONTAINER sh -c 'apt-get update -qq >/dev/null && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends git >/dev/null 2>&1'" | hsh
fi
. "$ST/env"

# The web and designer phases make and remove their own records on the assumption of a gateway no
# other phase has used (the gateway phases leave credentials and mode definitions behind).
for alone in web designer; do
  if [[ ",${ONLY}," == *",$alone,"* ]] && { [ "$ONLY" != "$alone" ] || [ -z "$fresh" ]; }; then
    echo "The $alone phase runs alone, on a fresh gateway: run.sh ... --only $alone (or docker.sh --only $alone) without reusing a kept one." >&2
    exit 2
  fi
done
export IGNITION GW_URL GW_PASS MODL RIG_TOOL="$RIG" RIG_NAME="$NAME" RIG_RIG="${RIGNAME:-}" CONTAINER LOCAL \
  GIT_PORT=$PORT BR W_PW R_PW ONLY STATE_DIR="$ST" MODL_VERSION=$VER
node "$HERE/suite.js"

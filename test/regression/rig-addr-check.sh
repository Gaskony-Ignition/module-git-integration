#!/usr/bin/env bash
# The address run.sh gives a gateway on the win rig: the rig tool's own default, or RIG_ADDR_win.
# Runs the real run.sh against a stub rig tool, a stub node (which prints the URL the suite would
# get) and a made-up module file: no gateway, no Docker, no rig. Exits 1 on any FAIL.
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
mkdir -p "$T/bin"
printf '#!/usr/bin/env bash\necho "GW_URL=$GW_URL"\n' > "$T/bin/node"
# The line below is tools/rig's own form, with an address of no real host.
cat > "$T/rig" <<'EOF'
#!/usr/bin/env bash
RIG_ADDR_win=${RIG_ADDR_win:-192.0.2.77}
case $1 in pass) echo pw ;; sh) cat >/dev/null; echo 2 ;; esac
EOF
grep -v '^RIG_ADDR_win=' "$T/rig" > "$T/rig-without"
chmod +x "$T/bin/node" "$T/rig" "$T/rig-without"
python3 -I - "$T/x.modl" <<'EOF'
import sys, zipfile
z = zipfile.ZipFile(sys.argv[1], "w")
z.writestr("module.xml", "<requiredIgnitionVersion>8.3.0</requiredIgnitionVersion>")
z.writestr("certificates.p7b", "")
z.close()
EOF
fails=0
try() {  # name, rig, tool, wanted text, VAR=value...
  local name=$1 rig=$2 tool=$3 want=$4 out st=$T/home/.cache/rig; shift 4
  mkdir -p "$st/gitreg-t"; echo "$rig" > "$st/t.rig"; : > "$st/gitreg-t/env"
  out=$(env -u RIG_ADDR_win -u IGNITION -u IMAGE "$@" HOME="$T/home" PATH="$T/bin:$PATH" RIG_TOOL="$T/$tool" MODL="$T/x.modl" \
    bash "$HERE/run.sh" t --only sep1 2>&1 </dev/null || true)
  if grep -qF -- "$want" <<<"$out"; then echo "PASS  $name"
  else echo "FAIL  $name  — want \"$want\", got: $(tr '\n' ' ' <<<"$out")"; fails=$((fails + 1)); fi
}
try "win rig: the address is the rig tool's default" win rig "GW_URL=http://192.0.2.77:8132"
try "win rig: RIG_ADDR_win overrides it" win rig "GW_URL=http://192.0.2.88:8132" RIG_ADDR_win=192.0.2.88
try "win rig: a rig tool with no default is an error that names RIG_ADDR_win" win rig-without "set RIG_ADDR_win"
try "oci rig: still the ssh forward on this machine" oci rig "GW_URL=http://127.0.0.1:8122"
[ "$fails" -eq 0 ]

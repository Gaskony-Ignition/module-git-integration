#!/usr/bin/env bash
# The gateway and web suites with nothing but Docker (Linux; the daemon's socket is shared with a
# runner container on the host network). See docs/TESTING.md.
#   test/regression/docker.sh [--only <phase>[,<phase>]] [--keep] [--rebuild]
# Builds three images once (gitreg-gateway: Ignition 8.3.10 with git; gitreg-gitserver; gitreg-runner:
# Node, Playwright, the docker CLI, JDK 17), builds the module unsigned in the runner when build/ has
# no .modl, then runs `run.sh --local` in the runner: a throwaway gateway on port 8097 that trusts the
# unsigned module through its commissioning screen, and the TLS git servers beside it.
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$HERE/../.." && pwd)
REBUILD=; ARGS=()
for a in "$@"; do if [ "$a" = --rebuild ]; then REBUILD=1; else ARGS+=("$a"); fi; done
# Each image is labelled with its Dockerfile's hash, so an edited Dockerfile rebuilds it.
for i in gateway gitserver runner; do
  f=$HERE/docker/$i.Dockerfile
  h=$(sha256sum "$f" | cut -c1-16)
  if [ -n "$REBUILD" ] || [ "$(docker image inspect -f '{{index .Config.Labels "gitreg.hash"}}' "gitreg-$i" 2>/dev/null)" != "$h" ]; then
    docker build -q --label "gitreg.hash=$h" -t "gitreg-$i" -f "$f" "$HERE/docker" >/dev/null
  fi
done
VER=$(sed -n 's/^version=//p' "$REPO/version.properties")
# The repository is mounted at its own path, so the paths run.sh hands the daemon (docker cp) are the same.
RUN=(docker run --rm --network host -v /var/run/docker.sock:/var/run/docker.sock -v "$REPO:$REPO" -w "$REPO"
  -e HOME="$REPO/build/gitreg-home" -e IMAGE=gitreg-gateway -e GITSERVER_IMAGE=gitreg-gitserver -e TMPDIR="$REPO/build")
if ! ls "$REPO"/build/GitIntegration-"$VER"*.modl >/dev/null 2>&1; then
  "${RUN[@]}" gitreg-runner sh -c 'rm -rf build/moduleContent && ./gradlew --no-daemon -q build -Punsigned'
fi
exec "${RUN[@]}" ${TERM:+-t} gitreg-runner test/regression/run.sh --local "${ARGS[@]}"

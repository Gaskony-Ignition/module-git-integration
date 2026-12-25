#!/usr/bin/env bash
# The gateway and web suites with nothing but Docker (Linux; the daemon's socket is shared with a
# runner container on the host network, which gives that container root on the host: run it only
# where that is acceptable). See docs/TESTING.md.
#   test/regression/docker.sh [--ignition <version>] [--only <phase>[,<phase>]] [--keep] [--rebuild] [--refusal] [--modl <file>]
# --ignition picks the gateway (8.3.10 unless given; 2027.2.0-beta4 builds and installs the 2027 file, -Ptarget2027).
# Builds three images (gitreg-gateway: Ignition 8.3.10 with git; gitreg-gitserver; gitreg-runner:
# Node, Playwright, the docker CLI, JDK 17), rebuilding one whose Dockerfile changed. Builds the
# module afresh, unsigned, in the runner (or takes the .modl --modl names), then runs
# `run.sh --local` in the runner: a throwaway gateway of its own, gitreg-docker-<time>-<pid> on a free
# port (never run.sh --local's gitreg-local, nor another run's; GITREG_NAME reuses a kept one), that trusts the unsigned module through its commissioning
# screen, and the TLS git servers beside it. Everything runs as the calling user.
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$HERE/../.." && pwd)
REBUILD=; MODL_GIVEN=; ARGS=(); IGNITION=${IGNITION:-8.3.10}
while [ $# -gt 0 ]; do
  case $1 in
    --rebuild) REBUILD=1; shift ;;
    --modl) MODL_GIVEN=$(cd "$(dirname "$2")" && pwd)/$(basename "$2"); shift 2 ;;
    --ignition) IGNITION=$2; shift 2 ;;
    *) ARGS+=("$1"); shift ;;
  esac
done
# Each image is labelled with its Dockerfile's hash, so an edited Dockerfile rebuilds it.
# The gateway image is tagged with its Ignition version (gitreg-gateway:<version>).
for i in gateway gitserver runner; do
  f=$HERE/docker/$i.Dockerfile
  h=$(sha256sum "$f" | cut -c1-16)
  t=gitreg-$i; [ "$i" != gateway ] || t=gitreg-gateway:$IGNITION
  if [ -n "$REBUILD" ] || [ "$(docker image inspect -f '{{index .Config.Labels "gitreg.hash"}}' "$t" 2>/dev/null)" != "$h" ]; then
    docker build -q --build-arg IGNITION="$IGNITION" --label "gitreg.hash=$h" -t "$t" -f "$f" "$HERE/docker" >/dev/null
  fi
done
T27=; SUFFIX=; case $IGNITION in 2027*) T27=-Ptarget2027; SUFFIX=-ignition2027 ;; esac
VER=$(sed -n 's/^version=//p' "$REPO/version.properties")
# Its own gateway per run, gitreg-docker-<time>-<pid>, so two runs never share or remove each other's;
# GITREG_NAME names one to reuse (kept by an earlier --keep run) on the port it already publishes.
NAME=${GITREG_NAME:-docker-$(date +%s)-$$}
PORT=$(docker port "gitreg-$NAME" 8088/tcp 2>/dev/null | sed -n '1s/.*://p' || true)
mkdir -p "$REPO/build/gitreg-home"
# The repository is mounted at its own path, so the paths run.sh hands the daemon (docker cp) are the
# same. As the calling user, with the socket's group, so build/ and the Gradle cache stay theirs.
RUN=(docker run --rm --network host -u "$(id -u):$(id -g)" --group-add "$(stat -c %g /var/run/docker.sock)"
  -v /var/run/docker.sock:/var/run/docker.sock -v "$REPO:$REPO" -w "$REPO"
  -e HOME="$REPO/build/gitreg-home" -e IGNITION="$IGNITION" -e IMAGE="gitreg-gateway:$IGNITION" -e GITSERVER_IMAGE=gitreg-gitserver
  -e TMPDIR="$REPO/build" -e LOCAL_NAME="$NAME" ${SHOTS:+-e SHOTS="$SHOTS"})
[ -t 1 ] && RUN+=(-t)
if [ -n "$MODL_GIVEN" ]; then
  [ -f "$MODL_GIVEN" ] || { echo "no $MODL_GIVEN" >&2; exit 2; }
  MODL=$MODL_GIVEN
  # The file alone, read-only: its folder may be build/, which holds the runner's HOME and TMPDIR.
  RUN+=(-v "$MODL:$MODL:ro")
else
  # Always built for this run: a .modl left in build/ may be from other sources. Only the unsigned
  # file this build makes is deleted first; a signed file in build/ (either version's) stays.
  # (--refusal wants the other version's file: run.sh says so; give it with --modl.)
  "${RUN[@]}" gitreg-runner sh -c "rm -rf build/moduleContent build/GitIntegration-$VER$SUFFIX.unsigned.modl && ./gradlew --no-daemon -q build -Punsigned $T27"
  MODL=$REPO/build/GitIntegration-$VER$SUFFIX.unsigned.modl
fi
# A free port, picked on the host network the gateway publishes to, unless the gateway is reused.
exec "${RUN[@]}" -e MODL="$MODL" -e PORT="$PORT" gitreg-runner sh -c \
  'p=${PORT:-$(python3 -c "import socket; s=socket.socket(); s.bind((\"\", 0)); print(s.getsockname()[1])")}; exec test/regression/run.sh --local "$p" "$@"' \
  run.sh "${ARGS[@]}"

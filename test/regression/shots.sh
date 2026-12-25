#!/usr/bin/env bash
# Recaptures the Versioning page's pictures in docs/images (README.md, docs/*.md): the web phase on a
# throwaway gateway of its own, with SHOTS set, so each picture is taken inside the check that sets
# its state up (web.js shot()), at 1366 wide and twice the pixels. The checks run as usual; a
# picture that cannot be taken is logged as "shot <file> failed" and the check goes on.
#   test/regression/shots.sh --local [PORT]          (or a rig: shots.sh <rig-name> --rig oci)
#   SHOTS=<folder> test/regression/shots.sh ...      (somewhere other than docs/images)
# The Designer's pictures (project-browser-badges.png, designer-branch-cleanup.png) need the real
# Designer: SHOTS_PHASE=designer runs the designer phase instead (see docs/TESTING.md for the
# DESIGNER_DOCKER_HOST variables), and designer.js takes each picture from inside the check that sets
# its state up.
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
export SHOTS=${SHOTS:-$(cd "$HERE/../.." && pwd)/docs/images}
exec "$HERE/run.sh" "$@" --only "${SHOTS_PHASE:-web}"

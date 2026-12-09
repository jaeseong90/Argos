#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Builds the Argos snmpsim test image (development only; ADR-0011 C-307, docs/24 section 16.1)
# from test/ndm/snmpsim and the self-generated recordings of test/ndm/recordings. Run it inside the
# shared server-it lock on a shared work tree:
#
#   bash test/lock/argos-lock.sh run server-it --purpose "snmpsim image" -- bash test/ndm/snmpsim/build.sh
#
# Usage: build.sh [tag]   (default argos-test/snmpsim:dev)
set -euo pipefail

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
context=$(cd "$here/.." && pwd)
tag=${1:-argos-test/snmpsim:dev}

if ! ls "$context/recordings/"*.snmprec >/dev/null 2>&1; then
  echo "build.sh: no recordings in $context/recordings (see its README)" >&2
  exit 2
fi
# Git Bash on Windows: hand docker.exe native paths (also when MSYS_NO_PATHCONV is set).
native() { if command -v cygpath >/dev/null 2>&1; then cygpath -m "$1"; else printf '%s' "$1"; fi; }
docker build --pull=false -f "$(native "$here/Dockerfile")" -t "$tag" "$(native "$context")"

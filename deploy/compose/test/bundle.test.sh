#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# req: N-11
# test-ids: T-BLD-043
#
# Tests of offline-bundle.sh bundle (ADR-0010 C-272) on the host, without Docker: a throwaway git
# repository with the tracked and new files of deploy/, a docker test double (image inspect, save)
# and a fake agent tarball. The archive argos-<version>.tar.gz unpacks to argos-<version>/ with
# argos-install.sh at the top (the committed copy), the gzip server image, the agent tarball, the
# committed deploy/ tree without local state, a README and SHA256SUMS that sha256sum -c accepts; a
# missing agent tarball, an existing archive and an uncommitted installer are refused (exit 2); a
# local change under deploy/ is warned about and not bundled. Needs git, tar, gzip and sha256sum.
set -euo pipefail

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
# shellcheck source=deploy/compose/test/lib.sh
source "$here/lib.sh"
REPO_ROOT=$(cd "$DEPLOY_DIR/.." && pwd)
# No containers here: native tools (git for Windows) need the usual MSYS path conversion.
unset MSYS_NO_PATHCONV

for c in git tar gzip sha256sum; do
  if ! command -v "$c" >/dev/null 2>&1; then
    echo "SKIP  $(basename "$0") ($c is not installed)"
    exit 0
  fi
done

tmp=$(mktemp -d "${TMPDIR:-/tmp}/argos-bundle-test.XXXXXX")
trap 'rm -rf "$tmp"' EXIT
repo=$tmp/repo
mkdir -p "$repo" "$tmp/bin" "$tmp/out"

# The deploy/ files of this checkout that git knows or would add (tracked, and new but not ignored):
# no .env, secrets/ or tls/ of a local installation.
(cd "$REPO_ROOT" && git ls-files -co --exclude-standard -- deploy) >"$tmp/files"
while IFS= read -r f; do
  [ -f "$REPO_ROOT/$f" ] || continue
  mkdir -p "$repo/$(dirname "$f")"
  cp "$REPO_ROOT/$f" "$repo/$f"
done <"$tmp/files"
# The line-ending rules of the repository (LF), whatever core.autocrlf says on this machine.
cp "$REPO_ROOT/.gitattributes" "$repo/.gitattributes"
git -C "$repo" init -q
git -C "$repo" add -A
git -C "$repo" -c user.name=argos-test -c user.email=test@example.invalid -c commit.gpgsign=false \
  commit -q -m "bundle test"

cat >"$tmp/bin/docker" <<'EOF'
#!/bin/sh
# Test double of docker for bundle.test.sh: one local image argos-server:9.9.9 (version 9.9.9).
case "$1 $2" in
  "image inspect")
    for a in "$@"; do last=$a; done
    [ "$last" = argos-server:9.9.9 ] || { echo "Error: No such image: $last" >&2; exit 1; }
    case "$*" in
      *image.version*) echo 9.9.9 ;;
      *) echo '[{"Id":"sha256:fake"}]' ;;
    esac
    ;;
  "save -o") printf 'fake image archive of %s\n' "$4" >"$3" ;;
  *) echo "fake docker: unsupported: $*" >&2; exit 1 ;;
esac
EOF
chmod 0755 "$tmp/bin/docker"
mkdir -p "$tmp/agent/argos-agent"
printf 'fake jar\n' >"$tmp/agent/argos-agent/argos-agent-9.9.9.jar"
tar -C "$tmp/agent" -czf "$tmp/argos-agent-9.9.9.tar.gz" argos-agent

bundle() { (cd "$tmp" && PATH="$tmp/bin:$PATH" sh "$repo/deploy/compose/offline-bundle.sh" bundle "$@"); }

expect_exit 0 "T-BLD-043 bundle: writes argos-9.9.9.tar.gz" \
  bundle --server-image argos-server:9.9.9 --agent-tarball "$tmp/argos-agent-9.9.9.tar.gz" --out "$tmp/out"
archive=$tmp/out/argos-9.9.9.tar.gz
TESTS_RUN=$((TESTS_RUN + 1))
if [[ -f "$archive" ]]; then
  echo "PASS  T-BLD-043 bundle: the archive exists"
else
  TESTS_FAILED=$((TESTS_FAILED + 1))
  echo "FAIL  T-BLD-043 bundle: the archive exists"
  finish
  exit 1
fi

check_true() { # check_true <description> <command...>
  local desc=$1
  shift
  TESTS_RUN=$((TESTS_RUN + 1))
  if "$@" >"$tmp/check.out" 2>&1; then
    echo "PASS  $desc"
  else
    TESTS_FAILED=$((TESTS_FAILED + 1))
    echo "FAIL  $desc"
    sed 's/^/      | /' "$tmp/check.out"
  fi
}

tar -tzf "$archive" >"$tmp/list"
layout() {
  for p in argos-install.sh argos-server-image.tar.gz argos-agent-9.9.9.tar.gz README SHA256SUMS \
    deploy/compose/argos-install.sh deploy/compose/argos-env-init.sh deploy/compose/argos-compose.sh \
    deploy/compose/compose.yaml deploy/compose/compose.proxy.yaml deploy/clickhouse/image.properties \
    deploy/postgres/roles.sql deploy/agent/install.sh; do
    grep -qx "argos-9.9.9/$p" "$tmp/list" || { echo "missing: $p"; return 1; }
  done
  # Only the listed top-level entries and deploy/.
  extra=$(sed -n 's|^argos-9\.9\.9/\([^/]*\)$|\1|p' "$tmp/list" | grep -vxE 'argos-install.sh|argos-server-image.tar.gz|argos-agent-9.9.9.tar.gz|README|SHA256SUMS|' || true)
  [ -z "$extra" ] || { echo "unexpected top-level entries: $extra"; return 1; }
}
check_true "T-BLD-043 bundle: argos-9.9.9/ holds argos-install.sh, the server image, the agent tarball, README, SHA256SUMS and deploy/" layout
no_local_state() {
  ! grep -E '^argos-9\.9\.9/deploy/compose/(\.env$|secrets/|tls/)' "$tmp/list"
}
check_true "T-BLD-043 bundle: no .env, secrets/ or tls/ of a local installation" no_local_state

tar -xzf "$archive" -C "$tmp/out"
top=$tmp/out/argos-9.9.9
sums_ok() { (cd "$top" && sha256sum -c SHA256SUMS >/dev/null); }
check_true "T-BLD-043 bundle: sha256sum -c SHA256SUMS passes in the unpacked directory" sums_ok
sums_cover() {
  n_files=$(cd "$top" && find . -type f ! -name SHA256SUMS | wc -l)
  n_sums=$(wc -l <"$top/SHA256SUMS")
  [ "$n_files" -eq "$n_sums" ] || { echo "$n_files files, $n_sums sums"; return 1; }
}
check_true "T-BLD-043 bundle: SHA256SUMS covers every file" sums_cover
installer_same() { cmp "$top/argos-install.sh" "$repo/deploy/compose/argos-install.sh"; }
check_true "T-BLD-043 bundle: the top-level argos-install.sh is the committed deploy/compose/argos-install.sh" installer_same
image_gz() { [ "$(gzip -dc "$top/argos-server-image.tar.gz")" = "fake image archive of argos-server:9.9.9" ]; }
check_true "T-BLD-043 bundle: argos-server-image.tar.gz is docker save of the image, gzip" image_gz
agent_same() { cmp -s "$top/argos-agent-9.9.9.tar.gz" "$tmp/argos-agent-9.9.9.tar.gz"; }
check_true "T-BLD-043 bundle: the agent tarball is copied unchanged" agent_same
readme() { grep -q 'sudo ./argos-install.sh --domain argos.example.com --cert fullchain.pem --key privkey.pem' "$top/README"; }
check_true "T-BLD-043 bundle: README gives the install command" readme
if [[ "$(uname -s)" == Linux ]]; then
  exec_bit() { grep -q '^-rwxr-xr-x' <(tar -tvzf "$archive" argos-9.9.9/argos-install.sh); }
  check_true "T-BLD-043 bundle: argos-install.sh is stored executable (0755)" exec_bit
  root_owned() { tar -tvzf "$archive" --numeric-owner | awk '{ print $2 }' | sort -u | grep -qx '0/0'; }
  check_true "T-BLD-043 bundle: entries are stored as owned by root (GNU tar)" root_owned
fi
expect_exit 0 "T-BLD-043 bundle: the unpacked argos-install.sh --help exits 0 (it finds deploy/compose)" \
  sh "$top/argos-install.sh" --help

# Refusals: exit 2, no archive written.
expect_exit 2 "T-BLD-043 bundle: an existing archive is refused (exit 2)" \
  bundle --server-image argos-server:9.9.9 --agent-tarball "$tmp/argos-agent-9.9.9.tar.gz" --out "$tmp/out"
expect_exit 2 "T-BLD-043 bundle: a missing agent tarball is refused (exit 2)" \
  bundle --server-image argos-server:9.9.9 --agent-tarball "$tmp/none.tar.gz" --out "$tmp/out2"
expect_exit 2 "T-BLD-043 bundle: a server image that is not local is refused (exit 2)" \
  bundle --server-image argos-server:0.0.1 --agent-tarball "$tmp/argos-agent-9.9.9.tar.gz" --out "$tmp/out3"
no_partial() { [ ! -e "$tmp/out2/argos-9.9.9.tar.gz" ] && [ -z "$(ls -A "$tmp/out3" 2>/dev/null)" ]; }
check_true "T-BLD-043 bundle: nothing is written after a refusal" no_partial

# A local change under deploy/ is not in the bundle (HEAD only) and is warned about.
printf '# local change\n' >>"$repo/deploy/compose/compose.yaml"
bundle --server-image argos-server:9.9.9 --agent-tarball "$tmp/argos-agent-9.9.9.tar.gz" --out "$tmp/out4" >"$tmp/dirty.out" 2>&1 || true
dirty_warned() { grep -q 'local changes under deploy/ are not in it' "$tmp/dirty.out" && grep -q 'deploy/compose/compose.yaml' "$tmp/dirty.out"; }
check_true "T-BLD-043 bundle: a local change under deploy/ is named in a warning" dirty_warned
dirty_excluded() { ! tar -xzOf "$tmp/out4/argos-9.9.9.tar.gz" argos-9.9.9/deploy/compose/compose.yaml | grep -q '# local change'; }
check_true "T-BLD-043 bundle: the local change is not in the bundle" dirty_excluded
git -C "$repo" checkout -q -- deploy/compose/compose.yaml

# The installer must be committed: the bundle takes deploy/ from HEAD.
git -C "$repo" rm -q --cached deploy/compose/argos-install.sh
git -C "$repo" -c user.name=argos-test -c user.email=test@example.invalid -c commit.gpgsign=false \
  commit -q -m "without the installer"
expect_exit 2 "T-BLD-043 bundle: an uncommitted argos-install.sh is refused (exit 2)" \
  bundle --server-image argos-server:9.9.9 --agent-tarball "$tmp/argos-agent-9.9.9.tar.gz" --out "$tmp/out5"

expect_exit 0 "T-BLD-043 offline-bundle.sh --help exits 0" sh "$repo/deploy/compose/offline-bundle.sh" --help
expect_exit 2 "T-BLD-043 offline-bundle.sh: an unknown command exits 2" sh "$repo/deploy/compose/offline-bundle.sh" frobnicate

finish

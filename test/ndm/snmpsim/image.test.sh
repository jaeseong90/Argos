#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# req: C-307
# test-ids: T-SV-355a T-SV-355b
#
# Tests of the Argos snmpsim test image (test/ndm/snmpsim, docs/24 section 16.1, 18 A.27 T-SV-355).
#
#   Static (always, no Docker): the base image is pinned by digest; Python packages are pinned by
#   version and SHA-256 and installed with --require-hashes from wheels only; the image copies only
#   the self-generated recordings, the start script and the requirements; no passphrase is baked
#   in; the start script defines the 12 SNMPv3 protocol combinations and one authNoPriv user.
#   Image (with --image <tag>, inside the server-it lock): the container runs as uid 10001, answers
#   SNMPv2c per recording, answers every SNMPv3 user through the independent net-snmp client
#   (Blumenthal and Cisco AES-192/256 key extensions told apart), keeps the passphrases out of its
#   log, and carries snmptrap and snmpinform. Passphrases are random per run.
#
# Usage: image.test.sh [--image <tag>]     Exit: 0 all passed, 1 a check failed, 2 usage error.
set -euo pipefail
export MSYS_NO_PATHCONV=1

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
image=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    --image) image=${2:?--image needs a tag}; shift 2 ;;
    *) echo "usage: $0 [--image <tag>]" >&2; exit 2 ;;
  esac
done

failed=0
passed=0
pass() { echo "PASS: $1"; passed=$((passed + 1)); }
fail() { echo "FAIL: $1"; failed=$((failed + 1)); }
check() { # check "<description>" command...
  local d=$1; shift
  if "$@" >/dev/null 2>&1; then pass "$d"; else fail "$d"; fi
}

dockerfile="$here/Dockerfile"
requirements="$here/requirements.txt"
runner="$here/argos-snmpsim.py"

# --- static -------------------------------------------------------------------------------------

froms=$(grep -E '^FROM ' "$dockerfile" || true)
check "T-SV-355a the Dockerfile has a FROM line" test -n "$froms"
check "T-SV-355a every base image is pinned by digest (@sha256:<64 hex>)" \
  bash -c '! grep -E "^FROM " "$1" | grep -vqE "@sha256:[0-9a-f]{64}( |$)"' _ "$dockerfile"
check "T-SV-355a pip installs with --require-hashes and wheels only" \
  grep -qE 'pip install .*--only-binary=:all: --require-hashes' "$dockerfile"
check "T-SV-355a no ADD, curl, wget or git in the image build (nothing fetched outside pip and apt)" \
  bash -c '! grep -nEi "^(ADD |.*\b(curl|wget|git clone)\b)" "$1"' _ "$dockerfile"
copies=$(grep -E '^COPY ' "$dockerfile" | sed -E 's/--chmod=[0-7]+ //; s/^COPY ([^ ]+) .*/\1/' | sort | tr '\n' ' ')
check "T-SV-355a the image copies only the requirements, the start script and recordings/*.snmprec" \
  test "$copies" = "recordings/*.snmprec snmpsim/argos-snmpsim.py snmpsim/requirements.txt "
check "T-SV-355a the Dockerfile builds with the classic builder too (Testcontainers): no BuildKit-only COPY --chmod/--link or RUN --mount" \
  bash -c '! grep -nE "^(COPY|ADD) .*--(chmod|link)|^RUN .*--mount" "$1"' _ "$dockerfile"
check "T-SV-355a no passphrase, key or community in the Dockerfile (ENV/ARG)" \
  bash -c '! grep -nEi "^(ENV|ARG) .*(KEY|PASS|SECRET|COMMUNITY)" "$1"' _ "$dockerfile"

reqs=$(grep -cE '^[a-zA-Z0-9_.-]+==[0-9][^ ]* \\$' "$requirements" || true)
unpinned=$(grep -E '^[a-zA-Z0-9_.-]' "$requirements" | grep -vcE '^[a-zA-Z0-9_.-]+==[0-9][^ ]* \\$' || true)
check "T-SV-355a every requirement is pinned with == ($reqs packages)" test "$reqs" -ge 6 -a "$unpinned" -eq 0
unhashed=$(awk '
  /^[A-Za-z0-9_.-]+==/ { if (name != "" && hashes == 0) print name; name = $1; hashes = 0; next }
  /--hash=sha256:[0-9a-f]{64}/ { hashes++ }
  END { if (name != "" && hashes == 0) print name }' "$requirements")
check "T-SV-355a every requirement carries at least one --hash=sha256" test -z "$unhashed"
for p in snmpsim pysnmp pyasn1 cryptography cffi pycparser; do
  check "T-SV-355a requirements pin $p" grep -qE "^$p==" "$requirements"
done
check "T-SV-355a recordings carry the self-generated notice (test/ndm/recordings/README.md)" \
  grep -q "self-generated" "$here/../recordings/README.md"

# Python on Windows (Git Bash) needs a native path; MSYS_NO_PATHCONV stops the automatic one.
native() { if command -v cygpath >/dev/null 2>&1; then cygpath -m "$1"; else printf '%s' "$1"; fi; }
users=$(python3 -I - "$(native "$runner")" <<'PY'
import ast, sys
tree = ast.parse(open(sys.argv[1], encoding="utf-8").read())
for node in tree.body:
    if isinstance(node, ast.Assign) and getattr(node.targets[0], "id", "") == "USERS":
        for t in ast.literal_eval(node.value):
            print("%s %s %s" % (t[0], t[1], t[2]))
PY
)
for combo in "MD5 AES" "SHA AES" "SHA224 AES" "SHA256 AES" "SHA384 AES" "SHA512 AES" \
  "SHA DES" "SHA AES192BLMT" "SHA AES256BLMT" "SHA AES192" "SHA AES256"; do
  check "T-SV-355b SNMPv3 user for $combo" bash -c 'grep -q " $1\$" <<<"$2"' _ "$combo" "$users"
done
check "T-SV-355b 12 authPriv users (6 auth x AES, 6 privacy x SHA-1) and one authNoPriv user" \
  test "$(grep -vc ' None$' <<<"$users")" -eq 12 -a "$(grep -c ' None$' <<<"$users")" -eq 1
check "T-SV-355b the start script logs at error level only (snmpsim prints USM keys at info)" \
  grep -q '"--log-level=error"' "$runner"

# --- image ----------------------------------------------------------------------------------------

if [[ -n "$image" ]]; then
  # head closes the pipe early; with pipefail tr's SIGPIPE (141) must not end the script.
  rand() { local s; s=$(LC_ALL=C tr -dc 'A-Za-z0-9' </dev/urandom 2>/dev/null | head -c 24) || true; printf '%s' "$s"; }
  SNMPSIM_AUTH_KEY=$(rand)
  SNMPSIM_PRIV_KEY=$(rand)
  export SNMPSIM_AUTH_KEY SNMPSIM_PRIV_KEY
  name="argos-snmpsim-test-$$"
  trap 'docker rm -f "$name" >/dev/null 2>&1 || true' EXIT
  docker run -d --rm --name "$name" -e SNMPSIM_AUTH_KEY -e SNMPSIM_PRIV_KEY "$image" >/dev/null
  in_container() { docker exec -e SNMPSIM_AUTH_KEY -e SNMPSIM_PRIV_KEY "$name" sh -c "$1"; }
  ready=0
  for _ in $(seq 1 60); do
    if in_container 'snmpget -v2c -c cisco-ios -t 1 -r 0 -Oqv 127.0.0.1:1161 1.3.6.1.2.1.1.5.0' >/dev/null 2>&1; then
      ready=1
      break
    fi
    sleep 1
  done
  check "T-SV-355b the simulator answers SNMPv2c within 60 s" test "$ready" -eq 1
  check "T-SV-355a the container runs as uid 10001" test "$(in_container 'id -u')" = "10001"
  check "T-SV-355a only self-generated recordings in the image (every file has the notice)" \
    in_container 'for f in /usr/local/share/argos-snmpsim/data/*; do case "$f" in *.snmprec) grep -q "Self-generated" "$f" || exit 1;; *) exit 1;; esac; done'
  for rec in cisco-ios juniper-junos fortinet-fortigate f5-bigip apc-ups dell-idrac synology-dsm; do
    check "T-SV-355b SNMPv2c community $rec answers sysName and the interface table" \
      in_container "snmpget -v2c -c $rec -t 2 -r 1 -Oqv 127.0.0.1:1161 1.3.6.1.2.1.1.5.0 | grep -q example.net && test \$(snmpbulkwalk -v2c -c $rec -t 2 -r 1 -Oqn 127.0.0.1:1161 1.3.6.1.2.1.2.2.1.1 | wc -l) -ge 2"
  done
  # net-snmp client protocol names: SHA-2 with a dash; AES-192/AES-256 use the Blumenthal key
  # extension, AES-192-C/AES-256-C the Reeder (Cisco) one.
  v3get() { # user level auth priv
    local args="-v3 -u $1 -l $2 -a $3 -A \"\$SNMPSIM_AUTH_KEY\""
    if [[ "$4" != - ]]; then args="$args -x $4 -X \"\$SNMPSIM_PRIV_KEY\""; fi
    in_container "snmpget $args -n cisco-ios -t 2 -r 1 -Oqv 127.0.0.1:1161 1.3.6.1.2.1.1.5.0 | grep -q example.net"
  }
  for row in "auth-md5 MD5 AES" "auth-sha1 SHA AES" "auth-sha224 SHA-224 AES" "auth-sha256 SHA-256 AES" \
    "auth-sha384 SHA-384 AES" "auth-sha512 SHA-512 AES" "priv-des SHA DES" "priv-aes128 SHA AES" \
    "priv-aes192-blumenthal SHA AES-192" "priv-aes256-blumenthal SHA AES-256" \
    "priv-aes192-cisco SHA AES-192-C" "priv-aes256-cisco SHA AES-256-C"; do
    set -- $row
    check "T-SV-355b SNMPv3 $1 ($2/$3) answers through net-snmp" v3get "$1" authPriv "$2" "$3"
  done
  check "T-SV-355b SNMPv3 authnopriv-sha256 answers authNoPriv" v3get authnopriv-sha256 authNoPriv SHA-256 -
  # The negative checks only count against a running simulator. With SHA-1 (20-byte key) the
  # AES-192/256 keys are extended, so the other key extension derives another key: no answer.
  for row in "priv-aes256-cisco AES-256 Cisco AES-256 Blumenthal" \
    "priv-aes192-cisco AES-192 Cisco AES-192 Blumenthal" \
    "priv-aes256-blumenthal AES-256-C Blumenthal AES-256 Cisco"; do
    set -- $row
    if [[ $ready -ne 1 ]] || v3get "$1" authPriv SHA "$2" >/dev/null 2>&1; then
      fail "T-SV-355b the $3 $4 user does not answer with the $5 key extension"
    else
      pass "T-SV-355b the $3 $4 user does not answer with the $5 key extension"
    fi
  done
  check "T-SV-355b a wrong passphrase gets no answer" \
    in_container 'test "$(id -u)" = 10001 && ! snmpget -v3 -u auth-sha256 -l authPriv -a SHA-256 -A wrong-passphrase-1 -x AES -X "$SNMPSIM_PRIV_KEY" -n cisco-ios -t 1 -r 0 127.0.0.1:1161 1.3.6.1.2.1.1.5.0'
  check "T-SV-355a snmptrap and snmpinform are in the image" in_container 'command -v snmptrap && command -v snmpinform'
  logs=$(docker logs "$name" 2>&1 || true)
  check "T-SV-355a the container log holds neither passphrase and has the start line" \
    bash -c '! grep -qF -e "$1" -e "$2" <<<"$3" && grep -q "argos-snmpsim: starting" <<<"$3"' \
    _ "$SNMPSIM_AUTH_KEY" "$SNMPSIM_PRIV_KEY" "$logs"
fi

echo "image.test.sh: $passed passed, $failed failed"
[[ $failed -eq 0 ]]

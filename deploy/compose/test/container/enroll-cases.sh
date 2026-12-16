#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# req: C-346
# test-ids: T-SV-930, T-SV-931, T-SV-932, T-SV-933, T-SV-934, T-SV-935, T-SV-936, T-SV-937, T-SV-938, T-SV-939, T-SV-940, T-SV-941, T-SV-949
#
# Cases of the one-command host agent installation deploy/host-agent/enroll.sh (ADR-0011 C-346,
# docs/27 section 3.3.14 item 5) as root in a pinned Linux container, against a stand-in of the
# Argos server: container/fake-argos-server.py (PY: the Python of the image; TLS=1: HTTPS with a
# private CA made here with openssl, else http with --plaintext) or, on images without curl and
# Python, container/fake-argos-curl.sh as curl (the same control directory, no network). The
# server serves /install/host.sh (enroll.sh itself, run as curl ... | sh -s --), the script tarball
# built here from deploy/host-agent (argos-host-agent/ with install.sh, lib.sh, config.yaml.tmpl,
# argos-host-agent-sync and README.md; install.sh pinned to the test packages and RELEASES pointed
# at the stand-in as the GitHub fallback), /downloads/host-agent/<package> and the exchange
# POST /api/v1/enroll. systemctl, rpm (where the image has rpm), otelcol-contrib, useradd and tar
# (Amazon Linux) are test doubles. FULL=1 adds the usage, prerequisite, error, validation, policy
# and fallback cases; every image runs a new installation, an upgrade and the leak check. HA is a
# read-only copy of deploy/host-agent, T this test directory.
# The answers with $(...) and backquotes are literal test data, and $CA_OPT and $PLAIN_OPT are
# option words that split on purpose (empty or "--ca-file FILE").
# shellcheck disable=SC2016,SC2086
set -u
# shellcheck source=deploy/compose/test/container/lib.sh
. "$T/container/lib.sh"
set -f

ENROLL=$HA/enroll.sh
CODE=argos_e_ABCDEFGHIJKLMNOPQRSTUVWXYZ234567 # gitleaks:allow (test constant, not a real code)
TOKEN=argos_h_TESTtokenTESTtokenTESTtokenTESTtokenTESTtok # gitleaks:allow (test constant, not a real token)
APP_TOKEN=argos_TESTtokenTESTtokenTESTtokenTESTtokenTESTtok # gitleaks:allow (test constant, not a real token)
W=/tmp/fake-argos
C=/etc/argos-host-agent
U=/etc/systemd/system
ALL=/tmp/all-output
FULL=${FULL:-0}
TLS=${TLS:-0}
PY=${PY:-}
: >"$ALL"
rm -rf "$W"
mkdir -p "$W/files/downloads/host-agent" "$W/files/install"

# run <code> <description> <command...>: expect_exit; the output is kept for the leak check.
run() {
  expect_exit "$@"
  cat "$LAST" >>"$ALL"
}
# same <a> <b>: the files are equal (cmp is missing from minimal images).
same() { [ "$(cksum <"$1")" = "$(cksum <"$2")" ]; }
sha() { sha256sum "$1" | awk '{print $1}'; }

# --- test doubles ----------------------------------------------------------------------------------

REAL_RPM=
if command -v rpm >/dev/null 2>&1; then REAL_RPM=1; fi
mkdir -p /tmp/fake-bin /tmp/pkg/tar
cat >/tmp/fake-bin/systemctl <<'EOF'
#!/bin/sh
echo "systemctl $*" >>/tmp/systemctl.log
case "$1" in
  --version) echo "systemd ${FAKE_SYSTEMD_VERSION:-252} (test)" ;;
  show) echo "MainPID=0" ;;
esac
exit 0
EOF
if ! command -v useradd >/dev/null 2>&1; then
  cat >/tmp/fake-bin/useradd <<'EOF'
#!/bin/sh
for a; do name=$a; done
echo "$name:x:990:990::/:/sbin/nologin" >>/etc/passwd
echo "$name:x:990:" >>/etc/group
EOF
fi
cat >/tmp/fake-otelcol <<'EOF'
#!/bin/sh
case "$1" in
  --version) echo "otelcol-contrib version 0.166.0" ;;
  *) exit 0 ;;
esac
EOF
if [ -n "$REAL_RPM" ]; then
  # An image with rpm: the package is the rpm (install.sh and enroll.sh choose it where rpm is).
  cat >/tmp/fake-bin/rpm <<'EOF'
#!/bin/sh
echo "rpm $*" >>/tmp/rpm.log
case "$1" in
  -U) install -m 0755 /tmp/fake-otelcol /usr/bin/otelcol-contrib ;;
  -e) rm -f /usr/bin/otelcol-contrib ;;
esac
exit 0
EOF
fi
if ! command -v tar >/dev/null 2>&1; then
  # Amazon Linux container images have no tar and gzip (EC2 hosts have both).
  printf '#!/bin/sh\nexec %s %s "$@"\n' "$PY" "$T/container/fake-tar.py" >/tmp/fake-bin/tar
  printf '#!/bin/sh\necho "fake gzip: not used" >&2\nexit 2\n' >/tmp/fake-bin/gzip
fi
CURL=real
if [ -z "$PY" ]; then
  cp "$T/container/fake-argos-curl.sh" /tmp/fake-bin/curl
  CURL=fake
fi
set +f
chmod 0755 /tmp/fake-bin/* /tmp/fake-otelcol
set -f
mkdir -p "$U"
PATH=/tmp/fake-bin:$PATH
export PATH
export FAKE_ARGOS="$W"

case $(uname -m) in
  x86_64 | amd64) ARCH=amd64 ;;
  *) ARCH=arm64 ;;
esac
if command -v rpm >/dev/null 2>&1; then FORMAT=rpm; else FORMAT=tar.gz; fi
PKG_NAME=otelcol-contrib_0.166.0_linux_$ARCH.$FORMAT
if [ "$FORMAT" = rpm ]; then
  printf 'not really an rpm\n' >"/tmp/pkg/$PKG_NAME"
else
  cp /tmp/fake-otelcol /tmp/pkg/tar/otelcol-contrib
  tar -czf "/tmp/pkg/$PKG_NAME" -C /tmp/pkg/tar otelcol-contrib
fi
PKG_SHA=$(sha "/tmp/pkg/$PKG_NAME")

# --- the stand-in of the Argos server ----------------------------------------------------------------

PLAIN_OPT=
CA_OPT=
CURL_CA=
DEFAULT_TLS=true
if [ "$CURL" = fake ]; then
  URL=https://argos.test
elif [ "$TLS" = 1 ]; then
  URL=https://localhost:18443
  mkdir -p /tmp/tls
  (
    cd /tmp/tls || exit 1
    openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj '/CN=Argos test CA' -keyout ca.key -out ca.pem 2>/dev/null
    openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj '/CN=Other CA' -keyout other.key -out other.pem 2>/dev/null
    openssl req -newkey rsa:2048 -nodes -subj '/CN=localhost' -keyout server.key -out server.csr 2>/dev/null
    printf 'subjectAltName=DNS:localhost,IP:127.0.0.1\n' >ext
    openssl x509 -req -in server.csr -CA ca.pem -CAkey ca.key -CAcreateserial -days 2 -extfile ext -out server.pem 2>/dev/null
  )
  chmod 0644 /tmp/tls/ca.pem /tmp/tls/other.pem
  CA_OPT="--ca-file /tmp/tls/ca.pem"
  CURL_CA="--cacert /tmp/tls/ca.pem"
  "$PY" "$T/container/fake-argos-server.py" "$W" 18443 /tmp/tls/server.pem /tmp/tls/server.key >/tmp/fake-argos.log 2>&1 &
else
  URL=http://127.0.0.1:18080
  PLAIN_OPT=--plaintext
  DEFAULT_TLS=false
  "$PY" "$T/container/fake-argos-server.py" "$W" 18080 >/tmp/fake-argos.log 2>&1 &
fi
if [ "$CURL" = real ]; then
  i=0
  while ! { [ -f "$W/ready-18443" ] || [ -f "$W/ready-18080" ]; } && [ "$i" -lt 100 ]; do
    sleep 0.2
    i=$((i + 1))
  done
fi

# The script tarball as the server builds it, with install.sh pinned to the test packages and the
# GitHub releases address pointed at the stand-in (the --download fallback).
mkdir -p /tmp/bundle/argos-host-agent
cp "$HA/lib.sh" "$HA/config.yaml.tmpl" "$HA/argos-host-agent-sync" "$HA/README.md" /tmp/bundle/argos-host-agent/
sed -e "s/^SHA256_AMD64_RPM=.*/SHA256_AMD64_RPM=$PKG_SHA/" -e "s/^SHA256_ARM64_RPM=.*/SHA256_ARM64_RPM=$PKG_SHA/" \
  -e "s/^SHA256_AMD64_TAR=.*/SHA256_AMD64_TAR=$PKG_SHA/" -e "s/^SHA256_ARM64_TAR=.*/SHA256_ARM64_TAR=$PKG_SHA/" \
  -e "s|^RELEASES=.*|RELEASES=$URL/fake-github|" "$HA/install.sh" >/tmp/bundle/argos-host-agent/install.sh
chmod 0755 /tmp/bundle/argos-host-agent/install.sh /tmp/bundle/argos-host-agent/lib.sh /tmp/bundle/argos-host-agent/argos-host-agent-sync
TARBALL=$W/files/downloads/argos-host-agent.tar.gz
tar -czf "$TARBALL" -C /tmp/bundle argos-host-agent
TARBALL_SHA=$(sha "$TARBALL")
cp "$TARBALL" /tmp/good-tarball
cp "$ENROLL" "$W/files/install/host.sh"
cp "/tmp/pkg/$PKG_NAME" "$W/files/downloads/host-agent/$PKG_NAME"
mkdir -p "$W/files/fake-github/v0.166.0"
cp "/tmp/pkg/$PKG_NAME" "$W/files/fake-github/v0.166.0/$PKG_NAME"

# answer [key=value...]: the exchange answers 200 with a host token; keys override the defaults.
answer() {
  a_kind=host a_token=$TOKEN a_addr=collector.example:9100 a_tls=$DEFAULT_TLS a_sn='' a_bound=false
  a_tsha=$TARBALL_SHA a_ver=0.166.0 a_pfile=$PKG_NAME a_psha=$PKG_SHA a_on=true a_extra=
  for kv in "$@"; do
    v=${kv#*=}
    case ${kv%%=*} in
      kind) a_kind=$v ;;
      token) a_token=$v ;;
      addr) a_addr=$v ;;
      tls) a_tls=$v ;;
      sn) a_sn=$v ;;
      bound) a_bound=$v ;;
      tsha) a_tsha=$v ;;
      ver) a_ver=$v ;;
      pfile) a_pfile=$v ;;
      psha) a_psha=$v ;;
      on) a_on=$v ;;
      extra) a_extra=$v ;;
    esac
  done
  printf '{"data":{"kind":"%s","token":"%s","collector_address":"%s","collector_tls":%s,"collector_server_name":"%s","bound_to_other_token":%s,"host_agent_tarball_sha256":"%s","otelcol_version":"%s","package_file":"%s","package_sha256":"%s","package_on_server":%s%s}}\n' \
    "$a_kind" "$a_token" "$a_addr" "$a_tls" "$a_sn" "$a_bound" "$a_tsha" "$a_ver" "$a_pfile" "$a_psha" "$a_on" "$a_extra" >"$W/enroll.json"
  echo 200 >"$W/enroll.status"
}
# refuse <status> <code> [<reason>]: the exchange answers an error.
refuse() {
  # The shape of the server's ErrorBody: details [{field, reason}] (EnrollmentService.refuse:
  # field code for a refused code, field kind for a kind mismatch) and a request id.
  if [ -n "${3:-}" ]; then
    printf '{"error":{"code":"%s","message":"The enrollment code is not valid","details":[{"field":"%s","reason":"%s"}],"request_id":"01JTESTREQUEST"}}\n' \
      "$2" "${4:-code}" "$3" >"$W/enroll.json"
  else
    printf '{"error":{"code":"%s","message":"refused","request_id":"01JTESTREQUEST"}}\n' "$2" >"$W/enroll.json"
  fi
  echo "$1" >"$W/enroll.status"
}
# reset_host: no installation, empty request records, the default answer and files.
reset_host() {
  rm -rf "$C" /opt/argos-host-agent /var/lib/argos-host-agent /usr/bin/otelcol-contrib "$W/busy" "$W/etag"
  set +f
  rm -f "$U"/argos-host-agent* /tmp/systemctl.log /tmp/rpm.log "$W/requests.log" "$W/enroll-requests.log" \
    "$W/curl.log" "$W/noetag" "$W/down" /tmp/pwned
  set -f
  cp /tmp/good-tarball "$TARBALL"
  cp "/tmp/pkg/$PKG_NAME" "$W/files/downloads/host-agent/$PKG_NAME"
  answer
}
enroll() { # enroll <options...>: enroll.sh with --url and the TLS options of this image
  # shellcheck disable=SC2086 # option words
  sh "$ENROLL" --url "$URL" $PLAIN_OPT $CA_OPT "$@"
}
piped() { # piped <options...>: the command of the UI, curl ... | sh -s -- ...
  sh -c "curl -fsSL $CURL_CA $URL/install/host.sh | sh -s -- --url $URL $PLAIN_OPT $CA_OPT $*"
}
posts() { grep -c '^POST /api/v1/enroll' "$W/requests.log" 2>/dev/null || true; }
nothing_installed() {
  [ ! -e "$C" ] && [ ! -e /opt/argos-host-agent ] && [ ! -e /usr/bin/otelcol-contrib ] && [ ! -s /tmp/systemctl.log ]
}
no_workdir() { sh -c 'set -- /tmp/argos-enroll.*; [ ! -e "$1" ]'; }
mkdir -p /var/log/app

HOST=$(uname -n | tr '[:upper:]' '[:lower:]')
# The os value the server takes (EnrollmentService: 1 to 32 of a-z 0-9 . _ -): ID and VERSION_ID.
OS_KEY=$( (. /etc/os-release && printf '%s%s' "$ID" "$VERSION_ID") | tr '[:upper:]' '[:lower:]')
# body_fits <log>: every exchange body has the shape the Argos server accepts (EnrollmentService:
# kind, host_name, os, arch and package of a host code), else the server answers 400 invalid_request.
body_fits() {
  grep -c . "$1" >/dev/null || return 1
  ! grep -vE '^\{"code":"argos_e_[A-Z2-7]{32}","kind":"host","host_name":"[a-z0-9][a-z0-9._-]{0,252}","os":"([a-z0-9][a-z0-9._-]{0,31})?","arch":"(amd64|arm64)","package":"(rpm|tar\.gz)"\}$' "$1"
}

# --- T-SV-932: a new installation with the command of the UI -------------------------------------------

reset_host
run 0 "T-SV-932 new installation: curl $URL/install/host.sh | sh -s -- --url --code" piped --code "$CODE"
cp "$LAST" /tmp/first-install.out
output_has "Exchanging the enrollment code (argos_e_****)" "T-SV-932 the code shows masked"
output_has "Enrolled: $HOST sends to collector.example:9100" "T-SV-932 the result names the host and the collector"
output_has "Open $URL/hosts" "T-SV-932 the result points to the hosts list"
check "T-SV-932 the scripts were downloaded before the code was sent" sh -c \
  "t=\$(grep -n 'GET /downloads/argos-host-agent.tar.gz' $W/requests.log | head -n 1 | cut -d: -f1); p=\$(grep -n '^POST /api/v1/enroll' $W/requests.log | cut -d: -f1); [ -n \"\$t\" ] && [ -n \"\$p\" ] && [ \"\$t\" -lt \"\$p\" ]"
check "T-SV-932 one exchange, with kind host, the host name, the architecture and the package type" sh -c \
  "[ \$(grep -c . $W/enroll-requests.log) = 1 ] && grep -qF '\"kind\":\"host\"' $W/enroll-requests.log && grep -qF '\"host_name\":\"$HOST\"' $W/enroll-requests.log && grep -qF '\"arch\":\"$ARCH\"' $W/enroll-requests.log && grep -qF '\"package\":\"$FORMAT\"' $W/enroll-requests.log && grep -qF '\"code\":\"$CODE\"' $W/enroll-requests.log"
check "T-SV-932 the exchange names the operating system as the server takes it ($OS_KEY)" grep -qF "\"os\":\"$OS_KEY\"" "$W/enroll-requests.log"
check "T-SV-932 the exchange body has the shape the server accepts" body_fits "$W/enroll-requests.log"
check "T-SV-932 the package came from the Argos server" grep -q "^GET /downloads/host-agent/$PKG_NAME " "$W/requests.log"
check "T-SV-932 every request names argos-enroll as its agent" sh -c "! grep -v 'ua=argos-enroll/1' $W/requests.log | grep -v '/install/host.sh' | grep -v '/fake-github/' | grep -q ."
check "T-SV-932 the token is the host token, 0600 root" sh -c \
  "grep -qx 'ARGOS_HOST_TOKEN=$TOKEN' $C/token && [ \"\$(ls -ln $C/token | cut -c1-10)\" = '-rw-------' ] && [ \"\$(ls -ln $C/token | awk '{print \$3}')\" = 0 ]"
check "T-SV-932 remote-settings mode with the collector and the Argos address" sh -c \
  "grep -qx 'mode remote' $C/install.conf && grep -qx 'server collector.example:9100' $C/install.conf && grep -qx 'api_url $URL' $C/install.conf"
check "T-SV-932 the settings timer is installed and started" sh -c \
  "[ -f $U/argos-host-agent-sync.timer ] && grep -q 'systemctl restart argos-host-agent-sync.timer' /tmp/systemctl.log"
check "T-SV-932 the temporary directory is removed" no_workdir
if [ "$TLS" = 1 ]; then
  check "T-SV-938 the installation keeps the private CA for the collector and the settings" sh -c \
    "grep -qx 'ca_file $C/ca.pem' $C/install.conf && [ \"\$(cksum <$C/ca.pem)\" = \"\$(cksum </tmp/tls/ca.pem)\" ]"
fi
if [ "$DEFAULT_TLS" = false ]; then
  check "T-SV-939 a collector without TLS is named" grep -qF "WARN: the Argos server's collector runs without TLS" /tmp/first-install.out
  check "T-SV-939 a collector without TLS: install.sh --plaintext" grep -qx 'plaintext 1' "$C/install.conf"
else
  check "T-SV-932 a collector with TLS: no plaintext" sh -c "! grep -q '^plaintext' $C/install.conf"
fi
if [ "$CURL" = fake ]; then
  check "T-SV-938 every request of enroll.sh is https only (--proto =https --tlsv1.2), no redirects" sh -c \
    "grep 'argos-enroll/1' $W/curl.log >/tmp/enroll-curl && [ -s /tmp/enroll-curl ] && ! grep -v -- '--proto =https --tlsv1.2' /tmp/enroll-curl | grep -q . && ! grep -q -- ' -L' /tmp/enroll-curl"
  check "T-SV-949 the code is not on a curl command line (the exchange body is a file)" sh -c "! grep -qF '$CODE' $W/curl.log"
fi

# --- T-SV-937: the same command on an installed host upgrades it ------------------------------------------

cp "$C/token" /tmp/token-before
cp "$C/policy" /tmp/policy-before
: >/tmp/systemctl.log
run 0 "T-SV-937 the same command on an installed host upgrades it" piped --code "$CODE"
output_has "upgrading it (the enrollment code is not used)" "T-SV-937 the upgrade says the code is not used"
output_has "Upgraded: the token, the policy and the settings of this host are unchanged" "T-SV-937 the upgrade result"
check "T-SV-937 the upgrade sends no exchange" sh -c "[ \$(grep -c '^POST /api/v1/enroll' $W/requests.log) = 1 ]"
check "T-SV-937 the token and the policy are kept" sh -c "same() { [ \"\$(cksum <\$1)\" = \"\$(cksum <\$2)\" ]; }; same /tmp/token-before $C/token && same /tmp/policy-before $C/policy"
check "T-SV-937 install.sh --upgrade restarted the agent" grep -q 'systemctl restart argos-host-agent.service' /tmp/systemctl.log
run 0 "T-SV-937 an upgrade needs no code" enroll
check "T-SV-937 the temporary directory is removed after the upgrade" no_workdir

if [ "$FULL" = 1 ]; then
  # Upgrade refusals and the stated SHA-256 (the ETag of the download).
  cp "$C/install.conf" /tmp/conf-before
  run 2 "T-SV-937 an upgrade refuses a policy option (it keeps the policy)" enroll --deny-remote logs
  mkdir -p "$W/etag"
  echo '"sha256-0000000000000000000000000000000000000000000000000000000000000000"' >"$W/etag/argos-host-agent.tar.gz"
  : >/tmp/systemctl.log
  run 1 "T-SV-934 an upgrade stops when the scripts are not the file the server states (ETag)" enroll
  output_has "is not the file the Argos server states" "T-SV-934 the upgrade names the SHA-256"
  check "T-SV-934 nothing changed on the upgrade refusal" sh -c "[ ! -s /tmp/systemctl.log ] && [ \"\$(cksum </tmp/conf-before)\" = \"\$(cksum <$C/install.conf)\" ]"
  rm -rf "$W/etag"
  printf 'another package\n' >"$W/files/downloads/host-agent/$PKG_NAME"
  run 1 "T-SV-934 an upgrade stops when the server's package is not the pinned one" enroll
  check "T-SV-934 nothing changed when the package differs" sh -c "[ ! -s /tmp/systemctl.log ]"
  cp "/tmp/pkg/$PKG_NAME" "$W/files/downloads/host-agent/$PKG_NAME"
  touch "$W/noetag"
  run 0 "T-SV-937 a server without an ETag: the upgrade checks the pinned package only" enroll
  rm -f "$W/noetag"
  if [ "$CURL" = fake ]; then
    rm -f "$W/files/downloads/host-agent/$PKG_NAME"
    run 0 "T-SV-933 an upgrade without the package on the server: install.sh --download" enroll
    output_has "install.sh downloads it from GitHub" "T-SV-933 the upgrade fallback is named"
    check "T-SV-933 the upgrade downloaded the pinned package from the releases address" grep -q "GET /fake-github/v0.166.0/$PKG_NAME" "$W/requests.log"
  fi
fi

# --- T-SV-930: usage errors change nothing and send nothing ---------------------------------------------------

if [ "$FULL" = 1 ]; then
  reset_host
  run 0 "T-SV-930 --help" sh "$ENROLL" --help
  output_has "Usage: curl -fsSL https://<argos>/install/host.sh" "T-SV-930 the help shows the command"
  run 2 "T-SV-930 --url is required" sh "$ENROLL" --code "$CODE"
  run 2 "T-SV-930 an http:// address without --plaintext" sh "$ENROLL" --url http://argos.test --code "$CODE"
  output_has "unencrypted" "T-SV-930 the refusal says why"
  run 2 "T-SV-930 an address with a query" sh "$ENROLL" --url 'https://argos.test/?a=b' --code "$CODE"
  run 2 "T-SV-930 an address with user information" sh "$ENROLL" --url 'https://u:p@argos.test' --code "$CODE"
  run 2 "T-SV-930 a malformed code" enroll --code argos_e_short1234
  output_lacks "argos_e_short1234" "T-SV-930 the malformed code is not printed"
  printf '%s\n' "$CODE" >/tmp/code-file
  run 2 "T-SV-930 --code and --code-file together" enroll --code "$CODE" --code-file /tmp/code-file
  run 2 "T-SV-930 no code" enroll
  output_has "--code <enrollment code> is required" "T-SV-930 the missing code is named"
  run 2 "T-SV-930 a collection option is refused" enroll --code "$CODE" --log /var/log/app/a.log
  output_has "collection option" "T-SV-930 the refusal names the collection profile"
  run 2 "T-SV-930 --journald is a collection option" enroll --code "$CODE" --journald
  run 2 "T-SV-930 --server is not an option" enroll --code "$CODE" --server a.example:9100
  run 2 "T-SV-930 --token-file is not an option" enroll --code "$CODE" --token-file /tmp/code-file
  run 2 "T-SV-930 --upgrade is not an option" enroll --upgrade
  run 2 "T-SV-930 an unknown option" enroll --code "$CODE" --frobnicate
  run 2 "T-SV-941 --deny-remote with an unknown feature" enroll --code "$CODE" --deny-remote everything
  run 2 "T-SV-941 --telemetry-port 4317" enroll --code "$CODE" --telemetry-port 4317
  run 2 "T-SV-941 --allow-log-root /" enroll --code "$CODE" --allow-log-root /
  run 2 "T-SV-941 --ec2 maybe" enroll --code "$CODE" --ec2 maybe
  run 2 "T-SV-930 a CA file that is not PEM" enroll --code "$CODE" --ca-file /tmp/code-file
  check "T-SV-930 usage errors send nothing and install nothing" sh -c "[ ! -s $W/requests.log ] && [ ! -e $C ] && [ ! -s /tmp/systemctl.log ]"

  # --- T-SV-931: prerequisites before anything is sent ------------------------------------------------------

  # reduced_path <dir> <command>: a PATH with every command of this image but <command>.
  reduced_path() {
    rm -rf "$1"
    mkdir -p "$1"
    set +f
    for f in /tmp/fake-bin/* /usr/local/sbin/* /usr/local/bin/* /usr/sbin/* /usr/bin/* /sbin/* /bin/*; do
      n=${f##*/}
      [ "$n" != "$2" ] || continue
      [ -e "$1/$n" ] || ln -s "$f" "$1/$n" 2>/dev/null
    done
    set -f
  }
  reduced_path /tmp/no-curl curl
  run 1 "T-SV-931 without curl" env PATH=/tmp/no-curl sh "$ENROLL" --url "$URL" $PLAIN_OPT $CA_OPT --code "$CODE"
  output_has "missing on this host: curl" "T-SV-931 the missing curl is named"
  reduced_path /tmp/no-systemctl systemctl
  run 1 "T-SV-931 without systemctl (not a systemd host)" env PATH=/tmp/no-systemctl sh "$ENROLL" --url "$URL" $PLAIN_OPT $CA_OPT --code "$CODE"
  output_has "systemctl" "T-SV-931 the missing systemctl is named"
  reduced_path /tmp/no-tar tar
  run 1 "T-SV-931 without tar" env PATH=/tmp/no-tar sh "$ENROLL" --url "$URL" $PLAIN_OPT $CA_OPT --code "$CODE"
  if command -v runuser >/dev/null 2>&1; then
    run 1 "T-SV-931 not root" runuser -u nobody -- sh "$ENROLL" --url "$URL" $PLAIN_OPT $CA_OPT --code "$CODE"
    output_has "run it as root" "T-SV-931 the refusal shows the sudo command"
    output_lacks "$CODE" "T-SV-931 the sudo hint does not repeat the code"
  fi
  check "T-SV-931 a missing prerequisite sends nothing and installs nothing" sh -c "[ ! -s $W/requests.log ] && [ ! -e $C ]"

  # --- T-SV-935: the exchange is refused ----------------------------------------------------------------------

  for c in "unknown:does not know this enrollment code" "expired:has expired" "exhausted:has been used as often as it allows" "revoked:was revoked"; do
    reset_host
    refuse 401 enroll_code_invalid "${c%%:*}"
    run 1 "T-SV-935 code ${c%%:*}: exit 1" enroll --code "$CODE"
    output_has "${c#*:}" "T-SV-935 code ${c%%:*}: the message says so"
    check "T-SV-935 code ${c%%:*}: nothing installed" nothing_installed
  done
  reset_host
  refuse 400 enroll_kind_mismatch mismatch kind
  run 1 "T-SV-935 a Java code on the host installer" enroll --code "$CODE"
  output_has "$URL/install/java.sh" "T-SV-935 the kind mismatch points to the Java installer"
  refuse 429 rate_limited
  run 1 "T-SV-935 too many failures from this address" enroll --code "$CODE"
  output_has "wait 10 minutes" "T-SV-935 the rate limit says how long"
  refuse 409 secret_unavailable
  run 1 "T-SV-935 the server's master key is unavailable" enroll --code "$CODE"
  output_has "master key" "T-SV-935 409 is explained"
  refuse 500 internal
  run 1 "T-SV-935 any other status" enroll --code "$CODE"
  output_has "answered HTTP 500" "T-SV-935 the status is shown"
  check "T-SV-935 nothing installed after a refused exchange" nothing_installed
  answer
  if [ "$CURL" = fake ]; then
    touch "$W/down"
    run 1 "T-SV-935 the Argos server does not answer" enroll --code "$CODE"
    rm -f "$W/down"
  else
    run 1 "T-SV-935 the Argos server does not answer" sh "$ENROLL" --url "${URL%:*}:18999" $PLAIN_OPT $CA_OPT --code "$CODE"
  fi
  output_has "did not answer" "T-SV-935 no answer is named"
  check "T-SV-935 nothing installed without an answer" nothing_installed
  check "T-SV-935 the temporary directory is removed after a failure" no_workdir

  # --- T-SV-934: the tarball and the package must have the stated SHA-256 ------------------------------------

  reset_host
  answer tsha=1111111111111111111111111111111111111111111111111111111111111111
  run 1 "T-SV-934 scripts that are not the file the exchange states" enroll --code "$CODE"
  output_has "is not the file the Argos server states" "T-SV-934 the scripts' SHA-256 is named"
  check "T-SV-934 nothing installed, no package downloaded" sh -c "[ ! -e $C ] && [ ! -s /tmp/systemctl.log ] && ! grep -q /downloads/host-agent/ $W/requests.log"
  reset_host
  printf 'another package\n' >"$W/files/downloads/host-agent/$PKG_NAME"
  run 1 "T-SV-934 a package from the server that is not the pinned one" enroll --code "$CODE"
  output_has "is not otelcol-contrib for linux/$ARCH" "T-SV-934 the package's SHA-256 is named"
  check "T-SV-934 nothing installed after the package refusal" nothing_installed

  # --- T-SV-936: the answer is data, checked before use ---------------------------------------------------------

  for c in 'a token with a command substitution|token=argos_h_$(touch /tmp/pwned)' 'a short token|token=argos_h_short' \
    "an application token|token=$APP_TOKEN" \
    'an address with a command|addr=a.example:9100;touch /tmp/pwned' 'an address with backquotes|addr=`touch /tmp/pwned`:9100' \
    'kind java|kind=java' 'collector_tls yes|tls=yes' 'a server name with a space|sn=a b' \
    'a package for another machine|pfile=otelcol-contrib_0.166.0_linux_s390x.rpm' 'a package SHA-256 with a command|psha=$(touch /tmp/pwned)' \
    'package_on_server 1|on=1' 'bound_to_other_token maybe|bound=maybe'; do
    reset_host
    answer "${c#*|}"
    run 1 "T-SV-936 an invalid answer is refused: ${c%%|*}" enroll --code "$CODE"
    check "T-SV-936 nothing installed or run: ${c%%|*}" sh -c "[ ! -e $C ] && [ ! -e /tmp/pwned ] && [ ! -s /tmp/systemctl.log ]"
  done
  reset_host
  answer "extra=,\"token\":\"argos_h_OTHERtokenOTHERtokenOTHERtokenOTHERtokenO\"" # gitleaks:allow (test constant)
  run 1 "T-SV-936 a field given twice is refused" enroll --code "$CODE"
  output_has "no valid token" "T-SV-936 the duplicate field is named"
  reset_host
  answer ver=0.167.0 pfile=otelcol-contrib_0.167.0_linux_$ARCH.$FORMAT
  run 1 "T-SV-936 a collector version the scripts do not pin" enroll --code "$CODE"
  output_has "the scripts install otelcol-contrib 0.166.0" "T-SV-936 the version mismatch is named"
  reset_host
  printf '<html><body>login</body></html>\n' >"$W/enroll.json"
  run 1 "T-SV-936 an answer that is not JSON" enroll --code "$CODE"
  check "T-SV-936 nothing installed after an invalid answer" nothing_installed
  # A tarball with a file outside argos-host-agent/.
  reset_host
  mkdir -p /tmp/evil/argos-host-agent
  set +f
  cp /tmp/bundle/argos-host-agent/* /tmp/evil/argos-host-agent/
  set -f
  printf '#!/bin/sh\ntouch /tmp/pwned\n' >/tmp/evil/evil.sh
  tar -czf "$TARBALL" -C /tmp/evil argos-host-agent evil.sh
  answer "tsha=$(sha "$TARBALL")"
  run 1 "T-SV-936 a tarball with an entry outside argos-host-agent/" enroll --code "$CODE"
  output_has "unexpected entry" "T-SV-936 the entry is refused"
  check "T-SV-936 nothing installed or run from the tarball" sh -c "[ ! -e $C ] && [ ! -e /tmp/pwned ] && [ ! -e /evil.sh ]"

  # --- T-SV-939, T-SV-940, T-SV-941: TLS choices, a bound host name, the local policy ----------------------------

  reset_host
  answer sn=collector.internal
  run 0 "T-SV-939 the collector's certificate name" enroll --code "$CODE"
  check "T-SV-939 install.sh --server-name" grep -qx 'server_name collector.internal' "$C/install.conf"
  reset_host
  answer bound=true
  run 0 "T-SV-940 a host name bound to another token installs" enroll --code "$CODE"
  output_has "Bind again" "T-SV-940 the warning says how to bind the new token"
  reset_host
  run 0 "T-SV-941 the local policy options are passed to install.sh" enroll --code "$CODE" \
    --allow-log-root /var/log/app --allow-log-pattern '*.trace' --deny-remote process --telemetry-port 18888 --ec2 off
  check "T-SV-941 the policy file has them" sh -c \
    "grep -qxF 'log_root /var/log/app' $C/policy && grep -qxF 'log_pattern *.trace' $C/policy && grep -qxF 'process off' $C/policy && grep -qxF 'telemetry_port 18888' $C/policy"
  check "T-SV-941 --ec2 off" sh -c "! grep -q '^ec2' $C/install.conf"
  reset_host
  printf '%s\n' "$CODE" >/tmp/code-file
  chmod 0600 /tmp/code-file
  run 0 "T-SV-930 the code from --code-file" enroll --code-file /tmp/code-file
  reset_host
  run 0 "T-SV-930 the code from ARGOS_ENROLL_CODE" env ARGOS_ENROLL_CODE="$CODE" sh "$ENROLL" --url "$URL" $PLAIN_OPT $CA_OPT
  check "T-SV-930 the code of the environment is sent" grep -qF "\"code\":\"$CODE\"" "$W/enroll-requests.log"

  if [ "$CURL" = fake ]; then
    # --- T-SV-933: the package from GitHub when the server has none -----------------------------------------------
    reset_host
    answer on=false
    run 0 "T-SV-933 package_on_server false: install.sh --download" enroll --code "$CODE"
    output_has "The Argos server has no collector package" "T-SV-933 the fallback is named"
    check "T-SV-933 no package request to the server, the pinned package from the releases address" sh -c \
      "! grep -q /downloads/host-agent/ $W/requests.log && grep -q 'GET /fake-github/v0.166.0/$PKG_NAME' $W/requests.log"
    reset_host
    rm -f "$W/files/downloads/host-agent/$PKG_NAME"
    run 0 "T-SV-933 the server answers 404 for the package: install.sh --download" enroll --code "$CODE"
    output_has "does not have $PKG_NAME" "T-SV-933 the missing package is named"
    reset_host
    mkdir -p "$W/busy"
    echo 1 >"$W/busy/$PKG_NAME"
    run 0 "T-SV-933 a busy server (429) is asked again" enroll --code "$CODE"
    output_has "busy (429)" "T-SV-933 the wait is shown"
    check "T-SV-933 the package was asked for twice" sh -c "[ \$(grep -c 'GET /downloads/host-agent/$PKG_NAME' $W/requests.log) = 2 ]"
  fi

  if [ "$TLS" = 1 ]; then
    # --- T-SV-938: a private CA ---------------------------------------------------------------------------------------
    reset_host
    run 1 "T-SV-938 without --ca-file the private certificate is not trusted" sh "$ENROLL" --url "$URL" --code "$CODE"
    output_has "give --ca-file" "T-SV-938 the refusal names --ca-file"
    check "T-SV-938 no request reached the server" sh -c "[ ! -s $W/requests.log ]"
    run 1 "T-SV-938 another CA" sh "$ENROLL" --url "$URL" --ca-file /tmp/tls/other.pem --code "$CODE"
    output_has "trusted neither by --ca-file nor by the system" "T-SV-938 both trust sources are named"
    check "T-SV-938 nothing installed without trust" nothing_installed
    reset_host
    answer tls=false
    run 1 "T-SV-939 a collector without TLS and --ca-file" enroll --code "$CODE"
    output_has "exclude each other" "T-SV-939 the conflict is named"
    cp /tmp/tls/ca.pem /etc/pki/ca-trust/source/anchors/argos-test-ca.pem
    update-ca-trust extract
    reset_host
    run 0 "T-SV-938 the system trust is used without --ca-file" sh "$ENROLL" --url "$URL" --code "$CODE"
    check "T-SV-938 the system trust: no CA file in the installation" sh -c "! grep -q '^ca_file' $C/install.conf"
    reset_host
    answer on=false
    run 0 "T-SV-933 package_on_server false: install.sh --download over HTTPS" sh "$ENROLL" --url "$URL" --code "$CODE"
    check "T-SV-933 the pinned package from the releases address" grep -q "GET /fake-github/v0.166.0/$PKG_NAME" "$W/requests.log"
  fi
fi

if [ "$DEFAULT_TLS" = false ]; then
  reset_host
  answer tls=true
  run 1 "T-SV-939 an http:// address with a TLS collector is refused" enroll --code "$CODE"
  check "T-SV-939 nothing installed" nothing_installed
fi

# --- T-SV-949: no code or token in any output -----------------------------------------------------------------------

check "T-SV-949 no output shows the enrollment code" sh -c "! grep -qF '$CODE' $ALL"
check "T-SV-949 no output shows the host token" sh -c "! grep -qF '$TOKEN' $ALL && ! grep -qF 'TESTtokenTESTtok' $ALL"
check "T-SV-949 the outputs show the masks" grep -qF 'argos_e_****' "$ALL"

finish

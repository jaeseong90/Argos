#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# req: C-346
# test-ids: T-SV-942, T-SV-943, T-SV-944, T-SV-949
#
# Cases of the one-command Java agent installation deploy/agent/enroll.sh (ADR-0011 C-346, docs/27
# section 3.3.14 item 6) as root in a pinned Linux container, against a stand-in of the Argos server
# (container/fake-argos-server.py with PY and TLS=1: HTTPS with a private CA; or, without Python,
# container/fake-argos-curl.sh as curl). The server serves /install/java.sh (enroll.sh itself, run
# as curl ... | sh -s --), a fake argos-agent.tar.gz (argos-agent/ with install.sh of deploy/agent,
# the version baked as by the build, and a fake jar) and the exchange POST /api/v1/enroll; java is
# the test double container/fake-bin/java. A new installation, the upgrade of an installed
# directory without the code, the refusals and the leak check. AGENT is a read-only copy of
# deploy/agent, T this test directory.
# The answers with $(...) and backquotes are literal test data, and $CA_OPT and $PLAIN_OPT are
# option words that split on purpose (empty or "--ca-file FILE").
# shellcheck disable=SC2016,SC2086
set -u
# shellcheck source=deploy/compose/test/container/lib.sh
. "$T/container/lib.sh"
set -f

ENROLL=$AGENT/enroll.sh
CODE=argos_e_ABCDEFGHIJKLMNOPQRSTUVWXYZ234567 # gitleaks:allow (test constant, not a real code)
TOKEN=argos_TESTtokenTESTtokenTESTtokenTESTtokenTESTtok # gitleaks:allow (test constant, not a real token)
HOST_TOKEN=argos_h_TESTtokenTESTtokenTESTtokenTESTtokenTESTtok # gitleaks:allow (test constant, not a real token)
W=/tmp/fake-argos
D=/opt/argos-agent
ALL=/tmp/all-output
TLS=${TLS:-0}
PY=${PY:-}
: >"$ALL"
rm -rf "$W"
mkdir -p "$W/files/downloads" "$W/files/install"

run() {
  expect_exit "$@"
  cat "$LAST" >>"$ALL"
}
sha() { sha256sum "$1" | awk '{print $1}'; }

mkdir -p /tmp/fake-bin
cp "$T/container/fake-bin/java" /tmp/fake-bin/java
CURL=real
if [ -z "$PY" ]; then
  cp "$T/container/fake-argos-curl.sh" /tmp/fake-bin/curl
  CURL=fake
fi
set +f
chmod 0755 /tmp/fake-bin/*
set -f
PATH=/tmp/fake-bin:$PATH
export PATH
export FAKE_ARGOS="$W"
FAKE_JAVA_LOG=/tmp/java.log
: >"$FAKE_JAVA_LOG"
chmod 0666 "$FAKE_JAVA_LOG"
export FAKE_JAVA_LOG

APP_USER=appuser
useradd -M -s /usr/sbin/nologin "$APP_USER" 2>/dev/null || true
APP_UID=$(id -u "$APP_USER")

# Application start files that enroll.sh must never change.
mkdir -p /opt/tomcat/bin /etc/systemd/system
printf 'CATALINA_OPTS="-Xmx512m"\n' >/opt/tomcat/bin/setenv.sh
printf '[Service]\nExecStart=/usr/bin/java -jar /opt/app/app.jar\n' >/etc/systemd/system/app.service
cat /opt/tomcat/bin/setenv.sh /etc/systemd/system/app.service | cksum >/tmp/start-files.sum

CA_OPT=
CURL_CA=
if [ "$CURL" = fake ]; then
  URL=https://argos.test
else
  URL=https://localhost:18443
  mkdir -p /tmp/tls
  (
    cd /tmp/tls || exit 1
    openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj '/CN=Argos test CA' -keyout ca.key -out ca.pem 2>/dev/null
    openssl req -newkey rsa:2048 -nodes -subj '/CN=localhost' -keyout server.key -out server.csr 2>/dev/null
    printf 'subjectAltName=DNS:localhost,IP:127.0.0.1\n' >ext
    openssl x509 -req -in server.csr -CA ca.pem -CAkey ca.key -CAcreateserial -days 2 -extfile ext -out server.pem 2>/dev/null
  )
  chmod 0644 /tmp/tls/ca.pem
  CA_OPT="--ca-file /tmp/tls/ca.pem"
  CURL_CA="--cacert /tmp/tls/ca.pem"
  "$PY" "$T/container/fake-argos-server.py" "$W" 18443 /tmp/tls/server.pem /tmp/tls/server.key >/tmp/fake-argos.log 2>&1 &
  i=0
  while [ ! -f "$W/ready-18443" ] && [ "$i" -lt 100 ]; do
    sleep 0.2
    i=$((i + 1))
  done
fi

# tarball <version>: /tmp/agent-<version>.tar.gz as the build makes it (argos-agent/ with install.sh,
# the version baked in, a fake jar of that version, README and the example configuration).
tarball() {
  t=/tmp/agent-src-$1/argos-agent
  rm -rf "$t"
  mkdir -p "$t"
  sed "s/@ARGOS_AGENT_VERSION@/$1/" "$AGENT/install.sh" >"$t/install.sh"
  cp "$AGENT/README" "$AGENT/argos-agent.yml.example" "$t/"
  printf 'version=%s\n' "$1" >"$t/argos-agent-$1.jar"
  chmod 0755 "$t/install.sh"
  tar -czf "/tmp/agent-$1.tar.gz" -C "/tmp/agent-src-$1" argos-agent
}
tarball 0.9.0
tarball 0.9.1
cp /tmp/agent-0.9.0.tar.gz "$W/files/downloads/argos-agent.tar.gz"
cp "$ENROLL" "$W/files/install/java.sh"

# answer [key=value...]: the exchange answers 200 with the application's agent token.
answer() {
  a_kind=java a_token=$TOKEN a_app=shop a_env=prod a_addr=collector.example:9100 a_tls=true a_sn=
  a_tsha=$(sha "$W/files/downloads/argos-agent.tar.gz") a_ver=0.9.0
  for kv in "$@"; do
    v=${kv#*=}
    case ${kv%%=*} in
      kind) a_kind=$v ;;
      token) a_token=$v ;;
      app) a_app=$v ;;
      env) a_env=$v ;;
      addr) a_addr=$v ;;
      tls) a_tls=$v ;;
      sn) a_sn=$v ;;
      tsha) a_tsha=$v ;;
      ver) a_ver=$v ;;
    esac
  done
  printf '{"data":{"kind":"%s","token":"%s","app":"%s","env":"%s","collector_address":"%s","collector_tls":%s,"collector_server_name":"%s","agent_tarball_sha256":"%s","agent_version":"%s"}}\n' \
    "$a_kind" "$a_token" "$a_app" "$a_env" "$a_addr" "$a_tls" "$a_sn" "$a_tsha" "$a_ver" >"$W/enroll.json"
  echo 200 >"$W/enroll.status"
}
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
reset_dir() {
  rm -rf "$D" "$W/etag"
  rm -f "$W/requests.log" "$W/enroll-requests.log" "$W/curl.log"
  cp /tmp/agent-0.9.0.tar.gz "$W/files/downloads/argos-agent.tar.gz"
  answer
}
enroll() {
  # shellcheck disable=SC2086 # option words
  sh "$ENROLL" --url "$URL" $CA_OPT "$@"
}
piped() {
  sh -c "curl -fsSL $CURL_CA $URL/install/java.sh | sh -s -- --url $URL $CA_OPT $*"
}
no_workdir() { sh -c 'set -- /tmp/argos-enroll.*; [ ! -e "$1" ]'; }

# --- T-SV-942: a new installation with the command of the UI -------------------------------------------

reset_dir
run 0 "T-SV-942 new installation: curl $URL/install/java.sh | sh -s -- --url --code --user" piped --code "$CODE" --user "$APP_USER"
cp "$LAST" /tmp/java-install.out
output_has "-javaagent:$D/argos-agent.jar=config=$D/argos-agent.yml" "T-SV-942 the -javaagent option is printed"
output_has 'where: Tomcat $CATALINA_BASE/bin/setenv.sh (CATALINA_OPTS), a systemd unit' "T-SV-942 where it goes: Tomcat setenv.sh, a systemd unit"
output_has "(Environment=JAVA_TOOL_OPTIONS=...), Jenkins or java -jar" "T-SV-942 where it goes: JAVA_TOOL_OPTIONS, Jenkins and launch arguments"
output_has 'Environment="JAVA_TOOL_OPTIONS=-javaagent:' "T-SV-942 the systemd example of install.sh"
output_has "enroll.sh changes no start file" "T-SV-942 the output says no start file was changed"
output_has "Installed: the agent of shop (prod) for $APP_USER, sending to collector.example:9100." "T-SV-942 the result names the application and the collector"
output_lacks "/tmp/argos-enroll." "T-SV-942 the output names no temporary path"
check "T-SV-942 the scripts were downloaded before the code was sent" sh -c \
  "t=\$(grep -n 'GET /downloads/argos-agent.tar.gz' $W/requests.log | head -n 1 | cut -d: -f1); p=\$(grep -n '^POST /api/v1/enroll' $W/requests.log | cut -d: -f1); [ -n \"\$t\" ] && [ -n \"\$p\" ] && [ \"\$t\" -lt \"\$p\" ]"
check "T-SV-942 one exchange with kind java and the host name, no package" sh -c \
  "[ \$(grep -c . $W/enroll-requests.log) = 1 ] && grep -qF '\"kind\":\"java\"' $W/enroll-requests.log && grep -qF '\"host_name\":\"app-01\"' $W/enroll-requests.log && ! grep -q '\"package\"' $W/enroll-requests.log"
# The shape the Argos server accepts (EnrollmentService: kind, host_name, os, arch optional for Java).
java_body_fits() {
  grep -c . "$1" >/dev/null || return 1
  ! grep -vE '^\{"code":"argos_e_[A-Z2-7]{32}","kind":"java","host_name":"[a-z0-9][a-z0-9._-]{0,252}","os":"([a-z0-9][a-z0-9._-]{0,31})?"(,"arch":"(amd64|arm64)")?\}$' "$1"
}
check "T-SV-942 the exchange body has the shape the server accepts" java_body_fits "$W/enroll-requests.log"
OS_KEY=$( (. /etc/os-release && printf '%s%s' "$ID" "$VERSION_ID") | tr '[:upper:]' '[:lower:]')
check "T-SV-942 the exchange names the operating system as the server takes it ($OS_KEY)" grep -qF "\"os\":\"$OS_KEY\"" "$W/enroll-requests.log"
check "T-SV-942 argos-agent.yml names the collector, the application and the environment" sh -c \
  "grep -qx '  address: \"collector.example:9100\"' $D/argos-agent.yml && grep -qx '  name: \"shop\"' $D/argos-agent.yml && grep -qx '  env: \"prod\"' $D/argos-agent.yml"
check "T-SV-942 the token is the application's token, 0600, owned by the user" sh -c \
  "[ \"\$(head -n 1 $D/token)\" = '$TOKEN' ] && [ \"\$(ls -ln $D/token | cut -c1-10)\" = '-rw-------' ] && [ \"\$(ls -ln $D/token | awk '{print \$3}')\" = $APP_UID ]"
check "T-SV-942 the jar of the server's version is active" sh -c "[ \"\$(readlink $D/argos-agent.jar)\" = versions/0.9.0/argos-agent.jar ]"
check "T-SV-942 the pre-flight check ran as the application's user" grep -q -- "--check --config $D/argos-agent.yml uid=$APP_UID" /tmp/java.log
check "T-SV-942 no application start file was changed" sh -c "[ \"\$(cat /opt/tomcat/bin/setenv.sh /etc/systemd/system/app.service | cksum)\" = \"\$(cat /tmp/start-files.sum)\" ]"
check "T-SV-942 the temporary directory is removed" no_workdir
if [ "$CURL" = real ]; then
  check "T-SV-942 the private CA is given to the agent" sh -c \
    "grep -qx '    ca-file: \"$D/argos-ca.crt\"' $D/argos-agent.yml && [ \"\$(cksum <$D/argos-ca.crt)\" = \"\$(cksum </tmp/tls/ca.pem)\" ]"
else
  check "T-SV-942 every request of enroll.sh is https only" sh -c \
    "grep 'argos-enroll/1' $W/curl.log >/tmp/enroll-curl && [ -s /tmp/enroll-curl ] && ! grep -v -- '--proto =https --tlsv1.2' /tmp/enroll-curl | grep -q ."
fi

# --- T-SV-943: the same command on an installed directory upgrades it ---------------------------------------

cp "$D/token" /tmp/token-before
cp "$D/argos-agent.yml" /tmp/yml-before
cp /tmp/agent-0.9.1.tar.gz "$W/files/downloads/argos-agent.tar.gz"
run 0 "T-SV-943 the same command on an installed directory upgrades it" piped --code "$CODE" --user "$APP_USER"
output_has "has an installed agent: upgrading it (the enrollment code is not used)" "T-SV-943 the code is not used"
output_has "-javaagent:$D/argos-agent.jar=config=$D/argos-agent.yml" "T-SV-943 the -javaagent option is printed again"
check "T-SV-943 the upgrade sends no exchange" sh -c "[ \$(grep -c '^POST /api/v1/enroll' $W/requests.log) = 1 ]"
check "T-SV-943 the new version is active, the old one kept" sh -c \
  "[ \"\$(readlink $D/argos-agent.jar)\" = versions/0.9.1/argos-agent.jar ] && [ -f $D/versions/0.9.0/argos-agent.jar ]"
check "T-SV-943 the token and argos-agent.yml are kept" sh -c \
  "[ \"\$(cksum </tmp/token-before)\" = \"\$(cksum <$D/token)\" ] && [ \"\$(cksum </tmp/yml-before)\" = \"\$(cksum <$D/argos-agent.yml)\" ]"
mkdir -p "$W/etag"
echo '"sha256-0000000000000000000000000000000000000000000000000000000000000000"' >"$W/etag/argos-agent.tar.gz"
cp /tmp/agent-0.9.0.tar.gz "$W/files/downloads/argos-agent.tar.gz"
run 1 "T-SV-943 an upgrade stops when the tarball is not the file the server states (ETag)" enroll
output_has "is not the file the Argos server states" "T-SV-943 the SHA-256 is named"
check "T-SV-943 nothing changed on the refusal" sh -c "[ \"\$(readlink $D/argos-agent.jar)\" = versions/0.9.1/argos-agent.jar ]"
rm -rf "$W/etag"
check "T-SV-942 no application start file was changed by the upgrade" sh -c "[ \"\$(cat /opt/tomcat/bin/setenv.sh /etc/systemd/system/app.service | cksum)\" = \"\$(cat /tmp/start-files.sum)\" ]"

# --- T-SV-944: refusals --------------------------------------------------------------------------------------------

reset_dir
run 2 "T-SV-944 a new installation needs --user" enroll --code "$CODE"
output_has "--user <user> is required" "T-SV-944 the missing user is named"
run 2 "T-SV-944 --user root" enroll --code "$CODE" --user root
run 2 "T-SV-944 a user that does not exist" enroll --code "$CODE" --user nosuchuser
run 2 "T-SV-944 --app is not an option (the code names the application)" enroll --code "$CODE" --user "$APP_USER" --app shop
run 2 "T-SV-944 --token is not an option" enroll --code "$CODE" --user "$APP_USER" --token x
run 2 "T-SV-944 an http:// address without --plaintext" sh "$ENROLL" --url http://argos.test --code "$CODE" --user "$APP_USER"
run 2 "T-SV-944 a malformed code" enroll --code argos_e_lower2345678901234567890123456 --user "$APP_USER"
run 2 "T-SV-944 not root" runuser -u "$APP_USER" -- sh "$ENROLL" --url "$URL" $CA_OPT --code "$CODE" --user "$APP_USER"
check "T-SV-944 usage errors send nothing and install nothing" sh -c "[ ! -s $W/requests.log ] && [ ! -e $D ]"
refuse 400 enroll_kind_mismatch mismatch kind
run 1 "T-SV-944 a host code on the Java installer" enroll --code "$CODE" --user "$APP_USER"
output_has "$URL/install/host.sh" "T-SV-944 the kind mismatch points to the host installer"
refuse 401 enroll_code_invalid expired
run 1 "T-SV-944 an expired code" enroll --code "$CODE" --user "$APP_USER"
output_has "has expired" "T-SV-944 the expiry is named"
for c in 'kind host|kind=host' 'a host token|token=$HOST_TOKEN' 'an application with a command|app=shop;touch /tmp/pwned' \
  'an environment with a space|env=a b' 'an address with a command|addr=$(touch /tmp/pwned):9100' 'collector_tls 1|tls=1' \
  'a version with a slash|ver=0.9.0/x'; do
  reset_dir
  kv=${c#*|}
  case $kv in
    'token=$HOST_TOKEN') kv=token=$HOST_TOKEN ;;
  esac
  answer "$kv"
  run 1 "T-SV-944 an invalid answer is refused: ${c%%|*}" enroll --code "$CODE" --user "$APP_USER"
  check "T-SV-944 nothing installed or run: ${c%%|*}" sh -c "[ ! -e $D ] && [ ! -e /tmp/pwned ]"
done
reset_dir
answer tls=false
if [ -n "$CA_OPT" ]; then
  run 1 "T-SV-944 a collector without TLS and --ca-file exclude each other" enroll --code "$CODE" --user "$APP_USER"
  output_has "so --ca-file cannot apply to it" "T-SV-944 the conflict is named"
  check "T-SV-944 nothing installed with --ca-file and a collector without TLS" sh -c "[ ! -e $D ]"
else
  # The address without a private CA (the HTTPS run above needs --ca-file to reach it at all).
  run 0 "T-SV-944 a collector without TLS (an evaluation or demo server) is installed with server.tls: false" enroll --code "$CODE" --user "$APP_USER"
  output_has "the agent sends its data unencrypted" "T-SV-944 a collector without TLS is named in a warning"
  check "T-SV-944 argos-agent.yml says server.tls: false" grep -qx "  tls: false" "$D/argos-agent.yml"
  check "T-SV-944 no CA file for a collector without TLS" sh -c "[ ! -e $D/argos-ca.crt ]"
fi
reset_dir
answer tsha=2222222222222222222222222222222222222222222222222222222222222222
run 1 "T-SV-944 a tarball that is not the file the exchange states" enroll --code "$CODE" --user "$APP_USER"
output_has "is not the file the Argos server states" "T-SV-944 the SHA-256 is named"
reset_dir
answer ver=0.9.7
run 1 "T-SV-944 a version the tarball does not hold" enroll --code "$CODE" --user "$APP_USER"
output_has "has no argos-agent-0.9.7.jar" "T-SV-944 the missing jar is named"
check "T-SV-944 nothing installed after the refusals" sh -c "[ ! -e $D ] && [ ! -e /tmp/pwned ]"
reset_dir
answer sn=collector.internal
: >/tmp/java.log
run 0 "T-SV-942 a certificate name other than the address installs with a warning" enroll --code "$CODE" --user "$APP_USER" --skip-check
output_has "the collector certificate names collector.internal" "T-SV-942 the name difference is named"
check "T-SV-942 --skip-check: no pre-flight check" sh -c "[ ! -s /tmp/java.log ]"

# --- T-SV-949: no code or token in any output ------------------------------------------------------------------------

check "T-SV-949 no Java output shows the enrollment code" sh -c "! grep -qF '$CODE' $ALL"
check "T-SV-949 no Java output shows the agent token" sh -c "! grep -qF 'TESTtokenTESTtok' $ALL"
check "T-SV-949 the Java outputs show the code masked" grep -qF 'argos_e_****' "$ALL"

finish

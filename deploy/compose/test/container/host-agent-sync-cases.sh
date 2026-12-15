#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# req: C-342, C-344, SEC-142, SEC-143, SEC-145, SEC-146
# test-ids: T-SV-860, T-SV-861, T-SV-862, T-SV-863, T-SV-864, T-SV-865, T-SV-875
#
# Remote settings of the host agent (ADR-0011 C-342, docs/27 section 3.3.11) in a pinned Linux
# container: install.sh --api-url as root (test doubles of systemctl, rpm and otelcol-contrib, and
# of useradd where the image has none), then argos-host-agent-sync as the agent user against a
# tiny fake settings server (fake-settings-server.py) and a fake collector (fake-collector.py) that
# listens on the ports of its configuration and reloads on SIGHUP, under a supervisor standing in
# for systemd's Restart=always. HA is a read-only copy of
# deploy/host-agent, T this test directory, PY a Python 2 or 3 command, FAKE_SYSTEMD_VERSION the
# systemd version the fake systemctl reports (219: the Amazon Linux 2 compatibility unit), TLS=1
# also runs the HTTPS cases (needs openssl and update-ca-trust).
set -u
# shellcheck source=deploy/compose/test/container/lib.sh
. "$T/container/lib.sh"
set -f

TOKEN=argos_h_TESTtokenTESTtokenTESTtokenTESTtokenTESTtok
PY=${PY:-python3}
F=/tmp/fake-srv
C=/etc/argos-host-agent
S=/var/lib/argos-host-agent
U=/etc/systemd/system
AGENT=argos-host-agent
SYNC_BIN=/opt/argos-host-agent/bin/argos-host-agent-sync
CAPS=full
if [ "${FAKE_SYSTEMD_VERSION:-252}" -lt 235 ]; then CAPS=none; fi
HOSTNAME_NOW=$(uname -n | tr '[:upper:]' '[:lower:]')

same() {
  [ "$(cksum <"$1")" = "$(cksum <"$2")" ]
}

# --- test doubles ----------------------------------------------------------------------------------

mkdir -p /tmp/fake-bin /tmp/pkg "$F" "$U"
chmod 0777 "$F"
: >/tmp/systemctl.log
chmod 0666 /tmp/systemctl.log
cat >/tmp/fake-bin/systemctl <<'EOF'
#!/bin/sh
echo "systemctl $*" >>/tmp/systemctl.log
case "$1" in
  --version) echo "systemd ${FAKE_SYSTEMD_VERSION:-252} (test)" ;;
  show)
    pid=$(cat /tmp/fake-srv/collector.pid 2>/dev/null || echo 0)
    [ -d "/proc/$pid" ] || pid=0
    echo "MainPID=$pid"
    ;;
esac
exit 0
EOF
cat >/tmp/fake-otelcol <<'EOF'
#!/bin/sh
case "$1" in
  --version) echo "otelcol-contrib version 0.166.0" ;;
  validate) [ ! -f /tmp/otelcol-refuse ] || { echo "Error: invalid configuration: receivers::x: test refusal" >&2; exit 1; } ;;
esac
exit 0
EOF
cat >/tmp/fake-bin/rpm <<'EOF'
#!/bin/sh
case "$1" in
  -U) install -m 0755 /tmp/fake-otelcol /usr/bin/otelcol-contrib ;;
  -e) rm -f /usr/bin/otelcol-contrib ;;
esac
exit 0
EOF
if ! command -v useradd >/dev/null 2>&1; then
  # Amazon Linux images come without shadow-utils.
  cat >/tmp/fake-bin/useradd <<'EOF'
#!/bin/sh
for a; do name=$a; done
echo "$name:x:990:990::/:/sbin/nologin" >>/etc/passwd
echo "$name:x:990:" >>/etc/group
EOF
  cat >/tmp/fake-bin/userdel <<'EOF'
#!/bin/sh
sed -i "/^$1:/d" /etc/passwd /etc/group
EOF
fi
# systemd's Restart=always (after 1 s here).
cat >/tmp/fake-supervisor <<'EOF'
#!/bin/sh
while [ ! -f /tmp/fake-srv/stop ]; do
  "$PY" /tmp/fake-collector.py --config=/var/lib/argos-host-agent/config.yaml 2>>/tmp/fake-srv/collector.log &
  echo $! >/tmp/fake-srv/collector.pid
  wait $! 2>/dev/null || true
  echo $(($(cat /tmp/fake-srv/restarts 2>/dev/null || echo 0) + 1)) >/tmp/fake-srv/restarts
  sleep 1
done
EOF
set +f
chmod 0755 /tmp/fake-bin/* /tmp/fake-otelcol /tmp/fake-supervisor
set -f
PATH=/tmp/fake-bin:$PATH
export PATH

# runas <user> <command...>: as that user without PAM (the Amazon Linux images have no runuser).
runas() {
  "$PY" -c 'import os, pwd, sys
p = pwd.getpwnam(sys.argv[1])
os.setgroups([])
os.setgid(p.pw_gid)
os.setuid(p.pw_uid)
os.execvp(sys.argv[2], sys.argv[2:])' "$@"
}

cp "$T/container/fake-collector.py" /tmp/fake-collector.py
chmod 0644 /tmp/fake-collector.py

# A fake ss (iproute2) for the cases that need its output: /tmp/fake-ss/tcp and udp.
mkdir -p /tmp/fake-ss
cat >/tmp/fake-ss/ss <<'EOF'
#!/bin/sh
case "$*" in
  *t*) cat /tmp/fake-ss/tcp ;;
  *) cat /tmp/fake-ss/udp ;;
esac
EOF
chmod 0755 /tmp/fake-ss/ss

# occupy <tcp|udp> <port> [<address>]: another process (root) holds the port; prints its pid.
occupy() {
  o_ready=/tmp/occupy-$1-$2.ready
  rm -f "$o_ready"
  "$PY" -c 'import socket, sys, time
s = socket.socket(socket.AF_INET, socket.SOCK_STREAM if sys.argv[1] == "tcp" else socket.SOCK_DGRAM)
s.bind((sys.argv[3], int(sys.argv[2])))
if sys.argv[1] == "tcp":
    s.listen(5)
open(sys.argv[4], "w").close()
time.sleep(900)' "$1" "$2" "${3:-127.0.0.1}" "$o_ready" >/dev/null 2>&1 &
  o_pid=$!
  o_i=0
  while [ ! -f "$o_ready" ] && [ "$o_i" -lt 50 ]; do
    sleep 0.1
    o_i=$((o_i + 1))
  done
  echo "$o_pid"
}

# release <pid>: ends a process occupy started and waits until its sockets are closed.
release() {
  kill "$1" 2>/dev/null
  r_i=0
  while [ "$r_i" -lt 50 ] && [ -n "$(ls "/proc/$1/fd" 2>/dev/null)" ]; do
    sleep 0.1
    r_i=$((r_i + 1))
  done
}

# bound <tcp|udp> <port>: a socket listens (TCP) or is bound (UDP) on 127.0.0.1:<port> or on all
# IPv4 addresses.
bound() {
  b_hex=$(printf '%04X' "$2")
  if [ "$1" = tcp ]; then b_st=0A; else b_st=07; fi
  grep -Eq "^ *[0-9]+: (0100007F|00000000):$b_hex [0-9A-F]+:[0-9A-F]+ $b_st " "/proc/net/$1"
}

printf 'not really an rpm\n' >/tmp/pkg/otelcol-contrib_0.166.0_linux_test.rpm
RPM_SHA=$(sha256sum /tmp/pkg/otelcol-contrib_0.166.0_linux_test.rpm | awk '{print $1}')
mkdir -p /tmp/ha
cp "$HA/config.yaml.tmpl" "$HA/lib.sh" "$HA/argos-host-agent-sync" /tmp/ha/
sed -e "s/^SHA256_AMD64_RPM=.*/SHA256_AMD64_RPM=$RPM_SHA/" -e "s/^SHA256_ARM64_RPM=.*/SHA256_ARM64_RPM=$RPM_SHA/" \
  "$HA/install.sh" >/tmp/ha/install.sh
INSTALL=/tmp/ha/install.sh
PKG=/tmp/pkg/otelcol-contrib_0.166.0_linux_test.rpm
printf '%s\n' "$TOKEN" >/tmp/token
chmod 0600 /tmp/token
printf '%s\n' "$TOKEN" >"$F/token"

"$PY" "$T/container/fake-settings-server.py" "$F" 18080 >/tmp/fake-server.log 2>&1 &
SERVER_PID=$!
i=0
while [ ! -f "$F/ready-18080" ] && [ "$i" -lt 50 ]; do
  sleep 0.2
  i=$((i + 1))
done
if [ ! -f "$F/ready-18080" ]; then
  cp /tmp/fake-server.log "$LAST"
  fail_case "the fake settings server starts"
  finish
  exit 1
fi

set_body() {
  # set_body <version> <option lines...>
  v=$1
  shift
  {
    echo '# argos-host-settings 1'
    echo '# profile test'
    echo "# version $v"
    for line; do printf '%s\n' "$line"; done
  } >"$F/body"
  printf '"p1-%s"\n' "$v" >"$F/etag"
}

sync_now() {
  # sync_now: argos-host-agent-sync as the agent user, with the token the unit would give it.
  runas "$AGENT" env ARGOS_HOST_TOKEN="$TOKEN" ARGOS_HA_SYNC_HEALTH_TIMEOUT=4 ARGOS_HA_SYNC_STABLE_SECONDS=1 \
    PATH="$PATH" "$SYNC_BIN"
}

sync_ss() {
  # sync_ss: the same with the fake ss first on the PATH.
  runas "$AGENT" env ARGOS_HOST_TOKEN="$TOKEN" ARGOS_HA_SYNC_HEALTH_TIMEOUT=4 ARGOS_HA_SYNC_STABLE_SECONDS=1 \
    PATH="/tmp/fake-ss:$PATH" "$SYNC_BIN"
}

requests() {
  # every request, settings and status
  if [ -f "$F/requests.log" ]; then awk 'END { print NR }' "$F/requests.log"; else echo 0; fi
}
fetches() {
  # the settings requests only
  if [ -f "$F/requests.log" ]; then grep -c '^GET ' "$F/requests.log"; else echo 0; fi
}

posts() {
  if [ -f "$F/status.log" ]; then grep -c '^----$' "$F/status.log"; else echo 0; fi
}

last_status() {
  awk '/^----$/ { last = cur; cur = ""; next } { cur = cur $0 "\n" } END { printf "%s", last }' "$F/status.log" >/tmp/last-status
  cp /tmp/last-status "$LAST"
}

status_has() {
  if grep -qxF -- "$1" /tmp/last-status; then pass_case "$2"; else
    cp /tmp/last-status "$LAST"
    fail_case "$2 (no line '$1')"
  fi
}

status_like() {
  if grep -q -- "$1" /tmp/last-status; then pass_case "$2"; else
    cp /tmp/last-status "$LAST"
    fail_case "$2 (no line like '$1')"
  fi
}

state() {
  head -n 1 "$S/sync/$1" 2>/dev/null || true
}

# --- T-SV-860: installation with remote settings ----------------------------------------------------

expect_exit 2 "remote mode refuses collection options at installation" \
  sh "$INSTALL" --server 127.0.0.1:9100 --token-file /tmp/token --plaintext --api-url http://127.0.0.1:18080 \
  --process java --package "$PKG"
output_has "come from the host's collection profile" "the refusal says where collection options come from"
output_has "--process" "the refusal names the option"
check "nothing installed after the refusal" sh -c "[ ! -e $C ]"

: >/tmp/systemctl.log
expect_exit 0 "install with --api-url (remote settings)" \
  sh "$INSTALL" --server 127.0.0.1:9100 --token-file /tmp/token --plaintext --ec2 off \
  --api-url http://127.0.0.1:18080 --package "$PKG"
output_lacks "$TOKEN" "the token is not printed"
output_has "remote settings: http://127.0.0.1:18080" "the summary names the settings address"
output_has "policy: logs=on,log_roots=/var/log,/opt,/srv,/data,/app,/apps,/home,journald=on,process=on,http_check=on,custom_metrics=on,caps=$CAPS" \
  "the summary shows the local policy"
if [ "$CAPS" = full ]; then
  output_has "WARN: remote settings may watch processes, so the agent gets CAP_SYS_PTRACE and CAP_DAC_READ_SEARCH" \
    "one warning line names the capabilities the policy allows"
else
  output_has "WARN: systemd ${FAKE_SYSTEMD_VERSION:-252} has no ambient capabilities" "the compatibility unit warns that capabilities are missing"
fi
check "policy root:root 0644" sh -c "[ \"\$(ls -ln $C/policy | cut -c1-10)\" = '-rw-r--r--' ] && [ \"\$(ls -ln $C/policy | awk '{print \$3 \$4}')\" = 00 ]"
check "policy: remote settings on, every switch explicit" sh -c "grep -qx 'remote_settings on' $C/policy && grep -qx 'logs on' $C/policy && grep -qx 'journald on' $C/policy && grep -qx 'process on' $C/policy && grep -qx 'http_check on' $C/policy && grep -qx 'custom_metrics on' $C/policy"
check "policy: the default log roots and names" sh -c "grep -qx 'log_root /var/log' $C/policy && grep -qx 'log_root /home' $C/policy && grep -qxF 'log_pattern *.log' $C/policy && grep -qxF 'log_pattern catalina.*' $C/policy"
check "install.conf root 0644 with the mode, address and configuration path" sh -c "[ \"\$(ls -ln $C/install.conf | cut -c1-10)\" = '-rw-r--r--' ] && grep -qx 'mode remote' $C/install.conf && grep -qx 'api_url http://127.0.0.1:18080' $C/install.conf && grep -qx 'config $S/config.yaml' $C/install.conf"
check "the token is in neither install.conf nor the policy" sh -c "! grep -q '$TOKEN' $C/install.conf $C/policy"
check "no local options file in remote mode" sh -c "[ ! -e $C/options ]"
check "the starting configuration is in the state directory, owned by the agent, 0640" sh -c "[ \"\$(ls -l $S/config.yaml | cut -c1-10)\" = '-rw-r-----' ] && [ \"\$(ls -l $S/config.yaml | awk '{print \$3}')\" = $AGENT ]"
check "the starting configuration: remote, version 0" sh -c "grep -A1 'key: argos.settings.mode' $S/config.yaml | grep -q \"value: 'remote'\" && grep -A1 'key: argos.settings.version' $S/config.yaml | grep -q \"value: '0'\""
check "state directory 0700 owned by the agent" sh -c "[ \"\$(ls -ld $S | cut -c1-10)\" = 'drwx------' ] && [ \"\$(ls -ld $S | awk '{print \$3}')\" = $AGENT ]"
check "library, template and sync are root-owned and not writable by the agent" sh -c "[ \"\$(ls -ln /opt/argos-host-agent/lib.sh | cut -c1-10)\" = '-rw-r--r--' ] && [ \"\$(ls -ln $SYNC_BIN | cut -c1-10)\" = '-rwxr-xr-x' ] && [ \"\$(ls -ln $SYNC_BIN | awk '{print \$3}')\" = 0 ] && [ \"\$(ls -ln /opt/argos-host-agent/config.yaml.tmpl | cut -c1-10)\" = '-rw-r--r--' ]"
check "the installed template is the shipped one" same "$HA/config.yaml.tmpl" /opt/argos-host-agent/config.yaml.tmpl
check "collector unit: the configuration in the state directory" grep -qx "ExecStart=/usr/bin/otelcol-contrib --config=$S/config.yaml" "$U/argos-host-agent.service"
if [ "$CAPS" = full ]; then
  check "collector unit: the capabilities the policy allows" grep -qx 'AmbientCapabilities=CAP_SYS_PTRACE CAP_DAC_READ_SEARCH' "$U/argos-host-agent.service"
  check "collector unit: StateDirectory 0700" sh -c "grep -qx 'StateDirectory=argos-host-agent' $U/argos-host-agent.service && grep -qx 'StateDirectoryMode=0700' $U/argos-host-agent.service"
  check "sync unit: StateDirectory and kernel protections" sh -c "grep -qx 'StateDirectory=argos-host-agent' $U/argos-host-agent-sync.service && grep -qx 'ProtectKernelTunables=yes' $U/argos-host-agent-sync.service"
else
  # T-SV-865: the Amazon Linux 2 compatibility unit (systemd 219)
  check "compatibility unit: MemoryLimit instead of MemoryMax" sh -c "grep -qx 'MemoryLimit=256M' $U/argos-host-agent.service && ! grep -q 'MemoryMax' $U/argos-host-agent.service"
  check "compatibility unit: no AmbientCapabilities, an empty bounding set" sh -c "! grep -q 'AmbientCapabilities' $U/argos-host-agent.service && grep -qx 'CapabilityBoundingSet=' $U/argos-host-agent.service"
  check "compatibility unit: no StateDirectory (systemd 235)" sh -c "! grep -q 'StateDirectory' $U/argos-host-agent.service $U/argos-host-agent-sync.service"
  check "compatibility timer: no RandomizedDelaySec (systemd 229)" sh -c "! grep -q 'RandomizedDelaySec' $U/argos-host-agent-sync.timer"
fi
check "sync unit: the agent user, the token file, no capabilities" sh -c "grep -qx 'User=$AGENT' $U/argos-host-agent-sync.service && grep -qx 'EnvironmentFile=$C/token' $U/argos-host-agent-sync.service && grep -qx 'CapabilityBoundingSet=' $U/argos-host-agent-sync.service && grep -qx 'NoNewPrivileges=yes' $U/argos-host-agent-sync.service && grep -qx 'ExecStart=$SYNC_BIN' $U/argos-host-agent-sync.service"
check "timer: every 60 s and on boot" sh -c "grep -qx 'OnUnitActiveSec=60s' $U/argos-host-agent-sync.timer && grep -qx 'OnBootSec=30s' $U/argos-host-agent-sync.timer && grep -qx 'WantedBy=timers.target' $U/argos-host-agent-sync.timer"
check "the timer is enabled and the first check starts right away" sh -c "grep -qx 'systemctl enable argos-host-agent-sync.timer' /tmp/systemctl.log && grep -qx 'systemctl start --no-block argos-host-agent-sync.service' /tmp/systemctl.log"
check "no unit holds the token" sh -c "! grep -q '$TOKEN' $U/argos-host-agent.service $U/argos-host-agent-sync.service $U/argos-host-agent-sync.timer"

runas "$AGENT" env PY="$PY" sh /tmp/fake-supervisor >/dev/null 2>&1 &
i=0
while [ ! -f "$F/instance" ] && [ "$i" -lt 50 ]; do
  sleep 0.2
  i=$((i + 1))
done
COLLECTOR=$(cat "$F/collector.pid")
check "the collector serves its own metrics on 127.0.0.1:8888" bound tcp 8888

expect_exit 1 "the sync refuses to run as root" sh "$SYNC_BIN"
output_has "runs as the agent user" "the refusal names the agent user"

# --- T-SV-861: fetch, apply, reload ----------------------------------------------------------------

set_body 4 '--env prod' '--top-processes 10' '--http-check api=http://127.0.0.1:18080/health' \
  '--log /var/log/app/*.log=app' '--journald=sshd.service'
expect_exit 0 "first sync applies version 4" sync_now
output_has "applied settings version 4 (profile test)" "the run names the version and profile"
output_lacks "$TOKEN" "the sync does not print the token"
check "configuration: version 4, remote" sh -c "grep -A1 'key: argos.settings.version' $S/config.yaml | grep -q \"value: '4'\" && grep -A1 'key: argos.settings.mode' $S/config.yaml | grep -q \"value: 'remote'\""
check "configuration: the profile's options" sh -c "grep -q 'http_check/1:' $S/config.yaml && grep -qF \"include: ['/var/log/app/*.log']\" $S/config.yaml && grep -qF \"value: 'prod'\" $S/config.yaml && grep -q 'host_metrics/top:' $S/config.yaml"
check "configuration: still 0640" sh -c "[ \"\$(ls -l $S/config.yaml | cut -c1-10)\" = '-rw-r-----' ]"
check "the request: host name, bearer token, no If-None-Match, sync user agent" \
  grep -qxF "GET /api/v1/host-agent/settings?host=$HOSTNAME_NOW inm=- auth=ok ua=argos-host-agent-sync/1" "$F/requests.log"
check "the collector reloaded on SIGHUP (no restart)" sh -c "[ \"\$(cat $F/loads)\" = 2 ] && [ \"\$(cat $F/collector.pid)\" = $COLLECTOR ] && [ ! -f $F/restarts ]"
last_status
status_has "host $HOSTNAME_NOW" "status: the host name"
status_has "state applied" "status: applied"
status_has "version 4" "status: the applied version"
status_has "mode remote" "status: remote mode"
status_has "agent 0.166.0" "status: the collector version"
status_has "sync 1" "status: the sync version"
status_has "policy logs=on,log_roots=/var/log,/opt,/srv,/data,/app,/apps,/home,journald=on,process=on,http_check=on,custom_metrics=on,caps=$CAPS" "status: the policy summary"
status_like "^os ." "status: the distribution"
check "the token is in no state file" sh -c "! grep -rq '$TOKEN' $S"
check "no temporary directory left" sh -c "! ls -d /tmp/argos-host-agent-sync.* 2>/dev/null"
cp "$S/config.yaml" /tmp/config-v4

n=$(posts)
expect_exit 0 "second sync: 304 with If-None-Match" sync_now
check "the request carries If-None-Match with the ETag" sh -c "tail -n 1 $F/requests.log | grep -qF 'inm=\"p1-4\"'"
check "no status report within the hour" sh -c "[ $(posts) = $n ]"
check "the configuration is unchanged" same /tmp/config-v4 "$S/config.yaml"

runas "$AGENT" sh -c "echo 0 >$S/sync/last-post"
expect_exit 0 "an hour later: unchanged is reported" sync_now
last_status
status_has "state unchanged" "status: unchanged"
status_has "version 4" "status: still version 4"

# --- T-SV-862: refusals keep the running configuration ---------------------------------------------

set_body 5 '--env prod' '--log /etc/shadow'
expect_exit 0 "a profile with /etc/shadow is rejected" sync_now
last_status
status_has "state rejected" "status: rejected"
status_has "version 4" "status: the version still running"
status_like "^reason .*never allowed" "status: the reason names the fixed deny list"
check "the configuration is unchanged" same /tmp/config-v4 "$S/config.yaml"
n=$(posts)
expect_exit 0 "the rejected version is not fetched again" sync_now
check "If-None-Match carries the rejected ETag" sh -c "tail -n 1 $F/requests.log | grep -qF 'inm=\"p1-5\"'"
check "no second report within the hour" sh -c "[ $(posts) = $n ]"
runas "$AGENT" sh -c "echo 0 >$S/sync/last-post"
expect_exit 0 "an hour later the rejection is reported again" sync_now
last_status
status_has "state rejected" "status: rejected again"
status_like "^reason .*never allowed" "status: the same reason"

for c in "6|--server evil.example:9100|never by the Argos server" \
  "7|--frobnicate|unknown option" \
  "8|--token-file /etc/argos-host-agent/token|never by the Argos server" \
  "9|--log /opt/app/conf/*|does not look like a log" \
  "10|--log /etc/app/a.log|not under a log directory" \
  "11|--http-check x=http://user:pass@example.com/|HTTP check URL" \
  "12|--env a\$b|--env is 1 to 32"; do
  v=${c%%|*}
  rest=${c#*|}
  line=${rest%%|*}
  reason=${rest#*|}
  set_body "$v" "$line"
  expect_exit 0 "settings '$line' are rejected" sync_now
  last_status
  status_like "^reason .*$reason" "status: the reason of '$line'"
  check "the configuration is unchanged after '$line'" same /tmp/config-v4 "$S/config.yaml"
done
check "no rejected value reached the configuration" sh -c "! grep -q 'evil.example\|frobnicate\|user:pass' $S/config.yaml"
printf '%s\n' '--env prod' '# version 13' >"$F/body"
printf '"p1-13"\n' >"$F/etag"
expect_exit 0 "a body without the format line is rejected" sync_now
last_status
status_like "^reason .*argos-host-settings 1" "status: the format is named"
printf '# argos-host-settings 1\r\n# version 14\r\n--env prod\r\n' >"$F/body"
printf '"p1-14"\n' >"$F/etag"
expect_exit 0 "a body with carriage returns is rejected" sync_now
last_status
status_like "^reason .*carriage return" "status: the carriage return is named"
printf '# argos-host-settings 1\n--env prod\n' >"$F/body"
printf '"p1-15"\n' >"$F/etag"
expect_exit 0 "a body without a version is rejected" sync_now
last_status
status_like "^reason .*no version line" "status: the missing version is named"

touch /tmp/otelcol-refuse
set_body 16 '--env staging'
expect_exit 0 "a configuration otelcol-contrib refuses is rejected" sync_now
rm -f /tmp/otelcol-refuse
last_status
status_like "^reason otelcol-contrib refused the configuration" "status: the validation failure is named"
check "the configuration is unchanged after the validation failure" same /tmp/config-v4 "$S/config.yaml"

# --- T-SV-863: a configuration that does not run is rolled back ---------------------------------------

echo "value: 'failing'" >"$F/fail-pattern"
set_body 17 '--env failing'
expect_exit 0 "a configuration that stops the collector is rolled back" sync_now
rm -f "$F/fail-pattern"
last_status
status_has "state rejected" "status: rejected after the rollback"
status_has "version 4" "status: version 4 still running"
status_like "^reason .*rolled back" "status: the rollback is named"
check "the previous configuration is back" same /tmp/config-v4 "$S/config.yaml"
check "the collector runs the previous configuration" sh -c "[ -f $F/instance ] && [ -d /proc/\$(cat $F/collector.pid) ]"

# --- T-SV-864: policy changes, backoff, Retry-After, lock ---------------------------------------------

set_body 18 '--env prod2' '--log /var/log/app/*.log'
expect_exit 0 "version 18 applies" sync_now
last_status
status_has "state applied" "status: version 18 applied"
sed -i 's/^logs on$/logs off/' "$C/policy"
expect_exit 0 "after root turns logs off, the running profile is checked again" sync_now
check "the request after a policy change has no If-None-Match" sh -c "tail -n 1 $F/requests.log | grep -qF 'inm=-'"
last_status
status_has "state rejected" "status: rejected under the new policy"
status_has "version 0" "status: the installation's defaults run"
status_like "^reason .*logs is turned off" "status: the policy switch is named"
status_like "^policy logs=off," "status: the new policy"
check "the configuration falls back to the installation's defaults" sh -c "grep -A1 'key: argos.settings.version' $S/config.yaml | grep -q \"value: '0'\" && ! grep -q 'file_log' $S/config.yaml"
sed -i 's/^logs off$/logs on/' "$C/policy"
expect_exit 0 "after root turns logs on again, the profile applies again" sync_now
last_status
status_has "state applied" "status: applied again"
status_has "version 18" "status: version 18"

n=$(requests)
set_body 19 '--env prod3'
echo "429 7" >"$F/mode"
expect_exit 0 "429: the sync waits" sync_now
output_has "asked to wait 10 s" "Retry-After is honoured (at least 10 s)"
nxt=$(state next)
check "the wait is stored" sh -c "[ ${nxt:-0} -ge \$((\$(date +%s) + 8)) ]"
expect_exit 0 "the next run before Retry-After sends nothing" sync_now
output_has "waiting until" "the run says it waits"
check "one request only" sh -c "[ $(requests) = $((n + 1)) ]"
runas "$AGENT" rm -f "$S/sync/next"
echo 403 >"$F/mode"
expect_exit 1 "403: the host is bound to another token" sync_now
output_has "bound to another host token" "the 403 is explained"
nxt=$(state next)
fl=$(state failures)
check "backoff 60 s after the first failure" sh -c "[ '$fl' = 1 ] && [ ${nxt:-0} -ge \$((\$(date +%s) + 55)) ]"
runas "$AGENT" rm -f "$S/sync/next"
echo 401 >"$F/mode"
expect_exit 1 "401: the token is refused" sync_now
output_has "refused the host token" "the 401 is explained"
output_lacks "$TOKEN" "the 401 message does not print the token"
nxt=$(state next)
fl=$(state failures)
check "backoff doubles after the second failure" sh -c "[ '$fl' = 2 ] && [ ${nxt:-0} -ge \$((\$(date +%s) + 115)) ]"
runas "$AGENT" rm -f "$S/sync/next"
: >"$F/mode"
expect_exit 0 "after the failures the profile applies" sync_now
check "a success clears the backoff" sh -c "[ ! -f $S/sync/failures ] && [ ! -f $S/sync/next ]"

# --- T-SV-875: ports another process holds (docs/27 section 3.3.13) ---------------------------------

OCC=$(occupy udp 18125)
cp "$S/config.yaml" /tmp/config-ports
loads=$(cat "$F/loads")
set_body 20 '--env prod4' '--custom-metrics-statsd 18125'
expect_exit 0 "a StatsD port another process holds: the settings are not applied" sync_now
output_has "checked again in a minute" "the run says it checks again"
last_status
status_has "state rejected" "status: rejected"
status_has "version 19" "status: the version still running"
status_like "^reason port 18125/udp on 127.0.0.1 is in use by another process" "status: the reason names the port"
status_like "^reason .*--custom-metrics-statsd" "status: the reason names the option"
check "the running configuration is kept" same /tmp/config-ports "$S/config.yaml"
check "the collector was not reloaded" sh -c "[ \"\$(cat $F/loads)\" = $loads ]"
n=$(posts)
expect_exit 0 "the next run fetches the settings and checks again" sync_now
check "the request carries no If-None-Match" sh -c "tail -n 1 $F/requests.log | grep -qF 'inm=-'"
check "the same reason is not reported again within the hour" sh -c "[ $(posts) = $n ]"
release "$OCC"
expect_exit 0 "once the port is free the settings apply" sync_now
last_status
status_has "state applied" "status: applied once the port is free"
status_has "version 20" "status: version 20"
check "the collector listens on the StatsD port" bound udp 18125

set_body 21 '--env prod5' '--custom-metrics-statsd 18125' '--custom-metrics-otlp'
expect_exit 0 "a version that keeps the collector's own StatsD port applies" sync_now
last_status
status_has "version 21" "status: version 21 (the collector's own port is no conflict)"
check "the collector listens on 4317" bound tcp 4317
check "the collector listens on 4318" bound tcp 4318

set_body 22 '--env prod6'
expect_exit 0 "version 22 turns custom metrics off" sync_now
OCC=$(occupy tcp 4318 0.0.0.0)
set_body 23 '--env prod7' '--custom-metrics-otlp'
expect_exit 0 "an OTLP port another process holds on all addresses: not applied" sync_now
last_status
status_has "version 22" "status: version 22 still running"
status_like "^reason port 4318/tcp on 127.0.0.1 is in use by another process; custom metrics over OTLP" "status: the reason names 4318 and OTLP"
release "$OCC"

# the telemetry port is the host's own (install.sh --telemetry-port, the policy's telemetry_port)
OCC=$(occupy tcp 18888)
sed -i 's/^telemetry_port 8888$/telemetry_port 18888/' "$C/policy"
cp "$S/config.yaml" /tmp/config-ports
expect_exit 0 "a telemetry port another process holds: not applied" sync_now
last_status
status_like "^reason port 18888/tcp on 127.0.0.1 is in use by another process; the agent serves its own metrics there: choose a free port with install.sh --telemetry-port" \
  "status: the reason names the port and --telemetry-port"
check "the running configuration is kept (port 8888)" same /tmp/config-ports "$S/config.yaml"
release "$OCC"
expect_exit 0 "once 18888 is free the collector moves there" sync_now
last_status
status_has "state applied" "status: applied with the new telemetry port"
check "configuration: the telemetry reader and the self scrape use 18888" sh -c "grep -qx '                port: 18888' $S/config.yaml && grep -qF \"targets: ['127.0.0.1:18888']\" $S/config.yaml && ! grep -q '127.0.0.1:8888' $S/config.yaml && ! grep -qx '                port: 8888' $S/config.yaml"
check "the collector serves its metrics on 18888" bound tcp 18888
check "and no longer on 8888" sh -c "! grep -Eq '^ *[0-9]+: (0100007F|00000000):22B8 [0-9A-F]+:[0-9A-F]+ 0A ' /proc/net/tcp"
sed -i 's/^telemetry_port 18888$/telemetry_port 4317/' "$C/policy"
expect_exit 1 "a policy telemetry_port of 4317 is refused (fail closed)" sync_now
output_has "telemetry_port <1024 to 65535, not 4317 or 4318>" "the policy error names the rule"
sed -i 's/^telemetry_port 4317$/telemetry_port 8888/' "$C/policy"
expect_exit 0 "back to 8888" sync_now
last_status
status_has "state applied" "status: applied with 8888 again"

# ss: the processes it shows decide; a socket without a process counts as the collector's only when
# its running configuration listens there too
set_body 24 '--env prod8' '--custom-metrics-statsd 18125'
expect_exit 0 "version 24 with StatsD" sync_now
printf '%s\n' 'State  Recv-Q Send-Q Local Address:Port  Peer Address:PortProcess' \
  'LISTEN 0      4096       127.0.0.1:8888       0.0.0.0:*' \
  'LISTEN 0      128          0.0.0.0:22         0.0.0.0:*    users:(("sshd",pid=1,fd=3))' >/tmp/fake-ss/tcp
printf '%s\n' 'State  Recv-Q Send-Q Local Address:Port  Peer Address:PortProcess' \
  'UNCONN 0      0          127.0.0.1:18125      0.0.0.0:*' >/tmp/fake-ss/udp
chmod 0644 /tmp/fake-ss/tcp /tmp/fake-ss/udp
set_body 25 '--env prod9' '--custom-metrics-statsd 18125'
expect_exit 0 "ss without processes: the collector's own ports" sync_ss
last_status
status_has "version 25" "status: version 25 applied (the running configuration holds 8888 and 18125)"
printf '%s\n' 'State  Recv-Q Send-Q Local Address:Port  Peer Address:PortProcess' \
  'LISTEN 0      4096       127.0.0.1:8888       0.0.0.0:*' \
  'LISTEN 0      4096               *:4317             *:*' >/tmp/fake-ss/tcp
set_body 26 '--env prod10' '--custom-metrics-statsd 18125' '--custom-metrics-otlp'
expect_exit 0 "ss without processes: a port the running configuration does not hold" sync_ss
last_status
status_like "^reason port 4317/tcp on 127.0.0.1 is in use by another process" "status: 4317 is another process's"
printf '%s\n' 'State  Recv-Q Send-Q Local Address:Port  Peer Address:PortProcess' \
  'UNCONN 0      0              [::]:18125         [::]:*    users:(("statsd_exporter",pid=1,fd=7))' >/tmp/fake-ss/udp
set_body 27 '--env prod11' '--custom-metrics-statsd 18125'
expect_exit 0 "ss names another process on the collector's own port" sync_ss
last_status
status_like "^reason port 18125/udp on 127.0.0.1 is in use by another process" "status: the process ss shows decides over the running configuration"

sleep 30 &
HOLDER=$!
runas "$AGENT" sh -c "mkdir $S/sync/lock && echo $HOLDER >$S/sync/lock/pid"
n=$(requests)
g=$(fetches)
expect_exit 0 "a running sync holds the lock" sync_now
output_has "another run" "the second run steps aside"
check "no request while locked" sh -c "[ $(requests) = $n ]"
kill "$HOLDER" 2>/dev/null
wait "$HOLDER" 2>/dev/null
expect_exit 0 "a stale lock is taken over" sync_now
check "the stale lock run fetched the settings once" sh -c "[ $(fetches) = $((g + 1)) ]"

kill "$SERVER_PID" 2>/dev/null
wait "$SERVER_PID" 2>/dev/null
expect_exit 1 "the Argos server does not answer" sync_now
output_has "did not answer" "no answer is explained"

# --- T-SV-860: HTTPS with the installation's CA, then the system trust --------------------------------

if [ "${TLS:-0}" = 1 ]; then
  mkdir -p /tmp/tls
  (
    cd /tmp/tls || exit 1
    openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj '/CN=Argos test CA' -keyout ca.key -out ca.pem 2>/dev/null
    openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj '/CN=Other CA' -keyout other.key -out other.pem 2>/dev/null
    openssl req -newkey rsa:2048 -nodes -subj '/CN=localhost' -keyout server.key -out server.csr 2>/dev/null
    printf 'subjectAltName=DNS:localhost,IP:127.0.0.1\n' >ext
    openssl x509 -req -in server.csr -CA ca.pem -CAkey ca.key -CAcreateserial -days 2 -extfile ext -out server.pem 2>/dev/null
  )
  rm -f "$F/ready-18443"
  "$PY" "$T/container/fake-settings-server.py" "$F" 18443 /tmp/tls/server.pem /tmp/tls/server.key >/tmp/fake-tls.log 2>&1 &
  i=0
  while [ ! -f "$F/ready-18443" ] && [ "$i" -lt 50 ]; do
    sleep 0.2
    i=$((i + 1))
  done
  set_body 30 '--env tls'
  expect_exit 0 "install with an https address and the CA" \
    sh "$INSTALL" --server 127.0.0.1:9100 --token-file /tmp/token --ca-file /tmp/tls/ca.pem --ec2 off \
    --api-url https://localhost:18443 --package "$PKG"
  expect_exit 0 "the sync trusts the installation's CA" sync_now
  last_status
  status_has "version 30" "HTTPS: version 30 applied"
  expect_exit 0 "install with another CA" \
    sh "$INSTALL" --server 127.0.0.1:9100 --token-file /tmp/token --ca-file /tmp/tls/other.pem --ec2 off \
    --api-url https://localhost:18443 --package "$PKG"
  set_body 31 '--env tls2'
  expect_exit 1 "neither the CA nor the system trust knows the certificate" sync_now
  output_has "did not answer" "the TLS failure is reported"
  runas "$AGENT" rm -f "$S/sync/next"
  cp /tmp/tls/ca.pem /etc/pki/ca-trust/source/anchors/argos-test-ca.pem
  update-ca-trust extract
  expect_exit 0 "the system trust is tried after the CA file" sync_now
  last_status
  status_has "version 31" "HTTPS with the system trust: version 31 applied"
fi

# --- local mode: the sync has nothing to do; uninstall -------------------------------------------------

: >/tmp/systemctl.log
expect_exit 0 "install again in local mode (--remote-settings off)" \
  sh "$INSTALL" --server 127.0.0.1:9100 --token-file /tmp/token --plaintext --ec2 off \
  --api-url http://127.0.0.1:18080 --remote-settings off --env prod --package "$PKG"
check "local mode: the sync units are removed" sh -c "[ ! -e $U/argos-host-agent-sync.service ] && [ ! -e $U/argos-host-agent-sync.timer ] && grep -q 'systemctl disable --now argos-host-agent-sync.timer' /tmp/systemctl.log"
check "local mode: the policy says remote settings are off" grep -qx 'remote_settings off' "$C/policy"
check "local mode: the configuration in /etc" sh -c "grep -qx 'config $C/config.yaml' $C/install.conf && grep -A1 'key: argos.settings.mode' $C/config.yaml | grep -q \"value: 'local'\""
expect_exit 0 "the sync in local mode does nothing" sync_now
output_has "remote settings are off" "the sync says why"

touch "$F/stop"
kill "$(cat "$F/collector.pid")" 2>/dev/null
expect_exit 0 "--uninstall" sh "$INSTALL" --uninstall
check "everything is removed" sh -c "[ ! -e $C ] && [ ! -e $S ] && [ ! -e /opt/argos-host-agent ] && [ ! -e $U/argos-host-agent.service ]"

finish

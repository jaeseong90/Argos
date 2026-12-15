#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# req: C-336, C-340, C-342, C-343, C-344, SEC-142, SEC-143
# test-ids: T-SV-695, T-SV-752, T-SV-866, T-SV-867, T-SV-868, T-SV-869, T-SV-873, T-SV-874
#
# Cases of the host agent installer deploy/host-agent/install.sh (ADR-0011 C-336, C-342 to C-344) in
# a pinned Linux container. HA is a read-only copy of deploy/host-agent, T this test directory,
# MODE "golden" (the rendering and option checks only, any POSIX sh and awk) or "install" (also the
# installation as root with test doubles of systemctl, rpm and otelcol-contrib, and of useradd where
# the image has none). The installation cases use a copy of install.sh whose pinned SHA-256 values
# are replaced by the test packages' ones; the original script refuses the test package.
# FAKE_SYSTEMD_VERSION is the version the fake systemctl reports (default 252).
set -u
# shellcheck source=deploy/compose/test/container/lib.sh
. "$T/container/lib.sh"
set -f

TAB=$(printf '\t')
DEFAULT_IFS=$IFS

# same <a> <b>: the files are equal (cmp is missing from minimal images such as Rocky Linux 9).
same() {
  if command -v cmp >/dev/null 2>&1; then
    cmp -s "$1" "$2"
  else
    [ "$(cksum <"$1")" = "$(cksum <"$2")" ]
  fi
}
TOKEN=argos_h_TESTtokenTESTtokenTESTtokenTESTtokenTESTtok
SCRIPT=$HA/install.sh

# --- the golden configurations (the same files as the server's HostAgentConfigRendererTest) ------

grep -v '^#' "$HA/test/cases.tsv" >/tmp/cases
while IFS=$TAB read -r name args; do
  [ -n "$name" ] || continue
  IFS=' '
  # shellcheck disable=SC2086 # space-separated options
  sh "$SCRIPT" --print-config $args >/tmp/golden-out 2>/tmp/golden-err
  rc=$?
  IFS=$TAB
  cp /tmp/golden-err "$LAST"
  if [ "$rc" -eq 0 ] && same /tmp/golden-out "$HA/test/golden/$name.yaml"; then
    pass_case "--print-config $name = golden/$name.yaml"
  else
    { cat /tmp/golden-err; diff /tmp/golden-out "$HA/test/golden/$name.yaml" 2>/dev/null; } >"$LAST" || true
    fail_case "--print-config $name = golden/$name.yaml (exit $rc)"
  fi
done </tmp/cases
IFS=$DEFAULT_IFS

# T-SV-866: remote settings bodies render like argos-host-agent-sync renders them
grep -v '^#' "$HA/test/remote-cases.tsv" >/tmp/remote-cases
while IFS=$TAB read -r name args body; do
  [ -n "$name" ] || continue
  IFS=' '
  # shellcheck disable=SC2086 # space-separated options
  sh "$SCRIPT" --print-config $args --settings-file "$HA/test/settings/$body" >/tmp/golden-out 2>/tmp/golden-err
  rc=$?
  IFS=$TAB
  if [ "$rc" -eq 0 ] && same /tmp/golden-out "$HA/test/golden/$name.yaml"; then
    pass_case "--print-config --settings-file $body = golden/$name.yaml"
  else
    { cat /tmp/golden-err; diff /tmp/golden-out "$HA/test/golden/$name.yaml" 2>/dev/null; } >"$LAST" || true
    fail_case "--print-config --settings-file $body = golden/$name.yaml (exit $rc)"
  fi
done </tmp/remote-cases
IFS=$DEFAULT_IFS

expect_exit 0 "--print-config needs neither root nor a token" sh "$SCRIPT" --print-config --server a.example:9100 --ec2 off
output_lacks "#@" "no template directive in the output"
output_has "detectors: [system]" "--ec2 off: the system detector only"
expect_exit 0 "--help" sh "$SCRIPT" --help
output_has "--nginx-status-url" "the help names the nginx option"

# --- option errors: exit 2, nothing echoed that could be a secret ---------------------------------

expect_exit 2 "no --server" sh "$SCRIPT" --print-config
expect_exit 2 "--server without a port" sh "$SCRIPT" --print-config --server argos.example.com
expect_exit 2 "--server with a quote" sh "$SCRIPT" --print-config --server "a'b:9100"
expect_exit 2 "unknown option" sh "$SCRIPT" --print-config --server a:9100 --frobnicate
expect_exit 2 "--env with a space" sh "$SCRIPT" --print-config --server a:9100 --env "pro d"
expect_exit 2 "--ec2 maybe" sh "$SCRIPT" --print-config --server a:9100 --ec2 maybe
expect_exit 2 "--plaintext with --ca-file" sh "$SCRIPT" --print-config --server a:9100 --plaintext --ca-file /x.pem
expect_exit 2 "a remote nginx status URL" sh "$SCRIPT" --print-config --server a:9100 --nginx-status-url http://10.0.0.5/status
output_lacks "10.0.0.5" "the refused URL is not echoed"
expect_exit 2 "an https nginx status URL" sh "$SCRIPT" --print-config --server a:9100 --nginx-status-url https://127.0.0.1/status
expect_exit 2 "a loopback look-alike host" sh "$SCRIPT" --print-config --server a:9100 --nginx-status-url http://127.0.0.1.evil.example/s
expect_exit 2 "two nginx URLs of one host and port" sh "$SCRIPT" --print-config --server a:9100 \
  --nginx-status-url http://127.0.0.1/a --nginx-status-url http://127.0.0.1:80/b
# shellcheck disable=SC2016 # a literal ${ for the collector, not for this shell
expect_exit 2 "a process expression with \${" sh "$SCRIPT" --print-config --server a:9100 --process 'x=${env:SECRET}'
expect_exit 2 "a process expression with \$\$" sh "$SCRIPT" --print-config --server a:9100 --process 'x=^a$$'
expect_exit 2 "a process expression with a quote" sh "$SCRIPT" --print-config --server a:9100 --process "x=^a'b"
expect_exit 2 "a process name with a space" sh "$SCRIPT" --print-config --server a:9100 --process "a b"
NLV="prod
x"
expect_exit 2 "a value with a line break" sh "$SCRIPT" --print-config --server a:9100 --env "$NLV"
expect_exit 2 "a process expression with a line break" sh "$SCRIPT" --print-config --server a:9100 --process "x=^a$
^b$"
expect_exit 2 "a process name twice" sh "$SCRIPT" --print-config --server a:9100 --process java --process 'java=^j$'
many=
i=0
while [ "$i" -le 50 ]; do
  many="$many --process p$i"
  i=$((i + 1))
done
# shellcheck disable=SC2086
expect_exit 2 "51 watched processes" sh "$SCRIPT" --print-config --server a:9100 $many
output_has "at most 50" "the limit is named"
nginx=
i=0
while [ "$i" -le 8 ]; do
  nginx="$nginx --nginx-status-url http://127.0.0.1:$((8000 + i))/"
  i=$((i + 1))
done
# shellcheck disable=SC2086
expect_exit 2 "9 nginx endpoints" sh "$SCRIPT" --print-config --server a:9100 $nginx
expect_exit 0 "a process expression with * and ? is not expanded as a file name" \
  sh "$SCRIPT" --print-config --server a:9100 --process 'any=^.*d?$'
output_has "- '^.*d?\$'" "the expression is kept as given"

# --- T-SV-752: log options (ADR-0011 C-340) ------------------------------------------------------

expect_exit 0 "a log glob with * and ** is not expanded as a file name" \
  sh "$SCRIPT" --print-config --server a:9100 --log '/etc/*' --log '/var/log/**/*.log=app.v2'
output_has "include: ['/etc/*']" "the glob is kept as given"
output_has "argos.source: 'app.v2'" "the source is kept"
output_has "queue_size: 1073741824" "the logs exporter queues 1 GiB on disk"
# shellcheck disable=SC2016 # a literal ${ for the collector, not for this shell
for bad in 'var/log/a.log' '/a.log' '/*/a.log' '/var/log/a b.log' "/var/log/a'.log" '/var/log/${env:X}.log' \
  '/var/log/{a,b}.log' '/var/log/../etc/shadow' '/var/log//a.log' '/var/log/' '/proc/1/environ' '/sys/x/y' \
  '/dev/kmsg' '/run/secrets/x' '/etc/argos-host-agent/token' '/var/lib/argos-host-agent/file_storage/x'; do
  expect_exit 2 "--log $bad is refused" sh "$SCRIPT" --print-config --server a:9100 --log "$bad"
done
output_lacks "file_storage/x" "the refused path is not echoed"
for src in Tomcat 'a b' java nginx nginx_error journald; do
  expect_exit 2 "--log source $src is refused" sh "$SCRIPT" --print-config --server a:9100 --log "/var/log/a.log=$src"
done
output_has "reserved" "a reserved source is named as reserved"
expect_exit 2 "--nginx-access-log under /proc" sh "$SCRIPT" --print-config --server a:9100 --nginx-access-log /proc/self/fd/1
expect_exit 2 "the same path for --log and --nginx-error-log" sh "$SCRIPT" --print-config --server a:9100 \
  --log /var/log/nginx/error.log --nginx-error-log /var/log/nginx/error.log
expect_exit 2 "--journald= without units" sh "$SCRIPT" --print-config --server a:9100 --journald=
expect_exit 2 "--journald with an empty unit" sh "$SCRIPT" --print-config --server a:9100 '--journald=a.service,,b.service'
expect_exit 2 "--journald with a unit twice" sh "$SCRIPT" --print-config --server a:9100 '--journald=a.service,a.service'
expect_exit 2 "--journald with a quote" sh "$SCRIPT" --print-config --server a:9100 "--journald=a'b"
logs=
i=0
while [ "$i" -le 20 ]; do
  logs="$logs --log /var/log/f$i.log"
  i=$((i + 1))
done
# shellcheck disable=SC2086
expect_exit 2 "21 log options" sh "$SCRIPT" --print-config --server a:9100 $logs
output_has "at most 20" "the limit is named"
units=u0
i=1
while [ "$i" -le 50 ]; do
  units="$units,u$i"
  i=$((i + 1))
done
expect_exit 2 "51 journal units" sh "$SCRIPT" --print-config --server a:9100 "--journald=$units"
output_has "at most 50" "the unit limit is named"

# --- T-SV-867: new collection options (ADR-0011 C-343) and remote settings checks (C-342) -------

expect_exit 0 "top processes, HTTP checks and custom metrics render" sh "$SCRIPT" --print-config --server a:9100 \
  --top-processes 7 --http-check 'web=https://example.com/health?full=1' --custom-metrics-otlp --custom-metrics-statsd 18125
output_has "  host_metrics/top:" "the top processes receiver"
output_has "value: '7'" "the top count is kept"
output_has "      - endpoint: 'https://example.com/health?full=1'" "the check URL is the receiver endpoint only"
output_has "'set(attributes[\"argos.check\"], \"web\")'" "the check name is set on every point"
output_has "'delete_key(attributes, \"http.url\")'" "the URL attribute is deleted"
output_has "endpoint: '127.0.0.1:18125'" "statsd on the loopback port"
output_has "endpoint: 127.0.0.1:4317" "OTLP gRPC on the loopback"
output_lacks "0.0.0.0" "nothing listens on every address"
expect_exit 0 "--top-processes 0 is off" sh "$SCRIPT" --print-config --server a:9100 --top-processes 0
output_lacks "host_metrics/top" "no top receiver with 0"
for bad in 51 -1 x 100 ''; do
  expect_exit 2 "--top-processes '$bad' is refused" sh "$SCRIPT" --print-config --server a:9100 --top-processes "$bad"
done
# shellcheck disable=SC2016 # literal $ in the refused values
for bad in 'Web=http://a/' '-x=http://a/' 'x=ftp://a/' 'x=http://u:p@a/' 'x=http://a/ b' "x=http://a/'" 'x=http://a/${env:X}' \
  'x=http://a/"' 'x=http://a:70000/' 'x=' '=http://a/' 'x' 'abcdefghijklmnopqrstuvwxyz0123456=http://a/'; do
  expect_exit 2 "--http-check $bad is refused" sh "$SCRIPT" --print-config --server a:9100 --http-check "$bad"
done
output_lacks "abcdefghijklmnopqrstuvwxyz0123456" "the refused name is not echoed"
long=$(awk 'BEGIN { s = "http://a/"; while (length(s) < 513) s = s "x"; print s }')
expect_exit 2 "an HTTP check URL over 512 characters" sh "$SCRIPT" --print-config --server a:9100 --http-check "x=$long"
expect_exit 2 "an HTTP check name twice" sh "$SCRIPT" --print-config --server a:9100 --http-check a=http://a/ --http-check a=http://b/
checks=
i=0
while [ "$i" -le 20 ]; do
  checks="$checks --http-check c$i=http://127.0.0.1/$i"
  i=$((i + 1))
done
# shellcheck disable=SC2086
expect_exit 2 "21 HTTP checks" sh "$SCRIPT" --print-config --server a:9100 $checks
output_has "at most 20" "the check limit is named"
for bad in 1023 65536 x 8125x ''; do
  expect_exit 2 "--custom-metrics-statsd '$bad' is refused" sh "$SCRIPT" --print-config --server a:9100 --custom-metrics-statsd "$bad"
done
expect_exit 2 "--top-processes twice" sh "$SCRIPT" --print-config --server a:9100 --top-processes 1 --top-processes 2
expect_exit 2 "--custom-metrics-otlp twice" sh "$SCRIPT" --print-config --server a:9100 --custom-metrics-otlp --custom-metrics-otlp

expect_exit 2 "--api-url with user information" sh "$SCRIPT" --print-config --server a:9100 --api-url https://u:p@argos.example.com
output_lacks "u:p" "the refused address is not echoed"
expect_exit 2 "--api-url with a query" sh "$SCRIPT" --print-config --server a:9100 --api-url 'https://argos.example.com/?x=1'
expect_exit 2 "--api-url http:// without --plaintext" sh "$SCRIPT" --print-config --server a:9100 --api-url http://argos.example.com
expect_exit 0 "--api-url http:// with --plaintext" sh "$SCRIPT" --print-config --server a:9100 --plaintext --api-url http://argos.example.com
output_has "value: 'remote'" "--api-url renders the remote mode marker"
expect_exit 0 "--remote-settings off keeps local mode" sh "$SCRIPT" --print-config --server a:9100 --api-url https://argos.example.com --remote-settings off --env prod
output_has "value: 'local'" "local marker with --remote-settings off"
expect_exit 2 "--remote-settings on without --api-url" sh "$SCRIPT" --print-config --server a:9100 --remote-settings on
expect_exit 2 "--remote-settings maybe" sh "$SCRIPT" --print-config --server a:9100 --api-url https://a.example --remote-settings maybe
expect_exit 2 "remote mode refuses collection options" sh "$SCRIPT" --print-config --server a:9100 --api-url https://a.example --env prod --log /var/log/a.log
output_has "--env --log" "the refused options are named"
for bad in logs2 all ''; do
  expect_exit 2 "--deny-remote '$bad' is refused" sh "$SCRIPT" --print-config --server a:9100 --api-url https://a.example --deny-remote "$bad"
done
for bad in / /root /etc/ssh/../x 'rel/dir' '/var/log/*' /proc /run/x '/a b'; do
  expect_exit 2 "--allow-log-root '$bad' is refused" sh "$SCRIPT" --print-config --server a:9100 --api-url https://a.example --allow-log-root "$bad"
done
for bad in '*' '**' '?*' 'a/b.log' 'a b.log' "a'.log"; do
  expect_exit 2 "--allow-log-pattern '$bad' is refused" sh "$SCRIPT" --print-config --server a:9100 --api-url https://a.example --allow-log-pattern "$bad"
done
expect_exit 2 "--settings-file without --api-url" sh "$SCRIPT" --print-config --server a:9100 --settings-file "$HA/test/settings/empty.txt"
expect_exit 2 "--upgrade with installation options" sh "$SCRIPT" --upgrade --server a:9100 --package /x.rpm

# Settings bodies: the format and the policy (rendered as the sync renders them).
body() {
  printf '%s\n' "$@" >/tmp/body.txt
}
remote_print() {
  sh "$SCRIPT" --print-config --server a:9100 --api-url https://a.example "$@" --settings-file /tmp/body.txt
}
body '# argos-host-settings 1' '# version 2' '# profile x' '# some future header' '' '--env prod' '--journald'
expect_exit 0 "a body with unknown header lines and a blank line" remote_print
output_has "value: '2'" "the version marker comes from the body"
body '# argos-host-settings 2' '# version 2'
expect_exit 2 "a newer format is refused" remote_print
body '# version 2' '# argos-host-settings 1'
expect_exit 2 "the format line comes first" remote_print
body '# argos-host-settings 1' '# version x'
expect_exit 2 "a version that is not a number" remote_print
body '# argos-host-settings 1' '# version 2' '# version 3'
expect_exit 2 "two version lines" remote_print
body '# argos-host-settings 1' '# version 2' '--env  prod'
expect_exit 2 "two spaces after an option" remote_print
body '# argos-host-settings 1' '# version 2' 'env prod'
expect_exit 2 "a line that is not an option" remote_print
body '# argos-host-settings 1' '# version 2' '--journald x.service'
expect_exit 2 "--journald with a value after a space" remote_print
printf '# argos-host-settings 1\n# version 2\n--env\tprod\n' >/tmp/body.txt
expect_exit 2 "a tab is refused" remote_print
printf '# argos-host-settings 1\n# version 2\n--env pr\000od\n' >/tmp/body.txt
expect_exit 2 "a NUL byte is refused" remote_print
awk 'BEGIN { print "# argos-host-settings 1"; print "# version 2"; s = "--env "; while (length(s) < 1025) s = s "a"; print s }' >/tmp/body.txt
expect_exit 2 "a line over 1024 bytes is refused" remote_print
awk 'BEGIN { print "# argos-host-settings 1"; print "# version 2"; for (i = 0; i < 300; i++) print "# x" }' >/tmp/body.txt
expect_exit 2 "more than 300 lines are refused" remote_print
for opt in '--server evil:1' '--token-file /tmp/t' '--ca-file /tmp/c' '--server-name x' '--plaintext' '--ec2 on' \
  '--package /tmp/p' '--download' '--api-url https://evil' '--remote-settings off' '--allow-log-root /' \
  '--allow-log-pattern *' '--deny-remote logs' '--upgrade' '--uninstall' '--print-config' '--settings-file /x' '--help'; do
  body '# argos-host-settings 1' '# version 2' "$opt"
  expect_exit 2 "remote settings may not set $opt" remote_print
done
output_has "never by the Argos server" "an installation option is named as never remote"
for p in '/var/log/app/*.log' '/var/log/messages' '/var/log/secure' '/opt/shop/logs/catalina.out' '/home/app/logs/a_log' \
  '/srv/x/access_log.1' '/data/x/err.txt' '/app/x/y.err' '/apps/x/catalina.2026-12-14.log'; do
  body '# argos-host-settings 1' '# version 2' "--log $p"
  expect_exit 0 "the default policy allows --log $p" remote_print
done
for p in '/etc/shadow' '/etc/passwd' '/var/log/btmp' '/var/log/wtmp' '/home/u/.ssh/a.log' '/opt/x/server.key' '/opt/x/a.pem' \
  '/opt/app/keystore.jks' '/root/a.log' '/opt/app/conf/*' '/var/log/app/*' '/usr/share/x.log' '/var/log/x.conf' '/tmp/a.log' \
  '/opt/argos-host-agent/x.log' '/home/u/*[access_log]*' '/var/log/[a-z]*.log'; do
  body '# argos-host-settings 1' '# version 2' "--nginx-access-log $p"
  expect_exit 2 "the default policy refuses $p" remote_print
done
body '# argos-host-settings 1' '# version 2' '--log /usr/share/app/a.json'
expect_exit 0 "--allow-log-root and --allow-log-pattern widen the policy" remote_print --allow-log-root /usr/share/app --allow-log-pattern '*.json'
for f in logs journald process http_check custom_metrics; do
  case $f in
    logs) line='--log /var/log/a.log' ;;
    journald) line='--journald' ;;
    process) line='--process java' ;;
    http_check) line='--http-check a=http://127.0.0.1/' ;;
    custom_metrics) line='--custom-metrics-statsd 18125' ;;
  esac
  body '# argos-host-settings 1' '# version 2' "$line"
  expect_exit 2 "--deny-remote $f refuses $line" remote_print --deny-remote "$f"
  output_has "turned off on this host by the local policy" "the policy switch $f is named"
done
body '# argos-host-settings 1' '# version 2' '--top-processes 5'
expect_exit 2 "--deny-remote process also refuses top processes" remote_print --deny-remote process
body '# argos-host-settings 1' '# version 2' '--custom-metrics-otlp'
expect_exit 2 "--deny-remote custom_metrics refuses OTLP" remote_print --deny-remote custom_metrics

# --- T-SV-873: --telemetry-port (install only; docs/27 section 3.3.13) -----------------------------

expect_exit 0 "--telemetry-port 18888" sh "$SCRIPT" --print-config --server a:9100 --telemetry-port 18888
output_has "                port: 18888" "the collector's own metrics are served on 18888"
output_has "targets: ['127.0.0.1:18888']" "the self pipeline scrapes 18888"
output_lacks "127.0.0.1:8888" "8888 is no longer scraped"
expect_exit 0 "--telemetry-port 08888 is 8888" sh "$SCRIPT" --print-config --server a:9100 --telemetry-port 08888
output_has "                port: 8888" "leading zeros are dropped"
for bad in 80 1023 65536 70000 4317 4318 abc 88.8 ''; do
  expect_exit 2 "--telemetry-port '$bad' is refused" sh "$SCRIPT" --print-config --server a:9100 --telemetry-port "$bad"
done
output_has "--telemetry-port" "the refusal names the option"
expect_exit 2 "--upgrade with --telemetry-port" sh "$SCRIPT" --upgrade --telemetry-port 18888 --package /x.rpm
body '# argos-host-settings 1' '# version 2' '--telemetry-port 9999'
expect_exit 2 "a remote body cannot set the telemetry port" remote_print
output_has "never by the Argos server" "the refusal says the port is the host's"
expect_exit 0 "remote settings keep the host's telemetry port" sh "$SCRIPT" --print-config --server a:9100 \
  --api-url https://a.example --telemetry-port 18888 --settings-file "$HA/test/settings/full.txt"
output_has "                port: 18888" "remote settings render the host's port"

# The ports a rendered configuration listens on, and the ss output reader (lib.sh).
check "ha_config_ports: telemetry, OTLP and StatsD of golden/remote-full.yaml" sh -c ". '$HA/lib.sh'; got=\$(ha_config_ports '$HA/test/golden/remote-full.yaml'); echo \"\$got\"; [ \"\$got\" = \"\$(printf 'tcp 4317 otlp\ntcp 4318 otlp\nudp 18125 statsd\ntcp 8888 telemetry')\" ]"
check "ha_config_ports: only telemetry in golden/minimal.yaml" sh -c ". '$HA/lib.sh'; [ \"\$(ha_config_ports '$HA/test/golden/minimal.yaml')\" = 'tcp 8888 telemetry' ]"
mkdir -p /tmp/fake-ss
cat >/tmp/fake-ss/ss <<'EOF'
#!/bin/sh
case "$*" in
  *t*) cat /tmp/fake-ss/tcp ;;
  *) cat /tmp/fake-ss/udp ;;
esac
EOF
chmod 0755 /tmp/fake-ss/ss
printf '%s\n' 'State  Recv-Q Send-Q   Local Address:Port    Peer Address:PortProcess' \
  'LISTEN 0      4096         127.0.0.1:8888         0.0.0.0:*    users:(("node_exporter",pid=4242,fd=3))' \
  'LISTEN 0      128            0.0.0.0:22           0.0.0.0:*    users:(("sshd",pid=901,fd=3),("sshd",pid=902,fd=3))' \
  'LISTEN 0      4096                 *:4317               *:*' \
  'LISTEN 0      511           10.0.0.5:18889        0.0.0.0:*    users:(("x",pid=5,fd=1))' \
  'LISTEN 0      511              [::1]:18890           [::]:*' \
  'LISTEN 0      4096   [::ffff:127.0.0.1]:18891           *:*    users:(("old",1234,5))' \
  'LISTEN 0      4096       127.0.0.1%lo:18892         0.0.0.0:*' >/tmp/fake-ss/tcp
printf '%s\n' 'State  Recv-Q Send-Q Local Address:Port  Peer Address:PortProcess' \
  'UNCONN 0      0              [::]:8125           [::]:*    users:(("statsd",pid=55,fd=4))' \
  'UNCONN 0      0         127.0.0.53%lo:53         0.0.0.0:*' >/tmp/fake-ss/udp
check "ss: the listeners on 127.0.0.1 or all addresses, with their processes" sh -c "PATH=/tmp/fake-ss:\$PATH; . '$HA/lib.sh'; got=\$(ha_listeners tcp); echo \"\$got\"; [ \"\$got\" = \"\$(printf '8888 4242 -\n22 901,902 -\n4317 - -\n18891 1234 -\n18892 - -')\" ]"
check "ss: UDP" sh -c "PATH=/tmp/fake-ss:\$PATH; . '$HA/lib.sh'; [ \"\$(ha_listeners udp)\" = '8125 55 -' ]"

if [ "${MODE:-golden}" != install ]; then
  finish
  exit $?
fi

# --- installation (root, test doubles) -----------------------------------------------------------

mkdir -p /tmp/fake-bin /tmp/pkg/tar
cat >/tmp/fake-bin/systemctl <<'EOF'
#!/bin/sh
echo "systemctl $*" >>/tmp/systemctl.log
case "$1" in
  --version) echo "systemd ${FAKE_SYSTEMD_VERSION:-252} (test)" ;;
  show) echo "MainPID=$(cat /tmp/fake-mainpid 2>/dev/null || echo 0)" ;;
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
cat >/tmp/fake-otelcol <<'EOF'
#!/bin/sh
case "$1" in
  --version) echo "otelcol-contrib version 0.166.0" ;;
  validate) echo "validate $*" >>/tmp/otelcol.log; [ ! -f /tmp/otelcol-refuse ] || { echo "invalid configuration" >&2; exit 1; } ;;
  *) exit 0 ;;
esac
EOF
cat >/tmp/fake-bin/rpm <<'EOF'
#!/bin/sh
echo "rpm $*" >>/tmp/rpm.log
case "$1" in
  -U) install -m 0755 /tmp/fake-otelcol /usr/bin/otelcol-contrib ;;
  -e) rm -f /usr/bin/otelcol-contrib ;;
esac
exit 0
EOF
set +f
chmod 0755 /tmp/fake-bin/* /tmp/fake-otelcol
set -f
# a systemd host has the unit directory; the container images do not all have it
mkdir -p /etc/systemd/system
PATH=/tmp/fake-bin:$PATH
export PATH

# Test packages: an "rpm" (any bytes; the fake rpm installs the fake binary) and a tar.gz with the
# fake binary as otelcol-contrib.
printf 'not really an rpm\n' >/tmp/pkg/otelcol-contrib_0.166.0_linux_test.rpm
# Amazon Linux images have no tar: there the tar.gz cases are left out (the rpm is their package).
HAVE_TAR=
if command -v tar >/dev/null 2>&1 && command -v gzip >/dev/null 2>&1; then HAVE_TAR=1; fi
cp /tmp/fake-otelcol /tmp/pkg/tar/otelcol-contrib
if [ -n "$HAVE_TAR" ]; then
  tar -czf /tmp/pkg/otelcol-contrib_0.166.0_linux_test.tar.gz -C /tmp/pkg/tar otelcol-contrib
else
  printf 'no tar\n' >/tmp/pkg/otelcol-contrib_0.166.0_linux_test.tar.gz
fi
RPM_SHA=$(sha256sum /tmp/pkg/otelcol-contrib_0.166.0_linux_test.rpm | awk '{print $1}')
TAR_SHA=$(sha256sum /tmp/pkg/otelcol-contrib_0.166.0_linux_test.tar.gz | awk '{print $1}')
mkdir -p /tmp/ha
cp "$HA/config.yaml.tmpl" "$HA/lib.sh" "$HA/argos-host-agent-sync" /tmp/ha/
sed -e "s/^SHA256_AMD64_RPM=.*/SHA256_AMD64_RPM=$RPM_SHA/" -e "s/^SHA256_ARM64_RPM=.*/SHA256_ARM64_RPM=$RPM_SHA/" \
  -e "s/^SHA256_AMD64_TAR=.*/SHA256_AMD64_TAR=$TAR_SHA/" -e "s/^SHA256_ARM64_TAR=.*/SHA256_ARM64_TAR=$TAR_SHA/" \
  "$SCRIPT" >/tmp/ha/install.sh
TEST_SCRIPT=/tmp/ha/install.sh

printf '%s\n' "$TOKEN" >/tmp/token
chmod 0600 /tmp/token
printf -- '-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----\n' >/tmp/ca.pem

expect_exit 1 "the original script refuses a package that is not the pinned otelcol-contrib" \
  sh "$SCRIPT" --server argos.example.com:9100 --token-file /tmp/token --package /tmp/pkg/otelcol-contrib_0.166.0_linux_test.rpm
output_has "SHA-256" "the refusal names the checksum"
if [ ! -e /etc/argos-host-agent ]; then
  pass_case "nothing installed after the refusal"
else
  fail_case "nothing installed after the refusal"
fi

if command -v runuser >/dev/null 2>&1; then
  expect_exit 1 "not root" runuser -u nobody -- sh "$TEST_SCRIPT" --server a:9100 --token-file /tmp/token --package /tmp/pkg/otelcol-contrib_0.166.0_linux_test.rpm
  output_has "as root" "the message asks for root"
fi
printf 'not-a-token\n' >/tmp/bad-token
expect_exit 1 "a token file without a host token" sh "$TEST_SCRIPT" --server a:9100 --token-file /tmp/bad-token --package /tmp/pkg/otelcol-contrib_0.166.0_linux_test.rpm
output_lacks "not-a-token" "the token file's content is not echoed"
printf 'argos_TESTtokenTESTtokenTESTtokenTESTtokenTESTtok12\n' >/tmp/app-token
expect_exit 1 "an application token is refused" sh "$TEST_SCRIPT" --server a:9100 --token-file /tmp/app-token --package /tmp/pkg/otelcol-contrib_0.166.0_linux_test.rpm
expect_exit 2 "neither --package nor --download" sh "$TEST_SCRIPT" --server a:9100 --token-file /tmp/token

: >/tmp/systemctl.log
expect_exit 0 "install from the rpm with a CA, two processes and nginx" \
  sh "$TEST_SCRIPT" --server argos.example.com:9100 --token-file /tmp/token --ca-file /tmp/ca.pem \
  --env prod --process java --process 'pg=^postgres$' --nginx-status-url http://127.0.0.1:8080/nginx_status \
  --package /tmp/pkg/otelcol-contrib_0.166.0_linux_test.rpm
output_lacks "$TOKEN" "the token is not printed"
output_has "argos-host-agent.service" "the summary names the service"
# T-SV-722 (ADR-0011 C-339 (5)): one warning line names the capabilities --process gives
output_has "WARN: --process gives the agent CAP_SYS_PTRACE and CAP_DAC_READ_SEARCH" "--process warns about its two capabilities"
C=/etc/argos-host-agent
check "token 0600 root" sh -c "[ \"\$(ls -ln $C/token | cut -c1-10)\" = '-rw-------' ] && [ \"\$(ls -ln $C/token | awk '{print \$3}')\" = 0 ]"
check "token as an EnvironmentFile line" grep -qx "ARGOS_HOST_TOKEN=$TOKEN" "$C/token"
check "config 0640 root:argos-host-agent" sh -c "[ \"\$(ls -l $C/config.yaml | cut -c1-10)\" = '-rw-r-----' ] && ls -l $C/config.yaml | grep -q ' root argos-host-agent '"
check "configuration directory 0750" sh -c "[ \"\$(ls -ld $C | cut -c1-10)\" = 'drwxr-x---' ]"
check "the token is not in the configuration" sh -c "! grep -q '$TOKEN' $C/config.yaml"
# shellcheck disable=SC2016 # the collector's own ${env:...} reference
check "the configuration reads the token from the environment" grep -qF 'Bearer ${env:ARGOS_HOST_TOKEN}' "$C/config.yaml"
check "the CA is copied and referenced" sh -c "[ \"\$(cksum </tmp/ca.pem)\" = \"\$(cksum <$C/ca.pem)\" ] && grep -qF \"ca_file: '$C/ca.pem'\" $C/config.yaml"
check "the agent version comes from the binary" grep -qF "value: '0.166.0'" "$C/config.yaml"
check "otelcol-contrib validated the configuration" grep -q "validate --config=$C/config.yaml" /tmp/otelcol.log
U=/etc/systemd/system/argos-host-agent.service
check "unit: MemoryMax=256M" grep -qx 'MemoryMax=256M' "$U"
check "unit: Restart=always" grep -qx 'Restart=always' "$U"
check "unit: EnvironmentFile is the token file" grep -qx "EnvironmentFile=$C/token" "$U"
check "unit: runs as argos-host-agent" grep -qx 'User=argos-host-agent' "$U"
check "unit: runs the rpm binary with the configuration" grep -qx "ExecStart=/usr/bin/otelcol-contrib --config=$C/config.yaml" "$U"
check "unit: process capabilities with --process" grep -qx 'AmbientCapabilities=CAP_SYS_PTRACE CAP_DAC_READ_SEARCH' "$U"
check "unit: no token" sh -c "! grep -q '$TOKEN' $U"
check "the package's own service is disabled" grep -q 'systemctl disable --now otelcol-contrib.service' /tmp/systemctl.log
check "daemon-reload, enable and restart" sh -c "grep -q 'systemctl daemon-reload' /tmp/systemctl.log && grep -q 'systemctl enable argos-host-agent.service' /tmp/systemctl.log && grep -q 'systemctl restart argos-host-agent.service' /tmp/systemctl.log"
check "the token is in no systemctl or rpm argument" sh -c "! grep -q '$TOKEN' /tmp/systemctl.log /tmp/rpm.log /tmp/otelcol.log"
check "the user exists" id argos-host-agent
check "no temporary directory left" sh -c "! ls -d /tmp/argos-host-agent.* 2>/dev/null"

cp "$C/config.yaml" /tmp/config-first
expect_exit 0 "a second run with the same options" \
  sh "$TEST_SCRIPT" --server argos.example.com:9100 --token-file /tmp/token --ca-file /tmp/ca.pem \
  --env prod --process java --process 'pg=^postgres$' --nginx-status-url http://127.0.0.1:8080/nginx_status \
  --package /tmp/pkg/otelcol-contrib_0.166.0_linux_test.rpm
check "the same configuration" same /tmp/config-first "$C/config.yaml"

touch /tmp/otelcol-refuse
expect_exit 1 "a configuration otelcol-contrib refuses fails the installation" \
  sh "$TEST_SCRIPT" --server argos.example.com:9100 --token-file /tmp/token --package /tmp/pkg/otelcol-contrib_0.166.0_linux_test.rpm
output_has "refused the configuration" "the refusal is named"
rm -f /tmp/otelcol-refuse

expect_exit 0 "--uninstall" sh "$TEST_SCRIPT" --uninstall
check "the unit is removed" sh -c "[ ! -e $U ]"
check "the configuration and token are removed" sh -c "[ ! -e $C ]"
check "the package is removed" grep -q 'rpm -e otelcol-contrib' /tmp/rpm.log
check "the user is removed" sh -c "! id argos-host-agent >/dev/null 2>&1"

if [ -n "$HAVE_TAR" ]; then
  : >/tmp/systemctl.log
  expect_exit 0 "install from the tar.gz without processes" \
    sh "$TEST_SCRIPT" --server argos.example.com:9100 --token-file /tmp/token --plaintext --ec2 off \
    --package /tmp/pkg/otelcol-contrib_0.166.0_linux_test.tar.gz
  output_lacks "CAP_SYS_PTRACE" "no capability warning without --process"
  check "the binary is under /opt/argos-host-agent" sh -c "[ -x /opt/argos-host-agent/bin/otelcol-contrib ]"
  check "unit: runs the tar binary" grep -qx "ExecStart=/opt/argos-host-agent/bin/otelcol-contrib --config=$C/config.yaml" "$U"
  check "unit: no capabilities without --process" sh -c "grep -qx 'AmbientCapabilities=' $U && grep -qx 'CapabilityBoundingSet=' $U"
  check "plaintext configuration" grep -q 'insecure: true' "$C/config.yaml"
  check "the rpm service is not touched for a tar.gz" sh -c "! grep -q otelcol-contrib.service /tmp/systemctl.log"
  expect_exit 0 "--uninstall after the tar.gz" sh "$TEST_SCRIPT" --uninstall
  check "/opt/argos-host-agent is removed" sh -c "[ ! -e /opt/argos-host-agent ]"
fi

PKG_ANY=/tmp/pkg/otelcol-contrib_0.166.0_linux_test.rpm
if [ -n "$HAVE_TAR" ]; then PKG_ANY=/tmp/pkg/otelcol-contrib_0.166.0_linux_test.tar.gz; fi

# T-SV-752: log options give CAP_DAC_READ_SEARCH (one warning line), a 0700 state directory and,
# with --journald, the systemd-journal group; more than 500 matched files are refused.
mkdir -p /tmp/applogs/a/b
: >/tmp/applogs/one.log
: >/tmp/applogs/a/b/two.log
: >/tmp/applogs/old.log.gz
expect_exit 0 "install with log files, nginx logs and the journal" \
  sh "$TEST_SCRIPT" --server argos.example.com:9100 --token-file /tmp/token --plaintext --ec2 off \
  --log '/tmp/applogs/*.log' --log '/tmp/applogs/**/two.log=app' --nginx-access-log /tmp/applogs/none.log \
  '--journald=sshd.service' --package "$PKG_ANY"
output_has "WARN: --log, --nginx-access-log and --nginx-error-log give the agent CAP_DAC_READ_SEARCH" "log files warn about their capability"
output_has "WARN: no file matches /tmp/applogs/none.log yet" "a path without files is named"
output_lacks "CAP_SYS_PTRACE" "no process capability without --process"
output_has "logs: 2 file options, 1 nginx access and 0 nginx error logs, journal: on" "the summary names the logs"
if ! getent group systemd-journal >/dev/null 2>&1; then
  output_has "WARN: there is no systemd-journal group" "a missing journal group is named"
fi
check "unit: only CAP_DAC_READ_SEARCH for log files" grep -qx 'AmbientCapabilities=CAP_DAC_READ_SEARCH' "$U"
check "unit: a 0700 state directory" sh -c "grep -qx 'StateDirectory=argos-host-agent' $U && grep -qx 'StateDirectoryMode=0700' $U"
if getent group systemd-journal >/dev/null 2>&1; then
  check "unit: the journal group" grep -qx 'SupplementaryGroups=systemd-journal' "$U"
else
  check "unit: no journal group the host does not have" sh -c "! grep -q 'SupplementaryGroups' $U"
fi
check "configuration: file offsets and the queue on disk" sh -c "grep -q 'directory: /var/lib/argos-host-agent/file_storage' $C/config.yaml && grep -q 'storage: file_storage/argos' $C/config.yaml"
check "configuration: the journal unit" grep -qF -- "- 'sshd.service'" "$C/config.yaml"
expect_exit 0 "--uninstall after logs" sh "$TEST_SCRIPT" --uninstall
check "the state directory is removed" sh -c "[ ! -e /var/lib/argos-host-agent ]"
mkdir -p /tmp/many
i=0
while [ "$i" -le 500 ]; do
  : >"/tmp/many/f$i.log"
  i=$((i + 1))
done
expect_exit 1 "log options matching 501 files are refused" \
  sh "$TEST_SCRIPT" --server argos.example.com:9100 --token-file /tmp/token --plaintext --ec2 off \
  --log '/tmp/many/*.log' --package "$PKG_ANY"
output_has "more than 500 files" "the file limit is named"
if command -v find >/dev/null 2>&1; then
  # ** patterns are counted with find (Amazon Linux 2023 has none: the collector's own limit applies)
  expect_exit 1 "a ** pattern matching 501 files is refused" \
    sh "$TEST_SCRIPT" --server argos.example.com:9100 --token-file /tmp/token --plaintext --ec2 off \
    --log '/tmp/**/f*.log' --package "$PKG_ANY"
fi
sh "$TEST_SCRIPT" --uninstall >/dev/null 2>&1 || true

RPM=/tmp/pkg/otelcol-contrib_0.166.0_linux_test.rpm
S=/var/lib/argos-host-agent
SU=/etc/systemd/system/argos-host-agent-sync.service

# --- T-SV-868: remote mode units by policy; the Amazon Linux 2 compatibility unit ----------------

if command -v curl >/dev/null 2>&1; then
  expect_exit 0 "remote mode with --deny-remote process" \
    sh "$TEST_SCRIPT" --server a.example:9100 --token-file /tmp/token --ec2 off --api-url https://argos.example.com \
    --deny-remote process --allow-log-root /usr/share/app --allow-log-pattern '*.json' --package "$RPM"
  output_has "WARN: remote settings may send log files, so the agent gets CAP_DAC_READ_SEARCH" "one warning line for log reading"
  output_lacks "CAP_SYS_PTRACE" "no process capability when process is denied"
  check "unit: only CAP_DAC_READ_SEARCH" grep -qx 'AmbientCapabilities=CAP_DAC_READ_SEARCH' "$U"
  check "policy: process off, the added root and pattern" sh -c "grep -qx 'process off' $C/policy && grep -qx 'log_root /usr/share/app' $C/policy && grep -qxF 'log_pattern *.json' $C/policy && grep -qx 'logs on' $C/policy"
  check "sync unit and timer exist" sh -c "[ -f $SU ] && [ -f /etc/systemd/system/argos-host-agent-sync.timer ]"
  expect_exit 0 "remote mode with logs, process and journald denied" \
    sh "$TEST_SCRIPT" --server a.example:9100 --token-file /tmp/token --ec2 off --api-url https://argos.example.com \
    --deny-remote process --deny-remote logs --deny-remote journald --package "$RPM"
  output_lacks "CAP_" "no capability warning"
  check "unit: no capabilities, no journal group" sh -c "grep -qx 'AmbientCapabilities=' $U && grep -qx 'CapabilityBoundingSet=' $U && ! grep -q 'SupplementaryGroups' $U"
  check "unit: the state directory for remote settings" grep -qx 'StateDirectory=argos-host-agent' "$U"
  check "policy: logs, process and journald off" sh -c "grep -qx 'logs off' $C/policy && grep -qx 'process off' $C/policy && grep -qx 'journald off' $C/policy && grep -qx 'http_check on' $C/policy"

  # T-SV-869 (C-344 (1)): --upgrade keeps the token, the policy and the applied configuration
  echo '# applied by the sync' >>"$S/config.yaml"
  cp "$S/config.yaml" /tmp/remote-config
  cp "$C/policy" /tmp/remote-policy
  cp "$C/token" /tmp/remote-token
  expect_exit 0 "--upgrade a remote installation" sh "$TEST_SCRIPT" --upgrade --package "$RPM"
  output_has "upgraded" "the upgrade is reported"
  output_lacks "$TOKEN" "the upgrade does not print the token"
  check "upgrade: the token is kept" same /tmp/remote-token "$C/token"
  check "upgrade: the policy is kept" same /tmp/remote-policy "$C/policy"
  check "upgrade: the applied configuration is kept" same /tmp/remote-config "$S/config.yaml"
  check "upgrade: remote mode and the address are kept" sh -c "grep -qx 'mode remote' $C/install.conf && grep -qx 'api_url https://argos.example.com' $C/install.conf"
  check "upgrade: the unit keeps the policy's capabilities" sh -c "grep -qx 'AmbientCapabilities=' $U && [ -f $SU ]"
  sh "$TEST_SCRIPT" --uninstall >/dev/null 2>&1 || true
else
  expect_exit 1 "remote mode needs curl" \
    sh "$TEST_SCRIPT" --server a.example:9100 --token-file /tmp/token --ec2 off --api-url https://argos.example.com --package "$RPM"
  output_has "need curl" "the missing curl is named"
  check "nothing installed without curl" sh -c "[ ! -e $C ]"
fi

# T-SV-865: systemd 219 (Amazon Linux 2): no StateDirectory, no ambient capabilities, MemoryLimit
expect_exit 0 "install with logs and processes on systemd 219" env FAKE_SYSTEMD_VERSION=219 \
  sh "$TEST_SCRIPT" --server a.example:9100 --token-file /tmp/token --plaintext --ec2 off --process java \
  --log '/tmp/applogs/*.log' --package "$RPM"
output_has "WARN: systemd 219 has no ambient capabilities" "the missing capabilities are named"
output_has "compatibility unit (caps=none)" "the summary names the compatibility unit"
check "compat unit: MemoryLimit, no MemoryMax" sh -c "grep -qx 'MemoryLimit=256M' $U && ! grep -q MemoryMax $U"
check "compat unit: no AmbientCapabilities or StateDirectory" sh -c "! grep -q 'AmbientCapabilities' $U && ! grep -q 'StateDirectory' $U && grep -qx 'CapabilityBoundingSet=' $U"
check "compat: the installer made the state directory 0700 for the agent" sh -c "[ \"\$(ls -ld $S | cut -c1-10)\" = 'drwx------' ] && [ \"\$(ls -ld $S | awk '{print \$3}')\" = argos-host-agent ]"
check "compat: install.conf names the unit kind" grep -qx 'unit compat' "$C/install.conf"

# T-SV-869: --upgrade of a local installation re-renders the stored options
expect_exit 1 "--upgrade without an installation" sh -c "sh $TEST_SCRIPT --uninstall >/dev/null 2>&1; sh $TEST_SCRIPT --upgrade --package $RPM"
output_has "no installation to upgrade" "the missing installation is named"
expect_exit 0 "a local installation with options" \
  sh "$TEST_SCRIPT" --server a.example:9100 --token-file /tmp/token --plaintext --ec2 off --env prod --process java \
  --top-processes 5 --http-check 'api=http://127.0.0.1:8080/health' --package "$RPM"
check "local options are stored as settings lines" sh -c "grep -qxF -- '--env prod' $C/options && grep -qxF -- '--top-processes 5' $C/options && grep -qxF -- '--process java=^java\$' $C/options && grep -qxF -- '--http-check api=http://127.0.0.1:8080/health' $C/options"
check "the options file is root 0644" sh -c "[ \"\$(ls -ln $C/options | cut -c1-10)\" = '-rw-r--r--' ]"
check "local policy: remote settings off" grep -qx 'remote_settings off' "$C/policy"
check "local mode: no sync units" sh -c "[ ! -e $SU ]"
cp "$C/config.yaml" /tmp/local-config
cp "$C/token" /tmp/local-token
cp "$C/options" /tmp/local-options
if [ -n "$HAVE_TAR" ]; then UPKG=/tmp/pkg/otelcol-contrib_0.166.0_linux_test.tar.gz; else UPKG=$RPM; fi
expect_exit 0 "--upgrade a local installation" sh "$TEST_SCRIPT" --upgrade --package "$UPKG"
check "upgrade: same token and options" sh -c "[ \"\$(cksum </tmp/local-token)\" = \"\$(cksum <$C/token)\" ] && [ \"\$(cksum </tmp/local-options)\" = \"\$(cksum <$C/options)\" ]"
if [ -n "$HAVE_TAR" ]; then
  check "upgrade from the rpm to the tar.gz: the new binary in the unit" grep -qx "ExecStart=/opt/argos-host-agent/bin/otelcol-contrib --config=$C/config.yaml" "$U"
  check "upgrade from the rpm to the tar.gz: the rpm is removed" grep -q 'rpm -e otelcol-contrib' /tmp/rpm.log
  check "upgrade: the same configuration" same /tmp/local-config "$C/config.yaml"
else
  check "upgrade: the same configuration" same /tmp/local-config "$C/config.yaml"
fi
expect_exit 2 "--upgrade with a collection option" sh "$TEST_SCRIPT" --upgrade --env x --package "$RPM"
expect_exit 0 "--uninstall removes the new files" sh "$TEST_SCRIPT" --uninstall
check "policy, install.conf, options and library are removed" sh -c "[ ! -e $C ] && [ ! -e /opt/argos-host-agent ] && [ ! -e $SU ]"

# --- T-SV-874: the installation stops on a port another process holds (docs/27 section 3.3.13) -----

OCC_PY=
for c in python3 /usr/libexec/platform-python python2 python; do
  if command -v "$c" >/dev/null 2>&1; then
    OCC_PY=$c
    break
  fi
done

# occupy <tcp|udp> <port> [<address>]: another process (root) holds the port; prints its pid, or
# nothing when the address cannot be bound here (IPv6 off, or Perl without IPv6).
occupy() {
  o_ready=/tmp/occupy-$1-$2-$(printf '%s' "${3:-lo}" | tr -c 'A-Za-z0-9' _).ready
  rm -f "$o_ready"
  if [ -n "$OCC_PY" ]; then
    "$OCC_PY" -c 'import socket, sys, time
fam = socket.AF_INET6 if ":" in sys.argv[3] else socket.AF_INET
s = socket.socket(fam, socket.SOCK_STREAM if sys.argv[1] == "tcp" else socket.SOCK_DGRAM)
s.bind((sys.argv[3], int(sys.argv[2])))
if sys.argv[1] == "tcp":
    s.listen(5)
open(sys.argv[4], "w").close()
time.sleep(900)' "$1" "$2" "${3:-127.0.0.1}" "$o_ready" >/dev/null 2>&1 &
  else
    perl -e 'use IO::Socket::INET; my ($p, $port, $addr, $ready) = @ARGV;
my $s = IO::Socket::INET->new(LocalAddr => $addr, LocalPort => $port, Proto => $p, ($p eq "tcp" ? (Listen => 5) : ())) or exit 1;
open(my $f, ">", $ready) or exit 1; close($f); sleep 900;' "$1" "$2" "${3:-127.0.0.1}" "$o_ready" >/dev/null 2>&1 &
  fi
  o_pid=$!
  o_i=0
  while [ ! -f "$o_ready" ] && [ "$o_i" -lt 50 ]; do
    sleep 0.1
    o_i=$((o_i + 1))
  done
  if [ -f "$o_ready" ]; then echo "$o_pid"; else kill "$o_pid" 2>/dev/null; fi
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

install_plain() {
  sh "$TEST_SCRIPT" --server a.example:9100 --token-file /tmp/token --plaintext --ec2 off "$@" --package "$RPM"
}

sh "$TEST_SCRIPT" --uninstall >/dev/null 2>&1 || true
rm -f /tmp/fake-mainpid
OCC=$(occupy tcp 8888)
expect_exit 1 "a process on 127.0.0.1:8888 stops the installation" install_plain
output_has "port 8888/tcp on 127.0.0.1 is in use by another process" "the error names the port"
output_has "choose a free port with install.sh --telemetry-port" "the error names --telemetry-port"
check "nothing installed" sh -c "[ ! -e $C ] && [ ! -e $U ] && [ ! -e /opt/argos-host-agent ]"
expect_exit 0 "--telemetry-port 18888 installs next to it" install_plain --telemetry-port 18888
check "policy: telemetry_port 18888 (root 0644)" sh -c "grep -qx 'telemetry_port 18888' $C/policy"
check "configuration: the reader and the self scrape on 18888" sh -c "grep -qx '                port: 18888' $C/config.yaml && grep -qF \"targets: ['127.0.0.1:18888']\" $C/config.yaml"
OWN=$(occupy tcp 18888)
echo "$OWN" >/tmp/fake-mainpid
expect_exit 0 "a re-run while the collector (MainPID) holds its own port" install_plain --telemetry-port 18888
expect_exit 0 "--upgrade while the collector holds its port" sh "$TEST_SCRIPT" --upgrade --package "$RPM"
check "upgrade: the telemetry port is kept" sh -c "grep -qx 'telemetry_port 18888' $C/policy && grep -qx '                port: 18888' $C/config.yaml"
rm -f /tmp/fake-mainpid
expect_exit 1 "the same port held by a process that is not the collector" install_plain --telemetry-port 18888
output_has "port 18888/tcp on 127.0.0.1 is in use" "the error names 18888"
check "the installation is unchanged after the refusal" sh -c "grep -qx 'telemetry_port 18888' $C/policy"
release "$OWN"
release "$OCC"
sh "$TEST_SCRIPT" --uninstall >/dev/null 2>&1 || true

OCC=$(occupy tcp 8888 127.0.0.2)
expect_exit 0 "a listener on another loopback address (127.0.0.2:8888) is no conflict" install_plain
check "policy: telemetry_port 8888 by default" grep -qx 'telemetry_port 8888' "$C/policy"
release "$OCC"
OCC=$(occupy udp 18125 0.0.0.0)
expect_exit 1 "a StatsD port bound on all addresses stops the installation" install_plain --custom-metrics-statsd 18125
output_has "port 18125/udp on 127.0.0.1 is in use by another process; StatsD custom metrics (--custom-metrics-statsd)" "the error names the UDP port and the option"
release "$OCC"
OCC=$(occupy tcp 4317 0.0.0.0)
expect_exit 1 "an OTLP port on all addresses stops the installation" install_plain --custom-metrics-otlp
output_has "port 4317/tcp on 127.0.0.1 is in use by another process; custom metrics over OTLP" "the error names 4317 and OTLP"
release "$OCC"
OCC=$(occupy tcp 8888 ::)
if [ -n "$OCC" ]; then
  expect_exit 1 "a listener on all IPv6 addresses ([::]:8888) stops the installation" install_plain
  output_has "port 8888/tcp" "the IPv6 listener's port is named"
  release "$OCC"
else
  echo "SKIP  [::]:8888 cannot be bound in this container (no IPv6 or no Python)"
fi
expect_exit 0 "custom metrics install when their ports are free" install_plain --custom-metrics-statsd 18125 --custom-metrics-otlp

# ss (iproute2) when the host has it: the process it shows decides
expect_exit 1 "ss shows another process on 8888" env PATH="/tmp/fake-ss:$PATH" sh "$TEST_SCRIPT" --server a.example:9100 \
  --token-file /tmp/token --plaintext --ec2 off --package "$RPM"
output_has "port 8888/tcp on 127.0.0.1 is in use by another process" "the ss listener is named"
echo 4242 >/tmp/fake-mainpid
expect_exit 0 "ss shows the collector itself (MainPID 4242) on 8888" env PATH="/tmp/fake-ss:$PATH" sh "$TEST_SCRIPT" \
  --server a.example:9100 --token-file /tmp/token --plaintext --ec2 off --package "$RPM"
expect_exit 1 "ss shows a listener without a process on 4317 (not the collector's)" env PATH="/tmp/fake-ss:$PATH" \
  sh "$TEST_SCRIPT" --server a.example:9100 --token-file /tmp/token --plaintext --ec2 off --custom-metrics-otlp --package "$RPM"
output_has "port 4317/tcp" "the listener without a process is named"
rm -f /tmp/fake-mainpid
sh "$TEST_SCRIPT" --uninstall >/dev/null 2>&1 || true

finish

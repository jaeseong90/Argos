#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# req: C-336, SEC-142, SEC-143
# test-ids: T-SV-695
#
# Cases of the host agent installer deploy/host-agent/install.sh (ADR-0011 C-336) in a pinned Linux
# container. HA is a read-only copy of deploy/host-agent, T this test directory, MODE "golden" (the
# rendering and option checks only, any POSIX sh and awk) or "install" (also the installation as
# root with test doubles of systemctl, rpm and otelcol-contrib). The installation cases use a copy
# of install.sh whose pinned SHA-256 values are replaced by the test packages' ones; the original
# script refuses the test package.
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

if [ "${MODE:-golden}" != install ]; then
  finish
  exit $?
fi

# --- installation (root, test doubles) -----------------------------------------------------------

mkdir -p /tmp/fake-bin /tmp/pkg/tar
cat >/tmp/fake-bin/systemctl <<'EOF'
#!/bin/sh
echo "systemctl $*" >>/tmp/systemctl.log
exit 0
EOF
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
chmod 0755 /tmp/fake-bin/systemctl /tmp/fake-bin/rpm /tmp/fake-otelcol
# a systemd host has the unit directory; the container images do not all have it
mkdir -p /etc/systemd/system
PATH=/tmp/fake-bin:$PATH
export PATH

# Test packages: an "rpm" (any bytes; the fake rpm installs the fake binary) and a tar.gz with the
# fake binary as otelcol-contrib.
printf 'not really an rpm\n' >/tmp/pkg/otelcol-contrib_0.166.0_linux_test.rpm
cp /tmp/fake-otelcol /tmp/pkg/tar/otelcol-contrib
tar -czf /tmp/pkg/otelcol-contrib_0.166.0_linux_test.tar.gz -C /tmp/pkg/tar otelcol-contrib
RPM_SHA=$(sha256sum /tmp/pkg/otelcol-contrib_0.166.0_linux_test.rpm | awk '{print $1}')
TAR_SHA=$(sha256sum /tmp/pkg/otelcol-contrib_0.166.0_linux_test.tar.gz | awk '{print $1}')
mkdir -p /tmp/ha
cp "$HA/config.yaml.tmpl" /tmp/ha/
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

: >/tmp/systemctl.log
expect_exit 0 "install from the tar.gz without processes" \
  sh "$TEST_SCRIPT" --server argos.example.com:9100 --token-file /tmp/token --plaintext --ec2 off \
  --package /tmp/pkg/otelcol-contrib_0.166.0_linux_test.tar.gz
check "the binary is under /opt/argos-host-agent" sh -c "[ -x /opt/argos-host-agent/bin/otelcol-contrib ]"
check "unit: runs the tar binary" grep -qx "ExecStart=/opt/argos-host-agent/bin/otelcol-contrib --config=$C/config.yaml" "$U"
check "unit: no capabilities without --process" sh -c "grep -qx 'AmbientCapabilities=' $U && grep -qx 'CapabilityBoundingSet=' $U"
check "plaintext configuration" grep -q 'insecure: true' "$C/config.yaml"
check "the rpm service is not touched for a tar.gz" sh -c "! grep -q otelcol-contrib.service /tmp/systemctl.log"
expect_exit 0 "--uninstall after the tar.gz" sh "$TEST_SCRIPT" --uninstall
check "/opt/argos-host-agent is removed" sh -c "[ ! -e /opt/argos-host-agent ]"

finish

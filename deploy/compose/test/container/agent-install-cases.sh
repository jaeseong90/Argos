#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# req: SEC-06, F-A27, O-R02, C-339
# test-ids: T-BLD-044, T-SV-743
#
# Cases of the agent installer deploy/agent/install.sh (ADR-0010 C-273) as root in a pinned Linux
# container, with a temporary installation directory, an application user and a test double of java
# (container/fake-bin/java: --version from the fake jar, --check records its uid and reads the
# configuration and the token as the application's user). A new installation writes the layout
# (DIR 0750, logs 0700, argos-agent.yml 0640 with two-space indentation, token 0600, all owned by the
# user), takes the token from standard input or --token-file and never from an argument, runs the
# check as the user and prints the -javaagent line with hints; a second run changes nothing; an
# existing argos-agent.yml is never overwritten; a 0644 token is corrected; upgrades go to
# versions/<version>/ and switch the link by rename, never writing a jar a running JVM has open;
# the last 3 versions and any version in use stay; --status names JVMs that run an older version;
# --rollback switches back; a jar installed by hand moves under versions/. AGENT is a read-only copy
# of deploy/agent, T this test directory.
set -u
# shellcheck source=deploy/compose/test/container/lib.sh
. "$T/container/lib.sh"

mkdir -p /tmp/fake-bin
chmod 0755 /tmp/fake-bin
cp "$T/container/fake-bin/java" /tmp/fake-bin/java
chmod 0755 /tmp/fake-bin/java
PATH=/tmp/fake-bin:$PATH
export PATH

APP_USER=appuser
if command -v useradd >/dev/null 2>&1; then
  useradd -M -s /usr/sbin/nologin "$APP_USER" 2>/dev/null || true
else
  adduser -D -H -s /sbin/nologin "$APP_USER" 2>/dev/null || true
fi
id "$APP_USER" >/dev/null 2>&1 || { echo "FAIL  cannot create the user $APP_USER"; exit 1; }
APP_UID=$(id -u "$APP_USER")

FAKE_JAVA_LOG=/tmp/java.log
: >"$FAKE_JAVA_LOG"
chmod 0666 "$FAKE_JAVA_LOG"
export FAKE_JAVA_LOG

ROOT=/tmp/agent-root
D=$ROOT/opt/argos-agent
rm -rf "$ROOT"
mkdir -p "$ROOT"
chmod 0755 "$ROOT"

# tarball <version> [content]: an unpacked agent tarball in /tmp/tarballs/<version>/argos-agent,
# with install.sh whose version is baked as by the build, and a fake jar of that version.
tarball() {
  t=/tmp/tarballs/$1${2:+-alt}/argos-agent
  rm -rf "$t"
  mkdir -p "$t"
  sed "s/@ARGOS_AGENT_VERSION@/$1/" "$AGENT/install.sh" >"$t/install.sh"
  cp "$AGENT/README" "$AGENT/argos-agent.yml.example" "$t/"
  printf 'version=%s\ncontent=%s\n' "$1" "${2:-release}" >"$t/argos-agent-$1.jar"
  chmod 0755 "$t/install.sh"
  printf '%s' "$t"
}
T1=$(tarball 0.1.0)
T2=$(tarball 0.2.0)
T3=$(tarball 0.3.0)
T4=$(tarball 0.4.0)
T5=$(tarball 0.5.0)
T5B=$(tarball 0.5.0 rebuilt)

TOKEN=argos_$(head -c 32 /dev/urandom | base64 | tr -d '\n=' | tr '+/' '-_' | cut -c1-43)
OTHER_TOKEN=argos_$(head -c 32 /dev/urandom | base64 | tr -d '\n=' | tr '+/' '-_' | cut -c1-43)

inst() { # inst <tarball dir> <arguments...>: install.sh with --dir D, standard input from /dev/null
  t=$1
  shift
  sh "$t/install.sh" --dir "$D" "$@" </dev/null
}
inst_token() { # inst_token <token> <tarball dir> <arguments...>: the token on standard input
  tk=$1
  t=$2
  shift 2
  printf '%s\n' "$tk" | sh "$t/install.sh" --dir "$D" "$@"
}
active() { readlink "$D/argos-agent.jar"; }
digest_dir() { find "$1" -type f | LC_ALL=C sort | while IFS= read -r f; do printf '%s ' "$f"; cksum <"$f"; done; }
fresh() { rm -rf "$ROOT/opt"; : >"$FAKE_JAVA_LOG"; }

# --- usage errors: exit 2, nothing written --------------------------------------------------------
fresh
nothing() { [ ! -e "$ROOT/opt" ] || { find "$ROOT/opt"; return 1; }; }
refused() { # refused <description> <message> <arguments...>
  d=$1
  m=$2
  shift 2
  expect_exit 2 "T-BLD-044 usage: $d: exit 2" inst "$T1" "$@"
  output_has "$m" "T-BLD-044 usage: $d: the message names it"
  check "T-BLD-044 usage: $d: nothing written" nothing
}
refused "a new installation without options" "give --user"
refused "without --app and --server" "a new installation in $D needs: --app --server" --user "$APP_USER"
refused "the token as an argument" "the token is not taken as an argument" --app order-api --user "$APP_USER" --server argos.example.test:9100 --token "$TOKEN"
refused "an application name with a space" "--app: 1 to 64 characters" --app "order api" --user "$APP_USER" --server argos.example.test:9100
refused "a URL as server" "--server must be HOST:PORT" --app order-api --user "$APP_USER" --server https://argos.example.test
refused "port 0" "the port must be a number from 1 to 65535" --app order-api --user "$APP_USER" --server argos.example.test:0
refused "a relative --dir" "--dir must be an absolute path" --app order-api --user "$APP_USER" --server argos.example.test --dir opt/argos-agent
refused "an unknown user" "the user 'nobody-here' does not exist" --app order-api --user nobody-here --server argos.example.test
refused "root as the user" "--user root: give the user that runs the application" --app order-api --user root --server argos.example.test
refused "no token on standard input" "no agent token" --app order-api --user "$APP_USER" --server argos.example.test
bad_token() { printf 'argos_short\n' | sh "$T1/install.sh" --dir "$D" --app order-api --user "$APP_USER" --server argos.example.test; }
expect_exit 2 "T-BLD-044 usage: a malformed token on standard input: exit 2" bad_token
output_has "this is not an agent token" "T-BLD-044 usage: a malformed token: the message names it"
output_lacks "argos_short" "T-BLD-044 usage: a malformed token is not echoed"
check "T-BLD-044 usage: a malformed token: nothing written" nothing
if command -v runuser >/dev/null 2>&1; then
  expect_exit 2 "T-BLD-044 usage: not root: exit 2" runuser -u "$APP_USER" -- sh "$T1/install.sh" --dir "$D" --app a --user "$APP_USER" --server h
  output_has "run it as root" "T-BLD-044 usage: not root: the message names it"
fi
expect_exit 2 "T-BLD-044 usage: --status without an installation: exit 2" inst "$T1" --status
expect_exit 0 "T-BLD-044 usage: --help exits 0" inst "$T1" --help
output_has "Usage: sudo ./install.sh --app NAME --user USER --server HOST[:PORT]" "T-BLD-044 usage: --help shows the usage"

# --- a new installation ---------------------------------------------------------------------------
fresh
expect_exit 0 "T-BLD-044 install: a new installation with the token on standard input exits 0" \
  inst_token "$TOKEN" "$T1" --app order-api --user "$APP_USER" --server argos.example.test
cp "$LAST" /tmp/install1.out
output_has "-javaagent:$D/argos-agent.jar=config=$D/argos-agent.yml" "T-BLD-044 install: the -javaagent line is printed"
output_has "Jenkinsfile:    sh 'java -javaagent:$D/argos-agent.jar=config=$D/argos-agent.yml -jar app.jar'" "T-BLD-044 install: the Jenkinsfile hint"
output_has 'CATALINA_OPTS="$CATALINA_OPTS -javaagent:' "T-BLD-044 install: the Tomcat setenv.sh hint"
output_has 'Environment="JAVA_TOOL_OPTIONS=-javaagent:' "T-BLD-044 install: the systemd hint"
output_has "Pre-flight check as $APP_USER" "T-BLD-044 install: the pre-flight check runs"
output_has "1   config      PASS" "T-BLD-044 install: the check result is shown"
no_token_out() { ! grep -qF "$TOKEN" /tmp/install1.out; }
check "T-BLD-044 install: the token is not in the output" no_token_out
layout() {
  [ "$(mode_of "$D")" = drwxr-x--- ] || { echo "DIR $(mode_of "$D")"; return 1; }
  [ "$(mode_of "$D/logs")" = drwx------ ] || { echo "logs $(mode_of "$D/logs")"; return 1; }
  [ "$(mode_of "$D/argos-agent.yml")" = -rw-r----- ] || { echo "yml $(mode_of "$D/argos-agent.yml")"; return 1; }
  [ "$(mode_of "$D/token")" = -rw------- ] || { echo "token $(mode_of "$D/token")"; return 1; }
  [ "$(mode_of "$D/versions/0.1.0/argos-agent.jar")" = -rw-r--r-- ] || { echo "jar $(mode_of "$D/versions/0.1.0/argos-agent.jar")"; return 1; }
  for f in "$D" "$D/logs" "$D/argos-agent.yml" "$D/token" "$D/versions" "$D/versions/0.1.0/argos-agent.jar"; do
    [ "$(owner_of "$f")" = "$APP_UID" ] || { echo "$f belongs to $(owner_of "$f")"; return 1; }
  done
  [ "$(mode_of "$ROOT/opt")" = drwxr-xr-x ] || { echo "/opt created as $(mode_of "$ROOT/opt")"; return 1; }
}
check "T-BLD-044 install: DIR 0750, logs 0700, argos-agent.yml 0640, token 0600, jar 0644, owned by the user" layout
token_content() { [ "$(first_line "$D/token")" = "$TOKEN" ]; }
check "T-BLD-044 install: the token file holds the token" token_content
link_ok() { [ -L "$D/argos-agent.jar" ] && [ "$(active)" = versions/0.1.0/argos-agent.jar ] && cmp -s "$D/argos-agent.jar" "$T1/argos-agent-0.1.0.jar"; }
check "T-BLD-044 install: argos-agent.jar is a link to versions/0.1.0/argos-agent.jar" link_ok
cat >/tmp/expected.yml <<EOF
server:
  address: "argos.example.test:9100"
  token-file: "$D/token"
app:
  name: "order-api"
  env: "prod"
log:
  dir: "$D/logs"
EOF
yml_ok() { grep -v '^#' "$D/argos-agent.yml" | cmp -s - /tmp/expected.yml || { diff /tmp/expected.yml "$D/argos-agent.yml"; return 1; }; }
check "T-BLD-044 install: argos-agent.yml has server, app (env prod by default) and log with two-space indentation" yml_ok
no_tabs() { ! grep -q "$(printf '\t')" "$D/argos-agent.yml"; }
check "T-BLD-044 install: argos-agent.yml has no tab" no_tabs
check_as_user() { grep -q "^-jar $D/argos-agent.jar --check --config $D/argos-agent.yml uid=$APP_UID\$" "$FAKE_JAVA_LOG" || { cat "$FAKE_JAVA_LOG"; return 1; }; }
check "T-BLD-044 install: java -jar argos-agent.jar --check --config argos-agent.yml ran as the user" check_as_user

# --- the same command again -----------------------------------------------------------------------
digest_dir "$D" >/tmp/d.before
: >"$FAKE_JAVA_LOG"
expect_exit 0 "T-BLD-044 re-run: the same tarball again exits 0 without asking for the token" inst "$T1"
output_has "active version: 0.1.0 (unchanged)" "T-BLD-044 re-run: the active version is unchanged"
output_has "token: $D/token kept" "T-BLD-044 re-run: the token is kept"
same_dir() { digest_dir "$D" | cmp -s - /tmp/d.before || { digest_dir "$D" | diff /tmp/d.before -; return 1; }; }
check "T-BLD-044 re-run: no file changed" same_dir

# --- the same command again where cmp is missing (Rocky Linux 9 minimal has no diffutils) ---------
# A PATH of links to every tool except cmp: install.sh must still see that the jar is installed.
mkdir -p /tmp/nocmp-bin
for d in /usr/local/sbin /usr/local/bin /usr/sbin /usr/bin /sbin /bin; do
  [ -d "$d" ] || continue
  for f in "$d"/*; do
    b=${f##*/}
    [ "$b" = cmp ] && continue
    [ -e "/tmp/nocmp-bin/$b" ] || ln -s "$f" "/tmp/nocmp-bin/$b"
  done
done
saved_path=$PATH
PATH=/tmp/fake-bin:/tmp/nocmp-bin
export PATH
expect_exit 0 "T-BLD-044 re-run without cmp: the same tarball again exits 0" inst "$T1"
PATH=$saved_path
export PATH
output_has "active version: 0.1.0 (unchanged)" "T-BLD-044 re-run without cmp: the active version is unchanged"
check "T-BLD-044 re-run without cmp: no file changed (no second slot of the same jar)" same_dir

# --- argos-agent.yml is never overwritten ---------------------------------------------------------
printf '# edited by the operator\n' >>"$D/argos-agent.yml"
cp "$D/argos-agent.yml" /tmp/edited.yml
expect_exit 0 "T-BLD-044 yml: a re-run with other --app, --env and --server exits 0" \
  inst "$T1" --app billing --env staging --server other.example.test:9200
output_has "argos-agent.yml exists and is kept" "T-BLD-044 yml: the kept file is named"
yml_kept() { cmp -s "$D/argos-agent.yml" /tmp/edited.yml; }
check "T-BLD-044 yml: the edited argos-agent.yml is unchanged" yml_kept

# --- a token readable by others is corrected; --token-file replaces it ----------------------------
chmod 0644 "$D/token"
chown 0:0 "$D/token"
expect_exit 0 "T-BLD-044 token: a re-run with a 0644 root-owned token exits 0" inst "$T1"
output_has "its mode and owner corrected to 0600 $APP_USER" "T-BLD-044 token: the correction is named"
token_fixed() { [ "$(mode_of "$D/token")" = -rw------- ] && [ "$(owner_of "$D/token")" = "$APP_UID" ]; }
check "T-BLD-044 token: the token is 0600 and belongs to the user again" token_fixed
(umask 077 && printf '%s\n' "$OTHER_TOKEN" >/tmp/token.in)
expect_exit 0 "T-BLD-044 token: --token-file replaces the token" inst "$T1" --token-file /tmp/token.in
token_replaced() { [ "$(first_line "$D/token")" = "$OTHER_TOKEN" ] && token_fixed; }
check "T-BLD-044 token: the new token is in place, 0600, owned by the user" token_replaced
printf 'not-a-token\n' >/tmp/bad.token
expect_exit 2 "T-BLD-044 token: a --token-file without an agent token exits 2" inst "$T1" --token-file /tmp/bad.token
check "T-BLD-044 token: the token is unchanged after the refusal" token_replaced

# --- upgrades: versions/<version>/, link switched, the jar of a running JVM never touched -----------
expect_exit 0 "T-BLD-044 upgrade: install.sh of 0.2.0 without options upgrades (exit 0)" inst "$T2"
output_has "active version: 0.1.0 -> 0.2.0" "T-BLD-044 upgrade: the switch is named"
output_has "applies at the next restart of each application" "T-BLD-044 upgrade: the restart rule is printed"
up2() { [ "$(active)" = versions/0.2.0/argos-agent.jar ] && cmp -s "$D/versions/0.1.0/argos-agent.jar" "$T1/argos-agent-0.1.0.jar"; }
check "T-BLD-044 upgrade: the link points to 0.2.0, 0.1.0 is still installed" up2
check "T-BLD-044 upgrade: argos-agent.yml is kept" yml_kept
check "T-BLD-044 upgrade: the token is kept" token_replaced

# A JVM that runs the agent: a shell with -javaagent:<D>/... on its command line that holds the
# active jar (0.2.0) open through the link, as a JVM does.
sh -c "exec 3<'$D/argos-agent.jar'; while :; do sleep 1; done" fake-jvm "-javaagent:$D/argos-agent.jar=config=$D/argos-agent.yml" &
JVM_PID=$!
sleep 1
inode_before=$(ls -i "$D/versions/0.2.0/argos-agent.jar" | awk '{ print $1 }')
expect_exit 0 "T-BLD-044 upgrade: 0.3.0 while a JVM runs 0.2.0 (exit 0)" inst "$T3"
output_has "pid $JVM_PID (user root): 0.2.0; restart it to use 0.3.0" "T-BLD-044 upgrade: the JVM that runs the older version is named"
jar_untouched() {
  [ "$(ls -i "$D/versions/0.2.0/argos-agent.jar" | awk '{ print $1 }')" = "$inode_before" ] || return 1
  cmp -s "$D/versions/0.2.0/argos-agent.jar" "$T2/argos-agent-0.2.0.jar"
}
check "T-BLD-044 upgrade: the jar the JVM has open is neither rewritten nor replaced (same inode and content)" jar_untouched
# The shell that starts the JVM (a Jenkins sh step, a wrapper script) names -javaagent on its own
# command line but is no JVM: it holds no agent jar and maps no libjvm.so, so it is not listed.
sh -c "while :; do sleep 1; done" fake-launcher "java -javaagent:$D/argos-agent.jar=config=$D/argos-agent.yml -jar app.jar" &
LAUNCHER_PID=$!
sleep 1
expect_exit 0 "T-BLD-044 status: --status exits 0" inst "$T3" --status
output_has "active: 0.3.0" "T-BLD-044 status: the active version"
output_has "installed (newest first): 0.3.0 0.2.0 0.1.0" "T-BLD-044 status: the installed versions"
output_has "pid $JVM_PID (user root): 0.2.0; restart it to use 0.3.0" "T-BLD-044 status: the JVM on the older version"
output_lacks "pid $LAUNCHER_PID " "T-BLD-044 status: the launching shell (option on its command line, no jar, no libjvm.so) is not listed as a JVM"
kill "$LAUNCHER_PID" 2>/dev/null
wait "$LAUNCHER_PID" 2>/dev/null

expect_exit 0 "T-BLD-044 keep 3: upgrade to 0.4.0 (exit 0)" inst "$T4"
output_has "removed versions/0.1.0" "T-BLD-044 keep 3: the oldest version is removed"
kept3() { [ ! -e "$D/versions/0.1.0" ] && [ -f "$D/versions/0.2.0/argos-agent.jar" ] && [ -f "$D/versions/0.3.0/argos-agent.jar" ]; }
check "T-BLD-044 keep 3: 0.2.0, 0.3.0 and 0.4.0 stay" kept3
expect_exit 0 "T-BLD-044 keep 3: upgrade to 0.5.0 while a JVM runs 0.2.0 (exit 0)" inst "$T5"
output_has "kept versions/0.2.0: a running JVM uses it" "T-BLD-044 keep 3: the version in use is kept"
in_use_kept() { [ -f "$D/versions/0.2.0/argos-agent.jar" ] && jar_untouched; }
check "T-BLD-044 keep 3: the jar in use is still there, unchanged" in_use_kept
kill "$JVM_PID" 2>/dev/null
wait "$JVM_PID" 2>/dev/null

# --- rollback ---------------------------------------------------------------------------------------
expect_exit 0 "T-BLD-044 rollback: --rollback exits 0" inst "$T5" --rollback
output_has "Rolled back: 0.5.0 -> 0.4.0" "T-BLD-044 rollback: to the version installed before the active one"
output_has "applies at the next restart" "T-BLD-044 rollback: the restart rule is printed"
rb1() { [ "$(active)" = versions/0.4.0/argos-agent.jar ] && [ -f "$D/versions/0.5.0/argos-agent.jar" ]; }
check "T-BLD-044 rollback: the link points to 0.4.0, 0.5.0 stays" rb1
check "T-BLD-044 rollback: argos-agent.yml is kept" yml_kept
expect_exit 0 "T-BLD-044 rollback: a second --rollback goes one further back" inst "$T5" --rollback
output_has "Rolled back: 0.4.0 -> 0.2.0" "T-BLD-044 rollback: 0.4.0 -> 0.2.0 (0.3.0 was removed: the 3 kept were 0.2.0 in use, 0.4.0, 0.5.0)"
expect_exit 0 "T-BLD-044 rollback: install.sh of 0.5.0 switches forward again" inst "$T5"
output_has "active version: 0.2.0 -> 0.5.0" "T-BLD-044 rollback: forward to 0.5.0"
expect_exit 0 "T-BLD-044 rebuild: a different jar of the same version (development build) is installed beside it" inst "$T5B"
rebuilt() {
  case $(active) in versions/0.5.0-*/argos-agent.jar) ;; *) echo "link: $(active)"; return 1 ;; esac
  grep -q 'content=release' "$D/versions/0.5.0/argos-agent.jar"
}
check "T-BLD-044 rebuild: versions/0.5.0-<sha> is active, versions/0.5.0 unchanged" rebuilt

# --- check results, --skip-check, CA file ------------------------------------------------------------
fresh
expect_exit 1 "T-BLD-044 check: a FAIL of the pre-flight check exits 1" \
  env FAKE_CHECK_EXIT=1 sh "$T1/install.sh" --dir "$D" --app order-api --user "$APP_USER" --server argos.example.test --token-file /tmp/token.in
output_has "the pre-flight check reported a problem (exit code 1" "T-BLD-044 check: the failure is named"
installed_anyway() { [ -L "$D/argos-agent.jar" ] && [ -f "$D/argos-agent.yml" ] && [ -f "$D/token" ]; }
check "T-BLD-044 check: the files are installed all the same" installed_anyway
: >"$FAKE_JAVA_LOG"
expect_exit 0 "T-BLD-044 check: --skip-check exits 0" inst "$T1" --skip-check
no_java() { [ ! -s "$FAKE_JAVA_LOG" ]; }
check "T-BLD-044 check: --skip-check runs no java" no_java
expect_exit 2 "T-BLD-044 check: --java with a missing program exits 2" inst "$T1" --java /nonexistent/java

fresh
printf -- '-----BEGIN CERTIFICATE-----\nMIIBfake\n-----END CERTIFICATE-----\n' >/tmp/ca.pem
expect_exit 0 "T-BLD-044 CA: --ca-file is copied and named in a new argos-agent.yml" \
  sh "$T1/install.sh" --dir "$D" --app order-api --env staging --user "$APP_USER" --server 192.0.2.10:9100 --ca-file /tmp/ca.pem --token-file /tmp/token.in
ca_ok() {
  cmp -s /tmp/ca.pem "$D/argos-ca.crt" && [ "$(mode_of "$D/argos-ca.crt")" = -rw-r--r-- ] || return 1
  grep -qx '  tls:' "$D/argos-agent.yml" && grep -qx "    ca-file: \"$D/argos-ca.crt\"" "$D/argos-agent.yml" \
    && grep -qx '  env: "staging"' "$D/argos-agent.yml" && grep -qx '  address: "192.0.2.10:9100"' "$D/argos-agent.yml"
}
check "T-BLD-044 CA: argos-ca.crt 0644 and server.tls.ca-file, env and address in argos-agent.yml" ca_ok

# --- --plaintext: a collector without TLS (an evaluation or demo server) -----------------------------
fresh
expect_exit 2 "T-BLD-044 plaintext: --plaintext with --ca-file exits 2" \
  sh "$T1/install.sh" --dir "$D" --app order-api --user "$APP_USER" --server 192.0.2.10:9100 --plaintext --ca-file /tmp/ca.pem --token-file /tmp/token.in
check "T-BLD-044 plaintext: nothing installed when --plaintext and --ca-file meet" sh -c "[ ! -e $D/argos-agent.yml ]"
fresh
expect_exit 0 "T-BLD-044 plaintext: --plaintext writes a new argos-agent.yml" \
  sh "$T1/install.sh" --dir "$D" --app order-api --user "$APP_USER" --server 192.0.2.10:9100 --plaintext --token-file /tmp/token.in
output_has "the agent sends its data unencrypted" "T-BLD-044 plaintext: the warning names unencrypted data"
plain_ok() {
  grep -qx "  tls: false" "$D/argos-agent.yml" && ! grep -q "ca-file" "$D/argos-agent.yml" && [ ! -e "$D/argos-ca.crt" ]
}
check "T-BLD-044 plaintext: server.tls: false, no CA file" plain_ok

# --- a jar installed by hand (docs before install.sh) moves under versions/ -------------------------
fresh
mkdir -p "$D/logs"
cp "$T1/argos-agent-0.1.0.jar" "$D/argos-agent.jar"
printf 'server:\n  address: argos.example.test:9100\n  token-file: %s/token\napp:\n  name: order-api\n  env: prod\n' "$D" >"$D/argos-agent.yml"
printf '%s\n' "$TOKEN" >"$D/token"
chmod 0644 "$D/token"
chown -R "$APP_USER" "$D"
legacy_inode=$(ls -i "$D/argos-agent.jar" | awk '{ print $1 }')
expect_exit 0 "T-BLD-044 manual layout: install.sh of 0.2.0 over a jar installed by hand exits 0" inst "$T2"
output_has "moved the jar installed by hand to versions/0.1.0/" "T-BLD-044 manual layout: the move is named"
moved() {
  [ "$(ls -i "$D/versions/0.1.0/argos-agent.jar" | awk '{ print $1 }')" = "$legacy_inode" ] || { echo "not moved by rename"; return 1; }
  [ "$(active)" = versions/0.2.0/argos-agent.jar ] && token_fixed
}
check "T-BLD-044 manual layout: the old jar moved by rename (same inode), link to 0.2.0, token 0600" moved
expect_exit 0 "T-BLD-044 manual layout: --rollback returns to the jar installed by hand" inst "$T2" --rollback
back_to_manual() { [ "$(active)" = versions/0.1.0/argos-agent.jar ]; }
check "T-BLD-044 manual layout: the link points to versions/0.1.0" back_to_manual
expect_exit 1 "T-BLD-044 rollback: nothing older than the oldest version exits 1" inst "$T2" --rollback
output_has "no version installed before 0.1.0" "T-BLD-044 rollback: the reason is named"

# --- --jar-sha256: the jar is the one the server states (T-SV-743, ADR-0011 C-339 (7)) --------------
fresh
SUM1=$(sha256sum "$T1/argos-agent-0.1.0.jar" | cut -d ' ' -f 1)
SUM2=$(sha256sum "$T2/argos-agent-0.2.0.jar" | cut -d ' ' -f 1)
expect_exit 2 "T-SV-743 sha256: a value that is not 64 hexadecimal digits exits 2" \
  sh "$T1/install.sh" --dir "$D" --app order-api --user "$APP_USER" --server argos.example.test --token-file /tmp/token.in --jar-sha256 abc123
output_has "--jar-sha256 must be 64 hexadecimal digits" "T-SV-743 sha256: the malformed value is named"
check "T-SV-743 sha256: nothing written after a malformed value" nothing
expect_exit 1 "T-SV-743 sha256: a jar that differs from --jar-sha256 exits 1" \
  sh "$T1/install.sh" --dir "$D" --app order-api --user "$APP_USER" --server argos.example.test --token-file /tmp/token.in --jar-sha256 "$SUM2"
output_has "not $SUM2 (--jar-sha256)" "T-SV-743 sha256: the mismatch names both values"
output_has "nothing was changed" "T-SV-743 sha256: the message says nothing was changed"
check "T-SV-743 sha256: nothing written after a mismatch" nothing
UPPER1=$(printf '%s' "$SUM1" | tr 'a-f' 'A-F')
expect_exit 0 "T-SV-743 sha256: the matching value (any case) installs" \
  sh "$T1/install.sh" --dir "$D" --app order-api --user "$APP_USER" --server argos.example.test --token-file /tmp/token.in --jar-sha256 "$UPPER1"
output_has "the jar matches --jar-sha256" "T-SV-743 sha256: the match is reported"
sha_installed() { [ "$(active)" = versions/0.1.0/argos-agent.jar ]; }
check "T-SV-743 sha256: the verified jar is active" sha_installed
printf 'version=0.2.0\ncontent=tampered\n' >"$T2/argos-agent-0.2.0.jar"
before_upgrade=$(digest_dir "$D")
expect_exit 1 "T-SV-743 sha256: an upgrade with a tampered jar exits 1" inst "$T2" --jar-sha256 "$SUM2"
upgrade_refused() { [ "$(digest_dir "$D")" = "$before_upgrade" ] && [ "$(active)" = versions/0.1.0/argos-agent.jar ]; }
check "T-SV-743 sha256: the refused upgrade changed no file and kept 0.1.0 active" upgrade_refused
expect_exit 2 "T-SV-743 sha256: --jar-sha256 with --status exits 2" inst "$T1" --status --jar-sha256 "$SUM1"

finish

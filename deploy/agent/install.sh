#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
#
# install.sh: installs, upgrades and rolls back the Argos Java agent on a Linux application host
# (docs/17 section 6.2, ADR-0010 C-273). It ships in argos-agent.tar.gz, which the Argos server
# serves at https://<argos host>/downloads/argos-agent.tar.gz, next to argos-agent-<version>.jar.
#
# Usage: sudo ./install.sh --app NAME --user USER --server HOST[:PORT] [options]   a new installation
#        sudo ./install.sh [--dir DIR]       an installed agent: the new version of this tarball
#                                            (argos-agent.yml and the token are kept)
#        sudo ./install.sh --status [--dir DIR]
#        sudo ./install.sh --rollback [--dir DIR]
#   --app NAME          application name (app.name): 1 to 64 characters A-Z a-z 0-9 . _ -
#   --env ENV           environment (app.env), 1 to 32 characters A-Z a-z 0-9 . _ - (default prod)
#   --user USER         the user that runs the application; the agent's files belong to it
#                       (default: the owner of an existing DIR)
#   --server HOST:PORT  the gRPC address of the Argos server (server.address; port 9100 when left
#                       out). It must be a name of the server certificate
#   --dir DIR           installation directory (default /opt/argos-agent)
#   --ca-file FILE      PEM certificate(s) of the CA that issued the server certificate, when the
#                       application's JVM does not trust it (copied to DIR/argos-ca.crt)
#   --plaintext         evaluation or demo servers whose collector runs without TLS only: writes
#                       server.tls: false (the data crosses the network unencrypted; not with --ca-file)
#   --token-file FILE   copy the agent token from this file. Without it a new installation asks for
#                       the token (hidden input; or one line on standard input). The token is never
#                       taken as an argument (it would show in the process list and the history)
#   --java PATH         the java that runs the pre-flight check (default: java on the PATH)
#   --skip-check        do not run the pre-flight check (java -jar argos-agent.jar --check)
#   --jar FILE          install this agent jar (argos-agent-<version>.jar) instead of the one of
#                       this tarball
#   --jar-sha256 HEX    install the jar only when its SHA-256 is HEX (64 hexadecimal digits): the
#                       value 'Install the agent' of the Argos UI shows (GET /api/v1/about,
#                       agent_download.jar_sha256). A jar that differs stops before any change
#   --status            show the installed and the active version and the JVMs that run the agent
#   --rollback          switch to the version that was installed before the active one
#   -h, --help          show this text
#
# Layout of DIR: argos-agent.jar is a symbolic link to versions/<version>/argos-agent.jar, replaced
# atomically (rename) on an upgrade or a rollback; a jar that a JVM has open is never written or
# deleted, so running applications keep their version until their next restart. argos-agent.yml
# (0640) is written only when it does not exist; token (0600), argos-ca.crt (0644), logs/ (0700),
# versions/ (the last 3 versions, and any version a running JVM uses). DIR is 0750; everything
# belongs to the application's user.
#
# Exit codes: 0 done; 1 a step failed, or the pre-flight check reported FAIL (the files are in
# place: fix the cause and run the same command again), or the jar does not match --jar-sha256
# (nothing was changed); 2 usage error or missing prerequisite (nothing was changed).
set -eu
umask 077

prog=install.sh
here=$(cd "$(dirname "$0")" && pwd)

# The version of this tarball, written by the build (:agent:agent-dist:agentTarball).
AGENT_VERSION='@ARGOS_AGENT_VERSION@'
KEEP_VERSIONS=3
DEFAULT_DIR=/opt/argos-agent

die() {
  code=$1
  shift
  printf '%s: %s\n' "$prog" "$*" >&2
  exit "$code"
}
warn() { printf '%s: WARNING: %s\n' "$prog" "$*" >&2; }
note() { printf '  %s\n' "$*"; }
usage() { sed -n '/^# Usage:/,/^# Exit codes:/p' "$0" | sed -e '$d' -e 's/^# \{0,1\}//'; }
abs_path() {
  case $1 in
    /*) printf '%s' "$1" ;;
    *) printf '%s/%s' "$(pwd)" "$1" ;;
  esac
}

# ---------------------------------------------------------------------------------------------
# Options

mode=install
app=
env=
user=
server=
dir=
ca_file=
plaintext=false
token_file=
java=
skip_check=false
jar=
jar_sha256=

need_value() { [ "$2" -ge 2 ] || die 2 "$1 needs a value (see --help)"; }
while [ $# -gt 0 ]; do
  case $1 in
    --app) need_value "$1" $#; app=$2; shift 2 ;;
    --app=*) app=${1#*=}; shift ;;
    --env) need_value "$1" $#; env=$2; shift 2 ;;
    --env=*) env=${1#*=}; shift ;;
    --user) need_value "$1" $#; user=$2; shift 2 ;;
    --user=*) user=${1#*=}; shift ;;
    --server) need_value "$1" $#; server=$2; shift 2 ;;
    --server=*) server=${1#*=}; shift ;;
    --dir) need_value "$1" $#; dir=$2; shift 2 ;;
    --dir=*) dir=${1#*=}; shift ;;
    --ca-file) need_value "$1" $#; ca_file=$(abs_path "$2"); shift 2 ;;
    --ca-file=*) ca_file=$(abs_path "${1#*=}"); shift ;;
    --token-file) need_value "$1" $#; token_file=$(abs_path "$2"); shift 2 ;;
    --token-file=*) token_file=$(abs_path "${1#*=}"); shift ;;
    --token | --token=*)
      die 2 "the token is not taken as an argument (it would show in the process list and the shell history): run without it to be asked, or give --token-file FILE"
      ;;
    --java) need_value "$1" $#; java=$2; shift 2 ;;
    --java=*) java=${1#*=}; shift ;;
    --skip-check) skip_check=true; shift ;;
    --plaintext) plaintext=true; shift ;;
    --jar) need_value "$1" $#; jar=$(abs_path "$2"); shift 2 ;;
    --jar=*) jar=$(abs_path "${1#*=}"); shift ;;
    --jar-sha256) need_value "$1" $#; jar_sha256=$2; shift 2 ;;
    --jar-sha256=*) jar_sha256=${1#*=}; shift ;;
    --status) mode=status; shift ;;
    --rollback) mode=rollback; shift ;;
    -h | --help) usage; exit 0 ;;
    *) die 2 "unknown option: $1 (see --help)" ;;
  esac
done

[ -n "$dir" ] || dir=$DEFAULT_DIR
if [ -n "$jar_sha256" ]; then
  case $jar_sha256 in
    *[!0-9A-Fa-f]*) die 2 "--jar-sha256 must be 64 hexadecimal digits (the SHA-256 the Argos UI shows)" ;;
  esac
  [ "${#jar_sha256}" -eq 64 ] || die 2 "--jar-sha256 must be 64 hexadecimal digits (the SHA-256 the Argos UI shows)"
  jar_sha256=$(printf '%s' "$jar_sha256" | tr 'A-F' 'a-f')
  [ "$mode" = install ] || die 2 "--jar-sha256 belongs to an installation or an upgrade, not to --$mode"
fi
case $dir in
  /*) ;;
  *) die 2 "--dir must be an absolute path (now '$dir')" ;;
esac
dir=${dir%/}
case $dir in
  '' | *[!A-Za-z0-9._/-]* | *//* | */./* | */../* | */. | */..) die 2 "--dir: letters, digits and . _ - / only, without . or .. parts (now '$dir')" ;;
esac
case $app in
  '') ;;
  *[!A-Za-z0-9._-]*) die 2 "--app: 1 to 64 characters A-Z a-z 0-9 . _ - (the agent's app.name)" ;;
  *) [ "${#app}" -le 64 ] || die 2 "--app: at most 64 characters" ;;
esac
case $env in
  '') ;;
  *[!A-Za-z0-9._-]*) die 2 "--env: 1 to 32 characters A-Z a-z 0-9 . _ - (the agent's app.env)" ;;
  *) [ "${#env}" -le 32 ] || die 2 "--env: at most 32 characters" ;;
esac
if [ -n "$server" ]; then
  case $server in
    */* | *@*) die 2 "--server must be HOST:PORT, for example argos.example.com:9100 (no scheme, no path)" ;;
    \[*\]:*) host=${server%]:*}]; port=${server##*]:} ;;
    \[*\]) host=$server; port= ;;
    *:*:*) die 2 "--server: write an IPv6 address in brackets, [2001:db8::1]:9100" ;;
    *:*) host=${server%:*}; port=${server##*:} ;;
    *) host=$server; port= ;;
  esac
  case $host in
    \[*\]) case $host in *[!0-9A-Fa-f:.\[\]]*) die 2 "--server: '$host' is not an IPv6 address" ;; esac ;;
    '' | *[!A-Za-z0-9.-]* | -* | .*) die 2 "--server must be HOST:PORT, for example argos.example.com:9100 (no scheme, no path)" ;;
  esac
  [ -n "$port" ] || port=9100
  case $port in '' | *[!0-9]* | 0*) die 2 "--server: the port must be a number from 1 to 65535" ;; esac
  [ "$port" -le 65535 ] || die 2 "--server: the port must be a number from 1 to 65535"
  server="$host:$port"
fi

# ---------------------------------------------------------------------------------------------
# Helpers

# shellcheck disable=SC2012 # ls of one known path: POSIX has no portable stat format
mode_of() { ls -ld "$1" | cut -c1-10; }
# shellcheck disable=SC2012
owner_name_of() { ls -ld "$1" | awk '{ print $3 }'; }

yml=$dir/argos-agent.yml
link=$dir/argos-agent.jar
vdir=$dir/versions
history=$vdir/.history

# active_slot: the versions/<slot> the link points to; empty without one.
active_slot() {
  [ -L "$link" ] || return 0
  t=$(readlink "$link" 2>/dev/null || true)
  case $t in
    versions/*/argos-agent.jar) t=${t#versions/}; printf '%s' "${t%/argos-agent.jar}" ;;
    "$vdir"/*/argos-agent.jar) t=${t#"$vdir"/}; printf '%s' "${t%/argos-agent.jar}" ;;
  esac
}

# history_list: the installed slots, oldest first (only those whose jar still exists).
history_list() {
  [ -f "$history" ] || return 0
  while IFS= read -r s; do
    [ -n "$s" ] && [ -f "$vdir/$s/argos-agent.jar" ] && printf '%s\n' "$s"
  done <"$history"
}

# history_add <slot>: moves the slot to the end of the history (the newest).
history_add() {
  {
    history_list | grep -vxF -- "$1" || true
    printf '%s\n' "$1"
  } >"$history.tmp.$$"
  mv -f "$history.tmp.$$" "$history"
}

# running_jvms: one "<pid> <user> <slot or unknown>" line per JVM whose command line or
# JAVA_TOOL_OPTIONS names -javaagent:<DIR>/; the slot is the versions/<slot>/argos-agent.jar it
# has open. A process that holds no agent jar and maps no libjvm.so is not a JVM (the shell of a
# Jenkins sh step or a wrapper script that names the option on its own command line) and is not
# listed. A process that ends while it is read is skipped silently. Nothing without /proc.
running_jvms() {
  [ -d /proc ] || return 0
  for p in /proc/[0-9]*; do
    pid=${p#/proc/}
    [ "$pid" != "$$" ] || continue
    found=false
    # 2>/dev/null before the input redirection: the shell opens the file, and a process that
    # ended since the glob must not print "No such file or directory".
    if tr '\0' '\n' 2>/dev/null <"$p/cmdline" | grep -qF -- "-javaagent:$dir/"; then
      found=true
    elif tr '\0' '\n' 2>/dev/null <"$p/environ" | grep -qF -- "-javaagent:$dir/"; then
      found=true
    fi
    $found || continue
    slot=unknown
    for fd in "$p"/fd/*; do
      t=$(readlink "$fd" 2>/dev/null || true)
      case $t in
        "$vdir"/*/argos-agent.jar*)
          t=${t#"$vdir"/}
          slot=${t%%/*}
          break
          ;;
      esac
    done
    if [ "$slot" = unknown ]; then
      grep -q 'libjvm\.so' "$p/maps" 2>/dev/null || continue
    fi
    printf '%s %s %s\n' "$pid" "$(owner_name_of "$p" 2>/dev/null || echo '?')" "$slot"
  done
}

# run_as_user <command...>: as the application's user (runuser, else su with /bin/sh).
run_as_user() {
  if command -v runuser >/dev/null 2>&1; then
    runuser -u "$user" -- "$@"
  elif command -v su >/dev/null 2>&1; then
    quoted=
    for a in "$@"; do
      quoted="$quoted '$(printf '%s' "$a" | sed "s/'/'\\\\''/g")'"
    done
    su -s /bin/sh "$user" -c "$quoted"
  else
    return 127
  fi
}

# switch_to <slot>: argos-agent.jar -> versions/<slot>/argos-agent.jar by rename(2) of a new link
# (atomic; the jar a running JVM has open is not touched).
switch_to() {
  tmp_link="$dir/.argos-agent.jar.new.$$"
  rm -f "$tmp_link"
  ln -s "versions/$1/argos-agent.jar" "$tmp_link"
  chown -h "$user:$group" "$tmp_link" 2>/dev/null || true
  mv -f "$tmp_link" "$link"
}

print_jvms() { # print_jvms <active slot>
  jvms=$(running_jvms)
  if [ -z "$jvms" ]; then
    note "running JVMs with this agent: none found$( [ -d /proc ] || printf ' (no /proc)')"
    return 0
  fi
  note "running JVMs with this agent:"
  printf '%s\n' "$jvms" | while read -r pid owner slot; do
    if [ "$slot" = "$1" ]; then
      note "  pid $pid (user $owner): $slot"
    else
      note "  pid $pid (user $owner): $slot; restart it to use $1"
    fi
  done
}

javaagent_line() { printf '%s' "-javaagent:$link=config=$yml"; }

print_hints() {
  ja=$(javaagent_line)
  cat <<EOF

Add this JVM option to the application (a running JVM keeps its agent until it restarts):

  $ja

  java -jar:      java $ja -jar app.jar
  Jenkinsfile:    sh 'java $ja -jar app.jar'
                  (or in environment { JAVA_TOOL_OPTIONS = '$ja' } of the stage that starts it)
  Tomcat:         in \$CATALINA_BASE/bin/setenv.sh:
                    CATALINA_OPTS="\$CATALINA_OPTS $ja"
  systemd:        sudo systemctl edit <unit>, then:
                    [Service]
                    Environment="JAVA_TOOL_OPTIONS=$ja"
                  and sudo systemctl restart <unit>
EOF
}

# ---------------------------------------------------------------------------------------------
# Prerequisites shared by every mode

[ "$(uname -s)" = Linux ] || die 2 "this script installs on Linux (found $(uname -s)); see docs/install/agent.md for other systems"
[ "$(id -u)" = 0 ] || die 2 "run it as root: sudo ./$prog (the files are given to the application's user)"

# ---------------------------------------------------------------------------------------------
# --status

if [ "$mode" = status ]; then
  [ -d "$vdir" ] || [ -e "$link" ] || die 2 "no agent installed in $dir (give --dir if it is elsewhere)"
  active=$(active_slot)
  printf 'Argos agent in %s\n' "$dir"
  if [ -n "$active" ]; then
    note "active: $active ($link -> versions/$active/argos-agent.jar; applies at the next start of a JVM)"
  elif [ -f "$link" ]; then
    note "active: $link is a regular file (installed by hand); run $prog to move it under versions/"
  else
    note "active: none"
  fi
  installed=$(history_list | awk '{ a[NR] = $0 } END { for (i = NR; i >= 1; i--) print a[i] }' | tr '\n' ' ' | sed 's/ *$//')
  note "installed (newest first): ${installed:-none}"
  print_jvms "$active"
  [ ! -f "$yml" ] || note "configuration: $yml ($(mode_of "$yml"))"
  [ ! -f "$dir/token" ] || note "token file: $dir/token ($(mode_of "$dir/token"))"
  exit 0
fi

# ---------------------------------------------------------------------------------------------
# --rollback

if [ "$mode" = rollback ]; then
  active=$(active_slot)
  [ -n "$active" ] || die 2 "no agent installed through versions/ in $dir"
  if [ -z "$user" ]; then
    user=$(owner_name_of "$dir")
  fi
  group=$(id -gn "$user" 2>/dev/null) || die 2 "the user $user does not exist"
  target=$(history_list | awk -v a="$active" '$0 == a { print prev; found = 1; exit } { prev = $0 } END { if (!found) print "" }')
  [ -n "$target" ] || die 1 "no version installed before $active to roll back to ($(history_list | tr '\n' ' ' | sed 's/ *$//'))"
  switch_to "$target"
  printf 'Rolled back: %s -> %s\n' "$active" "$target"
  note "argos-agent.yml and the token are unchanged; $active stays in versions/"
  note "the rollback applies at the next restart of each application"
  print_jvms "$target"
  exit 0
fi

# ---------------------------------------------------------------------------------------------
# install or upgrade: checks first (exit 2, nothing changed)

baked=true
case $AGENT_VERSION in *@*) baked=false ;; esac
if [ -z "$jar" ]; then
  if $baked; then
    jar=$here/argos-agent-$AGENT_VERSION.jar
  else
    set -- "$here"/argos-agent-*.jar
    [ $# -eq 1 ] && [ -f "$1" ] || die 2 "give --jar FILE: no single argos-agent-<version>.jar next to this script"
    jar=$1
  fi
fi
[ -f "$jar" ] && [ -r "$jar" ] || die 2 "the agent jar $jar is missing"
if [ -n "$jar_sha256" ]; then
  # ADR-0011 C-339 (7): the jar must be the one the server states, before anything is changed.
  command -v sha256sum >/dev/null 2>&1 || die 2 "sha256sum is missing (it checks --jar-sha256): install coreutils"
  actual_sha256=$(sha256sum "$jar" | cut -d ' ' -f 1)
  [ "$actual_sha256" = "$jar_sha256" ] \
    || die 1 "the SHA-256 of $jar is $actual_sha256, not $jar_sha256 (--jar-sha256): download it again over HTTPS from your Argos server (nothing was changed)"
  note "the jar matches --jar-sha256"
fi
jar_name=${jar##*/}
case $jar_name in
  argos-agent-*.jar) version=${jar_name#argos-agent-}; version=${version%.jar} ;;
  *)
    if $baked && [ "$jar" = "$here/argos-agent-$AGENT_VERSION.jar" ]; then
      version=$AGENT_VERSION
    else
      die 2 "cannot tell the version of $jar: name it argos-agent-<version>.jar"
    fi
    ;;
esac
case $version in
  '' | [!0-9A-Za-z]* | *[!0-9A-Za-z.+_-]*) die 2 "unexpected agent version '$version' in $jar_name" ;;
esac

configured=false
[ -f "$yml" ] && configured=true
if [ -z "$user" ]; then
  if [ -d "$dir" ]; then
    user=$(owner_name_of "$dir")
    [ "$user" != root ] || die 2 "$dir belongs to root: give --user, the user that runs the application"
  else
    die 2 "give --user, the user that runs the application (a new installation)"
  fi
fi
uid=$(id -u "$user" 2>/dev/null) || die 2 "the user '$user' does not exist on this host"
[ "$uid" != 0 ] || die 2 "--user root: give the user that runs the application, not root"
group=$(id -gn "$user")

if ! $configured; then
  missing=
  [ -n "$app" ] || missing="$missing --app"
  [ -n "$server" ] || missing="$missing --server"
  [ -z "$missing" ] || die 2 "a new installation in $dir needs:$missing (see --help)"
  [ -n "$env" ] || env=prod
else
  if [ -n "$app$server$env" ]; then
    warn "$yml exists and is kept: --app, --env and --server apply to a new file only (edit the file, or move it away to write a new one)"
  fi
fi
if $plaintext && [ -n "$ca_file" ]; then
  die 2 "--plaintext and --ca-file exclude each other: a collector without TLS has no certificate"
fi
if $plaintext && ! $configured; then
  warn "--plaintext: server.tls: false, the agent sends its data unencrypted (evaluation or demo servers only)"
fi
if [ -n "$ca_file" ]; then
  [ -r "$ca_file" ] || die 2 "cannot read --ca-file $ca_file"
  grep -q -- '-----BEGIN CERTIFICATE-----' "$ca_file" || die 2 "--ca-file $ca_file holds no PEM certificate"
fi

token_value=
if [ -n "$token_file" ]; then
  [ -r "$token_file" ] || die 2 "cannot read --token-file $token_file"
  IFS= read -r token_value <"$token_file" || true
elif [ ! -s "$dir/token" ]; then
  if [ -t 0 ]; then
    printf 'Agent token for %s (argos_..., from "token create" or the Administration page; input hidden): ' "${app:-this application}" >&2
    old_stty=$(stty -g 2>/dev/null || true)
    trap '[ -z "$old_stty" ] || stty "$old_stty" 2>/dev/null; exit 130' INT
    stty -echo 2>/dev/null || true
    IFS= read -r token_value || true
    [ -z "$old_stty" ] || stty "$old_stty" 2>/dev/null || true
    trap - INT
    printf '\n' >&2
  else
    IFS= read -r token_value || true
  fi
fi
if [ -n "$token_file" ] || [ ! -s "$dir/token" ]; then
  token_value=$(printf '%s' "$token_value" | tr -d '\r' | sed -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//')
  body=${token_value#argos_}
  case $token_value in
    argos_*) ;;
    '') die 2 "no agent token: type it at the prompt, pipe it on standard input, or give --token-file" ;;
    *) token_value=; die 2 "this is not an agent token (argos_ and 43 characters A-Z a-z 0-9 _ -)" ;;
  esac
  case $body in
    *[!A-Za-z0-9_-]*) token_value=; die 2 "this is not an agent token (argos_ and 43 characters A-Z a-z 0-9 _ -)" ;;
  esac
  [ "${#body}" -eq 43 ] || { token_value=; die 2 "this is not an agent token (argos_ and 43 characters A-Z a-z 0-9 _ -)"; }
fi

java_cmd=
if ! $skip_check; then
  if [ -n "$java" ]; then
    java_cmd=$(command -v "$java" 2>/dev/null || true)
    [ -n "$java_cmd" ] || die 2 "--java $java: not found"
  else
    java_cmd=$(command -v java 2>/dev/null || true)
  fi
fi

# ---------------------------------------------------------------------------------------------
# Changes from here on (exit 1 on a failure)

printf 'Argos agent %s for %s in %s\n' "$version" "$user" "$dir"
parent=${dir%/*}
[ -z "$parent" ] || [ -d "$parent" ] || (umask 022 && mkdir -p "$parent") || die 1 "cannot create $parent"
mkdir -p "$dir" "$dir/logs" "$vdir" || die 1 "cannot create $dir"
chown "$user:$group" "$dir" "$dir/logs" "$vdir"
chmod 0750 "$dir"
chmod 0700 "$dir/logs"
chmod 0755 "$vdir"

previous=$(active_slot)

# A jar installed by hand (a regular file at argos-agent.jar, docs/install/agent.md before this
# script): moved under versions/ by rename, so that a JVM that has it open keeps it.
if [ -f "$link" ] && [ ! -L "$link" ]; then
  legacy=
  if [ -n "$java_cmd" ]; then
    legacy=$("$java_cmd" -jar "$link" --version 2>/dev/null | sed -n 's/^Argos agent \([0-9A-Za-z][0-9A-Za-z.+_-]*\).*$/\1/p' | head -n 1 || true)
  fi
  [ -n "$legacy" ] || legacy=manual-$(date -u '+%Y%m%dT%H%M%SZ')
  [ ! -e "$vdir/$legacy" ] || legacy=$legacy-manual-$(date -u '+%Y%m%dT%H%M%SZ')
  mkdir -p "$vdir/$legacy"
  mv "$link" "$vdir/$legacy/argos-agent.jar" || die 1 "cannot move $link under versions/"
  chown "$user:$group" "$vdir/$legacy" "$vdir/$legacy/argos-agent.jar"
  history_add "$legacy"
  switch_to "$legacy"
  previous=$legacy
  note "moved the jar installed by hand to versions/$legacy/"
fi

# Whether two files have the same bytes. cmp is missing on minimal images (Rocky Linux 9 minimal):
# then the SHA-256 of both decides; with neither tool the files count as different (a new slot).
same_file() {
  if command -v cmp >/dev/null 2>&1; then
    cmp -s "$1" "$2"
    return
  fi
  if command -v sha256sum >/dev/null 2>&1; then
    [ "$(sha256sum <"$1")" = "$(sha256sum <"$2")" ]
    return
  fi
  return 1
}

# The slot of this jar: versions/<version>, or versions/<version>-<sha256 prefix> when a different
# jar of the same version is installed already (a development build). An existing jar is never
# written to.
slot=$version
if [ -f "$vdir/$slot/argos-agent.jar" ] && ! same_file "$jar" "$vdir/$slot/argos-agent.jar"; then
  sum=$(sha256sum "$jar" 2>/dev/null | cut -c1-8 || true)
  [ -n "$sum" ] || sum=$(date -u '+%Y%m%d%H%M%S')
  slot=$version-$sum
fi
if [ -f "$vdir/$slot/argos-agent.jar" ] && same_file "$jar" "$vdir/$slot/argos-agent.jar"; then
  note "versions/$slot/argos-agent.jar is installed already"
else
  mkdir -p "$vdir/$slot"
  tmp_jar="$vdir/$slot/.argos-agent.jar.tmp.$$"
  cp "$jar" "$tmp_jar" || die 1 "cannot copy $jar"
  chmod 0644 "$tmp_jar"
  chown "$user:$group" "$vdir/$slot" "$tmp_jar"
  chmod 0755 "$vdir/$slot"
  mv -f "$tmp_jar" "$vdir/$slot/argos-agent.jar"
  note "installed versions/$slot/argos-agent.jar"
fi
history_add "$slot"
if [ "$previous" = "$slot" ]; then
  note "active version: $slot (unchanged)"
else
  switch_to "$slot"
  if [ -n "$previous" ]; then
    note "active version: $previous -> $slot ($link)"
  else
    note "active version: $slot ($link)"
  fi
fi

if [ -n "$ca_file" ]; then
  tmp_ca="$dir/.argos-ca.crt.tmp.$$"
  cp "$ca_file" "$tmp_ca"
  chmod 0644 "$tmp_ca"
  chown "$user:$group" "$tmp_ca"
  mv -f "$tmp_ca" "$dir/argos-ca.crt"
  note "CA certificate: $dir/argos-ca.crt"
  if $configured && ! grep -q 'ca-file' "$yml"; then
    warn "$yml names no ca-file: add server.tls.ca-file: $dir/argos-ca.crt to it"
  fi
fi

if [ -n "$token_value" ]; then
  tmp_token="$dir/.token.tmp.$$"
  (umask 077 && printf '%s\n' "$token_value" >"$tmp_token")
  token_value=
  chown "$user:$group" "$tmp_token"
  chmod 0600 "$tmp_token"
  mv -f "$tmp_token" "$dir/token"
  note "token: $dir/token (0600, $user)"
else
  if [ "$(mode_of "$dir/token")" != "-rw-------" ] || [ "$(owner_name_of "$dir/token")" != "$user" ]; then
    chown "$user:$group" "$dir/token"
    chmod 0600 "$dir/token"
    note "token: $dir/token kept; its mode and owner corrected to 0600 $user"
  else
    note "token: $dir/token kept"
  fi
fi

if ! $configured; then
  tmp_yml="$dir/.argos-agent.yml.tmp.$$"
  {
    printf '# Argos agent configuration, written by install.sh on %s.\n' "$(date -u '+%Y-%m-%d')"
    printf '# Every key: docs/agent-config.md of Argos; argos-agent.yml.example of the tarball shows more.\n'
    printf 'server:\n'
    printf '  address: "%s"\n' "$server"
    if $plaintext; then
      printf '  tls: false\n'
    elif [ -n "$ca_file" ]; then
      printf '  tls:\n'
      printf '    ca-file: "%s"\n' "$dir/argos-ca.crt"
    fi
    printf '  token-file: "%s"\n' "$dir/token"
    printf 'app:\n'
    printf '  name: "%s"\n' "$app"
    printf '  env: "%s"\n' "$env"
    printf 'log:\n'
    printf '  dir: "%s"\n' "$dir/logs"
  } >"$tmp_yml"
  chmod 0640 "$tmp_yml"
  chown "$user:$group" "$tmp_yml"
  mv -f "$tmp_yml" "$yml"
  note "configuration: $yml (0640)"
else
  note "configuration: $yml kept"
fi

# Keep the last KEEP_VERSIONS versions of the history, the active one and any version a running
# JVM has open; delete the others (their jar is not open, so nothing that runs is affected).
active=$(active_slot)
in_use=$(running_jvms | awk '{ print $3 }' | sort -u | tr '\n' ' ')
total=$(history_list | wc -l | tr -d ' ')
for s in $(history_list); do
  [ "$total" -gt "$KEEP_VERSIONS" ] || break
  [ "$s" != "$active" ] || continue
  case " $in_use " in
    *" $s "*)
      note "kept versions/$s: a running JVM uses it"
      continue
      ;;
  esac
  rm -rf "${vdir:?}/$s"
  total=$((total - 1))
  note "removed versions/$s (more than $KEEP_VERSIONS versions)"
done
history_list >"$history.tmp.$$" && mv -f "$history.tmp.$$" "$history"
chown "$user:$group" "$history" 2>/dev/null || true

check_rc=0
if $skip_check; then
  note "pre-flight check skipped (--skip-check)"
elif [ -z "$java_cmd" ]; then
  warn "java is not on the PATH: the pre-flight check did not run. Run it as $user with the application's java:
  sudo -u $user <java> -jar $link --check --config $yml"
else
  printf '\nPre-flight check as %s (%s -jar %s --check):\n' "$user" "$java_cmd" "$link"
  run_as_user "$java_cmd" -jar "$link" --check --config "$yml" >"$dir/.check.out.$$" 2>&1 </dev/null || check_rc=$?
  sed 's/^/  /' "$dir/.check.out.$$"
  rm -f "$dir/.check.out.$$"
  case $check_rc in
    0) note "pre-flight check: no FAIL" ;;
    *)
      warn "the pre-flight check reported a problem (exit code $check_rc, above). The files are installed;
  fix the cause (address, certificate, token, firewall to port 9100) and run this command again"
      ;;
  esac
fi

print_hints
if [ "$previous" != "$slot" ] && [ -n "$previous" ]; then
  printf '\nThe new version %s applies at the next restart of each application; running JVMs keep %s.\n' "$slot" "$previous"
fi
print_jvms "$slot"
printf '\nStatus: sudo %s/%s --status --dir %s; back to the previous version: --rollback\n' "$here" "$prog" "$dir"
[ "$check_rc" -eq 0 ] || exit 1
exit 0

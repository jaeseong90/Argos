#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
#
# enroll.sh: installs the Argos Java agent with one command and an enrollment code (ADR-0011
# C-346, docs/27 section 3.3.14). The Argos server serves this file at
# https://<argos>/install/java.sh; Admin > Applications > Install the agent > "Install with one
# command" shows the command:
#
#   curl -fsSL https://argos.example.com/install/java.sh | sudo sh -s -- --url https://argos.example.com --code argos_e_... --user <user>
#
# What it does, as root: checks the prerequisites; in a directory with an installed agent
# (argos-agent.yml and token in --dir, default /opt/argos-agent) it upgrades the agent to the
# version of the Argos server and keeps the configuration and the token (the code is not used).
# Otherwise it exchanges the code for the application's agent token (POST /api/v1/enroll), downloads
# argos-agent.tar.gz into a 0700 temporary directory and checks its SHA-256, writes the token into a
# 0600 temporary file and runs the tarball's install.sh with the application, the environment and
# the collector address the Argos server names. It prints the -javaagent option and where it goes;
# it never changes how the application starts. The temporary directory is removed at the end.
#
# Nothing the server sends is evaluated by the shell: the answer is one line of JSON whose flat
# values are taken out by a fixed extractor and each checked against a regular expression before it
# is used. Codes and tokens never appear in the output (argos_e_****, argos_****). POSIX sh.
#
# Exit codes (as install.sh): 0 done; 1 a step failed (the message names it; also the code was
# refused, a download failed or does not match its SHA-256: nothing was changed); 2 usage error or
# missing prerequisite (nothing was changed). When install.sh itself fails, its exit code.

# Everything runs from main at the end: a download cut short runs nothing, and the commands below
# never read the rest of this script from standard input (sh -s).
main() {
  set -eu
  set -f
  umask 077

  UA=argos-enroll/1
  NL='
'
  TAB=$(printf '\t')

  URL=
  CODE=
  CODE_FILE=
  CA_FILE=
  PLAINTEXT=
  RUN_USER=
  DIR=/opt/argos-agent
  SKIP_CHECK=
  JAVA=
  WORK=

  while [ $# -gt 0 ]; do
    case $1 in
      --url) need_value "$@"; URL=${2%/}; shift 2 ;;
      --url=*) URL=${1#*=}; URL=${URL%/}; check_value --url "$URL"; shift ;;
      --code) need_value "$@"; CODE=$2; shift 2 ;;
      --code=*) CODE=${1#*=}; shift ;;
      --code-file) need_value "$@"; CODE_FILE=$2; shift 2 ;;
      --code-file=*) CODE_FILE=${1#*=}; check_value --code-file "$CODE_FILE"; shift ;;
      --user) need_value "$@"; RUN_USER=$2; shift 2 ;;
      --user=*) RUN_USER=${1#*=}; check_value --user "$RUN_USER"; shift ;;
      --dir) need_value "$@"; DIR=$2; shift 2 ;;
      --dir=*) DIR=${1#*=}; check_value --dir "$DIR"; shift ;;
      --ca-file) need_value "$@"; CA_FILE=$(abs_path "$2"); shift 2 ;;
      --ca-file=*) CA_FILE=$(abs_path "${1#*=}"); check_value --ca-file "$CA_FILE"; shift ;;
      --java) need_value "$@"; JAVA=$2; shift 2 ;;
      --java=*) JAVA=${1#*=}; check_value --java "$JAVA"; shift ;;
      --skip-check) SKIP_CHECK=1; shift ;;
      --plaintext) PLAINTEXT=1; shift ;;
      --app | --app=* | --env | --env=* | --server | --server=* | --token | --token=* | \
        --token-file | --token-file=* | --jar | --jar=* | --jar-sha256 | --jar-sha256=* | \
        --status | --rollback)
        usage_error "${1%%=*} is not an option of enroll.sh: the enrollment code names the application, the environment and the server (run install.sh of argos-agent.tar.gz for a manual installation, --status or --rollback)"
        ;;
      -h | --help) usage; exit 0 ;;
      *) usage_error "unknown option: $(printf '%s' "$1" | mask | cut -c1-80)" ;;
    esac
  done

  # --- the arguments (exit 2, nothing changed) ----------------------------------------------------

  [ -n "$URL" ] || usage_error "--url <https://argos.example.com> is required (the address of Argos that this host reaches)"
  if ! matches "$URL" '^https?://(\[[0-9A-Fa-f:.]{2,45}\]|[A-Za-z0-9.-]{1,253})(:[0-9]{1,5})?(/[A-Za-z0-9._~/-]*)?$'; then
    usage_error "--url is https://<host>[:port][/path] without user information, query or spaces"
  fi
  case $URL in
    http://*)
      [ -n "$PLAINTEXT" ] ||
        usage_error "--url is http://: the code and the token would cross the network unencrypted; use the https:// address of Argos (--plaintext allows http:// for an evaluation server without TLS)"
      PROTO='=http,https'
      ;;
    *) PROTO='=https' ;;
  esac
  case $DIR in
    /*) ;;
    *) usage_error "--dir must be an absolute path" ;;
  esac
  DIR=${DIR%/}
  case $DIR in
    '' | *[!A-Za-z0-9._/-]* | *//* | */./* | */../* | */. | */..) usage_error "--dir: letters, digits and . _ - / only, without . or .. parts" ;;
  esac
  if [ -n "$RUN_USER" ]; then
    matches "$RUN_USER" '^[A-Za-z0-9._][A-Za-z0-9._-]{0,31}\$?$' || usage_error "--user is a user name of this host"
  fi
  if [ -n "$CA_FILE" ]; then
    [ -r "$CA_FILE" ] || usage_error "--ca-file cannot be read"
    grep -q -- '-----BEGIN CERTIFICATE-----' "$CA_FILE" || usage_error "--ca-file holds no PEM certificate"
  fi
  if [ -n "$CODE" ] && [ -n "$CODE_FILE" ]; then
    usage_error "--code and --code-file exclude each other"
  fi
  if [ -n "$CODE_FILE" ]; then
    [ -r "$CODE_FILE" ] || usage_error "--code-file cannot be read"
    CODE=$(head -n 1 "$CODE_FILE" | tr -d ' \t\r')
  elif [ -z "$CODE" ]; then
    CODE=${ARGOS_ENROLL_CODE:-}
  fi
  if [ -n "$CODE" ] && ! matches "$CODE" '^argos_e_[A-Z2-7]{32}$'; then
    CODE=
    usage_error "this is not an enrollment code (argos_e_ and 32 capital letters and digits 2 to 7, shown once by Admin > Applications > Install the agent)"
  fi

  # --- prerequisites (exit 2 before anything is sent: the code is not used) -------------------------

  [ "$(uname -s)" = Linux ] || usage_error "this script installs on Linux (found $(uname -s)); see docs/install/agent.md for other systems"
  [ "$(id -u)" = 0 ] || usage_error "run it as root: curl -fsSL $URL/install/java.sh | sudo sh -s -- --url $URL --code <code> --user <user>"
  missing=
  for c in curl tar gzip mktemp sha256sum; do
    command -v "$c" >/dev/null 2>&1 || missing="$missing $c"
  done
  [ -z "$missing" ] || usage_error "missing on this host:$missing (install them with the package manager)"

  INSTALLED=
  if [ -f "$DIR/argos-agent.yml" ] && [ -s "$DIR/token" ]; then INSTALLED=1; fi
  if [ -n "$RUN_USER" ]; then
    run_uid=$(id -u "$RUN_USER" 2>/dev/null) || usage_error "the user '$RUN_USER' does not exist on this host (--user: the user that runs the application)"
    [ "$run_uid" != 0 ] || usage_error "--user root: give the user that runs the application, not root"
  fi
  if [ -z "$INSTALLED" ]; then
    [ -n "$RUN_USER" ] || usage_error "--user <user> is required: the user that runs the application (the agent's files belong to it)"
    [ -n "$CODE" ] ||
      usage_error "--code <enrollment code> is required (or --code-file <file>, or ARGOS_ENROLL_CODE): Admin > Applications > Install the agent shows it once"
  fi
  if [ -n "$JAVA" ] && [ -z "$SKIP_CHECK" ]; then
    command -v "$JAVA" >/dev/null 2>&1 || usage_error "--java $JAVA: not found"
  fi
  HOST=$(uname -n | tr '[:upper:]' '[:lower:]')
  matches "$HOST" '^[a-z0-9][a-z0-9._-]{0,252}$' ||
    usage_error "the host name '$(printf '%s' "$HOST" | LC_ALL=C tr -cd '[:print:]' | cut -c1-64)' cannot be sent (letters, digits, '.', '_', '-')"
  ARCH=
  case $(uname -m) in
    x86_64 | amd64) ARCH=amd64 ;;
    aarch64 | arm64) ARCH=arm64 ;;
  esac
  # ID and VERSION_ID of os-release as the server takes them (rocky9.5, ubuntu24.04; 1 to 32 of
  # a-z 0-9 . _ -), left out when they do not fit.
  OS_KEY=
  if [ -r /etc/os-release ]; then
    os_id=$(sed -n 's/^ID=//p' /etc/os-release | head -n 1 | tr -d '"'"'")
    os_version=$(sed -n 's/^VERSION_ID=//p' /etc/os-release | head -n 1 | tr -d '"'"'")
    OS_KEY=$(printf '%s%s' "$os_id" "$os_version" | tr '[:upper:]' '[:lower:]')
    matches "$OS_KEY" '^[a-z0-9][a-z0-9._-]{0,31}$' || OS_KEY=
  fi

  WORK=$(mktemp -d "${TMPDIR:-/tmp}/argos-enroll.XXXXXX") || fail "cannot create a temporary directory"
  chmod 0700 "$WORK"
  trap 'rm -rf "$WORK"' EXIT
  trap 'exit 1' INT TERM HUP

  info "Argos Java agent in $DIR on $HOST from $URL"

  # The tarball first: a failed download leaves the code unused.
  TARBALL=$WORK/argos-agent.tar.gz
  download "$URL/downloads/argos-agent.tar.gz" "$TARBALL"
  [ "$CODE_HTTP" = 200 ] ||
    fail "the Argos server answered HTTP $CODE_HTTP for $URL/downloads/argos-agent.tar.gz (nothing was changed)"

  if [ -n "$INSTALLED" ]; then
    upgrade
    return 0
  fi

  # --- the exchange: the code for the application's agent token ----------------------------------------

  if [ -n "$ARCH" ]; then
    printf '{"code":"%s","kind":"java","host_name":"%s","os":"%s","arch":"%s"}\n' "$CODE" "$HOST" "$OS_KEY" "$ARCH" >"$WORK/request.json"
  else
    printf '{"code":"%s","kind":"java","host_name":"%s","os":"%s"}\n' "$CODE" "$HOST" "$OS_KEY" >"$WORK/request.json"
  fi
  CODE=
  info "Exchanging the enrollment code (argos_e_****) for the application's agent token"
  request "$URL/api/v1/enroll" "$WORK/answer.json" 30 \
    -H 'Content-Type: application/json' -H 'Accept: application/json' --data-binary "@$WORK/request.json"
  rm -f "$WORK/request.json"
  json_fields "$WORK/answer.json" >"$WORK/fields"
  if [ "$CODE_HTTP" != 200 ]; then
    refused "$CODE_HTTP"
  fi

  kind=$(field kind)
  [ "$kind" = java ] || bad_answer kind
  TOKEN=$(field token)
  matches "$TOKEN" '^argos_[A-Za-z0-9_-]{43}$' || bad_answer token
  APP=$(field app)
  matches "$APP" '^[A-Za-z0-9._-]{1,64}$' || bad_answer app
  ENV=$(field env)
  matches "$ENV" '^[A-Za-z0-9._-]{1,32}$' || bad_answer env
  ADDRESS=$(field collector_address)
  matches "$ADDRESS" '^[]A-Za-z0-9.:[-]{1,250}:[0-9]{1,5}$' || bad_answer collector_address
  TLS=$(field collector_tls)
  matches "$TLS" '^(true|false)$' || bad_answer collector_tls
  SERVER_NAME=$(field collector_server_name)
  matches "$SERVER_NAME" '^([A-Za-z0-9.-]{1,253})?$' || bad_answer collector_server_name
  TARBALL_SHA=$(lower "$(field agent_tarball_sha256)")
  matches "$TARBALL_SHA" '^[0-9a-f]{64}$' || bad_answer agent_tarball_sha256
  VERSION=$(field agent_version)
  matches "$VERSION" '^[0-9A-Za-z][0-9A-Za-z.+_-]{0,63}$' || bad_answer agent_version
  if [ "$TLS" = false ]; then
    [ -z "$CA_FILE" ] ||
      fail "the Argos collector runs without TLS, so --ca-file cannot apply to it (install.sh: --plaintext and --ca-file exclude each other); nothing was changed"
    warn "the Argos server's collector runs without TLS (an evaluation or demo server): the agent sends its data unencrypted (server.tls: false, install.sh --plaintext)"
  else
    case $URL in
      http://*)
        fail "the Argos collector uses TLS but --url is http://, which install.sh allows only without TLS: use the https:// address of Argos (nothing was changed)"
        ;;
    esac
  fi
  addr_host=${ADDRESS%:*}
  if [ -n "$SERVER_NAME" ] && [ "$SERVER_NAME" != "$addr_host" ]; then
    warn "the collector certificate names $SERVER_NAME, but the agent connects to $ADDRESS and checks that name: if the pre-flight check reports a name mismatch, use an address the certificate names"
  fi

  # --- the tarball: the SHA-256 the server states -----------------------------------------------------

  actual=$(sha256_of "$TARBALL")
  [ "$actual" = "$TARBALL_SHA" ] ||
    fail "argos-agent.tar.gz is not the file the Argos server states (SHA-256 $actual, expected $TARBALL_SHA); nothing was changed"
  unpack
  [ -f "$SCRIPTS/argos-agent-$VERSION.jar" ] ||
    fail "argos-agent.tar.gz has no argos-agent-$VERSION.jar, the version the Argos server names (nothing was changed)"

  # --- install.sh --------------------------------------------------------------------------------------

  printf '%s\n' "$TOKEN" >"$WORK/token"
  chmod 0600 "$WORK/token"
  TOKEN=
  set -- --dir "$DIR" --app "$APP" --env "$ENV" --user "$RUN_USER" --server "$ADDRESS" --token-file "$WORK/token"
  if [ -n "$CA_FILE" ]; then set -- "$@" --ca-file "$CA_FILE"; fi
  if [ "$TLS" = false ]; then set -- "$@" --plaintext; fi
  if [ -n "$SKIP_CHECK" ]; then set -- "$@" --skip-check; fi
  if [ -n "$JAVA" ]; then set -- "$@" --java "$JAVA"; fi
  run_install "$@"
  rm -f "$WORK/token"
  next_steps "Installed: the agent of $APP ($ENV) for $RUN_USER, sending to $ADDRESS."
}

# --- helpers -----------------------------------------------------------------------------------------

usage() {
  cat <<'EOF'
Usage: curl -fsSL https://<argos>/install/java.sh | sudo sh -s -- --url https://<argos> --code <code> --user <user> [options]
       sudo sh enroll.sh --url https://<argos> (--code <code> | --code-file <file>) --user <user> [options]

Installs the Argos Java agent for the application of an enrollment code (Admin > Applications >
Install the agent > Install with one command): the code gives the application's agent token, the
application, the environment and the collector address. In a directory with an installed agent,
upgrades it to the version of the Argos server instead (argos-agent.yml and the token stay; the
code is not used). Prints the -javaagent option; the application's start is not changed.

Options:
  --url <url>          The Argos address users open (https://argos.example.com), which this host
                       must reach.
  --code <code>        The enrollment code (argos_e_...) shown once. Or --code-file <file>, or the
                       environment variable ARGOS_ENROLL_CODE.
  --user <user>        The user that runs the application; the agent's files belong to it.
                       Required for a new installation.
  --dir <dir>          The installation directory (default /opt/argos-agent).
  --ca-file <pem>      The CA certificate of a private CA: checks the Argos address (curl
                       --cacert, then the system trust) and the collector (server.tls.ca-file).
                       Download this script with curl --cacert <pem> too.
  --skip-check         Do not run the pre-flight check (java -jar argos-agent.jar --check).
  --java <path>        The java that runs the pre-flight check (default: java on the PATH).
  --plaintext          Evaluation servers without TLS only: allows an http:// --url (the code and
                       the token cross the network unencrypted).
  -h, --help           This help.

Exit codes: 0 done; 1 a step failed (the message names it); 2 usage error or missing prerequisite
(nothing was changed); otherwise the exit code of install.sh.
EOF
}

# mask: codes and tokens never reach the output.
mask() {
  sed -e 's/argos_e_[A-Za-z0-9_-]*/argos_e_****/g' -e 's/argos_h_[A-Za-z0-9_-]*/argos_h_****/g' \
    -e 's/argos_[A-Za-z0-9_-]\{20,\}/argos_****/g'
}

info() {
  printf '%s\n' "$*"
}

warn() {
  printf 'WARN: %s\n' "$*" | mask >&2
}

fail() {
  printf 'ERROR: %s\n' "$*" | mask >&2
  exit 1
}

usage_error() {
  printf 'ERROR: %s\n' "$*" | mask >&2
  echo "Run enroll.sh --help for the options." >&2
  exit 2
}

need_value() {
  [ $# -ge 2 ] && [ -n "$2" ] || usage_error "$1 needs a value"
  check_value "$1" "$2"
}

check_value() {
  case $2 in
    *"$NL"* | *"$TAB"*) usage_error "$1: a value is one line without tabs" ;;
  esac
}

abs_path() {
  case $1 in
    /*) printf '%s' "$1" ;;
    *) printf '%s/%s' "$(pwd)" "$1" ;;
  esac
}

matches() {
  # matches <value> <extended regex>: the whole value, one line, matches.
  case $1 in
    *"$NL"*) return 1 ;;
  esac
  printf '%s\n' "$1" | grep -Eq -- "$2"
}

lower() {
  printf '%s' "$1" | tr 'A-F' 'a-f'
}

sha256_of() {
  sha256sum "$1" | awk '{print $1}'
}

# request <url> <output file> <max seconds> [curl options...]: sets CODE_HTTP (000 without an
# answer). A CA file is tried first, then the system trust. No redirect is followed.
request() {
  r_url=$1
  r_out=$2
  r_time=$3
  shift 3
  CODE_HTTP=000
  for r_trust in ca system; do
    if [ "$r_trust" = ca ] && [ -z "$CA_FILE" ]; then continue; fi
    if [ "$r_trust" = ca ]; then set -- --cacert "$CA_FILE" "$@"; fi
    r_rc=0
    rm -f "$r_out" "$WORK/headers"
    curl -sS --proto "$PROTO" --tlsv1.2 --connect-timeout 10 --max-time "$r_time" -A "$UA" \
      -o "$r_out" -D "$WORK/headers" -w '%{http_code}' "$@" "$r_url" >"$WORK/code" 2>"$WORK/curl.err" </dev/null || r_rc=$?
    if [ "$r_trust" = ca ]; then shift 2; fi
    CODE_HTTP=$(head -c 3 "$WORK/code" 2>/dev/null || true)
    case $CODE_HTTP in [0-9][0-9][0-9]) ;; *) CODE_HTTP=000 ;; esac
    case $r_rc in 35 | 60 | 77) continue ;; esac
    break
  done
  if [ "$CODE_HTTP" = 000 ]; then
    r_err=$(head -n 1 "$WORK/curl.err" 2>/dev/null | LC_ALL=C tr -cd '[:print:]' | cut -c1-300)
    case $r_rc in
      35 | 60 | 77)
        if [ -n "$CA_FILE" ]; then
          fail "the certificate of $r_url is trusted neither by --ca-file nor by the system ($r_err)"
        fi
        fail "the certificate of $r_url is not trusted ($r_err): give --ca-file <CA certificate (PEM)> of your private CA"
        ;;
      1) fail "curl refused $r_url ($r_err)" ;;
      *) fail "the Argos server did not answer at $r_url ($r_err)" ;;
    esac
  fi
}

# header_value <lower-case name>: the value of the last such header of the last request.
header_value() {
  tr -d '\r' <"$WORK/headers" | awk -v n="$1" 'index(tolower($0), n ":") == 1 { v = substr($0, length(n) + 2); sub(/^[ \t]+/, "", v); sub(/[ \t]+$/, "", v) } END { print v }'
}

# download <url> <file>: GET with up to five tries while the server answers 429 or 503 (downloads
# have a concurrency limit); sets CODE_HTTP.
download() {
  d_try=1
  while :; do
    request "$1" "$2" 600
    case $CODE_HTTP in
      429 | 503) ;;
      *) return 0 ;;
    esac
    [ "$d_try" -lt 5 ] || return 0
    d_wait=$(header_value retry-after)
    case $d_wait in '' | *[!0-9]*) d_wait=5 ;; esac
    if [ "$d_wait" -lt 1 ]; then d_wait=1; fi
    if [ "$d_wait" -gt 60 ]; then d_wait=60; fi
    info "  the Argos server is busy ($CODE_HTTP); downloading again in $d_wait s"
    sleep "$d_wait"
    d_try=$((d_try + 1))
  done
}

# json_fields <file>: "<name><TAB><value>" for each member with a string (without a quote or a
# backslash), boolean, null or integer value, at any depth. Nothing is evaluated.
json_fields() {
  tr -d '\r\n' <"$1" | head -c 65536 | awk '{
    s = $0
    while (match(s, /"[A-Za-z0-9_]+"[ \t]*:[ \t]*("[^"\\]*"|true|false|null|-?[0-9]+)/)) {
      m = substr(s, RSTART, RLENGTH)
      s = substr(s, RSTART + RLENGTH)
      k = m
      sub(/^"/, "", k)
      sub(/".*$/, "", k)
      v = m
      sub(/^"[A-Za-z0-9_]+"[ \t]*:[ \t]*/, "", v)
      if (v ~ /^"/) { v = substr(v, 2, length(v) - 2) }
      print k "\t" v
    }
  }'
}

# field <name>: the value of a member that appears exactly once; "! missing" otherwise (no check
# accepts a space or "!").
field() {
  awk -F "$TAB" -v k="$1" '$1 == k { n++; v = $2 } END { if (n == 1) print v; else print "! missing" }' "$WORK/fields"
}

bad_answer() {
  fail "the Argos server's answer has no valid $1 (nothing was changed; is $URL an Argos server of this version?)"
}

# refused <status>: the exchange failed; the message says why.
refused() {
  e_code=$(field code)
  matches "$e_code" '^[a-z_]{1,64}$' || e_code=
  e_reason=$(field reason)
  case "$1:$e_code" in
    401:enroll_code_invalid)
      case $e_reason in
        expired) fail "the enrollment code has expired: create a new one under Admin > Applications > Install the agent" ;;
        exhausted) fail "the enrollment code has been used as often as it allows: create a new one (Admin > Applications > Install the agent)" ;;
        revoked) fail "the enrollment code was revoked: ask an administrator for a new one" ;;
        *) fail "the Argos server does not know this enrollment code: check that it was copied whole, or create a new one" ;;
      esac
      ;;
    400:enroll_kind_mismatch)
      fail "this is an enrollment code for the host agent: install it with $URL/install/host.sh (the Java agent needs an application code)"
      ;;
    400:*) fail "the Argos server refused the request (HTTP 400 ${e_code:-}): is it a server of this version?" ;;
    429:*)
      fail "too many failed enrollment attempts from this address: wait 10 minutes and try again with a valid code"
      ;;
    409:secret_unavailable) fail "the Argos server cannot hand out the token now (master key unavailable): ask an administrator" ;;
    *) fail "the Argos server answered HTTP $1${e_code:+ ($e_code)} to the enrollment" ;;
  esac
}

# unpack: the tarball into $WORK/x; only argos-agent/ and the files below it.
unpack() {
  tar -tzf "$TARBALL" >"$WORK/list" 2>/dev/null || fail "argos-agent.tar.gz cannot be read (nothing was changed)"
  while IFS= read -r entry; do
    case $entry in
      argos-agent/ | argos-agent/*) ;;
      *) fail "argos-agent.tar.gz holds an unexpected entry (nothing was changed)" ;;
    esac
    case $entry in
      *..*) fail "argos-agent.tar.gz holds an unexpected entry (nothing was changed)" ;;
    esac
  done <"$WORK/list"
  mkdir "$WORK/x"
  tar -xzf "$TARBALL" -C "$WORK/x" >/dev/null 2>&1 || fail "argos-agent.tar.gz cannot be unpacked (nothing was changed)"
  SCRIPTS=$WORK/x/argos-agent
  [ -f "$SCRIPTS/install.sh" ] || fail "argos-agent.tar.gz has no install.sh (nothing was changed)"
}

# run_install <arguments...>: install.sh of the tarball; its output masked (the temporary directory
# shown as ./argos-agent, the tarball's directory); its exit code ends this script when it fails.
run_install() {
  rm -f "$WORK/install.rc"
  {
    i_rc=0
    sh "$SCRIPTS/install.sh" "$@" </dev/null 2>&1 || i_rc=$?
    echo "$i_rc" >"$WORK/install.rc"
  } | sed "s|$SCRIPTS/|./argos-agent/|g" | mask
  i_rc=$(cat "$WORK/install.rc" 2>/dev/null || echo 1)
  case $i_rc in '' | *[!0-9]*) i_rc=1 ;; esac
  if [ "$i_rc" -ne 0 ]; then
    printf 'ERROR: install.sh failed (exit %s, above).\n' "$i_rc" >&2
    exit "$i_rc"
  fi
}

# next_steps <summary>: the summary and where the -javaagent option goes (install.sh printed the
# examples above). Nothing is changed in the application's start.
next_steps() {
  cat <<EOF

$1
Next: add this JVM option where the application starts, then restart the application:

  -javaagent:$DIR/argos-agent.jar=config=$DIR/argos-agent.yml

  where: Tomcat \$CATALINA_BASE/bin/setenv.sh (CATALINA_OPTS), a systemd unit
  (Environment=JAVA_TOOL_OPTIONS=...), Jenkins or java -jar (the java command line before -jar);
  the examples are above. enroll.sh changes no start file, and a running JVM keeps its agent until
  it restarts. The application appears in Argos within a minute of its restart: $URL
  --status and --rollback: install.sh of $URL/downloads/argos-agent.tar.gz with --dir $DIR
EOF
}

# upgrade: the installed agent in $DIR gets the version of the Argos server; argos-agent.yml and the
# token stay (install.sh without options). The code is not used.
upgrade() {
  if [ -n "$CODE" ]; then
    info "$DIR has an installed agent: upgrading it (the enrollment code is not used)"
  else
    info "$DIR has an installed agent: upgrading it"
  fi
  CODE=
  # Without a code the server states the SHA-256 in the ETag of the download ("sha256-<hex>").
  stated=$(header_value etag | sed -n 's/^\(W\/\)\{0,1\}"sha256-\([0-9a-fA-F]\{64\}\)"$/\2/p')
  if [ -n "$stated" ]; then
    stated=$(lower "$stated")
    actual=$(sha256_of "$TARBALL")
    [ "$actual" = "$stated" ] ||
      fail "argos-agent.tar.gz is not the file the Argos server states (SHA-256 $actual, expected $stated); nothing was changed"
  fi
  unpack
  set -- --dir "$DIR"
  if [ -n "$RUN_USER" ]; then set -- "$@" --user "$RUN_USER"; fi
  if [ -n "$CA_FILE" ]; then set -- "$@" --ca-file "$CA_FILE"; fi
  if [ -n "$SKIP_CHECK" ]; then set -- "$@" --skip-check; fi
  if [ -n "$JAVA" ]; then set -- "$@" --java "$JAVA"; fi
  run_install "$@"
  next_steps "Upgraded: argos-agent.yml and the token in $DIR are unchanged; each application uses the new version from its next restart."
}

main "$@"

#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
#
# enroll.sh: installs the Argos host agent with one command and an enrollment code (ADR-0011 C-346,
# docs/27 section 3.3.14). The Argos server serves this file at https://<argos>/install/host.sh;
# Administration > Integrations > Host agents > Add hosts shows the command:
#
#   curl -fsSL https://argos.example.com/install/host.sh | sudo sh -s -- --url https://argos.example.com --code argos_e_...
#
# What it does, as root: checks the prerequisites and this host (OS, CPU, host name); on a host
# where the agent is installed (/etc/argos-host-agent/install.conf) it upgrades it with the scripts
# and the collector package of the Argos server and keeps the token, the policy and the settings
# (the code is not used). Otherwise it exchanges the code for a host token of this host (POST
# /api/v1/enroll), downloads the scripts (argos-host-agent.tar.gz) into a 0700 temporary directory
# and checks their SHA-256, takes the pinned otelcol-contrib package from the Argos server (or lets
# install.sh download it from GitHub, SHA-256 checked), writes the token into a 0600 temporary file
# and runs install.sh in remote-settings mode (the collection options come from the host's
# collection profile on the Argos server). The temporary directory is removed at the end.
#
# Nothing the server sends is evaluated by the shell: the answer is one line of JSON whose flat
# values are taken out by a fixed extractor and each checked against a regular expression before it
# is used. Codes and tokens never appear in the output (argos_e_****, argos_h_****). POSIX sh.
#
# Exit codes (as install.sh): 0 done; 1 a step failed (the message names it); 2 usage error
# (nothing was changed). When install.sh itself fails, its exit code.

# Everything runs from main at the end: a download cut short runs nothing, and the commands below
# never read the rest of this script from standard input (sh -s).
main() {
  set -eu
  set -f
  umask 077

  CONF_DIR=/etc/argos-host-agent
  UA=argos-enroll/1
  NL='
'
  TAB=$(printf '\t')

  URL=
  CODE=
  CODE_FILE=
  CA_FILE=
  PLAINTEXT=
  PASS=
  WORK=

  while [ $# -gt 0 ]; do
    case $1 in
      --url) need_value "$@"; URL=${2%/}; shift 2 ;;
      --url=*) URL=${1#*=}; URL=${URL%/}; check_value --url "$URL"; shift ;;
      --code) need_value "$@"; CODE=$2; shift 2 ;;
      --code=*) CODE=${1#*=}; shift ;;
      --code-file) need_value "$@"; CODE_FILE=$2; shift 2 ;;
      --code-file=*) CODE_FILE=${1#*=}; check_value --code-file "$CODE_FILE"; shift ;;
      --ca-file) need_value "$@"; CA_FILE=$(abs_path "$2"); shift 2 ;;
      --ca-file=*) CA_FILE=$(abs_path "${1#*=}"); check_value --ca-file "$CA_FILE"; shift ;;
      --plaintext) PLAINTEXT=1; shift ;;
      # The installation options of install.sh in remote mode that stay with this host.
      --allow-log-root | --allow-log-pattern | --deny-remote | --telemetry-port | --ec2)
        need_value "$@"
        check_pass "$1" "$2"
        PASS=$PASS$1$TAB$2$NL
        shift 2
        ;;
      --env | --env=* | --process | --process=* | --top-processes | --top-processes=* | \
        --nginx-status-url | --nginx-status-url=* | --http-check | --http-check=* | \
        --custom-metrics-otlp | --custom-metrics-statsd | --custom-metrics-statsd=* | --log | --log=* | \
        --nginx-access-log | --nginx-access-log=* | --nginx-error-log | --nginx-error-log=* | \
        --journald | --journald=*)
        usage_error "${1%%=*} is a collection option: the host's collection profile on the Argos server sets what this host collects (Administration > Integrations > Host agents)"
        ;;
      --server | --server=* | --token-file | --token-file=* | --token | --token=* | --api-url | \
        --api-url=* | --server-name | --server-name=* | --package | --package=* | --download | \
        --remote-settings | --remote-settings=* | --upgrade | --uninstall | --print-config | \
        --settings-file | --settings-file=*)
        usage_error "${1%%=*} is not an option of enroll.sh: the Argos server gives the address, the token and the package (run install.sh from argos-host-agent.tar.gz for a manual installation)"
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
  if [ -n "$CA_FILE" ]; then
    [ -r "$CA_FILE" ] || usage_error "--ca-file cannot be read"
    grep -q -- '-----BEGIN CERTIFICATE-----' "$CA_FILE" || usage_error "--ca-file is not a PEM certificate"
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
    usage_error "this is not an enrollment code (argos_e_ and 32 capital letters and digits 2 to 7, shown once by Administration > Integrations > Host agents > Add hosts)"
  fi

  # --- prerequisites (exit 1 before anything is sent: the code is not used) -------------------------

  [ "$(uname -s)" = Linux ] || fail "the host agent installs on Linux (found $(uname -s))"
  [ "$(id -u)" = 0 ] || fail "run it as root: curl -fsSL $URL/install/host.sh | sudo sh -s -- --url $URL --code <code>"
  missing=
  for c in curl tar gzip mktemp systemctl; do
    command -v "$c" >/dev/null 2>&1 || missing="$missing $c"
  done
  if ! command -v sha256sum >/dev/null 2>&1 && ! command -v openssl >/dev/null 2>&1; then
    missing="$missing sha256sum"
  fi
  [ -z "$missing" ] || fail "missing on this host:$missing (install them with the package manager; systemctl means a systemd host)"
  case $(uname -m) in
    x86_64 | amd64) ARCH=amd64 ;;
    aarch64 | arm64) ARCH=arm64 ;;
    *) fail "unsupported machine $(uname -m) (x86_64 or aarch64)" ;;
  esac
  # The package install.sh --download would choose: the rpm where rpm is, else the tar.gz.
  if command -v rpm >/dev/null 2>&1; then FORMAT=rpm; else FORMAT=tar.gz; fi
  HOST=$(uname -n | tr '[:upper:]' '[:lower:]')
  matches "$HOST" '^[a-z0-9][a-z0-9._-]{0,252}$' ||
    fail "the host name '$(printf '%s' "$HOST" | LC_ALL=C tr -cd '[:print:]' | cut -c1-64)' cannot be sent (letters, digits, '.', '_', '-')"
  # OS_TEXT for the messages (NAME VERSION_ID), OS_KEY for the exchange: ID and VERSION_ID of
  # os-release as the server takes them (rocky9.5, ubuntu24.04, amzn2; 1 to 32 of a-z 0-9 . _ -),
  # left out when they do not fit.
  OS_ID=
  OS_KEY=
  OS_TEXT=linux
  if [ -r /etc/os-release ]; then
    OS_ID=$(sed -n 's/^ID=//p' /etc/os-release | head -n 1 | tr -d '"'"'")
    os_name=$(sed -n 's/^NAME=//p' /etc/os-release | head -n 1 | tr -d '"'"'")
    os_version=$(sed -n 's/^VERSION_ID=//p' /etc/os-release | head -n 1 | tr -d '"'"'")
    OS_TEXT=$(printf '%s %s' "$os_name" "$os_version" | LC_ALL=C tr -cd 'A-Za-z0-9 ._()/+-' | cut -c1-128)
    OS_KEY=$(printf '%s%s' "$OS_ID" "$os_version" | tr '[:upper:]' '[:lower:]')
    matches "$OS_KEY" '^[a-z0-9][a-z0-9._-]{0,31}$' || OS_KEY=
    case "$OS_ID:$os_version" in
      rocky:8* | rocky:9* | rhel:8* | rhel:9* | almalinux:8* | almalinux:9* | amzn:2023* | amzn:2 | \
        ubuntu:22.04 | ubuntu:24.04 | debian:12*) ;;
      *) warn "$OS_TEXT is not a tested system (Rocky Linux, RHEL and AlmaLinux 8 and 9, Amazon Linux 2023 and 2, Ubuntu 22.04 and 24.04, Debian 12); continuing" ;;
    esac
  fi
  [ -n "$OS_TEXT" ] || OS_TEXT=linux

  INSTALLED=
  if [ -r "$CONF_DIR/install.conf" ]; then INSTALLED=1; fi
  if [ -n "$INSTALLED" ]; then
    [ -z "$PASS" ] ||
      usage_error "this host has the agent installed: an upgrade keeps its policy (--allow-log-root, --allow-log-pattern, --deny-remote, --telemetry-port and --ec2 apply to a new installation; run install.sh --uninstall first to install again)"
    # The CA of the installation also checks the Argos address (as argos-host-agent-sync does).
    if [ -z "$CA_FILE" ]; then
      inst_ca=$(sed -n 's/^ca_file //p' "$CONF_DIR/install.conf" | head -n 1)
      if matches "$inst_ca" '^/[A-Za-z0-9._/-]{1,255}$' && [ -r "$inst_ca" ]; then CA_FILE=$inst_ca; fi
    fi
  else
    [ -n "$CODE" ] ||
      usage_error "--code <enrollment code> is required (or --code-file <file>, or ARGOS_ENROLL_CODE): Administration > Integrations > Host agents > Add hosts shows it once"
  fi

  WORK=$(mktemp -d "${TMPDIR:-/tmp}/argos-enroll.XXXXXX") || fail "cannot create a temporary directory"
  chmod 0700 "$WORK"
  trap 'rm -rf "$WORK"' EXIT
  trap 'exit 1' INT TERM HUP

  info "Argos host agent for $HOST ($OS_TEXT, $ARCH) from $URL"

  # The scripts first: a failed download leaves the code unused.
  TARBALL=$WORK/argos-host-agent.tar.gz
  download "$URL/downloads/argos-host-agent.tar.gz" "$TARBALL" "the host agent scripts"
  [ "$CODE_HTTP" = 200 ] ||
    fail "the Argos server answered HTTP $CODE_HTTP for $URL/downloads/argos-host-agent.tar.gz (a server of this version serves it; nothing was changed)"

  if [ -n "$INSTALLED" ]; then
    upgrade
    return 0
  fi

  # --- the exchange: the code for a host token of this host ------------------------------------------

  printf '{"code":"%s","kind":"host","host_name":"%s","os":"%s","arch":"%s","package":"%s"}\n' \
    "$CODE" "$HOST" "$OS_KEY" "$ARCH" "$FORMAT" >"$WORK/request.json"
  CODE=
  info "Exchanging the enrollment code (argos_e_****) for a host token"
  request "$URL/api/v1/enroll" "$WORK/answer.json" 30 \
    -H 'Content-Type: application/json' -H 'Accept: application/json' --data-binary "@$WORK/request.json"
  rm -f "$WORK/request.json"
  json_fields "$WORK/answer.json" >"$WORK/fields"
  if [ "$CODE_HTTP" != 200 ]; then
    refused "$CODE_HTTP"
  fi

  kind=$(field kind)
  [ "$kind" = host ] || bad_answer kind
  TOKEN=$(field token)
  matches "$TOKEN" '^argos_h_[A-Za-z0-9_-]{43}$' || bad_answer token
  ADDRESS=$(field collector_address)
  matches "$ADDRESS" '^[]A-Za-z0-9.:[-]{1,250}:[0-9]{1,5}$' || bad_answer collector_address
  TLS=$(field collector_tls)
  matches "$TLS" '^(true|false)$' || bad_answer collector_tls
  SERVER_NAME=$(field collector_server_name)
  matches "$SERVER_NAME" '^([A-Za-z0-9.-]{1,253})?$' || bad_answer collector_server_name
  BOUND=$(field bound_to_other_token)
  matches "$BOUND" '^(true|false)$' || bad_answer bound_to_other_token
  TARBALL_SHA=$(lower "$(field host_agent_tarball_sha256)")
  matches "$TARBALL_SHA" '^[0-9a-f]{64}$' || bad_answer host_agent_tarball_sha256
  OTELCOL_VERSION=$(field otelcol_version)
  matches "$OTELCOL_VERSION" '^[0-9]{1,4}\.[0-9]{1,4}\.[0-9]{1,4}$' || bad_answer otelcol_version
  PACKAGE_FILE=$(field package_file)
  [ "$PACKAGE_FILE" = "otelcol-contrib_${OTELCOL_VERSION}_linux_$ARCH.$FORMAT" ] || bad_answer package_file
  PACKAGE_SHA=$(lower "$(field package_sha256)")
  matches "$PACKAGE_SHA" '^[0-9a-f]{64}$' || bad_answer package_sha256
  ON_SERVER=$(field package_on_server)
  matches "$ON_SERVER" '^(true|false)$' || bad_answer package_on_server
  if [ "$TLS" = false ]; then
    [ -z "$CA_FILE" ] ||
      fail "the Argos collector runs without TLS, so --ca-file cannot apply to it (install.sh: --plaintext and --ca-file exclude each other); nothing was changed"
    warn "the Argos server's collector runs without TLS (an evaluation or demo server): the agent sends its data unencrypted (install.sh --plaintext)"
  else
    case $URL in
      http://*)
        fail "the Argos collector uses TLS but --url is http://, which install.sh allows only without TLS: use the https:// address of Argos (nothing was changed)"
        ;;
    esac
  fi

  # --- the scripts: the SHA-256 the server states ------------------------------------------------------

  actual=$(sha256_of "$TARBALL")
  [ "$actual" = "$TARBALL_SHA" ] ||
    fail "argos-host-agent.tar.gz is not the file the Argos server states (SHA-256 $actual, expected $TARBALL_SHA); nothing was changed"
  unpack
  scripts_version=$(sed -n 's/^COLLECTOR_VERSION=//p' "$SCRIPTS/install.sh" | head -n 1)
  [ "$scripts_version" = "$OTELCOL_VERSION" ] ||
    fail "the scripts install otelcol-contrib $(printf '%s' "$scripts_version" | LC_ALL=C tr -cd 'A-Za-z0-9.' | cut -c1-20), the Argos server names $OTELCOL_VERSION; nothing was changed"

  # --- the collector package -------------------------------------------------------------------------

  PACKAGE=
  if [ "$ON_SERVER" = true ]; then
    fetch_package "$PACKAGE_FILE" "$PACKAGE_SHA"
  else
    info "The Argos server has no collector package; install.sh downloads $PACKAGE_FILE from GitHub (SHA-256 checked)"
  fi

  # --- install.sh in remote mode ------------------------------------------------------------------------

  printf '%s\n' "$TOKEN" >"$WORK/token"
  chmod 0600 "$WORK/token"
  TOKEN=
  set -- --server "$ADDRESS" --token-file "$WORK/token" --api-url "$URL"
  if [ -n "$PACKAGE" ]; then set -- "$@" --package "$PACKAGE"; else set -- "$@" --download; fi
  if [ -n "$CA_FILE" ]; then set -- "$@" --ca-file "$CA_FILE"; fi
  if [ -n "$SERVER_NAME" ]; then set -- "$@" --server-name "$SERVER_NAME"; fi
  if [ "$TLS" = false ]; then set -- "$@" --plaintext; fi
  IFS=$NL
  for p in $PASS; do
    IFS=$TAB
    # shellcheck disable=SC2086 # "<option><TAB><value>": two words
    set -- "$@" $p
    IFS=$NL
  done
  IFS=" $TAB$NL"
  run_install "$@"
  rm -f "$WORK/token"

  info ""
  info "Enrolled: $HOST sends to $ADDRESS with the collection profile Argos assigns (remote settings from $URL)."
  if [ "$BOUND" = true ]; then
    warn "the host name $HOST is bound to another host token on the Argos server: until an administrator binds it to the new token (Administration > Integrations > Host agents > Bind again), the server refuses what this host sends"
  fi
  info "Open $URL/hosts: $HOST appears within a minute."
}

# --- helpers -----------------------------------------------------------------------------------------

usage() {
  cat <<'EOF'
Usage: curl -fsSL https://<argos>/install/host.sh | sudo sh -s -- --url https://<argos> --code <code> [options]
       sudo sh enroll.sh --url https://<argos> (--code <code> | --code-file <file>) [options]

Installs the Argos host agent (OpenTelemetry Collector contrib with the Argos configuration, as
the systemd service argos-host-agent) with an enrollment code: the code becomes a host token of
this host, the collection options come from the host's collection profile on the Argos server.
On a host where the agent is installed, upgrades it instead (the token, the policy and the
settings stay; the code is not used).

Options:
  --url <url>                 The Argos address users open (https://argos.example.com), which this
                              host must reach.
  --code <code>               The enrollment code (argos_e_...) that Administration > Integrations >
                              Host agents > Add hosts shows once. Or --code-file <file>, or the
                              environment variable ARGOS_ENROLL_CODE.
  --ca-file <pem>             The CA certificate of a private CA: checks the Argos address (curl
                              --cacert, then the system trust) and the collector's certificate.
                              Download this script with curl --cacert <pem> too.
  --plaintext                 Evaluation servers without TLS only: allows an http:// --url (the
                              code and the token cross the network unencrypted).

Passed to install.sh (the local policy of this host; remote settings never go beyond it):
  --allow-log-root <dir>      Also allow remote log options under this directory (repeat).
  --allow-log-pattern <glob>  Also allow log files named like this (repeat).
  --deny-remote <feature>     Never let remote settings turn this on (repeat): logs, journald,
                              process, http_check, custom_metrics.
  --telemetry-port <port>     The port on 127.0.0.1 of the agent's own metrics (default 8888).
  --ec2 auto|on|off           The EC2 detector (default auto).

Collection options (--log, --process, ...) are refused: the Argos server sets them.
  -h, --help                  This help.

Exit codes: 0 done; 1 a step failed (the message names it); 2 usage error (nothing was changed);
otherwise the exit code of install.sh.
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

# check_pass <option> <value>: the shape of a policy option; install.sh checks it fully.
check_pass() {
  case $1 in
    --allow-log-root)
      matches "$2" '^/[A-Za-z0-9._/-]{1,200}$' ||
        usage_error "--allow-log-root is an absolute directory of letters, digits, '.', '_', '-' and '/'"
      case $2 in
        / | *//* | */../* | */.. | */. | */) usage_error "--allow-log-root is an absolute directory, not / and without . or .. parts" ;;
      esac
      ;;
    --allow-log-pattern)
      matches "$2" '^[]A-Za-z0-9._*?[-]{1,64}$' ||
        usage_error "--allow-log-pattern is a file name pattern of letters, digits, '.', '_', '-' and the wildcards * ? [ ]"
      ;;
    --deny-remote)
      case $2 in
        logs | journald | process | http_check | custom_metrics) ;;
        *) usage_error "--deny-remote is one of logs, journald, process, http_check or custom_metrics" ;;
      esac
      ;;
    --telemetry-port)
      matches "$2" '^[0-9]{4,5}$' && [ "$2" -ge 1024 ] && [ "$2" -le 65535 ] && [ "$2" -ne 4317 ] && [ "$2" -ne 4318 ] ||
        usage_error "--telemetry-port is a TCP port from 1024 to 65535 (not 4317 or 4318)"
      ;;
    --ec2)
      case $2 in
        auto | on | off) ;;
        *) usage_error "--ec2 is auto, on or off" ;;
      esac
      ;;
  esac
}

sha256_of() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  else
    openssl dgst -sha256 "$1" | awk '{print $NF}'
  fi
}

# request <url> <output file> <max seconds> [curl options...]: sets CODE_HTTP (000 without an
# answer). A CA file is tried first, then the system trust (the Argos address may carry a public
# certificate while the collector uses a private one). No redirect is followed.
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
    # 35, 60 and 77: this source does not trust the certificate; try the next.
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

# download <url> <file> <what>: GET with up to five tries while the server answers 429 or 503
# (downloads have a concurrency limit); sets CODE_HTTP.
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
    info "  the Argos server is busy ($CODE_HTTP); $3 again in $d_wait s"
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
        expired) fail "the enrollment code has expired: create a new one under Administration > Integrations > Host agents > Add hosts" ;;
        exhausted) fail "the enrollment code has been used as often as it allows: create a new one (Administration > Integrations > Host agents > Add hosts)" ;;
        revoked) fail "the enrollment code was revoked: ask an administrator for a new one" ;;
        *) fail "the Argos server does not know this enrollment code: check that it was copied whole, or create a new one" ;;
      esac
      ;;
    400:enroll_kind_mismatch)
      fail "this is an enrollment code for a Java agent: install it with $URL/install/java.sh (the host agent needs a host code)"
      ;;
    400:*) fail "the Argos server refused the request (HTTP 400 ${e_code:-}): is it a server of this version?" ;;
    429:*)
      fail "too many failed enrollment attempts from this address: wait 10 minutes and try again with a valid code"
      ;;
    409:secret_unavailable) fail "the Argos server cannot issue the token now (master key unavailable): ask an administrator" ;;
    000:*) fail "the Argos server did not answer" ;;
    *) fail "the Argos server answered HTTP $1${e_code:+ ($e_code)} to the enrollment" ;;
  esac
}

# unpack: the scripts into $WORK/x; only argos-host-agent/ and the files below it.
unpack() {
  tar -tzf "$TARBALL" >"$WORK/list" 2>/dev/null || fail "argos-host-agent.tar.gz cannot be read (nothing was changed)"
  while IFS= read -r entry; do
    case $entry in
      argos-host-agent/ | argos-host-agent/*) ;;
      *) fail "argos-host-agent.tar.gz holds an unexpected entry (nothing was changed)" ;;
    esac
    case $entry in
      *..*) fail "argos-host-agent.tar.gz holds an unexpected entry (nothing was changed)" ;;
    esac
  done <"$WORK/list"
  mkdir "$WORK/x"
  tar -xzf "$TARBALL" -C "$WORK/x" >/dev/null 2>&1 || fail "argos-host-agent.tar.gz cannot be unpacked (nothing was changed)"
  SCRIPTS=$WORK/x/argos-host-agent
  for f in install.sh lib.sh config.yaml.tmpl argos-host-agent-sync; do
    [ -f "$SCRIPTS/$f" ] || fail "argos-host-agent.tar.gz has no $f (nothing was changed)"
  done
}

# fetch_package <file> <SHA-256>: sets PACKAGE to the downloaded file, or leaves it empty (404:
# install.sh downloads it from GitHub).
fetch_package() {
  download "$URL/downloads/host-agent/$1" "$WORK/$1" "the collector package"
  case $CODE_HTTP in
    200)
      p_actual=$(sha256_of "$WORK/$1")
      [ "$p_actual" = "$2" ] ||
        fail "$1 from the Argos server is not otelcol-contrib for linux/$ARCH (SHA-256 $p_actual, expected $2); nothing was changed"
      PACKAGE=$WORK/$1
      info "Collector package: $1 from the Argos server (SHA-256 checked)"
      ;;
    404)
      rm -f "$WORK/$1"
      info "The Argos server does not have $1; install.sh downloads it from GitHub (SHA-256 checked)"
      ;;
    *) fail "the Argos server answered HTTP $CODE_HTTP for $URL/downloads/host-agent/$1 (nothing was changed)" ;;
  esac
}

# run_install <arguments...>: install.sh of the downloaded scripts; its output masked; its exit code
# ends this script when it fails.
run_install() {
  rm -f "$WORK/install.rc"
  {
    i_rc=0
    sh "$SCRIPTS/install.sh" "$@" </dev/null 2>&1 || i_rc=$?
    echo "$i_rc" >"$WORK/install.rc"
  } | mask
  i_rc=$(cat "$WORK/install.rc" 2>/dev/null || echo 1)
  case $i_rc in '' | *[!0-9]*) i_rc=1 ;; esac
  if [ "$i_rc" -ne 0 ]; then
    printf 'ERROR: install.sh failed (exit %s, above).\n' "$i_rc" >&2
    if [ -z "$INSTALLED" ]; then
      echo "The host token issued for this host is not used: fix the cause and run the same command again (an administrator can revoke the unused token under Administration > Integrations > Host agents)." >&2
    fi
    exit "$i_rc"
  fi
}

# upgrade: an installed host gets the scripts and the collector package of the Argos server; the
# token, the policy and the settings stay (install.sh --upgrade). The code is not used.
upgrade() {
  if [ -n "$CODE" ]; then
    info "This host has the agent installed: upgrading it (the enrollment code is not used)"
  else
    info "This host has the agent installed: upgrading it"
  fi
  CODE=
  inst_api=$(sed -n 's/^api_url //p' "$CONF_DIR/install.conf" | head -n 1)
  if [ -n "$inst_api" ] && [ "$inst_api" != "$URL" ]; then
    warn "this host takes its remote settings from $(printf '%s' "$inst_api" | LC_ALL=C tr -cd '[:print:]' | cut -c1-200), not from $URL; the upgrade keeps that"
  fi
  # Without a code the server states the SHA-256 in the ETag of the download ("sha256-<hex>").
  stated=$(header_value etag | sed -n 's/^\(W\/\)\{0,1\}"sha256-\([0-9a-fA-F]\{64\}\)"$/\2/p')
  if [ -n "$stated" ]; then
    stated=$(lower "$stated")
    actual=$(sha256_of "$TARBALL")
    [ "$actual" = "$stated" ] ||
      fail "argos-host-agent.tar.gz is not the file the Argos server states (SHA-256 $actual, expected $stated); nothing was changed"
  fi
  unpack
  version=$(sed -n 's/^COLLECTOR_VERSION=//p' "$SCRIPTS/install.sh" | head -n 1)
  matches "$version" '^[0-9]{1,4}\.[0-9]{1,4}\.[0-9]{1,4}$' || fail "the scripts name no collector version (nothing was changed)"
  case $ARCH:$FORMAT in
    amd64:rpm) const=SHA256_AMD64_RPM ;;
    arm64:rpm) const=SHA256_ARM64_RPM ;;
    amd64:tar.gz) const=SHA256_AMD64_TAR ;;
    *) const=SHA256_ARM64_TAR ;;
  esac
  pinned=$(sed -n "s/^$const=//p" "$SCRIPTS/install.sh" | head -n 1)
  matches "$pinned" '^[0-9a-f]{64}$' || fail "the scripts name no SHA-256 for the package (nothing was changed)"
  PACKAGE=
  fetch_package "otelcol-contrib_${version}_linux_$ARCH.$FORMAT" "$pinned"
  if [ -n "$PACKAGE" ]; then
    run_install --upgrade --package "$PACKAGE"
  else
    run_install --upgrade --download
  fi
  info ""
  info "Upgraded: the token, the policy and the settings of this host are unchanged. Open $URL/hosts to see it."
}

main "$@"

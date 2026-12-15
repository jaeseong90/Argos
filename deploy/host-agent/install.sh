#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
#
# Argos host agent installer (docs/27 section 3.3, ADR-0011 C-336, C-340, C-342 to C-344).
#
# Installs the upstream OpenTelemetry Collector contrib distribution (otelcol-contrib, pinned
# version and SHA-256 below) with the Argos configuration rendered from config.yaml.tmpl next to
# this script, as the systemd service argos-host-agent.service. The options, their checks, the
# local policy and the renderer are in lib.sh next to this script, which is installed with the
# template to /opt/argos-host-agent so that argos-host-agent-sync uses the same code.
#
# Two modes. Local (no --api-url): the collection options given here are the configuration.
# Remote (--api-url https://<argos>): the collection options come from the collection profile the
# Argos server assigns to this host; argos-host-agent-sync (a systemd timer, every minute) fetches
# them with the host token, checks them against the local policy /etc/argos-host-agent/policy
# (root only; remote settings never go beyond it), renders, validates and applies them.
#
# The host token is read from a file and stored in /etc/argos-host-agent/token (0600, a systemd
# EnvironmentFile); it is never printed, never put on a command line and never written into the
# configuration. With log options (ADR-0011 C-340) the agent also tails log files and the system
# journal; offsets and the sending queue (at most 1 GiB) are kept in /var/lib/argos-host-agent.
#
# Supported: Rocky Linux, RHEL and AlmaLinux 8 and 9, Amazon Linux 2023 (rpm or tar.gz), Ubuntu
# 22.04 and 24.04, Debian 12 (tar.gz), and Amazon Linux 2 (systemd 219: a compatibility unit
# without ambient capabilities), on x86_64 and aarch64 with systemd. Run as root. POSIX sh.
#
# Usage: see --help. Exit codes: 0 done, 1 failure, 2 usage error.

set -eu
# No file name expansion anywhere: process regular expressions and log globs hold * and ?.
set -f

COLLECTOR_VERSION=0.166.0
RELEASES=https://github.com/open-telemetry/opentelemetry-collector-releases/releases/download
SHA256_AMD64_RPM=ccf0bcc6c331d651a3e1b6362ebf0591b9e4d47af3aa7fd5b69e8c6a7a1099b0
SHA256_ARM64_RPM=c325aadde9299527090e554b3252689938e9524536dc134d6ecf46e53fb02078
SHA256_AMD64_TAR=928cb39c115d428c53211818b7e33cd8b26810b8896dc74e0bd13b8d1457c391
SHA256_ARM64_TAR=595e0f99e24d6e161f6fb4a0deea28ac18c4b93c5a4ee482fd3c0f85cbf15582

SCRIPT_DIR=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
if [ ! -r "$SCRIPT_DIR/lib.sh" ]; then
  echo "ERROR: lib.sh is missing next to install.sh (copy the whole host-agent directory)" >&2
  exit 1
fi
# shellcheck source-path=SCRIPTDIR source=lib.sh
. "$SCRIPT_DIR/lib.sh"
HA_TEMPLATE=$SCRIPT_DIR/config.yaml.tmpl

SERVICE=argos-host-agent
SYNC_SERVICE=argos-host-agent-sync
AGENT_USER=argos-host-agent
CONF_DIR=$HA_CONF_DIR
OPT_DIR=$HA_OPT_DIR
STATE_DIR=$HA_STATE_DIR
UNIT_DIR=/etc/systemd/system
UNIT_FILE=$UNIT_DIR/$SERVICE.service
SYNC_UNIT_FILE=$UNIT_DIR/$SYNC_SERVICE.service
SYNC_TIMER_FILE=$UNIT_DIR/$SYNC_SERVICE.timer
NL=$HA_NL
TAB=$HA_TAB

usage() {
  cat <<'EOF'
Usage: install.sh --server <host:port> --token-file <file> --api-url <https://argos> [policy options]
       install.sh --server <host:port> --token-file <file> [collection options]   (local mode)
       install.sh --upgrade (--package <file> | --download)
       install.sh --print-config --server <host:port> [options]
       install.sh --uninstall

Installs the Argos host agent (OpenTelemetry Collector contrib 0.166.0 with the Argos
configuration) as the systemd service argos-host-agent.

Installation options:
  --server <host:port>        The Argos collector address (port 9100 by default on the server).
  --token-file <file>         A file holding the host token (argos_h_...). Issue one under
                              Administration > Integrations > Host agents. The token is copied to
                              /etc/argos-host-agent/token (0600) and never printed.
  --ca-file <pem>             The CA certificate that signed the server's collector certificate
                              (copied to /etc/argos-host-agent/ca.pem). Default: the system trust.
                              Remote settings also trust it for the API address.
  --server-name <name>        The TLS server name to verify when it differs from the address.
  --plaintext                 Connect without TLS (evaluation and demo servers only); also allows
                              an http:// --api-url.
  --ec2 auto|on|off           Add the EC2 detector (instance id, region, zone, type) from the
                              instance metadata service. Default: auto (on when this is EC2).
  --telemetry-port <port>     The port on 127.0.0.1 where the agent serves its own metrics (1024
                              to 65535, not 4317 or 4318). Default: 8888; give another one when
                              8888 is taken. Never a remote setting.
  --package <file>            An otelcol-contrib 0.166.0 package for this machine: the .rpm or
                              the linux .tar.gz from the OpenTelemetry release (the SHA-256 must
                              match the pinned value). This is the default way to install.
  --download                  Download the pinned package from GitHub instead (HTTPS, SHA-256
                              checked). Needs curl and access to github.com.

Remote settings (install once, change the collection from the Argos server):
  --api-url <url>             The Argos address users open (https://argos.example.com), which this
                              host must reach. Turns remote settings on: the collection options
                              come from the host's collection profile (Administration >
                              Integrations > Host agents), checked every minute by the timer
                              argos-host-agent-sync. Needs curl. Collection options are refused.
  --remote-settings on|off    Turn remote settings off although --api-url is given (local mode).
  --allow-log-root <dir>      Also allow remote log options under this directory (repeat). By
                              default: /var/log /opt /srv /data /app /apps /home.
  --allow-log-pattern <glob>  Also allow log files named like this (repeat; for example '*.json').
                              By default: *.log *.out *.err *.txt *_log *access_log* catalina.*
                              and files right under /var/log without an extension.
  --deny-remote <feature>     Never let remote settings turn this on (repeat): logs, journald,
                              process, http_check, custom_metrics. Leaves out the capability the
                              feature needs. The policy is /etc/argos-host-agent/policy (root).
                              Secrets (/etc/shadow, keys, .ssh), /root, /proc, /sys, /dev, /run
                              and the agent's own files are refused whatever the policy says.

Collection options (local mode; in remote mode they are the lines of a profile):
  --env <env>                 The environment of this host (for example prod).
  --process <name>[=<regex>]  Watch a process: its count, CPU and memory, and an alert when it is
                              missing. <name> matches the executable name exactly; <regex> is an
                              RE2 expression over the executable name. Repeat, at most 50.
  --top-processes <n>         Report every process every 30 s; the server keeps the top <n> by CPU
                              and by memory, by name (0 to 50, default 0: off). No command lines,
                              users or pids.
  --nginx-status-url <url>    Read an nginx stub_status page on this host
                              (http://127.0.0.1[:port]/path or http://localhost[:port]/path).
                              Repeat, at most 8. Default: off.
  --http-check <name>=<url>   Request <url> (http or https) every 30 s and report up, status and
                              time as the check <name> (the URL is not sent). At most 20.
  --custom-metrics-otlp       Accept custom metrics over OTLP on 127.0.0.1:4317 (gRPC) and
                              127.0.0.1:4318 (HTTP).
  --custom-metrics-statsd <port>
                              Accept custom metrics over DogStatsD on UDP 127.0.0.1:<port>
                              (1024 to 65535; pick another port than 8125 while a Datadog Agent
                              runs).
  --log <glob>[=<source>]     Send the lines of these log files (an absolute path; * ? [ ] and **
                              for directories; compressed files are skipped). <source> names
                              them in the Logs screen (lower-case, default file). Multi-line
                              stack traces stay one entry. Repeat, at most 20 options and 500
                              files in all.
  --nginx-access-log <path>   Send an nginx access log (combined format, optionally with
                              \$request_time and the upstream fields); the server counts requests
                              by status class and request time. Repeat, at most 8.
  --nginx-error-log <path>    Send an nginx error log (severity and upstream failure cause).
                              Repeat, at most 8.
  --journald[=<unit>,...]     Send the system journal (info and above), every unit or the
                              listed ones (at most 50). Only the message, priority, identifier
                              and unit of an entry are sent.
                              Log options keep read offsets and up to 1 GiB of unsent lines in
                              /var/lib/argos-host-agent, so nothing is lost while the server is
                              unreachable. File options give the agent CAP_DAC_READ_SEARCH.

Other:
  --upgrade                   Replace otelcol-contrib and the scripts with the ones of this
                              directory (with --package or --download); the token, the policy
                              and the settings stay. The Argos server never upgrades hosts.
  --print-config              Print the configuration this host would get and exit (no root,
                              no changes, no token needed). With --api-url and
                              --settings-file <file>, the configuration of those remote settings.
  --uninstall                 Stop and remove the services, the configuration, the token, the
                              policy, the state and user, and the otelcol-contrib package this
                              script installed.
  -h, --help                  This help.
EOF
}

# install.sh's messages name --help after a usage error.
ha_usage() {
  echo "ERROR: $HA_CONTEXT$*" >&2
  echo "Run install.sh --help for the options." >&2
  exit 2
}

usage_error() {
  ha_usage "$@"
}

fail() {
  ha_fail "$@"
}

info() {
  echo "$*"
}

# --- options -------------------------------------------------------------------------------------

SERVER=
TOKEN_FILE=
CA_FILE=
SERVER_NAME=
PLAINTEXT=
EC2_MODE=auto
PACKAGE=
DOWNLOAD=
PRINT_CONFIG=
UNINSTALL=
UPGRADE=
API_URL=
REMOTE_SETTINGS=
SETTINGS_FILE=
ALLOW_ROOTS=
ALLOW_PATTERNS=
DENY_FEATURES=
TELEMETRY_PORT=
# The collection options as lines "<name><TAB><1 with a value, else 0><TAB><value>", checked by
# lib.sh once the mode is known.
COLLECT=
COLLECT_NAMES=
INSTALL_ONLY=

need_value() {
  [ $# -ge 2 ] && [ -n "$2" ] || usage_error "$1 needs a value"
  case $2 in
    *"$NL"* | *"$TAB"*) usage_error "$1: a value is one line without tabs" ;;
  esac
}

collect() {
  # collect <name> [<value>]
  if [ $# -ge 2 ]; then
    COLLECT=$COLLECT$1${TAB}1$TAB$2$NL
  else
    COLLECT=$COLLECT$1${TAB}0$TAB$NL
  fi
  case " $COLLECT_NAMES " in
    *" ${1%%=*} "*) ;;
    *) COLLECT_NAMES=${COLLECT_NAMES:+$COLLECT_NAMES }${1%%=*} ;;
  esac
}

while [ $# -gt 0 ]; do
  case $1 in
    --server) need_value "$@"; SERVER=$2; INSTALL_ONLY=1; shift 2 ;;
    --token-file) need_value "$@"; TOKEN_FILE=$2; INSTALL_ONLY=1; shift 2 ;;
    --ca-file) need_value "$@"; CA_FILE=$2; INSTALL_ONLY=1; shift 2 ;;
    --server-name) need_value "$@"; SERVER_NAME=$2; INSTALL_ONLY=1; shift 2 ;;
    --plaintext) PLAINTEXT=1; INSTALL_ONLY=1; shift ;;
    --ec2) need_value "$@"; EC2_MODE=$2; INSTALL_ONLY=1; shift 2 ;;
    --api-url) need_value "$@"; API_URL=${2%/}; INSTALL_ONLY=1; shift 2 ;;
    --remote-settings) need_value "$@"; REMOTE_SETTINGS=$2; INSTALL_ONLY=1; shift 2 ;;
    --allow-log-root) need_value "$@"; ALLOW_ROOTS=$ALLOW_ROOTS$2$NL; INSTALL_ONLY=1; shift 2 ;;
    --allow-log-pattern) need_value "$@"; ALLOW_PATTERNS=$ALLOW_PATTERNS$2$NL; INSTALL_ONLY=1; shift 2 ;;
    --deny-remote) need_value "$@"; DENY_FEATURES=$DENY_FEATURES$2$NL; INSTALL_ONLY=1; shift 2 ;;
    --telemetry-port) need_value "$@"; TELEMETRY_PORT=$2; INSTALL_ONLY=1; shift 2 ;;
    --settings-file) need_value "$@"; SETTINGS_FILE=$2; shift 2 ;;
    --journald | --journald=* | --custom-metrics-otlp) collect "$1"; shift ;;
    --env | --process | --nginx-status-url | --log | --nginx-access-log | --nginx-error-log | \
      --top-processes | --http-check | --custom-metrics-statsd)
      need_value "$@"
      collect "$1" "$2"
      shift 2
      ;;
    --package) need_value "$@"; PACKAGE=$2; shift 2 ;;
    --download) DOWNLOAD=1; shift ;;
    --print-config) PRINT_CONFIG=1; shift ;;
    --upgrade) UPGRADE=1; shift ;;
    --uninstall) UNINSTALL=1; shift ;;
    -h | --help) usage; exit 0 ;;
    *) usage_error "unknown option: $1" ;;
  esac
done

# --- uninstall -----------------------------------------------------------------------------------

require_root() {
  [ "$(id -u)" = 0 ] || fail "run install.sh as root (sudo sh install.sh ...)"
}

if [ -n "$UNINSTALL" ]; then
  require_root
  if command -v systemctl >/dev/null 2>&1; then
    systemctl disable --now "$SYNC_SERVICE.timer" >/dev/null 2>&1 || true
    systemctl stop "$SYNC_SERVICE.service" >/dev/null 2>&1 || true
    systemctl disable --now "$SERVICE.service" >/dev/null 2>&1 || true
  fi
  rm -f "$UNIT_FILE" "$SYNC_UNIT_FILE" "$SYNC_TIMER_FILE"
  if command -v systemctl >/dev/null 2>&1; then
    systemctl daemon-reload >/dev/null 2>&1 || true
  fi
  if [ -f "$CONF_DIR/installed-rpm" ] && command -v rpm >/dev/null 2>&1; then
    rpm -e otelcol-contrib >/dev/null 2>&1 || echo "WARN: the otelcol-contrib package could not be removed" >&2
  fi
  rm -rf "$CONF_DIR" "$OPT_DIR" "$STATE_DIR"
  if id "$AGENT_USER" >/dev/null 2>&1; then
    userdel "$AGENT_USER" >/dev/null 2>&1 || echo "WARN: the user $AGENT_USER could not be removed" >&2
  fi
  info "The Argos host agent is removed."
  exit 0
fi

if [ -n "$PACKAGE" ] && [ -n "$DOWNLOAD" ]; then
  usage_error "--package and --download exclude each other"
fi
[ -f "$HA_TEMPLATE" ] || fail "config.yaml.tmpl is missing next to install.sh"

# --- upgrade (ADR-0011 C-344 (1)): the token, the policy and the settings stay --------------------

if [ -n "$UPGRADE" ]; then
  if [ -n "$INSTALL_ONLY" ] || [ -n "$COLLECT" ] || [ -n "$PRINT_CONFIG" ] || [ -n "$SETTINGS_FILE" ]; then
    usage_error "--upgrade takes only --package or --download (the installation's settings stay; to change them run the installation again)"
  fi
fi

# --- validation (the same rules as the server's configuration generator) -------------------------

if [ -z "$UPGRADE" ]; then
  [ -n "$SERVER" ] || usage_error "--server <host:port> is required"
  ha_check_server "$SERVER" || usage_error "--server is host:port"
  if [ -n "$SERVER_NAME" ]; then
    ha_matches "$SERVER_NAME" '^[A-Za-z0-9.-]{1,253}$' || usage_error "--server-name is a host name"
  fi
  if [ -n "$PLAINTEXT" ] && [ -n "$CA_FILE" ]; then
    usage_error "--plaintext and --ca-file exclude each other"
  fi
  case $EC2_MODE in
    auto | on | off) ;;
    *) usage_error "--ec2 is auto, on or off" ;;
  esac
  case $REMOTE_SETTINGS in
    '' | on | off) ;;
    *) usage_error "--remote-settings is on or off" ;;
  esac
  if [ -n "$TELEMETRY_PORT" ] && ! ha_check_telemetry_port "$TELEMETRY_PORT"; then
    usage_error "--telemetry-port is a TCP port from 1024 to 65535 (not 4317 or 4318, the custom metrics ports)"
  fi
  if [ -n "$API_URL" ]; then
    if ! ha_check_api_url "$API_URL"; then
      usage_error "--api-url is https://<host>[:port][/path] without user information, query or spaces (http:// only with --plaintext)"
    fi
  elif [ "$REMOTE_SETTINGS" = on ]; then
    usage_error "--remote-settings on needs --api-url"
  fi
  INSTALL_MODE=local
  if [ -n "$API_URL" ] && [ "$REMOTE_SETTINGS" != off ]; then INSTALL_MODE=remote; fi

  # The local policy: the defaults and the policy options.
  ha_policy_defaults
  IFS=$NL
  for r in $ALLOW_ROOTS; do
    IFS=$HA_DEFAULT_IFS
    ha_policy_add_root "$r"
    IFS=$NL
  done
  for r in $ALLOW_PATTERNS; do
    IFS=$HA_DEFAULT_IFS
    ha_policy_add_pattern "$r"
    IFS=$NL
  done
  for r in $DENY_FEATURES; do
    IFS=$HA_DEFAULT_IFS
    ha_policy_deny "$r"
    IFS=$NL
  done
  IFS=$HA_DEFAULT_IFS
  if [ -n "$TELEMETRY_PORT" ]; then POLICY_TELEMETRY_PORT=$(ha_strip_zeros "$TELEMETRY_PORT"); fi
  if [ "$INSTALL_MODE" = local ] && [ -n "$ALLOW_ROOTS$ALLOW_PATTERNS$DENY_FEATURES" ]; then
    ha_warn "--allow-log-root, --allow-log-pattern and --deny-remote limit remote settings only; this is a local-mode installation (no --api-url)"
  fi

  if [ -n "$SETTINGS_FILE" ]; then
    [ -n "$PRINT_CONFIG" ] && [ "$INSTALL_MODE" = remote ] ||
      usage_error "--settings-file is for --print-config with --api-url (the configuration of those remote settings)"
  fi
  if [ "$INSTALL_MODE" = remote ] && [ -n "$COLLECT" ]; then
    usage_error "with --api-url the collection options come from the host's collection profile on the Argos server (Administration > Integrations > Host agents); leave out $COLLECT_NAMES, or install in local mode with --remote-settings off"
  fi

  # The collection options (local mode).
  ha_reset
  IFS=$NL
  for line in $COLLECT; do
    IFS=$HA_DEFAULT_IFS
    c_name=${line%%"$TAB"*}
    c_rest=${line#*"$TAB"}
    c_has=${c_rest%%"$TAB"*}
    c_value=${c_rest#*"$TAB"}
    if [ "$c_has" = 1 ]; then
      ha_option "$c_name" "$c_value"
    else
      ha_option "$c_name"
    fi
    IFS=$NL
  done
  IFS=$HA_DEFAULT_IFS
  SETTINGS_MODE=$INSTALL_MODE
  SETTINGS_VERSION=0
fi

# --- EC2 -----------------------------------------------------------------------------------------

is_ec2() {
  for f in /sys/devices/virtual/dmi/id/board_asset_tag /sys/devices/virtual/dmi/id/sys_vendor \
    /sys/hypervisor/uuid; do
    if [ -r "$f" ]; then
      v=$(cat "$f" 2>/dev/null || true)
      case $v in
        i-* | ec2* | EC2* | "Amazon EC2"*) return 0 ;;
      esac
    fi
  done
  return 1
}

EC2=
case $EC2_MODE in
  on) EC2=1 ;;
  auto) if is_ec2; then EC2=1; fi ;;
esac

HA_WORK=$(mktemp -d "${TMPDIR:-/tmp}/argos-host-agent.XXXXXX")
trap 'rm -rf "$HA_WORK"' EXIT INT TERM

if [ -n "$PRINT_CONFIG" ]; then
  if [ -n "$SETTINGS_FILE" ]; then
    [ -r "$SETTINGS_FILE" ] || fail "the settings file cannot be read"
    HA_POLICY=1
    ha_parse_settings "$SETTINGS_FILE"
    HA_POLICY=
    SETTINGS_MODE=remote
  fi
  ha_finish
  ca=
  if [ -n "$CA_FILE" ]; then ca=$CONF_DIR/ca.pem; fi
  ha_render "$COLLECTOR_VERSION" "$ca"
  exit 0
fi

# --- installation --------------------------------------------------------------------------------

require_root
command -v systemctl >/dev/null 2>&1 || fail "systemd (systemctl) is required"

if [ -n "$UPGRADE" ]; then
  [ -r "$CONF_DIR/install.conf" ] ||
    fail "there is no installation to upgrade ($CONF_DIR/install.conf is missing; install first)"
  OLD_FORMAT=
  ha_conf_read "$CONF_DIR/install.conf"
  OLD_FORMAT=$FORMAT
  OLD_BINARY=$BINARY
  if [ -r "$CONF_DIR/policy" ]; then
    ha_policy_load "$CONF_DIR/policy"
  else
    ha_policy_defaults
  fi
  ha_reset
  if [ "$INSTALL_MODE" = local ] && [ -r "$CONF_DIR/options" ]; then
    ha_parse_settings "$CONF_DIR/options"
  fi
  ha_finish
else
  [ -n "$TOKEN_FILE" ] || usage_error "--token-file <file> is required"
  [ -r "$TOKEN_FILE" ] || fail "the token file cannot be read"
  TOKEN=$(tr -d ' \t\r\n' <"$TOKEN_FILE")
  ha_matches "$TOKEN" '^argos_h_[A-Za-z0-9_-]{43}$' ||
    fail "the token file does not hold a host token (argos_h_...); issue one under Administration > Integrations > Host agents"
  if [ -n "$CA_FILE" ]; then
    [ -r "$CA_FILE" ] || fail "the CA file cannot be read"
    grep -q 'BEGIN CERTIFICATE' "$CA_FILE" || fail "the CA file is not a PEM certificate"
  fi
  if [ "$INSTALL_MODE" = remote ]; then
    command -v curl >/dev/null 2>&1 || fail "remote settings (--api-url) need curl on this host"
  fi
  ha_finish
  if [ -n "$FILE_LOGS" ]; then
    LOG_FILES=$(ha_count_all_logs 1)
    [ "$LOG_FILES" -le "$HA_MAX_LOG_FILES" ] ||
      fail "the log options match more than $HA_MAX_LOG_FILES files; narrow the patterns"
  fi
fi

# --- the collector's ports (docs/27 section 3.3.13) ---------------------------------------------
# Another process listening on a port the collector needs (its own metrics, custom metrics) would
# keep it from starting: the installation stops here, before anything changes. The collector of an
# earlier installation may hold them (it is restarted with the new configuration).

collector_pid() {
  c_pid=$(systemctl show -p MainPID "$SERVICE.service" 2>/dev/null | sed -n 's/^MainPID=//p')
  case $c_pid in '' | *[!0-9]*) c_pid=0 ;; esac
  printf '%s' "$c_pid"
}
RUNNING_CONFIG=
if [ -r "$CONF_DIR/install.conf" ]; then
  RUNNING_CONFIG=$( (ha_conf_read "$CONF_DIR/install.conf" && printf '%s' "$CONFIG_PATH") 2>/dev/null || true)
fi
if [ -n "$UPGRADE" ] && [ "$INSTALL_MODE" = remote ] && [ -f "$CONFIG_PATH" ]; then
  PORTS_CONFIG=$CONFIG_PATH
else
  PORTS_CONFIG=$HA_WORK/ports.yaml
  SETTINGS_MODE=$INSTALL_MODE
  SETTINGS_VERSION=0
  ha_render "$COLLECTOR_VERSION" "" >"$PORTS_CONFIG"
fi
if ! PORT_HIT=$(ha_port_check "$PORTS_CONFIG" "$RUNNING_CONFIG" "$(collector_pid)"); then
  # shellcheck disable=SC2086 # port, protocol and role
  fail "$(ha_port_reason $PORT_HIT)"
fi

OS_TEXT=
if [ -r /etc/os-release ]; then
  os_id=$(. /etc/os-release && printf '%s' "${ID:-}")
  os_version=$(. /etc/os-release && printf '%s' "${VERSION_ID:-}")
  case "$os_id:$os_version" in
    rocky:8* | rocky:9* | rhel:8* | rhel:9* | almalinux:8* | almalinux:9* | amzn:2023* | amzn:2 | \
      ubuntu:22.04 | ubuntu:24.04 | debian:12*) ;;
    *) echo "WARN: $os_id $os_version is not a tested system (Rocky Linux, RHEL and AlmaLinux 8 and 9, Amazon Linux 2023 and 2, Ubuntu 22.04 and 24.04, Debian 12); continuing" >&2 ;;
  esac
  OS_TEXT="$os_id $os_version"
fi

# systemd 235 and later: StateDirectory and ambient capabilities. Older (Amazon Linux 2: 219): a
# compatibility unit without them (ADR-0011 C-344 (4)); this script creates the state directory.
SYSTEMD_VERSION=$(systemctl --version 2>/dev/null | awk 'NR == 1 { print $2 }' | sed 's/[^0-9].*//')
[ -n "$SYSTEMD_VERSION" ] || SYSTEMD_VERSION=0
UNIT_KIND=full
if [ "$SYSTEMD_VERSION" -lt 235 ]; then UNIT_KIND=compat; fi

case $(uname -m) in
  x86_64 | amd64) ARCH=amd64 ;;
  aarch64 | arm64) ARCH=arm64 ;;
  *) fail "unsupported machine $(uname -m) (x86_64 or aarch64)" ;;
esac

sha256() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  else
    openssl dgst -sha256 "$1" | awk '{print $NF}'
  fi
}

if [ -n "$DOWNLOAD" ]; then
  command -v curl >/dev/null 2>&1 || fail "--download needs curl"
  if command -v rpm >/dev/null 2>&1; then FORMAT=rpm; else FORMAT=tar.gz; fi
  PACKAGE=$HA_WORK/otelcol-contrib_${COLLECTOR_VERSION}_linux_$ARCH.$FORMAT
  info "Downloading otelcol-contrib $COLLECTOR_VERSION ($ARCH, $FORMAT) from GitHub"
  curl -fsSL --proto '=https' --tlsv1.2 -o "$PACKAGE" \
    "$RELEASES/v$COLLECTOR_VERSION/otelcol-contrib_${COLLECTOR_VERSION}_linux_$ARCH.$FORMAT" ||
    fail "the download failed"
fi
[ -n "$PACKAGE" ] || usage_error "--package <otelcol-contrib rpm or tar.gz> or --download is required"
[ -r "$PACKAGE" ] || fail "the package cannot be read"
case $PACKAGE in
  *.rpm) FORMAT=rpm ;;
  *.tar.gz | *.tgz) FORMAT=tar.gz ;;
  *) fail "the package is an .rpm or a .tar.gz" ;;
esac
case $ARCH:$FORMAT in
  amd64:rpm) EXPECTED=$SHA256_AMD64_RPM ;;
  arm64:rpm) EXPECTED=$SHA256_ARM64_RPM ;;
  amd64:tar.gz) EXPECTED=$SHA256_AMD64_TAR ;;
  arm64:tar.gz) EXPECTED=$SHA256_ARM64_TAR ;;
esac
ACTUAL=$(sha256 "$PACKAGE")
[ "$ACTUAL" = "$EXPECTED" ] ||
  fail "the package is not otelcol-contrib $COLLECTOR_VERSION for linux/$ARCH (SHA-256 $ACTUAL, expected $EXPECTED)"

if [ "$FORMAT" = rpm ]; then
  command -v rpm >/dev/null 2>&1 || fail "an .rpm package needs rpm; use the .tar.gz"
  rpm -U --replacepkgs --oldpackage "$PACKAGE" || fail "the otelcol-contrib package could not be installed"
  # The package's own service would run a second collector with its sample configuration.
  systemctl disable --now otelcol-contrib.service >/dev/null 2>&1 || true
  BINARY=/usr/bin/otelcol-contrib
else
  command -v tar >/dev/null 2>&1 || fail "a .tar.gz package needs tar"
  mkdir -p "$OPT_DIR/bin" "$HA_WORK/tar"
  tar -xzf "$PACKAGE" -C "$HA_WORK/tar" otelcol-contrib || fail "the archive has no otelcol-contrib"
  install -m 0755 "$HA_WORK/tar/otelcol-contrib" "$OPT_DIR/bin/otelcol-contrib.new"
  mv -f "$OPT_DIR/bin/otelcol-contrib.new" "$OPT_DIR/bin/otelcol-contrib"
  BINARY=$OPT_DIR/bin/otelcol-contrib
fi
[ -x "$BINARY" ] || fail "$BINARY is missing after the installation"
VERSION=$("$BINARY" --version 2>/dev/null | awk '{print $NF}' | sed 's/^v//')
ha_matches "$VERSION" '^[A-Za-z0-9._+-]{1,64}$' || VERSION=$COLLECTOR_VERSION
if [ -n "$UPGRADE" ] && [ "$OLD_FORMAT" = rpm ] && [ "$FORMAT" = tar.gz ] && command -v rpm >/dev/null 2>&1; then
  rpm -e otelcol-contrib >/dev/null 2>&1 || true
  rm -f "$CONF_DIR/installed-rpm"
fi
if [ -n "$UPGRADE" ] && [ "$OLD_FORMAT" = tar.gz ] && [ "$FORMAT" = rpm ]; then
  rm -f "$OLD_BINARY"
fi

if ! id "$AGENT_USER" >/dev/null 2>&1; then
  command -v useradd >/dev/null 2>&1 || fail "useradd is required to create the user $AGENT_USER"
  useradd --system --no-create-home --home-dir / --shell /sbin/nologin "$AGENT_USER" ||
    fail "the user $AGENT_USER could not be created"
fi

umask 077
mkdir -p "$CONF_DIR"
chmod 0750 "$CONF_DIR"
chown "root:$AGENT_USER" "$CONF_DIR"
if [ "$FORMAT" = rpm ]; then
  : >"$CONF_DIR/installed-rpm"
fi
# The state directory (log offsets, the log queue, remote settings): systemd 235 and later also
# keep it with StateDirectory=; Amazon Linux 2 relies on this.
mkdir -p "$STATE_DIR"
chmod 0700 "$STATE_DIR"
chown "$AGENT_USER:$AGENT_USER" "$STATE_DIR"

# The scripts and the template the sync timer uses (root-owned: the agent user cannot change them).
umask 022
mkdir -p "$OPT_DIR/bin"
chmod 0755 "$OPT_DIR" "$OPT_DIR/bin"
install -m 0644 "$SCRIPT_DIR/lib.sh" "$OPT_DIR/lib.sh"
install -m 0644 "$HA_TEMPLATE" "$OPT_DIR/config.yaml.tmpl"
if [ -f "$SCRIPT_DIR/argos-host-agent-sync" ]; then
  install -m 0755 "$SCRIPT_DIR/argos-host-agent-sync" "$OPT_DIR/bin/argos-host-agent-sync"
elif [ "$INSTALL_MODE" = remote ]; then
  fail "argos-host-agent-sync is missing next to install.sh (copy the whole host-agent directory)"
fi
umask 077

if [ -z "$UPGRADE" ]; then
  # EnvironmentFile: systemd reads it as root before starting the services as the agent user.
  printf 'ARGOS_HOST_TOKEN=%s\n' "$TOKEN" >"$CONF_DIR/token.new"
  chmod 0600 "$CONF_DIR/token.new"
  chown root:root "$CONF_DIR/token.new"
  mv -f "$CONF_DIR/token.new" "$CONF_DIR/token"
  TOKEN=
  CA_PATH=
  if [ -n "$CA_FILE" ]; then
    CA_PATH=$CONF_DIR/ca.pem
    cp "$CA_FILE" "$CA_PATH.new"
    chmod 0644 "$CA_PATH.new"
    mv -f "$CA_PATH.new" "$CA_PATH"
  else
    rm -f "$CONF_DIR/ca.pem"
  fi
  if [ "$INSTALL_MODE" = remote ]; then
    CONFIG_PATH=$STATE_DIR/config.yaml
  else
    CONFIG_PATH=$CONF_DIR/config.yaml
  fi
fi

# install.conf and the policy: root:root 0644 (the agent user reads, never writes them).
write_root_file() {
  # write_root_file <file>: stdin to <file> atomically, root:root 0644.
  cat >"$1.new"
  chmod 0644 "$1.new"
  chown root:root "$1.new"
  mv -f "$1.new" "$1"
}
ha_conf_write | write_root_file "$CONF_DIR/install.conf"
if [ -z "$UPGRADE" ]; then
  if [ "$INSTALL_MODE" = remote ]; then
    ha_policy_write on | write_root_file "$CONF_DIR/policy"
    rm -f "$CONF_DIR/options" "$CONF_DIR/config.yaml"
  else
    ha_policy_write off | write_root_file "$CONF_DIR/policy"
    { echo '# argos-host-settings 1'; echo '# version 0'; ha_option_lines; } | write_root_file "$CONF_DIR/options"
  fi
fi

# The configuration: local mode renders the options; remote mode starts with the installation's
# defaults (no collection option, settings version 0) until argos-host-agent-sync applies the profile.
render_config() {
  if [ "$INSTALL_MODE" = remote ]; then
    owner=$AGENT_USER:$AGENT_USER
  else
    owner=root:$AGENT_USER
  fi
  SETTINGS_MODE=$INSTALL_MODE
  SETTINGS_VERSION=0
  ha_render "$VERSION" "$CA_PATH" >"$CONFIG_PATH.new"
  chmod 0640 "$CONFIG_PATH.new"
  chown "$owner" "$CONFIG_PATH.new"
  if ! "$BINARY" validate --config="$CONFIG_PATH.new" >"$HA_WORK/validate.log" 2>&1; then
    sed 's/argos_h_[A-Za-z0-9_-]*/argos_h_****/g' "$HA_WORK/validate.log" >&2
    rm -f "$CONFIG_PATH.new"
    fail "otelcol-contrib refused the configuration"
  fi
  mv -f "$CONFIG_PATH.new" "$CONFIG_PATH"
}
if [ -z "$UPGRADE" ] || [ "$INSTALL_MODE" = local ]; then
  render_config
elif [ -f "$CONFIG_PATH" ]; then
  # Remote mode keeps the applied configuration; the sync renders it again with the new template.
  if ! "$BINARY" validate --config="$CONFIG_PATH" >"$HA_WORK/validate.log" 2>&1; then
    echo "WARN: the current configuration does not validate with otelcol-contrib $VERSION; argos-host-agent-sync renders it again now" >&2
  fi
else
  render_config
fi
if [ -z "$UPGRADE" ]; then
  # A new installation applies the profile again from the start.
  rm -rf "$STATE_DIR/sync"
fi
umask 022

# --- capabilities and units ----------------------------------------------------------------------

CAPS=
JOURNAL_GROUP=
STATE_UNIT=
if [ "$INSTALL_MODE" = remote ]; then
  # What the local policy lets remote settings turn on decides the unit (ADR-0011 C-342 (4)).
  if [ "$POLICY_PROCESS" = on ]; then
    CAPS="CAP_SYS_PTRACE CAP_DAC_READ_SEARCH"
  elif [ "$POLICY_LOGS" = on ]; then
    CAPS="CAP_DAC_READ_SEARCH"
  fi
  if [ "$POLICY_JOURNALD" = on ]; then JOURNAL_GROUP=1; fi
  STATE_UNIT=1
else
  if [ "$PROCESS_COUNT" -gt 0 ]; then
    # Reading another user's /proc/<pid>/exe needs these two capabilities; nothing else is granted.
    CAPS="CAP_SYS_PTRACE CAP_DAC_READ_SEARCH"
  elif [ -n "$FILE_LOGS" ]; then
    # Log files are often readable by root or a service group only.
    CAPS="CAP_DAC_READ_SEARCH"
  fi
  if [ -n "$JOURNALD" ]; then JOURNAL_GROUP=1; fi
  if [ -n "$LOGS" ]; then STATE_UNIT=1; fi
fi
if [ -z "$UPGRADE" ]; then
  if [ "$INSTALL_MODE" = local ] && [ "$UNIT_KIND" = full ] && [ "$PROCESS_COUNT" -gt 0 ]; then
    echo "WARN: --process gives the agent CAP_SYS_PTRACE and CAP_DAC_READ_SEARCH: it can read the memory of any process and any file on this host; leave out --process if you do not need process counts" >&2
  fi
  if [ "$INSTALL_MODE" = local ] && [ "$UNIT_KIND" = full ] && [ -n "$FILE_LOGS" ]; then
    echo "WARN: --log, --nginx-access-log and --nginx-error-log give the agent CAP_DAC_READ_SEARCH: it can read any file on this host; it reads only the configured paths (never its own token or state directory)" >&2
  fi
  if [ "$INSTALL_MODE" = remote ] && [ "$UNIT_KIND" = full ]; then
    if [ "$POLICY_PROCESS" = on ]; then
      echo "WARN: remote settings may watch processes, so the agent gets CAP_SYS_PTRACE and CAP_DAC_READ_SEARCH: it can read the memory of any process and any file on this host; add --deny-remote process to leave them out" >&2
    elif [ "$POLICY_LOGS" = on ]; then
      echo "WARN: remote settings may send log files, so the agent gets CAP_DAC_READ_SEARCH: it can read any file on this host, but remote settings only reach log files under $(ha_policy_roots_text ' '); add --deny-remote logs to leave it out" >&2
    fi
  fi
fi
CAPS_TEXT=full
if [ "$UNIT_KIND" = compat ]; then
  CAPS_TEXT=none
  if [ -n "$CAPS" ]; then
    echo "WARN: systemd $SYSTEMD_VERSION has no ambient capabilities (Amazon Linux 2): the agent runs without CAP_DAC_READ_SEARCH and CAP_SYS_PTRACE, so it cannot read log files of other users or the executables of their processes (process names, CPU and memory still work); the settings status shows caps=none" >&2
  fi
  CAPS=
fi
if [ "$INSTALL_MODE" = remote ] && [ "$POLICY_JOURNALD" = on ] || [ -n "$JOURNALD" ]; then
  if command -v getent >/dev/null 2>&1 && ! getent group systemd-journal >/dev/null 2>&1; then
    echo "WARN: there is no systemd-journal group; the agent may not read the system journal" >&2
    JOURNAL_GROUP=
  fi
fi

UNIT_EXTRA=
if [ -n "$STATE_UNIT" ] && [ "$UNIT_KIND" = full ]; then
  # Read offsets, the sending queue and remote settings (ADR-0011 C-340, C-342), 0700.
  UNIT_EXTRA="StateDirectory=argos-host-agent${NL}StateDirectoryMode=0700$NL"
fi
if [ -n "$JOURNAL_GROUP" ]; then
  UNIT_EXTRA="${UNIT_EXTRA}SupplementaryGroups=systemd-journal$NL"
fi
if [ "$UNIT_KIND" = full ]; then
  UNIT_LIMITS="MemoryMax=256M${NL}AmbientCapabilities=$CAPS${NL}CapabilityBoundingSet=$CAPS"
else
  UNIT_LIMITS="MemoryLimit=256M${NL}CapabilityBoundingSet="
fi
cat >"$UNIT_FILE.new" <<EOF
# Generated by the Argos host agent installer (deploy/host-agent/install.sh).
[Unit]
Description=Argos host agent (OpenTelemetry Collector contrib $VERSION)
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=$AGENT_USER
Group=$AGENT_USER
EnvironmentFile=$CONF_DIR/token
Environment=GOMEMLIMIT=200MiB
ExecStart=$BINARY --config=$CONFIG_PATH
Restart=always
RestartSec=5
$UNIT_LIMITS
${UNIT_EXTRA}NoNewPrivileges=yes
ProtectSystem=full
ProtectHome=read-only
PrivateTmp=yes

[Install]
WantedBy=multi-user.target
EOF
chmod 0644 "$UNIT_FILE.new"
mv -f "$UNIT_FILE.new" "$UNIT_FILE"

if [ "$INSTALL_MODE" = remote ]; then
  SYNC_EXTRA=
  TIMER_EXTRA=
  if [ "$UNIT_KIND" = full ]; then
    SYNC_EXTRA="StateDirectory=argos-host-agent${NL}StateDirectoryMode=0700${NL}ProtectKernelTunables=yes${NL}ProtectControlGroups=yes${NL}RestrictAddressFamilies=AF_UNIX AF_INET AF_INET6$NL"
    TIMER_EXTRA="RandomizedDelaySec=10$NL"
  fi
  cat >"$SYNC_UNIT_FILE.new" <<EOF
# Generated by the Argos host agent installer (deploy/host-agent/install.sh).
# Fetches this host's collection profile from the Argos server and applies it within the local
# policy $CONF_DIR/policy (ADR-0011 C-342). Runs as the agent user, never as root.
[Unit]
Description=Argos host agent remote settings
After=network-online.target $SERVICE.service
Wants=network-online.target

[Service]
Type=oneshot
User=$AGENT_USER
Group=$AGENT_USER
EnvironmentFile=$CONF_DIR/token
ExecStart=$OPT_DIR/bin/argos-host-agent-sync
TimeoutStartSec=300
UMask=0077
CapabilityBoundingSet=
${SYNC_EXTRA}NoNewPrivileges=yes
ProtectSystem=full
ProtectHome=yes
PrivateTmp=yes
PrivateDevices=yes
EOF
  cat >"$SYNC_TIMER_FILE.new" <<EOF
# Generated by the Argos host agent installer (deploy/host-agent/install.sh).
[Unit]
Description=Argos host agent remote settings, every minute

[Timer]
OnBootSec=30s
OnUnitActiveSec=60s
AccuracySec=5s
${TIMER_EXTRA}
[Install]
WantedBy=timers.target
EOF
  chmod 0644 "$SYNC_UNIT_FILE.new" "$SYNC_TIMER_FILE.new"
  mv -f "$SYNC_UNIT_FILE.new" "$SYNC_UNIT_FILE"
  mv -f "$SYNC_TIMER_FILE.new" "$SYNC_TIMER_FILE"
else
  systemctl disable --now "$SYNC_SERVICE.timer" >/dev/null 2>&1 || true
  rm -f "$SYNC_UNIT_FILE" "$SYNC_TIMER_FILE"
fi

systemctl daemon-reload
systemctl enable "$SERVICE.service" >/dev/null 2>&1 || fail "the service could not be enabled"
systemctl restart "$SERVICE.service" || fail "the service did not start; see journalctl -u $SERVICE"
if [ "$INSTALL_MODE" = remote ]; then
  systemctl enable "$SYNC_SERVICE.timer" >/dev/null 2>&1 || fail "the timer $SYNC_SERVICE.timer could not be enabled"
  systemctl restart "$SYNC_SERVICE.timer" || fail "the timer $SYNC_SERVICE.timer did not start"
  # The first check right away (the timer repeats it every minute).
  systemctl start --no-block "$SYNC_SERVICE.service" || true
fi

if [ -n "$UPGRADE" ]; then
  info "The Argos host agent is upgraded: otelcol-contrib $VERSION as $SERVICE.service (token, policy and settings kept)"
  exit 0
fi
info "The Argos host agent is installed: otelcol-contrib $VERSION as $SERVICE.service"
info "  configuration: $CONFIG_PATH, token: $CONF_DIR/token (0600), policy: $CONF_DIR/policy"
if [ -n "$EC2" ]; then EC2_TEXT=on; else EC2_TEXT=off; fi
if [ "$INSTALL_MODE" = remote ]; then
  info "  server: $SERVER, remote settings: $API_URL (every minute, $SYNC_SERVICE.timer), EC2 detector: $EC2_TEXT"
  info "  policy: $(ha_policy_summary "$CAPS_TEXT")"
  info "The host appears under Infrastructure > Hosts within a minute with the collection profile it is"
  info "assigned (Default when none); journalctl -u $SYNC_SERVICE shows each settings check."
else
  info "  server: $SERVER, watched processes: ${PROCESS_WATCH:-none}, nginx: ${NGINX_WATCH:-none}, EC2 detector: $EC2_TEXT"
  if [ -n "$LOGS" ]; then
    if [ -n "$JOURNALD" ]; then J_TEXT=on; else J_TEXT=off; fi
    info "  logs: $LOG_COUNT file options, $ACCESS_COUNT nginx access and $ERROR_COUNT nginx error logs, journal: $J_TEXT (state in $STATE_DIR)"
  fi
  info "The host appears under Infrastructure > Hosts within a minute (journalctl -u $SERVICE for errors)."
fi
if [ -n "$OS_TEXT" ] && [ "$UNIT_KIND" = compat ]; then
  info "  $OS_TEXT, systemd $SYSTEMD_VERSION: compatibility unit (caps=none)"
fi

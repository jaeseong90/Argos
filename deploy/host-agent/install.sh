#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
#
# Argos host agent installer (docs/27 section 3.3, ADR-0011 C-336).
#
# Installs the upstream OpenTelemetry Collector contrib distribution (otelcol-contrib, pinned
# version and SHA-256 below) with the Argos configuration rendered from config.yaml.tmpl next to
# this script, as the systemd service argos-host-agent.service. The host token is read from a file
# and stored in /etc/argos-host-agent/token (0600, a systemd EnvironmentFile); it is never printed,
# never put on a command line and never written into the configuration.
#
# Supported: Rocky Linux 8 and 9, RHEL-compatible 8 and 9, Amazon Linux 2023 (x86_64, aarch64),
# with systemd. Run as root. POSIX sh.
#
# Usage: see --help. Exit codes: 0 done, 1 failure, 2 usage error.

set -eu
# No file name expansion anywhere: process regular expressions hold * and ?.
set -f

COLLECTOR_VERSION=0.166.0
RELEASES=https://github.com/open-telemetry/opentelemetry-collector-releases/releases/download
SHA256_AMD64_RPM=ccf0bcc6c331d651a3e1b6362ebf0591b9e4d47af3aa7fd5b69e8c6a7a1099b0
SHA256_ARM64_RPM=c325aadde9299527090e554b3252689938e9524536dc134d6ecf46e53fb02078
SHA256_AMD64_TAR=928cb39c115d428c53211818b7e33cd8b26810b8896dc74e0bd13b8d1457c391
SHA256_ARM64_TAR=595e0f99e24d6e161f6fb4a0deea28ac18c4b93c5a4ee482fd3c0f85cbf15582

SERVICE=argos-host-agent
AGENT_USER=argos-host-agent
CONF_DIR=/etc/argos-host-agent
OPT_DIR=/opt/argos-host-agent
UNIT_FILE=/etc/systemd/system/argos-host-agent.service
MAX_PROCESSES=50
MAX_NGINX=8

SCRIPT_DIR=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
TEMPLATE=$SCRIPT_DIR/config.yaml.tmpl

usage() {
  cat <<'EOF'
Usage: install.sh --server <host:port> --token-file <file> [options]
       install.sh --print-config --server <host:port> [options]
       install.sh --uninstall

Installs the Argos host agent (OpenTelemetry Collector contrib 0.166.0 with the Argos
configuration) as the systemd service argos-host-agent.

Options:
  --server <host:port>        The Argos collector address (port 9100 by default on the server).
  --token-file <file>         A file holding the host token (argos_h_...). Issue one under
                              Administration > Host agents. The token is copied to
                              /etc/argos-host-agent/token (0600) and never printed.
  --ca-file <pem>             The CA certificate that signed the server's collector certificate
                              (copied to /etc/argos-host-agent/ca.pem). Default: the system trust.
  --server-name <name>        The TLS server name to verify when it differs from the address.
  --plaintext                 Connect without TLS (evaluation and demo servers only).
  --env <env>                 The environment of this host (for example prod).
  --process <name>[=<regex>]  Watch a process: its count, CPU and memory, and an alert when it is
                              missing. <name> matches the executable name exactly; <regex> is an
                              RE2 expression over the executable name. Repeat, at most 50.
  --nginx-status-url <url>    Read an nginx stub_status page on this host
                              (http://127.0.0.1[:port]/path or http://localhost[:port]/path).
                              Repeat, at most 8. Default: off.
  --ec2 auto|on|off           Add the EC2 detector (instance id, region, zone, type) from the
                              instance metadata service. Default: auto (on when this is EC2).
  --package <file>            An otelcol-contrib 0.166.0 package for this machine: the .rpm or
                              the linux .tar.gz from the OpenTelemetry release (the SHA-256 must
                              match the pinned value). This is the default way to install.
  --download                  Download the pinned package from GitHub instead (HTTPS, SHA-256
                              checked). Needs curl and access to github.com.
  --print-config              Print the configuration this host would get and exit (no root,
                              no changes, no token needed).
  --uninstall                 Stop and remove the service, its configuration, token and user, and
                              the otelcol-contrib package this script installed.
  -h, --help                  This help.
EOF
}

fail() {
  echo "ERROR: $*" >&2
  exit 1
}

usage_error() {
  echo "ERROR: $*" >&2
  echo "Run install.sh --help for the options." >&2
  exit 2
}

info() {
  echo "$*"
}

matches() {
  # matches <value> <extended regex>: the whole value, a single line, matches (grep matches lines:
  # a value with a line break never does). Repetition bounds stay at most 255 (BusyBox, musl).
  case $1 in
    *'
'*) return 1 ;;
  esac
  printf '%s\n' "$1" | grep -Eq -- "$2"
}

# --- options -------------------------------------------------------------------------------------

SERVER=
TOKEN_FILE=
CA_FILE=
SERVER_NAME=
PLAINTEXT=
ENV_NAME=
EC2_MODE=auto
PACKAGE=
DOWNLOAD=
PRINT_CONFIG=
UNINSTALL=
PROCESS_SPECS=
NGINX_URLS=
NL='
'

need_value() {
  [ $# -ge 2 ] && [ -n "$2" ] || usage_error "$1 needs a value"
}

while [ $# -gt 0 ]; do
  case $1 in
    --server) need_value "$@"; SERVER=$2; shift 2 ;;
    --token-file) need_value "$@"; TOKEN_FILE=$2; shift 2 ;;
    --ca-file) need_value "$@"; CA_FILE=$2; shift 2 ;;
    --server-name) need_value "$@"; SERVER_NAME=$2; shift 2 ;;
    --plaintext) PLAINTEXT=1; shift ;;
    --env) need_value "$@"; ENV_NAME=$2; shift 2 ;;
    --process) need_value "$@"; PROCESS_SPECS=$PROCESS_SPECS$2$NL; shift 2 ;;
    --nginx-status-url) need_value "$@"; NGINX_URLS=$NGINX_URLS$2$NL; shift 2 ;;
    --ec2) need_value "$@"; EC2_MODE=$2; shift 2 ;;
    --package) need_value "$@"; PACKAGE=$2; shift 2 ;;
    --download) DOWNLOAD=1; shift ;;
    --print-config) PRINT_CONFIG=1; shift ;;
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
    systemctl disable --now "$SERVICE.service" >/dev/null 2>&1 || true
  fi
  rm -f "$UNIT_FILE"
  if command -v systemctl >/dev/null 2>&1; then
    systemctl daemon-reload >/dev/null 2>&1 || true
  fi
  if [ -f "$CONF_DIR/installed-rpm" ] && command -v rpm >/dev/null 2>&1; then
    rpm -e otelcol-contrib >/dev/null 2>&1 || echo "WARN: the otelcol-contrib package could not be removed" >&2
  fi
  rm -rf "$CONF_DIR" "$OPT_DIR"
  if id "$AGENT_USER" >/dev/null 2>&1; then
    userdel "$AGENT_USER" >/dev/null 2>&1 || echo "WARN: the user $AGENT_USER could not be removed" >&2
  fi
  info "The Argos host agent is removed."
  exit 0
fi

# --- validation (the same rules as the server's configuration generator) -------------------------

[ -n "$SERVER" ] || usage_error "--server <host:port> is required"
matches "$SERVER" '^[]A-Za-z0-9.:[-]{1,250}:[0-9]{1,5}$' || usage_error "--server is host:port"
if [ -n "$ENV_NAME" ]; then
  matches "$ENV_NAME" '^[A-Za-z0-9._-]{1,32}$' ||
    usage_error "--env is 1 to 32 letters, digits, '.', '_' or '-'"
fi
if [ -n "$SERVER_NAME" ]; then
  matches "$SERVER_NAME" '^[A-Za-z0-9.-]{1,253}$' || usage_error "--server-name is a host name"
fi
if [ -n "$PLAINTEXT" ] && [ -n "$CA_FILE" ]; then
  usage_error "--plaintext and --ca-file exclude each other"
fi
case $EC2_MODE in
  auto | on | off) ;;
  *) usage_error "--ec2 is auto, on or off" ;;
esac
if [ -n "$PACKAGE" ] && [ -n "$DOWNLOAD" ]; then
  usage_error "--package and --download exclude each other"
fi

# The processes as lines "name<TAB>regex<TAB>ottl", the nginx endpoints as "id<TAB>url<TAB>label".
TAB=$(printf '\t')
PROCESS_LINES=
PROCESS_WATCH=
PROCESS_COUNT=0
OLD_IFS=$IFS
IFS=$NL
for spec in $PROCESS_SPECS; do
  IFS=$OLD_IFS
  case $spec in
    *=*) p_name=${spec%%=*}; p_regex=${spec#*=} ;;
    *) p_name=$spec; p_regex="^$(printf '%s' "$spec" | sed 's/\./\\./g')\$" ;;
  esac
  matches "$p_name" '^[A-Za-z0-9._-]{1,64}$' ||
    usage_error "a process name is 1 to 64 letters, digits, '.', '_' or '-'"
  if [ "${#p_regex}" -gt 256 ] || ! matches "$p_regex" '^[]A-Za-z0-9._^$|()[*+?{},\\-]+$'; then
    usage_error "a process regular expression is 1 to 256 characters of letters, digits and . _ ^ \$ | ( ) [ ] * + ? { } , \\ -"
  fi
  # shellcheck disable=SC2016 # literal $$ and ${, which the collector would expand
  case $p_regex in
    *'$$'* | *'${'*) usage_error "a process regular expression may not contain \$\$ or \${" ;;
  esac
  case ",$PROCESS_WATCH," in
    *",$p_name,"*) usage_error "a process name is given twice" ;;
  esac
  PROCESS_COUNT=$((PROCESS_COUNT + 1))
  [ "$PROCESS_COUNT" -le "$MAX_PROCESSES" ] || usage_error "at most $MAX_PROCESSES watched processes"
  p_ottl=$(printf '%s' "$p_regex" | sed 's/\\/\\\\/g')
  PROCESS_LINES=$PROCESS_LINES$p_name$TAB$p_regex$TAB$p_ottl$NL
  PROCESS_WATCH=${PROCESS_WATCH:+$PROCESS_WATCH,}$p_name
  IFS=$NL
done
IFS=$OLD_IFS

nginx_label() {
  rest=${1#http://}
  hostport=${rest%%/*}
  case $hostport in
    \[*)
      n_host="${hostport%%]*}]"
      n_after=${hostport#*]}
      ;;
    *)
      n_host=${hostport%%:*}
      n_after=${hostport#"$n_host"}
      ;;
  esac
  n_port=${n_after#:}
  if [ -z "$n_port" ]; then
    n_port=80
  else
    n_port=$(printf '%s' "$n_port" | sed 's/^0*//')
    [ -n "$n_port" ] || n_port=0
  fi
  printf '%s:%s' "$(printf '%s' "$n_host" | tr '[:upper:]' '[:lower:]')" "$n_port"
}

NGINX_LINES=
NGINX_WATCH=
NGINX_COUNT=0
IFS=$NL
for url in $NGINX_URLS; do
  IFS=$OLD_IFS
  matches "$url" '^http://(127\.0\.0\.1|localhost|\[::1\])(:[0-9]{1,5})?(/[A-Za-z0-9._~/-]*)?$' ||
    usage_error "an nginx status URL is http://127.0.0.1, http://localhost or http://[::1] with an optional port and path"
  label=$(nginx_label "$url")
  case ",$NGINX_WATCH," in
    *",$label,"*) usage_error "two nginx status URLs have the same host and port" ;;
  esac
  NGINX_COUNT=$((NGINX_COUNT + 1))
  [ "$NGINX_COUNT" -le "$MAX_NGINX" ] || usage_error "at most $MAX_NGINX nginx status URLs"
  NGINX_LINES=$NGINX_LINES$NGINX_COUNT$TAB$url$TAB$label$NL
  NGINX_WATCH=${NGINX_WATCH:+$NGINX_WATCH,}$label
  IFS=$NL
done
IFS=$OLD_IFS

[ -f "$TEMPLATE" ] || fail "config.yaml.tmpl is missing next to install.sh"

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

# --- rendering (the rules of HostAgentConfigRenderer on the server) ------------------------------

render() {
  # render <agent version> <ca file path or empty>
  {
    printf 'G\tSERVER\t%s\n' "$SERVER"
    printf 'G\tENV\t%s\n' "$ENV_NAME"
    printf 'G\tAGENT_VERSION\t%s\n' "$1"
    printf 'G\tCA_FILE\t%s\n' "$2"
    printf 'G\tSERVER_NAME\t%s\n' "$SERVER_NAME"
    printf 'G\tPLAINTEXT\t%s\n' "$PLAINTEXT"
    printf 'G\tEC2\t%s\n' "$EC2"
    if [ -n "$EC2" ]; then
      printf 'G\tDETECTORS\tsystem, ec2\n'
    else
      printf 'G\tDETECTORS\tsystem\n'
    fi
    if [ "$PROCESS_COUNT" -gt 0 ]; then printf 'G\tPROCESS\t1\n'; else printf 'G\tPROCESS\t\n'; fi
    printf 'G\tPROCESS_WATCH\t%s\n' "$PROCESS_WATCH"
    if [ "$NGINX_COUNT" -gt 0 ]; then printf 'G\tNGINX\t1\n'; else printf 'G\tNGINX\t\n'; fi
    printf 'G\tNGINX_WATCH\t%s\n' "$NGINX_WATCH"
    printf '%s' "$PROCESS_LINES" | while IFS=$TAB read -r a b c; do
      if [ -n "$a" ]; then printf 'P\t%s\t%s\t%s\n' "$a" "$b" "$c"; fi
    done
    printf '%s' "$NGINX_LINES" | while IFS=$TAB read -r a b c; do
      if [ -n "$a" ]; then printf 'N\t%s\t%s\t%s\n' "$a" "$b" "$c"; fi
    done
  } >"$WORK/values"
  awk -F '\t' '
    function subst(line, name, value,    key, out, i) {
      key = "@" name "@"
      out = ""
      while ((i = index(line, key)) > 0) {
        out = out substr(line, 1, i - 1) value
        line = substr(line, i + length(key))
      }
      return out line
    }
    function globals(line,    k) {
      for (k = 1; k <= gn; k++) line = subst(line, gname[k], gval[k])
      return line
    }
    function emit(line) { out[++on] = line }
    NR == FNR {
      if ($1 == "G") { gn++; gname[gn] = $2; gval[gn] = $3; g[$2] = $3 }
      else if ($1 == "P") { pn++; pname[pn] = $2; pregex[pn] = $3; pottl[pn] = $4 }
      else if ($1 == "N") { nn++; nid[nn] = $2; nurl[nn] = $3; nlabel[nn] = $4 }
      next
    }
    {
      line = $0
      sub(/\r$/, "", line)
      if (substr(line, 1, 2) == "#@") {
        d = substr(line, 3)
        sub(/^[ \t]+/, "", d)
        sub(/[ \t]+$/, "", d)
        on_ = active[depth]
        if (substr(d, 1, 6) == "IFNOT ") {
          v = substr(d, 7); sub(/^[ \t]+/, "", v)
          active[++depth] = on_ && g[v] == ""
        } else if (substr(d, 1, 3) == "IF ") {
          v = substr(d, 4); sub(/^[ \t]+/, "", v)
          active[++depth] = on_ && g[v] != ""
        } else if (substr(d, 1, 5) == "EACH ") {
          each = substr(d, 6); sub(/^[ \t]+/, "", each)
          bn = 0
          active[++depth] = on_
        } else if (d == "END") {
          was = active[depth--]
          if (each != "") {
            if (was) {
              if (each == "PROCESS") {
                for (i = 1; i <= pn; i++) for (j = 1; j <= bn; j++) {
                  l = subst(subst(subst(buf[j], "P_NAME", pname[i]), "P_REGEX", pregex[i]), "P_OTTL", pottl[i])
                  emit(globals(l))
                }
              } else if (each == "NGINX") {
                for (i = 1; i <= nn; i++) for (j = 1; j <= bn; j++) {
                  l = subst(subst(subst(buf[j], "N_ID", nid[i]), "N_URL", nurl[i]), "N_LABEL", nlabel[i])
                  emit(globals(l))
                }
              }
            }
            each = ""
          }
        }
        next
      }
      if (each != "") { buf[++bn] = line; next }
      if (active[depth]) emit(globals(line))
    }
    BEGIN { depth = 0; active[0] = 1; each = ""; on = 0 }
    END {
      while (on > 0 && out[on] == "") on--
      for (i = 1; i <= on; i++) print out[i]
    }
  ' "$WORK/values" "$TEMPLATE"
}

WORK=$(mktemp -d "${TMPDIR:-/tmp}/argos-host-agent.XXXXXX")
trap 'rm -rf "$WORK"' EXIT INT TERM

if [ -n "$PRINT_CONFIG" ]; then
  ca=
  if [ -n "$CA_FILE" ]; then ca=$CONF_DIR/ca.pem; fi
  render "$COLLECTOR_VERSION" "$ca"
  exit 0
fi

# --- installation --------------------------------------------------------------------------------

require_root
[ -n "$TOKEN_FILE" ] || usage_error "--token-file <file> is required"
[ -r "$TOKEN_FILE" ] || fail "the token file cannot be read"
TOKEN=$(tr -d ' \t\r\n' <"$TOKEN_FILE")
matches "$TOKEN" '^argos_h_[A-Za-z0-9_-]{43}$' ||
  fail "the token file does not hold a host token (argos_h_...); issue one under Administration > Host agents"
if [ -n "$CA_FILE" ]; then
  [ -r "$CA_FILE" ] || fail "the CA file cannot be read"
  grep -q 'BEGIN CERTIFICATE' "$CA_FILE" || fail "the CA file is not a PEM certificate"
fi
command -v systemctl >/dev/null 2>&1 || fail "systemd (systemctl) is required"

if [ -r /etc/os-release ]; then
  os_id=$(. /etc/os-release && printf '%s' "${ID:-}")
  os_version=$(. /etc/os-release && printf '%s' "${VERSION_ID:-}")
  case "$os_id:${os_version%%.*}" in
    rocky:8 | rocky:9 | rhel:8 | rhel:9 | almalinux:8 | almalinux:9 | amzn:2023) ;;
    *) echo "WARN: $os_id $os_version is not a tested system (Rocky Linux 8/9, Amazon Linux 2023); continuing" >&2 ;;
  esac
fi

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
  PACKAGE=$WORK/otelcol-contrib_${COLLECTOR_VERSION}_linux_$ARCH.$FORMAT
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
  rpm -U --replacepkgs "$PACKAGE" || fail "the otelcol-contrib package could not be installed"
  # The package's own service would run a second collector with its sample configuration.
  systemctl disable --now otelcol-contrib.service >/dev/null 2>&1 || true
  BINARY=/usr/bin/otelcol-contrib
else
  mkdir -p "$OPT_DIR/bin" "$WORK/tar"
  tar -xzf "$PACKAGE" -C "$WORK/tar" otelcol-contrib || fail "the archive has no otelcol-contrib"
  install -m 0755 "$WORK/tar/otelcol-contrib" "$OPT_DIR/bin/otelcol-contrib"
  BINARY=$OPT_DIR/bin/otelcol-contrib
fi
[ -x "$BINARY" ] || fail "$BINARY is missing after the installation"
VERSION=$("$BINARY" --version 2>/dev/null | awk '{print $NF}' | sed 's/^v//')
matches "$VERSION" '^[A-Za-z0-9._+-]{1,64}$' || VERSION=$COLLECTOR_VERSION

if ! id "$AGENT_USER" >/dev/null 2>&1; then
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
# EnvironmentFile: systemd reads it as root before starting the service as the agent user.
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
fi
render "$VERSION" "$CA_PATH" >"$CONF_DIR/config.yaml.new"
chmod 0640 "$CONF_DIR/config.yaml.new"
chown "root:$AGENT_USER" "$CONF_DIR/config.yaml.new"
mv -f "$CONF_DIR/config.yaml.new" "$CONF_DIR/config.yaml"
umask 022

if ! "$BINARY" validate --config="$CONF_DIR/config.yaml" >"$WORK/validate.log" 2>&1; then
  sed 's/argos_h_[A-Za-z0-9_-]*/argos_h_****/g' "$WORK/validate.log" >&2
  fail "otelcol-contrib refused the configuration"
fi

if [ "$PROCESS_COUNT" -gt 0 ]; then
  # Reading another user's /proc/<pid>/exe needs these two capabilities; nothing else is granted.
  CAPS="CAP_SYS_PTRACE CAP_DAC_READ_SEARCH"
else
  CAPS=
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
ExecStart=$BINARY --config=$CONF_DIR/config.yaml
Restart=always
RestartSec=5
MemoryMax=256M
AmbientCapabilities=$CAPS
CapabilityBoundingSet=$CAPS
NoNewPrivileges=yes
ProtectSystem=full
ProtectHome=read-only
PrivateTmp=yes

[Install]
WantedBy=multi-user.target
EOF
chmod 0644 "$UNIT_FILE.new"
mv -f "$UNIT_FILE.new" "$UNIT_FILE"

systemctl daemon-reload
systemctl enable "$SERVICE.service" >/dev/null 2>&1 || fail "the service could not be enabled"
systemctl restart "$SERVICE.service" || fail "the service did not start; see journalctl -u $SERVICE"

info "The Argos host agent is installed: otelcol-contrib $VERSION as $SERVICE.service"
info "  configuration: $CONF_DIR/config.yaml, token: $CONF_DIR/token (0600)"
if [ -n "$EC2" ]; then EC2_TEXT=on; else EC2_TEXT=off; fi
info "  server: $SERVER, watched processes: ${PROCESS_WATCH:-none}, nginx: ${NGINX_WATCH:-none}, EC2 detector: $EC2_TEXT"
info "The host appears under Infrastructure > Hosts within a minute (journalctl -u $SERVICE for errors)."

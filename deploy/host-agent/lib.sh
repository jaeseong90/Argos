# SPDX-License-Identifier: Apache-2.0
#
# Argos host agent library (docs/27 sections 3.3.5, 3.3.10 and 3.3.11; ADR-0011 C-336, C-340, C-342,
# C-343): the collection options, their checks, the local policy and the configuration renderer.
# install.sh and argos-host-agent-sync source this one file, so an option means the same thing
# whether it is given at installation (local mode) or comes from the Argos server (remote mode),
# and the server's validator (HostSettingsOptions, HostAgentConfigRenderer) applies the same rules.
#
# POSIX sh (bash, dash, BusyBox ash), sourced, never run. The caller runs with set -f (patterns
# hold * and ?), sets HA_WORK (a private temporary directory) and HA_TEMPLATE (config.yaml.tmpl)
# before ha_render, and may redefine ha_usage and ha_fail (default: print, exit 2 or 1).
# Nothing here evaluates data: values are only compared with patterns and put into the template by
# awk, every one of them checked against a character set that cannot break its YAML or OTTL quoting.
#
# The variables set here are read by install.sh and argos-host-agent-sync.
# shellcheck disable=SC2034

# The version of this library and of argos-host-agent-sync (reported as "sync <n>").
HA_SYNC_VERSION=1
HA_COLLECTOR_VERSION=0.166.0

HA_CONF_DIR=/etc/argos-host-agent
HA_OPT_DIR=/opt/argos-host-agent
HA_STATE_DIR=/var/lib/argos-host-agent

HA_MAX_PROCESSES=50
HA_MAX_NGINX=8
HA_MAX_LOGS=20
HA_MAX_LOG_FILES=500
HA_MAX_NGINX_LOGS=8
HA_MAX_JOURNALD_UNITS=50
HA_MAX_TOP_PROCESSES=50
HA_MAX_HTTP_CHECKS=20
HA_MAX_HTTP_CHECK_URL=512
HA_SETTINGS_MAX_BYTES=65536
HA_SETTINGS_MAX_LINES=300
HA_SETTINGS_MAX_LINE_BYTES=1024

HA_NL='
'
HA_TAB=$(printf '\t')
HA_CR=$(printf '\r')
HA_DEFAULT_IFS=" $HA_TAB$HA_NL"

# The local policy defaults (ADR-0011 C-342 (4)): the directories remote log options may read
# under, and the file names that look like logs (the last part of a log path must end like one;
# files right under /var/log without an extension are also allowed, by their exact name).
HA_DEFAULT_LOG_ROOTS="/var/log$HA_NL/opt$HA_NL/srv$HA_NL/data$HA_NL/app$HA_NL/apps$HA_NL/home$HA_NL"
HA_DEFAULT_LOG_PATTERNS="*.log$HA_NL*.out$HA_NL*.err$HA_NL*.txt$HA_NL*_log$HA_NL*access_log*${HA_NL}catalina.*$HA_NL"
# The policy switches, each on by default; --deny-remote <feature> turns one off.
HA_FEATURES='logs journald process http_check custom_metrics'
# The collector serves its own metrics on 127.0.0.1 at this port unless install.sh --telemetry-port
# says otherwise (the local policy's telemetry_port; never a remote setting).
HA_DEFAULT_TELEMETRY_PORT=8888

# The message prefix of option errors ("line 7 (--log): " while reading remote settings).
HA_CONTEXT=

ha_usage() {
  echo "ERROR: $HA_CONTEXT$*" >&2
  exit 2
}

ha_fail() {
  echo "ERROR: $*" >&2
  exit 1
}

ha_warn() {
  echo "WARN: $*" >&2
}

ha_matches() {
  # ha_matches <value> <extended regex>: the whole value, a single line, matches (grep matches
  # lines: a value with a line break never does). Repetition bounds stay at most 255 (BusyBox).
  case $1 in
    *"$HA_NL"*) return 1 ;;
  esac
  printf '%s\n' "$1" | grep -Eq -- "$2"
}

ha_strip_zeros() {
  # ha_strip_zeros <digits>: the decimal value without leading zeros (shell arithmetic would read
  # 010 as octal).
  z=$(printf '%s' "$1" | sed 's/^0*//')
  printf '%s' "${z:-0}"
}

# --- the collection options ------------------------------------------------------------------------

# ha_reset: no collection option given.
ha_reset() {
  ENV_NAME=
  PROCESS_LINES=
  PROCESS_WATCH=
  PROCESS_COUNT=0
  NGINX_LINES=
  NGINX_WATCH=
  NGINX_COUNT=0
  ALL_GLOBS=
  LOG_LINES=
  LOG_COUNT=0
  NGINX_ACCESS_PATHS=
  ACCESS_COUNT=0
  NGINX_ERROR_PATHS=
  ERROR_COUNT=0
  JOURNALD=
  JOURNALD_UNIT_LINES=
  UNIT_COUNT=0
  TOP_PROCESSES=0
  CHECK_LINES=
  CHECK_NAMES=
  CHECK_COUNT=0
  CUSTOM_OTLP=
  STATSD_PORT=
  FILE_LOGS=
  LOGS=
  HA_SEEN=
}

# ha_is_option <name>: whether <name> is a collection option, the only options a profile holds.
ha_is_option() {
  case $1 in
    --env | --process | --nginx-status-url | --log | --nginx-access-log | --nginx-error-log | \
      --journald | --journald=* | --top-processes | --http-check | --custom-metrics-otlp | \
      --custom-metrics-statsd) return 0 ;;
  esac
  return 1
}

# ha_is_install_option <name>: an option of install.sh that is never remote.
ha_is_install_option() {
  case $1 in
    --server | --token-file | --ca-file | --server-name | --plaintext | --ec2 | --package | \
      --download | --api-url | --remote-settings | --allow-* | --deny-remote | --telemetry-port | \
      --upgrade | --uninstall | --print-config | --settings-file | --help | -h) return 0 ;;
  esac
  return 1
}

ha_takes_value() {
  case $1 in
    --journald | --journald=* | --custom-metrics-otlp) return 1 ;;
  esac
  return 0
}

ha_once() {
  case "$HA_NL$HA_SEEN" in
    *"$HA_NL$1$HA_NL"*) ha_usage "$1 is given once" ;;
  esac
  HA_SEEN=$HA_SEEN$1$HA_NL
}

# ha_option <name> [<value>]: checks one collection option and adds it. With HA_POLICY=1 (remote
# settings) the local policy must also allow it.
ha_option() {
  o_name=$1
  if ha_takes_value "$o_name"; then
    [ $# -ge 2 ] && [ -n "$2" ] || ha_usage "$o_name needs a value"
    o_value=$2
    case $o_value in
      *"$HA_NL"* | *"$HA_TAB"* | *"$HA_CR"*) ha_usage "$o_name: a value is one line without tabs" ;;
    esac
  else
    [ $# -lt 2 ] || ha_usage "$o_name takes no value"
    o_value=
  fi
  case $o_name in
    --env)
      ha_once --env
      ha_matches "$o_value" '^[A-Za-z0-9._-]{1,32}$' ||
        ha_usage "--env is 1 to 32 letters, digits, '.', '_' or '-'"
      ENV_NAME=$o_value
      ;;
    --process) ha_add_process "$o_value" ;;
    --nginx-status-url) ha_add_nginx "$o_value" ;;
    --log) ha_add_log "$o_value" ;;
    --nginx-access-log)
      ha_check_log_path --nginx-access-log "$o_value"
      ACCESS_COUNT=$((ACCESS_COUNT + 1))
      [ "$ACCESS_COUNT" -le "$HA_MAX_NGINX_LOGS" ] ||
        ha_usage "at most $HA_MAX_NGINX_LOGS nginx access and error log paths each"
      NGINX_ACCESS_PATHS=$NGINX_ACCESS_PATHS$o_value$HA_NL
      ;;
    --nginx-error-log)
      ha_check_log_path --nginx-error-log "$o_value"
      ERROR_COUNT=$((ERROR_COUNT + 1))
      [ "$ERROR_COUNT" -le "$HA_MAX_NGINX_LOGS" ] ||
        ha_usage "at most $HA_MAX_NGINX_LOGS nginx access and error log paths each"
      NGINX_ERROR_PATHS=$NGINX_ERROR_PATHS$o_value$HA_NL
      ;;
    --journald) ha_add_journald "" ;;
    --journald=*)
      o_units=${o_name#--journald=}
      [ -n "$o_units" ] || ha_usage "--journald= needs unit names"
      ha_add_journald "$o_units"
      ;;
    --top-processes)
      ha_once --top-processes
      if ! ha_matches "$o_value" '^[0-9]{1,2}$' || [ "$(ha_strip_zeros "$o_value")" -gt "$HA_MAX_TOP_PROCESSES" ]; then
        ha_usage "--top-processes is a whole number from 0 (off) to $HA_MAX_TOP_PROCESSES"
      fi
      TOP_PROCESSES=$(ha_strip_zeros "$o_value")
      if [ "$TOP_PROCESSES" -gt 0 ]; then ha_policy_feature process; fi
      ;;
    --http-check) ha_add_check "$o_value" ;;
    --custom-metrics-otlp)
      ha_once --custom-metrics-otlp
      ha_policy_feature custom_metrics
      CUSTOM_OTLP=1
      ;;
    --custom-metrics-statsd)
      ha_once --custom-metrics-statsd
      ha_policy_feature custom_metrics
      ha_check_port "$o_value" || ha_usage "--custom-metrics-statsd is a UDP port from 1024 to 65535"
      STATSD_PORT=$(ha_strip_zeros "$o_value")
      ;;
    *) ha_usage "unknown option: $o_name" ;;
  esac
}

ha_add_process() {
  ha_policy_feature process
  case $1 in
    *=*) p_name=${1%%=*}; p_regex=${1#*=} ;;
    *) p_name=$1; p_regex="^$(printf '%s' "$1" | sed 's/\./\\./g')\$" ;;
  esac
  ha_matches "$p_name" '^[A-Za-z0-9._-]{1,64}$' ||
    ha_usage "a process name is 1 to 64 letters, digits, '.', '_' or '-'"
  if [ "${#p_regex}" -gt 256 ] || ! ha_matches "$p_regex" '^[]A-Za-z0-9._^$|()[*+?{},\\-]+$'; then
    ha_usage "a process regular expression is 1 to 256 characters of letters, digits and . _ ^ \$ | ( ) [ ] * + ? { } , \\ -"
  fi
  # shellcheck disable=SC2016 # literal $$ and ${, which the collector would expand
  case $p_regex in
    *'$$'* | *'${'*) ha_usage "a process regular expression may not contain \$\$ or \${" ;;
  esac
  case ",$PROCESS_WATCH," in
    *",$p_name,"*) ha_usage "a process name is given twice" ;;
  esac
  PROCESS_COUNT=$((PROCESS_COUNT + 1))
  [ "$PROCESS_COUNT" -le "$HA_MAX_PROCESSES" ] || ha_usage "at most $HA_MAX_PROCESSES watched processes"
  p_ottl=$(printf '%s' "$p_regex" | sed 's/\\/\\\\/g')
  PROCESS_LINES=$PROCESS_LINES$p_name$HA_TAB$p_regex$HA_TAB$p_ottl$HA_NL
  PROCESS_WATCH=${PROCESS_WATCH:+$PROCESS_WATCH,}$p_name
}

ha_nginx_label() {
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
    n_port=$(ha_strip_zeros "$n_port")
  fi
  printf '%s:%s' "$(printf '%s' "$n_host" | tr '[:upper:]' '[:lower:]')" "$n_port"
}

ha_add_nginx() {
  ha_matches "$1" '^http://(127\.0\.0\.1|localhost|\[::1\])(:[0-9]{1,5})?(/[A-Za-z0-9._~/-]*)?$' ||
    ha_usage "an nginx status URL is http://127.0.0.1, http://localhost or http://[::1] with an optional port and path"
  n_label=$(ha_nginx_label "$1")
  case ",$NGINX_WATCH," in
    *",$n_label,"*) ha_usage "two nginx status URLs have the same host and port" ;;
  esac
  NGINX_COUNT=$((NGINX_COUNT + 1))
  [ "$NGINX_COUNT" -le "$HA_MAX_NGINX" ] || ha_usage "at most $HA_MAX_NGINX nginx status URLs"
  NGINX_LINES=$NGINX_LINES$NGINX_COUNT$HA_TAB$1$HA_TAB$n_label$HA_NL
  NGINX_WATCH=${NGINX_WATCH:+$NGINX_WATCH,}$n_label
}

# ha_check_log_path <option> <glob>: the path rules of every log option (ADR-0011 C-340) and, with
# HA_POLICY=1, the local policy (C-342 (4)).
ha_check_log_path() {
  ha_policy_feature logs
  l_msg="$1: a log path is an absolute path of letters, digits, '.', '_', '-' and '/' with the wildcards * ? [ ] (** for directories), its first directory without wildcards"
  if [ "${#2}" -gt 255 ] || ! ha_matches "$2" '^/[A-Za-z0-9._-]+/[]A-Za-z0-9._/*?[-]{1,240}$'; then
    ha_usage "$l_msg"
  fi
  case $2 in
    *//* | */../* | */.. | */) ha_usage "$l_msg" ;;
    /proc/* | /sys/* | /dev/* | /run/* | /etc/argos-host-agent/* | /var/lib/argos-host-agent/*)
      ha_usage "$1: a log path may not be under /proc, /sys, /dev, /run or the host agent's own directories" ;;
  esac
  case "$HA_NL$ALL_GLOBS" in
    *"$HA_NL$2$HA_NL"*) ha_usage "$1: a log path is given twice" ;;
  esac
  if [ "${HA_POLICY:-}" = 1 ]; then ha_policy_path "$1" "$2"; fi
  ALL_GLOBS=$ALL_GLOBS$2$HA_NL
}

ha_add_log() {
  case $1 in
    *=*) l_glob=${1%=*}; l_source=${1##*=} ;;
    *) l_glob=$1; l_source='file' ;;
  esac
  ha_check_log_path --log "$l_glob"
  ha_matches "$l_source" '^[a-z][a-z0-9_.-]{0,31}$' ||
    ha_usage "--log: a log source is 1 to 32 lower-case letters, digits, '_', '.' or '-', starting with a letter"
  case $l_source in
    java | nginx | nginx_error | journald)
      ha_usage "--log: the log sources java, nginx, nginx_error and journald are reserved (use --nginx-access-log, --nginx-error-log or --journald)" ;;
  esac
  LOG_COUNT=$((LOG_COUNT + 1))
  [ "$LOG_COUNT" -le "$HA_MAX_LOGS" ] || ha_usage "at most $HA_MAX_LOGS log options"
  LOG_LINES=$LOG_LINES$LOG_COUNT$HA_TAB$l_glob$HA_TAB$l_source$HA_NL
}

ha_add_journald() {
  ha_once --journald
  ha_policy_feature journald
  JOURNALD=1
  [ -n "$1" ] || return 0
  case $1 in
    ,* | *, | *,,*) ha_usage "--journald: a unit name is 1 to 128 letters, digits, '_', '.', '@', ':' or '-'" ;;
  esac
  j_ifs=$IFS
  IFS=,
  for j_unit in $1; do
    IFS=$j_ifs
    ha_matches "$j_unit" '^[A-Za-z0-9_@:][A-Za-z0-9_.@:-]{0,127}$' ||
      ha_usage "--journald: a unit name is 1 to 128 letters, digits, '_', '.', '@', ':' or '-'"
    case "$HA_NL$JOURNALD_UNIT_LINES" in
      *"$HA_NL$j_unit$HA_NL"*) ha_usage "--journald: a unit is given twice" ;;
    esac
    UNIT_COUNT=$((UNIT_COUNT + 1))
    [ "$UNIT_COUNT" -le "$HA_MAX_JOURNALD_UNITS" ] || ha_usage "at most $HA_MAX_JOURNALD_UNITS journal units"
    JOURNALD_UNIT_LINES=$JOURNALD_UNIT_LINES$j_unit$HA_NL
    IFS=,
  done
  IFS=$j_ifs
}

# ha_add_check <name>=<url>: an HTTP check (ADR-0011 C-343 (2)). The URL goes only into the
# endpoint of its own http_check receiver (single-quoted YAML); the collector never exports it.
ha_add_check() {
  ha_policy_feature http_check
  case $1 in
    *=*) c_name=${1%%=*}; c_url=${1#*=} ;;
    *) c_name=; c_url= ;;
  esac
  ha_matches "$c_name" '^[a-z0-9][a-z0-9_.-]{0,31}$' ||
    ha_usage "an HTTP check is <name>=<url>; the name is 1 to 32 lower-case letters, digits, '_', '.' or '-', starting with a letter or digit"
  c_msg="an HTTP check URL is http:// or https:// with a host, at most $HA_MAX_HTTP_CHECK_URL characters, without user information, spaces, quotes or \$"
  if [ "${#c_url}" -gt "$HA_MAX_HTTP_CHECK_URL" ] ||
    ! ha_matches "$c_url" '^https?://(\[[0-9A-Fa-f:.]{2,45}\]|[A-Za-z0-9.-]{1,253})(:[0-9]{1,5})?([/?#][]A-Za-z0-9._~:/?#[@!&()*+,;=%-]*)?$'; then
    ha_usage "$c_msg"
  fi
  c_rest=${c_url#*://}
  c_auth=${c_rest%%[/?#]*}
  case $c_auth in
    *\]) ;;
    *:*)
      c_port=$(ha_strip_zeros "${c_auth##*:}")
      if [ "$c_port" -lt 1 ] || [ "$c_port" -gt 65535 ]; then
        ha_usage "an HTTP check URL port is 1 to 65535"
      fi
      ;;
  esac
  case "$HA_NL$CHECK_NAMES" in
    *"$HA_NL$c_name$HA_NL"*) ha_usage "an HTTP check name is given twice" ;;
  esac
  CHECK_COUNT=$((CHECK_COUNT + 1))
  [ "$CHECK_COUNT" -le "$HA_MAX_HTTP_CHECKS" ] || ha_usage "at most $HA_MAX_HTTP_CHECKS HTTP checks"
  CHECK_NAMES=$CHECK_NAMES$c_name$HA_NL
  CHECK_LINES=$CHECK_LINES$CHECK_COUNT$HA_TAB$c_name$HA_TAB$c_url$HA_NL
}

# ha_finish: the flags derived from the options.
ha_finish() {
  FILE_LOGS=
  LOGS=
  if [ "$LOG_COUNT" -gt 0 ] || [ "$ACCESS_COUNT" -gt 0 ] || [ "$ERROR_COUNT" -gt 0 ]; then FILE_LOGS=1; fi
  if [ -n "$FILE_LOGS" ] || [ -n "$JOURNALD" ]; then LOGS=1; fi
}

# ha_option_lines: the options as settings lines (the order of the server's normalised profiles).
ha_option_lines() {
  if [ -n "$ENV_NAME" ]; then printf -- '--env %s\n' "$ENV_NAME"; fi
  if [ "$TOP_PROCESSES" -gt 0 ]; then printf -- '--top-processes %s\n' "$TOP_PROCESSES"; fi
  printf '%s' "$PROCESS_LINES" | while IFS=$HA_TAB read -r a b c; do
    if [ -n "$a" ]; then printf -- '--process %s=%s\n' "$a" "$b"; fi
  done
  printf '%s' "$NGINX_LINES" | while IFS=$HA_TAB read -r a b c; do
    if [ -n "$a" ]; then printf -- '--nginx-status-url %s\n' "$b"; fi
  done
  printf '%s' "$LOG_LINES" | while IFS=$HA_TAB read -r a b c; do
    if [ -n "$a" ]; then printf -- '--log %s=%s\n' "$b" "$c"; fi
  done
  printf '%s' "$NGINX_ACCESS_PATHS" | while IFS= read -r a; do
    if [ -n "$a" ]; then printf -- '--nginx-access-log %s\n' "$a"; fi
  done
  printf '%s' "$NGINX_ERROR_PATHS" | while IFS= read -r a; do
    if [ -n "$a" ]; then printf -- '--nginx-error-log %s\n' "$a"; fi
  done
  if [ -n "$JOURNALD" ]; then
    if [ -n "$JOURNALD_UNIT_LINES" ]; then
      printf -- '--journald=%s\n' "$(printf '%s' "$JOURNALD_UNIT_LINES" | tr '\n' ',' | sed 's/,$//')"
    else
      printf -- '--journald\n'
    fi
  fi
  printf '%s' "$CHECK_LINES" | while IFS=$HA_TAB read -r a b c; do
    if [ -n "$a" ]; then printf -- '--http-check %s=%s\n' "$b" "$c"; fi
  done
  if [ -n "$CUSTOM_OTLP" ]; then printf -- '--custom-metrics-otlp\n'; fi
  if [ -n "$STATSD_PORT" ]; then printf -- '--custom-metrics-statsd %s\n' "$STATSD_PORT"; fi
}

# --- remote settings (docs/27 section 3.3.11) -------------------------------------------------------

# ha_parse_settings <file>: reads a settings body ("# argos-host-settings 1", "# version <n>", option
# lines) and adds its options with ha_option. Sets SETTINGS_VERSION and SETTINGS_PROFILE. Header
# lines start with "# "; unknown header lines are ignored, an unknown option refuses the body.
ha_parse_settings() {
  s_file=$1
  HA_CONTEXT=
  s_size=$(wc -c <"$s_file" | tr -d ' ')
  [ "$s_size" -le "$HA_SETTINGS_MAX_BYTES" ] || ha_usage "the settings are larger than 64 KiB"
  [ "$(tr -d '\000' <"$s_file" | wc -c | tr -d ' ')" = "$s_size" ] || ha_usage "the settings hold a NUL byte"
  if grep -q "$HA_CR" "$s_file"; then ha_usage "the settings hold a carriage return"; fi
  if grep -q "$HA_TAB" "$s_file"; then ha_usage "the settings hold a tab"; fi
  s_long=$(LC_ALL=C awk -v max="$HA_SETTINGS_MAX_LINE_BYTES" 'length($0) > max { print NR; exit }' "$s_file")
  [ -z "$s_long" ] || ha_usage "line $s_long: a line is at most $HA_SETTINGS_MAX_LINE_BYTES bytes"
  s_lines=$(LC_ALL=C awk 'END { print NR }' "$s_file")
  [ "$s_lines" -le "$HA_SETTINGS_MAX_LINES" ] || ha_usage "the settings have more than $HA_SETTINGS_MAX_LINES lines"
  ha_reset
  SETTINGS_VERSION=
  SETTINGS_PROFILE=
  s_n=0
  s_format=
  while IFS= read -r s_line || [ -n "$s_line" ]; do
    s_n=$((s_n + 1))
    HA_CONTEXT="line $s_n: "
    case $s_line in
      '') continue ;;
      '# '*)
        s_head=${s_line#\# }
        case $s_head in
          'argos-host-settings '*)
            [ -z "$s_format" ] && [ "$s_n" -eq 1 ] && [ "$s_head" = 'argos-host-settings 1' ] ||
              ha_usage "the settings format is not 'argos-host-settings 1'"
            s_format=1
            ;;
          'version '*)
            [ -z "$SETTINGS_VERSION" ] || ha_usage "the version is given twice"
            ha_matches "${s_head#version }" '^[0-9]{1,9}$' || ha_usage "the version is a whole number"
            SETTINGS_VERSION=$(ha_strip_zeros "${s_head#version }")
            ;;
          'profile '*)
            # Shown in messages only; anything printable, at most 128 characters.
            SETTINGS_PROFILE=$(printf '%s' "${s_head#profile }" | LC_ALL=C tr -cd '[:print:]' | cut -c1-128)
            ;;
        esac
        continue
        ;;
      --*) ;;
      *) ha_usage "a line is an option (--name or --name value) or a header line (# ...)" ;;
    esac
    [ -n "$s_format" ] || ha_usage "the settings format is not 'argos-host-settings 1'"
    s_name=${s_line%% *}
    HA_CONTEXT="line $s_n (${s_name%%=*}): "
    if ! ha_is_option "$s_name"; then
      if ha_is_install_option "$s_name"; then
        ha_usage "this installation option is set by install.sh on the host, never by the Argos server"
      fi
      ha_usage "unknown option"
    fi
    if [ "$s_name" = "$s_line" ]; then
      ha_option "$s_name"
    else
      ha_option "$s_name" "${s_line#* }"
    fi
  done <"$s_file"
  HA_CONTEXT=
  [ -n "$s_format" ] || ha_usage "the settings format is not 'argos-host-settings 1'"
  [ -n "$SETTINGS_VERSION" ] || ha_usage "the settings have no version line"
  ha_finish
}

# --- the local policy (ADR-0011 C-342 (4)) ----------------------------------------------------------

ha_policy_defaults() {
  POLICY_LOGS=on
  POLICY_JOURNALD=on
  POLICY_PROCESS=on
  POLICY_HTTP_CHECK=on
  POLICY_CUSTOM_METRICS=on
  POLICY_ROOTS=$HA_DEFAULT_LOG_ROOTS
  POLICY_PATTERNS=$HA_DEFAULT_LOG_PATTERNS
  POLICY_TELEMETRY_PORT=$HA_DEFAULT_TELEMETRY_PORT
}

# ha_check_port <value>: a TCP or UDP port from 1024 to 65535 (leading zeros allowed).
ha_check_port() {
  ha_matches "$1" '^[0-9]{4,5}$' && [ "$(ha_strip_zeros "$1")" -ge 1024 ] &&
    [ "$(ha_strip_zeros "$1")" -le 65535 ]
}

# ha_check_telemetry_port <value>: a port for the collector's own metrics (not 4317 or 4318, the
# ports of custom metrics over OTLP).
ha_check_telemetry_port() {
  ha_check_port "$1" || return 1
  case $(ha_strip_zeros "$1") in 4317 | 4318) return 1 ;; esac
  return 0
}

ha_policy_switch() {
  # ha_policy_switch <feature>: prints on or off.
  case $1 in
    logs) printf '%s' "$POLICY_LOGS" ;;
    journald) printf '%s' "$POLICY_JOURNALD" ;;
    process) printf '%s' "$POLICY_PROCESS" ;;
    http_check) printf '%s' "$POLICY_HTTP_CHECK" ;;
    custom_metrics) printf '%s' "$POLICY_CUSTOM_METRICS" ;;
  esac
}

# ha_policy_deny <feature>: turns a feature off (install.sh --deny-remote).
ha_policy_deny() {
  case $1 in
    logs) POLICY_LOGS=off ;;
    journald) POLICY_JOURNALD=off ;;
    process) POLICY_PROCESS=off ;;
    http_check) POLICY_HTTP_CHECK=off ;;
    custom_metrics) POLICY_CUSTOM_METRICS=off ;;
    *) ha_usage "--deny-remote is one of logs, journald, process, http_check or custom_metrics" ;;
  esac
}

# ha_policy_feature <feature>: with HA_POLICY=1, the feature must be on.
ha_policy_feature() {
  [ "${HA_POLICY:-}" = 1 ] || return 0
  [ "$(ha_policy_switch "$1")" = on ] ||
    ha_usage "$1 is turned off on this host by the local policy (install.sh --deny-remote $1)"
}

# The paths no policy can allow: secrets, kernel and device trees, the agent's own files.
ha_denied_path() {
  case $1 in
    /etc/shadow* | /etc/gshadow* | /root | /root/* | /proc/* | /sys/* | /dev/* | /run/* | \
      /etc/argos-host-agent/* | /var/lib/argos-host-agent/* | /opt/argos-host-agent/* | \
      */.ssh/* | /var/log/btmp* | /var/log/wtmp* | /var/log/lastlog* | /var/log/faillog*) return 0 ;;
  esac
  case ${1##*/} in
    *.pem | *.key | *.p12 | *.jks | *.keystore) return 0 ;;
  esac
  return 1
}

# ha_policy_path <option> <glob>: the glob is under an allowed root, its file name looks like a log
# and it is not on the fixed deny list. The glob's last part is compared as text: '*.log' ends
# like '*.log', '*' does not.
ha_policy_path() {
  if ha_denied_path "$2"; then
    ha_usage "$1 $2: never allowed (secrets, kernel files and the agent's own files are refused on every host)"
  fi
  # A bracket expression could hold the letters of a log name pattern without meaning them
  # ('*[access_log]*' contains access_log but matches almost any name), so remote paths use only
  # * ? and **, whose other characters are literal.
  case $2 in
    *'['* | *']'*) ha_usage "$1 $2: a remote log path may use the wildcards * ? and ** but not [...]" ;;
  esac
  r_ok=
  r_ifs=$IFS
  IFS=$HA_NL
  for r_root in $POLICY_ROOTS; do
    case $2 in
      "$r_root"/*) r_ok=1 ;;
    esac
  done
  IFS=$r_ifs
  [ -n "$r_ok" ] ||
    ha_usage "$1 $2: not under a log directory allowed by the local policy ($(ha_policy_roots_text ', '); install.sh --allow-log-root)"
  r_base=${2##*/}
  r_dir=${2%/*}
  r_ok=
  if [ "$r_dir" = /var/log ]; then
    case $r_base in
      *.* | *[*?[]*) ;;
      *) r_ok=1 ;;
    esac
  fi
  IFS=$HA_NL
  for r_pat in $POLICY_PATTERNS; do
    # shellcheck disable=SC2254 # the pattern is matched as a pattern on purpose
    case $r_base in
      $r_pat) r_ok=1 ;;
    esac
  done
  IFS=$r_ifs
  [ -n "$r_ok" ] ||
    ha_usage "$1 $2: the file name does not look like a log ($(printf '%s' "$POLICY_PATTERNS" | awk 'NF { out = out (n++ ? " " : "") $0 } END { printf "%s", out }'), or a file right under /var/log without an extension; install.sh --allow-log-pattern)"
}

ha_policy_roots_text() {
  # ha_policy_roots_text <separator>: the allowed log directories in one line.
  printf '%s' "$POLICY_ROOTS" | awk -v s="$1" 'NF { out = out (n++ ? s : "") $0 } END { printf "%s", out }'
}

ha_check_root() {
  # ha_check_root <dir>: a directory --allow-log-root may add.
  if ! ha_matches "$1" '^/[A-Za-z0-9._/-]{1,200}$'; then
    ha_usage "--allow-log-root is an absolute directory of letters, digits, '.', '_', '-' and '/'"
  fi
  case $1 in
    / | *//* | */../* | */.. | */. | */) ha_usage "--allow-log-root is an absolute directory, not / and without . or .. parts" ;;
  esac
  if ha_denied_path "$1/x.log" || [ "$1" = /root ]; then
    ha_usage "--allow-log-root: $1 can never hold allowed logs"
  fi
}

ha_policy_add_root() {
  ha_check_root "$1"
  case "$HA_NL$POLICY_ROOTS" in
    *"$HA_NL$1$HA_NL"*) return 0 ;;
  esac
  POLICY_ROOTS=$POLICY_ROOTS$1$HA_NL
}

ha_policy_add_pattern() {
  if ! ha_matches "$1" '^[]A-Za-z0-9._*?[-]{1,64}$'; then
    ha_usage "--allow-log-pattern is a file name pattern of letters, digits, '.', '_', '-' and the wildcards * ? [ ]"
  fi
  [ -n "$(printf '%s' "$1" | tr -d '*?[]')" ] ||
    ha_usage "--allow-log-pattern needs at least one letter, digit, '.', '_' or '-' (a pattern of wildcards only would allow every file)"
  case "$HA_NL$POLICY_PATTERNS" in
    *"$HA_NL$1$HA_NL"*) return 0 ;;
  esac
  POLICY_PATTERNS=$POLICY_PATTERNS$1$HA_NL
}

# ha_policy_write: the policy file's text.
ha_policy_write() {
  echo "# Argos host agent local policy (ADR-0011 C-342 (4), docs/27 section 3.3.11). Written by"
  echo "# install.sh, owned by root: settings from the Argos server never go beyond it. Change it with"
  echo "# install.sh (--allow-log-root, --allow-log-pattern, --deny-remote) or edit it as root; the next"
  echo "# settings check (within a minute) uses it. Secrets, kernel files and the agent's own files are"
  echo "# refused whatever this file says."
  printf 'remote_settings %s\n' "$1"
  for f in $HA_FEATURES; do
    printf '%s %s\n' "$f" "$(ha_policy_switch "$f")"
  done
  printf 'telemetry_port %s\n' "$POLICY_TELEMETRY_PORT"
  printf '%s' "$POLICY_ROOTS" | while IFS= read -r a; do
    if [ -n "$a" ]; then printf 'log_root %s\n' "$a"; fi
  done
  printf '%s' "$POLICY_PATTERNS" | while IFS= read -r a; do
    if [ -n "$a" ]; then printf 'log_pattern %s\n' "$a"; fi
  done
}

# ha_policy_load <file>: reads a policy file; an invalid line refuses it (fail closed).
ha_policy_load() {
  [ -r "$1" ] || ha_fail "the local policy $1 cannot be read"
  POLICY_LOGS=off
  POLICY_JOURNALD=off
  POLICY_PROCESS=off
  POLICY_HTTP_CHECK=off
  POLICY_CUSTOM_METRICS=off
  POLICY_ROOTS=
  POLICY_PATTERNS=
  POLICY_REMOTE=off
  POLICY_TELEMETRY_PORT=$HA_DEFAULT_TELEMETRY_PORT
  p_n=0
  while IFS= read -r p_line || [ -n "$p_line" ]; do
    p_n=$((p_n + 1))
    case $p_line in
      '' | '#'*) continue ;;
    esac
    p_key=${p_line%% *}
    p_val=${p_line#* }
    case $p_key in
      remote_settings | logs | journald | process | http_check | custom_metrics)
        case $p_val in
          on | off) ;;
          *) ha_fail "the local policy line $p_n is not '<switch> on|off'" ;;
        esac
        case $p_key in
          remote_settings) POLICY_REMOTE=$p_val ;;
          logs) POLICY_LOGS=$p_val ;;
          journald) POLICY_JOURNALD=$p_val ;;
          process) POLICY_PROCESS=$p_val ;;
          http_check) POLICY_HTTP_CHECK=$p_val ;;
          custom_metrics) POLICY_CUSTOM_METRICS=$p_val ;;
        esac
        ;;
      log_root)
        (ha_check_root "$p_val") 2>/dev/null || ha_fail "the local policy line $p_n is not an allowed log directory"
        POLICY_ROOTS=$POLICY_ROOTS$p_val$HA_NL
        ;;
      log_pattern)
        ha_matches "$p_val" '^[]A-Za-z0-9._*?[-]{1,64}$' || ha_fail "the local policy line $p_n is not a file name pattern"
        POLICY_PATTERNS=$POLICY_PATTERNS$p_val$HA_NL
        ;;
      telemetry_port)
        ha_check_telemetry_port "$p_val" ||
          ha_fail "the local policy line $p_n is not 'telemetry_port <1024 to 65535, not 4317 or 4318>'"
        POLICY_TELEMETRY_PORT=$(ha_strip_zeros "$p_val")
        ;;
      *) ha_fail "the local policy line $p_n is not understood" ;;
    esac
  done <"$1"
}

# ha_policy_summary <caps>: the "policy" line of the settings status (docs/27 section 3.3.11), at
# most 500 characters (a long list of log directories ends with "...").
ha_policy_summary() {
  s_roots=$(ha_policy_roots_text ',')
  if [ "${#s_roots}" -gt 380 ]; then
    s_roots="$(printf '%s' "$s_roots" | cut -c1-376),..."
  fi
  printf 'logs=%s,log_roots=%s,journald=%s,process=%s,http_check=%s,custom_metrics=%s,caps=%s' \
    "$POLICY_LOGS" "$s_roots" "$POLICY_JOURNALD" "$POLICY_PROCESS" \
    "$POLICY_HTTP_CHECK" "$POLICY_CUSTOM_METRICS" "$1"
}

# --- the installation settings (install.conf) -------------------------------------------------------

ha_conf_write() {
  echo "# Argos host agent installation settings. Written by install.sh, read by argos-host-agent-sync;"
  echo "# owned by root: the Argos server cannot change them (ADR-0011 C-342)."
  printf 'mode %s\n' "$INSTALL_MODE"
  printf 'server %s\n' "$SERVER"
  if [ -n "$API_URL" ]; then printf 'api_url %s\n' "$API_URL"; fi
  if [ -n "$CA_PATH" ]; then printf 'ca_file %s\n' "$CA_PATH"; fi
  if [ -n "$SERVER_NAME" ]; then printf 'server_name %s\n' "$SERVER_NAME"; fi
  if [ -n "$PLAINTEXT" ]; then echo 'plaintext 1'; fi
  if [ -n "$EC2" ]; then echo 'ec2 1'; fi
  printf 'binary %s\n' "$BINARY"
  printf 'agent_version %s\n' "$VERSION"
  printf 'format %s\n' "$FORMAT"
  printf 'config %s\n' "$CONFIG_PATH"
  printf 'unit %s\n' "$UNIT_KIND"
}

# ha_conf_read <file>: sets INSTALL_MODE, SERVER, API_URL, CA_PATH, SERVER_NAME, PLAINTEXT, EC2,
# BINARY, VERSION, FORMAT, CONFIG_PATH and UNIT_KIND; every value is checked again.
ha_conf_read() {
  [ -r "$1" ] || ha_fail "$1 cannot be read; run install.sh first"
  INSTALL_MODE=
  SERVER=
  API_URL=
  CA_PATH=
  SERVER_NAME=
  PLAINTEXT=
  EC2=
  BINARY=
  VERSION=
  FORMAT=
  CONFIG_PATH=
  UNIT_KIND=
  while IFS= read -r c_line || [ -n "$c_line" ]; do
    case $c_line in
      '' | '#'*) continue ;;
    esac
    c_key=${c_line%% *}
    c_val=${c_line#* }
    case $c_key in
      mode) INSTALL_MODE=$c_val ;;
      server) SERVER=$c_val ;;
      api_url) API_URL=$c_val ;;
      ca_file) CA_PATH=$c_val ;;
      server_name) SERVER_NAME=$c_val ;;
      plaintext) PLAINTEXT=1 ;;
      ec2) EC2=1 ;;
      binary) BINARY=$c_val ;;
      agent_version) VERSION=$c_val ;;
      format) FORMAT=$c_val ;;
      config) CONFIG_PATH=$c_val ;;
      unit) UNIT_KIND=$c_val ;;
    esac
  done <"$1"
  case $INSTALL_MODE in local | remote) ;; *) ha_fail "$1: mode is local or remote" ;; esac
  ha_check_server "$SERVER" || ha_fail "$1: server is not host:port"
  if [ -n "$API_URL" ]; then ha_check_api_url "$API_URL" || ha_fail "$1: api_url is not an Argos address"; fi
  if [ -n "$CA_PATH" ]; then ha_matches "$CA_PATH" '^/[A-Za-z0-9._/-]{1,255}$' || ha_fail "$1: ca_file is not a path"; fi
  if [ -n "$SERVER_NAME" ]; then ha_matches "$SERVER_NAME" '^[A-Za-z0-9.-]{1,253}$' || ha_fail "$1: server_name is not a host name"; fi
  ha_matches "$BINARY" '^/[A-Za-z0-9._/-]{1,255}$' || ha_fail "$1: binary is not a path"
  ha_matches "$VERSION" '^[A-Za-z0-9._+-]{1,64}$' || ha_fail "$1: agent_version is invalid"
  ha_matches "$CONFIG_PATH" '^/[A-Za-z0-9._/-]{1,255}$' || ha_fail "$1: config is not a path"
  case $UNIT_KIND in full | compat) ;; *) ha_fail "$1: unit is full or compat" ;; esac
}

ha_check_server() {
  ha_matches "$1" '^[]A-Za-z0-9.:[-]{1,250}:[0-9]{1,5}$'
}

# ha_check_api_url <url>: the Argos API base URL (https://host[:port][/path], no user information,
# query or fragment). http:// only with PLAINTEXT=1 (evaluation).
ha_check_api_url() {
  ha_matches "$1" '^https?://(\[[0-9A-Fa-f:.]{2,45}\]|[A-Za-z0-9.-]{1,253})(:[0-9]{1,5})?(/[A-Za-z0-9._~/-]*)?$' || return 1
  case $1 in
    http://*) [ -n "${PLAINTEXT:-}" ] || return 1 ;;
  esac
  return 0
}

# --- rendering (the rules of HostAgentConfigRenderer on the server) ---------------------------------

# --- the collector's listeners (docs/27 section 3.3.13) ------------------------------------------

# ha_config_ports <configuration file>: the ports a rendered configuration listens on (all on
# 127.0.0.1), one line each: "<tcp|udp> <port> <telemetry|otlp|statsd>". Nothing for a missing file.
ha_config_ports() {
  [ -n "$1" ] && [ -r "$1" ] || return 0
  awk '
    /^        endpoint: 127\.0\.0\.1:[0-9]+$/ { p = $2; sub(/^127\.0\.0\.1:/, "", p); print "tcp " p " otlp"; u = ""; next }
    /^    endpoint: .127\.0\.0\.1:[0-9]+.$/ { u = $2; gsub(/[^0-9.:]/, "", u); sub(/^127\.0\.0\.1:/, "", u); next }
    /^    transport: udp$/ { if (u != "") print "udp " u " statsd"; u = ""; next }
    /^                port: [0-9]+$/ { print "tcp " $2 " telemetry"; u = ""; next }
    { u = "" }
  ' "$1"
}

# ha_listeners <tcp|udp>: the sockets that keep the collector from listening on 127.0.0.1 (TCP
# listening, UDP bound; on 127.0.0.1 or on all addresses, IPv4 or IPv6), one line each:
# "<port> <pids, comma-separated, or -> <socket inode or ->". ss when the host has it, else
# /proc/net/tcp(6) and /proc/net/udp(6). ss shows the processes it may see (all of them for root).
ha_listeners() {
  if command -v ss >/dev/null 2>&1; then
    if [ "$1" = tcp ]; then l_flags=-ltnp; else l_flags=-lunp; fi
    if l_out=$(ss "$l_flags" 2>/dev/null); then
      printf '%s\n' "$l_out" | awk '
        $1 == "State" || $1 == "Netid" || NF < 5 { next }
        {
          a = $4
          port = a
          sub(/.*:/, "", port)
          if (port !~ /^[0-9]+$/) next
          a = substr(a, 1, length(a) - length(port) - 1)
          sub(/%.*/, "", a)
          gsub(/\[|\]/, "", a)
          if (a != "127.0.0.1" && a != "0.0.0.0" && a != "*" && a != "::" && a != "::ffff:127.0.0.1" && a != "::ffff:0.0.0.0") next
          pids = ""
          r = $0
          while (match(r, /pid=[0-9]+/)) { pids = pids "," substr(r, RSTART + 4, RLENGTH - 4); r = substr(r, RSTART + RLENGTH) }
          r = $0
          # iproute2 before 4.0: users:(("name",<pid>,<fd>))
          if (pids == "") while (match(r, /",[0-9]+,/)) { pids = pids "," substr(r, RSTART + 2, RLENGTH - 3); r = substr(r, RSTART + RLENGTH) }
          if (pids == "") pids = "-"; else pids = substr(pids, 2)
          print port " " pids " -"
        }'
      return 0
    fi
  fi
  if [ "$1" = tcp ]; then l_state=0A; else l_state=07; fi
  for l_f in "/proc/net/$1" "/proc/net/${1}6"; do
    [ -r "$l_f" ] || continue
    awk -v st="$l_state" '
      function hex(s, i, n) {
        n = 0
        for (i = 1; i <= length(s); i++) n = n * 16 + index("0123456789ABCDEF", substr(s, i, 1)) - 1
        return n
      }
      FNR == 1 || toupper($4) != st { next }
      {
        split($2, a, ":")
        h = toupper(a[1])
        # all addresses (IPv4 0.0.0.0, IPv6 ::), 127.0.0.1 and ::ffff:127.0.0.1 or ::ffff:0.0.0.0, in
        # the byte order of little- and big-endian hosts
        if (h ~ /^0+$/ || h == "0100007F" || h == "7F000001" ||
          h == "0000000000000000FFFF00000100007F" || h == "00000000000000000000FFFF7F000001" ||
          h == "0000000000000000FFFF000000000000" || h == "00000000000000000000FFFF00000000")
          print hex(toupper(a[2])) " - " $10
      }' "$l_f"
  done
}

# ha_port_check <new configuration> <running configuration or empty> <collector pid or 0>: prints
# "<port> <tcp|udp> <role>" of the first port of the new configuration that another process holds
# and returns 1; returns 0 when every port is free or held by the running collector. A socket whose
# process cannot be seen (as the agent user, a collector with capabilities hides its /proc/<pid>/fd)
# counts as the collector's when it is running and its configuration listens on that port too.
ha_port_check() {
  k_new=$(ha_config_ports "$1")
  k_run=$(ha_config_ports "$2")
  k_pid=$3
  case $k_pid in '' | *[!0-9]*) k_pid=0 ;; esac
  k_known=
  k_inodes=
  if [ "$k_pid" != 0 ] && k_fds=$(ls -l "/proc/$k_pid/fd" 2>/dev/null); then
    k_known=1
    k_inodes=$(printf '%s\n' "$k_fds" | sed -n 's/.*socket:\[\([0-9]*\)\].*/\1/p' | tr '\n' ' ')
  fi
  for k_proto in tcp udp; do
    k_want=$(printf '%s\n' "$k_new" | awk -v p="$k_proto" '$1 == p { printf " %s:%s", $2, $3 }')
    [ -n "$k_want" ] || continue
    k_have=$(printf '%s\n' "$k_run" | awk -v p="$k_proto" '$1 == p { printf " %s", $2 }')
    k_hit=$(ha_listeners "$k_proto" | awk -v want="$k_want " -v have="$k_have " -v pid="$k_pid" \
      -v inodes=" $k_inodes" -v known="$k_known" -v proto="$k_proto" '
      {
        at = index(want, " " $1 ":")
        if (at == 0) next
        role = substr(want, at + length($1) + 2)
        sub(/ .*/, "", role)
        if ($2 != "-") ours = (pid != 0 && index("," $2 ",", "," pid ",") > 0)
        else if ($3 != "-" && known != "") ours = (index(inodes, " " $3 " ") > 0)
        else ours = (pid != 0 && index(have, " " $1 " ") > 0)
        if (!ours) { print $1 " " proto " " role; exit }
      }')
    if [ -n "$k_hit" ]; then
      printf '%s\n' "$k_hit"
      return 1
    fi
  done
  return 0
}

# ha_port_reason <port> <tcp|udp> <role>: why that port keeps the collector from starting, and what
# to do (the installation's error and the reason of rejected remote settings).
ha_port_reason() {
  case $3 in
    telemetry) printf 'port %s/%s on 127.0.0.1 is in use by another process; the agent serves its own metrics there: choose a free port with install.sh --telemetry-port <1024 to 65535>' "$1" "$2" ;;
    otlp) printf 'port %s/%s on 127.0.0.1 is in use by another process; custom metrics over OTLP (--custom-metrics-otlp) listen on 4317 and 4318: free both ports or turn the option off' "$1" "$2" ;;
    *) printf 'port %s/%s on 127.0.0.1 is in use by another process; StatsD custom metrics (--custom-metrics-statsd) listen there: choose another port' "$1" "$2" ;;
  esac
}

# ha_render <agent version> <ca file path or empty>: prints the configuration of the options with
# SERVER, SERVER_NAME, PLAINTEXT, EC2, SETTINGS_VERSION (default 0) and SETTINGS_MODE (default local).
ha_render() {
  r_version=${SETTINGS_VERSION:-0}
  r_mode=${SETTINGS_MODE:-local}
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
    printf 'G\tLOGS\t%s\n' "$LOGS"
    printf 'G\tFILE_LOGS\t%s\n' "$FILE_LOGS"
    if [ "$ACCESS_COUNT" -gt 0 ]; then printf 'G\tNGINX_ACCESS_LOG\t1\n'; else printf 'G\tNGINX_ACCESS_LOG\t\n'; fi
    if [ "$ERROR_COUNT" -gt 0 ]; then printf 'G\tNGINX_ERROR_LOG\t1\n'; else printf 'G\tNGINX_ERROR_LOG\t\n'; fi
    printf 'G\tJOURNALD\t%s\n' "$JOURNALD"
    if [ "$UNIT_COUNT" -gt 0 ]; then printf 'G\tJOURNALD_UNITS\t1\n'; else printf 'G\tJOURNALD_UNITS\t\n'; fi
    printf 'G\tSETTINGS_VERSION\t%s\n' "$r_version"
    printf 'G\tSETTINGS_MODE\t%s\n' "$r_mode"
    if [ "$r_mode" = remote ]; then printf 'G\tREMOTE\t1\n'; else printf 'G\tREMOTE\t\n'; fi
    if [ "$TOP_PROCESSES" -gt 0 ]; then printf 'G\tTOP\t1\n'; else printf 'G\tTOP\t\n'; fi
    printf 'G\tTOP_PROCESSES\t%s\n' "$TOP_PROCESSES"
    if [ "$CHECK_COUNT" -gt 0 ]; then printf 'G\tHTTP_CHECK\t1\n'; else printf 'G\tHTTP_CHECK\t\n'; fi
    if [ -n "$CUSTOM_OTLP" ] || [ -n "$STATSD_PORT" ]; then printf 'G\tCUSTOM\t1\n'; else printf 'G\tCUSTOM\t\n'; fi
    printf 'G\tCUSTOM_OTLP\t%s\n' "$CUSTOM_OTLP"
    if [ -n "$STATSD_PORT" ]; then printf 'G\tCUSTOM_STATSD\t1\n'; else printf 'G\tCUSTOM_STATSD\t\n'; fi
    printf 'G\tSTATSD_PORT\t%s\n' "$STATSD_PORT"
    printf 'G\tTELEMETRY_PORT\t%s\n' "${POLICY_TELEMETRY_PORT:-$HA_DEFAULT_TELEMETRY_PORT}"
    printf '%s' "$PROCESS_LINES" | while IFS=$HA_TAB read -r a b c; do
      if [ -n "$a" ]; then printf 'P\t%s\t%s\t%s\n' "$a" "$b" "$c"; fi
    done
    printf '%s' "$NGINX_LINES" | while IFS=$HA_TAB read -r a b c; do
      if [ -n "$a" ]; then printf 'N\t%s\t%s\t%s\n' "$a" "$b" "$c"; fi
    done
    printf '%s' "$LOG_LINES" | while IFS=$HA_TAB read -r a b c; do
      if [ -n "$a" ]; then printf 'L\t%s\t%s\t%s\n' "$a" "$b" "$c"; fi
    done
    printf '%s' "$NGINX_ACCESS_PATHS" | while IFS= read -r a; do
      if [ -n "$a" ]; then printf 'A\t%s\n' "$a"; fi
    done
    printf '%s' "$NGINX_ERROR_PATHS" | while IFS= read -r a; do
      if [ -n "$a" ]; then printf 'E\t%s\n' "$a"; fi
    done
    printf '%s' "$JOURNALD_UNIT_LINES" | while IFS= read -r a; do
      if [ -n "$a" ]; then printf 'U\t%s\n' "$a"; fi
    done
    printf '%s' "$CHECK_LINES" | while IFS=$HA_TAB read -r a b c; do
      if [ -n "$a" ]; then printf 'H\t%s\t%s\t%s\n' "$a" "$b" "$c"; fi
    done
  } >"$HA_WORK/values"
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
      else if ($1 == "L") { ln_++; lid[ln_] = $2; lglob[ln_] = $3; lsource[ln_] = $4 }
      else if ($1 == "A") { an++; apath[an] = $2 }
      else if ($1 == "E") { en++; epath[en] = $2 }
      else if ($1 == "U") { un++; uname_[un] = $2 }
      else if ($1 == "H") { hn++; hid[hn] = $2; hname[hn] = $3; hurl[hn] = $4 }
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
              # The global values first, then the item values: an item value is never read as a
              # placeholder (a unit name or a URL may hold @).
              if (each == "PROCESS") {
                for (i = 1; i <= pn; i++) for (j = 1; j <= bn; j++)
                  emit(subst(subst(subst(globals(buf[j]), "P_NAME", pname[i]), "P_REGEX", pregex[i]), "P_OTTL", pottl[i]))
              } else if (each == "NGINX") {
                for (i = 1; i <= nn; i++) for (j = 1; j <= bn; j++)
                  emit(subst(subst(subst(globals(buf[j]), "N_ID", nid[i]), "N_URL", nurl[i]), "N_LABEL", nlabel[i]))
              } else if (each == "LOG") {
                for (i = 1; i <= ln_; i++) for (j = 1; j <= bn; j++)
                  emit(subst(subst(subst(globals(buf[j]), "L_ID", lid[i]), "L_GLOB", lglob[i]), "L_SOURCE", lsource[i]))
              } else if (each == "NGINX_ACCESS_LOG") {
                for (i = 1; i <= an; i++) for (j = 1; j <= bn; j++) emit(subst(globals(buf[j]), "A_PATH", apath[i]))
              } else if (each == "NGINX_ERROR_LOG") {
                for (i = 1; i <= en; i++) for (j = 1; j <= bn; j++) emit(subst(globals(buf[j]), "E_PATH", epath[i]))
              } else if (each == "JOURNALD_UNIT") {
                for (i = 1; i <= un; i++) for (j = 1; j <= bn; j++) emit(subst(globals(buf[j]), "U_NAME", uname_[i]))
              } else if (each == "HTTP_CHECK") {
                for (i = 1; i <= hn; i++) for (j = 1; j <= bn; j++)
                  emit(subst(subst(subst(globals(buf[j]), "H_ID", hid[i]), "H_NAME", hname[i]), "H_URL", hurl[i]))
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
  ' "$HA_WORK/values" "$HA_TEMPLATE"
}

# ha_count_log_files <glob>: the files a log glob matches now (docs/23 section 2.2: at most 500 in
# all). A pattern with ** is counted with find, whose * also crosses directories (an upper bound).
ha_count_log_files() {
  case $1 in
    *'**'*)
      c_dir=${1%%[*?[]*}
      c_dir=${c_dir%/*}
      [ -n "$c_dir" ] || c_dir=/
      if [ ! -d "$c_dir" ] || ! command -v find >/dev/null 2>&1; then
        echo 0
        return
      fi
      c_pat=$(printf '%s' "$1" | sed -e 's#\*\*/#*#g' -e 's#\*\*#*#g')
      find "$c_dir" -type f -path "$c_pat" ! -name '*.gz' ! -name '*.bz2' ! -name '*.xz' \
        ! -name '*.zst' ! -name '*.zip' 2>/dev/null | head -n $((HA_MAX_LOG_FILES + 1)) | wc -l | tr -d ' '
      ;;
    *)
      c_n=0
      set +f
      for c_f in $1; do
        [ -f "$c_f" ] || continue
        case $c_f in *.gz | *.bz2 | *.xz | *.zst | *.zip) continue ;; esac
        c_n=$((c_n + 1))
      done
      set -f
      echo "$c_n"
      ;;
  esac
}

# ha_count_all_logs <warn>: the files of every log glob; with <warn> 1 a glob without files is named.
ha_count_all_logs() {
  a_total=0
  a_ifs=$IFS
  IFS=$HA_NL
  for a_glob in $ALL_GLOBS; do
    IFS=$a_ifs
    a_n=$(ha_count_log_files "$a_glob")
    if [ "$a_n" -eq 0 ] && [ "$1" = 1 ]; then
      ha_warn "no file matches $a_glob yet; it is read when it appears"
    fi
    a_total=$((a_total + a_n))
    IFS=$HA_NL
  done
  IFS=$a_ifs
  echo "$a_total"
}

#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
#
# argos-install.sh: installs Argos with Docker Compose and HTTPS in one command (docs/17 section
# 3.11, ADR-0010 C-272). It checks the prerequisites, loads the server image, checks the TLS
# certificate and places it for the agents' gRPC port 9100 (tls/server.*) and for the reverse proxy
# on 443 (tls/proxy.*), runs argos-env-init.sh with the proxy settings, starts the stack with
# argos-compose.sh up, runs smoke.sh and prints the next steps. Running it again on an installed
# host keeps .env, every secret and all data, and brings the stack up again. It prints no secret.
#
# Usage: sudo ./argos-install.sh --domain NAME (--cert FILE --key FILE [--chain FILE] | --self-signed-tls) [options]
#   --domain NAME        the host name that users open in the browser and agents connect to; the
#                        public URL becomes https://NAME. Required for a new installation
#   --cert FILE          the certificate of NAME (PEM). A full chain (the certificate, then the
#                        intermediate CA certificates) is fine; a wildcard certificate too
#   --key FILE           its private key (PEM, unencrypted; PKCS#1, SEC1 or PKCS#8: it is converted
#                        to PKCS#8)
#   --chain FILE         the intermediate CA certificates, when --cert holds the certificate only
#   --self-signed-tls    evaluation only: a self-signed certificate for NAME instead of --cert and
#                        --key (browsers warn; agents need tls/server.crt as their ca-file)
#   --tz ZONE            time zone of alert messages (ARGOS_TZ_DISPLAY), for example Asia/Seoul;
#                        UTC for a new installation unless given
#   --image-tar FILE     load the server image from this archive of docker save (.tar or .tar.gz)
#                        first. Default: argos-server-image.tar.gz next to this script, when it
#                        exists (the installation bundle)
#   --grpc-bind ADDR     host IPv4 address of port 9100 (default 0.0.0.0: agents of other hosts)
#   --ram-mb N           plan the memory for N MiB (argos-env-init.sh --ram-mb)
#   --timeout SECONDS    wait at most this long for the stack to become healthy (default 600)
#   --force              replace tls/server.* and tls/proxy.* files that differ from the given
#                        certificate and key (the old files are kept as <file>.bak-<time>)
#   -h, --help           show this text
#
# A new installation needs --domain and either --cert and --key or --self-signed-tls. On an
# installed host (.env exists) every option may be left out: .env, secrets/ and tls/ are kept, the
# stack is brought up and checked again; an option that is given changes only its own setting.
# The installed directory is deploy/compose next to this script (the installation bundle) or the
# directory of this script. The collector packages of the host agent in host-agent/ of the bundle
# go to deploy/compose/downloads/host-agent, which the server serves to the one-command host
# installation (ADR-0011 C-346); without them hosts download the package from GitHub.
#
# Exit codes: 0 installed (smoke.sh passed); 1 a step failed (the message names it; fix the cause
# and run the same command again), also when a file of the bundle does not match its SHA256SUMS on
# a new or an installed host (nothing was changed); 2 usage error or missing prerequisite (nothing
# was changed).
set -eu
umask 077
# Git Bash on Windows: keep MSYS from rewriting container paths in arguments.
MSYS_NO_PATHCONV=1
export MSYS_NO_PATHCONV

prog=argos-install.sh
caller_dir=$(pwd)
here=$(cd "$(dirname "$0")" && pwd)

SERVER_UID=10001
WARN_SECONDS=2592000 # 30 days

die() {
  code=$1
  shift
  printf '%s: %s\n' "$prog" "$*" >&2
  exit "$code"
}
warn() { printf '%s: WARNING: %s\n' "$prog" "$*" >&2; }
usage() { sed -n '/^# Usage:/,/^# Exit codes:/p' "$0" | sed -e '$d' -e 's/^# \{0,1\}//'; }
step_no=0
step() {
  step_no=$((step_no + 1))
  printf '\n[%s/7] %s\n' "$step_no" "$*"
}
note() { printf '  %s\n' "$*"; }
lower() { printf '%s' "$1" | tr '[:upper:]' '[:lower:]'; }
abs_path() {
  case $1 in
    /*) printf '%s' "$1" ;;
    *) printf '%s/%s' "$caller_dir" "$1" ;;
  esac
}

# The installed directory: deploy/compose of the bundle, or this script's own directory.
if [ -f "$here/argos-env-init.sh" ] && [ -f "$here/argos-compose.sh" ]; then
  compose_dir=$here
elif [ -f "$here/deploy/compose/argos-env-init.sh" ] && [ -f "$here/deploy/compose/argos-compose.sh" ]; then
  compose_dir=$here/deploy/compose
else
  die 2 "cannot find argos-env-init.sh and argos-compose.sh next to this script or in deploy/compose below it"
fi

# ---------------------------------------------------------------------------------------------
# Options

domain=
cert=
key=
chain=
self_signed=false
tz=
image_tar=
grpc_bind=
ram_mb=
timeout=600
force=false

need_value() { [ "$2" -ge 2 ] || die 2 "$1 needs a value (see --help)"; }
while [ $# -gt 0 ]; do
  case $1 in
    --domain) need_value "$1" $#; domain=$2; shift 2 ;;
    --domain=*) domain=${1#*=}; shift ;;
    --cert) need_value "$1" $#; cert=$(abs_path "$2"); shift 2 ;;
    --cert=*) cert=$(abs_path "${1#*=}"); shift ;;
    --key) need_value "$1" $#; key=$(abs_path "$2"); shift 2 ;;
    --key=*) key=$(abs_path "${1#*=}"); shift ;;
    --chain) need_value "$1" $#; chain=$(abs_path "$2"); shift 2 ;;
    --chain=*) chain=$(abs_path "${1#*=}"); shift ;;
    --self-signed-tls) self_signed=true; shift ;;
    --tz) need_value "$1" $#; tz=$2; [ -n "$tz" ] || die 2 "--tz needs a time zone"; shift 2 ;;
    --tz=*) tz=${1#*=}; [ -n "$tz" ] || die 2 "--tz needs a time zone"; shift ;;
    --image-tar) need_value "$1" $#; image_tar=$(abs_path "$2"); shift 2 ;;
    --image-tar=*) image_tar=$(abs_path "${1#*=}"); shift ;;
    --grpc-bind) need_value "$1" $#; grpc_bind=$2; shift 2 ;;
    --grpc-bind=*) grpc_bind=${1#*=}; shift ;;
    --ram-mb) need_value "$1" $#; ram_mb=$2; shift 2 ;;
    --ram-mb=*) ram_mb=${1#*=}; shift ;;
    --timeout) need_value "$1" $#; timeout=$2; shift 2 ;;
    --timeout=*) timeout=${1#*=}; shift ;;
    --force) force=true; shift ;;
    -h | --help) usage; exit 0 ;;
    *) die 2 "unknown option: $1 (see --help)" ;;
  esac
done

is_ipv4() {
  case $1 in
    '' | *[!0-9.]* | .* | *. | *..*) return 1 ;;
  esac
  old_ifs=$IFS
  IFS=.
  # shellcheck disable=SC2086 # split on dots on purpose
  set -- $1
  IFS=$old_ifs
  [ $# -eq 4 ] || return 1
  for part in "$@"; do
    [ "${#part}" -le 3 ] && [ "$part" -le 255 ] || return 1
  done
}

if [ -n "$domain" ]; then
  domain=$(lower "$domain")
  if ! is_ipv4 "$domain"; then
    [ "${#domain}" -le 253 ] && printf '%s\n' "$domain" \
      | grep -Eq '^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*$' \
      || die 2 "--domain must be a host name such as argos.example.com (no scheme, port, path or wildcard) or an IPv4 address"
  fi
fi
if [ -n "$cert$key$chain" ]; then
  ! $self_signed || die 2 "--self-signed-tls does not go with --cert, --key or --chain"
  [ -n "$cert" ] && [ -n "$key" ] || die 2 "--cert and --key go together (--chain is optional)"
fi
case $timeout in '' | *[!0-9]* | 0) die 2 "--timeout must be a number of seconds" ;; esac
case $ram_mb in '' | *[!0-9]*) [ -z "$ram_mb" ] || die 2 "--ram-mb must be a number of MiB" ;; esac
if [ -n "$grpc_bind" ]; then
  is_ipv4 "$grpc_bind" || die 2 "--grpc-bind must be an IPv4 address such as 0.0.0.0"
fi
if [ -n "$tz" ]; then
  case $tz in
    /* | *..* | *[!A-Za-z0-9_+/-]*) die 2 "--tz must be a time zone name such as Asia/Seoul or UTC" ;;
  esac
  if [ -d /usr/share/zoneinfo ] && [ ! -f "/usr/share/zoneinfo/$tz" ]; then
    die 2 "--tz: unknown time zone '$tz' (not in /usr/share/zoneinfo); use a name such as Asia/Seoul or UTC"
  fi
fi
if [ -z "$image_tar" ] && [ -f "$here/argos-server-image.tar.gz" ]; then
  image_tar=$here/argos-server-image.tar.gz
fi

cd "$compose_dir"

# env_file_value <NAME>: the last value of NAME in .env, without quotes (as docker compose reads it).
env_file_value() {
  [ -r .env ] || return 0
  grep -E "^[[:space:]]*(export[[:space:]]+)?$1=" .env | tail -n 1 | sed -e 's/^[^=]*=//' \
    -e 's/[[:space:]]*$//' -e 's/^[[:space:]]*//' -e 's/^"\(.*\)"$/\1/' -e "s/^'\\(.*\\)'\$/\\1/" || true
}

installed=false
if [ -f .env ]; then
  installed=true
fi
if [ -z "$domain" ]; then
  $installed || die 2 "--domain is required for a new installation (see --help)"
  url=$(env_file_value ARGOS_WEB_PUBLIC_URL)
  case $url in
    https://*) ;;
    *) die 2 "--domain is required: .env has the public URL '${url:-<empty>}', not an https:// address of this installer" ;;
  esac
  domain=${url#https://}
  domain=${domain%%/*}
  domain=$(lower "${domain%%:*}")
fi

if [ -n "$cert" ]; then
  tls_mode=cert
elif $self_signed; then
  tls_mode=self
elif [ -s tls/server.crt ] && [ -s tls/server.key ]; then
  tls_mode=keep
else
  die 2 "no TLS certificate: give --cert and --key (the certificate of $domain and its key), or --self-signed-tls for an evaluation"
fi

# ---------------------------------------------------------------------------------------------
# 1. Prerequisites (exit 2 with the list of what is missing; nothing changed)

step "Prerequisites"
missing=
add_missing() {
  missing="$missing
  - $*"
}
is_linux=false
if [ "$(uname -s)" = Linux ]; then
  is_linux=true
  [ "$(id -u)" = 0 ] || add_missing "root: run sudo ./$prog (the secret files and the gRPC key are given to uid $SERVER_UID)"
fi
docker_os=
if ! command -v docker >/dev/null 2>&1; then
  add_missing "docker: Docker Engine 24 or later with the Compose plugin (https://docs.docker.com/engine/install/)"
else
  server_version=$(docker version --format '{{.Server.Version}}' 2>/dev/null | tr -d '\r' || true)
  if [ -z "$server_version" ]; then
    add_missing "a running Docker daemon ('docker version' failed): sudo systemctl enable --now docker"
  else
    major=${server_version%%.*}
    case $major in '' | *[!0-9]*) major=0 ;; esac
    [ "$major" -ge 24 ] || add_missing "Docker Engine 24 or later (found $server_version)"
    docker_os=$(docker info --format '{{.OperatingSystem}}' 2>/dev/null | tr -d '\r' || true)
    case $(docker info --format '{{json .SecurityOptions}}' 2>/dev/null || true) in
      *selinux*) warn "Docker runs with SELinux labels (selinux-enabled): this version does not relabel its bind mounts (ADR-0010 C-196 (2)); if a service cannot read its files, see docs/install/compose.md section 11" ;;
    esac
  fi
  compose_version=$(docker compose version --short 2>/dev/null | tr -d '\r' || true)
  compose_version=${compose_version#v}
  c_major=${compose_version%%.*}
  c_rest=${compose_version#*.}
  c_minor=${c_rest%%.*}
  case $c_major in '' | *[!0-9]*) c_major=0 ;; esac
  case $c_minor in '' | *[!0-9]*) c_minor=0 ;; esac
  if [ "$c_major" -lt 2 ] || { [ "$c_major" -eq 2 ] && [ "$c_minor" -lt 24 ]; }; then
    add_missing "the Docker Compose plugin v2.24 or later ('docker compose version'${compose_version:+, found $compose_version}): install docker-compose-plugin"
  fi
fi
command -v openssl >/dev/null 2>&1 || add_missing "openssl (it checks the certificate and the key): install the openssl package"
command -v curl >/dev/null 2>&1 || add_missing "curl (smoke.sh uses it): install the curl package"
for f in "$cert" "$key" "$chain" "$image_tar"; do
  [ -z "$f" ] || [ -r "$f" ] || add_missing "a readable file $f"
done
bundle_sums=
if [ -f "$here/SHA256SUMS" ] && [ "$compose_dir" != "$here" ]; then
  bundle_sums=$here/SHA256SUMS
  command -v sha256sum >/dev/null 2>&1 || add_missing "sha256sum (it checks the files of the bundle)"
fi
if [ -n "$missing" ]; then
  printf '%s: cannot install, missing:%s\n' "$prog" "$missing" >&2
  exit 2
fi

work=$(mktemp -d 2>/dev/null || mktemp -d -t argos-install)
trap 'rm -rf "$work"' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

if [ -n "$bundle_sums" ]; then
  (cd "$here" && sha256sum -c SHA256SUMS) >"$work/sums" 2>&1 || true
  bad=$(grep -v ': OK$' "$work/sums" | head -n 10 || true)
  if [ -n "$bad" ]; then
    # ADR-0011 C-339 (6): a changed or missing file of the bundle stops a new installation and a
    # run on an installed host (an upgrade) alike, before anything is changed.
    printf '%s\n' "$bad" >&2
    if $installed; then
      die 1 "the bundle does not match its SHA256SUMS: restore these files from a fresh copy of the bundle (local settings belong in .env or compose.override.yaml, which SHA256SUMS does not cover) and run again (nothing was changed)"
    fi
    die 1 "the bundle does not match its SHA256SUMS: copy it again (nothing was changed)"
  else
    note "bundle files match SHA256SUMS"
  fi
fi
linux_engine=false
if $is_linux; then
  case $docker_os in
    *"Docker Desktop"* | '') ;;
    *) linux_engine=true ;;
  esac
fi
note "Docker $server_version, Compose $compose_version, openssl, curl; installing in $compose_dir"

# ---------------------------------------------------------------------------------------------
# 2. TLS certificate: checked before anything is written (exit 2 on a problem)

step "TLS certificate for $domain"

# pem_certs <file>: the CERTIFICATE blocks of a PEM file, without other text and CR.
pem_certs() { tr -d '\r' <"$1" | awk '/-----BEGIN CERTIFICATE-----/ { p = 1 } p { print } /-----END CERTIFICATE-----/ { p = 0 }'; }
cert_count() { grep -c -- '-----BEGIN CERTIFICATE-----' "$1" 2>/dev/null || true; }
# nth_cert <file> <n>: the n-th certificate block (1-based).
nth_cert() {
  awk -v n="$2" '/-----BEGIN CERTIFICATE-----/ { i++ } i == n { print } /-----END CERTIFICATE-----/ && i == n { exit }' "$1"
}
subject_of() { openssl x509 -noout -subject -nameopt RFC2253 -in "$1" 2>/dev/null | sed 's/^subject= *//'; }
issuer_of() { openssl x509 -noout -issuer -nameopt RFC2253 -in "$1" 2>/dev/null | sed 's/^issuer= *//'; }
enddate_of() { openssl x509 -noout -enddate -in "$1" 2>/dev/null | sed 's/^notAfter=//'; }
sha256_last() { openssl dgst -sha256 2>/dev/null | awk '{ print $NF }'; }
pub_of_cert() { openssl x509 -noout -pubkey -in "$1" 2>/dev/null | openssl pkey -pubin -outform DER 2>/dev/null | sha256_last; }
pub_of_key() { openssl pkey -in "$1" -pubout -outform DER 2>/dev/null </dev/null | sha256_last; }
is_ca() { openssl x509 -noout -text -in "$1" 2>/dev/null | grep -A1 'X509v3 Basic Constraints' | grep -q 'CA:TRUE'; }

# san_entries <certificate>: one subject alternative name per line (DNS:..., IP Address:...).
san_entries() {
  line=$(openssl x509 -noout -ext subjectAltName -in "$1" 2>/dev/null \
    | awk '/Subject Alternative Name/ { getline; print; exit }' || true)
  if [ -z "$line" ]; then
    line=$(openssl x509 -noout -text -in "$1" 2>/dev/null \
      | awk '/Subject Alternative Name/ { getline; print; exit }' || true)
  fi
  printf '%s\n' "$line" | tr ',' '\n' | sed -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//' | grep -v '^$' || true
}

# san_covers <name> <file of san_entries>: an exact DNS or IP match, or a wildcard *.<suffix> that
# stands for exactly one label (RFC 6125: *.example.com covers a.example.com, not a.b.example.com).
san_covers() {
  while IFS= read -r entry; do
    case $entry in
      DNS:*)
        dns_name=$(lower "${entry#DNS:}")
        [ "$dns_name" != "$1" ] || return 0
        case $dns_name in
          '*.'?*)
            suffix=${dns_name#\*}
            case $1 in
              ?*"$suffix")
                label=${1%"$suffix"}
                case $label in *.*) ;; *) return 0 ;; esac
                ;;
            esac
            ;;
        esac
        ;;
      'IP Address:'*) [ "${entry#IP Address:}" != "$1" ] || return 0 ;;
    esac
  done <"$2"
  return 1
}

# check_certificate <full chain file>: the leaf is a server certificate for $domain, valid, not a
# CA; warns on a missing chain, an order problem and an expiry within 30 days. Prints a summary.
check_certificate() {
  chainfile=$1
  count=$(cert_count "$chainfile")
  [ "${count:-0}" -ge 1 ] || die 2 "no PEM certificate (-----BEGIN CERTIFICATE-----) found"
  nth_cert "$chainfile" 1 >"$work/leaf.pem"
  openssl x509 -noout -in "$work/leaf.pem" 2>/dev/null || die 2 "openssl cannot read the first certificate"
  self_issued=false
  if [ "$(subject_of "$work/leaf.pem")" = "$(issuer_of "$work/leaf.pem")" ]; then
    self_issued=true
  fi
  # A CA certificate first means a wrong order; a single self-signed certificate (openssl req -x509
  # marks it CA:TRUE by default) is the evaluation case.
  if is_ca "$work/leaf.pem" && ! { $self_issued && [ "$count" -eq 1 ]; }; then
    die 2 "the first certificate is a CA certificate ($(subject_of "$work/leaf.pem")): put the server certificate first, then the intermediate CA certificates"
  fi
  san_entries "$work/leaf.pem" >"$work/san"
  [ -s "$work/san" ] || die 2 "the certificate has no subject alternative names; browsers and agents check the name there"
  if ! san_covers "$domain" "$work/san"; then
    die 2 "the certificate does not name $domain (its names: $(tr '\n' ' ' <"$work/san" | sed 's/ *$//')); use a certificate for $domain or give the --domain it names"
  fi
  end=$(enddate_of "$work/leaf.pem")
  openssl x509 -noout -checkend 0 -in "$work/leaf.pem" >/dev/null 2>&1 || die 2 "the certificate expired on $end"
  if ! openssl x509 -noout -checkend "$WARN_SECONDS" -in "$work/leaf.pem" >/dev/null 2>&1; then
    warn "the certificate expires on $end, in less than 30 days: renew it soon (docs/install/compose.md section 4)"
  fi
  if [ "$count" -eq 1 ]; then
    if $self_issued; then
      warn "the certificate is self-signed: browsers warn, and every agent needs a copy of it as server.tls.ca-file"
    else
      warn "the file holds the server certificate only, without the intermediate CA certificates. Browsers often fetch them themselves; Java agents do not and refuse the connection. Add them with --chain <file> (or give the full chain file as --cert)"
    fi
  else
    i=1
    while [ "$i" -lt "$count" ]; do
      nth_cert "$chainfile" "$i" >"$work/a.pem"
      nth_cert "$chainfile" $((i + 1)) >"$work/b.pem"
      if [ "$(issuer_of "$work/a.pem")" != "$(subject_of "$work/b.pem")" ]; then
        warn "certificate $((i + 1)) of the chain did not issue certificate $i: the chain is incomplete or not in order (server certificate first, then each issuer)"
        break
      fi
      i=$((i + 1))
    done
  fi
  note "certificate: $(subject_of "$work/leaf.pem"), valid until $end, $count certificate(s) in the chain"
  note "names: $(tr '\n' ' ' <"$work/san" | sed 's/ *$//')"
}

# target_conflict <new file> <target> <cert|key>: whether an existing target differs (a key is the
# same when it has the same public key and is PKCS#8 already).
conflicts=
target_conflict() {
  [ -e "$2" ] || return 0
  if [ "$3" = key ]; then
    if [ "$(pub_of_key "$2")" = "$new_pub" ]; then
      return 0
    fi
  elif cmp -s "$1" "$2"; then
    return 0
  fi
  conflicts="$conflicts $2"
}

case $tls_mode in
  cert)
    {
      pem_certs "$cert"
      [ -z "$chain" ] || pem_certs "$chain"
    } >"$work/fullchain.pem"
    check_certificate "$work/fullchain.pem"
    if grep -q 'ENCRYPTED' "$key"; then
      die 2 "$key is encrypted: decrypt it first (openssl pkey -in $key -out <new file>; it asks for the passphrase) and give the new file"
    fi
    grep -q -- '-----BEGIN .*PRIVATE KEY-----' "$key" || die 2 "$key holds no PEM private key"
    if ! openssl pkcs8 -topk8 -nocrypt -in "$key" -out "$work/server.key" </dev/null >"$work/openssl.err" 2>&1; then
      die 2 "openssl cannot read the private key $key ($(tail -n 1 "$work/openssl.err"))"
    fi
    [ "$(head -n 1 "$work/server.key")" = "-----BEGIN PRIVATE KEY-----" ] \
      || die 2 "openssl did not write a PKCS#8 key from $key"
    new_pub=$(pub_of_key "$work/server.key")
    cert_pub=$(pub_of_cert "$work/leaf.pem")
    [ -n "$new_pub" ] && [ -n "$cert_pub" ] || die 2 "openssl cannot compare the key with the certificate"
    [ "$new_pub" = "$cert_pub" ] || die 2 "the key $key does not belong to the certificate (their public keys differ)"
    note "key: matches the certificate; stored as unencrypted PKCS#8"
    target_conflict "$work/fullchain.pem" tls/server.crt cert
    target_conflict "$work/fullchain.pem" tls/proxy.crt cert
    target_conflict "$work/server.key" tls/server.key key
    target_conflict "$work/server.key" tls/proxy.key key
    if [ -n "$conflicts" ] && ! $force; then
      die 2 "these files exist and differ from the given certificate or key:$conflicts. Nothing was changed. Give --force to replace them (the old files are kept as <file>.bak-<time>)"
    fi
    ;;
  self)
    if [ -e tls/server.crt ] || [ -e tls/server.key ]; then
      note "tls/server.crt and tls/server.key exist: kept (remove both for a new self-signed certificate)"
      check_certificate tls/server.crt
    else
      note "evaluation only: argos-env-init.sh writes a self-signed certificate for $domain in step 4"
    fi
    ;;
  keep)
    note "tls/server.crt and tls/server.key exist: kept (give --cert and --key to replace them)"
    check_certificate tls/server.crt
    ;;
esac

# ---------------------------------------------------------------------------------------------
# 3. Server image

step "Server image"
loaded_image=
if [ -n "$image_tar" ]; then
  note "loading $image_tar (docker load; this takes a minute)"
  rc=0
  docker load -i "$image_tar" >"$work/load.out" 2>&1 || rc=$?
  if [ "$rc" -ne 0 ]; then
    sed 's/^/  /' "$work/load.out" >&2
    die 1 "docker load failed for $image_tar (exit code $rc)"
  fi
  loaded_image=$(sed -n 's/^Loaded image: *//p' "$work/load.out" | tr -d '\r' | tail -n 1)
  [ -n "$loaded_image" ] || die 1 "$image_tar holds no named image (docker save <name>:<tag> writes one)"
  note "loaded $loaded_image"
  if $installed; then
    current=$(env_file_value ARGOS_SERVER_IMAGE)
    if [ -n "$current" ] && [ "$current" != "$loaded_image" ]; then
      warn "this installation runs $current; the loaded image $loaded_image is not used by this command. Upgrade with backup and rollback: sudo $compose_dir/argos-compose.sh upgrade --image $loaded_image"
    fi
  fi
else
  note "no image archive: the image of .env (or the default of compose.yaml) must be in the local image store"
fi

# The collector packages of the host agent in the bundle (host-agent/, checked with SHA256SUMS
# above; ADR-0011 C-346): into downloads/host-agent, which compose.yaml mounts read-only for the
# server, which serves them to the one-command host installation. Packages of another collector
# version are removed (the server serves only those pinned by its install.sh). Without them the
# server answers 404 and hosts download the package from GitHub.
if [ "$compose_dir" != "$here" ] && [ -d "$here/host-agent" ]; then
  mkdir -p downloads/host-agent
  chmod 0755 downloads downloads/host-agent
  ha_names=
  for f in "$here"/host-agent/otelcol-contrib_*; do
    [ -f "$f" ] || continue
    name=${f##*/}
    case $name in
      otelcol-contrib_*_linux_amd64.rpm | otelcol-contrib_*_linux_arm64.rpm | \
        otelcol-contrib_*_linux_amd64.tar.gz | otelcol-contrib_*_linux_arm64.tar.gz) ;;
      *) continue ;;
    esac
    if ! cmp -s "$f" "downloads/host-agent/$name"; then
      cp "$f" "downloads/host-agent/.$name.tmp.$$"
      chmod 0644 "downloads/host-agent/.$name.tmp.$$"
      mv -f "downloads/host-agent/.$name.tmp.$$" "downloads/host-agent/$name"
    fi
    ha_names="$ha_names $name"
  done
  for f in downloads/host-agent/otelcol-contrib_*; do
    [ -f "$f" ] || continue
    case "$ha_names " in
      *" ${f##*/} "*) ;;
      *) rm -f "$f" ;;
    esac
  done
  if $is_linux; then
    chown -R 0:0 downloads
  fi
  note "collector packages of the host agent:$ha_names (downloads/host-agent, served at /downloads/host-agent/)"
fi

# ---------------------------------------------------------------------------------------------
# 4. Configuration and secrets (argos-env-init.sh: keeps an existing .env and existing secrets)

step "Configuration and secrets (argos-env-init.sh)"
set -- --public-url "https://$domain" --http-bind 127.0.0.1
[ -z "$grpc_bind" ] || set -- "$@" --grpc-bind "$grpc_bind"
[ -z "$ram_mb" ] || set -- "$@" --ram-mb "$ram_mb"
if [ -n "$loaded_image" ] && ! $installed; then
  set -- "$@" --server-image "$loaded_image"
fi
self_signed_now=false
if [ "$tls_mode" = self ] && [ ! -e tls/server.crt ] && [ ! -e tls/server.key ]; then
  set -- "$@" --self-signed-tls "$domain"
  self_signed_now=true
fi
prev_proxy=$(env_file_value ARGOS_PROXY)
rc=0
sh ./argos-env-init.sh "$@" >"$work/env-init.log" 2>&1 || rc=$?
if [ "$rc" -ne 0 ]; then
  sed 's/^/  /' "$work/env-init.log" >&2
  case $rc in
    2) die 2 "argos-env-init.sh found a missing prerequisite or a wrong option (above); nothing was changed" ;;
    *) die 1 "argos-env-init.sh failed (exit code $rc, above)" ;;
  esac
fi
# Its memory plan and its warnings; its own "next steps" are this script's job.
awk '/^Memory plan/ { m = 1 } m && /^$/ { m = 0 } m { print "  " $0; next }
     /WARNING/ { w = 1; print "  " $0; next } w && /^  / { print "  " $0; next } { w = 0 }' "$work/env-init.log"
if $installed; then
  note ".env and secrets/ kept (no new secret)"
else
  note ".env (0600) and secrets/ (0700, files 0600) written"
fi

# set_env_value <NAME> <VALUE>: the line NAME= of .env rewritten in place (owner and mode stay);
# appended when it is missing.
set_env_value() {
  tmp_env=".env.argos-install.$$"
  if grep -Eq "^[[:space:]]*(export[[:space:]]+)?$1=" .env; then
    awk -v n="$1" -v v="$2" '{ if ($0 ~ ("^[[:space:]]*(export[[:space:]]+)?" n "=")) print n "=" v; else print }' .env >"$tmp_env"
  else
    cat .env >"$tmp_env"
    if [ -s "$tmp_env" ] && [ -n "$(tail -c 1 "$tmp_env")" ]; then
      printf '\n' >>"$tmp_env"
    fi
    printf '%s=%s\n' "$1" "$2" >>"$tmp_env"
  fi
  cat "$tmp_env" >.env
  rm -f "$tmp_env"
}

old_url=$(env_file_value ARGOS_WEB_PUBLIC_URL)
if [ -n "$old_url" ] && [ "$old_url" != "https://$domain" ]; then
  warn "the public URL changes from $old_url to https://$domain"
fi
set_env_value ARGOS_WEB_PUBLIC_URL "https://$domain"
set_env_value ARGOS_HTTP_BIND 127.0.0.1
set_env_value ARGOS_PROXY true
[ -z "$grpc_bind" ] || set_env_value ARGOS_GRPC_BIND "$grpc_bind"
[ -z "$tz" ] || set_env_value ARGOS_TZ_DISPLAY "$tz"
note "ARGOS_WEB_PUBLIC_URL=https://$domain, ARGOS_PROXY=true, ARGOS_HTTP_BIND=127.0.0.1 (8080 for this host only), ARGOS_TZ_DISPLAY=$(env_file_value ARGOS_TZ_DISPLAY)"

# ---------------------------------------------------------------------------------------------
# 5. TLS files: tls/server.* for gRPC (the key PKCS#8, 0600, uid 10001) and tls/proxy.* for nginx
# (the same certificate and key; nginx reads the key as root)

step "TLS files"
stamp=$(date -u '+%Y%m%dT%H%M%SZ')
mkdir -p tls
chmod 0700 tls

# install_file <source> <target> <mode> [<uid:gid>]: replaced through a temporary file in tls/; a
# different existing file is kept as <target>.bak-<time> first.
install_file() {
  if [ -e "$2" ] && cmp -s "$1" "$2"; then
    chmod "$3" "$2"
    [ -z "${4:-}" ] || chown "$4" "$2"
    return 0
  fi
  tmp_file="$2.tmp.$$"
  cp "$1" "$tmp_file"
  chmod "$3" "$tmp_file"
  [ -z "${4:-}" ] || chown "$4" "$tmp_file"
  if [ -e "$2" ]; then
    cp -p "$2" "$2.bak-$stamp"
    note "kept the previous $2 as $2.bak-$stamp"
  fi
  mv -f "$tmp_file" "$2"
}

key_owner=
if $linux_engine; then
  key_owner="$SERVER_UID:$SERVER_UID"
fi
case $tls_mode in
  cert)
    install_file "$work/fullchain.pem" tls/server.crt 0644
    install_file "$work/server.key" tls/server.key 0600 "$key_owner"
    install_file "$work/fullchain.pem" tls/proxy.crt 0644
    install_file "$work/server.key" tls/proxy.key 0600
    ;;
  self | keep)
    if $self_signed_now; then
      check_certificate tls/server.crt
    fi
    [ -s tls/proxy.crt ] || install_file tls/server.crt tls/proxy.crt 0644
    if [ ! -s tls/proxy.key ]; then
      tmp_key="tls/proxy.key.tmp.$$"
      cp tls/server.key "$tmp_key"
      chmod 0600 "$tmp_key"
      if $is_linux; then
        chown 0:0 "$tmp_key"
      fi
      mv -f "$tmp_key" tls/proxy.key
    fi
    ;;
esac
note "tls/server.crt (0644), tls/server.key (0600$(if [ -n "$key_owner" ]; then printf ', uid %s' "$SERVER_UID"; fi)), tls/proxy.crt (0644), tls/proxy.key (0600)"

# ---------------------------------------------------------------------------------------------
# 6. Start (argos-compose.sh up: preflight, docker compose up --wait, every service running)

step "Start (argos-compose.sh up)"
if [ "$prev_proxy" != true ] && $installed; then
  # compose.proxy.yaml gives the network "front" a fixed subnet: it is created again, which needs
  # the containers down first (the volumes and all data stay).
  existing=$(sh ./argos-compose.sh compose ps -q 2>/dev/null | tr -d '\r' || true)
  if [ -n "$existing" ]; then
    note "the reverse proxy is new on this installation: stopping the containers first (data stays)"
    sh ./argos-compose.sh down || die 1 "./argos-compose.sh down failed"
  fi
fi
rc=0
sh ./argos-compose.sh up --timeout "$timeout" || rc=$?
[ "$rc" -eq 0 ] || die 1 "./argos-compose.sh up failed (exit code $rc, above); fix the cause and run $prog again"

# ---------------------------------------------------------------------------------------------
# 7. Smoke test

step "Smoke test (smoke.sh)"
rc=0
sh ./smoke.sh || rc=$?
[ "$rc" -eq 0 ] || die 1 "smoke.sh found a problem (exit code $rc, above); fix it and run $prog again"

# ---------------------------------------------------------------------------------------------
# Next steps (no secret: the commands that show them)

run=
if $is_linux; then
  run="sudo "
fi
printf '\nArgos is installed: https://%s\n' "$domain"
printf '\nKeep a copy of %s/secrets (above all secrets/master_key) and of tls/ outside this host.\n' "$compose_dir"
printf '\nNext steps:\n'
n=1
if sh ./argos-compose.sh compose exec -T server test -f /data/setup-token >/dev/null 2>&1; then
  printf '  %s. Open https://%s/setup and create the first administrator with the setup token (valid 30\n' "$n" "$domain"
  printf '     minutes after the server start; a restart issues a new one). Read it with:\n'
  printf '       %s%s/argos-compose.sh compose exec server cat /data/setup-token\n' "$run" "$compose_dir"
  n=$((n + 1))
fi
ca_opt=
wget_opt=
# A self-signed tls/server.crt (--self-signed-tls, or one placed so): agents and wget trust exactly it.
self_signed_cert=false
nth_cert tls/server.crt 1 >"$work/installed-leaf.pem"
if [ "$(cert_count tls/server.crt)" -eq 1 ] \
  && [ "$(subject_of "$work/installed-leaf.pem")" = "$(issuer_of "$work/installed-leaf.pem")" ]; then
  self_signed_cert=true
fi
if $self_signed_cert; then
  ca_opt=" --ca-file argos-ca.crt"
  wget_opt="--ca-certificate=argos-ca.crt "
  printf '  %s. Copy %s/tls/server.crt to each application host as argos-ca.crt (self-signed:\n' "$n" "$compose_dir"
  printf '     the agent and wget trust exactly this certificate).\n'
  n=$((n + 1))
fi
printf '  %s. Issue an agent token for each application (shown once):\n' "$n"
printf '       %s%s/argos-compose.sh token create --app <name> --env prod\n' "$run" "$compose_dir"
n=$((n + 1))
printf '  %s. On the application host, download and install the agent (install.sh asks for the token):\n' "$n"
printf '       wget %shttps://%s/downloads/argos-agent.tar.gz\n' "$wget_opt" "$domain"
printf "       echo '<tarball SHA-256>  argos-agent.tar.gz' | sha256sum -c -\n"
printf '       tar xzf argos-agent.tar.gz\n'
printf '       sudo ./argos-agent/install.sh --app <name> --env prod --user <user of the application> --server %s:9100%s\n' "$domain" "$ca_opt"
if [ -z "$ca_opt" ]; then
  printf '     If the JVM of the application does not trust the CA of your certificate, add --ca-file <CA certificate (PEM)>.\n'
fi
printf '     Admin > Applications > Install the agent shows these commands with the SHA-256 values\n'
printf '     filled in (and --jar-sha256 for install.sh); a file that does not match is refused.\n'
printf '     Then add the -javaagent option that install.sh prints and restart the application.\n'
printf '\nClients need 443/tcp (browsers) and 9100/tcp (agents) to this host. Guide: docs/install/compose.md.\n'

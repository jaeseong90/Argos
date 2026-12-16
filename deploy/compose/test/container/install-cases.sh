#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# req: N-11, SEC-74, SEC-75, C-346
# test-ids: T-BLD-042
#
# Cases of argos-install.sh without a stack (ADR-0010 C-272): option and prerequisite errors exit 2
# and change nothing; a certificate from a test PKI (wildcard leaf, intermediate CA, PKCS#1 and SEC1
# keys) is checked (names with RFC 6125 wildcards, key match, CA first, expiry warning, missing
# chain warning, encrypted key) and placed as tls/server.* (PKCS#8, 0600, uid 10001) and
# tls/proxy.*; argos-env-init.sh runs with the proxy settings, .env gets ARGOS_PROXY=true,
# ARGOS_HTTP_BIND=127.0.0.1, the https public URL and ARGOS_TZ_DISPLAY; argos-compose.sh up and
# smoke.sh run (docker and curl are the test doubles of container/fake-bin); a second run changes no
# secret and no TLS file; a different certificate needs --force (backups kept); the image archive
# is loaded; a changed bundle file stops a new installation; the output holds no secret. Run as root
# in the pinned PostgreSQL image (Debian dash with openssl) by ../install.test.sh; without openssl
# (Ubuntu) only the prerequisite case runs.
set -u
# shellcheck source=deploy/compose/test/container/lib.sh
. "$T/container/lib.sh"

mkdir -p /tmp/fake-bin
cp "$T/container/fake-bin/docker" "$T/container/fake-bin/curl" /tmp/fake-bin/
chmod 0755 /tmp/fake-bin/docker /tmp/fake-bin/curl
PATH=/tmp/fake-bin:$PATH
export PATH

LOG=/tmp/docker.log
FAKE_DOCKER_LOG=$LOG
FAKE_DOCKER_OS="Ubuntu 22.04.5 LTS" # a Linux Docker Engine: the key goes to uid 10001
FAKE_NEEDS_SETUP=true
FAKE_SETUP_TOKEN_FILE=1
export FAKE_DOCKER_LOG FAKE_DOCKER_OS FAKE_NEEDS_SETUP FAKE_SETUP_TOKEN_FILE

ROOT=/tmp/deploy
WORK=$ROOT/compose
# fresh_tree: the layout of deploy/ (compose next to clickhouse and postgres), without .env,
# secrets/ and tls/.
fresh_tree() {
  cd /
  rm -rf "$ROOT"
  mkdir -p "$ROOT"
  cp -R "$SRC" "$WORK"
  cp -R /deploy/clickhouse /deploy/postgres "$ROOT/"
  rm -rf "$WORK/.env" "$WORK/secrets" "$WORK/tls" "$WORK/compose.override.yaml" "$WORK/test"
  cd "$WORK" || exit 1
  : >"$LOG"
}
install() { sh "$WORK/argos-install.sh" "$@"; }

if ! command -v openssl >/dev/null 2>&1; then
  fresh_tree
  expect_exit 2 "T-BLD-042 prerequisites: without openssl the installer exits 2" \
    install --domain argos.example.test --self-signed-tls
  output_has "openssl (it checks the certificate and the key)" "T-BLD-042 prerequisites: the missing openssl is named"
  nothing_written() { [ ! -e .env ] && [ ! -e secrets ] && [ ! -e tls ]; }
  check "T-BLD-042 prerequisites: nothing is written" nothing_written
  finish
  exit $?
fi

# --- test PKI -------------------------------------------------------------------------------------
PKI=/tmp/pki
rm -rf "$PKI"
mkdir -p "$PKI"
(
  cd "$PKI" || exit 1
  q() { "$@" >/dev/null 2>&1 || { echo "FAIL  test PKI: $*"; exit 1; }; }
  q openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes -days 30 -subj "/CN=Argos Test Root CA" \
    -addext "basicConstraints=critical,CA:TRUE" -addext "keyUsage=critical,keyCertSign,cRLSign" -keyout root.key -out root.crt
  q openssl req -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes -subj "/CN=Argos Test Issuing CA" -keyout int.key -out int.csr
  printf 'basicConstraints=critical,CA:TRUE,pathlen:0\nkeyUsage=critical,keyCertSign,cRLSign\n' >int.ext
  q openssl x509 -req -in int.csr -CA root.crt -CAkey root.key -CAcreateserial -days 30 -extfile int.ext -out int.crt
  # Wildcard leaf with an RSA key in PKCS#1 ("BEGIN RSA PRIVATE KEY"), as nginx setups often have.
  q openssl genrsa -traditional -out wild.key 2048
  q openssl req -new -key wild.key -subj "/CN=*.example.test" -out wild.csr
  printf 'subjectAltName=DNS:*.example.test,DNS:example.test\nextendedKeyUsage=serverAuth\nbasicConstraints=CA:FALSE\n' >wild.ext
  q openssl x509 -req -in wild.csr -CA int.crt -CAkey int.key -CAcreateserial -days 365 -extfile wild.ext -out wild.crt
  cat wild.crt int.crt >wild-fullchain.pem
  cat int.crt wild.crt >ca-first.pem
  # A second leaf for argos.example.test with an EC key in SEC1 (EC PARAMETERS + EC PRIVATE KEY),
  # valid 10 days (under the 30-day warning).
  q openssl ecparam -name prime256v1 -genkey -out ec.key
  q openssl req -new -key ec.key -subj "/CN=argos.example.test" -out ec.csr
  printf 'subjectAltName=DNS:argos.example.test\nextendedKeyUsage=serverAuth\n' >ec.ext
  q openssl x509 -req -in ec.csr -CA int.crt -CAkey int.key -CAcreateserial -days 10 -extfile ec.ext -out ec.crt
  q openssl ecparam -name prime256v1 -genkey -noout -out other.key
  q openssl pkcs8 -topk8 -in wild.key -out encrypted.key -passout pass:test-passphrase-1
) || { finish; exit 1; }

PS_JSON=/tmp/ps.json
pub() { printf '{"URL":"%s","TargetPort":%s,"PublishedPort":%s,"Protocol":"tcp"}' "$1" "$2" "$3"; }
row() { printf '{"ID":"%s0000","Name":"argos-%s-1","Project":"argos","Service":"%s","State":"running","Publishers":[%s]}\n' "$1" "$1" "$1" "$2"; }
{
  row clickhouse "$(pub '' 8123 0)"
  row postgres "$(pub '' 5432 0)"
  row server "$(pub 127.0.0.1 8080 8080),$(pub 0.0.0.0 9100 9100)"
  row proxy "$(pub 0.0.0.0 443 443)"
} >"$PS_JSON"
FAKE_PS_JSON=$PS_JSON
FAKE_IMAGE_CLICKHOUSE=$(sed -n 's/^image=//p' /deploy/clickhouse/image.properties)
FAKE_IMAGE_POSTGRES=$(sed -n 's/^image=//p' /deploy/postgres/image.properties)
# shellcheck disable=SC2016 # the literal ${ARGOS_SERVER_IMAGE:-...} of compose.yaml
DEFAULT_IMAGE=$(sed -n 's/^ *image: *\${ARGOS_SERVER_IMAGE:-\([^}]*\)}.*$/\1/p' "$SRC/compose.yaml" | head -n 1)
FAKE_IMAGE_SERVER=$DEFAULT_IMAGE
export FAKE_PS_JSON FAKE_IMAGE_CLICKHOUSE FAKE_IMAGE_POSTGRES FAKE_IMAGE_SERVER

env_line() { grep -qx "$1" .env || { echo ".env lacks '$1':"; grep -v '^#' .env; return 1; }; }
nothing_written() { [ ! -e .env ] && [ ! -e secrets ] && [ ! -e tls ] || { ls -la; return 1; }; }
no_compose_up() { ! grep -qE '(^| )up( |$)' "$LOG" || { echo "docker compose up was called:"; cat "$LOG"; return 1; }; }
# no_secret_in_output <file>: no value of secrets/ (passwords, keys, tokens) and no private key in
# the saved output of a run.
no_secret_in_output() {
  for f in secrets/*; do
    [ -f "$f" ] || continue
    while IFS= read -r v; do
      v=${v#*=}
      [ "${#v}" -ge 12 ] || continue
      if grep -qF -- "$v" "$1"; then
        echo "the value of $f is in the output"
        return 1
      fi
    done <"$f"
  done
  ! grep -q 'PRIVATE KEY' "$1" || { echo "a private key is in the output"; return 1; }
}
digest_dir() { find "$1" -type f | LC_ALL=C sort | while IFS= read -r f; do printf '%s ' "$f"; sha256sum <"$f"; done; }

# --- usage errors: exit 2, nothing written --------------------------------------------------------
fresh_tree
usage_refused() { # usage_refused <description> <message> <arguments...>
  d=$1
  m=$2
  shift 2
  expect_exit 2 "T-BLD-042 usage: $d: exit 2" install "$@"
  output_has "$m" "T-BLD-042 usage: $d: the message names it"
  check "T-BLD-042 usage: $d: nothing written" nothing_written
}
usage_refused "a new installation without --domain" "--domain is required for a new installation" --cert "$PKI/wild-fullchain.pem" --key "$PKI/wild.key"
usage_refused "no certificate" "no TLS certificate: give --cert and --key" --domain argos.example.test
usage_refused "--cert without --key" "--cert and --key go together" --domain argos.example.test --cert "$PKI/wild-fullchain.pem"
usage_refused "--self-signed-tls with --cert" "--self-signed-tls does not go with --cert" --domain argos.example.test --self-signed-tls --cert "$PKI/wild.crt" --key "$PKI/wild.key"
usage_refused "a URL as --domain" "--domain must be a host name" --domain https://argos.example.test --self-signed-tls
usage_refused "a wildcard as --domain" "--domain must be a host name" --domain '*.example.test' --self-signed-tls
usage_refused "a time zone with a semicolon" "--tz must be a time zone name" --domain argos.example.test --self-signed-tls --tz 'Asia/Seoul;id'
if [ -d /usr/share/zoneinfo ]; then
  usage_refused "an unknown time zone" "unknown time zone" --domain argos.example.test --self-signed-tls --tz Mars/Base
fi
usage_refused "an unknown option" "unknown option: --frobnicate" --domain argos.example.test --frobnicate
usage_refused "a missing certificate file" "a readable file /tmp/none.pem" --domain argos.example.test --cert /tmp/none.pem --key "$PKI/wild.key"
expect_exit 0 "T-BLD-042 usage: --help exits 0" install --help
output_has "Usage: sudo ./argos-install.sh --domain NAME" "T-BLD-042 usage: --help shows the usage"

# --- certificate problems: exit 2 before anything is written --------------------------------------
tls_refused() { # tls_refused <description> <message> <arguments...>
  d=$1
  m=$2
  shift 2
  fresh_tree
  expect_exit 2 "T-BLD-042 TLS: $d: exit 2" install "$@"
  output_has "$m" "T-BLD-042 TLS: $d: the message names it"
  check "T-BLD-042 TLS: $d: nothing written, docker compose up not called" nothing_written
}
tls_refused "a name the certificate does not cover" "the certificate does not name other.test" \
  --domain other.test --cert "$PKI/wild-fullchain.pem" --key "$PKI/wild.key"
tls_refused "two labels under a wildcard (RFC 6125)" "the certificate does not name a.b.example.test" \
  --domain a.b.example.test --cert "$PKI/wild-fullchain.pem" --key "$PKI/wild.key"
tls_refused "a key of another certificate" "does not belong to the certificate" \
  --domain argos.example.test --cert "$PKI/wild-fullchain.pem" --key "$PKI/other.key"
tls_refused "a CA certificate first" "the first certificate is a CA certificate" \
  --domain argos.example.test --cert "$PKI/ca-first.pem" --key "$PKI/wild.key"
tls_refused "an encrypted key" "is encrypted: decrypt it first" \
  --domain argos.example.test --cert "$PKI/wild-fullchain.pem" --key "$PKI/encrypted.key"
tls_refused "a key file as certificate" "no PEM certificate" \
  --domain argos.example.test --cert "$PKI/wild.key" --key "$PKI/wild.key"

# --- a new installation with a wildcard certificate and its chain ---------------------------------
fresh_tree
expect_exit 0 "T-BLD-042 install: wildcard full chain and PKCS#1 key, --tz Asia/Seoul: exit 0" \
  install --domain Argos.Example.Test --cert "$PKI/wild-fullchain.pem" --key "$PKI/wild.key" --tz Asia/Seoul
cp "$LAST" /tmp/first-install.out
output_has "certificate: CN=*.example.test, valid until" "T-BLD-042 install: the certificate is summarised"
output_has "2 certificate(s) in the chain" "T-BLD-042 install: the chain is counted"
output_lacks "WARNING: the file holds the server certificate only" "T-BLD-042 install: no missing-chain warning with the chain"
output_has "smoke: passed" "T-BLD-042 install: smoke.sh ran and passed"
output_has "Argos is installed: https://argos.example.test" "T-BLD-042 install: the URL is printed (domain in lower case)"
output_has "https://argos.example.test/setup" "T-BLD-042 install: the setup URL is printed"
output_has "argos-compose.sh compose exec server cat /data/setup-token" "T-BLD-042 install: the command that shows the setup token is printed"
output_has "wget https://argos.example.test/downloads/argos-agent.tar.gz" "T-BLD-042 install: the agent download command is printed"
output_has "sudo ./argos-agent/install.sh --app <name> --env prod --user <user of the application> --server argos.example.test:9100" \
  "T-BLD-042 install: the agent install command is printed"
check "T-BLD-042 install: no secret and no private key in the output" no_secret_in_output /tmp/first-install.out
check "T-BLD-042 install: .env has ARGOS_PROXY=true" env_line ARGOS_PROXY=true
check "T-BLD-042 install: .env has ARGOS_HTTP_BIND=127.0.0.1" env_line ARGOS_HTTP_BIND=127.0.0.1
check "T-BLD-042 install: .env has the https public URL" env_line ARGOS_WEB_PUBLIC_URL=https://argos.example.test
check "T-BLD-042 install: .env has ARGOS_TZ_DISPLAY=Asia/Seoul" env_line ARGOS_TZ_DISPLAY=Asia/Seoul
one_proxy_line() { [ "$(grep -c '^ARGOS_PROXY=' .env)" -eq 1 ] || { grep '^ARGOS_PROXY' .env; return 1; }; }
check "T-BLD-042 install: ARGOS_PROXY is set once (rewritten, not appended)" one_proxy_line
env_mode() { [ "$(mode_of .env)" = "-rw-------" ]; }
check "T-BLD-042 install: .env stays 0600" env_mode
server_tls() {
  cmp -s tls/server.crt "$PKI/wild-fullchain.pem" || { echo "tls/server.crt is not the full chain"; return 1; }
  [ "$(head -n 1 tls/server.key)" = "-----BEGIN PRIVATE KEY-----" ] || { echo "tls/server.key is not PKCS#8"; return 1; } # gitleaks:allow (PEM header check, no key)
  [ "$(mode_of tls/server.key)" = "-rw-------" ] || { echo "tls/server.key is $(mode_of tls/server.key)"; return 1; }
  [ "$(owner_of tls/server.key)" = 10001 ] || { echo "tls/server.key belongs to $(owner_of tls/server.key)"; return 1; }
  [ "$(mode_of tls/server.crt)" = "-rw-r--r--" ] || { echo "tls/server.crt is $(mode_of tls/server.crt)"; return 1; }
  [ "$(mode_of tls)" = "drwx------" ] || { echo "tls/ is $(mode_of tls)"; return 1; }
  a=$(openssl pkey -in tls/server.key -pubout 2>/dev/null)
  b=$(openssl x509 -in tls/server.crt -noout -pubkey 2>/dev/null)
  [ "$a" = "$b" ] || { echo "tls/server.key does not match tls/server.crt"; return 1; }
}
check "T-BLD-042 install: tls/server.crt = the full chain (0644), tls/server.key PKCS#8 0600 uid 10001, tls/ 0700" server_tls
proxy_tls() {
  cmp -s tls/proxy.crt tls/server.crt || { echo "tls/proxy.crt differs"; return 1; }
  cmp -s tls/proxy.key tls/server.key || { echo "tls/proxy.key differs"; return 1; }
  [ "$(mode_of tls/proxy.key)" = "-rw-------" ] || { echo "tls/proxy.key is $(mode_of tls/proxy.key)"; return 1; }
  [ "$(owner_of tls/proxy.key)" = 0 ] || { echo "tls/proxy.key belongs to $(owner_of tls/proxy.key)"; return 1; }
}
check "T-BLD-042 install: tls/proxy.* = the same certificate and key, the key 0600 root (nginx)" proxy_tls
up_with_proxy() { grep -qE -- '-f compose.proxy.yaml.* up -d --wait' "$LOG" || { cat "$LOG"; return 1; }; }
check "T-BLD-042 install: argos-compose.sh up starts the stack with compose.proxy.yaml" up_with_proxy
no_down_new() { ! grep -qE '(^| )down( |$)' "$LOG"; }
check "T-BLD-042 install: a new installation stops nothing" no_down_new

# --- the same command again: nothing new, nothing lost --------------------------------------------
digest_dir secrets >/tmp/secrets.before
digest_dir tls >/tmp/tls.before
cp .env /tmp/env.before
: >"$LOG"
expect_exit 0 "T-BLD-042 re-run: the same command again exits 0" \
  install --domain argos.example.test --cert "$PKI/wild-fullchain.pem" --key "$PKI/wild.key" --tz Asia/Seoul
output_has ".env and secrets/ kept (no new secret)" "T-BLD-042 re-run: .env and secrets are kept"
secrets_same() { digest_dir secrets | cmp -s - /tmp/secrets.before; }
check "T-BLD-042 re-run: secrets/ unchanged (no new secret)" secrets_same
tls_same() { digest_dir tls | cmp -s - /tmp/tls.before || { digest_dir tls; return 1; }; }
check "T-BLD-042 re-run: tls/ unchanged, no backup files" tls_same
env_same() { cmp -s .env /tmp/env.before || { diff /tmp/env.before .env; return 1; }; }
check "T-BLD-042 re-run: .env unchanged" env_same
check "T-BLD-042 re-run: the stack is brought up again" up_with_proxy
no_volume_delete() { ! grep -qE 'down.*(-v|--volumes)|volume rm' "$LOG"; }
check "T-BLD-042 re-run: no volume is deleted" no_volume_delete
: >"$LOG"
expect_exit 0 "T-BLD-042 re-run: without any option on an installed host exits 0" install
check "T-BLD-042 re-run without options: secrets/ unchanged" secrets_same
check "T-BLD-042 re-run without options: tls/ unchanged" tls_same
check "T-BLD-042 re-run without options: .env unchanged" env_same

# --- another certificate: refused without --force, replaced with backups with it -------------------
expect_exit 2 "T-BLD-042 replace: another certificate and key without --force exits 2" \
  install --domain argos.example.test --cert "$PKI/ec.crt" --chain "$PKI/int.crt" --key "$PKI/ec.key"
output_has "exist and differ from the given certificate or key: tls/server.crt tls/proxy.crt tls/server.key tls/proxy.key" \
  "T-BLD-042 replace: the differing files are named"
check "T-BLD-042 replace: without --force tls/ is unchanged" tls_same
expect_exit 0 "T-BLD-042 replace: with --force (SEC1 EC key, --chain, 10 days left) exits 0" \
  install --domain argos.example.test --cert "$PKI/ec.crt" --chain "$PKI/int.crt" --key "$PKI/ec.key" --force
output_has "expires on" "T-BLD-042 replace: a certificate under 30 days gets the expiry warning"
replaced() {
  [ "$(head -n 1 tls/server.key)" = "-----BEGIN PRIVATE KEY-----" ] || { echo "not PKCS#8"; return 1; }
  [ "$(cat "$PKI/ec.crt" "$PKI/int.crt" | tr -d '\r')" = "$(cat tls/server.crt)" ] || { echo "tls/server.crt is not ec.crt + int.crt"; return 1; }
  ls tls/server.crt.bak-* tls/server.key.bak-* tls/proxy.crt.bak-* tls/proxy.key.bak-* >/dev/null 2>&1 || { ls -la tls; return 1; }
  for b in tls/*.key.bak-*; do
    [ "$(mode_of "$b")" = "-rw-------" ] || { echo "$b is $(mode_of "$b")"; return 1; }
  done
}
check "T-BLD-042 replace: the new chain and PKCS#8 key are placed, the old files kept 0600 as *.bak-<time>" replaced
check "T-BLD-042 replace: secrets/ unchanged" secrets_same

# --- certificate warnings that do not stop the installation ---------------------------------------
fresh_tree
expect_exit 0 "T-BLD-042 chain: a certificate without its intermediates installs (exit 0)" \
  install --domain argos.example.test --cert "$PKI/wild.crt" --key "$PKI/wild.key"
output_has "Java agents do not and refuse the connection. Add them with --chain" \
  "T-BLD-042 chain: the missing intermediate certificates are named for the Java agents"
fresh_tree
cat "$PKI/wild.crt" "$PKI/root.crt" "$PKI/int.crt" >/tmp/disordered.pem
expect_exit 0 "T-BLD-042 chain: a chain out of order installs (exit 0)" \
  install --domain argos.example.test --cert /tmp/disordered.pem --key "$PKI/wild.key"
output_has "the chain is incomplete or not in order" "T-BLD-042 chain: the order problem is named"

# --- an existing installation without the proxy: the containers go down before up (front subnet) ---
fresh_tree
sh ./argos-env-init.sh --public-url http://localhost:8080 >/dev/null 2>&1 || echo "FAIL  argos-env-init.sh did not prepare the directory"
mkdir -p tls
cp "$PKI/wild-fullchain.pem" tls/server.crt
openssl pkcs8 -topk8 -nocrypt -in "$PKI/wild.key" -out tls/server.key 2>/dev/null
chmod 0644 tls/server.crt
chmod 0600 tls/server.key
chown 10001:10001 tls/server.key
digest_dir secrets >/tmp/secrets.before
: >"$LOG"
expect_exit 0 "T-BLD-042 proxy on an existing installation: exit 0 with the kept tls/server.*" \
  install --domain argos.example.test
output_has "tls/server.crt and tls/server.key exist: kept" "T-BLD-042 proxy on an existing installation: the kept certificate is named"
down_before_up() {
  d=$(grep -nE '(^| )down$' "$LOG" | head -n 1 | cut -d: -f1)
  u=$(grep -nE '(^| )up -d --wait' "$LOG" | head -n 1 | cut -d: -f1)
  [ -n "$d" ] && [ -n "$u" ] && [ "$d" -lt "$u" ] || { cat "$LOG"; return 1; }
  ! grep -qE 'down.*(-v|--volumes)' "$LOG"
}
check "T-BLD-042 proxy on an existing installation: down (without volumes) before up" down_before_up
check "T-BLD-042 proxy on an existing installation: secrets/ unchanged" secrets_same
check "T-BLD-042 proxy on an existing installation: .env switched to the proxy" env_line ARGOS_PROXY=true
proxy_copied() { cmp -s tls/proxy.crt tls/server.crt && cmp -s tls/proxy.key tls/server.key && [ "$(mode_of tls/proxy.key)" = "-rw-------" ]; }
check "T-BLD-042 proxy on an existing installation: tls/proxy.* copied from tls/server.*" proxy_copied

# --- self-signed evaluation -----------------------------------------------------------------------
fresh_tree
expect_exit 0 "T-BLD-042 self-signed: --self-signed-tls installs (exit 0)" install --domain argos.example.test --self-signed-tls
output_has "the certificate is self-signed" "T-BLD-042 self-signed: the self-signed warning"
output_has "--ca-file argos-ca.crt" "T-BLD-042 self-signed: the agent command names the CA file"
output_has "wget --ca-certificate=argos-ca.crt https://argos.example.test/downloads/argos-agent.tar.gz" \
  "T-BLD-042 self-signed: wget trusts the copied certificate"
self_signed_files() {
  openssl x509 -noout -ext subjectAltName -in tls/server.crt 2>/dev/null | grep -q 'DNS:argos.example.test' || return 1
  cmp -s tls/proxy.crt tls/server.crt && cmp -s tls/proxy.key tls/server.key
}
check "T-BLD-042 self-signed: tls/server.crt names the domain, tls/proxy.* are copies" self_signed_files

# --- the server image archive ----------------------------------------------------------------------
fresh_tree
printf 'not really an image\n' >/tmp/argos-server-image.tar.gz
loaded() { grep -qx 'load -i /tmp/argos-server-image.tar.gz' "$LOG" || { cat "$LOG"; return 1; }; }
expect_exit 0 "T-BLD-042 image: --image-tar is loaded and named in .env" \
  env FAKE_IMAGE_SERVER=argos-server:9.9.9 sh "$WORK/argos-install.sh" --domain argos.example.test --self-signed-tls --image-tar /tmp/argos-server-image.tar.gz
check "T-BLD-042 image: docker load -i <archive>" loaded
check "T-BLD-042 image: ARGOS_SERVER_IMAGE is the loaded image" env_line ARGOS_SERVER_IMAGE=argos-server:9.9.9
: >"$LOG"
expect_exit 0 "T-BLD-042 image: another image on an installed host is not switched" \
  env FAKE_IMAGE_SERVER=argos-server:9.9.9 FAKE_LOAD_IMAGE=argos-server:9.9.10 sh "$WORK/argos-install.sh" --image-tar /tmp/argos-server-image.tar.gz
output_has "argos-compose.sh upgrade --image argos-server:9.9.10" "T-BLD-042 image: the upgrade command is named"
check "T-BLD-042 image: .env keeps the running image" env_line ARGOS_SERVER_IMAGE=argos-server:9.9.9
fresh_tree
expect_exit 1 "T-BLD-042 image: an archive without an image name exits 1" \
  env FAKE_LOAD_IMAGE=- sh "$WORK/argos-install.sh" --domain argos.example.test --self-signed-tls --image-tar /tmp/argos-server-image.tar.gz
output_has "holds no named image" "T-BLD-042 image: the unnamed archive is named"

# --- failures of later steps: exit 1 ---------------------------------------------------------------
fresh_tree
expect_exit 1 "T-BLD-042 failure: argos-compose.sh up fails, the installer exits 1" \
  env FAKE_UP_EXIT=1 sh "$WORK/argos-install.sh" --domain argos.example.test --self-signed-tls
output_has "./argos-compose.sh up failed" "T-BLD-042 failure: the failed step is named"
fresh_tree
expect_exit 1 "T-BLD-042 failure: smoke.sh fails (nothing answers on 443), the installer exits 1" \
  env FAKE_PROXY_HTTPS=down sh "$WORK/argos-install.sh" --domain argos.example.test --self-signed-tls
output_has "smoke.sh found a problem" "T-BLD-042 failure: the smoke failure is named"
output_lacks "Argos is installed" "T-BLD-042 failure: no success line"
fresh_tree
expect_exit 1 "T-BLD-042 failure: the proxy stays 'created' after both starts, the installer exits 1" \
  env FAKE_CREATED_SERVICES=proxy sh "$WORK/argos-install.sh" --domain argos.example.test --self-signed-tls
output_has "these services do not run: proxy (created none)" "T-BLD-042 failure: the proxy that does not start is named"

# --- the installation bundle: the installer at the top checks SHA256SUMS ---------------------------
BUNDLE=/tmp/bundle/argos-9.9.9
rm -rf /tmp/bundle
mkdir -p "$BUNDLE/deploy"
cp -R "$SRC" "$BUNDLE/deploy/compose"
cp -R /deploy/clickhouse /deploy/postgres "$BUNDLE/deploy/"
rm -rf "$BUNDLE/deploy/compose/.env" "$BUNDLE/deploy/compose/secrets" "$BUNDLE/deploy/compose/tls" "$BUNDLE/deploy/compose/test"
cp "$SRC/argos-install.sh" "$BUNDLE/argos-install.sh"
printf 'image\n' >"$BUNDLE/argos-server-image.tar.gz"
# The collector packages of the host agent (ADR-0011 C-346): argos-install.sh puts them into
# deploy/compose/downloads/host-agent; a file that is not a package stays in the bundle.
mkdir -p "$BUNDLE/host-agent"
for p in otelcol-contrib_0.166.0_linux_amd64.rpm otelcol-contrib_0.166.0_linux_arm64.rpm \
  otelcol-contrib_0.166.0_linux_amd64.tar.gz otelcol-contrib_0.166.0_linux_arm64.tar.gz; do
  printf 'package %s\n' "$p" >"$BUNDLE/host-agent/$p"
done
printf 'not a package\n' >"$BUNDLE/host-agent/notes.txt"
(cd "$BUNDLE" && find . -type f ! -name SHA256SUMS | sed 's|^\./||' | LC_ALL=C sort | while IFS= read -r f; do sha256sum "$f"; done >SHA256SUMS)
printf 'changed\n' >>"$BUNDLE/deploy/compose/compose.yaml"
: >"$LOG"
expect_exit 1 "T-BLD-043 bundle: a file that differs from SHA256SUMS stops a new installation (exit 1)" \
  env FAKE_IMAGE_SERVER=argos-server:9.9.9 sh "$BUNDLE/argos-install.sh" --domain argos.example.test --self-signed-tls
output_has "deploy/compose/compose.yaml: FAILED" "T-BLD-043 bundle: the changed file is named"
bundle_untouched() {
  [ ! -e "$BUNDLE/deploy/compose/.env" ] && ! grep -qE '^load |(^| )up( |$)' "$LOG" || { cat "$LOG"; return 1; }
}
check "T-BLD-043 bundle: nothing written, no image loaded, nothing started" bundle_untouched
(cd "$BUNDLE" && sed -i '$d' deploy/compose/compose.yaml)
expect_exit 0 "T-BLD-043 bundle: the intact bundle installs from the top-level installer into deploy/compose" \
  env FAKE_IMAGE_SERVER=argos-server:9.9.9 sh "$BUNDLE/argos-install.sh" --domain argos.example.test --self-signed-tls
output_has "bundle files match SHA256SUMS" "T-BLD-043 bundle: the checksums are checked"
output_has "collector packages of the host agent: otelcol-contrib_0.166.0_linux_amd64.rpm" "T-SV-946 bundle: the placement is reported"
bundle_loaded() { grep -qx "load -i $BUNDLE/argos-server-image.tar.gz" "$LOG" || { cat "$LOG"; return 1; }; }
check "T-BLD-043 bundle: the bundled image archive is loaded without --image-tar" bundle_loaded
bundle_installed() { [ -f "$BUNDLE/deploy/compose/.env" ] && [ -f "$BUNDLE/deploy/compose/tls/server.crt" ]; }
check "T-BLD-043 bundle: .env and tls/ are in deploy/compose of the bundle" bundle_installed
HA_DL=$BUNDLE/deploy/compose/downloads/host-agent
ha_placed() {
  for p in otelcol-contrib_0.166.0_linux_amd64.rpm otelcol-contrib_0.166.0_linux_arm64.rpm \
    otelcol-contrib_0.166.0_linux_amd64.tar.gz otelcol-contrib_0.166.0_linux_arm64.tar.gz; do
    cmp -s "$BUNDLE/host-agent/$p" "$HA_DL/$p" || { echo "missing or different: $p"; return 1; }
    [ "$(mode_of "$HA_DL/$p")" = "-rw-r--r--" ] && [ "$(owner_of "$HA_DL/$p")" = 0 ] || { ls -ln "$HA_DL/$p"; return 1; }
  done
  [ "$(mode_of "$HA_DL")" = drwxr-xr-x ] && [ "$(owner_of "$HA_DL")" = 0 ] || { ls -lnd "$HA_DL"; return 1; }
  [ ! -e "$HA_DL/notes.txt" ] || { echo "notes.txt was copied"; return 1; }
}
check "T-SV-946 bundle: the four collector packages are in deploy/compose/downloads/host-agent, root 0644 in a 0755 directory" ha_placed

# T-SV-740 (ADR-0011 C-339 (6)): on the installed host (.env exists) a tampered bundle file stops
# the run (an upgrade) with exit 1 before anything changes; .env and compose.override.yaml are not
# in SHA256SUMS, so local settings there do not stop it.
cp "$BUNDLE/deploy/compose/.env" "$WORK.env.before"
printf 'services: {}\n' >"$BUNDLE/deploy/compose/compose.override.yaml"
printf 'tampered\n' >>"$BUNDLE/deploy/compose/argos-compose.sh"
: >"$LOG"
expect_exit 1 "T-SV-740 bundle: a file that differs from SHA256SUMS stops a run on the installed host (exit 1)" \
  env FAKE_IMAGE_SERVER=argos-server:9.9.9 sh "$BUNDLE/argos-install.sh"
output_has "deploy/compose/argos-compose.sh: FAILED" "T-SV-740 bundle: the changed file is named"
output_has "restore these files from a fresh copy of the bundle" "T-SV-740 bundle: the message says what to do"
output_lacks "compose.override.yaml: FAILED" "T-SV-740 bundle: compose.override.yaml is not checked"
upgrade_untouched() {
  cmp -s "$WORK.env.before" "$BUNDLE/deploy/compose/.env" && ! grep -qE '^load |(^| )up( |$)' "$LOG" || { cat "$LOG"; return 1; }
}
check "T-SV-740 bundle: .env unchanged, no image loaded, nothing started" upgrade_untouched
cp "$SRC/argos-compose.sh" "$BUNDLE/deploy/compose/argos-compose.sh"
rm -f "$BUNDLE/deploy/compose/README.md"
expect_exit 1 "T-SV-740 bundle: a missing file of the bundle stops the run on the installed host (exit 1)" \
  env FAKE_IMAGE_SERVER=argos-server:9.9.9 sh "$BUNDLE/argos-install.sh"
output_has "deploy/compose/README.md: FAILED open or read" "T-SV-740 bundle: the missing file is named"
cp "$SRC/README.md" "$BUNDLE/deploy/compose/README.md"
rm -f "$BUNDLE/deploy/compose/compose.override.yaml"
: >"$LOG"
printf 'old\n' >"$HA_DL/otelcol-contrib_0.100.0_linux_amd64.rpm"
expect_exit 0 "T-SV-740 bundle: the restored bundle runs again on the installed host" \
  env FAKE_IMAGE_SERVER=argos-server:9.9.9 sh "$BUNDLE/argos-install.sh"
output_has "bundle files match SHA256SUMS" "T-SV-740 bundle: the checksums match again"
ha_stale_removed() { [ ! -e "$HA_DL/otelcol-contrib_0.100.0_linux_amd64.rpm" ] && [ -f "$HA_DL/otelcol-contrib_0.166.0_linux_amd64.rpm" ]; }
check "T-SV-946 bundle: a package of another collector version is removed on the next run" ha_stale_removed

finish

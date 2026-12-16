#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
#
# offline-bundle.sh: the installation bundles of the Docker Compose stack of Argos. "bundle" writes
# one archive for a host with Internet access (ADR-0010 C-272); "save" and "load" move everything,
# the pinned database images too, to a host without Internet access.
#
# Usage:
#   ./offline-bundle.sh bundle [--out DIR] [--server-image REF] [--agent-tarball FILE]
#                              [--host-agent-packages DIR | --no-host-agent-packages]
#       On the build machine, in a git checkout, after ./gradlew :server:jibDockerBuild
#       :agent:agent-dist:agentTarball. Writes DIR/argos-<version>.tar.gz (default DIR
#       <repository>/build/bundle), which unpacks to argos-<version>/ with:
#         argos-install.sh            the one-command installer (copy of deploy/compose/)
#         argos-server-image.tar.gz   docker save of the server image (gzip)
#         argos-agent-<version>.tar.gz  the agent tarball (the server also serves it at
#                                     /downloads/argos-agent.tar.gz)
#         host-agent/                 the four otelcol-contrib packages pinned in
#                                     deploy/host-agent/install.sh (amd64 and arm64, rpm and
#                                     tar.gz); argos-install.sh puts them into
#                                     deploy/compose/downloads/host-agent, from where the server
#                                     serves them to the one-command host installation
#         deploy/                     git archive HEAD deploy (committed files only)
#         README, SHA256SUMS
#       The ClickHouse, PostgreSQL and nginx images are pulled by Docker at the first start. On
#       the Argos host:
#         tar xzf argos-<version>.tar.gz && cd argos-<version>
#         sudo ./argos-install.sh --domain <name> --cert <full chain> --key <key>
#   ./offline-bundle.sh save [--out DIR] [--server-image REF] [--agent-jar FILE] [--no-proxy]
#                            [--host-agent-packages DIR | --no-host-agent-packages]
#       On the build machine, in a git checkout, after ./gradlew :server:jibDockerBuild (and
#       :agent:agent-dist:agentJar). Writes DIR (default <repository>/build/offline-bundle/
#       argos-offline-<version>) with:
#         images/*.tar   the server image and the images that compose.yaml pins by digest
#                        (ClickHouse, PostgreSQL, and nginx of compose.proxy.yaml unless
#                        --no-proxy), linux/amd64 only, each named with its pinned reference
#         images/REFS    the references that must resolve on the Argos host
#         deploy.tar     git archive HEAD deploy (committed files only: a warning lists local
#                        changes under deploy/ that the bundle does not contain)
#         agent/         the agent jar (--agent-jar, default agent/agent-dist/build/libs)
#         host-agent/    the four pinned otelcol-contrib packages, as in bundle
#         offline-bundle.sh, SHA256SUMS
#       Pinned images missing locally are pulled (docker pull --platform linux/amd64).
#   ./offline-bundle.sh load [--dest DIR] [BUNDLE_DIR]
#       On the Argos host, as root, from the copied bundle (default: the directory of this
#       script). Checks SHA256SUMS, checks that Docker is Docker Engine with the containerd image
#       store, loads the images, checks that every reference of images/REFS resolves without a
#       pull, and unpacks deploy.tar into DEST (default /opt/argos; refused when DEST/deploy
#       exists), the agent jar into DEST/agent and the collector packages into
#       DEST/deploy/compose/downloads/host-agent. Then follow docs/install/compose.md from section 4
#       in DEST/deploy/compose.
#   The collector packages (ADR-0011 C-346): downloaded on the build machine from the releases
#   address of deploy/host-agent/install.sh (HEAD), or copied from --host-agent-packages DIR (the
#   four files by their release names); each must have the SHA-256 that install.sh pins, or the
#   command stops. --no-host-agent-packages leaves them out (hosts then download them from GitHub).
#   -h, --help   show this text
#
# Why the containerd image store: compose.yaml names ClickHouse and PostgreSQL as
# <name>:<tag>@sha256:<digest of the multi-platform index>. The classic image store keeps such a
# digest only for pulled images, so after docker load the reference would not resolve and
# docker compose would try to pull. The containerd image store (the default of new Docker Engine
# 29 installations) keeps the index under its digest; this script names the saved index with the
# pinned reference so that it resolves after docker load.
#
# Exit codes: 0 done; 1 failure (checksum, docker save or load, a reference that does not
# resolve); 2 usage error or missing prerequisite.
set -eu
umask 022

prog=offline-bundle.sh
here=$(cd "$(dirname "$0")" && pwd)

die() {
  code=$1
  shift
  printf '%s: %s\n' "$prog" "$*" >&2
  exit "$code"
}
info() { printf '%s: %s\n' "$prog" "$*"; }
warn() { printf '%s: WARNING: %s\n' "$prog" "$*" >&2; }

usage() {
  sed -n '3,/^set -eu/p' "$0" | sed '$d' | sed 's/^# \{0,1\}//'
}

need() {
  for c in "$@"; do
    command -v "$c" >/dev/null 2>&1 || die 2 "missing command: $c"
  done
}

# A Docker Hub reference as the containerd image store names it (docker.io/library/postgres).
full_name() {
  n=$1
  case $n in
    */*)
      first=${n%%/*}
      case $first in
        *.* | *:* | localhost) printf '%s\n' "$n" ;;
        *) printf 'docker.io/%s\n' "$n" ;;
      esac
      ;;
    *) printf 'docker.io/library/%s\n' "$n" ;;
  esac
}

# The pinned image of a properties file (image=<ref>).
property_image() {
  sed -n 's/^image=//p' "$1" | head -n 1 | tr -d '\r'
}

# save_pinned REF FILE: save REF (<name>:<tag>@sha256:<index digest>) into FILE (relative to the
# current directory) as an OCI layout whose index names the pinned index twice: <name>@<digest>
# (what a pull by digest stores, so that <name>:<tag>@<digest> resolves) and <name>:<tag>.
save_pinned() {
  ref=$1
  file=$2
  case $ref in
    *@sha256:*) ;;
    *) die 2 "not pinned by digest: $ref" ;;
  esac
  digest=${ref#*@}
  repo=${ref%%@*}
  name=${repo%:*}
  tag=${repo##*:}
  [ "$name" != "$repo" ] || die 2 "no tag in $ref"
  if ! docker image inspect "$ref" >/dev/null 2>&1; then
    info "pulling $ref (linux/amd64)"
    docker pull --platform linux/amd64 "$ref" >/dev/null || die 1 "docker pull failed: $ref"
  fi
  rm -rf .pin
  mkdir .pin
  docker save -o .pin/image.tar "$ref" || die 1 "docker save failed: $ref"
  mkdir .pin/x
  (cd .pin/x && tar -xf ../image.tar)
  [ -f .pin/x/oci-layout ] && [ -f .pin/x/index.json ] \
    || die 1 "docker save of $ref did not write an OCI layout: the build machine needs the containerd image store too"
  size=$(tr -d '\n' <.pin/x/index.json | sed -n 's/.*"digest":"'"$digest"'","size":\([0-9][0-9]*\).*/\1/p')
  [ -n "$size" ] || die 1 "the saved index of $ref does not point to $digest"
  [ -f ".pin/x/blobs/sha256/${digest#sha256:}" ] || die 1 "the saved image of $ref lacks its index blob"
  full=$(full_name "$name")
  media=application/vnd.oci.image.index.v1+json
  printf '{"schemaVersion":2,"mediaType":"%s","manifests":[{"mediaType":"%s","digest":"%s","size":%s,"annotations":{"io.containerd.image.name":"%s@%s"}},{"mediaType":"%s","digest":"%s","size":%s,"annotations":{"io.containerd.image.name":"%s:%s","org.opencontainers.image.ref.name":"%s"}}]}\n' \
    "$media" "$media" "$digest" "$size" "$full" "$digest" "$media" "$digest" "$size" "$full" "$tag" "$tag" \
    >.pin/x/index.json
  (cd .pin/x && tar -cf ../out.tar oci-layout index.json blobs $(ls manifest.json 2>/dev/null))
  mv .pin/out.tar "$file"
  rm -rf .pin
}

# host_agent_packages DEST SOURCE ROOT: the four otelcol-contrib packages that
# deploy/host-agent/install.sh pins (HEAD of ROOT) into DEST, copied from the directory SOURCE or,
# when it is empty, downloaded from the releases address of install.sh; each checked against its
# pinned SHA-256 (ADR-0011 C-346).
host_agent_packages() {
  hp_dest=$1
  hp_src=$2
  hp_script=$(git -C "$3" show HEAD:deploy/host-agent/install.sh 2>/dev/null) \
    || die 2 "deploy/host-agent/install.sh is not committed: the collector packages follow its pinned versions"
  hp_version=$(printf '%s\n' "$hp_script" | sed -n 's/^COLLECTOR_VERSION=//p' | head -n 1 | tr -d '\r')
  hp_releases=$(printf '%s\n' "$hp_script" | sed -n 's/^RELEASES=//p' | head -n 1 | tr -d '\r')
  case $hp_version in
    '' | *[!0-9.]*) die 1 "deploy/host-agent/install.sh names no COLLECTOR_VERSION" ;;
  esac
  if [ -z "$hp_src" ]; then
    need curl
    case $hp_releases in
      https://*) ;;
      *) die 1 "deploy/host-agent/install.sh names no https RELEASES address" ;;
    esac
  fi
  mkdir -p "$hp_dest"
  for hp_pair in AMD64_RPM:amd64.rpm ARM64_RPM:arm64.rpm AMD64_TAR:amd64.tar.gz ARM64_TAR:arm64.tar.gz; do
    hp_file=otelcol-contrib_${hp_version}_linux_${hp_pair#*:}
    hp_sha=$(printf '%s\n' "$hp_script" | sed -n "s/^SHA256_${hp_pair%%:*}=//p" | head -n 1 | tr -d '\r')
    case $hp_sha in
      *[!0-9a-f]* | '') die 1 "deploy/host-agent/install.sh pins no SHA-256 for $hp_file" ;;
    esac
    if [ -n "$hp_src" ]; then
      [ -f "$hp_src/$hp_file" ] || die 2 "$hp_src/$hp_file is missing: --host-agent-packages needs the four packages pinned in deploy/host-agent/install.sh"
      cp "$hp_src/$hp_file" "$hp_dest/$hp_file"
    else
      info "downloading $hp_file"
      curl -fsSL --proto '=https' --tlsv1.2 -o "$hp_dest/$hp_file" "$hp_releases/v$hp_version/$hp_file" \
        || die 1 "the download of $hp_file failed: give --host-agent-packages DIR with the four packages, or --no-host-agent-packages"
    fi
    hp_actual=$(sha256sum "$hp_dest/$hp_file" | cut -d ' ' -f 1)
    [ "$hp_actual" = "$hp_sha" ] \
      || die 1 "$hp_file is not the otelcol-contrib package that deploy/host-agent/install.sh pins (SHA-256 $hp_actual, expected $hp_sha)"
    chmod 0644 "$hp_dest/$hp_file"
  done
  info "collector packages of the host agent: otelcol-contrib $hp_version (4 files, SHA-256 checked)"
}

cmd_save() {
  out=
  server_image=
  agent_jar=
  proxy=true
  ha_mode=download
  ha_src=
  while [ $# -gt 0 ]; do
    case $1 in
      --out) [ $# -ge 2 ] || die 2 "--out needs a directory"; out=$2; shift 2 ;;
      --server-image) [ $# -ge 2 ] || die 2 "--server-image needs a reference"; server_image=$2; shift 2 ;;
      --agent-jar) [ $# -ge 2 ] || die 2 "--agent-jar needs a file"; agent_jar=$2; shift 2 ;;
      --no-proxy) proxy=false; shift ;;
      --host-agent-packages) [ $# -ge 2 ] || die 2 "--host-agent-packages needs a directory"; ha_mode=dir; ha_src=$2; shift 2 ;;
      --no-host-agent-packages) ha_mode=none; shift ;;
      -h | --help) usage; exit 0 ;;
      *) die 2 "save: unknown argument: $1" ;;
    esac
  done
  need docker git tar sed sha256sum
  root=$(git -C "$here" rev-parse --show-toplevel 2>/dev/null) || die 2 "save runs in a git checkout of Argos"
  compose="$root/deploy/compose/compose.yaml"
  [ -f "$compose" ] || die 2 "not found: $compose"

  if [ -z "$server_image" ]; then
    # shellcheck disable=SC2016 # matches the literal ${ARGOS_SERVER_IMAGE:-...} of compose.yaml
    server_image=$(sed -n 's/^ *image: *\${ARGOS_SERVER_IMAGE:-\([^}]*\)}.*$/\1/p' "$compose" | head -n 1)
  fi
  docker image inspect "$server_image" >/dev/null 2>&1 \
    || die 2 "the server image $server_image is not in the local image store: build it with ./gradlew :server:jibDockerBuild"
  version=$(docker image inspect --format '{{index .Config.Labels "org.opencontainers.image.version"}}' "$server_image" 2>/dev/null | tr -d '\r')
  [ -n "$version" ] && [ "$version" != "<no value>" ] || version=${server_image##*:}

  ch=$(property_image "$root/deploy/clickhouse/image.properties")
  pg=$(property_image "$root/deploy/postgres/image.properties")
  [ -n "$ch" ] && [ -n "$pg" ] || die 1 "no image= line in deploy/clickhouse or deploy/postgres image.properties"
  grep -qF "image: $ch" "$compose" || die 1 "compose.yaml does not use $ch of deploy/clickhouse/image.properties"
  grep -qF "image: $pg" "$compose" || die 1 "compose.yaml does not use $pg of deploy/postgres/image.properties"
  nginx=
  if [ "$proxy" = true ]; then
    nginx=$(sed -n 's/^ *image: *\(nginx:[^ ]*\).*$/\1/p' "$root/deploy/compose/compose.proxy.yaml" | head -n 1)
    [ -n "$nginx" ] || die 1 "no nginx image in compose.proxy.yaml"
  fi

  if [ -z "$agent_jar" ]; then
    for f in "$root"/agent/agent-dist/build/libs/argos-agent-*.jar; do
      case $f in *-sources.jar | *-javadoc.jar) continue ;; esac
      [ -f "$f" ] && agent_jar=$f
    done
    [ -n "$agent_jar" ] || warn "no agent jar under agent/agent-dist/build/libs (./gradlew :agent:agent-dist:agentJar): the bundle has none"
  elif [ ! -f "$agent_jar" ]; then
    die 2 "not found: $agent_jar"
  fi

  if [ "$ha_mode" = dir ]; then
    [ -d "$ha_src" ] || die 2 "--host-agent-packages: not a directory: $ha_src"
    ha_src=$(cd "$ha_src" && pwd)
  fi

  [ -n "$out" ] || out="$root/build/offline-bundle/argos-offline-$version"
  [ ! -e "$out" ] || die 2 "$out exists: remove it or choose --out"
  mkdir -p "$out/images"
  out=$(cd "$out" && pwd)

  changes=$(git -C "$root" status --porcelain -- deploy)
  if [ -n "$changes" ]; then
    warn "deploy.tar is the committed state (HEAD); these local changes under deploy/ are not in it:"
    printf '%s\n' "$changes" >&2
  fi
  git -C "$root" -c tar.umask=022 archive --format=tar -o "$out/deploy.tar" HEAD deploy
  if [ "$ha_mode" != none ]; then
    host_agent_packages "$out/host-agent" "$ha_src" "$root"
  fi

  cd "$out/images"
  info "saving $server_image"
  docker save -o argos-server.tar "$server_image" || die 1 "docker save failed: $server_image"
  printf '%s\n' "$server_image" >REFS
  info "saving $ch"
  save_pinned "$ch" clickhouse.tar
  printf '%s\n' "$ch" >>REFS
  info "saving $pg"
  save_pinned "$pg" postgres.tar
  printf '%s\n' "$pg" >>REFS
  if [ -n "$nginx" ]; then
    info "saving $nginx"
    save_pinned "$nginx" nginx.tar
    printf '%s\n' "$nginx" >>REFS
  fi
  cd "$out"
  if [ -n "$agent_jar" ]; then
    mkdir agent
    cp "$agent_jar" agent/
  fi
  cp "$here/$prog" "$prog"
  chmod 0755 "$prog"
  find . -type f ! -name SHA256SUMS | sed 's|^\./||' | LC_ALL=C sort | while IFS= read -r f; do
    sha256sum "$f"
  done >SHA256SUMS
  info "bundle written: $out"
  du -sh "$out" 2>/dev/null | sed "s|^|$prog: size |" || true
  info "copy the whole directory to the Argos host and run there: sudo ./$prog load"
}

cmd_load() {
  dest=/opt/argos
  bundle=$here
  while [ $# -gt 0 ]; do
    case $1 in
      --dest) [ $# -ge 2 ] || die 2 "--dest needs a directory"; dest=$2; shift 2 ;;
      -h | --help) usage; exit 0 ;;
      -*) die 2 "load: unknown option: $1" ;;
      *) bundle=$1; shift ;;
    esac
  done
  need docker tar sha256sum
  [ "$(id -u)" = 0 ] || die 2 "load runs as root (sudo ./$prog load)"
  cd "$bundle" || die 2 "not a directory: $bundle"
  [ -f SHA256SUMS ] && [ -f images/REFS ] && [ -f deploy.tar ] || die 2 "$bundle is not a bundle (SHA256SUMS, images/REFS, deploy.tar)"
  [ ! -e "$dest/deploy" ] || die 2 "$dest/deploy exists: choose another --dest or move it away"

  info "checking SHA256SUMS"
  sha256sum -c SHA256SUMS >/dev/null || die 1 "checksum mismatch: copy the bundle again"

  engine=$(docker version --format '{{.Server.Platform.Name}}' 2>/dev/null | tr -d '\r') \
    || die 2 "docker does not answer (is the docker service running?)"
  case $engine in
    *odman*) die 2 "docker is Podman ($engine): install Docker Engine (docker-ce) from the Docker repository" ;;
  esac
  if ! docker info --format '{{.DriverStatus}}' 2>/dev/null | grep -q 'io.containerd.snapshotter'; then
    die 2 "Docker uses the classic image store: the pinned image digests would not resolve after loading.
  Enable the containerd image store, then run this again:
    1. add  \"features\": {\"containerd-snapshotter\": true}  to /etc/docker/daemon.json
    2. systemctl restart docker
    3. docker info -f '{{.DriverStatus}}'   (shows io.containerd.snapshotter)
  Images loaded before the switch are not visible afterwards."
  fi

  for f in images/*.tar; do
    info "loading $f"
    docker load -i "$f" >/dev/null || die 1 "docker load failed: $f"
  done
  missing=
  while IFS= read -r ref; do
    [ -n "$ref" ] || continue
    if docker image inspect "$ref" >/dev/null 2>&1; then
      info "ok: $ref"
    else
      missing="$missing $ref"
    fi
  done <images/REFS
  [ -z "$missing" ] || die 1 "these references do not resolve after loading (docker compose would try to pull them):$missing"

  mkdir -p "$dest"
  tar -xf deploy.tar -C "$dest"
  if [ -d agent ]; then
    mkdir -p "$dest/agent"
    cp agent/*.jar "$dest/agent/"
  fi
  if [ -d host-agent ]; then
    # The collector packages the server serves to the one-command host installation (read-only
    # mount ./downloads/host-agent of compose.yaml): root-owned, readable by the server user.
    mkdir -p "$dest/deploy/compose/downloads/host-agent"
    chmod 0755 "$dest/deploy/compose/downloads" "$dest/deploy/compose/downloads/host-agent"
    for f in host-agent/otelcol-contrib_*; do
      [ -f "$f" ] || continue
      cp "$f" "$dest/deploy/compose/downloads/host-agent/"
      chmod 0644 "$dest/deploy/compose/downloads/host-agent/${f#host-agent/}"
    done
    chown -R 0:0 "$dest/deploy/compose/downloads"
  fi
  info "unpacked: $dest/deploy$( [ -d agent ] && printf ', %s/agent' "$dest")$( [ -d host-agent ] && printf ', %s/deploy/compose/downloads/host-agent' "$dest")"
  info "next: cd $dest/deploy/compose, put the gRPC certificate into tls/ (docs/install/compose.md section 4), then sudo ./argos-env-init.sh --public-url <URL> and sudo ./argos-compose.sh up"
}

# bundle (ADR-0010 C-272): one archive for a host with Internet access, with the one-command
# installer at its top.
cmd_bundle() {
  out=
  server_image=
  agent_tarball=
  ha_mode=download
  ha_src=
  while [ $# -gt 0 ]; do
    case $1 in
      --out) [ $# -ge 2 ] || die 2 "--out needs a directory"; out=$2; shift 2 ;;
      --server-image) [ $# -ge 2 ] || die 2 "--server-image needs a reference"; server_image=$2; shift 2 ;;
      --agent-tarball) [ $# -ge 2 ] || die 2 "--agent-tarball needs a file"; agent_tarball=$2; shift 2 ;;
      --host-agent-packages) [ $# -ge 2 ] || die 2 "--host-agent-packages needs a directory"; ha_mode=dir; ha_src=$2; shift 2 ;;
      --no-host-agent-packages) ha_mode=none; shift ;;
      -h | --help) usage; exit 0 ;;
      *) die 2 "bundle: unknown argument: $1" ;;
    esac
  done
  need docker git tar gzip sha256sum sed
  root=$(git -C "$here" rev-parse --show-toplevel 2>/dev/null) || die 2 "bundle runs in a git checkout of Argos"
  compose="$root/deploy/compose/compose.yaml"
  [ -f "$compose" ] || die 2 "not found: $compose"
  if [ -z "$server_image" ]; then
    # shellcheck disable=SC2016 # matches the literal ${ARGOS_SERVER_IMAGE:-...} of compose.yaml
    server_image=$(sed -n 's/^ *image: *\${ARGOS_SERVER_IMAGE:-\([^}]*\)}.*$/\1/p' "$compose" | head -n 1)
  fi
  docker image inspect "$server_image" >/dev/null 2>&1 \
    || die 2 "the server image $server_image is not in the local image store: build it with ./gradlew :server:jibDockerBuild"
  version=$(docker image inspect --format '{{index .Config.Labels "org.opencontainers.image.version"}}' "$server_image" 2>/dev/null | tr -d '\r')
  [ -n "$version" ] && [ "$version" != "<no value>" ] || version=${server_image##*:}
  case $version in
    '' | *[!0-9A-Za-z.+_-]*) die 2 "cannot tell the version of $server_image (label org.opencontainers.image.version)" ;;
  esac
  if [ -z "$agent_tarball" ]; then
    agent_tarball=$root/agent/agent-dist/build/distributions/argos-agent-$version.tar.gz
  fi
  [ -f "$agent_tarball" ] \
    || die 2 "the agent tarball $agent_tarball is missing: build it with ./gradlew :agent:agent-dist:agentTarball (or give --agent-tarball)"
  git -C "$root" cat-file -e HEAD:deploy/compose/argos-install.sh 2>/dev/null \
    || die 2 "deploy/compose/argos-install.sh is not committed: the bundle takes deploy/ from HEAD"
  if [ "$ha_mode" = dir ]; then
    [ -d "$ha_src" ] || die 2 "--host-agent-packages: not a directory: $ha_src"
    ha_src=$(cd "$ha_src" && pwd)
  fi

  [ -n "$out" ] || out="$root/build/bundle"
  mkdir -p "$out"
  out=$(cd "$out" && pwd)
  archive="$out/argos-$version.tar.gz"
  [ ! -e "$archive" ] || die 2 "$archive exists: remove it or choose --out"

  changes=$(git -C "$root" status --porcelain -- deploy)
  if [ -n "$changes" ]; then
    warn "deploy/ in the bundle is the committed state (HEAD); these local changes under deploy/ are not in it:"
    printf '%s\n' "$changes" >&2
  fi
  stage=$(mktemp -d "$out/.argos-bundle.XXXXXX")
  trap 'rm -rf "$stage"' EXIT
  top="$stage/argos-$version"
  mkdir "$top"
  git -C "$root" -c tar.umask=022 archive --format=tar -o "$stage/deploy.tar" HEAD deploy
  tar -xf "$stage/deploy.tar" -C "$top"
  rm -f "$stage/deploy.tar"
  cp "$top/deploy/compose/argos-install.sh" "$top/argos-install.sh"
  chmod 0755 "$top/argos-install.sh"
  ha_line=
  if [ "$ha_mode" != none ]; then
    host_agent_packages "$top/host-agent" "$ha_src" "$root"
    ha_line="
  host-agent/                 the collector packages of the host agent (otelcol-contrib, pinned in
                              deploy/host-agent/install.sh); argos-install.sh puts them where the
                              server serves them to the one-command host installation"
  fi
  info "saving $server_image (docker save | gzip)"
  docker save -o "$stage/server-image.tar" "$server_image" || die 1 "docker save failed: $server_image"
  gzip -c "$stage/server-image.tar" >"$top/argos-server-image.tar.gz" || die 1 "gzip failed"
  rm -f "$stage/server-image.tar"
  agent_name="argos-agent-$version.tar.gz"
  cp "$agent_tarball" "$top/$agent_name"
  cat >"$top/README" <<EOF
Argos $version installation bundle

  argos-install.sh            installs Argos with Docker Compose and HTTPS in one command
  argos-server-image.tar.gz   the server image (docker save); argos-install.sh loads it
  $agent_name   the Java agent with install.sh; the server serves the same file
                              at https://<domain>/downloads/argos-agent.tar.gz$ha_line
  deploy/                     Compose files and scripts; the installation lives in deploy/compose
  SHA256SUMS                  checksums; argos-install.sh checks them first

On a Linux host (x86-64) with Docker Engine 24 or later and the Compose plugin v2.24 or later, and
Internet access to Docker Hub for the ClickHouse, PostgreSQL and nginx images, as root:

  sudo ./argos-install.sh --domain argos.example.com --cert fullchain.pem --key privkey.pem --tz Asia/Seoul

--cert is the certificate of the domain with its intermediate CA certificates (--chain adds them
from another file); --key is its unencrypted key. For an evaluation without a certificate:

  sudo ./argos-install.sh --domain <name> --self-signed-tls

Running it again keeps the configuration, the secrets and all data. ./argos-install.sh --help lists
every option; the full guide is docs/install/compose.md of the Argos source.
EOF
  (cd "$top" && find . -type f ! -name SHA256SUMS | sed 's|^\./||' | LC_ALL=C sort | while IFS= read -r f; do
    sha256sum "$f"
  done >SHA256SUMS)
  owner_opts=
  if tar --version 2>/dev/null | grep -q 'GNU tar'; then
    # Root unpacks with the stored owners: store root, not the build user.
    owner_opts="--owner=0 --group=0 --numeric-owner"
  fi
  # shellcheck disable=SC2086 # empty or three options
  tar $owner_opts -C "$stage" -czf "$archive.tmp" "argos-$version" || die 1 "cannot write $archive"
  mv "$archive.tmp" "$archive"
  rm -rf "$stage"
  trap - EXIT
  info "bundle written: $archive ($(du -h "$archive" 2>/dev/null | cut -f1))"
  info "sha256: $(sha256sum "$archive" | cut -d' ' -f1)"
  info "on the Argos host: tar xzf argos-$version.tar.gz && cd argos-$version && sudo ./argos-install.sh --domain <name> --cert <full chain> --key <key>"
}

[ $# -gt 0 ] || { usage >&2; exit 2; }
command=$1
shift
case $command in
  bundle) cmd_bundle "$@" ;;
  save) cmd_save "$@" ;;
  load) cmd_load "$@" ;;
  -h | --help) usage ;;
  *) die 2 "unknown command: $command (bundle, save or load)" ;;
esac

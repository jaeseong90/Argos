#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
#
# offline-bundle.sh: install the Docker Compose stack of Argos on a host without Internet access.
# One machine with Docker and Internet access writes a bundle directory; the Argos host loads it.
#
# Usage:
#   ./offline-bundle.sh save [--out DIR] [--server-image REF] [--agent-jar FILE] [--no-proxy]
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
#         offline-bundle.sh, SHA256SUMS
#       Pinned images missing locally are pulled (docker pull --platform linux/amd64).
#   ./offline-bundle.sh load [--dest DIR] [BUNDLE_DIR]
#       On the Argos host, as root, from the copied bundle (default: the directory of this
#       script). Checks SHA256SUMS, checks that Docker is Docker Engine with the containerd image
#       store, loads the images, checks that every reference of images/REFS resolves without a
#       pull, and unpacks deploy.tar into DEST (default /opt/argos; refused when DEST/deploy
#       exists) and the agent jar into DEST/agent. Then follow docs/install/compose.md from
#       section 4 in DEST/deploy/compose.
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

cmd_save() {
  out=
  server_image=
  agent_jar=
  proxy=true
  while [ $# -gt 0 ]; do
    case $1 in
      --out) [ $# -ge 2 ] || die 2 "--out needs a directory"; out=$2; shift 2 ;;
      --server-image) [ $# -ge 2 ] || die 2 "--server-image needs a reference"; server_image=$2; shift 2 ;;
      --agent-jar) [ $# -ge 2 ] || die 2 "--agent-jar needs a file"; agent_jar=$2; shift 2 ;;
      --no-proxy) proxy=false; shift ;;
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
  info "unpacked: $dest/deploy$( [ -d agent ] && printf ', %s/agent' "$dest")"
  info "next: cd $dest/deploy/compose, put the gRPC certificate into tls/ (docs/install/compose.md section 4), then sudo ./argos-env-init.sh --public-url <URL> and sudo ./argos-compose.sh up"
}

[ $# -gt 0 ] || { usage >&2; exit 2; }
command=$1
shift
case $command in
  save) cmd_save "$@" ;;
  load) cmd_load "$@" ;;
  -h | --help) usage ;;
  *) die 2 "unknown command: $command (save or load)" ;;
esac

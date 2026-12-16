#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# req: N-11, SEC-74, SEC-75, C-339, C-346
# test-ids: T-BLD-042, T-BLD-043, T-SV-740, T-SV-946
#
# Tests of argos-install.sh without a stack (ADR-0010 C-272) in pinned Linux containers
# (container/install-cases.sh): the PostgreSQL image (Debian dash with openssl) runs every case
# (test PKI, TLS checks and placement, argos-env-init.sh with the proxy settings, argos-compose.sh
# up and smoke.sh on the docker and curl test doubles, re-runs, --force, image archive, bundle
# checksums, the collector packages of the host agent into downloads/host-agent); Ubuntu 22.04 without openssl runs the prerequisite case. Requires Docker (skipped
# without it unless REQUIRE_DOCKER=1).
set -euo pipefail

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
# shellcheck source=deploy/compose/test/lib.sh
source "$here/lib.sh"
require_docker

# deploy/clickhouse and deploy/postgres next to the copy of deploy/compose, as in the repository.
mounts=(-v "$(host_path "$DEPLOY_DIR/clickhouse"):/deploy/clickhouse:ro" -v "$(host_path "$DEPLOY_DIR/postgres"):/deploy/postgres:ro")

expect_container_suite "argos-install cases on Debian with openssl (PostgreSQL image)" \
  "$POSTGRES_IMAGE" "${mounts[@]}" --entrypoint sh -- /t/container/install-cases.sh
expect_container_suite "argos-install prerequisites on Ubuntu 22.04 (dash, no openssl)" \
  "$UBUNTU_IMAGE" "${mounts[@]}" -- sh /t/container/install-cases.sh

finish

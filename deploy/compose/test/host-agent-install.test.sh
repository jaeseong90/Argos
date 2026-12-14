#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# req: C-336, SEC-142, SEC-143
# test-ids: T-SV-695
#
# Tests of the host agent installer deploy/host-agent/install.sh (ADR-0011 C-336) in pinned Linux
# containers (container/host-agent-install-cases.sh): the golden configurations (the same files as
# the server's HostAgentConfigRendererTest) and the option checks on Rocky Linux 9 (bash, gawk),
# Ubuntu 22.04 (dash, mawk) and Alpine (BusyBox ash and awk); the installation as root with test
# doubles of systemctl, rpm and otelcol-contrib on Rocky Linux 9 and Ubuntu 22.04: token 0600 as a
# systemd EnvironmentFile and never printed, configuration 0640, unit (MemoryMax, Restart, user,
# capabilities only for watched processes), the pinned SHA-256, an idempotent re-run, the tar.gz
# path and --uninstall. Requires Docker (skipped without it unless REQUIRE_DOCKER=1).
set -euo pipefail

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
# shellcheck source=deploy/compose/test/lib.sh
source "$here/lib.sh"
require_docker

# Rocky Linux 9 (the index digest of rockylinux/rockylinux:9, 2026-12-13).
ROCKY_IMAGE="rockylinux/rockylinux:9@sha256:bb5755f96bec05ff26165e779ec843d7167544be9e50770508f307019a6d05c4"

mounts=(-v "$(host_path "$DEPLOY_DIR/host-agent"):/ha:ro" -e HA=/ha)

expect_container_suite "host agent install.sh on Rocky Linux 9 (bash, gawk), installation" \
  "$ROCKY_IMAGE" "${mounts[@]}" -e MODE=install -- sh /t/container/host-agent-install-cases.sh
expect_container_suite "host agent install.sh on Ubuntu 22.04 (dash, mawk), installation" \
  "$UBUNTU_IMAGE" "${mounts[@]}" -e MODE=install -- sh /t/container/host-agent-install-cases.sh
expect_container_suite "host agent install.sh on Alpine (BusyBox ash and awk), rendering" \
  "$ALPINE_IMAGE" "${mounts[@]}" -e MODE=golden -- sh /t/container/host-agent-install-cases.sh

finish

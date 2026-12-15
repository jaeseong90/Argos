#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# req: C-336, C-339, C-340, C-342, C-343, C-344, SEC-142, SEC-143
# test-ids: T-SV-695, T-SV-722, T-SV-752, T-SV-860, T-SV-861, T-SV-862, T-SV-863, T-SV-864, T-SV-865, T-SV-866, T-SV-867, T-SV-868, T-SV-869
#
# Tests of the host agent installer deploy/host-agent/install.sh and its remote settings
# (argos-host-agent-sync, ADR-0011 C-336, C-342 to C-344) in pinned Linux containers:
# container/host-agent-install-cases.sh (the golden configurations, the same files as the server's
# HostAgentConfigRendererTest; option, settings body and local policy checks; the installation as
# root with test doubles of systemctl, rpm and otelcol-contrib: token 0600 as a systemd
# EnvironmentFile and never printed, configuration 0640, units by mode and policy, the pinned
# SHA-256, an idempotent re-run, the tar.gz path, --upgrade, --uninstall, log options and the
# Amazon Linux 2 compatibility unit) on Rocky Linux 8 and 9, Amazon Linux 2023 and 2, Ubuntu 22.04
# and 24.04 and Debian 12, and the rendering alone on Alpine (BusyBox ash and awk);
# container/host-agent-sync-cases.sh (install with --api-url, then argos-host-agent-sync as the
# agent user against a fake settings server: ETag and 304, applied, rejected with the reason,
# rollback of a configuration that does not run, policy changes, 429 Retry-After, 401 and 403
# backoff, the lock, HTTPS with the CA and the system trust) on Rocky Linux 8 and 9 and Amazon
# Linux 2023 and 2. Requires Docker (skipped without it unless REQUIRE_DOCKER=1).
set -euo pipefail

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
# shellcheck source=deploy/compose/test/lib.sh
source "$here/lib.sh"
require_docker

# Index digests, 2026-12-13 and 2026-12-14.
ROCKY9_IMAGE="rockylinux/rockylinux:9@sha256:bb5755f96bec05ff26165e779ec843d7167544be9e50770508f307019a6d05c4"
ROCKY8_IMAGE="rockylinux/rockylinux:8@sha256:e8a49c5403b687db05d4d67333fa45808fbe74f36e683cec7abb1f7d0f2338c6"
AL2023_IMAGE="amazonlinux:2023@sha256:0b8460a39462f1efd41152593a6aa68e48b6a203fe45784196656c0792bba11f"
AL2_IMAGE="amazonlinux:2@sha256:7ae65bc2e6947b84f7cfa8fe8d60bf91acd07b41ecb02d5e6635f27c6f570973"
DEBIAN12_IMAGE="debian:12@sha256:1d04200c2ece1d4d75a2a6f8e11ebce7d86a2ae28b34bb2c9cbb3ee9f4953e75"
UBUNTU2404_IMAGE="ubuntu:24.04@sha256:168a88cc61bdd95c8f871e3903d4e0a525e340c2b28a70dadd6d1503ecc7c391"

mounts=(-v "$(host_path "$DEPLOY_DIR/host-agent"):/ha:ro" -e HA=/ha)

install_suite() {
  local desc=$1 image=$2
  shift 2
  expect_container_suite "host agent install.sh on $desc" "$image" "${mounts[@]}" -e MODE=install "$@" \
    -- sh /t/container/host-agent-install-cases.sh
}
sync_suite() {
  local desc=$1 image=$2
  shift 2
  expect_container_suite "host agent remote settings on $desc" "$image" "${mounts[@]}" "$@" \
    -- sh /t/container/host-agent-sync-cases.sh
}

install_suite "Rocky Linux 9 (bash, gawk)" "$ROCKY9_IMAGE"
install_suite "Rocky Linux 8 (bash, gawk 4)" "$ROCKY8_IMAGE"
install_suite "Amazon Linux 2023 (no useradd, tar or find)" "$AL2023_IMAGE"
install_suite "Amazon Linux 2 userland (gawk 4.0, no useradd or tar; the systemd 219 unit has its own cases)" "$AL2_IMAGE"
install_suite "Ubuntu 22.04 (dash, mawk, no curl)" "$UBUNTU_IMAGE"
install_suite "Ubuntu 24.04 (dash, mawk, no curl)" "$UBUNTU2404_IMAGE"
install_suite "Debian 12 (dash, mawk, no curl)" "$DEBIAN12_IMAGE"
expect_container_suite "host agent install.sh on Alpine (BusyBox ash and awk), rendering" \
  "$ALPINE_IMAGE" "${mounts[@]}" -e MODE=golden -- sh /t/container/host-agent-install-cases.sh

sync_suite "Rocky Linux 9 (with HTTPS)" "$ROCKY9_IMAGE" -e PY=python3 -e TLS=1
sync_suite "Rocky Linux 8" "$ROCKY8_IMAGE" -e PY=/usr/libexec/platform-python
sync_suite "Amazon Linux 2023" "$AL2023_IMAGE" -e PY=python3
sync_suite "Amazon Linux 2 (systemd 219, Python 2)" "$AL2_IMAGE" -e PY=python2 -e FAKE_SYSTEMD_VERSION=219

finish

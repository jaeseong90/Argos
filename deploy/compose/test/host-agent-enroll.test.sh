#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# req: C-346
# test-ids: T-SV-930, T-SV-931, T-SV-932, T-SV-933, T-SV-934, T-SV-935, T-SV-936, T-SV-937, T-SV-938, T-SV-939, T-SV-940, T-SV-941, T-SV-942, T-SV-943, T-SV-944, T-SV-949
#
# Tests of the one-command installation with an enrollment code (ADR-0011 C-346, docs/27 section
# 3.3.14): deploy/host-agent/enroll.sh (/install/host.sh) in pinned Linux containers against a
# stand-in of the Argos server (container/enroll-cases.sh: a new installation with the command of
# the UI, curl ... | sh -s --, the upgrade of an installed host without the code, the leak check on
# every image; on Rocky Linux 9 with HTTPS and a private CA and on Ubuntu 22.04 without curl or
# Python also the usage, prerequisite, refused-code, SHA-256, answer validation, policy, TLS and
# package fallback cases) and deploy/agent/enroll.sh (/install/java.sh, container/
# java-enroll-cases.sh with a fake agent tarball). One container at a time. Requires Docker
# (skipped without it unless REQUIRE_DOCKER=1).
set -euo pipefail

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
# shellcheck source=deploy/compose/test/lib.sh
source "$here/lib.sh"
require_docker

# Index digests, 2026-12-13 and 2026-12-14 (the same images as host-agent-install.test.sh).
ROCKY9_IMAGE="rockylinux/rockylinux:9@sha256:bb5755f96bec05ff26165e779ec843d7167544be9e50770508f307019a6d05c4"
ROCKY8_IMAGE="rockylinux/rockylinux:8@sha256:e8a49c5403b687db05d4d67333fa45808fbe74f36e683cec7abb1f7d0f2338c6"
AL2023_IMAGE="amazonlinux:2023@sha256:0b8460a39462f1efd41152593a6aa68e48b6a203fe45784196656c0792bba11f"
AL2_IMAGE="amazonlinux:2@sha256:7ae65bc2e6947b84f7cfa8fe8d60bf91acd07b41ecb02d5e6635f27c6f570973"
DEBIAN12_IMAGE="debian:12@sha256:1d04200c2ece1d4d75a2a6f8e11ebce7d86a2ae28b34bb2c9cbb3ee9f4953e75"
UBUNTU2404_IMAGE="ubuntu:24.04@sha256:168a88cc61bdd95c8f871e3903d4e0a525e340c2b28a70dadd6d1503ecc7c391"

host_mounts=(-v "$(host_path "$DEPLOY_DIR/host-agent"):/ha:ro" -e HA=/ha --hostname Web-01.example)
java_mounts=(-v "$(host_path "$DEPLOY_DIR/agent"):/agent:ro" -e AGENT=/agent --hostname app-01)

host_suite() {
  local desc=$1 image=$2
  shift 2
  expect_container_suite "enroll.sh (host) on $desc" "$image" "${host_mounts[@]}" "$@" \
    -- sh /t/container/enroll-cases.sh
}
java_suite() {
  local desc=$1 image=$2
  shift 2
  expect_container_suite "enroll.sh (Java) on $desc" "$image" "${java_mounts[@]}" "$@" \
    -- sh /t/container/java-enroll-cases.sh
}

host_suite "Rocky Linux 9 (HTTPS with a private CA, all cases)" "$ROCKY9_IMAGE" -e PY=python3 -e TLS=1 -e FULL=1
host_suite "Ubuntu 22.04 (dash, no curl or Python: curl double, all cases)" "$UBUNTU_IMAGE" -e FULL=1
host_suite "Rocky Linux 8 (http, --plaintext)" "$ROCKY8_IMAGE" -e PY=/usr/libexec/platform-python
host_suite "Amazon Linux 2023 (http, --plaintext; tar double)" "$AL2023_IMAGE" -e PY=python3
host_suite "Amazon Linux 2 (systemd 219, Python 2, http, --plaintext; tar double)" "$AL2_IMAGE" -e PY=python2 -e FAKE_SYSTEMD_VERSION=219
host_suite "Ubuntu 24.04 (dash, curl double)" "$UBUNTU2404_IMAGE"
host_suite "Debian 12 (dash, curl double)" "$DEBIAN12_IMAGE"

java_suite "Rocky Linux 9 (HTTPS with a private CA)" "$ROCKY9_IMAGE" -e PY=python3 -e TLS=1
java_suite "Debian 12 (dash, curl double)" "$DEBIAN12_IMAGE"

finish

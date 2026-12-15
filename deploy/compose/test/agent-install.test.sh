#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# req: SEC-06, F-A27, O-R02, C-339
# test-ids: T-BLD-044, T-SV-743
#
# Tests of the agent installer deploy/agent/install.sh (ADR-0010 C-273) in pinned Linux containers
# (container/agent-install-cases.sh): Ubuntu 22.04 (dash, runuser) and Alpine (BusyBox ash, su),
# as root with an application user and a test double of java. New installation, idempotent re-run,
# argos-agent.yml never overwritten, token mode, upgrade by link switch with the jar of a running JVM
# untouched, keeping 3 versions, --status, --rollback and a jar installed by hand. Requires Docker
# (skipped without it unless REQUIRE_DOCKER=1).
set -euo pipefail

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
# shellcheck source=deploy/compose/test/lib.sh
source "$here/lib.sh"
require_docker

mounts=(-v "$(host_path "$DEPLOY_DIR/agent"):/agent:ro" -e AGENT=/agent)

expect_container_suite "agent install.sh cases on Ubuntu 22.04 (dash, runuser)" \
  "$UBUNTU_IMAGE" "${mounts[@]}" -- sh /t/container/agent-install-cases.sh
expect_container_suite "agent install.sh cases on Alpine (BusyBox ash, su)" \
  "$ALPINE_IMAGE" "${mounts[@]}" -- sh /t/container/agent-install-cases.sh

finish

#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
#
# Rewrites golden/<name>.yaml from cases.tsv with install.sh --print-config (ADR-0011 C-336).
# Run after a template change and review the diff; HostAgentConfigRendererTest (server) and
# host-agent-install.test.sh (deploy/compose/test) check both renderers against these files.
set -eu
set -f
here=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
tab=$(printf '\t')
grep -v '^#' "$here/cases.tsv" | while IFS=$tab read -r name args; do
  [ -n "$name" ] || continue
  IFS=' '
  # shellcheck disable=SC2086 # the options are space-separated on purpose
  sh "$here/../install.sh" --print-config $args >"$here/golden/$name.yaml"
  IFS=$tab
  echo "golden/$name.yaml"
done

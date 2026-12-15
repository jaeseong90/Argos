#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# req: C-340, C-342, C-343, SEC-142, SEC-143, SEC-146
# test-ids: T-SV-870, T-SV-871, T-SV-872, T-SV-876, T-SV-877
#
# The host agent configuration with the real otelcol-contrib 0.166.0 (ADR-0011 C-342, C-343):
# T-SV-870 every golden configuration (deploy/host-agent/test/golden) passes otelcol-contrib
# validate without a warning; T-SV-871 a configuration rendered from remote settings (top
# processes, two HTTP checks, statsd and OTLP custom metrics, a log glob that also matches a .ssh
# directory) runs and sends to a sink collector: every resource carries the settings markers, the
# check name is on every check point while http.url and error.message are gone, top processes carry
# names only, the self pipeline only otelcol_ metrics, a custom sender's host.name is replaced,
# nothing from .ssh is read; T-SV-872 the next version is swapped in and SIGHUP reloads it in
# place (no restart); T-SV-876 another process holds 127.0.0.1:8888: a configuration with the
# default telemetry port does not start, one rendered with install.sh --telemetry-port 18888 runs
# and scrapes itself there; T-SV-877 Java stack traces in an application log (logback and log4j2
# default layouts, Spring Boot, Caused by, Suppressed, ... N more, Wrapped by, Exception in thread,
# a trace at the end of its file sent by the flush period) arrive as one entry each, ordinary lines
# one entry each, and an nginx access log line by line (container/multiline_cases.py). Requires
# Docker (skipped without it unless REQUIRE_DOCKER=1). About 2 minutes.
set -euo pipefail

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
# shellcheck source=deploy/compose/test/lib.sh
source "$here/lib.sh"
require_docker

OTELCOL_IMAGE="otel/opentelemetry-collector-contrib:0.166.0@sha256:3e18fe04181de50bdd72e23ad4a4d6214b54351e63d496f1c58127cc4541ad7f"
ROCKY9_IMAGE="rockylinux/rockylinux:9@sha256:bb5755f96bec05ff26165e779ec843d7167544be9e50770508f307019a6d05c4"
HA_DIR="$DEPLOY_DIR/host-agent"
TOKEN=argos_h_TESTtokenTESTtokenTESTtokenTESTtokenTESTtok
SINK=argos-ha-collector-sink-$$
AGENT=argos-ha-collector-agent-$$
BLOCKER=argos-ha-collector-blocker-$$
DEFAULT_AGENT=argos-ha-collector-default-$$

work=$(mktemp -d "${TMPDIR:-/tmp}/argos-ha-collector.XXXXXX")
cleanup() {
  docker rm -f "$AGENT" "$DEFAULT_AGENT" "$BLOCKER" "$SINK" >/dev/null 2>&1 || true
  rm -rf "$work"
}
trap cleanup EXIT

pass() {
  TESTS_RUN=$((TESTS_RUN + 1))
  echo "PASS  $1"
}
fail() {
  TESTS_RUN=$((TESTS_RUN + 1))
  TESTS_FAILED=$((TESTS_FAILED + 1))
  echo "FAIL  $1"
}

# --- T-SV-870: every golden configuration validates -------------------------------------------------

for golden in "$HA_DIR"/test/golden/*.yaml; do
  name=$(basename "$golden")
  out=$(docker run --rm --network none -e ARGOS_HOST_TOKEN="$TOKEN" \
    -v "$(host_path "$HA_DIR/test/golden"):/g:ro" "$OTELCOL_IMAGE" validate --config="/g/$name" 2>&1) && rc=0 || rc=$?
  if [[ "$rc" -eq 0 && -z "$out" ]]; then
    pass "otelcol-contrib 0.166.0 validate golden/$name: no error, no warning"
  else
    fail "otelcol-contrib 0.166.0 validate golden/$name (exit $rc)"
    printf '%s\n' "$out" | sed 's/^/      | /'
  fi
done

# --- T-SV-871: a remote configuration runs against a sink ------------------------------------------

mkdir -p "$work/out" "$work/home/u/app" "$work/home/u/.ssh" "$work/home/u/java" "$work/srv/nginx"
chmod 0777 "$work/out"
: >"$work/home/u/app/ok.log"
: >"$work/home/u/.ssh/id.log"
# T-SV-877: the multi-line case files exist (empty) before the agent starts (start_at: end).
docker run --rm --network none -v "$(host_path "$work/home"):/home" -v "$(host_path "$work/srv"):/srv" \
  -v "$(host_path "$here/container"):/c:ro" "$ROCKY9_IMAGE" python3 /c/multiline_cases.py create /home/u/java /srv/nginx
cat >"$work/sink.yaml" <<'EOF'
receivers:
  otlp:
    protocols:
      grpc:
        endpoint: 127.0.0.1:14317
exporters:
  file/metrics:
    path: /w/out/metrics.json
    flush_interval: 1s
  file/logs:
    path: /w/out/logs.json
    flush_interval: 1s
service:
  telemetry:
    metrics:
      level: none
  pipelines:
    metrics:
      receivers: [otlp]
      exporters: [file/metrics]
    logs:
      receivers: [otlp]
      exporters: [file/logs]
EOF
body() {
  # body <version> <env> <with the failing check: 1|0>
  {
    echo '# argos-host-settings 1'
    echo '# profile collector test'
    echo "# version $1"
    echo "--env $2"
    echo '--top-processes 5'
    echo '--log /home/u/**/*.log=app'
    echo '--nginx-access-log /srv/nginx/access.log'
    echo '--http-check up=http://127.0.0.1:4318/v1/metrics'
    if [[ "$3" == 1 ]]; then echo '--http-check down=http://127.0.0.1:1/nothing'; fi
    echo '--custom-metrics-otlp'
    echo '--custom-metrics-statsd 18125'
  } >"$work/body-$1.txt"
}
render() {
  sh "$HA_DIR/install.sh" --print-config --server 127.0.0.1:14317 --plaintext --ec2 off \
    --api-url http://127.0.0.1:18080 --telemetry-port 18888 --settings-file "$work/body-$1.txt"
}
body 1 v1 1
body 2 v2 0
if render 1 >"$work/agent.yaml" && render 2 >"$work/agent-2.yaml" &&
  sh "$HA_DIR/install.sh" --print-config --server 127.0.0.1:14317 --plaintext --ec2 off >"$work/default.yaml"; then
  pass "the remote settings render (telemetry port 18888)"
else
  fail "the remote settings render (telemetry port 18888)"
fi

docker run -d --name "$SINK" --network none --user 0 -v "$(host_path "$work"):/w" "$OTELCOL_IMAGE" \
  --config=/w/sink.yaml >/dev/null

# T-SV-876: another process listens on 127.0.0.1:8888 in the agent's network namespace.
docker run -d --name "$BLOCKER" --network "container:$SINK" "$ALPINE_IMAGE" nc -l -s 127.0.0.1 -p 8888 >/dev/null
sleep 1
docker run -d --name "$DEFAULT_AGENT" --network "container:$SINK" --user 0 -e ARGOS_HOST_TOKEN="$TOKEN" \
  -v "$(host_path "$work"):/w" "$OTELCOL_IMAGE" --config=/w/default.yaml >/dev/null
exited=
for _ in $(seq 1 30); do
  if [[ "$(docker inspect --format '{{.State.Running}}' "$DEFAULT_AGENT")" == false ]]; then
    exited=1
    break
  fi
  sleep 1
done
default_log=$(docker logs "$DEFAULT_AGENT" 2>&1 || true)
if [[ -n "$exited" && "$(docker inspect --format '{{.State.ExitCode}}' "$DEFAULT_AGENT")" != 0 ]] &&
  grep -q '127.0.0.1:8888' <<<"$default_log" && grep -qi 'address already in use' <<<"$default_log"; then
  pass "with 127.0.0.1:8888 taken, the default telemetry port stops otelcol-contrib (address already in use)"
else
  fail "with 127.0.0.1:8888 taken, the default telemetry port stops otelcol-contrib"
  printf '%s\n' "$default_log" | tail -n 10 | sed 's/^/      | /'
fi

docker run -d --name "$AGENT" --network "container:$SINK" --user 0 -e ARGOS_HOST_TOKEN="$TOKEN" \
  -v "$(host_path "$work"):/w" -v "$(host_path "$work/home"):/home" -v "$(host_path "$work/srv"):/srv" \
  --tmpfs /var/lib/argos-host-agent "$OTELCOL_IMAGE" --config=/w/agent.yaml >/dev/null

# Custom metrics from a sender on the host: DogStatsD over UDP and OTLP over HTTP, the latter with a
# host.name the agent must replace; then lines in the two log files.
sleep 5
# T-SV-877: every multi-line case once (each file ends with its last event, tail.log with a trace).
docker run --rm --network none -v "$(host_path "$work/home"):/home" -v "$(host_path "$work/srv"):/srv" \
  -v "$(host_path "$here/container"):/c:ro" "$ROCKY9_IMAGE" python3 /c/multiline_cases.py write /home/u/java /srv/nginx
for _ in 1 2 3; do
  docker run --rm --network "container:$SINK" "$ALPINE_IMAGE" sh -c \
    'echo "argos.test.counter:5|c|#team:a" | nc -u -w 1 127.0.0.1 18125; now=$(date +%s)000000000; wget -q -O /dev/null --header "Content-Type: application/json" --post-data "{\"resourceMetrics\":[{\"resource\":{\"attributes\":[{\"key\":\"host.name\",\"value\":{\"stringValue\":\"spoofed-host\"}}]},\"scopeMetrics\":[{\"metrics\":[{\"name\":\"custom.otlp.gauge\",\"gauge\":{\"dataPoints\":[{\"asDouble\":3,\"timeUnixNano\":\"$now\"}]}}]}]}]}" http://127.0.0.1:4318/v1/metrics' \
    >/dev/null 2>&1 || true
  echo "ok line from the application $(date +%s)" >>"$work/home/u/app/ok.log"
  echo "secret line from a key directory $(date +%s)" >>"$work/home/u/.ssh/id.log"
  sleep 3
done

# check_output <phase> <timeout s>: waits until the sink has the data, then prints the checks.
check_output() {
  local phase=$1 deadline=$((SECONDS + $2)) rc=3 out
  while [[ "$rc" -eq 3 && "$SECONDS" -lt "$deadline" ]]; do
    out=$(docker run --rm --network none -v "$(host_path "$work/out"):/out:ro" -v "$(host_path "$here/container"):/c:ro" \
      "$ROCKY9_IMAGE" python3 /c/collector-output-check.py /out/metrics.json /out/logs.json "$phase" 2>&1) && rc=0 || rc=$?
    if [[ "$rc" -eq 3 ]]; then sleep 5; fi
  done
  if [[ "$rc" -eq 3 ]]; then
    fail "[$phase] the sink received every pipeline within $2 s"
    docker logs "$AGENT" 2>&1 | tail -n 20 | sed 's/^/      | /'
    return
  fi
  pass "[$phase] the sink received every pipeline"
  printf '%s\n' "$out"
  TESTS_RUN=$((TESTS_RUN + $(printf '%s\n' "$out" | grep -c '^PASS ' || true) + $(printf '%s\n' "$out" | grep -c '^FAIL ' || true)))
  TESTS_FAILED=$((TESTS_FAILED + $(printf '%s\n' "$out" | grep -c '^FAIL ' || true)))
}
check_output first 150
if [[ "$(docker inspect --format '{{.State.Running}}' "$BLOCKER")" == true ]] &&
  grep -qx '                port: 18888' "$work/agent.yaml" && grep -qF "targets: ['127.0.0.1:18888']" "$work/agent.yaml"; then
  pass "T-SV-876: 127.0.0.1:8888 stays taken; the agent serves and scrapes its own metrics on 18888 (the self pipeline above)"
else
  fail "T-SV-876: 127.0.0.1:8888 stays taken; the agent serves and scrapes its own metrics on 18888"
fi

# --- T-SV-872: the next version reloads on SIGHUP -------------------------------------------------

started=$(docker inspect --format '{{.State.StartedAt}}' "$AGENT")
cp "$work/agent-2.yaml" "$work/agent.yaml.new"
mv -f "$work/agent.yaml.new" "$work/agent.yaml"
docker kill -s HUP "$AGENT" >/dev/null
check_output reload 120
state=$(docker inspect --format '{{.State.Running}} {{.RestartCount}} {{.State.StartedAt}}' "$AGENT")
if [[ "$state" == "true 0 $started" ]]; then
  pass "SIGHUP reloaded the configuration in the same process (no restart)"
else
  fail "SIGHUP reloaded the configuration in the same process (state: $state, started before: $started)"
fi
if docker logs "$AGENT" 2>&1 | grep -q "$TOKEN"; then
  fail "the collector's log does not hold the token"
else
  pass "the collector's log does not hold the token"
fi

finish

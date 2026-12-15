<!-- SPDX-License-Identifier: Apache-2.0 -->
# OpenTelemetry protocol (OTLP) definitions, vendored

The host agent intake (docs/27 section 3.3, ADR-0011 C-336, C-340) serves
`opentelemetry.proto.collector.metrics.v1.MetricsService/Export` and
`opentelemetry.proto.collector.logs.v1.LogsService/Export` on the collector port. The six
`.proto` files under `proto/` are copied from
[open-telemetry/opentelemetry-proto](https://github.com/open-telemetry/opentelemetry-proto) at tag
**v1.9.0** (Apache-2.0, `Copyright 2019, OpenTelemetry Authors`; the project's LICENSE is the
Apache License 2.0 that Argos ships):

| File | Upstream path |
|---|---|
| `proto/common/v1/common.proto` | `opentelemetry/proto/common/v1/common.proto` |
| `proto/resource/v1/resource.proto` | `opentelemetry/proto/resource/v1/resource.proto` |
| `proto/metrics/v1/metrics.proto` | `opentelemetry/proto/metrics/v1/metrics.proto` |
| `proto/collector/metrics/v1/metrics_service.proto` | `opentelemetry/proto/collector/metrics/v1/metrics_service.proto` |
| `proto/logs/v1/logs.proto` | `opentelemetry/proto/logs/v1/logs.proto` |
| `proto/collector/logs/v1/logs_service.proto` | `opentelemetry/proto/collector/logs/v1/logs_service.proto` |

Changes made for Argos (each file says so next to the change, Apache-2.0 section 4(b)):

- a first line `// SPDX-License-Identifier: Apache-2.0` (the repository's header check, T-BLD-007);
- `option java_package` moved from `io.opentelemetry.proto.<x>` to `io.argos.server.otlp.proto.<x>`,
  so the generated classes never clash with an `opentelemetry-proto` jar on the class path. The
  protobuf package names, messages, fields and numbers are unchanged: the wire format is OTLP's.

The original copyright and license headers are kept. NOTICE lists this directory (T-BLD-012).

The server build generates the Java messages from these files with the task
`:server:generateOtlpProto` (an Exec task running the catalog's `protoc` from the `otlpProtoc`
configuration into `server/build/generated/sources/otlp/java/main`, which is added to the main
source set; the protobuf Gradle plugin is not used because it breaks the configuration cache).
Messages only: the services are bound by hand in
`io.argos.server.hostagent.otlp.OtlpMetricsServiceDefinition` and `OtlpLogsServiceDefinition`. The argos.v1 protocol in `:proto`
is not affected.

To update: copy the six files of a newer tag, apply the two changes above, update the tag here and
in NOTICE, and run `./gradlew :server:test --tests '*Otlp*'`.

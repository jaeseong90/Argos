# Instrumentation: grpc

gRPC client calls as outgoing-call steps and gRPC server calls as HTTP transactions (grpc-java).

- Gradle project: `:agent:agent-instrumentation:grpc`
- Java package: `io.argos.agent.instrumentation.grpc`
- Design: [10 agent design §6.16](../../../docs/10-agent-design.md), ADR-0010 C-281 (3)
- Build rules: Java 8 target, tests on Java 8, no logging framework on the runtime classpath
  (`argos.java-agent`)
- Disable: `instrumentation.disabled=grpc` (also remotely, like every module)

## What is recorded

| Where | What |
|---|---|
| `ManagedChannelImplBuilder.build()` entry (every grpc-java channel builder delegates to it: Netty, Netty shaded, OkHttp, in-process) | the agent's `ClientInterceptor` is added once per builder |
| every client call of such a channel (blocking, future and async stubs, streaming calls) | one external-call step and statistic of `grpc://<authority>`, operation = full method name `pkg.Service/Method`; `traceparent`/`tracestate` metadata |
| `ServerImplBuilder.build()` entry (every grpc-java server builder delegates to it) | the agent's `ServerInterceptor` is added once per builder, after the application's (it runs first) |
| every server call | one transaction of kind `HTTP`, method `GRPC`, path `/pkg.Service/Method`, service name `GRPC /pkg.Service/Method` |

- Client step: opened when the call starts, in the transaction that created the call (else the
  one current at the start); closed when the call closes, on whatever thread that happens. A
  non-OK status fails the step: DEADLINE_EXCEEDED is `TIMEOUT`, UNAVAILABLE caused by a refused or
  unresolvable connection is `CONNECT_FAIL`, any other status is `OTHER`. The step's status is the
  HTTP status of the code (table below); its operation gets the code name when it is not OK and,
  for a streaming call, the message counts: `demo.Greeter/StreamHellos (sent 1, received 5)`.
- Propagation (ADR-0010 C-142, the HTTP client rules, host = the authority's host):
  `propagation.exclude-hosts` sets no header, an application's own `traceparent` is kept with
  `propagation.preserve-incoming` (and named in the operation), an `argos=` tracestate entry is
  added only for `propagation.argos-state.hosts`.
- Server transaction: begins on the thread that starts the call (the incoming `traceparent` and
  `tracestate` are adopted, the request exclusion rules apply to method `GRPC` and the path, the
  client address follows `capture.remote-ip`), is bound to the thread of every listener callback
  (the service method's SQL and outgoing calls become its steps) and ends when the call closes. A
  streaming call is one transaction from its start to its close. `onCancel` ends it with
  DEADLINE_EXCEEDED when the call's deadline passed, else CANCELLED; a callback that throws ends
  it with UNKNOWN and the exception, which passes on unchanged.
- Status: the HTTP status of the gRPC code. Only a status of 500 or more (UNKNOWN,
  DEADLINE_EXCEEDED, UNIMPLEMENTED, INTERNAL, UNAVAILABLE, DATA_LOSS) makes the transaction an
  error (the OpenTelemetry server rule), with the error class `grpc.<CODE>`, the status
  description as error message (masked and cut like an exception message) and the status cause as
  error (its stack becomes the ERROR step). A 4xx or 499 status keeps the status only, like an HTTP
  404. On the client side every non-OK status fails the step.

| gRPC code | HTTP status |
|---|---|
| OK | 200 |
| INVALID_ARGUMENT, FAILED_PRECONDITION, OUT_OF_RANGE | 400 |
| UNAUTHENTICATED | 401 |
| PERMISSION_DENIED | 403 |
| NOT_FOUND | 404 |
| ALREADY_EXISTS, ABORTED | 409 |
| RESOURCE_EXHAUSTED | 429 |
| CANCELLED | 499 |
| UNIMPLEMENTED | 501 |
| UNAVAILABLE | 503 |
| DEADLINE_EXCEEDED | 504 |
| any other (UNKNOWN, INTERNAL, DATA_LOSS) | 500 |

- Never read: messages, metadata values other than `traceparent`, `tracestate` and (for the
  exclusion rules only, not kept) `user-agent`.
- A server call that starts on a thread that already runs a transaction (an in-process call on a
  direct executor) is part of that transaction and gets none of its own.
- The agent's own transport uses a relocated copy of gRPC (`io.argos.agent.shaded.io.grpc`); it is
  never instrumented. Shadow relocates every `io.grpc` reference of the agent jar, this module's
  included, so `agent-dist` restores the module's references after relocation
  (`restoreAppLibraryReferences`) and `checkAppLibraryReferences` fails a jar where one stayed
  relocated (ADR-0010 C-281 (3), C-23).
- Not covered (1.x): grpc-java before 1.36 (the builders had another shape), Reactor gRPC and
  Kotlin coroutine stubs (their calls still go through the instrumented channels), message counts
  on the server side (no field without a protocol change).

## Supported library versions

### Version range and witness

| Library | Supported range | Minimum verified | Maximum verified | Boundary tests |
|---|---|---|---|---|
| grpc-java (`io.grpc:grpc-api`, `grpc-core`, `grpc-stub`) | 1.36 to 1.85 | 1.36.0 | 1.85.1 | `test` on JDK 8 (1.36.0, in-process) and `testLatest` on JDK 8 (1.85.1, in-process and Netty): `GrpcClientTest`, `GrpcServerTest`, `GrpcModuleTest`, `GrpcStatusTest`; end to end `agent-testing` `grpc.GrpcE2eTest` (shop-grpc, 1.85.1 on Netty 4.2, two JVMs) |

- Witness (`GrpcModule.witness()`, resource lookup only): `io.grpc.ClientInterceptor`,
  `io.grpc.ServerInterceptor`,
  `io.grpc.ForwardingClientCallListener$SimpleForwardingClientCallListener`,
  `io.grpc.ForwardingServerCallListener$SimpleForwardingServerCallListener`, `io.grpc.Contexts`,
  `io.grpc.internal.ManagedChannelImplBuilder` and `io.grpc.internal.ServerImplBuilder`.
- Run: `./gradlew :agent:agent-instrumentation:grpc:check` (`test` and
  `:agent:agent-instrumentation:grpc:testLatest`); end to end
  `./gradlew :agent:agent-testing:integrationTest -Pagent.e2e=shop-grpc@21 --tests 'io.argos.agent.testing.grpc.*'`.

### Details

The helpers compile against grpc-api 1.36.0 only; grpc-core's builders appear in the matchers by
name, and only while they declare the `interceptors` list (their forwarding front ends do not).
The module tests start a real server and channel (in-process; Netty over loopback on 1.85.1) with
the module installed as the agent installs it.

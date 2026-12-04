# shop-grpc

grpc-java server and client for the agent's gRPC module (ADR-0010 C-281 (3)). Spring Boot 4,
Java 17; runs on 21. grpc-netty 1.85.1 on Netty 4.2 (the versions of the collector server). No
code generation: service `demo.Greeter` uses a UTF-8 string marshaller. No endpoint catalog
(`catalog = "none"`); the agent-testing grpc suite (`agent/agent-testing`, package `grpc`) drives
it.

| Switch | Meaning |
|---|---|
| `SAMPLE_GRPC_PORT` | port of the gRPC server (default 0: a free port, see `GET /api/runtime`) |
| `SAMPLE_GRPC_TARGET` | `host:port` of the server the client calls (default: the app's own server) |

Two instances, A with `SAMPLE_GRPC_TARGET` = B's port, give a call across two instrumented JVMs.

## Service `demo.Greeter`

| Method | Type | What it does |
|---|---|---|
| `SayHello` | unary | `hello <name>` |
| `StreamHellos` | server streaming | as many responses as requested (at most 100) |
| `Slow` | unary | answers after the requested milliseconds (at most 10,000) |
| `Fail` | unary | closes with the status code the request names |

## Endpoints

Every gRPC endpoint answers 200 with `code` (the call's status code) and its result.

| Method and path | What it does |
|---|---|
| `GET /` | readiness (the app name) |
| `GET /api/runtime` | Java runtime, `grpcServer` (`on`), `grpcPort`, `grpcTarget` (`self` or the target) |
| `GET /api/grpc/unary?name=` | blocking-stub `SayHello` |
| `GET /api/grpc/future?name=` | future-stub `SayHello` |
| `GET /api/grpc/async?name=` | async-stub `SayHello` (completes on a gRPC thread, `thread` in the answer) |
| `GET /api/grpc/stream?count=` | blocking server-streaming `StreamHellos`, `received` = responses |
| `GET /api/grpc/deadline?ms=&deadline=` | `Slow` sleeping `ms` under a deadline of `deadline` ms (DEADLINE_EXCEEDED when shorter) |
| `GET /api/grpc/fail?code=` | `Fail` with that status code |
| `GET /api/grpc/unavailable` | `SayHello` to a loopback port nobody listens on (UNAVAILABLE, connection refused) |

# Instrumentation: console

Standard output capture of log collection (ADR-0010 C-280 (11)): the lines the application writes
to `System.out` and `System.err` become log lines of the logger `System.out` (INFO) or
`System.err` (WARN).

- Gradle project: `:agent:agent-instrumentation:console`
- Java package: `io.argos.agent.instrumentation.console`
- Design: [10 agent design §6.9.3](../../../docs/10-agent-design.md)
- Build rules: Java 8 target, tests on Java 8 and on JDK 17, 21 and 25 (`argos.java-agent`).
  The target is a JDK class loaded by the bootstrap loader: the module has no helper class and
  no library dependency, its advice calls the bootstrap API (`Argos.tracer()`) only.
- Settings: `logs.enabled: true` and `logs.capture-stdout: true` (both off by default), with
  `logs.level: INFO` for `System.out` ([agent configuration](../../../docs/agent-config.md#standard-output)).

## Supported library versions

### Version range and witness

| Library | Supported range | Minimum verified | Maximum verified | Boundary tests |
|---|---|---|---|---|
| JDK `java.io.PrintStream` | JDK 8 to 25 | JDK 8 | JDK 25 | `test` on JDK 8 and `testJdk17`, `testJdk21`, `testJdk25`: `ConsoleCaptureTest`; with a framework console appender `LogCaptureTest` (logging module); end to end `agent-testing` `logging.LogCollectionTest` (shop-boot3 `/api/console-log` on JDK 21) |

- Witness (`ConsoleModule.witness()`): `java.io.PrintStream` (every JVM has it; the class loader
  that answers is the bootstrap loader).
- Run: `./gradlew :agent:agent-instrumentation:console:check` (`test`,
  `:agent:agent-instrumentation:console:testJdk17`, `:agent:agent-instrumentation:console:testJdk21`,
  `:agent:agent-instrumentation:console:testJdk25`); end to end
  `./gradlew :agent:agent-testing:integrationTest --tests '*LogCollection*'`.

## What is instrumented

`java.io.PrintStream` (the JDK allow list of the ignore matcher names it, 10 §5.4). When it is
installed: at agent start only when `logs.enabled` and `logs.capture-stdout` are both on; with the
default (off) the module adds nothing to premain (its classes are not loaded, `PrintStream` is not
retransformed). A remote change that turns both on installs it then, by retransforming
`java.io.PrintStream` once (the retransform limit of custom methods: one class; refused, both keys
are rejected with `retransform_limit`). Turning it off again needs no retransformation: the
advice's gate returns at once. Installed:

- `write(byte[], int, int)` (entry): every `print`, `println`, `printf`, `format`, `append` and
  `printStackTrace()` ends here, because a `PrintStream`'s text encoder writes its bytes to the
  stream itself; `write(byte[])` and `writeBytes(byte[])` (JDK 14+) call it too.
- `write(int)` (entry).

The advice reads its arguments only (no `readOnly = false`, no return value, no exception changed)
and calls `Tracer.consoleWrite(this, ...)`. Everything else runs in the agent core
(`io.argos.agent.core.logs.ConsoleCapture`):

1. **Only the original streams.** The capture compares `this` by identity with the `System.out`
   and `System.err` of the agent start. Any other `PrintStream` (a file, a socket, a stream the
   application set later with `System.setOut`) is never captured. The agent never calls
   `System.setOut`: `System.out` stays the application's object.
2. **Gate first.** `logs.enabled`, `logs.capture-stdout`, the level (`System.out` is INFO,
   `System.err` WARN) and `logs.exclude-loggers` are checked before any work; the transaction is
   looked up only for a captured write.
3. **No recursion, no duplicates.** A per-thread flag skips writes made inside the capture. While a
   logging framework appender writes on the thread (Logback `OutputStreamAppender.subAppend`,
   Log4j 2 `AbstractOutputStreamAppender.append`, Log4j 1 `WriterAppender.subAppend`: the logging
   module's `AppenderWriteAdvice` counts them), console writes are not captured: the framework's
   own line is collected already. The agent itself never writes to `System.out` or `System.err`.
4. **Line assembly on the writing thread.** The bytes go into a per-thread, per-stream line
   buffer (it starts at 256 bytes and never grows beyond 8 KiB). A line feed ends a line (a carriage
   return before it is removed); a full buffer is handed over as a line; a partial line older than
   5 seconds is handed over at the thread's next write. The raw bytes of a line go into the log
   collector's bounded ring (no decoding, no masking on the application thread); a full ring drops
   the line and counts it in `argos_agent_dropped_total{queue="log"}`. The buffers are thread-local
   and end with their thread.
5. **Rate.** A line that starts a record takes a `logs.max-per-second` token (refused: dropped and
   counted). A stack trace line (`at ...` or `... n more` after a tab, `Caused by:`,
   `Suppressed:`) takes none.
6. **Agent thread.** Once a second the agent thread decodes the lines with the stream's charset
   (`stdout.encoding` / `stderr.encoding`, else `sun.stdout.encoding` / `sun.stderr.encoding`, else
   the default charset), joins the stack trace lines that follow a line of the same thread within
   100 ms into that record's stack (at most 64 frames and 3 causes, 16 KiB), masks message and
   stack with the log masking, and sends them with the framework lines (`LogBatch`). The record
   keeps the transaction ids of its first line.

## Tests

| Test ID | Test |
|---|---|
| T-AG-080m | `ConsoleCaptureTest`: `println` on the original stream is one INFO line of `System.out` with the transaction id and unchanged application output; `print` without a newline waits for the rest; another `PrintStream`, `logs.capture-stdout: false` and a level below `logs.level` capture nothing |
| T-AG-080n | `ConsoleCaptureTest.bound`: a 20,000-byte line is handed over in 8 KiB pieces |
| T-AG-080o | `ConsoleCaptureTest.stackTrace` (frame and cause lines are continuations), `LogCollectorTest` (agent core: join within 100 ms, 64 frames, 3 causes, no token for stack lines, threads never joined) |
| T-AG-080p | `ConsoleCaptureTest.appender`, `LogCaptureTest.noDuplicateConsoleLine` (logging module: Logback and Log4j 2 stream appenders over a console write are not captured again) |
| T-AG-080r | `agent-testing` `logging.LogCollectionTest`: off at start, a `System.out` line is not collected (not installed); a remote `logs.capture-stdout=true` is applied with one retransformed class and the next line is collected |
| T-AG-080q | `agent-testing` `logging.LogCollectionTest`: shop-boot3 `/api/console-log` writes to `System.out` and `System.err` and calls `printStackTrace()`; the collector receives the lines with the request's transaction id, the stack joined, masked |

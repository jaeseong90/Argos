/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.logging;

import static io.argos.agent.instrumentation.logging.LoggingLoaders.call;
import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.bootstrap.LogLevel;
import io.argos.agent.core.config.AgentConfig;
import io.argos.agent.core.logs.LogEvent;
import io.argos.agent.core.logs.LogSettings;
import io.argos.agent.core.trace.Transaction;
import io.argos.agent.instrumentation.logging.LoggingLoaders.Framework;
import java.io.File;
import java.nio.file.Files;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * T-AG-080i (ADR-0010 C-280 (1), (3), (5)): Logback, Log4j 2 and Log4j 1.2 / reload4j with the
 * advice inlined into the real library classes and the real tracer: an admitted line reaches the
 * log collector with its formatted message (arguments filled in, nothing masked on the logging
 * thread: masking is the agent thread's, {@code LogCollectorTest}), level, logger, throwable and
 * the logging thread's transaction ids; the gate (enabled, level, excluded loggers) keeps every
 * other line out; {@code logs.mdc-keys} values are read from the thread's MDC.
 */
@Tag("req:F-S13")
class LogCaptureTest {
  private static final Map<Framework, Class<?>> FIXTURES =
      new EnumMap<Framework, Class<?>>(Framework.class);
  private static File log4j2File;

  private final LoggingTracing tracing = new LoggingTracing();

  @BeforeAll
  static void loadFixtures() throws Exception {
    for (Framework framework : Framework.values()) {
      Class<?> fixture = LoggingLoaders.fixture(framework);
      if (framework == Framework.LOG4J2) {
        log4j2File = File.createTempFile("argos-log4j2-capture-", ".log");
        call(fixture, "configure", log4j2File.getAbsolutePath());
      } else {
        call(fixture, "configure");
      }
      FIXTURES.put(framework, fixture);
    }
  }

  @AfterAll
  static void cleanUp() throws Exception {
    call(FIXTURES.get(Framework.LOG4J2), "stop");
    if (log4j2File != null) {
      Files.deleteIfExists(log4j2File.toPath());
    }
  }

  @BeforeEach
  void install() {
    tracing.install();
  }

  @AfterEach
  void uninstall() throws Exception {
    for (Class<?> fixture : FIXTURES.values()) {
      call(fixture, "clear");
    }
    tracing.uninstall();
  }

  private void settings(String... keyValues) {
    Map<String, String> values = new HashMap<String, String>();
    values.put("logs.enabled", "true");
    for (int i = 0; i + 1 < keyValues.length; i += 2) {
      values.put(keyValues[i], keyValues[i + 1]);
    }
    tracing.tracer.logs().settings(LogSettings.of(AgentConfig.of(values)));
  }

  private List<LogEvent> drain() {
    return tracing.tracer.logs().takeAll();
  }

  @ParameterizedTest(name = "T-AG-080i {0}: a WARN line inside a transaction is collected")
  @EnumSource(Framework.class)
  void collected(Framework framework) throws Exception {
    settings();
    Class<?> fixture = FIXTURES.get(framework);
    final IllegalStateException error = new IllegalStateException("password=hunter2");
    Transaction tx =
        tracing.inTransaction(
            () ->
                call(
                    fixture,
                    "logLevel",
                    "fixture.sync",
                    "WARN",
                    "order {} failed for kim@example.com",
                    42,
                    error));
    List<LogEvent> records = drain();
    assertThat(records).hasSize(1);
    LogEvent r = records.get(0);
    assertThat(r.level).isEqualTo(LogLevel.WARN);
    assertThat(r.logger).isEqualTo("fixture.sync");
    assertThat(r.message).isEqualTo("order 42 failed for kim@example.com");
    assertThat(r.txId).isEqualTo(tx.context().txId);
    assertThat(r.traceIdHi).isEqualTo(tx.context().traceIdHi);
    assertThat(r.spanId).isEqualTo(tx.context().spanId);
    assertThat(r.error).isSameAs(error);
    assertThat(r.thread).isEqualTo(Thread.currentThread().getName());
  }

  @ParameterizedTest(name = "T-AG-080i {0}: outside a transaction the line has no ids")
  @EnumSource(Framework.class)
  void outsideTransaction(Framework framework) throws Exception {
    settings("logs.level", "ERROR");
    call(
        FIXTURES.get(framework),
        "logLevel",
        "fixture.sync",
        "ERROR",
        "disk {} full",
        "/data",
        null);
    List<LogEvent> records = drain();
    assertThat(records).hasSize(1);
    assertThat(records.get(0).message).isEqualTo("disk /data full");
    assertThat(records.get(0).level).isEqualTo(LogLevel.ERROR);
    assertThat(records.get(0).txId).isZero();
    assertThat(records.get(0).error).isNull();
  }

  @ParameterizedTest(name = "T-AG-080j {0}: the gate keeps other lines out")
  @EnumSource(Framework.class)
  void gate(Framework framework) throws Exception {
    Class<?> fixture = FIXTURES.get(framework);
    // logs.enabled off (the default): nothing.
    call(fixture, "logLevel", "fixture.sync", "ERROR", "off {}", 1, null);
    assertThat(drain()).isEmpty();
    // WARN (default level): INFO is not collected; an excluded logger is not either.
    settings("logs.exclude-loggers", "fixture.sync.noisy");
    call(fixture, "logLevel", "fixture.sync", "INFO", "info {}", 1, null);
    call(fixture, "logLevel", "fixture.sync.noisy", "ERROR", "noisy {}", 1, null);
    assertThat(drain()).isEmpty();
    settings("logs.level", "INFO");
    call(fixture, "logLevel", "fixture.sync", "INFO", "info {}", 2, null);
    List<LogEvent> info = drain();
    assertThat(info).hasSize(1);
    assertThat(info.get(0).message).isEqualTo("info 2");
    assertThat(info.get(0).level).isEqualTo(LogLevel.INFO);
  }

  @ParameterizedTest(name = "T-AG-080k {0}: logs.mdc-keys values are read from the MDC")
  @EnumSource(Framework.class)
  void mdc(Framework framework) throws Exception {
    settings("logs.mdc-keys", "tenant, secret");
    Class<?> fixture = FIXTURES.get(framework);
    call(fixture, "put", "tenant", "acme");
    call(fixture, "put", "secret", "token=abc");
    call(fixture, "put", "other", "not collected");
    call(fixture, "logLevel", "fixture.sync", "ERROR", "with mdc {}", 1, null);
    List<LogEvent> records = drain();
    assertThat(records).hasSize(1);
    LogEvent r = records.get(0);
    assertThat(r.mdcKeys).containsExactly("tenant", "secret");
    assertThat(r.mdcValues).containsExactly("acme", "token=abc");
  }

  @ParameterizedTest(
      name = "T-AG-080p {0}: a stream appender's console write is not captured again")
  @EnumSource(
      value = Framework.class,
      names = {"LOGBACK", "LOG4J2"})
  void noDuplicateConsoleLine(Framework framework) throws Exception {
    settings("logs.level", "INFO", "logs.capture-stdout", "true");
    // The console module is installed (at start or later): the capture of this JVM's streams.
    tracing.tracer.enableConsole(System.out, System.err);
    Class<?> fixture = FIXTURES.get(framework);
    call(fixture, "consoleLog", "through the appender");
    List<LogEvent> lines = drain();
    assertThat(lines).hasSize(1);
    assertThat(lines.get(0).raw).as("the framework line, not a console line").isNull();
    assertThat(lines.get(0).message).isEqualTo("through the appender");
    if (framework == Framework.LOGBACK) {
      // The control: the same console write without an appender around it is captured.
      call(fixture, "consoleRaw", "the application's own line");
      List<LogEvent> raw = drain();
      assertThat(raw).hasSize(1);
      assertThat(new String(raw.get(0).raw, java.nio.charset.Charset.defaultCharset()))
          .isEqualTo("the application's own line");
    }
  }
}

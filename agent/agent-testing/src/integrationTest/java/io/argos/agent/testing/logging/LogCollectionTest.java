/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.testing.logging;

import static io.argos.agent.testing.log.AgentLogAssert.assertThatAgentLog;
import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.testing.collector.BatchKind;
import io.argos.agent.testing.collector.ConfigApplyOutcome;
import io.argos.agent.testing.collector.ReceivedBatch;
import io.argos.agent.testing.export.TransactionRecord;
import io.argos.agent.testing.launcher.SampleApp;
import io.argos.agent.testing.logging.LoggingRuns.Combo;
import io.argos.agent.testing.logging.LoggingRuns.Run;
import io.argos.proto.v1.KeyValue;
import io.argos.proto.v1.LogBatch;
import io.argos.proto.v1.LogLevel;
import io.argos.proto.v1.LogRecord;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

/**
 * T-AG-080l (ADR-0010 C-280 (1) to (6)), with the release agent jar and a TLS FakeCollector: with
 * {@code logs.enabled=true}, {@code logs.level=INFO} and {@code logs.mdc-keys=user} the line that
 * {@code GET /api/mdc-log} logs (Logback through SLF4J, the shop jar apps of {@code -Pagent.e2e})
 * reaches the collector as a {@code LogBatch} record with the formatted message, the logger, the
 * level and the transaction's {@code tx_id} and trace id; the MDC value (an email) arrives masked;
 * without {@code logs.enabled} (the default) no {@code SendLogs} call is made at all.
 *
 * <p>T-AG-080q (C-280 (11)): with {@code logs.capture-stdout=true} the {@code System.out} and
 * {@code System.err} lines of {@code GET /api/mdc-log?console=true} arrive as {@code System.out}
 * (INFO) and {@code System.err} (WARN) records with the request's {@code tx_id}, masked; its {@code
 * printStackTrace()} arrives as one record with the stack joined; the framework line that Spring
 * Boot's console appender also writes to {@code System.out} arrives once, as the framework line.
 */
@Tag("req:F-S13")
class LogCollectionTest {

  @TestFactory
  Stream<DynamicTest> logCollection() {
    List<DynamicTest> tests = new ArrayList<>();
    for (Combo combo : LoggingRuns.shopCombos()) {
      tests.add(
          DynamicTest.dynamicTest(
              "T-AG-080l "
                  + combo
                  + " Logback: /api/mdc-log reaches the collector as a masked LogBatch line with"
                  + " the transaction's ids",
              () -> collected(combo)));
      tests.add(
          DynamicTest.dynamicTest(
              "T-AG-080l " + combo + ": off by default, no SendLogs call",
              () -> offByDefault(combo)));
      tests.add(
          DynamicTest.dynamicTest(
              "T-AG-080r "
                  + combo
                  + ": logs.capture-stdout off at start installs nothing; a remote change installs"
                  + " it (one retransformed class)",
              () -> consoleRemote(combo)));
      tests.add(
          DynamicTest.dynamicTest(
              "T-AG-080q "
                  + combo
                  + ": System.out and System.err lines with logs.capture-stdout, stack joined, no"
                  + " duplicate of the console appender's line",
              () -> console(combo)));
    }
    return tests.stream();
  }

  /**
   * T-AG-080l and T-AG-080q with the Spring-free fixture of each Log4j flavour (JDK 21): the line
   * that {@code GET /log} logs through Log4j 2 (core {@code Logger}) or Log4j 1 / reload4j arrives
   * once, from its logger, with the request's {@code tx_id}, although its console appender also
   * writes it to {@code System.out} while {@code logs.capture-stdout} is on.
   */
  @TestFactory
  Stream<DynamicTest> fixtureLogCollection() {
    List<DynamicTest> tests = new ArrayList<>();
    for (String flavor : List.of("log4j2", "log4j1", "reload4j")) {
      tests.add(
          DynamicTest.dynamicTest(
              "T-AG-080l/q "
                  + flavor
                  + " fixture: the line is collected once, with its transaction",
              () -> fixture(flavor)));
    }
    return tests.stream();
  }

  private static void fixture(String flavor) throws Exception {
    String name = "c280-logs-" + flavor;
    String framework = flavor.equals("log4j2") ? "log4j2" : "log4j1";
    Map<String, String> settings =
        Map.of("logs.enabled", "true", "logs.level", "INFO", "logs.capture-stdout", "true");
    try (Run run =
        Run.start(
            name, LoggingRuns.fixture(flavor), 21, settings, true, List.of(framework), List.of())) {
      run.awaitStdout("fixture-start");
      String tag = LoggingRuns.tag(flavor);
      TransactionRecord tx = run.request("/log?tag=" + tag, "/log");
      String text = "fixture-log mode=plain tag=" + tag;
      LogRecord line = awaitLine(run, text);
      assertThat(line.getMessage()).isEqualTo(text);
      assertThat(line.getLogger()).isEqualTo("fixture");
      assertThat(line.getLevel()).isEqualTo(LogLevel.LOG_LEVEL_INFO);
      assertThat(Long.toUnsignedString(line.getTxId())).isEqualTo(tx.txId());
      Thread.sleep(2_500); // two metrics ticks: a duplicate would have left by then
      assertThat(lines(run, text)).as("collected once, not again as a System.out line").hasSize(1);
      System.out.println("[c280-logs] " + name + ": " + line.getLogger() + " " + text);
      assertThatAgentLog(run.app.agentLog()).hasStartBanner().hasNoErrors();
    }
  }

  private static void collected(Combo combo) throws Exception {
    SampleApp app = SampleApp.named(combo.app());
    String name = "c280-logs-" + combo.app() + "-jdk" + combo.jdk();
    Map<String, String> settings =
        Map.of("logs.enabled", "true", "logs.level", "INFO", "logs.mdc-keys", "user");
    try (Run run = Run.start(name, app, combo.jdk(), settings, true, List.of(), List.of())) {
      String tag = LoggingRuns.tag("logs");
      TransactionRecord tx =
          run.request("/api/mdc-log?tag=" + tag + "&user=kim@example.com", "/api/mdc-log");
      LogRecord line = awaitLine(run, "tag=" + tag);
      assertThat(line.getMessage())
          .isEqualTo(
              "mdc-log mode=plain tag="
                  + tag
                  + " order=42 message=sample log line for MDC injection");
      assertThat(line.getLevel()).isEqualTo(LogLevel.LOG_LEVEL_INFO);
      assertThat(line.getLogger()).endsWith("DiagnosticsController");
      assertThat(Long.toUnsignedString(line.getTxId())).isEqualTo(tx.txId());
      assertThat(hex(line.getTraceId().toByteArray())).isEqualTo(tx.traceId());
      Optional<KeyValue> user =
          line.getMdcList().stream().filter(kv -> kv.getKey().equals("user")).findFirst();
      assertThat(user).as("the logs.mdc-keys value").isPresent();
      assertThat(user.get().getValue()).isEqualTo("<email>");
      System.out.println("[c280-logs] " + name + ": " + line.getMessage() + " mdc " + user.get());
      assertThatAgentLog(run.app.agentLog()).hasStartBanner().hasNoErrors();
    }
  }

  private static void offByDefault(Combo combo) throws Exception {
    SampleApp app = SampleApp.named(combo.app());
    String name = "c280-logs-off-" + combo.app() + "-jdk" + combo.jdk();
    try (Run run = Run.start(name, app, combo.jdk(), Map.of(), true, List.of(), List.of())) {
      String tag = LoggingRuns.tag("off");
      run.request("/api/mdc-log?tag=" + tag, "/api/mdc-log");
      // Two metrics ticks: a log batch would have left by then.
      Thread.sleep(2_500);
      assertThat(run.collector.batches(BatchKind.LOGS)).isEmpty();
    }
  }

  private static void console(Combo combo) throws Exception {
    SampleApp app = SampleApp.named(combo.app());
    String name = "c280-console-" + combo.app() + "-jdk" + combo.jdk();
    Map<String, String> settings =
        Map.of("logs.enabled", "true", "logs.level", "INFO", "logs.capture-stdout", "true");
    try (Run run = Run.start(name, app, combo.jdk(), settings, true, List.of(), List.of())) {
      String tag = LoggingRuns.tag("console");
      TransactionRecord tx = run.request("/api/mdc-log?console=true&tag=" + tag, "/api/mdc-log");
      String marker = "console-log tag=" + tag;

      LogRecord out = awaitLine(run, marker + " out");
      assertThat(out.getLogger()).isEqualTo("System.out");
      assertThat(out.getLevel()).isEqualTo(LogLevel.LOG_LEVEL_INFO);
      assertThat(out.getMessage()).isEqualTo(marker + " out <email>");
      assertThat(Long.toUnsignedString(out.getTxId())).isEqualTo(tx.txId());
      assertThat(hex(out.getTraceId().toByteArray())).isEqualTo(tx.traceId());

      LogRecord err = awaitLine(run, marker + " err");
      assertThat(err.getLogger()).isEqualTo("System.err");
      assertThat(err.getLevel()).isEqualTo(LogLevel.LOG_LEVEL_WARN);
      assertThat(Long.toUnsignedString(err.getTxId())).isEqualTo(tx.txId());

      LogRecord stack = awaitLine(run, marker + " stack");
      assertThat(stack.getLogger()).isEqualTo("System.err");
      assertThat(stack.getMessage())
          .isEqualTo("java.lang.IllegalStateException: " + marker + " stack");
      assertThat(stack.getExceptionClass()).isEqualTo("java.lang.IllegalStateException");
      assertThat(stack.getStack()).contains("\tat ").contains("DiagnosticsController");
      assertThat(Long.toUnsignedString(stack.getTxId())).isEqualTo(tx.txId());

      // The framework line: once, from its logger, never again as a System.out line.
      String frameworkLine = "mdc-log mode=plain tag=" + tag;
      awaitLine(run, frameworkLine);
      Thread.sleep(2_500); // two metrics ticks: a duplicate would have left by then
      List<LogRecord> framework = lines(run, frameworkLine);
      assertThat(framework).hasSize(1);
      assertThat(framework.get(0).getLogger()).endsWith("DiagnosticsController");
      assertThat(lines(run, marker + " stack")).as("the stack lines joined into one").hasSize(1);
      System.out.println(
          "[c280-console] "
              + name
              + ": out="
              + out.getMessage()
              + " err="
              + err.getMessage()
              + " stackLines="
              + stack.getStack().split("\n", -1).length);
      assertThatAgentLog(run.app.agentLog()).hasStartBanner().hasNoErrors();
    }
  }

  /**
   * T-AG-080r (C-280 (11) correction): with {@code logs.capture-stdout} off at start the console
   * module is not installed ({@code java.io.PrintStream} is not transformed, a {@code System.out}
   * line is not collected); a remote {@code logs.capture-stdout=true} installs it by retransforming
   * {@code java.io.PrintStream} (one class), after which the line is collected.
   */
  private static void consoleRemote(Combo combo) throws Exception {
    SampleApp app = SampleApp.named(combo.app());
    String name = "c280-console-remote-" + combo.app() + "-jdk" + combo.jdk();
    Map<String, String> settings = Map.of("logs.enabled", "true", "logs.level", "INFO");
    try (Run run = Run.start(name, app, combo.jdk(), settings, true, List.of(), List.of())) {
      String before = LoggingRuns.tag("before");
      run.request("/api/mdc-log?console=true&tag=" + before, "/api/mdc-log");
      awaitLine(run, "mdc-log mode=plain tag=" + before);
      Thread.sleep(2_500); // two metrics ticks
      assertThat(lines(run, "console-log tag=" + before)).as("not installed at start").isEmpty();

      ConfigApplyOutcome outcome =
          run.collector
              .pushConfig(Map.of("logs.capture-stdout", "true"))
              .get(30, java.util.concurrent.TimeUnit.SECONDS);
      assertThat(outcome.rejected()).as(outcome.toString()).isEmpty();
      assertThat(outcome.appliedKeys()).contains("logs.capture-stdout");
      assertThat(outcome.retransformedClasses()).as("java.io.PrintStream").isEqualTo(1);

      String after = LoggingRuns.tag("after");
      TransactionRecord tx = run.request("/api/mdc-log?console=true&tag=" + after, "/api/mdc-log");
      LogRecord out = awaitLine(run, "console-log tag=" + after + " out");
      assertThat(out.getLogger()).isEqualTo("System.out");
      assertThat(Long.toUnsignedString(out.getTxId())).isEqualTo(tx.txId());
      System.out.println(
          "[c280-console-remote] " + name + ": retransformed " + outcome.retransformedClasses());
      assertThatAgentLog(run.app.agentLog()).hasStartBanner().hasNoErrors();
    }
  }

  private static List<LogRecord> lines(Run run, String text) {
    List<LogRecord> out = new ArrayList<>();
    for (ReceivedBatch batch : run.collector.batches(BatchKind.LOGS)) {
      for (LogRecord r : ((LogBatch) batch.body()).getRecordsList()) {
        if (r.getMessage().contains(text)) {
          out.add(r);
        }
      }
    }
    return out;
  }

  private static LogRecord awaitLine(Run run, String text) throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    while (System.nanoTime() < deadline) {
      for (ReceivedBatch batch : run.collector.batches(BatchKind.LOGS)) {
        for (LogRecord r : ((LogBatch) batch.body()).getRecordsList()) {
          if (r.getMessage().contains(text)) {
            return r;
          }
        }
      }
      Thread.sleep(100);
    }
    throw new AssertionError("no collected log line with " + text);
  }

  private static String hex(byte[] bytes) {
    StringBuilder sb = new StringBuilder();
    for (byte b : bytes) {
      sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
    }
    return sb.toString();
  }
}

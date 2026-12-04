/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.console;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.bootstrap.AgentControl;
import io.argos.agent.bootstrap.Kind;
import io.argos.agent.bootstrap.LogLevel;
import io.argos.agent.bootstrap.ModuleHealth;
import io.argos.agent.bootstrap.TestControls;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.core.config.AgentConfig;
import io.argos.agent.core.logs.ConsoleCapture;
import io.argos.agent.core.logs.LogEvent;
import io.argos.agent.core.logs.LogSettings;
import io.argos.agent.core.trace.TracerImpl;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import net.bytebuddy.implementation.SuperMethodCall;
import net.bytebuddy.matcher.ElementMatchers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-AG-080m (ADR-0010 C-280 (11)): the console advice inlined, as the agent does, into the write
 * methods of a {@code PrintStream} (a ByteBuddy subclass whose overrides call the JDK code, so
 * {@code println}, {@code print} and {@code printStackTrace} reach the advice through the JDK's own
 * encoder as in the retransformed class), with the real tracer: only the original stream of the
 * tracer's start is captured, lines are assembled per thread (a {@code print} without a newline
 * waits for the rest), a line is cut at 8 KiB, stack trace lines are marked as continuations,
 * framework appender writes are not captured again, nothing is captured with {@code
 * logs.capture-stdout} off, and the capture writes nothing itself.
 */
@Tag("req:F-S13")
class ConsoleCaptureTest {
  private static Class<? extends PrintStream> advised;

  private final AgentControl control = TestControls.newControl();
  private ByteArrayOutputStream sink;
  private PrintStream stream;
  private TracerImpl tracer;
  private int errorsBefore;

  @BeforeAll
  static void advise() {
    advised =
        new ByteBuddy()
            .subclass(PrintStream.class)
            .name("io.argos.test.console.AdvisedPrintStream")
            .method(
                ElementMatchers.isDeclaredBy(PrintStream.class)
                    .and(ConsoleModule.writeBytes().or(ConsoleModule.writeByte())))
            .intercept(SuperMethodCall.INSTANCE)
            .visit(
                TestAdvice.of(PrintStreamWriteAdvice.class, ConsoleModule.MODULE_ID)
                    .on(ConsoleModule.writeBytes()))
            .visit(
                TestAdvice.of(PrintStreamWriteByteAdvice.class, ConsoleModule.MODULE_ID)
                    .on(ConsoleModule.writeByte()))
            .make()
            .load(ConsoleCaptureTest.class.getClassLoader(), ClassLoadingStrategy.Default.WRAPPER)
            .getLoaded();
  }

  /** A new advised stream over {@code out}, autoflush, UTF-8. */
  private static PrintStream advisedStream(OutputStream out) throws Exception {
    return advised
        .getConstructor(OutputStream.class, boolean.class, String.class)
        .newInstance(out, true, "UTF-8");
  }

  /** Installs a tracer whose console capture takes a new advised stream as the original out. */
  private void install(String... keyValues) throws Exception {
    sink = new ByteArrayOutputStream();
    stream = advisedStream(sink);
    tracer = TracerImpl.builder().control(control).build();
    assertThat(tracer.console()).as("no console capture before the module is installed").isNull();
    tracer.enableConsole(stream, System.err);
    Map<String, String> values = new HashMap<String, String>();
    values.put("logs.enabled", "true");
    values.put("logs.level", "INFO");
    values.put("logs.capture-stdout", "true");
    for (int i = 0; i + 1 < keyValues.length; i += 2) {
      values.put(keyValues[i], keyValues[i + 1]);
    }
    tracer.logs().settings(LogSettings.of(AgentConfig.of(values)));
    control.installTracer(tracer);
    control.setModuleState(ConsoleModule.MODULE_ID, ModuleHealth.ENABLED);
    errorsBefore = ModuleHealth.errors(ConsoleModule.MODULE_ID);
  }

  @AfterEach
  void uninstall() {
    if (tracer != null) {
      TraceContext leftover = tracer.current();
      if (leftover != null) {
        tracer.end(leftover, 0, null, null, null, System.nanoTime());
      }
    }
    control.installTracer(null);
    assertThat(ModuleHealth.errors(ConsoleModule.MODULE_ID))
        .as("advice errors (suppressed exceptions)")
        .isEqualTo(errorsBefore);
  }

  private List<String> lines() {
    List<String> out = new ArrayList<String>();
    for (LogEvent e : tracer.logs().takeAll()) {
      out.add(new String(e.raw, StandardCharsets.UTF_8));
    }
    return out;
  }

  @Test
  @DisplayName("T-AG-080m println on the original stream is one INFO line of System.out")
  void println() throws Exception {
    install();
    TraceContext ctx = tracer.begin(Kind.HTTP, "GET /x", System.nanoTime());
    stream.println("hello 한글 kim@example.com");
    tracer.end(ctx, 200, null, null, null, System.nanoTime());
    List<LogEvent> events = tracer.logs().takeAll();
    assertThat(events).hasSize(1);
    LogEvent e = events.get(0);
    assertThat(e.logger).isEqualTo(ConsoleCapture.STDOUT);
    assertThat(e.level).isEqualTo(LogLevel.INFO);
    assertThat(new String(e.raw, StandardCharsets.UTF_8)).isEqualTo("hello 한글 kim@example.com");
    assertThat(e.txId).isEqualTo(ctx.txId);
    assertThat(e.continuation).isFalse();
    // The application's output is unchanged and the capture added nothing to it.
    assertThat(new String(sink.toByteArray(), StandardCharsets.UTF_8))
        .isEqualTo("hello 한글 kim@example.com" + System.lineSeparator());
  }

  @Test
  @DisplayName("T-AG-080m print without a newline waits for the rest of the line; \\r\\n ends one")
  void assembly() throws Exception {
    install();
    stream.print("ab");
    assertThat(tracer.logs().pending()).isZero();
    stream.print("cd\r\n");
    stream.write('x');
    stream.write('\n');
    stream.printf("%s=%d%n", "n", 3);
    assertThat(lines()).containsExactly("abcd", "x", "n=3");
  }

  @Test
  @DisplayName("T-AG-080m another PrintStream, and capture-stdout off, are never captured")
  void onlyOriginal() throws Exception {
    install();
    PrintStream other = advisedStream(new ByteArrayOutputStream());
    other.println("not the original");
    assertThat(tracer.logs().takeAll()).isEmpty();
    install("logs.capture-stdout", "false");
    stream.println("capture off");
    assertThat(tracer.logs().takeAll()).isEmpty();
    install("logs.level", "WARN");
    stream.println("stdout is INFO, below WARN");
    assertThat(tracer.logs().takeAll()).isEmpty();
  }

  @Test
  @DisplayName("T-AG-080n a line is cut at 8 KiB; the buffer never grows beyond it")
  void bound() throws Exception {
    install();
    StringBuilder big = new StringBuilder();
    for (int i = 0; i < 20_000; i++) {
      big.append((char) ('a' + i % 26));
    }
    stream.print(big);
    List<String> first = lines();
    assertThat(first).hasSize(2);
    assertThat(first.get(0)).hasSize(ConsoleCapture.MAX_LINE_BYTES);
    stream.println();
    assertThat(lines()).hasSize(1).first().asString().hasSize(20_000 - 2 * 8 * 1024);
  }

  @Test
  @DisplayName("T-AG-080o printStackTrace: the frame and cause lines are marked as continuations")
  void stackTrace() throws Exception {
    install();
    Exception error = new IllegalStateException("boom", new RuntimeException("root"));
    error.printStackTrace(stream);
    List<LogEvent> events = tracer.logs().takeAll();
    assertThat(events).isNotEmpty();
    assertThat(events.get(0).continuation).isFalse();
    assertThat(new String(events.get(0).raw, StandardCharsets.UTF_8))
        .startsWith("java.lang.IllegalStateException: boom");
    for (int i = 1; i < events.size(); i++) {
      assertThat(events.get(i).continuation)
          .as(new String(events.get(i).raw, StandardCharsets.UTF_8))
          .isTrue();
    }
  }

  @Test
  @DisplayName("T-AG-080p writes while a framework appender writes on this thread are not captured")
  void appender() throws Exception {
    install();
    tracer.consoleAppender(true);
    stream.println("the framework's own console line");
    tracer.consoleAppender(false);
    stream.println("the application's line");
    assertThat(lines()).containsExactly("the application's line");
  }
}

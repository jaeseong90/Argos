/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.logs;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.bootstrap.LogLevel;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.core.config.AgentConfig;
import io.argos.agent.core.guard.AgentCounters;
import io.argos.agent.core.transport.BoundedQueue;
import io.argos.agent.core.transport.ByteBudget;
import io.argos.agent.core.transport.PreparedBatch;
import io.argos.agent.core.transport.QueueItem;
import io.argos.agent.core.transport.Queues;
import io.argos.proto.ProtocolLimits;
import io.argos.proto.v1.LogBatch;
import io.argos.proto.v1.LogRecord;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Agent log collection (ADR-0010 C-280 (2), (3)): gate, rate, ring, drain, masking, caps. */
@Tag("req:F-S13")
@Tag("req:D-13")
class LogCollectorTest {

  private final AgentCounters counters = new AgentCounters();
  private final FakeClock clock = new FakeClock();

  private static LogSettings settings(Map<String, String> values) {
    Map<String, String> all = new HashMap<String, String>();
    all.put("logs.enabled", "true");
    all.putAll(values);
    return LogSettings.of(AgentConfig.of(all));
  }

  private LogCollector collector(Map<String, String> values, int ring) {
    LogCollector c = new LogCollector(counters, ring, clock);
    c.settings(settings(values));
    return c;
  }

  private static TraceContext context() {
    return new TraceContext(
        0x0123456789abcdefL,
        0x1111111111111111L,
        0x2222222222222222L,
        0x3333L,
        0L,
        1,
        0L,
        1L,
        Thread.currentThread(),
        false,
        -1L,
        -1L);
  }

  @Test
  @DisplayName("T-AG-080d off by default; logs.level and logs.exclude-loggers gate the line")
  void gate() {
    LogCollector off = new LogCollector(counters, 16, clock);
    assertThat(off.admit(LogLevel.ERROR, "a.B")).isFalse();
    Map<String, String> values = new HashMap<String, String>();
    values.put("logs.exclude-loggers", "org.noisy, com.x.Y");
    LogCollector c = collector(values, 16);
    assertThat(c.admit(LogLevel.ERROR, "com.app.Service")).isTrue();
    assertThat(c.admit(LogLevel.WARN, "com.app.Service")).isTrue();
    assertThat(c.admit(LogLevel.INFO, "com.app.Service")).isFalse();
    assertThat(c.admit(LogLevel.NONE, "com.app.Service")).isFalse();
    assertThat(c.admit(LogLevel.ERROR, "org.noisy.Thing")).isFalse();
    assertThat(c.admit(LogLevel.ERROR, "com.x.Y")).isFalse();
    values.put("logs.level", "INFO");
    assertThat(collector(values, 16).admit(LogLevel.INFO, "com.app.Service")).isTrue();
    assertThat(counters.dropped(Queues.LOG)).isZero();
  }

  @Test
  @DisplayName("T-AG-080d logs.level refuses DEBUG and TRACE (not a valid value)")
  void levelValues() {
    Map<String, String> values = new HashMap<String, String>();
    values.put("logs.level", "ERROR");
    assertThat(LogSettings.level("ERROR")).isEqualTo(LogLevel.ERROR);
    assertThat(LogSettings.level("info")).isEqualTo(LogLevel.INFO);
    assertThat(LogSettings.level("anything")).isEqualTo(LogLevel.WARN);
    assertThat(collector(values, 16).admit(LogLevel.WARN, "a")).isFalse();
  }

  @Test
  @DisplayName("T-AG-080e logs.max-per-second with a burst of 1,000; refused lines are counted")
  void rate() {
    Map<String, String> values = new HashMap<String, String>();
    values.put("logs.max-per-second", "200");
    LogCollector c = collector(values, 16);
    int admitted = 0;
    for (int i = 0; i < 1_500; i++) {
      if (c.admit(LogLevel.ERROR, "a")) {
        admitted++;
      }
    }
    assertThat(admitted).isEqualTo(LogSettings.BURST);
    assertThat(counters.dropped(Queues.LOG)).isEqualTo(500);
    clock.nanos += 1_000_000_000L; // one second: 200 more tokens
    admitted = 0;
    for (int i = 0; i < 1_000; i++) {
      if (c.admit(LogLevel.ERROR, "a")) {
        admitted++;
      }
    }
    assertThat(admitted).isEqualTo(200);
  }

  @Test
  @DisplayName("T-AG-080f the logging thread keeps references only; a full ring drops and counts")
  void ring() {
    LogCollector c = collector(new HashMap<String, String>(), 4);
    String message = "user kim@example.com password=x";
    c.offer(LogLevel.ERROR, "a", message, null, null, null, null);
    assertThat(c.peek().message).isSameAs(message); // not masked, not copied
    for (int i = 0; i < 10; i++) {
      c.offer(LogLevel.ERROR, "a", "m" + i, null, null, null, null);
    }
    assertThat(c.pending()).isEqualTo(4);
    assertThat(counters.dropped(Queues.LOG)).isEqualTo(7);
    assertThat(c.captured()).isEqualTo(4);
  }

  @Test
  @DisplayName("T-AG-080g drain masks on the agent thread and carries the transaction ids")
  void drain() {
    Map<String, String> values = new HashMap<String, String>();
    values.put("logs.mdc-keys", "tenant, session");
    LogCollector c = collector(values, 16);
    clock.millis = 1_700_000_000_123L;
    c.offer(
        LogLevel.WARN,
        "com.app.Pay",
        "card 4111 1111 1111 1111 declined for kim@example.com",
        new IllegalStateException("token=abc"),
        context(),
        c.mdcKeys(),
        new String[] {"acme", "sid=1 password=p"});
    Capture q = new Capture();
    assertThat(c.drainTo(q.queue)).isEqualTo(1);
    LogRecord r = q.records().get(0);
    assertThat(r.getTsMs()).isEqualTo(1_700_000_000_123L);
    assertThat(r.getLevelValue()).isEqualTo(LogLevel.WARN);
    assertThat(r.getLogger()).isEqualTo("com.app.Pay");
    assertThat(r.getThread()).isEqualTo(Thread.currentThread().getName());
    assertThat(r.getMessage()).isEqualTo("card <card> declined for <email>");
    assertThat(r.getTxId()).isEqualTo(0x0123456789abcdefL);
    assertThat(r.getTraceId().size()).isEqualTo(16);
    assertThat(r.getSpanId()).isEqualTo(0x3333L);
    assertThat(r.getExceptionClass()).isEqualTo("java.lang.IllegalStateException");
    assertThat(r.getStack())
        .startsWith("java.lang.IllegalStateException: token=****")
        .contains("\tat ");
    assertThat(r.getMdcCount()).isEqualTo(2);
    assertThat(r.getMdc(1).getValue()).isEqualTo("sid=1 password=****");
    assertThat(r.getTruncated()).isFalse();
  }

  @Test
  @DisplayName("T-AG-080g message cut at 8 KiB, stack at 64 frames and 3 causes, truncated set")
  void caps() {
    LogCollector c = collector(new HashMap<String, String>(), 16);
    StringBuilder big = new StringBuilder();
    while (big.length() < 20_000) {
      big.append("abcdefghij");
    }
    Throwable chain = new RuntimeException("e0", deep(5, 100));
    c.offer(LogLevel.ERROR, "a", big.toString(), chain, null, null, null);
    Capture q = new Capture();
    c.drainTo(q.queue);
    LogRecord r = q.records().get(0);
    assertThat(r.getMessage().length()).isEqualTo(ProtocolLimits.MAX_LOG_MESSAGE_BYTES);
    assertThat(r.getTruncated()).isTrue();
    assertThat(r.getTxId()).isZero();
    assertThat(r.getTraceId().size()).isZero();
    int frames = r.getStack().split("\n\tat ", -1).length - 1;
    assertThat(frames).isLessThanOrEqualTo(ProtocolLimits.MAX_LOG_STACK_FRAMES);
    int causes = r.getStack().split("Caused by: ", -1).length - 1;
    assertThat(causes).isEqualTo(ProtocolLimits.MAX_LOG_STACK_CAUSES);
    assertThat(r.getStack()).contains("more causes");
    assertThat(r.getStack().getBytes(java.nio.charset.StandardCharsets.UTF_8).length)
        .isLessThanOrEqualTo(ProtocolLimits.MAX_LOG_STACK_BYTES);
  }

  @Test
  @DisplayName("T-AG-080h at most 1,000 records a batch; a full log queue counts every line")
  void batches() {
    Map<String, String> values = new HashMap<String, String>();
    values.put("logs.max-per-second", "1000");
    LogCollector c = collector(values, 2_048);
    for (int i = 0; i < 1_500; i++) {
      c.offer(LogLevel.ERROR, "a", "line " + i, null, null, null, null);
    }
    Capture q = new Capture();
    assertThat(c.drainTo(q.queue)).isEqualTo(1_500);
    assertThat(q.records()).hasSize(1_500);
    assertThat(q.batches).hasSize(2);
    assertThat(q.batches.get(0).getRecordsCount()).isEqualTo(1_000);

    // A queue whose byte bound no batch fits: the batch is dropped and counts its 5 lines.
    BoundedQueue tiny =
        new BoundedQueue(Queues.LOG, 10, new ByteBudget(16), null, 0, counters, null);
    long before = counters.dropped(Queues.LOG);
    for (int i = 0; i < 5; i++) {
      c.offer(LogLevel.ERROR, "a", "x" + i, null, null, null, null);
    }
    c.drainTo(tiny);
    assertThat(counters.dropped(Queues.LOG) - before).isEqualTo(5);
  }

  private static void console(LogCollector c, int level, String line, boolean continuation) {
    c.offerConsole(
        level,
        level == LogLevel.INFO ? ConsoleCapture.STDOUT : ConsoleCapture.STDERR,
        line.getBytes(StandardCharsets.UTF_8),
        StandardCharsets.UTF_8,
        continuation,
        context());
  }

  private static Map<String, String> consoleOn() {
    Map<String, String> values = new HashMap<String, String>();
    values.put("logs.level", "INFO");
    values.put("logs.capture-stdout", "true");
    return values;
  }

  @Test
  @DisplayName(
      "T-AG-080o console stack lines within 100 ms join the previous line of the thread; masked,"
          + " decoded on the agent thread")
  void consoleJoin() {
    LogCollector c = collector(consoleOn(), 64);
    clock.millis = 1_700_000_000_000L;
    console(c, LogLevel.WARN, "java.lang.IllegalStateException: 결제 실패 kim@example.com", false);
    clock.millis += 10;
    console(c, LogLevel.WARN, "\tat com.app.Pay.run(Pay.java:10)", true);
    clock.millis += 10;
    console(c, LogLevel.WARN, "Caused by: java.lang.RuntimeException: token=abc", true);
    console(c, LogLevel.WARN, "\t... 3 more", true);
    Capture q = new Capture();
    assertThat(c.drainTo(q.queue)).as("the record may still grow: it waits").isZero();
    clock.millis += 50;
    console(c, LogLevel.WARN, "\tat com.app.Main.main(Main.java:3)", true);
    assertThat(c.drainTo(q.queue)).isZero();
    clock.millis += 101;
    assertThat(c.drainTo(q.queue)).isEqualTo(1);
    LogRecord r = q.records().get(0);
    assertThat(r.getLogger()).isEqualTo(ConsoleCapture.STDERR);
    assertThat(r.getLevelValue()).isEqualTo(LogLevel.WARN);
    assertThat(r.getTsMs()).isEqualTo(1_700_000_000_000L);
    assertThat(r.getTxId()).isEqualTo(0x0123456789abcdefL);
    assertThat(r.getMessage()).isEqualTo("java.lang.IllegalStateException: 결제 실패 <email>");
    assertThat(r.getExceptionClass()).isEqualTo("java.lang.IllegalStateException");
    assertThat(r.getStack())
        .isEqualTo(
            "java.lang.IllegalStateException: 결제 실패 <email>\n"
                + "\tat com.app.Pay.run(Pay.java:10)\n"
                + "Caused by: java.lang.RuntimeException: token=****\n"
                + "\t... 3 more\n"
                + "\tat com.app.Main.main(Main.java:3)");
    // A stack line more than 100 ms after the previous line is a record of its own.
    console(c, LogLevel.WARN, "first", false);
    clock.millis += 150;
    console(c, LogLevel.WARN, "\tat late.Frame.m(F.java:1)", true);
    assertThat(c.drainAllTo(q.queue)).isEqualTo(2);
  }

  @Test
  @DisplayName("T-AG-080o a joined console stack keeps 64 frames and 3 causes")
  void consoleCaps() {
    LogCollector c = collector(consoleOn(), 2_048);
    console(c, LogLevel.WARN, "java.lang.Error: deep", false);
    for (int cause = 0; cause < 5; cause++) {
      if (cause > 0) {
        console(c, LogLevel.WARN, "Caused by: java.lang.Error: cause " + cause, true);
      }
      for (int f = 0; f < 40; f++) {
        console(c, LogLevel.WARN, "\tat C" + cause + ".m" + f + "(C.java:" + f + ")", true);
      }
    }
    Capture q = new Capture();
    assertThat(c.drainAllTo(q.queue)).isEqualTo(1);
    String stack = q.records().get(0).getStack();
    int frames = 0;
    int causes = 0;
    for (String line : stack.split("\n", -1)) {
      if (line.startsWith("\tat ")) {
        frames++;
      } else if (line.startsWith("Caused by:")) {
        causes++;
      }
    }
    assertThat(frames).isEqualTo(ProtocolLimits.MAX_LOG_STACK_FRAMES);
    assertThat(causes).isEqualTo(ProtocolLimits.MAX_LOG_STACK_CAUSES);
    assertThat(stack).contains("... more causes");
  }

  @Test
  @DisplayName(
      "T-AG-080o console stack lines take no rate token; the first line of a record does; threads"
          + " are not joined")
  void consoleRateAndThreads() throws Exception {
    final LogCollector c = collector(consoleOn(), 2_048);
    for (int i = 0; i < LogSettings.BURST; i++) {
      console(c, LogLevel.INFO, "line " + i, false);
    }
    long dropped = counters.dropped(Queues.LOG);
    console(c, LogLevel.INFO, "over the rate", false);
    assertThat(counters.dropped(Queues.LOG)).isEqualTo(dropped + 1);
    console(c, LogLevel.INFO, "\tat still.Joined.m(J.java:1)", true);
    assertThat(counters.dropped(Queues.LOG)).isEqualTo(dropped + 1);
    assertThat(c.pending()).isEqualTo(LogSettings.BURST + 1);

    LogCollector other = collector(consoleOn(), 16);
    console(other, LogLevel.WARN, "main thread line", false);
    Thread t =
        new Thread(
            new Runnable() {
              @Override
              public void run() {
                console(other, LogLevel.WARN, "\tat other.Thread.m(T.java:1)", true);
              }
            },
            "another-thread");
    t.start();
    t.join();
    Capture q = new Capture();
    assertThat(other.drainAllTo(q.queue)).as("a stack line of another thread").isEqualTo(2);
    assertThat(q.records().get(0).getStack()).isEmpty();
  }

  private static Throwable deep(int causes, int framesEach) {
    Throwable t = null;
    for (int i = causes; i >= 1; i--) {
      RuntimeException e = new RuntimeException("cause " + i, t);
      StackTraceElement[] frames = new StackTraceElement[framesEach];
      for (int f = 0; f < framesEach; f++) {
        frames[f] = new StackTraceElement("C" + i, "m" + f, "C.java", f);
      }
      e.setStackTrace(frames);
      t = e;
    }
    return t;
  }

  /** The log queue, captured. */
  private static final class Capture {
    final List<LogBatch> batches = new ArrayList<LogBatch>();
    final BoundedQueue queue =
        new BoundedQueue(Queues.LOG, 100, new ByteBudget(1L << 30), null, 0, null, null);

    List<LogRecord> records() {
      queue.drain(
          Integer.MAX_VALUE,
          new Consumer<QueueItem>() {
            @Override
            public void accept(QueueItem item) {
              batches.add((LogBatch) ((PreparedBatch) item).body());
            }
          });
      List<LogRecord> out = new ArrayList<LogRecord>();
      for (LogBatch b : batches) {
        out.addAll(b.getRecordsList());
      }
      return out;
    }
  }

  private static final class FakeClock implements LogCollector.Clock {
    long nanos = 1_000_000_000L;
    long millis = 1_700_000_000_000L;

    @Override
    public long nanoTime() {
      return nanos;
    }

    @Override
    public long currentTimeMillis() {
      return millis;
    }
  }
}

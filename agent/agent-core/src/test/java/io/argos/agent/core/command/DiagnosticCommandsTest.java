/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.command;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.agent.core.transport.RemoteDispatcher;
import io.argos.proto.v1.AgentMessage;
import io.argos.proto.v1.Command;
import io.argos.proto.v1.CommandResult;
import io.argos.proto.v1.CommandStatus;
import io.argos.proto.v1.CommandType;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The diagnostic commands of F-A17 (ADR-0010 C-279 (5)): {@code HEAP_HISTOGRAM}, {@code GC_RUN} and
 * {@code LOADED_CLASSES} — their payloads and caps, the {@code REJECTED unsupported} answer of a
 * JVM that cannot run them (without starting the cooldown) and their cooldowns.
 */
@Tag("req:F-A17")
@Tag("req:SEC-24")
class DiagnosticCommandsTest {
  private final AtomicLong nanos = new AtomicLong(1_000_000_000L);
  private final LongSupplier clock =
      new LongSupplier() {
        @Override
        public long getAsLong() {
          return nanos.get();
        }
      };

  static final String JDK8 =
      " num     #instances         #bytes  class name\n"
          + "----------------------------------------------\n"
          + "   1:         21385        2398880  [C\n"
          + "   2:          4589         503144  java.lang.Class\n"
          + "   3:         20879         501096  java.lang.String\n"
          + "Total         46853        3403120\n";

  static final String JDK17 =
      " num     #instances         #bytes  class name (module)\n"
          + "-------------------------------------------------------\n"
          + "   1:         38021        3245192  [B (java.base@17.0.9)\n"
          + "   2:          4002         488168  java.lang.Class (java.base@17.0.9)\n"
          + "   3:            12            480  com.example.Order$Line\n"
          + "Total         42035        3733840\n";

  @SuppressWarnings("unchecked")
  private static List<Object> list(Object value) {
    return (List<Object>) value;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> obj(Object value) {
    return (Map<String, Object>) value;
  }

  private static String json(CommandOutput output) {
    return new String(output.payload(), StandardCharsets.UTF_8);
  }

  // --- HEAP_HISTOGRAM -------------------------------------------------------------------------

  @Test
  @DisplayName(
      "T-AG-082a HEAP_HISTOGRAM parses GC.class_histogram of JDK 8 and JDK 9+ (module column) into"
          + " ranked rows with totals, as JSON")
  void histogramParse() throws Exception {
    HeapHistogramCommand.Histogram eight = HeapHistogramCommand.parse(JDK8);
    assertThat(eight.rows).hasSize(3);
    assertThat(eight.rows.get(0).name).isEqualTo("[C");
    assertThat(eight.rows.get(0).module).isNull();
    assertThat(eight.rows.get(2).bytes).isEqualTo(501096L);
    assertThat(eight.totalInstances).isEqualTo(46853L);
    assertThat(eight.totalBytes).isEqualTo(3403120L);

    CommandOutput out =
        new HeapHistogramCommand(
                new HeapHistogramCommand.Source() {
                  @Override
                  public String histogram() {
                    return JDK17;
                  }
                })
            .run(Collections.<String, String>emptyMap());
    assertThat(out.contentType()).isEqualTo(CommandOutput.APPLICATION_JSON);
    Map<String, Object> parsed = MiniJson.object(json(out));
    assertThat(parsed).containsEntry("total_instances", 42035L).containsEntry("total_classes", 3L);
    assertThat(parsed).containsEntry("shown", 3L).containsEntry("full_gc", true);
    List<Object> classes = list(parsed.get("classes"));
    Map<String, Object> first = obj(classes.get(0));
    assertThat(first)
        .containsEntry("rank", 1L)
        .containsEntry("instances", 38021L)
        .containsEntry("bytes", 3245192L)
        .containsEntry("name", "[B")
        .containsEntry("module", "java.base@17.0.9");
    assertThat(obj(classes.get(2))).containsEntry("name", "com.example.Order$Line");
  }

  @Test
  @DisplayName("T-AG-082a HEAP_HISTOGRAM keeps the top 100 rows and counts the rest")
  void histogramCap() {
    StringBuilder text = new StringBuilder(" num     #instances         #bytes  class name\n");
    for (int i = 1; i <= 250; i++) {
      text.append("   ").append(i).append(":  ").append(1000 - i).append("  ").append(10_000 - i);
      text.append("  com.example.C").append(i).append('\n');
    }
    HeapHistogramCommand.Histogram h = HeapHistogramCommand.parse(text.toString());
    assertThat(h.rows).hasSize(HeapHistogramCommand.MAX_CLASSES);
    assertThat(h.totalClasses).isEqualTo(250);
    assertThat(h.rows.get(99).name).isEqualTo("com.example.C100");
  }

  @Test
  @DisplayName(
      "T-AG-082a HEAP_HISTOGRAM on this JVM: the HotSpot DiagnosticCommand answers with classes, or"
          + " the command is unsupported with a reason")
  void histogramLive() throws Exception {
    try {
      CommandOutput out = new HeapHistogramCommand().run(Collections.<String, String>emptyMap());
      Map<String, Object> parsed = MiniJson.object(json(out));
      assertThat((Long) parsed.get("shown")).isPositive().isLessThanOrEqualTo(100L);
      assertThat((Long) parsed.get("total_bytes")).isPositive();
    } catch (CommandRejectedException e) {
      assertThat(e.getMessage()).startsWith("unsupported: ");
    }
  }

  // --- GC_RUN ---------------------------------------------------------------------------------

  /** A scripted JVM. */
  static final class FakeJvm implements GcRunCommand.Jvm {
    boolean disabled;
    final AtomicInteger gcs = new AtomicInteger();

    @Override
    public boolean explicitGcDisabled() {
      return disabled;
    }

    @Override
    public long heapUsedBytes() {
      return gcs.get() == 0 ? 900L : 300L;
    }

    @Override
    public long collections() {
      return 10L + gcs.get();
    }

    @Override
    public void gc() {
      gcs.incrementAndGet();
    }
  }

  @Test
  @DisplayName(
      "T-AG-082b GC_RUN runs one explicit GC and reports heap before/after, freed bytes and the"
          + " collections; with -XX:+DisableExplicitGC it is unsupported and nothing runs")
  void gcRun() throws Exception {
    FakeJvm jvm = new FakeJvm();
    Map<String, Object> parsed =
        MiniJson.object(json(new GcRunCommand(jvm).run(Collections.<String, String>emptyMap())));
    assertThat(jvm.gcs.get()).isEqualTo(1);
    assertThat(parsed)
        .containsEntry("heap_used_before_bytes", 900L)
        .containsEntry("heap_used_after_bytes", 300L)
        .containsEntry("heap_freed_bytes", 600L)
        .containsEntry("collections", 1L)
        .containsKey("duration_ms");

    FakeJvm disabled = new FakeJvm();
    disabled.disabled = true;
    assertThatThrownBy(() -> new GcRunCommand(disabled).run(Collections.<String, String>emptyMap()))
        .isInstanceOf(CommandRejectedException.class)
        .hasMessage("unsupported: " + GcRunCommand.DISABLED);
    assertThat(disabled.gcs.get()).isZero();
  }

  @Test
  @DisplayName("T-AG-082b GC_RUN on this JVM reports a heap and the collections it counted")
  void gcRunLive() throws Exception {
    GcRunCommand.PlatformJvm jvm = new GcRunCommand.PlatformJvm();
    if (jvm.explicitGcDisabled()) {
      return;
    }
    Map<String, Object> parsed =
        MiniJson.object(json(new GcRunCommand().run(Collections.<String, String>emptyMap())));
    assertThat((Long) parsed.get("heap_used_after_bytes")).isPositive();
    assertThat((Long) parsed.get("collections")).isGreaterThanOrEqualTo(0L);
  }

  // --- LOADED_CLASSES -------------------------------------------------------------------------

  private static LoadedClassesCommand loaded(final Class<?>[] classes) {
    return new LoadedClassesCommand(
        new LoadedClassesCommand.Source() {
          @Override
          public Class<?>[] loaded() {
            return classes;
          }
        });
  }

  @Test
  @DisplayName(
      "T-AG-082c LOADED_CLASSES counts every loaded class and lists the names under a package"
          + " prefix, sorted, without array classes; an invalid prefix fails the command")
  void loadedClasses() throws Exception {
    Class<?>[] classes = {
      String.class, Integer.class, int[].class, DiagnosticCommandsTest.class, List.class
    };
    Map<String, Object> all =
        MiniJson.object(json(loaded(classes).run(Collections.<String, String>emptyMap())));
    assertThat(all).containsEntry("total", 5L).containsEntry("matched", 4L);
    assertThat(all).containsEntry("truncated", false).containsEntry("prefix", null);
    assertThat(list(all.get("classes")))
        .containsExactly(
            "io.argos.agent.core.command.DiagnosticCommandsTest",
            "java.lang.Integer",
            "java.lang.String",
            "java.util.List");

    Map<String, String> args = new HashMap<String, String>();
    args.put(LoadedClassesCommand.PREFIX_ARG, "java.lang.");
    Map<String, Object> filtered = MiniJson.object(json(loaded(classes).run(args)));
    assertThat(filtered).containsEntry("prefix", "java.lang.").containsEntry("matched", 2L);
    assertThat(list(filtered.get("classes")))
        .containsExactly("java.lang.Integer", "java.lang.String");

    args.put(LoadedClassesCommand.PREFIX_ARG, "java/lang;");
    assertThatThrownBy(() -> loaded(classes).run(args))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  @DisplayName(
      "T-AG-082c LOADED_CLASSES lists at most 5,000 names (truncated); without instrumentation it"
          + " is unsupported")
  void loadedClassesCap() throws Exception {
    Class<?>[] many = new Class<?>[6_000];
    java.util.Arrays.fill(many, String.class);
    CommandOutput out = loaded(many).run(Collections.<String, String>emptyMap());
    assertThat(out.truncated()).isTrue();
    Map<String, Object> parsed = MiniJson.object(json(out));
    assertThat(parsed).containsEntry("matched", 6_000L).containsEntry("shown", 5_000L);
    assertThat(list(parsed.get("classes"))).hasSize(LoadedClassesCommand.MAX_NAMES);

    assertThatThrownBy(
            () ->
                new LoadedClassesCommand((java.lang.instrument.Instrumentation) null)
                    .run(Collections.<String, String>emptyMap()))
        .isInstanceOf(CommandRejectedException.class)
        .hasMessage("unsupported: " + LoadedClassesCommand.NO_INSTRUMENTATION);
  }

  // --- dispatcher: REJECTED and cooldowns -----------------------------------------------------

  /** Collects what the dispatcher answers. */
  static final class Sink implements RemoteDispatcher.ResultSink {
    final List<AgentMessage> messages = new CopyOnWriteArrayList<AgentMessage>();

    @Override
    public void send(AgentMessage message) {
      messages.add(message);
    }

    CommandResult only() {
      assertThat(messages).hasSize(1);
      return messages.get(0).getCommandResult();
    }
  }

  private static Command command(String id, CommandType type) {
    return Command.newBuilder().setCommandId(id).setType(type).setTtlS(600).build();
  }

  @Test
  @DisplayName(
      "T-AG-082d an unsupported JVM answers REJECTED with the unsupported reason and does not start"
          + " the cooldown; HEAP_HISTOGRAM and GC_RUN cool down 600 s, LOADED_CLASSES 5 s")
  void rejectedAndCooldowns() {
    final boolean[] supported = {false};
    EnumMap<CommandType, CommandHandler> handlers =
        new EnumMap<CommandType, CommandHandler>(CommandType.class);
    CommandHandler handler =
        new CommandHandler() {
          @Override
          public CommandOutput run(Map<String, String> args) throws Exception {
            if (!supported[0]) {
              throw CommandRejectedException.unsupported("not here");
            }
            return CommandOutput.json("{}".getBytes(StandardCharsets.UTF_8), false);
          }
        };
    handlers.put(CommandType.HEAP_HISTOGRAM, handler);
    handlers.put(CommandType.GC_RUN, handler);
    handlers.put(CommandType.LOADED_CLASSES, handler);
    CommandDispatcher dispatcher = new CommandDispatcher(handlers, null, null, clock, null);

    Sink rejected = new Sink();
    dispatcher.command(command("r", CommandType.HEAP_HISTOGRAM), rejected);
    dispatcher.runPending();
    assertThat(rejected.only().getStatus()).isEqualTo(CommandStatus.REJECTED);
    assertThat(rejected.only().getError()).isEqualTo("unsupported: not here");

    supported[0] = true;
    long[][] expected = {
      {CommandType.HEAP_HISTOGRAM_VALUE, 600},
      {CommandType.GC_RUN_VALUE, 600},
      {CommandType.LOADED_CLASSES_VALUE, 5}
    };
    int id = 0;
    for (long[] row : expected) {
      CommandType type = CommandType.forNumber((int) row[0]);
      Sink first = new Sink();
      dispatcher.command(command("c-" + id++, type), first);
      dispatcher.runPending();
      assertThat(first.only().getStatus())
          .as(type + " first (no cooldown left by REJECTED)")
          .isEqualTo(CommandStatus.OK);
      nanos.addAndGet(TimeUnit.SECONDS.toNanos(row[1]) - 1);
      Sink again = new Sink();
      dispatcher.command(command("c-" + id++, type), again);
      dispatcher.runPending();
      assertThat(again.only().getStatus()).as(type + " within").isEqualTo(CommandStatus.COOLDOWN);
      nanos.addAndGet(1);
      Sink after = new Sink();
      dispatcher.command(command("c-" + id++, type), after);
      dispatcher.runPending();
      assertThat(after.only().getStatus()).as(type + " after").isEqualTo(CommandStatus.OK);
    }
  }

  @Test
  @DisplayName(
      "T-AG-082d the handlers of the three diagnostic commands are installed with the others")
  void installed() {
    Map<CommandType, CommandHandler> handlers = Handlers.create(CommandEnv.builder().build());
    assertThat(handlers)
        .containsKeys(CommandType.HEAP_HISTOGRAM, CommandType.GC_RUN, CommandType.LOADED_CLASSES);
  }
}

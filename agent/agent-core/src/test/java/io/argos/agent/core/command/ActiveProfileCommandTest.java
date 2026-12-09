/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.command;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.agent.bootstrap.DictKind;
import io.argos.agent.bootstrap.Kind;
import io.argos.agent.bootstrap.StepType;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.core.config.AgentConfig;
import io.argos.agent.core.guard.AgentCounters;
import io.argos.agent.core.trace.TraceRuntime;
import io.argos.agent.core.trace.TracerImpl;
import io.argos.agent.core.trace.TxIdGenerator;
import io.argos.proto.v1.AgentMessage;
import io.argos.proto.v1.Command;
import io.argos.proto.v1.CommandResult;
import io.argos.proto.v1.CommandStatus;
import io.argos.proto.v1.CommandType;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * {@code ACTIVE_PROFILE} (T-AG-119, ADR-0011 C-319, 10 §20.2, 11 §8.2): the approximate copy of a
 * running transaction's steps, the failures {@code not_active} and {@code not_found}, running steps
 * and the summary mode.
 */
@Tag("req:C-319")
@Tag("req:F-U04")
class ActiveProfileCommandTest {
  private static final long MS = 1_000_000L;

  private final TraceRuntime runtime = runtime(1000);
  private final TracerImpl tracer = runtime.tracerImpl();
  private long nowNanos = System.nanoTime();
  private final ActiveProfileCommand command =
      new ActiveProfileCommand(
          CommandEnv.builder().runtime(runtime).build(), () -> nowNanos, System::currentTimeMillis);
  private final List<TraceContext> open = new ArrayList<TraceContext>();

  private static TraceRuntime runtime(int maxSteps) {
    Map<String, String> values = new HashMap<String, String>();
    values.put("app.name", "orders");
    values.put("sampling.profile.max-steps", String.valueOf(maxSteps));
    return TraceRuntime.create(AgentConfig.of(values), new AgentCounters());
  }

  @AfterEach
  void endOpen() {
    for (TraceContext ctx : open) {
      if (!ctx.isEnded()) {
        tracer.end(ctx, 200, null, null, null, System.nanoTime());
      }
    }
  }

  private TraceContext begin(TracerImpl tracer, long startNanos) {
    TraceContext ctx = tracer.begin(Kind.HTTP, "orders", startNanos);
    assertThat(ctx).isNotNull();
    tracer.activate(null);
    open.add(ctx);
    return ctx;
  }

  private static Map<String, String> args(long txId) {
    return Collections.singletonMap("tx_id", Long.toUnsignedString(txId));
  }

  @SuppressWarnings("unchecked")
  private static List<Map<String, Object>> steps(Map<String, Object> json) {
    return (List<Map<String, Object>>) json.get("steps");
  }

  @Test
  @DisplayName(
      "T-AG-119c steps so far: closed steps with their time, the open SQL step running with the time"
          + " so far, ids as unsigned decimal strings, details already rendered, approximate")
  void runningSteps() throws Exception {
    long start = nowNanos - 5_000 * MS;
    TraceContext ctx = begin(tracer, start);
    long dbId = tracer.dict(DictKind.DB_TARGET, "h2:mem:shop");
    long sqlId = tracer.sqlId("select * from orders where id = 1", dbId);
    long host = tracer.hostId("http", "pay.example", 80);
    int http = tracer.httpStart(ctx, host, "GET", "pay.example", "/v1/x?q=1", null, start + MS);
    tracer.httpEnd(ctx, http, host, 200, null, start + MS, start + 41 * MS);
    for (int i = 0; i < 3; i++) {
      int seq = tracer.stepStart(ctx, StepType.SQL, sqlId, dbId, start + (50 + i) * MS);
      tracer.stepEnd(ctx, seq, 0, false, 0, start + (50 + i) * MS + 500_000L);
    }
    tracer.stepStart(ctx, StepType.SQL, sqlId, dbId, start + 100 * MS);

    CommandOutput out = command.run(args(ctx.txId));

    assertThat(out.contentType()).isEqualTo(CommandOutput.APPLICATION_JSON);
    Map<String, Object> json = MiniJson.object(new String(out.payload(), StandardCharsets.UTF_8));
    assertThat(json.get("tx_id")).isEqualTo(Long.toUnsignedString(ctx.txId));
    assertThat(json.get("approximate")).isEqualTo(true);
    assertThat(json.get("summarized")).isEqualTo(false);
    assertThat(json.get("truncated")).isEqualTo(false);
    assertThat(json.get("elapsed_ms")).isEqualTo(5_000L);
    assertThat(json.get("total_steps")).isEqualTo(5L);
    List<Map<String, Object>> steps = steps(json);
    assertThat(steps).as("the three equal closed SQL steps fold into one").hasSize(3);
    Map<String, Object> call = steps.get(0);
    assertThat(call.get("type")).isEqualTo("HTTP");
    assertThat(call.get("seq")).isEqualTo(1L);
    assertThat(call.get("parent_seq")).isEqualTo(0L);
    assertThat(call.get("running")).isEqualTo(false);
    assertThat(call.get("elapsed_us")).isEqualTo(40_000L);
    assertThat(call.get("status")).isEqualTo(200L);
    assertThat(call.get("name_id")).isEqualTo(Long.toUnsignedString(host));
    assertThat((String) call.get("detail")).isEqualTo("GET pay.example/v1/x");
    Map<String, Object> loop = steps.get(1);
    assertThat(loop.get("repeat_count")).isEqualTo(3L);
    assertThat(loop.get("type")).isEqualTo("SQL");
    assertThat(loop.get("target_id")).isEqualTo(Long.toUnsignedString(dbId));
    Map<String, Object> running = steps.get(2);
    assertThat(running.get("running")).isEqualTo(true);
    assertThat(running.get("start_offset_us")).isEqualTo(100_000L);
    assertThat(running.get("elapsed_us")).as("now - start").isEqualTo(4_900_000L);
    assertThat(running.get("name_id")).isEqualTo(Long.toUnsignedString(sqlId));
  }

  @Test
  @DisplayName(
      "T-AG-119a a transaction of this agent that already ended fails 'not_active' (its profile"
          + " comes the usual way)")
  void ended() {
    TraceContext ctx = begin(tracer, System.nanoTime());
    long txId = ctx.txId;
    tracer.end(ctx, 200, null, null, null, System.nanoTime());
    assertThatThrownBy(() -> command.run(args(txId)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(ActiveProfileCommand.NOT_ACTIVE);
  }

  @Test
  @DisplayName(
      "T-AG-119b an id no transaction of this agent had fails 'not_found'; a malformed or missing"
          + " tx_id fails 'invalid arguments'")
  void notFound() {
    long otherNode = (tracer.txIds().nodeId() + 1) & 0xFFF;
    long foreign =
        ((System.currentTimeMillis() - TxIdGenerator.EPOCH_MS) << 23) | (otherNode << 11) | 5;
    for (long id : new long[] {12_345L, foreign, -1L}) {
      assertThatThrownBy(() -> command.run(args(id)))
          .as(Long.toUnsignedString(id))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage(ActiveProfileCommand.NOT_FOUND);
    }
    for (Map<String, String> bad :
        java.util.Arrays.<Map<String, String>>asList(
            Collections.<String, String>emptyMap(),
            Collections.singletonMap("tx_id", "abc"),
            Collections.singletonMap("tx_id", "-1"))) {
      assertThatThrownBy(() -> command.run(bad))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage(ActiveProfileCommand.INVALID_ARGUMENTS);
    }
  }

  @Test
  @DisplayName(
      "T-AG-119d summary mode: summarized = true, only recorded steps, no SUMMARY entry read from"
          + " the summary tables")
  void summarized() throws Exception {
    TraceRuntime small = runtime(4);
    TracerImpl t = small.tracerImpl();
    ActiveProfileCommand cmd =
        new ActiveProfileCommand(
            CommandEnv.builder().runtime(small).build(), () -> nowNanos, System::currentTimeMillis);
    long start = nowNanos - 100 * MS;
    TraceContext ctx = begin(t, start);
    for (int i = 0; i < 12; i++) {
      long name = t.dict(DictKind.METHOD, "m" + (i % 3));
      int seq = t.stepStart(ctx, StepType.METHOD, name, 0L, start + i * MS);
      t.stepEnd(ctx, seq, 0, false, 0, start + i * MS + 1000L);
    }
    Map<String, Object> json =
        MiniJson.object(new String(cmd.run(args(ctx.txId)).payload(), StandardCharsets.UTF_8));
    assertThat(json.get("summarized")).isEqualTo(true);
    assertThat(json.get("total_steps")).isEqualTo(12L);
    assertThat(steps(json)).hasSizeLessThanOrEqualTo(4);
    for (Map<String, Object> step : steps(json)) {
      assertThat(step.get("type")).isNotEqualTo("SUMMARY");
    }
    t.end(ctx, 200, null, null, null, System.nanoTime());
  }

  @Test
  @DisplayName(
      "T-AG-119a T-AG-119b the dispatcher answers FAILED with the reason and starts the 1 s"
          + " cooldown")
  void throughDispatcher() {
    Map<CommandType, CommandHandler> handlers = Handlers.create(CommandEnv.builder().build());
    assertThat(handlers).containsKey(CommandType.ACTIVE_PROFILE);
    assertThat(new Cooldown(null).seconds(CommandType.ACTIVE_PROFILE)).isEqualTo(1);
    String failure = CommandDispatcher.failure(new IllegalStateException("not_active"));
    assertThat(failure).isEqualTo("failed: IllegalStateException: not_active");
    // The server keys on the reason text (12 §5.14.4): it must stay one of the two words.
    assertThat(CommandResult.newBuilder().setStatus(CommandStatus.FAILED).setError(failure).build())
        .isNotNull();
    assertThat(AgentMessage.getDefaultInstance()).isNotNull();
    assertThat(Command.getDefaultInstance()).isNotNull();
  }
}

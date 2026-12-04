/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.redislettuce;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.example.redis.LettuceFixture;
import io.argos.agent.bootstrap.FailureKind;
import io.argos.agent.bootstrap.StepType;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.core.trace.StepBuffer;
import io.argos.agent.core.trace.Transaction;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * T-AG-081a~c (unit part, ADR-0010 C-279 A (1)): Lettuce commands against a local RESP server
 * (Lettuce 6.1.10 in {@code test}, 7.5.2 in {@code testModern}) with the real tracer.
 */
@Tag("req:F-A16")
@Timeout(60)
class LettuceAdviceTest extends LettuceTestSupport {
  private static RespServer server;
  private static Object[] handle;
  private static Object[] shortTimeout;

  /**
   * Connects once, after the first test's tracer is installed: the connection's host id is taken
   * from the tracer when the connection opens (the dictionary is shared by every test).
   */
  @BeforeEach
  void connect() throws Exception {
    if (handle == null) {
      server = RespServer.start();
      handle = LettuceFixture.connect("127.0.0.1", server.port(), 10_000);
      shortTimeout = LettuceFixture.connect("127.0.0.1", server.port(), 300);
    }
  }

  @AfterAll
  static void stopServer() throws Exception {
    if (handle != null) {
      LettuceFixture.close(handle);
    }
    if (shortTimeout != null) {
      LettuceFixture.close(shortTimeout);
    }
    if (server != null) {
      server.close();
    }
  }

  private String host() {
    return "redis://127.0.0.1:" + server.port();
  }

  @Test
  @DisplayName(
      "T-AG-081a: synchronous SET and GET are two external-call (HTTP) steps on redis://host:port"
          + " with the command name as operation, counted as external calls; no value is kept")
  void syncCommands() {
    TraceContext ctx = beginHttp("/redis");
    assertThat(LettuceFixture.set(handle, "order:7", "secret-value-7")).isEqualTo("OK");
    assertThat(LettuceFixture.get(handle, "order:7")).isEqualTo("secret-value-7");
    Transaction tx = end(ctx);

    List<Integer> calls = stepsOf(tx, StepType.HTTP);
    assertThat(calls).hasSize(2);
    StepBuffer steps = tx.steps();
    assertThat(steps.detail(calls.get(0))).isEqualTo("SET");
    assertThat(steps.detail(calls.get(1))).isEqualTo("GET");
    for (int seq : calls) {
      assertThat(dictionary.text(steps.nameId(seq))).isEqualTo(host());
      assertThat(steps.error(seq)).isFalse();
      assertThat(steps.failure(seq)).isEqualTo(FailureKind.NONE);
    }
    assertThat(ctx.extCount).isEqualTo(2);
  }

  @Test
  @DisplayName(
      "T-AG-081a: a command of the asynchronous API completes on Lettuce's I/O thread and closes"
          + " its step there")
  void asyncCommand() throws Exception {
    LettuceFixture.set(handle, "async:1", "v");
    TraceContext ctx = beginHttp("/redis-async");
    assertThat(LettuceFixture.getAsync(handle, "async:1")).isEqualTo("v");
    Transaction tx = end(ctx);

    List<Integer> calls = stepsOf(tx, StepType.HTTP);
    assertThat(calls).hasSize(1);
    assertThat(tx.steps().detail(calls.get(0))).isEqualTo("GET");
    assertThat(tx.steps().elapsedNanos(calls.get(0))).isPositive();
    assertThat(ctx.extCount).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "T-AG-081b: redis.capture-key adds the first key name to the operation, never the value;"
          + " off by default")
  void captureKey() {
    TraceContext off = beginHttp("/redis-off");
    LettuceFixture.set(handle, "user:42", "secret-value-42");
    Transaction plain = end(off);
    assertThat(plain.steps().detail(stepsOf(plain, StepType.HTTP).get(0))).isEqualTo("SET");

    tracer.setRedisCaptureKey(true);
    TraceContext ctx = beginHttp("/redis-key");
    LettuceFixture.set(handle, "user:42", "secret-value-42");
    LettuceFixture.get(handle, "user:42");
    Transaction tx = end(ctx);

    List<Integer> calls = stepsOf(tx, StepType.HTTP);
    assertThat(tx.steps().detail(calls.get(0))).isEqualTo("SET user:42");
    assertThat(tx.steps().detail(calls.get(1))).isEqualTo("GET user:42");
    for (int seq = 0; seq < tx.steps().size(); seq++) {
      assertThat(String.valueOf(tx.steps().detail(seq))).doesNotContain("secret-value");
    }
  }

  @Test
  @DisplayName(
      "T-AG-081c: an error reply fails the step (OTHER) and reaches the application unchanged")
  void errorReply() {
    TraceContext ctx = beginHttp("/redis-error");
    Throwable thrown = catchThrowable(() -> LettuceFixture.get(handle, "wrongtype"));
    Transaction tx = end(ctx);

    assertThat(thrown).isNotNull();
    assertThat(thrown.getClass().getName()).startsWith("io.lettuce.core.");
    assertThat(thrown.getMessage()).contains("WRONGTYPE");
    int seq = stepsOf(tx, StepType.HTTP).get(0);
    assertThat(tx.steps().error(seq)).isTrue();
    assertThat(tx.steps().failure(seq)).isEqualTo(FailureKind.OTHER);
  }

  @Test
  @DisplayName(
      "T-AG-081c: a synchronous call whose timeout passes is a TIMEOUT step; the application gets"
          + " Lettuce's timeout exception")
  void timeout() {
    TraceContext ctx = beginHttp("/redis-timeout");
    Throwable thrown = catchThrowable(() -> LettuceFixture.get(shortTimeout, "slow"));
    Transaction tx = end(ctx);

    assertThat(thrown).isNotNull();
    assertThat(thrown.getClass().getSimpleName()).isEqualTo("RedisCommandTimeoutException");
    int seq = stepsOf(tx, StepType.HTTP).get(0);
    assertThat(tx.steps().error(seq)).isTrue();
    assertThat(tx.steps().failure(seq)).isEqualTo(FailureKind.TIMEOUT);
  }

  @Test
  @DisplayName("T-AG-081c: outside a transaction a command records nothing")
  void outsideTransaction() {
    int before = ended.size();
    assertThat(LettuceFixture.set(handle, "free", "x")).isEqualTo("OK");
    assertThat(LettuceFixture.get(handle, "free")).isEqualTo("x");
    assertThat(ended).hasSize(before);
    assertThat(tracer.current()).isNull();
  }
}

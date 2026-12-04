/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.redisjedis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.example.jedis.JedisFixture;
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
 * T-AG-081d (unit part, ADR-0010 C-279 A (1)): Jedis commands against a local RESP server (Jedis
 * 3.8.0 in {@code test}, 7.4.1 in {@code testModern}) with the real tracer.
 */
@Tag("req:F-A16")
@Timeout(60)
class JedisAdviceTest extends JedisTestSupport {
  private static RespServer server;
  private static Object jedis;
  private static Object shortTimeout;

  @BeforeEach
  void connect() throws Exception {
    if (server == null) {
      server = RespServer.start();
      jedis = JedisFixture.connect("127.0.0.1", server.port(), 10_000);
      shortTimeout = JedisFixture.connect("127.0.0.1", server.port(), 300);
      // Connect outside a transaction (the handshake of a new connection is not the test's).
      JedisFixture.set(jedis, "warm", "up");
      JedisFixture.set(shortTimeout, "warm", "up");
    }
  }

  @AfterAll
  static void stop() throws Exception {
    if (jedis != null) {
      JedisFixture.close(jedis);
      JedisFixture.close(shortTimeout);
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
      "T-AG-081d: SET and GET are two external-call (HTTP) steps on redis://host:port from send"
          + " to reply, operation = command name, counted as external calls; no value is kept")
  void commands() {
    TraceContext ctx = beginHttp("/jedis");
    assertThat(JedisFixture.set(jedis, "order:9", "secret-value-9")).isEqualTo("OK");
    assertThat(JedisFixture.get(jedis, "order:9")).isEqualTo("secret-value-9");
    Transaction tx = end(ctx);

    List<Integer> calls = stepsOf(tx, StepType.HTTP);
    assertThat(calls).hasSize(2);
    StepBuffer steps = tx.steps();
    assertThat(steps.detail(calls.get(0))).isEqualTo("SET");
    assertThat(steps.detail(calls.get(1))).isEqualTo("GET");
    for (int seq : calls) {
      assertThat(dictionary.text(steps.nameId(seq))).isEqualTo(host());
      assertThat(steps.failure(seq)).isEqualTo(FailureKind.NONE);
      assertThat(String.valueOf(steps.detail(seq))).doesNotContain("secret-value");
    }
    assertThat(ctx.extCount).isEqualTo(2);
  }

  @Test
  @DisplayName(
      "T-AG-081d: a pipeline records every command; the replies of the pipeline close them")
  void pipeline() {
    TraceContext ctx = beginHttp("/jedis-pipeline");
    List<Object> replies = JedisFixture.pipeline(jedis, "p:1", "v1");
    Transaction tx = end(ctx);

    assertThat(replies).hasSize(2);
    List<Integer> calls = stepsOf(tx, StepType.HTTP);
    assertThat(calls).hasSize(2);
    assertThat(tx.steps().detail(calls.get(0))).isEqualTo("SET");
    assertThat(tx.steps().detail(calls.get(1))).isEqualTo("GET");
    assertThat(ctx.extCount).isEqualTo(2);
  }

  @Test
  @DisplayName(
      "T-AG-081d: an error reply fails the step (OTHER), a read timeout is TIMEOUT; the"
          + " exceptions reach the application unchanged")
  void failures() {
    TraceContext ctx = beginHttp("/jedis-error");
    Throwable error = catchThrowable(() -> JedisFixture.get(jedis, "wrongtype"));
    Throwable timeout = catchThrowable(() -> JedisFixture.get(shortTimeout, "slow"));
    Transaction tx = end(ctx);

    assertThat(error).isNotNull();
    assertThat(error.getClass().getSimpleName()).isEqualTo("JedisDataException");
    assertThat(timeout).isNotNull();
    assertThat(timeout.getClass().getSimpleName()).isEqualTo("JedisConnectionException");
    List<Integer> calls = stepsOf(tx, StepType.HTTP);
    assertThat(calls).hasSize(2);
    assertThat(tx.steps().failure(calls.get(0))).isEqualTo(FailureKind.OTHER);
    assertThat(tx.steps().failure(calls.get(1))).isEqualTo(FailureKind.TIMEOUT);
  }

  @Test
  @DisplayName("T-AG-081d: outside a transaction a command records nothing")
  void outsideTransaction() {
    int before = ended.size();
    assertThat(JedisFixture.set(jedis, "free", "x")).isEqualTo("OK");
    assertThat(JedisFixture.get(jedis, "free")).isEqualTo("x");
    assertThat(ended).hasSize(before);
  }
}

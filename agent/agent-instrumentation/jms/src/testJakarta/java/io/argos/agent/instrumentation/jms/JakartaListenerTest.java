/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.jms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.example.jms.JakartaFixtures;
import io.argos.agent.bootstrap.Kind;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.core.trace.Transaction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * T-AG-081g (unit part, jakarta, ADR-0010 C-279 A (3)): jakarta JMS listeners and Spring JMS 6.2
 * ({@code testJakarta}) and 7.0 ({@code testSpring7}) {@code @JmsListener} adapter called as a
 * container calls them, with the real tracer.
 */
@Tag("req:F-A16")
@Timeout(60)
class JakartaListenerTest extends JmsTestSupport {
  static final String INCOMING = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";

  @BeforeEach
  void reset() {
    JakartaFixtures.seen = null;
    JakartaFixtures.INVOCATIONS.set(0);
    JakartaFixtures.payload = null;
  }

  @Test
  @DisplayName(
      "T-AG-081g: one MessageListener.onMessage is one MESSAGE transaction 'jms:<queue>' (fixed,"
          + " status 0) that adopts the message's traceparent property")
  void plainListener() {
    int before = ended.size();
    JakartaFixtures.plain("queue:orders.queue", "hello", "traceparent", INCOMING);

    TraceContext seen = JakartaFixtures.seen;
    assertThat(seen).isNotNull();
    assertThat(seen.kind).isEqualTo(Kind.MESSAGE);
    assertThat(seen.serviceName).isEqualTo("jms:orders.queue");
    assertThat(seen.serviceFixed).isTrue();
    assertThat(String.format("%016x%016x", seen.traceIdHi, seen.traceIdLo))
        .isEqualTo("0af7651916cd43dd8448eb211c80319c");
    assertThat(seen.parentSpanId).isEqualTo(Long.parseUnsignedLong("b7ad6b7169203331", 16));
    assertThat(ended).hasSize(before + 1);
    Transaction tx = ended.get(ended.size() - 1);
    assertThat(tx.context().status).isZero();
    assertThat(tx.context().error).isFalse();
    assertThat(tracer.current()).isNull();
  }

  @Test
  @DisplayName(
      "T-AG-081g: Spring's @JmsListener adapter (onMessage(message, session), and its plain"
          + " onMessage delegating to it) is one transaction 'jms:<topic>'; a message without a"
          + " traceparent starts a new trace")
  void annotatedListener() throws Exception {
    int before = ended.size();
    JakartaFixtures.annotated("topic:prices", "p-1", false);
    JakartaFixtures.annotated("topic:prices", "p-2", true);

    assertThat(JakartaFixtures.INVOCATIONS.get()).isEqualTo(2);
    assertThat(JakartaFixtures.payload).isEqualTo("p-2");
    assertThat(ended).hasSize(before + 2);
    for (Transaction tx : ended.subList(before, before + 2)) {
      assertThat(tx.context().serviceName).isEqualTo("jms:prices");
      assertThat(tx.context().parentSpanId).isZero();
    }
  }

  @Test
  @DisplayName(
      "T-AG-081g: a listener exception marks the transaction as an error and reaches the"
          + " container unchanged; inside another transaction a listener adds nothing; a message"
          + " without a destination is 'jms:unknown'")
  void errorsNestingAndUnknown() {
    Throwable thrown = catchThrowable(() -> JakartaFixtures.plain("queue:q", "boom"));
    assertThat(thrown).isInstanceOf(IllegalStateException.class).hasMessage("listener failed");
    assertThat(ended.get(ended.size() - 1).context().error).isTrue();

    TraceContext http = tracer.begin(Kind.HTTP, "/inline", System.nanoTime());
    int before = ended.size();
    JakartaFixtures.plain("queue:q", "x");
    assertThat(JakartaFixtures.seen).isSameAs(http);
    tracer.end(http, 200, null, null, null, System.nanoTime());
    assertThat(ended).hasSize(before + 1);

    JakartaFixtures.plain(null, "x");
    assertThat(JakartaFixtures.seen.serviceName).isEqualTo("jms:unknown");
  }
}

/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.traces;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-062b: a trace that crosses applications for a user who sees only some of them (ADR-0010
 * C-276, PM decision): the hidden applications' transactions stay for the timing, redacted, their
 * outgoing calls lose host and path, and a hidden root makes the trace 404.
 */
@Tag("req:SEC-50")
class TraceRedactionTest {

  private static final Instant T0 = Instant.parse("2026-12-04T10:00:00Z");

  private static TraceView.Node node(String tx, int app, String parent, long startMs, long ms) {
    return new TraceView.Node(
        tx,
        app,
        "app-" + app,
        "prod",
        "GET /svc-" + app,
        "11",
        app * 10,
        "inst-" + app,
        T0.plusMillis(startMs),
        ms,
        200,
        false,
        "1.0",
        parent,
        parent == null ? null : new TraceView.CallerStep(ms + 5, 5),
        "captured",
        false);
  }

  private static TraceView trace() {
    return new TraceView(
        "0".repeat(31) + "1",
        "t1",
        List.of(
            node("t1", 1, null, 0, 100), node("t2", 2, "t1", 10, 60), node("t3", 1, "t2", 20, 20)),
        List.of(
            new TraceView.ExternalNode("https://pay.example:443", "/charge", 15, 200, false, "t2"),
            new TraceView.ExternalNode("https://cdn.example:443", "/x", 5, 200, false, "t1")),
        List.of(),
        List.of("t1", "t2", "t3"),
        new TraceView.Window(T0.minusSeconds(3600), T0.plusSeconds(3600), "ts_hint"));
  }

  @Test
  @DisplayName(
      "T-SV-062b a hidden application's transactions stay with their timing, without application,"
          + " service, instance or version, restricted true; their outgoing calls lose host and path")
  void hiddenChildIsRedacted() {
    TraceView out = TraceRedaction.redact(trace(), a -> a == 1);
    assertThat(out.nodes()).hasSize(3);
    TraceView.Node hidden = out.nodes().get(1);
    assertThat(hidden.txId()).isEqualTo("t2");
    assertThat(hidden.restricted()).isTrue();
    assertThat(hidden.appId()).isZero();
    assertThat(hidden.instanceId()).isZero();
    assertThat(hidden.app()).isNull();
    assertThat(hidden.env()).isNull();
    assertThat(hidden.service()).isNull();
    assertThat(hidden.serviceId()).isNull();
    assertThat(hidden.instance()).isNull();
    assertThat(hidden.version()).isNull();
    assertThat(hidden.ts()).isEqualTo(T0.plusMillis(10));
    assertThat(hidden.elapsedMs()).isEqualTo(60);
    assertThat(hidden.parentTxId()).isEqualTo("t1");
    assertThat(out.nodes().get(0).restricted()).isFalse();
    assertThat(out.nodes().get(2).app()).isEqualTo("app-1");
    assertThat(out.externalNodes().get(0).host()).isNull();
    assertThat(out.externalNodes().get(0).pathPattern()).isNull();
    assertThat(out.externalNodes().get(0).elapsedMs()).isEqualTo(15);
    assertThat(out.externalNodes().get(1).host()).isEqualTo("https://cdn.example:443");
    assertThat(out.criticalPath()).containsExactly("t1", "t2", "t3");
    assertThat(out.toString()).doesNotContain("app-2", "svc-2", "inst-2", "pay.example");
  }

  @Test
  @DisplayName("T-SV-062b a trace whose root application is hidden is 404 not_found")
  void hiddenRootIsNotFound() {
    assertThatThrownBy(() -> TraceRedaction.redact(trace(), a -> a == 2))
        .isInstanceOfSatisfying(
            ApiException.class, e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.NOT_FOUND));
  }

  @Test
  @DisplayName("T-SV-062b a user who sees every application gets the trace unchanged")
  void everythingVisible() {
    TraceView t = trace();
    assertThat(TraceRedaction.redact(t, a -> true)).isSameAs(t);
  }
}

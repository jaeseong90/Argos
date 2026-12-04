/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.grpc;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-AG-084g: the gRPC code to HTTP status table of ADR-0010 C-281 (3), the error class {@code
 * grpc.<CODE>}, the authority parser and the closed-step detail.
 */
@Tag("req:F-A37")
class GrpcStatusTest {

  @Test
  @DisplayName(
      "T-AG-084g every gRPC code maps to the HTTP status of C-281 (3); only codes of 500 or more"
          + " (UNKNOWN, DEADLINE_EXCEEDED, UNIMPLEMENTED, INTERNAL, UNAVAILABLE, DATA_LOSS) are server"
          + " errors with the error class grpc.<CODE>, 4xx and 499 are not (OpenTelemetry server rule)")
  void statusTable() {
    Map<String, Integer> expected = new LinkedHashMap<String, Integer>();
    expected.put("OK", 200);
    expected.put("CANCELLED", 499);
    expected.put("UNKNOWN", 500);
    expected.put("INVALID_ARGUMENT", 400);
    expected.put("DEADLINE_EXCEEDED", 504);
    expected.put("NOT_FOUND", 404);
    expected.put("ALREADY_EXISTS", 409);
    expected.put("PERMISSION_DENIED", 403);
    expected.put("RESOURCE_EXHAUSTED", 429);
    expected.put("FAILED_PRECONDITION", 400);
    expected.put("ABORTED", 409);
    expected.put("OUT_OF_RANGE", 400);
    expected.put("UNIMPLEMENTED", 501);
    expected.put("INTERNAL", 500);
    expected.put("UNAVAILABLE", 503);
    expected.put("DATA_LOSS", 500);
    expected.put("UNAUTHENTICATED", 401);
    assertThat(expected).hasSize(17);
    for (Map.Entry<String, Integer> code : expected.entrySet()) {
      assertThat(GrpcStatusHelper.httpStatus(code.getKey()))
          .as(code.getKey())
          .isEqualTo(code.getValue());
      boolean serverError = code.getValue() >= 500;
      assertThat(GrpcStatusHelper.serverError(code.getKey()))
          .as(code.getKey())
          .isEqualTo(serverError);
      assertThat(GrpcStatusHelper.errorClass(code.getKey()))
          .as(code.getKey())
          .isEqualTo(serverError ? "grpc." + code.getKey() : null);
    }
    assertThat(expected.entrySet().stream().filter(e -> e.getValue() >= 500).map(Map.Entry::getKey))
        .containsExactlyInAnyOrder(
            "UNKNOWN",
            "DEADLINE_EXCEEDED",
            "UNIMPLEMENTED",
            "INTERNAL",
            "UNAVAILABLE",
            "DATA_LOSS");
    assertThat(GrpcStatusHelper.httpStatus(null)).isEqualTo(500);
    assertThat(GrpcStatusHelper.httpStatus("SOMETHING_NEW")).isEqualTo(500);
  }

  @Test
  @DisplayName("T-AG-084g authority: host:port, [v6]:port, host only, user info dropped")
  void authority() {
    assertThat(GrpcStatusHelper.hostPort("orders.internal:50051"))
        .containsExactly("orders.internal", "50051");
    assertThat(GrpcStatusHelper.hostPort("[::1]:9090")).containsExactly("::1", "9090");
    assertThat(GrpcStatusHelper.hostPort("orders")).containsExactly("orders", null);
    assertThat(GrpcStatusHelper.hostPort("user@orders:443")).containsExactly("orders", "443");
    assertThat(GrpcStatusHelper.hostPort("orders:x")).containsExactly("orders:x", null);
    assertThat(GrpcStatusHelper.hostPort("")).isNull();
    assertThat(GrpcStatusHelper.hostPort(null)).isNull();
  }

  @Test
  @DisplayName(
      "T-AG-084g closed step detail: unchanged for an OK unary call, code and message counts otherwise")
  void closedDetail() {
    assertThat(GrpcStatusHelper.closedDetail("demo.Greeter/SayHello", "OK", false, 1, 1))
        .isEqualTo("demo.Greeter/SayHello");
    assertThat(GrpcStatusHelper.closedDetail("demo.Greeter/SayHello", "UNAVAILABLE", false, 1, 0))
        .isEqualTo("demo.Greeter/SayHello UNAVAILABLE");
    assertThat(GrpcStatusHelper.closedDetail("demo.Greeter/StreamHellos", "OK", true, 1, 5))
        .isEqualTo("demo.Greeter/StreamHellos (sent 1, received 5)");
    assertThat(GrpcStatusHelper.closedDetail("demo.Greeter/Collect", "CANCELLED", true, 3, 0))
        .isEqualTo("demo.Greeter/Collect CANCELLED (sent 3, received 0)");
    assertThat(GrpcStatusHelper.method(null)).isEqualTo("unknown");
    StringBuilder longName = new StringBuilder();
    for (int i = 0; i < 600; i++) {
      longName.append('x');
    }
    assertThat(GrpcStatusHelper.method(longName.toString())).hasSize(512);
  }
}

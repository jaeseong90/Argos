/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.realtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorBody;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.xlog.XlogFields;
import io.argos.server.ingest.api.XlogPoint;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The XLog depth columns (ADR-0011 C-331 (2)): the {@code fields} names of the REST query and the
 * WebSocket {@code xlog} subscription, the extra push columns, and the {@code pulse} parameters
 * (C-329 (4)).
 */
@Tag("req:C-331")
class XlogDepthTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  @Test
  @DisplayName(
      "T-API-370 fields takes the six column names as a comma list or repeated, case-insensitive"
          + " whitespace trimmed; an unknown name is 400 invalid_request fields=unsupported_value")
  void restFieldNames() {
    assertThat(XlogFields.parse(List.of("sql_time_ms, CPU_time_ms", "sql_count")))
        .containsExactlyInAnyOrder(
            XlogFields.SQL_TIME_MS, XlogFields.CPU_TIME_MS, XlogFields.SQL_COUNT);
    assertThat(XlogFields.parse((List<String>) null)).isEmpty();
    assertThat(
            XlogFields.parse(
                List.of("sql_time_ms,ext_time_ms,cpu_time_ms,dbc_wait_ms,sql_count,ext_count")))
        .hasSize(6);
    assertThatThrownBy(() -> XlogFields.parse(List.of("sql_time_ms,user_id")))
        .isInstanceOfSatisfying(
            ApiException.class,
            e -> {
              assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_REQUEST);
              assertThat(e.details())
                  .containsExactly(new ErrorBody.Detail("fields", "unsupported_value"));
            });
  }

  @Test
  @DisplayName(
      "T-SV-536 the WebSocket xlog subscription takes fields (array or comma string, at most 6);"
          + " an unknown name is invalid_params fields: unsupported_value")
  void wsFieldParams() {
    TopicRequest.Xlog x =
        (TopicRequest.Xlog)
            TopicRequest.parse(
                Topic.XLOG, Map.of("app", 3, "fields", List.of("dbc_wait_ms", "ext_count")));
    assertThat(x.fields()).containsExactlyInAnyOrder(XlogFields.DBC_WAIT_MS, XlogFields.EXT_COUNT);
    TopicRequest.Xlog s =
        (TopicRequest.Xlog)
            TopicRequest.parse(Topic.XLOG, Map.of("app", 3, "fields", "sql_time_ms,sql_count"));
    assertThat(s.fields()).containsExactlyInAnyOrder(XlogFields.SQL_TIME_MS, XlogFields.SQL_COUNT);
    assertThat(((TopicRequest.Xlog) TopicRequest.parse(Topic.XLOG, Map.of("app", 3))).fields())
        .isEmpty();
    assertThatThrownBy(
            () -> TopicRequest.parse(Topic.XLOG, Map.of("app", 3, "fields", List.of("bogus"))))
        .isInstanceOfSatisfying(
            InvalidTopicParams.class,
            e -> {
              assertThat(e.param()).isEqualTo("fields");
              assertThat(e.reason()).isEqualTo("unsupported_value");
            });
    assertThatThrownBy(
            () ->
                TopicRequest.parse(
                    Topic.XLOG,
                    Map.of("app", 3, "fields", List.of("a", "b", "c", "d", "e", "f", "g"))))
        .isInstanceOfSatisfying(
            InvalidTopicParams.class, e -> assertThat(e.reason()).isEqualTo("too_many_values"));
  }

  @Test
  @DisplayName(
      "T-SV-537 a push carries only the requested depth columns, aligned with tx_id; cpu_time_ms"
          + " keeps -1 (not measured); without fields the push keeps its earlier shape")
  void pushColumns() {
    BusPoint a =
        new BusPoint(1L, 1_000L, 40, false, 7, 99L, 1, 0, new XlogPoint.Depth(3, 25, 1, 9, 12, 2));
    BusPoint b = new BusPoint(2L, 2_000L, 90, false, 7, 99L, 1, 0, XlogPoint.Depth.NONE);
    JsonNode plain = JSON.readTree(XlogSubscription.columns(List.of(a, b), 3_000));
    for (XlogFields f : XlogFields.values()) {
      assertThat(plain.has(f.wire())).as(f.wire()).isFalse();
    }
    JsonNode with =
        JSON.readTree(
            XlogSubscription.columns(
                List.of(a, b), 3_000, EnumSet.of(XlogFields.SQL_TIME_MS, XlogFields.CPU_TIME_MS)));
    assertThat(with.path("sql_time_ms").size()).isEqualTo(with.path("tx_id").size());
    assertThat(with.path("sql_time_ms").get(0).asInt()).isEqualTo(25);
    assertThat(with.path("cpu_time_ms").get(0).asInt()).isEqualTo(12);
    assertThat(with.path("cpu_time_ms").get(1).asInt()).isEqualTo(-1);
    assertThat(with.has("ext_count")).isFalse();
    assertThat(with.has("sql_count")).isFalse();
  }

  @Test
  @Tag("req:C-329")
  @DisplayName(
      "T-SV-538 the pulse subscription takes 1 to 12 distinct positive application ids;"
          + " empty, more than 12, non-integral or non-positive ids are invalid_params")
  void pulseParams() {
    TopicRequest.Pulse p =
        (TopicRequest.Pulse) TopicRequest.parse(Topic.PULSE, Map.of("apps", List.of(3, 4, 3)));
    assertThat(p.apps()).containsExactly(3, 4);
    assertThat(p.topic()).isEqualTo(Topic.PULSE);
    List<Integer> twelve = List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12);
    assertThat(
            ((TopicRequest.Pulse) TopicRequest.parse(Topic.PULSE, Map.of("apps", twelve))).apps())
        .hasSize(12);
    record Bad(Object apps, String reason) {}
    for (Bad bad :
        List.of(
            new Bad(List.of(), "required"),
            new Bad(List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13), "too_many_values"),
            new Bad(List.of(0), "invalid_value"),
            new Bad(List.of(-3), "invalid_value"),
            new Bad(List.of("x"), "invalid_value"),
            new Bad(3, "invalid_value"))) {
      assertThatThrownBy(() -> TopicRequest.parse(Topic.PULSE, Map.of("apps", bad.apps())))
          .as(String.valueOf(bad.apps()))
          .isInstanceOfSatisfying(
              InvalidTopicParams.class,
              e -> {
                assertThat(e.param()).isEqualTo("apps");
                assertThat(e.reason()).isEqualTo(bad.reason());
              });
    }
    assertThatThrownBy(() -> TopicRequest.parse(Topic.PULSE, Map.of()))
        .isInstanceOf(InvalidTopicParams.class);
    assertThat(Set.of(Topic.values())).contains(Topic.PULSE);
    assertThat(Topic.PULSE.latestOnly()).isFalse();
  }
}

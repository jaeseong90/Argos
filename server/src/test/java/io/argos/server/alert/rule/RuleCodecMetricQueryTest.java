/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.rule;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorBody;
import io.argos.server.metricstore.api.Aggregation;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The {@code metric_query} rule of ADR-0011 C-295 (3) in the rule JSON: the query, its defaults,
 * its canonical form, and every validation error; rules of the other metrics keep their canonical
 * JSON (no {@code query} field).
 */
@Tag("req:F-S06")
@Tag("req:C-292")
class RuleCodecMetricQueryTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  static String rule(String query) {
    return rule("{\"type\":\"metric\"}", query, "");
  }

  static String rule(String target, String query, String extra) {
    return "{\"name\":\"db status\",\"target\":"
        + target
        + ",\"metric\":\"metric_query\",\"condition\":{\"operator\":\">=\",\"warn\":1,"
        + "\"critical\":2}"
        + (query == null ? "" : ",\"query\":" + query)
        + extra
        + "}";
  }

  private static Map<String, String> details(String json) {
    try {
      RuleCodec.parse(JSON.readTree(json));
    } catch (ApiException e) {
      return e.details().stream()
          .collect(Collectors.toMap(ErrorBody.Detail::field, ErrorBody.Detail::reason));
    }
    throw new AssertionError("valid: " + json);
  }

  @Test
  @DisplayName(
      "T-SV-130 a metric_query rule parses with its query (name, filters sorted by key, time and"
          + " space aggregation, group-by in order), defaults window 5m, min_samples 0, and"
          + " round-trips through the canonical stored JSON")
  void parsesAndRoundTrips() {
    RuleSpec r =
        RuleCodec.parse(
            JSON.readTree(
                rule(
                    "{\"name\":\"argos_integration_status\",\"filters\":{\"env\":[\"prod\"],"
                        + "\"db_vendor\":[\"postgresql\",\"mysql\",\"postgresql\"]},"
                        + "\"time_aggregation\":\"last\",\"space_aggregation\":\"max\","
                        + "\"group_by\":[\"db_instance\",\"env\"]}")));
    assertThat(r.metric()).isEqualTo("metric_query");
    assertThat(r.target().type()).isEqualTo(RuleSpec.TargetType.METRIC);
    assertThat(r.target().appId()).isNull();
    assertThat(r.window()).isEqualTo(Duration.ofMinutes(5));
    assertThat(r.minSamples()).isZero();
    RuleSpec.MetricQuerySpec q = r.query();
    assertThat(q.name()).isEqualTo("argos_integration_status");
    assertThat(q.filters().keySet()).containsExactly("db_vendor", "env");
    assertThat(q.filters().get("db_vendor")).containsExactly("postgresql", "mysql");
    assertThat(q.timeAggregation()).isEqualTo(Aggregation.LAST);
    assertThat(q.spaceAggregation()).isEqualTo(Aggregation.MAX);
    assertThat(q.groupBy()).containsExactly("db_instance", "env");
    JsonNode json = RuleCodec.toJson(r);
    assertThat(json.get("query").get("time_aggregation").asString()).isEqualTo("last");
    assertThat(json.get("target").get("type").asString()).isEqualTo("metric");
    assertThat(RuleCodec.parseStored(RuleCodec.toJsonText(r))).isEqualTo(r);
  }

  @Test
  @DisplayName(
      "T-SV-130 query defaults: no filters, avg over time and across series, no group-by (one"
          + " unit); the evaluation field of a response is accepted and ignored")
  void queryDefaults() {
    RuleSpec r =
        RuleCodec.parse(
            JSON.readTree(
                rule(
                    "{\"type\":\"metric\"}",
                    "{\"name\":\"db_connections_used\"}",
                    ",\"evaluation\":{\"state\":\"ok\"}")));
    assertThat(r.query().filters()).isEmpty();
    assertThat(r.query().timeAggregation()).isEqualTo(Aggregation.AVG);
    assertThat(r.query().spaceAggregation()).isEqualTo(Aggregation.AVG);
    assertThat(r.query().groupBy()).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-130 rules of the other metrics keep their canonical JSON: no query field, and a query"
          + " on them is refused (query/not_for_metric)")
  void otherMetricsUnchanged() {
    RuleSpec r = RuleCodec.parse(JSON.readTree(RuleCodecTest.FULL));
    assertThat(r.query()).isNull();
    assertThat(RuleCodec.toJson(r).has("query")).isFalse();
    String withQuery =
        "{\"name\":\"x\",\"target\":{\"app_id\":3,\"type\":\"app\"},\"metric\":\"error_rate\","
            + "\"condition\":{\"operator\":\">\",\"warn\":0.1},\"query\":{\"name\":\"a\"}}";
    assertThat(details(withQuery)).containsEntry("query", "not_for_metric");
  }

  @Test
  @DisplayName(
      "T-SV-130 the target of a metric_query rule: type metric only, no application, no"
          + " environment, no ids, no instance evaluation unit, no evidence capture; another"
          + " metric may not use the metric target")
  void target() {
    String q = "{\"name\":\"m\"}";
    assertThat(details(rule("{\"type\":\"app\",\"app_id\":1}", q, "")))
        .containsEntry("target.type", "not_for_metric");
    assertThat(details(rule("{\"type\":\"metric\",\"app_id\":1}", q, "")))
        .containsEntry("target.app_id", "not_for_target");
    assertThat(details(rule("{\"type\":\"metric\",\"env\":\"prod\"}", q, "")))
        .containsEntry("target.env", "not_for_target");
    assertThat(details(rule("{\"type\":\"metric\",\"ids\":[\"1\"]}", q, "")))
        .containsEntry("target.ids", "not_for_target");
    assertThat(details(rule("{\"type\":\"metric\"}", q, ",\"evaluation_unit\":\"instance\"")))
        .containsEntry("evaluation_unit", "not_for_target");
    assertThat(details(rule("{\"type\":\"metric\"}", q, ",\"on_fire_capture\":\"thread_dump\"")))
        .containsEntry("on_fire_capture", "not_for_target");
    String errorRateOnMetric =
        "{\"name\":\"x\",\"target\":{\"type\":\"metric\"},\"metric\":\"error_rate\","
            + "\"condition\":{\"operator\":\">\",\"warn\":0.1}}";
    assertThat(details(errorRateOnMetric)).containsEntry("target.type", "not_for_metric");
  }

  @Test
  @DisplayName(
      "T-SV-130 window of a metric_query rule: 1m to 24h (it is evaluated every 60 seconds)")
  void window() {
    String q = "{\"name\":\"m\"}";
    assertThat(details(rule("{\"type\":\"metric\"}", q, ",\"window\":\"30s\"")))
        .containsEntry("window", "out_of_range");
    assertThat(details(rule("{\"type\":\"metric\"}", q, ",\"window\":\"25h\"")))
        .containsEntry("window", "out_of_range");
    RuleSpec ok =
        RuleCodec.parse(JSON.readTree(rule("{\"type\":\"metric\"}", q, ",\"window\":\"1m\"")));
    assertThat(ok.window()).isEqualTo(Duration.ofMinutes(1));
  }

  @Test
  @DisplayName(
      "T-SV-130 query validation: required, an object, known fields, metric name pattern, at most"
          + " 20 filter keys of valid names with 1 to 32 values of 1 to 256 characters without"
          + " control characters, the aggregations of their side (no count over time, no last"
          + " across series), at most 4 distinct valid group-by keys outside the built-in labels")
  void queryValidation() {
    assertThat(details(rule(null))).containsEntry("query", "required");
    assertThat(details(rule("[1]"))).containsEntry("query", "invalid");
    assertThat(details(rule("{\"name\":\"m\",\"x\":1}"))).containsEntry("query.x", "unknown_field");
    assertThat(details(rule("{}"))).containsEntry("query.name", "required");
    assertThat(details(rule("{\"name\":\"Bad-Name\"}"))).containsEntry("query.name", "invalid");
    assertThat(details(rule("{\"name\":\"m\",\"filters\":[]}")))
        .containsEntry("query.filters", "invalid");
    StringBuilder many = new StringBuilder("{");
    for (int i = 0; i < 21; i++) {
      many.append(i == 0 ? "" : ",").append("\"k").append(i).append("\":[\"v\"]");
    }
    many.append('}');
    assertThat(details(rule("{\"name\":\"m\",\"filters\":" + many + "}")))
        .containsEntry("query.filters", "too_many");
    assertThat(details(rule("{\"name\":\"m\",\"filters\":{\"Bad\":[\"v\"]}}")))
        .containsEntry("query.filters.Bad", "invalid_key");
    assertThat(details(rule("{\"name\":\"m\",\"filters\":{\"env\":[]}}")))
        .containsEntry("query.filters.env", "invalid_value");
    assertThat(details(rule("{\"name\":\"m\",\"filters\":{\"env\":\"prod\"}}")))
        .containsEntry("query.filters.env", "invalid_value");
    assertThat(details(rule("{\"name\":\"m\",\"filters\":{\"env\":[\"\"]}}")))
        .containsEntry("query.filters.env", "invalid_value");
    assertThat(details(rule("{\"name\":\"m\",\"filters\":{\"env\":[\"a\\u0001b\"]}}")))
        .containsEntry("query.filters.env", "invalid_value");
    assertThat(
            details(rule("{\"name\":\"m\",\"filters\":{\"env\":[\"" + "x".repeat(257) + "\"]}}")))
        .containsEntry("query.filters.env", "invalid_value");
    StringBuilder values = new StringBuilder("[");
    for (int i = 0; i < 33; i++) {
      values.append(i == 0 ? "" : ",").append("\"v").append(i).append('"');
    }
    values.append(']');
    assertThat(details(rule("{\"name\":\"m\",\"filters\":{\"env\":" + values + "}}")))
        .containsEntry("query.filters.env", "invalid_value");
    assertThat(details(rule("{\"name\":\"m\",\"time_aggregation\":\"count\"}")))
        .containsEntry("query.time_aggregation", "invalid");
    assertThat(details(rule("{\"name\":\"m\",\"space_aggregation\":\"last\"}")))
        .containsEntry("query.space_aggregation", "invalid");
    assertThat(details(rule("{\"name\":\"m\",\"time_aggregation\":\"p95\"}")))
        .containsEntry("query.time_aggregation", "invalid");
    assertThat(details(rule("{\"name\":\"m\",\"group_by\":\"db_instance\"}")))
        .containsEntry("query.group_by", "invalid");
    assertThat(details(rule("{\"name\":\"m\",\"group_by\":[\"a\",\"b\",\"c\",\"d\",\"e\"]}")))
        .containsEntry("query.group_by", "too_many");
    assertThat(details(rule("{\"name\":\"m\",\"group_by\":[\"a\",\"a\"]}")))
        .containsEntry("query.group_by", "duplicate");
    assertThat(details(rule("{\"name\":\"m\",\"group_by\":[\"Bad\"]}")))
        .containsEntry("query.group_by", "invalid_key");
    for (String reserved :
        List.of("app", "app_group", "severity", "rule", "metric", "target_type")) {
      assertThat(details(rule("{\"name\":\"m\",\"group_by\":[\"" + reserved + "\"]}")))
          .as(reserved)
          .containsEntry("query.group_by", "reserved_label");
    }
    // env, service, instance and host fill the built-in label of that name: allowed.
    RuleSpec ok =
        RuleCodec.parse(
            JSON.readTree(rule("{\"name\":\"m\",\"group_by\":[\"env\",\"service\",\"host\"]}")));
    assertThat(ok.query().groupBy()).containsExactly("env", "service", "host");
  }

  @Test
  @DisplayName(
      "T-SV-130 a rule label may not repeat a group-by key (the group value is that label):"
          + " labels.<key>/conflicts_with_group_by")
  void labelConflictsWithGroupBy() {
    assertThatThrownBy(
            () ->
                RuleCodec.parse(
                    JSON.readTree(
                        rule(
                            "{\"type\":\"metric\"}",
                            "{\"name\":\"m\",\"group_by\":[\"db_instance\"]}",
                            ",\"labels\":{\"db_instance\":\"x\",\"team_area\":\"dba\"}"))))
        .isInstanceOf(ApiException.class)
        .satisfies(
            e ->
                assertThat(((ApiException) e).details())
                    .extracting(ErrorBody.Detail::field, ErrorBody.Detail::reason)
                    .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(
                            "labels.db_instance", "conflicts_with_group_by")));
  }
}

/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.customdashboard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorBody;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.customdashboard.DashboardDefinitions.Visibility;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * T-API-015c: the input rules of a user-defined dashboard (15 §9.14, ADR-0010 C-266): title,
 * description and visibility, the definition's grid (12 columns, width 2 to 12, height 1 to 4), the
 * closed lists of widget types and data choices, unknown fields, the widget limit and the size
 * limit.
 */
@Tag("req:F-U15")
class DashboardDefinitionsTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  /** A definition with one widget of every type. */
  static final String EVERY_TYPE =
      """
      {"version": 1,
       "variables": {"apps": [3, 5], "env": "prod", "instance": 12},
       "widgets": [
        {"id": "w1", "type": "timeseries", "title": "TPS", "x": 0, "y": 0, "w": 6, "h": 2,
         "options": {"source": "app", "app": "$apps", "series": ["tps", "p95_ms"],
                     "instance": "$instance"}},
        {"id": "w2", "type": "timeseries", "title": "Heap", "x": 6, "y": 0, "w": 6, "h": 2,
         "options": {"source": "instance", "instance": 12,
                     "metrics": ["jvm_memory_used_bytes{area=\\"heap\\"}"]}},
        {"id": "w3", "type": "number", "title": "Error rate", "x": 0, "y": 2, "w": 3, "h": 1,
         "options": {"app": 3, "metric": "error_rate", "warn": 0.05, "critical": 0.15,
                     "direction": "above"}},
        {"id": "w4", "type": "toplist", "title": "", "x": 3, "y": 2, "w": 3, "h": 2,
         "options": {"app": "$apps", "stats": "services", "sort": "p95_ms", "limit": 5}},
        {"id": "w5", "type": "table", "x": 6, "y": 2, "w": 6, "h": 2,
         "options": {"app": 3, "stats": "errors", "sort": "last_seen", "limit": 20}},
        {"id": "w6", "type": "xlog", "x": 0, "y": 4, "w": 6, "h": 3, "options": {"app": "$apps"}},
        {"id": "w7", "type": "active", "x": 6, "y": 4, "w": 3, "h": 3, "options": {"app": 3}},
        {"id": "w8", "type": "alerts", "x": 9, "y": 4, "w": 3, "h": 3, "options": {"app": null}},
        {"id": "w9", "type": "note", "x": 0, "y": 7, "w": 12, "h": 1,
         "options": {"text": "<img src=x onerror=alert(1)>\\nCall the DBA"}}]}
      """;

  private static ObjectNode every() {
    return (ObjectNode) JSON.readTree(EVERY_TYPE);
  }

  private static ObjectNode widget(ObjectNode definition, int index) {
    return (ObjectNode) definition.get("widgets").get(index);
  }

  private static Map<String, String> details(Runnable r) {
    try {
      r.run();
    } catch (ApiException e) {
      assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_REQUEST);
      return e.details().stream()
          .collect(Collectors.toMap(ErrorBody.Detail::field, ErrorBody.Detail::reason));
    }
    throw new AssertionError("expected 400 invalid_request");
  }

  @Test
  @DisplayName(
      "T-API-015c a definition with every widget type, both time series sources and the variables"
          + " passes and is stored as compact JSON (strings kept as given, never interpreted)")
  void everyTypeIsAccepted() {
    String json = DashboardDefinitions.validate(every());
    JsonNode stored = DashboardDefinitions.parseStored(json);
    assertThat(stored).isEqualTo(every());
    assertThat(json).doesNotContain("\n ").contains("<img src=x onerror=alert(1)>");
    assertThat(DashboardDefinitions.widgetCount(stored)).isEqualTo(9);
  }

  @Test
  @DisplayName(
      "T-SV-129d the metric query widget (ADR-0011 C-295 (2)): 1 to 4 queries with a name,"
          + " filters of tag keys to 1 to 32 values, aggregations, at most 4 group-by keys and a"
          + " display; every violation is a detail of its field")
  void metricQueryWidget() {
    String ok =
        """
        {"version": 1, "widgets": [
          {"id": "m1", "type": "metric_query", "title": "Connections", "x": 0, "y": 0, "w": 6,
           "h": 2, "options": {"display": "area", "queries": [
             {"name": "pg_connections", "filters": {"env": ["prod"], "database": ["shop"]},
              "time_aggregation": "max", "space_aggregation": "sum",
              "group_by": ["db_instance"]},
             {"name": "jvm_memory_used_bytes"}]}}]}
        """;
    DashboardDefinitions.validate(JSON.readTree(ok));
    String bad =
        """
        {"version": 1, "widgets": [
          {"id": "m1", "type": "metric_query", "x": 0, "y": 0, "w": 6, "h": 2,
           "options": {"display": "pie", "queries": [
             {"name": "Bad Name", "filters": {"env": []}, "time_aggregation": "count",
              "space_aggregation": "last", "group_by": ["a", "a"], "extra": 1},
             {"filters": {"Bad": ["x"]}, "group_by": ["a", "b", "c", "d", "e"]}]}},
          {"id": "m2", "type": "metric_query", "x": 6, "y": 0, "w": 6, "h": 2,
           "options": {"queries": []}}]}
        """;
    Map<String, String> d = details(() -> DashboardDefinitions.validate(JSON.readTree(bad)));
    String q0 = "definition.widgets[0].options.queries[0]";
    String q1 = "definition.widgets[0].options.queries[1]";
    assertThat(d)
        .containsEntry("definition.widgets[0].options.display", "invalid")
        .containsEntry(q0 + ".name", "invalid_name")
        .containsEntry(q0 + ".filters.env", "required")
        .containsEntry(q0 + ".time_aggregation", "invalid")
        .containsEntry(q0 + ".space_aggregation", "invalid")
        .containsEntry(q0 + ".group_by", "duplicate")
        .containsEntry(q0 + ".extra", "unknown_field")
        .containsEntry(q1 + ".name", "required")
        .containsEntry(q1 + ".filters", "invalid_key")
        .containsEntry(q1 + ".group_by", "too_many")
        .containsEntry("definition.widgets[1].options.queries", "required");
  }

  @Test
  @DisplayName("T-API-015c an empty dashboard (no widgets, no variables) is valid")
  void emptyDashboard() {
    DashboardDefinitions.validate(JSON.readTree("{\"version\":1,\"widgets\":[]}"));
  }

  @Test
  @DisplayName(
      "T-API-015c grid bounds: x 0-11, w 2-12, x + w <= 12, h 1-4, y 0-199; every violation is a"
          + " detail of its field")
  void gridBounds() {
    ObjectNode d = every();
    widget(d, 0).put("x", 12).put("w", 1).put("h", 5).put("y", -1);
    widget(d, 1).put("x", 8).put("w", 6);
    widget(d, 2).put("h", 0).put("y", 200);
    widget(d, 3).put("w", 13);
    widget(d, 4).put("x", 1.5);
    assertThat(details(() -> DashboardDefinitions.validate(d)))
        .containsEntry("definition.widgets[0].x", "out_of_range")
        .containsEntry("definition.widgets[0].w", "out_of_range")
        .containsEntry("definition.widgets[0].h", "out_of_range")
        .containsEntry("definition.widgets[0].y", "out_of_range")
        .containsEntry("definition.widgets[1].w", "outside_grid")
        .containsEntry("definition.widgets[2].h", "out_of_range")
        .containsEntry("definition.widgets[2].y", "out_of_range")
        .containsEntry("definition.widgets[3].w", "out_of_range")
        .containsEntry("definition.widgets[4].x", "not_an_integer");
  }

  @Test
  @DisplayName(
      "T-API-015c unknown fields are refused at every level (definition, variables, widget,"
          + " options), and so are unknown widget types, series, metrics, stats lists and sorts")
  void closedLists() {
    ObjectNode d = every();
    d.put("query", "SELECT 1");
    ((ObjectNode) d.get("variables")).put("service", "x");
    widget(d, 0).put("color", "red");
    ((ObjectNode) widget(d, 0).get("options")).putArray("series").add("cpu").add("rows_read");
    ((ObjectNode) widget(d, 2).get("options")).put("metric", "sum_ms");
    ((ObjectNode) widget(d, 3).get("options")).put("stats", "errors");
    ((ObjectNode) widget(d, 4).get("options")).put("sort", "p95_ms");
    widget(d, 5).put("type", "html");
    ((ObjectNode) widget(d, 6).get("options")).put("expr", "rate(x[5m])");
    assertThat(details(() -> DashboardDefinitions.validate(d)))
        .containsEntry("definition.query", "unknown_field")
        .containsEntry("definition.variables.service", "unknown_field")
        .containsEntry("definition.widgets[0].color", "unknown_field")
        .containsEntry("definition.widgets[0].options.series", "unknown_series")
        .containsEntry("definition.widgets[2].options.metric", "unknown_metric")
        .containsEntry("definition.widgets[3].options.stats", "invalid")
        .containsEntry("definition.widgets[4].options.sort", "unsupported_sort")
        .containsEntry("definition.widgets[5].type", "unknown_type")
        .containsEntry("definition.widgets[6].options.expr", "unknown_field");
  }

  @Test
  @DisplayName(
      "T-API-015c time series sources: app needs app and 1-4 series, instance needs instance and"
          + " 1-8 metric names; the other source's fields are refused")
  void timeSeriesSources() {
    ObjectNode d = every();
    ObjectNode app = (ObjectNode) widget(d, 0).get("options");
    app.putArray("metrics").add("x");
    ArrayNode series = app.putArray("series");
    for (String s : new String[] {"tps", "count", "avg_ms", "p95_ms", "p99_ms"}) {
      series.add(s);
    }
    ObjectNode inst = (ObjectNode) widget(d, 1).get("options");
    inst.put("app", 3);
    inst.remove("instance");
    ArrayNode metrics = inst.putArray("metrics");
    metrics.add("a").add("a");
    assertThat(details(() -> DashboardDefinitions.validate(d)))
        .containsEntry("definition.widgets[0].options.metrics", "not_for_source")
        .containsEntry("definition.widgets[0].options.series", "too_many")
        .containsEntry("definition.widgets[1].options.app", "not_for_source")
        .containsEntry("definition.widgets[1].options.instance", "required")
        .containsEntry("definition.widgets[1].options.metrics", "duplicate");
  }

  @Test
  @DisplayName(
      "T-API-015c references: an application is a positive id or $apps, an instance a positive id"
          + " or $instance; variables hold at most 20 distinct applications")
  void references() {
    ObjectNode d = every();
    ((ObjectNode) widget(d, 0).get("options")).put("app", "$app");
    ((ObjectNode) widget(d, 1).get("options")).put("instance", 0);
    ((ObjectNode) widget(d, 5).get("options")).put("app", -3);
    ArrayNode apps = ((ObjectNode) d.get("variables")).putArray("apps");
    apps.add(1).add(1);
    ((ObjectNode) d.get("variables")).put("env", "prod env");
    assertThat(details(() -> DashboardDefinitions.validate(d)))
        .containsEntry("definition.widgets[0].options.app", "invalid_app")
        .containsEntry("definition.widgets[1].options.instance", "invalid_instance")
        .containsEntry("definition.widgets[5].options.app", "invalid_app")
        .containsEntry("definition.variables.apps", "duplicate")
        .containsEntry("definition.variables.env", "invalid");

    ObjectNode many = every();
    ArrayNode twentyOne = ((ObjectNode) many.get("variables")).putArray("apps");
    for (int i = 1; i <= 21; i++) {
      twentyOne.add(i);
    }
    assertThat(details(() -> DashboardDefinitions.validate(many)))
        .containsEntry("definition.variables.apps", "too_many");
  }

  @Test
  @DisplayName(
      "T-API-015c number thresholds are numbers in the order of their direction; note text and"
          + " widget titles have length limits and no control characters other than line breaks")
  void textsAndThresholds() {
    ObjectNode d = every();
    ((ObjectNode) widget(d, 2).get("options")).put("warn", 0.5).put("critical", 0.1);
    ((ObjectNode) widget(d, 8).get("options")).put("text", "x".repeat(2_001));
    widget(d, 0).put("title", "a\u0000b");
    widget(d, 1).put("title", "t".repeat(121));
    widget(d, 3).put("id", "w1");
    assertThat(details(() -> DashboardDefinitions.validate(d)))
        .containsEntry("definition.widgets[2].options.critical", "thresholds_order")
        .containsEntry("definition.widgets[8].options.text", "length")
        .containsEntry("definition.widgets[0].title", "control_character")
        .containsEntry("definition.widgets[1].title", "length")
        .containsEntry("definition.widgets[3].id", "duplicate");

    ObjectNode below = every();
    ((ObjectNode) widget(below, 2).get("options"))
        .put("metric", "tps")
        .put("direction", "below")
        .put("warn", 10)
        .put("critical", 2);
    DashboardDefinitions.validate(below);
  }

  @Test
  @DisplayName(
      "T-API-015c version 1 only; definition, version and widgets required; a non-object is"
          + " refused")
  void versionAndShape() {
    assertThat(details(() -> DashboardDefinitions.validate(JSON.readTree("{\"widgets\":[]}"))))
        .containsEntry("definition.version", "required");
    assertThat(
            details(
                () ->
                    DashboardDefinitions.validate(JSON.readTree("{\"version\":2,\"widgets\":{}}"))))
        .containsEntry("definition.version", "unsupported")
        .containsEntry("definition.widgets", "not_an_array");
    assertThat(details(() -> DashboardDefinitions.validate(JSON.readTree("[]"))))
        .containsEntry("definition", "not_an_object");
    assertThat(details(() -> DashboardDefinitions.validate(null)))
        .containsEntry("definition", "required");
  }

  @Test
  @DisplayName(
      "T-API-015c 50 widgets pass, 51 answer 400 limit_exceeded; above 256 KB answers 400"
          + " payload_too_large")
  void limits() {
    ObjectNode d = JSON.createObjectNode().put("version", 1);
    ArrayNode widgets = d.putArray("widgets");
    for (int i = 0; i < 50; i++) {
      widgets
          .addObject()
          .put("id", "w" + i)
          .put("type", "note")
          .put("x", 0)
          .put("y", i * 4)
          .put("w", 12)
          .put("h", 4)
          .putObject("options")
          .put("text", "x".repeat(2_000));
    }
    DashboardDefinitions.validate(d);

    widgets
        .addObject()
        .put("id", "w50")
        .put("type", "note")
        .put("x", 0)
        .put("y", 0)
        .put("w", 2)
        .put("h", 1)
        .putObject("options")
        .put("text", "");
    assertThatThrownBy(() -> DashboardDefinitions.validate(d))
        .isInstanceOfSatisfying(
            ApiException.class,
            e -> {
              assertThat(e.errorCode()).isEqualTo(ErrorCode.LIMIT_EXCEEDED);
              assertThat(e.details())
                  .containsExactly(new ErrorBody.Detail("definition.widgets", "too_many"));
            });

    ObjectNode big = JSON.createObjectNode().put("version", 1);
    big.putArray("widgets");
    big.put("padding", "x".repeat(DashboardDefinitions.MAX_DEFINITION_BYTES));
    assertThatThrownBy(() -> DashboardDefinitions.validate(big))
        .isInstanceOfSatisfying(
            ApiException.class,
            e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.PAYLOAD_TOO_LARGE));
  }

  @Test
  @DisplayName(
      "T-API-015c title 1-120 characters after stripping, description at most 500 (blank is none,"
          + " line breaks allowed), visibility private (default) or shared")
  void titleDescriptionVisibility() {
    assertThat(DashboardDefinitions.title("  Payments  ")).isEqualTo("Payments");
    assertThat(details(() -> DashboardDefinitions.title("   "))).containsEntry("title", "length");
    assertThat(details(() -> DashboardDefinitions.title("t".repeat(121))))
        .containsEntry("title", "length");
    assertThat(details(() -> DashboardDefinitions.title("a\nb")))
        .containsEntry("title", "control_character");
    assertThat(details(() -> DashboardDefinitions.title(null))).containsEntry("title", "required");
    assertThat(DashboardDefinitions.description("  ")).isNull();
    assertThat(DashboardDefinitions.description("line 1\nline 2")).isEqualTo("line 1\nline 2");
    assertThat(details(() -> DashboardDefinitions.description("d".repeat(501))))
        .containsEntry("description", "length");
    assertThat(DashboardDefinitions.visibility(null)).isEqualTo(Visibility.PRIVATE);
    assertThat(DashboardDefinitions.visibility("shared")).isEqualTo(Visibility.SHARED);
    assertThat(details(() -> DashboardDefinitions.visibility("public")))
        .containsEntry("visibility", "invalid");
  }
}

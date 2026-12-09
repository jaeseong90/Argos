/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.customdashboard;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorBody;
import io.argos.server.api.error.ErrorCode;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * T-SV-415a~e: the four view widgets of a user-defined dashboard (docs/25 section 4): network
 * topology, facility room, facility rack and status grid, their options, minimum sizes and the
 * height of up to 8 rows.
 */
@Tag("req:C-322")
class DashboardViewWidgetsTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static final String MAP = "0b5f8f2e-6f1a-4c55-9d0e-2a7c1b3e4f50";
  private static final String ROOM = "1c6a9e3f-7a2b-4d66-8e1f-3b8d2c4f5a61";
  private static final String RACK_1 = "2d7bae40-8b3c-4e77-9f20-4c9e3d5a6b72";
  private static final String RACK_2 = "3e8cbf51-9c4d-4f88-a031-5daf4e6b7c83";

  private static String definition(String widgets) {
    return "{\"version\": 1, \"widgets\": [" + widgets + "]}";
  }

  private static String widget(String type, int x, int y, int w, int h, String options) {
    return "{\"id\": \"v"
        + x
        + y
        + "\", \"type\": \""
        + type
        + "\", \"x\": "
        + x
        + ", \"y\": "
        + y
        + ", \"w\": "
        + w
        + ", \"h\": "
        + h
        + ", \"options\": "
        + options
        + "}";
  }

  private static Map<String, String> details(String json) {
    try {
      DashboardDefinitions.validate(JSON.readTree(json));
    } catch (ApiException e) {
      assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_REQUEST);
      return e.details().stream()
          .collect(Collectors.toMap(ErrorBody.Detail::field, ErrorBody.Detail::reason));
    }
    throw new AssertionError("expected 400 invalid_request");
  }

  @Test
  @DisplayName(
      "T-SV-415a the four view widgets pass with their options, a height of 8 rows and ids of maps,"
          + " rooms and racks that need not exist (a deleted object still saves)")
  void allFour() {
    String ok =
        definition(
            String.join(
                ",",
                widget(
                    "network_topology",
                    0,
                    0,
                    6,
                    8,
                    "{\"map\": \"" + MAP + "\", \"labels\": \"never\", \"problems_only\": true}"),
                widget("network_topology", 6, 0, 6, 4, "{\"map\": \"all\"}"),
                widget("facility_room", 6, 4, 4, 3, "{\"room\": \"" + ROOM + "\"}"),
                widget(
                    "facility_rack",
                    0,
                    8,
                    3,
                    8,
                    "{\"racks\": [\"" + RACK_1 + "\", \"" + RACK_2 + "\"], \"face\": \"both\"}"),
                widget(
                    "status_grid",
                    3,
                    8,
                    3,
                    2,
                    "{\"kind\": \"network_device\", \"team\": [\"NOC\"], \"namespace\":"
                        + " [\"default\"], \"type\": [\"switch\"], \"tag\": [\"site:seoul\"],"
                        + " \"sort\": \"name\"}"),
                widget("status_grid", 6, 8, 3, 2, "{\"kind\": \"host\"}")));
    String stored = DashboardDefinitions.validate(JSON.readTree(ok));
    assertThat(stored).contains(MAP).contains(RACK_2).contains("\"problems_only\":true");
    assertThat(DashboardDefinitions.VIEW_MAX_HEIGHT).isEqualTo(8);
    assertThat(DashboardDefinitions.MAX_ROW)
        .as("the top row stays 0-199 (docs/14 4.18)")
        .isEqualTo(199);
  }

  @Test
  @DisplayName(
      "T-SV-415b sizes: each view widget has its minimum (topology 6x4, room 4x3, rack 3x4, grid"
          + " 3x2) and at most 8 rows; other widgets keep their 4 rows")
  void sizes() {
    assertThat(details(definition(widget("network_topology", 0, 0, 5, 3, "{\"map\": \"all\"}"))))
        .containsEntry("definition.widgets[0].w", "out_of_range")
        .containsEntry("definition.widgets[0].h", "out_of_range");
    assertThat(
            details(
                definition(widget("facility_room", 0, 0, 4, 9, "{\"room\": \"" + ROOM + "\"}"))))
        .containsEntry("definition.widgets[0].h", "out_of_range");
    assertThat(
            details(
                definition(
                    widget("facility_rack", 0, 0, 2, 4, "{\"racks\": [\"" + RACK_1 + "\"]}"))))
        .containsEntry("definition.widgets[0].w", "out_of_range");
    assertThat(details(definition(widget("status_grid", 0, 0, 3, 1, "{\"kind\": \"host\"}"))))
        .containsEntry("definition.widgets[0].h", "out_of_range");
    assertThat(details(definition(widget("alerts", 0, 0, 3, 5, "{\"app\": null}"))))
        .containsEntry("definition.widgets[0].h", "out_of_range");
  }

  @Test
  @DisplayName(
      "T-SV-415c topology and room options: the map is a lower-case UUID or all, labels always,"
          + " auto or never, problems_only a boolean, unknown options refused")
  void topologyOptions() {
    assertThat(details(definition(widget("network_topology", 0, 0, 6, 4, "{}"))))
        .containsEntry("definition.widgets[0].options.map", "required");
    assertThat(
            details(
                definition(
                    widget(
                        "network_topology",
                        0,
                        0,
                        6,
                        4,
                        "{\"map\": \""
                            + MAP.toUpperCase(java.util.Locale.ROOT)
                            + "\","
                            + " \"labels\": \"sometimes\", \"problems_only\": \"yes\","
                            + " \"zoom\": 2}"))))
        .containsEntry("definition.widgets[0].options.map", "invalid_id")
        .containsEntry("definition.widgets[0].options.problems_only", "not_a_boolean")
        .containsKey("definition.widgets[0].options.labels")
        .containsKey("definition.widgets[0].options.zoom");
    assertThat(details(definition(widget("facility_room", 0, 0, 4, 3, "{\"room\": 7}"))))
        .containsEntry("definition.widgets[0].options.room", "invalid_id");
  }

  @Test
  @DisplayName("T-SV-415d rack options: 1 to 4 distinct rack ids, face front, rear or both")
  void rackOptions() {
    assertThat(details(definition(widget("facility_rack", 0, 0, 3, 4, "{\"racks\": []}"))))
        .containsEntry("definition.widgets[0].options.racks", "required");
    String five =
        "[\""
            + RACK_1
            + "\",\""
            + RACK_2
            + "\",\""
            + MAP
            + "\",\""
            + ROOM
            + "\",\"4f9dc062-ad5e-4099-b142-6eb05f7c8d94\"]";
    assertThat(
            details(definition(widget("facility_rack", 0, 0, 3, 4, "{\"racks\": " + five + "}"))))
        .containsEntry("definition.widgets[0].options.racks", "too_many");
    assertThat(
            details(
                definition(
                    widget(
                        "facility_rack",
                        0,
                        0,
                        3,
                        4,
                        "{\"racks\": [\""
                            + RACK_1
                            + "\", \""
                            + RACK_1
                            + "\"],"
                            + " \"face\": \"side\"}"))))
        .containsEntry("definition.widgets[0].options.racks", "duplicate")
        .containsKey("definition.widgets[0].options.face");
  }

  @Test
  @DisplayName(
      "T-SV-415e status grid options: kind required, type and namespace for network devices only,"
          + " filter lists of at most 20 values without control characters, sort problems_first"
          + " or name")
  void gridOptions() {
    assertThat(details(definition(widget("status_grid", 0, 0, 3, 2, "{}"))))
        .containsEntry("definition.widgets[0].options.kind", "required");
    assertThat(
            details(
                definition(
                    widget(
                        "status_grid",
                        0,
                        0,
                        3,
                        2,
                        "{\"kind\": \"database\", \"type\": [\"switch\"],"
                            + " \"namespace\": [\"default\"]}"))))
        .containsEntry("definition.widgets[0].options.type", "not_for_source")
        .containsEntry("definition.widgets[0].options.namespace", "not_for_source");
    StringBuilder many = new StringBuilder("[");
    for (int i = 0; i < 21; i++) {
      many.append(i == 0 ? "" : ",").append("\"t").append(i).append('"');
    }
    many.append(']');
    assertThat(
            details(
                definition(
                    widget(
                        "status_grid",
                        0,
                        0,
                        3,
                        2,
                        "{\"kind\": \"host\", \"team\": "
                            + many
                            + ", \"tag\": [\"a\\u0007\"],"
                            + " \"sort\": \"worst\"}"))))
        .containsEntry("definition.widgets[0].options.team", "too_many")
        .containsEntry("definition.widgets[0].options.tag", "invalid_value")
        .containsKey("definition.widgets[0].options.sort");
    assertThat(details(definition(widget("status_grid", 0, 0, 3, 2, "{\"kind\": \"service\"}"))))
        .containsEntry("definition.widgets[0].options.kind", "invalid");
  }
}

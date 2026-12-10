/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.contract;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * T-API-362 (DSN-14-21, ADR-0011 C-313; 14 §4.1): the additive contract of {@code GET·PUT
 * /auth/me/preferences} in the committed {@code docs/api/openapi.yaml}: viewer role, no audit event
 * for the PUT ({@code none}), the response with exactly the four documented keys and their closed
 * value sets, a request body of optional fields only and no shared schema between request and
 * response (ADR-0010 C-179).
 */
@Tag("req:C-313")
@Tag("req:DSN-14-21")
class PreferencesContractTest {

  private static JsonNode document;

  @BeforeAll
  static void read() {
    String committed = OpenApiDocument.readCommitted();
    assertThat(committed).as(OpenApiDocument.COMMITTED).isNotNull();
    document = OpenApiDocument.readYaml(committed);
  }

  private static JsonNode schema(String name) {
    JsonNode s = document.path("components").path("schemas").path(name);
    assertThat(s.isObject()).as("components.schemas." + name).isTrue();
    return s;
  }

  private static List<String> names(JsonNode node) {
    List<String> out = new ArrayList<>();
    node.propertyNames().forEach(out::add);
    return out;
  }

  private static List<String> strings(JsonNode array) {
    List<String> out = new ArrayList<>();
    for (JsonNode v : array) {
      out.add(v.asString());
    }
    return out;
  }

  /** The schema of an inline or referenced node ({@code $ref} resolved once). */
  private static JsonNode resolve(JsonNode node) {
    String ref = node.path("$ref").asString("");
    return ref.isEmpty() ? node : schema(ref.substring(ref.lastIndexOf('/') + 1));
  }

  @Test
  @DisplayName(
      "T-API-362 GET·PUT /auth/me/preferences: viewer, PUT without audit event (none), the"
          + " response is UserPreferences with alert_sound, desktop_notify, alert_scope,"
          + " network_device_views and"
          + " updated_at, closed value sets as 14 §4.1")
  void preferencesContract() {
    JsonNode path = document.path("paths").path("/api/v1/auth/me/preferences");
    JsonNode get = path.path("get");
    JsonNode put = path.path("put");
    assertThat(get.path("x-argos-role").asString()).isEqualTo("viewer");
    assertThat(put.path("x-argos-role").asString()).isEqualTo("viewer");
    assertThat(put.path("x-argos-audit").asString()).isEqualTo("none");
    assertThat(get.path("operationId").asString()).isEqualTo("auth_preferences_get");
    assertThat(put.path("operationId").asString()).isEqualTo("auth_preferences_update");

    for (JsonNode op : List.of(get, put)) {
      JsonNode envelope =
          resolve(
              op.path("responses")
                  .path("200")
                  .path("content")
                  .path("application/json")
                  .path("schema"));
      JsonNode data = resolve(envelope.path("properties").path("data"));
      assertThat(names(data.path("properties")))
          .containsExactlyInAnyOrder(
              "alert_sound", "desktop_notify", "alert_scope", "network_device_views", "updated_at");
      assertThat(strings(data.path("properties").path("alert_scope").path("enum")))
          .containsExactly("all_visible", "my_teams");
    }
    JsonNode sound = schema("AlertSoundPreferences").path("properties");
    assertThat(names(sound))
        .containsExactlyInAnyOrder(
            "enabled", "min_severity", "repeat_s", "volume", "resolved_chime");
    assertThat(strings(sound.path("min_severity").path("enum")))
        .containsExactly("warn", "critical");
    assertThat(sound.path("volume").path("minimum").asInt()).isZero();
    assertThat(sound.path("volume").path("maximum").asInt()).isEqualTo(100);
    JsonNode desktop = schema("DesktopNotifyPreferences").path("properties");
    assertThat(names(desktop)).containsExactlyInAnyOrder("enabled", "min_severity");

    JsonNode request =
        resolve(put.path("requestBody").path("content").path("application/json").path("schema"));
    assertThat(names(request.path("properties")))
        .containsExactlyInAnyOrder(
            "alert_sound", "desktop_notify", "alert_scope", "network_device_views");
    assertThat(request.path("required").isMissingNode() || request.path("required").isEmpty())
        .as("every request field is optional (absent keys keep their value)")
        .isTrue();
    assertThat(request).isNotEqualTo(schema("UserPreferences"));
    assertThat(names(schema("AlertSoundPreferencesRequest").path("properties")))
        .containsExactlyInAnyOrder(
            "enabled", "min_severity", "repeat_s", "volume", "resolved_chime");
  }
}

/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.auth.preferences;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.api.error.ApiException;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The key allow list, ranges and merge of the user preferences (ADR-0011 C-313, 16 §8.9). */
@Tag("req:C-313")
@Tag("req:SEC-129")
class UserPreferencesTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static JsonNode json(String text) {
    return JSON.readTree(text);
  }

  private static List<String> details(String body) {
    try {
      UserPreferences.DEFAULTS.apply(json(body));
    } catch (ApiException e) {
      return e.details().stream().map(d -> d.field() + ": " + d.reason()).toList();
    }
    throw new AssertionError("accepted: " + body);
  }

  @Test
  @DisplayName(
      "T-SV-374a defaults (14 §4.1): sound off, desktop off, critical, repeat 60 s, volume 70,"
          + " no resolved chime, all_visible")
  void defaults() {
    UserPreferences d = UserPreferences.DEFAULTS;
    assertThat(d.alertSound())
        .isEqualTo(new UserPreferences.AlertSound(false, "critical", 60, 70, false));
    assertThat(d.desktopNotify()).isEqualTo(new UserPreferences.DesktopNotify(false, "critical"));
    assertThat(d.alertScope()).isEqualTo("all_visible");
    assertThat(UserPreferences.fromStored(null)).isEqualTo(d);
    assertThat(UserPreferences.fromStored("not json")).isEqualTo(d);
    assertThat(UserPreferences.fromStored("[]")).isEqualTo(d);
  }

  @Test
  @DisplayName(
      "T-SV-374b a part replaces only the keys it names; every value of the allow list is accepted"
          + " and the stored object holds exactly the known keys")
  void partialMerge() {
    UserPreferences p =
        UserPreferences.DEFAULTS.apply(
            json(
                "{\"alert_sound\": {\"enabled\": true, \"volume\": 0}, \"alert_scope\":"
                    + " \"my_teams\"}"));
    assertThat(p.alertSound())
        .isEqualTo(new UserPreferences.AlertSound(true, "critical", 60, 0, false));
    assertThat(p.desktopNotify()).isEqualTo(UserPreferences.DEFAULTS.desktopNotify());
    assertThat(p.alertScope()).isEqualTo("my_teams");
    UserPreferences q =
        p.apply(json("{\"desktop_notify\": {\"min_severity\": \"warn\", \"enabled\": true}}"));
    assertThat(q.alertSound()).isEqualTo(p.alertSound());
    assertThat(q.desktopNotify()).isEqualTo(new UserPreferences.DesktopNotify(true, "warn"));
    for (int repeat : new int[] {0, 30, 60, 300}) {
      assertThat(
              UserPreferences.DEFAULTS
                  .apply(json("{\"alert_sound\": {\"repeat_s\": " + repeat + "}}"))
                  .alertSound()
                  .repeatS())
          .isEqualTo(repeat);
    }
    assertThat(
            UserPreferences.DEFAULTS
                .apply(json("{\"alert_sound\": {\"volume\": 100, \"resolved_chime\": true}}"))
                .alertSound())
        .isEqualTo(new UserPreferences.AlertSound(false, "critical", 60, 100, true));
    // The response object may be sent back: updated_at is read-only and ignored.
    assertThat(UserPreferences.DEFAULTS.apply(json("{\"updated_at\": \"2026-12-08T00:00:00Z\"}")))
        .isEqualTo(UserPreferences.DEFAULTS);
    // The stored text round-trips and names only the known keys.
    JsonNode stored = json(q.toJson());
    assertThat(stored.propertyNames())
        .containsExactly("alert_sound", "desktop_notify", "alert_scope", "network_device_views");
    assertThat(stored.path("alert_sound").propertyNames())
        .containsExactly("enabled", "min_severity", "repeat_s", "volume", "resolved_chime");
    assertThat(stored.path("desktop_notify").propertyNames())
        .containsExactly("enabled", "min_severity");
    assertThat(UserPreferences.fromStored(q.toJson())).isEqualTo(q);
    assertThat(q.toJson().length()).isLessThan(UserPreferences.MAX_BYTES);
  }

  @Test
  @DisplayName(
      "T-SV-374b unknown keys (top level and nested) are 400 <key>: unknown_field; nothing outside"
          + " the allow list is stored")
  void unknownKeys() {
    assertThat(details("{\"theme\": \"dark\"}")).containsExactly("theme: unknown_field");
    assertThat(details("{\"alert_sound\": {\"file\": \"https://x.example/a.mp3\"}}"))
        .containsExactly("alert_sound.file: unknown_field");
    assertThat(details("{\"desktop_notify\": {\"icon\": \"x\"}}"))
        .containsExactly("desktop_notify.icon: unknown_field");
    assertThat(details("{\"token\": \"argos_abc\", \"alert_scope\": \"all_visible\"}"))
        .containsExactly("token: unknown_field");
  }

  @Test
  @DisplayName(
      "T-SV-374b values out of range are 400 with one detail per field: not_an_object,"
          + " not_a_boolean, invalid (severity, repeat, scope), out_of_range (volume)")
  void ranges() {
    assertThat(details("{\"alert_sound\": true}")).containsExactly("alert_sound: not_an_object");
    assertThat(details("{\"desktop_notify\": null}"))
        .containsExactly("desktop_notify: not_an_object");
    assertThat(details("{\"alert_sound\": {\"enabled\": \"yes\"}}"))
        .containsExactly("alert_sound.enabled: not_a_boolean");
    assertThat(details("{\"alert_sound\": {\"min_severity\": \"info\"}}"))
        .containsExactly("alert_sound.min_severity: invalid");
    assertThat(details("{\"alert_sound\": {\"repeat_s\": 45}}"))
        .containsExactly("alert_sound.repeat_s: invalid");
    assertThat(details("{\"alert_sound\": {\"repeat_s\": 30.5}}"))
        .containsExactly("alert_sound.repeat_s: invalid");
    assertThat(details("{\"alert_sound\": {\"volume\": 101}}"))
        .containsExactly("alert_sound.volume: out_of_range");
    assertThat(details("{\"alert_sound\": {\"volume\": -1}}"))
        .containsExactly("alert_sound.volume: out_of_range");
    assertThat(details("{\"alert_sound\": {\"volume\": \"70\"}}"))
        .containsExactly("alert_sound.volume: invalid");
    assertThat(details("{\"desktop_notify\": {\"min_severity\": \"CRITICAL\"}}"))
        .containsExactly("desktop_notify.min_severity: invalid");
    assertThat(details("{\"alert_scope\": \"everything\"}"))
        .containsExactly("alert_scope: invalid");
    assertThat(
            details(
                "{\"alert_sound\": {\"volume\": 500, \"repeat_s\": 1}, \"alert_scope\": 3,"
                    + " \"x\": 1}"))
        .containsExactlyInAnyOrder(
            "alert_sound.volume: out_of_range",
            "alert_sound.repeat_s: invalid",
            "alert_scope: invalid",
            "x: unknown_field");
    assertThatThrownBy(() -> UserPreferences.DEFAULTS.apply(json("[1]")))
        .isInstanceOf(ApiException.class);
    assertThatThrownBy(() -> UserPreferences.DEFAULTS.apply(null)).isInstanceOf(ApiException.class);
  }

  @Test
  @DisplayName(
      "T-SV-374b a stored object of a later version or edited by hand: unknown keys and values out"
          + " of range keep the defaults, the valid keys are read")
  void lenientStored() {
    UserPreferences p =
        UserPreferences.fromStored(
            "{\"alert_sound\": {\"enabled\": true, \"volume\": 900, \"tone\": \"bell\"},"
                + " \"alert_scope\": \"nobody\", \"future\": {}}");
    assertThat(p.alertSound())
        .isEqualTo(new UserPreferences.AlertSound(true, "critical", 60, 70, false));
    assertThat(p.alertScope()).isEqualTo("all_visible");
  }

  @Test
  @Tag("req:C-327")
  @DisplayName(
      "T-SV-512 saved device list views (docs/26 §3.1.2): at most 10, name 1 to 40 characters and"
          + " unique, query at most 300 characters without a leading '?', the whole list replaced;"
          + " every refusal is one detail; a stored list out of range keeps the default")
  void networkDeviceViews() {
    UserPreferences d = UserPreferences.DEFAULTS;
    assertThat(d.networkDeviceViews()).isEmpty();
    UserPreferences p =
        d.apply(
            json(
                "{\"network_device_views\": [{\"name\": \" Core down \", \"query\":"
                    + " \"?state=down&tag=role%3Acore\"}, {\"name\": \"Seoul\", \"query\": \"\"}]}"));
    assertThat(p.networkDeviceViews())
        .containsExactly(
            new UserPreferences.SavedView("Core down", "state=down&tag=role%3Acore"),
            new UserPreferences.SavedView("Seoul", ""));
    assertThat(p.alertScope()).isEqualTo(d.alertScope());
    // The list is replaced as a whole; other keys keep the saved views.
    assertThat(p.apply(json("{\"alert_scope\": \"my_teams\"}")).networkDeviceViews())
        .isEqualTo(p.networkDeviceViews());
    assertThat(p.apply(json("{\"network_device_views\": []}")).networkDeviceViews()).isEmpty();
    assertThat(UserPreferences.fromStored(p.toJson())).isEqualTo(p);

    StringBuilder eleven = new StringBuilder("{\"network_device_views\": [");
    for (int i = 0; i < 11; i++) {
      eleven
          .append(i == 0 ? "" : ",")
          .append("{\"name\": \"v")
          .append(i)
          .append("\", \"query\": \"\"}");
    }
    assertThat(details(eleven + "]}")).containsExactly("network_device_views: too_many");
    assertThat(details("{\"network_device_views\": {}}"))
        .containsExactly("network_device_views: not_an_array");
    assertThat(details("{\"network_device_views\": [1]}"))
        .containsExactly("network_device_views[0]: not_an_object");
    assertThat(
            details(
                "{\"network_device_views\": [{\"name\": \"a\", \"query\": \"\", \"url\": \"x\"}]}"))
        .containsExactly("network_device_views[0].url: unknown_field");
    assertThat(details("{\"network_device_views\": [{\"name\": \"  \", \"query\": \"\"}]}"))
        .containsExactly("network_device_views[0].name: invalid");
    assertThat(
            details(
                "{\"network_device_views\": [{\"name\": \""
                    + "n".repeat(41)
                    + "\", \"query\": \"\"}]}"))
        .containsExactly("network_device_views[0].name: invalid");
    assertThat(
            details(
                "{\"network_device_views\": [{\"name\": \"a\", \"query\": \"\"},"
                    + " {\"name\": \"a\", \"query\": \"state=down\"}]}"))
        .containsExactly("network_device_views[1].name: duplicate");
    assertThat(
            details(
                "{\"network_device_views\": [{\"name\": \"a\", \"query\": \""
                    + "q".repeat(301)
                    + "\"}]}"))
        .containsExactly("network_device_views[0].query: invalid");
    assertThat(details("{\"network_device_views\": [{\"name\": \"a\\u0007\", \"query\": \"\"}]}"))
        .containsExactly("network_device_views[0].name: invalid");
    assertThat(details("{\"network_device_views\": [{\"name\": \"a\", \"query\": 3}]}"))
        .containsExactly("network_device_views[0].query: invalid");
    // Ten views of the longest name and query stay under the 4 KiB of the whole object.
    StringBuilder ten = new StringBuilder("{\"network_device_views\": [");
    for (int i = 0; i < 10; i++) {
      ten.append(i == 0 ? "" : ",")
          .append("{\"name\": \"")
          .append(String.valueOf(i).repeat(40))
          .append("\", \"query\": \"")
          .append("q".repeat(300))
          .append("\"}");
    }
    UserPreferences full = d.apply(json(ten + "]}"));
    assertThat(full.networkDeviceViews()).hasSize(10);
    assertThat(full.toJson().length()).isLessThan(UserPreferences.MAX_BYTES);
    // A hand-edited stored list that is out of range keeps the default (no views).
    assertThat(
            UserPreferences.fromStored(
                    "{\"network_device_views\": [{\"name\": \"\", \"query\": \"\"}]}")
                .networkDeviceViews())
        .isEmpty();
  }
}

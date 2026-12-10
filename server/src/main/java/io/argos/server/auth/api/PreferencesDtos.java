/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.auth.api;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.auth.preferences.PreferencesService;
import io.argos.server.auth.preferences.UserPreferences;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Bodies of {@code GET·PUT /auth/me/preferences} (JENNIFER P0 (3), ADR-0011 C-313, C-314; 14 §4.1).
 * The request records document the PUT body only (the handler reads it as JSON to refuse unknown
 * keys); a response record is never a request body (ADR-0010 C-179).
 */
final class PreferencesDtos {

  private PreferencesDtos() {}

  /** The sound settings of a response. */
  @Schema(name = "AlertSoundPreferences")
  record AlertSoundView(
      @Schema(description = "Whether new alerts sound in the browser") boolean enabled,
      @Schema(
              allowableValues = {"warn", "critical"},
              description = "The lowest severity that sounds")
          @JsonProperty("min_severity")
          String minSeverity,
      @Schema(
              description =
                  "Seconds between repeats of an unacknowledged critical alert: 0 (no repeat), 30,"
                      + " 60 or 300")
          @JsonProperty("repeat_s")
          int repeatS,
      @Schema(minimum = "0", maximum = "100", description = "Volume, 0 to 100") int volume,
      @Schema(description = "Whether a resolved alert chimes") @JsonProperty("resolved_chime")
          boolean resolvedChime) {}

  /** The desktop notification settings of a response. */
  @Schema(name = "DesktopNotifyPreferences")
  record DesktopNotifyView(
      @Schema(
              description =
                  "Whether new alerts show a desktop notification while an Argos tab is open (the"
                      + " browser's permission aside)")
          boolean enabled,
      @Schema(
              allowableValues = {"warn", "critical"},
              description = "The lowest severity that notifies")
          @JsonProperty("min_severity")
          String minSeverity) {}

  /** A saved view of a list (docs/26 3.1.2). */
  @Schema(name = "SavedListView")
  record SavedViewView(
      @Schema(description = "The name the user gave it, 1 to 40 characters") String name,
      @Schema(description = "The list's URL query without '?', at most 300 characters")
          String query) {}

  /** A saved view of a request. */
  @Schema(name = "SavedListViewRequest")
  record SavedViewRequest(
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String name,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String query) {}

  /** {@code GET·PUT /auth/me/preferences}. */
  @Schema(name = "UserPreferences")
  record PreferencesView(
      @JsonProperty("alert_sound") AlertSoundView alertSound,
      @JsonProperty("desktop_notify") DesktopNotifyView desktopNotify,
      @Schema(
              allowableValues = {"all_visible", "my_teams"},
              description =
                  "Which alerts sound or notify: every alert of the applications the user may see,"
                      + " or only those of its teams' applications")
          @JsonProperty("alert_scope")
          String alertScope,
      @Schema(
              description =
                  "The saved views of the network device list (at most 10, docs/26 3.1.2)")
          @JsonProperty("network_device_views")
          List<SavedViewView> networkDeviceViews,
      @Schema(description = "The last change; null while the defaults apply (never saved)")
          @JsonProperty("updated_at")
          @Nullable Instant updatedAt) {

    static PreferencesView of(PreferencesService.View view) {
      UserPreferences p = view.preferences();
      return new PreferencesView(
          new AlertSoundView(
              p.alertSound().enabled(),
              p.alertSound().minSeverity(),
              p.alertSound().repeatS(),
              p.alertSound().volume(),
              p.alertSound().resolvedChime()),
          new DesktopNotifyView(p.desktopNotify().enabled(), p.desktopNotify().minSeverity()),
          p.alertScope(),
          p.networkDeviceViews().stream().map(v -> new SavedViewView(v.name(), v.query())).toList(),
          AuthDtos.millis(view.updatedAt()));
    }
  }

  /** The sound settings of a request (absent fields keep their value). */
  @Schema(name = "AlertSoundPreferencesRequest")
  record AlertSoundRequest(
      @Nullable Boolean enabled,
      @Schema(allowableValues = {"warn", "critical"}) @JsonProperty("min_severity")
          @Nullable String minSeverity,
      @Schema(description = "0, 30, 60 or 300") @JsonProperty("repeat_s") @Nullable Integer repeatS,
      @Schema(minimum = "0", maximum = "100") @Nullable Integer volume,
      @JsonProperty("resolved_chime") @Nullable Boolean resolvedChime) {}

  /** The desktop notification settings of a request (absent fields keep their value). */
  @Schema(name = "DesktopNotifyPreferencesRequest")
  record DesktopNotifyRequest(
      @Nullable Boolean enabled,
      @Schema(allowableValues = {"warn", "critical"}) @JsonProperty("min_severity")
          @Nullable String minSeverity) {}

  /** {@code PUT /auth/me/preferences}: any part of the settings; absent keys keep their value. */
  @Schema(name = "UserPreferencesRequest")
  record PreferencesRequest(
      @JsonProperty("alert_sound") @Nullable AlertSoundRequest alertSound,
      @JsonProperty("desktop_notify") @Nullable DesktopNotifyRequest desktopNotify,
      @Schema(allowableValues = {"all_visible", "my_teams"}) @JsonProperty("alert_scope")
          @Nullable String alertScope,
      @Schema(description = "Replaces every saved view of the network device list (at most 10)")
          @JsonProperty("network_device_views")
          @Nullable List<SavedViewRequest> networkDeviceViews) {}
}

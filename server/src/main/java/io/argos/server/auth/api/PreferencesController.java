/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.auth.api;

import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosAudit;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.auth.preferences.PreferencesService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * The caller's alert sound and desktop notification settings: {@code GET·PUT
 * /api/v1/auth/me/preferences} (JENNIFER P0 (3), ADR-0011 C-313, C-314; 14 §4.1, 12 §5.14.3). Every
 * signed-in user, a kiosk session included, for itself only.
 */
@RestController
@RequestMapping("/api/v1/auth")
public class PreferencesController {

  private final PreferencesService service;

  public PreferencesController(PreferencesService service) {
    this.service = service;
  }

  /** The caller's settings. */
  @GetMapping("/me/preferences")
  @RequiresRole(Role.VIEWER)
  @Operation(
      operationId = "auth_preferences_get",
      summary = "My alert sound and desktop notification settings",
      description =
          "The caller's own settings (ADR-0011 C-313): browser sound for new alerts (lowest"
              + " severity, repeat of an unacknowledged critical alert, volume, resolved chime),"
              + " desktop notifications (lowest severity) and the alert scope. A user that never"
              + " saved any gets the defaults (sound off, desktop notifications off, critical,"
              + " repeat 60 s, volume 70, no resolved chime, all_visible) with updated_at null."
              + " The server only stores these values; the browser decides every sound and"
              + " notification from the WebSocket alert push.")
  @ArgosLimits(rowsMax = 1)
  @ArgosSource({"postgres:user_preferences"})
  public Envelope<PreferencesDtos.PreferencesView> get() {
    return Envelope.of(PreferencesDtos.PreferencesView.of(service.get(principal())));
  }

  /** Changes the caller's settings. */
  @PutMapping("/me/preferences")
  @RequiresRole(Role.VIEWER)
  @ArgosAudit(
      none =
          "A user's own sound and notification settings change no collection, alerting or access"
              + " (16 §11.1 closed list, ADR-0011 C-313)")
  @Operation(
      operationId = "auth_preferences_update",
      summary = "Change my alert sound and desktop notification settings",
      description =
          "Any part of the settings: the keys given replace the stored values, the others stay;"
              + " updated_at may be sent back and is ignored. 400 invalid_request with one detail"
              + " per field: <key>: unknown_field (only the documented keys are stored),"
              + " not_an_object, not_a_boolean, invalid (min_severity, repeat_s 0|30|60|300,"
              + " alert_scope) or out_of_range (volume 0 to 100); network_device_views (saved"
              + " views of the network device list, the whole list replaced, at most 10 of"
              + " {name 1 to 40 characters, query at most 300}): not_an_array, too_many,"
              + " <path>.name: invalid or duplicate, <path>.query: invalid. 400 payload_too_large"
              + " (body: too_large) above 4 KiB. Answers the stored settings.")
  public Envelope<PreferencesDtos.PreferencesView> update(
      @io.swagger.v3.oas.annotations.parameters.RequestBody(
              required = true,
              content =
                  @Content(
                      schema = @Schema(implementation = PreferencesDtos.PreferencesRequest.class)))
          @RequestBody(required = false)
          JsonNode body,
      HttpServletRequest request) {
    return Envelope.of(
        PreferencesDtos.PreferencesView.of(
            service.update(principal(), body, request.getContentLengthLong())));
  }

  private static ArgosPrincipal principal() {
    return ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
  }
}

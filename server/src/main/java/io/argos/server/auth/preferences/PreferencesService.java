/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.auth.preferences;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.storage.postgres.auth.UserPreferencesRepository;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * {@code GET·PUT /auth/me/preferences} (JENNIFER P0 (3), ADR-0011 C-313; 14 §4.1, 12 §5.14.3):
 * every signed-in user reads and changes its own settings, a kiosk session too. There is no path to
 * another user's settings: the user is always the caller's principal.
 */
@Component
public class PreferencesService {

  /**
   * The settings of a user.
   *
   * @param preferences the stored settings, or the defaults
   * @param updatedAt the last change, or null when the user never saved any
   */
  public record View(UserPreferences preferences, Instant updatedAt) {}

  private final UserPreferencesRepository repository;
  private final Clock clock;

  public PreferencesService(UserPreferencesRepository repository, Clock clock) {
    this.repository = repository;
    this.clock = clock;
  }

  /** The caller's settings (the defaults when it never saved any). */
  public View get(ArgosPrincipal principal) {
    Optional<UserPreferencesRepository.Stored> stored = repository.find(principal.userId());
    return stored
        .map(s -> new View(UserPreferences.fromStored(s.json()), s.updatedAt()))
        .orElseGet(() -> new View(UserPreferences.DEFAULTS, null));
  }

  /**
   * Changes the caller's settings: the keys of {@code body} replace the stored values, the others
   * stay.
   *
   * @param contentLength the request's declared body length, -1 when unknown
   * @throws ApiException 400 {@code payload_too_large} ({@code body: too_large}) above 4 KiB, 400
   *     {@code invalid_request} for an unknown key or a value out of range ({@link
   *     UserPreferences#apply})
   */
  public View update(ArgosPrincipal principal, JsonNode body, long contentLength) {
    if (contentLength > UserPreferences.MAX_BYTES
        || (body != null
            && body.toString().getBytes(StandardCharsets.UTF_8).length
                > UserPreferences.MAX_BYTES)) {
      throw new ApiException(ErrorCode.PAYLOAD_TOO_LARGE, "The body exceeds 4 KiB")
          .detail("body", "too_large");
    }
    UserPreferences next = get(principal).preferences().apply(body);
    String json = next.toJson();
    Instant now = clock.instant();
    repository.save(principal.userId(), json, now);
    return new View(next, now);
  }
}

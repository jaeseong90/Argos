/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.auth;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * A user's alert sound and desktop notification settings ({@code user_preferences}, V039; JENNIFER
 * P0 (3), ADR-0011 C-313, 12 §5.14.3, 13 §3.9). The row holds the JSON object the server checked
 * (known keys and value ranges, at most 4 KiB, 16 §8.9); this class stores and reads it as text and
 * never interprets it. The user delete removes the row ({@link UserRepository#markDeleted}); a hard
 * delete of the user cascades.
 */
@Repository
public class UserPreferencesRepository {

  /**
   * The stored settings of one user.
   *
   * @param json the {@code prefs} object as JSON text
   * @param updatedAt the last change
   */
  public record Stored(String json, Instant updatedAt) {}

  private final JdbcTemplate jdbc;

  public UserPreferencesRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(UserRepository.QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
  }

  /** The stored settings of {@code userId}, or empty when the user never saved any. */
  public Optional<Stored> find(UUID userId) {
    List<Stored> rows =
        jdbc.query(
            "SELECT prefs::text, updated_at FROM argos.user_preferences WHERE user_id = ?",
            (rs, n) ->
                new Stored(rs.getString(1), rs.getObject(2, OffsetDateTime.class).toInstant()),
            userId);
    return rows.stream().findFirst();
  }

  /**
   * Stores the settings of {@code userId} (replacing the stored object).
   *
   * @param json the checked {@code prefs} object as JSON text (at most 4 KiB)
   * @param now the change time
   */
  public void save(UUID userId, String json, Instant now) {
    jdbc.update(
        "INSERT INTO argos.user_preferences (user_id, prefs, updated_at)"
            + " VALUES (?, CAST(? AS jsonb), ?)"
            + " ON CONFLICT (user_id) DO UPDATE SET prefs = EXCLUDED.prefs,"
            + " updated_at = EXCLUDED.updated_at",
        userId,
        json,
        UserRepository.timestamp(now));
  }
}

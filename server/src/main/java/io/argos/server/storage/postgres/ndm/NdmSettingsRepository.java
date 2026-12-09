/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.ndm;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The {@code ndm.*} rows of {@code settings} (V001; docs/24 section 9.4): {@code ndm.engine_id}
 * (Argos's SNMP engine ID, created once) and {@code ndm.privacy} (the privacy modes of docs/24
 * section 14). Values are JSON texts.
 */
@Repository
public class NdmSettingsRepository {

  /** Argos's own SNMP engine ID (a JSON string of lower-case hex). */
  public static final String ENGINE_ID = "ndm.engine_id";

  /** The privacy modes (a JSON object). */
  public static final String PRIVACY = "ndm.privacy";

  private final JdbcTemplate jdbc;

  public NdmSettingsRepository(DataSource dataSource) {
    this.jdbc = new JdbcTemplate(dataSource);
    this.jdbc.setQueryTimeout(10);
  }

  /** The JSON text of a key. */
  public Optional<String> get(String key) {
    List<String> r =
        jdbc.query(
            "SELECT value::text FROM argos.settings WHERE key = ?",
            (rs, n) -> rs.getString(1),
            key);
    return r.isEmpty() ? Optional.empty() : Optional.ofNullable(r.get(0));
  }

  /** Inserts a key unless it exists; returns the stored JSON text. */
  public String putIfAbsent(String key, String json) {
    jdbc.update(
        "INSERT INTO argos.settings (key, value) VALUES (?, ?::jsonb) ON CONFLICT (key) DO NOTHING",
        key,
        json);
    return get(key).orElse(json);
  }

  /** Stores a key. */
  public void put(String key, String json, @Nullable UUID updatedBy) {
    jdbc.update(
        "INSERT INTO argos.settings (key, value, updated_by, updated_at) VALUES (?, ?::jsonb, ?,"
            + " now()) ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value, updated_by ="
            + " EXCLUDED.updated_by, updated_at = now()",
        key,
        json,
        updatedBy);
  }
}

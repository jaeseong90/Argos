/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.ui;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The {@code ui.menu} row of {@code settings} (V001; ADR-0011 C-332 (1)): the areas and screens an
 * administrator hid from the side menu, a JSON object {@code {"hidden_areas":[..],
 * "hidden_screens":[..]}}. No row means nothing is hidden.
 */
@Repository
public class UiMenuRepository {

  /** The settings key. */
  public static final String KEY = "ui.menu";

  private final JdbcTemplate jdbc;

  public UiMenuRepository(DataSource dataSource) {
    this.jdbc = new JdbcTemplate(dataSource);
    this.jdbc.setQueryTimeout(10);
  }

  /** The stored JSON text, empty without a row. */
  public Optional<String> get() {
    List<String> r =
        jdbc.query(
            "SELECT value::text FROM argos.settings WHERE key = ?",
            (rs, n) -> rs.getString(1),
            KEY);
    return r.isEmpty() ? Optional.empty() : Optional.ofNullable(r.get(0));
  }

  /** Stores the JSON text. */
  public void put(String json, @Nullable UUID updatedBy) {
    jdbc.update(
        "INSERT INTO argos.settings (key, value, updated_by, updated_at) VALUES (?, ?::jsonb, ?,"
            + " now()) ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value, updated_by ="
            + " EXCLUDED.updated_by, updated_at = now()",
        KEY,
        json,
        updatedBy);
  }
}

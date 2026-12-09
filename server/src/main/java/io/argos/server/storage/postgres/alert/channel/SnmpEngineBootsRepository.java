/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.alert.channel;

import java.util.List;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The SNMP engine boot counter of this server: {@code settings} key {@link #KEY} (12 §5.14.2,
 * ADR-0011 C-317, docs/24 section 8.2), a JSON number shared by the SNMP trap channel and the
 * inform responses of the trap listener. RFC 3414 §2.2.2: it grows by one each time the engine
 * starts and stays at 2147483647 once it gets there.
 */
@Repository
public class SnmpEngineBootsRepository {

  /** The settings key. */
  public static final String KEY = "snmp.engine_boots";

  /** The largest value (RFC 3414: snmpEngineBoots never wraps). */
  public static final long MAX = 2_147_483_647L;

  private final JdbcTemplate jdbc;

  public SnmpEngineBootsRepository(DataSource dataSource) {
    this.jdbc = new JdbcTemplate(dataSource);
    this.jdbc.setQueryTimeout(10);
  }

  /** Increases the counter by one (1 the first time) in one statement and returns the new value. */
  public long increment() {
    List<Long> r =
        jdbc.query(
            "INSERT INTO argos.settings (key, value, updated_at) VALUES (?, '1'::jsonb, now())"
                + " ON CONFLICT (key) DO UPDATE SET value = to_jsonb(LEAST(?,"
                + " COALESCE((argos.settings.value #>> '{}')::bigint, 0) + 1)), updated_at = now()"
                + " RETURNING (value #>> '{}')::bigint",
            (rs, n) -> rs.getLong(1),
            KEY,
            MAX);
    return r.isEmpty() ? 1 : r.get(0);
  }

  /** The stored value, or 0 when it was never set. */
  public long current() {
    List<Long> r =
        jdbc.query(
            "SELECT (value #>> '{}')::bigint FROM argos.settings WHERE key = ?",
            (rs, n) -> rs.getLong(1),
            KEY);
    return r.isEmpty() ? 0 : r.get(0);
  }
}

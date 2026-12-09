/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.ndm;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * {@code ndm_trap_overrides} (V037, docs/24 section 8.5): an administrator's severity or ignore
 * setting per notification OID.
 */
@Repository
public class NdmTrapOverrideRepository {

  /** Overrides at most. */
  public static final int MAX_ROWS = 2_000;

  /**
   * One override.
   *
   * @param trapOid the numeric notification OID
   * @param severity info, warning or critical, or null (the definition's)
   * @param ignored whether the notifications are not stored
   * @param updatedBy the administrator, or null
   * @param updatedAt the last change
   */
  public record TrapOverride(
      String trapOid,
      @Nullable String severity,
      boolean ignored,
      @Nullable UUID updatedBy,
      Instant updatedAt) {}

  /**
   * One change.
   *
   * @param trapOid the numeric notification OID
   * @param severity info, warning or critical, or null
   * @param ignored whether to ignore
   */
  public record Change(String trapOid, @Nullable String severity, boolean ignored) {}

  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;

  public NdmTrapOverrideRepository(DataSource dataSource) {
    this.jdbc = new JdbcTemplate(dataSource);
    this.jdbc.setQueryTimeout(10);
    this.tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
  }

  /** Every override in OID text order. */
  public List<TrapOverride> list() {
    return jdbc.query(
        "SELECT trap_oid, severity, ignored, updated_by, updated_at FROM argos.ndm_trap_overrides"
            + " ORDER BY trap_oid LIMIT "
            + MAX_ROWS,
        (rs, n) ->
            new TrapOverride(
                rs.getString(1),
                rs.getString(2),
                rs.getBoolean(3),
                rs.getObject(4, UUID.class),
                rs.getTimestamp(5).toInstant()));
  }

  /**
   * Replaces every override by {@code changes} in one transaction (a change with neither a severity
   * nor ignore is not stored).
   */
  public void replaceAll(List<Change> changes, @Nullable UUID updatedBy) {
    tx.executeWithoutResult(
        s -> {
          jdbc.update("DELETE FROM argos.ndm_trap_overrides");
          for (Change c : changes) {
            if (c.severity() == null && !c.ignored()) {
              continue;
            }
            jdbc.update(
                "INSERT INTO argos.ndm_trap_overrides (trap_oid, severity, ignored, updated_by,"
                    + " updated_at) VALUES (?, ?, ?, ?, now())",
                c.trapOid(),
                c.severity(),
                c.ignored(),
                updatedBy);
          }
        });
  }
}

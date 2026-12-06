/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.alert.routing;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * {@code notification_policies}, {@code inhibition_rules} and {@code alert_policy_history}
 * (PostgreSQL V017, ADR-0010 C-274): the routing objects of the alert engine and their change
 * record. Every change writes its history row in the same transaction; creates and reorders hold a
 * transaction-scoped advisory lock so the count limits and the positions stay exact under
 * concurrent requests. Policy positions are kept contiguous from 0.
 */
@Repository
public class RoutingRepository {

  /** Seconds a statement may take. */
  static final int QUERY_TIMEOUT_SECONDS = 10;

  /** History rows a read returns at most. */
  public static final int MAX_HISTORY = 200;

  /** The advisory lock key of routing changes ({@code hashtext} of a constant). */
  private static final String LOCK =
      "SELECT pg_advisory_xact_lock(hashtext('argos.alert_routing'))";

  private static final String POLICY_COLUMNS =
      "p.id, p.position, p.name, p.enabled, p.spec::text, p.version, p.created_by, p.created_at,"
          + " p.updated_by, p.updated_at, u.username";

  private static final String INHIBITION_COLUMNS =
      "r.id, r.name, r.enabled, r.spec::text, r.version, r.created_by, r.created_at,"
          + " r.updated_by, r.updated_at, u.username";

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;

  public RoutingRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
    TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    tx.setTimeout(QUERY_TIMEOUT_SECONDS);
    this.transactions = tx;
  }

  /** The outcome of a create that checks a count limit. */
  public enum CreateResult {
    /** Inserted. */
    CREATED,
    /** The limit is reached; nothing was written. */
    LIMIT_REACHED
  }

  // --- policies -------------------------------------------------------------------------------

  /** Every policy in position order. */
  public List<PolicyRow> policies() {
    return jdbc.query(
        "SELECT "
            + POLICY_COLUMNS
            + " FROM argos.notification_policies p LEFT JOIN argos.users u ON u.id ="
            + " p.updated_by ORDER BY p.position, p.id",
        RoutingRepository::policyRow);
  }

  /** One policy. */
  public Optional<PolicyRow> policy(UUID id) {
    return jdbc
        .query(
            "SELECT "
                + POLICY_COLUMNS
                + " FROM argos.notification_policies p LEFT JOIN argos.users u ON u.id ="
                + " p.updated_by WHERE p.id = ?",
            RoutingRepository::policyRow,
            id)
        .stream()
        .findFirst();
  }

  /** Inserts a policy at the end of the list unless {@code max} policies exist. */
  public CreateResult insertPolicy(
      UUID id, String name, boolean enabled, String specJson, int max, UUID actor) {
    return transactions.execute(
        status -> {
          jdbc.execute(LOCK);
          Integer n =
              jdbc.queryForObject(
                  "SELECT count(*) FROM argos.notification_policies", Integer.class);
          int count = n == null ? 0 : n;
          if (count >= max) {
            return CreateResult.LIMIT_REACHED;
          }
          jdbc.update(
              "INSERT INTO argos.notification_policies (id, position, name, enabled, spec,"
                  + " version, created_by, created_at, updated_by, updated_at)"
                  + " VALUES (?, ?, ?, ?, CAST(? AS jsonb), 1, ?, now(), ?, now())",
              id,
              count,
              name,
              enabled,
              specJson,
              actor,
              actor);
          history("policy", id, name, 1, "created", specJson, actor);
          return CreateResult.CREATED;
        });
  }

  /**
   * Replaces a policy's spec, raises its version and writes the history.
   *
   * @return the new version, or empty when the policy does not exist
   */
  public Optional<Integer> updatePolicy(
      UUID id, String name, boolean enabled, String specJson, UUID actor) {
    return Optional.ofNullable(
        transactions.execute(
            status -> {
              List<Integer> v =
                  jdbc.query(
                      "UPDATE argos.notification_policies SET name = ?, enabled = ?, spec ="
                          + " CAST(? AS jsonb), version = version + 1, updated_by = ?,"
                          + " updated_at = now() WHERE id = ? RETURNING version",
                      (rs, i) -> rs.getInt(1),
                      name,
                      enabled,
                      specJson,
                      actor,
                      id);
              if (v.isEmpty()) {
                return null;
              }
              history("policy", id, name, v.get(0), "updated", specJson, actor);
              return v.get(0);
            }));
  }

  /** Deletes a policy, closes the gap in the positions and writes the history. */
  public boolean deletePolicy(UUID id, UUID actor) {
    return Boolean.TRUE.equals(
        transactions.execute(
            status -> {
              jdbc.execute(LOCK);
              List<Object[]> gone =
                  jdbc.query(
                      "DELETE FROM argos.notification_policies WHERE id = ?"
                          + " RETURNING position, name, version, spec::text",
                      (rs, i) ->
                          new Object[] {
                            rs.getInt(1), rs.getString(2), rs.getInt(3), rs.getString(4)
                          },
                      id);
              if (gone.isEmpty()) {
                return false;
              }
              Object[] row = gone.get(0);
              jdbc.update(
                  "UPDATE argos.notification_policies SET position = position - 1"
                      + " WHERE position > ?",
                  row[0]);
              history(
                  "policy",
                  id,
                  (String) row[1],
                  (Integer) row[2],
                  "deleted",
                  (String) row[3],
                  actor);
              return true;
            }));
  }

  /**
   * Sets the order of the policies: {@code ids} must name every policy once.
   *
   * @return false when {@code ids} is not exactly the set of the stored policies (nothing changed)
   */
  public boolean reorder(List<UUID> ids, String orderJson, UUID actor) {
    return Boolean.TRUE.equals(
        transactions.execute(
            status -> {
              jdbc.execute(LOCK);
              Set<UUID> stored =
                  new HashSet<>(
                      jdbc.query(
                          "SELECT id FROM argos.notification_policies",
                          (rs, i) -> rs.getObject(1, UUID.class)));
              if (stored.size() != ids.size() || !stored.containsAll(ids)) {
                return false;
              }
              for (int i = 0; i < ids.size(); i++) {
                jdbc.update(
                    "UPDATE argos.notification_policies SET position = ?,"
                        + " updated_at = CASE WHEN position <> ? THEN now() ELSE updated_at END"
                        + " WHERE id = ?",
                    i,
                    i,
                    ids.get(i));
              }
              history("policy_order", null, null, null, "reordered", orderJson, actor);
              return true;
            }));
  }

  /** The number of stored policies. */
  public int policyCount() {
    Integer n =
        jdbc.queryForObject("SELECT count(*) FROM argos.notification_policies", Integer.class);
    return n == null ? 0 : n;
  }

  // --- inhibition rules -----------------------------------------------------------------------

  /** Every inhibition rule, oldest first. */
  public List<InhibitionRow> inhibitions() {
    return jdbc.query(
        "SELECT "
            + INHIBITION_COLUMNS
            + " FROM argos.inhibition_rules r LEFT JOIN argos.users u ON u.id = r.updated_by"
            + " ORDER BY r.created_at, r.id",
        RoutingRepository::inhibitionRow);
  }

  /** One inhibition rule. */
  public Optional<InhibitionRow> inhibition(UUID id) {
    return jdbc
        .query(
            "SELECT "
                + INHIBITION_COLUMNS
                + " FROM argos.inhibition_rules r LEFT JOIN argos.users u ON u.id = r.updated_by"
                + " WHERE r.id = ?",
            RoutingRepository::inhibitionRow,
            id)
        .stream()
        .findFirst();
  }

  /** Inserts an inhibition rule unless {@code max} rules exist. */
  public CreateResult insertInhibition(
      UUID id, String name, boolean enabled, String specJson, int max, UUID actor) {
    return transactions.execute(
        status -> {
          jdbc.execute(LOCK);
          Integer n =
              jdbc.queryForObject("SELECT count(*) FROM argos.inhibition_rules", Integer.class);
          if (n != null && n >= max) {
            return CreateResult.LIMIT_REACHED;
          }
          jdbc.update(
              "INSERT INTO argos.inhibition_rules (id, name, enabled, spec, version, created_by,"
                  + " created_at, updated_by, updated_at)"
                  + " VALUES (?, ?, ?, CAST(? AS jsonb), 1, ?, clock_timestamp(), ?, now())",
              id,
              name,
              enabled,
              specJson,
              actor,
              actor);
          history("inhibition", id, name, 1, "created", specJson, actor);
          return CreateResult.CREATED;
        });
  }

  /**
   * Replaces an inhibition rule's spec.
   *
   * @return the new version, or empty when the rule does not exist
   */
  public Optional<Integer> updateInhibition(
      UUID id, String name, boolean enabled, String specJson, UUID actor) {
    return Optional.ofNullable(
        transactions.execute(
            status -> {
              List<Integer> v =
                  jdbc.query(
                      "UPDATE argos.inhibition_rules SET name = ?, enabled = ?, spec ="
                          + " CAST(? AS jsonb), version = version + 1, updated_by = ?,"
                          + " updated_at = now() WHERE id = ? RETURNING version",
                      (rs, i) -> rs.getInt(1),
                      name,
                      enabled,
                      specJson,
                      actor,
                      id);
              if (v.isEmpty()) {
                return null;
              }
              history("inhibition", id, name, v.get(0), "updated", specJson, actor);
              return v.get(0);
            }));
  }

  /** Deletes an inhibition rule and writes the history. */
  public boolean deleteInhibition(UUID id, UUID actor) {
    return Boolean.TRUE.equals(
        transactions.execute(
            status -> {
              List<Object[]> gone =
                  jdbc.query(
                      "DELETE FROM argos.inhibition_rules WHERE id = ?"
                          + " RETURNING name, version, spec::text",
                      (rs, i) -> new Object[] {rs.getString(1), rs.getInt(2), rs.getString(3)},
                      id);
              if (gone.isEmpty()) {
                return false;
              }
              Object[] row = gone.get(0);
              history(
                  "inhibition",
                  id,
                  (String) row[0],
                  (Integer) row[1],
                  "deleted",
                  (String) row[2],
                  actor);
              return true;
            }));
  }

  // --- shared ---------------------------------------------------------------------------------

  /** The newest history rows, at most {@code limit} (capped at {@value #MAX_HISTORY}). */
  public List<HistoryRow> history(int limit) {
    return jdbc.query(
        "SELECT h.id, h.object_kind, h.object_id, h.name, h.version, h.action, h.changed_by,"
            + " u.username, h.changed_at FROM argos.alert_policy_history h"
            + " LEFT JOIN argos.users u ON u.id = h.changed_by"
            + " ORDER BY h.changed_at DESC, h.id DESC LIMIT ?",
        (rs, i) -> {
          int v = rs.getInt(5);
          Integer version = rs.wasNull() ? null : v;
          return new HistoryRow(
              rs.getObject(1, UUID.class),
              rs.getString(2),
              rs.getObject(3, UUID.class),
              rs.getString(4),
              version,
              rs.getString(6),
              rs.getObject(7, UUID.class),
              rs.getString(8),
              instant(rs.getTimestamp(9)));
        },
        Math.max(1, Math.min(limit, MAX_HISTORY)));
  }

  /** The given channel ids that exist and are not deleted. */
  public Set<UUID> liveChannels(Collection<UUID> ids) {
    if (ids.isEmpty()) {
      return Set.of();
    }
    return new HashSet<>(
        jdbc.query(
            "SELECT id FROM argos.notification_channels WHERE deleted_at IS NULL"
                + " AND id = ANY(CAST(? AS uuid[]))",
            (rs, i) -> rs.getObject(1, UUID.class),
            (Object) ids.stream().map(UUID::toString).toArray(String[]::new)));
  }

  /** The given team ids that exist (V023, ADR-0010 C-284 (5): policy team targets). */
  public Set<UUID> liveTeams(Collection<UUID> ids) {
    if (ids.isEmpty()) {
      return Set.of();
    }
    return new HashSet<>(
        jdbc.query(
            "SELECT id FROM argos.teams WHERE id = ANY(CAST(? AS uuid[]))",
            (rs, i) -> rs.getObject(1, UUID.class),
            (Object) ids.stream().map(UUID::toString).toArray(String[]::new)));
  }

  /** The given user ids of users that are not deleted (C-284 (5): policy user targets). */
  public Set<UUID> liveUsers(Collection<UUID> ids) {
    if (ids.isEmpty()) {
      return Set.of();
    }
    return new HashSet<>(
        jdbc.query(
            "SELECT id FROM argos.users WHERE deleted_at IS NULL AND id = ANY(CAST(? AS uuid[]))",
            (rs, i) -> rs.getObject(1, UUID.class),
            (Object) ids.stream().map(UUID::toString).toArray(String[]::new)));
  }

  /**
   * The names of the notification policies whose {@code spec.teams} names the team, in position
   * order (C-284 (7): deleting such a team answers 409 {@code in_use}).
   */
  public List<String> policiesReferencingTeam(UUID teamId) {
    return referencing("teams", teamId);
  }

  /**
   * The names of the notification policies whose {@code spec.users} names the user, in position
   * order (C-284 (7): deleting such a user answers 409 {@code in_use}).
   */
  public List<String> policiesReferencingUser(UUID userId) {
    return referencing("users", userId);
  }

  private List<String> referencing(String field, UUID id) {
    return jdbc.query(
        "SELECT name FROM argos.notification_policies WHERE COALESCE(spec->?, '[]'::jsonb) @>"
            + " to_jsonb(CAST(? AS text)) OR EXISTS (SELECT 1 FROM"
            + " jsonb_array_elements(COALESCE(spec->'escalation', '[]'::jsonb)) st WHERE"
            + " COALESCE(st->?, '[]'::jsonb) @> to_jsonb(CAST(? AS text))) ORDER BY position, id",
        (rs, i) -> rs.getString(1),
        field,
        id.toString(),
        field,
        id.toString());
  }

  private void history(
      String kind,
      UUID objectId,
      String name,
      Integer version,
      String action,
      String specJson,
      UUID actor) {
    jdbc.update(
        "INSERT INTO argos.alert_policy_history (id, object_kind, object_id, name, version,"
            + " action, spec, changed_by, changed_at)"
            + " VALUES (?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, clock_timestamp())",
        UUID.randomUUID(),
        kind,
        objectId,
        name,
        version,
        action,
        specJson,
        actor);
  }

  private static PolicyRow policyRow(ResultSet rs, int i) throws SQLException {
    return new PolicyRow(
        rs.getObject(1, UUID.class),
        rs.getInt(2),
        rs.getString(3),
        rs.getBoolean(4),
        rs.getString(5),
        rs.getInt(6),
        rs.getObject(7, UUID.class),
        instant(rs.getTimestamp(8)),
        rs.getObject(9, UUID.class),
        instant(rs.getTimestamp(10)),
        rs.getString(11));
  }

  private static InhibitionRow inhibitionRow(ResultSet rs, int i) throws SQLException {
    return new InhibitionRow(
        rs.getObject(1, UUID.class),
        rs.getString(2),
        rs.getBoolean(3),
        rs.getString(4),
        rs.getInt(5),
        rs.getObject(6, UUID.class),
        instant(rs.getTimestamp(7)),
        rs.getObject(8, UUID.class),
        instant(rs.getTimestamp(9)),
        rs.getString(10));
  }

  private static Instant instant(Timestamp t) {
    return t == null ? null : t.toInstant();
  }

  /**
   * One stored policy.
   *
   * @param id the policy id
   * @param position its place (0 first)
   * @param name the name
   * @param enabled whether it is evaluated
   * @param specJson the canonical policy JSON
   * @param version raised by every change
   * @param createdBy the creating user
   * @param createdAt creation time
   * @param updatedBy the user of the last change
   * @param updatedAt the last change
   * @param updatedByName that user's name, or null
   */
  public record PolicyRow(
      UUID id,
      int position,
      String name,
      boolean enabled,
      String specJson,
      int version,
      UUID createdBy,
      Instant createdAt,
      UUID updatedBy,
      Instant updatedAt,
      String updatedByName) {}

  /**
   * One stored inhibition rule.
   *
   * @param id the rule id
   * @param name the name
   * @param enabled whether it is applied
   * @param specJson the canonical rule JSON
   * @param version raised by every change
   * @param createdBy the creating user
   * @param createdAt creation time
   * @param updatedBy the user of the last change
   * @param updatedAt the last change
   * @param updatedByName that user's name, or null
   */
  public record InhibitionRow(
      UUID id,
      String name,
      boolean enabled,
      String specJson,
      int version,
      UUID createdBy,
      Instant createdAt,
      UUID updatedBy,
      Instant updatedAt,
      String updatedByName) {}

  /**
   * One change of the routing objects.
   *
   * @param id the row id
   * @param objectKind policy, inhibition or policy_order
   * @param objectId the policy or rule, null for policy_order
   * @param name its name at the change, or null
   * @param version its version after the change, or null
   * @param action created, updated, deleted or reordered
   * @param changedBy the user
   * @param changedByName that user's name, or null
   * @param changedAt when
   */
  public record HistoryRow(
      UUID id,
      String objectKind,
      UUID objectId,
      String name,
      Integer version,
      String action,
      UUID changedBy,
      String changedByName,
      Instant changedAt) {}
}

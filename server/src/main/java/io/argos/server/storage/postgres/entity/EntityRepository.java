/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.entity;

import io.argos.server.entity.EntityStore;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.RelationKind;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The entity catalog tables of V028 ({@code entities}, {@code entity_sources}, {@code entity_tags},
 * {@code entity_relations}, {@code entity_aliases}, {@code team_entities}) and the rows the catalog
 * reads from {@code apps}, {@code instances}, {@code teams}, {@code team_apps}, {@code
 * team_members} and the {@code db_target} rows of {@code dictionary} (ADR-0011 C-295 (1)).
 *
 * <p>Every statement has a {@value #QUERY_TIMEOUT_SECONDS} s timeout; a write-behind batch and each
 * administration change run in one transaction of at most {@value #TRANSACTION_TIMEOUT_SECONDS} s.
 * Row values that a producer sends are bound as parameters only.
 */
@Repository
public class EntityRepository implements EntityStore {

  /** Seconds a statement may take. */
  static final int QUERY_TIMEOUT_SECONDS = 15;

  /** Seconds a transaction may take before it is rolled back. */
  static final int TRANSACTION_TIMEOUT_SECONDS = 30;

  private static final Logger LOG = LoggerFactory.getLogger(EntityRepository.class);

  private static final String UPSERT_ENTITY =
      "INSERT INTO argos.entities (entity_id, kind, identity_key, name, env, app_id, instance_id,"
          + " first_seen, last_seen) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)"
          + " ON CONFLICT (entity_id) DO UPDATE SET name = EXCLUDED.name,"
          + " env = COALESCE(EXCLUDED.env, argos.entities.env),"
          + " app_id = COALESCE(EXCLUDED.app_id, argos.entities.app_id),"
          + " instance_id = COALESCE(EXCLUDED.instance_id, argos.entities.instance_id),"
          + " first_seen = LEAST(argos.entities.first_seen, EXCLUDED.first_seen),"
          + " last_seen = GREATEST(argos.entities.last_seen, EXCLUDED.last_seen)";

  private static final String UPSERT_SOURCE =
      "INSERT INTO argos.entity_sources (entity_id, source, first_seen, last_seen)"
          + " SELECT ?, ?, ?, ? WHERE EXISTS (SELECT 1 FROM argos.entities WHERE entity_id = ?)"
          + " ON CONFLICT (entity_id, source) DO UPDATE SET"
          + " first_seen = LEAST(argos.entity_sources.first_seen, EXCLUDED.first_seen),"
          + " last_seen = GREATEST(argos.entity_sources.last_seen, EXCLUDED.last_seen)";

  private static final String DELETE_TAGS =
      "DELETE FROM argos.entity_tags WHERE entity_id = ? AND source = ?";

  private static final String INSERT_TAG =
      "INSERT INTO argos.entity_tags (entity_id, source, key, value, updated_at)"
          + " SELECT ?, ?, ?, ?, ? WHERE EXISTS (SELECT 1 FROM argos.entities WHERE entity_id = ?)";

  private static final String DELETE_RELATION =
      "DELETE FROM argos.entity_relations WHERE from_id = ? AND rel = ? AND to_id = ? AND source = ?";

  private static final String UPSERT_RELATION =
      "INSERT INTO argos.entity_relations (from_id, rel, to_id, source, first_seen, last_seen)"
          + " SELECT ?, ?, ?, ?, ?, ? WHERE EXISTS (SELECT 1 FROM argos.entities WHERE entity_id = ?)"
          + " AND EXISTS (SELECT 1 FROM argos.entities WHERE entity_id = ?)"
          + " ON CONFLICT (from_id, rel, to_id, source) DO UPDATE SET"
          + " first_seen = LEAST(argos.entity_relations.first_seen, EXCLUDED.first_seen),"
          + " last_seen = GREATEST(argos.entity_relations.last_seen, EXCLUDED.last_seen)";

  private static final String DELETE_ENTITY = "DELETE FROM argos.entities WHERE entity_id = ?";

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;

  public EntityRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
    TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    tx.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
    this.transactions = tx;
  }

  // --- loads ----------------------------------------------------------------------------------

  @Override
  public Catalog loadCatalog() {
    List<StoredEntity> entities = new ArrayList<>();
    jdbc.query(
        "SELECT entity_id, kind, identity_key, name, env, app_id, instance_id, first_seen,"
            + " last_seen FROM argos.entities",
        rs -> {
          EntityKind kind = kind(rs.getString(2));
          if (kind == null) {
            return;
          }
          entities.add(
              new StoredEntity(
                  rs.getLong(1),
                  kind,
                  rs.getString(3),
                  rs.getString(4),
                  rs.getString(5),
                  intOrNull(rs, 6),
                  intOrNull(rs, 7),
                  instant(rs, 8),
                  instant(rs, 9)));
        });
    List<StoredSource> sources = new ArrayList<>();
    jdbc.query(
        "SELECT entity_id, source, first_seen, last_seen FROM argos.entity_sources",
        rs -> {
          sources.add(
              new StoredSource(rs.getLong(1), rs.getString(2), instant(rs, 3), instant(rs, 4)));
        });
    List<StoredTag> tags = new ArrayList<>();
    jdbc.query(
        "SELECT entity_id, source, key, value FROM argos.entity_tags",
        rs -> {
          tags.add(new StoredTag(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)));
        });
    List<StoredRelation> relations = new ArrayList<>();
    jdbc.query(
        "SELECT from_id, rel, to_id, source, first_seen, last_seen FROM argos.entity_relations",
        rs -> {
          RelationKind rel = relation(rs.getString(2));
          if (rel == null) {
            return;
          }
          relations.add(
              new StoredRelation(
                  rs.getLong(1),
                  rel,
                  rs.getLong(3),
                  rs.getString(4),
                  instant(rs, 5),
                  instant(rs, 6)));
        });
    List<StoredAlias> aliases = new ArrayList<>();
    jdbc.query(
        "SELECT kind, alias_key, entity_id, source FROM argos.entity_aliases",
        rs -> {
          EntityKind kind = kind(rs.getString(1));
          if (kind != null) {
            aliases.add(new StoredAlias(kind, rs.getString(2), rs.getLong(3), rs.getString(4)));
          }
        });
    List<TeamAssignment> teams = new ArrayList<>();
    jdbc.query(
        "SELECT team_id, entity_id FROM argos.team_entities",
        rs -> {
          teams.add(new TeamAssignment(rs.getObject(1, UUID.class), rs.getLong(2)));
        });
    return new Catalog(entities, sources, tags, relations, aliases, teams);
  }

  @Override
  public Context loadContext() {
    List<AppInfo> apps =
        jdbc.query(
            "SELECT id, name, env, app_group, deleted_at IS NOT NULL, created_at FROM argos.apps",
            (rs, i) ->
                new AppInfo(
                    rs.getInt(1),
                    rs.getString(2),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getBoolean(5),
                    instant(rs, 6)));
    List<InstanceInfo> instances =
        jdbc.query(
            "SELECT id, app_id, name, host, version_tag, first_seen_at, last_seen_at,"
                + " archived_at IS NOT NULL FROM argos.instances",
            (rs, i) ->
                new InstanceInfo(
                    rs.getInt(1),
                    rs.getInt(2),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getString(5),
                    instant(rs, 6),
                    instantOrNull(rs, 7),
                    rs.getBoolean(8)));
    List<TeamInfo> teams =
        jdbc.query(
            "SELECT id, name FROM argos.teams",
            (rs, i) -> new TeamInfo(rs.getObject(1, UUID.class), rs.getString(2)));
    List<TeamService> services =
        jdbc.query(
            "SELECT team_id, app_id, app_group FROM argos.team_apps",
            (rs, i) ->
                new TeamService(rs.getObject(1, UUID.class), intOrNull(rs, 2), rs.getString(3)));
    List<TeamMember> members =
        jdbc.query(
            "SELECT m.team_id, m.user_id FROM argos.team_members m"
                + " JOIN argos.users u ON u.id = m.user_id WHERE u.deleted_at IS NULL",
            (rs, i) -> new TeamMember(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)));
    return new Context(apps, instances, teams, services, members);
  }

  @Override
  public List<DbTargetEntry> dbTargets(int max) {
    return jdbc.query(
        "SELECT app_id, text, last_seen FROM argos.dictionary WHERE kind = 'db_target'"
            + " ORDER BY last_seen DESC LIMIT ?",
        (rs, i) -> new DbTargetEntry(rs.getInt(1), rs.getString(2), instant(rs, 3)),
        max);
  }

  // --- write-behind ---------------------------------------------------------------------------

  @Override
  public void apply(Writes w) {
    if (w.isEmpty()) {
      return;
    }
    transactions.executeWithoutResult(
        status -> {
          if (!w.entityDeletes().isEmpty()) {
            List<Object[]> rows = new ArrayList<>();
            for (long id : w.entityDeletes()) {
              rows.add(new Object[] {id});
            }
            jdbc.batchUpdate(DELETE_ENTITY, rows);
          }
          if (!w.entities().isEmpty()) {
            List<Object[]> rows = new ArrayList<>();
            for (StoredEntity e : w.entities()) {
              rows.add(
                  new Object[] {
                    e.id(),
                    e.kind().key(),
                    e.identityKey(),
                    e.name(),
                    e.env(),
                    e.appId(),
                    e.instanceId(),
                    Timestamp.from(e.firstSeen()),
                    Timestamp.from(e.lastSeen())
                  });
            }
            jdbc.batchUpdate(UPSERT_ENTITY, rows);
          }
          if (!w.sources().isEmpty()) {
            List<Object[]> rows = new ArrayList<>();
            for (StoredSource s : w.sources()) {
              rows.add(
                  new Object[] {
                    s.entityId(),
                    s.source(),
                    Timestamp.from(s.firstSeen()),
                    Timestamp.from(s.lastSeen()),
                    s.entityId()
                  });
            }
            jdbc.batchUpdate(UPSERT_SOURCE, rows);
          }
          if (!w.tags().isEmpty()) {
            List<Object[]> deletes = new ArrayList<>();
            List<Object[]> inserts = new ArrayList<>();
            Timestamp now = Timestamp.from(Instant.now());
            for (TagReplacement t : w.tags()) {
              deletes.add(new Object[] {t.entityId(), t.source()});
              for (Map.Entry<String, String> e : t.tags().entrySet()) {
                inserts.add(
                    new Object[] {
                      t.entityId(), t.source(), e.getKey(), e.getValue(), now, t.entityId()
                    });
              }
            }
            jdbc.batchUpdate(DELETE_TAGS, deletes);
            if (!inserts.isEmpty()) {
              jdbc.batchUpdate(INSERT_TAG, inserts);
            }
          }
          if (!w.relationDeletes().isEmpty()) {
            List<Object[]> rows = new ArrayList<>();
            for (RelationKey k : w.relationDeletes()) {
              rows.add(new Object[] {k.fromId(), k.relation().key(), k.toId(), k.source()});
            }
            jdbc.batchUpdate(DELETE_RELATION, rows);
          }
          if (!w.relations().isEmpty()) {
            List<Object[]> rows = new ArrayList<>();
            for (StoredRelation r : w.relations()) {
              rows.add(
                  new Object[] {
                    r.fromId(),
                    r.relation().key(),
                    r.toId(),
                    r.source(),
                    Timestamp.from(r.firstSeen()),
                    Timestamp.from(r.lastSeen()),
                    r.fromId(),
                    r.toId()
                  });
            }
            jdbc.batchUpdate(UPSERT_RELATION, rows);
          }
        });
  }

  // --- administration -------------------------------------------------------------------------

  @Override
  public void replaceAdminTags(long entityId, Map<String, String> tags, Instant now) {
    Timestamp ts = Timestamp.from(now);
    transactions.executeWithoutResult(
        status -> {
          jdbc.update(DELETE_TAGS, entityId, "admin");
          for (Map.Entry<String, String> e : tags.entrySet()) {
            jdbc.update(INSERT_TAG, entityId, "admin", e.getKey(), e.getValue(), ts, entityId);
          }
          jdbc.update(UPSERT_SOURCE, entityId, "admin", ts, ts, entityId);
        });
  }

  @Override
  public boolean replaceTeamEntities(
      UUID teamId, EntityKind kind, Set<Long> entityIds, @Nullable UUID actor) {
    Boolean done =
        transactions.execute(
            status -> {
              List<UUID> team =
                  jdbc.query(
                      "SELECT id FROM argos.teams WHERE id = ? FOR UPDATE",
                      (rs, i) -> rs.getObject(1, UUID.class),
                      teamId);
              if (team.isEmpty()) {
                return false;
              }
              // Rows of this kind only: network devices are assigned on the device (C-307 PD-5),
              // databases and hosts each by their own list.
              jdbc.update(
                  "DELETE FROM argos.team_entities te WHERE te.team_id = ?"
                      + " AND NOT (te.entity_id = ANY(?)) AND EXISTS (SELECT 1 FROM"
                      + " argos.entities e WHERE e.entity_id = te.entity_id AND e.kind = ?)",
                  ps -> {
                    ps.setObject(1, teamId);
                    ps.setArray(2, ps.getConnection().createArrayOf("bigint", entityIds.toArray()));
                    ps.setString(3, kind.key());
                  });
              for (long id : entityIds) {
                jdbc.update(
                    "INSERT INTO argos.team_entities (team_id, entity_id, added_by)"
                        + " SELECT ?, ?, ? WHERE EXISTS (SELECT 1 FROM argos.entities WHERE"
                        + " entity_id = ?) ON CONFLICT (team_id, entity_id) DO NOTHING",
                    teamId,
                    id,
                    actor,
                    id);
              }
              jdbc.update("UPDATE argos.teams SET updated_at = now() WHERE id = ?", teamId);
              return true;
            });
    return Boolean.TRUE.equals(done);
  }

  @Override
  public Set<UUID> replaceEntityTeams(long entityId, Set<UUID> teamIds, @Nullable UUID actor) {
    Set<UUID> missing =
        transactions.execute(
            status -> {
              Set<UUID> found = new HashSet<>();
              if (!teamIds.isEmpty()) {
                // FOR SHARE: a team deleted meanwhile waits for this transaction.
                jdbc.query(
                    "SELECT id FROM argos.teams WHERE id = ANY(?) FOR SHARE",
                    (PreparedStatement ps) ->
                        ps.setArray(1, ps.getConnection().createArrayOf("uuid", teamIds.toArray())),
                    rs -> {
                      found.add(rs.getObject(1, UUID.class));
                    });
              }
              Set<UUID> absent = new LinkedHashSet<>(teamIds);
              absent.removeAll(found);
              if (!absent.isEmpty()) {
                return absent;
              }
              Set<UUID> changed = new HashSet<>();
              jdbc.query(
                  "DELETE FROM argos.team_entities WHERE entity_id = ? AND NOT (team_id = ANY(?))"
                      + " RETURNING team_id",
                  (PreparedStatement ps) -> {
                    ps.setLong(1, entityId);
                    ps.setArray(2, ps.getConnection().createArrayOf("uuid", teamIds.toArray()));
                  },
                  rs -> {
                    changed.add(rs.getObject(1, UUID.class));
                  });
              for (UUID team : teamIds) {
                int added =
                    jdbc.update(
                        "INSERT INTO argos.team_entities (team_id, entity_id, added_by)"
                            + " SELECT ?, ?, ? WHERE EXISTS (SELECT 1 FROM argos.entities WHERE"
                            + " entity_id = ?) ON CONFLICT (team_id, entity_id) DO NOTHING",
                        team,
                        entityId,
                        actor,
                        entityId);
                if (added > 0) {
                  changed.add(team);
                }
              }
              if (!changed.isEmpty()) {
                jdbc.update(
                    "UPDATE argos.teams SET updated_at = now() WHERE id = ANY(?)",
                    ps ->
                        ps.setArray(
                            1, ps.getConnection().createArrayOf("uuid", changed.toArray())));
              }
              return Set.<UUID>of();
            });
    return missing == null ? Set.of() : missing;
  }

  @Override
  public List<TeamInfo> teams(int max) {
    return jdbc.query(
        "SELECT id, name FROM argos.teams ORDER BY lower(name), id LIMIT ?",
        (rs, i) -> new TeamInfo(rs.getObject(1, UUID.class), rs.getString(2)),
        max);
  }

  @Override
  public void addAlias(
      EntityKind kind,
      String aliasKey,
      long entityId,
      String source,
      @Nullable Long merged,
      @Nullable UUID actor,
      Instant now) {
    Timestamp ts = Timestamp.from(now);
    transactions.executeWithoutResult(
        status -> {
          if (merged != null && merged != entityId) {
            long m = merged;
            // Move what the merged entity had, then delete it (its tags, sources and the rest
            // cascade).
            jdbc.update(
                "INSERT INTO argos.entity_relations (from_id, rel, to_id, source, first_seen,"
                    + " last_seen) SELECT ?, rel, to_id, source, first_seen, last_seen FROM"
                    + " argos.entity_relations WHERE from_id = ? AND to_id <> ?"
                    + " ON CONFLICT (from_id, rel, to_id, source) DO UPDATE SET last_seen ="
                    + " GREATEST(argos.entity_relations.last_seen, EXCLUDED.last_seen)",
                entityId,
                m,
                entityId);
            jdbc.update(
                "INSERT INTO argos.entity_relations (from_id, rel, to_id, source, first_seen,"
                    + " last_seen) SELECT from_id, rel, ?, source, first_seen, last_seen FROM"
                    + " argos.entity_relations WHERE to_id = ? AND from_id <> ?"
                    + " ON CONFLICT (from_id, rel, to_id, source) DO UPDATE SET last_seen ="
                    + " GREATEST(argos.entity_relations.last_seen, EXCLUDED.last_seen)",
                entityId,
                m,
                entityId);
            jdbc.update(
                "INSERT INTO argos.team_entities (team_id, entity_id, added_by, added_at)"
                    + " SELECT team_id, ?, added_by, added_at FROM argos.team_entities"
                    + " WHERE entity_id = ? ON CONFLICT (team_id, entity_id) DO NOTHING",
                entityId,
                m);
            jdbc.update(
                "UPDATE argos.entity_aliases SET entity_id = ? WHERE entity_id = ?", entityId, m);
            // Rack items follow the merge (V040; the delete trigger would mark them deleted).
            jdbc.update(
                "UPDATE argos.facility_rack_items SET entity_id = ? WHERE entity_id = ?",
                entityId,
                m);
            jdbc.update(DELETE_ENTITY, m);
          }
          jdbc.update(
              "INSERT INTO argos.entity_aliases (kind, alias_key, entity_id, source, created_by,"
                  + " created_at) VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (kind, alias_key) DO UPDATE"
                  + " SET entity_id = EXCLUDED.entity_id, source = EXCLUDED.source,"
                  + " created_by = EXCLUDED.created_by, created_at = EXCLUDED.created_at",
              kind.key(),
              aliasKey,
              entityId,
              source,
              actor,
              ts);
          jdbc.update(UPSERT_SOURCE, entityId, source, ts, ts, entityId);
        });
    LOG.debug(
        "Alias added to entity {} ({} merged)",
        Long.toUnsignedString(entityId),
        merged == null ? "none" : Long.toUnsignedString(merged));
  }

  @Override
  public boolean removeAlias(EntityKind kind, String aliasKey, String source) {
    return jdbc.update(
            "DELETE FROM argos.entity_aliases WHERE kind = ? AND alias_key = ? AND source = ?",
            kind.key(),
            aliasKey,
            source)
        > 0;
  }

  // --- helpers --------------------------------------------------------------------------------

  private static @Nullable EntityKind kind(String key) {
    try {
      return EntityKind.of(key);
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  private static @Nullable RelationKind relation(String key) {
    try {
      return RelationKind.of(key);
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  private static @Nullable Integer intOrNull(ResultSet rs, int column) throws SQLException {
    int v = rs.getInt(column);
    return rs.wasNull() ? null : v;
  }

  private static Instant instant(ResultSet rs, int column) throws SQLException {
    Timestamp t = rs.getTimestamp(column);
    return t == null ? Instant.EPOCH : t.toInstant();
  }

  private static @Nullable Instant instantOrNull(ResultSet rs, int column) throws SQLException {
    Timestamp t = rs.getTimestamp(column);
    return t == null ? null : t.toInstant();
  }
}

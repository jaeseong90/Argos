/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.dbm;

import io.argos.server.dbm.text.SqlSignatures;
import io.argos.server.entity.api.DatabaseIdentity;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityView;
import io.argos.server.entity.api.RelationKind;
import io.argos.server.storage.postgres.dbm.DbmRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The background work of the Database Monitoring core (docs/21 sections 4 and 6, ADR-0011 C-306):
 *
 * <ul>
 *   <li>the cleanup (every 6 hours): texts unused for 90 days, setting changes older than 400 days,
 *       application links not confirmed for 7 days, in batches;
 *   <li>the APM link (every 5 minutes): the agents' SQL dictionary statements of the applications
 *       whose services use a monitored database (USES relations from the agent's {@code db_target},
 *       also through the cluster the instance belongs to) are signed with the database's dialect; a
 *       signature the database has a text for becomes a link (application, statement id, database,
 *       signature). Statements of other databases never link, so equal SQL of two databases stays
 *       apart.
 * </ul>
 *
 * Failures are one WARN line with the error class and the next run retries.
 */
@Component
public class DbmJobs {

  private static final Logger LOG = LoggerFactory.getLogger(DbmJobs.class);

  /** How long a text stays after its last use. */
  public static final Duration TEXT_RETENTION = Duration.ofDays(90);

  /** How long a setting change stays. */
  public static final Duration HISTORY_RETENTION = Duration.ofDays(400);

  /** How long a link stays without being confirmed. */
  public static final Duration LINK_RETENTION = Duration.ofDays(7);

  /** The agent statements a link run reads: those seen in the last day. */
  static final Duration AGENT_SQL_WINDOW = Duration.ofDays(1);

  /** Events kept (V041, ADR-0011 C-323); also the roles of targets not read since. */
  public static final Duration EVENT_RETENTION = Duration.ofDays(90);

  /** Plan cost baselines not written since this long are deleted (the plan retention). */
  public static final Duration BASELINE_RETENTION = Duration.ofDays(30);

  /** Rows of one cleanup statement. */
  static final int CLEANUP_BATCH = 10_000;

  /** Cleanup statements of one table per run at most. */
  static final int CLEANUP_ROUNDS = 100;

  /** Databases of one link run at most. */
  static final int MAX_DATABASES = 5_000;

  /** Agent statements of one database per link run at most. */
  static final int MAX_AGENT_SQL = 20_000;

  /** Signatures of one lookup. */
  static final int LOOKUP_BATCH = 1_000;

  /** Signed agent statements kept between runs. */
  static final int MAX_SIGNED = 100_000;

  private final ObjectProvider<DbmRepository> repository;
  private final ObjectProvider<EntityRegistry> registry;
  private final Clock clock;
  private final Map<String, Long> signed =
      new LinkedHashMap<>(16, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
          return size() > MAX_SIGNED;
        }
      };

  public DbmJobs(
      ObjectProvider<DbmRepository> repository,
      ObjectProvider<EntityRegistry> registry,
      Clock clock) {
    this.repository = repository;
    this.registry = registry;
    this.clock = clock;
  }

  /** What one cleanup deleted. */
  public record Cleanup(long texts, long history, long links) {}

  /** What one link run did. */
  public record Linked(int databases, int statements, int links) {}

  /** The scheduled cleanup. */
  @Scheduled(fixedDelayString = "PT6H", initialDelayString = "PT15M")
  public void scheduledCleanup() {
    cleanup();
  }

  /** The scheduled link run. */
  @Scheduled(fixedDelayString = "PT5M", initialDelayString = "PT2M")
  public void scheduledLink() {
    link();
  }

  /** One cleanup at the server clock's now. */
  public Cleanup cleanup() {
    DbmRepository r = repository.getIfAvailable();
    if (r == null) {
      return new Cleanup(0, 0, 0);
    }
    Instant now = clock.instant();
    long texts = 0;
    long history = 0;
    long links = 0;
    try {
      texts = rounds(() -> r.cleanupTexts(now.minus(TEXT_RETENTION), CLEANUP_BATCH));
      history = rounds(() -> r.cleanupHistory(now.minus(HISTORY_RETENTION), CLEANUP_BATCH));
      links = r.cleanupLinks(now.minus(LINK_RETENTION));
      long events = rounds(() -> r.cleanupEvents(now.minus(EVENT_RETENTION), CLEANUP_BATCH));
      long baselines =
          rounds(() -> r.cleanupBaselines(now.minus(BASELINE_RETENTION), CLEANUP_BATCH));
      long roles = r.cleanupRoles(now.minus(EVENT_RETENTION));
      if (events + baselines + roles > 0) {
        LOG.info(
            "Database Monitoring cleanup deleted {} events, {} plan baselines and {} roles",
            events,
            baselines,
            roles);
      }
    } catch (RuntimeException e) {
      LOG.warn("Database Monitoring cleanup failed: {}", e.getClass().getSimpleName());
    }
    if (texts + history + links > 0) {
      LOG.info(
          "Database Monitoring cleanup deleted {} texts, {} setting changes and {} links",
          texts,
          history,
          links);
    }
    return new Cleanup(texts, history, links);
  }

  private interface Batch {
    int run();
  }

  private static long rounds(Batch batch) {
    long total = 0;
    for (int i = 0; i < CLEANUP_ROUNDS; i++) {
      int n = batch.run();
      total += n;
      if (n < CLEANUP_BATCH) {
        break;
      }
    }
    return total;
  }

  /** One link run at the server clock's now. */
  public synchronized Linked link() {
    DbmRepository r = repository.getIfAvailable();
    EntityRegistry e = registry.getIfAvailable();
    if (r == null || e == null) {
      return new Linked(0, 0, 0);
    }
    Instant now = clock.instant();
    int databases = 0;
    int statements = 0;
    int links = 0;
    try {
      for (long entity : r.entitiesWithTexts(MAX_DATABASES)) {
        Optional<EntityView> view = e.find(entity);
        if (view.isEmpty() || view.get().kind() != EntityKind.DATABASE) {
          continue;
        }
        Set<Integer> apps = relatedApps(e, entity);
        if (apps.isEmpty()) {
          continue;
        }
        databases++;
        int dialect = SqlSignatures.dialect(vendor(view.get().identityKey()));
        List<DbmRepository.AgentSql> sql =
            r.agentSql(apps, now.minus(AGENT_SQL_WINDOW), MAX_AGENT_SQL);
        statements += sql.size();
        Map<Long, List<DbmRepository.AgentSql>> bySignature = new HashMap<>();
        for (DbmRepository.AgentSql s : sql) {
          long signature = sign(s, dialect);
          if (signature != 0) {
            bySignature.computeIfAbsent(signature, k -> new ArrayList<>()).add(s);
          }
        }
        List<Long> signatures = new ArrayList<>(bySignature.keySet());
        List<DbmRepository.LinkRow> rows = new ArrayList<>();
        for (int i = 0; i < signatures.size(); i += LOOKUP_BATCH) {
          List<Long> part = signatures.subList(i, Math.min(signatures.size(), i + LOOKUP_BATCH));
          for (long known : r.knownSignatures(entity, part)) {
            for (DbmRepository.AgentSql s : bySignature.getOrDefault(known, List.of())) {
              rows.add(new DbmRepository.LinkRow(s.appId(), s.sqlId(), entity, known));
            }
          }
        }
        if (!rows.isEmpty()) {
          r.upsertLinks(rows, now);
          links += rows.size();
        }
      }
    } catch (RuntimeException ex) {
      LOG.warn("Database Monitoring APM link failed: {}", ex.getClass().getSimpleName());
    }
    return new Linked(databases, statements, links);
  }

  /** The signature of an agent statement in a dialect, 0 when it cannot be read. */
  private long sign(DbmRepository.AgentSql s, int dialect) {
    String key = dialect + ":" + s.appId() + ":" + Long.toUnsignedString(s.sqlId());
    Long cached = signed.get(key);
    if (cached != null) {
      return cached;
    }
    String text = SqlSignatures.signatureText(s.text(), dialect);
    long signature = SqlSignatures.UNPARSED.equals(text) ? 0 : SqlSignatures.signature(text);
    signed.put(key, signature);
    return signature;
  }

  /** The vendor of an identity key ({@code vendor://host:port}), or null. */
  static DatabaseIdentity.@Nullable Vendor vendor(@Nullable String identityKey) {
    if (identityKey == null) {
      return null;
    }
    int i = identityKey.indexOf("://");
    return i <= 0 ? null : DatabaseIdentity.Vendor.parse(identityKey.substring(0, i));
  }

  /**
   * The applications whose services use the database: USES relations to it or to a cluster it is a
   * member of (the agent's {@code db_target} resolved by the entity registry, aliases included).
   */
  public static Set<Integer> relatedApps(EntityRegistry registry, long entity) {
    Set<Long> databases = new HashSet<>();
    databases.add(entity);
    for (EntityRegistry.Relation rel : registry.relations(entity)) {
      if (rel.relation() == RelationKind.MEMBER_OF && rel.fromId() == entity) {
        databases.add(rel.toId());
      }
    }
    Set<Long> services = new HashSet<>();
    for (long db : databases) {
      for (EntityRegistry.Relation rel : registry.relations(db)) {
        if (rel.relation() == RelationKind.USES && rel.toId() == db) {
          services.add(rel.fromId());
        }
      }
    }
    Set<Integer> out = new HashSet<>();
    if (services.isEmpty()) {
      return out;
    }
    for (EntityView v : registry.findAll(services).values()) {
      if (v.kind() == EntityKind.SERVICE && v.appId() != null) {
        out.add(v.appId());
      }
    }
    return out;
  }
}

/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.databases;

import io.argos.server.api.dashboard.TimeQueries;
import io.argos.server.api.query.QueryLimits;
import io.argos.server.api.query.SourcePlan;
import io.argos.server.storage.postgres.catalog.CatalogRepository;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryRow;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * The APM side of the applications calling a database (docs/21 section 4, ADR-0011 C-306): for the
 * busiest {@value #MAX_ENRICHED} callers of the list, the transactions per second, error rate and
 * average time of the range from the transaction statistics (xlog, app_stat_1m, app_stat_1h, every
 * kind), and the latest deploy marker of the range (PostgreSQL events, type deploy). Datadog shows
 * the calling services of a database with their request rate next to the query metrics so that a
 * load change or a deploy can be told apart from a database change; unknown values stay null.
 */
@Component
public class DbmCallingServices {

  /** Callers enriched at most (by database-side calls). */
  static final int MAX_ENRICHED = 50;

  private final TimeQueries time;
  private final ObjectProvider<CatalogRepository> catalog;

  public DbmCallingServices(TimeQueries time, ObjectProvider<CatalogRepository> catalog) {
    this.time = time;
    this.catalog = catalog;
  }

  /** The APM figures of one application. */
  record Rates(long transactions, long errors, double sumMs) {}

  /**
   * The callers with their APM figures; the order and the database-side fields are unchanged.
   *
   * @param callers sorted by database-side calls, busiest first
   * @param plan the range of the request (its from and to)
   */
  public List<DbmViews.CallingService> enrich(
      List<DbmViews.CallingService> callers,
      SourcePlan plan,
      @Nullable HttpServletRequest request) {
    if (callers.isEmpty()) {
      return callers;
    }
    List<Long> ids = new ArrayList<>();
    for (DbmViews.CallingService c : callers) {
      if (ids.size() >= MAX_ENRICHED) {
        break;
      }
      ids.add((long) c.appId());
    }
    SourcePlan txPlan =
        time.sources()
            .plan(
                plan.from(),
                plan.to(),
                null,
                QueryLimits.SERIES_RANGE_MAX,
                time.sources().transactions(),
                request);
    QueryParams p =
        TimeQueries.kinds(QueryParams.create(), QueryLimits.TxKind.ALL)
            .int64Array("apps", ids.stream().mapToLong(Long::longValue).toArray())
            .uint32("limit", ids.size());
    Map<Integer, Rates> rates = new HashMap<>();
    for (QueryRow r : time.run("map/apps.outer", "map/apps", txPlan, p)) {
      rates.put(
          (int) r.getLong("a"),
          new Rates(r.getLong("cnt"), r.getLong("err"), r.getDouble("sum_ms")));
    }
    CatalogRepository c = catalog.getIfAvailable();
    long seconds = Math.max(1, Duration.between(plan.from(), plan.to()).toSeconds());
    List<DbmViews.CallingService> out = new ArrayList<>(callers.size());
    for (int i = 0; i < callers.size(); i++) {
      DbmViews.CallingService s = callers.get(i);
      if (i >= MAX_ENRICHED) {
        out.add(s);
        continue;
      }
      Rates r = rates.get(s.appId());
      boolean known = r != null && r.transactions() > 0;
      DbmViews.CallingService.Deploy deploy = null;
      if (c != null) {
        List<CatalogRepository.EventRecord> events =
            c.events(s.appId(), plan.from(), plan.to(), List.of("deploy"), 1);
        if (!events.isEmpty()) {
          CatalogRepository.EventRecord e = events.get(0);
          deploy = new DbmViews.CallingService.Deploy(e.ts(), e.version(), e.title());
        }
      }
      out.add(
          new DbmViews.CallingService(
              s.appId(),
              s.appName(),
              s.queries(),
              s.calls(),
              s.relationOnly(),
              s.callsPerSecond(),
              known ? (double) r.transactions() / seconds : null,
              known ? (double) r.errors() / r.transactions() : null,
              known ? r.sumMs() / r.transactions() : null,
              deploy));
    }
    return out;
  }
}

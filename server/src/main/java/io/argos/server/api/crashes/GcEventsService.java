/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.crashes;

import io.argos.server.api.crashes.PostmortemDtos.GcEventView;
import io.argos.server.api.crashes.PostmortemDtos.PoolView;
import io.argos.server.api.crashes.PostmortemDtos.SummaryView;
import io.argos.server.storage.query.QueryExecutor;
import io.argos.server.storage.query.QueryOptions;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryResult;
import io.argos.server.storage.query.QueryRow;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;

/**
 * The GC events of an instance (14 §4.10, ADR-0010 C-282 (1)) from the ClickHouse {@code gc_events}
 * table: the events of a range, newest first, and the totals of the whole range (templates {@code
 * sql/gc/events.sql} and {@code sql/gc/summary.sql}, read as {@code argos_reader}).
 */
@Service
public class GcEventsService {

  /** Events returned at most. */
  public static final int MAX_EVENTS = 2_000;

  /** The longest range (the raw metric retention is 14 days by default). */
  public static final Duration MAX_RANGE = Duration.ofDays(7);

  /** Query timeout. */
  static final int TIMEOUT_SECONDS = 10;

  private final QueryExecutor executor;

  public GcEventsService(QueryExecutor executor) {
    this.executor = executor;
  }

  /**
   * The answer.
   *
   * @param summary totals of the range
   * @param events the events, newest first
   * @param truncated more events than {@code limit} in the range
   */
  public record Answer(SummaryView summary, List<GcEventView> events, boolean truncated) {}

  /** The events of {@code instanceId} in [from, to) of at least {@code minMs}, at most limit. */
  public Answer events(int appId, int instanceId, Instant from, Instant to, long minMs, int limit) {
    QueryParams p =
        QueryParams.create()
            .uint32("app", appId)
            .uint32("instance", instanceId)
            .dateTime64("from", from)
            .dateTime64("to", to);
    QueryOptions options = QueryOptions.defaults().withTimeoutSeconds(TIMEOUT_SECONDS);
    QueryResult summary = executor.query("gc/summary", p.copy(), options);
    QueryResult rows =
        executor.query(
            "gc/events",
            p.copy().uint32("min_ms", Math.max(0, minMs)).uint32("limit", limit + 1L),
            options.withMaxResultRows(limit + 1));
    List<GcEventView> events = new ArrayList<>();
    for (QueryRow r : rows.rows()) {
      if (events.size() >= limit) {
        break;
      }
      events.add(event(r));
    }
    return new Answer(summary(summary), events, rows.rows().size() > limit);
  }

  static SummaryView summary(QueryResult result) {
    if (result.isEmpty()) {
      return new SummaryView(0, 0, 0, 0, 0);
    }
    QueryRow r = result.single();
    return new SummaryView(
        r.getLong("events"),
        r.getLong("long_pauses"),
        r.isNull("max_pause_ms") ? 0 : r.getLong("max_pause_ms"),
        r.isNull("pause_ms") ? 0 : r.getLong("pause_ms"),
        r.isNull("reclaimed_bytes") ? 0 : r.getLong("reclaimed_bytes"));
  }

  static GcEventView event(QueryRow r) {
    List<String> names = r.getStringList("pool_names");
    long[] before = r.getLongArray("pool_before_bytes");
    long[] after = r.getLongArray("pool_after_bytes");
    List<PoolView> pools = new ArrayList<>();
    int n = Math.min(names.size(), Math.min(before.length, after.length));
    for (int i = 0; i < n; i++) {
      pools.add(new PoolView(names.get(i), before[i], after[i]));
    }
    long heapBefore = r.getLong("heap_before_bytes");
    long heapAfter = r.getLong("heap_after_bytes");
    return new GcEventView(
        Instant.ofEpochMilli(r.getLong("ts_ms")),
        r.getLong("duration_ms"),
        nz(r.getString("collector")),
        nz(r.getString("gc")),
        nz(r.getString("gc_type")),
        r.getBoolean("pause"),
        r.getBoolean("major"),
        nz(r.getString("action")),
        nz(r.getString("cause")),
        heapBefore,
        heapAfter,
        Math.max(0, heapBefore - heapAfter),
        pools,
        r.getLong("gc_id"));
  }

  private static String nz(String s) {
    return s == null ? "" : s;
  }
}

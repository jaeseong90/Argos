/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore;

import io.argos.server.api.dashboard.TimeQueries;
import io.argos.server.metricstore.api.MetricLastPoints;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryRow;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * {@link MetricLastPoints} from ClickHouse ({@code sql/metricstore/last_points.sql}): the series
 * ids of the generic store ({@link MetricSeriesIds}) of at most {@value #MAX_SERIES} series per
 * read, in reads of at most {@value #BATCH}.
 */
@Component
public class StoredLastPoints implements MetricLastPoints {

  private static final Logger LOG = LoggerFactory.getLogger(StoredLastPoints.class);

  /** Series asked at most per call (more are ignored: no floor, the usual window). */
  static final int MAX_SERIES = 10_000;

  /** Series per read. */
  static final int BATCH = 2_000;

  private final TimeQueries queries;

  public StoredLastPoints(TimeQueries queries) {
    this.queries = queries;
  }

  @Override
  public Map<Series, Instant> newest(Collection<Series> series, Instant since) {
    Map<Series, Instant> out = new HashMap<>();
    List<Series> all = new ArrayList<>(series);
    if (all.size() > MAX_SERIES) {
      all = all.subList(0, MAX_SERIES);
    }
    try {
      for (int from = 0; from < all.size(); from += BATCH) {
        List<Series> chunk = all.subList(from, Math.min(all.size(), from + BATCH));
        Map<Long, Series> byId = new HashMap<>();
        Set<Long> entities = new LinkedHashSet<>();
        Set<String> names = new LinkedHashSet<>();
        for (Series s : chunk) {
          byId.put(MetricSeriesIds.of(s.entityId(), s.name(), s.labels()), s);
          entities.add(s.entityId());
          names.add(s.name());
        }
        QueryParams params =
            QueryParams.create()
                .uint64Array("entities", entities)
                .stringArray("names", names)
                .uint64Array("keys", byId.keySet())
                .dateTime("since", since);
        for (QueryRow row : queries.run("metricstore/last_points", params)) {
          Long id = row.getLongOrNull("series_id");
          Instant ts = row.getInstant("last_ts");
          Series s = id == null ? null : byId.get(id);
          if (s != null && ts != null) {
            out.put(s, ts);
          }
        }
      }
    } catch (RuntimeException e) {
      LOG.debug("Newest stored points unavailable: {}", e.getClass().getSimpleName());
      return Map.of();
    }
    return out;
  }
}

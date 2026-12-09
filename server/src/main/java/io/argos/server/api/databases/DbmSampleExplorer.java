/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.databases;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.dashboard.TimeQueries;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.auth.AppAccessPolicy;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.dbm.text.SqlSignatures;
import io.argos.server.storage.postgres.dbm.DbmRepository;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryRow;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * The sample explorer of a database (docs/21 section 8 "샘플", ADR-0011 C-306): the activity samples
 * of a range (at most 24 h, like the samples of one query) filtered by wait group, state, user,
 * database, application, client address (as the IP collection mode stored it) and query; with the
 * facets of the matching samples (the most frequent {@value #FACET_VALUES} values of each dimension
 * and their counts), a top list of one dimension by sample count or statement elapsed time, the
 * percentiles of the statement elapsed time at sampling, and the sample counts per bucket and wait
 * group. Datadog Query Samples: facets, top list, timeseries and duration percentiles over the same
 * filters. Samples are snapshots: the elapsed time is how long the statement had run when it was
 * sampled (a lower bound of its duration).
 */
@Component
public class DbmSampleExplorer {

  /** Values listed per facet. */
  static final int FACET_VALUES = 20;

  /** Values of a top list at most. */
  static final int MAX_TOP = 50;

  /** Buckets of the series at most. */
  static final int MAX_BUCKETS = 120;

  /** The facet and top list dimensions. */
  static final List<String> DIMENSIONS =
      List.of("wait_group", "state", "user", "database", "application", "client", "signature");

  /** The wait groups of the stored samples (none: not waiting). */
  static final Set<String> WAIT_GROUPS =
      Set.of("none", "cpu", "io", "lock", "commit_log", "network", "other");

  /** The session states of the stored samples. */
  static final Set<String> STATES = Set.of("active", "idle_in_transaction", "idle", "other");

  /** The orders of a top list. */
  static final Set<String> TOP_BY = Set.of("count", "avg_elapsed", "max_elapsed");

  /** The orders of the sample list. */
  static final Set<String> SORTS = Set.of("ts", "elapsed");

  private final TimeQueries time;
  private final DbmQueries queries;
  private final ObjectProvider<DbmRepository> repository;
  private final AppAccessPolicy apps;

  public DbmSampleExplorer(
      TimeQueries time,
      DbmQueries queries,
      ObjectProvider<DbmRepository> repository,
      AppAccessPolicy apps) {
    this.time = time;
    this.queries = queries;
    this.repository = repository;
    this.apps = apps;
  }

  /**
   * The filter of an explorer read; empty strings and a null signature match everything.
   *
   * @param waitGroup a wait group of {@link #WAIT_GROUPS}
   * @param state a state of {@link #STATES}
   * @param user the database user
   * @param database the database
   * @param application the program name
   * @param client the client address as stored
   * @param signature the query signature
   */
  record Filter(
      String waitGroup,
      String state,
      String user,
      String database,
      String application,
      String client,
      @Nullable Long signature) {}

  /** {@code GET /databases/{entityId}/dbm/samples}. */
  @Schema(name = "DbmSampleExplorer")
  public record Explorer(
      @Schema(description = "The matching samples, latest first (or longest running first)")
          List<DbmViews.Sample> samples,
      @Schema(description = "Matching samples in the range") long total,
      Elapsed elapsed,
      Facets facets,
      @Schema(description = "The top list of the dimension asked for (top=...), else null")
          @Nullable Top top,
      Series series) {}

  /** The statement elapsed time of the matching samples. */
  @Schema(name = "DbmSampleElapsed")
  public record Elapsed(
      @Schema(description = "Samples with a known statement elapsed time") long count,
      @Nullable Double p50,
      @Nullable Double p75,
      @Nullable Double p90,
      @Nullable Double p99,
      @Nullable Double max,
      @Nullable Double avg) {}

  /** One value of a facet. */
  @Schema(name = "DbmSampleFacetValue")
  public record FacetValue(
      @Schema(description = "The value (signature: unsigned decimal, 0 = no known query)")
          @ArgosUntrusted
          String value,
      long count,
      @Schema(description = "The masked text of a signature value") @ArgosUntrusted
          @Nullable String text) {}

  /** The facets of the matching samples. */
  @Schema(name = "DbmSampleFacets")
  public record Facets(
      @JsonProperty("wait_group") List<FacetValue> waitGroup,
      List<FacetValue> state,
      List<FacetValue> user,
      List<FacetValue> database,
      List<FacetValue> application,
      List<FacetValue> client,
      List<FacetValue> signature) {}

  /** A top list. */
  @Schema(name = "DbmSampleTop")
  public record Top(
      @Schema(
              allowableValues = {
                "wait_group",
                "state",
                "user",
                "database",
                "application",
                "client",
                "signature"
              })
          String dimension,
      @Schema(allowableValues = {"count", "avg_elapsed", "max_elapsed"}) String by,
      List<TopValue> values) {}

  /** One value of a top list. */
  @Schema(name = "DbmSampleTopValue")
  public record TopValue(
      @ArgosUntrusted String value,
      long count,
      @Schema(description = "Share of the matching samples, 0 to 1") double share,
      @JsonProperty("avg_elapsed_ms") @Nullable Double avgElapsedMs,
      @JsonProperty("p90_elapsed_ms") @Nullable Double p90ElapsedMs,
      @JsonProperty("max_elapsed_ms") @Nullable Double maxElapsedMs,
      @Schema(description = "The masked text of a signature value") @ArgosUntrusted
          @Nullable String text) {}

  /** The matching samples per bucket. */
  @Schema(name = "DbmSampleSeries")
  public record Series(
      List<Instant> buckets,
      @JsonProperty("step_seconds") long stepSeconds,
      List<Long> counts,
      @Schema(
              description =
                  "Counts per wait group (none, cpu, io, lock, commit_log, network, other)")
          @JsonProperty("by_wait_group")
          Map<String, List<Long>> byWaitGroup) {}

  /** The series step of a range: at most {@value #MAX_BUCKETS} buckets, 10 s at least. */
  static long step(Instant from, Instant to) {
    long seconds = Math.max(1, Duration.between(from, to).toSeconds());
    long step = (seconds + MAX_BUCKETS - 1) / MAX_BUCKETS;
    return Math.max(10, (step + 9) / 10 * 10);
  }

  /**
   * One explorer read.
   *
   * @param top the top list dimension, or null for none
   * @param topBy the order of the top list
   * @param topLimit values of the top list
   * @param sort ts (latest first) or elapsed (longest running first)
   * @param limit samples listed
   */
  public Explorer explore(
      long entity,
      Instant from,
      Instant to,
      Filter f,
      @Nullable String top,
      String topBy,
      int topLimit,
      String sort,
      int limit,
      ArgosPrincipal principal) {
    QueryParams base =
        QueryParams.create()
            .uint64("entity", entity)
            .dateTime("from", from)
            .dateTime("to", to)
            .string("wait_group", f.waitGroup())
            .string("state", f.state())
            .string("user", f.user())
            .string("database", f.database())
            .string("application", f.application())
            .string("client", f.client())
            .int64("sig_all", f.signature() == null ? 1 : 0)
            .uint64("sig", f.signature() == null ? 0 : f.signature());

    List<QueryRow> rows = new ArrayList<>();
    for (QueryRow r :
        time.run(
            "dbm/samples_list", base.copy().string("sort", sort).uint32("limit", (long) limit))) {
      rows.add(r);
    }
    List<DbmViews.Sample> samples =
        queries.samples(entity, rows, null, sessionServices(entity, principal));

    QueryRow stats = time.run("dbm/samples_stats", base.copy()).single();
    long total = stats.getLong("n");
    long known = stats.getLong("ne");
    double[] q = known == 0 ? new double[0] : stats.getDoubleArray("q");
    Elapsed elapsed =
        new Elapsed(
            known,
            at(q, 0),
            at(q, 1),
            at(q, 2),
            at(q, 3),
            known == 0 ? null : stats.getDouble("mx"),
            known == 0 ? null : stats.getDouble("se") / known);

    Map<String, List<FacetValue>> facets = new LinkedHashMap<>();
    for (String d : DIMENSIONS) {
      facets.put(d, new ArrayList<>());
    }
    List<QueryRow> facetRows = new ArrayList<>();
    Set<Long> signatures = new HashSet<>();
    for (QueryRow r :
        time.run("dbm/samples_facets", base.copy().uint32("per_facet", FACET_VALUES))) {
      facetRows.add(r);
      if ("signature".equals(r.getString("f"))) {
        long s = unsigned(r.getString("v"));
        if (s != 0) {
          signatures.add(s);
        }
      }
    }
    List<QueryRow> topRows = new ArrayList<>();
    if (top != null) {
      for (QueryRow r :
          time.run(
              "dbm/samples_top",
              base.copy()
                  .string("dim", top)
                  .string("top_by", topBy)
                  .uint32("limit", (long) topLimit))) {
        topRows.add(r);
        if ("signature".equals(top)) {
          long s = unsigned(r.getString("v"));
          if (s != 0) {
            signatures.add(s);
          }
        }
      }
    }
    Map<Long, DbmRepository.TextRow> texts = texts(entity, signatures);
    for (QueryRow r : facetRows) {
      List<FacetValue> list = facets.get(r.getString("f"));
      if (list == null) {
        continue;
      }
      boolean signature = "signature".equals(r.getString("f"));
      String value = r.getString("v");
      list.add(
          new FacetValue(
              signature ? SqlSignatures.format(unsigned(value)) : value,
              r.getLong("n"),
              signature ? text(texts, value) : null));
    }

    Top topList = null;
    if (top != null) {
      List<TopValue> values = new ArrayList<>(topRows.size());
      boolean signature = "signature".equals(top);
      for (QueryRow r : topRows) {
        long n = r.getLong("n");
        long ne = r.getLong("ne");
        String value = r.getString("v");
        values.add(
            new TopValue(
                signature ? SqlSignatures.format(unsigned(value)) : value,
                n,
                total == 0 ? 0 : (double) n / total,
                ne == 0 ? null : r.getDouble("se") / ne,
                ne == 0 ? null : r.getDouble("p90"),
                ne == 0 ? null : r.getDouble("mx"),
                signature ? text(texts, value) : null));
      }
      topList = new Top(top, topBy, List.copyOf(values));
    }

    long step = step(from, to);
    long start = from.getEpochSecond() / step * step;
    List<Instant> buckets = new ArrayList<>();
    for (long t = start; t < to.getEpochSecond() && buckets.size() <= MAX_BUCKETS; t += step) {
      buckets.add(Instant.ofEpochSecond(t));
    }
    Map<Instant, Integer> index = new HashMap<>();
    for (int i = 0; i < buckets.size(); i++) {
      index.put(buckets.get(i), i);
    }
    List<Long> counts = zeros(buckets.size());
    Map<String, List<Long>> byWait = new LinkedHashMap<>();
    for (String g : List.of("none", "cpu", "io", "lock", "commit_log", "network", "other")) {
      byWait.put(g, zeros(buckets.size()));
    }
    for (QueryRow r : time.run("dbm/samples_series", base.copy().uint32("step_seconds", step))) {
      Integer i = index.get(r.getInstant("b"));
      if (i == null) {
        continue;
      }
      long n = r.getLong("n");
      counts.set(i, counts.get(i) + n);
      List<Long> g = byWait.get(r.getString("g"));
      if (g != null) {
        g.set(i, g.get(i) + n);
      }
    }
    Map<String, List<Long>> byWaitCopy = new LinkedHashMap<>();
    byWait.forEach((k, v) -> byWaitCopy.put(k, List.copyOf(v)));

    return new Explorer(
        samples,
        total,
        elapsed,
        new Facets(
            List.copyOf(facets.get("wait_group")),
            List.copyOf(facets.get("state")),
            List.copyOf(facets.get("user")),
            List.copyOf(facets.get("database")),
            List.copyOf(facets.get("application")),
            List.copyOf(facets.get("client")),
            List.copyOf(facets.get("signature"))),
        topList,
        new Series(List.copyOf(buckets), step, List.copyOf(counts), byWaitCopy));
  }

  /**
   * The applications of the database's links and relations by lower-case name (a session's program
   * name that equals an application's name shows that application), visible ones only.
   */
  private Map<String, DbmViews.SessionService> sessionServices(
      long entity, ArgosPrincipal principal) {
    DbmRepository repo = repository.getIfAvailable();
    Set<Integer> ids = new HashSet<>();
    if (repo != null) {
      for (DbmRepository.LinkRow l : repo.linksOfEntity(entity, 5_000)) {
        ids.add(l.appId());
      }
    }
    ids.addAll(queries.relatedApps(entity));
    Map<String, DbmViews.SessionService> out = new HashMap<>();
    for (Map.Entry<Integer, String> e : queries.appNames(ids).entrySet()) {
      if (apps.canSee(principal, e.getKey())) {
        out.put(
            e.getValue().toLowerCase(Locale.ROOT),
            new DbmViews.SessionService(e.getKey(), e.getValue()));
      }
    }
    return out;
  }

  private Map<Long, DbmRepository.TextRow> texts(long entity, Set<Long> signatures) {
    DbmRepository repo = repository.getIfAvailable();
    return repo == null || signatures.isEmpty() ? Map.of() : repo.texts(entity, signatures);
  }

  private static @Nullable String text(Map<Long, DbmRepository.TextRow> texts, String value) {
    DbmRepository.TextRow t = texts.get(unsigned(value));
    return t == null ? null : t.text();
  }

  private static long unsigned(String value) {
    try {
      return Long.parseUnsignedLong(value);
    } catch (NumberFormatException e) {
      return 0;
    }
  }

  private static @Nullable Double at(double[] values, int i) {
    return i < values.length && Double.isFinite(values[i]) ? values[i] : null;
  }

  private static List<Long> zeros(int n) {
    List<Long> out = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      out.add(0L);
    }
    return out;
  }
}

/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.databases;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.dashboard.TimeQueries;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.api.query.SourcePlan;
import io.argos.server.storage.postgres.dbm.DbmRepository;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryRow;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * The top query groups of a database (docs/21 section 1 "상위 쿼리 묶음", section 8; ADR-0011 C-306):
 * Datadog Query Metrics groups the query list by up to three tags into collapsible sets, each with
 * its totals, and "view all queries in this group" turns a group into a filter. The statistics of
 * Argos are kept per query signature, database and user (dbm_query_stat*), so the grouping keys are
 * {@code database} and {@code user}; the parameter takes up to three keys so a further dimension
 * the tables gain later fits without changing its shape. Every read is bounded: {@value
 * #MAX_GROUPS} groups and {@value #MAX_PER_GROUP} queries per group at most.
 */
@Component
public class DbmQueryGroups {

  /** The grouping keys the statistics hold. */
  static final Set<String> KEYS = Set.of("database", "user");

  /** Grouping keys of one request at most (Datadog: up to three tags). */
  static final int MAX_KEYS = 3;

  /** Groups of one response at most (plus the other-queries group). */
  public static final int MAX_GROUPS = 50;

  /** Queries listed per group at most. */
  public static final int MAX_PER_GROUP = 20;

  private final TimeQueries time;
  private final DbmQueries queries;
  private final ObjectProvider<DbmRepository> repository;

  public DbmQueryGroups(
      TimeQueries time, DbmQueries queries, ObjectProvider<DbmRepository> repository) {
    this.time = time;
    this.queries = queries;
    this.repository = repository;
  }

  /** One group of queries. */
  @Schema(name = "DbmQueryGroup")
  public record QueryGroup(
      @Schema(description = "The database of the group (null when not grouped by database)")
          @ArgosUntrusted
          @Nullable String database,
      @Schema(description = "The user of the group (null when not grouped by user)") @ArgosUntrusted
          @Nullable String user,
      @Schema(description = "Distinct queries of the group in the range") int queries,
      long calls,
      @JsonProperty("total_time_ms") double totalTimeMs,
      @JsonProperty("avg_ms") @Nullable Double avgMs,
      long rows,
      @Nullable Long errors,
      @Schema(description = "Share of the total time of the database in the range, 0 to 1")
          @Nullable Double share,
      @Schema(description = "The group's top queries (per_group at most), by the same sort")
          List<DbmViews.QueryRow> top,
      @Schema(description = "Whether the group has more queries than listed") boolean more,
      @Schema(
              description =
                  "True for the other-queries group (signature 0: the queries outside a poll's top"
                      + " 200), last, without top queries")
          boolean other) {}

  /**
   * The grouping keys of a {@code group_by} parameter: a comma list of at most {@value #MAX_KEYS}
   * distinct keys of {@link #KEYS}, in the order given.
   *
   * @param raw the parameter, or null
   * @param noneAllowed whether {@code none} (or nothing) is accepted (the flat list) or a key is
   *     required (the groups)
   */
  static Set<String> groupBy(@Nullable String raw, boolean noneAllowed) {
    String v = raw == null ? "" : raw.strip();
    if (v.isEmpty() || v.equals("none")) {
      if (noneAllowed) {
        return Set.of();
      }
      throw new ApiException(ErrorCode.FILTER_INVALID).detail("group_by", "required");
    }
    Set<String> out = new LinkedHashSet<>();
    String[] parts = v.split(",", -1);
    if (parts.length > MAX_KEYS) {
      throw new ApiException(ErrorCode.FILTER_INVALID).detail("group_by", "too_many_keys");
    }
    for (String part : parts) {
      String k = part.strip();
      if (!KEYS.contains(k)) {
        throw new ApiException(ErrorCode.FILTER_INVALID).detail("group_by", "unsupported_value");
      }
      if (!out.add(k)) {
        throw new ApiException(ErrorCode.FILTER_INVALID).detail("group_by", "duplicate_key");
      }
    }
    return out;
  }

  /** {@code GET /databases/{entityId}/dbm/query-groups}. */
  public DbmQueries.Page<QueryGroup> groups(
      long entity,
      SourcePlan plan,
      Set<String> groupBy,
      String sort,
      boolean descending,
      int limit,
      int perGroup,
      @Nullable String database,
      @Nullable String user,
      @Nullable String search,
      @Nullable String procedure) {
    Collection<Long> filter = queries.signatureFilter(entity, search, procedure);
    if (filter != null && filter.isEmpty()) {
      return new DbmQueries.Page<>(List.of(), false);
    }
    boolean byDb = groupBy.contains("database");
    boolean byUser = groupBy.contains("user");
    QueryParams p =
        QueryParams.create()
            .uint64("entity", entity)
            .int64("sig_all", filter == null ? 1 : 0)
            .uint64Array("sigs", filter == null ? List.of() : filter)
            .int64("by_db", byDb ? 1 : 0)
            .int64("by_user", byUser ? 1 : 0)
            .string("database", database == null ? "" : database)
            .string("user", user == null ? "" : user)
            .string("sort", sort)
            .float64("dir", descending ? 1 : -1)
            .uint32("limit", limit + 2);
    List<QueryRow> kept = new ArrayList<>();
    QueryRow other = null;
    long groups = 0;
    for (QueryRow r : time.run("dbm/stat_groups.outer", "dbm/stat", plan, p)) {
      groups = r.getLong("groups");
      if (r.getLong("o") == 1) {
        other = r;
      } else if (kept.size() < limit) {
        kept.add(r);
      }
    }
    Map<String, List<DbmQueries.Stat>> tops = new LinkedHashMap<>();
    if (!kept.isEmpty()) {
      List<String> kd = new ArrayList<>(kept.size());
      List<String> ku = new ArrayList<>(kept.size());
      for (QueryRow r : kept) {
        kd.add(r.getString("gd"));
        ku.add(r.getString("gu"));
      }
      QueryParams rows =
          QueryParams.create()
              .uint64("entity", entity)
              .int64("sig_all", filter == null ? 1 : 0)
              .uint64Array("sigs", filter == null ? List.of() : filter)
              .int64("by_db", byDb ? 1 : 0)
              .int64("by_user", byUser ? 1 : 0)
              .string("database", database == null ? "" : database)
              .string("user", user == null ? "" : user)
              .string("sort", sort)
              .float64("dir", descending ? 1 : -1)
              .stringArray("kd", kd)
              .stringArray("ku", ku)
              .uint32("per_group", perGroup)
              .uint32("limit", kept.size() * (long) perGroup);
      for (QueryRow r : time.run("dbm/stat_group_rows.outer", "dbm/stat", plan, rows)) {
        long present = r.getLong("pr");
        tops.computeIfAbsent(key(r.getString("gd"), r.getString("gu")), k -> new ArrayList<>())
            .add(
                new DbmQueries.Stat(
                    r.getLong("s"),
                    r.getString("gd"),
                    r.getString("gu"),
                    r.getLong("c"),
                    r.getDouble("t"),
                    r.getLong("r"),
                    r.getLong("e"),
                    present,
                    DbmQueries.columns(r, present),
                    0));
      }
    }
    Set<Long> signatures = new HashSet<>();
    for (List<DbmQueries.Stat> list : tops.values()) {
      for (DbmQueries.Stat s : list) {
        signatures.add(s.signature());
      }
    }
    DbmRepository repo = repository.getIfAvailable();
    if (repo == null) {
      throw new IllegalStateException("the DBM repository is not available");
    }
    Map<Long, DbmRepository.TextRow> texts =
        signatures.isEmpty() ? Map.of() : repo.texts(entity, signatures);
    Map<Long, Integer> services =
        signatures.isEmpty() ? Map.of() : repo.linkedAppsBySignature(entity, signatures);
    double total = queries.totals(entity, plan).totalTimeMs();
    List<QueryGroup> out = new ArrayList<>(kept.size() + 1);
    for (QueryRow r : kept) {
      String gd = r.getString("gd");
      String gu = r.getString("gu");
      List<DbmViews.QueryRow> top = new ArrayList<>();
      for (DbmQueries.Stat s : tops.getOrDefault(key(gd, gu), List.of())) {
        top.add(DbmQueries.row(s, texts.get(s.signature()), total, services, groupBy));
      }
      int distinct = (int) Math.min(Integer.MAX_VALUE, r.getLong("q"));
      out.add(group(r, byDb ? gd : null, byUser ? gu : null, distinct, total, top, false));
    }
    if (other != null) {
      out.add(group(other, null, null, 0, total, List.of(), true));
    }
    long regular = other == null ? groups : groups - 1;
    return new DbmQueries.Page<>(out, regular > limit);
  }

  private static QueryGroup group(
      QueryRow r,
      @Nullable String database,
      @Nullable String user,
      int distinct,
      double total,
      List<DbmViews.QueryRow> top,
      boolean other) {
    long calls = r.getLong("c");
    double t = r.getDouble("t");
    long present = r.getLong("pr");
    return new QueryGroup(
        database,
        user,
        distinct,
        calls,
        t,
        calls == 0 ? null : t / calls,
        r.getLong("r"),
        (present & (1L << 63)) != 0 ? r.getLong("e") : null,
        total > 0 ? t / total : null,
        List.copyOf(top),
        !other && distinct > top.size(),
        other);
  }

  private static String key(String database, String user) {
    return database + "\u0000" + user;
  }
}

/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.databases;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.dashboard.TimeQueries;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.dbm.text.SqlSignatures;
import io.argos.server.entity.api.EntityView;
import io.argos.server.storage.postgres.dbm.DbmFleetRepository;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryRow;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * The samples view of the area's queries screen (docs/26 section 2.1.3 "샘플 보기", ADR-0011 C-326):
 * the activity samples of every database of a scope over a range of at most 24 hours, with the
 * filters, facets and statement elapsed percentiles of one database's sample explorer (docs/21
 * section 8, {@link DbmSampleExplorer}) plus the database as a facet. Only the databases of the
 * resolved scope are read: a database the caller may not see is never in a row, a facet or a total
 * (SEC-134). Samples are snapshots: the elapsed time is how long the statement had run when it was
 * sampled.
 */
@Component
public class DbmFleetSamples {

  /** Samples listed at most. */
  public static final int MAX_ROWS = 200;

  /** Values listed per facet. */
  static final int FACET_VALUES = 20;

  /** The facets in their answer order. */
  static final List<String> FACETS =
      List.of(
          "db", "wait_group", "state", "user", "database", "application", "client", "signature");

  private final TimeQueries time;
  private final ObjectProvider<DbmFleetRepository> fleet;

  public DbmFleetSamples(TimeQueries time, ObjectProvider<DbmFleetRepository> fleet) {
    this.time = time;
    this.fleet = fleet;
  }

  /** One sample of the fleet view: the database it was taken on and the sample. */
  @Schema(name = "DbmFleetSample")
  public record FleetSample(
      @JsonProperty("entity_id") String entityId,
      @ArgosUntrusted @JsonProperty("entity_name") String entityName,
      DbmViews.Sample sample) {}

  /** One value of a facet. */
  @Schema(name = "DbmFleetFacetValue")
  public record FacetValue(
      @Schema(
              description =
                  "The value: the database entity id for db, the signature (unsigned decimal, 0 ="
                      + " no known query) for signature, else the stored value")
          @ArgosUntrusted
          String value,
      long count,
      @Schema(description = "The database name (db) or the masked text (signature), else null")
          @ArgosUntrusted
          @Nullable String label) {}

  /** The facets of the matching samples. */
  @Schema(name = "DbmFleetSampleFacets")
  public record Facets(
      List<FacetValue> db,
      @JsonProperty("wait_group") List<FacetValue> waitGroup,
      List<FacetValue> state,
      List<FacetValue> user,
      List<FacetValue> database,
      List<FacetValue> application,
      List<FacetValue> client,
      List<FacetValue> signature) {}

  /** {@code GET /databases/dbm/fleet/samples}. */
  @Schema(name = "DbmFleetSamples")
  public record Samples(
      @Schema(description = "The matching samples, latest first (or longest running first)")
          List<FleetSample> samples,
      @Schema(description = "Matching samples in the range") long total,
      @Schema(description = "Databases the matching samples came from") long databases,
      DbmSampleExplorer.Elapsed elapsed,
      Facets facets) {}

  /** The samples of the scope's databases. */
  public Samples samples(
      DbmFleetScope.Resolved scope,
      Instant from,
      Instant to,
      DbmSampleExplorer.Filter f,
      String sort,
      int limit) {
    List<Long> ids = scope.ids();
    if (ids.isEmpty()) {
      return new Samples(
          List.of(),
          0,
          0,
          new DbmSampleExplorer.Elapsed(0, null, null, null, null, null, null),
          new Facets(
              List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
              List.of()));
    }
    Map<Long, EntityView> byId = scope.byId();
    List<QueryRow> rows = new ArrayList<>();
    for (QueryRow r :
        time.run(
            "dbm/fleet_samples_list",
            params(ids, from, to, f).string("sort", sort).uint32("limit", (long) limit))) {
      rows.add(r);
    }
    QueryRow stats = time.run("dbm/fleet_samples_stats", params(ids, from, to, f)).single();
    long total = stats.getLong("n");
    long known = stats.getLong("ne");
    double[] q = known == 0 ? new double[0] : stats.getDoubleArray("q");
    DbmSampleExplorer.Elapsed elapsed =
        new DbmSampleExplorer.Elapsed(
            known,
            at(q, 0),
            at(q, 1),
            at(q, 2),
            at(q, 3),
            known == 0 ? null : stats.getDouble("mx"),
            known == 0 ? null : stats.getDouble("se") / known);
    List<QueryRow> facetRows = new ArrayList<>();
    for (QueryRow r :
        time.run(
            "dbm/fleet_samples_facets",
            params(ids, from, to, f).uint32("per_facet", FACET_VALUES))) {
      facetRows.add(r);
    }

    Set<Long> signatures = new HashSet<>();
    for (QueryRow r : rows) {
      long s = r.getLong("s");
      if (s != 0) {
        signatures.add(s);
      }
    }
    for (QueryRow r : facetRows) {
      if ("signature".equals(r.getString("f"))) {
        long s = unsigned(r.getString("v"));
        if (s != 0) {
          signatures.add(s);
        }
      }
    }
    DbmFleetRepository repo = fleet.getIfAvailable();
    Map<Long, DbmFleetRepository.SignatureText> texts =
        repo == null || signatures.isEmpty() ? Map.of() : repo.texts(ids, signatures);

    List<FleetSample> samples = new ArrayList<>(rows.size());
    for (QueryRow r : rows) {
      long en = r.getLong("en");
      EntityView v = byId.get(en);
      if (v == null) {
        continue;
      }
      long s = r.getLong("s");
      DbmFleetRepository.SignatureText text = texts.get(s);
      samples.add(
          new FleetSample(
              Long.toUnsignedString(en),
              v.name(),
              new DbmViews.Sample(
                  r.getInstant("ts"),
                  r.getString("session_id"),
                  r.getString("database"),
                  r.getString("user"),
                  r.getString("application"),
                  r.getString("client_addr"),
                  r.getString("state"),
                  r.getLong("background") != 0,
                  r.getString("wait_group"),
                  r.getString("wait_event"),
                  s == 0 ? null : SqlSignatures.format(s),
                  text == null ? null : text.text(),
                  r.getLong("text_truncated") != 0 || (text != null && text.truncated()),
                  elapsedOf(r.getLong("statement_elapsed_ms")),
                  elapsedOf(r.getLong("transaction_elapsed_ms")),
                  elapsedOf(r.getLong("state_elapsed_ms")),
                  r.getStringList("blocked_by"),
                  (int) r.getLong("blocking_count"),
                  r.getLong("root_blocker") != 0,
                  null)));
    }

    Map<String, List<FacetValue>> facets = new LinkedHashMap<>();
    FACETS.forEach(name -> facets.put(name, new ArrayList<>()));
    for (QueryRow r : facetRows) {
      String name = r.getString("f");
      List<FacetValue> list = facets.get(name);
      if (list == null) {
        continue;
      }
      String value = r.getString("v");
      long n = r.getLong("n");
      if ("db".equals(name)) {
        EntityView v = byId.get(unsigned(value));
        if (v != null) {
          list.add(new FacetValue(value, n, v.name()));
        }
      } else if ("signature".equals(name)) {
        long s = unsigned(value);
        DbmFleetRepository.SignatureText text = texts.get(s);
        list.add(
            new FacetValue(
                SqlSignatures.format(s), n, s == 0 || text == null ? null : text.text()));
      } else {
        list.add(new FacetValue(value, n, null));
      }
    }
    return new Samples(
        List.copyOf(samples),
        total,
        stats.getLong("dbs"),
        elapsed,
        new Facets(
            facet(facets, "db"),
            facet(facets, "wait_group"),
            facet(facets, "state"),
            facet(facets, "user"),
            facet(facets, "database"),
            facet(facets, "application"),
            facet(facets, "client"),
            facet(facets, "signature")));
  }

  private static List<FacetValue> facet(Map<String, List<FacetValue>> facets, String name) {
    return List.copyOf(facets.getOrDefault(name, List.of()));
  }

  private static QueryParams params(
      List<Long> ids, Instant from, Instant to, DbmSampleExplorer.Filter f) {
    return QueryParams.create()
        .uint64Array("entities", ids)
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
  }

  private static @Nullable Double at(double[] q, int i) {
    return i < q.length && Double.isFinite(q[i]) ? q[i] : null;
  }

  private static @Nullable Long elapsedOf(long ms) {
    return ms < 0 ? null : ms;
  }

  private static long unsigned(String value) {
    try {
      return Long.parseUnsignedLong(value);
    } catch (NumberFormatException e) {
      return 0;
    }
  }
}

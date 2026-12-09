/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.map;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.api.stats.StatsViews;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The response types of the application map (14 §4.8 map, 15 §9.15, F-U11). Node ids are {@code
 * app:<app_id>}, {@code db:<db_id>} and {@code ext:<host_id>}; 64-bit keys ({@code db_id}, {@code
 * host_id}) are unsigned decimal strings. Names are collected strings ({@code x-argos-untrusted}).
 */
public final class MapViews {

  private MapViews() {}

  /**
   * A map: the nodes, the edges between them and the parts of the range their numbers come from.
   *
   * @param centerAppId the centre of an application map, null for the environment map
   * @param depth hops from the centre (1 or 2), null for the environment map
   * @param env the environment of the map (the centre's, or the {@code env} parameter), null for
   *     every environment
   * @param nodes the nodes, centre first, then by volume (at most 200)
   * @param edges the edges between listed nodes, by calls
   * @param nodesTotal nodes before the cap (more than {@code nodes.length} when {@code
   *     meta.truncated})
   * @param rangeMinutes minutes of the range up to now: the denominator of {@code calls_per_min} of
   *     the statistics edges and nodes
   * @param traceWindow the raw window the {@code trace} edges come from (the last hour of the range
   *     at most, inside the raw xlog retention); null when none is left (no trace edges)
   */
  @Schema(name = "AppMap")
  public record AppMap(
      @JsonProperty("center_app_id") @Nullable Integer centerAppId,
      @Nullable Integer depth,
      @ArgosUntrusted @Nullable String env,
      List<Node> nodes,
      List<Edge> edges,
      @JsonProperty("nodes_total") int nodesTotal,
      @JsonProperty("range_minutes") double rangeMinutes,
      @JsonProperty("trace_window") StatsViews.@Nullable RawWindow traceWindow) {}

  /**
   * A node: an application, a database (JDBC target) or an outgoing call host that is not an
   * instrumented application. Fields of another type are null.
   *
   * @param id {@code app:<app_id>}, {@code db:<db_id>} or {@code ext:<host_id>}
   * @param type {@code app}, {@code db} or {@code external}
   * @param appId application id ({@code app})
   * @param name application name, JDBC target text ({@code vendor://host:port/db}) or host text
   *     ({@code scheme://host:port})
   * @param env environment ({@code app})
   * @param status worst state of the instances that are not archived ({@code app}, 12 §4.2)
   * @param dbId JDBC target key ({@code db})
   * @param vendor database vendor from the target text ({@code db})
   * @param hostId host key ({@code external})
   * @param hosts outgoing call hosts of other applications that resolved to this application
   *     ({@code app}, at most 5)
   * @param instrumented an Argos application (true for {@code app}, false otherwise)
   * @param calls in the range: transactions ({@code app}), SQL executions of every caller ({@code
   *     db}) or outgoing calls of every caller ({@code external})
   * @param callsPerMin {@code calls} per minute of the range
   * @param tps transactions per second ({@code app})
   * @param p95Ms p95 (applications: DD states, C-53; databases and hosts: bucket estimate, C-14)
   * @param errorRate errors / calls
   * @param timeoutRate timeouts / calls ({@code external})
   * @param sqlTimeMs SQL time of every caller ({@code db})
   * @param estimated whether {@code p95_ms} is a bucket estimate (C-14)
   */
  @Schema(name = "AppMapNode")
  public record Node(
      String id,
      @Schema(
              allowableValues = {"app", "db", "external", "restricted"},
              description =
                  "restricted: the one node that stands for every application the user may not"
                      + " see (ADR-0010 C-276): no name, no figures, edges only")
          String type,
      @JsonProperty("app_id") @Nullable Integer appId,
      @ArgosUntrusted String name,
      @ArgosUntrusted @Nullable String env,
      @Schema(allowableValues = {"UP", "WARN", "BUSY", "STALE", "DOWN"}) @Nullable String status,
      @JsonProperty("db_id") @Nullable String dbId,
      @ArgosUntrusted @Nullable String vendor,
      @JsonProperty("host_id") @Nullable String hostId,
      @ArgosUntrusted List<String> hosts,
      boolean instrumented,
      long calls,
      @JsonProperty("calls_per_min") @Nullable Double callsPerMin,
      @Nullable Double tps,
      @JsonProperty("p95_ms") @Nullable Double p95Ms,
      @JsonProperty("error_rate") @Nullable Double errorRate,
      @JsonProperty("timeout_rate") @Nullable Double timeoutRate,
      @JsonProperty("sql_time_ms") @Nullable Long sqlTimeMs,
      boolean estimated) {}

  /**
   * A directed edge from a caller to a callee node.
   *
   * @param from caller node id
   * @param to callee node id
   * @param basis {@code client}: the caller's complete SQL or outgoing call statistics over the
   *     range (application to database, to host, and to an application whose host resolved to it);
   *     {@code trace}: the callee's transactions in {@code trace_window} linked to the caller by
   *     the distributed trace (application to application)
   * @param calls calls in its window
   * @param callsPerMin calls per minute of its window
   * @param avgMs average time
   * @param p95Ms p95 ({@code trace}: DD states of the callee transactions; {@code client}: bucket
   *     estimate, C-14)
   * @param errorRate errors / calls
   * @param timeoutRate timeouts / calls (outgoing calls only)
   * @param timeShare the call time over the caller's transaction time in the range ({@code client}
   *     edges)
   * @param estimated whether {@code p95_ms} is a bucket estimate (C-14)
   */
  @Schema(name = "AppMapEdge")
  public record Edge(
      String from,
      String to,
      @Schema(allowableValues = {"client", "trace"}) String basis,
      long calls,
      @JsonProperty("calls_per_min") @Nullable Double callsPerMin,
      @JsonProperty("avg_ms") @Nullable Double avgMs,
      @JsonProperty("p95_ms") @Nullable Double p95Ms,
      @JsonProperty("error_rate") @Nullable Double errorRate,
      @JsonProperty("timeout_rate") @Nullable Double timeoutRate,
      @JsonProperty("time_share") @Nullable Double timeShare,
      boolean estimated) {}
}

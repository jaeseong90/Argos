/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.apps;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** The response types of the application and instance resources (14 §4.3). */
public final class AppViews {

  private AppViews() {}

  /**
   * An application (14 §4.3 {@code GET /apps}, {@code GET /apps/{appId}}).
   *
   * @param appId {@code apps.id}
   * @param name name (collected through the agent Hello for auto-registered applications)
   * @param env environment
   * @param group group, or null
   * @param instancesTotal instances that are not archived
   * @param instancesUp instances in {@code UP} or {@code WARN} of the instance state machine (12
   *     §4.2; the same count as {@code instances.up} of the overview)
   * @param tokensActive the application's usable agent tokens: active, or rotating within their
   *     grace, not revoked and not expired (a count only, WO-39)
   * @param registrationPolicy {@code auto} or {@code approval}: the application's own policy, or
   *     the environment default {@code argos.agent.auto-register.<env>} when it has none (ADR-0010
   *     C-231 (7))
   * @param registrationPolicyInherited true when {@code registrationPolicy} is the environment
   *     default (the application sets none), false when it is the application's own
   * @param recommendedRulesApplied whether the recommended alert rules were applied
   * @param lastSeenAt the latest connection of its instances, or null
   * @param apdexTMs Apdex T
   * @param slowThresholdMs XLog slow threshold
   * @param createdAt creation time
   * @param registeredFromAppId the home application of an environment variant (C-155), or null
   * @param kinds transaction kinds ({@code HTTP}, {@code BATCH}, {@code MESSAGE}) recorded in the
   *     last 7 days, sorted ({@code GET /apps/{appId}} only, ADR-0010 C-205 (4), C-191 (2)); null
   *     in the list and when ClickHouse cannot answer (unknown, never "none")
   * @param appPackages the Java packages of the application's own code, set by an administrator
   *     ({@code PATCH /apps/{appId}}, ADR-0010 C-207 (3)); empty when none is set
   */
  @Schema(name = "App")
  public record App(
      @JsonProperty("app_id") int appId,
      @ArgosUntrusted String name,
      @ArgosUntrusted String env,
      @ArgosUntrusted @Nullable String group,
      @JsonProperty("instances_total") int instancesTotal,
      @JsonProperty("instances_up") int instancesUp,
      @Schema(
              description =
                  "The application's usable agent tokens: active, or rotating within their grace"
                      + " period, neither revoked nor expired (05 §2.11 application list; a count"
                      + " only, never a token or prefix).")
          @JsonProperty("tokens_active")
          int tokensActive,
      @JsonProperty("registration_policy") String registrationPolicy,
      @Schema(
              description =
                  "True when registration_policy is the environment default"
                      + " (argos.agent.auto-register.<env>) because the application sets none;"
                      + " false when the application sets it (ADR-0010 C-231 (7)).")
          @JsonProperty("registration_policy_inherited")
          @Nullable Boolean registrationPolicyInherited,
      @JsonProperty("recommended_rules_applied") boolean recommendedRulesApplied,
      @JsonProperty("last_seen_at") @Nullable Instant lastSeenAt,
      @JsonProperty("apdex_t_ms") int apdexTMs,
      @JsonProperty("slow_threshold_ms") int slowThresholdMs,
      @JsonProperty("created_at") Instant createdAt,
      @JsonProperty("registered_from_app_id") @Nullable Integer registeredFromAppId,
      @Schema(
              description =
                  "Transaction kinds (HTTP, BATCH, MESSAGE) recorded in the last 7 days, sorted."
                      + " Only GET /apps/{appId} fills it; null in the list and when ClickHouse"
                      + " cannot answer (unknown, not none). The UI disables the batch kind filter"
                      + " for an application whose kinds lack BATCH (ADR-0010 C-191 (2)).")
          @Nullable List<String> kinds,
      @Schema(
              description =
                  "The Java packages of the application's own code (at most 50), set by an"
                      + " administrator with PATCH /apps/{appId}. Stack frames of these packages"
                      + " are the application's frames (ADR-0010 C-207 (3)); empty when none is"
                      + " set.")
          @JsonProperty("app_packages")
          List<String> appPackages) {}

  /**
   * The application of an instance.
   *
   * @param appId id
   * @param name name
   * @param env environment
   */
  @Schema(name = "AppRef")
  public record AppRef(
      @JsonProperty("app_id") int appId, @ArgosUntrusted String name, @ArgosUntrusted String env) {}

  /**
   * An instance (14 §4.3 {@code GET /apps/{appId}/instances}, {@code GET /instances/{id}}).
   *
   * @param instanceId {@code instances.id}
   * @param app its application
   * @param name stored name (names over 128 characters are stored shortened, C-157 (4))
   * @param host host name
   * @param pid process id
   * @param state {@code UP}, {@code WARN}, {@code BUSY}, {@code STALE} or {@code DOWN} from the
   *     server's instance state machine (12 §4.2; {@code STALE} is shown as "Suspected down",
   *     {@code BUSY} is additive, ADR-0011 C-320 and C-321)
   * @param agentVersion agent version
   * @param compat {@code ok}, {@code old} or {@code unsupported} against the server's accepted
   *     agent versions
   * @param configHash agent configuration hash
   * @param configDrift whether the hash differs from the most common hash of the application's
   *     instances; null without a hash
   * @param lastHeartbeatAt last heartbeat of the live session, else the last connection
   * @param clockSkewMs clock offset of the live session, else the stored one, or null
   * @param drops24h agent drops in the last 24 h ({@code argos_agent_dropped_total}), null when the
   *     agent reported no such series
   * @param modulesDisabled the instrumentation modules the agent reported disabled, sorted; null
   *     for an instance the state machine does not track (DOWN: unknown)
   * @param ipMode remote IP mode
   * @param userIdMode user id mode
   * @param queryStringMode query string mode
   * @param sqlParamMode bind parameter mode
   * @param virtualThreads whether virtual threads are used
   * @param cgroup {@code v1}, {@code v2} or {@code none} as the agent reports it (free text of the
   *     handshake, so untrusted)
   * @param jvmVersion JVM version
   * @param jvmVendor JVM vendor
   * @param os operating system
   * @param protocolVersion protocol version
   * @param remoteConfigAllow remotely changeable keys (SEC-23)
   * @param startedAt process start (agent clock), or null
   * @param connectedAt start of the live session, or null
   * @param firstSeenAt first connection
   * @param lastSeenAt last connection, or null
   * @param archivedAt archive time, or null
   * @param version application version (F-A21)
   * @param stateCause why the instance is {@code STALE}, {@code BUSY} or {@code DOWN} ({@code
   *     stream_closed}, {@code heartbeat_missed}, {@code gc_pressure}, {@code stall}, {@code
   *     command}, {@code busy_timeout}, {@code no_reconnect_after_restart}, {@code agent_bye};
   *     additive, ADR-0011 C-320); absent while {@code UP} or {@code WARN} or when unknown
   * @param stateSince when the instance entered its state, absent when unknown
   * @param liveness the busy evidence and heartbeat interval of a tracked instance, absent for an
   *     instance the state machine does not track
   */
  @Schema(name = "Instance")
  public record Instance(
      @JsonProperty("instance_id") int instanceId,
      AppRef app,
      @ArgosUntrusted String name,
      @ArgosUntrusted @Nullable String host,
      @Nullable Integer pid,
      String state,
      @JsonProperty("agent_version") @ArgosUntrusted @Nullable String agentVersion,
      @Nullable String compat,
      @JsonProperty("config_hash") @ArgosUntrusted @Nullable String configHash,
      @JsonProperty("config_drift") @Nullable Boolean configDrift,
      @JsonProperty("last_heartbeat_at") @Nullable Instant lastHeartbeatAt,
      @JsonProperty("clock_skew_ms") @Nullable Long clockSkewMs,
      @JsonProperty("drops_24h") @Nullable Long drops24h,
      @JsonProperty("modules_disabled") @ArgosUntrusted @Nullable List<String> modulesDisabled,
      @JsonProperty("ip_mode") @Nullable String ipMode,
      @JsonProperty("user_id_mode") @Nullable String userIdMode,
      @JsonProperty("query_string_mode") @Nullable String queryStringMode,
      @JsonProperty("sql_param_mode") @Nullable String sqlParamMode,
      @JsonProperty("virtual_threads") @Nullable Boolean virtualThreads,
      @ArgosUntrusted @Nullable String cgroup,
      @JsonProperty("jvm_version") @ArgosUntrusted @Nullable String jvmVersion,
      @JsonProperty("jvm_vendor") @ArgosUntrusted @Nullable String jvmVendor,
      @ArgosUntrusted @Nullable String os,
      @JsonProperty("protocol_version") @Nullable Integer protocolVersion,
      @JsonProperty("remote_config_allow") @ArgosUntrusted @Nullable List<String> remoteConfigAllow,
      @JsonProperty("started_at") @Nullable Instant startedAt,
      @JsonProperty("connected_at") @Nullable Instant connectedAt,
      @JsonProperty("first_seen_at") Instant firstSeenAt,
      @JsonProperty("last_seen_at") @Nullable Instant lastSeenAt,
      @JsonProperty("archived_at") @Nullable Instant archivedAt,
      @ArgosUntrusted @Nullable String version,
      @JsonProperty("state_cause") @JsonInclude(JsonInclude.Include.NON_NULL)
          @Nullable String stateCause,
      @JsonProperty("state_since") @JsonInclude(JsonInclude.Include.NON_NULL)
          @Nullable Instant stateSince,
      @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable Liveness liveness) {}

  /**
   * The liveness values of an instance (14 §4.3, ADR-0011 C-320, DSN-14-21): each null when
   * unknown.
   *
   * @param gcPauseMax10mMs the longest GC pause of the last 10 minutes, ms
   * @param heapAfterGcPct the last heap usage after GC, percent
   * @param stallMax10mMs the longest delay of the agent's 1-second watch tick in the last 10
   *     minutes, ms
   * @param heartbeatIntervalS the heartbeat interval the server asks of agents, seconds
   */
  @Schema(name = "InstanceLiveness")
  public record Liveness(
      @JsonProperty("gc_pause_max_ms_10m") @Nullable Long gcPauseMax10mMs,
      @JsonProperty("heap_after_gc_pct") @Nullable Double heapAfterGcPct,
      @JsonProperty("stall_max_ms_10m") @Nullable Long stallMax10mMs,
      @JsonProperty("heartbeat_interval_s") @Nullable Integer heartbeatIntervalS) {}
}

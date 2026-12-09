/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.network;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The JSON of the SNMP trap API ({@code /api/v1/network/traps}, {@code
 * /api/v1/admin/network/traps}; docs/24 sections 8 and 11, ADR-0011 C-307). Varbind values, trap
 * names from operator definitions and source-reported strings are {@code x-argos-untrusted}: render
 * as text only (SEC-124). Values were masked before storage (sensitive varbinds {@code ****}, the
 * others per the trap varbind privacy mode). Request and response records are separate.
 */
final class NetworkTrapDtos {

  private NetworkTrapDtos() {}

  /** One stored notification of {@code GET /network/traps}. */
  @Schema(name = "NetworkTrap")
  record Trap(
      @Schema(description = "UUIDv7 of the row") String id,
      @Schema(description = "Receive time (a repeat summary: its last repeat)") Instant ts,
      @Schema(
              description = "The NETWORK_DEVICE entity (unsigned decimal), null when unmatched",
              pattern = NetworkDtos.ID_PATTERN)
          @JsonProperty("device_entity_id")
          @Nullable String deviceEntityId,
      @Schema(description = "The device when it still exists")
          NetworkDtos.@Nullable DeviceRef device,
      @Schema(description = "The device namespace, empty when unmatched") String namespace,
      @Schema(description = "UDP source address (the container gateway when rewritten)")
          String source,
      @Schema(allowableValues = {"v1", "v2c", "v3"}) @ArgosUntrusted String version,
      @Schema(description = "Notification OID (v1: RFC 3584 form)") @JsonProperty("trap_oid")
          String trapOid,
      @Schema(description = "Definition name, null without definition")
          @JsonProperty("trap_name")
          @ArgosUntrusted
          @Nullable String trapName,
      @Schema(description = "MIB module of the definition")
          @JsonProperty("trap_mib")
          @ArgosUntrusted
          @Nullable String trapMib,
      @Schema(allowableValues = {"info", "warning", "critical"}) String severity,
      @Schema(
              description = "How the device was found (docs/24 8.4)",
              allowableValues = {"engine_id", "agent_addr", "trap_address", "source", "unmatched"})
          @JsonProperty("match_method")
          String matchMethod,
      @Schema(
              description =
                  "source_rewritten, dedup_summary, truncated, auth_no_priv (v3 without privacy),"
                      + " inform")
          List<String> flags,
      @Schema(description = "1, or the repeats a dedup_summary row stands for")
          @JsonProperty("repeat_count")
          long repeatCount,
      @Schema(description = "v3 authoritative engine ID (hex) of a trap") @JsonProperty("engine_id")
          @Nullable String engineId,
      @JsonProperty("varbind_count") int varbindCount) {}

  /** {@code GET /network/traps/{id}}. */
  @Schema(name = "NetworkTrapDetail")
  record TrapDetail(
      Trap trap,
      @Schema(description = "The trap credential that authenticated it (no secret)")
          @JsonProperty("credential_id")
          String credentialId,
      @Schema(description = "v1 PDU fields, null for v2c and v3") @Nullable V1 v1,
      @Schema(description = "sysUpTime.0 or the v1 time-stamp, 1/100 s")
          @JsonProperty("uptime_ticks")
          @Nullable Long uptimeTicks,
      @Schema(description = "Definition description") @ArgosUntrusted @Nullable String description,
      @Schema(description = "Public reference of the definition (https)") @ArgosUntrusted
          @Nullable String reference,
      @Schema(description = "Varbinds in received order without sysUpTime.0 and snmpTrapOID.0")
          List<Varbind> varbinds) {}

  /** The v1 fields of a trap. */
  @Schema(name = "NetworkTrapV1")
  record V1(
      @ArgosUntrusted String enterprise,
      @Schema(description = "0 to 6") int generic,
      long specific,
      @Schema(description = "agent-addr, null for 0.0.0.0") @JsonProperty("agent_addr")
          @Nullable String agentAddr) {}

  /** One varbind. */
  @Schema(name = "NetworkTrapVarbind")
  record Varbind(
      String oid,
      @Schema(description = "Name from the definition or a standard name, null when unknown")
          @ArgosUntrusted
          @Nullable String name,
      @Schema(
              description =
                  "integer, octet_string, oid, ip_address, counter32, gauge32, timeticks, opaque,"
                      + " counter64, null, no_such_object, no_such_instance, end_of_mib_view")
          String type,
      @Schema(description = "Text of the value, masked; '****' for a sensitive varbind")
          @ArgosUntrusted
          String value) {}

  // --- admin ---

  /** {@code GET/PUT /admin/network/traps/settings}. */
  @Schema(name = "NetworkTrapSettings")
  record Settings(
      @Schema(description = "Whether the listener should run (default off)") boolean enabled,
      @Schema(description = "Days traps are kept, 7 to 90 (default 30)")
          @JsonProperty("retention_days")
          int retentionDays,
      @Schema(description = "Privacy modes of collected device strings (docs/24 section 14)")
          Privacy privacy,
      @Schema(description = "Whether the UDP port is bound") boolean listening,
      @Schema(description = "argos.ndm.trap-bind") String bind,
      @Schema(description = "argos.ndm.trap-port (the container port)") int port,
      @Schema(description = "The bound port, 0 when not listening") @JsonProperty("bound_port")
          int boundPort,
      @Schema(
              description = "Why the listener is not running although enabled",
              allowableValues = {"bind_failed", "engine_unavailable"})
          @Nullable String error,
      @Schema(
              description =
                  "Argos's SNMP engine ID (hex): the engine ID devices must use for v3 informs")
          @JsonProperty("engine_id")
          String engineId,
      @Schema(description = "Notifications of the last hour") @JsonProperty("last_hour_total")
          long lastHourTotal,
      @Schema(description = "Of those, from the container gateway (source rewritten)")
          @JsonProperty("last_hour_rewritten")
          long lastHourRewritten,
      @Schema(description = "Decoded notifications waiting") @JsonProperty("queue_depth")
          int queueDepth,
      @Schema(description = "Rows waiting for ClickHouse") @JsonProperty("store_waiting")
          int storeWaiting,
      @Schema(description = "Whether the last ClickHouse insert failed")
          @JsonProperty("store_failing")
          boolean storeFailing,
      @Schema(
              description =
                  "Totals since start by result (accepted, rate_limited, too_big, auth_failed,"
                      + " unknown_community, malformed, queue_full, store_failed, deduplicated)")
          Map<String, Long> results,
      @Schema(description = "Trap definitions in effect") int definitions,
      @Schema(description = "Skipped definition files and entries (file: reason)")
          @JsonProperty("definition_errors")
          @ArgosUntrusted
          List<String> definitionErrors,
      @Schema(description = "retention_not_applied when ClickHouse refused the new retention")
          List<String> warnings) {}

  /** The privacy modes (settings key {@code ndm.privacy}). */
  @Schema(name = "NetworkPrivacyModes")
  record Privacy(
      @Schema(allowableValues = {"off", "masked", "plain"}) @JsonProperty("sys_contact")
          String sysContact,
      @Schema(allowableValues = {"off", "masked", "plain"}) @JsonProperty("sys_location")
          String sysLocation,
      @Schema(
              description = "ifAlias and LLDP/CDP remote port descriptions",
              allowableValues = {"masked", "plain"})
          @JsonProperty("if_alias")
          String ifAlias,
      @Schema(allowableValues = {"masked", "plain"}) @JsonProperty("trap_varbinds")
          String trapVarbinds) {}

  /** {@code PUT /admin/network/traps/settings}: absent fields keep their value. */
  @Schema(name = "NetworkTrapSettingsRequest")
  record SettingsRequest(
      @Nullable Boolean enabled,
      @Schema(minimum = "7", maximum = "90") @JsonProperty("retention_days")
          @Nullable Integer retentionDays,
      @Nullable PrivacyRequest privacy) {}

  /** The privacy part of a settings request: absent fields keep their value. */
  @Schema(name = "NetworkPrivacyModesRequest")
  record PrivacyRequest(
      @Schema(allowableValues = {"off", "masked", "plain"}) @JsonProperty("sys_contact")
          @Nullable String sysContact,
      @Schema(allowableValues = {"off", "masked", "plain"}) @JsonProperty("sys_location")
          @Nullable String sysLocation,
      @Schema(allowableValues = {"masked", "plain"}) @JsonProperty("if_alias")
          @Nullable String ifAlias,
      @Schema(allowableValues = {"masked", "plain"}) @JsonProperty("trap_varbinds")
          @Nullable String trapVarbinds) {}

  /** One severity override of {@code GET /admin/network/traps/overrides}. */
  @Schema(name = "NetworkTrapOverride")
  record TrapOverride(
      @JsonProperty("trap_oid") String trapOid,
      @Schema(description = "The severity to use, null to keep the definition's")
          @Nullable String severity,
      @Schema(description = "Ignored traps are counted, not stored") boolean ignored,
      @Schema(description = "The definition of the OID, null when there is none")
          @Nullable Definition definition,
      @Schema(description = "Who changed it last (user id), null when deleted")
          @JsonProperty("updated_by")
          @Nullable String updatedBy,
      @JsonProperty("updated_at") Instant updatedAt) {}

  /** A trap definition (built-in or operator). */
  @Schema(name = "NetworkTrapDefinition")
  record Definition(
      @ArgosUntrusted String name,
      @ArgosUntrusted String mib,
      @Schema(allowableValues = {"info", "warning", "critical"}) String severity,
      @Schema(description = "The definition file group") @ArgosUntrusted String group) {}

  /** {@code PUT /admin/network/traps/overrides}: the whole list replaces the stored one. */
  @Schema(name = "NetworkTrapOverridesRequest")
  record OverridesRequest(@Nullable List<OverrideRequest> overrides) {}

  /** One override of a request. */
  @Schema(name = "NetworkTrapOverrideRequest")
  record OverrideRequest(
      @Schema(description = "Numeric OID", maxLength = 600) @JsonProperty("trap_oid")
          @Nullable String trapOid,
      @Schema(allowableValues = {"info", "warning", "critical"}) @Nullable String severity,
      @Nullable Boolean ignored) {}

  /** One source of unmatched traps ({@code GET /admin/network/traps/unmatched-sources}). */
  @Schema(name = "NetworkTrapUnmatchedSource")
  record UnmatchedSource(
      String source,
      @Schema(description = "Notifications since the server started") long count,
      @JsonProperty("last_seen") Instant lastSeen,
      @JsonProperty("last_trap_oid") String lastTrapOid,
      @Schema(description = "Whether the source is the container gateway (address rewritten)")
          boolean rewritten) {}
}

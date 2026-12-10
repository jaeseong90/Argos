/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.network;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.auth.Sensitive;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The JSON of the network device monitoring API ({@code /api/v1/network}, {@code
 * /api/v1/admin/network}; docs/24 sections 11, 12, ADR-0011 C-307). Strings a device reports
 * (sysName, sysDescr, interface names and aliases, hardware and neighbour fields) are {@code
 * x-argos-untrusted}: render as text only (SEC-124). Request and response records are separate (the
 * contract lint refuses a schema used both ways). Secrets are write-only: no response carries a
 * community or passphrase, only {@code *_set} flags (SEC-120).
 */
final class NetworkDtos {

  private NetworkDtos() {}

  static final String ID_PATTERN = "^[0-9]{1,20}$";

  // --- shared ---

  /** A device as the other end of a link (summary, dependencies, neighbours). */
  @Schema(name = "NetworkDeviceRef")
  record DeviceRef(
      @Schema(description = "The NETWORK_DEVICE entity (unsigned decimal)", pattern = ID_PATTERN)
          @JsonProperty("entity_id")
          String entityId,
      @Schema(description = "The device id (admin API)") @JsonProperty("device_id") String deviceId,
      @Schema(description = "The display name") @ArgosUntrusted String name,
      @Schema(description = "The management address") String address,
      @Schema(allowableValues = {"unknown", "up", "unresponsive", "down", "disabled"})
          String state) {}

  /** A team a device is assigned to (PD-5: its members see the device). */
  @Schema(name = "NetworkTeam")
  record TeamRef(
      @Schema(description = "The team id") String id,
      @Schema(description = "The team name") @ArgosUntrusted String name) {}

  // --- viewer: summary and list ---

  /** {@code GET /network/summary}. */
  @Schema(name = "NetworkSummary")
  record Summary(
      @JsonProperty("devices_total") int devicesTotal,
      @Schema(description = "Visible devices by state (unknown, up, unresponsive, down, disabled)")
          @JsonProperty("devices_by_state")
          Map<String, Integer> devicesByState,
      @Schema(description = "The devices that are down (at most 50)") @JsonProperty("down_devices")
          List<DeviceRef> downDevices,
      @Schema(
              description =
                  "Monitored critical interfaces that are down after having been up (docs/24 6.5)")
          @JsonProperty("critical_links_down")
          int criticalLinksDown,
      @Schema(description = "Devices with an item in critical state")
          @JsonProperty("collection_errors")
          int collectionErrors,
      @Schema(
              description =
                  "SNMP traps received in the last hour on the visible devices (unmatched traps"
                      + " for administrators only; a repeat summary row counts its repeats); null"
                      + " while trap reception is off or when the count cannot be read")
          @JsonProperty("traps_1h")
          @Nullable Long traps1h) {}

  /** One row of {@code GET /network/devices}. */
  @Schema(name = "NetworkDeviceRow")
  record DeviceRow(
      @Schema(pattern = ID_PATTERN) @JsonProperty("entity_id") String entityId,
      @JsonProperty("device_id") String deviceId,
      @ArgosUntrusted String name,
      String address,
      int port,
      String namespace,
      @Schema(allowableValues = {"unknown", "up", "unresponsive", "down", "disabled"}) String state,
      @Schema(description = "Vendor key (profile or enterprise number)") @ArgosUntrusted
          @Nullable String vendor,
      @ArgosUntrusted @Nullable String model,
      @Schema(description = "Device type of the profile") @Nullable String type,
      @Nullable String profile,
      @JsonProperty("os_version") @ArgosUntrusted @Nullable String osVersion,
      @JsonProperty("sys_name") @ArgosUntrusted @Nullable String sysName,
      @JsonProperty("cpu_percent") @Nullable Double cpuPercent,
      @JsonProperty("memory_percent") @Nullable Double memoryPercent,
      @JsonProperty("uptime_seconds") @Nullable Double uptimeSeconds,
      @JsonProperty("response_ms") @Nullable Double responseMs,
      @JsonProperty("interfaces_up") int interfacesUp,
      @JsonProperty("interfaces_total") int interfacesTotal,
      @JsonProperty("interfaces_monitored") int interfacesMonitored,
      @JsonProperty("last_poll_at") @Nullable Instant lastPollAt,
      @Schema(description = "Assigned teams by name") @ArgosUntrusted List<String> teams,
      @Schema(
              description = "The worst status of the device's enabled items",
              allowableValues = {"ok", "warning", "critical", "unknown"})
          String collection,
      @Schema(description = "Open alerts of network rules that name the device (docs/26 3.1.2)")
          @JsonProperty("open_alerts")
          int openAlerts,
      @Schema(
              allowableValues = {"warn", "critical"},
              description = "The highest severity of the open alerts, null without any")
          @JsonProperty("alert_severity")
          @Nullable String alertSeverity,
      @Schema(description = "Where the device is mounted (its first placement), or null")
          NetworkFleetDtos.@Nullable Location location) {

    /** The row with its alert and location columns. */
    DeviceRow with(int alerts, @Nullable String severity, NetworkFleetDtos.@Nullable Location at) {
      return new DeviceRow(
          entityId,
          deviceId,
          name,
          address,
          port,
          namespace,
          state,
          vendor,
          model,
          type,
          profile,
          osVersion,
          sysName,
          cpuPercent,
          memoryPercent,
          uptimeSeconds,
          responseMs,
          interfacesUp,
          interfacesTotal,
          interfacesMonitored,
          lastPollAt,
          teams,
          collection,
          alerts,
          severity,
          at);
    }
  }

  // --- viewer: one device ---

  /** Availability: 1 - the average of {@code snmp_device_down} (docs/24 section 12.2). */
  @Schema(name = "NetworkAvailability")
  record Availability(
      @Schema(description = "Ratio 0..1 over 24 hours, null without data") @JsonProperty("h24")
          @Nullable Double h24,
      @Schema(description = "Over 7 days") @JsonProperty("d7") @Nullable Double d7,
      @Schema(description = "Over 30 days") @JsonProperty("d30") @Nullable Double d30) {}

  /** {@code GET /network/devices/{entityId}}. */
  @Schema(name = "NetworkDeviceDetail")
  record DeviceDetail(
      DeviceRow device,
      @JsonProperty("sys_descr") @ArgosUntrusted @Nullable String sysDescr,
      @JsonProperty("sys_object_id") @Nullable String sysObjectId,
      @Schema(description = "Per the privacy mode (not collected by default)")
          @JsonProperty("sys_contact")
          @ArgosUntrusted
          @Nullable String sysContact,
      @Schema(description = "Per the privacy mode (masked by default)")
          @JsonProperty("sys_location")
          @ArgosUntrusted
          @Nullable String sysLocation,
      @ArgosUntrusted @Nullable String serial,
      @JsonProperty("engine_id") @Nullable String engineId,
      @JsonProperty("counter_bits") @Nullable Integer counterBits,
      @JsonProperty("profile_version") @Nullable Integer profileVersion,
      @JsonProperty("profile_pinned") boolean profilePinned,
      @JsonProperty("state_since") @Nullable Instant stateSince,
      @JsonProperty("last_inventory_at") @Nullable Instant lastInventoryAt,
      @Schema(allowableValues = {"manual", "csv", "discovery"}) String source,
      boolean enabled,
      Availability availability) {}

  /** One interface. */
  @Schema(name = "NetworkInterface")
  record InterfaceRow(
      @Schema(description = "The NETWORK_INTERFACE entity when monitored", pattern = ID_PATTERN)
          @JsonProperty("entity_id")
          @Nullable String entityId,
      @JsonProperty("if_index") long ifIndex,
      @Schema(description = "Identity basis: name:<ifName>, descr:<ifDescr> or idx:<ifIndex>")
          @ArgosUntrusted
          String basis,
      @ArgosUntrusted String name,
      @JsonProperty("if_name") @ArgosUntrusted @Nullable String ifName,
      @JsonProperty("if_descr") @ArgosUntrusted @Nullable String ifDescr,
      @Schema(description = "ifAlias per the privacy mode (masked by default)")
          @JsonProperty("if_alias")
          @ArgosUntrusted
          @Nullable String ifAlias,
      @JsonProperty("if_type") int ifType,
      @ArgosUntrusted @Nullable String mac,
      @Schema(
              allowableValues = {"up", "degraded", "down", "off", "absent", "unknown"},
              description = "docs/24 section 6.4")
          String status,
      @JsonProperty("admin_status") int adminStatus,
      @JsonProperty("oper_status") int operStatus,
      @JsonProperty("ever_up") boolean everUp,
      @Schema(description = "Speed in bit/s by docs/24 6.3 rule 6, null when unknown")
          @JsonProperty("speed_bps")
          @Nullable Long speedBps,
      @JsonProperty("custom_speed_in") @Nullable Long customSpeedIn,
      @JsonProperty("custom_speed_out") @Nullable Long customSpeedOut,
      @JsonProperty("expected_speed") @Nullable Long expectedSpeed,
      @JsonProperty("max_speed_30d") @Nullable Long maxSpeed30d,
      @JsonProperty("counter_bits") @Nullable Integer counterBits,
      boolean monitored,
      @JsonProperty("monitor_override") @Nullable Boolean monitorOverride,
      @Schema(
              description =
                  "Why it is not monitored: software_loopback, null_name, never_up_admin_down,"
                      + " rule, cap, override")
          @JsonProperty("filter_reason")
          @Nullable String filterReason,
      boolean critical,
      @JsonProperty("critical_auto") boolean criticalAuto,
      @JsonProperty("critical_override") @Nullable Boolean criticalOverride,
      @JsonProperty("metric_groups") @Nullable String metricGroups,
      @JsonProperty("last_change_ticks") @Nullable Long lastChangeTicks,
      @JsonProperty("last_seen") Instant lastSeen,
      @Schema(description = "The rates of the last interface poll (monitored interfaces), or null")
          @Nullable Rates rates) {}

  /**
   * The rates of an interface's last poll (docs/24 section 6.2, 6.3): the values its {@code
   * snmp_if_*} series got at {@code at}. A value is null when it could not be computed (no speed:
   * no utilisation; the first sample: no rates at all).
   */
  @Schema(name = "NetworkInterfaceRates")
  record Rates(
      @Schema(description = "The poll's time slot") Instant at,
      @JsonProperty("in_bps") @Nullable Double inBps,
      @JsonProperty("out_bps") @Nullable Double outBps,
      @Schema(description = "Percent of the speed, null without a speed")
          @JsonProperty("in_utilization_percent")
          @Nullable Double inUtilizationPercent,
      @JsonProperty("out_utilization_percent") @Nullable Double outUtilizationPercent,
      @JsonProperty("in_pps") @Nullable Double inPps,
      @JsonProperty("out_pps") @Nullable Double outPps,
      @Schema(description = "Errors / (packets + errors) x 100") @JsonProperty("in_error_percent")
          @Nullable Double inErrorPercent,
      @JsonProperty("out_error_percent") @Nullable Double outErrorPercent,
      @JsonProperty("in_discard_percent") @Nullable Double inDiscardPercent,
      @JsonProperty("out_discard_percent") @Nullable Double outDiscardPercent) {}

  /** {@code GET /network/interfaces/{entityId}}. */
  @Schema(name = "NetworkInterfaceDetail")
  record InterfaceDetail(
      @JsonProperty("interface") InterfaceRow iface,
      DeviceRef device,
      @Schema(
              description =
                  "1 - the average of snmp_if_link_down over 24 hours, 7 and 30 days (null without"
                      + " data)")
          Availability availability) {}

  /** One ENTITY-MIB node. */
  @Schema(name = "NetworkHardware")
  record HardwareNode(
      long index,
      @Schema(description = "entPhysicalContainedIn, 0 for the root") @JsonProperty("parent_index")
          long parentIndex,
      @Schema(
              description =
                  "chassis, backplane, container, power_supply, fan, sensor, module, port, stack,"
                      + " cpu or other")
          @JsonProperty("class")
          String entClass,
      @ArgosUntrusted @Nullable String name,
      @ArgosUntrusted @Nullable String descr,
      @ArgosUntrusted @Nullable String model,
      @ArgosUntrusted @Nullable String serial,
      @ArgosUntrusted @Nullable String firmware,
      @ArgosUntrusted @Nullable String software,
      @JsonProperty("hardware_rev") @ArgosUntrusted @Nullable String hardwareRev,
      @Nullable Boolean fru) {}

  /** One LLDP or CDP neighbour. */
  @Schema(name = "NetworkNeighbor")
  record NeighborRow(
      @Schema(allowableValues = {"lldp", "cdp"}) String protocol,
      @JsonProperty("local_if_index") long localIfIndex,
      @JsonProperty("local_interface") @ArgosUntrusted @Nullable String localInterface,
      @JsonProperty("remote_chassis_id") @ArgosUntrusted String remoteChassisId,
      @JsonProperty("remote_port_id") @ArgosUntrusted String remotePortId,
      @JsonProperty("remote_sys_name") @ArgosUntrusted @Nullable String remoteSysName,
      @Schema(description = "Per the ifAlias privacy mode")
          @JsonProperty("remote_port_desc")
          @ArgosUntrusted
          @Nullable String remotePortDesc,
      @JsonProperty("remote_mgmt_address") @Nullable String remoteMgmtAddress,
      @Schema(description = "The polled device it is, when matched") @JsonProperty("matched_device")
          @Nullable DeviceRef matchedDevice,
      @JsonProperty("last_seen") @Nullable Instant lastSeen) {}

  /** One state event. */
  @Schema(name = "NetworkEvent")
  record EventRow(
      Instant ts,
      @Schema(
              allowableValues = {
                "device_down",
                "device_up",
                "snmp_unresponsive",
                "reboot",
                "if_state",
                "speed_change",
                "profile_changed",
                "inventory_changed",
                "engine_id_changed",
                "discovered",
                "missing"
              })
          String type,
      @Schema(pattern = ID_PATTERN) @JsonProperty("interface_entity_id")
          @Nullable String interfaceEntityId,
      @Nullable String from,
      @Nullable String to,
      @Nullable String detail) {}

  /** One collection item of a device. */
  @Schema(name = "NetworkItemHealth")
  record ItemView(
      String item,
      boolean enabled,
      @JsonProperty("interval_seconds") int intervalSeconds,
      @Schema(allowableValues = {"ok", "warning", "critical", "unknown"}) String status,
      @Schema(description = "Reason code (docs/24 section 3.6)") @Nullable String reason,
      @Schema(description = "English hint; the UI translates the reason") @Nullable String hint,
      @JsonProperty("last_run_at") @Nullable Instant lastRunAt,
      @JsonProperty("last_success_at") @Nullable Instant lastSuccessAt,
      @JsonProperty("duration_ms") long durationMs,
      int requests,
      @JsonProperty("varbinds") int varBinds,
      @JsonProperty("get_batch") int getBatch,
      @JsonProperty("max_repetitions") int maxRepetitions,
      @JsonProperty("budget_exceeded_in_a_row") int budgetExceededInARow,
      @Schema(description = "Small facts of the last run (profile, counts)") @ArgosUntrusted
          Map<String, String> facts) {}

  /** {@code GET /network/devices/{entityId}/monitoring}. */
  @Schema(name = "NetworkMonitoring")
  record Monitoring(
      @Schema(pattern = ID_PATTERN) @JsonProperty("entity_id") String entityId,
      @Schema(allowableValues = {"unknown", "up", "unresponsive", "down", "disabled"}) String state,
      @Schema(allowableValues = {"ok", "warning", "critical", "unknown"}) String overall,
      @Schema(description = "Whether polling runs on this server (argos.ndm.enabled)")
          @JsonProperty("runner_enabled")
          boolean runnerEnabled,
      List<ItemView> items) {}

  // --- viewer: profiles ---

  /** One usable profile. */
  @Schema(name = "NetworkProfile")
  record ProfileRow(
      String name,
      @JsonProperty("profile_version") int profileVersion,
      @Schema(allowableValues = {"builtin", "user"}) String origin,
      @JsonProperty("overrides_builtin") boolean overridesBuiltin,
      @Schema(description = "Devices that use it now") int devices,
      @Schema(description = "The profile and its ancestors, nearest first") List<String> chain,
      @Nullable String vendor,
      @Nullable String type,
      int metrics,
      @JsonProperty("sys_object_ids") List<String> sysObjectIds,
      @Nullable String description) {}

  /** A file or profile that could not be used. */
  @Schema(name = "NetworkProfileProblem")
  record ProfileProblem(
      @Schema(allowableValues = {"builtin", "user"}) String origin,
      String file,
      @Nullable String profile,
      List<String> errors) {}

  /** {@code GET /network/profiles}. */
  @Schema(name = "NetworkProfiles")
  record Profiles(
      List<ProfileRow> profiles,
      List<ProfileProblem> problems,
      @Schema(description = "Built-in profiles that rank equally for a pattern (a build error)")
          @JsonProperty("builtin_conflicts")
          List<String> builtinConflicts) {}

  // --- admin: devices ---

  /** An item setting in a request. */
  @Schema(name = "NetworkItemSettingRequest")
  record ItemSettingRequest(
      @Schema(requiredMode = RequiredMode.REQUIRED) Boolean enabled,
      @Schema(
              description =
                  "10 (reachability and ping only), 15, 20, 30, 60, 120, 300, 900 or 3600")
          @JsonProperty("interval_seconds")
          @Nullable Integer intervalSeconds) {}

  /** An item setting in a response. */
  @Schema(name = "NetworkItemSetting")
  record ItemSetting(
      boolean enabled, @JsonProperty("interval_seconds") @Nullable Integer intervalSeconds) {}

  /** Ping settings in a request (C-307 (13) PD-7: no ICMP in v1). */
  @Schema(name = "NetworkPingRequest")
  record PingRequest(
      @Schema(allowableValues = {"auto", "tcp", "off"}) @Nullable String method,
      @Schema(description = "1 to 4 TCP ports for method tcp") @JsonProperty("tcp_ports")
          @Nullable List<Integer> tcpPorts) {}

  /** Ping settings in a response. */
  @Schema(name = "NetworkPing")
  record Ping(
      @Schema(allowableValues = {"auto", "tcp", "off"}) String method,
      @JsonProperty("tcp_ports") List<Integer> tcpPorts) {}

  /** Interface selection rules in a request (docs/24 section 5.6). */
  @Schema(name = "NetworkInterfaceRulesRequest")
  record InterfaceRulesRequest(
      @JsonProperty("include_types") @Nullable List<Integer> includeTypes,
      @JsonProperty("exclude_types") @Nullable List<Integer> excludeTypes,
      @Schema(maxLength = 256) @JsonProperty("include_name") @Nullable String includeName,
      @Schema(maxLength = 256) @JsonProperty("exclude_name") @Nullable String excludeName,
      @Schema(maxLength = 256) @JsonProperty("include_alias") @Nullable String includeAlias,
      @Schema(maxLength = 256) @JsonProperty("exclude_alias") @Nullable String excludeAlias,
      @Schema(description = "The extended metric group (default true)")
          @Nullable Boolean extended) {}

  /** Interface selection rules in a response. */
  @Schema(name = "NetworkInterfaceRules")
  record InterfaceRules(
      @JsonProperty("include_types") List<Integer> includeTypes,
      @JsonProperty("exclude_types") List<Integer> excludeTypes,
      @JsonProperty("include_name") @Nullable String includeName,
      @JsonProperty("exclude_name") @Nullable String excludeName,
      @JsonProperty("include_alias") @Nullable String includeAlias,
      @JsonProperty("exclude_alias") @Nullable String excludeAlias,
      boolean extended) {}

  /** {@code POST/PUT /admin/network/devices}. */
  @Schema(name = "NetworkDeviceRequest")
  record DeviceRequest(
      @Schema(
              description = "IP address literal (no host names)",
              requiredMode = RequiredMode.REQUIRED)
          String address,
      @Schema(description = "UDP port, default 161") @Nullable Integer port,
      @Schema(description = "Default 'default'", pattern = "^[a-z0-9][a-z0-9_.-]{0,63}$")
          @Nullable String namespace,
      @Schema(description = "Display name, default the address", maxLength = 255)
          @Nullable String name,
      @Schema(description = "A pinned credential; absent: automatic selection by scope")
          @JsonProperty("credential_id")
          @Nullable String credentialId,
      @JsonProperty("profile_pin") @Nullable String profilePin,
      @Nullable Map<String, ItemSettingRequest> items,
      @Nullable PingRequest ping,
      @JsonProperty("interface_rules") @Nullable InterfaceRulesRequest interfaceRules,
      @Schema(description = "Operator tags (at most 32, reserved keys refused)")
          @Nullable Map<String, String> tags,
      @Nullable Boolean enabled,
      @Schema(description = "Kept by the discovery lifecycle") @Nullable Boolean pinned,
      @Schema(
              description =
                  "Team ids the device is assigned to (at most 16; PD-5: members of these teams see"
                      + " the device, its interfaces and its traps). Absent: unchanged; empty:"
                      + " none. 400 invalid_request (teams: invalid, not_found, max_16)")
          @Nullable List<String> teams) {}

  /** {@code GET /admin/network/devices[/{id}]}. */
  @Schema(name = "NetworkDeviceSettings")
  record DeviceSettings(
      @JsonProperty("device_id") String deviceId,
      @Schema(pattern = ID_PATTERN) @JsonProperty("entity_id") String entityId,
      @JsonProperty("identity_key") String identityKey,
      String namespace,
      String address,
      int port,
      @ArgosUntrusted String name,
      @JsonProperty("credential_id") @Nullable String credentialId,
      @JsonProperty("credential_learnt") @Nullable String credentialLearnt,
      @JsonProperty("profile_pin") @Nullable String profilePin,
      Map<String, ItemSetting> items,
      Ping ping,
      @JsonProperty("interface_rules") InterfaceRules interfaceRules,
      @ArgosUntrusted Map<String, String> tags,
      boolean enabled,
      boolean pinned,
      @Schema(description = "The teams the device is assigned to, by name") List<TeamRef> teams,
      @Schema(allowableValues = {"manual", "csv", "discovery"}) String source,
      @Schema(allowableValues = {"unknown", "up", "unresponsive", "down"}) String state,
      @JsonProperty("created_at") Instant createdAt,
      @JsonProperty("updated_at") Instant updatedAt) {}

  /** {@code POST /admin/network/devices/import}. */
  @Schema(name = "NetworkImportRequest")
  record ImportRequest(
      @Schema(
              description =
                  "CSV with a header: address, port, namespace, name, credential (name or id),"
                      + " profile, tags (k=v;k=v), teams (team names a;b, at most 16; an unknown"
                      + " team refuses the row: team_not_found); at most 500 rows",
              requiredMode = RequiredMode.REQUIRED)
          String csv,
      @Schema(description = "Validate only") @JsonProperty("dry_run") @Nullable Boolean dryRun) {}

  /** The outcome of an import. */
  @Schema(name = "NetworkImportResult")
  record ImportResult(
      @JsonProperty("dry_run") boolean dryRun,
      int rows,
      int created,
      @Schema(description = "Row number (1 = first data row) to the reason code")
          Map<String, String> refused) {}

  /** {@code POST /admin/network/devices/test}: the device fields plus an optional saved device. */
  @Schema(name = "NetworkTestRequest")
  record TestRequest(
      @Schema(requiredMode = RequiredMode.REQUIRED) String address,
      @Nullable Integer port,
      @JsonProperty("credential_id") @Nullable String credentialId,
      @JsonProperty("profile_pin") @Nullable String profilePin,
      @Schema(description = "A saved device (its engine memory is reused)")
          @JsonProperty("device_id")
          @Nullable String deviceId) {}

  /** One step of a connection test. */
  @Schema(name = "NetworkTestStep")
  record TestStep(
      @Schema(allowableValues = {"address", "scope", "engine", "system", "profile", "sample"})
          String step,
      boolean ok,
      @Nullable String reason,
      @JsonProperty("millis") long millis) {}

  /** The result of a connection test (nothing is stored). */
  @Schema(name = "NetworkTestResult")
  record TestResult(
      boolean ok,
      List<TestStep> steps,
      @JsonProperty("sys_name") @ArgosUntrusted @Nullable String sysName,
      @JsonProperty("sys_descr") @ArgosUntrusted @Nullable String sysDescr,
      @JsonProperty("sys_object_id") @Nullable String sysObjectId,
      @Nullable String profile,
      @JsonProperty("missing_oids") int missingOids,
      @Schema(description = "Another privacy protocol name that decrypted (docs/24 3.2)")
          @Nullable String suggestion,
      @JsonProperty("credential_id") @Nullable String credentialId) {}

  /** {@code PUT /admin/network/interfaces/{entityId}}: null clears an override. */
  @Schema(name = "NetworkInterfaceOverrideRequest")
  record InterfaceOverrideRequest(
      @Nullable Boolean monitor,
      @JsonProperty("speed_in") @Nullable Long speedIn,
      @JsonProperty("speed_out") @Nullable Long speedOut,
      @JsonProperty("expected_speed") @Nullable Long expectedSpeed,
      @Nullable Boolean critical,
      @Schema(allowableValues = {"core", "core,extended"}) @JsonProperty("metric_groups")
          @Nullable String metricGroups) {}

  /** {@code PUT /admin/network/devices/{id}/dependencies}. */
  @Schema(name = "NetworkDependenciesRequest")
  record DependenciesRequest(
      @Schema(description = "Upstream device ids (at most 8)", requiredMode = RequiredMode.REQUIRED)
          List<String> parents) {}

  /** The upstream devices of a device. */
  @Schema(name = "NetworkDependencies")
  record Dependencies(List<DeviceRef> parents) {}

  // --- admin: recommended alert rules ---

  /** One recommended network alert template. */
  @Schema(name = "NetworkRecommendedRule")
  record RecommendedRule(
      @Schema(description = "Template key (ndm_*); the UI translates by key") String key,
      @Schema(description = "English name") String name,
      @Schema(
              description =
                  "Its rules exist (or existed: a deleted rule counts, it is not created again)")
          boolean created,
      @Schema(description = "Part of 'apply all' (the selected-trap template is not)")
          boolean recommended) {}

  /** {@code GET /admin/network/recommended-rules}. */
  @Schema(name = "NetworkRecommendedRules")
  record RecommendedRules(
      @Schema(description = "Registered network devices") int devices,
      @Schema(description = "Recommended templates whose rules were never created") int missing,
      @Schema(description = "devices > 0 and missing > 0: offer 'apply recommended rules'")
          @JsonProperty("show_hint")
          boolean showHint,
      List<RecommendedRule> templates) {}

  /** {@code POST /admin/network/recommended-rules/apply}. */
  @Schema(name = "NetworkRecommendedRulesApplyRequest")
  record RecommendedApplyRequest(
      @Schema(description = "Template keys (ndm_*); absent: every recommended template")
          @Nullable List<String> keys) {}

  /** A template not created by an apply. */
  @Schema(name = "NetworkRecommendedRuleSkipped")
  record RecommendedSkipped(
      String key,
      @Schema(
              description = "exists or unknown_template",
              allowableValues = {"exists", "unknown_template"})
          String reason) {}

  /** The outcome of an apply. */
  @Schema(name = "NetworkRecommendedRulesApplied")
  record RecommendedApplied(
      @Schema(description = "The new server alert rules") List<String> created,
      List<RecommendedSkipped> skipped) {}

  // --- admin: credentials ---

  /** {@code POST/PUT /admin/network/credentials}. */
  @Schema(name = "NetworkCredentialRequest")
  record CredentialRequest(
      @Schema(maxLength = 64) @Nullable String name,
      @Schema(allowableValues = {"v2c", "v3"}) @Nullable String version,
      @Schema(description = "poll, trap or both") @Nullable List<String> usage,
      @Schema(
              description = "Write-only v2c community",
              accessMode = Schema.AccessMode.WRITE_ONLY,
              maxLength = 128)
          @Sensitive
          @Nullable String community,
      @Schema(maxLength = 32) @Nullable String user,
      @Schema(allowableValues = {"md5", "sha1", "sha224", "sha256", "sha384", "sha512"})
          @JsonProperty("auth_protocol")
          @Nullable String authProtocol,
      @Schema(
              description = "Write-only v3 authentication passphrase (8 to 128 characters)",
              accessMode = Schema.AccessMode.WRITE_ONLY,
              maxLength = 128)
          @JsonProperty("auth_passphrase")
          @Sensitive
          @Nullable String authPassphrase,
      @Schema(
              allowableValues = {
                "des",
                "aes128",
                "aes192-blumenthal",
                "aes256-blumenthal",
                "aes192-cisco",
                "aes256-cisco"
              },
              description = "Absent: authNoPriv")
          @JsonProperty("priv_protocol")
          @Nullable String privProtocol,
      @Schema(
              description = "Write-only v3 privacy passphrase (8 to 128 characters)",
              accessMode = Schema.AccessMode.WRITE_ONLY,
              maxLength = 128)
          @JsonProperty("priv_passphrase")
          @Sensitive
          @Nullable String privPassphrase,
      @Schema(maxLength = 32) @JsonProperty("context_name") @Nullable String contextName,
      @Schema(description = "CIDR ranges the credential may be sent to (1 to 32)")
          @Nullable List<String> scope,
      @Nullable Integer priority) {

    /** Never the secrets. */
    @Override
    public String toString() {
      return "CredentialRequest[name=" + name + "]";
    }
  }

  /** A credential as the API shows it (no secret). */
  @Schema(name = "NetworkCredential")
  record Credential(
      String id,
      String name,
      @Schema(allowableValues = {"v2c", "v3"}) @ArgosUntrusted String version,
      List<String> usage,
      @Nullable String user,
      @JsonProperty("auth_protocol") @Nullable String authProtocol,
      @JsonProperty("priv_protocol") @Nullable String privProtocol,
      @Schema(allowableValues = {"auth_no_priv", "auth_priv"}) @JsonProperty("security_level")
          @Nullable String securityLevel,
      @JsonProperty("context_name") @Nullable String contextName,
      List<String> scope,
      int priority,
      @Schema(description = "Always set for v2c: write-only") @JsonProperty("community_set")
          boolean communitySet,
      @JsonProperty("auth_passphrase_set") boolean authPassphraseSet,
      @JsonProperty("priv_passphrase_set") boolean privPassphraseSet,
      @Schema(description = "v2c_plaintext, weak_auth, weak_privacy, v3_no_privacy")
          List<String> warnings,
      @Schema(description = "Devices that pin it") int devices,
      @JsonProperty("created_at") Instant createdAt,
      @JsonProperty("updated_at") Instant updatedAt) {}
}

/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.network;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosAudit;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.ObjectAccessPolicy;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.integrations.spi.snmp.AddressRange;
import io.argos.server.ndm.device.AddressRules;
import io.argos.server.ndm.discovery.DiscoveryModel;
import io.argos.server.ndm.discovery.DiscoveryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Network discovery: {@code /api/v1/admin/network/discovery/*} (docs/24 sections 7, 11; SEC-122).
 * Administrators only; discovery is off until a range exists. Every change and run is audited.
 */
@RestController
@RequestMapping("/api/v1/admin/network/discovery")
@RequiresRole(Role.ADMIN)
public class NetworkDiscoveryController {

  /** A range set request. */
  record RangeRequest(
      @Schema(requiredMode = RequiredMode.REQUIRED, maxLength = 64) @Nullable String name,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "IPv4 CIDRs, each /20 or narrower, at most 50 and 65,536 addresses")
          @Nullable List<String> cidrs,
      @Schema(description = "Addresses or CIDRs never probed (at most 1,000)")
          @Nullable List<String> excludes,
      @Schema(description = "Confirms ranges outside private address space")
          @JsonProperty("public_ranges")
          @Nullable Boolean publicRanges,
      @Schema(description = "Probes per second, 1 to 500 (default 50)") @Nullable Integer pps,
      @Schema(description = "UDP port probed and given to found devices, default 161")
          @Nullable Integer port,
      @Schema(
              description =
                  "Schedule in hours, 1 to 8760 (default 24); null keeps manual runs only")
          @JsonProperty("interval_hours")
          @Nullable Integer intervalHours,
      @Schema(description = "Credentials to try, at most 5 in order; empty: by scope and priority")
          @JsonProperty("credential_ids")
          @Nullable List<String> credentialIds,
      @Schema(description = "Register found devices (default true)") @JsonProperty("auto_monitor")
          @Nullable Boolean autoMonitor,
      @Nullable String namespace,
      @Nullable Boolean enabled) {

    DiscoveryService.Command command() {
      List<UUID> creds =
          credentialIds == null
              ? null
              : credentialIds.stream()
                  .map(c -> ObjectAccessPolicy.requireUuidV4(c, "credential_ids"))
                  .toList();
      return new DiscoveryService.Command(
          name,
          cidrs,
          excludes,
          publicRanges,
          pps,
          port,
          intervalHours,
          creds,
          autoMonitor,
          namespace,
          enabled);
    }
  }

  /** A range set. */
  record RangeView(
      String id,
      String name,
      List<String> cidrs,
      List<String> excludes,
      @JsonProperty("public_ranges") boolean publicRanges,
      int pps,
      int port,
      @JsonProperty("interval_hours") @Nullable Integer intervalHours,
      @JsonProperty("credential_ids") List<String> credentialIds,
      @JsonProperty("auto_monitor") boolean autoMonitor,
      String namespace,
      boolean enabled,
      @Schema(
              description =
                  "Addresses a run probes (network and broadcast addresses and exclusions removed)")
          long addresses,
      @Schema(description = "Expected duration of a run in seconds at one credential per address")
          @JsonProperty("estimated_seconds")
          long estimatedSeconds,
      @JsonProperty("last_run_at") @Nullable Instant lastRunAt,
      @JsonProperty("next_run_at") @Nullable Instant nextRunAt) {

    static RangeView of(DiscoveryModel.Range r, long addresses) {
      return new RangeView(
          r.id().toString(),
          r.name(),
          r.cidrs().stream().map(AddressRange::toString).toList(),
          r.excludes().stream().map(AddressRange::toString).toList(),
          r.publicRanges(),
          r.pps(),
          r.port(),
          r.intervalHours(),
          r.credentialIds().stream().map(UUID::toString).toList(),
          r.autoMonitor(),
          r.namespace(),
          r.enabled(),
          addresses,
          (addresses + r.pps() - 1) / r.pps(),
          r.lastRunAt(),
          r.nextRunAt());
    }
  }

  /** A run. */
  record RunView(
      String id,
      @JsonProperty("range_id") String rangeId,
      @Schema(allowableValues = {"manual", "schedule"}) String trigger,
      @Schema(allowableValues = {"running", "done", "failed", "cancelled"}) String status,
      int addresses,
      int probed,
      int found,
      @JsonProperty("new_devices") int newDevices,
      int missing,
      @Nullable String reason,
      @JsonProperty("started_at") Instant startedAt,
      @JsonProperty("finished_at") @Nullable Instant finishedAt) {

    static RunView of(DiscoveryModel.Run r) {
      return new RunView(
          r.id().toString(),
          r.rangeId().toString(),
          r.trigger(),
          r.status(),
          r.addresses(),
          r.probed(),
          r.found(),
          r.newDevices(),
          r.missing(),
          r.reason(),
          r.startedAt(),
          r.finishedAt());
    }
  }

  /** One address of a run. */
  record ResultView(
      String address,
      @Schema(allowableValues = {"new", "known", "duplicate", "missing"}) String outcome,
      @JsonProperty("sys_object_id") @Nullable String sysObjectId,
      @JsonProperty("sys_name") @ArgosUntrusted @Nullable String sysName,
      @JsonProperty("sys_descr") @ArgosUntrusted @Nullable String sysDescr,
      @JsonProperty("engine_id") @Nullable String engineId,
      @JsonProperty("credential_id") @Nullable String credentialId,
      @JsonProperty("device_id") @Nullable String deviceId,
      @JsonProperty("seen_at") Instant seenAt) {

    static ResultView of(DiscoveryModel.Result r) {
      return new ResultView(
          AddressRules.text(r.address()),
          r.outcome(),
          r.sysObjectId(),
          r.sysName(),
          r.sysDescr(),
          r.engineId(),
          r.credentialId() == null ? null : r.credentialId().toString(),
          r.deviceId() == null ? null : r.deviceId().toString(),
          r.seenAt());
    }
  }

  private final DiscoveryService service;

  public NetworkDiscoveryController(DiscoveryService service) {
    this.service = service;
  }

  /** The range sets. */
  @GetMapping("/ranges")
  @ArgosLimits(rowsMax = DiscoveryService.MAX_RANGE_SETS)
  @Operation(
      operationId = "network_discovery_ranges_list",
      summary = "List network discovery ranges")
  public Envelope<List<RangeView>> list() {
    return Envelope.of(
        service.list().stream().map(r -> RangeView.of(r, service.addresses(r))).toList());
  }

  /** One range set. */
  @GetMapping("/ranges/{id}")
  @Operation(operationId = "network_discovery_ranges_get", summary = "One network discovery range")
  public Envelope<RangeView> get(@PathVariable("id") String id) {
    DiscoveryModel.Range r = service.get(uuid(id));
    return Envelope.of(RangeView.of(r, service.addresses(r)));
  }

  /** Creates a range set. */
  @PostMapping("/ranges")
  @ResponseStatus(HttpStatus.CREATED)
  @ArgosAudit(AuditEvent.NDM_DISCOVERY_RANGE_CREATED)
  @Operation(
      operationId = "network_discovery_ranges_create",
      summary = "Create a network discovery range",
      description =
          "IPv4 only, each CIDR /20 or narrower, at most 50 CIDRs and 65,536 addresses, public"
              + " ranges only with public_ranges true; 400 invalid_request with the field and"
              + " reason otherwise.")
  public Envelope<RangeView> create(
      @RequestBody(required = false) RangeRequest body, HttpServletRequest request) {
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("cidrs", "required");
    }
    ArgosPrincipal p = principal();
    DiscoveryModel.Range r = service.create(body.command(), Actor.user(p, request), p.userId());
    return Envelope.of(RangeView.of(r, service.addresses(r)));
  }

  /** Replaces a range set. */
  @PutMapping("/ranges/{id}")
  @ArgosAudit(AuditEvent.NDM_DISCOVERY_RANGE_UPDATED)
  @Operation(
      operationId = "network_discovery_ranges_update",
      summary = "Change a network discovery range")
  public Envelope<RangeView> update(
      @PathVariable("id") String id,
      @RequestBody(required = false) RangeRequest body,
      HttpServletRequest request) {
    UUID rangeId = uuid(id);
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("cidrs", "required");
    }
    ArgosPrincipal p = principal();
    DiscoveryModel.Range r =
        service.update(rangeId, body.command(), Actor.user(p, request), p.userId());
    return Envelope.of(RangeView.of(r, service.addresses(r)));
  }

  /** Deletes a range set (found devices stay). */
  @DeleteMapping("/ranges/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @ArgosAudit(AuditEvent.NDM_DISCOVERY_RANGE_DELETED)
  @Operation(
      operationId = "network_discovery_ranges_delete",
      summary = "Delete a network discovery range")
  public void delete(@PathVariable("id") String id, HttpServletRequest request) {
    UUID rangeId = uuid(id);
    service.delete(rangeId, Actor.user(principal(), request));
  }

  /** Starts a run now. */
  @PostMapping("/ranges/{id}/run")
  @ResponseStatus(HttpStatus.ACCEPTED)
  @ArgosAudit(AuditEvent.NDM_DISCOVERY_RUN)
  @Operation(
      operationId = "network_discovery_run",
      summary = "Run a network discovery range now",
      description = "One run at a time: 409 invalid_state while another runs.")
  public Envelope<RunView> run(@PathVariable("id") String id, HttpServletRequest request) {
    UUID rangeId = uuid(id);
    ArgosPrincipal p = principal();
    return Envelope.of(
        RunView.of(service.start(rangeId, "manual", Actor.user(p, request), p.userId())));
  }

  /** The newest runs of a range set. */
  @GetMapping("/ranges/{id}/runs")
  @ArgosLimits(rowsMax = 50)
  @Operation(operationId = "network_discovery_runs", summary = "Runs of a network discovery range")
  public Envelope<List<RunView>> runs(
      @PathVariable("id") String id,
      @RequestParam(name = "limit", required = false) Integer limit) {
    int n = limit == null ? 20 : Math.max(1, Math.min(50, limit));
    return Envelope.of(service.runs(uuid(id), n).stream().map(RunView::of).toList());
  }

  /** The results of a run. */
  @GetMapping("/runs/{runId}/results")
  @ArgosLimits(rowsMax = 1000)
  @Operation(
      operationId = "network_discovery_results",
      summary = "Results of a network discovery run")
  public Envelope<List<ResultView>> results(
      @PathVariable("runId") String runId,
      @RequestParam(name = "limit", required = false) Integer limit) {
    int n = limit == null ? 1000 : Math.max(1, Math.min(1000, limit));
    return Envelope.of(service.results(uuid(runId), n).stream().map(ResultView::of).toList());
  }

  private static ArgosPrincipal principal() {
    return ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
  }

  private static UUID uuid(String text) {
    return ObjectAccessPolicy.requireUuidV4(text, "id");
  }
}

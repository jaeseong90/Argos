/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.network;

import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosAudit;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.ObjectAccessPolicy;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.integrations.ItemSetting;
import io.argos.server.integrations.spi.snmp.AddressRange;
import io.argos.server.ndm.NdmTopology;
import io.argos.server.ndm.credentials.CredentialService;
import io.argos.server.ndm.credentials.StoredCredential;
import io.argos.server.ndm.device.AddressRules;
import io.argos.server.ndm.device.DeviceService;
import io.argos.server.ndm.device.NdmDevice;
import io.argos.server.ndm.inventory.InterfaceRecord;
import io.argos.server.ndm.profile.ProfileService;
import io.argos.server.web.security.RateLimitBucket;
import io.argos.server.web.security.RateLimited;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Network device administration: {@code /api/v1/admin/network/*} (docs/24 section 11, ADR-0011
 * C-307, SEC-120, SEC-122). Administrators only: devices and credentials are global objects, the
 * secrets are write-only, a connection test sends packets. Every change and test is audited.
 */
@RestController
@RequestMapping("/api/v1/admin/network")
@RequiresRole(Role.ADMIN)
public class NetworkAdminController {

  private final DeviceService devices;
  private final CredentialService credentials;
  private final ProfileService profiles;
  private final NetworkQueries queries;
  private final NdmTopology topology;

  public NetworkAdminController(
      DeviceService devices,
      CredentialService credentials,
      ProfileService profiles,
      NetworkQueries queries,
      NdmTopology topology) {
    this.devices = devices;
    this.credentials = credentials;
    this.profiles = profiles;
    this.queries = queries;
    this.topology = topology;
  }

  // --- devices ---

  /** Every device's settings. */
  @GetMapping("/devices")
  @ArgosLimits(rowsMax = 20_000)
  @Operation(operationId = "network_admin_devices_list", summary = "List network device settings")
  public Envelope<List<NetworkDtos.DeviceSettings>> listDevices() {
    return Envelope.of(devices.list().stream().map(this::settings).toList());
  }

  /** One device's settings. */
  @GetMapping("/devices/{id}")
  @Operation(operationId = "network_admin_devices_get", summary = "Network device settings")
  public Envelope<NetworkDtos.DeviceSettings> getDevice(@PathVariable("id") String id) {
    return Envelope.of(settings(devices.get(uuid(id, "id"))));
  }

  /** Registers a device. */
  @PostMapping("/devices")
  @ResponseStatus(HttpStatus.CREATED)
  @ArgosAudit(AuditEvent.NDM_DEVICE_CREATED)
  @Operation(
      operationId = "network_admin_devices_create",
      summary = "Register a network device",
      description =
          "address is an IP literal (no host names); loopback, link-local, multicast, broadcast"
              + " and reserved addresses are refused (address_blocked_*). A pinned credential must"
              + " contain the address in its scope. teams assigns the device to teams (PD-5: their"
              + " members see it); an unknown team is 400 invalid_request (teams: not_found).")
  public Envelope<NetworkDtos.DeviceSettings> createDevice(
      @RequestBody(required = false) NetworkDtos.@Nullable DeviceRequest body,
      HttpServletRequest request) {
    ArgosPrincipal p = NetworkController.principal();
    NdmDevice d =
        devices.create(command(require(body)), "manual", Actor.user(p, request), p.userId());
    return Envelope.of(settings(d));
  }

  /** Replaces a device's settings. */
  @PutMapping("/devices/{id}")
  @ArgosAudit(AuditEvent.NDM_DEVICE_UPDATED)
  @Operation(
      operationId = "network_admin_devices_update",
      summary = "Change a network device",
      description =
          "Absent fields keep their values. teams replaces the device's teams (empty: none;"
              + " absent: unchanged); a new address is another entity, which takes the teams"
              + " along.")
  public Envelope<NetworkDtos.DeviceSettings> updateDevice(
      @PathVariable("id") String id,
      @RequestBody(required = false) NetworkDtos.@Nullable DeviceRequest body,
      HttpServletRequest request) {
    UUID deviceId = uuid(id, "id");
    ArgosPrincipal p = NetworkController.principal();
    NdmDevice d =
        devices.update(deviceId, command(require(body)), Actor.user(p, request), p.userId());
    return Envelope.of(settings(d));
  }

  /** Deletes a device with its inventory. */
  @DeleteMapping("/devices/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @ArgosAudit(AuditEvent.NDM_DEVICE_DELETED)
  @Operation(operationId = "network_admin_devices_delete", summary = "Delete a network device")
  public void deleteDevice(@PathVariable("id") String id, HttpServletRequest request) {
    UUID deviceId = uuid(id, "id");
    devices.delete(deviceId, Actor.user(NetworkController.principal(), request));
  }

  /** Imports devices from CSV. */
  @PostMapping("/devices/import")
  @ArgosAudit(AuditEvent.NDM_DEVICE_IMPORTED)
  @Operation(
      operationId = "network_admin_devices_import",
      summary = "Import network devices from CSV",
      description =
          "At most 500 data rows; dry_run validates only. refused maps a row number (1 = the first"
              + " data row) to its reason code.")
  public Envelope<NetworkDtos.ImportResult> importDevices(
      @RequestBody(required = false) NetworkDtos.@Nullable ImportRequest body,
      HttpServletRequest request) {
    if (body == null || body.csv() == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("csv", "required");
    }
    if (body.csv().length() > 512 * 1024) {
      throw new ApiException(ErrorCode.PAYLOAD_TOO_LARGE).detail("csv", "max_512k");
    }
    ArgosPrincipal p = NetworkController.principal();
    DeviceService.ImportResult r =
        devices.importCsv(
            body.csv(), Boolean.TRUE.equals(body.dryRun()), Actor.user(p, request), p.userId());
    Map<String, String> refused = new LinkedHashMap<>();
    r.refused().forEach((k, v) -> refused.put(Integer.toString(k), v));
    return Envelope.of(new NetworkDtos.ImportResult(r.dryRun(), r.rows(), r.created(), refused));
  }

  /** Tests a connection with values that are not saved. */
  @PostMapping("/devices/test")
  @RateLimited(RateLimitBucket.HEAVY)
  @ArgosAudit(AuditEvent.NDM_DEVICE_TESTED)
  @Operation(
      operationId = "network_admin_devices_test",
      summary = "Test a network device connection",
      description =
          "Steps: address, scope, engine (v3), system, profile, sample. Nothing is stored. At most"
              + " 10 tests per user per minute (429). 409 secret_unavailable when no credential to"
              + " try can be decrypted (no packet is sent).")
  public Envelope<NetworkDtos.TestResult> testDevice(
      @RequestBody(required = false) NetworkDtos.@Nullable TestRequest body,
      HttpServletRequest request) {
    if (body == null || body.address() == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("address", "required");
    }
    UUID deviceId =
        body.deviceId() == null || body.deviceId().isBlank()
            ? null
            : uuid(body.deviceId(), "device_id");
    UUID credentialId =
        body.credentialId() == null || body.credentialId().isBlank()
            ? null
            : uuid(body.credentialId(), "credential_id");
    DeviceService.Command c =
        new DeviceService.Command(
            null,
            body.address(),
            body.port(),
            null,
            credentialId,
            NetworkController.blank(body.profilePin()),
            null,
            null,
            null,
            null,
            null,
            null,
            null);
    ArgosPrincipal p = NetworkController.principal();
    DeviceService.TestResult r = devices.test(c, deviceId, Actor.user(p, request), p.userId());
    List<NetworkDtos.TestStep> steps = new ArrayList<>();
    for (DeviceService.Step s : r.steps()) {
      steps.add(new NetworkDtos.TestStep(s.step(), s.ok(), s.reason(), s.millis()));
    }
    return Envelope.of(
        new NetworkDtos.TestResult(
            r.ok(),
            steps,
            r.sysName(),
            r.sysDescr(),
            r.sysObjectId(),
            r.profile(),
            r.missingOids(),
            r.suggestion(),
            r.credentialId() == null ? null : r.credentialId().toString()));
  }

  /** The upstream devices of a device. */
  @GetMapping("/devices/{id}/dependencies")
  @Operation(
      operationId = "network_admin_dependencies_get",
      summary = "Upstream devices of a network device")
  public Envelope<NetworkDtos.Dependencies> dependencies(@PathVariable("id") String id) {
    return Envelope.of(dependencyView(devices.parents(uuid(id, "id"))));
  }

  /** Replaces the upstream devices. */
  @PutMapping("/devices/{id}/dependencies")
  @ArgosAudit(AuditEvent.NDM_DEPENDENCY_CHANGED)
  @Operation(
      operationId = "network_admin_dependencies_update",
      summary = "Set the upstream devices of a network device",
      description =
          "At most 8; a cycle or a chain deeper than 8 devices is refused (400 invalid_request,"
              + " parents cycle_or_depth). Topology inhibition follows these relations.")
  public Envelope<NetworkDtos.Dependencies> setDependencies(
      @PathVariable("id") String id,
      @RequestBody(required = false) NetworkDtos.@Nullable DependenciesRequest body,
      HttpServletRequest request) {
    UUID deviceId = uuid(id, "id");
    if (body == null || body.parents() == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("parents", "required");
    }
    List<UUID> parents = new ArrayList<>();
    for (String s : body.parents()) {
      parents.add(uuid(s, "parents"));
    }
    ArgosPrincipal p = NetworkController.principal();
    List<UUID> stored = devices.setParents(deviceId, parents, Actor.user(p, request), p.userId());
    topology.refreshQuietly();
    return Envelope.of(dependencyView(stored));
  }

  private NetworkDtos.Dependencies dependencyView(List<UUID> parents) {
    List<NetworkDtos.DeviceRef> out = new ArrayList<>();
    for (UUID id : parents) {
      queries.deviceById(id).ifPresent(d -> out.add(queries.ref(d)));
    }
    return new NetworkDtos.Dependencies(out);
  }

  // --- interfaces ---

  /** Stores operator overrides of an interface. */
  @PutMapping("/interfaces/{entityId}")
  @ArgosAudit(AuditEvent.NDM_INTERFACE_OVERRIDE)
  @Operation(
      operationId = "network_admin_interfaces_update",
      summary = "Override an interface",
      description =
          "monitor, speed_in, speed_out, expected_speed (bit/s), critical, metric_groups (core or"
              + " core,extended); null clears an override. The device's inventory runs next.")
  public Envelope<NetworkDtos.InterfaceRow> overrideInterface(
      @PathVariable("entityId") String entityId,
      @RequestBody(required = false) NetworkDtos.@Nullable InterfaceOverrideRequest body,
      HttpServletRequest request) {
    long id = NetworkQueries.entityId(entityId);
    NetworkDtos.InterfaceOverrideRequest b =
        body == null
            ? new NetworkDtos.InterfaceOverrideRequest(null, null, null, null, null, null)
            : body;
    devices.overrideInterface(
        id,
        b.monitor(),
        b.speedIn(),
        b.speedOut(),
        b.expectedSpeed(),
        b.critical(),
        b.metricGroups(),
        Actor.user(NetworkController.principal(), request));
    InterfaceRecord r = queries.interfaceRecord(entityId);
    NdmDevice d = devices.get(r.deviceId());
    return Envelope.of(queries.interfaceRow(d, r));
  }

  // --- profiles ---

  /** Reloads the profiles. */
  @PostMapping("/profiles/reload")
  @ArgosAudit(AuditEvent.NDM_PROFILE_RELOADED)
  @Operation(
      operationId = "network_admin_profiles_reload",
      summary = "Reload network device profiles",
      description =
          "Reads the built-in and user profiles again; devices pick the new ones at their next inventory.")
  public Envelope<NetworkDtos.Profiles> reloadProfiles(HttpServletRequest request) {
    profiles.reload(Actor.user(NetworkController.principal(), request));
    return Envelope.of(queries.profiles());
  }

  // --- credentials ---

  /** Every credential (no secret). */
  @GetMapping("/credentials")
  @ArgosLimits(rowsMax = CredentialService.MAX_CREDENTIALS)
  @Operation(operationId = "network_admin_credentials_list", summary = "List SNMP credentials")
  public Envelope<List<NetworkDtos.Credential>> listCredentials() {
    return Envelope.of(
        credentials.list().stream().map(NetworkAdminController::credential).toList());
  }

  /** One credential (no secret). */
  @GetMapping("/credentials/{id}")
  @Operation(operationId = "network_admin_credentials_get", summary = "One SNMP credential")
  public Envelope<NetworkDtos.Credential> getCredential(@PathVariable("id") String id) {
    return Envelope.of(credential(credentials.get(uuid(id, "id"))));
  }

  /** Creates a credential. */
  @PostMapping("/credentials")
  @ResponseStatus(HttpStatus.CREATED)
  @ArgosAudit(AuditEvent.NDM_CREDENTIAL_CREATED)
  @Operation(
      operationId = "network_admin_credentials_create",
      summary = "Create an SNMP credential",
      description =
          "v2c: community. v3: user, auth_protocol and auth_passphrase (noAuthNoPriv is not"
              + " supported), priv_protocol and priv_passphrase (absent: authNoPriv). scope is"
              + " required: the credential is never sent outside it. 409 secret_unavailable"
              + " without a master key.")
  public Envelope<NetworkDtos.Credential> createCredential(
      @RequestBody(required = false) NetworkDtos.@Nullable CredentialRequest body,
      HttpServletRequest request) {
    ArgosPrincipal p = NetworkController.principal();
    return Envelope.of(
        credential(credentials.create(command(require(body)), Actor.user(p, request), p.userId())));
  }

  /** Changes a credential; secrets only when given (required again for a wider scope). */
  @PutMapping("/credentials/{id}")
  @ArgosAudit(AuditEvent.NDM_CREDENTIAL_UPDATED)
  @Operation(
      operationId = "network_admin_credentials_update",
      summary = "Change an SNMP credential",
      description =
          "Absent secrets keep the stored ones. A wider scope needs the secrets again (400"
              + " scope secret_required_for_wider_scope).")
  public Envelope<NetworkDtos.Credential> updateCredential(
      @PathVariable("id") String id,
      @RequestBody(required = false) NetworkDtos.@Nullable CredentialRequest body,
      HttpServletRequest request) {
    UUID credentialId = uuid(id, "id");
    ArgosPrincipal p = NetworkController.principal();
    return Envelope.of(
        credential(
            credentials.update(
                credentialId, command(require(body)), Actor.user(p, request), p.userId())));
  }

  /** Deletes a credential no device pins. */
  @DeleteMapping("/credentials/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @ArgosAudit(AuditEvent.NDM_CREDENTIAL_DELETED)
  @Operation(
      operationId = "network_admin_credentials_delete",
      summary = "Delete an SNMP credential",
      description = "409 invalid_state while a device pins it.")
  public void deleteCredential(@PathVariable("id") String id, HttpServletRequest request) {
    UUID credentialId = uuid(id, "id");
    credentials.delete(credentialId, Actor.user(NetworkController.principal(), request));
  }

  // --- mapping ---

  private NetworkDtos.DeviceSettings settings(NdmDevice d) {
    Map<String, NetworkDtos.ItemSetting> items = new LinkedHashMap<>();
    d.items()
        .forEach(
            (k, v) -> items.put(k, new NetworkDtos.ItemSetting(v.enabled(), v.intervalSeconds())));
    NdmDevice.InterfaceRules r = d.interfaceRules();
    return new NetworkDtos.DeviceSettings(
        d.id().toString(),
        EntityIds.format(d.entityId()),
        d.identityKey(),
        d.namespace(),
        AddressRules.text(d.address()),
        d.port(),
        d.displayName(),
        d.credentialId() == null ? null : d.credentialId().toString(),
        d.credentialLearnt() == null ? null : d.credentialLearnt().toString(),
        d.profilePin(),
        items,
        new NetworkDtos.Ping(d.ping().method(), d.ping().tcpPorts()),
        new NetworkDtos.InterfaceRules(
            r.includeTypes(),
            r.excludeTypes(),
            r.includeName(),
            r.excludeName(),
            r.includeAlias(),
            r.excludeAlias(),
            r.extended()),
        d.tags(),
        d.enabled(),
        d.pinned(),
        devices.teams(d).stream()
            .map(t -> new NetworkDtos.TeamRef(t.id().toString(), t.name()))
            .toList(),
        d.source(),
        d.state(),
        NetworkQueries.millis(d.createdAt()),
        NetworkQueries.millis(d.updatedAt()));
  }

  private static DeviceService.Command command(NetworkDtos.DeviceRequest b) {
    Map<String, ItemSetting> items = null;
    if (b.items() != null) {
      items = new LinkedHashMap<>();
      for (Map.Entry<String, NetworkDtos.ItemSettingRequest> e : b.items().entrySet()) {
        NetworkDtos.ItemSettingRequest s = e.getValue();
        if (s == null) {
          continue;
        }
        items.put(
            e.getKey(), new ItemSetting(s.enabled() == null || s.enabled(), s.intervalSeconds()));
      }
    }
    NdmDevice.InterfaceRules rules = null;
    if (b.interfaceRules() != null) {
      NetworkDtos.InterfaceRulesRequest r = b.interfaceRules();
      rules =
          new NdmDevice.InterfaceRules(
              r.includeTypes() == null ? List.of() : r.includeTypes(),
              r.excludeTypes() == null ? List.of() : r.excludeTypes(),
              NetworkController.blank(r.includeName()),
              NetworkController.blank(r.excludeName()),
              NetworkController.blank(r.includeAlias()),
              NetworkController.blank(r.excludeAlias()),
              r.extended() == null || r.extended());
    }
    UUID credential =
        b.credentialId() == null || b.credentialId().isBlank()
            ? null
            : uuid(b.credentialId(), "credential_id");
    List<UUID> teams = null;
    if (b.teams() != null) {
      teams = new ArrayList<>();
      for (String text : b.teams()) {
        if (text == null || !ObjectAccessPolicy.isUuidV4(text)) {
          throw new ApiException(ErrorCode.INVALID_REQUEST, "A team id is not valid")
              .detail("teams", "invalid");
        }
        teams.add(UUID.fromString(text));
      }
    }
    return new DeviceService.Command(
        b.namespace(),
        b.address(),
        b.port(),
        b.name(),
        credential,
        b.profilePin() == null ? null : b.profilePin().strip(),
        items,
        b.ping() == null ? null : b.ping().method(),
        b.ping() == null ? null : b.ping().tcpPorts(),
        rules,
        b.tags(),
        b.enabled(),
        b.pinned(),
        teams);
  }

  private static CredentialService.Command command(NetworkDtos.CredentialRequest b) {
    return new CredentialService.Command(
        b.name(),
        b.version(),
        b.usage(),
        b.community(),
        b.user(),
        b.authProtocol(),
        b.authPassphrase(),
        b.privProtocol(),
        b.privPassphrase(),
        b.contextName(),
        b.scope(),
        b.priority());
  }

  static NetworkDtos.Credential credential(CredentialService.View v) {
    StoredCredential c = v.credential();
    List<String> usage = new ArrayList<>();
    if (c.usagePoll()) {
      usage.add("poll");
    }
    if (c.usageTrap()) {
      usage.add("trap");
    }
    String level = null;
    if (c.authProtocol() != null) {
      level = c.privProtocol() == null ? "auth_no_priv" : "auth_priv";
    }
    return new NetworkDtos.Credential(
        c.id().toString(),
        c.name(),
        c.version().key(),
        usage,
        c.user(),
        c.authProtocol() == null ? null : c.authProtocol().key(),
        c.privProtocol() == null ? null : c.privProtocol().key(),
        level,
        c.contextName(),
        c.scope().stream().map(AddressRange::toString).toList(),
        c.priority(),
        c.communityEnvelope() != null,
        c.authEnvelope() != null,
        c.privEnvelope() != null,
        v.warnings(),
        v.devices(),
        NetworkQueries.millis(c.createdAt()),
        NetworkQueries.millis(c.updatedAt()));
  }

  private static <T> T require(@Nullable T body) {
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("body", "required");
    }
    return body;
  }

  private static UUID uuid(String text, String field) {
    return ObjectAccessPolicy.requireUuidV4(text, field);
  }
}

/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.network;

import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosAudit;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.ndm.NdmPrivacy;
import io.argos.server.ndm.device.AddressRules;
import io.argos.server.ndm.trap.TrapDefinition;
import io.argos.server.ndm.trap.TrapResult;
import io.argos.server.ndm.trap.TrapService;
import io.argos.server.ndm.trap.TrapSettings;
import io.argos.server.ndm.trap.UnmatchedSources;
import io.argos.server.storage.postgres.ndm.NdmSettingsRepository;
import io.argos.server.storage.postgres.ndm.NdmTrapOverrideRepository;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * SNMP trap administration (docs/24 sections 8, 11 and 14, ADR-0011 C-307): the listener switch,
 * retention, the privacy modes ({@code ndm.privacy}), Argos's engine ID for v3 informs, the
 * severity overrides and the top unmatched sources. Changes are audited as {@code
 * NDM_TRAP_SETTINGS_CHANGED} (no secret is part of them).
 */
@RestController
@RequestMapping("/api/v1/admin/network/traps")
@RequiresRole(Role.ADMIN)
public class NetworkTrapAdminController {

  /** Audited override entries per side at most (the counts are always recorded). */
  static final int AUDIT_OVERRIDES = 100;

  private static final Pattern OID = Pattern.compile("^[0-9]+(\\.[0-9]+){1,127}$");
  private static final Set<String> SEVERITIES = Set.of("info", "warning", "critical");
  private static final Set<String> MODES_ALL = Set.of("off", "masked", "plain");
  private static final Set<String> MODES_NO_OFF = Set.of("masked", "plain");
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Target SETTINGS = new Target("setting", "ndm.trap", "SNMP traps");
  private static final Target OVERRIDES =
      new Target("setting", "ndm.trap_overrides", "SNMP trap overrides");

  private final TrapService traps;
  private final NdmTrapOverrideRepository overrides;
  private final NdmSettingsRepository settings;
  private final NdmPrivacy privacy;
  private final AuditService audit;
  private final Clock clock;

  public NetworkTrapAdminController(
      TrapService traps,
      NdmTrapOverrideRepository overrides,
      NdmSettingsRepository settings,
      NdmPrivacy privacy,
      AuditService audit,
      Clock clock) {
    this.traps = traps;
    this.overrides = overrides;
    this.settings = settings;
    this.privacy = privacy;
    this.audit = audit;
    this.clock = clock;
  }

  // --- settings ---

  /** The trap settings and listener state. */
  @GetMapping("/settings")
  @Operation(
      operationId = "network_admin_traps_settings_get",
      summary = "SNMP trap settings",
      description =
          "The listener switch (default off), retention, privacy modes, Argos's engine ID (the"
              + " engine ID devices use for v3 informs), the listener state, last hour totals"
              + " (with the share from the container gateway: addresses rewritten by Docker),"
              + " result totals and definition errors.")
  public Envelope<NetworkTrapDtos.Settings> getSettings() {
    return Envelope.of(view(List.of()));
  }

  /** Changes the trap settings; absent fields keep their value. */
  @PutMapping("/settings")
  @ArgosAudit(AuditEvent.NDM_TRAP_SETTINGS_CHANGED)
  @Operation(
      operationId = "network_admin_traps_settings_update",
      summary = "Change the SNMP trap settings",
      description =
          "enabled opens or closes the UDP listener at once; retention_days (7 to 90) changes the"
              + " TTL of stored traps (warning retention_not_applied when ClickHouse refused it);"
              + " privacy sets the modes of docs/24 section 14 (if_alias and trap_varbinds cannot"
              + " be off). New modes apply to values collected afterwards.")
  public Envelope<NetworkTrapDtos.Settings> updateSettings(
      @RequestBody(required = false) NetworkTrapDtos.@Nullable SettingsRequest body,
      HttpServletRequest request) {
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("body", "required");
    }
    TrapSettings before = traps.settings();
    NdmPrivacy.Modes modesBefore = privacy.modes();
    int days = body.retentionDays() == null ? before.retentionDays() : body.retentionDays();
    if (days < TrapSettings.MIN_RETENTION_DAYS || days > TrapSettings.MAX_RETENTION_DAYS) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("retention_days", "7_to_90");
    }
    TrapSettings next =
        new TrapSettings(body.enabled() == null ? before.enabled() : body.enabled(), days);
    NetworkTrapDtos.Privacy pb = privacy(modesBefore);
    NetworkTrapDtos.Privacy pa = pb;
    NetworkTrapDtos.PrivacyRequest pr = body.privacy();
    if (pr != null) {
      pa =
          new NetworkTrapDtos.Privacy(
              mode("privacy.sys_contact", pr.sysContact(), pb.sysContact(), MODES_ALL),
              mode("privacy.sys_location", pr.sysLocation(), pb.sysLocation(), MODES_ALL),
              mode("privacy.if_alias", pr.ifAlias(), pb.ifAlias(), MODES_NO_OFF),
              mode("privacy.trap_varbinds", pr.trapVarbinds(), pb.trapVarbinds(), MODES_NO_OFF));
    }
    ArgosPrincipal p = NetworkController.principal();
    if (!pa.equals(pb)) {
      ObjectNode n = JSON.createObjectNode();
      n.put("sys_contact", pa.sysContact());
      n.put("sys_location", pa.sysLocation());
      n.put("if_alias", pa.ifAlias());
      n.put("trap_varbinds", pa.trapVarbinds());
      settings.put(NdmSettingsRepository.PRIVACY, n.toString(), p.userId());
      privacy.invalidate();
    }
    List<String> warnings = new ArrayList<>();
    if (!next.equals(before) && !traps.update(next, p.userId())) {
      warnings.add("retention_not_applied");
    }
    audit.record(
        AuditEvent.NDM_TRAP_SETTINGS_CHANGED,
        Actor.user(p, request),
        SETTINGS,
        AuditResult.success(),
        settingsFields(before, pb),
        settingsFields(next, pa));
    return Envelope.of(view(warnings));
  }

  // --- overrides ---

  /** The severity overrides. */
  @GetMapping("/overrides")
  @ArgosLimits(rowsMax = NdmTrapOverrideRepository.MAX_ROWS)
  @Operation(
      operationId = "network_admin_traps_overrides_get",
      summary = "SNMP trap severity overrides",
      description =
          "Per trap OID: a severity replacing the definition's, or ignored (counted, not stored);"
              + " with the definition of the OID when there is one.")
  public Envelope<List<NetworkTrapDtos.TrapOverride>> getOverrides() {
    List<NetworkTrapDtos.TrapOverride> out = new ArrayList<>();
    for (NdmTrapOverrideRepository.TrapOverride o : overrides.list()) {
      out.add(
          new NetworkTrapDtos.TrapOverride(
              o.trapOid(),
              o.severity(),
              o.ignored(),
              definition(o.trapOid()),
              o.updatedBy() == null ? null : o.updatedBy().toString(),
              o.updatedAt()));
    }
    return Envelope.of(out);
  }

  /** Replaces the severity overrides. */
  @PutMapping("/overrides")
  @ArgosAudit(AuditEvent.NDM_TRAP_SETTINGS_CHANGED)
  @ArgosLimits(rowsMax = NdmTrapOverrideRepository.MAX_ROWS)
  @Operation(
      operationId = "network_admin_traps_overrides_update",
      summary = "Replace the SNMP trap severity overrides",
      description =
          "The list replaces the stored one (at most 2,000). Each entry: a numeric trap_oid, and a"
              + " severity (info, warning, critical) or ignored true (or both). Takes effect for"
              + " the next received trap.")
  public Envelope<List<NetworkTrapDtos.TrapOverride>> updateOverrides(
      @RequestBody(required = false) NetworkTrapDtos.@Nullable OverridesRequest body,
      HttpServletRequest request) {
    if (body == null || body.overrides() == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("overrides", "required");
    }
    List<NetworkTrapDtos.OverrideRequest> list = body.overrides();
    if (list.size() > NdmTrapOverrideRepository.MAX_ROWS) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED)
          .detail("overrides", "max_" + NdmTrapOverrideRepository.MAX_ROWS);
    }
    List<NdmTrapOverrideRepository.Change> changes = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    for (int i = 0; i < list.size(); i++) {
      NetworkTrapDtos.OverrideRequest r = list.get(i);
      String field = "overrides[" + i + "]";
      if (r == null || r.trapOid() == null) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail(field + ".trap_oid", "required");
      }
      String oid = r.trapOid().strip();
      if (oid.startsWith(".")) {
        oid = oid.substring(1);
      }
      if (oid.length() > 600 || !OID.matcher(oid).matches()) {
        throw new ApiException(ErrorCode.INVALID_REQUEST)
            .detail(field + ".trap_oid", "not_a_numeric_oid");
      }
      if (!seen.add(oid)) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail(field + ".trap_oid", "duplicate");
      }
      String severity = NetworkController.blank(r.severity());
      if (severity != null && !SEVERITIES.contains(severity)) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail(field + ".severity", "invalid");
      }
      boolean ignored = Boolean.TRUE.equals(r.ignored());
      if (severity == null && !ignored) {
        throw new ApiException(ErrorCode.INVALID_REQUEST)
            .detail(field, "severity_or_ignored_required");
      }
      changes.add(new NdmTrapOverrideRepository.Change(oid, severity, ignored));
    }
    List<NdmTrapOverrideRepository.TrapOverride> before = overrides.list();
    ArgosPrincipal p = NetworkController.principal();
    overrides.replaceAll(changes, p.userId());
    traps.definitions().reloadOverrides();
    audit.record(
        AuditEvent.NDM_TRAP_SETTINGS_CHANGED,
        Actor.user(p, request),
        OVERRIDES,
        AuditResult.success(),
        overrideFields(
            before.stream()
                .map(
                    o ->
                        new NdmTrapOverrideRepository.Change(
                            o.trapOid(), o.severity(), o.ignored()))
                .toList()),
        overrideFields(changes));
    return getOverrides();
  }

  // --- unmatched sources ---

  /** The top sources of unmatched traps. */
  @GetMapping("/unmatched-sources")
  @ArgosLimits(rowsMax = TrapService.MAX_UNMATCHED_ROWS)
  @Operation(
      operationId = "network_admin_traps_unmatched_sources",
      summary = "Top sources of unmatched SNMP traps",
      description =
          "Sources whose traps matched no polled device since the server started (at most 1,000"
              + " tracked), most traps first; limit 1 to 100 (default 20). rewritten: the source"
              + " is the container gateway, the real sender is unknown (see the install guide).")
  public Envelope<List<NetworkTrapDtos.UnmatchedSource>> unmatchedSources(
      @RequestParam(value = "limit", required = false, defaultValue = "20") int limit) {
    if (limit < 1 || limit > TrapService.MAX_UNMATCHED_ROWS) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED)
          .detail("limit", "max_" + TrapService.MAX_UNMATCHED_ROWS);
    }
    List<NetworkTrapDtos.UnmatchedSource> out = new ArrayList<>();
    for (UnmatchedSources.Source s : traps.unmatchedSources(limit)) {
      out.add(
          new NetworkTrapDtos.UnmatchedSource(
              AddressRules.text(s.source()),
              s.count(),
              s.lastSeen(),
              s.lastTrapOid(),
              s.rewritten()));
    }
    return Envelope.of(out);
  }

  // --- helpers ---

  private NetworkTrapDtos.Settings view(List<String> warnings) {
    TrapService.Status s = traps.status(clock.instant());
    Map<String, Long> results = new LinkedHashMap<>();
    for (Map.Entry<TrapResult, Long> e : s.results().entrySet()) {
      results.put(e.getKey().label(), e.getValue());
    }
    return new NetworkTrapDtos.Settings(
        s.settings().enabled(),
        s.settings().retentionDays(),
        privacy(privacy.modes()),
        s.listening(),
        s.bind(),
        s.port(),
        s.boundPort(),
        s.error(),
        s.engineIdHex(),
        s.lastHourTotal(),
        s.lastHourRewritten(),
        s.queueDepth(),
        s.storeWaiting(),
        s.storeFailing(),
        results,
        s.definitions(),
        s.definitionErrors(),
        List.copyOf(warnings));
  }

  private NetworkTrapDtos.@Nullable Definition definition(String oid) {
    TrapDefinition d;
    try {
      d = traps.definitions().catalog().find(Oid.parse(oid));
    } catch (IllegalArgumentException e) {
      return null;
    }
    return d == null
        ? null
        : new NetworkTrapDtos.Definition(d.name(), d.mib(), d.severity().key(), d.group());
  }

  private static NetworkTrapDtos.Privacy privacy(NdmPrivacy.Modes m) {
    return new NetworkTrapDtos.Privacy(
        m.sysContact().key(), m.sysLocation().key(), m.ifAlias().key(), m.trapVarbinds().key());
  }

  private static String mode(
      String field, @Nullable String given, String current, Set<String> allowed) {
    String v = NetworkController.blank(given);
    if (v == null) {
      return current;
    }
    if (!allowed.contains(v)) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail(field, "invalid");
    }
    return v;
  }

  private static Map<String, Object> settingsFields(TrapSettings s, NetworkTrapDtos.Privacy p) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("enabled", s.enabled());
    m.put("retention_days", s.retentionDays());
    m.put("privacy_sys_contact", p.sysContact());
    m.put("privacy_sys_location", p.sysLocation());
    m.put("privacy_if_alias", p.ifAlias());
    m.put("privacy_trap_varbinds", p.trapVarbinds());
    return m;
  }

  private static Map<String, Object> overrideFields(List<NdmTrapOverrideRepository.Change> list) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("count", list.size());
    List<String> entries = new ArrayList<>();
    for (NdmTrapOverrideRepository.Change c : list) {
      if (entries.size() >= AUDIT_OVERRIDES) {
        break;
      }
      entries.add(
          c.trapOid()
              + "="
              + Objects.requireNonNullElse(c.severity(), "-")
              + (c.ignored() ? ",ignored" : ""));
    }
    m.put("overrides", entries);
    m.put("truncated", list.size() > AUDIT_OVERRIDES);
    return m;
  }
}

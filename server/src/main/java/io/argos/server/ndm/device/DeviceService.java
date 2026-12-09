/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.device;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import io.argos.server.entity.EntityAdministration;
import io.argos.server.entity.EntityStore.TeamInfo;
import io.argos.server.entity.EntityTagRules;
import io.argos.server.integrations.ItemSetting;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.PrivProtocol;
import io.argos.server.integrations.spi.snmp.SnmpCredential;
import io.argos.server.integrations.spi.snmp.SnmpException;
import io.argos.server.integrations.spi.snmp.SnmpItem;
import io.argos.server.integrations.spi.snmp.SnmpVersion;
import io.argos.server.integrations.spi.snmp.VarBind;
import io.argos.server.metricstore.api.MetricTags;
import io.argos.server.ndm.NdmEntities;
import io.argos.server.ndm.credentials.CredentialService;
import io.argos.server.ndm.credentials.StoredCredential;
import io.argos.server.ndm.items.Mib;
import io.argos.server.ndm.poll.DeviceSession;
import io.argos.server.ndm.poll.DeviceTarget;
import io.argos.server.ndm.poll.EngineInfo;
import io.argos.server.ndm.poll.RequestPolicy;
import io.argos.server.ndm.poll.SnmpTransport;
import io.argos.server.ndm.profile.ProfileCatalog;
import io.argos.server.ndm.profile.ProfileService;
import io.argos.server.ndm.runner.SnmpRunner;
import io.argos.server.secrets.SecretUnavailableException;
import io.argos.server.storage.postgres.ndm.NdmDeviceRepository;
import io.argos.server.storage.postgres.ndm.NdmInventoryRepository;
import java.net.InetAddress;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.jspecify.annotations.Nullable;

/**
 * Registration of network devices (docs/24 sections 3.5, 5.6, 11; SEC-122): validation of the
 * address rules and settings, CSV import, the connection test, interface overrides and upstream
 * dependencies. Every change and test is audited.
 */
public final class DeviceService {

  /** Rows of one CSV import at most. */
  public static final int MAX_IMPORT_ROWS = 500;

  /** Connection tests per user per minute. */
  public static final int TESTS_PER_MINUTE = 10;

  /** Operator tags of a device at most. */
  public static final int MAX_TAGS = 32;

  /** Ping TCP ports at most. */
  public static final int MAX_PING_PORTS = 4;

  /** Upstream devices of one device at most. */
  public static final int MAX_PARENTS = 8;

  /** Teams of one device at most (ADR-0011 C-307 PD-5). */
  public static final int MAX_TEAMS = EntityAdministration.MAX_DEVICE_TEAMS;

  /**
   * A create or update request.
   *
   * @param namespace the namespace ({@code default} when blank)
   * @param address the IP literal
   * @param port the UDP port (161 when null)
   * @param name the display name (the address when blank)
   * @param credentialId a pinned credential, or null for automatic selection
   * @param profilePin a pinned profile, or null
   * @param items per item: enabled and interval
   * @param pingMethod {@code auto}, {@code tcp} or {@code off}
   * @param pingPorts TCP ports for {@code tcp}
   * @param rules interface selection rules
   * @param tags operator tags
   * @param enabled whether it is polled
   * @param pinned kept by discovery's lifecycle
   * @param teams the teams it is assigned to (PD-5: their members see it); null keeps them, empty
   *     removes every one
   */
  public record Command(
      @Nullable String namespace,
      @Nullable String address,
      @Nullable Integer port,
      @Nullable String name,
      @Nullable UUID credentialId,
      @Nullable String profilePin,
      @Nullable Map<String, ItemSetting> items,
      @Nullable String pingMethod,
      @Nullable List<Integer> pingPorts,
      NdmDevice.@Nullable InterfaceRules rules,
      @Nullable Map<String, String> tags,
      @Nullable Boolean enabled,
      @Nullable Boolean pinned,
      @Nullable List<UUID> teams) {

    /** A request that leaves the teams as they are (discovery, CSV before its teams column). */
    public Command(
        @Nullable String namespace,
        @Nullable String address,
        @Nullable Integer port,
        @Nullable String name,
        @Nullable UUID credentialId,
        @Nullable String profilePin,
        @Nullable Map<String, ItemSetting> items,
        @Nullable String pingMethod,
        @Nullable List<Integer> pingPorts,
        NdmDevice.@Nullable InterfaceRules rules,
        @Nullable Map<String, String> tags,
        @Nullable Boolean enabled,
        @Nullable Boolean pinned) {
      this(
          namespace,
          address,
          port,
          name,
          credentialId,
          profilePin,
          items,
          pingMethod,
          pingPorts,
          rules,
          tags,
          enabled,
          pinned,
          null);
    }
  }

  /**
   * A connection test step (docs/24 section 3.5).
   *
   * @param step {@code address}, {@code scope}, {@code engine}, {@code system}, {@code profile} or
   *     {@code sample}
   * @param ok whether it passed
   * @param reason the reason code when not, or null
   * @param millis its duration
   */
  public record Step(String step, boolean ok, @Nullable String reason, long millis) {}

  /**
   * A connection test result.
   *
   * @param ok every step passed
   * @param steps the steps in order (stops at the first failure)
   * @param sysName sysName, or null
   * @param sysDescr sysDescr, or null
   * @param sysObjectId sysObjectID, or null
   * @param profile the profile it would use, or null
   * @param missingOids profile sample OIDs the device does not have
   * @param suggestion another privacy protocol name that decrypted, or null
   * @param credentialId the credential that worked, or null
   */
  public record TestResult(
      boolean ok,
      List<Step> steps,
      @Nullable String sysName,
      @Nullable String sysDescr,
      @Nullable String sysObjectId,
      @Nullable String profile,
      int missingOids,
      @Nullable String suggestion,
      @Nullable UUID credentialId) {}

  /**
   * The outcome of a CSV import.
   *
   * @param dryRun nothing was stored
   * @param rows rows read
   * @param created devices created (or that would be)
   * @param refused row number to the reason
   */
  public record ImportResult(boolean dryRun, int rows, int created, Map<Integer, String> refused) {}

  private final NdmDeviceRepository devices;
  private final NdmInventoryRepository inventory;
  private final CredentialService credentials;
  private final ProfileService profiles;
  private final SnmpTransport transport;
  private final SnmpRunner runner;
  private final List<SnmpItem> items;
  private final NdmEntities entities;
  private final NdmDirectory directory;
  private final EntityAdministration teams;
  private final AuditService audit;
  private final Clock clock;
  private final boolean allowLoopback;
  private final int maxDevices;
  private final Map<UUID, Deque<Instant>> tests = new ConcurrentHashMap<>();

  public DeviceService(
      NdmDeviceRepository devices,
      NdmInventoryRepository inventory,
      CredentialService credentials,
      ProfileService profiles,
      SnmpTransport transport,
      SnmpRunner runner,
      NdmEntities entities,
      NdmDirectory directory,
      EntityAdministration teams,
      AuditService audit,
      Clock clock,
      boolean allowLoopback,
      int maxDevices) {
    this.devices = devices;
    this.inventory = inventory;
    this.credentials = credentials;
    this.profiles = profiles;
    this.transport = transport;
    this.runner = runner;
    this.items = runner.items();
    this.entities = entities;
    this.directory = directory;
    this.teams = teams;
    this.audit = audit;
    this.clock = clock;
    this.allowLoopback = allowLoopback;
    this.maxDevices = maxDevices;
  }

  /** Every device. */
  public List<NdmDevice> list() {
    return devices.list();
  }

  /** One device or 404. */
  public NdmDevice get(UUID id) {
    return devices
        .find(id)
        .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such device"));
  }

  /** The device of a NETWORK_DEVICE entity or 404. */
  public NdmDevice byEntity(long entityId) {
    return devices
        .findByEntity(entityId)
        .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such device"));
  }

  /** Registers a device. */
  public NdmDevice create(Command c, String source, Actor actor, @Nullable UUID userId) {
    if (devices.count() >= maxDevices) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "Too many network devices")
          .detail("devices", "max_" + maxDevices);
    }
    NdmDevice d = build(UUID.randomUUID(), c, null, source);
    Set<UUID> teamIds = validTeams(c.teams());
    try {
      devices.insert(d, userId);
    } catch (NdmDeviceRepository.DuplicateDevice e) {
      throw new ApiException(ErrorCode.ALREADY_EXISTS, "The address is registered")
          .detail("address", "duplicate");
    }
    entities.device(d, null);
    if (teamIds != null && !teamIds.isEmpty()) {
      teams.replaceDeviceTeams(d.entityId(), teamIds, userId);
    }
    runner.refresh(d.id());
    audit.record(
        AuditEvent.NDM_DEVICE_CREATED,
        actor,
        target(d),
        AuditResult.success(),
        null,
        fields(d, teams.deviceTeamIds(d.entityId())));
    return get(d.id());
  }

  /** Replaces a device's settings. */
  public NdmDevice update(UUID id, Command c, Actor actor, @Nullable UUID userId) {
    NdmDevice before = get(id);
    NdmDevice after = build(id, c, before, before.source());
    Set<UUID> requested = validTeams(c.teams());
    Set<UUID> teamsBefore = teams.deviceTeamIds(before.entityId());
    try {
      devices.updateSettings(after, userId);
    } catch (NdmDeviceRepository.DuplicateDevice e) {
      throw new ApiException(ErrorCode.ALREADY_EXISTS, "The address is registered")
          .detail("address", "duplicate");
    }
    boolean moved = before.entityId() != after.entityId();
    if (!before.identityKey().equals(after.identityKey())) {
      // A new address is another entity: inventory and baselines start again.
      transport.forget(id);
    }
    entities.device(after, null);
    // Omitted teams stay; a new address is another entity, which takes the teams along.
    Set<UUID> teamsAfter = requested != null ? requested : teamsBefore;
    if (moved && !teamsBefore.isEmpty()) {
      teams.replaceDeviceTeams(before.entityId(), Set.of(), userId);
    }
    teams.replaceDeviceTeams(after.entityId(), teamsAfter, userId);
    runner.refresh(id);
    audit.record(
        AuditEvent.NDM_DEVICE_UPDATED,
        actor,
        target(after),
        AuditResult.success(),
        fields(before, teamsBefore),
        fields(after, teams.deviceTeamIds(after.entityId())));
    return get(id);
  }

  /** Deletes a device with its inventory and its team assignments. */
  public void delete(UUID id, Actor actor) {
    NdmDevice d = get(id);
    Set<UUID> teamsBefore = teams.deviceTeamIds(d.entityId());
    devices.delete(id);
    transport.forget(id);
    if (!teamsBefore.isEmpty()) {
      // The entity ages out of the catalog; a device registered again at the address starts with
      // no team.
      teams.replaceDeviceTeams(d.entityId(), Set.of(), null);
    }
    runner.refresh(null);
    audit.record(
        AuditEvent.NDM_DEVICE_DELETED,
        actor,
        target(d),
        AuditResult.success(),
        fields(d, teamsBefore),
        null);
  }

  /** The teams a device is assigned to, by name. */
  public List<TeamInfo> teams(NdmDevice d) {
    return teams.deviceTeams(d.entityId());
  }

  /**
   * The checked team ids of a request, or null when it leaves them as they are.
   *
   * @throws ApiException 400 {@code invalid_request} ({@code teams}: {@code max_16}, {@code
   *     not_found})
   */
  private @Nullable Set<UUID> validTeams(@Nullable List<UUID> requested) {
    if (requested == null) {
      return null;
    }
    Set<UUID> ids = new LinkedHashSet<>();
    for (UUID t : requested) {
      if (t == null) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("teams", "invalid");
      }
      ids.add(t);
    }
    if (ids.size() > MAX_TEAMS) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "At most " + MAX_TEAMS + " teams")
          .detail("teams", "max_" + MAX_TEAMS);
    }
    teams.requireTeams(ids);
    return ids;
  }

  /**
   * Imports devices from CSV (docs/24 section 1): header {@code address,port,namespace,name,
   * credential,profile,tags,teams}; {@code tags} is {@code k=v;k=v}; {@code credential} a name or
   * id; {@code teams} (optional) team names {@code a;b}, ignoring case, at most {@value
   * #MAX_TEAMS}. An unknown team refuses the row ({@code team_not_found}), in a dry run too.
   */
  public ImportResult importCsv(String csv, boolean dryRun, Actor actor, @Nullable UUID userId) {
    List<String> lines = csv.lines().map(String::strip).filter(l -> !l.isEmpty()).toList();
    if (lines.isEmpty()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "Empty CSV").detail("csv", "empty");
    }
    List<String> header = split(lines.get(0));
    if (!header.contains("address")) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The header needs an address column")
          .detail("csv", "header");
    }
    if (lines.size() - 1 > MAX_IMPORT_ROWS) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "At most 500 rows")
          .detail("csv", "max_" + MAX_IMPORT_ROWS);
    }
    Map<String, UUID> byName = new LinkedHashMap<>();
    for (StoredCredential sc : credentials.all()) {
      byName.put(sc.name().toLowerCase(Locale.ROOT), sc.id());
    }
    Map<String, UUID> teamsByName = header.contains("teams") ? teams.teamsByName() : Map.of();
    Map<Long, Set<UUID>> teamRows = new LinkedHashMap<>();
    Map<Integer, String> refused = new LinkedHashMap<>();
    int created = 0;
    Set<String> seen = new java.util.HashSet<>();
    for (int i = 1; i < lines.size(); i++) {
      List<String> cells = split(lines.get(i));
      Map<String, String> row = new LinkedHashMap<>();
      for (int k = 0; k < header.size() && k < cells.size(); k++) {
        row.put(header.get(k), cells.get(k));
      }
      try {
        UUID cred = null;
        String credText = blank(row.get("credential"));
        if (credText != null) {
          cred = byName.get(credText.toLowerCase(Locale.ROOT));
          if (cred == null) {
            try {
              cred = UUID.fromString(credText);
            } catch (IllegalArgumentException e) {
              throw new ApiException(ErrorCode.INVALID_REQUEST).detail("credential", "unknown");
            }
          }
        }
        Map<String, String> tags = new LinkedHashMap<>();
        String tagText = blank(row.get("tags"));
        if (tagText != null) {
          for (String kv : tagText.split(";", -1)) {
            int eq = kv.indexOf('=');
            if (eq > 0) {
              tags.put(kv.substring(0, eq).strip(), kv.substring(eq + 1).strip());
            }
          }
        }
        Set<UUID> rowTeams = csvTeams(blank(row.get("teams")), teamsByName);
        String portText = blank(row.get("port"));
        Command c =
            new Command(
                blank(row.get("namespace")),
                row.get("address"),
                portText == null ? null : Integer.valueOf(portText),
                blank(row.get("name")),
                cred,
                blank(row.get("profile")),
                null,
                null,
                null,
                null,
                tags,
                null,
                null);
        NdmDevice d = build(UUID.randomUUID(), c, null, "csv");
        if (!seen.add(d.identityKey())) {
          throw new ApiException(ErrorCode.INVALID_REQUEST).detail("address", "duplicate_in_file");
        }
        if (!dryRun) {
          if (devices.count() >= maxDevices) {
            throw new ApiException(ErrorCode.LIMIT_EXCEEDED).detail("devices", "max_" + maxDevices);
          }
          try {
            devices.insert(d, userId);
          } catch (NdmDeviceRepository.DuplicateDevice e) {
            throw new ApiException(ErrorCode.ALREADY_EXISTS).detail("address", "duplicate");
          }
          entities.device(d, null);
          if (!rowTeams.isEmpty()) {
            teamRows.put(d.entityId(), rowTeams);
          }
        }
        created++;
      } catch (ApiException e) {
        refused.put(i, e.details().isEmpty() ? e.errorCode().code() : e.details().get(0).reason());
      } catch (NumberFormatException e) {
        refused.put(i, "port_invalid");
      }
    }
    int teamsSkipped = 0;
    for (Map.Entry<Long, Set<UUID>> e : teamRows.entrySet()) {
      try {
        teams.replaceDeviceTeams(e.getKey(), e.getValue(), userId);
      } catch (ApiException gone) {
        // A team deleted since the rows were read: the device stays without teams (audited).
        teamsSkipped++;
      }
    }
    if (!dryRun && created > 0) {
      runner.refresh(null);
    }
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("dry_run", dryRun);
    after.put("rows", lines.size() - 1);
    after.put("created", created);
    after.put("refused", refused.size());
    if (teamsSkipped > 0) {
      after.put("teams_skipped", teamsSkipped);
    }
    audit.record(
        AuditEvent.NDM_DEVICE_IMPORTED, actor, Target.none(), AuditResult.success(), null, after);
    return new ImportResult(dryRun, lines.size() - 1, created, refused);
  }

  /**
   * The connection test (docs/24 section 3.5): address rules, scope, v3 engine discovery, system
   * GET, profile selection and a sample of the profile's OIDs. Nothing is stored. At most {@value
   * #TESTS_PER_MINUTE} per user per minute.
   *
   * @throws SecretUnavailableException when no candidate credential can be decrypted (409 {@code
   *     secret_unavailable}, docs/24 section 3.3; audited, nothing sent)
   */
  public TestResult test(Command c, @Nullable UUID deviceId, Actor actor, UUID userId) {
    rateLimit(userId);
    List<Step> steps = new ArrayList<>();
    long t = System.nanoTime();
    InetAddress address;
    try {
      address = AddressRules.parse(c.address() == null ? "" : c.address());
      String blocked = AddressRules.blockedReason(address, allowLoopback);
      if (blocked != null) {
        throw new IllegalArgumentException(blocked);
      }
    } catch (IllegalArgumentException e) {
      steps.add(new Step("address", false, "address_blocked", ms(t)));
      return finish(c, steps, null, null, null, null, 0, null, null, actor);
    }
    steps.add(new Step("address", true, null, ms(t)));
    int port = c.port() == null ? 161 : c.port();
    t = System.nanoTime();
    CredentialService.Candidates cand =
        credentials.candidates(address, c.credentialId(), null, credentials.all());
    if (cand.list().isEmpty()) {
      steps.add(
          new Step(
              "scope",
              false,
              cand.outOfScope() ? "credential_out_of_scope" : "no_credential",
              ms(t)));
      return finish(c, steps, null, null, null, null, 0, null, null, actor);
    }
    steps.add(new Step("scope", true, null, ms(t)));
    UUID probeId = deviceId == null ? UUID.randomUUID() : deviceId;
    String reason = null;
    String suggestion = null;
    SecretUnavailableException sealed = null;
    int opened = 0;
    for (StoredCredential sc : cand.list()) {
      SnmpCredential open;
      try {
        open = credentials.open(sc);
      } catch (SecretUnavailableException e) {
        reason = "secret_unavailable";
        sealed = e;
        continue;
      }
      opened++;
      try {
        String engine = null;
        if (sc.version() == SnmpVersion.V3) {
          long te = System.nanoTime();
          try {
            EngineInfo info =
                transport.discoverEngine(probeId, address, port, RequestPolicy.TIMEOUT);
            engine = info.engineIdHex();
            steps.add(new Step("engine", true, null, ms(te)));
          } catch (SnmpException e) {
            steps.add(new Step("engine", false, e.reason(), ms(te)));
            reason = e.reason();
            continue;
          }
        }
        long ts = System.nanoTime();
        Instant deadline = clock.instant().plusSeconds(20);
        DeviceTarget target = new DeviceTarget(probeId, address, port, open, engine);
        List<VarBind> sys;
        try {
          DeviceSession session = transport.open(target, deadline, RequestPolicy.REACHABILITY);
          sys =
              session.get(List.of(Mib.SYS_OBJECT_ID, Mib.SYS_NAME, Mib.SYS_DESCR, Mib.SYS_UPTIME));
        } catch (SnmpException e) {
          reason = e.reason();
          if (SnmpException.USM_DECRYPTION_ERROR.equals(e.reason())
              && sc.privProtocol() != null
              && sc.privProtocol().otherExtension() != sc.privProtocol()) {
            suggestion = tryOtherExtension(target, open, deadline);
          }
          steps.add(new Step("system", false, e.reason(), ms(ts)));
          continue;
        }
        steps.add(new Step("system", true, null, ms(ts)));
        Oid oid = sys.get(0).value().oidValue();
        String sysName = sys.get(1).value().text();
        String sysDescr = sys.get(2).value().text();
        long tp = System.nanoTime();
        ProfileCatalog.Selection sel = profiles.catalog().select(c.profilePin(), oid, sysDescr);
        steps.add(new Step("profile", true, null, ms(tp)));
        long tsm = System.nanoTime();
        List<Oid> sample = new ArrayList<>(sel.profile().scalarOids());
        sel.profile().metrics().stream()
            .filter(m -> m.column() != null)
            .limit(20)
            .forEach(m -> sample.add(m.column()));
        int missing = 0;
        try {
          DeviceSession session = transport.open(target, deadline, RequestPolicy.DATA);
          List<Oid> scalars = sample.stream().filter(o -> o.last() == 0).limit(30).toList();
          if (!scalars.isEmpty()) {
            for (VarBind vb : session.get(scalars)) {
              if (vb.value().isException()) {
                missing++;
              }
            }
          }
          List<Oid> columns = sample.stream().filter(o -> o.last() != 0).limit(20).toList();
          if (!columns.isEmpty()) {
            List<VarBind> next = session.getNext(columns);
            for (int i = 0; i < columns.size(); i++) {
              if (next.get(i).value().isException()
                  || !next.get(i).oid().startsWith(columns.get(i))) {
                missing++;
              }
            }
          }
          steps.add(new Step("sample", true, null, ms(tsm)));
        } catch (SnmpException e) {
          steps.add(new Step("sample", false, e.reason(), ms(tsm)));
        }
        return finish(
            c,
            steps,
            sysName,
            sysDescr,
            oid == null ? null : oid.toString(),
            sel.profile().name(),
            missing,
            null,
            sc.id(),
            actor);
      } finally {
        open.destroy();
      }
    }
    if (opened == 0 && sealed != null) {
      // No candidate could be decrypted (key not loaded, envelope of another row, malformed):
      // 409 secret_unavailable (docs/24 section 3.3, SEC-120 (3)), audited; nothing was sent.
      steps.add(new Step("system", false, "secret_unavailable", 0));
      finish(c, steps, null, null, null, null, 0, null, null, actor);
      throw new SecretUnavailableException(sealed.reason());
    }
    if (steps.stream().noneMatch(s -> !s.ok())) {
      steps.add(new Step("system", false, reason == null ? "timeout" : reason, 0));
    }
    return finish(c, steps, null, null, null, null, 0, suggestion, null, actor);
  }

  private @Nullable String tryOtherExtension(
      DeviceTarget target, SnmpCredential open, Instant deadline) {
    PrivProtocol other = open.privProtocol() == null ? null : open.privProtocol().otherExtension();
    if (other == null) {
      return null;
    }
    SnmpCredential alt =
        new SnmpCredential(
            open.id(),
            open.name(),
            open.version(),
            open.poll(),
            open.trap(),
            open.scope(),
            open.community(),
            open.user(),
            open.authProtocol(),
            open.authPassphrase(),
            other,
            open.privPassphrase(),
            open.contextName(),
            open.priority());
    try {
      DeviceSession s =
          transport.open(target.withCredential(alt), deadline, RequestPolicy.REACHABILITY);
      s.get(List.of(Mib.SYS_UPTIME));
      return other.key();
    } catch (SnmpException e) {
      return null;
    } finally {
      transport.forget(target.deviceId());
    }
  }

  private TestResult finish(
      Command c,
      List<Step> steps,
      @Nullable String sysName,
      @Nullable String sysDescr,
      @Nullable String sysObjectId,
      @Nullable String profile,
      int missing,
      @Nullable String suggestion,
      @Nullable UUID credentialId,
      Actor actor) {
    boolean ok = !steps.isEmpty() && steps.stream().allMatch(Step::ok);
    String failed = steps.stream().filter(s -> !s.ok()).map(Step::reason).findFirst().orElse(null);
    audit.record(
        AuditEvent.NDM_DEVICE_TESTED,
        actor,
        new Target("network_device", null, c.address()),
        ok ? AuditResult.success() : AuditResult.failure(failed == null ? "failed" : failed));
    return new TestResult(
        ok, steps, sysName, sysDescr, sysObjectId, profile, missing, suggestion, credentialId);
  }

  /**
   * The teams of a CSV cell: names separated by {@code ;}, ignoring case.
   *
   * @throws ApiException refusing the row: {@code team_not_found}, {@code too_many_teams}
   */
  private static Set<UUID> csvTeams(@Nullable String cell, Map<String, UUID> byName) {
    Set<UUID> out = new LinkedHashSet<>();
    if (cell == null) {
      return out;
    }
    for (String part : cell.split(";", -1)) {
      String name = part.strip();
      if (name.isEmpty()) {
        continue;
      }
      UUID id = byName.get(name.toLowerCase(Locale.ROOT));
      if (id == null) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("teams", "team_not_found");
      }
      out.add(id);
    }
    if (out.size() > MAX_TEAMS) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("teams", "too_many_teams");
    }
    return out;
  }

  private void rateLimit(UUID userId) {
    Deque<Instant> q = tests.computeIfAbsent(userId, k -> new ArrayDeque<>());
    Instant now = clock.instant();
    synchronized (q) {
      while (!q.isEmpty() && q.peekFirst().isBefore(now.minus(Duration.ofMinutes(1)))) {
        q.removeFirst();
      }
      if (q.size() >= TESTS_PER_MINUTE) {
        throw new ApiException(ErrorCode.RATE_LIMITED, "At most 10 connection tests per minute")
            .header("Retry-After", "60");
      }
      q.addLast(now);
    }
  }

  // --- interfaces and dependencies ---

  /**
   * Stores operator overrides of a monitored or known interface.
   *
   * @param interfaceEntityId the NETWORK_INTERFACE entity
   */
  public void overrideInterface(
      long interfaceEntityId,
      @Nullable Boolean monitor,
      @Nullable Long speedIn,
      @Nullable Long speedOut,
      @Nullable Long expectedSpeed,
      @Nullable Boolean critical,
      @Nullable String metricGroups,
      Actor actor) {
    var r =
        inventory
            .interfaceByEntity(interfaceEntityId)
            .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such interface"));
    for (Long v : new Long[] {speedIn, speedOut, expectedSpeed}) {
      if (v != null && (v <= 0 || v > 4_000_000_000_000L)) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("speed", "range");
      }
    }
    if (metricGroups != null
        && !metricGroups.equals("core")
        && !metricGroups.equals("core,extended")) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("metric_groups", "core_or_extended");
    }
    Map<String, Object> before = new LinkedHashMap<>();
    before.put("monitor", r.monitorOverride());
    before.put("speed_in", r.customSpeedIn());
    before.put("speed_out", r.customSpeedOut());
    before.put("expected_speed", r.expectedSpeed());
    before.put("critical", r.criticalOverride());
    before.put("metric_groups", r.metricGroups());
    inventory.updateOverrides(
        r.deviceId(), r.basis(), monitor, speedIn, speedOut, expectedSpeed, critical, metricGroups);
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("monitor", monitor);
    after.put("speed_in", speedIn);
    after.put("speed_out", speedOut);
    after.put("expected_speed", expectedSpeed);
    after.put("critical", critical);
    after.put("metric_groups", metricGroups);
    runner.requestInventory(
        r.deviceId(), io.argos.server.integrations.spi.snmp.SnmpPollTrigger.Cause.POLL_CHANGE);
    audit.record(
        AuditEvent.NDM_INTERFACE_OVERRIDE,
        actor,
        new Target("network_interface", Long.toUnsignedString(interfaceEntityId), r.displayName()),
        AuditResult.success(),
        before,
        after);
  }

  /** The upstream devices of a device (administrator dependencies). */
  public List<UUID> parents(UUID deviceId) {
    get(deviceId);
    List<UUID> out = new ArrayList<>();
    for (NdmInventoryRepository.Dependency d : inventory.dependencies(deviceId)) {
      if (d.childDeviceId().equals(deviceId) && "admin".equals(d.source())) {
        out.add(d.parentDeviceId());
      }
    }
    return out;
  }

  /** Replaces the upstream devices (cycles and chains deeper than 8 are refused). */
  public List<UUID> setParents(
      UUID deviceId, List<UUID> parents, Actor actor, @Nullable UUID userId) {
    NdmDevice child = get(deviceId);
    if (parents.size() > MAX_PARENTS) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("parents", "max_" + MAX_PARENTS);
    }
    List<NdmDevice> resolved = new ArrayList<>();
    for (UUID p : parents) {
      if (p.equals(deviceId)) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("parents", "self");
      }
      resolved.add(get(p));
    }
    List<UUID> before = parents(deviceId);
    try {
      inventory.replaceParents(
          deviceId, List.copyOf(new java.util.LinkedHashSet<>(parents)), userId);
    } catch (NdmInventoryRepository.DependencyRefused e) {
      throw new ApiException(
              ErrorCode.INVALID_REQUEST,
              "The dependency would form a cycle or a chain deeper than 8")
          .detail("parents", "cycle_or_depth");
    }
    for (NdmDevice p : resolved) {
      entities.dependsOn(child.entityId(), p.entityId());
    }
    audit.record(
        AuditEvent.NDM_DEPENDENCY_CHANGED,
        actor,
        target(child),
        AuditResult.success(),
        Map.of("parents", before.stream().map(UUID::toString).toList()),
        Map.of("parents", parents.stream().map(UUID::toString).toList()));
    return parents(deviceId);
  }

  // --- validation ---

  private NdmDevice build(UUID id, Command c, @Nullable NdmDevice before, String source) {
    String addressText =
        c.address() != null
            ? c.address()
            : before == null ? null : before.address().getHostAddress();
    InetAddress address;
    try {
      address = AddressRules.parse(addressText == null ? "" : addressText);
    } catch (IllegalArgumentException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The address must be an IP address")
          .detail("address", "not_an_ip_literal");
    }
    String blocked = AddressRules.blockedReason(address, allowLoopback);
    if (blocked != null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The address may not be polled")
          .detail("address", "address_blocked_" + blocked);
    }
    String namespace;
    try {
      namespace =
          AddressRules.namespace(
              c.namespace() != null ? c.namespace() : before == null ? null : before.namespace());
    } catch (IllegalArgumentException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("namespace", "pattern");
    }
    int port = c.port() != null ? c.port() : before == null ? 161 : before.port();
    if (port < 1 || port > 65_535) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("port", "range");
    }
    String name =
        c.name() != null && !c.name().isBlank()
            ? c.name().strip()
            : before != null && c.name() == null
                ? before.displayName()
                : AddressRules.text(address);
    if (name.length() > 255 || hasControl(name)) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("name", "length");
    }
    UUID credentialId =
        c.credentialId() != null ? c.credentialId() : before == null ? null : before.credentialId();
    if (c.credentialId() != null) {
      StoredCredential sc = credentials.find(c.credentialId());
      if (!CredentialService.inScope(sc, address)) {
        throw new ApiException(
                ErrorCode.INVALID_REQUEST, "The address is outside the credential's scope")
            .detail("credential_id", "credential_out_of_scope");
      }
      if (!sc.usagePoll()) {
        throw new ApiException(ErrorCode.INVALID_REQUEST)
            .detail("credential_id", "not_for_polling");
      }
    }
    String pin =
        c.profilePin() != null
            ? blank(c.profilePin())
            : before == null ? null : before.profilePin();
    if (pin != null && profiles.catalog().get(pin).isEmpty()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("profile", "unknown");
    }
    Map<String, ItemSetting> itemSettings =
        c.items() != null ? validItems(c.items()) : before == null ? Map.of() : before.items();
    NdmDevice.PingSettings ping = ping(c, before);
    NdmDevice.InterfaceRules rules =
        c.rules() != null
            ? validRules(c.rules())
            : before == null ? NdmDevice.InterfaceRules.DEFAULT : before.interfaceRules();
    Map<String, String> tags =
        c.tags() != null ? validTags(c.tags()) : before == null ? Map.of() : before.tags();
    boolean enabled = c.enabled() != null ? c.enabled() : before == null || before.enabled();
    boolean pinned = c.pinned() != null ? c.pinned() : before != null && before.pinned();
    String identity = AddressRules.identity(namespace, address, port);
    Instant now = clock.instant();
    return new NdmDevice(
        id,
        NdmEntities.deviceId(identity),
        identity,
        namespace,
        address,
        port,
        name,
        credentialId,
        before == null ? null : before.credentialLearnt(),
        pin,
        itemSettings,
        ping,
        rules,
        tags,
        enabled,
        source,
        pinned,
        before == null ? null : before.discoveryRangeId(),
        before == null ? NdmDevice.Inventory.EMPTY : before.inventory(),
        before == null ? null : before.engineId(),
        before == null ? -1 : before.engineBoots(),
        before == null ? null : before.profileName(),
        before == null ? 0 : before.profileVersion(),
        before == null ? 0 : before.counterBits(),
        before == null ? "unknown" : before.state(),
        before == null ? null : before.stateSince(),
        before == null ? null : before.lastPollAt(),
        before == null ? null : before.lastInventoryAt(),
        before == null ? 0 : before.missingCount(),
        before == null ? null : before.inactiveSince(),
        before == null ? now : before.createdAt(),
        now);
  }

  private Map<String, ItemSetting> validItems(Map<String, ItemSetting> in) {
    Map<String, ItemSetting> out = new LinkedHashMap<>();
    for (Map.Entry<String, ItemSetting> e : in.entrySet()) {
      SnmpItem item =
          items.stream().filter(i -> i.id().equals(e.getKey())).findFirst().orElse(null);
      if (item == null) {
        throw new ApiException(ErrorCode.INVALID_REQUEST)
            .detail("items." + e.getKey(), "unknown_item");
      }
      ItemSetting s = e.getValue();
      if (s == null) {
        continue;
      }
      if (!s.enabled() && !item.optional()) {
        throw new ApiException(ErrorCode.INVALID_REQUEST)
            .detail("items." + e.getKey(), "required_item");
      }
      Integer sec = s.intervalSeconds();
      if (sec != null) {
        boolean tenOnly =
            sec == 10 && !"snmp_reachability".equals(item.id()) && !"ping".equals(item.id());
        if (!SnmpItem.ALLOWED_INTERVAL_SECONDS.contains(sec)
            || sec < item.minimumInterval().toSeconds()
            || tenOnly) {
          throw new ApiException(ErrorCode.INVALID_REQUEST)
              .detail("items." + e.getKey(), "interval");
        }
      }
      out.put(e.getKey(), s);
    }
    return out;
  }

  private static NdmDevice.PingSettings ping(Command c, @Nullable NdmDevice before) {
    String method =
        c.pingMethod() != null ? c.pingMethod() : before == null ? "auto" : before.ping().method();
    List<Integer> ports =
        c.pingPorts() != null
            ? c.pingPorts()
            : before == null ? List.of() : before.ping().tcpPorts();
    if (!Set.of("auto", "tcp", "off").contains(method)) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("ping.method", "auto_tcp_off");
    }
    if (ports.size() > MAX_PING_PORTS
        || ports.stream().anyMatch(p -> p == null || p < 1 || p > 65_535)) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("ping.tcp_ports", "range");
    }
    if ("tcp".equals(method) && ports.isEmpty()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("ping.tcp_ports", "required");
    }
    return new NdmDevice.PingSettings(method, ports);
  }

  private static NdmDevice.InterfaceRules validRules(NdmDevice.InterfaceRules r) {
    for (String re :
        java.util.Arrays.asList(
            r.includeName(), r.excludeName(), r.includeAlias(), r.excludeAlias())) {
      if (re == null) {
        continue;
      }
      if (re.isEmpty() || re.length() > 256) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("interface_rules", "regex_length");
      }
      try {
        Pattern.compile(re);
      } catch (PatternSyntaxException e) {
        throw new ApiException(ErrorCode.INVALID_REQUEST)
            .detail("interface_rules", "regex_invalid");
      }
    }
    if (r.includeTypes().size() > 64 || r.excludeTypes().size() > 64) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("interface_rules", "too_many_types");
    }
    return r;
  }

  private static Map<String, String> validTags(Map<String, String> tags) {
    if (tags.size() > MAX_TAGS) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("tags", "max_" + MAX_TAGS);
    }
    for (Map.Entry<String, String> e : tags.entrySet()) {
      if (!EntityTagRules.validKey(e.getKey()) || MetricTags.RESERVED.contains(e.getKey())) {
        throw new ApiException(ErrorCode.INVALID_REQUEST)
            .detail("tags." + e.getKey(), "invalid_key");
      }
      if (!EntityTagRules.validValue(e.getValue())) {
        throw new ApiException(ErrorCode.INVALID_REQUEST)
            .detail("tags." + e.getKey(), "invalid_value");
      }
    }
    return new LinkedHashMap<>(tags);
  }

  /** The audited fields of a device with the ids of its teams (sorted). */
  static Map<String, Object> fields(NdmDevice d, Set<UUID> teamIds) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("namespace", d.namespace());
    m.put("address", AddressRules.text(d.address()));
    m.put("port", d.port());
    m.put("name", d.displayName());
    m.put("credential_id", d.credentialId() == null ? "auto" : d.credentialId().toString());
    m.put("profile_pin", d.profilePin());
    m.put("enabled", d.enabled());
    m.put("pinned", d.pinned());
    m.put("ping", d.ping().method());
    m.put("source", d.source());
    List<String> teamList = new ArrayList<>();
    for (UUID t : new TreeSet<>(teamIds)) {
      teamList.add(t.toString());
    }
    m.put("teams", teamList);
    return m;
  }

  private static Target target(NdmDevice d) {
    return new Target("network_device", d.id().toString(), d.displayName());
  }

  private static long ms(long t0) {
    return (System.nanoTime() - t0) / 1_000_000;
  }

  private static @Nullable String blank(@Nullable String s) {
    return s == null || s.isBlank() ? null : s.strip();
  }

  private static boolean hasControl(String s) {
    return s.chars().anyMatch(Character::isISOControl);
  }

  /** A CSV line split on commas, with double-quoted cells. */
  static List<String> split(String line) {
    List<String> out = new ArrayList<>();
    StringBuilder cur = new StringBuilder();
    boolean quoted = false;
    for (int i = 0; i < line.length(); i++) {
      char ch = line.charAt(i);
      if (quoted) {
        if (ch == '"' && i + 1 < line.length() && line.charAt(i + 1) == '"') {
          cur.append('"');
          i++;
        } else if (ch == '"') {
          quoted = false;
        } else {
          cur.append(ch);
        }
      } else if (ch == '"') {
        quoted = true;
      } else if (ch == ',') {
        out.add(cur.toString().strip());
        cur.setLength(0);
      } else {
        cur.append(ch);
      }
    }
    out.add(cur.toString().strip());
    return out;
  }

  /** The directory (the API uses it for device names of dependencies). */
  public NdmDirectory directory() {
    return directory;
  }
}

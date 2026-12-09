/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.discovery;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import io.argos.server.integrations.spi.snmp.AddressRange;
import io.argos.server.integrations.spi.snmp.DeviceDirectory;
import io.argos.server.integrations.spi.snmp.NdmEvent;
import io.argos.server.integrations.spi.snmp.NdmSink;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SnmpCredential;
import io.argos.server.integrations.spi.snmp.SnmpException;
import io.argos.server.integrations.spi.snmp.SnmpVersion;
import io.argos.server.integrations.spi.snmp.VarBind;
import io.argos.server.ndm.NdmMetrics;
import io.argos.server.ndm.credentials.CredentialService;
import io.argos.server.ndm.credentials.StoredCredential;
import io.argos.server.ndm.device.AddressRules;
import io.argos.server.ndm.device.DeviceService;
import io.argos.server.ndm.device.NdmDevice;
import io.argos.server.ndm.discovery.DiscoveryModel.Range;
import io.argos.server.ndm.discovery.DiscoveryModel.Result;
import io.argos.server.ndm.discovery.DiscoveryModel.Run;
import io.argos.server.ndm.items.Mib;
import io.argos.server.ndm.poll.DeviceSession;
import io.argos.server.ndm.poll.DeviceTarget;
import io.argos.server.ndm.poll.EngineInfo;
import io.argos.server.ndm.poll.RequestPolicy;
import io.argos.server.ndm.poll.SnmpTransport;
import io.argos.server.secrets.SecretUnavailableException;
import io.argos.server.storage.postgres.ndm.NdmDeviceRepository;
import io.argos.server.storage.postgres.ndm.NdmDiscoveryRepository;
import java.net.InetAddress;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Network discovery (docs/24 section 7, SEC-122): administrator ranges only (off unless a range
 * exists), one run at a time, probes paced to the range's rate (one probe = one SNMP request
 * pattern of one credential to one address: sysObjectID, sysName, sysDescr with a 1 s timeout and
 * one retry), at most 5 credentials in order, duplicates by engine ID (v3) or by address and
 * sysName; found devices are registered when {@code auto_monitor}; known discovered devices that do
 * not answer three runs in a row are marked missing; the lifecycle makes them inactive after 7 days
 * and deletes them after 90 (pinned devices excluded). Every change and run is audited.
 */
public final class DiscoveryService implements AutoCloseable {

  private static final Logger LOG = LoggerFactory.getLogger(DiscoveryService.class);

  /** Range sets at most. */
  public static final int MAX_RANGE_SETS = 50;

  /** Missing runs in a row before a device is marked missing. */
  public static final int MISSING_RUNS = 3;

  /**
   * A create or update request.
   *
   * @param name the name
   * @param cidrs the ranges
   * @param excludes the exclusions
   * @param publicRanges the administrator confirms public ranges
   * @param pps probes per second (default 50)
   * @param port the UDP port (default 161)
   * @param intervalHours the schedule, or null for manual runs only
   * @param credentialIds the credentials to try (at most 5), or empty
   * @param autoMonitor register found devices (default true)
   * @param namespace the namespace
   * @param enabled whether the schedule runs
   */
  public record Command(
      @Nullable String name,
      @Nullable List<String> cidrs,
      @Nullable List<String> excludes,
      @Nullable Boolean publicRanges,
      @Nullable Integer pps,
      @Nullable Integer port,
      @Nullable Integer intervalHours,
      @Nullable List<UUID> credentialIds,
      @Nullable Boolean autoMonitor,
      @Nullable String namespace,
      @Nullable Boolean enabled) {}

  private final NdmDiscoveryRepository repository;
  private final NdmDeviceRepository devices;
  private final CredentialService credentials;
  private final DeviceService deviceService;
  private final DeviceDirectory directory;
  private final SnmpTransport transport;
  private final NdmSink events;
  private final AuditService audit;
  private final Clock clock;
  private final @Nullable NdmMetrics metrics;
  private final boolean allowLoopback;
  private final ExecutorService worker;
  private final AtomicBoolean running = new AtomicBoolean();
  private volatile @Nullable Future<?> current;

  public DiscoveryService(
      NdmDiscoveryRepository repository,
      NdmDeviceRepository devices,
      CredentialService credentials,
      DeviceService deviceService,
      DeviceDirectory directory,
      SnmpTransport transport,
      NdmSink events,
      AuditService audit,
      Clock clock,
      @Nullable NdmMetrics metrics,
      boolean allowLoopback) {
    this.repository = repository;
    this.devices = devices;
    this.credentials = credentials;
    this.deviceService = deviceService;
    this.directory = directory;
    this.transport = transport;
    this.events = events;
    this.audit = audit;
    this.clock = clock;
    this.metrics = metrics;
    this.allowLoopback = allowLoopback;
    this.worker =
        Executors.newSingleThreadExecutor(
            r -> {
              Thread t = new Thread(r, "argos-ndm-discovery");
              t.setDaemon(true);
              return t;
            });
  }

  // --- ranges ---

  /** Every range set. */
  public List<Range> list() {
    return repository.ranges();
  }

  /** One range set or 404. */
  public Range get(UUID id) {
    return repository
        .range(id)
        .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such range"));
  }

  /** The number of addresses a range set probes (shown before a manual run). */
  public long addresses(Range r) {
    return DiscoveryRules.count(r.cidrs(), r.excludes());
  }

  /** Creates a range set. */
  public Range create(Command c, Actor actor, @Nullable UUID userId) {
    if (repository.ranges().size() >= MAX_RANGE_SETS) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED).detail("ranges", "max_" + MAX_RANGE_SETS);
    }
    Range r = build(UUID.randomUUID(), c, null);
    try {
      repository.save(r, userId, true);
    } catch (NdmDiscoveryRepository.DuplicateName e) {
      throw new ApiException(ErrorCode.ALREADY_EXISTS).detail("name", "duplicate");
    }
    audit.record(
        AuditEvent.NDM_DISCOVERY_RANGE_CREATED,
        actor,
        target(r),
        AuditResult.success(),
        null,
        fields(r));
    return get(r.id());
  }

  /** Replaces a range set. */
  public Range update(UUID id, Command c, Actor actor, @Nullable UUID userId) {
    Range before = get(id);
    Range after = build(id, c, before);
    try {
      repository.save(after, userId, false);
    } catch (NdmDiscoveryRepository.DuplicateName e) {
      throw new ApiException(ErrorCode.ALREADY_EXISTS).detail("name", "duplicate");
    }
    audit.record(
        AuditEvent.NDM_DISCOVERY_RANGE_UPDATED,
        actor,
        target(after),
        AuditResult.success(),
        fields(before),
        fields(after));
    return get(id);
  }

  /** Deletes a range set (found devices stay). */
  public void delete(UUID id, Actor actor) {
    Range r = get(id);
    repository.delete(id);
    audit.record(
        AuditEvent.NDM_DISCOVERY_RANGE_DELETED,
        actor,
        target(r),
        AuditResult.success(),
        fields(r),
        null);
  }

  private Range build(UUID id, Command c, @Nullable Range before) {
    String name = c.name() != null ? c.name().strip() : before == null ? null : before.name();
    if (name == null
        || name.isEmpty()
        || name.length() > 64
        || name.chars().anyMatch(Character::isISOControl)) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("name", "length");
    }
    List<AddressRange> cidrs =
        c.cidrs() != null ? parse("cidrs", c.cidrs()) : before == null ? List.of() : before.cidrs();
    List<AddressRange> excludes =
        c.excludes() != null
            ? parse("excludes", c.excludes())
            : before == null ? List.of() : before.excludes();
    boolean publicRanges =
        c.publicRanges() != null ? c.publicRanges() : before != null && before.publicRanges();
    String problem = DiscoveryRules.problem(cidrs, excludes, publicRanges, allowLoopback);
    if (problem != null) {
      int colon = problem.indexOf(':');
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The discovery ranges are not allowed")
          .detail(problem.substring(0, colon), problem.substring(colon + 1));
    }
    int pps =
        c.pps() != null ? c.pps() : before == null ? DiscoveryRules.DEFAULT_PPS : before.pps();
    if (pps < 1 || pps > DiscoveryRules.MAX_PPS) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("pps", "range");
    }
    int port = c.port() != null ? c.port() : before == null ? 161 : before.port();
    if (port < 1 || port > 65_535) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("port", "range");
    }
    Integer interval =
        c.intervalHours() != null
            ? c.intervalHours()
            : before == null ? Integer.valueOf(24) : before.intervalHours();
    if (interval != null && (interval < 1 || interval > 8760)) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("interval_hours", "range");
    }
    List<UUID> creds =
        c.credentialIds() != null
            ? c.credentialIds()
            : before == null ? List.of() : before.credentialIds();
    if (creds.size() > CredentialService.MAX_AUTO) {
      throw new ApiException(ErrorCode.INVALID_REQUEST)
          .detail("credential_ids", "max_" + CredentialService.MAX_AUTO);
    }
    for (UUID cid : creds) {
      credentials.find(cid);
    }
    String namespace;
    try {
      namespace =
          AddressRules.namespace(
              c.namespace() != null ? c.namespace() : before == null ? null : before.namespace());
    } catch (IllegalArgumentException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("namespace", "pattern");
    }
    boolean auto =
        c.autoMonitor() != null ? c.autoMonitor() : before == null || before.autoMonitor();
    boolean enabled = c.enabled() != null ? c.enabled() : before == null || before.enabled();
    Instant now = clock.instant();
    Instant next =
        interval == null || !enabled
            ? null
            : before != null && before.nextRunAt() != null
                ? before.nextRunAt()
                : now.plus(Duration.ofHours(interval));
    return new Range(
        id,
        name,
        cidrs,
        excludes,
        publicRanges,
        pps,
        port,
        interval,
        creds,
        auto,
        namespace,
        enabled,
        before == null ? null : before.lastRunAt(),
        next,
        before == null ? now : before.createdAt(),
        now);
  }

  private static List<AddressRange> parse(String field, List<String> texts) {
    List<AddressRange> out = new ArrayList<>();
    for (String t : texts) {
      try {
        out.add(AddressRange.parse(t));
      } catch (IllegalArgumentException e) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail(field, "not_a_cidr");
      }
    }
    return out;
  }

  // --- runs ---

  /**
   * Starts a run now (one at a time: 409 invalid_state while another runs).
   *
   * @return the run as started
   */
  public Run start(UUID rangeId, String trigger, Actor actor, @Nullable UUID userId) {
    Range r = get(rangeId);
    if (!running.compareAndSet(false, true)) {
      throw new ApiException(ErrorCode.INVALID_STATE, "A discovery run is in progress")
          .detail("run", "running");
    }
    Run run =
        new Run(
            UUID.randomUUID(),
            rangeId,
            trigger,
            "running",
            (int) addresses(r),
            0,
            0,
            0,
            0,
            null,
            clock.instant(),
            null);
    try {
      repository.startRun(run, userId);
    } catch (RuntimeException e) {
      running.set(false);
      throw e;
    }
    audit.record(
        AuditEvent.NDM_DISCOVERY_RUN,
        actor,
        target(r),
        AuditResult.success("started"),
        null,
        Map.of("run_id", run.id().toString(), "addresses", run.addresses(), "trigger", trigger));
    current = worker.submit(() -> execute(r, run, actor));
    return run;
  }

  /** The runs of a range set. */
  public List<Run> runs(UUID rangeId, int limit) {
    get(rangeId);
    return repository.runs(rangeId, limit);
  }

  /** One run or 404. */
  public Run run(UUID runId) {
    return repository
        .run(runId)
        .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such run"));
  }

  /** The results of a run. */
  public List<Result> results(UUID runId, int limit) {
    run(runId);
    return repository.results(runId, limit);
  }

  /** Whether a run is in progress. */
  public boolean busy() {
    return running.get();
  }

  /** Starts the scheduled runs that are due and runs the lifecycle (called every minute). */
  public void tick() {
    Instant now = clock.instant();
    try {
      int deleted = repository.lifecycle(now);
      if (deleted > 0) {
        LOG.info("Network discovery removed {} devices inactive for 90 days", deleted);
      }
      repository.deleteResults(now.minus(Duration.ofDays(90)));
      for (Range r : repository.ranges()) {
        if (r.enabled()
            && r.nextRunAt() != null
            && !now.isBefore(r.nextRunAt())
            && !running.get()) {
          start(r.id(), "schedule", Actor.system(), null);
          break;
        }
      }
    } catch (ApiException e) {
      // another run is in progress
    } catch (RuntimeException e) {
      LOG.warn("Network discovery scheduling failed: {}", e.getClass().getSimpleName());
    }
  }

  /** Marks runs that a stopped server left running as failed. */
  public void recover() {
    repository.failStale(clock.instant());
  }

  private void execute(Range r, Run run, Actor actor) {
    int probed = 0;
    int found = 0;
    int created = 0;
    int missing = 0;
    String status = "done";
    String reason = null;
    try {
      List<StoredCredential> all = credentials.all();
      // v2c and v1 have no engine ID: sysName plus the chassis serial number (docs/24 section 7).
      Map<String, List<Named>> bySysName = new HashMap<>();
      Set<UUID> seenDevices = new HashSet<>();
      for (NdmDevice d : devices.list()) {
        if (d.inventory().sysName() != null) {
          bySysName
              .computeIfAbsent(
                  d.inventory().sysName().toLowerCase(Locale.ROOT), k -> new ArrayList<>())
              .add(new Named(d.id(), d.inventory().serial()));
        }
      }
      List<InetAddress> targets = new ArrayList<>();
      DiscoveryRules.forEach(r.cidrs(), r.excludes(), targets::add);
      long intervalNanos = 1_000_000_000L / Math.max(1, r.pps());
      long next = System.nanoTime();
      for (InetAddress a : targets) {
        List<StoredCredential> creds = credentialsFor(r, a, all);
        Probe p = null;
        for (StoredCredential c : creds) {
          long wait = next - System.nanoTime();
          if (wait > 0) {
            Thread.sleep(wait / 1_000_000L, (int) (wait % 1_000_000L));
          }
          next = Math.max(next, System.nanoTime()) + intervalNanos;
          p = probe(a, r.port(), c);
          if (p != null) {
            break;
          }
        }
        probed++;
        if (p == null) {
          count("no_answer");
          continue;
        }
        count("found");
        found++;
        String outcome;
        UUID deviceId = null;
        DeviceDirectory.DeviceRef known =
            p.engineId() == null ? null : directory.byEngineId(p.engineId()).orElse(null);
        if (known == null) {
          for (DeviceDirectory.DeviceRef ref : directory.byManagementAddress(a)) {
            if (ref.namespace().equals(r.namespace())) {
              known = ref;
            }
          }
        }
        if (known != null) {
          outcome = "known";
          deviceId = known.deviceId();
        } else if (sameNamed(bySysName, p) != null) {
          outcome = "duplicate";
          deviceId = sameNamed(bySysName, p);
        } else {
          outcome = "new";
          if (r.autoMonitor()) {
            try {
              NdmDevice d =
                  deviceService.create(
                      new DeviceService.Command(
                          r.namespace(),
                          a.getHostAddress(),
                          r.port(),
                          p.sysName() == null ? null : cut(p.sysName(), 255),
                          r.credentialIds().isEmpty() ? null : p.credentialId(),
                          null,
                          null,
                          null,
                          null,
                          null,
                          null,
                          null,
                          null),
                      "discovery",
                      actor,
                      null);
              repository.setRange(d.id(), r.id());
              deviceId = d.id();
              created++;
              events.event(
                  new NdmEvent(
                      clock.instant(),
                      d.entityId(),
                      0,
                      NdmEvent.Type.DISCOVERED,
                      null,
                      null,
                      null));
              if (p.sysName() != null) {
                bySysName
                    .computeIfAbsent(p.sysName().toLowerCase(Locale.ROOT), k -> new ArrayList<>())
                    .add(new Named(d.id(), p.serial()));
              }
            } catch (ApiException e) {
              outcome = "duplicate";
            }
          }
        }
        if (deviceId != null) {
          seenDevices.add(deviceId);
        }
        repository.result(
            run.id(),
            new Result(
                a,
                outcome,
                p.sysObjectId(),
                p.sysName(),
                p.sysDescr(),
                p.engineId(),
                p.credentialId(),
                deviceId,
                clock.instant()));
      }
      // Discovered devices of this range that did not answer.
      for (NdmDevice d : devices.list()) {
        if (!"discovery".equals(d.source()) || !r.id().equals(d.discoveryRangeId())) {
          continue;
        }
        boolean seen = seenDevices.contains(d.id());
        repository.missing(d.id(), seen, clock.instant());
        if (!seen) {
          missing++;
          if (d.missingCount() + 1 == MISSING_RUNS) {
            events.event(
                new NdmEvent(
                    clock.instant(), d.entityId(), 0, NdmEvent.Type.MISSING, null, null, null));
          }
          repository.result(
              run.id(),
              new Result(
                  d.address(), "missing", null, null, null, null, null, d.id(), clock.instant()));
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      status = "cancelled";
      reason = "interrupted";
    } catch (RuntimeException e) {
      status = "failed";
      reason = e.getClass().getSimpleName();
      LOG.warn("Network discovery run failed: {}", reason);
    } finally {
      Instant end = clock.instant();
      Run done =
          new Run(
              run.id(),
              run.rangeId(),
              run.trigger(),
              status,
              run.addresses(),
              probed,
              found,
              created,
              missing,
              reason,
              run.startedAt(),
              end);
      try {
        repository.finishRun(done);
        repository.scheduled(
            r.id(),
            end,
            r.intervalHours() == null || !r.enabled()
                ? null
                : end.plus(Duration.ofHours(r.intervalHours())));
      } catch (RuntimeException e) {
        LOG.warn("Storing a discovery run failed: {}", e.getClass().getSimpleName());
      }
      Map<String, Object> after = new LinkedHashMap<>();
      after.put("run_id", run.id().toString());
      after.put("status", status);
      after.put("probed", probed);
      after.put("found", found);
      after.put("new_devices", created);
      after.put("missing", missing);
      audit.record(
          AuditEvent.NDM_DISCOVERY_RUN,
          actor,
          target(r),
          "done".equals(status) ? AuditResult.success("finished") : AuditResult.failure(status),
          null,
          after);
      running.set(false);
    }
  }

  private List<StoredCredential> credentialsFor(
      Range r, InetAddress a, List<StoredCredential> all) {
    List<StoredCredential> out = new ArrayList<>();
    if (r.credentialIds().isEmpty()) {
      return credentials.candidates(a, null, null, all).list();
    }
    for (UUID id : r.credentialIds()) {
      for (StoredCredential c : all) {
        if (c.id().equals(id) && CredentialService.inScope(c, a)) {
          out.add(c);
        }
      }
    }
    return out;
  }

  /**
   * One probe of one address with one credential: sysObjectID, sysName and sysDescr.
   *
   * @return the answer, or null when nothing answered or the credential was refused
   */
  @Nullable Probe probe(InetAddress a, int port, StoredCredential c) {
    UUID probeId =
        UUID.nameUUIDFromBytes(
            ("discovery:" + a.getHostAddress()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    SnmpCredential open;
    try {
      open = credentials.open(c);
    } catch (SecretUnavailableException e) {
      count("error");
      return null;
    }
    try {
      String engine = null;
      if (c.version() == SnmpVersion.V3) {
        EngineInfo info =
            transport.discoverEngine(probeId, a, port, RequestPolicy.DISCOVERY.timeout());
        engine = info.engineIdHex();
      }
      DeviceSession s =
          transport.open(
              new DeviceTarget(probeId, a, port, open, engine),
              clock.instant().plusSeconds(5),
              RequestPolicy.DISCOVERY);
      List<VarBind> v = s.get(List.of(Mib.SYS_OBJECT_ID, Mib.SYS_NAME, Mib.SYS_DESCR));
      Oid oid = v.get(0).value().oidValue();
      String engineId = s.engineIdHex() != null ? s.engineIdHex() : engine;
      return new Probe(
          c.id(),
          oid == null ? null : oid.toString(),
          v.get(1).value().text(),
          v.get(2).value().text(),
          engineId,
          engineId == null ? serial(s) : null);
    } catch (SnmpException e) {
      return null;
    } finally {
      open.destroy();
      transport.forget(probeId);
    }
  }

  /**
   * The first non-empty entPhysicalSerialNum (the chassis comes first on most devices), or null:
   * one GETBULK of at most {@value #SERIAL_ROWS} rows; a device without ENTITY-MIB answers nothing.
   */
  private static @Nullable String serial(DeviceSession s) {
    try {
      for (VarBind vb : s.walk(Mib.ENT_SERIAL, SERIAL_ROWS)) {
        String text = vb.value().text();
        if (text != null && !text.isBlank()) {
          return cut(text.strip(), 64);
        }
      }
    } catch (SnmpException e) {
      // no serial: sysName alone decides
    }
    return null;
  }

  /** Rows of entPhysicalSerialNum a probe reads at most. */
  static final int SERIAL_ROWS = 10;

  /** A registered device under its sysName, with its chassis serial when known. */
  private record Named(UUID deviceId, @Nullable String serial) {}

  /**
   * The registered device the probe duplicates: the same sysName and, when both serial numbers are
   * known, the same serial (two devices of one default sysName stay apart), or null.
   */
  private static @Nullable UUID sameNamed(Map<String, List<Named>> bySysName, Probe p) {
    if (p.sysName() == null) {
      return null;
    }
    for (Named n : bySysName.getOrDefault(p.sysName().toLowerCase(Locale.ROOT), List.of())) {
      if (n.serial() == null || p.serial() == null || n.serial().equalsIgnoreCase(p.serial())) {
        return n.deviceId();
      }
    }
    return null;
  }

  /** What a probe learnt. */
  record Probe(
      UUID credentialId,
      @Nullable String sysObjectId,
      @Nullable String sysName,
      @Nullable String sysDescr,
      @Nullable String engineId,
      @Nullable String serial) {}

  private void count(String result) {
    NdmMetrics m = metrics;
    if (m != null) {
      m.probe(result);
    }
  }

  private static String cut(String s, int max) {
    return s.length() <= max ? s : s.substring(0, max);
  }

  static Map<String, Object> fields(Range r) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("name", r.name());
    m.put("cidrs", r.cidrs().stream().map(AddressRange::toString).toList());
    m.put("excludes", r.excludes().size());
    m.put("public_ranges", r.publicRanges());
    m.put("pps", r.pps());
    m.put("port", r.port());
    m.put("interval_hours", r.intervalHours());
    m.put("credential_ids", r.credentialIds().stream().map(UUID::toString).toList());
    m.put("auto_monitor", r.autoMonitor());
    m.put("namespace", r.namespace());
    m.put("enabled", r.enabled());
    return m;
  }

  private static Target target(Range r) {
    return new Target("ndm_discovery_range", r.id().toString(), r.name());
  }

  @Override
  public void close() {
    Future<?> f = current;
    if (f != null) {
      f.cancel(true);
    }
    worker.shutdownNow();
  }
}

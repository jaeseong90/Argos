/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent;

import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import io.argos.server.collector.limits.SlidingWindowCounter;
import io.argos.server.config.ArgosProperties;
import io.argos.server.entity.EntityCatalog;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricSink;
import io.argos.server.storage.postgres.hostagent.HostAgentRepository;
import io.argos.server.storage.postgres.hostagent.HostAgentRepository.HostAgentRow;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;

/**
 * The hosts that report through a host agent, the host token each is bound to, and their liveness
 * (docs/27 section 3.3.4, ADR-0011 C-336, C-339 (2), (3)).
 *
 * <ul>
 *   <li><b>Binding</b>: a host is bound to the first host token that reported it. A report of the
 *       same host (its name, or its entity) through another token is refused ({@link
 *       Admission#BOUND_TO_OTHER_TOKEN}). An administrator's {@link #rebind} unbinds the host (the
 *       next accepted report binds it) or binds it to a given token. A retired host comes back only
 *       through its bound token. When a host becomes bound, the {@link BindingListener} gives it
 *       the token's teams (ADR-0011 C-341 (1)).
 *   <li><b>Limits</b> per token, checked before the host entity is created ({@link #claim}): new
 *       hosts within a minute ({@code argos.host-agent.new-hosts-per-minute}), active hosts bound
 *       ({@code max-hosts-per-token}), and {@value #MAX_HOSTS} hosts in all.
 *   <li>Every accepted report updates the host in memory; PostgreSQL ({@code host_agents}) gets the
 *       first report, every report at most every {@value #PERSIST_SECONDS} s, a binding, a new
 *       nginx endpoint or a retired host reporting again, from the tracker's writer thread in
 *       batches every second (never from a collector thread).
 *   <li>{@link #tick} (every {@value #TICK_SECONDS} s) writes {@code host_agent_up} for each active
 *       host whose entity exists: 1 when the last report is within {@value #UP_SECONDS} s, else 0.
 *       A host that has not reported since this server started gets 0 only after {@value
 *       #STARTUP_GRACE_SECONDS} s of uptime, so a server restart does not page every host. Retired
 *       hosts get nothing (a removed server never stays "down").
 *   <li>While the host is up, each nginx endpoint the host ever reported gets {@code nginx_up}: 1
 *       when its points arrived within {@value #UP_SECONDS} s, else 0. A host that is down gets no
 *       nginx_up (its host_down alert inhibits the nginx ones).
 * </ul>
 */
public class HostAgentTracker implements AutoCloseable {

  private static final Logger LOG = LoggerFactory.getLogger(HostAgentTracker.class);

  /** Period of {@link #tick}. */
  public static final long TICK_SECONDS = 15;

  /** A host (or nginx endpoint) is up while its last report is at most this old. */
  public static final long UP_SECONDS = 60;

  /** Uptime of the server before a host that has not reported since the start gets 0. */
  public static final long STARTUP_GRACE_SECONDS = 90;

  /** Longest interval between two stored reports of one host. */
  public static final long PERSIST_SECONDS = 30;

  /** Seconds a configured nginx endpoint that never reported counts as up (one scrape). */
  public static final long NGINX_FIRST_SCRAPE_SECONDS = 20;

  /** Most nginx endpoints per host. */
  public static final int MAX_NGINX = 8;

  /** Most hosts tracked. */
  public static final int MAX_HOSTS = HostAgentRepository.MAX_ROWS;

  /** Period of the writer thread. */
  static final long WRITE_INTERVAL_MILLIS = 1_000;

  /** Rows per batch of the writer. */
  static final int WRITE_BATCH = 500;

  private static final long WARN_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);

  /** What happens when a host becomes bound to a token (the token's teams, C-341 (1)). */
  @FunctionalInterface
  public interface BindingListener {
    /** Does nothing. */
    BindingListener NONE = (entityId, tokenId) -> {};

    /**
     * Called on the tracker's writer thread after the binding is stored.
     *
     * @param entityId the host entity
     * @param tokenId the token it is bound to now
     */
    void bound(long entityId, UUID tokenId);
  }

  /**
   * Where the settings markers of a host's exports go (ADR-0011 C-342: {@code
   * argos.settings.version}, {@code argos.settings.mode}; PostgreSQL {@code
   * host_agent_sync.reported_*} of V052).
   */
  @FunctionalInterface
  public interface SettingsListener {
    /** Stores nothing. */
    SettingsListener NONE = rows -> {};

    /**
     * Called on the tracker's writer thread with the hosts whose markers changed (or were first
     * seen since the server started); a failure is retried at the next flush.
     */
    void reported(List<ReportedSettings> rows);
  }

  /**
   * The settings markers of a host's exports.
   *
   * @param entityId the host entity
   * @param hostName the host name of the report
   * @param version the settings version (0 in local mode)
   * @param mode {@code remote} or {@code local}
   * @param at when the server first saw these markers
   */
  public record ReportedSettings(
      long entityId, String hostName, int version, String mode, Instant at) {}

  /** The verdict on a report of a host through a token. */
  public enum Admission {
    /** Accepted (the host is bound to the token, or became bound now). */
    ACCEPTED(null),
    /** The host is bound to another host token. */
    BOUND_TO_OTHER_TOKEN(HostAgentReasons.BOUND_TO_OTHER_TOKEN),
    /** A new host beyond the token's new hosts a minute. */
    NEW_HOSTS(HostAgentReasons.NEW_HOSTS),
    /** A new host beyond the token's hosts. */
    TOKEN_HOSTS(HostAgentReasons.TOKEN_HOSTS),
    /** A new host beyond the server's hosts. */
    HOST_LIMIT(HostAgentReasons.HOST_LIMIT);

    private final @Nullable String reason;

    Admission(@Nullable String reason) {
      this.reason = reason;
    }

    /** The reason code of a refusal ({@link HostAgentReasons}), null for {@link #ACCEPTED}. */
    public @Nullable String reason() {
      return reason;
    }
  }

  private final HostAgentRepository repository;
  private final EntityCatalog catalog;
  private final @Nullable MetricSink sink;
  private final AuditService audit;
  private final BindingListener listener;
  private final SettingsListener settingsListener;
  private final int maxHostsPerToken;
  private final Clock clock;
  private final Instant started;
  private final Map<Long, Host> hosts = new ConcurrentHashMap<>();
  private final Map<String, Host> byName = new ConcurrentHashMap<>();
  private final SlidingWindowCounter<UUID> newHosts;
  private final Object bindLock = new Object();
  private final Set<Long> dirty = ConcurrentHashMap.newKeySet();
  private final Set<Long> boundPending = ConcurrentHashMap.newKeySet();
  private final Set<Long> settingsDirty = ConcurrentHashMap.newKeySet();
  private final AtomicBoolean loaded = new AtomicBoolean();
  private final AtomicLong lastWarn = new AtomicLong();
  private final Object writeLock = new Object();
  private volatile @Nullable ScheduledExecutorService writer;

  /** One tracked host. */
  private static final class Host {
    final long entityId;
    volatile String hostName;
    volatile @Nullable UUID tokenId;
    volatile @Nullable Instant boundAt;
    volatile Instant firstReport;
    volatile Instant lastReport;
    volatile @Nullable Instant persisted;
    volatile @Nullable String agentVersion;
    volatile @Nullable String os;
    volatile boolean retired;
    volatile @Nullable Instant retiredAt;
    volatile boolean reportedSinceStart;
    volatile @Nullable ReportedSettings settings;
    final Map<String, Instant> nginx = new ConcurrentHashMap<>();

    Host(long entityId, String hostName, Instant first) {
      this.entityId = entityId;
      this.hostName = hostName;
      this.firstReport = first;
      this.lastReport = first;
    }
  }

  /**
   * What the API shows of a host agent.
   *
   * @param entityId the host entity
   * @param hostName the host name of the last report
   * @param tokenId the host token the host is bound to, or null when unbound
   * @param boundAt when the binding was made, or null
   * @param firstReport the first report
   * @param lastReport the last report
   * @param agentVersion the collector version, or null
   * @param os the operating system, or null
   * @param state {@code active} or {@code retired}
   * @param up whether the last report is within 60 s (false for a retired host)
   * @param retiredAt the retirement, or null
   * @param nginx the nginx endpoints with the time of their last points
   */
  public record HostAgentView(
      long entityId,
      String hostName,
      @Nullable UUID tokenId,
      @Nullable Instant boundAt,
      Instant firstReport,
      Instant lastReport,
      @Nullable String agentVersion,
      @Nullable String os,
      String state,
      boolean up,
      @Nullable Instant retiredAt,
      Map<String, Instant> nginx) {}

  /**
   * @param listener gives a newly bound host its token's teams
   * @param limits the per-token limits ({@code argos.host-agent.*})
   */
  public HostAgentTracker(
      HostAgentRepository repository,
      EntityCatalog catalog,
      @Nullable MetricSink sink,
      AuditService audit,
      BindingListener listener,
      ArgosProperties.HostAgent limits,
      Clock clock) {
    this(repository, catalog, sink, audit, listener, SettingsListener.NONE, limits, clock);
  }

  /**
   * @param listener gives a newly bound host its token's teams
   * @param settingsListener stores the settings markers of the hosts' exports
   * @param limits the per-token limits ({@code argos.host-agent.*})
   */
  public HostAgentTracker(
      HostAgentRepository repository,
      EntityCatalog catalog,
      @Nullable MetricSink sink,
      AuditService audit,
      BindingListener listener,
      SettingsListener settingsListener,
      ArgosProperties.HostAgent limits,
      Clock clock) {
    this.repository = Objects.requireNonNull(repository, "repository");
    this.catalog = Objects.requireNonNull(catalog, "catalog");
    this.sink = sink;
    this.audit = Objects.requireNonNull(audit, "audit");
    this.listener = Objects.requireNonNull(listener, "listener");
    this.settingsListener = Objects.requireNonNull(settingsListener, "settingsListener");
    this.maxHostsPerToken = limits.maxHostsPerToken();
    this.newHosts =
        new SlidingWindowCounter<>(
            limits.newHostsPerMinute(), Duration.ofMinutes(1), 10_000, Duration.ofMinutes(10));
    this.clock = Objects.requireNonNull(clock, "clock");
    this.started = clock.instant();
  }

  /** Starts the writer thread (the server bean; tests call {@link #flush} themselves). */
  public void start() {
    synchronized (writeLock) {
      if (writer != null) {
        return;
      }
      ScheduledExecutorService w =
          Executors.newSingleThreadScheduledExecutor(
              r -> {
                Thread t = new Thread(r, "argos-host-agent-writer");
                t.setDaemon(true);
                return t;
              });
      var unused =
          w.scheduleWithFixedDelay(
              this::flushQuietly,
              WRITE_INTERVAL_MILLIS,
              WRITE_INTERVAL_MILLIS,
              TimeUnit.MILLISECONDS);
      writer = w;
    }
  }

  /** Stops the writer thread after a last flush. */
  @Override
  public void close() {
    ScheduledExecutorService w;
    synchronized (writeLock) {
      w = writer;
      writer = null;
    }
    if (w != null) {
      w.shutdown();
      try {
        w.awaitTermination(5, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    flushQuietly();
  }

  /**
   * The verdict on a report of {@code hostName} through {@code tokenId} before its entity is
   * resolved (so a refused report creates no entity): a host bound to another token is refused; a
   * host the tracker does not know is checked against the server's and the token's limits. Records
   * nothing ({@link #admit} does).
   */
  public Admission claim(String hostName, UUID tokenId) {
    load();
    Host h = byName.get(hostName);
    if (h != null) {
      UUID bound = h.tokenId;
      if (bound != null && !bound.equals(tokenId)) {
        return Admission.BOUND_TO_OTHER_TOKEN;
      }
      if (bound != null && !h.retired) {
        return Admission.ACCEPTED;
      }
      // Unbound by an administrator, or retired: binding or reactivating takes a host place.
      return activeHosts(tokenId) >= maxHostsPerToken ? Admission.TOKEN_HOSTS : Admission.ACCEPTED;
    }
    return newHostAdmission(tokenId, clock.millis());
  }

  /**
   * Admits a report of {@code entityId} ({@code hostName}) through {@code tokenId}: binds a new or
   * unbound host to the token, refuses a host bound to another token. Call {@link #reported} after
   * an accepted admission.
   */
  public Admission admit(long entityId, String hostName, UUID tokenId) {
    load();
    Host h = hosts.get(entityId);
    if (h != null && tokenId.equals(h.tokenId) && !h.retired) {
      return Admission.ACCEPTED;
    }
    Instant now = clock.instant();
    synchronized (bindLock) {
      h = hosts.get(entityId);
      Host named = byName.get(hostName);
      if (named != null && named != h && named.tokenId != null && !tokenId.equals(named.tokenId)) {
        return Admission.BOUND_TO_OTHER_TOKEN;
      }
      if (h != null) {
        if (h.tokenId != null && !tokenId.equals(h.tokenId)) {
          return Admission.BOUND_TO_OTHER_TOKEN;
        }
        if ((h.tokenId == null || h.retired) && activeHosts(tokenId) >= maxHostsPerToken) {
          return Admission.TOKEN_HOSTS;
        }
        if (h.tokenId == null) {
          bind(h, tokenId, now);
        }
        return Admission.ACCEPTED;
      }
      if (named != null) {
        // The host's name now resolves to another entity (an alias merged it): the binding moves.
        Host moved = new Host(entityId, hostName, named.firstReport);
        moved.tokenId = named.tokenId;
        moved.boundAt = named.boundAt;
        moved.agentVersion = named.agentVersion;
        moved.os = named.os;
        moved.nginx.putAll(named.nginx);
        hosts.remove(named.entityId, named);
        hosts.put(entityId, moved);
        byName.put(hostName, moved);
        if (moved.tokenId == null) {
          bind(moved, tokenId, now);
        }
        dirty.add(entityId);
        return Admission.ACCEPTED;
      }
      Admission verdict = newHostAdmission(tokenId, now.toEpochMilli());
      if (verdict != Admission.ACCEPTED) {
        return verdict;
      }
      newHosts.record(tokenId, now.toEpochMilli());
      Host created = new Host(entityId, hostName, now);
      hosts.put(entityId, created);
      byName.put(hostName, created);
      bind(created, tokenId, now);
      return Admission.ACCEPTED;
    }
  }

  /**
   * Records an accepted report of a host (after {@link #admit} said {@link Admission#ACCEPTED}).
   *
   * @param entityId the host entity
   * @param hostName the normalised host name
   * @param agentVersion the collector version, or null
   * @param os the operating system, or null
   * @param nginx the nginx endpoints with points in this report
   * @param nginxConfigured the nginx endpoints the agent is configured to read (the {@code
   *     argos.nginx.watch} attribute of a host report), or null when the report says nothing: an
   *     endpoint no longer configured is forgotten, a configured one never seen is up for {@value
   *     #NGINX_FIRST_SCRAPE_SECONDS} s (its first scrape) and then 0 until its points arrive
   */
  public void reported(
      long entityId,
      String hostName,
      @Nullable String agentVersion,
      @Nullable String os,
      Set<String> nginx,
      @Nullable Set<String> nginxConfigured) {
    Host h = hosts.get(entityId);
    if (h == null) {
      return;
    }
    Instant now = clock.instant();
    boolean persist = h.persisted == null || h.retired;
    if (h.retired) {
      LOG.info("Host {} reported again through its token and is active", hostName);
    }
    h.retired = false;
    h.retiredAt = null;
    h.reportedSinceStart = true;
    if (!hostName.equals(h.hostName)) {
      byName.remove(h.hostName, h);
      h.hostName = hostName;
      byName.put(hostName, h);
      persist = true;
    }
    if (now.isAfter(h.lastReport)) {
      h.lastReport = now;
    }
    if (agentVersion != null && !agentVersion.equals(h.agentVersion)) {
      h.agentVersion = agentVersion;
      persist = true;
    }
    if (os != null && !os.equals(h.os)) {
      h.os = os;
      persist = true;
    }
    if (nginxConfigured != null) {
      if (h.nginx.keySet().retainAll(nginxConfigured)) {
        persist = true;
      }
      for (String label : nginxConfigured) {
        if (!h.nginx.containsKey(label) && h.nginx.size() < MAX_NGINX) {
          // Never seen: up for the first scrape's time only, then 0 until its points arrive.
          h.nginx.put(label, now.minusSeconds(UP_SECONDS - NGINX_FIRST_SCRAPE_SECONDS));
          persist = true;
        }
      }
    }
    for (String label : nginx) {
      if (nginxConfigured != null && !nginxConfigured.contains(label)) {
        continue;
      }
      if (!h.nginx.containsKey(label)) {
        if (h.nginx.size() >= MAX_NGINX) {
          continue;
        }
        persist = true;
      }
      h.nginx.put(label, now);
    }
    Instant persisted = h.persisted;
    if (persist || persisted == null || !persisted.plusSeconds(PERSIST_SECONDS).isAfter(now)) {
      h.persisted = now;
      dirty.add(entityId);
    }
  }

  /**
   * Records the settings markers of an accepted report ({@code argos.settings.version}, {@code
   * argos.settings.mode}, ADR-0011 C-342): stored by the writer thread when they differ from the
   * last ones of the host (and once per host after a server start), never on the intake thread.
   */
  public void settingsReported(long entityId, String hostName, int version, String mode) {
    Host h = hosts.get(entityId);
    if (h == null) {
      return;
    }
    ReportedSettings last = h.settings;
    if (last != null
        && last.version() == version
        && last.mode().equals(mode)
        && last.hostName().equals(hostName)) {
      return;
    }
    h.settings = new ReportedSettings(entityId, hostName, version, mode, clock.instant());
    settingsDirty.add(entityId);
  }

  /** The settings markers a host's exports carried last, if any since the server started. */
  public Optional<ReportedSettings> reportedSettings(long entityId) {
    Host h = hosts.get(entityId);
    return h == null ? Optional.empty() : Optional.ofNullable(h.settings);
  }

  /** Writes {@code host_agent_up} and {@code nginx_up} (every {@value #TICK_SECONDS} s). */
  public void tick() {
    load();
    MetricSink target = sink;
    if (target == null) {
      return;
    }
    Instant now = clock.instant();
    boolean graceOver = !started.plusSeconds(STARTUP_GRACE_SECONDS).isAfter(now);
    List<MetricPoint> points = new ArrayList<>();
    for (Host h : hosts.values()) {
      if (h.retired || catalog.kindOf(h.entityId).isEmpty()) {
        continue;
      }
      boolean up = !h.lastReport.plusSeconds(UP_SECONDS).isBefore(now);
      if (!up && !h.reportedSinceStart && !graceOver) {
        continue;
      }
      points.add(point(h.entityId, "host_agent_up", Map.of(), now, up ? 1 : 0));
      if (!up) {
        continue;
      }
      for (Map.Entry<String, Instant> e : h.nginx.entrySet()) {
        boolean nginxUp = !e.getValue().plusSeconds(UP_SECONDS).isBefore(now);
        if (!nginxUp && !h.reportedSinceStart && !graceOver) {
          continue;
        }
        points.add(
            point(h.entityId, "nginx_up", Map.of("nginx", e.getKey()), now, nginxUp ? 1 : 0));
      }
    }
    if (!points.isEmpty()) {
      target.write(points);
    }
  }

  /** The host agents, by host name. */
  public List<HostAgentView> list() {
    load();
    Instant now = clock.instant();
    List<HostAgentView> out = new ArrayList<>();
    for (Host h : hosts.values()) {
      out.add(view(h, now));
    }
    out.sort((a, b) -> a.hostName().compareTo(b.hostName()));
    return out;
  }

  /** The host agent of {@code entityId}. */
  public Optional<HostAgentView> find(long entityId) {
    load();
    Host h = hosts.get(entityId);
    return h == null ? Optional.empty() : Optional.of(view(h, clock.instant()));
  }

  /** The views of some entities (the hosts API). */
  public Map<Long, HostAgentView> findAll(Collection<Long> entityIds) {
    load();
    Instant now = clock.instant();
    Map<Long, HostAgentView> out = new LinkedHashMap<>();
    for (Long id : entityIds) {
      Host h = hosts.get(id);
      if (h != null) {
        out.put(id, view(h, now));
      }
    }
    return out;
  }

  /**
   * Retires a host (no more host_agent_up) or makes it active again.
   *
   * @return the new view, or empty when the host never reported through a host agent
   */
  public Optional<HostAgentView> state(Actor actor, long entityId, boolean retire) {
    load();
    Host h = hosts.get(entityId);
    if (h == null) {
      return Optional.empty();
    }
    Instant now = clock.instant();
    String before = h.retired ? "retired" : "active";
    String after = retire ? "retired" : "active";
    h.retired = retire;
    h.retiredAt = retire ? now : null;
    repository.state(entityId, after, userId(actor), now);
    dirty.add(entityId);
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("state", after);
    details.put("host", h.hostName);
    audit.record(
        AuditEvent.HOST_AGENT_RETIRED,
        actor,
        new Target("host", Long.toString(entityId), h.hostName),
        AuditResult.success(retire ? "retired" : "activated"),
        Map.of("state", before),
        details);
    LOG.info("Host {} of the host agent is now {}", h.hostName, after);
    return Optional.of(view(h, now));
  }

  /**
   * Rebinds a host (ADR-0011 C-339 (2)): unbinds it so that the next accepted report binds it, or
   * binds it to {@code tokenId} at once (the token's teams are added then). Stored before it
   * returns and audited ({@code HOST_AGENT_REBOUND}).
   *
   * @param tokenId the token to bind to (checked by the caller: it exists and authenticates), or
   *     null to unbind
   * @param prefixes the display prefix of a token id (for the audit record)
   * @return the new view, or empty when the host never reported through a host agent
   */
  public Optional<HostAgentView> rebind(
      Actor actor, long entityId, @Nullable UUID tokenId, Function<UUID, String> prefixes) {
    load();
    Instant now = clock.instant();
    Host h;
    UUID before;
    synchronized (bindLock) {
      h = hosts.get(entityId);
      if (h == null) {
        return Optional.empty();
      }
      before = h.tokenId;
      if (tokenId == null) {
        h.tokenId = null;
        h.boundAt = null;
      } else if (!tokenId.equals(before)) {
        bind(h, tokenId, now);
      }
    }
    repository.bind(entityId, h.tokenId, h.boundAt);
    dirty.add(entityId);
    Map<String, Object> was = new LinkedHashMap<>();
    was.put("token_prefix", before == null ? "unbound" : prefixes.apply(before));
    Map<String, Object> is = new LinkedHashMap<>();
    is.put("host", h.hostName);
    is.put("token_prefix", tokenId == null ? "unbound" : prefixes.apply(tokenId));
    audit.record(
        AuditEvent.HOST_AGENT_REBOUND,
        actor,
        new Target("host", Long.toString(entityId), h.hostName),
        AuditResult.success(tokenId == null ? "unbound" : "bound"),
        was,
        is);
    LOG.info(
        "Host {} of the host agent is {}",
        h.hostName,
        tokenId == null ? "unbound; its next report binds it" : "bound to another host token");
    return Optional.of(view(h, now));
  }

  /** The token {@code hostName} is bound to, or empty (unknown or unbound host). */
  public Optional<UUID> boundToken(String hostName) {
    Host h = byName.get(hostName);
    return h == null ? Optional.empty() : Optional.ofNullable(h.tokenId);
  }

  /** Active (not retired) hosts bound to {@code tokenId}. */
  public int activeHosts(UUID tokenId) {
    int n = 0;
    for (Host h : hosts.values()) {
      if (tokenId.equals(h.tokenId) && !h.retired) {
        n++;
      }
    }
    return n;
  }

  /**
   * Writes the changed hosts to PostgreSQL in batches, then tells the listener about new bindings
   * (the writer thread every second; tests call it directly).
   */
  public void flush() {
    synchronized (writeLock) {
      List<Long> ids = new ArrayList<>(dirty);
      for (int i = 0; i < ids.size(); i += WRITE_BATCH) {
        List<Long> chunk = ids.subList(i, Math.min(ids.size(), i + WRITE_BATCH));
        List<HostAgentRow> rows = new ArrayList<>(chunk.size());
        for (Long id : chunk) {
          dirty.remove(id);
          Host h = hosts.get(id);
          if (h != null) {
            rows.add(row(h));
          }
        }
        try {
          repository.save(rows);
        } catch (DataAccessException e) {
          for (HostAgentRow r : rows) {
            dirty.add(r.entityId());
          }
          warn("Host agent reports could not be stored; retrying", e);
          return;
        }
      }
      flushSettings();
      for (Long id : List.copyOf(boundPending)) {
        Host h = hosts.get(id);
        boundPending.remove(id);
        UUID token = h == null ? null : h.tokenId;
        if (token == null || dirty.contains(id)) {
          if (token != null) {
            boundPending.add(id);
          }
          continue;
        }
        try {
          listener.bound(id, token);
        } catch (RuntimeException e) {
          warn("The teams of a host token could not be given to a newly bound host", e);
        }
      }
    }
  }

  /** Hands the changed settings markers to the listener (writeLock held). */
  private void flushSettings() {
    if (settingsDirty.isEmpty()) {
      return;
    }
    List<Long> ids = new ArrayList<>(settingsDirty);
    for (int i = 0; i < ids.size(); i += WRITE_BATCH) {
      List<Long> chunk = ids.subList(i, Math.min(ids.size(), i + WRITE_BATCH));
      List<ReportedSettings> rows = new ArrayList<>(chunk.size());
      for (Long id : chunk) {
        settingsDirty.remove(id);
        Host h = hosts.get(id);
        ReportedSettings s = h == null ? null : h.settings;
        if (s != null) {
          rows.add(s);
        }
      }
      try {
        settingsListener.reported(rows);
      } catch (RuntimeException e) {
        for (ReportedSettings r : rows) {
          settingsDirty.add(r.entityId());
        }
        warn("The settings markers of host agents could not be stored; retrying", e);
        return;
      }
    }
  }

  /** Reads {@code host_agents} once (lazily: the first report, tick or API call). */
  void load() {
    if (loaded.get()) {
      return;
    }
    synchronized (loaded) {
      if (loaded.get()) {
        return;
      }
      try {
        for (HostAgentRow r : repository.all()) {
          Host h = new Host(r.entityId(), r.hostName(), r.firstReport());
          h.lastReport = r.lastReport();
          h.persisted = r.lastReport();
          h.tokenId = r.tokenId();
          h.boundAt = r.boundAt();
          h.agentVersion = r.agentVersion();
          h.os = r.os();
          h.retired = "retired".equals(r.state());
          h.retiredAt = r.retiredAt();
          h.nginx.putAll(r.nginx());
          if (hosts.putIfAbsent(r.entityId(), h) == null) {
            byName.putIfAbsent(r.hostName(), h);
          }
        }
        loaded.set(true);
      } catch (DataAccessException e) {
        warn("Host agents could not be read; retrying", e);
      }
    }
  }

  private Admission newHostAdmission(UUID tokenId, long nowMs) {
    if (hosts.size() >= MAX_HOSTS) {
      return Admission.HOST_LIMIT;
    }
    if (activeHosts(tokenId) >= maxHostsPerToken) {
      return Admission.TOKEN_HOSTS;
    }
    if (newHosts.atLimit(tokenId, nowMs)) {
      return Admission.NEW_HOSTS;
    }
    return Admission.ACCEPTED;
  }

  /** Binds {@code h} to {@code tokenId} (bindLock held). */
  private void bind(Host h, UUID tokenId, Instant now) {
    h.tokenId = tokenId;
    h.boundAt = now;
    dirty.add(h.entityId);
    boundPending.add(h.entityId);
  }

  private void flushQuietly() {
    try {
      flush();
    } catch (RuntimeException e) {
      warn("The host agent writer failed", e);
    }
  }

  private static HostAgentRow row(Host h) {
    return new HostAgentRow(
        h.entityId,
        h.hostName,
        h.tokenId,
        h.boundAt,
        h.firstReport,
        h.lastReport,
        h.agentVersion,
        h.os,
        h.retired ? "retired" : "active",
        h.retiredAt,
        new TreeMap<>(h.nginx));
  }

  private void warn(String message, RuntimeException e) {
    long now = System.nanoTime();
    long last = lastWarn.get();
    if ((last == 0 || now - last >= WARN_INTERVAL_NANOS) && lastWarn.compareAndSet(last, now)) {
      LOG.warn("{}: {}", message, e.getClass().getSimpleName());
    }
  }

  private static HostAgentView view(Host h, Instant now) {
    boolean up = !h.retired && !h.lastReport.plusSeconds(UP_SECONDS).isBefore(now);
    return new HostAgentView(
        h.entityId,
        h.hostName,
        h.tokenId,
        h.boundAt,
        h.firstReport,
        h.lastReport,
        h.agentVersion,
        h.os,
        h.retired ? "retired" : "active",
        up,
        h.retiredAt,
        Map.copyOf(new TreeMap<>(h.nginx)));
  }

  private static MetricPoint point(
      long entityId, String name, Map<String, String> labels, Instant at, double v) {
    return new MetricPoint(entityId, name, labels, MetricKind.GAUGE, "1", at, v);
  }

  private static @Nullable UUID userId(Actor actor) {
    if (actor.type() != Actor.Type.USER || actor.id() == null) {
      return null;
    }
    try {
      return UUID.fromString(actor.id());
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  /** How long a host stays up after its last report (for tests and docs). */
  public static Duration upWindow() {
    return Duration.ofSeconds(UP_SECONDS);
  }
}

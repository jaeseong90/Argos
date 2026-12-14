/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent;

import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;

/**
 * The hosts that report through a host agent and their liveness (docs/27 section 3.3.4, ADR-0011
 * C-336).
 *
 * <ul>
 *   <li>Every accepted report updates the host in memory; PostgreSQL ({@code host_agents}) gets the
 *       first report, every report at most every {@value #PERSIST_SECONDS} s, a new nginx endpoint
 *       or a retired host reporting again (which makes it active).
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
public class HostAgentTracker {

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

  private static final long WARN_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);

  private final HostAgentRepository repository;
  private final EntityCatalog catalog;
  private final @Nullable MetricSink sink;
  private final AuditService audit;
  private final Clock clock;
  private final Instant started;
  private final Map<Long, Host> hosts = new ConcurrentHashMap<>();
  private final AtomicBoolean loaded = new AtomicBoolean();
  private final AtomicLong lastWarn = new AtomicLong();

  /** One tracked host. */
  private static final class Host {
    final long entityId;
    volatile String hostName;
    volatile @Nullable UUID tokenId;
    volatile Instant firstReport;
    volatile Instant lastReport;
    volatile @Nullable Instant persisted;
    volatile @Nullable String agentVersion;
    volatile @Nullable String os;
    volatile boolean retired;
    volatile @Nullable Instant retiredAt;
    volatile boolean reportedSinceStart;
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
   * @param tokenId the token of the last report, or null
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
      Instant firstReport,
      Instant lastReport,
      @Nullable String agentVersion,
      @Nullable String os,
      String state,
      boolean up,
      @Nullable Instant retiredAt,
      Map<String, Instant> nginx) {}

  public HostAgentTracker(
      HostAgentRepository repository,
      EntityCatalog catalog,
      @Nullable MetricSink sink,
      AuditService audit,
      Clock clock) {
    this.repository = Objects.requireNonNull(repository, "repository");
    this.catalog = Objects.requireNonNull(catalog, "catalog");
    this.sink = sink;
    this.audit = Objects.requireNonNull(audit, "audit");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.started = clock.instant();
  }

  /** Whether a new host of an unknown entity may be tracked (the {@value #MAX_HOSTS} cap). */
  public boolean accepts(long entityId) {
    return hosts.containsKey(entityId) || hosts.size() < MAX_HOSTS;
  }

  /**
   * Records an accepted report of a host.
   *
   * @param entityId the host entity
   * @param hostName the normalised host name
   * @param tokenId the host token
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
      UUID tokenId,
      @Nullable String agentVersion,
      @Nullable String os,
      Set<String> nginx,
      @Nullable Set<String> nginxConfigured) {
    load();
    Instant now = clock.instant();
    Host h = hosts.computeIfAbsent(entityId, id -> new Host(id, hostName, now));
    boolean persist = h.persisted == null || h.retired;
    if (h.retired) {
      LOG.info("Host {} reported again and is active", hostName);
    }
    h.retired = false;
    h.retiredAt = null;
    h.reportedSinceStart = true;
    if (!hostName.equals(h.hostName)) {
      h.hostName = hostName;
      persist = true;
    }
    h.tokenId = tokenId;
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
    if (persist || h.persisted == null || !h.persisted.plusSeconds(PERSIST_SECONDS).isAfter(now)) {
      persist(h, now);
    }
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
    repository.state(entityId, after, userId(actor), now);
    h.retired = retire;
    h.retiredAt = retire ? now : null;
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
          h.agentVersion = r.agentVersion();
          h.os = r.os();
          h.retired = "retired".equals(r.state());
          h.retiredAt = r.retiredAt();
          h.nginx.putAll(r.nginx());
          hosts.putIfAbsent(r.entityId(), h);
        }
        loaded.set(true);
      } catch (DataAccessException e) {
        warn("Host agents could not be read; retrying", e);
      }
    }
  }

  private void persist(Host h, Instant now) {
    try {
      repository.report(
          h.entityId, h.hostName, h.tokenId, now, h.agentVersion, h.os, new TreeMap<>(h.nginx));
      h.persisted = now;
      hosts
          .entrySet()
          .removeIf(e -> e.getKey() != h.entityId && e.getValue().hostName.equals(h.hostName));
    } catch (DataAccessException e) {
      warn("A host agent report could not be stored; retrying at the next report", e);
    }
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

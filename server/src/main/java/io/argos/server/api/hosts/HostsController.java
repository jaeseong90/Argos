/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.hosts;

import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.entity.EntityCatalog;
import io.argos.server.entity.EntitySources;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry.Relation;
import io.argos.server.entity.api.EntityView;
import io.argos.server.entity.api.RelationKind;
import io.argos.server.hostagent.HostAgentConfigRenderer;
import io.argos.server.hostagent.HostAgentTracker;
import io.argos.server.hostagent.HostAgentTracker.HostAgentView;
import io.argos.server.hostagent.HostEntityResolver;
import io.argos.server.hostagent.settings.HostSettingsService;
import io.argos.server.hostagent.settings.HostSettingsService.HostSettingsView;
import io.argos.server.metricstore.api.Aggregation;
import io.argos.server.metricstore.api.MetricQuery;
import io.argos.server.metricstore.api.MetricQueryResult;
import io.argos.server.metricstore.api.MetricQueryService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The hosts (docs/27 section 4, ADR-0011 C-336): {@code GET /api/v1/hosts} (search, tag and source
 * filters, sort, the latest CPU, memory, fullest disk and load of the last five minutes) and {@code
 * GET /api/v1/hosts/{entityId}} (facts, aliases, the host agent, filesystems, watched processes,
 * nginx endpoints, instances running on it). A user sees the hosts the entity catalog shows them;
 * the figures come from the metric store with the same visibility.
 */
@RestController
@RequiresRole(Role.VIEWER)
public class HostsController {

  private static final Logger LOG = LoggerFactory.getLogger(HostsController.class);

  /** Most hosts in a list. */
  public static final int MAX_LIMIT = 500;

  private static final Set<String> SORTS =
      Set.of("name", "status", "cpu", "memory", "disk", "load");
  private static final Set<String> SOURCES = Set.of("host_agent", "ec2", "java_agent");
  private static final long WARN_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);
  private static final AtomicLong LAST_WARN = new AtomicLong();

  private final EntityCatalog catalog;
  private final HostAgentTracker agents;
  private final ObjectProvider<MetricQueryService> metrics;
  private final ObjectProvider<HostSettingsService> settings;
  private final Clock clock;

  public HostsController(
      EntityCatalog catalog,
      HostAgentTracker agents,
      ObjectProvider<MetricQueryService> metrics,
      ObjectProvider<HostSettingsService> settings,
      Clock clock) {
    this.catalog = catalog;
    this.agents = agents;
    this.metrics = metrics;
    this.settings = settings;
    this.clock = clock;
  }

  /** The hosts the caller sees. */
  @GetMapping("/api/v1/hosts")
  public Envelope<HostDtos.HostList> list(
      @RequestParam(value = "q", required = false) @Nullable String q,
      @RequestParam(value = "tag", required = false) @Nullable List<String> tag,
      @RequestParam(value = "source", required = false) @Nullable String source,
      @RequestParam(value = "sort", required = false) @Nullable String sort,
      @RequestParam(value = "limit", required = false) @Nullable Integer limit) {
    ArgosPrincipal principal = principal();
    String order = sort == null || sort.isBlank() ? "name" : sort.strip().toLowerCase(Locale.ROOT);
    if (!SORTS.contains(order)) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "sort is one of " + new TreeSet<>(SORTS))
          .detail("sort", "invalid");
    }
    if (source != null && !source.isBlank() && !SOURCES.contains(source.strip())) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "source is host_agent, ec2 or java_agent")
          .detail("source", "invalid");
    }
    int max = limit == null ? 200 : limit;
    if (max < 1 || max > MAX_LIMIT) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "limit is 1 to 500")
          .detail("limit", "out_of_range");
    }
    Map<String, List<String>> tagFilters = tags(tag);
    Predicate<Long> visible = catalog.visibility(principal);
    String needle = q == null ? "" : q.strip().toLowerCase(Locale.ROOT);
    List<EntityView> hosts = new ArrayList<>();
    for (Long id : catalog.matching(EntityKind.HOST, tagFilters)) {
      if (!visible.test(id)) {
        continue;
      }
      catalog
          .find(id)
          .filter(v -> needle.isEmpty() || v.name().toLowerCase(Locale.ROOT).contains(needle))
          .ifPresent(hosts::add);
    }
    Map<Long, HostAgentView> agentViews =
        agents.findAll(hosts.stream().map(EntityView::id).toList());
    Figures f = figures(principal, null);
    Map<Long, HostSettingsView> settingsViews = settingsOf(agentViews.values());
    List<HostDtos.HostRow> rows = new ArrayList<>();
    for (EntityView v : hosts) {
      List<String> sources = sources(v, agentViews.get(v.id()));
      if (source != null && !source.isBlank() && !sources.contains(source.strip())) {
        continue;
      }
      rows.add(row(v, agentViews.get(v.id()), sources, f, settingsViews.get(v.id())));
    }
    rows.sort(comparator(order));
    boolean truncated = rows.size() > max;
    return Envelope.of(
        new HostDtos.HostList(truncated ? List.copyOf(rows.subList(0, max)) : rows, truncated));
  }

  /** One host. */
  @GetMapping("/api/v1/hosts/{entityId}")
  public Envelope<HostDtos.HostDetail> detail(@PathVariable("entityId") String entityId) {
    ArgosPrincipal principal = principal();
    long id;
    try {
      id = EntityIds.parse(entityId);
    } catch (IllegalArgumentException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("entityId", "invalid");
    }
    EntityView v =
        catalog
            .find(id)
            .filter(e -> e.kind() == EntityKind.HOST && catalog.canSee(principal, id))
            .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    HostAgentView agent = agents.find(id).orElse(null);
    Figures f = figures(principal, hostTag(v));
    HostSettingsView settingsView =
        agent == null ? null : settingsOf(List.of(agent)).get(agent.entityId());
    HostDtos.HostRow row = row(v, agent, sources(v, agent), f, settingsView);
    List<String> aliases =
        catalog
            .details(id)
            .map(d -> d.aliases().stream().map(a -> a.identityKey()).toList())
            .orElse(List.of());
    String host = hostTag(v);
    List<HostDtos.FilesystemRow> filesystems = new ArrayList<>();
    Map<String, Double> fsUtil = f.byLabel("host_filesystem_utilization", "mountpoint");
    Map<String, Double> fsInodes = f.byLabel("host_filesystem_inodes_utilization", "mountpoint");
    Map<String, Double> fsSize = f.byLabel("host_filesystem_size_bytes", "mountpoint");
    Map<String, Double> fsUsed = f.byLabel("host_filesystem_used_bytes", "mountpoint");
    Set<String> mounts = new TreeSet<>(fsUtil.keySet());
    mounts.addAll(fsSize.keySet());
    for (String m : mounts) {
      filesystems.add(
          new HostDtos.FilesystemRow(
              m, fsUtil.get(m), fsInodes.get(m), fsSize.get(m), fsUsed.get(m)));
    }
    List<HostDtos.ProcessRow> processes = new ArrayList<>();
    Map<String, Double> pCount = f.byLabel("host_process_count", "process");
    Map<String, Double> pCpu = f.byLabel("host_process_cpu_percent", "process");
    Map<String, Double> pRss = f.byLabel("host_process_memory_rss_bytes", "process");
    for (String p : new TreeSet<>(pCount.keySet())) {
      processes.add(new HostDtos.ProcessRow(p, pCount.get(p), pCpu.get(p), pRss.get(p)));
    }
    List<HostDtos.NginxRow> nginx = new ArrayList<>();
    if (agent != null) {
      Map<String, Double> up = f.byLabel("nginx_up", "nginx");
      Map<String, Double> active = f.byLabel("nginx_connections_active", "nginx");
      agent
          .nginx()
          .forEach(
              (label, seen) ->
                  nginx.add(
                      new HostDtos.NginxRow(
                          label, up.get(label), active.get(label), millis(seen))));
    }
    List<HostDtos.InstanceRef> instances = new ArrayList<>();
    Predicate<Long> visible = catalog.visibility(principal);
    for (Relation r : catalog.relations(id)) {
      if (r.relation() == RelationKind.RUNS_ON && r.toId() == id && visible.test(r.fromId())) {
        catalog
            .find(r.fromId())
            .filter(e -> e.kind() == EntityKind.INSTANCE)
            .ifPresent(
                e ->
                    instances.add(
                        new HostDtos.InstanceRef(
                            EntityIds.format(e.id()), e.name(), e.appId(), e.instanceId())));
      }
    }
    instances.sort(Comparator.comparing(HostDtos.InstanceRef::name));
    HostDtos.AgentFacts facts =
        agent == null
            ? null
            : new HostDtos.AgentFacts(
                agent.state(),
                agent.up(),
                millis(agent.firstReport()),
                millis(agent.lastReport()),
                agent.agentVersion(),
                agent.os(),
                HostSettingsService.outdated(agent.agentVersion()),
                HostAgentConfigRenderer.COLLECTOR_VERSION,
                settingsView == null ? null : HostSettingsFacts.of(settingsView));
    return Envelope.of(
        new HostDtos.HostDetail(
            row,
            aliases,
            facts,
            f.value("host_cpu_count", host),
            f.value("host_memory_total_bytes", host),
            f.value("host_swap_utilization", host),
            f.value("host_uptime_seconds", host),
            filesystems,
            processes,
            nginx,
            instances));
  }

  // --- figures ----------------------------------------------------------------------------------

  /** The latest values of the last five minutes, by host name (and a label). */
  private final class Figures {
    private final ArgosPrincipal principal;
    private final @Nullable String host;
    private final Map<String, Map<String, Double>> byHost = new HashMap<>();
    private final Map<String, Map<String, Double>> labelled = new HashMap<>();

    Figures(ArgosPrincipal principal, @Nullable String host) {
      this.principal = principal;
      this.host = host;
    }

    /** The latest value of {@code metric} per host ({@code space} across a host's series). */
    Map<String, Double> perHost(String metric, Aggregation space) {
      return byHost.computeIfAbsent(
          metric + "/" + space, k -> latest(metric, space, List.of("host"), "host"));
    }

    @Nullable Double value(String metric, String hostName) {
      return perHost(metric, Aggregation.MAX).get(hostName);
    }

    Map<String, Double> byLabel(String metric, String label) {
      return labelled.computeIfAbsent(
          metric + "/" + label, k -> latest(metric, Aggregation.MAX, List.of(label), label));
    }

    private Map<String, Double> latest(
        String metric, Aggregation space, List<String> groupBy, String key) {
      MetricQueryService q = metrics.getIfAvailable();
      Map<String, Double> out = new LinkedHashMap<>();
      if (q == null) {
        return out;
      }
      Instant to = clock.instant();
      Instant from = to.truncatedTo(ChronoUnit.MINUTES).minus(Duration.ofMinutes(5));
      Map<String, List<String>> filters = host == null ? Map.of() : Map.of("host", List.of(host));
      try {
        MetricQueryResult r =
            q.query(
                new MetricQuery(
                    metric,
                    filters,
                    Aggregation.LAST,
                    space,
                    groupBy,
                    from,
                    to,
                    Duration.ofMinutes(1)),
                principal);
        if (r == null) {
          return out;
        }
        for (MetricQueryResult.Series s : r.series()) {
          String group = s.group().get(key);
          Double last = null;
          for (Double d : s.values()) {
            if (d != null && !d.isNaN()) {
              last = d;
            }
          }
          if (group != null && last != null) {
            out.put(group, last);
          }
        }
      } catch (RuntimeException e) {
        warn(metric, e);
      }
      return out;
    }
  }

  private Figures figures(ArgosPrincipal principal, @Nullable String host) {
    return new Figures(principal, host);
  }

  /**
   * The remote collection settings of host agent hosts; empty when PostgreSQL cannot be read (the
   * host list stays usable).
   */
  private Map<Long, HostSettingsView> settingsOf(Collection<HostAgentView> views) {
    HostSettingsService s = settings.getIfAvailable();
    if (s == null || views.isEmpty()) {
      return Map.of();
    }
    Map<Long, @Nullable UUID> hosts = new LinkedHashMap<>();
    for (HostAgentView a : views) {
      hosts.put(a.entityId(), a.tokenId());
    }
    try {
      return s.views(hosts);
    } catch (DataAccessException | ApiException e) {
      long now = System.nanoTime();
      long last = LAST_WARN.get();
      if ((last == 0 || now - last >= WARN_INTERVAL_NANOS) && LAST_WARN.compareAndSet(last, now)) {
        LOG.warn(
            "The remote settings of host agents could not be read; they are shown empty: {}",
            e.getClass().getSimpleName());
      }
      return Map.of();
    }
  }

  private HostDtos.HostRow row(
      EntityView v,
      @Nullable HostAgentView agent,
      List<String> sources,
      Figures f,
      @Nullable HostSettingsView settingsView) {
    String status =
        agent == null
            ? "unknown"
            : "retired".equals(agent.state()) ? "retired" : agent.up() ? "up" : "down";
    String name = hostTag(v);
    return new HostDtos.HostRow(
        EntityIds.format(v.id()),
        v.name(),
        v.env(),
        status,
        sources,
        f.perHost("host_cpu_utilization", Aggregation.MAX).get(name),
        f.perHost("host_memory_utilization", Aggregation.MAX).get(name),
        f.perHost("host_filesystem_utilization", Aggregation.MAX).get(name),
        f.perHost("host_load_5m_per_cpu", Aggregation.MAX).get(name),
        new TreeMap<>(v.tags()),
        agent == null ? null : millis(agent.lastReport()),
        millis(v.lastSeen()),
        agent == null ? null : agent.agentVersion(),
        agent == null ? null : HostSettingsService.outdated(agent.agentVersion()),
        settingsView == null ? null : HostSettingsFacts.of(settingsView));
  }

  /** The {@code host} tag of a host entity: the key of its series in metric queries. */
  private static String hostTag(EntityView v) {
    return v.tags().getOrDefault("host", v.identityKey());
  }

  private List<String> sources(EntityView v, @Nullable HostAgentView agent) {
    List<String> out = new ArrayList<>();
    if (agent != null) {
      out.add("host_agent");
    }
    boolean ec2 =
        v.tags().containsKey("aws_instance_id")
            || v.identityKey().startsWith(HostEntityResolver.EC2_ALIAS_PREFIX)
            || catalog
                .details(v.id())
                .map(
                    d ->
                        d.aliases().stream()
                            .anyMatch(
                                a ->
                                    a.identityKey()
                                        .startsWith(HostEntityResolver.EC2_ALIAS_PREFIX)))
                .orElse(false);
    if (ec2) {
      out.add("ec2");
    }
    boolean java =
        catalog
            .details(v.id())
            .map(d -> d.sources().containsKey(EntitySources.AGENT))
            .orElse(false);
    if (java) {
      out.add("java_agent");
    }
    return out;
  }

  private static Comparator<HostDtos.HostRow> comparator(String sort) {
    Comparator<HostDtos.HostRow> byName = Comparator.comparing(HostDtos.HostRow::name);
    return switch (sort) {
      case "status" ->
          Comparator.comparingInt((HostDtos.HostRow r) -> statusRank(r.status()))
              .thenComparing(byName);
      case "cpu" -> descending(HostDtos.HostRow::cpuUtilization).thenComparing(byName);
      case "memory" -> descending(HostDtos.HostRow::memoryUtilization).thenComparing(byName);
      case "disk" -> descending(HostDtos.HostRow::diskMaxUtilization).thenComparing(byName);
      case "load" -> descending(HostDtos.HostRow::load5mPerCpu).thenComparing(byName);
      default -> byName;
    };
  }

  private static Comparator<HostDtos.HostRow> descending(
      java.util.function.Function<HostDtos.HostRow, @Nullable Double> f) {
    return Comparator.comparing(
        (HostDtos.HostRow r) -> f.apply(r), Comparator.nullsLast(Comparator.reverseOrder()));
  }

  private static int statusRank(String status) {
    return switch (status) {
      case "down" -> 0;
      case "up" -> 1;
      case "unknown" -> 2;
      default -> 3;
    };
  }

  private static Map<String, List<String>> tags(@Nullable List<String> tag) {
    Map<String, List<String>> out = new LinkedHashMap<>();
    if (tag == null) {
      return out;
    }
    if (tag.size() > 20) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "at most 20 tag filters")
          .detail("tag", "out_of_range");
    }
    for (String t : tag) {
      int colon = t == null ? -1 : t.indexOf(':');
      if (colon < 1 || colon == t.length() - 1) {
        throw new ApiException(ErrorCode.INVALID_REQUEST, "a tag filter is key:value")
            .detail("tag", "invalid");
      }
      out.computeIfAbsent(t.substring(0, colon), k -> new ArrayList<>())
          .add(t.substring(colon + 1));
    }
    return out;
  }

  private static @Nullable Instant millis(@Nullable Instant i) {
    return i == null ? null : i.truncatedTo(ChronoUnit.MILLIS);
  }

  private static ArgosPrincipal principal() {
    return ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
  }

  private static void warn(String metric, RuntimeException e) {
    long now = System.nanoTime();
    long last = LAST_WARN.get();
    if ((last == 0 || now - last >= WARN_INTERVAL_NANOS) && LAST_WARN.compareAndSet(last, now)) {
      LOG.warn(
          "A host figure query of {} failed; the figure is shown empty: {}",
          metric,
          e.getClass().getSimpleName());
    }
  }
}

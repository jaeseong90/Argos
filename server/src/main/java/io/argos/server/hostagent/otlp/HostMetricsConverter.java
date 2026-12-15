/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.otlp;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.otlp.proto.metrics.v1.Metric;
import io.argos.server.otlp.proto.metrics.v1.NumberDataPoint;
import io.argos.server.otlp.proto.metrics.v1.ResourceMetrics;
import io.argos.server.otlp.proto.metrics.v1.ScopeMetrics;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Converts the OTLP metrics of one host (hostmetrics and nginx receivers of otelcol-contrib
 * v0.166.0, the Argos host agent configuration) into the {@code host_*} and {@code nginx_*} series
 * of docs/27 section 2.2 on the host entity (ADR-0011 C-336).
 *
 * <ul>
 *   <li>Ratios become percentages (0 to 100). Cumulative sums become interval increases ({@link
 *       MetricKind#COUNTER}): the first value of a series, a reset (smaller value or a new start
 *       time) and an out-of-order value give no point, only a new baseline.
 *   <li>CPU: the per-state shares of the increase of {@code system.cpu.time} summed over the CPUs;
 *       utilization = 100 - idle. Memory used = total - available ({@code system.memory.limit},
 *       {@code system.linux.memory.available}; without them total = used + free + buffered +
 *       cached). Filesystem utilization = used / (used + free) (df's figure: the reserved blocks
 *       are not available).
 *   <li>Series labels: {@code mountpoint}, {@code fs_device}, {@code fstype}, {@code disk_device},
 *       {@code net_interface}, {@code direction}, {@code state}, {@code status}, {@code process},
 *       {@code nginx}. {@code device} and {@code interface} are reserved entity tags ({@code
 *       MetricTags.RESERVED}) and cannot be series labels.
 *   <li>Watched processes (SEC-143): a process resource counts only through its {@code
 *       argos.process} attribute (the watch-list name the agent's configuration stamps by the
 *       executable name); command lines, arguments, owners and pids are never read. Processes of
 *       one name are summed. A watched name without a process in a process report, or without a
 *       process report for {@value #PROCESS_ABSENT_SECONDS} s at a host report, gets 0.
 * </ul>
 *
 * Bounded state: the baselines of at most {@value #MAX_SERIES} series (idle for 30 minutes:
 * dropped) and of at most {@value #MAX_HOSTS} hosts.
 */
public final class HostMetricsConverter {

  /** Seconds without a process report after which a watched name is reported as 0. */
  public static final long PROCESS_ABSENT_SECONDS = 35;

  /** Most watched names per host. */
  public static final int MAX_WATCHED = 50;

  static final long MAX_SERIES = 500_000;
  static final long MAX_HOSTS = 20_000;

  /** Resource attribute: the watch-list name of a process resource. */
  public static final String PROCESS_ATTRIBUTE = "argos.process";

  /** Resource attribute: the comma-separated watch list of the agent. */
  public static final String WATCH_ATTRIBUTE = "argos.process.watch";

  /** Resource attribute: the {@code host:port} of an nginx stub_status scrape. */
  public static final String NGINX_ATTRIBUTE = "argos.nginx";

  /** A watched process name (label value). */
  public static final Pattern PROCESS_NAME = Pattern.compile("[A-Za-z0-9._-]{1,64}");

  /** An nginx label value ({@code host:port}). */
  public static final Pattern NGINX_LABEL = Pattern.compile("[A-Za-z0-9._\\-\\[\\]:]{1,128}");

  /**
   * File system types never stored (pseudo file systems and, ADR-0011 C-341 (5), read-only images:
   * a mounted ISO, squashfs or erofs image is always full and would fire the disk templates). The
   * template excludes the same types in the collector; this list also guards an older or edited
   * configuration.
   */
  private static final Set<String> SKIPPED_FS_TYPES =
      Set.of(
          "tmpfs",
          "devtmpfs",
          "overlay",
          "squashfs",
          "iso9660",
          "udf",
          "erofs",
          "cramfs",
          "efivarfs",
          "proc",
          "sysfs",
          "cgroup",
          "cgroup2",
          "autofs",
          "nsfs",
          "tracefs",
          "debugfs",
          "securityfs",
          "pstore",
          "bpf",
          "configfs",
          "fusectl",
          "mqueue",
          "hugetlbfs",
          "rpc_pipefs",
          "binfmt_misc",
          "devpts",
          "ramfs");

  /** Whether points of a file system of {@code type} are never stored. */
  public static boolean skippedFileSystem(String type) {
    return SKIPPED_FS_TYPES.contains(type);
  }

  private static final Map<String, String> CPU_STATES =
      Map.of(
          "user", "user",
          "system", "system",
          "wait", "iowait",
          "iowait", "iowait",
          "steal", "steal",
          "interrupt", "irq",
          "irq", "irq",
          "softirq", "softirq",
          "nice", "nice",
          "idle", "idle");

  private final Cache<SeriesKey, Cumulative> baselines =
      Caffeine.newBuilder()
          .maximumSize(MAX_SERIES)
          .expireAfterAccess(Duration.ofMinutes(30))
          .build();
  private final Cache<Long, HostState> hosts =
      Caffeine.newBuilder().maximumSize(MAX_HOSTS).expireAfterAccess(Duration.ofHours(6)).build();

  /** The baseline of one cumulative series. */
  private record Cumulative(long startNanos, long timeNanos, double value) {}

  private record SeriesKey(long entityId, String name, Map<String, String> labels) {}

  /** An increase and the seconds it took. */
  record Delta(double value, double seconds) {}

  /** What the converter keeps of a host between reports. */
  private static final class HostState {
    final Instant firstSeen;
    volatile double cpuCount = Double.NaN;
    final Map<String, Instant> processSeen = new ConcurrentHashMap<>();

    HostState(Instant firstSeen) {
      this.firstSeen = firstSeen;
    }
  }

  /**
   * The points of one report of one host.
   *
   * @param points the series values
   * @param nginx the nginx labels ({@code host:port}) with points in this report
   */
  public record Converted(List<MetricPoint> points, Set<String> nginx) {}

  /**
   * Converts the resources of one host.
   *
   * @param entityId the host entity
   * @param resources the resource metrics whose {@code host.name} is this host
   * @param now the server time (points with a time outside the last 10 minutes or more than one
   *     minute ahead are written at it)
   */
  public Converted convert(long entityId, List<ResourceMetrics> resources, Instant now) {
    HostState host = hosts.get(entityId, id -> new HostState(now));
    List<MetricPoint> out = new ArrayList<>();
    Set<String> nginx = new LinkedHashSet<>();
    Set<String> watched = new LinkedHashSet<>();
    boolean hostReport = false;
    boolean processReport = false;
    Map<String, double[]> processes = new TreeMap<>();
    Instant processTime = null;
    for (ResourceMetrics rm : resources) {
      List<io.argos.server.otlp.proto.common.v1.KeyValue> attrs =
          rm.getResource().getAttributesList();
      String watch = Otlp.attribute(attrs, WATCH_ATTRIBUTE);
      if (watch != null) {
        for (String w : watch.split(",", -1)) {
          String name = w.strip();
          if (PROCESS_NAME.matcher(name).matches() && watched.size() < MAX_WATCHED) {
            watched.add(name);
          }
        }
      }
      String nginxLabel = Otlp.attribute(attrs, NGINX_ATTRIBUTE);
      if (nginxLabel != null) {
        if (NGINX_LABEL.matcher(nginxLabel).matches()) {
          if (nginx(entityId, nginxLabel, rm, now, out)) {
            nginx.add(nginxLabel);
          }
        }
        continue;
      }
      if (hasProcessMetrics(rm)) {
        processReport = true;
        String name = Otlp.attribute(attrs, PROCESS_ATTRIBUTE);
        if (name == null || !PROCESS_NAME.matcher(name).matches()) {
          continue;
        }
        double[] sums = processes.computeIfAbsent(name, k -> new double[] {0, Double.NaN, 0});
        sums[0]++;
        for (ScopeMetrics sm : rm.getScopeMetricsList()) {
          for (Metric m : sm.getMetricsList()) {
            for (NumberDataPoint p : Otlp.numbers(m)) {
              double v = Otlp.value(p);
              if (!Double.isFinite(v)) {
                continue;
              }
              processTime = later(processTime, time(p, now));
              switch (m.getName()) {
                case "process.cpu.utilization" ->
                    sums[1] = (Double.isNaN(sums[1]) ? 0 : sums[1]) + v * 100;
                case "process.memory.usage" -> sums[2] += v;
                default -> {
                  // other process metrics are not kept
                }
              }
            }
          }
        }
        continue;
      }
      hostReport |= system(entityId, host, rm, now, out);
    }
    if (processReport) {
      Instant at = processTime == null ? now : processTime;
      for (Map.Entry<String, double[]> e : processes.entrySet()) {
        if (!watched.isEmpty() && !watched.contains(e.getKey())) {
          continue;
        }
        host.processSeen.put(e.getKey(), now);
        processPoints(entityId, e.getKey(), e.getValue(), at, out);
      }
      for (String name : watched) {
        if (!processes.containsKey(name)) {
          processPoints(entityId, name, new double[] {0, 0, 0}, at, out);
        }
      }
    } else if (hostReport && !watched.isEmpty()) {
      boolean settled = !host.firstSeen.plusSeconds(PROCESS_ABSENT_SECONDS).isAfter(now);
      for (String name : watched) {
        Instant seen = host.processSeen.get(name);
        boolean absent =
            seen == null ? settled : !seen.plusSeconds(PROCESS_ABSENT_SECONDS).isAfter(now);
        if (absent) {
          processPoints(entityId, name, new double[] {0, 0, 0}, now, out);
        }
      }
    }
    if (host.processSeen.size() > MAX_WATCHED * 2) {
      host.processSeen.keySet().retainAll(watched);
    }
    return new Converted(out, nginx);
  }

  private static void processPoints(
      long entityId, String name, double[] sums, Instant at, List<MetricPoint> out) {
    Map<String, String> labels = Map.of("process", name);
    out.add(gauge(entityId, "host_process_count", labels, "1", at, sums[0]));
    if (!Double.isNaN(sums[1])) {
      out.add(gauge(entityId, "host_process_cpu_percent", labels, "percent", at, sums[1]));
    }
    out.add(gauge(entityId, "host_process_memory_rss_bytes", labels, "bytes", at, sums[2]));
  }

  private static boolean hasProcessMetrics(ResourceMetrics rm) {
    for (ScopeMetrics sm : rm.getScopeMetricsList()) {
      for (Metric m : sm.getMetricsList()) {
        if (m.getName().startsWith("process.")) {
          return true;
        }
      }
    }
    return false;
  }

  // --- system (hostmetrics) ---------------------------------------------------------------------

  /** Converts a resource of the host pipeline; true when it held host metrics. */
  private boolean system(
      long entityId, HostState host, ResourceMetrics rm, Instant now, List<MetricPoint> out) {
    boolean any = false;
    Map<String, Double> cpuTime = new HashMap<>();
    long cpuStart = 0;
    long cpuTimeNanos = 0;
    Set<String> cpus = new LinkedHashSet<>();
    Instant cpuAt = null;
    Map<String, Double> memory = new HashMap<>();
    Double memoryLimit = null;
    Double memoryAvailable = null;
    Instant memoryAt = null;
    Map<String, Double> paging = new HashMap<>();
    Instant pagingAt = null;
    Map<List<String>, Map<String, Double>> fsUsage = new LinkedHashMap<>();
    Map<List<String>, Map<String, Double>> fsInodes = new LinkedHashMap<>();
    Instant fsAt = null;
    Map<String, Double> tcp = new TreeMap<>();
    Instant tcpAt = null;
    Double load5 = null;
    Instant loadAt = null;
    for (ScopeMetrics sm : rm.getScopeMetricsList()) {
      for (Metric m : sm.getMetricsList()) {
        String name = m.getName();
        if (!name.startsWith("system.")) {
          continue;
        }
        any = true;
        boolean delta = Otlp.isDelta(m);
        for (NumberDataPoint p : Otlp.numbers(m)) {
          double v = Otlp.value(p);
          if (!Double.isFinite(v)) {
            continue;
          }
          Instant at = time(p, now);
          var attrs = p.getAttributesList();
          switch (name) {
            case "system.cpu.time" -> {
              String state = Otlp.attribute(attrs, "state");
              if (state == null) {
                continue;
              }
              String cpu = Otlp.attribute(attrs, "cpu");
              if (cpu != null) {
                cpus.add(cpu);
              }
              cpuTime.merge(state.toLowerCase(Locale.ROOT), v, Double::sum);
              cpuStart = Math.max(cpuStart, p.getStartTimeUnixNano());
              cpuTimeNanos = Math.max(cpuTimeNanos, p.getTimeUnixNano());
              cpuAt = later(cpuAt, at);
            }
            case "system.cpu.logical.count" -> {
              host.cpuCount = v;
              out.add(gauge(entityId, "host_cpu_count", Map.of(), "1", at, v));
            }
            case "system.cpu.load_average.1m" ->
                out.add(gauge(entityId, "host_load_1m", Map.of(), "1", at, v));
            case "system.cpu.load_average.5m" -> {
              out.add(gauge(entityId, "host_load_5m", Map.of(), "1", at, v));
              load5 = v;
              loadAt = at;
            }
            case "system.cpu.load_average.15m" ->
                out.add(gauge(entityId, "host_load_15m", Map.of(), "1", at, v));
            case "system.memory.usage" -> {
              String state = Otlp.attribute(attrs, "state");
              if (state != null) {
                memory.merge(state, v, Double::sum);
                memoryAt = later(memoryAt, at);
              }
            }
            case "system.memory.limit" -> {
              memoryLimit = v;
              memoryAt = later(memoryAt, at);
            }
            case "system.linux.memory.available" -> {
              memoryAvailable = v;
              memoryAt = later(memoryAt, at);
            }
            case "system.paging.usage" -> {
              String state = Otlp.attribute(attrs, "state");
              if (state != null) {
                paging.merge(state, v, Double::sum);
                pagingAt = later(pagingAt, at);
              }
            }
            case "system.filesystem.usage", "system.filesystem.inodes.usage" -> {
              String mount = Otlp.attribute(attrs, "mountpoint");
              String state = Otlp.attribute(attrs, "state");
              String type = Otlp.attribute(attrs, "type");
              if (mount == null
                  || state == null
                  || (type != null && SKIPPED_FS_TYPES.contains(type))) {
                continue;
              }
              List<String> key = List.of(mount, nz(Otlp.attribute(attrs, "device")), nz(type));
              (name.equals("system.filesystem.usage") ? fsUsage : fsInodes)
                  .computeIfAbsent(key, k -> new HashMap<>())
                  .merge(state, v, Double::sum);
              fsAt = later(fsAt, at);
            }
            case "system.disk.io", "system.disk.operations" -> {
              String device = Otlp.attribute(attrs, "device");
              String direction = Otlp.attribute(attrs, "direction");
              if (device == null || direction == null) {
                continue;
              }
              String metric =
                  name.equals("system.disk.io")
                      ? ("read".equals(direction)
                          ? "host_disk_read_bytes"
                          : "host_disk_write_bytes")
                      : ("read".equals(direction) ? "host_disk_read_ops" : "host_disk_write_ops");
              counter(
                  entityId,
                  metric,
                  Map.of("disk_device", device),
                  name.equals("system.disk.io") ? "bytes" : "1",
                  p,
                  v,
                  delta,
                  at,
                  out);
            }
            case "system.disk.io_time" -> {
              String device = Otlp.attribute(attrs, "device");
              if (device == null) {
                continue;
              }
              Delta d = delta(entityId, "disk_io_time", Map.of("disk_device", device), p, v, delta);
              if (d != null && d.seconds() > 0) {
                double busy = Math.max(0, Math.min(100, d.value() / d.seconds() * 100));
                out.add(
                    gauge(
                        entityId,
                        "host_disk_busy_percent",
                        Map.of("disk_device", device),
                        "percent",
                        at,
                        busy));
              }
            }
            case "system.network.io", "system.network.errors", "system.network.dropped" -> {
              String device = Otlp.attribute(attrs, "device");
              String direction = Otlp.attribute(attrs, "direction");
              if (device == null || direction == null || "lo".equals(device)) {
                continue;
              }
              if (name.equals("system.network.io")) {
                String metric =
                    "receive".equals(direction)
                        ? "host_network_receive_bytes"
                        : "host_network_transmit_bytes";
                counter(
                    entityId,
                    metric,
                    Map.of("net_interface", device),
                    "bytes",
                    p,
                    v,
                    delta,
                    at,
                    out);
              } else {
                String metric =
                    name.equals("system.network.errors")
                        ? "host_network_errors"
                        : "host_network_dropped";
                counter(
                    entityId,
                    metric,
                    Map.of("net_interface", device, "direction", direction),
                    "1",
                    p,
                    v,
                    delta,
                    at,
                    out);
              }
            }
            case "system.network.connections" -> {
              String protocol = Otlp.attribute(attrs, "protocol");
              String state = Otlp.attribute(attrs, "state");
              if (state != null && (protocol == null || "tcp".equals(protocol))) {
                tcp.merge(state.toLowerCase(Locale.ROOT), v, Double::sum);
                tcpAt = later(tcpAt, at);
              }
            }
            case "system.processes.count" -> {
              String status = Otlp.attribute(attrs, "status");
              if (status != null) {
                out.add(
                    gauge(
                        entityId,
                        "host_processes",
                        Map.of("status", status.toLowerCase(Locale.ROOT)),
                        "1",
                        at,
                        v));
              }
            }
            case "system.uptime" ->
                out.add(gauge(entityId, "host_uptime_seconds", Map.of(), "s", at, v));
            default -> {
              // other hostmetrics series are not kept (docs/27 section 2.2 lists the kept ones)
            }
          }
        }
      }
    }
    if (!cpuTime.isEmpty()) {
      cpu(entityId, host, cpuTime, cpus, cpuStart, cpuTimeNanos, cpuAt, out);
    }
    if (load5 != null && host.cpuCount > 0) {
      out.add(
          gauge(entityId, "host_load_5m_per_cpu", Map.of(), "1", loadAt, load5 / host.cpuCount));
    }
    if (!memory.isEmpty() || memoryLimit != null) {
      memory(entityId, memory, memoryLimit, memoryAvailable, memoryAt, out);
    }
    if (!paging.isEmpty()) {
      double used = paging.getOrDefault("used", 0.0);
      double total = 0;
      for (double v : paging.values()) {
        total += v;
      }
      out.add(gauge(entityId, "host_swap_used_bytes", Map.of(), "bytes", pagingAt, used));
      out.add(
          gauge(
              entityId,
              "host_swap_utilization",
              Map.of(),
              "percent",
              pagingAt,
              total > 0 ? used / total * 100 : 0));
    }
    filesystems(entityId, fsUsage, fsInodes, fsAt, out);
    for (Map.Entry<String, Double> e : tcp.entrySet()) {
      out.add(
          gauge(
              entityId,
              "host_tcp_connections",
              Map.of("state", e.getKey()),
              "1",
              tcpAt,
              e.getValue()));
    }
    return any;
  }

  private void cpu(
      long entityId,
      HostState host,
      Map<String, Double> cpuTime,
      Set<String> cpus,
      long start,
      long timeNanos,
      Instant at,
      List<MetricPoint> out) {
    if (Double.isNaN(host.cpuCount) && !cpus.isEmpty()) {
      host.cpuCount = cpus.size();
      out.add(gauge(entityId, "host_cpu_count", Map.of(), "1", at, cpus.size()));
    }
    Map<String, Double> deltas = new TreeMap<>();
    boolean complete = true;
    for (Map.Entry<String, Double> e : cpuTime.entrySet()) {
      Delta d =
          delta(entityId, "cpu_time", Map.of("state", e.getKey()), start, timeNanos, e.getValue());
      if (d == null) {
        complete = false;
        continue;
      }
      String state = CPU_STATES.getOrDefault(e.getKey(), e.getKey());
      deltas.merge(state, Math.max(0, d.value()), Double::sum);
    }
    double total = 0;
    for (double d : deltas.values()) {
      total += d;
    }
    if (!complete || total <= 0) {
      return;
    }
    for (Map.Entry<String, Double> e : deltas.entrySet()) {
      out.add(
          gauge(
              entityId,
              "host_cpu_state_percent",
              Map.of("state", e.getKey()),
              "percent",
              at,
              e.getValue() / total * 100));
    }
    double idle = deltas.getOrDefault("idle", 0.0);
    out.add(
        gauge(
            entityId,
            "host_cpu_utilization",
            Map.of(),
            "percent",
            at,
            Math.max(0, Math.min(100, 100 - idle / total * 100))));
  }

  private static void memory(
      long entityId,
      Map<String, Double> states,
      @Nullable Double limit,
      @Nullable Double available,
      Instant at,
      List<MetricPoint> out) {
    double free = states.getOrDefault("free", 0.0);
    double buffered = states.getOrDefault("buffered", 0.0);
    double cached = states.getOrDefault("cached", 0.0);
    double used = states.getOrDefault("used", 0.0);
    double total = limit != null && limit > 0 ? limit : used + free + buffered + cached;
    double avail = available != null ? available : free + buffered + cached;
    if (total <= 0) {
      return;
    }
    avail = Math.max(0, Math.min(total, avail));
    double usedBytes = total - avail;
    out.add(gauge(entityId, "host_memory_total_bytes", Map.of(), "bytes", at, total));
    out.add(gauge(entityId, "host_memory_available_bytes", Map.of(), "bytes", at, avail));
    out.add(gauge(entityId, "host_memory_used_bytes", Map.of(), "bytes", at, usedBytes));
    out.add(
        gauge(
            entityId, "host_memory_utilization", Map.of(), "percent", at, usedBytes / total * 100));
  }

  private static void filesystems(
      long entityId,
      Map<List<String>, Map<String, Double>> usage,
      Map<List<String>, Map<String, Double>> inodes,
      Instant at,
      List<MetricPoint> out) {
    Set<String> mounts = new LinkedHashSet<>();
    for (Map.Entry<List<String>, Map<String, Double>> e : usage.entrySet()) {
      String mount = e.getKey().get(0);
      if (!mounts.add(mount)) {
        continue;
      }
      double used = e.getValue().getOrDefault("used", 0.0);
      double free = e.getValue().getOrDefault("free", 0.0);
      double reserved = e.getValue().getOrDefault("reserved", 0.0);
      Map<String, String> labels = new TreeMap<>();
      labels.put("mountpoint", mount);
      if (!e.getKey().get(1).isEmpty()) {
        labels.put("fs_device", e.getKey().get(1));
      }
      if (!e.getKey().get(2).isEmpty()) {
        labels.put("fstype", e.getKey().get(2));
      }
      out.add(
          gauge(
              entityId, "host_filesystem_size_bytes", labels, "bytes", at, used + free + reserved));
      out.add(gauge(entityId, "host_filesystem_used_bytes", labels, "bytes", at, used));
      if (used + free > 0) {
        out.add(
            gauge(
                entityId,
                "host_filesystem_utilization",
                Map.of("mountpoint", mount),
                "percent",
                at,
                used / (used + free) * 100));
      }
    }
    Set<String> inodeMounts = new LinkedHashSet<>();
    for (Map.Entry<List<String>, Map<String, Double>> e : inodes.entrySet()) {
      String mount = e.getKey().get(0);
      if (!inodeMounts.add(mount)) {
        continue;
      }
      double used = e.getValue().getOrDefault("used", 0.0);
      double free = e.getValue().getOrDefault("free", 0.0);
      if (used + free > 0) {
        out.add(
            gauge(
                entityId,
                "host_filesystem_inodes_utilization",
                Map.of("mountpoint", mount),
                "percent",
                at,
                used / (used + free) * 100));
      }
    }
  }

  // --- nginx ------------------------------------------------------------------------------------

  /** Converts a resource of an nginx pipeline; true when it held nginx metrics. */
  private boolean nginx(
      long entityId, String label, ResourceMetrics rm, Instant now, List<MetricPoint> out) {
    boolean any = false;
    Map<String, String> labels = Map.of("nginx", label);
    Delta accepted = null;
    Delta handled = null;
    Instant at = null;
    for (ScopeMetrics sm : rm.getScopeMetricsList()) {
      for (Metric m : sm.getMetricsList()) {
        String name = m.getName();
        if (!name.startsWith("nginx.")) {
          continue;
        }
        any = true;
        boolean delta = Otlp.isDelta(m);
        for (NumberDataPoint p : Otlp.numbers(m)) {
          double v = Otlp.value(p);
          if (!Double.isFinite(v)) {
            continue;
          }
          Instant t = time(p, now);
          at = later(at, t);
          switch (name) {
            case "nginx.connections_current" -> {
              String state = Otlp.attribute(p.getAttributesList(), "state");
              if (state != null
                  && Set.of("active", "reading", "writing", "waiting").contains(state)) {
                out.add(gauge(entityId, "nginx_connections_" + state, labels, "1", t, v));
              }
            }
            case "nginx.requests" ->
                counter(entityId, "nginx_requests", labels, "1", p, v, delta, t, out);
            case "nginx.connections_accepted" -> {
              accepted = delta(entityId, "nginx_connections_accepted", labels, p, v, delta);
              if (accepted != null) {
                out.add(
                    counterPoint(entityId, "nginx_connections_accepted", labels, "1", t, accepted));
              }
            }
            case "nginx.connections_handled" -> {
              handled = delta(entityId, "nginx_connections_handled", labels, p, v, delta);
              if (handled != null) {
                out.add(
                    counterPoint(entityId, "nginx_connections_handled", labels, "1", t, handled));
              }
            }
            default -> {
              // other nginx series are not kept
            }
          }
        }
      }
    }
    if (accepted != null && handled != null) {
      out.add(
          new MetricPoint(
              entityId,
              "nginx_connections_dropped",
              labels,
              MetricKind.COUNTER,
              "1",
              at,
              Math.max(0, accepted.value() - handled.value())));
    }
    return any;
  }

  // --- helpers ----------------------------------------------------------------------------------

  private void counter(
      long entityId,
      String name,
      Map<String, String> labels,
      String unit,
      NumberDataPoint p,
      double v,
      boolean isDelta,
      Instant at,
      List<MetricPoint> out) {
    Delta d = delta(entityId, name, labels, p, v, isDelta);
    if (d != null) {
      out.add(counterPoint(entityId, name, labels, unit, at, d));
    }
  }

  private static MetricPoint counterPoint(
      long entityId, String name, Map<String, String> labels, String unit, Instant at, Delta d) {
    return new MetricPoint(
        entityId, name, labels, MetricKind.COUNTER, unit, at, Math.max(0, d.value()));
  }

  private @Nullable Delta delta(
      long entityId,
      String name,
      Map<String, String> labels,
      NumberDataPoint p,
      double v,
      boolean isDelta) {
    if (isDelta) {
      long start = p.getStartTimeUnixNano();
      long end = p.getTimeUnixNano();
      double seconds = start > 0 && end > start ? (end - start) / 1e9 : 0;
      return new Delta(v, seconds);
    }
    return delta(entityId, name, labels, p.getStartTimeUnixNano(), p.getTimeUnixNano(), v);
  }

  /**
   * The increase of a cumulative series since its baseline, or null for a first value, a reset or
   * an out-of-order value (each of which only sets the baseline, out-of-order values excepted).
   */
  @Nullable Delta delta(
      long entityId, String name, Map<String, String> labels, long start, long time, double v) {
    SeriesKey key = new SeriesKey(entityId, name, labels);
    Delta[] result = {null};
    baselines
        .asMap()
        .compute(
            key,
            (k, prev) -> {
              if (prev == null) {
                return new Cumulative(start, time, v);
              }
              if (time <= prev.timeNanos()) {
                return prev;
              }
              boolean reset = v < prev.value() || (start != 0 && start != prev.startNanos());
              if (!reset) {
                result[0] = new Delta(v - prev.value(), (time - prev.timeNanos()) / 1e9);
              }
              return new Cumulative(start, time, v);
            });
    return result[0];
  }

  private static MetricPoint gauge(
      long entityId, String name, Map<String, String> labels, String unit, Instant at, double v) {
    return new MetricPoint(entityId, name, labels, MetricKind.GAUGE, unit, at, v);
  }

  /** The time of a data point, the server time when missing or outside the accepted range. */
  static Instant time(NumberDataPoint p, Instant now) {
    long nanos = p.getTimeUnixNano();
    if (nanos <= 0) {
      return now;
    }
    Instant t = Instant.ofEpochSecond(nanos / 1_000_000_000L, nanos % 1_000_000_000L);
    if (t.isBefore(now.minus(Duration.ofMinutes(10))) || t.isAfter(now.plusSeconds(60))) {
      return now;
    }
    return t;
  }

  private static Instant later(@Nullable Instant a, Instant b) {
    return a == null || b.isAfter(a) ? b : a;
  }

  private static String nz(@Nullable String s) {
    return s == null ? "" : s;
  }
}

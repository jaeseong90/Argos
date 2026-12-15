/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.otlp;

import io.argos.server.hostagent.HostProcessRow;
import io.argos.server.otlp.proto.common.v1.KeyValue;
import io.argos.server.otlp.proto.metrics.v1.Metric;
import io.argos.server.otlp.proto.metrics.v1.NumberDataPoint;
import io.argos.server.otlp.proto.metrics.v1.ResourceMetrics;
import io.argos.server.otlp.proto.metrics.v1.ScopeMetrics;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * The top processes of a host (docs/27 section 3.3.12, ADR-0011 C-343 (1)): the resources of the
 * host agent's {@code top} pipeline, one per process of a scrape, become {@code host_processes}
 * rows. The processes of one executable name are added up (count, CPU percent of one core summed
 * over the CPU states, resident memory); of those, the top n names by CPU and the top n by memory
 * of the scrape are kept (their union, at most 2n rows a scrape). n is the resource attribute
 * {@value #LIMIT_ATTRIBUTE} (1 to {@value #MAX_LIMIT}, the host's {@code --top-processes}) or
 * {@value #DEFAULT_LIMIT}.
 *
 * <p>Only {@code process.executable.name} (the kernel's short name of the executable) is read, or,
 * when absent, the base name of {@code process.command} up to its first blank (so a process that
 * rewrote its title into arguments gives its first word only). The pid, parent pid, command line,
 * executable path and owner the collector may send are never read or stored (SEC-143).
 */
public final class TopProcesses {

  /** Resource attribute: how many names of each ranking to keep. */
  public static final String LIMIT_ATTRIBUTE = "argos.top.limit";

  /** The names of each ranking kept when the agent does not say. */
  public static final int DEFAULT_LIMIT = 20;

  /** The most names of each ranking (the host's {@code --top-processes} at most). */
  public static final int MAX_LIMIT = 50;

  /** The longest stored name. */
  public static final int MAX_NAME_CHARS = 128;

  static final String CPU = "process.cpu.utilization";
  static final String MEMORY = "process.memory.usage";

  private TopProcesses() {}

  /**
   * The rows of one report.
   *
   * @param rows the rows to store
   * @param unnamed process resources without a usable name (dropped)
   */
  public record Result(List<HostProcessRow> rows, int unnamed) {}

  private static final class Sum {
    int processes;
    double cpu = Double.NaN;
    double rss;
  }

  /**
   * Converts the {@code top} resources of one host report.
   *
   * @param now the server time (a point time outside the last 10 minutes or more than a minute
   *     ahead is taken as now)
   */
  public static Result convert(long entityId, List<ResourceMetrics> resources, Instant now) {
    // scrape second -> name -> sum: one report may carry two scrapes when the exporter queued.
    Map<Instant, Map<String, Sum>> scrapes = new TreeMap<>();
    int limit = DEFAULT_LIMIT;
    int unnamed = 0;
    for (ResourceMetrics rm : resources) {
      List<KeyValue> attrs = rm.getResource().getAttributesList();
      limit = limit(Otlp.attribute(attrs, LIMIT_ATTRIBUTE), limit);
      String name = name(attrs);
      if (name == null) {
        unnamed++;
        continue;
      }
      Instant at = null;
      double cpu = Double.NaN;
      double rss = 0;
      boolean any = false;
      for (ScopeMetrics sm : rm.getScopeMetricsList()) {
        for (Metric m : sm.getMetricsList()) {
          boolean isCpu = m.getName().equals(CPU);
          if (!isCpu && !m.getName().equals(MEMORY)) {
            continue;
          }
          for (NumberDataPoint p : Otlp.numbers(m)) {
            double v = Otlp.value(p);
            if (!Double.isFinite(v) || v < 0) {
              continue;
            }
            any = true;
            Instant t = HostMetricsConverter.time(p, now);
            at = at == null || t.isAfter(at) ? t : at;
            if (isCpu) {
              cpu = (Double.isNaN(cpu) ? 0 : cpu) + v * 100;
            } else {
              rss += v;
            }
          }
        }
      }
      if (!any) {
        continue;
      }
      Sum s =
          scrapes
              .computeIfAbsent(at.truncatedTo(ChronoUnit.SECONDS), k -> new HashMap<>())
              .computeIfAbsent(name, k -> new Sum());
      s.processes++;
      if (!Double.isNaN(cpu)) {
        s.cpu = (Double.isNaN(s.cpu) ? 0 : s.cpu) + cpu;
      }
      s.rss += rss;
    }
    List<HostProcessRow> rows = new ArrayList<>();
    for (Map.Entry<Instant, Map<String, Sum>> scrape : scrapes.entrySet()) {
      rows.addAll(top(entityId, scrape.getKey(), scrape.getValue(), limit));
    }
    return new Result(rows, unnamed);
  }

  /** The union of the top {@code limit} names by CPU and by memory of one scrape. */
  private static List<HostProcessRow> top(
      long entityId, Instant ts, Map<String, Sum> sums, int limit) {
    List<Map.Entry<String, Sum>> all = new ArrayList<>(sums.entrySet());
    Comparator<Map.Entry<String, Sum>> byName = Map.Entry.comparingByKey();
    all.sort(
        Comparator.comparingDouble((Map.Entry<String, Sum> e) -> cpuRank(e.getValue()))
            .reversed()
            .thenComparing(byName));
    Set<String> keep = new LinkedHashSet<>();
    for (int i = 0; i < Math.min(limit, all.size()); i++) {
      keep.add(all.get(i).getKey());
    }
    all.sort(
        Comparator.comparingDouble((Map.Entry<String, Sum> e) -> e.getValue().rss)
            .reversed()
            .thenComparing(byName));
    for (int i = 0; i < Math.min(limit, all.size()); i++) {
      keep.add(all.get(i).getKey());
    }
    List<HostProcessRow> out = new ArrayList<>(keep.size());
    for (String name : keep) {
      Sum s = sums.get(name);
      out.add(
          new HostProcessRow(
              ts,
              entityId,
              name,
              s.processes,
              s.cpu,
              (long) Math.min((double) Long.MAX_VALUE, Math.max(0, s.rss))));
    }
    return out;
  }

  private static double cpuRank(Sum s) {
    return Double.isNaN(s.cpu) ? -1 : s.cpu;
  }

  /** The limit an agent asks for, or {@code current} when it says nothing valid. */
  static int limit(@Nullable String value, int current) {
    if (value == null) {
      return current;
    }
    try {
      int n = Integer.parseInt(value.strip());
      return n >= 1 && n <= MAX_LIMIT ? n : current;
    } catch (NumberFormatException e) {
      return current;
    }
  }

  /**
   * The name of a process resource: {@code process.executable.name}, else the base name of {@code
   * process.command} up to its first blank; control characters dropped, at most {@value
   * #MAX_NAME_CHARS} characters; null when nothing is left.
   */
  static @Nullable String name(List<KeyValue> attributes) {
    String name = clean(Otlp.attribute(attributes, "process.executable.name"));
    if (name != null) {
      return name;
    }
    String command = Otlp.attribute(attributes, "process.command");
    if (command == null) {
      return null;
    }
    String first = command.strip();
    int blank = indexOfBlank(first);
    if (blank >= 0) {
      first = first.substring(0, blank);
    }
    int slash = first.lastIndexOf('/');
    if (slash >= 0) {
      first = first.substring(slash + 1);
    }
    return clean(first);
  }

  private static int indexOfBlank(String s) {
    for (int i = 0; i < s.length(); i++) {
      if (Character.isWhitespace(s.charAt(i))) {
        return i;
      }
    }
    return -1;
  }

  private static @Nullable String clean(@Nullable String s) {
    if (s == null) {
      return null;
    }
    StringBuilder b = new StringBuilder(Math.min(s.length(), MAX_NAME_CHARS));
    for (int i = 0; i < s.length() && b.length() < MAX_NAME_CHARS; i++) {
      char c = s.charAt(i);
      if (!Character.isISOControl(c)) {
        b.append(c);
      }
    }
    if (b.length() > 0 && Character.isHighSurrogate(b.charAt(b.length() - 1))) {
      b.setLength(b.length() - 1);
    }
    String out = b.toString().strip();
    return out.isEmpty() ? null : out;
  }
}

/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws.account;

import io.argos.server.integrations.aws.account.AwsAccount.ExtraMetric;
import io.argos.server.integrations.aws.account.AwsAccountGateway.ListedMetric;
import io.argos.server.metricstore.api.MetricTags;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * Which CloudWatch series of a {@code ListMetrics} search an account connection polls (ADR-0011
 * C-347, docs/27 section 3.1 items 8.4 and 8.5); shared by the runner and the discovery of a save
 * or a test, so that the estimate counts what the runner will request.
 */
public final class AwsMetricDiscovery {

  /** The instance dimension of EC2 and CloudWatch agent metrics. */
  public static final String INSTANCE_ID = "InstanceId";

  /** CloudWatch agent disk paths per instance and metric at most. */
  public static final int MAX_PATHS = 16;

  /**
   * One CloudWatch agent metric.
   *
   * @param cloudWatchName the agent's metric name
   * @param storedName the stored metric name
   * @param stat the statistic requested
   * @param perPath whether the series is per disk path (label {@code path})
   * @param unit the stored unit ({@code percent}, or {@code 1} for a count)
   */
  public record AgentMetric(
      String cloudWatchName, String storedName, String stat, boolean perPath, String unit) {}

  /**
   * The CloudWatch agent metrics, in request order. The agent has no inode percentage (its disk
   * measurements are free, used and total counts), so the free inode count is read.
   */
  public static final List<AgentMetric> AGENT_METRICS =
      List.of(
          new AgentMetric(
              "mem_used_percent", "aws_ec2_mem_used_percent", "Average", false, "percent"),
          new AgentMetric(
              "swap_used_percent", "aws_ec2_swap_used_percent", "Average", false, "percent"),
          new AgentMetric(
              "disk_used_percent", "aws_ec2_disk_used_percent", "Maximum", true, "percent"),
          new AgentMetric("disk_inodes_free", "aws_ec2_disk_inodes_free", "Minimum", true, "1"));

  /**
   * One CloudWatch agent series to poll.
   *
   * @param metric the agent metric
   * @param instanceId the instance it belongs to
   * @param dimensions every dimension of the series (the query)
   * @param labels {@code path} of a disk metric, else none
   */
  public record AgentSeries(
      AgentMetric metric,
      String instanceId,
      Map<String, String> dimensions,
      Map<String, String> labels) {}

  /**
   * The CloudWatch agent series of the known instances.
   *
   * @param series what is polled
   * @param withoutInstanceId agent series found without an {@code InstanceId} dimension
   * @param found agent series found
   */
  public record AgentFound(List<AgentSeries> series, int withoutInstanceId, int found) {}

  /**
   * One extra metric series to poll.
   *
   * @param index the entry's index in the account settings
   * @param entry the entry
   * @param dimensions every dimension of the series (the query)
   * @param instanceId the {@code InstanceId} dimension's value, or null
   * @param resource the resource dimension's value, or null
   * @param labels the other dimensions as labels
   */
  public record ExtraSeries(
      int index,
      ExtraMetric entry,
      Map<String, String> dimensions,
      @Nullable String instanceId,
      @Nullable String resource,
      Map<String, String> labels) {

    /** A stable key of the series within its entry. */
    public String key() {
      return index + "/" + new TreeMap<>(dimensions);
    }
  }

  /**
   * The series of one extra metric entry.
   *
   * @param series what is polled (at most {@link AwsExtraMetrics#MAX_SERIES_PER_ENTRY})
   * @param found what matched before the cap
   */
  public record ExtraFound(List<ExtraSeries> series, int found) {
    /** Whether the entry's cap left series out. */
    public boolean capped() {
      return series.size() < found;
    }
  }

  private AwsMetricDiscovery() {}

  /**
   * The agent series of a {@code ListMetrics} search of one metric: those of {@code instances}, one
   * per instance (the one with the fewest dimensions) or, for a disk metric, one per path (at most
   * {@value #MAX_PATHS}, in path order); the {@code device} and {@code fstype} dimensions are not
   * labels.
   */
  public static AgentFound agentSeries(
      AgentMetric metric, List<ListedMetric> listed, Set<String> instances) {
    int without = 0;
    Map<String, Map<String, ListedMetric>> byInstance = new TreeMap<>();
    for (ListedMetric m : sorted(listed)) {
      String id = m.dimensions().get(INSTANCE_ID);
      if (id == null || id.isEmpty()) {
        without++;
        continue;
      }
      if (!instances.contains(id)) {
        continue;
      }
      String path = "";
      if (metric.perPath()) {
        path = m.dimensions().get("path");
        if (path == null || path.isEmpty()) {
          continue;
        }
      }
      Map<String, ListedMetric> paths = byInstance.computeIfAbsent(id, k -> new TreeMap<>());
      ListedMetric prev = paths.get(path);
      if (prev == null || m.dimensions().size() < prev.dimensions().size()) {
        paths.put(path, m);
      }
    }
    List<AgentSeries> out = new ArrayList<>();
    for (Map.Entry<String, Map<String, ListedMetric>> e : byInstance.entrySet()) {
      int n = 0;
      for (Map.Entry<String, ListedMetric> p : e.getValue().entrySet()) {
        if (n++ >= MAX_PATHS) {
          break;
        }
        Map<String, String> labels =
            metric.perPath() ? Map.of("path", AwsExtraMetrics.labelValue(p.getKey())) : Map.of();
        out.add(new AgentSeries(metric, e.getKey(), p.getValue().dimensions(), labels));
      }
    }
    return new AgentFound(out, without, listed.size());
  }

  /**
   * The series of one extra metric entry: those whose dimension names are exactly the entry's
   * (every series when the entry names none), in dimension order, at most {@link
   * AwsExtraMetrics#MAX_SERIES_PER_ENTRY}.
   */
  public static ExtraFound extraSeries(int index, ExtraMetric entry, List<ListedMetric> listed) {
    List<ExtraSeries> all = new ArrayList<>();
    Set<String> names = entry.dimensions().keySet();
    for (ListedMetric m : sorted(listed)) {
      Map<String, String> dims = m.dimensions();
      if (!names.isEmpty() && !dims.keySet().equals(names)) {
        continue;
      }
      boolean match = true;
      for (Map.Entry<String, String> c : entry.dimensions().entrySet()) {
        if (!AwsAccountGateway.ANY_VALUE.equals(c.getValue())
            && !c.getValue().equals(dims.get(c.getKey()))) {
          match = false;
        }
      }
      if (!match) {
        continue;
      }
      String instance = dims.get(INSTANCE_ID);
      String resource =
          entry.resourceDimension() == null ? null : dims.get(entry.resourceDimension());
      Map<String, String> labels = new TreeMap<>();
      for (Map.Entry<String, String> d : new TreeMap<>(dims).entrySet()) {
        if (d.getKey().equals(INSTANCE_ID) || d.getKey().equals(entry.resourceDimension())) {
          continue;
        }
        if (labels.size() >= MetricTags.MAX_LABELS) {
          break;
        }
        labels.putIfAbsent(
            AwsExtraMetrics.labelKey(d.getKey()), AwsExtraMetrics.labelValue(d.getValue()));
      }
      all.add(new ExtraSeries(index, entry, dims, instance, resource, new LinkedHashMap<>(labels)));
    }
    int found = all.size();
    List<ExtraSeries> kept =
        found > AwsExtraMetrics.MAX_SERIES_PER_ENTRY
            ? all.subList(0, AwsExtraMetrics.MAX_SERIES_PER_ENTRY)
            : all;
    return new ExtraFound(List.copyOf(kept), found);
  }

  /** Listed metrics in a stable order (by their sorted dimensions). */
  private static List<ListedMetric> sorted(List<ListedMetric> listed) {
    Map<ListedMetric, String> keys = new HashMap<>();
    for (ListedMetric m : listed) {
      keys.put(m, new TreeMap<>(m.dimensions()).toString());
    }
    List<ListedMetric> out = new ArrayList<>(listed);
    out.sort(Comparator.comparing(keys::get));
    return out;
  }
}

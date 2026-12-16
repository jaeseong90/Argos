/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws.account;

import io.argos.server.integrations.TargetRules.Invalid;
import io.argos.server.integrations.aws.account.AwsAccount.ExtraMetric;
import io.argos.server.metricstore.api.MetricTags;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The extra CloudWatch metrics of an account connection (ADR-0011 C-347, docs/27 section 3.1 item
 * 8.5): the rules of an entry, the stored metric name, the label of a dimension and the presets the
 * screen offers.
 */
public final class AwsExtraMetrics {

  /** Entries per account at most. */
  public static final int MAX_ENTRIES = 50;

  /** Dimension conditions per entry at most. */
  public static final int MAX_DIMENSIONS = 10;

  /** Series one entry polls at most per region (the first in name order). */
  public static final int MAX_SERIES_PER_ENTRY = 500;

  /** Series of every entry of an account at most (every region). */
  public static final int MAX_SERIES_PER_ACCOUNT = 5_000;

  /** The prefix of a derived stored name. */
  public static final String PREFIX = "aws_cw_";

  /** Longest label value. */
  public static final int MAX_LABEL_VALUE = 128;

  /** A statistic of {@code GetMetricData}: the five plain ones or a percentile p50 to p99.9. */
  private static final Pattern STAT =
      Pattern.compile("Average|Sum|Minimum|Maximum|SampleCount|p(?:[5-9][0-9])(?:\\.[0-9])?");

  /** A CloudWatch namespace (no leading or trailing space; {@code AWS/} or custom). */
  private static final Pattern NAMESPACE = Pattern.compile("[0-9A-Za-z.\\-_/#:]{1,255}");

  private AwsExtraMetrics() {}

  /**
   * One metric of a preset.
   *
   * @param metric the CloudWatch metric name
   * @param stat its statistic
   * @param dimensions the dimension conditions ({@code *} any value)
   */
  public record PresetMetric(String metric, String stat, Map<String, String> dimensions) {}

  /**
   * A preset of the screen: entries for one kind of AWS resource.
   *
   * @param key a stable key
   * @param name the English name
   * @param namespace the CloudWatch namespace
   * @param resourceDimension the dimension that names the resource
   * @param metrics the entries
   */
  public record Preset(
      String key,
      String name,
      String namespace,
      String resourceDimension,
      List<PresetMetric> metrics) {}

  /** The presets of docs/27 section 3.1 item 8.5, in display order. */
  public static final List<Preset> PRESETS =
      List.of(
          new Preset(
              "alb",
              "Application Load Balancer",
              "AWS/ApplicationELB",
              "LoadBalancer",
              List.of(
                  lb("RequestCount", "Sum"),
                  lb("HTTPCode_Target_5XX_Count", "Sum"),
                  lb("HTTPCode_ELB_5XX_Count", "Sum"),
                  lb("TargetResponseTime", "p95"),
                  tg("UnHealthyHostCount", "Maximum"),
                  tg("HealthyHostCount", "Minimum"))),
          new Preset(
              "nlb",
              "Network Load Balancer",
              "AWS/NetworkELB",
              "LoadBalancer",
              List.of(
                  tg("UnHealthyHostCount", "Maximum"),
                  lb("ActiveFlowCount", "Average"),
                  lb("TCP_Target_Reset_Count", "Sum"))),
          new Preset(
              "nat_gateway",
              "NAT Gateway",
              "AWS/NATGateway",
              "NatGatewayId",
              List.of(
                  one("ErrorPortAllocation", "Sum", "NatGatewayId"),
                  one("PacketsDropCount", "Sum", "NatGatewayId"),
                  one("BytesOutToDestination", "Sum", "NatGatewayId"))),
          new Preset(
              "ebs",
              "EBS volume",
              "AWS/EBS",
              "VolumeId",
              List.of(
                  one("VolumeQueueLength", "Average", "VolumeId"),
                  one("BurstBalance", "Minimum", "VolumeId"))),
          new Preset(
              "sqs",
              "SQS queue",
              "AWS/SQS",
              "QueueName",
              List.of(
                  one("ApproximateAgeOfOldestMessage", "Maximum", "QueueName"),
                  one("ApproximateNumberOfMessagesVisible", "Maximum", "QueueName"))),
          new Preset(
              "lambda",
              "Lambda function",
              "AWS/Lambda",
              "FunctionName",
              List.of(
                  one("Errors", "Sum", "FunctionName"),
                  one("Throttles", "Sum", "FunctionName"),
                  one("Duration", "p95", "FunctionName"))));

  private static PresetMetric lb(String metric, String stat) {
    return one(metric, stat, "LoadBalancer");
  }

  private static PresetMetric tg(String metric, String stat) {
    return new PresetMetric(metric, stat, Map.of("LoadBalancer", "*", "TargetGroup", "*"));
  }

  private static PresetMetric one(String metric, String stat, String dimension) {
    return new PresetMetric(metric, stat, Map.of(dimension, "*"));
  }

  /**
   * The derived stored name {@code aws_cw_<namespace>_<metric>}: lower case, every character
   * outside {@code [a-z0-9]} an underscore, the {@code AWS/} prefix dropped, cut at 128.
   */
  public static String derivedName(String namespace, String metric) {
    String ns = namespace.regionMatches(true, 0, "AWS/", 0, 4) ? namespace.substring(4) : namespace;
    String n = PREFIX + slug(ns) + "_" + slug(metric);
    return n.length() <= 128 ? n : n.substring(0, 128);
  }

  /** The stored name of an entry: its {@code name}, else {@link #derivedName}. */
  public static String storedName(ExtraMetric e) {
    return e.name() != null ? e.name() : derivedName(e.namespace(), e.metric());
  }

  private static String slug(String s) {
    StringBuilder sb = new StringBuilder(s.length());
    for (char c : s.toLowerCase(Locale.ROOT).toCharArray()) {
      sb.append((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') ? c : '_');
    }
    return sb.toString();
  }

  /**
   * The label key of a dimension: lower case, every character outside {@code [a-z0-9_]} an
   * underscore, at most 32 characters, {@code dim_} in front of a reserved key or a leading digit.
   */
  public static String labelKey(String dimension) {
    StringBuilder sb = new StringBuilder(dimension.length());
    for (char c : dimension.toLowerCase(Locale.ROOT).toCharArray()) {
      sb.append((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' ? c : '_');
    }
    String k = sb.toString();
    if (k.isEmpty() || Character.isDigit(k.charAt(0)) || MetricTags.RESERVED.contains(k)) {
      k = "dim_" + k;
    }
    return k.length() <= 32 ? k : k.substring(0, 32);
  }

  /** A label value: at most {@value #MAX_LABEL_VALUE} characters. */
  public static String labelValue(String value) {
    return value.length() <= MAX_LABEL_VALUE ? value : value.substring(0, MAX_LABEL_VALUE);
  }

  /**
   * One entry as the API gives it (validated by {@link #check}).
   *
   * @param namespace the CloudWatch namespace
   * @param metric the CloudWatch metric name
   * @param stat the statistic
   * @param dimensions dimension conditions
   * @param resourceDimension the resource dimension, or null
   * @param perSecond a Sum per second (null: false)
   * @param period 60 or 300 (null: 300)
   * @param name the stored name, or null
   */
  public record Input(
      @Nullable String namespace,
      @Nullable String metric,
      @Nullable String stat,
      @Nullable Map<String, String> dimensions,
      @Nullable String resourceDimension,
      @Nullable Boolean perSecond,
      @Nullable Integer period,
      @Nullable String name) {}

  /**
   * Checked entries (field of an error {@code extra_metrics[<index>].<field>}).
   *
   * @throws Invalid {@code too_many}, {@code required}, {@code invalid}, {@code sum_only}, {@code
   *     not_in_dimensions}, {@code name_conflict}
   */
  public static List<ExtraMetric> check(@Nullable List<Input> values) {
    if (values == null || values.isEmpty()) {
      return List.of();
    }
    if (values.size() > MAX_ENTRIES) {
      throw new Invalid("extra_metrics", "too_many");
    }
    List<ExtraMetric> out = new ArrayList<>();
    Map<String, Integer> names = new HashMap<>();
    for (int i = 0; i < values.size(); i++) {
      String f = "extra_metrics[" + i + "].";
      Input in = values.get(i);
      if (in == null) {
        throw new Invalid("extra_metrics[" + i + "]", "required");
      }
      String ns = in.namespace() == null ? "" : in.namespace().strip();
      if (ns.isEmpty()) {
        throw new Invalid(f + "namespace", "required");
      }
      if (!NAMESPACE.matcher(ns).matches() || ns.startsWith(":")) {
        throw new Invalid(f + "namespace", "invalid");
      }
      String metric = text(in.metric(), 255, f + "metric");
      String stat = in.stat() == null ? "" : in.stat().strip();
      if (stat.isEmpty()) {
        throw new Invalid(f + "stat", "required");
      }
      if (!STAT.matcher(stat).matches()) {
        throw new Invalid(f + "stat", "invalid");
      }
      Map<String, String> dims = new LinkedHashMap<>();
      Map<String, String> given = in.dimensions() == null ? Map.of() : in.dimensions();
      if (given.size() > MAX_DIMENSIONS) {
        throw new Invalid(f + "dimensions", "too_many");
      }
      for (Map.Entry<String, String> d : given.entrySet()) {
        String dn = text(d.getKey(), 255, f + "dimensions");
        String dv = text(d.getValue(), 1024, f + "dimensions");
        dims.put(dn, dv);
      }
      String resource = null;
      if (in.resourceDimension() != null && !in.resourceDimension().isBlank()) {
        resource = text(in.resourceDimension(), 255, f + "resource_dimension");
        if (!dims.isEmpty() && !dims.containsKey(resource)) {
          throw new Invalid(f + "resource_dimension", "not_in_dimensions");
        }
      }
      boolean perSecond = Boolean.TRUE.equals(in.perSecond());
      if (perSecond && !"Sum".equals(stat)) {
        throw new Invalid(f + "per_second", "sum_only");
      }
      int period = in.period() == null ? 300 : in.period();
      if (period != 60 && period != 300) {
        throw new Invalid(f + "period", "invalid");
      }
      String name = null;
      if (in.name() != null && !in.name().isBlank()) {
        name = in.name().strip();
        // Only aws_cw_ names: an extra metric never writes into another producer's names.
        if (!MetricTags.NAME.matcher(name).matches()
            || !name.startsWith(PREFIX)
            || name.length() == PREFIX.length()) {
          throw new Invalid(f + "name", "invalid");
        }
      }
      ExtraMetric e = new ExtraMetric(ns, metric, stat, dims, resource, perSecond, period, name);
      Integer other = names.putIfAbsent(storedName(e), i);
      if (other != null) {
        throw new Invalid(f + "name", "name_conflict");
      }
      out.add(e);
    }
    return List.copyOf(out);
  }

  private static String text(@Nullable String value, int max, String field) {
    String v = value == null ? "" : value.strip();
    if (v.isEmpty()) {
      throw new Invalid(field, "required");
    }
    if (v.length() > max || v.chars().anyMatch(Character::isISOControl)) {
      throw new Invalid(field, "invalid");
    }
    return v;
  }
}

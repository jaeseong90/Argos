/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws.account;

import io.argos.server.integrations.TargetRules.Invalid;
import io.argos.server.integrations.aws.AwsReasons;
import io.argos.server.integrations.aws.AwsRules;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Validation of an AWS account connection (docs/27 section 3.1.1). {@link Invalid} carries the API
 * field ({@code regions}, {@code ec2_tag_filters}, ...) and a code.
 */
public final class AwsAccountRules {
  private AwsAccountRules() {}

  /** At most this many regions per account. */
  public static final int MAX_REGIONS = 10;

  /** At most this many EC2 discovery tag filters. */
  public static final int MAX_TAG_FILTERS = 10;

  /** At most this many watched MSK clusters. */
  public static final int MAX_FLOW_WATCH = 50;

  /** The longest interval (seconds). */
  public static final int MAX_INTERVAL = 3600;

  /** The shortest interval (seconds). */
  public static final int MIN_INTERVAL = 60;

  /** The highest monthly cost cap an administrator may set (USD). */
  public static final double MAX_COST_LIMIT = 10_000;

  /** An AWS region name of a supported partition. */
  private static final Pattern REGION = Pattern.compile("[a-z]{2}(?:-[a-z]+){1,3}-[0-9]{1,2}");

  /** An EC2 tag key (AWS allows 1 to 128 characters; no {@code aws:} prefix for user tags). */
  private static final Pattern TAG_KEY = Pattern.compile("[\\p{L}\\p{N}\\s_.:/=+\\-@]{1,128}");

  /** An MSK cluster name. */
  private static final Pattern CLUSTER_NAME = Pattern.compile("[0-9A-Za-z][0-9A-Za-z-]{0,63}");

  /** A checked account name (1 to 64 characters, no control characters). */
  public static String name(@Nullable String value) {
    String v = value == null ? "" : value.strip();
    if (v.isEmpty()) {
      throw new Invalid("name", "required");
    }
    if (v.length() > 64 || v.chars().anyMatch(Character::isISOControl)) {
      throw new Invalid("name", "invalid");
    }
    return v;
  }

  /** Checked regions: 1 to 10, distinct, of a supported partition. */
  public static List<String> regions(@Nullable List<String> values) {
    if (values == null || values.isEmpty()) {
      throw new Invalid("regions", "required");
    }
    if (values.size() > MAX_REGIONS) {
      throw new Invalid("regions", "too_many");
    }
    Set<String> out = new LinkedHashSet<>();
    for (String r : values) {
      String v = r == null ? "" : r.strip().toLowerCase(Locale.ROOT);
      if (!REGION.matcher(v).matches()) {
        throw new Invalid("regions", "invalid");
      }
      if (AwsRules.partition(v).isEmpty()) {
        throw new Invalid("regions", "partition_unsupported");
      }
      if (!out.add(v)) {
        throw new Invalid("regions", "duplicate");
      }
    }
    String first = AwsRules.partition(out.iterator().next()).orElseThrow().id();
    for (String r : out) {
      if (!AwsRules.partition(r).orElseThrow().id().equals(first)) {
        throw new Invalid("regions", "partition_mismatch");
      }
    }
    return List.copyOf(out);
  }

  /** Checked services: at least one of {@code ec2}, {@code msk}. */
  public static Set<String> services(@Nullable List<String> values) {
    if (values == null || values.isEmpty()) {
      throw new Invalid("services", "required");
    }
    Set<String> out = new LinkedHashSet<>();
    for (String s : values) {
      String v = s == null ? "" : s.strip().toLowerCase(Locale.ROOT);
      if (!AwsAccount.SERVICES.contains(v)) {
        throw new Invalid("services", "invalid");
      }
      out.add(v);
    }
    return out;
  }

  /** Checked EC2 discovery tag filters (key to value, at most 10). */
  public static Map<String, String> tagFilters(@Nullable Map<String, String> values) {
    if (values == null || values.isEmpty()) {
      return Map.of();
    }
    if (values.size() > MAX_TAG_FILTERS) {
      throw new Invalid("ec2_tag_filters", "too_many");
    }
    Map<String, String> out = new LinkedHashMap<>();
    for (Map.Entry<String, String> e : values.entrySet()) {
      String k = tagKey(e.getKey(), "ec2_tag_filters");
      String v = e.getValue() == null ? "" : e.getValue().strip();
      if (v.isEmpty() || v.length() > 256 || v.chars().anyMatch(Character::isISOControl)) {
        throw new Invalid("ec2_tag_filters", "invalid");
      }
      out.put(k, v);
    }
    return out;
  }

  /** A checked EC2 tag key of the mapping, or null. */
  public static @Nullable String mappedTag(@Nullable String value, String field) {
    if (value == null || value.isBlank()) {
      return null;
    }
    return tagKey(value, field);
  }

  /** Checked MSK cluster names whose inflow is watched. */
  public static List<String> flowWatch(@Nullable List<String> values) {
    if (values == null || values.isEmpty()) {
      return List.of();
    }
    if (values.size() > MAX_FLOW_WATCH) {
      throw new Invalid("flow_watch_clusters", "too_many");
    }
    List<String> out = new ArrayList<>();
    for (String n : values) {
      String v = n == null ? "" : n.strip();
      if (!CLUSTER_NAME.matcher(v).matches()) {
        throw new Invalid("flow_watch_clusters", "invalid");
      }
      if (!out.contains(v)) {
        out.add(v);
      }
    }
    return out;
  }

  /** A checked interval (null: the default). */
  public static int interval(@Nullable Integer value, int defaultValue, String field) {
    if (value == null) {
      return defaultValue;
    }
    if (value < MIN_INTERVAL || value > MAX_INTERVAL) {
      throw new Invalid(field, "out_of_range");
    }
    return value;
  }

  /** A checked monthly cost cap (null: the default). */
  public static double costLimit(@Nullable Double value) {
    if (value == null) {
      return AwsAccount.DEFAULT_MONTHLY_COST_LIMIT;
    }
    if (value.isNaN() || value < 1 || value > MAX_COST_LIMIT) {
      throw new Invalid("monthly_cost_limit_usd", "out_of_range");
    }
    return value;
  }

  /**
   * A checked role ARN in the partition of the regions, or null (the {@code cloudwatch.} prefix of
   * {@link AwsRules} errors is dropped).
   */
  public static @Nullable String roleArn(@Nullable String value, List<String> regions) {
    return unprefixed(() -> AwsRules.roleArn(value, regions.get(0)));
  }

  /** A checked external id (only with a role), or null. */
  public static @Nullable String externalId(@Nullable String value, @Nullable String roleArn) {
    return unprefixed(() -> AwsRules.externalId(value, roleArn));
  }

  /**
   * A checked external id of the connection (ADR-0011 C-347: generated by the server, shown and
   * regenerable, used only with a role but kept without one), or null.
   */
  public static @Nullable String connectionExternalId(@Nullable String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    return unprefixed(() -> AwsRules.externalIdFormat(value));
  }

  /** The longest settle time (minutes). */
  public static final int MAX_SETTLE_MINUTES = 15;

  /** At most this many teams see a connection's AWS resources. */
  public static final int MAX_TEAMS = 20;

  /** A CloudWatch namespace of the CloudWatch agent. */
  private static final Pattern CWAGENT_NAMESPACE = Pattern.compile("[0-9A-Za-z.\\-_/#:]{1,255}");

  /** A checked {@code period} (null: {@code auto}). */
  public static String period(@Nullable String value) {
    if (value == null || value.isBlank()) {
      return AwsAccount.PERIOD_AUTO;
    }
    String v = value.strip().toLowerCase(Locale.ROOT);
    if (!AwsAccount.PERIODS.contains(v)) {
      throw new Invalid("period", "invalid");
    }
    return v;
  }

  /** A checked settle time in minutes (null: 3). */
  public static int settleMinutes(@Nullable Integer value) {
    if (value == null) {
      return AwsAccount.DEFAULT_SETTLE_MINUTES;
    }
    if (value < 1 || value > MAX_SETTLE_MINUTES) {
      throw new Invalid("settle_minutes", "out_of_range");
    }
    return value;
  }

  /** A checked CloudWatch agent namespace (null: {@code CWAgent}; empty: off). */
  public static String cwagentNamespace(@Nullable String value) {
    if (value == null) {
      return AwsAccount.DEFAULT_CWAGENT_NAMESPACE;
    }
    String v = value.strip();
    if (v.isEmpty()) {
      return "";
    }
    if (!CWAGENT_NAMESPACE.matcher(v).matches()) {
      throw new Invalid("cwagent_namespace", "invalid");
    }
    return v;
  }

  /** Checked excluded tag key globs (at most 50, each 1 to 128 characters). */
  public static List<String> excludeTagKeys(@Nullable List<String> values) {
    if (values == null || values.isEmpty()) {
      return List.of();
    }
    if (values.size() > AwsTagImport.MAX_EXCLUDES) {
      throw new Invalid("exclude_tag_keys", "too_many");
    }
    List<String> out = new ArrayList<>();
    for (String g : values) {
      String v = g == null ? "" : g.strip();
      if (v.isEmpty() || v.length() > 128 || v.chars().anyMatch(Character::isISOControl)) {
        throw new Invalid("exclude_tag_keys", "invalid");
      }
      if (!out.contains(v)) {
        out.add(v);
      }
    }
    return out;
  }

  /**
   * Checked endpoint overrides (ADR-0011 C-347): service {@code monitoring}, {@code ec2}, {@code
   * sts} or {@code kafka}, a region of the connection or none (every region), an https URL whose
   * host ends with an AWS domain; one per service and region.
   *
   * @throws Invalid {@code endpoints[<index>].<field>}
   */
  public static List<AwsAccount.Endpoint> endpoints(
      @Nullable List<AwsAccount.Endpoint> values, List<String> regions) {
    if (values == null || values.isEmpty()) {
      return List.of();
    }
    if (values.size() > (MAX_REGIONS + 1) * AwsAccount.ENDPOINT_SERVICES.size()) {
      throw new Invalid("endpoints", "too_many");
    }
    List<AwsAccount.Endpoint> out = new ArrayList<>();
    Set<String> seen = new LinkedHashSet<>();
    for (int i = 0; i < values.size(); i++) {
      String f = "endpoints[" + i + "].";
      AwsAccount.Endpoint e = values.get(i);
      String service = e.service().strip().toLowerCase(Locale.ROOT);
      if (!AwsAccount.ENDPOINT_SERVICES.contains(service)) {
        throw new Invalid(f + "service", "invalid");
      }
      String region =
          e.region() == null || e.region().isBlank()
              ? null
              : e.region().strip().toLowerCase(Locale.ROOT);
      if (region != null && !regions.contains(region)) {
        throw new Invalid(f + "region", "not_in_regions");
      }
      String url = AwsRules.endpointOverride(e.url(), service, f + "url");
      if (!seen.add(service + "|" + region)) {
        throw new Invalid(f + "service", "duplicate");
      }
      out.add(new AwsAccount.Endpoint(service, region, url));
    }
    return List.copyOf(out);
  }

  /** Checked team ids (at most 20, distinct; their existence is checked by the caller). */
  public static List<UUID> teams(@Nullable List<String> values) {
    if (values == null || values.isEmpty()) {
      return List.of();
    }
    if (values.size() > MAX_TEAMS) {
      throw new Invalid("teams", "too_many");
    }
    List<UUID> out = new ArrayList<>();
    for (String v : values) {
      UUID id;
      try {
        id = UUID.fromString(v == null ? "" : v.strip());
      } catch (IllegalArgumentException e) {
        throw new Invalid("teams", "invalid");
      }
      if (!out.contains(id)) {
        out.add(id);
      }
    }
    return List.copyOf(out);
  }

  /** A checked long-term access key id. */
  public static String accessKeyId(@Nullable String value) {
    String v = unprefixed(() -> AwsRules.accessKeyId(value));
    return java.util.Objects.requireNonNull(v);
  }

  /** A checked secret access key (never echoed). */
  public static String secretAccessKey(@Nullable String value) {
    String v = unprefixed(() -> AwsRules.secretAccessKey(value));
    return java.util.Objects.requireNonNull(v);
  }

  /**
   * The operator hint of a failed call of the account connection: for a denied call it names the
   * IAM action and the connection's read-only policy (the CloudWatch target hint names RDS
   * actions), for the cap the trimmed requests (the shared hint names the RDS daily cap); otherwise
   * the shared {@link AwsReasons#hint}.
   */
  public static String hint(String reason, @Nullable String permission) {
    if (AwsReasons.ACCESS_DENIED.equals(reason) && permission != null) {
      return "The credentials work, but the IAM policy does not allow "
          + permission
          + ". Attach the read-only policy of the AWS account connection (ec2:DescribeInstances,"
          + " ec2:DescribeInstanceStatus, kafka:ListClustersV2, kafka:ListNodes,"
          + " cloudwatch:ListMetrics, cloudwatch:GetMetricData; the policy example in the form).";
    }
    if (AwsReasons.COST_LIMIT.equals(reason)) {
      return "The monthly CloudWatch estimate of what this connection found exceeds its cap, so only"
          + " the metrics the cap pays for are requested (those of the alerts that open incidents"
          + " first; status checks go on). Raise the cap, lengthen the CloudWatch interval or"
          + " narrow the EC2 tag filter.";
    }
    return AwsReasons.hint(reason);
  }

  private static String tagKey(@Nullable String value, String field) {
    String v = value == null ? "" : value.strip();
    if (!TAG_KEY.matcher(v).matches() || v.toLowerCase(Locale.ROOT).startsWith("aws:")) {
      throw new Invalid(field, "invalid");
    }
    return v;
  }

  private interface Check {
    @Nullable String get();
  }

  private static @Nullable String unprefixed(Check c) {
    try {
      return c.get();
    } catch (Invalid e) {
      String f = e.field();
      String prefix = AwsRules.FIELD + ".";
      throw new Invalid(f.startsWith(prefix) ? f.substring(prefix.length()) : f, e.code());
    }
  }
}

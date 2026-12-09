/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws;

import io.argos.server.integrations.aws.AwsGateway.CallerIdentity;
import io.argos.server.integrations.aws.AwsGateway.DbInstanceInfo;
import io.argos.server.integrations.aws.AwsGateway.MetricQuery;
import io.argos.server.integrations.aws.AwsGateway.MetricSeries;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The CloudWatch access test of the registration form (docs/21 section 5.4): every call the runner
 * makes, once, with the answer of each.
 *
 * <ol>
 *   <li>{@code credentials}: {@code GetCallerIdentity} (needs no permission): the account and
 *       principal, or why the credentials do not work.
 *   <li>{@code instance}: {@code DescribeDBInstances} of the instance identifier.
 *   <li>{@code metrics}: {@code GetMetricData} of {@code CPUUtilization} over the last 15 minutes
 *       (one metric requested).
 *   <li>{@code events}: {@code DescribeEvents} of the instance over the last hour.
 * </ol>
 *
 * A failed credentials or metrics step fails the test; a denied describe or events call is a
 * warning (the collection works without it, with fewer facts).
 */
public final class CloudWatchTester {
  private CloudWatchTester() {}

  /** The outcome of a step or of the test. */
  public enum StepStatus {
    OK,
    WARNING,
    FAILED,
    SKIPPED;

    /** The API name. */
    public String key() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  /**
   * One step.
   *
   * @param id {@code credentials}, {@code instance}, {@code metrics} or {@code events}
   * @param status its outcome
   * @param reason the reason code of a warning or failure, or null
   * @param detail the AWS error code or what was found, or null
   * @param durationMs how long it took
   */
  public record Step(
      String id,
      StepStatus status,
      @Nullable String reason,
      @Nullable String detail,
      long durationMs) {}

  /**
   * The test result.
   *
   * @param status the worst step
   * @param reason the reason of the first failed or warning step, or null
   * @param hint its hint, or null
   * @param steps every step in order
   * @param facts the account, principal and instance facts found
   * @param durationMs how long the test took
   */
  public record Report(
      StepStatus status,
      @Nullable String reason,
      @Nullable String hint,
      List<Step> steps,
      Map<String, String> facts,
      long durationMs) {}

  /** The report of a test that could not start (no secret, a bad region). */
  public static Report failed(String reason, @Nullable String detail) {
    return new Report(
        StepStatus.FAILED,
        reason,
        AwsReasons.hint(reason),
        List.of(new Step("credentials", StepStatus.FAILED, reason, detail, 0)),
        Map.of(),
        0);
  }

  /** Runs the steps against {@code gateway}. */
  public static Report test(AwsGateway gateway, String instanceId, Clock clock) {
    Instant started = clock.instant();
    List<Step> steps = new ArrayList<>();
    Map<String, String> facts = new LinkedHashMap<>();
    // 1. Who are we?
    Instant t0 = clock.instant();
    try {
      CallerIdentity who = gateway.callerIdentity();
      facts.put("account", who.account());
      facts.put("principal", who.arn());
      steps.add(new Step("credentials", StepStatus.OK, null, null, ms(t0, clock)));
    } catch (AwsFailure f) {
      steps.add(new Step("credentials", StepStatus.FAILED, f.reason(), f.detail(), ms(t0, clock)));
      for (String id : List.of("instance", "metrics", "events")) {
        steps.add(new Step(id, StepStatus.SKIPPED, null, null, 0));
      }
      return report(steps, facts, started, clock);
    }
    // 2. The instance.
    t0 = clock.instant();
    try {
      DbInstanceInfo i = gateway.describeInstance(instanceId);
      if (i == null) {
        steps.add(
            new Step(
                "instance",
                StepStatus.FAILED,
                AwsReasons.INSTANCE_NOT_FOUND,
                instanceId,
                ms(t0, clock)));
      } else {
        put(facts, "instance_class", i.instanceClass());
        put(facts, "engine", i.engine());
        put(facts, "instance_status", i.status());
        facts.put("multi_az", Boolean.toString(i.multiAz()));
        put(facts, "cluster", i.clusterIdentifier());
        steps.add(new Step("instance", StepStatus.OK, null, null, ms(t0, clock)));
      }
    } catch (AwsFailure f) {
      steps.add(new Step("instance", warnOrFail(f), f.reason(), f.detail(), ms(t0, clock)));
    }
    // 3. One metric.
    t0 = clock.instant();
    try {
      Instant end = clock.instant().truncatedTo(ChronoUnit.MINUTES);
      List<MetricSeries> s =
          gateway.metricData(
              List.of(
                  new MetricQuery(
                      "cpu",
                      RdsMetric.NAMESPACE,
                      "CPUUtilization",
                      Map.of("DBInstanceIdentifier", instanceId),
                      "Average",
                      RdsMetric.PERIOD_SECONDS)),
              end.minus(Duration.ofMinutes(15)),
              end);
      int n = s.stream().mapToInt(x -> x.values().size()).sum();
      facts.put("cpu_points_15m", Integer.toString(n));
      steps.add(
          n == 0
              ? new Step("metrics", StepStatus.WARNING, AwsReasons.NO_DATA, null, ms(t0, clock))
              : new Step("metrics", StepStatus.OK, null, n + " points", ms(t0, clock)));
    } catch (AwsFailure f) {
      steps.add(new Step("metrics", StepStatus.FAILED, f.reason(), f.detail(), ms(t0, clock)));
    }
    // 4. Events.
    t0 = clock.instant();
    try {
      Instant now = clock.instant();
      int n =
          gateway
              .events(instanceId, "db-instance", now.minus(Duration.ofHours(1)), now, 100)
              .size();
      steps.add(new Step("events", StepStatus.OK, null, n + " events", ms(t0, clock)));
    } catch (AwsFailure f) {
      steps.add(new Step("events", warnOrFail(f), f.reason(), f.detail(), ms(t0, clock)));
    }
    return report(steps, facts, started, clock);
  }

  private static StepStatus warnOrFail(AwsFailure f) {
    return f.reason().equals(AwsReasons.ACCESS_DENIED) || f.reason().equals(AwsReasons.THROTTLED)
        ? StepStatus.WARNING
        : StepStatus.FAILED;
  }

  private static Report report(
      List<Step> steps, Map<String, String> facts, Instant started, Clock clock) {
    StepStatus overall = StepStatus.OK;
    String reason = null;
    for (Step s : steps) {
      if (s.status() == StepStatus.FAILED) {
        if (overall != StepStatus.FAILED) {
          reason = s.reason();
        }
        overall = StepStatus.FAILED;
      } else if (s.status() == StepStatus.WARNING && overall == StepStatus.OK) {
        overall = StepStatus.WARNING;
        reason = s.reason();
      }
    }
    return new Report(
        overall,
        reason,
        reason == null ? null : AwsReasons.hint(reason),
        List.copyOf(steps),
        Collections.unmodifiableMap(new LinkedHashMap<>(facts)),
        ms(started, clock));
  }

  private static void put(Map<String, String> f, String key, @Nullable String value) {
    if (value != null && !value.isBlank()) {
      f.put(key, value.length() > 256 ? value.substring(0, 256) : value);
    }
  }

  private static long ms(Instant from, Clock clock) {
    return Math.max(0, Duration.between(from, clock.instant()).toMillis());
  }
}

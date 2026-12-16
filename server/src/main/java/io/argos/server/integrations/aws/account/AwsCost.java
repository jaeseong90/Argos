/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws.account;

import org.jspecify.annotations.Nullable;

/**
 * The monthly CloudWatch cost estimate of an account connection (docs/27 section 3.1.5): CloudWatch
 * bills {@code GetMetricData} per metric requested, USD 0.01 per 1,000 metrics (the public list
 * price, a constant; the screen shows it as an estimate). EC2 status checks ({@code
 * DescribeInstanceStatus}), the MSK cluster state and {@code ListMetrics} searches are not counted
 * (free or negligible: one search per cluster every 15 minutes is within the free API requests).
 */
public final class AwsCost {
  private AwsCost() {}

  /** USD per metric requested. */
  public static final double USD_PER_METRIC = 0.01 / 1000;

  /** Seconds in the 30-day month of the estimate. */
  public static final long MONTH_SECONDS = 30L * 24 * 3600;

  /**
   * CloudWatch metrics per EC2 instance: CPU, network bytes and packets in and out, EBS bytes and
   * ops read and write, EBS IO and byte balance (ADR-0011 C-347: 7 before).
   */
  public static final int EC2_METRICS = 11;

  /** CloudWatch metrics of a t-family instance more: CPU credit balance, usage, surplus balance. */
  public static final int BURSTABLE_METRICS = 3;

  /** CloudWatch metrics per MSK cluster (controller, offline partitions, partitions, topics). */
  public static final int MSK_CLUSTER_METRICS = 4;

  /** CloudWatch metrics per MSK broker. */
  public static final int MSK_BROKER_METRICS = 12;

  /** CloudWatch metrics per consumer group and topic pair (max and sum offset lag, time lag). */
  public static final int MSK_LAG_METRICS = 3;

  /**
   * What an account polls.
   *
   * @param instances EC2 instances (not terminated)
   * @param burstable of which t-family instances ({@value #BURSTABLE_METRICS} more metrics)
   * @param clusters provisioned MSK clusters
   * @param brokers their brokers
   * @param lagPairs consumer group and topic pairs
   * @param cwagentSeries CloudWatch agent series found (one metric each)
   * @param extraSeries extra metric series found (one metric each)
   */
  public record Inventory(
      int instances,
      int burstable,
      int clusters,
      int brokers,
      int lagPairs,
      int cwagentSeries,
      int extraSeries) {
    public static final Inventory EMPTY = new Inventory(0, 0, 0, 0, 0, 0, 0);

    /** An inventory without CloudWatch agent or extra metric series. */
    public Inventory(int instances, int burstable, int clusters, int brokers, int lagPairs) {
      this(instances, burstable, clusters, brokers, lagPairs, 0, 0);
    }

    /** Every metric of one CloudWatch poll. */
    public long metricsPerPoll() {
      return (long) instances * EC2_METRICS
          + (long) burstable * BURSTABLE_METRICS
          + (long) clusters * MSK_CLUSTER_METRICS
          + (long) brokers * MSK_BROKER_METRICS
          + (long) lagPairs * MSK_LAG_METRICS
          + cwagentSeries
          + extraSeries;
    }

    /** The sum of two inventories (regions of one account). */
    public Inventory plus(Inventory o) {
      return new Inventory(
          instances + o.instances,
          burstable + o.burstable,
          clusters + o.clusters,
          brokers + o.brokers,
          lagPairs + o.lagPairs,
          cwagentSeries + o.cwagentSeries,
          extraSeries + o.extraSeries);
    }
  }

  /** Whether an instance type earns CPU credits (t2, t3, t3a, t4g ...). */
  public static boolean burstable(@Nullable String type) {
    return type != null && type.matches("t[0-9][a-z]*\\..*");
  }

  /** CloudWatch polls in a 30-day month. */
  public static long polls(int intervalSeconds) {
    return MONTH_SECONDS / Math.max(1, intervalSeconds);
  }

  /** Metrics requested in a 30-day month. */
  public static long monthlyMetrics(Inventory inventory, int intervalSeconds) {
    return inventory.metricsPerPoll() * polls(intervalSeconds);
  }

  /** The monthly estimate in USD of polling {@code metricsPerPoll} metrics (rounded to cents). */
  public static double monthlyUsd(long metricsPerPoll, int intervalSeconds) {
    return Math.round(metricsPerPoll * polls(intervalSeconds) * USD_PER_METRIC * 100) / 100.0;
  }

  /** The monthly estimate in USD of an inventory (rounded to cents). */
  public static double monthlyUsd(Inventory inventory, int intervalSeconds) {
    return monthlyUsd(inventory.metricsPerPoll(), intervalSeconds);
  }

  /**
   * The most metrics per poll whose monthly cost stays within {@code capUsd} (docs/27 section
   * 3.1.5: the runner trims its CloudWatch requests to this; unrounded, so the rounded estimate of
   * what is requested never exceeds the cap either).
   */
  public static long maxMetricsPerPoll(double capUsd, int intervalSeconds) {
    double perMetric = polls(intervalSeconds) * USD_PER_METRIC;
    if (capUsd <= 0 || perMetric <= 0) {
      return 0;
    }
    long n = (long) Math.floor(capUsd / perMetric + 1e-9);
    while (n > 0 && n * perMetric > capUsd + 1e-12) {
      n--;
    }
    return n;
  }
}

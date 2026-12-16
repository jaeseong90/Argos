/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore.api;

import java.util.Set;
import java.util.regex.Pattern;

/**
 * Tag and label rules shared by the metric store, the entity catalog and the alert engine (ADR-0011
 * C-288, C-290).
 *
 * <p>The reserved keys are the unified entity tags: in a query filter or group-by they always refer
 * to the series' entity (its current tags), never to a series label, and a producer may not use
 * them as series labels. Every other key refers to a series label (for example {@code database},
 * the logical database of a DBM series).
 */
public final class MetricTags {
  private MetricTags() {}

  /**
   * Unified entity tag keys (C-288; {@code device} to {@code interface}: network device monitoring,
   * ADR-0011 C-307 (13) PD-2; {@code kafka_cluster} to {@code consumer_group}: Kafka monitoring,
   * ADR-0011 C-333).
   */
  public static final Set<String> RESERVED =
      Set.of(
          "env",
          "team",
          "service",
          "instance",
          "host",
          "db_instance",
          "db_vendor",
          "version",
          "device",
          "device_namespace",
          "device_vendor",
          "device_type",
          "interface",
          "kafka_cluster",
          "kafka_broker",
          "consumer_group",
          // ADR-0011 C-347: the name of a CloudWatch resource of an AWS account connection.
          "aws_resource");

  /** A tag or label key. */
  public static final Pattern KEY = Pattern.compile("[a-z_][a-z0-9_]{0,31}");

  /** A metric name: OpenMetrics style (DSN-02-20), at most 128 characters. */
  public static final Pattern NAME = Pattern.compile("[a-z_][a-z0-9_]{0,127}");

  /** Most labels on one point. */
  public static final int MAX_LABELS = 16;

  /** Longest label value. */
  public static final int MAX_VALUE_LENGTH = 256;
}

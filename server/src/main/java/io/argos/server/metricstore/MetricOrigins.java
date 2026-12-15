/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore;

/**
 * The origin of a metric series: the producer family its name belongs to (ADR-0011 C-339 (3)). The
 * metric store counts active series per origin; the host agent's origin may hold at most half of
 * the total series cap, so one host token (a compromised host reporting many fake hosts) cannot
 * take the series space of the others (database monitoring, network devices, AWS, Kafka).
 *
 * <ul>
 *   <li>{@code host_*} and {@code nginx_*}: the host agent ({@value #HOST_AGENT}), which also has a
 *       series cap per host entity ({@code argos.host-agent.max-series-per-host});
 *   <li>{@code custom_*}: the local custom metrics the host agent forwards (docs/27 section 3.3.12,
 *       ADR-0011 C-343 (3)), also the host agent's origin, with their own cap per host entity
 *       ({@code argos.host-agent.max-custom-series-per-host}) and on distinct names;
 *   <li>any other name: the part before its first {@code _} ({@code db}, {@code snmp}, {@code aws},
 *       {@code kafka} ...), the whole name when it has none.
 * </ul>
 */
public final class MetricOrigins {

  /** The origin of the host agent's series. */
  public static final String HOST_AGENT = "host_agent";

  private MetricOrigins() {}

  /** The prefix of the host agent's local custom metrics. */
  public static final String CUSTOM_PREFIX = "custom_";

  /** The origin of a metric name. */
  public static String of(String name) {
    if (name.startsWith("host_") || name.startsWith("nginx_") || isCustom(name)) {
      return HOST_AGENT;
    }
    int u = name.indexOf('_');
    return u > 0 ? name.substring(0, u) : name;
  }

  /** Whether {@code name} is a local custom metric of the host agent ({@code custom_*}). */
  public static boolean isCustom(String name) {
    return name.startsWith(CUSTOM_PREFIX);
  }
}

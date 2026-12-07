/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore.api;

import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.entity.api.EntityKind;
import java.util.List;

/**
 * Names and tag values for pickers (the metric query editor of dashboards and alert rules). Only
 * series of entities the principal may see count. Implemented by the METRICS lane.
 */
public interface MetricCatalog {

  /**
   * Metric names starting with {@code prefix} (empty: all), of entities of {@code kind} (null:
   * all).
   */
  List<MetricName> names(String prefix, EntityKind kind, int limit, ArgosPrincipal principal);

  /** Values of a label or reserved tag key among the series of {@code name}. */
  List<String> tagValues(
      String name, String key, String prefix, int limit, ArgosPrincipal principal);

  /** The label and reserved tag keys seen on the series of {@code name}. */
  List<String> tagKeys(String name, ArgosPrincipal principal);

  /**
   * One metric name.
   *
   * @param name the name
   * @param kind gauge or counter
   * @param unit the unit, or null
   * @param entityKind the kind of entities that report it
   * @param seriesCount the number of known series (visible to the principal)
   */
  record MetricName(
      String name, MetricKind kind, String unit, EntityKind entityKind, long seriesCount) {}
}

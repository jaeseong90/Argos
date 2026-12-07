/* SPDX-License-Identifier: Apache-2.0 */

/**
 * Contracts of the generic metric store (ADR-0011 C-290, docs/20 section 4): series keyed by
 * entity, metric name and labels, written through {@link
 * io.argos.server.metricstore.api.MetricSink} and read through {@link
 * io.argos.server.metricstore.api.MetricQueryService} (dashboards, the metrics API, the alert
 * engine) and {@link io.argos.server.metricstore.api.MetricCatalog} (names and tag values for
 * pickers).
 *
 * <p>Records and interfaces only. Created by the PM for the stage 1 lanes; the METRICS lane
 * implements them (package {@code io.argos.server.metricstore}).
 */
package io.argos.server.metricstore.api;

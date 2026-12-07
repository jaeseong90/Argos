/* SPDX-License-Identifier: Apache-2.0 */

/**
 * The generic metric store (ADR-0011 C-290, C-291, C-295 (2); 12 §3.11, 13 §3.8 and §6.5): series
 * keyed by entity, metric name and labels. {@link io.argos.server.metricstore.MetricStore} writes
 * them ({@code MetricSink}: validation, cardinality caps, a buffered writer into ClickHouse {@code
 * metric_point}, the PostgreSQL series dictionary), {@link
 * io.argos.server.metricstore.MetricQueryEngine} reads them and, through the read adapter, the
 * agents' metrics of {@code metric} ({@code MetricQueryService}), {@link
 * io.argos.server.metricstore.MetricCatalogService} lists names and tag values ({@code
 * MetricCatalog}).
 */
package io.argos.server.metricstore;

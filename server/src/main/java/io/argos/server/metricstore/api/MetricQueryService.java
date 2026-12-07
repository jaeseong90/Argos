/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore.api;

import io.argos.server.auth.ArgosPrincipal;

/**
 * Reads the generic metric store (ADR-0011 C-290), including the existing APM metrics through the
 * read adapter (C-291: {@code metric} rows appear as series of the instance entity, the label part
 * of the stored name as series labels). Implemented by the METRICS lane.
 */
public interface MetricQueryService {

  /**
   * Runs a query. With a principal, only series of entities the principal may see are read ({@code
   * EntityAccess}); with null (the alert engine, system jobs) every series is read.
   *
   * @throws IllegalArgumentException for a query beyond the limits of {@link MetricQuery}; the
   *     implementation throws its subclass {@code
   *     io.argos.server.metricstore.MetricQueryException}, which carries a machine code, the
   *     offending field and a reason
   */
  MetricQueryResult query(MetricQuery query, ArgosPrincipal principal);
}

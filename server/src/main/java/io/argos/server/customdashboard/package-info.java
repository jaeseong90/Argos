/* SPDX-License-Identifier: Apache-2.0 */

/**
 * User-defined dashboards (F-U15, ADR-0010 C-266; 15 §9.14): the input rules of a dashboard and its
 * definition JSON ({@link io.argos.server.customdashboard.DashboardDefinitions}) and who may read
 * and change which dashboard ({@link io.argos.server.customdashboard.CustomDashboardService}). The
 * REST resource is {@code io.argos.server.api.customdashboard}, the table {@code dashboards} (PG
 * V015).
 *
 * <p>Owner: C-266 (F-U15 custom dashboards).
 */
package io.argos.server.customdashboard;

/* SPDX-License-Identifier: Apache-2.0 */

/**
 * PostgreSQL access of the reports (F-S12, ADR-0010 C-275; V018) through {@link
 * io.argos.server.storage.postgres.report.ReportRepository}: report snapshots, report schedules
 * with their once-per-period claim, report deliveries, and the read-only aggregates of {@code
 * alert_events} and {@code events} that a report needs.
 *
 * <p>Owner: C-275 (F-S12 reports).
 */
package io.argos.server.storage.postgres.report;

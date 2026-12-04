/* SPDX-License-Identifier: Apache-2.0 */

/**
 * Daily and weekly reports (F-S12, ADR-0010 C-275; 12 §5.7): the periods in the display time zone
 * ({@link io.argos.server.report.ReportPeriods}), the snapshot ({@link
 * io.argos.server.report.ReportBody}, stored in PostgreSQL {@code reports} and shown as sent), its
 * builder over the existing rollups and query services ({@link
 * io.argos.server.report.ReportBuilder}), the schedules with their minute tick and once-per-period
 * claim ({@link io.argos.server.report.ReportScheduler}), the delivery through the alert channels
 * ({@link io.argos.server.report.ReportDelivery}: e-mail HTML and text, Slack summary, signed
 * webhook JSON) and the nightly clean-up ({@link io.argos.server.report.ReportCleanupJob}). No PDF
 * is made on the server: the report page prints to PDF in the browser (C-275 (5)).
 *
 * <p>Owner: C-275 (F-S12 reports).
 */
package io.argos.server.report;

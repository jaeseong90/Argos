/* SPDX-License-Identifier: Apache-2.0 */

/**
 * The log component (ADR-0010 C-280 (6), (10); 12 §3.10): collected application log lines enter
 * through {@link io.argos.server.logs.api.LogIntake} as decoded lines, whatever the intake, and
 * this package owns the rest: per-instance and per-application quotas, the second masking, a
 * bounded queue, its own ClickHouse writer into {@code logs} and its self metrics ({@code
 * argos_logs_*}). It shares no queue, thread or WAL with the ingest of the other data.
 *
 * <p>Owner: C-280.
 */
package io.argos.server.logs;

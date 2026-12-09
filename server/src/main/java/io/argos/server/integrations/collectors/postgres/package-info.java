/* SPDX-License-Identifier: Apache-2.0 */
/**
 * The PostgreSQL Database Monitoring collector (docs/21 sections 3 and 5.5, ADR-0011 C-306):
 * PostgreSQL 9.6 to 18, self-hosted, Amazon RDS and Aurora. Items {@code pg_query_metrics}, {@code
 * pg_activity}, {@code pg_plans}, {@code pg_metrics}, {@code pg_settings} and {@code pg_indexes}
 * share one {@link io.argos.server.integrations.collectors.postgres.PostgresProbe} per target
 * (version, privileges, {@code pg_stat_statements} layout, the setup's helper functions), read at
 * every check and when an item loses a privilege; each item's check turns it into a capability with
 * the reason and the exact SQL that fixes it ({@link
 * io.argos.server.integrations.collectors.postgres.PostgresHints}). {@link
 * io.argos.server.integrations.collectors.postgres.PostgresInstallSql} writes the setup SQL Argos
 * shows. Every statement is a fixed constant; statement texts read from the server are handed to
 * the core raw and never logged.
 */
package io.argos.server.integrations.collectors.postgres;

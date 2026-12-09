/* SPDX-License-Identifier: Apache-2.0 */

/**
 * Database reads for everyone who may see the database (ADR-0011 C-289): the monitoring status of a
 * database entity ({@code GET /api/v1/databases/{entityId}/monitoring}, C-295 (4)) and the Database
 * Monitoring API ({@link io.argos.server.api.databases.DbmController} over {@link
 * io.argos.server.api.databases.DbmQueries}, ADR-0011 C-306, docs/14 section 4.26), with the setup
 * SQL of an engine for administrators ({@link
 * io.argos.server.api.databases.DbmInstallSqlController}).
 *
 * <p>Owner: ADR-0011 C-295 (4) (INTEGRATION lane), C-306 (DBM-CORE lane).
 */
package io.argos.server.api.databases;

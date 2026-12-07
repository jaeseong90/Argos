/* SPDX-License-Identifier: Apache-2.0 */

/**
 * Database reads for everyone who may see the database (ADR-0011 C-289): the monitoring status of a
 * database entity ({@code GET /api/v1/databases/{entityId}/monitoring}, C-295 (4)).
 *
 * <p>Owner: ADR-0011 C-295 (4) (INTEGRATION lane).
 */
package io.argos.server.api.databases;

/* SPDX-License-Identifier: Apache-2.0 */

/**
 * The endpoints the host agent's sync script calls with its host token (docs/27 section 3.3.11,
 * ADR-0011 C-342 (3)): {@code GET /api/v1/host-agent/settings} and {@code POST
 * /api/v1/host-agent/settings/status}. No session, no cookie.
 *
 * <p>Owner: HA-SETTINGS lane.
 */
package io.argos.server.api.hostagent;

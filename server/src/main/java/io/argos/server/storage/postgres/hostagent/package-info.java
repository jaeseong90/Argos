/* SPDX-License-Identifier: Apache-2.0 */

/**
 * PostgreSQL access of the host agent (V049, docs/27 section 3.3): {@code host_tokens} (hash and
 * prefix only) and {@code host_agents} (reporting hosts, state, nginx endpoints).
 *
 * <p>Owner: INFRA-HOST lane.
 */
package io.argos.server.storage.postgres.hostagent;

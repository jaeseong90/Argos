/* SPDX-License-Identifier: Apache-2.0 */

/**
 * Contracts of the entity catalog (ADR-0011 C-288, docs/20 section 3): every monitored thing is an
 * entity (service, instance, host, database, network_device, network_interface) with tags and
 * relations. Producers (agent sessions, the integrations runner, DB auto-discovery from {@code
 * db_target}) register entities through {@link io.argos.server.entity.api.EntityRegistry}; the
 * metric store, the query API, the alert engine and the UI read them. {@link
 * io.argos.server.entity.api.EntityAccess} decides visibility (C-289).
 *
 * <p>Records, interfaces and pure helpers only. Created by the PM for the stage 1 lanes; the ENTITY
 * lane implements the interfaces (package {@code io.argos.server.entity}).
 */
package io.argos.server.entity.api;

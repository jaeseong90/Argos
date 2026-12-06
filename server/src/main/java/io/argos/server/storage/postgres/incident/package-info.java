/* SPDX-License-Identifier: Apache-2.0 */

/**
 * PostgreSQL access to the incidents of ADR-0010 C-285 (8) (V026): {@link
 * io.argos.server.storage.postgres.incident.IncidentRepository} for {@code incidents}, {@code
 * incident_apps}, {@code incident_channels}, {@code incident_alerts} and {@code incident_timeline},
 * and {@link io.argos.server.storage.postgres.incident.IncidentSourceRepository} for the read-only
 * rows the timeline and "what changed" merge from the tables of other features ({@code
 * alert_events}, {@code events}, {@code commands}, {@code alert_event_captures}). Who may read or
 * change an incident is decided by {@code io.argos.server.incident}, not here.
 *
 * <p>Owner: C-285 (8) incidents.
 */
package io.argos.server.storage.postgres.incident;

/* SPDX-License-Identifier: Apache-2.0 */

/**
 * Incidents (ADR-0010 C-285 (8); 12 §5.11): the fixed rules ({@link
 * io.argos.server.incident.IncidentRules}: severities, statuses, limits, visibility, windows), the
 * service ({@link io.argos.server.incident.IncidentService}: declaration, changes, notes, linked
 * alerts, timeline, "what changed", postmortem, statistics), the merged timeline ({@link
 * io.argos.server.incident.IncidentTimeline}), the change filter ({@link
 * io.argos.server.incident.IncidentChanges}), the postmortem writer ({@link
 * io.argos.server.incident.PostmortemWriter}), the notifications ({@link
 * io.argos.server.incident.IncidentNotifier}) and the alert engine's hook (automatic declaration
 * and attachment). The REST resource is {@code io.argos.server.api.incidents}, the tables those of
 * PG V026 ({@code io.argos.server.storage.postgres.incident}).
 *
 * <p>Owner: C-285 (8) incidents.
 */
package io.argos.server.incident;

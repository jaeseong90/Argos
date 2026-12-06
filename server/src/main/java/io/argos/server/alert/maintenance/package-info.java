/* SPDX-License-Identifier: Apache-2.0 */

/**
 * Maintenance windows of the alert engine (ADR-0010 C-285 (2)): one-off and weekly windows whose
 * scope holds the notifications of the covered alerts while evaluation goes on, the schedule
 * arithmetic ({@link io.argos.server.alert.maintenance.MaintenanceSchedule}), the coverage of an
 * alert unit ({@link io.argos.server.alert.maintenance.MaintenanceCoverage}) and the service the
 * REST API calls.
 */
package io.argos.server.alert.maintenance;

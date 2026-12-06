// SPDX-License-Identifier: Apache-2.0
//
// Incident screens (docs/15 §9.20, ADR-0010 C-285 (8)): the list /incidents and one incident
// /incidents/:incidentId (lazy route chunks, screens.ts), the declaration button used by the alert
// screens, and the top bar count.
export { IncidentsPage } from './IncidentsPage';
export { IncidentPage } from './IncidentPage';
export { DeclareIncidentButton, type DeclareFromAlert } from './DeclareIncidentButton';

// SPDX-License-Identifier: Apache-2.0
//
// The change types of the recent change band (docs/26 §2.1.1 and §2.2, ADR-0011 C-326): the field
// of the fleet status answer that counts each type and the type key the events screen and the
// database's events tab filter on.

/** The change types in the band's order: [answer field, event type]. */
export const CHANGE_TYPES = [
  ['role_changes', 'role_change'],
  ['plan_cost_changes', 'plan_cost_change'],
  ['setting_changes', 'setting_change'],
  ['deadlocks', 'deadlock'],
  ['cloud_events', 'aws_event'],
] as const;

export type ChangeType = (typeof CHANGE_TYPES)[number][1];

/** The path of the area's changes screen (docs/26 §2.1.4). */
export const DATABASE_EVENTS_PATH = '/databases/events';

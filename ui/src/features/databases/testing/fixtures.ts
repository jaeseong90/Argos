// SPDX-License-Identifier: Apache-2.0
//
// Entity API answers for the Databases area tests, in the form of the entity API (docs/14 §4.23
// Entity, EntityRelation) and the metrics query API (§4.24, the `argos_integration_status` answer)
// that api/databases.ts checks. Test-only module. Ids are unsigned decimal strings.

/** An entity answer of GET /api/v1/entities (kind database unless overridden). */
export function dbEntity(
  id: string,
  identityKey: string,
  overrides: Record<string, unknown> = {},
): Record<string, unknown> {
  return {
    id,
    kind: 'database',
    name: identityKey.replace(/^[a-z0-9]+:\/\//, ''),
    identity_key: identityKey,
    env: null,
    tags: {},
    teams: [],
    app_id: null,
    instance_id: null,
    sources: ['discovery'],
    monitored: false,
    aliases: [],
    member_of: [],
    member_count: 0,
    first_seen: '2026-12-01T00:00:00.000Z',
    last_seen: '2026-12-07T09:00:00.000Z',
    ...overrides,
  };
}

/** A service entity (the other end of a `uses` relation). */
export function serviceRef(
  id: string,
  appId: number | null,
  name = `service-${id}`,
): Record<string, unknown> {
  return dbEntity(id, appId === null ? `app:${id}` : `app:${String(appId)}`, {
    kind: 'service',
    name,
    app_id: appId,
    sources: ['agent'],
  });
}

/** A relation as the entity API answers it, seen from the entity. */
export function relation(
  name: string,
  direction: 'in' | 'out',
  entity: Record<string, unknown>,
): Record<string, unknown> {
  return {
    relation: name,
    direction,
    entity,
    source: 'discovery',
    first_seen: '2026-12-01T00:00:00.000Z',
    last_seen: '2026-12-07T09:00:00.000Z',
  };
}

/**
 * A metrics query answer of `argos_integration_status` grouped by `db_instance`: one series per
 * address with its values over three steps (null: no point in that step).
 */
export function healthAnswer(
  series: readonly (readonly [address: string, values: readonly (number | null)[]])[],
): Record<string, unknown> {
  return {
    results: [
      {
        id: 'health',
        name: 'argos_integration_status',
        kind: series.length === 0 ? null : 'gauge',
        unit: '1',
        source: 'raw',
        step_seconds: 300,
        timestamps: ['2026-12-07T08:50:00Z', '2026-12-07T08:55:00Z', '2026-12-07T09:00:00Z'],
        series: series.map(([address, values]) => ({ group: { db_instance: address }, values })),
        truncated: false,
        series_read: series.length,
        warnings: [],
        error: null,
      },
    ],
  };
}

/** Ids of the fixtures (64-bit unsigned decimals, beyond Number.MAX_SAFE_INTEGER). */
export const DB_ORDERS = '18446744073709551615';
export const DB_BILLING = '9007199254740993';
export const DB_REPORTS = '42';

// SPDX-License-Identifier: Apache-2.0
//
// The device list grouped by site, device type, vendor or team (docs/26 §3.1.2, ADR-0011 C-327):
// one table per group under a heading with the group's name and its device counts per state (a
// word and a number each, never colour alone). Grouping works on the loaded rows (at most 1,000);
// a device of several teams appears under each of them; devices without the attribute go last.
import { useId, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import type { NetworkDeviceRow } from '../../api/network';
import { DataTable, type DataTableColumn } from '../../components/DataTable';
import { SafeText } from '../../components/SafeText';
import type { NetworkListGroup } from '../../state/networkUrlState';

import { DeviceType } from './NetworkListPage';

/** A group of the device list. */
export interface DeviceGroup {
  readonly key: string;
  /** The group's value as reported or typed (render with SafeText), or null for "none". */
  readonly value: string | null;
  readonly kind: NetworkListGroup;
  readonly rows: readonly NetworkDeviceRow[];
  readonly counts: Readonly<Record<string, number>>;
}

const STATE_ORDER = ['down', 'unresponsive', 'unknown', 'up', 'disabled'] as const;

function valuesOf(row: NetworkDeviceRow, group: NetworkListGroup): (string | null)[] {
  switch (group) {
    case 'site':
      return [row.location?.site ?? null];
    case 'type':
      return [row.type];
    case 'vendor':
      return [row.vendor];
    case 'team':
      return row.teams.length === 0 ? [null] : [...row.teams];
    default:
      return [null];
  }
}

/**
 * The rows in groups: by name (case-insensitive), the group without a value last.
 */
export function groupDevices(
  rows: readonly NetworkDeviceRow[],
  group: NetworkListGroup,
): DeviceGroup[] {
  const byKey = new Map<string, { value: string | null; rows: NetworkDeviceRow[] }>();
  for (const row of rows) {
    for (const value of valuesOf(row, group)) {
      const key = value === null ? '\u0000none' : value.toLowerCase();
      const entry = byKey.get(key) ?? { value, rows: [] };
      entry.rows.push(row);
      byKey.set(key, entry);
    }
  }
  return [...byKey.entries()]
    .sort(([a], [b]) => {
      if (a === '\u0000none') return 1;
      if (b === '\u0000none') return -1;
      return a < b ? -1 : a > b ? 1 : 0;
    })
    .map(([key, entry]) => {
      const counts: Record<string, number> = {};
      for (const row of entry.rows) {
        counts[row.state] = (counts[row.state] ?? 0) + 1;
      }
      return { key, value: entry.value, kind: group, rows: entry.rows, counts };
    });
}

export function DeviceGroups({
  groups,
  columns,
  onOpen,
}: {
  readonly groups: readonly DeviceGroup[];
  readonly columns: readonly DataTableColumn<NetworkDeviceRow>[];
  readonly onOpen: (row: NetworkDeviceRow) => void;
}) {
  const { t } = useTranslation(['common', 'network']);
  const titleBase = useId();
  if (groups.length === 0) {
    return <p className="ndm-muted">{t('network:list.noMatch.title')}</p>;
  }
  return (
    <div className="netarea-groups" data-testid="netarea-groups">
      {groups.map((group, index) => {
        const titleId = titleBase + String(index);
        const name: ReactNode =
          group.value === null ? (
            t('network:area.devices.ungrouped')
          ) : group.kind === 'type' ? (
            <DeviceType type={group.value} />
          ) : (
            <SafeText value={group.value} />
          );
        return (
          <section
            key={group.key}
            className="netarea-group"
            aria-labelledby={titleId}
            data-testid="netarea-group-section"
            data-total={group.rows.length}
          >
            <h3 className="netarea-group__title" id={titleId}>
              <span>{name}</span>
              <span className="netarea-group__counts" data-testid="netarea-group-counts">
                {STATE_ORDER.filter((state) => (group.counts[state] ?? 0) > 0).map((state) => (
                  <span key={state} className="netarea-count" data-state={state}>
                    {t(`network:state.device.${state}`)}{' '}
                    <span className="ndm-num">{group.counts[state]}</span>
                  </span>
                ))}
              </span>
            </h3>
            <DataTable
              tableId="network-devices-group"
              caption={t('network:list.caption')}
              columns={columns}
              rows={group.rows}
              rowKey={(row) => row.entity_id}
              onRowOpen={onOpen}
              rowAttributes={(row) => ({
                'data-entity-id': row.entity_id,
                'data-state': row.state,
              })}
            />
          </section>
        );
      })}
    </div>
  );
}

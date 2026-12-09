// SPDX-License-Identifier: Apache-2.0
//
// Server settings of a database (docs/21 §2 "서버 설정과 변경 이력", §8 (2) "설정", ADR-0011 C-306):
// by default only the values that differ from the engine default (and those waiting for a
// restart), because that is what explains "this server behaves differently"; "All" shows every
// setting. The change history (newest first, within the time range) answers "what changed before
// it got slow". Names and values come from the database: text only.
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';

import { SafeText } from '../../../components/SafeText';
import { Segmented } from '../../../components/Segmented';
import { useFormat } from '../../../i18n/format';

import {
  differsFromDefault,
  recentChanges,
  settingCounts,
  visibleSettings,
  type SettingChange,
  type SettingRow,
} from './settings';

export interface SettingsPanelProps {
  readonly rows: readonly SettingRow[];
  readonly changes: readonly SettingChange[];
  readonly mode: 'changed' | 'all';
  readonly onModeChange: (mode: 'changed' | 'all') => void;
  readonly q?: string;
  /** The time range (epoch ms) of the history. */
  readonly range: { readonly from: number; readonly to: number };
}

export function SettingsPanel({
  rows,
  changes,
  mode,
  onModeChange,
  q = '',
  range,
}: SettingsPanelProps) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const counts = useMemo(() => settingCounts(rows), [rows]);
  const shown = useMemo(() => visibleSettings(rows, mode, q), [rows, mode, q]);
  const history = useMemo(() => recentChanges(changes, range.from, range.to), [changes, range]);
  return (
    <div className="dbm-panel" data-testid="dbm-settings">
      <div className="dbm-toolbar">
        <Segmented
          ariaLabel={t('dbm:settings.view')}
          value={mode}
          options={[
            { value: 'changed', label: t('dbm:settings.changed', { count: counts.changed }) },
            { value: 'all', label: t('dbm:settings.all', { count: counts.all }) },
          ]}
          onChange={onModeChange}
          dense
          data-testid="dbm-settings-mode"
        />
        {counts.pendingRestart > 0 && (
          <span className="dbm-pending" data-testid="dbm-settings-pending">
            {t('dbm:settings.pendingCount', { count: counts.pendingRestart })}
          </span>
        )}
      </div>
      {shown.length === 0 ? (
        <p className="dbm-muted" data-testid="dbm-settings-empty">
          {mode === 'changed' ? t('dbm:settings.noneChanged') : t('dbm:settings.none')}
        </p>
      ) : (
        <table className="db-tags" data-testid="dbm-settings-table">
          <caption className="visually-hidden">{t('dbm:settings.title')}</caption>
          <thead>
            <tr>
              <th scope="col">{t('dbm:settings.name')}</th>
              <th scope="col">{t('dbm:settings.value')}</th>
              <th scope="col">{t('dbm:settings.default')}</th>
              <th scope="col">{t('dbm:settings.source')}</th>
              <th scope="col">{t('dbm:settings.lastChanged')}</th>
            </tr>
          </thead>
          <tbody>
            {shown.map((row) => {
              const differs = differsFromDefault(row);
              return (
                <tr key={row.name} data-testid="dbm-setting" data-differs={String(differs)}>
                  <td>
                    <SafeText value={row.name} mono />
                  </td>
                  <td className={differs === true ? 'dbm-setting-changed' : undefined}>
                    {row.value === null ? '—' : <SafeText value={row.value} mono />}
                    {row.unit !== null && (
                      <span className="dbm-muted">
                        {' '}
                        <SafeText value={row.unit} />
                      </span>
                    )}
                    {row.pendingRestart && (
                      <>
                        {' '}
                        <span className="dbm-pending">{t('dbm:settings.pendingRestart')}</span>
                      </>
                    )}
                  </td>
                  <td>
                    {row.defaultValue === null ? (
                      <span className="dbm-muted">{t('dbm:settings.defaultUnknown')}</span>
                    ) : (
                      <SafeText value={row.defaultValue} mono />
                    )}
                  </td>
                  <td>{row.source === null ? '—' : <SafeText value={row.source} />}</td>
                  <td className="dbm-num">
                    {row.lastChangedAt === null ? '—' : format.dateTime(row.lastChangedAt)}
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
      )}
      <section aria-label={t('dbm:settings.history')} data-testid="dbm-settings-history">
        <h3 className="dbm-install__purpose">{t('dbm:settings.history')}</h3>
        {history.length === 0 ? (
          <p className="dbm-muted">{t('dbm:settings.noHistory')}</p>
        ) : (
          <table className="db-tags">
            <thead>
              <tr>
                <th scope="col">{t('dbm:settings.when')}</th>
                <th scope="col">{t('dbm:settings.name')}</th>
                <th scope="col">{t('dbm:settings.from')}</th>
                <th scope="col">{t('dbm:settings.to')}</th>
              </tr>
            </thead>
            <tbody>
              {history.map((change, i) => (
                <tr
                  key={`${change.name}-${String(change.at)}-${String(i)}`}
                  data-testid="dbm-setting-change"
                >
                  <td className="dbm-num">{format.dateTime(change.at)}</td>
                  <td>
                    <SafeText value={change.name} mono />
                  </td>
                  <td>{change.from === null ? '—' : <SafeText value={change.from} mono />}</td>
                  <td>{change.to === null ? '—' : <SafeText value={change.to} mono />}</td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </section>
    </div>
  );
}

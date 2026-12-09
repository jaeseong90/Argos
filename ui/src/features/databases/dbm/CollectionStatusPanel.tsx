// SPDX-License-Identifier: Apache-2.0
//
// Collection status of a monitored database (docs/21 §5.2, §8 (2) "수집 상태", ADR-0011 C-306): per
// instance (a cluster has several), the connection state, server version and checks, and per
// collection item what it can do here (available / reduced / unavailable, as a word and a dot),
// why, and when it last succeeded. A reduced or unavailable item links to the SQL that fixes it
// (the setup SQL filtered to the item, or Administration › Database monitoring), because "reduced"
// often means empty data without an error (docs/21 §5.2), which must never look like "quiet".
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import type { MonitoringInstanceView, MonitoringView } from '../../../api/dbm';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';

import {
  capabilityOf,
  itemKind,
  sortItems,
  type CollectionItem,
  type InstallScript,
} from './collection';
import { InstallSqlPanel } from './InstallSqlPanel';

/** The view model of an instance's items. */
export function collectionItemsOf(instance: MonitoringInstanceView): CollectionItem[] {
  return sortItems(
    instance.items.map((item) => ({
      item: item.item,
      status: item.status,
      capability: null,
      reason: item.reason,
      lastRunAt: item.last_run_at === null ? null : Date.parse(item.last_run_at),
      lastOkAt: item.last_ok_at === null ? null : Date.parse(item.last_ok_at),
    })),
  );
}

export interface CollectionStatusPanelProps {
  readonly monitoring: MonitoringView;
  readonly now: number;
  /** The engine's setup SQL (null: not available yet). */
  readonly script?: InstallScript | null;
  /** Administration › Database monitoring, for administrators (null: ask one). */
  readonly manageHref?: string | null;
  readonly 'data-testid'?: string;
}

/** The text of a reason code: dbm reasons, then integration reasons, else the code. */
export function useCollectionReason(): (code: string | null) => string | null {
  const { t, i18n } = useTranslation(['common', 'dbm', 'integrations']);
  return (code) => {
    if (code === null) {
      return null;
    }
    if (i18n.exists(`dbm:collection.reason.${code}`)) {
      return t(`dbm:collection.reason.${code}` as never);
    }
    if (i18n.exists(`integrations:reason.${code}`)) {
      return t(`integrations:reason.${code}` as never);
    }
    return code;
  };
}

export function CollectionStatusPanel({
  monitoring,
  now,
  script = null,
  manageHref = null,
  'data-testid': testId = 'dbm-collection',
}: CollectionStatusPanelProps) {
  const { t, i18n } = useTranslation(['common', 'dbm', 'integrations']);
  const format = useFormat();
  const reasonText = useCollectionReason();
  const [fixItem, setFixItem] = useState<string | null>(null);
  const itemName = (id: string): string => {
    const key = `dbm:collection.item.${itemKind(id)}`;
    return i18n.exists(key) ? t(key as never) : id;
  };
  const when = (ms: number | null): string => (ms === null ? '—' : format.relative(ms, now));
  if (!monitoring.monitored || monitoring.instances.length === 0) {
    return (
      <p className="dbm-muted" data-testid={`${testId}-unmonitored`}>
        {t('dbm:collection.notMonitored')}
      </p>
    );
  }
  return (
    <div className="dbm-panel" data-testid={testId} data-overall={monitoring.overall}>
      {monitoring.instances.map((instance) => {
        const items = collectionItemsOf(instance);
        return (
          <section
            key={instance.entity_id}
            className="dbm-panel dbm-card"
            aria-label={t('dbm:collection.instance')}
            data-testid={`${testId}-instance`}
            data-state={instance.state}
          >
            <div className="dbm-facts">
              <span className="dbm-fact">
                <span className="dbm-fact__label">{t('dbm:collection.instance')}</span>
                <SafeText value={instance.name} mono />
              </span>
              <span className="dbm-fact">
                <span className="dbm-fact__label">{t('dbm:collection.state')}</span>
                <span data-testid={`${testId}-state`}>
                  {t(`dbm:collection.connState.${instance.state}`)}
                </span>
              </span>
              {instance.server_version !== null && (
                <span className="dbm-fact">
                  <span className="dbm-fact__label">{t('dbm:collection.version')}</span>
                  <SafeText value={instance.server_version} mono />
                </span>
              )}
              <span className="dbm-fact">
                <span className="dbm-fact__label">{t('dbm:collection.lastCheck')}</span>
                <span>
                  {when(
                    instance.last_check_at === null ? null : Date.parse(instance.last_check_at),
                  )}
                </span>
              </span>
              {instance.reason !== null && (
                <span className="dbm-fact" data-testid={`${testId}-instance-reason`}>
                  <span className="dbm-fact__label">{t('dbm:collection.reasonLabel')}</span>
                  <span>{reasonText(instance.reason)}</span>
                </span>
              )}
            </div>
            <div role="table" aria-label={t('dbm:collection.items')}>
              <div role="row" className="dbm-item dbm-lock-head">
                <span role="columnheader">{t('dbm:collection.item.title')}</span>
                <span role="columnheader">{t('dbm:collection.capability')}</span>
                <span role="columnheader">{t('dbm:collection.reasonLabel')}</span>
                <span role="columnheader">{t('dbm:collection.lastOk')}</span>
              </div>
              {items.map((item) => {
                const capability = capabilityOf(item);
                const needsFix = capability === 'reduced' || capability === 'unavailable';
                return (
                  <div
                    key={item.item}
                    role="row"
                    className="dbm-item"
                    data-testid={`${testId}-item`}
                    data-item={item.item}
                    data-capability={capability ?? 'unknown'}
                  >
                    <span role="cell">{itemName(item.item)}</span>
                    <span role="cell">
                      <span className={`dbm-cap dbm-cap--${capability ?? 'unknown'}`}>
                        {t(`dbm:collection.cap.${capability ?? 'unknown'}`)}
                      </span>
                    </span>
                    <span role="cell">
                      {item.reason === null ? (
                        <span className="dbm-muted">—</span>
                      ) : (
                        <span data-testid={`${testId}-reason`}>{reasonText(item.reason)}</span>
                      )}
                      {needsFix && (
                        <>
                          {' '}
                          {script !== null ? (
                            <button
                              type="button"
                              className="dbm-text-button"
                              aria-expanded={fixItem === item.item}
                              onClick={() => {
                                setFixItem((prev) => (prev === item.item ? null : item.item));
                              }}
                              data-testid={`${testId}-fix`}
                            >
                              {t('dbm:collection.fixSql')}
                            </button>
                          ) : manageHref !== null ? (
                            <Link to={manageHref} data-testid={`${testId}-fix-link`}>
                              {t('dbm:collection.fixSql')}
                            </Link>
                          ) : (
                            <span className="dbm-muted" data-testid={`${testId}-ask`}>
                              {t('dbm:collection.askAdmin')}
                            </span>
                          )}
                        </>
                      )}
                    </span>
                    <span role="cell" className="dbm-muted">
                      {when(item.lastOkAt)}
                    </span>
                  </div>
                );
              })}
            </div>
            {fixItem !== null && items.some((i) => i.item === fixItem) && (
              <InstallSqlPanel script={script} item={fixItem} data-testid={`${testId}-fix-sql`} />
            )}
          </section>
        );
      })}
    </div>
  );
}

// SPDX-License-Identifier: Apache-2.0
//
// The alert setup health check (ADR-0010 C-285 (5), `GET /alerts/health`): the settings that would
// keep an alert from reaching anyone during an outage, most severe first, each with what is wrong,
// its target and a button to the screen that fixes it. The server already keeps the findings to
// what the user may see (global objects only for the 'all' application scope). Target names are
// operator text or application names (SafeText, SEC-60).
import type { UseQueryResult } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';

import type { AlertHealth, AlertHealthFinding } from '../../../api/alerts';
import { errorInfo } from '../../../api/errors';
import { Card } from '../../../components/Card';
import { DataTable, type DataTableColumn } from '../../../components/DataTable';
import { EmptyState } from '../../../components/EmptyState';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { SafeText } from '../../../components/SafeText';
import { MISSING_DASH } from '../../../utils/missing';

/** The in-app path of a finding's link (the server sends a path; anything else is not followed). */
export function healthLink(link: string): string | null {
  return link.startsWith('/') && !link.startsWith('//') ? link : null;
}

export function HealthTab({ query }: { readonly query: UseQueryResult<AlertHealth> }) {
  const { t } = useTranslation(['common', 'alerts']);
  const navigate = useNavigate();
  const columns: DataTableColumn<AlertHealthFinding>[] = [
    {
      id: 'severity',
      header: t('alerts:health.column.severity'),
      value: (f) => f.severity,
      width: 110,
      render: (f) => (
        <span className={`alerts-health__severity alerts-health__severity--${f.severity}`}>
          {t(`alerts:health.severity.${f.severity}`)}
        </span>
      ),
    },
    {
      id: 'kind',
      header: t('alerts:health.column.kind'),
      value: (f) => t(`alerts:health.kind.${f.kind}`),
      grow: 2,
      minWidth: 240,
      maxLines: 2,
    },
    {
      id: 'target',
      header: t('alerts:health.column.target'),
      value: (f) => f.target_name ?? null,
      grow: 1,
      minWidth: 160,
      render: (f) =>
        f.target_name === null ? (
          <span className="alerts-muted">{t(`alerts:health.target.${f.target_type}`)}</span>
        ) : (
          <SafeText value={f.target_name} maxLines={1} />
        ),
    },
    {
      id: 'fix',
      header: t('alerts:health.column.fix'),
      value: () => null,
      width: 120,
      align: 'end',
      render: (f) => {
        const href = healthLink(f.link);
        return href === null ? (
          MISSING_DASH
        ) : (
          <button
            type="button"
            className="control-button control-button--dense"
            onClick={() => {
              void navigate(href);
            }}
            data-testid="alerts-health-fix"
          >
            {t('alerts:health.fix')}
          </button>
        );
      },
    },
  ];
  const report = query.data;
  return (
    <Card
      id="alerts-health"
      title={t('alerts:health.title')}
      description={t('alerts:health.description')}
      flush
      data-testid="alerts-health"
      actions={
        report === undefined ? null : (
          <span className="alerts-pinned__counts" data-testid="alerts-health-counts">
            <span className="alerts-count alerts-count--critical" data-count={report.critical}>
              {t('alerts:health.count.critical', { count: report.critical })}
            </span>
            <span className="alerts-count alerts-count--warn" data-count={report.warn}>
              {t('alerts:health.count.warn', { count: report.warn })}
            </span>
            <span className="alerts-count alerts-count--zero" data-count={report.info}>
              {t('alerts:health.count.info', { count: report.info })}
            </span>
          </span>
        )
      }
    >
      {query.isError ? (
        <ErrorState
          error={errorInfo(query.error)}
          onRetry={() => {
            void query.refetch();
          }}
          data-testid="alerts-health-error"
        />
      ) : query.isPending ? (
        <LoadingState variant="table" data-testid="alerts-health-loading" />
      ) : report === undefined || report.findings.length === 0 ? (
        <EmptyState
          icon={<span className="alerts-ok-icon" />}
          title={t('alerts:health.empty.title')}
          description={t('alerts:health.empty.description')}
          data-testid="alerts-health-empty"
        />
      ) : (
        <DataTable
          tableId="alerts-health"
          caption={t('alerts:health.caption')}
          columns={columns}
          rows={report.findings}
          rowKey={(f) => `${f.kind}|${f.target_type}|${f.target_id ?? ''}`}
          rowAttributes={(f) => ({ 'data-kind': f.kind, 'data-severity': f.severity })}
        />
      )}
    </Card>
  );
}

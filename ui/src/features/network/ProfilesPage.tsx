// SPDX-License-Identifier: Apache-2.0
//
// Device profiles `/network/profiles` (docs/24 §4, §12.6, ADR-0011 C-307): every profile the server
// loaded, built-in or the operator's own (a user profile of the same name replaces the built-in
// one), with its vendor, device type, the sysObjectID patterns it matches, what it extends, how
// many metrics it defines and how many devices use it. Files that failed to load are listed with
// their errors first; administrators reload the profile folder without a restart.
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { errorInfo } from '../../api/errors';
import {
  networkKeys,
  reloadNetworkProfiles,
  useNetworkProfiles,
  type NetworkProfile,
} from '../../api/network';
import { Card } from '../../components/Card';
import { COLUMN_WIDTH, DataTable, type DataTableColumn } from '../../components/DataTable';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { NavIcon } from '../../components/NavIcon';
import { Notice } from '../../components/Notice';
import { PageHeader } from '../../components/PageHeader';
import { Segmented } from '../../components/Segmented';
import { hrefWithState } from '../../routes/navigation';
import { useCan } from '../../state/permissions';
import { useUrlState } from '../../state/useUrlState';
import { MISSING_DASH } from '../../utils/missing';

import { DeviceType } from './NetworkListPage';
import { NETWORK_PATH } from './paths';

import '../../components/controls.css';
import './network.css';

type OriginFilter = 'all' | 'builtin' | 'user' | 'used';

export function ProfilesPage() {
  const { t } = useTranslation(['common', 'network']);
  const { state } = useUrlState();
  const canManage = useCan('network.manage');
  const client = useQueryClient();
  const query = useNetworkProfiles();
  const [origin, setOrigin] = useState<OriginFilter>('all');
  const reload = useMutation({
    mutationFn: reloadNetworkProfiles,
    onSuccess: (answer) => {
      client.setQueryData(networkKeys.profiles(), answer);
      void client.invalidateQueries({ queryKey: networkKeys.all() });
    },
  });
  const data = query.data?.data;
  const rows = useMemo(
    () =>
      (data?.profiles ?? []).filter((profile) =>
        origin === 'all'
          ? true
          : origin === 'used'
            ? profile.devices > 0
            : profile.origin === origin,
      ),
    [data, origin],
  );
  const columns: DataTableColumn<NetworkProfile>[] = [
    {
      id: 'name',
      header: t('network:profiles.col.name'),
      value: (row) => row.name,
      sortable: true,
      grow: 1,
      minWidth: 160,
      render: (row) => (
        <span className="ndm-name-cell">
          <span className="ndm-mono" data-testid="ndm-profile-name">
            {row.name}
          </span>
          {row.overrides_builtin && (
            <span className="pill pill--warn" data-testid="ndm-profile-overrides">
              {t('network:profiles.overrides')}
            </span>
          )}
        </span>
      ),
    },
    {
      id: 'origin',
      header: t('network:profiles.col.origin'),
      value: (row) => row.origin,
      sortable: true,
      width: 104,
      render: (row) => (
        <span className="pill" data-origin={row.origin}>
          {row.origin === 'builtin' ? t('network:profiles.builtin') : t('network:profiles.user')}
        </span>
      ),
    },
    {
      id: 'vendor',
      header: t('network:profiles.col.vendor'),
      value: (row) => row.vendor,
      sortable: true,
      width: 140,
    },
    {
      id: 'type',
      header: t('network:profiles.col.type'),
      value: (row) => row.type,
      sortable: true,
      width: 120,
      render: (row) => <DeviceType type={row.type} />,
    },
    {
      id: 'devices',
      header: t('network:profiles.col.devices'),
      value: (row) => row.devices,
      kind: 'count',
      sortable: true,
      width: COLUMN_WIDTH.number,
      align: 'end',
    },
    {
      id: 'metrics',
      header: t('network:profiles.col.metrics'),
      value: (row) => row.metrics,
      kind: 'count',
      sortable: true,
      width: COLUMN_WIDTH.number,
      align: 'end',
    },
    {
      id: 'match',
      header: t('network:profiles.col.match'),
      value: (row) => row.sys_object_ids.join(' '),
      grow: 1,
      minWidth: 180,
      render: (row) =>
        row.sys_object_ids.length === 0 ? (
          <span className="ndm-muted">{t('network:profiles.noMatch')}</span>
        ) : (
          <span className="ndm-cell-stack ndm-mono">
            {row.sys_object_ids.slice(0, 3).map((oid) => (
              <span key={oid}>{oid}</span>
            ))}
            {row.sys_object_ids.length > 3 && (
              <span className="ndm-muted">
                {t('network:profiles.more', { count: row.sys_object_ids.length - 3 })}
              </span>
            )}
          </span>
        ),
    },
    {
      id: 'chain',
      header: t('network:profiles.col.extends'),
      value: (row) => row.chain.join(' '),
      width: 180,
      render: (row) =>
        row.chain.length === 0 ? (
          <span className="ndm-muted">{MISSING_DASH}</span>
        ) : (
          <span className="ndm-mono">{row.chain.join(' › ')}</span>
        ),
    },
    {
      id: 'version',
      header: t('network:profiles.col.version'),
      value: (row) => row.profile_version,
      width: 72,
      align: 'end',
      defaultHidden: true,
    },
    {
      id: 'description',
      header: t('network:profiles.col.description'),
      value: (row) => row.description,
      grow: 2,
      minWidth: 200,
      defaultHidden: true,
    },
  ];
  return (
    <section className="ndm" aria-labelledby="ndm-profiles-title" data-testid="ndm-profiles-page">
      <Link
        className="ndm-back"
        to={hrefWithState(NETWORK_PATH, state)}
        data-testid="ndm-profiles-back"
      >
        <span className="ndm-back__icon" aria-hidden="true">
          <NavIcon name="arrow-left" />
        </span>
        {t('network:device.back')}
      </Link>
      <PageHeader
        title={t('network:profiles.title')}
        titleId="ndm-profiles-title"
        description={t('network:profiles.description')}
        actions={
          canManage ? (
            <button
              type="button"
              className="control-button"
              disabled={reload.isPending}
              onClick={() => {
                reload.mutate();
              }}
              data-testid="ndm-profiles-reload"
            >
              {reload.isPending ? t('network:profiles.reloading') : t('network:profiles.reload')}
            </button>
          ) : undefined
        }
      />
      {reload.isSuccess && (
        <Notice tone="success" live="polite" data-testid="ndm-profiles-reloaded">
          {t('network:profiles.reloaded', { count: reload.data.data.profiles.length })}
        </Notice>
      )}
      {reload.isError && <ErrorState error={errorInfo(reload.error)} compact />}
      {data !== undefined && data.problems.length > 0 && (
        <Notice
          tone="error"
          title={t('network:profiles.problems', { count: data.problems.length })}
          data-testid="ndm-profiles-problems"
        >
          <ul className="ndm-steps">
            {data.problems.map((problem) => (
              <li key={`${problem.origin}:${problem.file}`} data-testid="ndm-profile-problem">
                <span className="ndm-mono">{problem.file}</span>
                <span className="pill">
                  {problem.origin === 'builtin'
                    ? t('network:profiles.builtin')
                    : t('network:profiles.user')}
                </span>
                <span>{problem.errors.join(' · ')}</span>
              </li>
            ))}
          </ul>
        </Notice>
      )}
      {data !== undefined && data.builtin_conflicts.length > 0 && (
        <Notice tone="info" data-testid="ndm-profiles-conflicts">
          {t('network:profiles.conflicts')}{' '}
          <span className="ndm-mono">{data.builtin_conflicts.join(', ')}</span>
        </Notice>
      )}
      <Card
        title={t('network:profiles.caption')}
        flush={data !== undefined}
        toolbar={
          <Segmented<OriginFilter>
            ariaLabel={t('network:profiles.filter')}
            value={origin}
            options={(['all', 'builtin', 'user', 'used'] as const).map((value) => ({
              value,
              label: t(`network:profiles.origin.${value}`),
            }))}
            onChange={setOrigin}
            dense
            data-testid="ndm-profiles-origin"
          />
        }
        data-testid="ndm-profiles"
      >
        {data === undefined ? (
          query.isPending ? (
            <LoadingState variant="table" slowHint="wait" />
          ) : (
            <ErrorState
              error={errorInfo(query.error)}
              onRetry={() => {
                void query.refetch();
              }}
            />
          )
        ) : (
          <DataTable
            tableId="network-profiles"
            caption={t('network:profiles.caption')}
            columns={columns}
            rows={rows}
            rowKey={(row) => `${row.origin}:${row.name}`}
            sort={{ id: 'devices', desc: true }}
            rowAttributes={(row) => ({ 'data-origin': row.origin, 'data-name': row.name })}
            empty={{ title: t('network:profiles.none') }}
          />
        )}
      </Card>
    </section>
  );
}

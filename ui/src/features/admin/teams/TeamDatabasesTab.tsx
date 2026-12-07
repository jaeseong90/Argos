// SPDX-License-Identifier: Apache-2.0
//
// The "Databases" tab of a team (docs/15 §9.10, ADR-0011 C-289, C-295 (1)): the database entities
// assigned to the team (members see them and their monitoring data; the team tag of each names
// the team) and the dialog that replaces the set. Data: `GET /api/v1/admin/teams/{id}/entities`,
// the database search of the catalog (`GET /api/v1/entities?kind=database&q=`, at most 200 rows:
// the dialog says to refine beyond), `PUT /api/v1/admin/teams/{id}/entities` (audited as
// TEAM_ENTITIES_CHANGED). The server refuses more than 200 databases, a non-database entity and an
// unknown one; the dialog keeps the choice and names the problem. Names and addresses are
// collected strings (SafeText only).
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';

import {
  databaseAddress,
  ENTITY_PAGE_MAX,
  entityKeys,
  listEntities,
  replaceTeamDatabases,
  tagValue,
  TEAM_DATABASES_MAX,
  useTeamDatabases,
  type Entity,
} from '../../../api/entities';
import { errorInfo, isApiError } from '../../../api/errors';
import { DataTable, type DataTableColumn } from '../../../components/DataTable';
import { EmptyState } from '../../../components/EmptyState';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { SafeText } from '../../../components/SafeText';
import { TimeCell } from '../common/cells';
import { ConfirmDialog } from '../common/ConfirmDialog';

/** The message of a refused save, or null when the dialog's generic error applies. */
export function saveProblem(error: unknown): 'not_database' | 'not_found' | 'limit' | null {
  if (!isApiError(error) || error.status !== 400) {
    return null;
  }
  if (error.hasDetail('not_database', 'entity_ids')) {
    return 'not_database';
  }
  if (error.hasDetail('not_found', 'entity_ids')) {
    return 'not_found';
  }
  // The text key is not `too_many`: i18next reads a `_many` ending as a plural form.
  return error.hasDetail('too_many', 'entity_ids') ? 'limit' : null;
}

export function TeamDatabasesTab({ teamId }: { readonly teamId: string }) {
  const { t } = useTranslation(['common', 'admin', 'entities']);
  const client = useQueryClient();
  const assigned = useTeamDatabases(teamId);
  const [editing, setEditing] = useState<string[] | null>(null);
  const [search, setSearch] = useState('');
  const [pending, setPending] = useState(false);
  const [saveError, setSaveError] = useState<unknown>(null);
  const [saved, setSaved] = useState(false);

  const columns: DataTableColumn<Entity>[] = [
    {
      id: 'name',
      header: t('entities:teamDatabases.column.name'),
      value: (row) => row.name,
      width: 200,
      grow: 1,
      render: (row) => <SafeText value={row.name} data-testid="team-database-name" />,
    },
    {
      id: 'address',
      header: t('entities:teamDatabases.column.address'),
      value: (row) => databaseAddress(row.identityKey),
      width: 220,
      grow: 1,
      render: (row) => <SafeText value={databaseAddress(row.identityKey)} mono />,
    },
    {
      id: 'vendor',
      header: t('entities:teamDatabases.column.vendor'),
      value: (row) => tagValue(row, 'db_vendor') ?? '',
      width: 120,
      render: (row) => <SafeText value={tagValue(row, 'db_vendor')} peek={false} />,
    },
    {
      id: 'monitoring',
      header: t('entities:teamDatabases.column.monitoring'),
      value: (row) => (row.monitored ? 1 : 0),
      width: 140,
      render: (row) => (
        <span data-testid="team-database-monitored" data-monitored={row.monitored}>
          {row.monitored ? t('entities:related.monitored') : t('entities:related.notMonitored')}
        </span>
      ),
    },
    {
      id: 'lastSeen',
      header: t('entities:teamDatabases.column.lastSeen'),
      value: (row) => row.lastSeen,
      width: 150,
      render: (row) => <TimeCell iso={row.lastSeen} />,
    },
  ];

  const rows = assigned.data ?? [];
  let body;
  if (assigned.isPending) {
    body = <LoadingState variant="table" rows={3} data-testid="team-databases-loading" />;
  } else if (assigned.isError) {
    body = (
      <ErrorState
        compact
        error={errorInfo(assigned.error)}
        onRetry={() => {
          void assigned.refetch();
        }}
        data-testid="team-databases-error"
      />
    );
  } else if (rows.length === 0) {
    body = (
      <EmptyState
        compact
        title={t('entities:teamDatabases.none')}
        description={t('entities:teamDatabases.noneHint')}
        data-testid="team-databases-empty"
      />
    );
  } else {
    body = (
      <DataTable
        tableId="team-databases"
        caption={t('entities:teamDatabases.title')}
        columns={columns}
        rows={rows}
        rowKey={(row) => row.id}
        dataComplete
        rowAttributes={(row) => ({ 'data-entity-id': row.id })}
      />
    );
  }

  const problem = saveProblem(saveError);
  const over = editing !== null && editing.length > TEAM_DATABASES_MAX;

  return (
    <div className="admin-team-panel" data-testid="team-databases-tab">
      <div className="admin-toolbar">
        <span className="admin-muted" data-testid="team-databases-count">
          {t('entities:teamDatabases.count', { count: rows.length })}
        </span>
        <button
          type="button"
          className="control-button"
          disabled={assigned.isPending || assigned.isError}
          onClick={() => {
            setEditing(rows.map((r) => r.id));
            setSearch('');
            setSaveError(null);
            setSaved(false);
          }}
          data-testid="team-databases-edit"
        >
          {t('entities:teamDatabases.edit')}
        </button>
      </div>
      <p className="admin-note">{t('entities:teamDatabases.note')}</p>
      {saved ? (
        <p className="admin-note" role="status" data-testid="team-databases-saved">
          {t('entities:teamDatabases.saved')}
        </p>
      ) : null}
      {body}
      <ConfirmDialog
        open={editing !== null}
        title={t('entities:teamDatabases.picker.title')}
        impact={t('entities:teamDatabases.note')}
        okLabel={t('entities:teamDatabases.picker.save')}
        okDisabled={over}
        pending={pending}
        error={problem === null ? saveError : null}
        onCancel={() => {
          setEditing(null);
          setSaveError(null);
        }}
        onOk={() => {
          if (editing === null) {
            return;
          }
          setPending(true);
          setSaveError(null);
          replaceTeamDatabases(teamId, editing)
            .then((next) => {
              client.setQueryData(entityKeys.teamDatabases(teamId), next);
              void client.invalidateQueries({ queryKey: entityKeys.all() });
              setEditing(null);
              setSaved(true);
            })
            .catch((error: unknown) => {
              setSaveError(error);
            })
            .finally(() => {
              setPending(false);
            });
        }}
      >
        {problem === null ? null : (
          <p className="admin-error" role="alert" data-testid="team-databases-problem">
            {t(`entities:teamDatabases.error.${problem}`, { max: TEAM_DATABASES_MAX })}
          </p>
        )}
        {editing === null ? null : (
          <DatabasePicker
            value={editing}
            known={rows}
            search={search}
            onSearch={setSearch}
            onChange={setEditing}
          />
        )}
        {over ? (
          <p className="admin-error" role="alert" data-testid="team-databases-limit">
            {t('entities:teamDatabases.picker.limit', { max: TEAM_DATABASES_MAX })}
          </p>
        ) : null}
      </ConfirmDialog>
    </div>
  );
}

function DatabasePicker({
  value,
  known,
  search,
  onSearch,
  onChange,
}: {
  readonly value: readonly string[];
  /** The databases assigned now (listed first, also when the search leaves them out). */
  readonly known: readonly Entity[];
  readonly search: string;
  readonly onSearch: (text: string) => void;
  readonly onChange: (ids: string[]) => void;
}) {
  const { t } = useTranslation(['common', 'entities']);
  const q = search.trim();
  const found = useQuery({
    queryKey: entityKeys.search('database', q),
    queryFn: ({ signal }) =>
      listEntities(
        { kind: 'database', q: q === '' ? undefined : q, limit: ENTITY_PAGE_MAX },
        signal,
      ),
    staleTime: 10_000,
  });
  const shown = useMemo(() => {
    const byId = new Map<string, Entity>();
    for (const e of known) {
      if (value.includes(e.id)) {
        byId.set(e.id, e);
      }
    }
    for (const e of found.data?.items ?? []) {
      byId.set(e.id, e);
    }
    return [...byId.values()];
  }, [known, value, found.data]);
  const toggle = (id: string, on: boolean): void => {
    const next = on ? [...value, id] : value.filter((v) => v !== id);
    onChange([...new Set(next)]);
  };
  return (
    <span className="admin-field" data-testid="team-databases-picker">
      <input
        className="admin-input"
        type="search"
        value={search}
        maxLength={128}
        placeholder={t('entities:teamDatabases.picker.searchPlaceholder')}
        aria-label={t('entities:teamDatabases.picker.search')}
        onChange={(event) => {
          onSearch(event.target.value);
        }}
        data-testid="team-databases-search"
      />
      <span className="admin-muted" data-testid="team-databases-selected">
        {t('entities:teamDatabases.picker.selected', { count: value.length })}
      </span>
      {found.isError ? (
        <ErrorState
          compact
          error={errorInfo(found.error)}
          onRetry={() => {
            void found.refetch();
          }}
          data-testid="team-databases-search-error"
        />
      ) : null}
      <fieldset className="admin-access__list" aria-label={t('entities:teamDatabases.title')}>
        {found.isPending && shown.length === 0 ? (
          <span className="admin-muted" role="status">
            {t('entities:teamDatabases.picker.loading')}
          </span>
        ) : shown.length === 0 ? (
          <span className="admin-muted" data-testid="team-databases-no-match">
            {t('entities:teamDatabases.picker.noMatch')}
          </span>
        ) : (
          shown.map((db) => (
            <label key={db.id} className="admin-field admin-field--inline">
              <input
                type="checkbox"
                checked={value.includes(db.id)}
                onChange={(event) => {
                  toggle(db.id, event.target.checked);
                }}
                data-testid={`team-database-option-${db.id}`}
              />
              <span>
                <SafeText value={db.name} />{' '}
                <SafeText
                  value={databaseAddress(db.identityKey)}
                  mono
                  peek={false}
                  className="admin-muted"
                />
              </span>
            </label>
          ))
        )}
      </fieldset>
      {found.data?.nextCursor !== null && found.data?.nextCursor !== undefined ? (
        <span className="admin-muted" data-testid="team-databases-more">
          {t('entities:teamDatabases.picker.moreResults')}
        </span>
      ) : null}
    </span>
  );
}

// SPDX-License-Identifier: Apache-2.0
//
// The "Hosts" tab of a team (docs/15 §9.10, docs/27 §3.3.9, ADR-0011 C-341 (1)): the host entities
// assigned to the team (members see them and their metrics and logs; a host-down incident names
// the team without a routing policy), a link to the host list filtered by the team, and the dialog
// that replaces the set. A host token's teams are added to each host it binds, so most hosts get
// their team there; this tab is for the rest and for changes. Data: `GET
// /api/v1/admin/teams/{id}/entities?kind=host`, the host search of the catalog (`GET
// /api/v1/entities?kind=host&q=`, at most 200 rows: the dialog says to refine beyond), `PUT
// /api/v1/admin/teams/{id}/entities?kind=host` (the team's databases stay; audited as
// TEAM_ENTITIES_CHANGED). The server refuses more than 200 hosts, an entity that is not a host and
// an unknown one; the dialog keeps the choice and names the problem. Host names and environments
// are collected strings (SafeText only).
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router';

import {
  ENTITY_PAGE_MAX,
  entityKeys,
  listEntities,
  replaceTeamHosts,
  TEAM_HOSTS_MAX,
  useTeamHosts,
  type Entity,
} from '../../../api/entities';
import { errorInfo, isApiError } from '../../../api/errors';
import { DataTable, type DataTableColumn } from '../../../components/DataTable';
import { EmptyState } from '../../../components/EmptyState';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { SafeLink } from '../../../components/SafeLink';
import { SafeText } from '../../../components/SafeText';
import { hostPath, HOSTS_PATH } from '../../infra/paths';
import { TimeCell } from '../common/cells';
import { ConfirmDialog } from '../common/ConfirmDialog';

/** The host list filtered by one team (the list's `team` URL key, by name). */
export function teamHostsPath(teamName: string): string {
  return `${HOSTS_PATH}?team=${encodeURIComponent(teamName)}`;
}

/** The message of a refused save, or null when the dialog's generic error applies. */
export function hostSaveProblem(error: unknown): 'not_host' | 'not_found' | 'limit' | null {
  if (!isApiError(error) || error.status !== 400) {
    return null;
  }
  if (error.hasDetail('not_host', 'entity_ids')) {
    return 'not_host';
  }
  if (error.hasDetail('not_found', 'entity_ids')) {
    return 'not_found';
  }
  // The text key is not `too_many`: i18next reads a `_many` ending as a plural form.
  return error.hasDetail('too_many', 'entity_ids') ? 'limit' : null;
}

/** The host's sources as the host list names them (host agent, EC2, Java agent). */
function SourcesCell({ sources }: { readonly sources: readonly string[] }) {
  const { t } = useTranslation(['infra']);
  const known = sources.filter(
    (source): source is 'host_agent' | 'ec2' | 'java_agent' =>
      source === 'host_agent' || source === 'ec2' || source === 'java_agent',
  );
  return known.length === 0 ? (
    <span className="admin-muted">—</span>
  ) : (
    <>{known.map((source) => t(`infra:source.${source}`)).join(', ')}</>
  );
}

export function TeamHostsTab({
  team,
}: {
  readonly team: { readonly id: string; readonly name: string };
}) {
  const { t } = useTranslation(['common', 'admin', 'entities', 'infra']);
  const client = useQueryClient();
  const navigate = useNavigate();
  const assigned = useTeamHosts(team.id);
  const [editing, setEditing] = useState<string[] | null>(null);
  const [search, setSearch] = useState('');
  const [pending, setPending] = useState(false);
  const [saveError, setSaveError] = useState<unknown>(null);
  const [saved, setSaved] = useState(false);

  const columns: DataTableColumn<Entity>[] = [
    {
      id: 'name',
      header: t('entities:teamHosts.column.name'),
      value: (row) => row.name,
      width: 220,
      grow: 1,
      render: (row) => (
        <Link to={hostPath(row.id)} data-testid="team-host-link">
          <SafeText value={row.name} />
        </Link>
      ),
    },
    {
      id: 'env',
      header: t('entities:teamHosts.column.env'),
      value: (row) => row.env ?? '',
      width: 140,
      render: (row) => <SafeText value={row.env} peek={false} />,
    },
    {
      id: 'sources',
      header: t('entities:teamHosts.column.sources'),
      value: (row) => row.sources.join(','),
      width: 200,
      render: (row) => <SourcesCell sources={row.sources} />,
    },
    {
      id: 'lastSeen',
      header: t('entities:teamHosts.column.lastSeen'),
      value: (row) => row.lastSeen,
      width: 150,
      render: (row) => <TimeCell iso={row.lastSeen} />,
    },
  ];

  const rows = assigned.data ?? [];
  let body;
  if (assigned.isPending) {
    body = <LoadingState variant="table" rows={3} data-testid="team-hosts-loading" />;
  } else if (assigned.isError) {
    body = (
      <ErrorState
        compact
        error={errorInfo(assigned.error)}
        onRetry={() => {
          void assigned.refetch();
        }}
        data-testid="team-hosts-error"
      />
    );
  } else if (rows.length === 0) {
    body = (
      <EmptyState
        compact
        title={t('entities:teamHosts.none')}
        description={t('entities:teamHosts.noneHint')}
        data-testid="team-hosts-empty"
      />
    );
  } else {
    body = (
      <DataTable
        tableId="team-hosts"
        caption={t('entities:teamHosts.title')}
        columns={columns}
        rows={rows}
        rowKey={(row) => row.id}
        dataComplete
        rowAttributes={(row) => ({ 'data-entity-id': row.id })}
      />
    );
  }

  const problem = hostSaveProblem(saveError);
  const over = editing !== null && editing.length > TEAM_HOSTS_MAX;

  return (
    <div className="admin-team-panel" data-testid="team-hosts-tab">
      <div className="admin-toolbar">
        <span className="admin-muted" data-testid="team-hosts-count">
          {t('entities:teamHosts.count', { count: rows.length })}
        </span>
        {rows.length === 0 ? null : (
          <SafeLink
            href={teamHostsPath(team.name)}
            onNavigate={(path) => {
              void navigate(path);
            }}
            data-testid="team-hosts-list-link"
          >
            {t('entities:teamHosts.openList')}
          </SafeLink>
        )}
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
          data-testid="team-hosts-edit"
        >
          {t('entities:teamHosts.edit')}
        </button>
      </div>
      <p className="admin-note">{t('entities:teamHosts.note')}</p>
      {saved ? (
        <p className="admin-note" role="status" data-testid="team-hosts-saved">
          {t('entities:teamHosts.saved')}
        </p>
      ) : null}
      {body}
      <ConfirmDialog
        open={editing !== null}
        title={t('entities:teamHosts.picker.title')}
        impact={t('entities:teamHosts.note')}
        okLabel={t('entities:teamHosts.picker.save')}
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
          replaceTeamHosts(team.id, editing)
            .then((next) => {
              client.setQueryData(entityKeys.teamHosts(team.id), next);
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
          <p className="admin-error" role="alert" data-testid="team-hosts-problem">
            {t(`entities:teamHosts.error.${problem}`, { max: TEAM_HOSTS_MAX })}
          </p>
        )}
        {editing === null ? null : (
          <HostPicker
            value={editing}
            known={rows}
            search={search}
            onSearch={setSearch}
            onChange={setEditing}
          />
        )}
        {over ? (
          <p className="admin-error" role="alert" data-testid="team-hosts-limit">
            {t('entities:teamHosts.picker.limit', { max: TEAM_HOSTS_MAX })}
          </p>
        ) : null}
      </ConfirmDialog>
    </div>
  );
}

function HostPicker({
  value,
  known,
  search,
  onSearch,
  onChange,
}: {
  readonly value: readonly string[];
  /** The hosts assigned now (listed first, also when the search leaves them out). */
  readonly known: readonly Entity[];
  readonly search: string;
  readonly onSearch: (text: string) => void;
  readonly onChange: (ids: string[]) => void;
}) {
  const { t } = useTranslation(['common', 'entities']);
  const q = search.trim();
  const found = useQuery({
    queryKey: entityKeys.search('host', q),
    queryFn: ({ signal }) =>
      listEntities({ kind: 'host', q: q === '' ? undefined : q, limit: ENTITY_PAGE_MAX }, signal),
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
    <span className="admin-field" data-testid="team-hosts-picker">
      <input
        className="admin-input"
        type="search"
        value={search}
        maxLength={128}
        placeholder={t('entities:teamHosts.picker.searchPlaceholder')}
        aria-label={t('entities:teamHosts.picker.search')}
        onChange={(event) => {
          onSearch(event.target.value);
        }}
        data-testid="team-hosts-search"
      />
      <span className="admin-muted" data-testid="team-hosts-selected">
        {t('entities:teamHosts.picker.selected', { count: value.length })}
      </span>
      {found.isError ? (
        <ErrorState
          compact
          error={errorInfo(found.error)}
          onRetry={() => {
            void found.refetch();
          }}
          data-testid="team-hosts-search-error"
        />
      ) : null}
      <fieldset className="admin-access__list" aria-label={t('entities:teamHosts.title')}>
        {found.isPending && shown.length === 0 ? (
          <span className="admin-muted" role="status">
            {t('entities:teamHosts.picker.loading')}
          </span>
        ) : shown.length === 0 ? (
          <span className="admin-muted" data-testid="team-hosts-no-match">
            {t('entities:teamHosts.picker.noMatch')}
          </span>
        ) : (
          shown.map((host) => (
            <label key={host.id} className="admin-field admin-field--inline">
              <input
                type="checkbox"
                checked={value.includes(host.id)}
                onChange={(event) => {
                  toggle(host.id, event.target.checked);
                }}
                data-testid={`team-host-option-${host.id}`}
              />
              <span>
                <SafeText value={host.name} />{' '}
                <SafeText value={host.env} peek={false} className="admin-muted" />
              </span>
            </label>
          ))
        )}
      </fieldset>
      {found.data?.nextCursor !== null && found.data?.nextCursor !== undefined ? (
        <span className="admin-muted" data-testid="team-hosts-more">
          {t('entities:teamHosts.picker.moreResults')}
        </span>
      ) : null}
    </span>
  );
}

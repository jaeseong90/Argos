// SPDX-License-Identifier: Apache-2.0
//
// The database instance selector of the top bar (docs/15 §3.2, ADR-0011 C-293, C-295 (5)): the
// Databases area's entity selector, in the place of the application selector. "All databases"
// opens the database list, a database opens its screen; both keep the global keys (docs/15 §5).
// The choices are the database entities the user may see (GET /api/v1/entities?kind=database,
// C-289), narrowed by the team filter, by name. Up to 200 load at once and the search filters them
// in the browser; when more exist, the search asks the server (300 ms after the last key) and the
// list says that only the first 200 are shown. The list waits for the team list, so a team member
// never sees every database first (C-284 (3)). Shell chunk: bundled namespaces only (ADR-0010
// C-209).
import { useQuery } from '@tanstack/react-query';
import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';

import { DATABASE_PAGE_LIMIT, databaseKeys, listDatabases, useDatabase } from '../api/databases';
import { DatabaseSelect } from '../components/DatabaseSelect';
import { useTeamFilter } from '../state/teamFilter';

import { useCarriedNavigation, useEntityId } from './navigation';

/** Delay between the last key of a server search and its request. */
export const DATABASE_SEARCH_DEBOUNCE_MS = 300;

export function DatabasePicker() {
  const { t } = useTranslation(['common', 'shell']);
  const entityId = useEntityId();
  const { goToPath } = useCarriedNavigation();
  const team = useTeamFilter();
  const [typed, setTyped] = useState('');
  const [q, setQ] = useState('');
  const teamKey = team.param ?? null;
  // The first page without a search: whether more databases exist decides the search mode.
  const base = useQuery({
    queryKey: databaseKeys.picker({ q: null, team: teamKey }),
    queryFn: ({ signal }) =>
      listDatabases({ team: team.param, limit: DATABASE_PAGE_LIMIT }, signal),
    enabled: team.ready,
    staleTime: 60_000,
    retry: false,
  });
  const serverSearch = base.data !== undefined && base.data.nextCursor !== null;
  const searched = useQuery({
    queryKey: databaseKeys.picker({ q, team: teamKey }),
    queryFn: ({ signal }) =>
      listDatabases({ q, team: team.param, limit: DATABASE_PAGE_LIMIT }, signal),
    enabled: team.ready && serverSearch && q !== '',
    staleTime: 60_000,
    retry: false,
    placeholderData: (previous) => previous,
  });
  useEffect(() => {
    if (!serverSearch) {
      return undefined;
    }
    const timer = window.setTimeout(() => {
      setQ(typed.trim());
    }, DATABASE_SEARCH_DEBOUNCE_MS);
    return () => {
      window.clearTimeout(timer);
    };
  }, [typed, serverSearch]);
  const chosen = useDatabase(entityId);
  const shown = serverSearch && q !== '' ? searched : base;
  const more = shown.data !== undefined && shown.data.nextCursor !== null;
  const notFound = shown.isError
    ? t('shell:topbar.database.error')
    : shown.isFetching
      ? t('shell:topbar.database.searching')
      : t('shell:topbar.database.empty');

  return (
    <span
      className="db-picker"
      data-testid="db-picker"
      data-state={base.isError ? 'error' : base.isPending ? 'loading' : 'ready'}
      data-search={serverSearch ? 'server' : 'local'}
    >
      <DatabaseSelect
        databases={shown.data?.items ?? []}
        value={entityId}
        chosen={chosen.data ?? null}
        onChange={(id) => {
          setTyped('');
          setQ('');
          goToPath(id === null ? '/databases' : `/databases/${id}`);
        }}
        loading={team.ready && shown.isPending}
        texts={{
          label: t('shell:topbar.database.label'),
          all: t('shell:topbar.database.all'),
          placeholder: t('shell:topbar.database.placeholder'),
          loading: chosen.isError
            ? t('shell:topbar.database.placeholder')
            : t('shell:topbar.database.loading'),
          notFound,
          more: more ? t('shell:topbar.database.more', { count: DATABASE_PAGE_LIMIT }) : null,
        }}
        {...(serverSearch ? { search: { value: typed, onSearch: setTyped } } : {})}
      />
    </span>
  );
}

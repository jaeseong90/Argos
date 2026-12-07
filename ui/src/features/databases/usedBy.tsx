// SPDX-License-Identifier: Apache-2.0
//
// The services that use a database (relation `service uses database`, ADR-0011 C-288), for the
// list and the database screen. The list reads the relations of its first USED_BY_LOOKUP_MAX rows
// only (the entity list carries no relations), so one page view stays far below the API rate
// limit, and the other rows link to their database screen. Service names come from the
// application list when the relation carries the application id (current names, as everywhere),
// else from the relation; names are collected strings (SafeText).
import { useQueries } from '@tanstack/react-query';
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import type { App } from '../../api/apps';
import {
  databaseKeys,
  getEntityRelations,
  usedByOf,
  USED_BY_LOOKUP_MAX,
  type DatabaseEntity,
  type EntityRef,
} from '../../api/databases';
import { SafeText } from '../../components/SafeText';
import { useCarriedNavigation } from '../../routes/navigation';
import { screenById } from '../../routes/screens';

/** What the list knows about the services of one row. */
export type UsedBy =
  | {
      readonly state: 'ready';
      readonly services: readonly EntityRef[];
      readonly total: number;
      /** The relations answer was cut at 1,000: the total is a lower bound. */
      readonly truncated: boolean;
    }
  | { readonly state: 'loading' }
  | { readonly state: 'error' }
  /** Beyond the rows whose relations are read: the database screen shows them. */
  | { readonly state: 'skipped' };

/** The services of each row: the relations of the first USED_BY_LOOKUP_MAX rows (given order). */
export function useUsedBy(rows: readonly DatabaseEntity[]): ReadonlyMap<string, UsedBy> {
  const lookups = useMemo(() => rows.slice(0, USED_BY_LOOKUP_MAX), [rows]);
  const results = useQueries({
    queries: lookups.map((row) => ({
      queryKey: databaseKeys.relations(row.id),
      queryFn: ({ signal }: { signal: AbortSignal }) => getEntityRelations(row.id, signal),
      staleTime: 60_000,
      retry: false,
    })),
  });
  return useMemo(() => {
    const out = new Map<string, UsedBy>();
    lookups.forEach((row, index) => {
      const result = results[index];
      if (result === undefined || result.isPending) {
        out.set(row.id, { state: 'loading' });
      } else if (result.isError) {
        out.set(row.id, { state: 'error' });
      } else {
        const services = usedByOf(result.data.relations);
        out.set(row.id, {
          state: 'ready',
          services,
          total: services.length,
          truncated: result.data.truncated,
        });
      }
    });
    for (const row of rows) {
      if (!out.has(row.id)) {
        out.set(row.id, { state: 'skipped' });
      }
    }
    return out;
  }, [rows, lookups, results]);
}

/** A service's name: the application's current name, the relation's, or its entity id. */
export function serviceName(
  service: EntityRef,
  apps: readonly App[],
  unnamed: (id: string) => string,
): string {
  if (service.appId !== null) {
    const app = apps.find((candidate) => candidate.app_id === service.appId);
    if (app !== undefined) {
      return app.name;
    }
  }
  return service.name ?? unnamed(service.id);
}

/** One service: a link to its application dashboard when the application is known. */
export function ServiceLink({
  service,
  apps,
}: {
  readonly service: EntityRef;
  readonly apps: readonly App[];
}) {
  const { t } = useTranslation(['common', 'databases']);
  const { hrefFor } = useCarriedNavigation();
  const app =
    service.appId === null
      ? undefined
      : apps.find((candidate) => candidate.app_id === service.appId);
  const name = serviceName(service, apps, (id) => t('databases:detail.unnamed', { id }));
  const env = app?.env ?? service.env;
  const label = (
    <>
      <SafeText value={name} />
      {env !== null && (
        <span className="db-service__env">
          <SafeText value={env} />
        </span>
      )}
    </>
  );
  if (service.appId === null) {
    return (
      <span className="db-service" data-testid="db-service">
        {label}
      </span>
    );
  }
  return (
    <Link
      className="db-service"
      to={hrefFor(screenById('dashboard'), service.appId)}
      data-testid="db-service"
    >
      {label}
    </Link>
  );
}

/** Most service names a list cell shows before "+N more". */
export const USED_BY_CELL_NAMES = 2;

/** The "Used by" cell of the list. */
export function UsedByCell({
  usedBy,
  apps,
  databaseHref,
}: {
  readonly usedBy: UsedBy | undefined;
  readonly apps: readonly App[];
  readonly databaseHref: string;
}) {
  const { t } = useTranslation(['common', 'databases']);
  if (usedBy === undefined || usedBy.state === 'skipped') {
    return (
      <Link className="db-muted-link" to={databaseHref} data-testid="db-used-by-open">
        {t('databases:list.usedByOpen')}
      </Link>
    );
  }
  if (usedBy.state === 'loading') {
    return (
      <span className="db-muted" data-testid="db-used-by-loading">
        {t('databases:list.usedByLoading')}
      </span>
    );
  }
  if (usedBy.state === 'error') {
    return (
      <span className="db-muted" data-testid="db-used-by-error">
        {t('databases:list.usedByError')}
      </span>
    );
  }
  if (usedBy.total === 0) {
    return (
      <span className="db-muted" data-testid="db-used-by-none">
        {t('databases:list.usedByNone')}
      </span>
    );
  }
  const shown = usedBy.services.slice(0, USED_BY_CELL_NAMES);
  const rest = usedBy.total - shown.length;
  return (
    <span className="db-used-by" data-testid="db-used-by" data-count={usedBy.total}>
      {shown.map((service) => (
        <ServiceLink key={service.id} service={service} apps={apps} />
      ))}
      {rest > 0 && (
        <Link
          className="db-muted-link"
          to={databaseHref}
          data-testid="db-used-by-more"
          data-truncated={usedBy.truncated}
        >
          {t('databases:list.usedByMore', { count: rest })}
        </Link>
      )}
    </span>
  );
}

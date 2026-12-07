// SPDX-License-Identifier: Apache-2.0
//
// The "Related" panel of the application dashboard and the instance screen (docs/15 §9.2, §9.8,
// ADR-0011 C-293, C-295 (1), C-301): from the entity catalog, the databases the application uses
// (each opens the Databases area; monitoring state, cluster membership and other addresses) and
// the hosts it runs on (an instance: its host; an application: the hosts of its instances with
// their counts).
//
// Data: the subject's entity (`GET /api/v1/entities?kind=service&app_id=` or `kind=instance&
// instance_id=`), its relations, and for an instance the relations of its application. Every
// answer is already filtered by the entity visibility (C-289): a database a user may not see is
// simply not listed. States: loading, not in the catalog yet (a new application), each list empty
// with what produces it, an error with retry, and a note when the server cut the relations.
// Names and addresses are collected strings: SafeText only, never a title attribute.
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import {
  databaseAddress,
  RELATIONS_MAX,
  tagValue,
  useRelations,
  useSubjectEntity,
  type Entity,
  type EntityRelation,
} from '../../api/entities';
import { errorInfo } from '../../api/errors';
import { Card } from '../../components/Card';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { SafeText } from '../../components/SafeText';
import { useFormat } from '../../i18n/format';

import './related.css';

export type RelatedSubject =
  | { readonly kind: 'service'; readonly appId: number }
  | { readonly kind: 'instance'; readonly instanceId: number };

export interface RelatedPanelProps {
  readonly subject: RelatedSubject;
  readonly 'data-testid'?: string;
}

/** A host row: its name and, for an application, how many of its instances run there. */
export interface HostRow {
  readonly key: string;
  readonly name: string;
  readonly instances: number;
}

/** The databases a set of relations says the subject uses (one row each, by name). */
export function databasesOf(relations: readonly EntityRelation[]): Entity[] {
  const seen = new Map<string, Entity>();
  for (const r of relations) {
    if (r.relation === 'uses' && r.direction === 'out' && r.other.kind === 'database') {
      seen.set(r.other.id, r.other);
    }
  }
  return [...seen.values()].sort((a, b) => a.name.localeCompare(b.name));
}

/**
 * The hosts: an instance's own (`runs_on` out), or for an application the hosts of its instances
 * (`instance_of` in, each instance's host tag) with their instance counts.
 */
export function hostsOf(
  relations: readonly EntityRelation[],
  kind: 'service' | 'instance',
): HostRow[] {
  const rows = new Map<string, HostRow>();
  for (const r of relations) {
    if (kind === 'instance' && r.relation === 'runs_on' && r.direction === 'out') {
      rows.set(r.other.id, { key: r.other.id, name: r.other.name, instances: 1 });
    }
    if (kind === 'service' && r.relation === 'instance_of' && r.direction === 'in') {
      const host = tagValue(r.other, 'host');
      if (host !== null) {
        const prev = rows.get(host);
        rows.set(host, { key: host, name: host, instances: (prev?.instances ?? 0) + 1 });
      }
    }
  }
  return [...rows.values()].sort((a, b) => a.name.localeCompare(b.name));
}

/** The application entity of an instance (`instance_of` out), or null. */
export function serviceOf(relations: readonly EntityRelation[]): Entity | null {
  for (const r of relations) {
    if (r.relation === 'instance_of' && r.direction === 'out') {
      return r.other;
    }
  }
  return null;
}

const VENDORS = ['postgresql', 'mysql', 'sqlserver', 'oracle'] as const;

export function RelatedPanel({
  subject,
  'data-testid': testId = 'related-panel',
}: RelatedPanelProps) {
  const { t } = useTranslation(['common', 'entities']);
  const subjectId = subject.kind === 'service' ? subject.appId : subject.instanceId;
  const entity = useSubjectEntity(subject.kind, subjectId);
  const own = useRelations(entity.data?.id ?? null);
  const service = subject.kind === 'instance' ? serviceOf(own.data?.items ?? []) : null;
  // An instance's databases are those its application uses.
  const serviceRelations = useRelations(service?.id ?? null);

  const databaseRelations =
    subject.kind === 'service' ? own.data?.items : serviceRelations.data?.items;
  const databases = useMemo(() => databasesOf(databaseRelations ?? []), [databaseRelations]);
  const hosts = useMemo(
    () => hostsOf(own.data?.items ?? [], subject.kind),
    [own.data, subject.kind],
  );
  const truncated =
    own.data?.truncated === true ||
    (subject.kind === 'instance' && serviceRelations.data?.truncated === true);

  const failed = entity.isError
    ? entity.error
    : own.isError
      ? own.error
      : subject.kind === 'instance' && serviceRelations.isError
        ? serviceRelations.error
        : null;
  const loading =
    entity.isPending ||
    (entity.data !== null && own.isPending) ||
    (subject.kind === 'instance' && service !== null && serviceRelations.isPending);
  const state =
    failed !== null ? 'error' : loading ? 'loading' : entity.data === null ? 'absent' : 'ready';

  let body;
  if (state === 'error') {
    body = (
      <ErrorState
        compact
        error={errorInfo(failed)}
        onRetry={() => {
          void entity.refetch();
          void own.refetch();
          void serviceRelations.refetch();
        }}
        data-testid={`${testId}-error`}
      />
    );
  } else if (state === 'loading') {
    body = (
      <div aria-label={t('entities:related.loading')}>
        <LoadingState variant="table" rows={3} data-testid={`${testId}-loading`} />
      </div>
    );
  } else if (state === 'absent') {
    body = (
      <EmptyState
        compact
        title={t('entities:related.notInCatalog')}
        description={t('entities:related.notInCatalogHint')}
        data-testid={`${testId}-absent`}
      />
    );
  } else {
    body = (
      <div className="related-panel__groups">
        <section className="related-panel__group" aria-labelledby={`${testId}-databases`}>
          <h3 id={`${testId}-databases`} className="related-panel__heading">
            {t('entities:related.databases')}
            <span className="related-panel__count" data-testid={`${testId}-database-count`}>
              {databases.length}
            </span>
          </h3>
          {databases.length === 0 ? (
            <EmptyState
              compact
              title={t('entities:related.databasesNone')}
              description={t('entities:related.databasesNoneHint')}
              data-testid={`${testId}-databases-empty`}
            />
          ) : (
            <ul className="related-panel__list" data-testid={`${testId}-databases`}>
              {databases.map((db) => (
                <DatabaseRow key={db.id} db={db} testId={testId} />
              ))}
            </ul>
          )}
        </section>
        <section className="related-panel__group" aria-labelledby={`${testId}-hosts`}>
          <h3 id={`${testId}-hosts`} className="related-panel__heading">
            {t('entities:related.hosts')}
            <span className="related-panel__count" data-testid={`${testId}-host-count`}>
              {hosts.length}
            </span>
          </h3>
          {hosts.length === 0 ? (
            <EmptyState
              compact
              title={t('entities:related.hostsNone')}
              description={t('entities:related.hostsNoneHint')}
              data-testid={`${testId}-hosts-empty`}
            />
          ) : (
            <ul className="related-panel__list" data-testid={`${testId}-hosts`}>
              {hosts.map((host) => (
                <li key={host.key} className="related-panel__row" data-testid={`${testId}-host`}>
                  <SafeText value={host.name} mono className="related-panel__name" />
                  {subject.kind === 'service' ? (
                    <span className="related-panel__meta">
                      {t('entities:related.instances', { count: host.instances })}
                    </span>
                  ) : null}
                </li>
              ))}
            </ul>
          )}
        </section>
      </div>
    );
  }

  return (
    <Card
      className="related-panel"
      title={t('entities:related.title')}
      titleAs="h2"
      description={t('entities:related.description')}
      compact
    >
      <div data-testid={testId} data-state={state}>
        {body}
        {state === 'ready' ? (
          <p className="related-panel__note related-panel__note--muted">
            {t('entities:related.hiddenNote')}
          </p>
        ) : null}
        {state === 'ready' && truncated ? (
          <p className="related-panel__note" role="status" data-testid={`${testId}-truncated`}>
            {t('entities:related.truncated', { count: RELATIONS_MAX })}
          </p>
        ) : null}
      </div>
    </Card>
  );
}

function DatabaseRow({ db, testId }: { readonly db: Entity; readonly testId: string }) {
  const { t } = useTranslation(['common', 'entities']);
  const format = useFormat();
  const vendorTag = tagValue(db, 'db_vendor');
  const vendor = VENDORS.find((v) => v === vendorTag) ?? 'other';
  const lastSeen = Date.parse(db.lastSeen);
  return (
    <li
      className="related-panel__row related-panel__row--database"
      data-testid={`${testId}-database`}
      data-entity-id={db.id}
      data-monitored={db.monitored ? 'true' : 'false'}
    >
      <div className="related-panel__primary">
        <Link
          to={`/databases/${encodeURIComponent(db.id)}`}
          className="related-panel__link"
          data-testid={`${testId}-database-link`}
        >
          <SafeText value={db.name} className="related-panel__name" />
        </Link>
        <span
          className={`related-panel__badge related-panel__badge--${db.monitored ? 'on' : 'off'}`}
        >
          {db.monitored ? t('entities:related.monitored') : t('entities:related.notMonitored')}
        </span>
      </div>
      <div className="related-panel__secondary">
        <span className="related-panel__meta">{t(`entities:related.vendor.${vendor}`)}</span>
        <SafeText value={databaseAddress(db.identityKey)} mono className="related-panel__meta" />
        {db.memberCount > 0 ? (
          <span className="related-panel__meta" data-testid={`${testId}-database-cluster`}>
            {t('entities:related.cluster', { count: db.memberCount })}
          </span>
        ) : null}
        {db.memberOf.length > 0 ? (
          <span className="related-panel__meta" data-testid={`${testId}-database-member-of`}>
            {t('entities:related.memberOf')}{' '}
            {db.memberOf.map((c, index) => (
              <span key={c.id}>
                {index > 0 ? ', ' : null}
                <SafeText value={c.name} peek={false} />
              </span>
            ))}
          </span>
        ) : null}
        {Number.isFinite(lastSeen) ? (
          <span className="related-panel__meta related-panel__meta--muted">
            {t('entities:related.lastSeen', { when: format.relative(lastSeen) })}
          </span>
        ) : null}
      </div>
      {db.aliases.length > 0 ? (
        <div className="related-panel__aliases" data-testid={`${testId}-database-aliases`}>
          <span className="related-panel__meta related-panel__meta--muted">
            {t('entities:related.alsoReachedAs')}
          </span>{' '}
          {db.aliases.map((a, index) => (
            <span key={a.identityKey}>
              {index > 0 ? ', ' : null}
              <SafeText value={databaseAddress(a.identityKey)} mono peek={false} />
            </span>
          ))}
        </div>
      ) : null}
    </li>
  );
}

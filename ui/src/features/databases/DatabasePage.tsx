// SPDX-License-Identifier: Apache-2.0
//
// One database `/databases/:entityId` (docs/15 §9.22, ADR-0011 C-293, C-295 (5), C-306): a
// monitored database opens on the database monitoring tabs of docs/21 §8 (dbm/DatabaseDbmView, the
// summary below on its overview tab); one that is not monitored shows the summary. Identity (vendor,
// address, identity key, how Argos knows it, first and last seen), the monitoring state with how to
// enable monitoring (administrators: Administration › Database monitoring; others: who to ask),
// the related services (the applications that use it, linked to their dashboards; the host it
// runs on) and its tags. Every entity read goes through the entity API's visibility (C-289): a
// database the user may not see answers 404 and the screen says "not found", as for one that does
// not exist. Names, addresses, tag keys and values are text only (SafeText, SEC-60).
import { useQuery } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router';

import {
  databaseKeys,
  getEntityRelations,
  useDatabase,
  useDatabaseHealth,
  usedByOf,
  withHealth,
  type DatabaseEntity,
  type EntityRelation,
} from '../../api/databases';
import { errorInfo, isApiError } from '../../api/errors';
import { Card } from '../../components/Card';
import { CopyValueButton } from '../../components/CopyValueButton';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { NavIcon } from '../../components/NavIcon';
import { Notice } from '../../components/Notice';
import { PageHeader } from '../../components/PageHeader';
import { SafeText } from '../../components/SafeText';
import { hrefWithState, useEntityId } from '../../routes/navigation';
import { useApps } from '../../routes/TopBar';
import { useCan } from '../../state/permissions';
import { useClock } from '../../state/useTimeRange';
import { useUrlState } from '../../state/useUrlState';
import { MISSING_DASH } from '../../utils/missing';

import { INTEGRATIONS_PATH, RelativeTime, VendorName } from './DatabasesPage';
import { DatabaseDbmView } from './dbm/DatabaseDbmView';
import { MonitoringBadge } from './MonitoringBadge';
import { ServiceLink } from './usedBy';

import '../../components/controls.css';
import './databases.css';

/** Most relations of one kind the screen lists (a database used by hundreds of services). */
export const RELATIONS_SHOWN_MAX = 200;

const SOURCE_KEYS = {
  agent: 'databases:detail.source.agent',
  discovery: 'databases:detail.source.discovery',
  integration: 'databases:detail.source.integration',
  admin: 'databases:detail.source.admin',
} as const;

const RELATION_KEYS = {
  uses: 'databases:detail.relation.uses',
  hosted_on: 'databases:detail.relation.hosted_on',
  calls: 'databases:detail.relation.calls',
  instance_of: 'databases:detail.relation.instance_of',
  runs_on: 'databases:detail.relation.runs_on',
  member_of: 'databases:detail.relation.member_of',
} as const;

export function DatabasePage() {
  const { t } = useTranslation(['common', 'databases']);
  const navigate = useNavigate();
  const entityId = useEntityId();
  const { state } = useUrlState();
  const query = useDatabase(entityId);
  const listHref = hrefWithState('/databases', state);
  const notFound =
    entityId === null || (query.isError && isApiError(query.error) && query.error.status === 404);
  const screenState: 'loading' | 'not_found' | 'error' | 'ready' = notFound
    ? 'not_found'
    : query.isPending
      ? 'loading'
      : query.isError
        ? 'error'
        : 'ready';
  return (
    <section
      className="database"
      aria-labelledby="database-title"
      data-testid="database-page"
      data-state={screenState}
      data-entity-id={entityId ?? undefined}
    >
      <Link className="db-back" to={listHref} data-testid="database-back">
        <span className="db-back__icon" aria-hidden="true">
          <NavIcon name="arrow-left" />
        </span>
        {t('databases:detail.back')}
      </Link>
      {screenState === 'not_found' ? (
        <>
          <h1 id="database-title" className="visually-hidden">
            {t('databases:detail.notFound.title')}
          </h1>
          <EmptyState
            title={t('databases:detail.notFound.title')}
            description={t('databases:detail.notFound.description')}
            actions={[
              {
                label: t('databases:detail.back'),
                primary: true,
                onClick: () => {
                  void navigate(listHref);
                },
              },
            ]}
            data-testid="database-not-found"
          />
        </>
      ) : screenState === 'loading' ? (
        <LoadingState variant="block" />
      ) : screenState === 'error' || query.data === undefined ? (
        <ErrorState
          error={errorInfo(query.error)}
          onRetry={() => {
            void query.refetch();
          }}
        />
      ) : (
        <DatabaseSummary database={query.data} />
      )}
    </section>
  );
}

function DatabaseSummary({ database: entity }: { readonly database: DatabaseEntity }) {
  const { t } = useTranslation(['common', 'databases']);
  const canManage = useCan('integrations.manage');
  const now = useClock(30_000);
  // The last connection check of a monitored database (the metrics query of its address).
  const health = useDatabaseHealth(entity.address, entity.monitoring === 'monitored');
  const database = withHealth(entity, health.data ?? null);
  const cards = (
    <SummaryCards
      database={database}
      canManage={canManage}
      now={now}
      healthFailed={health.isError}
    />
  );
  return (
    <>
      <PageHeader
        title={<SafeText value={database.name} />}
        titleId="database-title"
        meta={
          <>
            <span className="pill" data-testid="database-vendor">
              <VendorName database={database} />
            </span>
            {database.memberCount > 0 && (
              <span className="pill pill--info" data-testid="database-cluster">
                {t('databases:list.cluster', { count: database.memberCount })}
              </span>
            )}
            <MonitoringBadge database={database} data-testid="database-monitoring" />
          </>
        }
        actions={
          canManage ? (
            <Link
              className={`control-button db-link-button${
                database.monitoring === 'monitored' ? '' : ' control-button--primary'
              }`}
              to={INTEGRATIONS_PATH}
              data-testid="database-integrations"
            >
              {database.monitoring === 'monitored'
                ? t('databases:detail.openSettings')
                : t('databases:detail.registerAction')}
            </Link>
          ) : undefined
        }
      />
      {database.monitoring === 'monitored' ? (
        <DatabaseDbmView database={database} summary={cards} />
      ) : (
        cards
      )}
    </>
  );
}

function SummaryCards({
  database,
  canManage,
  now,
  healthFailed,
}: {
  readonly database: DatabaseEntity;
  readonly canManage: boolean;
  readonly now: number;
  readonly healthFailed: boolean;
}) {
  const { t } = useTranslation(['common', 'databases']);
  const { state } = useUrlState();
  return (
    <div className="db-detail">
      <Card title={t('databases:detail.identity')} data-testid="database-identity">
        <dl className="db-facts">
          <div>
            <dt>{t('databases:detail.vendor')}</dt>
            <dd>
              <VendorName database={database} />
            </dd>
          </div>
          <div>
            <dt>{t('databases:detail.address')}</dt>
            <dd>
              <SafeText value={database.address} mono data-testid="database-address" />
            </dd>
          </div>
          <div>
            <dt>{t('databases:detail.identityKey')}</dt>
            <dd className="db-facts__copy">
              <SafeText value={database.identityKey} mono data-testid="database-identity-key" />
              <CopyValueButton
                value={database.identityKey}
                label={t('databases:detail.copyIdentityKey')}
              />
            </dd>
          </div>
          {database.aliases.length > 0 && (
            <div>
              <dt>{t('databases:detail.aliases')}</dt>
              <dd>
                <ul className="db-related__list" data-testid="database-aliases">
                  {database.aliases.map((alias) => (
                    <li key={alias}>
                      <SafeText value={alias} mono />
                    </li>
                  ))}
                </ul>
              </dd>
            </div>
          )}
          {database.memberOf.length > 0 && (
            <div>
              <dt>{t('databases:detail.memberOf')}</dt>
              <dd>
                <ul className="db-related__list" data-testid="database-member-of">
                  {database.memberOf.map((cluster) => (
                    <li key={cluster.id}>
                      <Link to={hrefWithState(`/databases/${cluster.id}`, state)}>
                        <SafeText value={cluster.name} />
                      </Link>
                    </li>
                  ))}
                </ul>
              </dd>
            </div>
          )}
          {database.memberCount > 0 && (
            <div>
              <dt>{t('databases:detail.cluster')}</dt>
              <dd data-testid="database-members">
                {t('databases:detail.members', { count: database.memberCount })}
              </dd>
            </div>
          )}
          <div>
            <dt>{t('databases:detail.env')}</dt>
            <dd>
              <SafeText value={database.env} />
            </dd>
          </div>
          <div>
            <dt>{t('databases:detail.teams')}</dt>
            <dd data-testid="database-teams">
              {database.teams.length === 0 ? (
                MISSING_DASH
              ) : (
                <span className="db-inline-list">
                  {database.teams.map((team) => (
                    <SafeText key={team} value={team} />
                  ))}
                </span>
              )}
            </dd>
          </div>
          <div>
            <dt>{t('databases:detail.sources')}</dt>
            <dd data-testid="database-sources">
              {database.sources.length === 0
                ? MISSING_DASH
                : database.sources
                    .map((source) =>
                      source in SOURCE_KEYS
                        ? t(SOURCE_KEYS[source as keyof typeof SOURCE_KEYS])
                        : source,
                    )
                    .join(', ')}
            </dd>
          </div>
          <div>
            <dt>{t('databases:detail.firstSeen')}</dt>
            <dd>
              <RelativeTime iso={database.firstSeen} now={now} />
            </dd>
          </div>
          <div>
            <dt>{t('databases:detail.lastSeen')}</dt>
            <dd>
              <RelativeTime iso={database.lastSeen} now={now} />
            </dd>
          </div>
        </dl>
      </Card>
      <Card title={t('databases:detail.monitoringTitle')} data-testid="database-monitoring-card">
        <MonitoringSection
          database={database}
          canManage={canManage}
          now={now}
          healthFailed={healthFailed}
        />
      </Card>
      <Card title={t('databases:detail.related')} data-testid="database-related">
        <RelatedSection database={database} />
      </Card>
      <Card title={t('databases:detail.tags')} data-testid="database-tags">
        {database.tags.length === 0 ? (
          <p className="db-muted" data-testid="database-tags-empty">
            {t('databases:detail.tagsEmpty')}
          </p>
        ) : (
          <table className="db-tags">
            <thead>
              <tr>
                <th scope="col">{t('databases:detail.tagKey')}</th>
                <th scope="col">{t('databases:detail.tagValue')}</th>
              </tr>
            </thead>
            <tbody>
              {database.tags.map(([key, value]) => (
                <tr key={key} data-testid="database-tag">
                  <td>
                    <SafeText value={key} mono />
                  </td>
                  <td>
                    <SafeText value={value} />
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </Card>
    </div>
  );
}

function MonitoringSection({
  database,
  canManage,
  now,
  healthFailed,
}: {
  readonly database: DatabaseEntity;
  readonly canManage: boolean;
  readonly now: number;
  readonly healthFailed: boolean;
}) {
  const { t } = useTranslation(['common', 'databases']);
  if (database.monitoring === 'monitored') {
    const health = database.health;
    return (
      <div className="db-monitoring" data-testid="database-monitoring-monitored">
        <p>{t('databases:detail.monitoredText')}</p>
        <p className="db-monitoring__check">
          <span className="db-muted">{t('databases:detail.lastCheck')}</span>{' '}
          {healthFailed ? (
            <span data-testid="database-check-unavailable">
              {t('databases:detail.checkUnavailable')}
            </span>
          ) : health === null ? (
            <span className="db-muted">{t('databases:list.usedByLoading')}</span>
          ) : health === 'none' ? (
            <span data-testid="database-no-check">{t('databases:detail.noCheck')}</span>
          ) : (
            <>
              <MonitoringBadge database={database} data-testid="database-check" />{' '}
              <RelativeTime iso={health.at} now={now} />
            </>
          )}
        </p>
        <p className="db-muted">{t('databases:detail.collectedHint')}</p>
      </div>
    );
  }
  return (
    <div className="db-monitoring" data-testid="database-monitoring-unmonitored">
      <p>{t('databases:detail.unmonitoredText')}</p>
      <p data-testid="database-enable-hint">
        {canManage ? t('databases:detail.unmonitoredAdmin') : t('databases:detail.unmonitoredAsk')}
      </p>
      {canManage && (
        <p>
          <Link
            className="control-button control-button--primary db-link-button"
            to={INTEGRATIONS_PATH}
            data-testid="database-register"
          >
            {t('databases:detail.registerAction')}
          </Link>
        </p>
      )}
      <p className="db-muted">{t('databases:detail.notCollected')}</p>
    </div>
  );
}

function RelatedSection({ database }: { readonly database: DatabaseEntity }) {
  const { t } = useTranslation(['common', 'databases']);
  const { apps } = useApps();
  const relations = useQuery({
    queryKey: databaseKeys.relations(database.id),
    queryFn: ({ signal }) => getEntityRelations(database.id, signal),
    staleTime: 60_000,
    retry: false,
  });
  if (relations.isPending) {
    return <LoadingState variant="block" />;
  }
  if (relations.isError) {
    return (
      <Notice tone="error" data-testid="database-related-error">
        {t('databases:detail.relatedError')}
      </Notice>
    );
  }
  const all = relations.data.relations;
  const services = usedByOf(all);
  const hosts = all.filter((r) => r.relation === 'hosted_on' && r.direction === 'out');
  // Cluster membership (C-301): a cluster lists its members, a member its clusters.
  const members = all.filter((r) => r.relation === 'member_of' && r.direction === 'in');
  const clusters = all.filter((r) => r.relation === 'member_of' && r.direction === 'out');
  const shown = new Set([...hosts, ...members, ...clusters]);
  const others = all.filter(
    (r) => !shown.has(r) && !(r.relation === 'uses' && r.direction === 'in'),
  );
  const cut =
    relations.data.truncated ||
    services.length > RELATIONS_SHOWN_MAX ||
    members.length > RELATIONS_SHOWN_MAX ||
    others.length > RELATIONS_SHOWN_MAX;
  return (
    <div className="db-related">
      <h3 className="db-related__title">{t('databases:detail.usedBy')}</h3>
      {services.length === 0 ? (
        <p className="db-muted" data-testid="database-used-by-empty">
          {t('databases:detail.usedByEmpty')}
        </p>
      ) : (
        <ul className="db-related__list" data-testid="database-used-by">
          {services.slice(0, RELATIONS_SHOWN_MAX).map((service) => (
            <li key={service.id}>
              <ServiceLink service={service} apps={apps} />
            </li>
          ))}
        </ul>
      )}
      {clusters.length > 0 && (
        <>
          <h3 className="db-related__title">{t('databases:detail.memberOfCluster')}</h3>
          <DatabaseLinks relations={clusters} testId="database-clusters" />
        </>
      )}
      {members.length > 0 && (
        <>
          <h3 className="db-related__title">{t('databases:detail.clusterMembers')}</h3>
          <DatabaseLinks relations={members} testId="database-cluster-members" />
        </>
      )}
      {hosts.length > 0 && (
        <>
          <h3 className="db-related__title">{t('databases:detail.hostedOn')}</h3>
          <ul className="db-related__list" data-testid="database-hosts">
            {hosts.map((relation) => (
              <li key={relation.other.id}>
                <OtherName relation={relation} />
              </li>
            ))}
          </ul>
        </>
      )}
      {others.length > 0 && (
        <>
          <h3 className="db-related__title">{t('databases:detail.other')}</h3>
          <ul className="db-related__list" data-testid="database-other-relations">
            {others.slice(0, RELATIONS_SHOWN_MAX).map((relation) => (
              <li key={`${relation.relation}:${relation.direction}:${relation.other.id}`}>
                <span className="db-muted">
                  {relation.relation in RELATION_KEYS
                    ? t(RELATION_KEYS[relation.relation as keyof typeof RELATION_KEYS])
                    : t('databases:detail.relation.other')}
                </span>{' '}
                <OtherName relation={relation} />
              </li>
            ))}
          </ul>
        </>
      )}
      {cut && (
        <p className="db-muted" data-testid="database-related-cut">
          {t('databases:detail.relatedCut', { count: RELATIONS_SHOWN_MAX })}
        </p>
      )}
    </div>
  );
}

/** Database entities of relations, each linked to its screen (cluster members and clusters). */
function DatabaseLinks({
  relations,
  testId,
}: {
  readonly relations: readonly EntityRelation[];
  readonly testId: string;
}) {
  const { state } = useUrlState();
  return (
    <ul className="db-related__list" data-testid={testId}>
      {relations.slice(0, RELATIONS_SHOWN_MAX).map((relation) => (
        <li key={relation.other.id}>
          <Link to={hrefWithState(`/databases/${relation.other.id}`, state)}>
            <OtherName relation={relation} />
          </Link>
        </li>
      ))}
    </ul>
  );
}

/** The other entity of a relation by name (or "Entity <id>" when the answer has none). */
function OtherName({ relation }: { readonly relation: EntityRelation }) {
  const { t } = useTranslation(['common', 'databases']);
  return relation.other.name === null ? (
    <span>{t('databases:detail.unnamed', { id: relation.other.id })}</span>
  ) : (
    <SafeText value={relation.other.name} />
  );
}

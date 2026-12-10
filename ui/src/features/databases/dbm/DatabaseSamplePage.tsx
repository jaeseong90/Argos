// SPDX-License-Identifier: Apache-2.0
//
// One activity sample `/databases/:entityId/samples/:sampleId?ts=` (docs/21 §8 (4), ADR-0011 C-306):
// a session as one snapshot saw it, with where it came from (database, user, application, client),
// what it was doing (state, wait, how long the statement and the transaction had run, who blocked
// it), its statement, the latency of that query around the sample (the sample's time marked) and
// the query's plan with its node table. All values are collected data: text only.
import { useMemo, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useParams } from 'react-router';

import { useDatabase } from '../../../api/databases';
import { getDbmActivity, getDbmPlan, getDbmQuery, useDbmRead } from '../../../api/dbm';
import { untrusted } from '../../../api/untrusted';
import { TimeSeriesChart } from '../../../charts/TimeSeriesChart';
import { Card } from '../../../components/Card';
import { CodeBlock } from '../../../components/CodeBlock';
import { EmptyState } from '../../../components/EmptyState';
import { NavIcon } from '../../../components/NavIcon';
import { PageHeader } from '../../../components/PageHeader';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';
import { hrefWithState, useEntityId } from '../../../routes/navigation';
import { DatabaseSampleQ, SAMPLE_ID_PATTERN } from '../../../state/urlState';
import { useUrlState } from '../../../state/useUrlState';
import { SessionAroundPanel } from '../analysis/DetailBlocks';

import { planViewOf, sessionsOf } from './adapters';
import { ReadState } from './parts';
import { databaseQueryPath, databaseSamplePath, withParam } from './paths';
import { PlanTreeView } from './PlanTreeView';
import { elapsedMs } from './sessions';

import '../databases.css';
import './dbm.css';

const STATE_TEST_ID = 'dbm-sample-state';
const BLOCKED_TEST_ID = 'dbm-sample-blocked';

/** The query chart around a sample: 30 minutes on each side. */
const AROUND_MS = 30 * 60_000;

export function DatabaseSamplePage() {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const entityId = useEntityId();
  const params = useParams();
  const raw = params.sampleId ?? '';
  const sampleId = SAMPLE_ID_PATTERN.test(raw) ? raw : null;
  const { state } = useUrlState(DatabaseSampleQ);
  const ts = state.ts ?? null;
  const database = useDatabase(entityId);
  const dbHref = entityId === null ? '/databases' : hrefWithState(`/databases/${entityId}`, state);
  const activity = useDbmRead(
    entityId,
    'activity',
    { at: ts === null ? 'none' : String(ts) },
    (id, signal) => getDbmActivity(id, ts, signal),
    { enabled: ts !== null && sampleId !== null },
  );
  const at = activity.data?.data.snapshot?.ts ?? ts ?? 0;
  const session = useMemo(
    () =>
      activity.data === undefined
        ? null
        : (sessionsOf(activity.data.data.sessions, at).find((s) => s.id === sampleId) ?? null),
    [activity.data, at, sampleId],
  );
  const signature = session?.signature ?? null;
  const around = { from: at - AROUND_MS, to: at + AROUND_MS };
  const query = useDbmRead(
    entityId,
    'query',
    { signature: signature ?? '', from: String(around.from), to: String(around.to) },
    (id, signal) => getDbmQuery(id, signature ?? '', around, signal),
    { enabled: signature !== null },
  );
  const planSignature = query.data?.data.plans[0]?.plan_signature ?? null;
  const plan = useDbmRead(
    entityId,
    'plan',
    { plan: planSignature ?? '', signature: signature ?? '' },
    (id, signal) => getDbmPlan(id, planSignature ?? '', signature ?? '', signal),
    { enabled: planSignature !== null && signature !== null },
  );
  const view = useMemo(
    () => (plan.data === undefined ? null : planViewOf(plan.data.data)),
    [plan.data],
  );
  const invalid = entityId === null || sampleId === null || ts === null;
  const fact = (label: string, value: ReactNode, testId?: string) => (
    <span className="dbm-fact" data-testid={testId}>
      <span className="dbm-fact__label">{label}</span>
      <span>{value}</span>
    </span>
  );
  return (
    <section className="database" aria-labelledby="dbm-sample-title" data-testid="dbm-sample-page">
      <Link
        className="db-back"
        to={withParam(dbHref, 'tab', 'sessions')}
        data-testid="dbm-sample-back"
      >
        <span className="db-back__icon" aria-hidden="true">
          <NavIcon name="arrow-left" />
        </span>
        {database.data === undefined ? (
          t('dbm:query.back')
        ) : (
          <SafeText value={database.data.name} />
        )}
      </Link>
      {invalid ? (
        <>
          <h1 id="dbm-sample-title" className="visually-hidden">
            {t('dbm:sample.notFound')}
          </h1>
          <EmptyState
            title={t('dbm:sample.notFound')}
            description={t('dbm:sample.notFoundHint')}
            data-testid="dbm-sample-not-found"
          />
        </>
      ) : (
        <ReadState query={activity} variant="block" data-testid="dbm-sample">
          {() =>
            session === null ? (
              <>
                <h1 id="dbm-sample-title" className="visually-hidden">
                  {t('dbm:sample.notFound')}
                </h1>
                <EmptyState
                  title={t('dbm:sample.gone')}
                  description={t('dbm:sample.goneHint')}
                  data-testid="dbm-sample-gone"
                />
              </>
            ) : (
              <div className="dbm-panel" data-testid="dbm-sample-detail">
                <PageHeader
                  title={t('dbm:sample.title', { session: session.id })}
                  titleId="dbm-sample-title"
                  meta={<span className="pill">{format.dateTime(at)}</span>}
                />
                <div className="dbm-facts dbm-facts--bar">
                  {fact(
                    t('dbm:activity.state'),
                    t(`dbm:sessionState.${session.state}`),
                    STATE_TEST_ID,
                  )}
                  {fact(
                    t('dbm:activity.wait'),
                    session.waitEvent !== null ? (
                      <SafeText value={session.waitEvent} mono />
                    ) : session.waitGroup !== null ? (
                      t(`dbm:waitGroup.${session.waitGroup}`)
                    ) : session.state === 'active' ? (
                      t('dbm:waitGroup.cpu')
                    ) : (
                      '—'
                    ),
                  )}
                  {fact(
                    t('dbm:activity.duration'),
                    (() => {
                      const v = elapsedMs(session.statementStart, at);
                      return v === null ? '—' : format.duration(v);
                    })(),
                  )}
                  {fact(
                    t('dbm:activity.transaction'),
                    (() => {
                      const v = elapsedMs(session.transactionStart, at);
                      return v === null ? '—' : format.duration(v);
                    })(),
                  )}
                  {fact(
                    t('dbm:activity.database'),
                    session.database === null ? '—' : <SafeText value={session.database} />,
                  )}
                  {fact(
                    t('dbm:activity.user'),
                    session.user === null ? '—' : <SafeText value={session.user} />,
                  )}
                  {fact(
                    t('dbm:activity.application'),
                    session.app !== undefined && session.app !== null ? (
                      <Link
                        to={`/apps/${String(session.app.appId)}/dashboard`}
                        data-testid="dbm-sample-app"
                      >
                        <SafeText value={session.app.appName} />
                      </Link>
                    ) : session.application === null ? (
                      '—'
                    ) : (
                      <SafeText value={session.application} />
                    ),
                  )}
                  {fact(
                    t('dbm:activity.client'),
                    session.client === null ? '—' : <SafeText value={session.client} mono />,
                  )}
                  {session.blockedBy.length > 0 &&
                    fact(
                      t('dbm:samples.blockedBy'),
                      <SafeText value={untrusted(session.blockedBy.join(', '))} mono />,
                      BLOCKED_TEST_ID,
                    )}
                </div>
                {session.text !== null && (
                  <CodeBlock
                    value={session.text}
                    language="sql"
                    copyable
                    label={t('dbm:query.sql')}
                    data-testid="dbm-sample-sql"
                  />
                )}
                {signature !== null && (
                  <p>
                    <Link
                      to={hrefWithState(databaseQueryPath(entityId, signature), state)}
                      data-testid="dbm-sample-query"
                    >
                      {t('dbm:sample.openQuery')}
                    </Link>
                  </p>
                )}
                {query.data !== undefined && (
                  <Card title={t('dbm:sample.latency')} compact data-testid="dbm-sample-latency">
                    <TimeSeriesChart
                      title={t('dbm:sample.latency')}
                      ts={query.data.data.buckets}
                      range={around}
                      height={130}
                      markers={[
                        { id: 'sample', ts: at, type: 'state', title: t('dbm:sample.marker') },
                      ]}
                      series={[
                        {
                          key: 'avg',
                          label: t('dbm:queries.avgTime'),
                          unit: 'ms',
                          values: query.data.data.series.avg_ms,
                          colorToken: 'series-2',
                        },
                      ]}
                    />
                  </Card>
                )}
                {view !== null && (
                  <Card title={t('dbm:plans.title')} data-testid="dbm-sample-plan">
                    <PlanTreeView plan={view} />
                  </Card>
                )}
                <SessionAroundPanel
                  entityId={entityId}
                  sessionId={sampleId}
                  at={at}
                  sampleHref={(s) =>
                    withParam(
                      hrefWithState(databaseSamplePath(entityId, s.session_id), state),
                      'ts',
                      String(s.ts),
                    )
                  }
                />
              </div>
            )
          }
        </ReadState>
      )}
    </section>
  );
}

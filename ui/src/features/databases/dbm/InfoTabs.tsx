// SPDX-License-Identifier: Apache-2.0
//
// The remaining tabs of a database (docs/21 §8 (2), ADR-0011 C-306): engine metrics (the engine's
// own metrics from the metrics store, grouped by subsystem), deadlocks (SQL Server: who was the
// victim, which resources and statements, the masked report), calling services (the applications
// that query it, linked to their SQL statistics), settings (non-default values and their history),
// recommendations (the server's eight kinds over the last 24 hours, most severe first, each with
// its evidence and what to do) and collection status with the setup SQL.
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import type { DatabaseVendor } from '../../../api/databases';
import {
  getDbmDeadlock,
  getDbmDeadlocks,
  getDbmServices,
  getDbmSettings,
  getDbmSettingsHistory,
  useDatabaseMonitoring,
  useDbmRead,
  useInstallSql,
  type DbmRange,
} from '../../../api/dbm';
import {
  getDbmStoredRecommendations,
  useDbmAnalysisRead,
  type DbmRecommendationState,
} from '../../../api/dbmAnalysis';
import { metricRequest, useCatalogNames, useMetricQuery } from '../../../api/metrics';
import { untrusted } from '../../../api/untrusted';
import { Card } from '../../../components/Card';
import { CodeBlock } from '../../../components/CodeBlock';
import { SafeText } from '../../../components/SafeText';
import { Segmented } from '../../../components/Segmented';
import { Select } from '../../../components/Select';
import { useFormat } from '../../../i18n/format';
import { MetricResultsView } from '../../metrics/MetricResultsView';
import { CallingJdbcSection, StoredSighting } from '../analysis/DetailBlocks';

import { installScriptOf, settingChangesOf, settingsOf, textOrNull } from './adapters';
import { CollectionStatusPanel } from './CollectionStatusPanel';
import { DeadlockGraphView } from './DeadlockGraphView';
import { installVersionOf, InstallSqlSection } from './InstallSqlSection';
import { DB_INSTANCE_KEY, enginePrefix, groupEngineMetrics } from './overview';
import { ClampNote, ReadState } from './parts';
import {
  presentKinds,
  recommendationDetails,
  recommendationSource,
  sortRecommendations,
  type RecommendationDetail,
} from './recommendations';
import { SettingsPanel } from './SettingsPanel';

/** Charts per engine metric group (the metrics API takes at most 10 queries per request). */
const METRICS_PER_GROUP = 10;
/** Up to this many metric groups are buttons; more (a PostgreSQL target has about 30) are a list. */
const METRIC_GROUP_BUTTONS = 6;

export function MetricsTab({
  address,
  vendor,
  range,
}: {
  readonly address: string;
  readonly vendor: DatabaseVendor;
  readonly range: DbmRange;
}) {
  const { t } = useTranslation(['common', 'dbm', 'metrics']);
  const prefix = enginePrefix(vendor) ?? 'db_';
  const catalog = useCatalogNames(prefix);
  const groups = useMemo(
    () =>
      groupEngineMetrics(
        (catalog.data?.data ?? []).map((n) => String(n.name)),
        prefix,
      ),
    [catalog.data, prefix],
  );
  const [picked, setPicked] = useState<string | null>(null);
  const group = picked ?? groups[0]?.[0] ?? null;
  const names = useMemo(() => groups.find(([g]) => g === group)?.[1] ?? [], [groups, group]);
  const kinds = useMemo(
    () => new Map((catalog.data?.data ?? []).map((n) => [String(n.name), n.kind])),
    [catalog.data],
  );
  const body = useMemo(
    () =>
      names.length === 0
        ? null
        : metricRequest(
            range,
            names.slice(0, METRICS_PER_GROUP).map((name, i) => ({
              id: `m${String(i)}`,
              name,
              filters: { [DB_INSTANCE_KEY]: [address] },
              time_aggregation: kinds.get(name) === 'counter' ? 'sum' : 'avg',
              space_aggregation: 'sum',
            })),
          ),
    [names, range, address, kinds],
  );
  const results = useMetricQuery(body);
  return (
    <div className="dbm-panel" data-testid="dbm-metrics">
      <ReadState query={catalog} variant="block" data-testid="dbm-metrics-catalog">
        {() =>
          groups.length === 0 ? (
            <p className="dbm-muted" data-testid="dbm-metrics-none">
              {t('dbm:metricsTab.none')}
            </p>
          ) : (
            <>
              <div className="dbm-toolbar">
                {groups.length <= METRIC_GROUP_BUTTONS ? (
                  <Segmented
                    ariaLabel={t('dbm:metricsTab.group')}
                    value={group ?? ''}
                    options={groups.map(([g, list]) => ({
                      value: g,
                      label: `${g} (${String(list.length)})`,
                    }))}
                    onChange={setPicked}
                    dense
                    data-testid="dbm-metrics-group"
                  />
                ) : (
                  <Select
                    ariaLabel={t('dbm:metricsTab.group')}
                    value={group}
                    options={groups.map(([g, list]) => ({
                      value: g,
                      label: `${g} (${String(list.length)})`,
                      search: g.toLowerCase(),
                    }))}
                    onChange={setPicked}
                    searchable
                    width="md"
                    data-testid="dbm-metrics-group"
                  />
                )}
              </div>
              {names.length > METRICS_PER_GROUP && (
                <p className="dbm-muted">
                  {t('dbm:metricsTab.more', { shown: METRICS_PER_GROUP, count: names.length })}
                </p>
              )}
              <ReadState query={results} variant="chart">
                {() => (
                  <div className="dbm-grid-2">
                    {(results.data?.data.results ?? []).map((result) => (
                      <Card key={result.id} compact title={<SafeText value={result.name} mono />}>
                        <MetricResultsView
                          title={t('dbm:metricsTab.chart')}
                          results={[result]}
                          range={range}
                          source={null}
                          height={120}
                          data-testid="dbm-metric-chart"
                        />
                      </Card>
                    ))}
                  </div>
                )}
              </ReadState>
            </>
          )
        }
      </ReadState>
    </div>
  );
}

export function DeadlocksTab({
  entityId,
  range,
  queryHref,
}: {
  readonly entityId: string;
  readonly range: DbmRange;
  readonly queryHref: (signature: string) => string;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const [open, setOpen] = useState<string | null>(null);
  const list = useDbmRead(
    entityId,
    'deadlocks',
    { from: String(range.from), to: String(range.to) },
    (id, signal) => getDbmDeadlocks(id, range, signal),
  );
  const detail = useDbmRead(
    entityId,
    'deadlock',
    { id: open ?? '' },
    (id, signal) => getDbmDeadlock(id, open ?? '', signal),
    { enabled: open !== null },
  );
  return (
    <ReadState query={list} variant="table" data-testid="dbm-deadlocks">
      {() => {
        const rows = list.data?.data ?? [];
        if (rows.length === 0) {
          return (
            <p className="dbm-muted" data-testid="dbm-deadlocks-none">
              {t('dbm:deadlocks.none')} <ClampNote clamped={list.data?.clamped ?? null} />
            </p>
          );
        }
        return (
          <div className="dbm-panel" data-testid="dbm-deadlocks">
            <ClampNote clamped={list.data?.clamped ?? null} />
            <table className="db-tags">
              <caption className="visually-hidden">{t('dbm:deadlocks.title')}</caption>
              <thead>
                <tr>
                  <th scope="col">{t('dbm:deadlocks.when')}</th>
                  <th scope="col">{t('dbm:deadlocks.victim')}</th>
                  <th scope="col">{t('dbm:deadlocks.participants')}</th>
                  <th scope="col">{t('dbm:deadlocks.resources')}</th>
                </tr>
              </thead>
              <tbody>
                {rows.map((d) => {
                  const victim = textOrNull(d.victim_session);
                  return (
                    <tr key={d.deadlock_id} data-testid="dbm-deadlock">
                      <td>
                        <button
                          type="button"
                          className="dbm-text-button"
                          aria-expanded={open === d.deadlock_id}
                          onClick={() => {
                            setOpen((prev) => (prev === d.deadlock_id ? null : d.deadlock_id));
                          }}
                        >
                          {Number.isFinite(d.ts) ? format.dateTime(d.ts) : '—'}
                        </button>
                      </td>
                      <td className="dbm-mono">
                        {victim === null ? '—' : <SafeText value={victim} mono />}
                      </td>
                      <td className="dbm-num">{format.number(d.processes.length)}</td>
                      <td>
                        {d.processes
                          .map((p) => textOrNull(p.wait_resource))
                          .filter((r) => r !== null)
                          .slice(0, 2)
                          .map((r, i) => (
                            <span key={String(i)} className="dbm-lock__text">
                              <SafeText value={r} mono />
                            </span>
                          ))}
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
            {open !== null && (
              <Card title={t('dbm:deadlocks.detail')} data-testid="dbm-deadlock-detail">
                <ReadState query={detail} variant="block">
                  {() => {
                    const d = detail.data?.data;
                    if (d === undefined) {
                      return null;
                    }
                    if (d.graph !== null) {
                      return (
                        <div className="dbm-panel">
                          <DeadlockGraphView graph={d.graph} queryHref={queryHref} />
                          {d.report !== null && (
                            <CodeBlock
                              value={d.report}
                              label={t('dbm:deadlocks.report')}
                              copyable
                              foldLines={20}
                            />
                          )}
                        </div>
                      );
                    }
                    return (
                      <div className="dbm-panel">
                        <p className="dbm-muted" data-testid="dbm-deadlock-no-graph">
                          {d.report_truncated === true
                            ? t('dbm:deadlocks.noGraphTruncated')
                            : t('dbm:deadlocks.noGraph')}
                        </p>
                        <table className="db-tags">
                          <thead>
                            <tr>
                              <th scope="col">{t('dbm:activity.session')}</th>
                              <th scope="col">{t('dbm:activity.user')}</th>
                              <th scope="col">{t('dbm:activity.application')}</th>
                              <th scope="col">{t('dbm:deadlocks.lockMode')}</th>
                              <th scope="col">{t('dbm:deadlocks.resource')}</th>
                              <th scope="col">{t('dbm:activity.statement')}</th>
                            </tr>
                          </thead>
                          <tbody>
                            {d.processes.map((p, i) => {
                              const session = textOrNull(p.session_id);
                              const user = textOrNull(p.user);
                              const application = textOrNull(p.application);
                              const lockMode = textOrNull(p.lock_mode);
                              const resource = textOrNull(p.wait_resource);
                              return (
                                <tr
                                  key={`${p.session_id}-${String(i)}`}
                                  data-testid="dbm-deadlock-process"
                                  data-victim={p.victim ? 'true' : undefined}
                                >
                                  <td className="dbm-mono">
                                    {session === null ? '—' : <SafeText value={session} mono />}
                                    {p.victim && (
                                      <span className="dbm-lock__role dbm-lock__role--root">
                                        {' '}
                                        {t('dbm:deadlocks.victimPill')}
                                      </span>
                                    )}
                                  </td>
                                  <td>{user === null ? '—' : <SafeText value={user} />}</td>
                                  <td>
                                    {application === null ? (
                                      '—'
                                    ) : (
                                      <SafeText value={application} maxLines={1} />
                                    )}
                                  </td>
                                  <td>
                                    {lockMode === null ? '—' : <SafeText value={lockMode} mono />}
                                  </td>
                                  <td>
                                    {resource === null ? '—' : <SafeText value={resource} mono />}
                                  </td>
                                  <td className="dbm-lock__text">
                                    {p.text === null ? (
                                      '—'
                                    ) : p.signature !== null ? (
                                      <Link to={queryHref(p.signature)}>
                                        <SafeText value={p.text} maxLines={1} mono />
                                      </Link>
                                    ) : (
                                      <SafeText value={p.text} maxLines={1} mono />
                                    )}
                                  </td>
                                </tr>
                              );
                            })}
                          </tbody>
                        </table>
                        {d.report !== null && (
                          <CodeBlock
                            value={d.report}
                            label={t('dbm:deadlocks.report')}
                            copyable
                            foldLines={20}
                          />
                        )}
                        {d.report_truncated && (
                          <p className="dbm-muted">{t('dbm:deadlocks.reportTruncated')}</p>
                        )}
                      </div>
                    );
                  }}
                </ReadState>
              </Card>
            )}
          </div>
        );
      }}
    </ReadState>
  );
}

/** The APM service screen of an application (versions and deploy markers, WO-36). */
export function appServicesPath(appId: number): string {
  return `/apps/${String(appId)}/stats/services`;
}

export function CallersTab({
  entityId,
  range,
  now,
}: {
  readonly entityId: string;
  readonly range: DbmRange;
  readonly now: number;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const services = useDbmRead(
    entityId,
    'services',
    { from: String(range.from), to: String(range.to) },
    (id, signal) => getDbmServices(id, range, signal),
  );
  const dash = (v: number | null, show: (n: number) => string): string =>
    v === null || !Number.isFinite(v) ? '—' : show(v);
  return (
    <ReadState query={services} variant="table" data-testid="dbm-callers">
      {() => {
        const rows = [...(services.data?.data ?? [])].sort(
          (a, b) => b.calls - a.calls || a.app_id - b.app_id,
        );
        if (rows.length === 0) {
          return (
            <p className="dbm-muted" data-testid="dbm-callers-none">
              {t('dbm:callers.none')}
            </p>
          );
        }
        return (
          <div className="dbm-panel">
            <p className="dbm-muted">{t('dbm:callers.hint')}</p>
            <table className="db-tags" data-testid="dbm-callers">
              <caption className="visually-hidden">{t('dbm:callers.title')}</caption>
              <thead>
                <tr>
                  <th scope="col">{t('dbm:callers.app')}</th>
                  <th scope="col">{t('dbm:callers.requests')}</th>
                  <th scope="col">{t('dbm:callers.errorRate')}</th>
                  <th scope="col">{t('dbm:callers.latency')}</th>
                  <th scope="col">{t('dbm:callers.queries')}</th>
                  <th scope="col">{t('dbm:callers.calls')}</th>
                  <th scope="col">{t('dbm:callers.callsPerSecond')}</th>
                  <th scope="col">{t('dbm:callers.lastDeploy')}</th>
                  <th scope="col">{t('dbm:callers.open')}</th>
                </tr>
              </thead>
              <tbody>
                {rows.map((s) => (
                  <tr
                    key={s.app_id}
                    data-testid="dbm-caller"
                    data-app={s.app_id}
                    data-relation-only={s.relation_only ? 'true' : undefined}
                  >
                    <td>
                      <Link to={`/apps/${String(s.app_id)}/dashboard`}>
                        {s.app_name === null ? String(s.app_id) : <SafeText value={s.app_name} />}
                      </Link>
                    </td>
                    <td className="dbm-num" data-testid="dbm-caller-rps">
                      {dash(s.requests_per_second, (v) =>
                        t('dbm:callers.perSecond', { value: format.number(v, 2) }),
                      )}
                    </td>
                    <td
                      className={`dbm-num${(s.error_rate ?? 0) >= 0.05 ? ' dbm-num--warn' : ''}`}
                      data-testid="dbm-caller-errors"
                    >
                      {dash(s.error_rate, (v) => `${format.number(v * 100, 2)}%`)}
                    </td>
                    <td className="dbm-num" data-testid="dbm-caller-latency">
                      {dash(s.avg_latency_ms, (v) => format.duration(v))}
                    </td>
                    {s.relation_only ? (
                      <td colSpan={3} className="dbm-muted" data-testid="dbm-caller-relation-only">
                        {t('dbm:callers.relationOnly')}
                      </td>
                    ) : (
                      <>
                        <td className="dbm-num" data-testid="dbm-caller-queries">
                          {format.number(s.queries)}
                        </td>
                        <td className="dbm-num" data-testid="dbm-caller-calls">
                          {format.number(s.calls)}
                        </td>
                        <td className="dbm-num" data-testid="dbm-caller-cps">
                          {t('dbm:callers.perSecond', {
                            value: format.number(s.calls_per_second, 2),
                          })}
                        </td>
                      </>
                    )}
                    <td data-testid="dbm-caller-deploy">
                      {s.last_deploy === null ? (
                        <span className="dbm-muted">{t('dbm:callers.noDeploy')}</span>
                      ) : (
                        <Link to={appServicesPath(s.app_id)} data-testid="dbm-caller-deploy-link">
                          {s.last_deploy.version === null ? (
                            t('dbm:callers.deploy')
                          ) : (
                            <SafeText value={s.last_deploy.version} mono />
                          )}{' '}
                          <span className="dbm-muted">
                            {format.relative(s.last_deploy.ts, now)}
                          </span>
                        </Link>
                      )}
                    </td>
                    <td>
                      <span className="db-inline-list">
                        <Link to={appServicesPath(s.app_id)} data-testid="dbm-caller-services">
                          {t('dbm:callers.services')}
                        </Link>
                        <Link
                          to={`/apps/${String(s.app_id)}/stats/sql`}
                          data-testid="dbm-caller-sql"
                        >
                          {t('dbm:callers.sqlStats')}
                        </Link>
                      </span>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        );
      }}
    </ReadState>
  );
}

/** The calling services and, below them, their JDBC pools and issues (docs/26 §2.2). */
export function CallersWithPools(props: {
  readonly entityId: string;
  readonly range: DbmRange;
  readonly now: number;
}) {
  return (
    <>
      <CallersTab {...props} />
      <CallingJdbcSection entityId={props.entityId} range={props.range} />
    </>
  );
}

export function SettingsTab({
  entityId,
  range,
  mode,
  onModeChange,
  q,
}: {
  readonly entityId: string;
  readonly range: DbmRange;
  readonly mode: 'changed' | 'all';
  readonly onModeChange: (mode: 'changed' | 'all') => void;
  readonly q: string | null;
}) {
  const settings = useDbmRead(entityId, 'settings', {}, (id, signal) => getDbmSettings(id, signal));
  const history = useDbmRead(
    entityId,
    'settings-history',
    { from: String(range.from), to: String(range.to) },
    (id, signal) => getDbmSettingsHistory(id, range, signal),
  );
  const rows = useMemo(() => settingsOf(settings.data?.data ?? []), [settings.data]);
  const changes = useMemo(() => settingChangesOf(history.data?.data ?? []), [history.data]);
  return (
    <ReadState query={settings} variant="table" data-testid="dbm-settings">
      {() => (
        <SettingsPanel
          rows={rows}
          changes={changes}
          mode={mode}
          onModeChange={onModeChange}
          q={q ?? ''}
          range={range}
        />
      )}
    </ReadState>
  );
}

export function RecommendationsTab({
  entityId,
  queryHref,
}: {
  readonly entityId: string;
  readonly queryHref: (signature: string) => string;
}) {
  const { t, i18n } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const [kind, setKind] = useState<string>('all');
  // Stored results (docs/26 §2.6): the open ones carry when they were first and last seen, the
  // resolved ones stay for 90 days.
  const [state, setState] = useState<DbmRecommendationState>('open');
  const recs = useDbmAnalysisRead(entityId, 'recommendations', { state }, (id, signal) =>
    getDbmStoredRecommendations(id, state, signal),
  );
  const kindLabel = (k: string): string =>
    i18n.exists(`dbm:recommendations.kind.${k}`) ? t(`dbm:recommendations.kind.${k}` as never) : k;
  const hintOf = (k: string): string | null =>
    i18n.exists(`dbm:recommendations.hint.${k}`)
      ? t(`dbm:recommendations.hint.${k}` as never)
      : null;
  const detailLabel = (key: string): string =>
    i18n.exists(`dbm:recommendations.detail.${key}`)
      ? t(`dbm:recommendations.detail.${key}` as never)
      : key;
  const detailValue = (d: RecommendationDetail) => {
    if (d.kind === 'queries') {
      return (
        <span className="db-inline-list" data-testid="dbm-rec-queries">
          {d.value.map((sig, j) => (
            <Link key={sig} to={queryHref(sig)} data-testid="dbm-rec-query-link">
              {t('dbm:recommendations.queryN', { n: j + 1 })}
            </Link>
          ))}
        </span>
      );
    }
    if (typeof d.value === 'string') {
      return <SafeText value={untrusted(d.value)} mono maxLines={2} />;
    }
    switch (d.kind) {
      case 'seconds':
        return format.duration(d.value * 1000);
      case 'ms':
        return format.duration(d.value);
      case 'ratio':
        return `×${format.number(d.value, 1)}`;
      case 'percent':
        return `${format.number(d.value, 1)}%`;
      case 'share':
        return `${format.number(d.value * 100, 1)}%`;
      case 'bytes':
        return format.bytes(d.value);
      case 'count':
        return format.number(d.value, 0);
      default:
        return format.number(d.value, 2);
    }
  };
  const sourceLabel = (source: string): string =>
    i18n.exists(`dbm:recommendations.source.${source}`)
      ? t(`dbm:recommendations.source.${source}` as never)
      : source;
  // When the server computed the list (meta.generated_at): "no recommendations" is a result of a
  // computation the operator can date, not an empty screen.
  const computedAt = (): number | null => {
    const at = recs.data?.meta?.generated_at;
    const parsed = typeof at === 'string' ? Date.parse(at) : Number.NaN;
    return Number.isFinite(parsed) ? parsed : null;
  };
  const computedLine = () => {
    const at = computedAt();
    return (
      <p className="dbm-muted" data-testid="dbm-recommendations-computed">
        {t('dbm:recommendations.window')}{' '}
        {at !== null && t('dbm:recommendations.computedAt', { at: format.dateTime(at) })}
      </p>
    );
  };
  return (
    <ReadState query={recs} variant="table" data-testid="dbm-recommendations">
      {() => {
        const all = sortRecommendations(recs.data?.data ?? []);
        const stateToggle = (
          <div className="dbm-toolbar">
            <Segmented
              ariaLabel={t('dbm:analysis.recs.state')}
              value={state}
              options={(['open', 'resolved', 'all'] as const).map((s) => ({
                value: s,
                label: t(`dbm:analysis.recs.states.${s}`),
              }))}
              onChange={setState}
              dense
              data-testid="dbm-recommendations-state"
            />
          </div>
        );
        if (all.length === 0) {
          return (
            <div className="dbm-panel">
              {stateToggle}
              <p className="dbm-muted" data-testid="dbm-recommendations-none">
                {t('dbm:recommendations.none')}
              </p>
              {computedLine()}
            </div>
          );
        }
        const counts = new Map<string, number>();
        for (const r of all) {
          counts.set(r.kind, (counts.get(r.kind) ?? 0) + 1);
        }
        const kinds = presentKinds(all);
        const shown =
          kind === 'all' || !counts.has(kind) ? all : all.filter((r) => r.kind === kind);
        return (
          <div className="dbm-panel" data-testid="dbm-recommendations">
            {stateToggle}
            {computedLine()}
            {kinds.length > 1 && (
              <div className="dbm-toolbar">
                <Segmented
                  ariaLabel={t('dbm:recommendations.filter')}
                  value={kind === 'all' || !counts.has(kind) ? 'all' : kind}
                  options={[
                    { value: 'all', label: `${t('dbm:waits.all')} (${String(all.length)})` },
                    ...kinds.map((k) => ({
                      value: k,
                      label: `${kindLabel(k)} (${String(counts.get(k) ?? 0)})`,
                    })),
                  ]}
                  onChange={setKind}
                  dense
                  data-testid="dbm-recommendations-kind"
                />
              </div>
            )}
            <ul className="dbm-recs">
              {shown.map((r, i) => {
                const object = [r.database, r.schema, r.table, r.index]
                  .map((v) => textOrNull(v))
                  .filter((v) => v !== null);
                const details = recommendationDetails(r.detail);
                const source = recommendationSource(r.detail);
                const hint = hintOf(r.kind);
                return (
                  <li
                    key={`${r.kind}-${r.signature ?? ''}-${String(i)}`}
                    className="dbm-rec"
                    data-testid="dbm-recommendation"
                    data-kind={r.kind}
                    data-severity={r.severity}
                    data-state={r.state ?? 'open'}
                  >
                    <div className="dbm-rec__head">
                      <span
                        className={`dbm-sev dbm-sev--${r.severity}`}
                        data-testid="dbm-rec-severity"
                      >
                        {t(`dbm:recommendations.severity.${r.severity}`)}
                      </span>
                      <strong>{kindLabel(r.kind)}</strong>
                      {source !== null && (
                        <span
                          className="dbm-role"
                          data-testid="dbm-rec-source"
                          data-source={source}
                        >
                          {sourceLabel(source)}
                        </span>
                      )}
                      {object.length > 0 && (
                        <span className="dbm-lock__text" data-testid="dbm-rec-object">
                          {object.map((v, j) => (
                            <span key={String(j)}>
                              {j > 0 && '.'}
                              <SafeText value={v} mono />
                            </span>
                          ))}
                        </span>
                      )}
                    </div>
                    {r.text !== null && (
                      <div className="dbm-rec__sql">
                        {r.signature !== null ? (
                          <Link
                            to={queryHref(r.signature)}
                            className="dbm-sql-cell"
                            data-testid="dbm-rec-query"
                          >
                            <SafeText value={r.text} maxLines={1} mono />
                          </Link>
                        ) : (
                          <SafeText value={r.text} maxLines={1} mono />
                        )}
                      </div>
                    )}
                    {details.length > 0 && (
                      <dl className="dbm-rec__facts" data-testid="dbm-rec-detail">
                        {details
                          .filter((d) => d.key !== 'source')
                          .map((d) => (
                            <div key={d.key} className="dbm-fact" data-key={d.key}>
                              <dt className="dbm-fact__label">{detailLabel(d.key)}</dt>
                              <dd className="dbm-num">{detailValue(d)}</dd>
                            </div>
                          ))}
                      </dl>
                    )}
                    {hint !== null && (
                      <p className="dbm-muted dbm-rec__hint" data-testid="dbm-rec-hint">
                        {hint}
                      </p>
                    )}
                    <StoredSighting rec={r} />
                  </li>
                );
              })}
            </ul>
          </div>
        );
      }}
    </ReadState>
  );
}

export function CollectionTab({
  entityId,
  vendor,
  now,
  canManage,
  manageHref,
}: {
  readonly entityId: string;
  readonly vendor: DatabaseVendor;
  readonly now: number;
  readonly canManage: boolean;
  readonly manageHref: string;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const monitoring = useDatabaseMonitoring(entityId);
  const instance = monitoring.data?.data.instances[0] ?? null;
  // The fix SQL of reduced items: the script of the target's hosting and reported version.
  // Asked once the monitoring read answered: the script follows the reported version and hosting.
  const settled = monitoring.data !== undefined || monitoring.isError;
  const install = useInstallSql(
    canManage && vendor !== 'other' && settled
      ? {
          vendor,
          variant: instance?.variant ?? null,
          version: installVersionOf(vendor, instance?.server_version ?? null),
        }
      : null,
  );
  const script = install.data === undefined ? null : installScriptOf(install.data.data);
  return (
    <div className="dbm-panel" data-testid="dbm-collection-tab">
      <ReadState query={monitoring} variant="table" data-testid="dbm-collection">
        {() =>
          monitoring.data === undefined ? null : (
            <CollectionStatusPanel
              monitoring={monitoring.data.data}
              now={now}
              script={script}
              manageHref={canManage ? manageHref : null}
            />
          )
        }
      </ReadState>
      {canManage && vendor !== 'other' && settled && (
        <Card title={t('dbm:install.title')} data-testid="dbm-collection-install">
          <InstallSqlSection
            vendor={vendor}
            variant={instance?.variant ?? null}
            serverVersion={instance?.server_version ?? null}
          />
        </Card>
      )}
    </div>
  );
}

// SPDX-License-Identifier: Apache-2.0
//
// Hosts `/hosts` (docs/27 §4, ADR-0011 C-336, C-333): every visible host, Rocky Linux and EC2
// alike, with its state (the host agent's `host_agent_up`, the EC2 state and status checks), name,
// sources (host agent, EC2, Java agent), environment, teams, CPU, memory, the fullest filesystem,
// load per CPU, the open alerts of its rules and the last report. Search (server-side, name or
// alias), source and one `key:value` tag filter live in the URL; the environment is the top bar's
// (sent as `tag=env:<env>`), the team filter is the top bar's (or a team name in the URL).
// Worst state first by default; CPU, memory, disk, load and name sort on the server. Refreshes
// every 30 seconds. Without hosts the empty state points administrators to the host agent install
// tab. Host names, tags and team names are collected or operator-typed strings: SafeText only.
// ADR-0011 C-342: the host agent's settings state (applied vN, pending, rejected with the host's
// reason in a hint, never synced) and its version with an "Outdated" mark.
import { useEffect, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router';

import { errorInfo } from '../../api/errors';
import {
  HOST_SORTS,
  useEc2Instances,
  useHosts,
  type Ec2Instance,
  type HostRow,
  type HostSort,
} from '../../api/hosts';
import { untrusted } from '../../api/untrusted';
import { DataTable, type DataTableColumn, type SortSpec } from '../../components/DataTable';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { Notice } from '../../components/Notice';
import { PageHeader } from '../../components/PageHeader';
import { SafeText } from '../../components/SafeText';
import { useFormat } from '../../i18n/format';
import { hrefWithState } from '../../routes/navigation';
import { HOST_SOURCE_FILTERS, HostsQ } from '../../state/infraUrlState';
import { useCan } from '../../state/permissions';
import { useTeamFilter } from '../../state/teamFilter';
import { useClock } from '../../state/useTimeRange';
import { useUrlState } from '../../state/useUrlState';
import { MISSING_DASH } from '../../utils/missing';
import { AgentVersion, SettingsState } from '../infra/hostSettings';
import {
  AlertCount,
  alertCounts,
  Ago,
  HOST_HEALTH_ORDER,
  hostHealth,
  HostHealthBadge,
  numberText,
  percentText,
  Sources,
  teamFilterNames,
  teamNamesOfTag,
  useActiveAlerts,
  type HostHealth,
} from '../infra/parts';
import { hostPath, integrationsTabPath } from '../infra/paths';

import '../../components/controls.css';
import '../infra/infra.css';

const SEARCH_DEBOUNCE_MS = 300;

/** Column id to the server's sort (the status column is the default, worst first). */
const SORT_OF_COLUMN: Readonly<Record<string, HostSort>> = {
  status: 'status',
  name: 'name',
  cpu: 'cpu',
  memory: 'memory',
  disk: 'disk',
  load: 'load',
};

/** The server sort of the URL's `sort` (`<key>:<dir>`), status by default. */
export function hostSortOf(sort: string | undefined): HostSort {
  const key = sort?.split(':')[0];
  return (HOST_SORTS as readonly string[]).includes(key ?? '') ? (key as HostSort) : 'status';
}

interface HostView {
  readonly row: HostRow;
  readonly ec2: Ec2Instance | undefined;
  readonly health: HostHealth;
  readonly teams: readonly string[];
}

export function HostsPage() {
  const { t } = useTranslation(['common', 'infra']);
  const format = useFormat();
  const navigate = useNavigate();
  const { state, set } = useUrlState(HostsQ);
  const team = useTeamFilter();
  const canInstall = useCan('integrations.manage');
  const now = useClock(10_000);
  const q = state.q === undefined ? undefined : String(state.q);
  const sort = hostSortOf(state.sort);

  const [typed, setTyped] = useState(q ?? '');
  useEffect(() => {
    const next = typed.trim();
    if (next === (q ?? '')) {
      return undefined;
    }
    const timer = window.setTimeout(() => {
      set({ q: next === '' ? undefined : untrusted(next) }, { replace: true });
    }, SEARCH_DEBOUNCE_MS);
    return () => {
      window.clearTimeout(timer);
    };
  }, [typed, q, set]);

  const [typedTag, setTypedTag] = useState(state.tag === undefined ? '' : String(state.tag));
  const tagFilter = state.tag === undefined ? null : String(state.tag);
  const tagInvalid = typedTag.trim() !== '' && !typedTag.includes(':');

  const params = useMemo(() => {
    const tags: string[] = [];
    if (state.env !== undefined && state.env !== '') tags.push(`env:${String(state.env)}`);
    if (tagFilter !== null && tagFilter.includes(':')) tags.push(tagFilter);
    return {
      ...(q === undefined ? {} : { q }),
      tags,
      ...(state.source === 'all' ? {} : { source: state.source }),
      sort,
    };
  }, [q, state.env, state.source, tagFilter, sort]);
  const hosts = useHosts(params, team.ready);
  const rows = hosts.data?.data.hosts;
  const anyEc2 = rows?.some((row) => row.sources.includes('ec2')) ?? false;
  const ec2 = useEc2Instances(anyEc2);
  const active = useActiveAlerts();

  const urlTeam = state.team === undefined ? undefined : String(state.team);
  const teamNames = useMemo(
    () => (urlTeam === undefined ? teamFilterNames(team.param, team.teams) : [urlTeam]),
    [urlTeam, team.param, team.teams],
  );

  const views = useMemo((): HostView[] => {
    const byEntity = new Map((ec2.data ?? []).map((i) => [i.entity_id, i] as const));
    const wanted = teamNames === null ? null : new Set(teamNames.map((n) => n.toLowerCase()));
    const out: HostView[] = [];
    for (const row of rows ?? []) {
      const teams = teamNamesOfTag(row.tags.team);
      if (wanted !== null && !teams.some((name) => wanted.has(name.toLowerCase()))) {
        continue;
      }
      const instance = byEntity.get(row.entity_id);
      out.push({ row, ec2: instance, health: hostHealth(row, instance), teams });
    }
    if (sort === 'status') {
      // The server orders by its own status; the EC2 state refines it here.
      const rank = (h: HostHealth): number => HOST_HEALTH_ORDER.indexOf(h);
      out.sort((a, b) => rank(a.health) - rank(b.health));
    }
    return out;
  }, [rows, ec2.data, teamNames, sort]);

  const alerts = useMemo(() => alertCounts(active.data, 'host'), [active.data]);
  const summary = useMemo(() => {
    const counts = new Map<HostHealth, number>();
    for (const view of views) counts.set(view.health, (counts.get(view.health) ?? 0) + 1);
    return HOST_HEALTH_ORDER.filter((h) => (counts.get(h) ?? 0) > 0).map((h) => ({
      health: h,
      count: counts.get(h) ?? 0,
    }));
  }, [views]);

  const filtered =
    q !== undefined ||
    state.source !== 'all' ||
    tagFilter !== null ||
    teamNames !== null ||
    (state.env !== undefined && state.env !== '');

  const columns = useMemo(
    (): DataTableColumn<HostView>[] => [
      {
        id: 'status',
        header: t('infra:hosts.column.status'),
        // Descending puts the problems first (down, impaired, ...), as the server's status sort.
        value: (v) => HOST_HEALTH_ORDER.length - HOST_HEALTH_ORDER.indexOf(v.health),
        width: 150,
        sortable: true,
        render: (v) => <HostHealthBadge health={v.health} />,
      },
      {
        id: 'name',
        header: t('infra:hosts.column.name'),
        value: (v) => v.row.name,
        grow: 2,
        sortable: true,
        render: (v) => (
          <Link to={hrefWithState(hostPath(v.row.entity_id), state)} data-testid="infra-host-link">
            <SafeText value={v.row.name} />
          </Link>
        ),
      },
      {
        id: 'sources',
        header: t('infra:hosts.column.sources'),
        value: (v) => v.row.sources.join(','),
        width: 170,
        render: (v) => <Sources sources={v.row.sources} />,
      },
      {
        id: 'env',
        header: t('infra:hosts.column.env'),
        value: (v) => v.row.env,
        width: 100,
        render: (v) => <SafeText value={v.row.env} />,
      },
      {
        id: 'team',
        header: t('infra:hosts.column.team'),
        value: (v) => v.teams.join(', '),
        width: 130,
        render: (v) =>
          v.teams.length === 0 ? (
            <span className="infra-muted">{MISSING_DASH}</span>
          ) : (
            <SafeText value={v.teams.join(', ')} />
          ),
      },
      {
        id: 'cpu',
        header: t('infra:hosts.column.cpu'),
        value: (v) => v.row.cpu_utilization,
        width: 80,
        align: 'end',
        sortable: true,
        render: (v) => (
          <span className={(v.row.cpu_utilization ?? 0) >= 90 ? 'infra-warn' : undefined}>
            {percentText(v.row.cpu_utilization, format)}
          </span>
        ),
      },
      {
        id: 'memory',
        header: t('infra:hosts.column.memory'),
        value: (v) => v.row.memory_utilization,
        width: 90,
        align: 'end',
        sortable: true,
        render: (v) => (
          <span className={(v.row.memory_utilization ?? 0) >= 90 ? 'infra-warn' : undefined}>
            {percentText(v.row.memory_utilization, format)}
          </span>
        ),
      },
      {
        id: 'disk',
        header: t('infra:hosts.column.disk'),
        value: (v) => v.row.disk_max_utilization,
        width: 96,
        align: 'end',
        sortable: true,
        render: (v) => (
          <span
            className={
              (v.row.disk_max_utilization ?? 0) >= 95
                ? 'infra-bad'
                : (v.row.disk_max_utilization ?? 0) >= 85
                  ? 'infra-warn'
                  : undefined
            }
          >
            {percentText(v.row.disk_max_utilization, format)}
          </span>
        ),
      },
      {
        id: 'load',
        header: t('infra:hosts.column.load'),
        value: (v) => v.row.load_5m_per_cpu,
        width: 96,
        align: 'end',
        sortable: true,
        render: (v) => numberText(v.row.load_5m_per_cpu, format, 2),
      },
      {
        id: 'alerts',
        header: t('infra:hosts.column.alerts'),
        value: (v) => alerts.get(String(v.row.name))?.count ?? 0,
        width: 80,
        align: 'end',
        render: (v) => <AlertCount count={alerts.get(String(v.row.name))} />,
      },
      {
        // The remote settings of a host agent host (C-342): applied vN, pending, rejected (the
        // host's reason in a hint), never synced or local settings; a dash without a host agent.
        id: 'settings',
        header: t('infra:hosts.column.settings'),
        value: (v) => v.row.settings?.sync_state ?? null,
        width: 140,
        render: (v) => <SettingsState settings={v.row.settings} />,
      },
      {
        id: 'agent',
        header: t('infra:hosts.column.agent'),
        value: (v) => v.row.agent_version,
        width: 150,
        render: (v) =>
          v.row.agent_version === null ? (
            <span className="infra-muted">{MISSING_DASH}</span>
          ) : (
            <AgentVersion outdated={v.row.agent_outdated}>
              <SafeText value={v.row.agent_version} mono />
            </AgentVersion>
          ),
      },
      {
        id: 'last',
        header: t('infra:hosts.column.lastReport'),
        value: (v) => v.row.last_report ?? v.row.last_seen,
        width: 130,
        timeZone: false,
        render: (v) => <Ago iso={v.row.last_report ?? v.row.last_seen} now={now} />,
      },
    ],
    [t, format, alerts, now, state],
  );

  const screenState: 'loading' | 'error' | 'empty' | 'none' | 'ready' =
    rows === undefined
      ? hosts.isError
        ? 'error'
        : 'loading'
      : views.length > 0
        ? 'ready'
        : filtered
          ? 'none'
          : 'empty';

  const installHref = integrationsTabPath('hosts');

  return (
    <section
      className="infra"
      aria-labelledby="infra-hosts-title"
      data-testid="infra-hosts-page"
      data-state={screenState}
    >
      <PageHeader
        titleId="infra-hosts-title"
        title={t('infra:hosts.title')}
        description={t('infra:hosts.description')}
        meta={
          screenState === 'ready' ? (
            <span className="infra-muted" data-testid="infra-hosts-count">
              {t('infra:hosts.count', { count: views.length })}
            </span>
          ) : undefined
        }
        actions={
          canInstall ? (
            <Link
              to={installHref}
              className="control-button"
              data-testid="infra-hosts-install-link"
            >
              {t('infra:hosts.install')}
            </Link>
          ) : undefined
        }
      />
      {summary.length > 0 ? (
        <div className="infra-summary" data-testid="infra-hosts-summary">
          {summary.map((item) => (
            <span
              key={item.health}
              className="infra-summary__item"
              data-health={item.health}
              data-testid="infra-hosts-summary-item"
            >
              <HostHealthBadge health={item.health} data-testid="infra-hosts-summary-badge" />
              <span className="infra-summary__value">{item.count}</span>
            </span>
          ))}
        </div>
      ) : null}
      <div className="infra-toolbar" role="search" data-testid="infra-hosts-toolbar">
        <label className="infra-field">
          <span className="infra-field__label">{t('infra:hosts.search')}</span>
          <input
            className="infra-input"
            type="search"
            maxLength={256}
            value={typed}
            placeholder={t('infra:hosts.searchPlaceholder')}
            onChange={(event) => {
              setTyped(event.target.value);
            }}
            data-testid="infra-hosts-search"
          />
        </label>
        <label className="infra-field">
          <span className="infra-field__label">{t('infra:hosts.filter.source')}</span>
          <select
            className="infra-input"
            value={state.source}
            onChange={(event) => {
              const value = event.target.value as (typeof HOST_SOURCE_FILTERS)[number];
              set({ source: value }, { replace: false });
            }}
            data-testid="infra-hosts-source"
          >
            {HOST_SOURCE_FILTERS.map((value) => (
              <option key={value} value={value}>
                {value === 'all' ? t('infra:hosts.filter.allSources') : t(`infra:source.${value}`)}
              </option>
            ))}
          </select>
        </label>
        <form
          className="infra-field"
          onSubmit={(event) => {
            event.preventDefault();
            const next = typedTag.trim();
            if (next !== '' && !next.includes(':')) {
              return;
            }
            set({ tag: next === '' ? undefined : untrusted(next) }, { replace: false });
          }}
        >
          <label className="infra-field">
            <span className="infra-field__label">{t('infra:hosts.filter.tag')}</span>
            <input
              className="infra-input"
              maxLength={256}
              value={typedTag}
              placeholder={t('infra:hosts.filter.tagPlaceholder')}
              aria-invalid={tagInvalid || undefined}
              onChange={(event) => {
                setTypedTag(event.target.value);
              }}
              data-testid="infra-hosts-tag"
            />
          </label>
          {tagInvalid ? (
            <span className="infra-warn" role="alert" data-testid="infra-hosts-tag-invalid">
              {t('infra:hosts.filter.tagInvalid')}
            </span>
          ) : null}
        </form>
        {urlTeam === undefined ? null : (
          <span className="infra-muted" data-testid="infra-hosts-team">
            {t('infra:hosts.filter.team')} <SafeText value={urlTeam} />
          </span>
        )}
        {filtered ? (
          <button
            type="button"
            className="control-button"
            onClick={() => {
              setTyped('');
              setTypedTag('');
              set(
                { q: undefined, source: 'all', tag: undefined, team: undefined },
                { replace: false },
              );
            }}
            data-testid="infra-hosts-clear"
          >
            {t('infra:hosts.filter.clear')}
          </button>
        ) : null}
      </div>
      {hosts.data?.data.truncated ? (
        <Notice tone="warn" data-testid="infra-hosts-truncated">
          {t('infra:hosts.truncated')}
        </Notice>
      ) : null}
      {screenState === 'loading' ? (
        <LoadingState variant="table" data-testid="infra-hosts-loading" />
      ) : screenState === 'error' ? (
        <ErrorState
          error={errorInfo(hosts.error)}
          onRetry={() => {
            void hosts.refetch();
          }}
          data-testid="infra-hosts-error"
        />
      ) : screenState === 'empty' ? (
        <EmptyState
          title={t('infra:hosts.empty.title')}
          description={t(
            canInstall ? 'infra:hosts.empty.description' : 'infra:hosts.empty.descriptionViewer',
          )}
          actions={
            canInstall
              ? [
                  {
                    label: t('infra:hosts.install'),
                    primary: true,
                    onClick: () => {
                      void navigate(installHref);
                    },
                    'data-testid': 'infra-hosts-empty-install',
                  },
                ]
              : []
          }
          data-testid="infra-hosts-empty"
        />
      ) : screenState === 'none' ? (
        <EmptyState
          title={t('infra:hosts.none.title')}
          description={t('infra:hosts.none.description')}
          data-testid="infra-hosts-none"
        />
      ) : (
        <DataTable
          tableId="infra-hosts"
          caption={t('infra:hosts.title')}
          columns={columns}
          rows={views}
          rowKey={(v) => v.row.entity_id}
          sort={{ id: sort, desc: sort !== 'name' }}
          onSortChange={(next: SortSpec | null) => {
            const target = next === null ? 'status' : (SORT_OF_COLUMN[next.id] ?? 'status');
            set(
              {
                sort:
                  target === 'status'
                    ? undefined
                    : `${target}:${target === 'name' ? 'asc' : 'desc'}`,
              },
              { replace: false },
            );
          }}
          dataComplete={hosts.data?.data.truncated !== true}
          rowAttributes={(v) => ({
            'data-entity-id': v.row.entity_id,
            'data-health': v.health,
          })}
        />
      )}
    </section>
  );
}

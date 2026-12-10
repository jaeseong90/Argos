// SPDX-License-Identifier: Apache-2.0
//
// Database list `/databases` (docs/15 §9.22, ADR-0011 C-293, C-295 (5)): the first screen of the
// Databases area. Every database instance the user may see (C-289: administrators, users who see
// an application that uses it, members of a team it is assigned to): discovered from the agents'
// connections (`db_target`) and registered for monitoring, with vendor, address, monitoring state,
// the services that use it and when it was last seen. Narrowed by the team filter of the top bar;
// the search goes to the server (`q`, name or address), the vendor and monitoring filters apply to
// the loaded rows. Pages of 200 load on demand up to 1,000 rows, then the screen says to search.
// Administrators get the way to Administration › Database monitoring (register, settings).
// Clusters (Aurora, RDS; ADR-0011 C-301, C-323) are one row with a toggle that opens their loaded
// members right under them, each with its replication role (writer, reader, primary, replica) and
// its own monitoring state; the role column says the same for every monitored instance.
//
// States (docs/15 §6.7): loading, empty with the next step (how databases appear; administrators
// can register one), empty because of the team filter (show all teams) or of the search and
// filters (clear them), error with retry, and the data. Names, addresses and service names are
// collected strings rendered as text (SafeText, SEC-60), never in a `title` attribute.
import { useInfiniteQuery } from '@tanstack/react-query';
import { useEffect, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router';

import {
  DATABASE_LIST_MAX,
  DATABASE_VENDORS,
  databaseKeys,
  listDatabases,
  useDatabaseHealth,
  withHealth,
  type DatabaseEntity,
  type DatabaseVendor,
} from '../../api/databases';
import { useDbmSummary, type DbmSummaryRow } from '../../api/dbm';
import { errorInfo } from '../../api/errors';
import { untrusted } from '../../api/untrusted';
import { Card } from '../../components/Card';
import {
  COLUMN_WIDTH,
  compareCellValues,
  DataTable,
  type DataTableColumn,
  type SortSpec,
} from '../../components/DataTable';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { Hint } from '../../components/Hint';
import { LoadingState } from '../../components/LoadingState';
import { Notice } from '../../components/Notice';
import { PageHeader } from '../../components/PageHeader';
import { SafeText } from '../../components/SafeText';
import { Select } from '../../components/Select';
import { useFormat } from '../../i18n/format';
import { hrefWithState } from '../../routes/navigation';
import { useApps } from '../../routes/TopBar';
import { useCan } from '../../state/permissions';
import { useTeamFilter } from '../../state/teamFilter';
import { DatabasesQ } from '../../state/urlState';
import { useClock, useTimeRange } from '../../state/useTimeRange';
import { useUrlState } from '../../state/useUrlState';
import { formatPercent } from '../../utils/format';
import { MISSING_DASH } from '../../utils/missing';

import { areaScopeOf } from './area/areaScope';
import { FleetOverview, type FleetStatusFilter } from './area/FleetOverview';
import { LoadSparkline } from './area/LoadSparkline';
import {
  isWriterRole,
  nestClusters,
  roleCounts,
  valueComparator,
  type NestedRow,
} from './dbm/clusters';
import {
  callerApps,
  connectionUsage,
  hasTag,
  LIST_SUMMARY_MAX,
  listDefaultOrder,
  loadByGroup,
  loadTotal,
  tagOptions,
} from './dbm/listSummary';
import { notOffered } from './dbm/parts';
import { WaitGroupBar } from './dbm/WaitGroupBar';
import { BADGE_ORDER, badgeState, MonitoringBadge } from './MonitoringBadge';
import { UsedByCell, useUsedBy } from './usedBy';

import '../../components/controls.css';
import './databases.css';

/** Delay between the last key of the search and the request. */
export const DATABASE_LIST_SEARCH_DEBOUNCE_MS = 300;

type VendorFilter = 'all' | DatabaseVendor;
/** A row of the list: a database with its place under its cluster. */
type ListRow = NestedRow<DatabaseEntity>;
type MonitoringFilter = 'all' | 'monitored' | 'unmonitored';

/** The rows the vendor and monitoring filters keep. */
export function filterDatabases(
  rows: readonly DatabaseEntity[],
  vendor: VendorFilter,
  monitoring: MonitoringFilter,
): DatabaseEntity[] {
  return rows.filter(
    (row) =>
      (vendor === 'all' || row.vendor === vendor) &&
      (monitoring === 'all' || row.monitoring === monitoring),
  );
}

/** The path of a database screen, carrying the global keys. */
export function databasePath(id: string): string {
  return `/databases/${id}`;
}

/** Collection states of a database monitoring summary row (ADR-0011 C-306). */
const COLLECTION_STATUSES = ['ok', 'warning', 'critical', 'unknown'] as const;

/** The capability colour of each collection state (dbm.css). */
const COLLECTION_CAP = {
  ok: 'available',
  warning: 'reduced',
  critical: 'unavailable',
  unknown: 'unknown',
} as const;

/** The alert column's order: critical, warning, none. */
function alertRank(row: DbmSummaryRow): number {
  if (row.alerts_firing === 0) {
    return 0;
  }
  return row.alert_severity === 'critical' ? 2 : 1;
}

/** The admin screen of monitoring targets (ADR-0011 C-295 (4)). */
export const INTEGRATIONS_PATH = '/admin/integrations';

export function DatabasesPage() {
  const { t } = useTranslation(['common', 'databases', 'dbm']);
  const format = useFormat();
  const navigate = useNavigate();
  const { state, set } = useUrlState(DatabasesQ);
  const team = useTeamFilter();
  const canManage = useCan('integrations.manage');
  const { apps } = useApps();
  const now = useClock(30_000);
  const time = useTimeRange();
  const q = state.q === undefined ? null : String(state.q);
  // Clusters start closed; the open ones and the column sort stay while the screen is open.
  const [expanded, setExpanded] = useState<ReadonlySet<string>>(() => new Set());
  const [sortSpec, setSortSpec] = useState<SortSpec | null>(null);
  // Column choices of the user (id -> shown). Columns that appear later (the role column once
  // the summary names a role) are shown unless the user hid them.
  const [columnChoice, setColumnChoice] = useState<ReadonlyMap<string, boolean>>(() => new Map());
  const toggleCluster = (id: string): void => {
    setExpanded((prev) => {
      const next = new Set(prev);
      if (next.has(id)) next.delete(id);
      else next.add(id);
      return next;
    });
  };

  // The search box writes `q` to the URL 300 ms after the last key (one request per pause).
  const [typed, setTyped] = useState(q ?? '');
  useEffect(() => {
    const next = typed.trim();
    if (next === (q ?? '')) {
      return undefined;
    }
    const timer = window.setTimeout(() => {
      set({ q: next === '' ? undefined : untrusted(next) }, { replace: true });
    }, DATABASE_LIST_SEARCH_DEBOUNCE_MS);
    return () => {
      window.clearTimeout(timer);
    };
  }, [typed, q, set]);

  const list = useInfiniteQuery({
    queryKey: databaseKeys.list({ q, team: team.param ?? null }),
    queryFn: ({ pageParam, signal }) =>
      listDatabases(
        { q: q ?? undefined, team: team.param, cursor: pageParam ?? undefined },
        signal,
      ),
    // The team list first, so a team member never sees every database first (C-284 (3)).
    enabled: team.ready,
    initialPageParam: null as string | null,
    getNextPageParam: (last) => last.nextCursor,
    staleTime: 30_000,
    // A new search keeps the rows (and the search box) on screen until its answer arrives.
    placeholderData: (previous) => previous,
  });
  const listed = useMemo(() => list.data?.pages.flatMap((page) => page.items) ?? [], [list.data]);
  // The last connection check of the monitored databases (one metrics query, every minute).
  const anyMonitored = listed.some((row) => row.monitoring === 'monitored');
  const health = useDatabaseHealth(null, anyMonitored);
  const loaded = useMemo(
    () => listed.map((row) => withHealth(row, health.data ?? null)),
    [listed, health.data],
  );
  const capped = loaded.length >= DATABASE_LIST_MAX;
  const hasMore = list.hasNextPage && !capped;
  const vendor = state.vendor;
  const monitoring = state.monitoring;
  const tag = state.tag === undefined ? null : String(state.tag);
  const caller = state.caller === undefined ? null : Number(state.caller);
  const base = useMemo(
    () =>
      filterDatabases(loaded, vendor, monitoring)
        .filter((row) => hasTag(row, tag))
        .sort((a, b) => a.name.localeCompare(b.name) || a.address.localeCompare(b.address)),
    [loaded, vendor, monitoring, tag],
  );
  const usedBy = useUsedBy(base);
  // The calling-application filter keeps the rows whose services are read and include it; rows
  // still loading or beyond the looked-up ones are left out (and a notice says so).
  const byCaller = useMemo(() => {
    if (caller === null) {
      return base;
    }
    return base.filter((row) => {
      const entry = usedBy.get(row.id);
      return entry?.state === 'ready' && callerApps(entry.services).includes(caller);
    });
  }, [base, usedBy, caller]);
  const callerPartial =
    caller !== null && base.some((row) => usedBy.get(row.id)?.state !== 'ready');
  const callerOptions = useMemo(() => {
    const ids = new Set<number>();
    for (const entry of usedBy.values()) {
      if (entry.state === 'ready') {
        for (const id of callerApps(entry.services)) ids.add(id);
      }
    }
    if (caller !== null) ids.add(caller);
    return [...ids]
      .map((id) => ({ id, name: apps.find((a) => a.app_id === id)?.name ?? null }))
      .sort((a, b) => String(a.name ?? a.id).localeCompare(String(b.name ?? b.id)));
  }, [usedBy, caller, apps]);
  const tags = useMemo(() => {
    const options = tagOptions(loaded);
    return tag !== null && !options.includes(tag) ? [tag, ...options] : options;
  }, [loaded, tag]);

  // Database monitoring columns (docs/21 §8 (1)): the last 15 minutes of the monitored rows.
  const summaryIds = useMemo(
    () =>
      base
        .filter((row) => row.monitoring === 'monitored')
        .slice(0, LIST_SUMMARY_MAX)
        .map((row) => row.id),
    [base],
  );
  // The list follows the global time range (docs/26 §2.1.1); the "now" columns are the newest
  // points whatever the range.
  const summaryRange = time.queryRange;
  const summary = useDbmSummary(summaryIds, summaryRange, summaryIds.length > 0);
  const summaryById = useMemo(() => {
    const out = new Map<string, DbmSummaryRow>();
    for (const row of summary.data?.data ?? []) out.set(row.entity_id, row);
    return out;
  }, [summary.data]);
  const loadScale = useMemo(() => {
    let max = 0;
    for (const row of summaryById.values()) max = Math.max(max, loadTotal(loadByGroup(row)) ?? 0);
    return max > 0 ? max : null;
  }, [summaryById]);
  const trendScale = useMemo(() => {
    let max = 0;
    for (const row of summaryById.values()) {
      for (const v of row.load_trend) {
        if (v !== null) {
          max = Math.max(max, v);
        }
      }
    }
    return max;
  }, [summaryById]);
  // The status band's filter (docs/26 §2.1.1): a summary status, or the unmonitored rows.
  const statusFilter: FleetStatusFilter = state.status;
  const rows = useMemo(
    () =>
      statusFilter === 'all'
        ? byCaller
        : byCaller.filter((row) =>
            statusFilter === 'unmonitored'
              ? row.monitoring === 'unmonitored'
              : row.monitoring === 'monitored' && summaryById.get(row.id)?.status === statusFilter,
          ),
    [byCaller, statusFilter, summaryById],
  );
  const fleetScope = useMemo(
    () => areaScopeOf({ vendor, tag: state.tag, caller: state.caller }, team.param),
    [vendor, state.tag, state.caller, team.param],
  );
  const showSummary = summaryIds.length > 0;
  // The role column when a monitored instance reports a role or a cluster is listed.
  const showRole =
    base.some((row) => row.memberCount > 0) ||
    [...summaryById.values()].some((row) => row.replication_role !== null);
  const summaryFailed = summary.isError && !notOffered(summary.error);
  const filtered =
    vendor !== 'all' ||
    monitoring !== 'all' ||
    tag !== null ||
    caller !== null ||
    statusFilter !== 'all';
  const searched = q !== null;

  const screenState: 'loading' | 'error' | 'empty' | 'ready' =
    !team.ready || list.isPending
      ? 'loading'
      : list.isError && list.data === undefined
        ? 'error'
        : loaded.length === 0 && !searched
          ? 'empty'
          : 'ready';

  const counts = useMemo(() => {
    let monitored = 0;
    let unmonitored = 0;
    for (const row of loaded) {
      if (row.monitoring === 'monitored') monitored += 1;
      else unmonitored += 1;
    }
    return { monitored, unmonitored };
  }, [loaded]);

  const columns: DataTableColumn<ListRow>[] = [
    {
      id: 'name',
      header: t('databases:list.col.name'),
      value: (row) => row.name,
      sortable: true,
      grow: 2,
      minWidth: 160,
      render: (row) => (
        <span
          className={`db-name-cell${row.listDepth === 1 ? ' db-name-cell--member' : ''}`}
          data-testid={row.listDepth === 1 ? 'db-cluster-member' : undefined}
        >
          {row.listMembers.length > 0 && (
            <button
              type="button"
              className="db-cluster-toggle"
              aria-expanded={expanded.has(row.id)}
              aria-label={t(
                expanded.has(row.id) ? 'dbm:list.clusterClose' : 'dbm:list.clusterOpen',
                {
                  count: row.listMembers.length,
                },
              )}
              onClick={() => {
                toggleCluster(row.id);
              }}
              data-testid="db-cluster-toggle"
            />
          )}
          <Link
            className="db-name-link"
            to={hrefWithState(databasePath(row.id), state)}
            data-testid="db-row-link"
          >
            <SafeText value={row.name} />
          </Link>
          {row.memberCount > 0 && (
            <span className="pill pill--info" data-testid="db-cluster">
              {t('databases:list.cluster', { count: row.memberCount })}
            </span>
          )}
        </span>
      ),
    },
    {
      id: 'vendor',
      header: t('databases:list.col.vendor'),
      value: (row) => t(`databases:vendor.${row.vendor}`),
      sortable: true,
      width: 120,
      render: (row) => <VendorName database={row} />,
    },
    {
      id: 'address',
      header: t('databases:list.col.address'),
      value: (row) => row.address,
      sortable: true,
      grow: 2,
      minWidth: 160,
      render: (row) => <SafeText value={row.address} mono />,
    },
    {
      id: 'monitoring',
      header: t('databases:list.col.monitoring'),
      value: (row) => BADGE_ORDER[badgeState(row)],
      sortable: true,
      width: 150,
      render: (row) => <MonitoringBadge database={row} data-testid="db-monitoring" />,
    },
    ...(showRole ? [roleColumn()] : []),
    ...(showSummary ? summaryColumns() : []),
    {
      id: 'usedBy',
      header: t('databases:list.col.usedBy'),
      value: (row) => {
        const entry = usedBy.get(row.id);
        return entry?.state === 'ready' ? entry.total : null;
      },
      sortable: true,
      width: 240,
      render: (row) => (
        <UsedByCell
          usedBy={usedBy.get(row.id)}
          apps={apps}
          databaseHref={hrefWithState(databasePath(row.id), state)}
        />
      ),
    },
    {
      id: 'lastSeen',
      header: t('databases:list.col.lastSeen'),
      value: (row) => (row.lastSeen === null ? null : Date.parse(row.lastSeen)),
      sortable: true,
      width: COLUMN_WIDTH.number + 40,
      render: (row) => <RelativeTime iso={row.lastSeen} now={now} />,
    },
    ...(canManage
      ? [
          {
            id: 'actions',
            header: t('databases:list.col.actions'),
            value: () => null,
            width: 170,
            render: (row: ListRow) => (
              <Link
                className="db-muted-link"
                to={INTEGRATIONS_PATH}
                data-testid={row.monitoring === 'monitored' ? 'db-row-settings' : 'db-row-setup'}
              >
                {row.monitoring === 'monitored'
                  ? t('databases:list.settings')
                  : t('databases:list.setUp')}
              </Link>
            ),
          } satisfies DataTableColumn<ListRow>,
        ]
      : []),
  ];
  const visibleColumns = columns
    .filter((column) => columnChoice.get(column.id) ?? column.defaultHidden !== true)
    .map((column) => column.id);
  const changeVisibleColumns = (ids: string[]): void => {
    setColumnChoice((prev) => {
      const next = new Map(prev);
      for (const column of columns) next.set(column.id, ids.includes(column.id));
      return next;
    });
  };

  function roleColumn(): DataTableColumn<ListRow> {
    return {
      id: 'role',
      header: t('dbm:list.col.role'),
      value: (row) => summaryById.get(row.id)?.replication_role ?? null,
      sortable: true,
      width: 120,
      render: (row) => {
        if (row.memberCount > 0) {
          const counts = roleCounts(
            row.listMembers.map((id) => summaryById.get(id)?.replication_role ?? null),
          );
          return counts.length === 0 ? (
            <span className="db-muted">{MISSING_DASH}</span>
          ) : (
            <span className="db-role-counts" data-testid="db-cluster-roles">
              {counts.map(([role, count]) => t(`dbm:role.count.${role}`, { count })).join(' · ')}
            </span>
          );
        }
        const role = summaryById.get(row.id)?.replication_role ?? null;
        return role === null ? (
          <span className="db-muted">{MISSING_DASH}</span>
        ) : (
          <span
            className={`dbm-role${isWriterRole(role) ? ' dbm-role--writer' : ''}`}
            data-testid="db-role"
            data-role={role}
          >
            {t(`dbm:role.${role}`)}
          </span>
        );
      },
    };
  }

  function summaryColumns(): DataTableColumn<ListRow>[] {
    const of = (row: ListRow): DbmSummaryRow | undefined => summaryById.get(row.id);
    const seconds = (v: number | null | undefined) =>
      v === null || v === undefined ? (
        <span className="db-muted">{MISSING_DASH}</span>
      ) : (
        <span className="dbm-num">{format.duration(v * 1000)}</span>
      );
    return [
      {
        id: 'alerts',
        header: t('dbm:list.col.alerts'),
        value: (row) => {
          const s = of(row);
          return s === undefined ? null : alertRank(s) * 1000 + s.alerts_firing;
        },
        sortable: true,
        width: 150,
        render: (row) => {
          const s = of(row);
          if (s === undefined || s.alerts_firing === 0) {
            return <span className="db-muted">{MISSING_DASH}</span>;
          }
          const severity = s.alert_severity === 'critical' ? 'critical' : 'warn';
          const label = t('dbm:list.alertsFiring', {
            count: s.alerts_firing,
            severity: t(`dbm:area.severity.${severity}`),
          });
          const href = hrefWithState(databasePath(row.id), state);
          return (
            <Link
              className={`pill pill--${severity === 'critical' ? 'down' : 'warn'}`}
              to={
                s.alert_event_id === null
                  ? href
                  : `${href}${href.includes('?') ? '&' : '?'}alert=${encodeURIComponent(s.alert_event_id)}`
              }
              data-testid="db-alerts"
              data-severity={severity}
            >
              {label}
            </Link>
          );
        },
      },
      {
        id: 'running',
        header: t('dbm:list.col.longestRunning'),
        value: (row) => of(row)?.longest_running_seconds ?? null,
        sortable: true,
        width: COLUMN_WIDTH.number + 20,
        render: (row) => seconds(of(row)?.longest_running_seconds),
      },
      {
        id: 'blocking',
        header: t('dbm:list.col.longestBlocking'),
        value: (row) => of(row)?.longest_blocking_seconds ?? null,
        sortable: true,
        width: COLUMN_WIDTH.number + 20,
        render: (row) => {
          const v = of(row)?.longest_blocking_seconds;
          return v === null || v === undefined || v <= 0 ? (
            <span className="db-muted">{MISSING_DASH}</span>
          ) : (
            <span className="dbm-num dbm-num--warn" data-testid="db-blocking">
              {format.duration(v * 1000)}
            </span>
          );
        },
      },
      {
        id: 'lag',
        header: t('dbm:list.col.lag'),
        value: (row) => of(row)?.replication_lag_seconds ?? null,
        sortable: true,
        width: COLUMN_WIDTH.number + 10,
        render: (row) => seconds(of(row)?.replication_lag_seconds),
      },
      {
        id: 'trend',
        header: t('dbm:list.col.trend'),
        value: () => null,
        width: 110,
        render: (row) =>
          row.monitoring === 'monitored' ? (
            <LoadSparkline values={of(row)?.load_trend ?? []} max={trendScale} />
          ) : (
            <span className="db-muted">{MISSING_DASH}</span>
          ),
      },
      {
        id: 'load',
        header: t('dbm:list.col.load'),
        value: (row) => loadTotal(loadByGroup(of(row))),
        sortable: true,
        width: 170,
        render: (row) =>
          row.monitoring === 'monitored' ? (
            <WaitGroupBar
              average={loadByGroup(of(row))}
              scaleMax={loadScale}
              data-testid="db-load"
            />
          ) : (
            <span className="db-muted">{MISSING_DASH}</span>
          ),
      },
      {
        id: 'latency',
        header: t('dbm:list.col.latency'),
        value: (row) => of(row)?.avg_latency_ms ?? null,
        kind: 'ms',
        sortable: true,
        width: COLUMN_WIDTH.number + 10,
      },
      {
        id: 'throughput',
        header: t('dbm:list.col.throughput'),
        value: (row) => of(row)?.calls_per_second ?? null,
        kind: 'rate',
        sortable: true,
        width: COLUMN_WIDTH.number + 20,
      },
      {
        id: 'blocked',
        header: t('dbm:list.col.blocked'),
        value: (row) => of(row)?.blocked_ratio ?? null,
        kind: 'ratio',
        sortable: true,
        width: COLUMN_WIDTH.number + 10,
        defaultHidden: true,
      },
      {
        id: 'connections',
        header: t('dbm:list.col.connections'),
        value: (row) => connectionUsage(of(row)),
        sortable: true,
        width: COLUMN_WIDTH.number + 50,
        align: 'end',
        render: (row) => {
          const usage = connectionUsage(of(row));
          const s = of(row);
          if (usage === null) {
            return <span className="db-muted">{MISSING_DASH}</span>;
          }
          const used = s?.connections_used ?? null;
          const max = s?.connections_max ?? null;
          return (
            <span
              className={`dbm-num${usage >= 0.8 ? ' dbm-num--warn' : ''}`}
              data-testid="db-connections"
              data-usage={usage}
            >
              {formatPercent(usage, format.locale)}
              {used !== null && max !== null && (
                <span className="db-muted">
                  {' '}
                  {t('dbm:list.connectionsOf', {
                    used: format.number(used, 0),
                    max: format.number(max, 0),
                  })}
                </span>
              )}
            </span>
          );
        },
      },
      {
        id: 'collection',
        header: t('dbm:list.col.collection'),
        value: (row) => of(row)?.collection_status ?? null,
        sortable: true,
        width: 120,
        defaultHidden: true,
        render: (row) => {
          const status = of(row)?.collection_status ?? null;
          if (status === null) {
            return <span className="db-muted">{MISSING_DASH}</span>;
          }
          const known = COLLECTION_STATUSES.find((c) => c === status) ?? 'unknown';
          return (
            <span
              className={`dbm-cap dbm-cap--${COLLECTION_CAP[known]}`}
              data-status={known}
              data-testid="db-collection"
            >
              {t(`dbm:list.collection.${known}`)}
            </span>
          );
        },
      },
    ];
  }

  /** The rows in the sort of the table, each cluster's members under it when open. */
  function listRows(cols: readonly DataTableColumn<ListRow>[]): ListRow[] {
    const column = sortSpec === null ? undefined : cols.find((c) => c.id === sortSpec.id);
    const plain = rows.map((row): ListRow => ({
      ...row,
      listDepth: 0,
      listParent: null,
      listMembers: [],
    }));
    return nestClusters(
      plain,
      expanded,
      column === undefined || sortSpec === null
        ? (a, b) =>
            listDefaultOrder(
              { monitoring: a.monitoring, summary: summaryById.get(a.id), name: a.name },
              { monitoring: b.monitoring, summary: summaryById.get(b.id), name: b.name },
            )
        : valueComparator<ListRow>(column.value, sortSpec.desc, compareCellValues),
    );
  }

  const toolbar = (
    <span className="db-toolbar">
      <input
        className="db-input db-search"
        type="search"
        maxLength={256}
        value={typed}
        placeholder={t('databases:list.searchPlaceholder')}
        aria-label={t('databases:list.search')}
        onChange={(event) => {
          setTyped(event.target.value);
        }}
        data-testid="db-search"
      />
      <Select<VendorFilter>
        ariaLabel={t('databases:list.vendorLabel')}
        value={vendor}
        options={[
          { value: 'all', label: t('databases:list.vendorAll') },
          ...DATABASE_VENDORS.map((v) => ({ value: v, label: t(`databases:vendor.${v}`) })),
          { value: 'other', label: t('databases:vendor.other') },
        ]}
        width="md"
        onChange={(next) => {
          set({ vendor: next }, { replace: false });
        }}
        data-testid="db-filter-vendor"
      />
      <Select<MonitoringFilter>
        ariaLabel={t('databases:list.monitoringLabel')}
        value={monitoring}
        options={[
          { value: 'all', label: t('databases:list.monitoringAll') },
          { value: 'monitored', label: t('databases:monitoring.monitored') },
          { value: 'unmonitored', label: t('databases:monitoring.unmonitored') },
        ]}
        width="md"
        onChange={(next) => {
          set({ monitoring: next }, { replace: false });
        }}
        data-testid="db-filter-monitoring"
      />
      {tags.length > 0 && (
        <Select<string>
          ariaLabel={t('dbm:list.tagLabel')}
          value={tag ?? ''}
          options={[
            { value: '', label: t('dbm:list.tagAll') },
            ...tags.map((text) => ({ value: text, label: text })),
          ]}
          width="md"
          onChange={(next) => {
            set({ tag: next === '' ? undefined : untrusted(next) }, { replace: false });
          }}
          data-testid="db-filter-tag"
        />
      )}
      {callerOptions.length > 0 && (
        <Select<string>
          ariaLabel={t('dbm:list.callerLabel')}
          value={caller === null ? '' : String(caller)}
          options={[
            { value: '', label: t('dbm:list.callerAll') },
            ...callerOptions.map((app) => ({
              value: String(app.id),
              label: app.name === null ? `#${String(app.id)}` : String(app.name),
            })),
          ]}
          width="md"
          onChange={(next) => {
            set({ caller: next === '' ? undefined : next }, { replace: false });
          }}
          data-testid="db-filter-caller"
        />
      )}
    </span>
  );

  const clearFilters = (): void => {
    setTyped('');
    set(
      {
        q: undefined,
        vendor: 'all',
        monitoring: 'all',
        tag: undefined,
        caller: undefined,
        status: 'all',
      },
      { replace: false },
    );
  };

  return (
    <section
      className="databases"
      aria-labelledby="databases-title"
      data-testid="databases-page"
      data-state={screenState}
      aria-busy={list.isFetching}
    >
      <PageHeader
        title={t('databases:list.title')}
        titleId="databases-title"
        description={t('databases:list.description')}
        actions={
          canManage ? (
            <Link
              className="control-button control-button--primary db-link-button"
              to={INTEGRATIONS_PATH}
              data-testid="db-register"
            >
              {t('databases:list.register')}
            </Link>
          ) : undefined
        }
      />
      {screenState === 'ready' && counts.monitored > 0 && (
        <FleetOverview
          scope={fleetScope}
          range={time.queryRange}
          enabled={team.ready}
          status={statusFilter}
          onStatus={(next) => {
            set({ status: next }, { replace: false });
          }}
          unmonitored={hasMore ? null : counts.unmonitored}
        />
      )}
      {screenState === 'ready' && loaded.length > 0 && (
        <p className="db-summary" data-testid="db-summary">
          <span>{t('databases:list.summary.total', { count: loaded.length })}</span>
          {hasMore && <span>{t('databases:list.summary.more')}</span>}
          <span>{t('databases:list.summary.monitored', { count: counts.monitored })}</span>
          <span>{t('databases:list.summary.unmonitored', { count: counts.unmonitored })}</span>
        </p>
      )}
      <Card
        title={t('databases:list.caption')}
        actions={screenState === 'ready' ? toolbar : undefined}
        flush={screenState === 'ready' && rows.length > 0}
        data-testid="db-list"
      >
        {screenState === 'loading' ? (
          <LoadingState variant="table" rows={6} />
        ) : screenState === 'error' ? (
          <ErrorState
            error={errorInfo(list.error)}
            onRetry={() => {
              void list.refetch();
            }}
          />
        ) : screenState === 'empty' ? (
          team.param !== undefined ? (
            <EmptyState
              title={t('databases:list.teamEmpty.title')}
              description={t('databases:list.teamEmpty.description')}
              actions={[
                {
                  label: t('databases:list.teamEmpty.action'),
                  onClick: () => {
                    team.set('all');
                  },
                  'data-testid': 'db-team-all',
                },
              ]}
              data-testid="db-team-empty"
            />
          ) : (
            <EmptyState
              title={t('databases:list.empty.title')}
              description={
                canManage
                  ? t('databases:list.empty.descriptionAdmin')
                  : t('databases:list.empty.description')
              }
              actions={
                canManage
                  ? [
                      {
                        label: t('databases:list.register'),
                        primary: true,
                        onClick: () => {
                          void navigate(INTEGRATIONS_PATH);
                        },
                        'data-testid': 'db-register-empty',
                      },
                    ]
                  : []
              }
              data-testid="db-empty"
            />
          )
        ) : (
          <>
            {health.isError && (
              <Notice tone="warn" className="db-notice" data-testid="db-health-error">
                {t('databases:list.healthError')}
              </Notice>
            )}
            {summaryFailed && (
              <Notice tone="warn" className="db-notice" data-testid="db-summary-error">
                {t('dbm:list.summaryError')}
              </Notice>
            )}
            {callerPartial && (
              <Notice tone="info" className="db-notice" data-testid="db-caller-partial">
                {t('dbm:list.callerPartial')}
              </Notice>
            )}
            {filtered && hasMore && (
              <Notice tone="info" className="db-notice" data-testid="db-filters-partial">
                {t('databases:list.filtersPartial')}
              </Notice>
            )}
            <DataTable
              tableId="databases"
              caption={t('databases:list.caption')}
              columns={columns}
              rows={listRows(columns)}
              rowKey={(row) => row.id}
              sort={sortSpec}
              onSortChange={setSortSpec}
              visibleColumns={visibleColumns}
              onVisibleColumnsChange={changeVisibleColumns}
              empty={{
                title: t('databases:list.noMatch.title'),
                description: t('databases:list.noMatch.description'),
                onClearFilters: clearFilters,
              }}
              rowAttributes={(row) => ({
                'data-entity-id': row.id,
                'data-monitoring': row.monitoring,
                'data-depth': String(row.listDepth),
                'data-parent': row.listParent ?? undefined,
              })}
            />
            {list.isFetchNextPageError && (
              <Notice tone="error" className="db-notice" data-testid="db-more-error">
                {t('databases:list.moreError')}
              </Notice>
            )}
            {hasMore && (
              <div className="db-more">
                <span className="db-muted">{t('databases:list.more')}</span>
                <button
                  type="button"
                  className="control-button"
                  disabled={list.isFetchingNextPage}
                  onClick={() => {
                    void list.fetchNextPage();
                  }}
                  data-testid="db-load-more"
                >
                  {list.isFetchingNextPage
                    ? t('databases:list.loadingMore')
                    : t('databases:list.loadMore')}
                </button>
              </div>
            )}
            {capped && list.hasNextPage && (
              <Notice tone="warn" className="db-notice" data-testid="db-cap">
                {t('databases:list.cap', { count: DATABASE_LIST_MAX })}
              </Notice>
            )}
          </>
        )}
      </Card>
    </section>
  );
}

/** The vendor's name; for a vendor outside the four, the reported name after "Other". */
export function VendorName({ database }: { readonly database: DatabaseEntity }) {
  const { t } = useTranslation(['common', 'databases']);
  if (database.vendor !== 'other' || database.vendorName === null) {
    return <span data-vendor={database.vendor}>{t(`databases:vendor.${database.vendor}`)}</span>;
  }
  return (
    <span data-vendor="other" className="db-vendor-other">
      {t('databases:vendor.other')} <SafeText value={database.vendorName} />
    </span>
  );
}

/** A relative time with the exact local time in its tooltip; the missing dash without one. */
export function RelativeTime({ iso, now }: { readonly iso: string | null; readonly now: number }) {
  const format = useFormat();
  const { t } = useTranslation();
  const ms = iso === null ? Number.NaN : Date.parse(iso);
  if (Number.isNaN(ms)) {
    return (
      <span className="db-muted" title={t('component.missing.noData')}>
        {MISSING_DASH}
      </span>
    );
  }
  return (
    <Hint title={format.dateTimeWithOffset(ms)}>
      <time dateTime={new Date(ms).toISOString()}>{format.relative(ms, now)}</time>
    </Hint>
  );
}

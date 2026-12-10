// SPDX-License-Identifier: Apache-2.0
//
// SNMP traps `/network/traps` (docs/24 §8, §12.5, ADR-0011 C-307): the traps and informs of the
// devices the user may see, newest first, over the global range (at most 90 days), with severity,
// definition name or OID, the device (or "unmatched" and the source address), version, varbind
// count and repeats; filters for severity, match method, a search (an OID and below, or a name) and
// one device (from the device page). A row opens its detail: v1 fields, the definition's
// description and reference, and the varbind table (OID, name, type, value). Administrators also
// see unmatched traps, the sources that send them and how many traps of the last hour came through
// the container gateway (their source address is rewritten, so matching by address cannot work).
// Every value a device sent is SafeText only (varbinds are masked by the server before storage).
import { useInfiniteQuery } from '@tanstack/react-query';
import { useEffect, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { errorInfo } from '../../api/errors';
import {
  getTrapSettings,
  listNetworkTraps,
  listUnmatchedTrapSources,
  NETWORK_REFRESH_MS,
  networkKeys,
  TRAP_RANGE_MAX_MS,
  useNetworkAdminRead,
  useNetworkTrap,
  type NetworkTrap,
  type NetworkTrapSettings,
  type NetworkTrapUnmatchedSource,
  type NetworkTrapVarbind,
} from '../../api/network';
import { untrusted } from '../../api/untrusted';
import { Card } from '../../components/Card';
import { COLUMN_WIDTH, DataTable, type DataTableColumn } from '../../components/DataTable';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { Notice } from '../../components/Notice';
import { PageHeader } from '../../components/PageHeader';
import { SafeLink } from '../../components/SafeLink';
import { SafeText } from '../../components/SafeText';
import { Select } from '../../components/Select';
import { Switch } from '../../components/Switch';
import { useFormat } from '../../i18n/format';
import { hrefWithState } from '../../routes/navigation';
import {
  NetworkEventsQ,
  TRAP_MATCH_FILTERS,
  TRAP_SEVERITY_FILTERS,
} from '../../state/networkUrlState';
import { useCan } from '../../state/permissions';
import { useClock, useTimeRange } from '../../state/useTimeRange';
import { useUrlState } from '../../state/useUrlState';
import { formatPercent } from '../../utils/format';
import { MISSING_DASH } from '../../utils/missing';
import { AlertDialog } from '../alerts/common/AlertDialog';

import { NETWORK_SEARCH_DEBOUNCE_MS } from './NetworkListPage';
import { Ago, Fact } from './parts';
import { ADMIN_NETWORK_PATH, devicePath } from './paths';

import '../../components/controls.css';
import './network.css';

/** Most traps the list keeps loaded (pages of 100). */
export const TRAPS_MAX = 1_000;

const SEVERITY_TONE = { critical: 'down', warning: 'warn', info: 'unknown' } as const;
const VERSION_TEXT: Readonly<Record<string, string>> = { v1: 'v1', v2c: 'v2c', v3: 'v3' };
const FLAGS = ['source_rewritten', 'dedup_summary', 'truncated', 'auth_no_priv', 'inform'] as const;

/** A trap severity: Critical (red), Warning (orange), Info (grey). */
export function SeverityBadge({ severity }: { readonly severity: string }) {
  const { t } = useTranslation(['common', 'network']);
  const known = severity === 'critical' || severity === 'warning' || severity === 'info';
  return (
    <span
      className={`status-badge status-badge--${known ? SEVERITY_TONE[severity] : 'unknown'}`}
      data-severity={severity}
      data-testid="ndm-trap-severity"
    >
      <span className="status-badge__dot" aria-hidden="true" />
      {known ? t(`network:traps.severity.${severity}`) : severity}
    </span>
  );
}

/**
 * The trap list: the trap view of the events screen (docs/26 §3.1.5; `embedded` leaves the page
 * header to that screen). The keys are the events screen's (the earlier `/network/traps` address
 * goes on there with its query).
 */
export function TrapsPage({ embedded = false }: { readonly embedded?: boolean } = {}) {
  const { t } = useTranslation(['common', 'network']);
  const { state, set } = useUrlState(NetworkEventsQ);
  const isAdmin = useCan('network.manage');
  const time = useTimeRange();
  const now = useClock(10_000);
  const to = time.queryRange.to;
  const from = Math.max(time.queryRange.from, to - TRAP_RANGE_MAX_MS);
  const q = state.q === undefined ? null : String(state.q);
  const [typed, setTyped] = useState(q ?? '');
  useEffect(() => {
    const next = typed.trim();
    if (next === (q ?? '')) {
      return undefined;
    }
    const timer = window.setTimeout(() => {
      set({ q: next === '' ? undefined : untrusted(next) }, { replace: true });
    }, NETWORK_SEARCH_DEBOUNCE_MS);
    return () => {
      window.clearTimeout(timer);
    };
  }, [typed, q, set]);
  const unmatched = isAdmin && state.unmatched;
  const filters = {
    from: String(from),
    to: String(to),
    severity: state.severity === 'all' ? null : state.severity,
    match: state.match === 'all' ? null : state.match,
    q,
    device: state.device ?? null,
    unmatched: unmatched ? 'true' : null,
  };
  const list = useInfiniteQuery({
    queryKey: networkKeys.traps(filters),
    queryFn: ({ pageParam, signal }) =>
      listNetworkTraps(
        {
          from,
          to,
          ...(state.severity === 'all' ? {} : { severity: state.severity }),
          ...(state.match === 'all' ? {} : { match: state.match }),
          ...(q === null ? {} : { q }),
          ...(state.device === undefined ? {} : { device: state.device }),
          ...(unmatched ? { unmatched: true } : {}),
          ...(pageParam === null ? {} : { cursor: pageParam }),
        },
        signal,
      ),
    initialPageParam: null as string | null,
    getNextPageParam: (last) => last.meta.next_cursor ?? null,
    refetchInterval: time.live ? NETWORK_REFRESH_MS : false,
    placeholderData: (previous) => previous,
    retry: false,
  });
  const rows = useMemo(() => list.data?.pages.flatMap((page) => page.data) ?? [], [list.data]);
  const settings = useNetworkAdminRead<NetworkTrapSettings>(
    'trap-settings',
    '',
    (signal) => getTrapSettings(signal),
    { enabled: isAdmin, refetchMs: NETWORK_REFRESH_MS },
  );
  const filtered =
    state.severity !== 'all' ||
    state.match !== 'all' ||
    q !== null ||
    state.device !== undefined ||
    unmatched;
  const columns = useTrapColumns(state, now);
  return (
    <section
      className="ndm"
      aria-labelledby={embedded ? undefined : 'ndm-traps-title'}
      aria-label={embedded ? t('network:traps.title') : undefined}
      data-testid="ndm-traps-page"
    >
      {embedded ? (
        isAdmin && (
          <p className="netarea-actions">
            <Link
              className="control-button"
              to={`${ADMIN_NETWORK_PATH}?tab=traps`}
              data-testid="ndm-traps-settings"
            >
              {t('network:traps.settings')}
            </Link>
          </p>
        )
      ) : (
        <PageHeader
          title={t('network:traps.title')}
          titleId="ndm-traps-title"
          description={t('network:traps.description')}
          actions={
            isAdmin ? (
              <Link
                className="control-button"
                to={`${ADMIN_NETWORK_PATH}?tab=traps`}
                data-testid="ndm-traps-settings"
              >
                {t('network:traps.settings')}
              </Link>
            ) : undefined
          }
        />
      )}
      {isAdmin && settings.data !== undefined && <ListenerLine settings={settings.data.data} />}
      {from > time.queryRange.from && (
        <Notice tone="info" data-testid="ndm-traps-clamped">
          {t('network:traps.clamped')}
        </Notice>
      )}
      <Card
        title={t('network:traps.caption')}
        flush={list.data !== undefined}
        toolbar={
          <span className="ndm-toolbar ndm-toolbar--start">
            <input
              className="ndm-input ndm-search"
              type="search"
              maxLength={256}
              value={typed}
              placeholder={t('network:traps.searchPlaceholder')}
              aria-label={t('network:traps.search')}
              onChange={(event) => {
                setTyped(event.target.value);
              }}
              data-testid="ndm-traps-search"
            />
            <Select
              ariaLabel={t('network:traps.filter.severity')}
              value={state.severity}
              options={TRAP_SEVERITY_FILTERS.map((value) => ({
                value,
                label:
                  value === 'all'
                    ? t('network:traps.filter.allSeverities')
                    : t(`network:traps.severity.${value}`),
              }))}
              width="md"
              onChange={(next) => {
                set({ severity: next }, { replace: false });
              }}
              data-testid="ndm-traps-severity"
            />
            <Select
              ariaLabel={t('network:traps.filter.match')}
              value={state.match}
              options={TRAP_MATCH_FILTERS.map((value) => ({
                value,
                label:
                  value === 'all'
                    ? t('network:traps.filter.allMatches')
                    : t(`network:traps.match.${value}`),
              }))}
              width="md"
              onChange={(next) => {
                set({ match: next }, { replace: false });
              }}
              data-testid="ndm-traps-match"
            />
            {isAdmin && (
              <Switch
                checked={state.unmatched}
                label={t('network:traps.unmatchedOnly')}
                onChange={(next) => {
                  set({ unmatched: next }, { replace: false });
                }}
                data-testid="ndm-traps-unmatched"
              />
            )}
            {state.device !== undefined && (
              <button
                type="button"
                className="control-button control-button--dense"
                onClick={() => {
                  set({ device: undefined }, { replace: false });
                }}
                data-testid="ndm-traps-device-clear"
              >
                {t('network:traps.oneDevice')} ×
              </button>
            )}
          </span>
        }
        data-testid="ndm-traps"
      >
        {list.data === undefined ? (
          list.isPending ? (
            <LoadingState variant="table" />
          ) : (
            <ErrorState
              error={errorInfo(list.error)}
              onRetry={() => {
                void list.refetch();
              }}
            />
          )
        ) : (
          <>
            <DataTable
              tableId="network-traps"
              caption={t('network:traps.caption')}
              columns={columns}
              rows={rows}
              rowKey={(row) => row.id}
              onRowOpen={(row) => {
                set({ trap: row.id }, { replace: false });
              }}
              rowAttributes={(row) => ({
                'data-severity': row.severity,
                'data-match': row.match_method,
              })}
              empty={
                filtered
                  ? {
                      title: t('network:traps.noMatch'),
                      onClearFilters: () => {
                        setTyped('');
                        set(
                          {
                            severity: 'all',
                            match: 'all',
                            q: undefined,
                            device: undefined,
                            unmatched: false,
                          },
                          { replace: false },
                        );
                      },
                    }
                  : {
                      title: t('network:traps.none'),
                      description: isAdmin
                        ? t('network:traps.noneHintAdmin')
                        : t('network:traps.noneHint'),
                    }
              }
            />
            {list.hasNextPage && rows.length < TRAPS_MAX && (
              <div className="ndm-more">
                <button
                  type="button"
                  className="control-button"
                  disabled={list.isFetchingNextPage}
                  onClick={() => {
                    void list.fetchNextPage();
                  }}
                  data-testid="ndm-traps-more"
                >
                  {list.isFetchingNextPage
                    ? t('network:list.loadingMore')
                    : t('network:list.loadMore')}
                </button>
              </div>
            )}
          </>
        )}
      </Card>
      {isAdmin && <UnmatchedSources />}
      {state.trap !== undefined && (
        <TrapDetailDialog
          id={state.trap}
          onClose={() => {
            set({ trap: undefined }, { replace: false });
          }}
        />
      )}
    </section>
  );
}

function useTrapColumns(
  state: Parameters<typeof hrefWithState>[1],
  now: number,
): DataTableColumn<NetworkTrap>[] {
  const { t } = useTranslation(['common', 'network']);
  return [
    {
      id: 'ts',
      header: t('network:traps.col.time'),
      value: (row) => Date.parse(row.ts),
      width: 112,
      timeZone: false,
      render: (row) => <Ago iso={row.ts} now={now} />,
    },
    {
      id: 'severity',
      header: t('network:traps.col.severity'),
      value: (row) => row.severity,
      width: 120,
      render: (row) => <SeverityBadge severity={row.severity} />,
    },
    {
      id: 'trap',
      header: t('network:traps.col.trap'),
      value: (row) => row.trap_name ?? row.trap_oid,
      grow: 2,
      minWidth: 200,
      render: (row) => (
        <span className="ndm-cell-stack">
          {row.trap_name === null ? (
            <span className="ndm-mono">{row.trap_oid}</span>
          ) : (
            <SafeText value={row.trap_name} />
          )}
          {row.trap_mib !== null && (
            <span className="ndm-muted">
              <SafeText value={row.trap_mib} />
            </span>
          )}
        </span>
      ),
    },
    {
      id: 'device',
      header: t('network:traps.col.device'),
      value: (row) => row.device?.name ?? row.source,
      grow: 1,
      minWidth: 160,
      render: (row) =>
        row.device !== null ? (
          <Link
            to={hrefWithState(devicePath(row.device.entity_id), state)}
            data-testid="ndm-trap-device"
          >
            <SafeText value={row.device.name} />
          </Link>
        ) : row.match_method === 'unmatched' ? (
          <span className="pill pill--warn" data-testid="ndm-trap-unmatched">
            {t('network:traps.unmatched')}
          </span>
        ) : (
          <span className="ndm-muted">{t('network:traps.deviceGone')}</span>
        ),
    },
    {
      id: 'source',
      header: t('network:traps.col.source'),
      value: (row) => row.source,
      width: 136,
      render: (row) => (
        <span className="ndm-mono">
          {row.source}
          {row.flags.includes('source_rewritten') && ' *'}
        </span>
      ),
    },
    {
      id: 'version',
      header: t('network:traps.col.version'),
      value: (row) => VERSION_TEXT[row.version] ?? null,
      width: 64,
    },
    {
      id: 'varbinds',
      header: t('network:traps.col.varbinds'),
      value: (row) => row.varbind_count,
      kind: 'count',
      width: COLUMN_WIDTH.number,
      align: 'end',
    },
    {
      id: 'repeat',
      header: t('network:traps.col.repeat'),
      value: (row) => row.repeat_count,
      width: 72,
      align: 'end',
      render: (row) =>
        row.repeat_count > 1 ? (
          <span className="ndm-num" data-testid="ndm-trap-repeat">
            ×{row.repeat_count}
          </span>
        ) : (
          <span className="ndm-muted">{MISSING_DASH}</span>
        ),
    },
    {
      id: 'flags',
      header: t('network:traps.col.flags'),
      value: (row) => row.flags.join(' '),
      width: 180,
      defaultHidden: true,
      render: (row) => <TrapFlags flags={row.flags} />,
    },
  ];
}

function TrapFlags({ flags }: { readonly flags: readonly string[] }) {
  const { t } = useTranslation(['common', 'network']);
  return (
    <span className="ndm-teams">
      {flags.map((flag) =>
        (FLAGS as readonly string[]).includes(flag) ? (
          <span key={flag} className="pill">
            {t(`network:traps.flag.${flag as (typeof FLAGS)[number]}`)}
          </span>
        ) : (
          <span key={flag} className="pill">
            {flag}
          </span>
        ),
      )}
    </span>
  );
}

/**
 * The listener in one line for administrators: listening or not (and why), traps in the last hour
 * and, when some came through the container gateway, the share whose source was rewritten.
 */
export function ListenerLine({ settings }: { readonly settings: NetworkTrapSettings }) {
  const { t } = useTranslation(['common', 'network']);
  const format = useFormat();
  const share =
    settings.last_hour_total > 0 ? settings.last_hour_rewritten / settings.last_hour_total : 0;
  return (
    <>
      <Notice
        tone={!settings.enabled ? 'muted' : settings.listening ? 'info' : 'error'}
        data-testid="ndm-traps-listener"
      >
        {!settings.enabled
          ? t('network:traps.listenerOff')
          : settings.listening
            ? t('network:traps.listening', {
                port: settings.bound_port,
                count: settings.last_hour_total,
              })
            : t(`network:traps.listenerError.${settings.error ?? 'bind_failed'}`)}
      </Notice>
      {settings.last_hour_rewritten > 0 && (
        <Notice
          tone="warn"
          data-testid="ndm-traps-rewritten"
          title={t('network:traps.rewrittenTitle')}
        >
          {t('network:traps.rewritten', {
            share: formatPercent(share, format.locale, 0),
            count: settings.last_hour_rewritten,
          })}
        </Notice>
      )}
    </>
  );
}

function UnmatchedSources() {
  const { t } = useTranslation(['common', 'network']);
  const now = useClock(30_000);
  const query = useNetworkAdminRead<NetworkTrapUnmatchedSource[]>(
    'trap-unmatched',
    '',
    (signal) => listUnmatchedTrapSources(signal),
    { refetchMs: NETWORK_REFRESH_MS },
  );
  const columns: DataTableColumn<NetworkTrapUnmatchedSource>[] = [
    {
      id: 'source',
      header: t('network:traps.col.source'),
      value: (row) => row.source,
      width: 160,
      render: (row) => (
        <span className="ndm-name-cell">
          <span className="ndm-mono">{row.source}</span>
          {row.rewritten && (
            <span className="pill pill--warn">{t('network:traps.flag.source_rewritten')}</span>
          )}
        </span>
      ),
    },
    {
      id: 'count',
      header: t('network:traps.col.count'),
      value: (row) => row.count,
      kind: 'count',
      width: COLUMN_WIDTH.number,
      align: 'end',
    },
    {
      id: 'oid',
      header: t('network:traps.col.lastOid'),
      value: (row) => row.last_trap_oid,
      grow: 1,
      minWidth: 180,
      mono: true,
    },
    {
      id: 'lastSeen',
      header: t('network:traps.col.lastSeen'),
      value: (row) => Date.parse(row.last_seen),
      width: 112,
      timeZone: false,
      render: (row) => <Ago iso={row.last_seen} now={now} />,
    },
  ];
  return (
    <Card
      title={t('network:traps.unmatchedSources')}
      description={t('network:traps.unmatchedSourcesHint')}
      flush={query.data !== undefined}
      data-testid="ndm-traps-unmatched-sources"
    >
      {query.data === undefined ? (
        query.isPending ? (
          <LoadingState variant="table" rows={3} />
        ) : (
          <ErrorState error={errorInfo(query.error)} compact />
        )
      ) : (
        <DataTable
          tableId="network-trap-unmatched"
          caption={t('network:traps.unmatchedSources')}
          columns={columns}
          rows={query.data.data}
          rowKey={(row) => row.source}
          empty={{ title: t('network:traps.noUnmatched') }}
        />
      )}
    </Card>
  );
}

/** One trap in a dialog (the trap view). */
function TrapDetailDialog({ id, onClose }: { readonly id: string; readonly onClose: () => void }) {
  const { t } = useTranslation(['common', 'network']);
  return (
    <AlertDialog
      open
      title={t('network:traps.detail')}
      onClose={onClose}
      data-testid="ndm-trap-detail"
      footer={
        <button
          type="button"
          className="control-button"
          onClick={onClose}
          data-testid="ndm-trap-close"
        >
          {t('network:common.close')}
        </button>
      }
    >
      <TrapDetailBody id={id} />
    </AlertDialog>
  );
}

/**
 * One trap: its fields, the definition's description and reference, and the varbinds (the trap
 * dialog and the events stream's side panel, docs/26 §3.1.5).
 */
export function TrapDetailBody({ id }: { readonly id: string }) {
  const { t } = useTranslation(['common', 'network']);
  const format = useFormat();
  const query = useNetworkTrap(id);
  const detail = query.data?.data;
  return (
    <>
      {detail === undefined ? (
        query.isPending ? (
          <LoadingState variant="block" slowHint="wait" />
        ) : errorInfo(query.error).status === 404 ? (
          <EmptyState
            compact
            title={t('network:traps.detailGone')}
            description={t('network:traps.detailGoneHint')}
            data-testid="ndm-trap-detail-gone"
          />
        ) : (
          <ErrorState
            error={errorInfo(query.error)}
            compact
            onRetry={() => {
              void query.refetch();
            }}
          />
        )
      ) : (
        <div className="ndm-form">
          <div className="ndm-facts">
            <SeverityBadge severity={detail.trap.severity} />
            <Fact label={t('network:traps.col.time')}>
              <span className="ndm-num">
                {format.dateTimeWithOffset(Date.parse(detail.trap.ts))}
              </span>
            </Fact>
            <Fact label={t('network:traps.col.trap')}>
              {detail.trap.trap_name === null ? (
                <span className="ndm-mono">{detail.trap.trap_oid}</span>
              ) : (
                <SafeText value={detail.trap.trap_name} />
              )}
            </Fact>
            <Fact label={t('network:traps.oid')}>
              <span className="ndm-mono" data-testid="ndm-trap-oid">
                {detail.trap.trap_oid}
              </span>
            </Fact>
            <Fact label={t('network:traps.col.device')}>
              {detail.trap.device === null ? (
                <span className="ndm-muted">{t('network:traps.unmatched')}</span>
              ) : (
                <Link to={devicePath(detail.trap.device.entity_id)}>
                  <SafeText value={detail.trap.device.name} />
                </Link>
              )}
            </Fact>
            <Fact label={t('network:traps.col.source')}>
              <span className="ndm-mono">{detail.trap.source}</span>
            </Fact>
            <Fact label={t('network:traps.matchedBy')}>
              {t(`network:traps.match.${detail.trap.match_method}`)}
            </Fact>
            <Fact label={t('network:traps.col.version')}>
              {VERSION_TEXT[detail.trap.version] ?? MISSING_DASH}
            </Fact>
            {detail.trap.engine_id !== null && (
              <Fact label={t('network:traps.engineId')}>
                <span className="ndm-mono">{detail.trap.engine_id}</span>
              </Fact>
            )}
            {detail.uptime_ticks !== null && (
              <Fact label={t('network:traps.uptime')}>
                <span className="ndm-num">{format.duration(detail.uptime_ticks * 10)}</span>
              </Fact>
            )}
            {detail.trap.repeat_count > 1 && (
              <Fact label={t('network:traps.col.repeat')}>
                <span className="ndm-num">×{detail.trap.repeat_count}</span>
              </Fact>
            )}
            {detail.trap.flags.length > 0 && <TrapFlags flags={detail.trap.flags} />}
          </div>
          {detail.v1 !== null && (
            <div className="ndm-facts" data-testid="ndm-trap-v1">
              <Fact label={t('network:traps.v1.enterprise')}>
                <span className="ndm-mono">
                  <SafeText value={detail.v1.enterprise} />
                </span>
              </Fact>
              <Fact label={t('network:traps.v1.agent')}>
                <span className="ndm-mono">{detail.v1.agent_addr ?? MISSING_DASH}</span>
              </Fact>
              <Fact label={t('network:traps.v1.generic')}>
                <span className="ndm-num">{detail.v1.generic}</span>
              </Fact>
              <Fact label={t('network:traps.v1.specific')}>
                <span className="ndm-num">{detail.v1.specific}</span>
              </Fact>
            </div>
          )}
          {detail.description !== null && (
            <p data-testid="ndm-trap-description">
              <SafeText value={detail.description} maxLines={0} />
            </p>
          )}
          {detail.reference !== null && (
            <p>
              <SafeLink href={detail.reference} />
            </p>
          )}
          <VarbindTable varbinds={detail.varbinds} />
        </div>
      )}
    </>
  );
}

export function VarbindTable({ varbinds }: { readonly varbinds: readonly NetworkTrapVarbind[] }) {
  const { t } = useTranslation(['common', 'network']);
  if (varbinds.length === 0) {
    return <p className="ndm-muted">{t('network:traps.noVarbinds')}</p>;
  }
  return (
    <table className="ndm-simple-table" data-testid="ndm-trap-varbinds">
      <caption className="visually-hidden">{t('network:traps.varbinds')}</caption>
      <thead>
        <tr>
          <th scope="col">{t('network:traps.varbind.name')}</th>
          <th scope="col">{t('network:traps.varbind.oid')}</th>
          <th scope="col">{t('network:traps.varbind.type')}</th>
          <th scope="col">{t('network:traps.varbind.value')}</th>
        </tr>
      </thead>
      <tbody>
        {varbinds.map((varbind, index) => (
          <tr key={`${varbind.oid}-${String(index)}`} data-testid="ndm-trap-varbind">
            <td>
              {varbind.name === null ? (
                <span className="ndm-muted">{MISSING_DASH}</span>
              ) : (
                <SafeText value={varbind.name} />
              )}
            </td>
            <td className="ndm-mono">{varbind.oid}</td>
            <td className="ndm-mono">{varbind.type}</td>
            <td>
              <SafeText value={varbind.value} maxLines={3} />
            </td>
          </tr>
        ))}
      </tbody>
    </table>
  );
}

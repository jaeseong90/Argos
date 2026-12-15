// SPDX-License-Identifier: Apache-2.0
//
// Logs /apps/:appId/logs (docs/15 §9.18, ADR-0010 C-280 (7), (10), F-S13): the application's
// collected log lines for the top bar's range and environment, newest first, with the filters of
// docs/14 §4.20 (levels, instance, logger prefix, search text by whole words or anywhere), the level
// bars over time, a disclosure per line (message, exception, MDC values, links to the transaction
// and the trace), older pages on request, the server CSV, and a 10-second refresh that moves a
// relative range with the clock. Every text is collected data (SafeText, CodeBlock).
// Design round 5 (ADR-0010 C-283, audit S-04, S-05): the filters live in the URL (LogsQ: a reload,
// back and a shared link keep them); the levels are toggle pills with the level colour and the
// number of lines in the range, which also serve as the legend of the bars; the bars have a value
// axis and time labels and a click narrows the range to one bucket; the time zone of the times
// is said next to the line count.
// Logs /logs (ADR-0011 C-340): the same screen over every application and host the user may see
// (`/api/v1/logs/*`): Java agent lines and the host agent's files, nginx access and error logs and
// system journal. Instead of the instance it filters by source, host and file path prefix, with the
// choices of the range (`/logs/facets`); each row says its source and where it comes from, and the
// detail adds the host, the file and the parsed fields. The host screen's "View logs" opens it
// for one host (`?host=`); an application's screen links to it with its filters.
import { keepPreviousData, useInfiniteQuery, useQuery } from '@tanstack/react-query';
import { useMemo, useState, type SyntheticEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';

import { errorInfo } from '../../api/errors';
import { getHost, hostKeys } from '../../api/hosts';
import { useInstances } from '../../api/instances';
import {
  exportLogsCsv,
  isKnownLogSource,
  LOG_FILE_PREFIX_MAX,
  LOG_LEVELS,
  logFacets,
  logHistogram,
  searchLogs,
  type LogFacets,
  type LogLevelName,
  type LogMatch,
  type LogQuery,
} from '../../api/logs';
import { untrusted, type Untrusted } from '../../api/untrusted';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { PageHeader } from '../../components/PageHeader';
import { SafeLink } from '../../components/SafeLink';
import { SafeText } from '../../components/SafeText';
import { Select, type SelectOption } from '../../components/Select';
import { Switch } from '../../components/Switch';
import { useFormat } from '../../i18n/format';
import { useAppId } from '../../routes/navigation';
import { useApps } from '../../routes/TopBar';
import { browserTimeZone, resolveForQuery } from '../../state/timeRange';
import { GlobalLogsQ, type UrlStateOf } from '../../state/urlState';
import { useClock, useTimeRange } from '../../state/useTimeRange';
import { useUrlState } from '../../state/useUrlState';

import { globalLogsHref } from './links';
import { LogHistogramBars, levelTotals } from './LogHistogramBars';
import { LogList, sourceKey } from './LogList';

import './logs.css';

/** The refresh period of the screen (C-280 (7)). */
export const LOGS_REFRESH_MS = 10_000;

/** How long the source, host and file choices of a range are reused (they change slowly). */
export const LOG_FACETS_STALE_MS = 60_000;

type LogsState = UrlStateOf<typeof GlobalLogsQ>;

/** The levels of the URL (`levels`, absent = all), in the order of LOG_LEVELS. */
export function levelsOf(value: string | undefined): readonly LogLevelName[] {
  if (value === undefined) {
    return LOG_LEVELS;
  }
  const chosen = value.split(',');
  const levels = LOG_LEVELS.filter((level) => chosen.includes(level));
  return levels.length === 0 ? LOG_LEVELS : levels;
}

/** The URL value of a level choice: absent for all levels (the default). */
export function levelsParam(levels: readonly LogLevelName[]): string | undefined {
  return levels.length === LOG_LEVELS.length ? undefined : levels.join(',');
}

/** The text fields of the form (applied on submit; the selects and levels apply at once). */
interface LogDraft {
  readonly logger: string;
  readonly q: string;
  readonly match: LogMatch;
  readonly file: string;
}

function draftOf(state: LogsState): LogDraft {
  return {
    logger: state.logger ?? '',
    q: state.q ?? '',
    match: state.match,
    file: state.file ?? '',
  };
}

/** The value of "every source" and "every host" in the selects. */
const ALL = '';

/** Logs of one application (`/apps/:appId/logs`). */
export function LogsPage() {
  const appId = useAppId();
  return appId === null ? null : <LogsScreen appId={appId} />;
}

/** Logs of every application and host the user may see (`/logs`, ADR-0011 C-340). */
export function GlobalLogsPage() {
  return <LogsScreen appId={null} />;
}

/**
 * The choices of the host select: every host of the range's lines, and the chosen host when it
 * has no line in the range (named from its host record when the user may read it).
 */
function useHostOptions(
  facets: LogFacets | undefined,
  chosen: string | undefined,
): SelectOption<string>[] {
  const { t } = useTranslation(['logs']);
  const format = useFormat();
  const listed = chosen === undefined || facets?.hosts.some((h) => h.entity_id === chosen) === true;
  const fallback = useQuery({
    queryKey: hostKeys.detail(chosen ?? ''),
    queryFn: ({ signal }) => getHost(chosen ?? '', signal),
    enabled: chosen !== undefined && facets !== undefined && !listed,
    staleTime: LOG_FACETS_STALE_MS,
    retry: false,
  });
  return useMemo(() => {
    const options: SelectOption<string>[] = [
      { value: ALL, label: t('logs:filters.allHosts'), search: '', 'data-testid': 'logs-host-all' },
    ];
    for (const host of facets?.hosts ?? []) {
      options.push({
        value: host.entity_id,
        label: (
          <span className="logs-option">
            <SafeText value={host.name ?? untrusted(host.entity_id)} />
            <span className="logs-option__count">{format.number(host.count)}</span>
          </span>
        ),
        search: (host.name ?? host.entity_id).toLowerCase(),
        'data-testid': `logs-host-option-${host.entity_id}`,
      });
    }
    if (chosen !== undefined && !options.some((o) => o.value === chosen)) {
      const name = fallback.data?.host.name ?? null;
      options.push({
        value: chosen,
        label:
          name === null ? t('logs:filters.hostById', { id: chosen }) : <SafeText value={name} />,
        search: chosen,
        'data-testid': `logs-host-option-${chosen}`,
      });
    }
    return options;
  }, [facets, chosen, fallback.data, format, t]);
}

function LogsScreen({ appId }: { readonly appId: number | null }) {
  const { t } = useTranslation(['common', 'logs']);
  const format = useFormat();
  const navigate = useNavigate();
  const global = appId === null;
  const { state, set } = useUrlState(GlobalLogsQ);
  const time = useTimeRange(GlobalLogsQ);
  const [auto, setAuto] = useState(true);
  const levels = useMemo(() => levelsOf(state.levels), [state.levels]);
  // The form follows the URL (back, a shared link) and keeps the typing in between.
  const applied = draftOf(state);
  const appliedKey = `${applied.logger}\u0000${applied.q}\u0000${applied.match}\u0000${applied.file}`;
  const [draft, setDraft] = useState<LogDraft>(applied);
  const [draftFor, setDraftFor] = useState(appliedKey);
  if (draftFor !== appliedKey) {
    setDraftFor(appliedKey);
    setDraft(applied);
  }
  const now = useClock(auto ? LOGS_REFRESH_MS : 24 * 60 * 60 * 1000);
  const timeZone = useMemo(() => browserTimeZone(), []);
  const range = useMemo(
    () => resolveForQuery(state.time, now, timeZone),
    [state.time, now, timeZone],
  );
  const instances = useInstances(appId);
  const { apps } = useApps();
  const appNames = useMemo(
    () => new Map<number, string>(apps.map((app) => [app.app_id, app.name])),
    [apps],
  );
  const filtered =
    state.levels !== undefined ||
    state.instance !== undefined ||
    state.logger !== undefined ||
    state.q !== undefined ||
    state.match !== 'token' ||
    (global &&
      (state.source !== undefined || state.host !== undefined || state.file !== undefined));

  const query = useMemo<LogQuery>(
    () => ({
      appId,
      from: range.from,
      to: range.to,
      env: state.env ?? undefined,
      instanceIds: global || state.instance === undefined ? undefined : [state.instance],
      levels,
      logger: state.logger ?? '',
      q: state.q ?? '',
      match: state.match,
      sources: global && state.source !== undefined ? [state.source] : undefined,
      hostEntityIds: global && state.host !== undefined ? [state.host] : undefined,
      file: global ? (state.file ?? undefined) : undefined,
    }),
    [
      appId,
      global,
      range.from,
      range.to,
      state.env,
      levels,
      state.instance,
      state.logger,
      state.q,
      state.match,
      state.source,
      state.host,
      state.file,
    ],
  );

  const pages = useInfiniteQuery({
    queryKey: ['logs', 'search', query],
    initialPageParam: undefined as string | undefined,
    queryFn: ({ pageParam, signal }) => searchLogs(query, pageParam, signal),
    getNextPageParam: (last) => last.meta.next_cursor ?? undefined,
    placeholderData: keepPreviousData,
  });
  const histogram = useQuery({
    queryKey: ['logs', 'histogram', query],
    queryFn: ({ signal }) => logHistogram(query, signal),
    placeholderData: keepPreviousData,
  });
  // The choices of the range, asked again once a minute at most (a moving range shifts slowly).
  const facetsKey = [Math.floor(range.from / 60_000), Math.floor(range.to / 60_000)] as const;
  const facets = useQuery({
    queryKey: ['logs', 'facets', ...facetsKey],
    enabled: global,
    queryFn: ({ signal }) => logFacets(range.from, range.to, signal),
    staleTime: LOG_FACETS_STALE_MS,
    placeholderData: keepPreviousData,
  });
  const facetData = facets.data?.data;
  const hostOptions = useHostOptions(facetData, global ? state.host : undefined);

  const rows = useMemo(() => pages.data?.pages.flatMap((page) => page.data) ?? [], [pages.data]);
  const first = pages.data?.pages[0];
  const total = first?.meta.total ?? rows.length;

  const instanceOptions = useMemo<SelectOption<number>[]>(() => {
    const options: SelectOption<number>[] = [{ value: 0, label: t('logs:filters.allInstances') }];
    for (const instance of instances.data?.data ?? []) {
      options.push({ value: instance.instance_id, label: <SafeText value={instance.name} /> });
    }
    return options;
  }, [instances.data, t]);

  const sourceOptions = useMemo<SelectOption<string>[]>(() => {
    const options: SelectOption<string>[] = [
      { value: ALL, label: t('logs:filters.allSources'), 'data-testid': 'logs-source-all' },
    ];
    // Test ids name the known sources; a `--log` name is collected text and stays out of them.
    const testId = (source: string, index: number): string =>
      `logs-source-option-${isKnownLogSource(source) ? source : `custom-${String(index)}`}`;
    (facetData?.sources ?? []).forEach((source, index) => {
      const name = sourceKey(source.value);
      options.push({
        value: source.value,
        label: (
          <span className="logs-option">
            {name === null ? <SafeText value={source.value} /> : t(name)}
            <span className="logs-option__count">{format.number(source.count)}</span>
          </span>
        ),
        'data-testid': testId(source.value, index),
      });
    });
    if (state.source !== undefined && !options.some((o) => o.value === state.source)) {
      const name = sourceKey(state.source);
      options.push({
        value: state.source,
        label: name === null ? <SafeText value={untrusted(state.source)} /> : t(name),
        'data-testid': testId(state.source, options.length - 1),
      });
    }
    return options;
  }, [facetData, state.source, format, t]);

  // A level toggles on or off; the last shown level cannot be turned off (nothing would match).
  const toggleLevel = (level: LogLevelName): void => {
    const on = !levels.includes(level);
    const next = on
      ? LOG_LEVELS.filter((l) => l === level || levels.includes(l))
      : levels.filter((l) => l !== level);
    if (next.length > 0) {
      set({ levels: levelsParam(next) });
    }
  };
  const text = (value: string): Untrusted | undefined =>
    value.trim() === '' ? undefined : untrusted(value);
  const submit = (event: SyntheticEvent): void => {
    event.preventDefault();
    set({
      logger: text(draft.logger),
      q: text(draft.q),
      match: draft.match,
      ...(global
        ? { file: draft.file.trim() === '' ? undefined : untrusted(draft.file.trim()) }
        : {}),
    });
  };
  const clear = (): void => {
    setDraft({ logger: '', q: '', match: 'token', file: '' });
    set({
      levels: undefined,
      instance: undefined,
      logger: undefined,
      q: undefined,
      match: 'token',
      source: undefined,
      host: undefined,
      file: undefined,
    });
  };
  const totals = levelTotals(histogram.data?.data ?? null);
  const totalOf = (level: LogLevelName): number | null =>
    totals === null
      ? null
      : level === 'ERROR'
        ? totals.error
        : level === 'WARN'
          ? totals.warn
          : totals.info;

  let body;
  if (pages.status === 'pending') {
    body = <LoadingState variant="table" data-testid="logs-loading" />;
  } else if (pages.status === 'error') {
    body = (
      <ErrorState
        error={errorInfo(pages.error)}
        onRetry={() => {
          void pages.refetch();
        }}
        onClearFilters={clear}
        data-testid="logs-error"
      />
    );
  } else if (rows.length === 0) {
    body = (
      <EmptyState
        title={t('logs:empty.title')}
        description={t(global ? 'logs:empty.globalDescription' : 'logs:empty.description')}
        onClearFilters={filtered ? clear : undefined}
        data-testid="logs-empty"
      />
    );
  } else {
    body = (
      <>
        <LogList
          rows={rows}
          // The searched words of the applied query, marked by SafeText as text nodes only.
          mark={query.q === undefined || query.q === '' ? undefined : query.q}
          origin={global ? { appNames } : undefined}
          onNavigate={(href) => {
            void navigate(href);
          }}
        />
        {pages.hasNextPage ? (
          <button
            type="button"
            className="control-button logs-more"
            disabled={pages.isFetchingNextPage}
            onClick={() => {
              void pages.fetchNextPage();
            }}
            data-testid="logs-more"
          >
            {t('logs:list.more')}
          </button>
        ) : null}
      </>
    );
  }

  return (
    <section
      className="logs-page"
      data-testid="logs-page"
      data-scope={global ? 'global' : 'app'}
      aria-busy={pages.isFetching}
    >
      <PageHeader
        title={t(global ? 'logs:page.globalTitle' : 'logs:page.title')}
        description={t(global ? 'logs:page.globalDescription' : 'logs:page.description')}
        actions={
          <>
            {global ? null : (
              // The same filters over every application and host (ADR-0011 C-340).
              <SafeLink
                href={globalLogsHref(state, {
                  levels: state.levels,
                  logger: state.logger,
                  q: state.q,
                  match: state.match,
                })}
                onNavigate={(href) => {
                  void navigate(href);
                }}
                data-testid="logs-open-global"
              >
                {t('logs:page.openGlobal')}
              </SafeLink>
            )}
            <button
              type="button"
              className="control-button"
              onClick={() => {
                void exportLogsCsv(query).catch(() => undefined);
              }}
              data-testid="logs-export"
            >
              {t('logs:list.exportCsv')}
            </button>
          </>
        }
        data-testid="logs-header"
      />
      <form
        className="logs-filters"
        aria-label={t('logs:filters.label')}
        onSubmit={submit}
        data-testid="logs-filters"
      >
        <label className="logs-filters__field logs-filters__field--search">
          {t('logs:filters.search')}
          <input
            type="search"
            value={draft.q}
            maxLength={512}
            placeholder={t('logs:filters.searchPlaceholder')}
            onChange={(event) => {
              setDraft((current) => ({ ...current, q: event.target.value }));
            }}
            data-testid="logs-search"
          />
        </label>
        <div className="logs-filters__field">
          <span>{t('logs:filters.match.label')}</span>
          <Select<LogMatch>
            ariaLabel={t('logs:filters.match.label')}
            value={draft.match}
            options={[
              { value: 'token', label: t('logs:filters.match.token') },
              { value: 'substring', label: t('logs:filters.match.substring') },
            ]}
            onChange={(value) => {
              setDraft((current) => ({ ...current, match: value }));
            }}
            width="md"
            data-testid="logs-match"
          />
        </div>
        <label className="logs-filters__field">
          {t('logs:filters.logger')}
          <input
            type="text"
            value={draft.logger}
            maxLength={256}
            placeholder={t('logs:filters.loggerPlaceholder')}
            onChange={(event) => {
              setDraft((current) => ({ ...current, logger: event.target.value }));
            }}
            data-testid="logs-logger"
          />
        </label>
        {global ? (
          <>
            <div className="logs-filters__field">
              <span>{t('logs:filters.source')}</span>
              <Select<string>
                ariaLabel={t('logs:filters.source')}
                value={state.source ?? ALL}
                options={sourceOptions}
                onChange={(value) => {
                  set({ source: value === ALL ? undefined : value });
                }}
                width="md"
                data-testid="logs-source"
              />
            </div>
            <div className="logs-filters__field">
              <span>{t('logs:filters.host')}</span>
              <Select<string>
                ariaLabel={t('logs:filters.host')}
                value={state.host ?? ALL}
                options={hostOptions}
                onChange={(value) => {
                  set({ host: value === ALL ? undefined : value });
                }}
                searchable
                width="lg"
                data-testid="logs-host"
              />
            </div>
            <label className="logs-filters__field">
              {t('logs:filters.file')}
              <input
                type="text"
                value={draft.file}
                maxLength={LOG_FILE_PREFIX_MAX}
                placeholder={t('logs:filters.filePlaceholder')}
                onChange={(event) => {
                  setDraft((current) => ({ ...current, file: event.target.value }));
                }}
                data-testid="logs-file"
              />
            </label>
          </>
        ) : (
          <div className="logs-filters__field">
            <span id="logs-instance-label">{t('logs:filters.instance')}</span>
            <Select
              ariaLabel={t('logs:filters.instance')}
              value={state.instance ?? 0}
              options={instanceOptions}
              onChange={(value) => {
                set({ instance: value === 0 ? undefined : value });
              }}
              width="md"
              data-testid="logs-instance"
            />
          </div>
        )}
        <div className="logs-filters__actions">
          <button
            type="submit"
            className="control-button control-button--primary"
            data-testid="logs-apply"
          >
            {t('logs:filters.apply')}
          </button>
          <button
            type="button"
            className="control-button"
            onClick={clear}
            disabled={!filtered}
            data-testid="logs-clear"
          >
            {t('logs:filters.clear')}
          </button>
        </div>
      </form>
      <div className="logs-toolbar">
        {/* The level toggles: the filter and the legend of the bars (colour, name, lines). */}
        <div
          className="logs-levels"
          role="group"
          aria-label={t('logs:filters.levels')}
          data-testid="logs-levels"
        >
          <span className="logs-levels__label">{t('logs:filters.levels')}</span>
          {LOG_LEVELS.map((level) => {
            const on = levels.includes(level);
            const count = totalOf(level);
            return (
              <button
                key={level}
                type="button"
                className={`logs-level-toggle logs-level-toggle--${level.toLowerCase()}`}
                aria-pressed={on}
                onClick={() => {
                  toggleLevel(level);
                }}
                data-testid={`logs-level-${level}`}
                data-count={count ?? undefined}
              >
                <span className="logs-level-toggle__dot" aria-hidden="true" />
                <span>{t(`logs:filters.level.${level}`)}</span>
                {count === null || !on ? null : (
                  <span className="logs-level-toggle__count">{format.number(count)}</span>
                )}
              </button>
            );
          })}
        </div>
        <span className="logs-toolbar__facts">
          <span data-testid="logs-count">
            {t('logs:list.shown', {
              shown: format.number(rows.length),
              total: format.number(total),
            })}
          </span>
          <span className="logs-toolbar__zone" data-testid="logs-time-zone">
            {t('logs:list.timeZone', { zone: `${format.utcOffsetShort(range.to)} (${timeZone})` })}
          </span>
        </span>
        <Switch
          checked={auto}
          onChange={setAuto}
          label={t('logs:filters.autoRefresh')}
          data-testid="logs-auto-refresh"
        />
      </div>
      {first?.meta.retention_exceeded === true ? (
        <p className="log-detail__note" data-testid="logs-retention">
          {t('logs:list.retentionExceeded')}
        </p>
      ) : null}
      {global && facetData?.truncated === true ? (
        <p className="log-detail__note" data-testid="logs-facets-truncated">
          {t('logs:filters.facetsTruncated')}
        </p>
      ) : null}
      <LogHistogramBars
        histogram={histogram.data?.data ?? null}
        from={range.from}
        to={range.to}
        onZoom={(from, to) => {
          time.dispatch({ type: 'absolute', from, to });
        }}
      />
      {body}
    </section>
  );
}

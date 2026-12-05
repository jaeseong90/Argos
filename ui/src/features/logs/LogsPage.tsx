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
import { keepPreviousData, useInfiniteQuery, useQuery } from '@tanstack/react-query';
import { useMemo, useState, type SyntheticEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';

import { errorInfo } from '../../api/errors';
import { useInstances } from '../../api/instances';
import {
  exportLogsCsv,
  LOG_LEVELS,
  logHistogram,
  searchLogs,
  type LogLevelName,
  type LogMatch,
  type LogQuery,
} from '../../api/logs';
import { untrusted, type Untrusted } from '../../api/untrusted';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { PageHeader } from '../../components/PageHeader';
import { SafeText } from '../../components/SafeText';
import { Select, type SelectOption } from '../../components/Select';
import { Switch } from '../../components/Switch';
import { useFormat } from '../../i18n/format';
import { useAppId } from '../../routes/navigation';
import { browserTimeZone, resolveForQuery } from '../../state/timeRange';
import { LogsQ, type UrlStateOf } from '../../state/urlState';
import { useClock, useTimeRange } from '../../state/useTimeRange';
import { useUrlState } from '../../state/useUrlState';

import { LogHistogramBars, levelTotals } from './LogHistogramBars';
import { LogList } from './LogList';

import './logs.css';

/** The refresh period of the screen (C-280 (7)). */
export const LOGS_REFRESH_MS = 10_000;

type LogsState = UrlStateOf<typeof LogsQ>;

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

/** The text fields of the form (applied on submit; the levels and instance apply at once). */
interface LogDraft {
  readonly logger: string;
  readonly q: string;
  readonly match: LogMatch;
}

function draftOf(state: LogsState): LogDraft {
  return { logger: state.logger ?? '', q: state.q ?? '', match: state.match };
}

export function LogsPage() {
  const { t } = useTranslation(['common', 'logs']);
  const format = useFormat();
  const navigate = useNavigate();
  const appId = useAppId();
  const { state, set } = useUrlState(LogsQ);
  const time = useTimeRange(LogsQ);
  const [auto, setAuto] = useState(true);
  const levels = useMemo(() => levelsOf(state.levels), [state.levels]);
  // The form follows the URL (back, a shared link) and keeps the typing in between.
  const applied = draftOf(state);
  const appliedKey = `${applied.logger}\u0000${applied.q}\u0000${applied.match}`;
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
  const filtered =
    state.levels !== undefined ||
    state.instance !== undefined ||
    state.logger !== undefined ||
    state.q !== undefined ||
    state.match !== 'token';

  const query = useMemo<LogQuery | null>(
    () =>
      appId === null
        ? null
        : {
            appId,
            from: range.from,
            to: range.to,
            env: state.env ?? undefined,
            instanceIds: state.instance === undefined ? undefined : [state.instance],
            levels,
            logger: state.logger ?? '',
            q: state.q ?? '',
            match: state.match,
          },
    [
      appId,
      range.from,
      range.to,
      state.env,
      levels,
      state.instance,
      state.logger,
      state.q,
      state.match,
    ],
  );

  const pages = useInfiniteQuery({
    queryKey: ['logs', 'search', query],
    enabled: query !== null,
    initialPageParam: undefined as string | undefined,
    queryFn: ({ pageParam, signal }) => {
      if (query === null) {
        throw new Error('no application');
      }
      return searchLogs(query, pageParam, signal);
    },
    getNextPageParam: (last) => last.meta.next_cursor ?? undefined,
    placeholderData: keepPreviousData,
  });
  const histogram = useQuery({
    queryKey: ['logs', 'histogram', query],
    enabled: query !== null,
    queryFn: ({ signal }) => {
      if (query === null) {
        throw new Error('no application');
      }
      return logHistogram(query, signal);
    },
    placeholderData: keepPreviousData,
  });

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
  const submit = (event: SyntheticEvent): void => {
    event.preventDefault();
    const text = (value: string): Untrusted | undefined =>
      value.trim() === '' ? undefined : untrusted(value);
    set({ logger: text(draft.logger), q: text(draft.q), match: draft.match });
  };
  const clear = (): void => {
    setDraft({ logger: '', q: '', match: 'token' });
    set({
      levels: undefined,
      instance: undefined,
      logger: undefined,
      q: undefined,
      match: 'token',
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
  if (appId === null || query === null) {
    body = null;
  } else if (pages.status === 'pending') {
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
        description={t('logs:empty.description')}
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
    <section className="logs-page" data-testid="logs-page" aria-busy={pages.isFetching}>
      <PageHeader
        title={t('logs:page.title')}
        description={t('logs:page.description')}
        actions={
          query === null ? undefined : (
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
          )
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

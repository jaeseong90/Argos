// SPDX-License-Identifier: Apache-2.0
//
// Logs /apps/:appId/logs (docs/15 §9.18, ADR-0010 C-280 (7), (10), F-S13): the application's
// collected log lines for the top bar's range and environment, newest first, with the filters of
// docs/14 §4.20 (levels, instance, logger prefix, search text by whole words or anywhere), the level
// bars over time, a disclosure per line (message, exception, MDC values, links to the transaction
// and the trace), older pages on request, the server CSV, and a 10-second refresh that moves a
// relative range with the clock. Every text is collected data (SafeText, CodeBlock).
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
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { PageHeader } from '../../components/PageHeader';
import { SafeText } from '../../components/SafeText';
import { Select, type SelectOption } from '../../components/Select';
import { Switch } from '../../components/Switch';
import { useAppId } from '../../routes/navigation';
import { browserTimeZone, resolveForQuery } from '../../state/timeRange';
import { CommonQ } from '../../state/urlState';
import { useClock } from '../../state/useTimeRange';
import { useUrlState } from '../../state/useUrlState';

import { LogHistogramBars } from './LogHistogramBars';
import { LogList } from './LogList';

import './logs.css';

/** The refresh period of the screen (C-280 (7)). */
export const LOGS_REFRESH_MS = 10_000;

/** The filters of the form, applied on submit (the levels and instance apply at once). */
interface LogFilters {
  readonly levels: readonly LogLevelName[];
  readonly instanceId: number | null;
  readonly logger: string;
  readonly q: string;
  readonly match: LogMatch;
}

const NO_FILTERS: LogFilters = {
  levels: LOG_LEVELS,
  instanceId: null,
  logger: '',
  q: '',
  match: 'token',
};

export function LogsPage() {
  const { t } = useTranslation(['common', 'logs']);
  const navigate = useNavigate();
  const appId = useAppId();
  const { state } = useUrlState(CommonQ);
  const [auto, setAuto] = useState(true);
  const [filters, setFilters] = useState<LogFilters>(NO_FILTERS);
  const [draft, setDraft] = useState({ logger: '', q: '', match: 'token' as LogMatch });
  const now = useClock(auto ? LOGS_REFRESH_MS : 24 * 60 * 60 * 1000);
  const timeZone = useMemo(() => browserTimeZone(), []);
  const range = useMemo(
    () => resolveForQuery(state.time, now, timeZone),
    [state.time, now, timeZone],
  );
  const instances = useInstances(appId);

  const query = useMemo<LogQuery | null>(
    () =>
      appId === null
        ? null
        : {
            appId,
            from: range.from,
            to: range.to,
            env: state.env ?? undefined,
            instanceIds: filters.instanceId === null ? undefined : [filters.instanceId],
            levels: filters.levels,
            logger: filters.logger,
            q: filters.q,
            match: filters.match,
          },
    [appId, range.from, range.to, state.env, filters],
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

  const toggleLevel = (level: LogLevelName, on: boolean): void => {
    setFilters((current) => {
      const levels = on
        ? LOG_LEVELS.filter((l) => l === level || current.levels.includes(l))
        : current.levels.filter((l) => l !== level);
      return { ...current, levels: levels.length === 0 ? current.levels : levels };
    });
  };
  const submit = (event: SyntheticEvent): void => {
    event.preventDefault();
    setFilters((current) => ({ ...current, logger: draft.logger, q: draft.q, match: draft.match }));
  };
  const clear = (): void => {
    setDraft({ logger: '', q: '', match: 'token' });
    setFilters(NO_FILTERS);
  };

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
        onClearFilters={filters === NO_FILTERS ? undefined : clear}
        data-testid="logs-empty"
      />
    );
  } else {
    body = (
      <>
        <LogList
          rows={rows}
          mark={filters.q === '' ? undefined : filters.q}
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
        <fieldset className="logs-filters__field">
          <legend>{t('logs:filters.levels')}</legend>
          <span className="logs-filters__levels">
            {LOG_LEVELS.map((level) => (
              <label key={level}>
                <input
                  type="checkbox"
                  checked={filters.levels.includes(level)}
                  onChange={(event) => {
                    toggleLevel(level, event.target.checked);
                  }}
                  data-testid={`logs-level-${level}`}
                />
                {t(`logs:filters.level.${level}`)}
              </label>
            ))}
          </span>
        </fieldset>
        <div className="logs-filters__field">
          <span id="logs-instance-label">{t('logs:filters.instance')}</span>
          <Select
            ariaLabel={t('logs:filters.instance')}
            value={filters.instanceId ?? 0}
            options={instanceOptions}
            onChange={(value) => {
              setFilters((current) => ({ ...current, instanceId: value === 0 ? null : value }));
            }}
            width="md"
            data-testid="logs-instance"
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
        <label className="logs-filters__field">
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
        <button
          type="submit"
          className="control-button control-button--primary"
          data-testid="logs-apply"
        >
          {t('logs:filters.apply')}
        </button>
        <button type="button" className="control-button" onClick={clear} data-testid="logs-clear">
          {t('logs:filters.clear')}
        </button>
      </form>
      <div className="logs-toolbar">
        <span data-testid="logs-count">{t('logs:list.shown', { shown: rows.length, total })}</span>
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
      <LogHistogramBars histogram={histogram.data?.data ?? null} from={range.from} to={range.to} />
      {body}
    </section>
  );
}

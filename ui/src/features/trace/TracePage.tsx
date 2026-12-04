// SPDX-License-Identifier: Apache-2.0
//
// Distributed trace /traces/:traceId (docs/15 §9.5, 05 §2.8, docs/14 §4.7, F-U03): the tree of the
// trace's transactions on the left and their timeline on the right (DOM virtual list), each node
// with app (env), service, instance, time, status, error and version; the caller's HTTP step and
// the callee both drawn with the network / wait part between them (D-05); missing nodes of three
// kinds (external calls to uninstrumented systems, "not collected yet [query again]", the D-07
// reason of a profile that was not captured); the critical path; node → transaction detail with
// the ts hint, app → that app's dashboard for the same time range; copy the trace id, open logs
// (when a log link is known), export the loaded trace as JSON (ADR-0010 C-207 (1)); the searched
// range from the `ts` hint and `window` with 7- and 30-day searches; a partial banner beyond 500
// transactions. Nothing is reconstructed: every value is the server's.
//
// Layout (docs/15 §13.1, ADR-0010 C-271): the page header (title, trace id, the actions and one
// plain line on what the screen shows), the overview card (root, key figures, searched range), the
// partial notices, the timeline card with the legend (one colour per application) and the panel of
// the focused node, and under it the calls between the trace's applications (a small application
// map of this trace, from the response alone).
import { useQueryClient } from '@tanstack/react-query';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate, useParams } from 'react-router';

import { Card } from '../../components/Card';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { PageHeader } from '../../components/PageHeader';
import { SafeText } from '../../components/SafeText';
import { TraceQ } from '../../state/urlState';
import { useUrlState } from '../../state/useUrlState';
import { TraceLogs } from '../logs/TransactionLogs';

import { TraceActions } from './components/TraceActions';
import { TraceAppFlows } from './components/TraceAppFlows';
import { TraceLegend, TraceNotices, TraceSummary } from './components/TraceSummary';
import { TraceTimeline, type TraceLinks } from './components/TraceTimeline';
import { TraceWindowBar, WindowSearch } from './components/TraceWindowBar';
import { saveTraceJson } from './data/traceApi';
import { useTrace } from './data/useTrace';
import { traceAppColors } from './model/appColors';
import { cachedLogLink } from './model/cachedLogLink';
import { appDashboardHref, traceRange, transactionDetailHref } from './model/traceLinks';
import { appFlows, legendPresence } from './model/traceOverview';
import { buildTraceTree } from './model/traceTree';

import './trace.css';

/** The two views of the trace screen (ADR-0010 C-280 (5)). */
type TraceView = 'timeline' | 'logs';

/** Application names of the trace's visible nodes (app id to name). */
function traceAppNames(trace: {
  readonly nodes: readonly { readonly app_id: number; readonly app: string | null }[];
}): Map<number, string> {
  const names = new Map<number, string>();
  for (const node of trace.nodes) {
    if (node.app !== null && node.app_id > 0) {
      names.set(node.app_id, node.app);
    }
  }
  return names;
}

/** Timeline and Logs as WAI-ARIA tabs (Left/Right move, the selected tab alone in the tab order). */
function TraceViewTabs({
  view,
  onChange,
}: {
  readonly view: TraceView;
  readonly onChange: (view: TraceView) => void;
}) {
  const { t } = useTranslation(['common', 'trace', 'logs']);
  const views: readonly TraceView[] = ['timeline', 'logs'];
  return (
    <div
      role="tablist"
      className="tx-tabs__list trace-views"
      aria-label={t('logs:tab.label')}
      data-testid="trace-views"
    >
      {views.map((v) => (
        <button
          key={v}
          type="button"
          role="tab"
          aria-selected={v === view}
          tabIndex={v === view ? 0 : -1}
          className={`tx-tabs__tab${v === view ? ' tx-tabs__tab--active' : ''}`}
          onClick={() => {
            onChange(v);
          }}
          onKeyDown={(event) => {
            if (event.key === 'ArrowRight' || event.key === 'ArrowLeft') {
              event.preventDefault();
              onChange(v === 'timeline' ? 'logs' : 'timeline');
            }
          }}
          data-testid={`trace-view-${v}`}
        >
          {v === 'timeline' ? t('trace:views.timeline') : t('logs:tab.label')}
        </button>
      ))}
    </div>
  );
}

export function TracePage() {
  const { t } = useTranslation(['common', 'trace']);
  const { traceId = '' } = useParams();
  const navigate = useNavigate();
  const { state: url, set } = useUrlState(TraceQ);
  const { state, refetch, fetching } = useTrace(traceId, url.ts, url.window);
  const trace = state.status === 'success' ? state.trace : null;
  const tree = useMemo(() => (trace === null ? null : buildTraceTree(trace)), [trace]);
  const apps = useMemo(() => (tree === null ? [] : traceAppColors(tree)), [tree]);
  const presence = useMemo(() => (tree === null ? null : legendPresence(tree)), [tree]);
  const flows = useMemo(() => (tree === null ? [] : appFlows(tree)), [tree]);
  const queryClient = useQueryClient();
  const logsHref = cachedLogLink(queryClient, tree?.root?.node.tx_id ?? null);
  // ADR-0010 C-280 (5): the trace's timeline or the log lines of its transactions.
  const [view, setView] = useState<TraceView>('timeline');

  const searchWindow = (window: '7d' | '30d'): void => {
    set({ window, ts: undefined });
  };
  const onNavigate = (href: string): void => {
    void navigate(href);
  };

  let body;
  let actions;
  switch (state.status) {
    case 'pending':
      body = <LoadingState data-testid="loading-state" />;
      break;
    case 'invalid':
    case 'not_found': {
      const widen = state.status === 'not_found' && state.reason === 'not_in_window';
      body = (
        <EmptyState
          data-testid="trace-not-found"
          title={t('trace:notFound.title')}
          description={
            state.status === 'invalid'
              ? t('trace:notFound.invalidId')
              : widen
                ? t('trace:notFound.notInWindow')
                : t('trace:notFound.other')
          }
        />
      );
      if (widen) {
        body = (
          <>
            {body}
            <div className="trace-not-found__actions">
              <WindowSearch
                current={url.window}
                onSearch={searchWindow}
                testIds={{ week: 'trace-search-week', month: 'trace-search-month' }}
              />
            </div>
          </>
        );
      }
      break;
    }
    case 'error':
      body = <ErrorState error={state.info} onRetry={refetch} />;
      break;
    case 'success': {
      const loaded = tree ?? buildTraceTree(state.trace);
      const range = traceRange(state.trace.window);
      const links: TraceLinks = {
        detail: (appId, txId, ts, tab) => transactionDetailHref(appId, txId, ts, url, tab),
        dashboard: (appId) => appDashboardHref(appId, range, url),
      };
      actions = (
        <TraceActions
          traceId={state.trace.trace_id}
          logsHref={logsHref}
          onExport={() => saveTraceJson(state.response)}
          onQueryAgain={refetch}
          fetching={fetching}
        />
      );
      body = (
        <>
          <Card className="trace-overview" aria-label={t('trace:summary.label')}>
            <TraceSummary tree={loaded} />
            <TraceWindowBar
              range={state.trace.window}
              window={url.window}
              hintMs={url.ts}
              onSearch={searchWindow}
            />
          </Card>
          <TraceNotices
            tree={loaded}
            meta={state.meta}
            onQueryAgain={refetch}
            fetching={fetching}
          />
          <TraceViewTabs view={view} onChange={setView} />
          {view === 'logs' ? (
            <TraceLogs
              traceId={state.trace.trace_id}
              from={state.trace.window.from}
              to={state.trace.window.to}
              appNames={traceAppNames(state.trace)}
              onNavigate={onNavigate}
            />
          ) : loaded.roots.length === 0 ? (
            <EmptyState
              data-testid="trace-empty"
              title={t('trace:notFound.title')}
              description={t('trace:notFound.other')}
            />
          ) : (
            <>
              <TraceTimeline
                tree={loaded}
                apps={apps}
                legend={<TraceLegend apps={apps} presence={presence ?? legendPresence(loaded)} />}
                links={links}
                onNavigate={onNavigate}
                onQueryAgain={refetch}
                fetching={fetching}
              />
              <TraceAppFlows
                flows={flows}
                apps={apps}
                dashboard={links.dashboard}
                onNavigate={onNavigate}
              />
            </>
          )}
        </>
      );
      break;
    }
  }

  return (
    <section
      className="trace-page"
      data-testid="trace-page"
      data-state={state.status}
      aria-busy={fetching}
    >
      <PageHeader
        title={t('trace:page.title')}
        meta={
          <>
            <SafeText value={traceId} mono className="trace-page__id" data-testid="trace-id" />
            {fetching && state.status === 'success' ? (
              <span className="trace-page__refreshing" data-testid="trace-refreshing">
                {t('trace:page.refreshing')}
              </span>
            ) : null}
          </>
        }
        actions={actions}
        description={t('trace:page.description')}
        data-testid="trace-header"
      />
      {body}
    </section>
  );
}

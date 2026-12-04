// SPDX-License-Identifier: Apache-2.0
//
// Frame of every statistics screen (docs/15 §6.7, §9.7, 05 §2.0-8): the root with
// `data-state="loading|empty|error|ready"` (the WO-36 data-testid contract), the title, header
// links, controls that stay visible in every state, and the state bodies whose text names the next
// action (`<root>-loading`, `<root>-empty`, `<root>-error` with request id and retry). A failed
// refresh over shown data is a compact notice above the data. A detail may add a location trail
// above the title and facts next to it; a list may add a lead block above its state body.
// The title row is the shared PageHeader (one h1 size and position, a one-line description in
// plain words, ADR-0010 C-271); a headline (StatsHeadline) may follow it. A list (`framed`) puts
// its controls and its state body in one card, the table's own toolbar (rows, columns, CSV) in
// the card's toolbar row (`onToolsTarget`).
import type { ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import { errorInfo } from '../../../api/errors';
import type { StatsRange } from '../../../api/stats';
import { Card } from '../../../components/Card';
import { EmptyState, type StateAction } from '../../../components/EmptyState';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { PageHeader } from '../../../components/PageHeader';

import './stats.css';

export type StatsScreenState = 'loading' | 'empty' | 'error' | 'ready';

export interface StatsEmpty {
  /** The fact ("No SQL statements in the selected range."). */
  readonly title: string;
  /** The next action ("Widen the range or check the kind and filters."). */
  readonly description: string;
  readonly onWidenRange?: () => void;
  readonly onClearFilters?: () => void;
  readonly actions?: readonly StateAction[];
}

export interface StatsScreenProps {
  /** Root test id (`stats-services`, `stats-sql-detail`, ...). */
  readonly testId: string;
  readonly title: ReactNode;
  /** One muted line under the title: what the screen shows, in plain words. */
  readonly description?: ReactNode;
  /** The one-line headline under the title (StatsHeadline), shown in every state it is given. */
  readonly headline?: ReactNode;
  readonly state: StatsScreenState;
  /** The query range (data-range-from/to, epoch ms). */
  readonly range: StatsRange;
  readonly error?: unknown;
  readonly onRetry?: () => void;
  readonly onNarrowRange?: () => void;
  readonly empty: StatsEmpty;
  /** A newer question loads while the previous answer is shown. */
  readonly refreshing?: boolean;
  /** Links next to the title (back to the list, open XLog). */
  readonly headerActions?: ReactNode;
  /** The location trail above the title (application › list › item), shown in every state. */
  readonly trail?: ReactNode;
  /** Facts right after the title (status pills of a detail), shown in every state. */
  readonly titleAside?: ReactNode;
  /**
   * A block between the controls and the state body, shown in every state (the SQL list's
   * "running now" card: what runs now does not depend on the Top N answer).
   */
  readonly lead?: ReactNode;
  /** Controls shown in every state (sort, Top N, toggles). */
  readonly controls?: ReactNode;
  /** The data of the ready state. */
  readonly children?: ReactNode;
  /** Kind of loading skeleton. */
  readonly loadingVariant?: 'table' | 'chart' | 'block';
  /** A skeleton in the shape of the screen's own cards, instead of the generic one. */
  readonly skeleton?: ReactNode;
  /**
   * A list: the controls and the state body share one card (`stats-list-card`), named by
   * `framedLabel`; the card's toolbar row ends with the element given to `onToolsTarget` (the
   * table's toolbar renders there).
   */
  readonly framed?: boolean;
  readonly framedLabel?: string;
  readonly onToolsTarget?: (element: HTMLElement | null) => void;
}

export function StatsScreen({
  testId,
  title,
  description,
  headline,
  state,
  range,
  error,
  onRetry,
  onNarrowRange,
  empty,
  refreshing = false,
  headerActions,
  trail,
  titleAside,
  lead,
  controls,
  children,
  loadingVariant = 'table',
  skeleton,
  framed = false,
  framedLabel,
  onToolsTarget,
}: StatsScreenProps) {
  const { t } = useTranslation(['common', 'stats']);
  const titleId = `${testId}-title`;
  let body: ReactNode;
  switch (state) {
    case 'loading':
      body =
        skeleton === undefined ? (
          <LoadingState variant={loadingVariant} data-testid={`${testId}-loading`} />
        ) : (
          <div role="status" aria-busy="true" data-testid={`${testId}-loading`}>
            <span className="visually-hidden">{t('stats:hub.loading')}</span>
            {skeleton}
          </div>
        );
      break;
    case 'error':
      body = (
        <ErrorState
          error={errorInfo(error)}
          onRetry={onRetry}
          onNarrowRange={onNarrowRange}
          onClearFilters={empty.onClearFilters}
          data-testid={`${testId}-error`}
        />
      );
      break;
    case 'empty':
      body = (
        <EmptyState
          title={empty.title}
          description={empty.description}
          onWidenRange={empty.onWidenRange}
          onClearFilters={empty.onClearFilters}
          actions={empty.actions}
          data-testid={`${testId}-empty`}
        />
      );
      break;
    case 'ready':
      body = children;
      break;
  }
  const refreshError =
    state === 'ready' && error !== null && error !== undefined ? (
      <ErrorState
        compact
        error={errorInfo(error)}
        onRetry={onRetry}
        data-testid={`${testId}-refresh-error`}
      />
    ) : null;
  const refreshNote =
    refreshing && state !== 'loading' ? (
      <span className="visually-hidden" role="status">
        {t('stats:state.refreshing')}
      </span>
    ) : null;
  return (
    <section
      className="stats-page"
      aria-labelledby={titleId}
      aria-busy={state === 'loading' || refreshing || undefined}
      data-testid={testId}
      data-state={state}
      data-refreshing={refreshing ? 'true' : undefined}
      data-range-from={range.from}
      data-range-to={range.to}
    >
      {trail === undefined ? null : trail}
      <PageHeader
        className="stats-page__header"
        titleId={titleId}
        title={title}
        meta={titleAside}
        actions={headerActions}
        description={description}
        data-testid={`${testId}-header`}
      />
      {headline === undefined ? null : headline}
      {lead === undefined ? null : lead}
      {framed ? (
        <Card
          className="stats-list-card"
          aria-label={framedLabel}
          flush
          toolbar={
            <>
              {controls === undefined ? null : (
                <div className="stats-page__controls">{controls}</div>
              )}
              <div ref={onToolsTarget} className="stats-list-card__tools" />
            </>
          }
        >
          {refreshError === null ? null : (
            <div className="stats-list-card__notes">{refreshError}</div>
          )}
          {refreshNote}
          {state === 'ready' ? body : <div className="stats-list-card__state">{body}</div>}
        </Card>
      ) : (
        <>
          {controls === undefined ? null : <div className="stats-page__controls">{controls}</div>}
          {refreshError}
          {refreshNote}
          {body}
        </>
      )}
    </section>
  );
}

// SPDX-License-Identifier: Apache-2.0
//
// "Running batches" of the overview's right column (docs/15 §9.13 "진행 중 배치"): the applications
// whose batch transactions run now, from `batch_running` of `GET /overview` (most first, at most
// BATCH_PANEL_ROWS, then "+N more"). Each row opens the application's active transactions with the
// batch kind, where every running batch shows its elapsed time and state. The overview answer has
// no batch names, elapsed times or usual durations, so the panel shows counts only (the "평소 대비
// 경과" of the mockup needs a server field that does not exist yet). No application reporting the
// value says "not available", never "none" (T-UI-007).
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import type { OverviewApp } from '../../api/overview';
import { SafeText } from '../../components/SafeText';

import { runningBatches } from './model';

/** Rows of the panel before "+N more". */
export const BATCH_PANEL_ROWS = 3;

export interface BatchPanelProps {
  readonly apps: readonly OverviewApp[];
  /** The active transactions screen of an application with kind=BATCH (global keys carried). */
  readonly activeHref: (appId: number) => string;
}

export function BatchPanel({ apps, activeHref }: BatchPanelProps) {
  const { t } = useTranslation(['common', 'overview']);
  const { available, rows } = runningBatches(apps);
  const shown = rows.slice(0, BATCH_PANEL_ROWS);
  const more = rows.length - shown.length;
  const state = !available ? 'unavailable' : rows.length === 0 ? 'none' : 'list';
  if (state === 'unavailable') {
    // No application reports the value (a server without batch tracking): the landing page does
    // not spend a card on "not available" (ADR-0010 C-271 round 2); the table's batch column still
    // shows the dash with its reason.
    return null;
  }
  return (
    <section
      className="overview-panel overview-batch-panel"
      aria-labelledby="overview-batch-title"
      data-testid="overview-batch-panel"
      data-state={state}
    >
      <h2 id="overview-batch-title" className="overview-panel__title">
        {t('overview:panel.batches.title')}
      </h2>
      {state === 'none' ? (
        <p className="overview-panel__note" data-testid="overview-batch-none">
          {t('overview:panel.batches.none')}
        </p>
      ) : (
        <ul className="overview-batch-panel__list">
          {shown.map(({ app, count }) => (
            <li key={app.app_id}>
              <Link
                to={activeHref(app.app_id)}
                className="overview-batch-panel__row"
                data-testid={`overview-batch-${String(app.app_id)}`}
                data-value={count}
              >
                <span className="overview-batch-panel__name">
                  <SafeText value={app.name} showTitle={false} />
                  <SafeText value={app.env} className="overview-batch-panel__env" />
                </span>
                <span className="overview-batch-panel__count">
                  {t('overview:panel.batches.running', { count })}
                </span>
              </Link>
            </li>
          ))}
          {more > 0 ? (
            <li className="overview-panel__note" data-testid="overview-batch-more">
              {t('overview:panel.batches.more', { count: more })}
            </li>
          ) : null}
        </ul>
      )}
    </section>
  );
}

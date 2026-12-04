// SPDX-License-Identifier: Apache-2.0
//
// Loading skeleton of the transaction detail in the shape of the content (docs/15 §13.1): the header
// card (status, title, facts, composition bar beside the position box) and the timeline card with
// the side panel. Grey
// bars with a subtle pulse that stops under prefers-reduced-motion (transaction.css). It is a busy
// status for assistive technology; no "Loading…" text alone on screen. After 2 seconds it says it is
// still loading (05 §2.0-8, as LoadingState: `data-slow`).
import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';

import { SLOW_LOADING_MS } from '../../components/LoadingState';

const FACTS = 7;
const ROWS = 8;

export function DetailSkeleton() {
  const { t } = useTranslation();
  const [slow, setSlow] = useState(false);
  useEffect(() => {
    const id = setTimeout(() => {
      setSlow(true);
    }, SLOW_LOADING_MS);
    return () => {
      clearTimeout(id);
    };
  }, []);
  return (
    <div
      className="tx-skeleton-page"
      role="status"
      aria-busy="true"
      aria-live="polite"
      data-testid="loading-state"
      data-slow={slow ? 'true' : undefined}
    >
      {slow ? (
        <p className="tx-muted">{t('component.loading.slowWait')}</p>
      ) : (
        <span className="visually-hidden">{t('component.loading.label')}</span>
      )}
      <div className="tx-head tx-skeleton" aria-hidden="true">
        <div className="tx-skeleton__line">
          <span className="tx-skeleton__bar tx-skeleton__bar--pill" />
          <span className="tx-skeleton__bar tx-skeleton__bar--title" />
        </div>
        <div className="tx-head__body">
          <div className="tx-head__main">
            <div className="tx-skeleton__facts">
              {Array.from({ length: FACTS }, (_, index) => (
                <span key={index} className="tx-skeleton__fact">
                  <span className="tx-skeleton__bar tx-skeleton__bar--label" />
                  <span className="tx-skeleton__bar" />
                </span>
              ))}
            </div>
            <span className="tx-skeleton__bar tx-skeleton__bar--track" />
          </div>
          <div className="tx-head__aside">
            <span className="tx-skeleton__bar tx-skeleton__bar--block" />
          </div>
        </div>
      </div>
      <div className="tx-workspace tx-workspace--panel" aria-hidden="true">
        <div className="tx-tabs tx-skeleton">
          {Array.from({ length: ROWS }, (_, index) => (
            <span key={index} className="tx-skeleton__bar tx-skeleton__bar--row" />
          ))}
        </div>
        <div className="tx-panel tx-skeleton">
          <span className="tx-skeleton__bar tx-skeleton__bar--wide" />
          <span className="tx-skeleton__bar tx-skeleton__bar--block" />
          <span className="tx-skeleton__bar" />
        </div>
      </div>
    </div>
  );
}

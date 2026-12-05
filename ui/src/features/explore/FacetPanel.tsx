// SPDX-License-Identifier: Apache-2.0
//
// The facet panel of the transaction explorer (docs/15 §9.13 "패싯 패널"): the summary's groups
// (model/facets.ts) as checkbox lists with count and a thin share bar under each value; checking a
// value adds its condition, unchecking removes it. A value without a key (an unnamed service or error class) cannot be a
// condition and its checkbox is disabled. Loading is a skeleton of the lists (docs/15 §13.1), an
// error is the shared ErrorState with retry, and no group says so with the next action. Notes: the
// conditions the summary cannot apply, the top-10 limit, and whether the application collects user
// ids. Names are collected strings (SafeText only, SEC-60).
import { useTranslation } from 'react-i18next';

import type { ErrorInfo } from '../../api/errors';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { InstanceName } from '../../components/InstanceName';
import { NavIcon } from '../../components/NavIcon';
import { QualifiedName } from '../../components/QualifiedName';
import { SafeText } from '../../components/SafeText';
import { formatCount, formatPercent } from '../../utils/format';

import type { FacetGroup, FacetRow } from './model/facets';

export interface FacetPanelProps {
  readonly state: 'loading' | 'ready' | 'error' | 'idle';
  readonly groups: readonly FacetGroup[];
  readonly error: ErrorInfo | null;
  readonly onRetry: () => void;
  /** Conditions the summary could not apply (their count). */
  readonly unapplied: number;
  /** The application collects user ids (false: the note says it does not); null unknown. */
  readonly userIdCollected: boolean | null;
  readonly onToggle: (row: FacetRow) => void;
}

function FacetSkeleton() {
  return (
    <div className="explore-skeleton" aria-hidden="true">
      {[0, 1, 2].map((group) => (
        <div key={group} className="explore-skeleton__group">
          <span className="explore-skeleton__bar explore-skeleton__bar--label" />
          {[0, 1, 2].map((row) => (
            <span key={row} className="explore-skeleton__bar" />
          ))}
        </div>
      ))}
    </div>
  );
}

export function FacetPanel({
  state,
  groups,
  error,
  onRetry,
  unapplied,
  userIdCollected,
  onToggle,
}: FacetPanelProps) {
  const { t, i18n } = useTranslation(['common', 'explore']);
  const locale = i18n.resolvedLanguage ?? 'en';
  let body;
  if (state === 'loading' || state === 'idle') {
    body = (
      <div role="status" aria-busy="true" data-testid="explore-facets-loading">
        <span className="visually-hidden">{t('common:component.loading.label')}</span>
        <FacetSkeleton />
      </div>
    );
  } else if (state === 'error') {
    body = (
      <ErrorState
        error={error ?? { status: 0 }}
        onRetry={onRetry}
        compact
        data-testid="explore-facets-error"
      />
    );
  } else if (groups.length === 0) {
    body = (
      <EmptyState
        compact
        icon={<NavIcon name="explore" />}
        title={t('explore:facets.emptyTitle')}
        description={t('explore:facets.emptyHint')}
        data-testid="explore-facets-empty"
      />
    );
  } else {
    body = groups.map((group) => (
      <fieldset key={group.id} className="explore-facet" data-testid={`explore-facet-${group.id}`}>
        <legend className="explore-facet__title">{t(`explore:facets.${group.id}`)}</legend>
        {group.rows.map((row) => (
          <label
            key={row.key}
            className="explore-facet__row"
            data-testid="explore-facet-row"
            data-field={row.field ?? ''}
            data-value={row.value ?? ''}
            data-count={row.count}
            data-checked={String(row.checked)}
          >
            <input
              type="checkbox"
              checked={row.checked}
              disabled={row.field === null || row.value === null}
              onChange={() => {
                onToggle(row);
              }}
            />
            {/* The share is a thin bar under the value and its count (grey; primary when checked,
                red for errors), never a tint behind the label (round 3 review P1 4). */}
            <span
              className="explore-facet__share"
              data-tone={row.checked ? 'checked' : row.error ? 'error' : 'default'}
            >
              <span
                className="explore-facet__fill"
                aria-hidden="true"
                style={{ width: `${String(Math.min(1, Math.max(0, row.share)) * 100)}%` }}
              />
              <span className="explore-facet__name">
                {row.labelKey !== null ? (
                  <span>{t(`explore:facets.${row.labelKey}`)}</span>
                ) : row.code !== null ? (
                  <span className="explore-facet__code">{row.code}</span>
                ) : row.field === 'instance' ? (
                  // The distinguishing tail of a pod name (audit X-01).
                  <InstanceName name={row.label} />
                ) : row.field === 'error_class' ? (
                  <QualifiedName name={row.label} />
                ) : (
                  <SafeText value={row.label} />
                )}
              </span>
              <span
                className="explore-facet__count"
                title={t('explore:facets.share', {
                  count: row.count,
                  share: formatPercent(row.share, locale, 0),
                })}
              >
                {formatCount(row.count, locale)}
              </span>
            </span>
          </label>
        ))}
      </fieldset>
    ));
  }
  return (
    <aside
      className="explore-facets"
      aria-label={t('explore:facets.label')}
      data-testid="explore-facets"
      data-state={state}
    >
      {body}
      <div className="explore-facets__notes">
        {state === 'ready' && unapplied > 0 ? (
          <p data-testid="explore-facets-partial">
            {t('explore:facets.partial', { count: unapplied })}
          </p>
        ) : null}
        {state === 'ready' && groups.length > 0 ? <p>{t('explore:facets.top')}</p> : null}
        {userIdCollected === false ? (
          <p data-testid="explore-facets-user">{t('explore:facets.userNotCollected')}</p>
        ) : null}
      </div>
    </aside>
  );
}

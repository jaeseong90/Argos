// SPDX-License-Identifier: Apache-2.0
//
// Controls of the statistics lists (docs/15 §9.7, 05 §2.5-1): the sort switch (total time, count,
// average, p95, errors: only the fields the list's API accepts, `stats-sort-<field>` with
// aria-pressed), Top N (`stats-limit`, the shared Select with `stats-limit-<n>` options), on/off
// switches (`stats-split-version`, `stats-errors-new`), the source of the figures (`stats-source`,
// meta.source: an info icon whose tooltip says it, plus a muted word when the figures come from
// aggregates; ADR-0010 C-271), the partial-result notices (one Notice; "cut at the Top N" is a
// muted line of the table toolbar) and the note that filters narrow the received top N rows on
// the client (`stats-filter-scope`).
import type { TFunction } from 'i18next';
import { useTranslation } from 'react-i18next';

import type { ResponseMeta } from '../../../api/client';
import { InfoTip } from '../../../components/InfoTip';
import { Notice } from '../../../components/Notice';
import { usePartialNotices } from '../../../components/PartialBanner';
import { SafeText } from '../../../components/SafeText';
import { Select } from '../../../components/Select';
import { Switch } from '../../../components/Switch';
import { STATS_LIMITS, type Filter, type StatsLimit } from '../../../state/urlState';

import '../../../components/controls.css';

export interface SortOption {
  /** API sort field (`stats-sort-<field>`). */
  readonly field: string;
  readonly label: string;
}

export interface SortSegmentProps {
  readonly options: readonly SortOption[];
  /** The field sorted by now (descending). */
  readonly selected: string;
  readonly onSelect: (field: string) => void;
}

/** The sort switch: one pressed button (descending order of that field). */
export function SortSegment({ options, selected, onSelect }: SortSegmentProps) {
  const { t } = useTranslation(['common', 'stats']);
  const label = t('stats:sort.label');
  return (
    <span className="stats-control">
      <span className="stats-control__label" aria-hidden="true">
        {label}
      </span>
      <span className="segmented" role="group" aria-label={label} data-testid="stats-sort">
        {options.map((option) => {
          const pressed = option.field === selected;
          return (
            <button
              key={option.field}
              type="button"
              aria-pressed={pressed}
              className={`segmented__option${pressed ? ' segmented__option--checked' : ''}`}
              onClick={() => {
                if (!pressed) {
                  onSelect(option.field);
                }
              }}
              data-testid={`stats-sort-${option.field}`}
            >
              {option.label}
            </button>
          );
        })}
      </span>
    </span>
  );
}

export interface LimitSelectProps {
  readonly value: StatsLimit;
  readonly onChange: (value: StatsLimit) => void;
}

/** Top N (10, 50, 100, 500; docs/14 §4.8 limit). */
export function LimitSelect({ value, onChange }: LimitSelectProps) {
  const { t } = useTranslation(['common', 'stats']);
  const label = t('stats:limit.label');
  return (
    <span className="stats-control">
      <span className="stats-control__label" aria-hidden="true">
        {label}
      </span>
      <Select<StatsLimit>
        ariaLabel={label}
        value={value}
        options={STATS_LIMITS.map((limit) => ({
          value: limit,
          label: t('stats:limit.option', { n: Number(limit) }),
          'data-testid': `stats-limit-${limit}`,
        }))}
        onChange={onChange}
        width="sm"
        data-testid="stats-limit"
      />
    </span>
  );
}

export interface ToggleButtonProps {
  readonly label: string;
  readonly pressed: boolean;
  readonly onToggle: (pressed: boolean) => void;
  readonly 'data-testid': string;
}

/** An on/off filter of a list: the shared switch (role switch, aria-checked). */
export function ToggleButton({
  label,
  pressed,
  onToggle,
  'data-testid': testId,
}: ToggleButtonProps) {
  return <Switch checked={pressed} onChange={onToggle} label={label} data-testid={testId} />;
}

type SourceKind = 'raw' | 'minute' | 'hour' | 'mixed' | 'unknown';

function sourceKind(source: ResponseMeta['source'] | null | undefined): SourceKind {
  switch (source) {
    case 'raw':
      return 'raw';
    case '1m':
      return 'minute';
    case '1h':
      return 'hour';
    case 'mixed':
      return 'mixed';
    default:
      return 'unknown';
  }
}

function sourceSentence(t: TFunction<['common', 'stats']>, kind: SourceKind): string {
  return `${t('stats:source.label', { source: t(`stats:source.${kind}`) })}. ${t(`stats:source.explain.${kind}`)}`;
}

/**
 * Where the figures come from (meta.source): an info icon whose tooltip says it; when they come
 * from aggregates (lower precision), also a muted "Source: 1-minute aggregates" before the icon.
 */
export function SourceTip({ meta }: { readonly meta: ResponseMeta | null }) {
  const { t } = useTranslation(['common', 'stats']);
  const source = meta?.source ?? null;
  const kind = sourceKind(source);
  return (
    <span className="stats-source" data-testid="stats-source" data-source={source ?? ''}>
      {kind === 'raw' || kind === 'unknown' ? null : (
        <span className="stats-source__text" aria-hidden="true">
          {t('stats:source.label', { source: t(`stats:source.${kind}`) })}
        </span>
      )}
      <InfoTip label={t('stats:source.about')}>{sourceSentence(t, kind)}</InfoTip>
    </span>
  );
}

/**
 * The partial-result notices of a response other than its source (said by SourceTip) as one
 * Notice; with `skipTruncated`, the "cut at the limit" notice is left to the caller (a list says
 * it as a muted line of its table toolbar, TruncatedNote).
 */
export function PartialNotices({
  meta,
  skipTruncated = false,
}: {
  readonly meta: ResponseMeta | null;
  readonly skipTruncated?: boolean;
}) {
  const notices = usePartialNotices(meta === null ? null : { ...meta, source: null }).filter(
    (notice) => !skipTruncated || notice.id !== 'partial-truncated',
  );
  if (notices.length === 0) {
    return null;
  }
  return (
    <Notice tone="info" data-testid="stats-partial">
      <ul className="stats-notice-list">
        {notices.map((notice) => (
          <li key={notice.id} data-testid={notice.id}>
            {notice.text}
          </li>
        ))}
      </ul>
    </Notice>
  );
}

/** "Top 100 shown; more rows exist": the routine limit of a list, a muted toolbar line. */
export function TruncatedNote({
  meta,
  limit,
}: {
  readonly meta: ResponseMeta | null;
  readonly limit: number;
}) {
  const { t } = useTranslation(['common', 'stats']);
  if (meta?.truncated !== true) {
    return null;
  }
  return (
    <span className="data-table__note" data-testid="partial-truncated">
      {t('stats:limit.truncated', { n: limit })}
    </span>
  );
}

/** The source of a response (SourceTip) and its partial-result notices (detail screens). */
export function SourceNote({ meta }: { readonly meta: ResponseMeta | null }) {
  return (
    <div className="stats-source-note">
      <SourceTip meta={meta} />
      <PartialNotices meta={meta} />
    </div>
  );
}

export interface FilterScopeNoteProps {
  /** Some filter narrows the received rows on the client. */
  readonly narrowed: boolean;
  /** Rows the server returned (the top N the filters narrow). */
  readonly received: number;
  /** Filters the screen cannot apply. */
  readonly unapplied: readonly Filter[];
}

/** "Filters apply within the top N rows" and the filters that are not applied. */
export function FilterScopeNote({ narrowed, received, unapplied }: FilterScopeNoteProps) {
  const { t } = useTranslation(['common', 'stats']);
  if (!narrowed && unapplied.length === 0) {
    return null;
  }
  return (
    <Notice tone="info" className="stats-filter-scope" data-testid="stats-filter-scope">
      {narrowed ? <p>{t('stats:filterScope.client', { rows: received })}</p> : null}
      {unapplied.length === 0 ? null : (
        <p data-testid="stats-filter-unapplied">
          {t('stats:filterScope.unapplied')}{' '}
          {unapplied.map((filter, index) => (
            <span key={`${filter.field}-${filter.op}-${String(index)}`} className="stats-chip">
              <SafeText value={`${filter.field} ${filter.op} ${filter.value}`} />
            </span>
          ))}
        </p>
      )}
    </Notice>
  );
}

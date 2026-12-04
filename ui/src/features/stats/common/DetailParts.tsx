// SPDX-License-Identifier: Apache-2.0
//
// Parts shared by the statistics details (docs/15 §9.7, §13.1): the header links (back to the list
// with the range kept, the XLog with the view's filter: `stats-open-xlog`), the
// raw window note of the breakdowns read from raw rows (`stats-raw-window`: instances, SQL,
// external calls of the last 24 h of the range at most, docs/14 §4.8; an info icon when it is the
// whole range, a line of text when it is shorter), the key figures of a summary (KpiValue, 22px)
// with their raw values, and the check of a 64-bit key in the route (decimal string, C-175).
import type { ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';

import type { RawWindow, StatsRange } from '../../../api/stats';
import { InfoTip } from '../../../components/InfoTip';
import { KpiValue } from '../../../components/KpiValue';
import { SafeLink } from '../../../components/SafeLink';
import { ValueText } from '../../../components/ValueText';
import { useFormat } from '../../../i18n/format';
import { formatDateTime, type ValueUnit } from '../../../utils/format';
import { MISSING_DASH } from '../../../utils/missing';

import { finite, rawValue } from './model';

import './statsDetail.css';

/** 64-bit keys of the routes: unsigned decimal strings (ADR-0010 C-175). */
const ID64 = /^[0-9]{1,20}$/;

/** The route key, or null when it is not an unsigned decimal string. */
export function routeKey(value: string | undefined): string | null {
  return value !== undefined && ID64.test(value) ? value : null;
}

export interface DetailLinksProps {
  /** The list of the detail, with the carried keys. */
  readonly backHref: string;
  /** The XLog with the view's filter, or null. */
  readonly xlogHref: string | null;
}

/** "Back to list" and "Related transactions in XLog". */
export function DetailLinks({ backHref, xlogHref }: DetailLinksProps) {
  const { t } = useTranslation(['common', 'stats']);
  const navigate = useNavigate();
  const onNavigate = (path: string): void => {
    void navigate(path);
  };
  return (
    <>
      <SafeLink href={backHref} onNavigate={onNavigate} data-testid="stats-back">
        {t('stats:backToList')}
      </SafeLink>
      {xlogHref === null ? null : (
        <SafeLink href={xlogHref} onNavigate={onNavigate} data-testid="stats-open-xlog">
          {t('stats:openXlog')}
        </SafeLink>
      )}
    </>
  );
}

/** Tolerance of "the raw window is the whole range" (rounding of the query range). */
const RAW_WINDOW_SLACK_MS = 60_000;

/**
 * Whether the raw window spans the whole query range (then its sentence is a tooltip; a shorter
 * window is said as text, because the breakdowns then cover less than the other figures).
 */
export function rawWindowCovers(window: RawWindow | null, range: StatsRange): boolean {
  if (window === null) {
    return false;
  }
  const from = Date.parse(window.from);
  const to = Date.parse(window.to);
  if (!Number.isFinite(from) || !Number.isFinite(to)) {
    return false;
  }
  return from <= range.from + RAW_WINDOW_SLACK_MS && to >= range.to - RAW_WINDOW_SLACK_MS;
}

export interface RawWindowNoteProps {
  readonly window: RawWindow | null;
  /** The query range: a window that spans it is an info icon, a shorter one a line of text. */
  readonly range: StatsRange;
  /**
   * Another note of the same place, said in the same info icon before the window (one icon per
   * toolbar, round 3 review P1 7); a shorter window keeps its line and the caller its own icon.
   */
  readonly extra?: ReactNode;
}

/**
 * Where the raw-row breakdowns come from (docs/14 §4.8 raw_window): an info icon when the raw
 * window is the whole range (the usual case: nothing to warn about), a muted line when it is
 * shorter (the last 24 h of a longer range) or missing (no breakdowns at all). One per screen
 * (`stats-raw-window`, with the window as data attributes).
 */
export function RawWindowNote({ window, range, extra }: RawWindowNoteProps) {
  const { t, i18n } = useTranslation(['common', 'stats']);
  const locale = i18n.resolvedLanguage ?? 'en';
  if (window === null) {
    return (
      <p className="stats-note stats-detail-note" data-testid="stats-raw-window" data-state="none">
        {t('stats:rawWindow.none')}
      </p>
    );
  }
  const from = Date.parse(window.from);
  const to = Date.parse(window.to);
  const text = t('stats:rawWindow.text', {
    from: Number.isFinite(from) ? formatDateTime(from, locale) : window.from,
    to: Number.isFinite(to) ? formatDateTime(to, locale) : window.to,
  });
  if (rawWindowCovers(window, range)) {
    return (
      <span
        className="stats-raw-window"
        data-testid="stats-raw-window"
        data-from={window.from}
        data-to={window.to}
        data-covers="true"
      >
        <InfoTip label={t('stats:rawWindow.tipLabel')}>
          {extra === undefined || extra === null ? (
            text
          ) : (
            <span className="stats-tip-lines">
              <span>{extra}</span>
              <span>{text}</span>
            </span>
          )}
        </InfoTip>
      </span>
    );
  }
  return (
    <p
      className="stats-note stats-detail-note"
      data-testid="stats-raw-window"
      data-from={window.from}
      data-to={window.to}
      data-covers="false"
    >
      {t('stats:rawWindow.clipped', {
        from: Number.isFinite(from) ? formatDateTime(from, locale) : window.from,
        to: Number.isFinite(to) ? formatDateTime(to, locale) : window.to,
      })}
    </p>
  );
}

export interface SummaryItemProps {
  readonly label: string;
  readonly value: number | null | undefined;
  readonly unit: ValueUnit;
  readonly measured?: boolean | null;
  readonly 'data-testid': string;
  /** An explanation of the figure (a missing value's reason): an info icon next to the label. */
  readonly note?: ReactNode;
  /** The figure signals a problem (failures, timeouts above zero). */
  readonly tone?: 'down' | 'warn';
  /** A muted line under the figure (its parts, its basis). */
  readonly sub?: ReactNode;
  /** A mark after the label (the estimated badge). */
  readonly labelSuffix?: ReactNode;
}

/**
 * One key figure of a detail summary (docs/15 §13.1: 22px 700, the unit 14px muted), with its raw
 * value (`data-value`, '' and `data-missing` when there is none).
 */
export function SummaryItem({
  label,
  value,
  unit,
  measured,
  'data-testid': testId,
  note,
  tone,
  sub,
  labelSuffix,
}: SummaryItemProps) {
  const number = finite(value);
  return (
    <div className="stats-kpi" data-tone={tone}>
      <dt className="stats-kpi__label">
        {label}
        {labelSuffix}
        {note === undefined ? null : <InfoTip>{note}</InfoTip>}
      </dt>
      <dd className="stats-kpi__value">
        <span
          data-testid={testId}
          data-value={rawValue(number)}
          data-missing={number === null ? 'true' : undefined}
        >
          <KpiValue value={number} unit={unit} measured={measured} />
        </span>
        {sub === undefined ? null : <span className="stats-kpi__sub">{sub}</span>}
      </dd>
    </div>
  );
}

/** A figure inside a line of text, with its raw value (`data-value`, '' and `data-missing`). */
export function InlineValue({
  value,
  unit,
  measured,
  'data-testid': testId,
}: {
  readonly value: number | null | undefined;
  readonly unit: ValueUnit;
  readonly measured?: boolean | null;
  readonly 'data-testid': string;
}) {
  const number = finite(value);
  return (
    <span
      className="stats-inline-value"
      data-testid={testId}
      data-value={rawValue(number)}
      data-missing={number === null ? 'true' : undefined}
    >
      <ValueText value={number} unit={unit} measured={measured} />
    </span>
  );
}

export interface SummaryTimeProps {
  readonly label: string;
  readonly iso: string | null;
  readonly 'data-testid': string;
  /** Shows "5 min ago" as the figure and the exact time under it. */
  readonly relative?: boolean;
}

/** A date-time figure of a detail summary with its raw ISO value. */
export function SummaryTime({
  label,
  iso,
  'data-testid': testId,
  relative = false,
}: SummaryTimeProps) {
  const format = useFormat();
  const ms = iso === null ? Number.NaN : Date.parse(iso);
  if (relative && iso !== null && Number.isFinite(ms)) {
    return (
      <div className="stats-kpi stats-kpi--time">
        <dt className="stats-kpi__label">{label}</dt>
        <dd className="stats-kpi__value">
          <time className="stats-kpi__time" dateTime={iso} data-testid={testId} data-value={iso}>
            {format.relative(ms)}
          </time>
          <span className="stats-kpi__sub">{format.dateTime(ms)}</span>
        </dd>
      </div>
    );
  }
  return (
    <div className="stats-kpi stats-kpi--time">
      <dt className="stats-kpi__label">{label}</dt>
      <dd className="stats-kpi__value">
        {iso === null ? (
          <span
            className="stats-kpi__time stats-kpi__time--missing"
            data-testid={testId}
            data-value=""
            data-missing="true"
          >
            {MISSING_DASH}
          </span>
        ) : (
          <time className="stats-kpi__time" dateTime={iso} data-testid={testId} data-value={iso}>
            {Number.isFinite(ms) ? format.dateTime(ms) : iso}
          </time>
        )}
      </dd>
    </div>
  );
}

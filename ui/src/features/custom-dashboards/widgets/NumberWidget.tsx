// SPDX-License-Identifier: Apache-2.0
//
// Number widget (docs/15 §9.14 "숫자(단일 값 + 임계 색)"): one value of the dashboard API's tiles
// (`data.tiles`, docs/14 §4.4) in the 32-40px figure of docs/15 §13.1 (KpiValue large), coloured by the widget's
// warning and critical thresholds in its bad direction, with the state also written as text
// (colour never carries the meaning alone). With several chosen applications every application
// gets its own figure. A missing value is the dash, never 0 (T-UI-007).
import { useTranslation } from 'react-i18next';

import { KpiValue } from '../../../components/KpiValue';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';
import { formatValue } from '../../../utils/format';
import { NUMBER_METRICS, resolveApps, type NumberOptions } from '../definition';

import { combinedState, useAppDashboards, type WidgetEnv } from './data';
import { WidgetEmpty, WidgetError, WidgetLoading } from './states';

export type ThresholdState = 'ok' | 'warn' | 'critical' | 'none';

/** The state of a value against the widget's thresholds (none: no value or no thresholds). */
export function thresholdState(
  value: number | null | undefined,
  options: Pick<NumberOptions, 'warn' | 'critical' | 'direction'>,
): ThresholdState {
  const warn = options.warn ?? null;
  const critical = options.critical ?? null;
  if (value === null || value === undefined || !Number.isFinite(value)) {
    return 'none';
  }
  if (warn === null && critical === null) {
    return 'none';
  }
  const bad = (threshold: number | null): boolean =>
    threshold !== null && (options.direction === 'below' ? value <= threshold : value >= threshold);
  if (bad(critical)) {
    return 'critical';
  }
  if (bad(warn)) {
    return 'warn';
  }
  return 'ok';
}

export interface NumberWidgetProps {
  readonly options: NumberOptions;
  readonly env: WidgetEnv;
}

export function NumberWidget({ options, env }: NumberWidgetProps) {
  const { t } = useTranslation(['common', 'dashboards']);
  const format = useFormat();
  const apps = resolveApps(options.app, env.variables);
  const queries = useAppDashboards(apps, env, null);
  if (apps.length === 0) {
    return <WidgetEmpty reason="noApp" />;
  }
  const state = combinedState(queries);
  if (state === 'loading') {
    return <WidgetLoading />;
  }
  if (state === 'error') {
    return (
      <WidgetError
        error={queries.find((query) => query.isError)?.error}
        onRetry={() => {
          for (const query of queries) {
            void query.refetch();
          }
        }}
      />
    );
  }
  const unit = NUMBER_METRICS[options.metric];
  const thresholds: string[] = [];
  if (options.warn !== null && options.warn !== undefined) {
    thresholds.push(
      t('dashboards:widget.number.warnAt', {
        value: formatValue(options.warn, unit, format.locale),
      }),
    );
  }
  if (options.critical !== null && options.critical !== undefined) {
    thresholds.push(
      t('dashboards:widget.number.criticalAt', {
        value: formatValue(options.critical, unit, format.locale),
      }),
    );
  }
  const single = apps.length === 1;
  return (
    <div
      className={`cdash-number${single ? '' : ' cdash-number--multi'}`}
      data-testid="cdash-widget-number"
    >
      {/* The thresholds first, on one muted line (audit A-10: at the bottom they were cut by the
          widget's height); the line is kept when empty, so the figures of a row of number
          widgets line up. */}
      <p className="cdash-muted cdash-number__thresholds">
        {thresholds.length === 0 ? '\u00a0' : thresholds.join(' · ')}
      </p>
      <ul className="cdash-number__list">
        {apps.map((appId, index) => {
          const value = queries[index]?.data?.data.tiles[options.metric] ?? null;
          const level = thresholdState(value, options);
          const name = env.appsById.get(appId)?.name;
          return (
            <li
              key={appId}
              className={`cdash-number__item cdash-number__item--${level}`}
              data-testid="cdash-number-item"
              data-state={level}
            >
              {single ? null : (
                <span className="cdash-number__app">
                  {name === undefined ? (
                    t('dashboards:widget.unknownApp', { id: appId })
                  ) : (
                    <SafeText value={name} />
                  )}
                </span>
              )}
              <span className="cdash-number__figure">
                <KpiValue
                  value={value}
                  unit={unit}
                  size={single ? 'large' : 'default'}
                  className="cdash-number__value"
                />
                {level === 'none' || level === 'ok' ? null : (
                  <span className={`cdash-number__state cdash-number__state--${level}`}>
                    {t(`dashboards:widget.number.state.${level}`)}
                  </span>
                )}
              </span>
            </li>
          );
        })}
      </ul>
    </div>
  );
}

// SPDX-License-Identifier: Apache-2.0
//
// The toolbar of the timeline tab (docs/15 §9.13 "타임라인 탭에 임계 경로 강조"): the colour legend
// of the step types this request has (colour is never the only carrier: every row also has its
// type badge, docs/15 §13) and the "Highlight the critical path" switch with its explanation in an
// info tooltip. It sits inside the tab panel, so the tab strip above stays one line at 1366 px.
import { useTranslation } from 'react-i18next';

import { InfoTip } from '../../components/InfoTip';
import { Switch } from '../../components/Switch';
import { stepTone, type WaterfallTone } from '../../components/waterfall';

import type { TransactionStep } from './data/transactionApi';

/** Legend order of the step tones (the transaction row itself is the first bar). */
const LEGEND_TONES = ['sql', 'dbc', 'http', 'method', 'async', 'error'] as const;
type LegendTone = (typeof LEGEND_TONES)[number];

/** The step tones present in the profile, in legend order (STACK and SUMMARY rows have no bar). */
export function presentTones(steps: readonly TransactionStep[]): LegendTone[] {
  const present = new Set<WaterfallTone>();
  for (const step of steps) {
    const type = step.type.toUpperCase();
    if (type !== 'STACK' && type !== 'SUMMARY') {
      present.add(stepTone(type));
    }
  }
  return LEGEND_TONES.filter((tone) => present.has(tone));
}

export interface TimelineToolbarProps {
  readonly steps: readonly TransactionStep[];
  readonly showCritical: boolean;
  readonly onShowCritical: (show: boolean) => void;
  /**
   * No step is selected: one muted line says how to open the step panel (the panel itself only
   * appears with a selection, so the timeline keeps the full width, round 4 review P3 3).
   */
  readonly hint?: boolean;
}

export function TimelineToolbar({
  steps,
  showCritical,
  onShowCritical,
  hint = false,
}: TimelineToolbarProps) {
  const { t } = useTranslation(['common', 'tx']);
  const tones = presentTones(steps);
  return (
    <div className="tx-timeline-bar" data-testid="transaction-timeline-toolbar">
      <ul
        className="tx-timeline-bar__legend"
        aria-label={t('tx:timeline.legend')}
        data-testid="transaction-timeline-legend"
      >
        {tones.map((tone) => (
          <li key={tone} data-tone={tone}>
            <span className={`tx-swatch tx-swatch--${tone}`} aria-hidden="true" />
            {t(`tx:stepType.${tone}`)}
          </li>
        ))}
      </ul>
      <span className="tx-timeline-bar__tools">
        {hint ? (
          <span className="tx-timeline-bar__hint" data-testid="transaction-step-hint">
            {t('tx:panel.emptyHint')}
          </span>
        ) : null}
        <Switch
          dense
          checked={showCritical}
          onChange={onShowCritical}
          label={t('tx:timeline.critical')}
          data-testid="transaction-critical-toggle"
        />
        <InfoTip label={t('tx:timeline.criticalAbout')}>{t('tx:timeline.criticalHint')}</InfoTip>
      </span>
    </div>
  );
}

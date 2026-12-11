// SPDX-License-Identifier: Apache-2.0
//
// The active equalizer of the live console (docs/15 §9.24, ADR-0011 C-329 (2)): one vertical bar
// per instance, stacked from the bottom in the four elapsed bands of the viewer's thresholds
// (C-225 (3): the longest band at the bottom, so a red base shows at a glance), the running count
// on top and a line at the 30-second running average. Bars are grouped by application (the group
// label in the application's colour). A click or Enter on a bar opens that instance's running
// transactions in a drawer. The colour never carries the meaning alone: each bar's name and its
// accessible name say the count, the bands and the state; the band legend names the ranges.
// Instance and application names are collected text (SafeText, InstanceName).
import { useTranslation } from 'react-i18next';

import type { Untrusted } from '../../api/untrusted';
import { InstanceName } from '../../components/InstanceName';
import { SafeText } from '../../components/SafeText';
import { normalizeStatus } from '../../components/StatusBadge';
import { useFormat } from '../../i18n/format';
import { bandLabel } from '../active/bands';
import { BANDS, type Band, type Thresholds } from '../active/model';

import { ACTIVE_OLD_AFTER_S, equalizerScale, type EqualizerBar } from './pulseModel';
import { STATUS_SHORT } from './status';

/** The stacking order from the bottom: the longest band first. */
const STACK: readonly Band[] = [3, 2, 1, 0];

export interface EqualizerProps {
  readonly bars: readonly EqualizerBar[];
  readonly thresholds: Thresholds;
  /** Application names and colour slots by id. */
  readonly apps: ReadonlyMap<number, { readonly name: Untrusted; readonly slot: number }>;
  /** Instance names by id (null: not known yet). */
  readonly instanceNames: ReadonlyMap<number, Untrusted>;
  readonly onOpen: (bar: EqualizerBar) => void;
}

export function Equalizer({ bars, thresholds, apps, instanceNames, onOpen }: EqualizerProps) {
  const { t } = useTranslation(['common', 'live']);
  const format = useFormat();
  const scale = equalizerScale(bars);
  const groups: { appId: number; bars: EqualizerBar[] }[] = [];
  for (const bar of bars) {
    const last = groups[groups.length - 1];
    if (last?.appId === bar.appId) {
      last.bars.push(bar);
    } else {
      groups.push({ appId: bar.appId, bars: [bar] });
    }
  }
  return (
    <div className="live-eq" data-testid="live-equalizer" data-scale={scale}>
      <div className="live-eq__axis" aria-hidden="true">
        <span>{format.number(scale)}</span>
        <span>{format.number(scale / 2)}</span>
        <span>0</span>
      </div>
      <ul className="live-eq__groups" aria-label={t('live:equalizer.label')}>
        {groups.map((group) => {
          const app = apps.get(group.appId);
          return (
            <li
              key={group.appId}
              className={`live-eq__group live-app--${String(app?.slot ?? 0)}`}
              data-testid={`live-eq-app-${String(group.appId)}`}
            >
              <ul className="live-eq__bars" aria-labelledby={`live-eq-name-${String(group.appId)}`}>
                {group.bars.map((bar) => (
                  <EqualizerColumn
                    key={bar.instanceId}
                    bar={bar}
                    scale={scale}
                    thresholds={thresholds}
                    names={instanceNames}
                    onOpen={onOpen}
                  />
                ))}
              </ul>
              <span id={`live-eq-name-${String(group.appId)}`} className="live-eq__app">
                {app === undefined ? String(group.appId) : <SafeText value={app.name} />}
              </span>
            </li>
          );
        })}
      </ul>
    </div>
  );
}

function EqualizerColumn({
  bar,
  scale,
  thresholds,
  names,
  onOpen,
}: {
  readonly bar: EqualizerBar;
  readonly scale: number;
  readonly thresholds: Thresholds;
  readonly names: ReadonlyMap<number, Untrusted>;
  readonly onOpen: (bar: EqualizerBar) => void;
}) {
  const name = names.get(bar.instanceId) ?? null;
  const { t } = useTranslation(['common', 'live']);
  const { t: ta } = useTranslation(['common', 'active']);
  const format = useFormat();
  const status = normalizeStatus(bar.state);
  const old = bar.ageSeconds !== null && bar.ageSeconds > ACTIVE_OLD_AFTER_S;
  const id = String(bar.instanceId);
  const bandText = BANDS.map(
    (band) => `${bandLabel(band, thresholds, ta, format)} ${format.number(bar.bands[band])}`,
  ).join(', ');
  const label = t('live:equalizer.barLabel', {
    count: bar.count,
    bands: bandText,
    average: bar.average === null ? '-' : format.number(bar.average, 1),
  });
  return (
    <li
      className="live-eq__col"
      data-testid={`live-eq-bar-${id}`}
      data-count={bar.unknown ? 'unknown' : bar.count}
      data-buckets={bar.bands.join(',')}
      data-approx={String(bar.approximate)}
      data-state={status}
      data-old={String(old)}
    >
      <button
        type="button"
        className={`live-eq__button${old ? ' live-eq__button--old' : ''}`}
        onClick={() => {
          onOpen(bar);
        }}
        title={t('live:equalizer.open')}
        data-testid={`live-eq-open-${id}`}
      >
        <span className="visually-hidden">
          {name === null ? (
            ta('active:bars.unnamed', { id: bar.instanceId })
          ) : (
            <InstanceName name={name} peek={false} />
          )}
          {' · '}
          {bar.unknown ? t('live:equalizer.unknown') : label}
          {status === 'UP' ? '' : ` · ${t(STATUS_SHORT[status])}`}
        </span>
        <span className="live-eq__count" aria-hidden="true" data-testid={`live-eq-count-${id}`}>
          {bar.unknown ? '-' : format.number(bar.count)}
          {bar.approximate ? '~' : ''}
        </span>
        <span className="live-eq__track" aria-hidden="true">
          {STACK.map((band) =>
            bar.bands[band] > 0 ? (
              <span
                key={band}
                className={`live-eq__seg active-swatch--band-${String(band)}`}
                style={{ height: `${String((bar.bands[band] / scale) * 100)}%` }}
              />
            ) : null,
          )}
          {bar.average === null ? null : (
            <span
              className="live-eq__avg"
              style={{ bottom: `${String(Math.min(100, (bar.average / scale) * 100))}%` }}
              data-testid={`live-eq-avg-${id}`}
            />
          )}
        </span>
        <span className="live-eq__name" aria-hidden="true">
          {status === 'UP' ? null : (
            <span className={`live-eq__state live-eq__state--${status.toLowerCase()}`}>
              {t(STATUS_SHORT[status])}
            </span>
          )}
          {name === null ? (
            ta('active:bars.unnamed', { id: bar.instanceId })
          ) : (
            <InstanceName name={name} />
          )}
        </span>
      </button>
    </li>
  );
}

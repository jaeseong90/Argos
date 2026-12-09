// SPDX-License-Identifier: Apache-2.0
//
// The port panel of a switch (docs/25 §3.2, ADR-0011 C-322): its interfaces on a faceplate-like
// grid (model/ports.ts: ifIndex order, odd positions on top, groups of columns, at most 96 cells
// and "+n"), each cell coloured and marked by state (up, down, admin down, not monitored; never
// colour alone) and numbered by position. A cell of a monitored interface opens its screen; the
// interface name shows under the panel while a cell is hovered or focused (SafeText: ifName is
// a device string, SEC-124, never a title attribute).
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import type { Untrusted } from '../../api/untrusted';
import { SafeText } from '../../components/SafeText';
import { interfacePath } from '../network/paths';

import { GROUP_COLUMNS, portGlyph, portPanel, type PortInput, type PortState } from './model/ports';

export interface PortPanelPort extends PortInput {
  readonly name: Untrusted | null;
}

export interface PortPanelProps {
  readonly ports: readonly PortPanelPort[];
  readonly 'data-testid'?: string;
}

const STATES: readonly PortState[] = [
  'up',
  'down',
  'admin_down',
  'degraded',
  'unmonitored',
  'unknown',
];

function cellClass(state: PortState): string {
  return `port-cell port-cell--${state}`;
}

function slotClass(group: number, column: number): string {
  return group > 0 && column % GROUP_COLUMNS === 0
    ? 'port-panel__slot port-panel__slot--group'
    : 'port-panel__slot';
}

function cellKey(port: PortPanelPort): string {
  return `${String(port.ifIndex)}-${port.entityId ?? ''}`;
}

export function PortPanel({ ports, 'data-testid': testId = 'port-panel' }: PortPanelProps) {
  const { t } = useTranslation(['common', 'topology']);
  const panel = portPanel(ports);
  const [shown, setShown] = useState<PortPanelPort | null>(null);
  return (
    <div className="port-panel" data-testid={testId}>
      <div
        className="port-panel__face"
        role="list"
        aria-label={t('topology:ports.label')}
        style={{ gridTemplateColumns: `repeat(${String(Math.max(1, panel.columns))}, 26px)` }}
      >
        {panel.cells.map((cell) => {
          const stateWord = t(`topology:ports.state.${cell.state}`);
          const content = (
            <>
              <span className="port-panel__glyph" aria-hidden="true">
                {portGlyph(cell.state)}
              </span>
              <span className="port-panel__num">{cell.position}</span>
            </>
          );
          const label = t('topology:ports.cell', { position: cell.position, state: stateWord });
          const show = (): void => {
            setShown(cell.port);
          };
          return (
            <span
              key={cellKey(cell.port)}
              role="listitem"
              className={slotClass(cell.group, cell.column)}
              style={{ gridRow: cell.row + 1, gridColumn: cell.column + 1 }}
            >
              {cell.port.entityId !== null && cell.port.monitored ? (
                <Link
                  to={interfacePath(cell.port.entityId)}
                  className={cellClass(cell.state)}
                  aria-label={label}
                  data-testid="port-cell"
                  data-state={cell.state}
                  data-if-index={cell.port.ifIndex}
                  onMouseEnter={show}
                  onFocus={show}
                >
                  {content}
                </Link>
              ) : (
                <button
                  type="button"
                  className={cellClass(cell.state)}
                  aria-label={label}
                  data-testid="port-cell"
                  data-state={cell.state}
                  data-if-index={cell.port.ifIndex}
                  onMouseEnter={show}
                  onFocus={show}
                  onClick={show}
                >
                  {content}
                </button>
              )}
            </span>
          );
        })}
      </div>
      {panel.overflow > 0 ? (
        <span className="port-panel__more" data-testid="port-panel-more">
          {t('topology:ports.more', { count: panel.overflow })}
        </span>
      ) : null}
      <div className="port-panel__info" aria-live="polite">
        {shown === null ? (
          <span className="port-panel__hint">{t('topology:ports.hint')}</span>
        ) : (
          <>
            <span className="port-panel__info-index">
              {t('topology:ports.ifIndex', { index: shown.ifIndex })}
            </span>{' '}
            <SafeText value={shown.name} />
          </>
        )}
      </div>
      <ul className="port-panel__legend" aria-label={t('topology:ports.legend')}>
        {STATES.filter((s) => panel.counts[s] > 0).map((s) => (
          <li key={s} className={`port-legend port-legend--${s}`}>
            <span className={`port-cell port-cell--${s} port-cell--swatch`} aria-hidden="true">
              {portGlyph(s)}
            </span>
            {t(`topology:ports.state.${s}`)} {panel.counts[s]}
          </li>
        ))}
      </ul>
    </div>
  );
}

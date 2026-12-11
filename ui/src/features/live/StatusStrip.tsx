// SPDX-License-Identifier: Apache-2.0
//
// The status strip of the live console (docs/15 §9.24, ADR-0011 C-329 (2)): one entry per chosen
// application, worst first (DOWN, suspected down, warning, busy, up), each with its console colour,
// name (to its dashboard), one chip per instance worst first (at most 16, then "+N") and its firing
// alerts. Instance states come from the newest pulse window; firing counts from the overview. The
// state is said in text next to the colour (chip titles and hidden text), never by colour alone.
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import type { PulseApp } from '../../api/live';
import type { Untrusted } from '../../api/untrusted';
import { InstanceName } from '../../components/InstanceName';
import { SafeText } from '../../components/SafeText';
import { normalizeStatus } from '../../components/StatusBadge';
import { useFormat } from '../../i18n/format';

import { stateRank } from './pulseModel';
import { STATUS_SHORT } from './status';

/** Instance chips per application before "+N". */
export const STRIP_CHIPS = 16;

export interface StripApp {
  readonly appId: number;
  readonly slot: number;
  readonly name: Untrusted | null;
  /** The application's row of the newest window (undefined: none yet). */
  readonly pulse: PulseApp | undefined;
  readonly firing: { readonly critical: number; readonly warn: number } | null;
  readonly href: string;
}

export interface StatusStripProps {
  readonly apps: readonly StripApp[];
  readonly instanceNames: ReadonlyMap<number, Untrusted>;
}

function worstRank(app: StripApp): number {
  const ranks = (app.pulse?.instances ?? []).map((row) => stateRank(row.state));
  return ranks.length === 0 ? Number.MAX_SAFE_INTEGER : Math.min(...ranks);
}

/** The strip order: worst instance state first, then more firing alerts, then console order. */
export function stripOrder(apps: readonly StripApp[]): StripApp[] {
  return [...apps].sort((a, b) => {
    const rank = worstRank(a) - worstRank(b);
    if (rank !== 0) {
      return rank;
    }
    const firing =
      (b.firing?.critical ?? 0) * 1000 +
      (b.firing?.warn ?? 0) -
      ((a.firing?.critical ?? 0) * 1000 + (a.firing?.warn ?? 0));
    return firing !== 0 ? firing : a.slot - b.slot;
  });
}

export function StatusStrip({ apps, instanceNames }: StatusStripProps) {
  const { t } = useTranslation(['common', 'live']);
  const format = useFormat();
  return (
    <ul className="live-strip" aria-label={t('live:strip.label')} data-testid="live-strip">
      {stripOrder(apps).map((app) => {
        const instances = [...(app.pulse?.instances ?? [])].sort(
          (a, b) => stateRank(a.state) - stateRank(b.state) || a.instance_id - b.instance_id,
        );
        const shown = instances.slice(0, STRIP_CHIPS);
        const more = instances.length - shown.length;
        const critical = app.firing?.critical ?? 0;
        const warn = app.firing?.warn ?? 0;
        return (
          <li
            key={app.appId}
            className={`live-strip__app live-app--${String(app.slot)}`}
            data-testid={`live-strip-${String(app.appId)}`}
            data-worst={instances[0] === undefined ? 'NONE' : normalizeStatus(instances[0].state)}
          >
            <span className="live-swatch" aria-hidden="true" />
            <Link
              to={app.href}
              className="live-strip__name"
              data-testid={`live-strip-link-${String(app.appId)}`}
            >
              {app.name === null ? String(app.appId) : <SafeText value={app.name} />}
            </Link>
            <span
              className="live-strip__chips"
              data-testid={`live-strip-chips-${String(app.appId)}`}
            >
              {shown.length === 0 ? (
                <span className="live-strip__none">{t('live:strip.noInstances')}</span>
              ) : (
                shown.map((row) => {
                  const status = normalizeStatus(row.state);
                  const name = instanceNames.get(row.instance_id);
                  return (
                    <span
                      key={row.instance_id}
                      className={`live-chip live-chip--${status.toLowerCase()}`}
                      title={t(STATUS_SHORT[status])}
                      data-state={status}
                      data-testid={`live-chip-${String(row.instance_id)}`}
                    >
                      <span className="visually-hidden">
                        {name === undefined ? (
                          String(row.instance_id)
                        ) : (
                          <InstanceName name={name} />
                        )}{' '}
                        {t(STATUS_SHORT[status])}
                      </span>
                    </span>
                  );
                })
              )}
              {more > 0 ? (
                <span className="live-strip__more">{t('live:strip.more', { count: more })}</span>
              ) : null}
            </span>
            {critical + warn > 0 ? (
              <span
                className={`live-strip__firing live-strip__firing--${critical > 0 ? 'critical' : 'warn'}`}
                data-testid={`live-strip-firing-${String(app.appId)}`}
              >
                {t('live:strip.firing', { count: critical + warn })}
              </span>
            ) : null}
            <span className="live-strip__tps" data-testid={`live-strip-tps-${String(app.appId)}`}>
              {app.pulse?.tps === null || app.pulse === undefined
                ? null
                : t('live:strip.tps', { value: format.number(app.pulse.tps, 1) })}
            </span>
          </li>
        );
      })}
    </ul>
  );
}

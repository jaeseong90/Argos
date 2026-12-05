// SPDX-License-Identifier: Apache-2.0
//
// Tile view of the overview (docs/15 §9.13 "타일 보기", ADR-0010 C-264 (1), 05 §2.10 "카드/표
// 전환"): the same rows in the same order (abnormal applications pinned first) as tiles with every
// required item of 05 §2.10: the status pill (worst instance), firing alerts by severity, name and
// environment, TPS, p95, error rate and active of the last 5 minutes with the one-hour trends (TPS
// as the large area, p95 and error rate under their values), instances up/total, running batches
// and the last deploy. A DOWN, WARN or STALE tile takes the faint tone of its status (docs/15
// §13.1 "상태 강조"; no coloured edge). A tile is one link to the application's dashboard with the
// global keys carried (time range included). The cells keep the testids and `data-value`s of the
// table cells (cells.tsx), so tests compare a tile with the API answer the same way as a row.
// Round 3 (ADR-0010 C-271, docs/15 §13.1): only a critical tile (DOWN, or a critical alert firing)
// takes a faint tint of the down status, with no stripe; WARN and STALE tiles keep the white face
// and say it with the status pill. Round 4: in the dark theme a critical tile keeps the neutral
// face (ten tinted tiles read as a wall of red) and shows its state on the border and the pill. Every tile
// has the same fixed rows (status with the firing badge at its right end, the name on a line of its
// own, four equal value columns, TPS trend, footer), so the values of neighbouring tiles line up.
// Design round 5 (audit A-01, ADR-0010 C-283): the name is the tile's identity and owns its line
// (the badges had cut it to "pa…"); the firing alerts are one badge like the dashboard header's
// (the most severe: "Critical 2", both counts for assistive technology and in the tooltip); the
// "N not up" reason shows only when some instances are up (a partial outage); values show the
// number bold and the unit small, like the key figures.
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import type { OverviewApp } from '../../api/overview';
import { splitFigure } from '../../components/KpiValue';
import { SafeText } from '../../components/SafeText';
import { normalizeStatus, STATUS_LABEL_KEYS } from '../../components/StatusBadge';
import { useFormattedValue } from '../../components/ValueText';

import { cellTestId, DeployCell, InstancesCell, NumberCell, numberOf, rawValue } from './cells';
import { finite, firingCounts } from './model';
import type { SortedRow } from './sortOverview';
import { Sparkline } from './Sparkline';
import { StatusPill, statusTone } from './StatusPill';

export interface OverviewCardsProps {
  readonly rows: readonly SortedRow[];
  readonly hrefOf: (appId: number) => string;
  readonly now: number;
}

export function OverviewCards({ rows, hrefOf, now }: OverviewCardsProps) {
  const { t } = useTranslation(['common', 'overview']);
  return (
    <ul
      className="overview-cards"
      data-testid="overview-cards"
      aria-label={t('overview:table.caption')}
    >
      {rows.map(({ app, pinned }) => (
        <li key={String(app.app_id)} className="overview-cards__item">
          <OverviewTile app={app} pinned={pinned} href={hrefOf(app.app_id)} now={now} />
        </li>
      ))}
    </ul>
  );
}

interface OverviewTileProps {
  readonly app: OverviewApp;
  readonly pinned: boolean;
  readonly href: string;
  readonly now: number;
}

function OverviewTile({ app, pinned, href, now }: OverviewTileProps) {
  const { t } = useTranslation(['common', 'overview']);
  const id = String(app.app_id);
  const status = normalizeStatus(app.status);
  const tone = statusTone(app.status);
  const up = finite(app.instances.up) ?? 0;
  const total = finite(app.instances.total) ?? 0;
  // The reason a DOWN or STALE tile can state from the answer itself: instances that are not up
  // (DOWN or STALE ones; instances.up counts UP and WARN, docs/14 §4.2). Nothing is guessed. Only
  // a partial outage says it: with every instance down the status says it all (and the footer's
  // "Instances 0/4" in the down colour).
  const notUp = status !== 'UP' && total > up && up > 0 ? total - up : 0;
  // The faint tint is for the critical cases only: a DOWN application or a critical alert firing.
  const critical = status === 'DOWN' || (firingCounts(app.firing)?.critical ?? 0) > 0;
  return (
    <Link
      to={href}
      className={`overview-card overview-card--${status.toLowerCase()}${critical ? ' overview-card--critical' : ''}${pinned ? ' overview-card--pinned' : ''}`}
      data-testid={`overview-card-${id}`}
      data-app-id={id}
      data-pinned={pinned ? 'true' : 'false'}
      data-status={status}
    >
      <span className="overview-card__head">
        <span data-testid={cellTestId('status', app.app_id)} data-value={app.status}>
          <StatusPill
            tone={tone}
            label={t(STATUS_LABEL_KEYS[status])}
            reason={notUp > 0 ? t('overview:tile.notUp', { count: notUp }) : undefined}
            data-testid={`overview-status-${id}`}
          />
        </span>
        <TileFiring app={app} />
      </span>
      <span className="overview-card__title">
        <SafeText value={app.name} className="overview-card__name" />
        <span className="overview-card__env">
          <SafeText value={app.env} className="overview-card__env-name" />
          {app.group === null ? null : (
            <SafeText value={app.group} className="overview-card__group" />
          )}
        </span>
      </span>
      <dl className="overview-card__values">
        <div className="overview-card__value">
          <dt>{t('overview:table.tps')}</dt>
          <dd>
            <TileNumber app={app} field="tps" />
          </dd>
        </div>
        <div className="overview-card__value">
          <dt>{t('overview:table.p95')}</dt>
          <dd>
            <TileNumber app={app} field="p95" />
            <Sparkline
              variant="fill"
              height={12}
              values={app.sparkline.p95}
              unit="ms"
              label={t('overview:spark.p95')}
              className="overview-card__mini"
              data-testid={`overview-spark-p95-${id}`}
            />
          </dd>
        </div>
        <div className="overview-card__value">
          <dt>{t('overview:table.errorRate')}</dt>
          <dd>
            <TileNumber app={app} field="error-rate" />
            <Sparkline
              variant="fill"
              height={12}
              values={app.sparkline.err}
              unit="ratio"
              label={t('overview:spark.err')}
              className="overview-card__mini"
              data-testid={`overview-spark-err-${id}`}
            />
          </dd>
        </div>
        <div className="overview-card__value">
          <dt>{t('overview:table.active')}</dt>
          <dd>
            <TileNumber app={app} field="active" />
          </dd>
        </div>
      </dl>
      <span className="overview-card__trend">
        <span className="overview-card__trend-label" aria-hidden="true">
          {t('overview:tile.trend')}
        </span>
        <Sparkline
          className="overview-card__trend-chart"
          variant="area"
          height={32}
          values={app.sparkline.tps}
          unit="rate"
          label={t('overview:spark.tps')}
          data-testid={`overview-spark-tps-${id}`}
        />
      </span>
      <span className="overview-card__foot">
        <span className="overview-card__instances">
          {t('overview:tile.instances')} <InstancesCell app={app} />
        </span>
        <TileBatches app={app} />
        <DeployCell app={app} now={now} variant="tile" />
      </span>
    </Link>
  );
}

/**
 * A value of a tile: the cell contract of NumberCell (testid, raw `data-value`) with the number
 * bold and the unit small and muted ("182.4" + "/s"), so four values side by side stay apart
 * (audit A-01). A missing value is the muted dash.
 */
function TileNumber({
  app,
  field,
}: {
  readonly app: OverviewApp;
  readonly field: 'tps' | 'p95' | 'error-rate' | 'active';
}) {
  const { t } = useTranslation();
  const { value, unit } = numberOf(app, field);
  const formatted = useFormattedValue(value, unit);
  const missing = formatted.reason !== 'none';
  const parts = missing ? { number: formatted.text, unit: '' } : splitFigure(formatted.text);
  const classes = ['overview-card__number'];
  if (missing) {
    classes.push('value-text--missing');
  } else if (field === 'error-rate' && value !== null && value > 0) {
    classes.push('overview-value--error');
  }
  return (
    <span
      className={classes.join(' ')}
      data-testid={cellTestId(field, app.app_id)}
      data-value={rawValue(value)}
      data-missing={missing ? formatted.reason : undefined}
      title={formatted.reason === 'noData' ? t('component.missing.noData') : undefined}
    >
      {parts.number}
      {parts.unit === '' ? null : <span className="overview-card__unit">{parts.unit}</span>}
    </span>
  );
}

/**
 * Firing alerts of a tile (05 §2.10 "발화 중 알림(심각도별)") as one badge like the dashboard
 * header's: the most severe count ("Critical 2", else "Warning 1"); both counts are the text for
 * assistive technology and the tooltip (translated counts, no collected data). The cell contract
 * of the table's FiringCell stays: `data-state` unavailable | none | firing, the total in
 * `data-value` (null when the server sends none, never 0: T-UI-007, C-212 (2)) and the counts in
 * `data-critical` / `data-warn`.
 */
function TileFiring({ app }: { readonly app: OverviewApp }) {
  const { t } = useTranslation(['common', 'overview']);
  const counts = firingCounts(app.firing);
  const testId = cellTestId('firing', app.app_id);
  if (counts === null) {
    const text = t('overview:firing.notAvailable');
    return (
      <span
        className="overview-card__firing overview-card__firing--unavailable"
        title={text}
        data-testid={testId}
        data-state="unavailable"
        data-value="null"
      >
        <span aria-hidden="true">{t('overview:firing.notAvailableShort')}</span>
        <span className="visually-hidden">{text}</span>
      </span>
    );
  }
  const total = counts.critical + counts.warn;
  const parts = [
    counts.critical > 0 ? t('overview:firing.critical', { count: counts.critical }) : null,
    counts.warn > 0 ? t('overview:firing.warn', { count: counts.warn }) : null,
  ].filter((part): part is string => part !== null);
  const description = parts.join(', ');
  return (
    <span
      className="overview-card__firing"
      title={total > 0 ? description : undefined}
      data-testid={testId}
      data-state={total > 0 ? 'firing' : 'none'}
      data-value={String(total)}
      data-critical={counts.critical}
      data-warn={counts.warn}
    >
      {total === 0 ? (
        <span className="visually-hidden">{t('overview:firing.none')}</span>
      ) : (
        <>
          <span aria-hidden="true">
            <StatusPill
              tone={counts.critical > 0 ? 'down' : 'warn'}
              className="overview-card__badge"
              label={
                counts.critical > 0
                  ? t('overview:tile.critical', { count: counts.critical })
                  : t('overview:tile.warn', { count: counts.warn })
              }
            />
          </span>
          <span className="visually-hidden">{description}</span>
        </>
      )}
    </span>
  );
}

/**
 * Running batches of a tile: a chip when batches run; otherwise the value (0 or the dash) stays
 * readable by assistive technology only, so the tile does not repeat a zero on every application.
 */
function TileBatches({ app }: { readonly app: OverviewApp }) {
  const { t } = useTranslation(['common', 'overview']);
  const count = finite(app.batch_running);
  const running = count !== null && count > 0;
  return (
    <span className={running ? 'overview-card__batches' : 'visually-hidden'}>
      {t('overview:tile.batches')} <NumberCell app={app} field="batches" />
    </span>
  );
}

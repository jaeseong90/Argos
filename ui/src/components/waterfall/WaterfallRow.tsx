// SPDX-License-Identifier: Apache-2.0
//
// One row of a waterfall (docs/15 §8.4, DSN-15-11): [indent + type icon + name (SafeText slot)] |
// [track with the bar at left = start / total %, width = elapsed / total %, at least 2 px]. Bars
// take the colour of their tone (step tokens of docs/15 §13); ASYNC is dashed. Optional grey
// segments mark time inside the bar that no child accounts for (self time, docs/15 §8.3) or the
// network/wait part of a call (D-05, trace view); optional markers put an icon at an offset (a STACK
// capture, docs/15 §8.5, or an ERROR record of a run of point events). A row of variant `marker`
// draws only the icon at its start (a STACK step, or a run of STACK / ERROR records);
// a row of variant `none` leaves the track empty (no bar, segment or marker): a row that is not an
// interval on the time axis, such as a SUMMARY step of summary mode (ADR-0010 C-141: start 0,
// elapsed = the total of the summarized steps), shows its values in the label column only.
//
// The trace view colours its bars per application (`colorToken`, a series token in order of first
// appearance) instead of per step type, draws a caller's HTTP step and an external call as an
// outlined bar in that colour (`appearance: 'outline'`), and dims the bars off the critical path
// (`emphasis: 'muted'`) so the path stands out.
//
// The row renders two grid cells for VirtualRows' row element (role=row). Positions are React style
// properties, which React applies through the CSSOM and CSP style-src allows (docs/16 §9.9). Names
// and collected values must arrive as <SafeText> in `name` / `trailing` (SEC-60).
import { CameraOutlined, CloseCircleOutlined } from '@ant-design/icons';
import type { CSSProperties, ReactNode } from 'react';

import type { ColorToken } from '../../styles/tokens';

import { barGeometry, MIN_BAR_WIDTH_PX } from './scale';
import { isDashedTone, type WaterfallTone } from './tones';

import './waterfall.css';

/** Indent per tree level in px. */
export const WATERFALL_INDENT_PX = 14;

/** A grey part of the track: self time (`self`) or network and waiting time (`wait`, D-05). */
export interface WaterfallSegment {
  readonly startMs: number;
  readonly elapsedMs: number;
  readonly kind: 'self' | 'wait';
}

/** The icon of a marker: a STACK capture (camera) or an ERROR record (cross, error colour). */
export type WaterfallMarkerKind = 'stack' | 'error';

/** An icon at an offset on the track (a STACK capture, docs/15 §8.4 "STACK 아이콘", or an ERROR). */
export interface WaterfallMarker {
  readonly offsetMs: number;
  readonly kind: WaterfallMarkerKind;
  /** Accessible name of the icon (translated by the caller). */
  readonly label: string;
}

export interface WaterfallRowProps {
  /** Tree depth (0 = top level); the label column indents by WATERFALL_INDENT_PX per level. */
  readonly depth: number;
  /** The row's name, a <SafeText> for collected strings. */
  readonly name: ReactNode;
  /** Type icon or short type label before the name. */
  readonly icon?: ReactNode;
  /** Content after the name in the label column (elapsed time, counts, badges). */
  readonly trailing?: ReactNode;
  readonly startMs: number;
  readonly elapsedMs: number;
  /** Length of the whole scale (timelineTotal), the same for every row of the list. */
  readonly totalMs: number;
  readonly tone: WaterfallTone;
  /** Dashed outline; default: the tone's style (ASYNC). */
  readonly dashed?: boolean;
  /**
   * `marker`: no bar, an icon at the start (STACK steps). `none`: an empty track, the row is not
   * an interval of the time axis (SUMMARY steps); segments and markers are not drawn. Default `bar`.
   */
  readonly variant?: 'bar' | 'marker' | 'none';
  /** Accessible name of the marker icon of a `marker` row. */
  readonly markerLabel?: string;
  /** Icon of a `marker` row; default `stack`. */
  readonly markerKind?: WaterfallMarkerKind;
  readonly segments?: readonly WaterfallSegment[];
  readonly markers?: readonly WaterfallMarker[];
  /**
   * `critical`: bold outline (trace critical path, docs/15 §9.5); `muted`: dimmed, a bar off the
   * highlighted path.
   */
  readonly emphasis?: 'critical' | 'muted';
  /**
   * Colour of the bar as a design token, instead of the tone's (the trace colours bars per
   * application). The tone still names the row type (`data-tone`).
   */
  readonly colorToken?: ColorToken;
  /** `outline`: a light face with a 2px border in the bar colour (a call, not a transaction). */
  readonly appearance?: 'solid' | 'outline';
  /** The row failed (red outline in addition to the tone). */
  readonly error?: boolean;
  readonly 'data-testid'?: string;
}

function placed(startMs: number, elapsedMs: number, totalMs: number): CSSProperties {
  const geometry = barGeometry(startMs, elapsedMs, totalMs);
  return {
    left: `${String(geometry.leftPct)}%`,
    width: `${String(geometry.widthPct)}%`,
  };
}

/** Position, minimum width and the optional colour (a custom property read by waterfall.css). */
function barStyle(leftPct: number, widthPct: number, colorToken: ColorToken | undefined) {
  const style: CSSProperties & { '--waterfall-bar-color'?: string } = {
    left: `${String(leftPct)}%`,
    width: `${String(widthPct)}%`,
    minWidth: `${String(MIN_BAR_WIDTH_PX)}px`,
  };
  if (colorToken !== undefined) {
    style['--waterfall-bar-color'] = `var(--${colorToken})`;
  }
  return style;
}

/**
 * The label cell's indent and its tree guides: one thin vertical line per ancestor level, drawn in
 * the indent (waterfall.css `--waterfall-guides`), so nested rows read as children of the row
 * above them (round 3 review P3 4).
 */
function labelStyle(depth: number): CSSProperties & { '--waterfall-guides'?: string } {
  const levels = Math.max(0, depth);
  return {
    paddingLeft: `${String(4 + levels * WATERFALL_INDENT_PX)}px`,
    '--waterfall-guides': `${String(levels * WATERFALL_INDENT_PX)}px`,
  };
}

function MarkerIcon({
  kind,
  label,
}: {
  readonly kind: WaterfallMarkerKind;
  readonly label: string;
}) {
  return (
    <span className={`waterfall-icon waterfall-icon--${kind}`} role="img" aria-label={label}>
      {kind === 'error' ? (
        <CloseCircleOutlined aria-hidden="true" />
      ) : (
        <CameraOutlined aria-hidden="true" />
      )}
    </span>
  );
}

/** The two cells of a waterfall row (label, track). */
export function WaterfallRow({
  depth,
  name,
  icon,
  trailing,
  startMs,
  elapsedMs,
  totalMs,
  tone,
  dashed,
  variant = 'bar',
  markerLabel,
  markerKind = 'stack',
  segments = [],
  markers = [],
  emphasis,
  colorToken,
  appearance = 'solid',
  error = false,
  'data-testid': testId = 'waterfall-row',
}: WaterfallRowProps) {
  const geometry = barGeometry(startMs, elapsedMs, totalMs);
  const barClasses = ['waterfall-bar', `waterfall-bar--${tone}`];
  if (dashed ?? isDashedTone(tone)) {
    barClasses.push('waterfall-bar--dashed');
  }
  if (colorToken !== undefined) {
    barClasses.push('waterfall-bar--custom');
  }
  if (appearance === 'outline') {
    barClasses.push('waterfall-bar--outline');
  }
  if (emphasis === 'critical') {
    barClasses.push('waterfall-bar--critical');
  } else if (emphasis === 'muted') {
    barClasses.push('waterfall-bar--muted');
  }
  if (error) {
    barClasses.push('waterfall-bar--failed');
  }
  if (geometry.clipped) {
    barClasses.push('waterfall-bar--clipped');
  }
  const track =
    variant === 'none' ? null : (
      <>
        {variant === 'marker' ? (
          <span
            className="waterfall-marker waterfall-marker--row"
            style={{ left: `${String(geometry.leftPct)}%` }}
            data-testid="waterfall-marker"
            data-kind={markerKind}
          >
            <MarkerIcon kind={markerKind} label={markerLabel ?? ''} />
          </span>
        ) : (
          <span
            className={barClasses.join(' ')}
            style={barStyle(geometry.leftPct, geometry.widthPct, colorToken)}
            data-testid="waterfall-bar"
            data-tone={tone}
            data-color={colorToken}
            data-clipped={geometry.clipped ? 'true' : undefined}
          />
        )}
        {segments.map((segment) => (
          <span
            key={`${segment.kind}:${String(segment.startMs)}:${String(segment.elapsedMs)}`}
            className={`waterfall-segment waterfall-segment--${segment.kind}`}
            style={placed(segment.startMs, segment.elapsedMs, totalMs)}
            data-testid="waterfall-segment"
            data-kind={segment.kind}
          />
        ))}
        {markers.map((marker) => (
          <span
            key={`${marker.kind}:${String(marker.offsetMs)}`}
            className="waterfall-marker"
            style={{ left: `${String(barGeometry(marker.offsetMs, 0, totalMs).leftPct)}%` }}
            data-testid="waterfall-marker"
            data-kind={marker.kind}
          >
            <MarkerIcon kind={marker.kind} label={marker.label} />
          </span>
        ))}
      </>
    );
  return (
    <div
      className="waterfall-row"
      data-testid={testId}
      data-depth={depth}
      data-tone={tone}
      data-variant={variant}
    >
      <div
        role="gridcell"
        className={`waterfall-row__label${depth > 0 ? ' waterfall-row__label--nested' : ''}`}
        style={labelStyle(depth)}
      >
        {icon === undefined ? null : <span className="waterfall-row__type">{icon}</span>}
        <span className="waterfall-row__name">{name}</span>
        {trailing === undefined ? null : (
          <span className="waterfall-row__trailing">{trailing}</span>
        )}
      </div>
      <div role="gridcell" className="waterfall-row__track">
        {track}
      </div>
    </div>
  );
}

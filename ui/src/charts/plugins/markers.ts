// SPDX-License-Identifier: Apache-2.0
//
// uPlot plugin `markers` (docs/15 §6.1, §13.1): event markers drawn subtly on the canvas plus a DOM
// marker that TimeSeriesChart renders over the plot (shape or tick, "+N" group badge, tooltip,
// data-testid chart-marker). On a full chart alert transitions and other state changes are a
// faint band, deploys, restarts and configuration changes a light dashed line; on a quiet chart
// every marker is a faint thin line; the `alert=` marker is a solid line on both. After each draw
// the plugin groups the markers that would overlap (chartModel.groupMarkers) and reports the
// layout.
import type uPlot from 'uplot';

import { groupMarkers, isBandMarker, type ChartMarker, type MarkerGroup } from '../chartModel';

export interface MarkersPluginOptions {
  readonly getMarkers: () => readonly ChartMarker[];
  /** Event id of the `alert=` deep-link key: that marker leads its group and is emphasised. */
  readonly getEmphasizedId: () => string | null | undefined;
  /** A quiet chart (TimeSeriesChart markerStyle 'quiet'): faint thin lines, no bands. */
  readonly isQuiet?: () => boolean;
  /** Line colour of a marker (severity colour for alert transitions). */
  readonly colorOf: (marker: ChartMarker) => string;
  readonly onLayout: (groups: MarkerGroup[]) => void;
}

/** Half width (CSS px) and opacity of the band of an alert transition: there, not shouting. */
const BAND_HALF = 3;
const BAND_ALPHA = 0.14;
/** Opacity of the dashed line of a deploy, restart or configuration change. */
const LINE_ALPHA = 0.5;
/** Opacity of a marker line on a quiet chart (no glyph, no band). */
const QUIET_ALPHA = 0.25;

/** Width of the plotting area in CSS px. */
export function plotWidth(u: uPlot): number {
  const ratio = typeof devicePixelRatio === 'number' && devicePixelRatio > 0 ? devicePixelRatio : 1;
  return u.bbox.width / ratio;
}

export function markersPlugin(options: MarkersPluginOptions): uPlot.Plugin {
  return {
    hooks: {
      draw: (u: uPlot) => {
        const groups = groupMarkers(
          options.getMarkers(),
          (ts) => u.valToPos(ts, 'x'),
          plotWidth(u),
          options.getEmphasizedId(),
        );
        const ctx = u.ctx as CanvasRenderingContext2D | null;
        if (ctx !== null && typeof ctx.save === 'function') {
          const ratio =
            typeof devicePixelRatio === 'number' && devicePixelRatio > 0 ? devicePixelRatio : 1;
          const quiet = options.isQuiet?.() === true;
          ctx.save();
          ctx.lineWidth = ratio;
          for (const group of groups) {
            const x = Math.round(u.valToPos(group.lead.ts, 'x', true)) + 0.5;
            const color = options.colorOf(group.lead);
            if (group.emphasized) {
              ctx.strokeStyle = color;
              ctx.globalAlpha = 1;
              ctx.lineWidth = 1.5 * ratio;
              ctx.setLineDash([]);
              ctx.beginPath();
              ctx.moveTo(x, u.bbox.top);
              ctx.lineTo(x, u.bbox.top + u.bbox.height);
              ctx.stroke();
              ctx.lineWidth = ratio;
            } else if (quiet) {
              ctx.strokeStyle = color;
              ctx.globalAlpha = QUIET_ALPHA;
              ctx.setLineDash([]);
              ctx.beginPath();
              ctx.moveTo(x, u.bbox.top);
              ctx.lineTo(x, u.bbox.top + u.bbox.height);
              ctx.stroke();
            } else if (isBandMarker(group.lead.type)) {
              ctx.fillStyle = color;
              ctx.globalAlpha = BAND_ALPHA;
              ctx.fillRect(x - BAND_HALF * ratio, u.bbox.top, 2 * BAND_HALF * ratio, u.bbox.height);
            } else {
              ctx.strokeStyle = color;
              ctx.globalAlpha = LINE_ALPHA;
              ctx.setLineDash([2 * ratio, 3 * ratio]);
              ctx.beginPath();
              ctx.moveTo(x, u.bbox.top);
              ctx.lineTo(x, u.bbox.top + u.bbox.height);
              ctx.stroke();
            }
          }
          ctx.restore();
        }
        options.onLayout(groups);
      },
    },
  };
}

// SPDX-License-Identifier: Apache-2.0
//
// The key figures line of a mounted item (docs/25 §3.2): the server picks the figures per entity
// kind (device: CPU, memory, hottest sensor, interfaces up of total, open alerts; host: CPU,
// memory, fullest disk, instances; database: collection state, load in active sessions, blocked
// sessions); this module turns them into one short line of trusted text (numbers and translated
// labels only, never a collected string) and tells when a figure is over its warning level.
import type { ItemFigure } from './rack';

/** Labels of the figures (translated by the caller). */
export interface FigureLabels {
  readonly cpu: string;
  readonly memory: string;
  readonly disk: string;
  readonly temperature: string;
  readonly interfaces: string;
  readonly alerts: (count: number) => string;
  readonly instances: (count: number) => string;
  readonly load: string;
  readonly blocked: (count: number) => string;
  readonly collection: (state: string) => string;
}

/** Percent figures at or above this are drawn as a warning. */
export const FIGURE_WARN_PERCENT = 85;
/** Temperatures at or above this (°C) are drawn as a warning. */
export const FIGURE_WARN_CELSIUS = 60;

function percent(value: number): string {
  return `${String(Math.round(value))}%`;
}

/** One figure as text, or null when it has no value. */
export function figureText(figure: ItemFigure, labels: FigureLabels): string | null {
  const v = figure.value;
  switch (figure.key) {
    case 'cpu':
      return v === null ? null : `${labels.cpu} ${percent(v)}`;
    case 'memory':
      return v === null ? null : `${labels.memory} ${percent(v)}`;
    case 'disk':
      return v === null ? null : `${labels.disk} ${percent(v)}`;
    case 'temperature':
      return v === null ? null : `${labels.temperature} ${String(Math.round(v))}°C`;
    case 'interfaces':
      return v === null
        ? null
        : `${labels.interfaces} ${String(Math.round(v))}/${String(figure.total ?? '?')}`;
    case 'alerts':
      return v === null || v <= 0 ? null : labels.alerts(Math.round(v));
    case 'instances':
      return v === null ? null : labels.instances(Math.round(v));
    case 'load':
      return v === null ? null : `${labels.load} ${String(Math.round(v * 10) / 10)}`;
    case 'blocked':
      return v === null || v <= 0 ? null : labels.blocked(Math.round(v));
    case 'collection':
      return figure.text === null || figure.text === undefined
        ? null
        : labels.collection(figure.text);
    default:
      return null;
  }
}

/** The figures line: known figures with a value, joined by " · ". */
export function figuresLine(figures: readonly ItemFigure[], labels: FigureLabels): string {
  return figures
    .map((f) => figureText(f, labels))
    .filter((s): s is string => s !== null)
    .join(' · ');
}

/** Whether a figure is over its warning level (a percent, a temperature, alerts, blocked). */
export function figureWarns(figure: ItemFigure): boolean {
  const v = figure.value;
  if (v === null) return false;
  switch (figure.key) {
    case 'cpu':
    case 'memory':
    case 'disk':
      return v >= FIGURE_WARN_PERCENT;
    case 'temperature':
      return v >= FIGURE_WARN_CELSIUS;
    case 'alerts':
    case 'blocked':
      return v > 0;
    default:
      return false;
  }
}

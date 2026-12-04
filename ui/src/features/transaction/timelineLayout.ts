// SPDX-License-Identifier: Apache-2.0
//
// The width of the timeline's name column (round 4 review P3 3): a share of the timeline, 40 % by
// default (step names were cut at 300 px with half the screen free at 1920), changed by dragging
// the separator between the names and the bars and remembered for this viewer only (docs/15 §4.1
// user preference in localStorage under argos.ui.*; the key is written as a literal at each call).
// Storage may be missing or refuse (private window, blocked site data): the default is used then.
import { useCallback, useState } from 'react';

import { clampLabelRatio } from '../../components/waterfall';

/** The name column's default share of the timeline. */
export const DEFAULT_TIMELINE_LABEL_RATIO = 0.4;

/** The remembered share, or the default when none is stored or it is not a number. */
export function readTimelineLabelRatio(): number {
  try {
    const raw = localStorage.getItem('argos.ui.txTimelineLabelRatio');
    const value = raw === null ? Number.NaN : Number(raw);
    return Number.isFinite(value) ? clampLabelRatio(value) : DEFAULT_TIMELINE_LABEL_RATIO;
  } catch {
    return DEFAULT_TIMELINE_LABEL_RATIO;
  }
}

function writeTimelineLabelRatio(ratio: number): void {
  try {
    localStorage.setItem('argos.ui.txTimelineLabelRatio', String(Math.round(ratio * 1000) / 1000));
  } catch {
    // Not remembered: the column keeps its width until the page is left.
  }
}

/** The name column's share and its setter (clamped, remembered). */
export function useTimelineLabelRatio(): readonly [number, (ratio: number) => void] {
  const [ratio, setRatio] = useState(readTimelineLabelRatio);
  const change = useCallback((next: number) => {
    const clamped = clampLabelRatio(next);
    setRatio(clamped);
    writeTimelineLabelRatio(clamped);
  }, []);
  return [ratio, change] as const;
}

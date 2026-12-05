// SPDX-License-Identifier: Apache-2.0
//
// When the XLog's linear axis hides the distribution (readability audit A-11): a few requests of
// a minute and more stretch the axis to 0-80 s, and the normal requests of a few hundred ms sit
// in one band at its foot. When the slowest point is at least 100 times the median, the page
// offers the log axis (one click; the choice stays the user's, `y=` in the URL).

/** Ratio of the slowest point to the median from which the log axis is offered. */
export const LOG_AXIS_RATIO = 100;
/** Fewer points than this never trigger the hint (a handful of points shows its spread anyway). */
export const LOG_AXIS_MIN_POINTS = 200;
/** Points looked at for the median (an even stride over the buffer). */
const SAMPLE_LIMIT = 5_000;
/** Medians below 1 ms count as 1 ms (no division by zero for very fast services). */
const MIN_MEDIAN_MS = 1;

/** The part of an XLog buffer the hint reads (XLogBuffer satisfies it). */
export interface ElapsedSource {
  readonly size: number;
  readonly elapsed: ArrayLike<number>;
  physical(logical: number): number;
}

/** True when the points' spread is so wide that a log axis shows them better. */
export function suggestLogAxis(source: ElapsedSource): boolean {
  const { size } = source;
  if (size < LOG_AXIS_MIN_POINTS) {
    return false;
  }
  let max = 0;
  for (let i = 0; i < size; i += 1) {
    const value = source.elapsed[source.physical(i)] ?? 0;
    if (value > max) {
      max = value;
    }
  }
  const stride = Math.max(1, Math.floor(size / SAMPLE_LIMIT));
  const sample: number[] = [];
  for (let i = 0; i < size; i += stride) {
    sample.push(source.elapsed[source.physical(i)] ?? 0);
  }
  sample.sort((a, b) => a - b);
  const median = sample[Math.floor(sample.length / 2)] ?? 0;
  return max >= LOG_AXIS_RATIO * Math.max(median, MIN_MEDIAN_MS);
}

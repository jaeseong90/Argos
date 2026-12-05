// SPDX-License-Identifier: Apache-2.0
//
// T-UI-096h (design round 5, ADR-0010 C-283 (4), readability audit X-09): the state transition
// table of the alert history fits its 1366x768 card without sideways scrolling, in English and
// Korean: the tracks DataTable lays out (fixed widths, header minimums with the time zone of the
// time column, growing minimums) plus the card's edges stay within the card. The pixel budget is
// the one of the audit's measurement (content 1,134 px at 1366 minus the 200 px menu and 16 px
// padding on each side, 1 px card border on each side).
// Requirements (test/README.md §5): { type: 'req', description: 'F-U10' }
import { describe, expect, it } from 'vitest';

import type { AlertEvent } from '../../../api/alerts';
import { columnTracks } from '../../../components/DataTable';
import { createI18n } from '../../../i18n/createI18n';
import { createFormatter } from '../../../i18n/format';

import { eventColumns } from './eventColumns';

export const REQ = { type: 'req', description: 'F-U10' };

/** The card's inner width at 1366x768 and the table's left and right edges. */
const CARD_WIDTH_1366 = 1132;
const TABLE_EDGES = 32;

/** The smallest width of a track: its px value or the minimum of a `minmax()`. */
function trackMin(track: string): number {
  const match = /(\d+(?:\.\d+)?)px/.exec(track);
  if (match === null) {
    throw new Error(`no px width in ${track}`);
  }
  return Number(match[1]);
}

describe('alert history columns at 1366 px (X-09)', () => {
  for (const language of ['en', 'ko'] as const) {
    it(`T-UI-096h the event table fits the 1366 card on a range within one day (${language})`, () => {
      const i18n = createI18n(language);
      const columns = eventColumns({
        t: i18n.getFixedT(language, ['common', 'alerts']),
        format: createFormatter(language),
        channelNames: new Map(),
        timeLink: (_row: AlertEvent, time) => time,
        sameDay: true,
        actions: () => null,
      });
      const width = columnTracks(columns, {}, false).reduce(
        (sum, track) => sum + trackMin(track),
        0,
      );
      expect(width + TABLE_EDGES).toBeLessThanOrEqual(CARD_WIDTH_1366);
      // The ten required items and the actions stay (no column dropped to make it fit).
      expect(columns.map((column) => column.id)).toEqual([
        'ts',
        'app',
        'rule',
        'severity',
        'transition',
        'value',
        'duration',
        'deliveries',
        'acked_by',
        'actions',
      ]);
    });
  }
});

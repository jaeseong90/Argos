// SPDX-License-Identifier: Apache-2.0
//
// Visual language v2 (ADR-0011 C-324, docs/15 §13.2): the palette's character in both themes, the
// one panel header band of cards, dashboard panels, charts and widgets, the wall display canvas,
// the SLO strip and the report's print colours. Contrast pairs of both themes are tokens.test.ts.
import { describe, expect, it } from 'vitest';

import { bodyHeight, ROW_PX } from '../features/custom-dashboards/DashboardGrid';

import { contrastRatio, parseHexColor } from './contrast';
import { colorTokens, darkColorTokens, type ColorToken } from './tokens';

/** Requirement of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-U16' };

/** Reads a stylesheet under src/ as text (Vitest turns CSS imports into empty modules). */
async function readStyles(path: string): Promise<string> {
  const fsModule = 'node:fs';
  const fs = (await import(/* @vite-ignore */ fsModule)) as {
    readFileSync(path: URL, encoding: 'utf8'): string;
  };
  return fs.readFileSync(new URL(path, import.meta.url), 'utf8');
}

/** The declarations of the first rule whose selector list is exactly `selector`. */
function rule(source: string, selector: string): string {
  const at = source.indexOf(`\n${selector} {`);
  if (at < 0) {
    throw new Error(`no rule ${selector}`);
  }
  const open = source.indexOf('{', at);
  return source.slice(open + 1, source.indexOf('}', open));
}

/** Hue in degrees of a #rrggbb colour (0 for greys). */
function hue(hex: string): number {
  const [r, g, b] = parseHexColor(hex).map((value) => value / 255) as [number, number, number];
  const max = Math.max(r, g, b);
  const delta = max - Math.min(r, g, b);
  if (delta === 0) {
    return 0;
  }
  const sector =
    max === r ? ((g - b) / delta) % 6 : max === g ? (b - r) / delta + 2 : (r - g) / delta + 4;
  return (sector * 60 + 360) % 360;
}

function hueDistance(a: string, b: string): number {
  const distance = Math.abs(hue(a) - hue(b));
  return Math.min(distance, 360 - distance);
}

const tokensCss = await readStyles('./tokens.css');
const surfacesCss = await readStyles('../components/surfaces.css');
const panelsCss = await readStyles('../features/dashboard/panels/panels.css');
const dashboardCss = await readStyles('../features/dashboard/dashboardPage.css');
const customCss = await readStyles('../features/custom-dashboards/customDashboards.css');
const slosCss = await readStyles('../features/slos/slos.css');
const reportsCss = await readStyles('../features/reports/reports.css');

const THEMES = [
  ['light', colorTokens],
  ['dark', darkColorTokens],
] as const;

describe('visual language v2 (ADR-0011 C-324)', () => {
  it.each(THEMES)(
    'T-UI-460 cards stand off the page canvas and the series are bright and distinct (%s)',
    (scheme, tokens) => {
      // The canvas is visibly different from the cards on it (white on pale blue-grey; navy card
      // on deeper navy), the hairline under a panel header visible on the card.
      expect(contrastRatio(tokens['color-canvas'], tokens['color-bg'])).toBeGreaterThan(1.05);
      expect(contrastRatio(tokens['color-border'], tokens['color-bg'])).toBeGreaterThan(1.1);
      // Neighbouring series (the first seven; the eighth is the neutral grey-blue) differ in hue.
      for (let index = 1; index < 7; index += 1) {
        const a = `series-${String(index)}` as ColorToken;
        const b = `series-${String(index + 1)}` as ColorToken;
        expect(hueDistance(tokens[a], tokens[b]), `${scheme}: ${a} vs ${b}`).toBeGreaterThanOrEqual(
          30,
        );
      }
      // One brand blue: the primary and the first series are the same hue.
      expect(hueDistance(tokens['color-primary'], tokens['series-1'])).toBeLessThan(10);
    },
  );

  it('T-UI-460 the dark theme is a navy control room, not neutral grey', () => {
    for (const token of [
      'color-canvas',
      'color-bg',
      'color-surface',
      'color-overlay',
      'color-border',
    ] as const) {
      const [r, , b] = parseHexColor(darkColorTokens[token]);
      const h = hue(darkColorTokens[token]);
      expect(b, `${token} bluer than red`).toBeGreaterThan(r);
      expect(h, `${token} hue`).toBeGreaterThanOrEqual(200);
      expect(h, `${token} hue`).toBeLessThanOrEqual(235);
    }
    // The light chrome (menu) is the same navy family.
    expect(hue(colorTokens['color-ink'])).toBeGreaterThanOrEqual(200);
    expect(hue(colorTokens['color-ink'])).toBeLessThanOrEqual(235);
  });

  it('T-UI-462 cards, dashboard panels, charts and widgets share one header band with a hairline', () => {
    expect(tokensCss).toMatch(/--panel-head-h: 44px;/);
    expect(tokensCss).toMatch(/--panel-pad-x: 16px;/);
    const bands = [
      rule(surfacesCss, '.card__header'),
      rule(panelsCss, '.dashboard-panel__head'),
      rule(dashboardCss, '.dashboard-charts__title'),
    ];
    for (const band of bands) {
      expect(band).toMatch(/min-height: var\(--panel-head-h\);/);
      expect(band).toMatch(/border-bottom: 1px solid var\(--color-border\);/);
      expect(band).toMatch(/var\(--panel-pad-x\)/);
    }
    // Compact cards and widgets: the 40 px band.
    expect(rule(surfacesCss, '.card--compact > .card__header')).toMatch(/min-height: 40px;/);
    const widgetHead = rule(customCss, '.cdash-widget__head');
    expect(widgetHead).toMatch(/min-height: 40px;/);
    expect(widgetHead).toMatch(/border-bottom: 1px solid var\(--color-border\);/);
    // Titles at the panel title size in every band.
    expect(rule(surfacesCss, '.card__title,\n.section__title')).toMatch(
      /font-size: var\(--fs-title\);/,
    );
    expect(rule(panelsCss, '.dashboard-panel__title')).toMatch(/font-size: var\(--fs-title\);/);
    expect(rule(customCss, '.cdash-widget__title')).toMatch(/font-size: var\(--fs-title\);/);
  });

  it('T-UI-469 a widget body gets the row height less the band, its gap, padding and borders', () => {
    const chrome = 40 + 8 + 12 + 2;
    expect(bodyHeight(1)).toBe(ROW_PX - chrome);
    expect(bodyHeight(2)).toBe(2 * ROW_PX + 12 - chrome);
    const widget = rule(customCss, '.cdash-widget');
    expect(widget).toMatch(/gap: var\(--space-2\);/);
    expect(widget).toMatch(/padding: var\(--space-3\);/);
  });

  it('T-UI-470 wall displays sit on the canvas and the SLO line is a strip panel, not loose text', () => {
    expect(rule(customCss, '.tv-board')).toMatch(/background: var\(--color-canvas\);/);
    expect(rule(customCss, '.argos-tv')).toMatch(/background: var\(--color-canvas\);/);
    const strip = rule(slosCss, '.slo-summary');
    expect(strip).toMatch(/border: 1px solid var\(--color-border\);/);
    expect(strip).toMatch(/background: var\(--color-bg\);/);
    expect(strip).toMatch(/min-height: 36px;/);
  });

  it('T-UI-468 the printed report uses the light tokens (paper-white canvas)', () => {
    const start = reportsCss.indexOf('@media print {');
    const block = reportsCss.slice(start, reportsCss.indexOf('--shadow-card: none;', start));
    const values = [...block.matchAll(/--([a-z0-9-]+): (#[0-9a-f]{6});/g)];
    expect(values.length).toBeGreaterThan(20);
    for (const [, name, value] of values) {
      if (name === 'color-canvas') {
        expect(value).toBe('#ffffff');
        continue;
      }
      expect(value, `--${String(name)}`).toBe(colorTokens[name as ColorToken]);
    }
    expect(rule(reportsCss.slice(start), '  .report-view .card')).toContain(
      `border-color: ${colorTokens['color-border']};`,
    );
  });
});

// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';

import { createAntdTheme, prefersReducedMotion, REDUCED_MOTION_QUERY } from './antd-theme';
import {
  compositeOver,
  contrastRatio,
  MIN_NON_TEXT_CONTRAST,
  MIN_TEXT_CONTRAST,
  parseCssColor,
  parseHexColor,
  relativeLuminance,
} from './contrast';
import {
  colorTokens,
  darkColorTokens,
  canvasFont,
  fontFamilies,
  fontSizeTokens,
  layout,
  lineHeightTokens,
  MIN_FONT_SIZE,
  resolveColor,
  seriesColors,
  shapeTokens,
  spaceTokens,
  themeColorTokens,
  withAlpha,
  type ColorScheme,
  type ColorToken,
} from './tokens';

/** Requirement of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-U16' };

/**
 * Reads a stylesheet next to this test as text. Vitest turns CSS imports (also ?raw) into empty
 * modules, so the file is read with node:fs; the specifier is a variable because the app tsconfig
 * has no Node types.
 */
async function readSibling(name: string): Promise<string> {
  const fsModule = 'node:fs';
  const fs = (await import(/* @vite-ignore */ fsModule)) as {
    readFileSync(path: URL, encoding: 'utf8'): string;
  };
  return fs.readFileSync(new URL(name, import.meta.url), 'utf8');
}

const tokensCss = await readSibling('./tokens.css');
const globalCss = await readSibling('./global.css');

/** Custom properties declared in tokens.css: name (without --) → value. */
function cssCustomProperties(css: string): Map<string, string> {
  const properties = new Map<string, string>();
  for (const match of css.matchAll(/--([a-z0-9-]+)\s*:\s*([^;]+);/gi)) {
    const [, name, value] = match;
    if (name !== undefined && value !== undefined) {
      properties.set(name, value.replace(/\s+/g, ' ').trim());
    }
  }
  return properties;
}

/** The declarations of the first rule whose selector is exactly `selector` (no nested braces). */
function ruleBody(source: string, selector: string): string {
  const at = source.indexOf(`${selector} {`);
  if (at < 0) {
    throw new Error(`tokens.css has no rule ${selector}`);
  }
  const open = source.indexOf('{', at);
  return source.slice(open + 1, source.indexOf('}', open));
}

/** The value of the color-scheme declaration of a rule body. */
function colorScheme(body: string): string | undefined {
  return /(?:^|[;\s])color-scheme:\s*([a-z ]+);/.exec(body)?.[1];
}

// ADR-0010 C-271: the light theme on :root; the dark theme twice with the same declarations, under
// prefers-color-scheme (unless the page chose light) and under :root[data-theme='dark'].
const lightBody = ruleBody(tokensCss, ':root');
const darkMediaBody = ruleBody(
  tokensCss.slice(tokensCss.indexOf('@media (prefers-color-scheme: dark)')),
  ":root:not([data-theme='light'])",
);
const darkThemeBody = ruleBody(tokensCss, ":root[data-theme='dark']");
const css = cssCustomProperties(lightBody);
const darkMediaCss = cssCustomProperties(darkMediaBody);
const darkThemeCss = cssCustomProperties(darkThemeBody);
const THEMES: readonly (readonly [ColorScheme, Readonly<Record<ColorToken, string>>])[] = [
  ['light', colorTokens],
  ['dark', darkColorTokens],
];
/**
 * Translucent tokens the dark theme redefines besides the colours: elevation, the dialog scrim and
 * the chart's drag selection.
 */
const ELEVATION_TOKENS = [
  'shadow-card',
  'shadow-raised',
  'shadow-topbar',
  'shadow-popover',
  'shadow-dialog',
  'shadow-drawer',
  'shadow-elevated',
  'shadow-sticky-end',
  'scrim',
  'chart-selection',
];

/** Text colour on background: WCAG 1.4.3 (>= 4.5:1). */
const TEXT_PAIRS: readonly (readonly [ColorToken, ColorToken])[] = [
  ['color-text', 'color-bg'],
  ['color-text', 'color-surface'],
  ['color-text', 'color-hover'],
  ['color-text', 'color-selected'],
  ['color-text-muted', 'color-bg'],
  ['color-text-muted', 'color-surface'],
  ['color-text-muted', 'color-hover'],
  ['color-text-muted', 'color-selected'],
  ['color-primary-text', 'color-bg'],
  ['color-primary-text', 'color-surface'],
  ['color-primary-text', 'color-hover'],
  ['color-on-primary', 'color-primary'],
  ['color-on-primary', 'color-primary-hover'],
  // Text that sits straight on the page canvas (titles, notes, links between the cards).
  ['color-text', 'color-canvas'],
  ['color-text-muted', 'color-canvas'],
  ['color-primary-text', 'color-canvas'],
  ['color-text', 'color-page'],
  ['color-text-muted', 'color-page'],
  ['color-primary-text', 'color-page'],
  // Navigation chrome: menu items, group headings and the brand on the dark column.
  ['color-ink-text', 'color-ink'],
  ['color-ink-text', 'color-ink-hover'],
  ['color-ink-text-strong', 'color-ink-active'],
  ['color-ink-muted', 'color-ink'],
  ['color-info-text', 'color-info-bg'],
  ['color-warning-text', 'color-warning-bg'],
  ['color-error-text', 'color-error-bg'],
  ['chart-axis', 'color-bg'],
  // Status labels next to their dots (StatusBadge renders on the page or a surface).
  ['status-up-text', 'color-bg'],
  ['status-up-text', 'color-surface'],
  ['status-stale-text', 'color-bg'],
  ['status-stale-text', 'color-surface'],
  ['status-busy-text', 'color-bg'],
  ['status-busy-text', 'color-surface'],
  ['status-down-text', 'color-bg'],
  ['status-down-text', 'color-surface'],
  ['status-warn-text', 'color-bg'],
  ['status-warn-text', 'color-surface'],
  ['status-unknown-text', 'color-bg'],
  ['status-unknown-text', 'color-surface'],
  ['sev-warn-text', 'color-bg'],
  ['sev-critical-text', 'color-bg'],
  ['delta-good', 'color-bg'],
  ['delta-bad', 'color-bg'],
  ['delta-neutral', 'color-bg'],
  ['delta-good', 'color-surface'],
  ['delta-bad', 'color-surface'],
  ['code-keyword', 'color-surface'],
  ['code-string', 'color-surface'],
  ['code-number', 'color-surface'],
  ['code-error', 'color-surface'],
  ['code-key', 'color-surface'],
  // Status tints (docs/15 §13.1): labels, body text and muted text on a tinted card, row or pill.
  ['status-up-text', 'status-up-bg'],
  ['status-warn-text', 'status-warn-bg'],
  ['status-warn-text', 'status-warn-pill-bg'],
  ['sev-warn-text', 'status-warn-pill-bg'],
  ['status-stale-text', 'status-stale-bg'],
  ['status-busy-text', 'status-busy-bg'],
  ['status-down-text', 'status-down-bg'],
  ['sev-critical-text', 'status-down-bg'],
  ['color-error-text', 'status-down-bg'],
  // Status pills (statusPill.css, map.css): "not responding" on the warning face.
  ['status-stale-text', 'color-warning-bg'],
  // Pairs the stylesheets use (found by scanning the rules): chosen rows and options, the brand
  // on the navigation column, severity labels on notice faces.
  ['color-info-text', 'color-selected'],
  ['color-primary-text', 'color-selected'],
  ['color-ink-text-strong', 'color-ink'],
  ['color-ink-text-strong', 'color-ink-hover'],
  ['sev-critical-text', 'color-error-bg'],
  ['sev-warn-text', 'color-warning-bg'],
  ['color-text', 'status-up-bg'],
  ['color-text', 'status-warn-bg'],
  ['color-text', 'status-stale-bg'],
  ['color-text', 'status-busy-bg'],
  ['color-text', 'status-down-bg'],
  ['color-text-muted', 'status-up-bg'],
  ['color-text-muted', 'status-warn-bg'],
  ['color-text-muted', 'status-stale-bg'],
  ['color-text-muted', 'status-busy-bg'],
  ['color-text-muted', 'status-down-bg'],
  ['color-primary-text', 'status-down-bg'],
  // Inverse tooltips on the XLog canvas.
  ['color-inverse-text', 'color-inverse-bg'],
  ['color-inverse-muted', 'color-inverse-bg'],
  // Disabled controls keep readable body text around them (the disabled label itself is exempt).
  ['color-text', 'color-disabled-bg'],
  ['color-text-muted', 'color-disabled-bg'],
  ['color-text', 'color-surface-muted'],
  ['color-text-muted', 'color-surface-muted'],
  // Elevation levels (ADR-0010 C-271): the chosen segment and the overlays (popups, dialogs).
  ['color-text', 'color-raised'],
  ['color-text-muted', 'color-raised'],
  ['color-text', 'color-overlay'],
  ['color-text-muted', 'color-overlay'],
  ['color-primary-text', 'color-overlay'],
  // White text on solid signal faces: alert count badges, danger buttons.
  ['color-on-primary', 'sev-critical'],
  ['color-on-primary', 'status-down'],
  ['color-on-primary', 'sev-warn-solid'],
  // XLog axis labels on the card.
  ['xlog-axis-text', 'color-bg'],
  // Sign-in and setup pages: text between the panel and the page edge.
  ['color-text', 'color-backdrop-start'],
  ['color-text', 'color-backdrop-end'],
  ['color-text-muted', 'color-backdrop-start'],
  ['color-text-muted', 'color-backdrop-end'],
];

/** Graphical objects on background: WCAG 1.4.11 (>= 3:1). */
const NON_TEXT_PAIRS: readonly (readonly [ColorToken, ColorToken])[] = [
  ['status-up', 'color-bg'],
  ['status-stale', 'color-bg'],
  ['status-busy', 'color-bg'],
  ['status-down', 'color-bg'],
  ['status-warn', 'color-bg'],
  ['status-unknown', 'color-bg'],
  ['sev-warn', 'color-bg'],
  ['sev-critical', 'color-bg'],
  ['color-focus', 'color-bg'],
  ['color-focus', 'color-surface'],
  ['color-ink-accent', 'color-ink'],
  ['color-ink-accent', 'color-ink-active'],
  // Boundaries of inputs, selects and other controls (ADR-0010 C-192 (2)).
  ['color-border-strong', 'color-bg'],
  ['color-border-strong', 'color-surface'],
  ['outage-hatch', 'color-bg'],
  ['series-1', 'color-bg'],
  ['series-2', 'color-bg'],
  ['series-3', 'color-bg'],
  ['series-4', 'color-bg'],
  ['series-5', 'color-bg'],
  ['series-6', 'color-bg'],
  ['series-7', 'color-bg'],
  ['series-8', 'color-bg'],
  ['color-focus', 'color-overlay'],
  ['color-border-strong', 'color-overlay'],
  ['xlog-hover-ring', 'color-bg'],
];

describe('design tokens (docs/15 §13)', () => {
  it('declares every TypeScript colour token in tokens.css with the same value, in both themes', () => {
    for (const [name, value] of Object.entries(colorTokens)) {
      expect(css.get(name), `--${name}`).toBe(value);
    }
    for (const [name, value] of Object.entries(darkColorTokens)) {
      expect(darkThemeCss.get(name), `dark --${name}`).toBe(value);
      expect(darkMediaCss.get(name), `dark (system) --${name}`).toBe(value);
    }
    expect(Object.keys(darkColorTokens).sort()).toEqual(Object.keys(colorTokens).sort());
  });

  it('declares the dark theme twice with the same declarations and nothing but colours and elevation (ADR-0010 C-271)', () => {
    expect([...darkMediaCss.entries()]).toEqual([...darkThemeCss.entries()]);
    expect(colorScheme(lightBody)).toBe('light');
    expect(colorScheme(darkMediaBody)).toBe('dark');
    expect(colorScheme(darkThemeBody)).toBe('dark');
    for (const name of darkThemeCss.keys()) {
      expect(name in colorTokens || ELEVATION_TOKENS.includes(name), `dark --${name}`).toBe(true);
    }
    for (const name of ELEVATION_TOKENS) {
      expect(darkThemeCss.get(name), `dark --${name}`).toMatch(/rgb\(/);
    }
    // Every colour of the light block is a TypeScript token (so the dark theme redefines it).
    for (const [name, value] of css) {
      if (/^#[0-9a-f]{3,8}$/i.test(value)) {
        expect(name in colorTokens, `--${name} is missing from colorTokens`).toBe(true);
      }
    }
    // The dark theme is keyed on the attribute state/theme.ts writes, and on the system's scheme
    // unless the page chose light.
    expect(tokensCss).toContain(
      "@media (prefers-color-scheme: dark) {\n  :root:not([data-theme='light']) {",
    );
  });

  it('writes every colour token as #rrggbb (the XLog point layer packs them into pixels)', () => {
    for (const [scheme, tokens] of THEMES) {
      for (const [name, value] of Object.entries(tokens)) {
        expect(value, `${scheme} ${name}`).toMatch(/^#[0-9a-f]{6}$/);
      }
    }
  });

  it('layers the dark surfaces: canvas < card < overlay < raised, soft borders, no pure black or white', () => {
    const dark = darkColorTokens;
    const l = (token: ColorToken): number => relativeLuminance(dark[token]);
    expect(l('color-canvas')).toBeLessThan(l('color-bg'));
    expect(l('color-bg')).toBeLessThan(l('color-overlay'));
    expect(l('color-overlay')).toBeLessThan(l('color-raised'));
    expect(l('color-bg')).toBeLessThan(l('color-hover'));
    expect(l('color-overlay')).toBeLessThan(l('color-hover'));
    expect(dark['color-canvas']).not.toBe('#000000');
    expect(dark['color-text']).not.toBe('#ffffff');
    // A border separates a card from the canvas without drawing a line across it.
    expect(contrastRatio(dark['color-border'], dark['color-bg'])).toBeLessThan(1.6);
    expect(contrastRatio(dark['chart-grid'], dark['color-bg'])).toBeLessThan(1.3);
    // The light theme keeps its white levels (unchanged look).
    expect(colorTokens['color-raised']).toBe(colorTokens['color-bg']);
    expect(colorTokens['color-overlay']).toBe(colorTokens['color-bg']);
  });

  it('declares spacing, font sizes, shape and layout constants in tokens.css', () => {
    for (const [name, value] of Object.entries({ ...spaceTokens, ...fontSizeTokens })) {
      expect(css.get(name), `--${name}`).toBe(`${String(value)}px`);
    }
    expect(css.get('radius')).toBe(`${String(shapeTokens.radius)}px`);
    for (const name of [
      'control-h',
      'control-h-dense',
      'row-h',
      'row-h-dense',
      'row-h-compact',
    ] as const) {
      expect(css.get(name), `--${name}`).toBe(`${String(shapeTokens[name])}px`);
    }
    for (const [name, value] of Object.entries(lineHeightTokens)) {
      expect(css.get(name), `--${name}`).toBe(value);
    }
    expect(css.get('layout-topbar-h')).toBe('48px');
    expect(css.get('layout-menu-w')).toBe('200px');
    expect(css.get('layout-menu-w-collapsed')).toBe('56px');
    expect(css.get('layout-content-pad')).toBe('16px');
    expect(css.get('focus-ring-w')).toBe('2px');
    expect(css.get('control-h')).toBe('32px');
    expect(fontSizeTokens['fs-title']).toBe(15);
    // Visual language v2 (ADR-0011 C-324): screen title 20px, key figures 26px.
    expect(fontSizeTokens['fs-xl']).toBe(20);
    expect(fontSizeTokens['fs-kpi']).toBe(26);
    expect(layout).toMatchObject({
      topBarHeight: 48,
      menuWidth: 200,
      menuCollapsedWidth: 56,
      contentPadding: 16,
      focusRingWidth: 2,
    });
  });

  it('T-UI-094a type scale of C-283 (3): nothing below 12px, body and table body 14px, ascending steps', () => {
    const sizes = Object.values(fontSizeTokens);
    expect(Math.min(...sizes)).toBe(MIN_FONT_SIZE);
    expect(MIN_FONT_SIZE).toBe(12);
    expect(fontSizeTokens['fs-md']).toBe(14);
    expect(fontSizeTokens['fs-sm']).toBeGreaterThanOrEqual(13);
    const ladder = [
      'fs-xs',
      'fs-sm',
      'fs-md',
      'fs-title',
      'fs-lg',
      'fs-xl',
      'fs-kpi',
      'fs-display',
    ] as const;
    for (let i = 1; i < ladder.length; i += 1) {
      const [lower, upper] = [ladder[i - 1], ladder[i]] as const;
      if (lower !== undefined && upper !== undefined) {
        expect(fontSizeTokens[upper], `${upper} > ${lower}`).toBeGreaterThan(fontSizeTokens[lower]);
      }
    }
    // Line boxes: each px step holds its size at >= 1.4 (tables), prose ratios >= 1.5 (Korean).
    const px = (value: string) => Number.parseFloat(value);
    expect(px(lineHeightTokens['lh-xs']) / fontSizeTokens['fs-xs']).toBeGreaterThanOrEqual(1.4);
    expect(px(lineHeightTokens['lh-sm']) / fontSizeTokens['fs-sm']).toBeGreaterThanOrEqual(1.4);
    expect(px(lineHeightTokens['lh-md']) / fontSizeTokens['fs-md']).toBeGreaterThanOrEqual(1.4);
    expect(px(lineHeightTokens['lh-title']) / fontSizeTokens['fs-title']).toBeGreaterThanOrEqual(
      1.4,
    );
    expect(px(lineHeightTokens['lh-lg']) / fontSizeTokens['fs-lg']).toBeGreaterThanOrEqual(1.4);
    expect(Number(lineHeightTokens['lh-table'])).toBeGreaterThanOrEqual(1.4);
    expect(Number(lineHeightTokens['lh-body'])).toBeGreaterThanOrEqual(1.5);
    expect(Number(lineHeightTokens['lh-prose'])).toBeGreaterThanOrEqual(1.5);
    // Rows hold one line of table body text at 1.4 (the compact overview rows its 13px cells).
    expect(shapeTokens['row-h']).toBeGreaterThanOrEqual(fontSizeTokens['fs-md'] * 1.4);
    expect(shapeTokens['row-h-dense']).toBeGreaterThanOrEqual(fontSizeTokens['fs-md'] * 1.4);
    expect(shapeTokens['row-h-compact']).toBeGreaterThanOrEqual(fontSizeTokens['fs-sm'] * 1.4);
    // Canvas text (chart axes, XLog labels) uses the same floor.
    expect(canvasFont()).toMatch(/^12px /);
    expect(canvasFont('fs-sm', 600)).toMatch(/^600 13px /);
  });

  it('T-UI-094a no stylesheet sets a font size below 12px (C-283 (3))', async () => {
    const fsModule = 'node:fs';
    const fs = (await import(/* @vite-ignore */ fsModule)) as {
      readdirSync(path: string, options: { recursive: true }): string[];
      readFileSync(path: string, encoding: 'utf8'): string;
    };
    // src/ under the ui/ directory Vitest runs in.
    const cwd = (globalThis as { process?: { cwd(): string } }).process?.cwd() ?? '.';
    const root = `${cwd.replaceAll('\\', '/')}/src`;
    const offenders: string[] = [];
    const files = fs
      .readdirSync(root, { recursive: true })
      .map((file) => file.replace(/\\/g, '/'))
      .filter((file) => file.endsWith('.css') && !file.endsWith('tokens.css'));
    expect(files.length).toBeGreaterThan(20);
    for (const file of files) {
      const text = fs.readFileSync(`${root}/${file}`, 'utf8');
      for (const match of text.matchAll(/font-size:\s*([0-9.]+)px/g)) {
        const value = Number(match[1]);
        if (value < MIN_FONT_SIZE) {
          offenders.push(`${file}: ${String(value)}px`);
        }
      }
    }
    expect(offenders).toEqual([]);
  });

  it('declares the elevation and scrim tokens the screens use instead of raw shadows', () => {
    for (const name of [
      'shadow-card',
      'shadow-raised',
      'shadow-topbar',
      'shadow-popover',
      'shadow-dialog',
      'shadow-drawer',
      'shadow-elevated',
      'shadow-sticky-end',
      'scrim',
    ]) {
      expect(css.get(name), `--${name}`).toMatch(/rgb\(/);
    }
  });

  it.each(THEMES)(
    'keeps a status tint per status, fainter than the status colour (docs/15 §13.1, %s)',
    (_scheme, tokens) => {
      for (const status of ['up', 'warn', 'stale', 'down'] as const) {
        const bg = tokens[`status-${status}-bg`];
        const border = tokens[`status-${status}-border`];
        // The face is close to the card, the border is visible against it, the dot stronger still.
        expect(contrastRatio(bg, tokens['color-bg']), `${status} bg`).toBeLessThan(1.15);
        expect(contrastRatio(border, bg), `${status} border`).toBeGreaterThan(1.2);
        expect(contrastRatio(tokens[`status-${status}`], bg), `${status} dot`).toBeGreaterThan(
          contrastRatio(border, bg),
        );
      }
    },
  );

  it('uses installed fonts only: no bundled or remote font (C-169, O-P03)', () => {
    expect(tokensCss).not.toMatch(/@font-face|url\(|https?:\/\//i);
    expect(globalCss).not.toMatch(/@font-face|url\(|https?:\/\//i);
  });

  it('T-UI-461 sets Korean UI text in a Korean-first stack of installed fonts (v2, C-324)', () => {
    const stack = (value: string | undefined): string[] =>
      (value ?? '').split(',').map((family) => family.trim().replace(/^['"]|['"]$/g, ''));
    const families = stack(css.get('font-sans'));
    // The CSS stack and the one Ant Design gets are the same list.
    expect(families).toEqual(stack(fontFamilies.sans));
    expect(families[0]).toBe('Pretendard Variable');
    expect(families.at(-1)).toBe('sans-serif');
    // Every platform's Korean face is named, after the Latin UI faces and before system-ui
    // (system-ui is Malgun Gothic on Korean Windows: its Latin and figures would win otherwise).
    const at = (family: string): number => families.indexOf(family);
    for (const korean of ['Apple SD Gothic Neo', 'Noto Sans KR', 'Malgun Gothic']) {
      expect(at(korean), korean).toBeGreaterThan(at('Segoe UI'));
      expect(at(korean), korean).toBeLessThan(at('system-ui'));
    }
    expect(css.get('tracking-body')).toBe('-0.01em');
    expect(css.get('tracking-title')).toBe('-0.02em');
    expect(globalCss).toMatch(/:lang\(ko\) body \{[^}]*letter-spacing: var\(--tracking-body\)/);
  });

  it.each(THEMES)(
    'keeps every text/background pair at 4.5:1 or more (WCAG 1.4.3, %s)',
    (scheme, tokens) => {
      for (const [foreground, background] of TEXT_PAIRS) {
        const ratio = contrastRatio(tokens[foreground], tokens[background]);
        expect(
          ratio,
          `${scheme}: ${foreground} on ${background} = ${ratio.toFixed(2)}`,
        ).toBeGreaterThanOrEqual(MIN_TEXT_CONTRAST);
      }
    },
  );

  it.each(THEMES)(
    'keeps status dots, severity colours, focus ring and chart series at 3:1 or more (WCAG 1.4.11, %s)',
    (scheme, tokens) => {
      for (const [foreground, background] of NON_TEXT_PAIRS) {
        const ratio = contrastRatio(tokens[foreground], tokens[background]);
        expect(
          ratio,
          `${scheme}: ${foreground} on ${background} = ${ratio.toFixed(2)}`,
        ).toBeGreaterThanOrEqual(MIN_NON_TEXT_CONTRAST);
      }
      const series = [1, 2, 3, 4, 5, 6, 7, 8].map(
        (i) => tokens[`series-${String(i)}` as ColorToken],
      );
      expect(new Set(series).size).toBe(8);
      const palette = [1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12].map(
        (i) => tokens[`xlog-cat-${String(i)}` as ColorToken],
      );
      expect(new Set([...palette, tokens['xlog-cat-other']]).size).toBe(13);
    },
  );

  it.each(THEMES)(
    'gives p95 (series-5) a hue clearly apart from the average, p99, error and up colours (%s)',
    (scheme, tokens) => {
      // Hue in degrees of a #rrggbb colour (HSL).
      const hue = (hex: string): number => {
        const [r, g, b] = parseHexColor(hex).map((value) => value / 255) as [
          number,
          number,
          number,
        ];
        const max = Math.max(r, g, b);
        const delta = max - Math.min(r, g, b);
        if (delta === 0) {
          return 0;
        }
        const sector =
          max === r ? ((g - b) / delta) % 6 : max === g ? (b - r) / delta + 2 : (r - g) / delta + 4;
        return (sector * 60 + 360) % 360;
      };
      const p95 = hue(tokens['series-5']);
      for (const other of ['series-1', 'series-4', 'status-down', 'status-up'] as const) {
        const distance = Math.abs(p95 - hue(tokens[other]));
        expect(
          Math.min(distance, 360 - distance),
          `${scheme}: p95 vs ${other}`,
        ).toBeGreaterThanOrEqual(30);
      }
    },
  );

  it('keeps the dark XLog palette and points visible on a dark card, the "other" grey dimmer', () => {
    const dark = darkColorTokens;
    for (const token of ['point-normal', 'point-slow', 'point-error'] as const) {
      expect(contrastRatio(dark[token], dark['color-bg']), token).toBeGreaterThanOrEqual(
        MIN_NON_TEXT_CONTRAST,
      );
    }
    const other = contrastRatio(dark['xlog-cat-other'], dark['color-bg']);
    for (let i = 1; i <= 12; i += 1) {
      const ratio = contrastRatio(dark[`xlog-cat-${String(i)}` as ColorToken], dark['color-bg']);
      expect(ratio, `xlog-cat-${String(i)}`).toBeGreaterThanOrEqual(MIN_NON_TEXT_CONTRAST);
      expect(ratio, `xlog-cat-${String(i)} vs other`).toBeGreaterThan(other);
    }
    expect(seriesColors).toHaveLength(8);
    expect(new Set(seriesColors).size).toBe(8);
  });

  it('computes WCAG contrast correctly for reference colours', () => {
    expect(contrastRatio('#000000', '#ffffff')).toBeCloseTo(21, 5);
    expect(contrastRatio('#ffffff', '#ffffff')).toBeCloseTo(1, 5);
    expect(contrastRatio('#777777', '#ffffff')).toBeCloseTo(4.48, 2);
    expect(parseHexColor('#abc')).toEqual([0xaa, 0xbb, 0xcc]);
    expect(() => parseHexColor('red')).toThrow();
  });

  it('composites translucent colours before measuring contrast (Ant Design alpha tokens)', () => {
    expect(parseCssColor('rgba(31, 35, 40, 0.25)')).toEqual({ r: 31, g: 35, b: 40, a: 0.25 });
    expect(parseCssColor('rgb(1,2,3)')).toEqual({ r: 1, g: 2, b: 3, a: 1 });
    expect(parseCssColor('#00000080').a).toBeCloseTo(128 / 255, 5);
    expect(parseCssColor('#0008')).toEqual(parseCssColor('#00000088'));
    expect(() => parseCssColor('hsl(0 0% 0%)')).toThrow();
    expect(compositeOver('rgba(0, 0, 0, 0.5)', '#ffffff')).toBe('#808080');
    expect(compositeOver('#123456', '#ffffff')).toBe('#123456');
    expect(compositeOver('rgba(0, 0, 0, 0)', '#f7f8fa')).toBe('#f7f8fa');
    // 25 % black on white is far below 4.5:1 although black itself is 21:1.
    expect(contrastRatio(compositeOver('rgba(0, 0, 0, 0.25)', '#ffffff'), '#ffffff')).toBeLessThan(
      2,
    );
  });

  it('draws a 2 px primary focus ring and removes animations for reduced motion', () => {
    expect(globalCss).toMatch(
      /:focus-visible\s*\{\s*outline:\s*var\(--focus-ring-w\) solid var\(--color-focus\)/,
    );
    expect(globalCss).toContain('@media (prefers-reduced-motion: reduce)');
    expect(globalCss).toMatch(/animation-duration:\s*0\.01ms !important/);
    expect(globalCss).toMatch(/transition-duration:\s*0\.01ms !important/);
  });

  it('maps tokens to the Ant Design theme and turns its motion off for reduced motion', () => {
    const theme = createAntdTheme();
    expect(theme.token.colorPrimary).toBe(colorTokens['color-primary']);
    expect(theme.token.colorSuccess).toBe(colorTokens['status-up']);
    expect(theme.token.colorError).toBe(colorTokens['status-down']);
    expect(theme.token.colorBgElevated).toBe(colorTokens['color-overlay']);
    expect(theme.token.fontSize).toBe(14);
    expect(theme.token.fontSizeSM).toBe(13);
    expect(theme.token.controlHeight).toBe(32);
    expect(theme.token.motion).toBe(true);
    expect(createAntdTheme({ reducedMotion: true }).token.motion).toBe(false);
  });

  it('maps the dark tokens (or the values read from the page) to the Ant Design theme', () => {
    const dark = createAntdTheme({ scheme: 'dark' });
    expect(dark.token.colorBgContainer).toBe(darkColorTokens['color-bg']);
    expect(dark.token.colorBgElevated).toBe(darkColorTokens['color-overlay']);
    expect(dark.token.colorText).toBe(darkColorTokens['color-text']);
    expect(dark.token.colorLink).toBe(darkColorTokens['color-primary-text']);
    expect('colorBgSpotlight' in dark.token && dark.token.colorBgSpotlight).toBe(
      darkColorTokens['color-inverse-bg'],
    );
    // Light keeps Ant Design's own derived hover, selection and tooltip colours.
    expect('colorBgSpotlight' in createAntdTheme().token).toBe(false);
    const read: ColorToken[] = [];
    const fromPage = createAntdTheme({
      scheme: 'dark',
      color: (token) => {
        read.push(token);
        return themeColorTokens.dark[token];
      },
    });
    expect(fromPage.token.colorPrimary).toBe(darkColorTokens['color-primary']);
    expect(read).toContain('color-overlay');
    expect(withAlpha('#2f6feb', 0.12)).toBe('rgba(47, 111, 235, 0.12)');
  });

  it('reads prefers-reduced-motion through matchMedia and tolerates its absence', () => {
    const queries: string[] = [];
    const matching = {
      matchMedia: (query: string) => {
        queries.push(query);
        return { matches: true } as MediaQueryList;
      },
    };
    expect(prefersReducedMotion(matching)).toBe(true);
    expect(queries).toEqual([REDUCED_MOTION_QUERY]);
    expect(prefersReducedMotion({})).toBe(false);
    expect(prefersReducedMotion(undefined)).toBe(false);
  });

  it('falls back to the built-in colour when the custom property is not set', () => {
    expect(resolveColor('series-2')).toBe(colorTokens['series-2']);
    document.documentElement.style.setProperty('--series-2', '#123456');
    try {
      expect(resolveColor('series-2')).toBe('#123456');
    } finally {
      document.documentElement.style.removeProperty('--series-2');
    }
  });

  it('falls back to the dark value under <html data-theme="dark"> (stylesheet not there yet)', () => {
    document.documentElement.setAttribute('data-theme', 'dark');
    try {
      expect(resolveColor('series-2')).toBe(darkColorTokens['series-2']);
      expect(resolveColor('color-bg')).toBe(darkColorTokens['color-bg']);
    } finally {
      document.documentElement.removeAttribute('data-theme');
    }
    expect(resolveColor('color-bg')).toBe(colorTokens['color-bg']);
  });
});

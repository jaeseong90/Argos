// SPDX-License-Identifier: Apache-2.0
//
// Design tokens (docs/15 §13) as TypeScript values, for the places that cannot read CSS custom
// properties: canvas drawing (uPlot series, markers) and the Ant Design theme (antd-theme.ts).
// tokens.css declares the same values as CSS custom properties for stylesheets; tokens.test.ts
// fails when the two drift apart and checks the WCAG contrast of every text/background pair.
//
// Colour is never the only carrier of meaning (docs/15 §13, WO-04 C-9): status badges, alert
// states and deltas always show a text label or a sign, chart series always have a legend name.
// The `*-text` variants are the darker shades used when the colour itself is the text colour.
//
// Themes (ADR-0010 C-271): `colorTokens` is the light theme, `darkColorTokens` the dark one (the
// same names; tokens.css declares the dark values under `prefers-color-scheme: dark` and
// `:root[data-theme='dark']`). Code that draws reads the current value with `resolveColor` at draw
// time and draws again on a theme change (charts/themeWatch.ts), never a copied value.

import { parseHexColor } from './contrast';

/** Colour tokens: CSS custom property name (without `--`) → sRGB hex. */
export const colorTokens = {
  // Surfaces and text (docs/15 §13).
  'color-bg': '#ffffff',
  'color-surface': '#f7f8fa',
  'color-surface-muted': '#f4f6f8',
  // Elevation above a card: a raised part inside it (chosen segment, switch thumb) and overlays
  // (popups, tooltips, dialogs, drawers, the sign-in panel). White here; lighter steps when dark.
  'color-raised': '#ffffff',
  'color-overlay': '#ffffff',
  'color-border': '#e2e5ea',
  // Control boundaries (inputs, selects, table header rule): 3.30:1 on color-bg and 3.11:1 on
  // color-surface, WCAG 1.4.11 (ADR-0010 C-192 (2); was #c3c7cf, 1.69:1).
  'color-border-strong': '#878e99',
  'color-text': '#1f2328',
  'color-text-muted': '#5f6774',
  'color-primary': '#2f6feb',
  'color-primary-text': '#1f5bd1',
  // A filled primary button under the pointer (white text stays >= 4.5:1).
  'color-primary-hover': '#1f5bd1',
  'color-on-primary': '#ffffff',
  'color-focus': '#2f6feb',
  'color-hover': '#eef2f7',
  'color-selected': '#e6eefc',
  // Disabled controls: a filled grey face (WCAG 1.4.3 exempts inactive controls; the face, not the
  // text, tells disabled from enabled).
  'color-disabled-bg': '#f1f3f5',
  'color-disabled-border': '#d5d9df',
  'color-disabled-text': '#8c939d',
  // Inverse surfaces: the dark tooltips of the XLog canvas.
  'color-inverse-bg': '#1f2328',
  'color-inverse-text': '#ffffff',
  'color-inverse-muted': '#c3c7cf',
  // Page canvas behind the cards of the shell (charts, tables and panels sit on color-bg).
  'color-canvas': '#eef1f5',
  // The document's own background (pages without the shell: sign-in, kiosk, session expired).
  'color-page': '#ffffff',
  // Backdrop gradient of the sign-in and setup pages.
  'color-backdrop-start': '#f7f8fa',
  'color-backdrop-end': '#eef2f7',
  // Navigation chrome: the brand block and the side menu, one dark column (docs/15 §3.3).
  'color-ink': '#15233d',
  'color-ink-hover': '#1f3050',
  'color-ink-active': '#273e66',
  'color-ink-border': '#2a3a5c',
  'color-ink-text': '#c9d2e1',
  'color-ink-text-strong': '#ffffff',
  'color-ink-muted': '#8f9cb3',
  'color-ink-accent': '#79a6ff',
  // Notice backgrounds and their text (banners, partial-result strip, error state).
  'color-info-bg': '#eef4ff',
  'color-info-text': '#1f4fae',
  'color-warning-bg': '#fff8e1',
  'color-warning-text': '#6f5400',
  'color-error-bg': '#fdecea',
  'color-error-text': '#a61b1b',
  // Notice borders (components/Notice.tsx).
  'color-info-border': '#c5d6f7',
  'color-warning-border': '#ead9a0',
  'color-error-border': '#f0b4ae',
  // Instance status (docs/15 §6.4, C-8). Dots use the base colour, labels the -text colour.
  'status-up': '#1a7f37',
  'status-up-text': '#1a7f37',
  'status-stale': '#b58900',
  'status-stale-text': '#6f5400',
  // BUSY (ADR-0011 C-320, docs/15 §6.4): alive but paused, purple with an hourglass.
  'status-busy': '#7b3fb5',
  'status-busy-text': '#5e2d91',
  'status-down': '#c62828',
  'status-down-text': '#c62828',
  'status-warn': '#e65100',
  'status-warn-text': '#a33a00',
  'status-unknown': '#6b7280',
  'status-unknown-text': '#4b5563',
  // Status tints (docs/15 §13.1): the faint face and border of a card, row or pill in a status.
  // The -text colours above stay >= 4.5:1 on their tint (tokens.test.ts).
  'status-up-bg': '#edf7f0',
  'status-up-border': '#b7d9c1',
  'status-warn-bg': '#fffaf5',
  'status-warn-border': '#f3c9a8',
  'status-warn-pill-bg': '#fff3e8',
  'status-stale-bg': '#fffdf5',
  'status-stale-border': '#ead9a0',
  'status-busy-bg': '#f8f4fd',
  'status-busy-border': '#d6c2ee',
  'status-down-bg': '#fff6f5',
  'status-down-border': '#f0b4ae',
  // XLog points (docs/15 §7.2; ui/src/xlog keeps its own copy, WO-04 PoC).
  'point-normal': '#3b82f6',
  'point-slow': '#f59e0b',
  'point-error': '#dc2626',
  // Alert severity (docs/15 §13).
  'sev-warn': '#d97706',
  'sev-warn-text': '#9c4a00',
  // Solid warning badge face under color-on-primary text (a count of warning alerts).
  'sev-warn-solid': '#9c4a00',
  'sev-critical': '#b91c1c',
  'sev-critical-text': '#b91c1c',
  // Profile step types (docs/15 §13, transaction detail).
  'step-sql': '#2563eb',
  'step-dbc': '#0ea5e9',
  'step-http': '#7c3aed',
  'step-method': '#64748b',
  'step-async': '#0d9488',
  'step-error': '#dc2626',
  // Deltas: good / bad direction per metric (docs/15 §6.2). Always shown with an arrow and sign.
  'delta-good': '#1a7f37',
  'delta-bad': '#c62828',
  'delta-neutral': '#4b5563',
  // Collection outage shading (C-5, D-18): hatched grey.
  'outage-hatch': '#8b929c',
  'outage-bg': '#f1f2f4',
  // Chart series (8, distinguishable on white, each >= 3:1 against the background; legends always
  // name the series, so colour vision differences never hide which line is which).
  'series-1': '#2f6feb',
  'series-2': '#c2410c',
  'series-3': '#15803d',
  'series-4': '#7c3aed',
  'series-5': '#0f8f8a',
  'series-6': '#be185d',
  'series-7': '#a16207',
  'series-8': '#475569',
  // XLog colour-by-instance / top-services palette (docs/15 §7.2: 12 colours + grey, Gate 0 C-9,
  // WO-33). Adjacent pairs pass the CVD and normal-vision separation checks on white; the legend
  // and the summary always name each entity, so colour is never the only cue (docs/15 §13).
  'xlog-cat-1': '#2a78d6',
  'xlog-cat-2': '#eb6834',
  'xlog-cat-3': '#1baf7a',
  'xlog-cat-4': '#eda100',
  'xlog-cat-5': '#e87ba4',
  'xlog-cat-6': '#008300',
  'xlog-cat-7': '#6250d6',
  'xlog-cat-8': '#e34948',
  'xlog-cat-9': '#2fa4c8',
  'xlog-cat-10': '#a8551c',
  'xlog-cat-11': '#7c9c00',
  'xlog-cat-12': '#b54bc4',
  'xlog-cat-other': '#9ca3af',
  // Chart chrome.
  'chart-grid': '#eceef1',
  'chart-axis': '#5f6774',
  // XLog canvas chrome (xlog/renderer.ts): axis labels, axis lines, hover ring.
  'xlog-axis-text': '#6b7280',
  'xlog-axis-line': '#c3c7cf',
  'xlog-hover-ring': '#111827',
  // Comparison baselines (grey dashed) and the custom dashboard editing canvas.
  'chart-baseline': '#b8c0cc',
  'color-edit-canvas': '#e7ebf1',
  'color-edit-handle': '#9aa4b2',
  'color-drop-target': '#9fb6e8',
  // Code highlighting (CodeBlock), on the surface colour.
  'code-keyword': '#7239c9',
  'code-string': '#0a6e31',
  'code-number': '#9a4209',
  'code-error': '#a61b1b',
  'code-key': '#1f4fae',
} as const;

export type ColorToken = keyof typeof colorTokens;

/**
 * Dark theme colours (ADR-0010 C-271), the same names as `colorTokens`. tokens.css declares them
 * under `prefers-color-scheme: dark` (unless the page chose light) and `:root[data-theme='dark']`;
 * tokens.test.ts checks both blocks against this map and the same WCAG pairs as the light theme.
 */
export const darkColorTokens: Readonly<Record<ColorToken, string>> = {
  // Surfaces: canvas (page) < card (color-bg) < surface (a recessed area of a card: table header,
  // code, segment track) < overlay (popups, dialogs) < raised (chosen segment). Near black, never
  // #000; borders soft; text off-white.
  'color-bg': '#161a20',
  'color-surface': '#1c2128',
  'color-surface-muted': '#1a1f25',
  'color-raised': '#2a313b',
  'color-overlay': '#1f242c',
  'color-border': '#2b313a',
  'color-border-strong': '#6c7583',
  'color-text': '#e2e6ec',
  'color-text-muted': '#9aa3b0',
  // The primary fill keeps white text at 4.5:1, so it stays the light theme's blue; links, focus
  // rings, selection and the first series use lighter blues that read on a dark card.
  'color-primary': '#2f6feb',
  'color-primary-text': '#7aaaff',
  'color-primary-hover': '#2459c4',
  'color-on-primary': '#ffffff',
  'color-focus': '#5b9bff',
  'color-hover': '#242a33',
  'color-selected': '#1c2c48',
  'color-disabled-bg': '#1f242b',
  'color-disabled-border': '#323944',
  'color-disabled-text': '#6b7380',
  'color-inverse-bg': '#2d3440',
  'color-inverse-text': '#f1f4f8',
  'color-inverse-muted': '#b6bec9',
  'color-canvas': '#0e1116',
  'color-page': '#0e1116',
  'color-backdrop-start': '#0e1116',
  'color-backdrop-end': '#131820',
  // Navigation chrome: a navy column next to the neutral canvas, so it still reads as navigation.
  'color-ink': '#111a2b',
  'color-ink-hover': '#1a2439',
  'color-ink-active': '#22314d',
  'color-ink-border': '#233049',
  'color-ink-text': '#b9c3d3',
  'color-ink-text-strong': '#f1f4f9',
  'color-ink-muted': '#8592a8',
  'color-ink-accent': '#79a6ff',
  // Notices: dark tinted faces, light text of the same hue.
  'color-info-bg': '#142139',
  'color-info-text': '#9bbcff',
  'color-warning-bg': '#28210f',
  'color-warning-text': '#efc860',
  'color-error-bg': '#2d1618',
  'color-error-text': '#ff9a93',
  'color-info-border': '#2b4373',
  'color-warning-border': '#5a4a1d',
  'color-error-border': '#6b2d2e',
  // Status: the dot colours lifted to >= 3:1 on a dark card; labels lighter still (>= 4.5:1).
  'status-up': '#3fb86a',
  'status-up-text': '#5dcf88',
  'status-stale': '#d2a630',
  'status-stale-text': '#e6c35c',
  'status-busy': '#b07ee8',
  'status-busy-text': '#c9a3f2',
  'status-down': '#d63a40',
  'status-down-text': '#ff8a84',
  'status-warn': '#ef7a2c',
  'status-warn-text': '#ffa064',
  'status-unknown': '#858d9a',
  'status-unknown-text': '#a8b0bc',
  // Status tints: a faint hue on the card (contrast < 1.15 against it), border and dot stronger.
  'status-up-bg': '#14241b',
  'status-up-border': '#285a3c',
  'status-warn-bg': '#271b12',
  'status-warn-border': '#6b3e1f',
  'status-warn-pill-bg': '#33210f',
  'status-stale-bg': '#242010',
  'status-stale-border': '#5f501d',
  'status-busy-bg': '#1f1729',
  'status-busy-border': '#4e3570',
  'status-down-bg': '#2a1719',
  'status-down-border': '#702d30',
  // XLog points.
  'point-normal': '#4f94f8',
  'point-slow': '#f5a524',
  'point-error': '#f0505a',
  // Alert severity. sev-critical and status-down also take white text (badges, danger buttons).
  'sev-warn': '#e8962e',
  'sev-warn-text': '#f5b25f',
  'sev-warn-solid': '#a64f05',
  'sev-critical': '#cf3238',
  'sev-critical-text': '#ff8a84',
  // Profile step types.
  'step-sql': '#5b9bff',
  'step-dbc': '#38bdf8',
  'step-http': '#a78bfa',
  'step-method': '#5f6b7d',
  'step-async': '#2dc8b4',
  'step-error': '#f0505a',
  // Deltas.
  'delta-good': '#5dcf88',
  'delta-bad': '#ff8a84',
  'delta-neutral': '#a8b0bc',
  // Collection outage shading.
  'outage-hatch': '#6a7380',
  'outage-bg': '#1d2128',
  // Chart series: the same hues as the light theme, lighter, each >= 3:1 on a dark card.
  'series-1': '#5b9bff',
  'series-2': '#f0884a',
  'series-3': '#4cc38a',
  'series-4': '#b18cff',
  'series-5': '#36c2c8',
  'series-6': '#f06da6',
  'series-7': '#dcb03c',
  'series-8': '#97a3b6',
  // XLog colour-by-instance / top-services palette; 'other' grey stays dimmer than every colour.
  'xlog-cat-1': '#4f97ec',
  'xlog-cat-2': '#f07a46',
  'xlog-cat-3': '#2fc48e',
  'xlog-cat-4': '#f2b322',
  'xlog-cat-5': '#f08fb4',
  'xlog-cat-6': '#46b246',
  'xlog-cat-7': '#958af2',
  'xlog-cat-8': '#f06463',
  'xlog-cat-9': '#4bbbe0',
  'xlog-cat-10': '#d0844a',
  'xlog-cat-11': '#a6c23a',
  'xlog-cat-12': '#cf77dc',
  'xlog-cat-other': '#5d6573',
  // Chart chrome: a grid that whispers, axis text >= 4.5:1.
  'chart-grid': '#232932',
  'chart-axis': '#959eab',
  'xlog-axis-text': '#959eab',
  'xlog-axis-line': '#3a414c',
  'xlog-hover-ring': '#f1f4f8',
  'chart-baseline': '#5a6370',
  'color-edit-canvas': '#0b0e12',
  'color-edit-handle': '#5c6573',
  'color-drop-target': '#3b5d9e',
  // Code highlighting, on the surface colour.
  'code-keyword': '#c4a1ff',
  'code-string': '#7edca4',
  'code-number': '#f5ad6e',
  'code-error': '#ff8a84',
  'code-key': '#9cc1ff',
};

/** The colour tokens of a theme. */
export type ColorScheme = 'light' | 'dark';

export const themeColorTokens: Readonly<Record<ColorScheme, Readonly<Record<ColorToken, string>>>> =
  {
    light: colorTokens,
    dark: darkColorTokens,
  };

/** Chart series colours in legend order. */
export const seriesColors: readonly string[] = [
  colorTokens['series-1'],
  colorTokens['series-2'],
  colorTokens['series-3'],
  colorTokens['series-4'],
  colorTokens['series-5'],
  colorTokens['series-6'],
  colorTokens['series-7'],
  colorTokens['series-8'],
];

/** Spacing scale in px (docs/15 §13). */
export const spaceTokens = {
  'space-1': 4,
  'space-2': 8,
  'space-3': 12,
  'space-4': 16,
  'space-6': 24,
} as const;

/**
 * Font sizes in px (docs/15 §13, ADR-0010 C-283 (3)): nothing below 12px, body and table body
 * 14px. tokens.test.ts keeps tokens.css identical and the minimum at 12.
 */
export const fontSizeTokens = {
  'fs-xs': 12,
  'fs-sm': 13,
  'fs-md': 14,
  'fs-lg': 16,
  'fs-xl': 22,
  // Section and card titles, key figures, the big-number widget (docs/15 §13.1).
  'fs-title': 15,
  'fs-kpi': 24,
  'fs-display': 36,
} as const;

/** The smallest text size anywhere, chart axes and canvas labels included (C-283 (3)). */
export const MIN_FONT_SIZE = 12;

/**
 * Line heights (C-283 (3)): px heights for single-line boxes of each size step, ratios for text
 * that wraps (Korean prose >= 1.5, tables >= 1.4).
 */
export const lineHeightTokens = {
  'lh-xs': '18px',
  'lh-sm': '20px',
  'lh-md': '22px',
  'lh-title': '22px',
  'lh-lg': '24px',
  'lh-tight': '1.25',
  'lh-table': '1.45',
  'lh-body': '1.5',
  'lh-prose': '1.6',
} as const;

/** A canvas font of a size token (chart axes, XLog labels): system UI fonts, never below 12px. */
export function canvasFont(size: keyof typeof fontSizeTokens = 'fs-xs', weight = 400): string {
  const px = Math.max(MIN_FONT_SIZE, fontSizeTokens[size]);
  return `${weight === 400 ? '' : `${String(weight)} `}${String(px)}px ${fontFamilies.sans}`;
}

/**
 * Font stacks. No font is bundled (C-169): system UI fonts with Korean fallbacks; nothing is
 * loaded from another origin (O-P03).
 */
export const fontFamilies = {
  sans: 'system-ui, -apple-system, "Segoe UI", Roboto, "Noto Sans KR", "Apple SD Gothic Neo", "Malgun Gothic", sans-serif',
  mono: 'ui-monospace, SFMono-Regular, Menlo, Consolas, "Liberation Mono", "D2Coding", monospace',
} as const;

/**
 * Radius, control and row heights in px (docs/15 §13). Rows (C-283 (4)): comfortable 32px by
 * default, dense tables 24px, the compact 20px rows of the overview status table only.
 */
export const shapeTokens = {
  radius: 6,
  'control-h': 32,
  'control-h-dense': 22,
  'row-h': 32,
  'row-h-dense': 24,
  'row-h-compact': 20,
} as const;

/** Layout constants in px (docs/15 §13): top bar, side menu, content padding, minimum width. */
export const layout = {
  topBarHeight: 48,
  menuWidth: 200,
  menuCollapsedWidth: 56,
  contentPadding: 16,
  minWidth: 1366,
  minHeight: 768,
  focusRingWidth: 2,
} as const;

/**
 * Reads a colour token from the document (so the theme that is in effect, ADR-0010 C-271, also
 * colours canvas drawings). When the property is not set (tests, detached nodes, a stylesheet that
 * has not arrived yet) it falls back to the built-in value of the theme named by
 * `<html data-theme>` (state/theme.ts), light without one. Call it when drawing, not once at module
 * load.
 */
export function resolveColor(token: ColorToken, element?: Element | null): string {
  if (typeof window === 'undefined' || typeof document === 'undefined') {
    return colorTokens[token];
  }
  if (typeof window.getComputedStyle === 'function') {
    const target = element ?? document.documentElement;
    const value = window.getComputedStyle(target).getPropertyValue(`--${token}`).trim();
    if (value !== '') {
      return value;
    }
  }
  const scheme = document.documentElement.getAttribute('data-theme') === 'dark' ? 'dark' : 'light';
  return themeColorTokens[scheme][token];
}

/** Reads a colour token: `resolveColor` in the page, a fixed theme in tests. */
export type ColorReader = (token: ColorToken) => string;

/** A reader of one theme's built-in values (tests, defaults). */
export function themeColorReader(scheme: ColorScheme): ColorReader {
  const tokens = themeColorTokens[scheme];
  return (token) => tokens[token];
}

/** `rgba(r, g, b, alpha)` of a `#rrggbb` colour (translucent fills drawn from a token). */
export function withAlpha(hex: string, alpha: number): string {
  const [r, g, b] = parseHexColor(hex);
  return `rgba(${String(r)}, ${String(g)}, ${String(b)}, ${String(alpha)})`;
}

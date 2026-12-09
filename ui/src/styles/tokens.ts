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
  'color-surface': '#f6f8fb',
  'color-surface-muted': '#f2f5f9',
  // Elevation above a card: a raised part inside it (chosen segment, switch thumb) and overlays
  // (popups, tooltips, dialogs, drawers, the sign-in panel). White here; lighter steps when dark.
  'color-raised': '#ffffff',
  'color-overlay': '#ffffff',
  'color-border': '#e1e6ee',
  // Control boundaries (inputs, selects, table header rule): 3.30:1 on color-bg and 3.11:1 on
  // color-surface, WCAG 1.4.11 (ADR-0010 C-192 (2); was #c3c7cf, 1.69:1).
  'color-border-strong': '#848ea0',
  'color-text': '#18212f',
  'color-text-muted': '#586377',
  'color-primary': '#2b67ee',
  'color-primary-text': '#1d56d6',
  // A filled primary button under the pointer (white text stays >= 4.5:1).
  'color-primary-hover': '#1d56d6',
  'color-on-primary': '#ffffff',
  'color-focus': '#2b67ee',
  'color-hover': '#eef3fa',
  'color-selected': '#e6eeff',
  // Disabled controls: a filled grey face (WCAG 1.4.3 exempts inactive controls; the face, not the
  // text, tells disabled from enabled).
  'color-disabled-bg': '#f1f3f7',
  'color-disabled-border': '#d4d9e2',
  'color-disabled-text': '#8a92a0',
  // Inverse surfaces: the dark tooltips of the XLog canvas.
  'color-inverse-bg': '#18212f',
  'color-inverse-text': '#ffffff',
  'color-inverse-muted': '#c3c9d4',
  // Page canvas behind the cards of the shell (charts, tables and panels sit on color-bg).
  'color-canvas': '#edf0f5',
  // The document's own background (pages without the shell: sign-in, kiosk, session expired).
  'color-page': '#ffffff',
  // Backdrop gradient of the sign-in and setup pages.
  'color-backdrop-start': '#f6f8fb',
  'color-backdrop-end': '#e8eef7',
  // Navigation chrome: the brand block and the side menu, one dark column (docs/15 §3.3).
  'color-ink': '#121d33',
  'color-ink-hover': '#1b2944',
  'color-ink-active': '#233a63',
  'color-ink-border': '#26365a',
  'color-ink-text': '#c5cfe0',
  'color-ink-text-strong': '#ffffff',
  'color-ink-muted': '#8c9ab3',
  'color-ink-accent': '#6fa0ff',
  // Notice backgrounds and their text (banners, partial-result strip, error state).
  'color-info-bg': '#edf3ff',
  'color-info-text': '#1d4bb0',
  'color-warning-bg': '#fff7e0',
  'color-warning-text': '#6b5000',
  'color-error-bg': '#fdedeb',
  'color-error-text': '#a41d1d',
  // Notice borders (components/Notice.tsx).
  'color-info-border': '#c2d4f8',
  'color-warning-border': '#ebd79a',
  'color-error-border': '#f2b3ac',
  // Instance status (docs/15 §6.4, C-8). Dots use the base colour, labels the -text colour.
  'status-up': '#1f9d55',
  'status-up-text': '#157a3d',
  'status-stale': '#b98400',
  'status-stale-text': '#6b5000',
  // BUSY (ADR-0011 C-320, docs/15 §6.4): alive but paused, purple with an hourglass.
  'status-busy': '#8146c7',
  'status-busy-text': '#6131a0',
  'status-down': '#d92d20',
  'status-down-text': '#c42b22',
  'status-warn': '#e8620c',
  'status-warn-text': '#a63d00',
  'status-unknown': '#6b7385',
  'status-unknown-text': '#4c5566',
  // Status tints (docs/15 §13.1): the faint face and border of a card, row or pill in a status.
  // The -text colours above stay >= 4.5:1 on their tint (tokens.test.ts).
  'status-up-bg': '#effaf3',
  'status-up-border': '#b3dfc3',
  'status-warn-bg': '#fff8f2',
  'status-warn-border': '#f5c9a5',
  'status-warn-pill-bg': '#fff1e5',
  'status-stale-bg': '#fffcf0',
  'status-stale-border': '#ecd896',
  'status-busy-bg': '#f7f2fd',
  'status-busy-border': '#d5c1ef',
  'status-down-bg': '#fff5f4',
  'status-down-border': '#f3b5ae',
  // XLog points (docs/15 §7.2; ui/src/xlog keeps its own copy, WO-04 PoC).
  'point-normal': '#3b82f6',
  'point-slow': '#f59e0b',
  'point-error': '#dc2626',
  // Alert severity (docs/15 §13).
  'sev-warn': '#d97706',
  'sev-warn-text': '#9a4800',
  // Solid warning badge face under color-on-primary text (a count of warning alerts).
  'sev-warn-solid': '#9a4800',
  'sev-critical': '#d92d20',
  'sev-critical-text': '#c42b22',
  // Profile step types (docs/15 §13, transaction detail).
  'step-sql': '#2b67ee',
  'step-dbc': '#0ea5e9',
  'step-http': '#7c3aed',
  'step-method': '#64748b',
  'step-async': '#0d9488',
  'step-error': '#dc2626',
  // Deltas: good / bad direction per metric (docs/15 §6.2). Always shown with an arrow and sign.
  'delta-good': '#157a3d',
  'delta-bad': '#c42b22',
  'delta-neutral': '#4c5566',
  // Collection outage shading (C-5, D-18): hatched grey.
  'outage-hatch': '#8a93a1',
  'outage-bg': '#f1f3f6',
  // Chart series (8, distinguishable on white, each >= 3:1 against the background; legends always
  // name the series, so colour vision differences never hide which line is which).
  'series-1': '#2b67ee',
  'series-2': '#e8620c',
  'series-3': '#13a05f',
  'series-4': '#7a4be8',
  'series-5': '#0e9aa7',
  'series-6': '#db2f78',
  'series-7': '#c17d06',
  'series-8': '#5f6d84',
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
  'chart-grid': '#edf0f4',
  'chart-axis': '#586377',
  // XLog canvas chrome (xlog/renderer.ts): axis labels, axis lines, hover ring.
  'xlog-axis-text': '#6b7385',
  'xlog-axis-line': '#c5cbd6',
  'xlog-hover-ring': '#111827',
  // Comparison baselines (grey dashed) and the custom dashboard editing canvas.
  'chart-baseline': '#b6bfcc',
  'color-edit-canvas': '#e6eaf1',
  'color-edit-handle': '#98a2b3',
  'color-drop-target': '#9db5ea',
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
  'color-bg': '#111a29',
  'color-surface': '#162132',
  'color-surface-muted': '#141e2e',
  'color-raised': '#243149',
  'color-overlay': '#172234',
  'color-border': '#233049',
  'color-border-strong': '#68748c',
  'color-text': '#e4e9f2',
  'color-text-muted': '#99a5ba',
  // The primary fill keeps white text at 4.5:1, so it stays the light theme's blue; links, focus
  // rings, selection and the first series use lighter blues that read on a dark card.
  'color-primary': '#2b67ee',
  'color-primary-text': '#7eaaff',
  'color-primary-hover': '#2257d0',
  'color-on-primary': '#ffffff',
  'color-focus': '#5d97ff',
  'color-hover': '#1d2a40',
  'color-selected': '#1a2f57',
  'color-disabled-bg': '#172131',
  'color-disabled-border': '#2a3650',
  'color-disabled-text': '#69758b',
  'color-inverse-bg': '#26324a',
  'color-inverse-text': '#f1f5fb',
  'color-inverse-muted': '#b5c0d2',
  'color-canvas': '#0a101c',
  'color-page': '#0a101c',
  'color-backdrop-start': '#0a101c',
  'color-backdrop-end': '#0f1828',
  // Navigation chrome: a navy column next to the neutral canvas, so it still reads as navigation.
  'color-ink': '#0d1527',
  'color-ink-hover': '#17233b',
  'color-ink-active': '#1f3459',
  'color-ink-border': '#1d2a44',
  'color-ink-text': '#b6c2d6',
  'color-ink-text-strong': '#f2f6fc',
  'color-ink-muted': '#8291ab',
  'color-ink-accent': '#6fa0ff',
  // Notices: dark tinted faces, light text of the same hue.
  'color-info-bg': '#12213d',
  'color-info-text': '#9fc0ff',
  'color-warning-bg': '#261f0e',
  'color-warning-text': '#efc860',
  'color-error-bg': '#2b1519',
  'color-error-text': '#ff9b94',
  'color-info-border': '#284375',
  'color-warning-border': '#574719',
  'color-error-border': '#682b30',
  // Status: the dot colours lifted to >= 3:1 on a dark card; labels lighter still (>= 4.5:1).
  'status-up': '#34c274',
  'status-up-text': '#5fd68f',
  'status-stale': '#d9ad32',
  'status-stale-text': '#e9c65e',
  'status-busy': '#b283ee',
  'status-busy-text': '#cba8f4',
  'status-down': '#d8393a',
  'status-down-text': '#ff8c86',
  'status-warn': '#f5822f',
  'status-warn-text': '#ffa366',
  'status-unknown': '#8590a3',
  'status-unknown-text': '#a9b3c4',
  // Status tints: a faint hue on the card (contrast < 1.15 against it), border and dot stronger.
  'status-up-bg': '#122523',
  'status-up-border': '#25583f',
  'status-warn-bg': '#241c1c',
  'status-warn-border': '#6b3f22',
  'status-warn-pill-bg': '#30221a',
  'status-stale-bg': '#1f1f1c',
  'status-stale-border': '#5d4f20',
  'status-busy-bg': '#1b1832',
  'status-busy-border': '#4c3771',
  'status-down-bg': '#251723',
  'status-down-border': '#6d2c34',
  // XLog points.
  'point-normal': '#4f94f8',
  'point-slow': '#f5a524',
  'point-error': '#f0505a',
  // Alert severity. sev-critical and status-down also take white text (badges, danger buttons).
  'sev-warn': '#e8962e',
  'sev-warn-text': '#f5b25f',
  'sev-warn-solid': '#a64f05',
  'sev-critical': '#d6343a',
  'sev-critical-text': '#ff8c86',
  // Profile step types.
  'step-sql': '#5b95ff',
  'step-dbc': '#38bdf8',
  'step-http': '#a78bfa',
  'step-method': '#5f6b7d',
  'step-async': '#2dc8b4',
  'step-error': '#f0505a',
  // Deltas.
  'delta-good': '#5fd68f',
  'delta-bad': '#ff8c86',
  'delta-neutral': '#a9b3c4',
  // Collection outage shading.
  'outage-hatch': '#66728a',
  'outage-bg': '#172131',
  // Chart series: the same hues as the light theme, lighter, each >= 3:1 on a dark card.
  'series-1': '#5b95ff',
  'series-2': '#ff8a3d',
  'series-3': '#3ecf8e',
  'series-4': '#a685ff',
  'series-5': '#2ec5d3',
  'series-6': '#ff6aa8',
  'series-7': '#f2b93b',
  'series-8': '#9aa7bd',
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
  'xlog-cat-other': '#56637a',
  // Chart chrome: a grid that whispers, axis text >= 4.5:1.
  'chart-grid': '#1a2539',
  'chart-axis': '#99a5ba',
  'xlog-axis-text': '#99a5ba',
  'xlog-axis-line': '#34415a',
  'xlog-hover-ring': '#f1f5fb',
  'chart-baseline': '#56637a',
  'color-edit-canvas': '#070c16',
  'color-edit-handle': '#5a6880',
  'color-drop-target': '#3a5ca0',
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
  // The screen title: 20px (visual language v2, ADR-0011 C-324: 22px bold Hangul read heavy next
  // to the 15px card titles; Korean monitoring consoles keep the title compact).
  'fs-xl': 20,
  // Section and card titles, key figures (26px, v2), the big-number widget (docs/15 §13.1).
  'fs-title': 15,
  'fs-kpi': 26,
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
 * Font stacks (visual language v2, ADR-0011 C-324, docs/15 §13.2). No font is bundled (C-169):
 * installed fonts are named in order, Korean first, and nothing is loaded from another origin
 * (O-P03). Pretendard (if the viewer installed it) sets Hangul and Latin in one family; without it
 * Latin and figures take the platform UI face (Segoe UI, San Francisco) and Hangul the platform's
 * Korean face (Malgun Gothic, Apple SD Gothic Neo, Noto Sans KR). `system-ui` comes last: on Korean
 * Windows it resolves to Malgun Gothic, whose Latin letters and figures are wider and lighter than
 * Segoe UI's (a mixed, uneven line next to Hangul).
 */
export const fontFamilies = {
  sans: '"Pretendard Variable", Pretendard, -apple-system, BlinkMacSystemFont, "Segoe UI", "Apple SD Gothic Neo", "Noto Sans KR", "Noto Sans CJK KR", "Malgun Gothic", Roboto, system-ui, sans-serif',
  mono: 'ui-monospace, SFMono-Regular, Menlo, Consolas, "D2Coding", "Liberation Mono", monospace',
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

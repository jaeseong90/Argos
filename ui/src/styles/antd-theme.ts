// SPDX-License-Identifier: Apache-2.0
//
// Ant Design theme built from the design tokens (docs/15 §13, styles/tokens.ts). src/app passes it
// to <ConfigProvider theme={...} csp={{ nonce }}> (app/AntdRoot.tsx), with Ant Design's dark
// algorithm added for the dark theme (ADR-0010 C-271). This module does not import antd (the lint
// keeps antd imports inside src/components and src/app); the returned object is a plain literal
// that is assignable to antd's ThemeConfig, which components/antdTheme.test.tsx checks with the
// real type. The colours come from a reader: in the page the current CSS values (resolveColor, read
// again on every theme change), in tests the built-in values of a theme.

import {
  fontFamilies,
  fontSizeTokens,
  shapeTokens,
  themeColorReader,
  type ColorReader,
  type ColorScheme,
} from './tokens';

/** Options of the theme. */
export interface AntdThemeOptions {
  /** Reduced motion turns off Ant Design animations (prefers-reduced-motion). */
  readonly reducedMotion?: boolean;
  /** The theme in effect (default light). The caller adds Ant Design's dark algorithm for dark. */
  readonly scheme?: ColorScheme;
  /** Where the colours come from (default: the built-in values of `scheme`). */
  readonly color?: ColorReader;
}

/** Ant Design theme from the design tokens; `motion: false` when reduced motion is requested. */
export function createAntdTheme(options: AntdThemeOptions = {}) {
  const scheme = options.scheme ?? 'light';
  const color = options.color ?? themeColorReader(scheme);
  const token = {
    colorPrimary: color('color-primary'),
    colorInfo: color('color-primary'),
    colorLink: color('color-primary-text'),
    colorSuccess: color('status-up'),
    colorWarning: color('status-stale'),
    colorError: color('status-down'),
    colorTextBase: color('color-text'),
    colorText: color('color-text'),
    colorTextSecondary: color('color-text-muted'),
    colorTextDescription: color('color-text-muted'),
    // Ant Design derives these from colorTextBase with alpha 0.45 (tertiary, icons) and 0.25
    // (quaternary, placeholders): 2.75:1 and 1.68:1 on white, below the 4.5:1 of docs/15 §13.
    // Placeholders (AppSelect, inputs), tertiary text, the quaternary select arrow and clear
    // icons, and icons use the muted text colour (>= 4.5:1 on color-bg and color-surface,
    // components/antdTheme.test.tsx).
    colorTextPlaceholder: color('color-text-muted'),
    colorTextTertiary: color('color-text-muted'),
    colorTextQuaternary: color('color-text-muted'),
    colorIcon: color('color-text-muted'),
    colorIconHover: color('color-text'),
    // One disabled face for every control (UI review round 4): the grey face, border and text of
    // the disabled tokens, the same as a disabled button, segmented control and time range picker
    // (components/controls.css). Ant Design would otherwise derive its own (a lighter fill and, in
    // the dark algorithm, a bluish border from the background). WCAG 1.4.3 exempts inactive
    // controls; the disabled text stays lighter than placeholders.
    colorTextDisabled: color('color-disabled-text'),
    colorBgContainerDisabled: color('color-disabled-bg'),
    colorBorderDisabled: color('color-disabled-border'),
    colorBgBase: color('color-bg'),
    colorBgContainer: color('color-bg'),
    // Dropdowns and popovers sit on the overlay level (white in the light theme).
    colorBgElevated: color('color-overlay'),
    colorBgLayout: color('color-surface'),
    colorBorder: color('color-border-strong'),
    colorBorderSecondary: color('color-border'),
    fontFamily: fontFamilies.sans,
    fontFamilyCode: fontFamilies.mono,
    // The type scale of C-283 (3): body 14px, small 13px (Ant Design's small size), large 16px;
    // its smallest text size is fontSizeSM (13px); only icon glyph sizes derive below it.
    fontSize: fontSizeTokens['fs-md'],
    fontSizeSM: fontSizeTokens['fs-sm'],
    fontSizeLG: fontSizeTokens['fs-lg'],
    borderRadius: shapeTokens.radius,
    // Controls are 32px everywhere (docs/15 §13.1), independent of the table row height.
    controlHeight: shapeTokens['control-h'],
    controlHeightSM: 24,
    lineWidthFocus: 2,
    motion: options.reducedMotion !== true,
  };
  // The chosen option of an open select in the primary text colour (with the check of
  // app/AntdRoot.tsx): its background alone is close to the hover colour.
  const components = { Select: { optionSelectedColor: color('color-primary-text') } };
  if (scheme === 'light') {
    // The light theme keeps Ant Design's derived hover, selection and tooltip colours.
    return { hashed: false, token, components };
  }
  return {
    // One Ant Design version in the bundle: no hashed class names needed.
    hashed: false,
    components,
    token: {
      ...token,
      // The dark algorithm derives these from its own neutral greys; the shell's tokens keep
      // tooltips, option hover and the chosen option in the same layers as the rest of the page.
      colorBgSpotlight: color('color-inverse-bg'),
      colorTextLightSolid: color('color-on-primary'),
      controlItemBgHover: color('color-hover'),
      controlItemBgActive: color('color-selected'),
      controlItemBgActiveHover: color('color-selected'),
    },
  };
}

/** The media query of docs/15 §13: animations are removed when it matches. */
export const REDUCED_MOTION_QUERY = '(prefers-reduced-motion: reduce)';

/** True when the user asked the system to minimise motion. False when matchMedia is missing. */
export function prefersReducedMotion(win?: {
  readonly matchMedia?: Window['matchMedia'];
}): boolean {
  type MediaSource = { readonly matchMedia?: Window['matchMedia'] };
  const target = win ?? (globalThis as { readonly window?: MediaSource }).window;
  if (target?.matchMedia === undefined) {
    return false;
  }
  return target.matchMedia(REDUCED_MOTION_QUERY).matches;
}

// SPDX-License-Identifier: Apache-2.0
import { theme, type ThemeConfig } from 'antd';
import { describe, expect, it } from 'vitest';

import { createAntdTheme } from '../styles/antd-theme';
import {
  compositeOver,
  contrastRatio,
  MIN_NON_TEXT_CONTRAST,
  MIN_TEXT_CONTRAST,
} from '../styles/contrast';
import {
  colorTokens,
  darkColorTokens,
  fontFamilies,
  fontSizeTokens,
  shapeTokens,
} from '../styles/tokens';

/** Requirement of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-U13' };

describe('Ant Design theme from the design tokens (docs/15 §13)', () => {
  it('is a ThemeConfig that Ant Design resolves to the token values', () => {
    // Type check against the real Ant Design type (styles/ may not import antd).
    const config: ThemeConfig = createAntdTheme();
    const token = theme.getDesignToken(config);
    expect(token.colorPrimary).toBe(colorTokens['color-primary']);
    expect(token.colorText).toBe(colorTokens['color-text']);
    expect(token.colorTextSecondary).toBe(colorTokens['color-text-muted']);
    expect(token.colorError).toBe(colorTokens['status-down']);
    expect(token.colorSuccess).toBe(colorTokens['status-up']);
    expect(token.fontFamily).toBe(fontFamilies.sans);
    expect(token.fontSize).toBe(fontSizeTokens['fs-md']);
    expect(token.borderRadius).toBe(shapeTokens.radius);
    expect(token.lineWidthFocus).toBe(2);
    expect(token.motion).toBe(true);
  });

  it('turns Ant Design motion off for prefers-reduced-motion', () => {
    expect(theme.getDesignToken(createAntdTheme({ reducedMotion: true })).motion).toBe(false);
  });
});

/** Contrast of a (possibly translucent) token colour on an opaque background token. */
function contrastOn(foreground: string, background: string): number {
  const opaqueBackground = compositeOver(background, '#ffffff');
  return contrastRatio(compositeOver(foreground, opaqueBackground), opaqueBackground);
}

describe('Ant Design derived colours meet the contrast of docs/15 §13 (WCAG 1.4.3, 1.4.11)', () => {
  const token = theme.getDesignToken(createAntdTheme());
  /** Backgrounds Ant Design paints text and icons on: inputs and popups, and the page layout. */
  const backgrounds = {
    colorBgContainer: token.colorBgContainer,
    colorBgElevated: token.colorBgElevated,
    colorBgLayout: token.colorBgLayout,
  };
  /** Text tokens, including the ones Ant Design derives with alpha (placeholder, tertiary). */
  const textTokens = [
    'colorText',
    'colorTextSecondary',
    'colorTextTertiary',
    'colorTextQuaternary',
    'colorTextPlaceholder',
    'colorTextDescription',
    'colorTextLabel',
    'colorTextHeading',
  ] as const;
  const iconTokens = ['colorIcon', 'colorIconHover'] as const;

  it.each(Object.entries(backgrounds))(
    'keeps text (also placeholders) at 4.5:1 and icons at 3:1 on %s',
    (backgroundName, background) => {
      for (const name of textTokens) {
        const ratio = contrastOn(token[name], background);
        expect(
          ratio,
          `${name} ${token[name]} on ${backgroundName} = ${ratio.toFixed(2)}`,
        ).toBeGreaterThanOrEqual(MIN_TEXT_CONTRAST);
      }
      for (const name of iconTokens) {
        const ratio = contrastOn(token[name], background);
        expect(
          ratio,
          `${name} ${token[name]} on ${backgroundName} = ${ratio.toFixed(2)}`,
        ).toBeGreaterThanOrEqual(MIN_NON_TEXT_CONTRAST);
      }
    },
  );

  it('gives disabled controls the one disabled face, its text lighter than placeholders (round 4)', () => {
    // The same grey face, border and text as a disabled button, segmented control and time range
    // picker (controls.css), never Ant Design's own derived fill and border.
    expect(token.colorBgContainerDisabled).toBe(colorTokens['color-disabled-bg']);
    expect(token.colorBorderDisabled).toBe(colorTokens['color-disabled-border']);
    expect(token.colorTextDisabled).toBe(colorTokens['color-disabled-text']);
    for (const background of [...Object.values(backgrounds), token.colorBgContainerDisabled]) {
      expect(contrastOn(token.colorTextDisabled, background)).toBeLessThan(
        contrastOn(token.colorTextPlaceholder, background),
      );
    }
  });

  it('would catch the alpha-derived defaults: Ant Design without the overrides fails the check', () => {
    // Positive control of the check above: the defaults that were in place before (placeholder
    // 25 %, tertiary and icons 45 % of the text colour) fail it.
    const defaults = theme.getDesignToken({
      token: { colorTextBase: colorTokens['color-text'], colorBgBase: colorTokens['color-bg'] },
    });
    expect(contrastOn(defaults.colorTextPlaceholder, colorTokens['color-bg'])).toBeLessThan(
      MIN_TEXT_CONTRAST,
    );
    expect(contrastOn(defaults.colorTextTertiary, colorTokens['color-bg'])).toBeLessThan(
      MIN_TEXT_CONTRAST,
    );
    expect(contrastOn(defaults.colorIcon, colorTokens['color-bg'])).toBeLessThan(
      MIN_NON_TEXT_CONTRAST,
    );
  });
});

describe('Ant Design in the dark theme (ADR-0010 C-271)', () => {
  // What app/AntdRoot.tsx passes for the dark theme: the dark tokens plus the dark algorithm.
  const config: ThemeConfig = {
    ...createAntdTheme({ scheme: 'dark' }),
    algorithm: theme.darkAlgorithm,
  };
  const token = theme.getDesignToken(config);

  it('keeps the shell layers and the token colours under the dark algorithm', () => {
    expect(token.colorBgContainer).toBe(darkColorTokens['color-bg']);
    expect(token.colorBgElevated).toBe(darkColorTokens['color-overlay']);
    expect(token.colorBgLayout).toBe(darkColorTokens['color-surface']);
    expect(token.colorText).toBe(darkColorTokens['color-text']);
    expect(token.colorTextPlaceholder).toBe(darkColorTokens['color-text-muted']);
    expect(token.colorBorder).toBe(darkColorTokens['color-border-strong']);
    expect(token.colorBgSpotlight).toBe(darkColorTokens['color-inverse-bg']);
    expect(token.controlItemBgActive).toBe(darkColorTokens['color-selected']);
    expect(token.controlItemBgHover).toBe(darkColorTokens['color-hover']);
    // The disabled face of the dark tokens, not the dark algorithm's bluish derived border.
    expect(token.colorBgContainerDisabled).toBe(darkColorTokens['color-disabled-bg']);
    expect(token.colorBorderDisabled).toBe(darkColorTokens['color-disabled-border']);
    expect(token.colorTextDisabled).toBe(darkColorTokens['color-disabled-text']);
  });

  it.each([
    ['colorBgContainer', token.colorBgContainer],
    ['colorBgElevated', token.colorBgElevated],
    ['colorBgLayout', token.colorBgLayout],
    ['controlItemBgActive', token.controlItemBgActive],
    ['controlItemBgHover', token.controlItemBgHover],
  ])(
    'keeps text and placeholders at 4.5:1 and icons at 3:1 on %s',
    (backgroundName, background) => {
      for (const name of ['colorText', 'colorTextSecondary', 'colorTextPlaceholder'] as const) {
        const ratio = contrastOn(token[name], background);
        expect(
          ratio,
          `${name} ${token[name]} on ${backgroundName} = ${ratio.toFixed(2)}`,
        ).toBeGreaterThanOrEqual(MIN_TEXT_CONTRAST);
      }
      const icon = contrastOn(token.colorIcon, background);
      expect(icon, `colorIcon on ${backgroundName}`).toBeGreaterThanOrEqual(MIN_NON_TEXT_CONTRAST);
      // Tooltip text on the tooltip face.
      expect(contrastOn(token.colorTextLightSolid, token.colorBgSpotlight)).toBeGreaterThanOrEqual(
        MIN_TEXT_CONTRAST,
      );
    },
  );
});

describe('the chosen option of an open select and the chosen top bar application', () => {
  const light: ThemeConfig = createAntdTheme();
  const dark: ThemeConfig = {
    ...createAntdTheme({ scheme: 'dark' }),
    algorithm: theme.darkAlgorithm,
  };

  it.each([
    ['light', light, colorTokens],
    ['dark', dark, darkColorTokens],
  ] as const)(
    'shows the chosen option in the primary text colour at 4.5:1 on its face (%s)',
    (_, config, tokens) => {
      expect(config.components?.Select?.optionSelectedColor).toBe(tokens['color-primary-text']);
      const face = theme.getDesignToken(config).controlItemBgActive;
      expect(contrastOn(tokens['color-primary-text'], face)).toBeGreaterThanOrEqual(
        MIN_TEXT_CONTRAST,
      );
    },
  );

  it.each([
    ['light', colorTokens],
    ['dark', darkColorTokens],
  ] as const)(
    'keeps the chosen application of the top bar readable: primary text on the selection face (%s)',
    (_, tokens) => {
      // routes/shell.css .app-select--chosen
      expect(
        contrastOn(tokens['color-primary-text'], tokens['color-selected']),
      ).toBeGreaterThanOrEqual(MIN_TEXT_CONTRAST);
      expect(contrastOn(tokens['color-primary'], tokens['color-bg'])).toBeGreaterThanOrEqual(
        MIN_NON_TEXT_CONTRAST,
      );
    },
  );
});

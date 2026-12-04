// SPDX-License-Identifier: Apache-2.0
//
// The colour theme choice (ADR-0010 C-271): System, Light, Dark as one segmented control, in the
// account menu of the top bar and on the account page. The choice applies at once and is kept in
// this browser (state/theme.ts).
//
//   <ThemeSwitch ariaLabel={themeLabel} dense />
import { useTranslation } from 'react-i18next';

import { THEME_PREFERENCES, useTheme, type ThemePreference } from '../state/theme';

import { Segmented } from './Segmented';

const LABEL_KEYS = {
  system: 'theme.system',
  light: 'theme.light',
  dark: 'theme.dark',
} as const satisfies Record<ThemePreference, string>;

export interface ThemeSwitchProps {
  /** Accessible name of the group (the visible label next to it, if any). */
  readonly ariaLabel: string;
  /** 24px high (account menu). */
  readonly dense?: boolean;
  readonly className?: string;
  readonly 'data-testid'?: string;
}

export function ThemeSwitch({
  ariaLabel,
  dense = false,
  className,
  'data-testid': testId = 'theme-switch',
}: ThemeSwitchProps) {
  const { t } = useTranslation('common');
  const { preference, setPreference } = useTheme();
  return (
    <Segmented<ThemePreference>
      ariaLabel={ariaLabel}
      value={preference}
      onChange={setPreference}
      dense={dense}
      className={className}
      data-testid={testId}
      options={THEME_PREFERENCES.map((value) => ({
        value,
        label: t(LABEL_KEYS[value]),
        'data-testid': `${testId}-${value}`,
      }))}
    />
  );
}

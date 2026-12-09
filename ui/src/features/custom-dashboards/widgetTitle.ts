// SPDX-License-Identifier: Apache-2.0
//
// The title a widget card shows: its own, a template's default title in the screen language, or
// the name of its type. Shared by the dashboard view and the wall display (TV) mode.
import { useCallback } from 'react';
import { useTranslation } from 'react-i18next';

import type { Widget } from './definition';
import { templateTitleKey } from './templates';

export function useWidgetTitle(): (widget: Widget) => string {
  const { t, i18n } = useTranslation(['common', 'dashboards']);
  return useCallback(
    (widget: Widget): string => {
      const own = widget.title?.trim() ?? '';
      if (own === '') {
        return t(`dashboards:types.${widget.type}`);
      }
      // A template's default title is shown in the screen language (round 3).
      const key = templateTitleKey(own, (language, path) =>
        i18n.getResource(language, 'dashboards', path),
      );
      return key === null ? own : t(`dashboards:templates.widgets.${key}`);
    },
    [t, i18n],
  );
}

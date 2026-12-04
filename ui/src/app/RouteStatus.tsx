// SPDX-License-Identifier: Apache-2.0
import { useTranslation } from 'react-i18next';

/** Shown while a lazy route loads. */
export function RouteLoading() {
  const { t } = useTranslation();
  return (
    <p className="app" role="status">
      {t('route.loading')}
    </p>
  );
}

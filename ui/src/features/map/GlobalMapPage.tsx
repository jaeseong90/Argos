// SPDX-License-Identifier: Apache-2.0
//
// The map of an environment /map (docs/15 §9.15, F-U11): every application of the environment of
// the URL (every environment without one), the databases and hosts they call and the calls between
// them.
import { useTranslation } from 'react-i18next';

import { SafeText } from '../../components/SafeText';
import { CommonQ } from '../../state/urlState';
import { useUrlState } from '../../state/useUrlState';

import { MapScreen } from './MapScreen';

export function GlobalMapPage() {
  const { t } = useTranslation(['map', 'common']);
  const { state } = useUrlState(CommonQ);
  const env = state.env ?? null;
  // The environment goes back to the server as the query value (a plain string); the subtitle
  // renders the collected value through SafeText.
  const envParam: string | null = env === null ? null : String(env);
  return (
    <MapScreen
      scope={{ kind: 'env', env: envParam }}
      testId="global-map-page"
      title={t('map:title.env')}
      subtitle={
        env === null ? (
          t('map:subtitle.allEnvs')
        ) : (
          <>
            {t('map:subtitle.env')}
            <span className="map-page__env">
              <span className="map-page__env-label">{t('map:subtitle.envLabel')}</span>
              <SafeText value={env} />
            </span>
          </>
        )
      }
    />
  );
}

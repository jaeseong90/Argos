// SPDX-License-Identifier: Apache-2.0
//
// The map of one application /apps/:appId/map (docs/15 §9.15, F-U11): the application in the
// middle with the applications that call it on the left and those it calls on the right, its
// databases and external hosts; 1 hop, expandable to 2 (page state: the depth is not part of the
// screen's URL schema).
import { useState } from 'react';
import { useTranslation } from 'react-i18next';

import { useAppId } from '../../routes/navigation';

import type { MapDepth } from './data/mapApi';
import { MapScreen } from './MapScreen';

export function MapPage() {
  const { t } = useTranslation(['map', 'common']);
  const appId = useAppId();
  const [depth, setDepth] = useState<MapDepth>(1);
  const options: readonly { readonly value: MapDepth; readonly label: string }[] = [
    { value: 1, label: t('map:depth.one') },
    { value: 2, label: t('map:depth.two') },
  ];
  return (
    <MapScreen
      scope={{ kind: 'app', appId: appId ?? 0, depth }}
      testId="map-page"
      title={t('map:title.app')}
      subtitle={t('map:subtitle.app')}
      controls={
        <div
          className="segmented"
          role="radiogroup"
          aria-label={t('map:depth.label')}
          data-testid="map-depth"
        >
          {options.map((option) => {
            const checked = option.value === depth;
            return (
              <button
                key={option.value}
                type="button"
                role="radio"
                aria-checked={checked}
                className={`segmented__option${checked ? ' segmented__option--checked' : ''}`}
                onClick={() => {
                  setDepth(option.value);
                }}
                data-testid={`map-depth-${String(option.value)}`}
              >
                {option.label}
              </button>
            );
          })}
        </div>
      }
    />
  );
}

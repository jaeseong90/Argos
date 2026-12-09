// SPDX-License-Identifier: Apache-2.0
//
// Translated labels of the facility drawings: the key figures of a mounted item and the
// accessible state words of a rack (trusted texts only: numbers and catalog messages).
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';

import type { FigureLabels } from './model/figures';
import type { FloorRack } from './model/floor';

/** The figure labels in the current language. */
export function useFigureLabels(): FigureLabels {
  const { t } = useTranslation(['common', 'topology']);
  return useMemo(
    () => ({
      cpu: t('topology:figures.cpu'),
      memory: t('topology:figures.memory'),
      disk: t('topology:figures.disk'),
      temperature: t('topology:figures.temperature'),
      interfaces: t('topology:figures.interfaces'),
      alerts: (count: number) => t('topology:figures.alerts', { count }),
      instances: (count: number) => t('topology:figures.instances', { count }),
      load: t('topology:figures.load'),
      blocked: (count: number) => t('topology:figures.blocked', { count }),
      collection: (state: string) =>
        t('topology:figures.collection', {
          state: t(`topology:collection.${collectionKey(state)}`),
        }),
    }),
    [t],
  );
}

const COLLECTION_STATES = [
  'ok',
  'warning',
  'critical',
  'not_monitored',
  'degraded',
  'failing',
  'paused',
  'unknown',
] as const;
type CollectionState = (typeof COLLECTION_STATES)[number];

function collectionKey(state: string): CollectionState {
  return (COLLECTION_STATES as readonly string[]).includes(state)
    ? (state as CollectionState)
    : 'unknown';
}

/** The accessible state words of a rack on the floor plan. */
export function useRackDescriber(): (rack: FloorRack) => string {
  const { t } = useTranslation(['common', 'topology']);
  return useMemo(
    () => (rack: FloorRack) =>
      [
        t(`topology:health.${rack.health}`),
        rack.down > 0 ? t('topology:rack.downCount', { count: rack.down }) : '',
        rack.warning > 0 ? t('topology:rack.warningCount', { count: rack.warning }) : '',
        t(`topology:facility.facing.${rack.facing}`),
      ]
        .filter((s) => s !== '')
        .join(', '),
    [t],
  );
}

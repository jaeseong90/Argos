// SPDX-License-Identifier: Apache-2.0
//
// Translated words of the topology map: node states and device types, link states, and the
// accessible descriptions the canvas puts next to a node's name or on a link (trusted texts only:
// catalog messages and numbers, never a collected name; SEC-131).
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';

import type { LinkBundle, LinkState, NodeState, TopoNode } from './model/graph';

export const DEVICE_TYPES = [
  'router',
  'switch',
  'firewall',
  'load_balancer',
  'wireless',
  'server',
  'storage',
  'ups',
  'printer',
] as const;

/** The device types a saved map can choose, with the rest as "other". */
export const MAP_DEVICE_TYPES = [...DEVICE_TYPES, 'other'] as const;

type TypeKey = (typeof DEVICE_TYPES)[number] | 'other' | 'unmanaged';

/** The catalog key of a device type (unknown types are "Device"). */
export function typeKey(node: Pick<TopoNode, 'kind' | 'type'>): TypeKey {
  if (node.kind === 'unmanaged') {
    return 'unmanaged';
  }
  return node.type !== null && (DEVICE_TYPES as readonly string[]).includes(node.type)
    ? (node.type as TypeKey)
    : 'other';
}

export interface TopologyWords {
  readonly nodeState: (state: NodeState) => string;
  readonly nodeType: (node: Pick<TopoNode, 'kind' | 'type'>) => string;
  readonly linkState: (state: LinkState) => string;
  /** "Switch, Down, 2 open alerts": a node's words after its name. */
  readonly describeNode: (node: TopoNode) => string;
  /** "Link, Down, 4 parallel links, 1 of 4 down, seen from one side only". */
  readonly describeBundle: (bundle: LinkBundle) => string;
}

/** The topology words in the current language. */
export function useTopologyWords(): TopologyWords {
  const { t } = useTranslation(['common', 'topology']);
  return useMemo(() => {
    const nodeState = (state: NodeState): string => t(`topology:state.${state}`);
    const nodeType = (node: Pick<TopoNode, 'kind' | 'type'>): string =>
      t(`topology:type.${typeKey(node)}`);
    const linkState = (state: LinkState): string => t(`topology:link.state.${state}`);
    return {
      nodeState,
      nodeType,
      linkState,
      describeNode: (node) => {
        const words = [
          t('topology:node.describe', { type: nodeType(node), state: nodeState(node.state) }),
        ];
        if (node.openAlerts > 0) {
          words.push(t('topology:node.alerts', { count: node.openAlerts }));
        }
        if (node.stale) {
          words.push(t('topology:link.stale'));
        }
        return words.join(', ');
      },
      describeBundle: (bundle) => {
        const words = [t('topology:link.describe', { state: linkState(bundle.state) })];
        if (bundle.count > 1) {
          words.push(t('topology:link.members', { count: bundle.count }));
          if (bundle.countDown > 0) {
            words.push(
              t('topology:link.membersDown', { down: bundle.countDown, count: bundle.count }),
            );
          }
        }
        if (bundle.manual) {
          words.push(t('topology:topologyEditor.manual.describe'));
        } else if (bundle.oneSide) {
          words.push(t('topology:link.oneSide'));
        }
        if (bundle.stale) {
          words.push(t('topology:link.stale'));
        }
        return words.join(', ');
      },
    };
  }, [t]);
}

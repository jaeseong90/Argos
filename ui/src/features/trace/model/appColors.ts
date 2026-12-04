// SPDX-License-Identifier: Apache-2.0
//
// One colour per application in the trace view (docs/15 §9.5, §13.1 "차트": lists without a fixed
// meaning take the series palette in order): the applications in the order they first appear in
// the tree (root first, depth first), each with seriesToken(index). Transactions are drawn in their
// application's colour; a caller's HTTP step and an external call in the caller's colour.
import type { Untrusted } from '../../../api/untrusted';
import { seriesToken } from '../../../charts/metricColors';
import type { ColorToken } from '../../../styles/tokens';

import type { TraceItem, TraceTree } from './traceTree';

export interface TraceAppColor {
  readonly appId: number;
  /** Collected names: rendered through SafeText only. */
  readonly app: Untrusted | null;
  readonly env: Untrusted | null;
  readonly token: ColorToken;
}

/** The applications of the tree in order of first appearance, each with its colour token. */
export function traceAppColors(tree: TraceTree): readonly TraceAppColor[] {
  const seen = new Map<number, TraceAppColor>();
  const add = (appId: number, app: Untrusted | null, env: Untrusted | null): void => {
    if (!seen.has(appId)) {
      seen.set(appId, { appId, app, env, token: seriesToken(seen.size) });
    }
  };
  const visit = (items: readonly TraceItem[]): void => {
    for (const item of items) {
      if (item.kind === 'tx') {
        add(item.node.app_id, item.node.app, item.node.env);
      } else if (item.kind === 'external' && item.caller !== null) {
        add(item.caller.app_id, item.caller.app, item.caller.env);
      }
      visit(item.children);
    }
  };
  if (tree.root !== null) {
    add(tree.root.node.app_id, tree.root.node.app, tree.root.node.env);
  }
  visit(tree.roots);
  return [...seen.values()];
}

/** app id → colour token. */
export function appColorMap(colors: readonly TraceAppColor[]): ReadonlyMap<number, ColorToken> {
  return new Map(colors.map((color) => [color.appId, color.token]));
}

// SPDX-License-Identifier: Apache-2.0
//
// What the trace page says about a whole trace in plain words (round 4 review P3 4), derived from
// the tree only (no extra request):
//
//   - the slowest path as the applications it crosses ("app-01 → app-02"), consecutive steps in
//     the same application said once;
//   - which bar styles the timeline actually draws, so its legend names only those;
//   - the calls between applications (a small application map of this trace): each caller
//     application → callee application with the number of calls, the callees' time and failures.
//
// Application and environment names are collected text: SafeText only.
import type { Untrusted } from '../../../api/untrusted';

import type { TraceItem, TraceTree, TraceTxItem } from './traceTree';

export interface TraceAppRef {
  readonly appId: number;
  readonly app: Untrusted | null;
  readonly env: Untrusted | null;
}

function appOf(item: TraceTxItem): TraceAppRef {
  return { appId: item.node.app_id, app: item.node.app, env: item.node.env };
}

/** Every transaction of the tree by tx id. */
function transactions(tree: TraceTree): Map<string, TraceTxItem> {
  const out = new Map<string, TraceTxItem>();
  const visit = (items: readonly TraceItem[]): void => {
    for (const item of items) {
      if (item.kind === 'tx' && !out.has(item.node.tx_id)) {
        out.set(item.node.tx_id, item);
      }
      visit(item.children);
    }
  };
  visit(tree.roots);
  return out;
}

/**
 * The applications along the critical path in path order (root first), an application repeated
 * by consecutive transactions said once. Empty without a critical path.
 */
export function criticalPathApps(tree: TraceTree): TraceAppRef[] {
  const byId = transactions(tree);
  const out: TraceAppRef[] = [];
  for (const id of tree.critical) {
    const item = byId.get(id);
    if (item === undefined) {
      continue;
    }
    if (out.at(-1)?.appId !== item.node.app_id) {
      out.push(appOf(item));
    }
  }
  return out;
}

/** The bar styles the timeline draws for this tree (its legend lists only these). */
export interface LegendPresence {
  /** A caller's HTTP step (a callee with its caller in the response). */
  readonly call: boolean;
  /** A network / wait part (a caller step longer than its callee). */
  readonly wait: boolean;
  /** An outgoing call to an uninstrumented system. */
  readonly external: boolean;
  /** A critical path of more than the root alone (the highlight then means something). */
  readonly critical: boolean;
  /** A failed transaction or external call. */
  readonly failed: boolean;
  /** A bar placed by its duration only (caller steps and external calls). */
  readonly estimated: boolean;
}

export function legendPresence(tree: TraceTree): LegendPresence {
  const found = { call: false, wait: false, external: false, failed: false };
  const stack: TraceItem[] = [...tree.roots];
  for (let item = stack.pop(); item !== undefined; item = stack.pop()) {
    if (item.kind === 'tx') {
      if (item.gap !== null) {
        found.call = true;
        if (item.gap.waitMs !== null && item.gap.waitMs > 0) {
          found.wait = true;
        }
      }
      found.failed ||= item.node.error;
    } else if (item.kind === 'external') {
      found.external = true;
      found.failed ||= item.external.error;
    }
    stack.push(...item.children);
  }
  return {
    ...found,
    critical: tree.critical.size > 1,
    estimated: found.call || found.external,
  };
}

/** Calls from one application to another inside the trace. */
export interface AppFlow {
  readonly key: string;
  readonly from: TraceAppRef;
  readonly to: TraceAppRef;
  /** Callee transactions of `to` called by `from`. */
  readonly calls: number;
  /** Their summed elapsed time (ms). */
  readonly elapsedMs: number;
  /** Failed callee transactions. */
  readonly errors: number;
  /** An edge of the critical path. */
  readonly critical: boolean;
}

/**
 * The calls between applications (caller → callee transaction pairs present in the response),
 * one entry per application pair in order of first appearance (depth first). Calls inside one
 * application count as well (a service calling another service of the same application).
 */
export function appFlows(tree: TraceTree): AppFlow[] {
  const flows = new Map<string, { -readonly [K in keyof AppFlow]: AppFlow[K] }>();
  const visit = (items: readonly TraceItem[], caller: TraceTxItem | null): void => {
    for (const item of items) {
      if (item.kind === 'tx') {
        if (caller !== null && item.caller !== null) {
          const key = `${String(caller.node.app_id)}>${String(item.node.app_id)}`;
          const flow = flows.get(key) ?? {
            key,
            from: appOf(caller),
            to: appOf(item),
            calls: 0,
            elapsedMs: 0,
            errors: 0,
            critical: false,
          };
          flow.calls += 1;
          flow.elapsedMs += Math.max(0, item.node.elapsed_ms);
          flow.errors += item.node.error ? 1 : 0;
          flow.critical = flow.critical || (item.critical && caller.critical);
          flows.set(key, flow);
        }
        visit(item.children, item);
      } else {
        // Placeholders: their children were not called by `caller` (missing caller in between).
        visit(item.children, null);
      }
    }
  };
  visit(tree.roots, null);
  return [...flows.values()];
}

// SPDX-License-Identifier: Apache-2.0
//
// Short instance state labels of the live console (the shared StatusBadge texts, docs/15 §6.4).
import type { normalizeStatus } from '../../components/StatusBadge';

export const STATUS_SHORT = {
  UP: 'component.status.short.up',
  WARN: 'component.status.short.warn',
  BUSY: 'component.status.short.busy',
  STALE: 'component.status.short.stale',
  DOWN: 'component.status.short.down',
  UNKNOWN: 'component.status.short.unknown',
} as const satisfies Record<ReturnType<typeof normalizeStatus>, string>;

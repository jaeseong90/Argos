// SPDX-License-Identifier: Apache-2.0
//
// Display names of the rules the server's templates create (ADR-0010 C-271): shared, so that the
// overview and dashboard alert rows (AlertSummaryRow) show them in the screen language too. The
// keys live in the eagerly loaded common namespace.
import type { TFunction } from 'i18next';

import { untrusted, type Untrusted } from '../api/untrusted';

type T = TFunction<['common']>;

/**
 * The display name of a rule (ADR-0010 C-271 round 3): the rules the server's templates create
 * carry English default names ("Instance down"); while a rule still has its default name, the UI
 * shows it in the screen language. A renamed rule (or any other name) is shown as entered. Every
 * key is written out; the English texts equal the server's defaults (DefaultTemplates.java).
 */
export function ruleDisplayName(t: T, name: Untrusted): Untrusted {
  switch (name as string) {
    case 'Instance down':
      return untrusted(t('common:builtinRule.instanceDown'));
    case 'Error rate':
      return untrusted(t('common:builtinRule.errorRate'));
    case 'Response time p95':
      return untrusted(t('common:builtinRule.responseTimeP95'));
    case 'Active transactions':
      return untrusted(t('common:builtinRule.activeTransactions'));
    case 'Connection pool waiting':
      return untrusted(t('common:builtinRule.poolWaiting'));
    case 'Connection pool usage':
      return untrusted(t('common:builtinRule.poolUsage'));
    case 'Heap usage':
      return untrusted(t('common:builtinRule.heapUsage'));
    case 'GC pause ratio':
      return untrusted(t('common:builtinRule.gcPauseRatio'));
    case 'External call timeouts':
      return untrusted(t('common:builtinRule.externalTimeouts'));
    case 'Batch delay':
      return untrusted(t('common:builtinRule.batchDelay'));
    case 'Agent drops':
      return untrusted(t('common:builtinRule.agentDrops'));
    case 'Server drops':
      return untrusted(t('common:builtinRule.serverDrops'));
    case 'Server disk':
      return untrusted(t('common:builtinRule.serverDisk'));
    case 'Ingest lag':
      return untrusted(t('common:builtinRule.ingestLag'));
    case 'Channel failure':
      return untrusted(t('common:builtinRule.channelFailure'));
    case 'Server certificate expiry':
      return untrusted(t('common:builtinRule.certificateExpiry'));
    case 'Agent token expiry':
      return untrusted(t('common:builtinRule.tokenExpiry'));
    default:
      return name;
  }
}

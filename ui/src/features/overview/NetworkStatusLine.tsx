// SPDX-License-Identifier: Apache-2.0
//
// The network line of the overview (docs/24 §12.1, ADR-0011 C-307): one line with the devices that
// are down, the critical links down and the devices with a collection problem, linking to the
// network list (filtered to the down devices when there are some). It reads the same summary as the
// network list every 15 seconds and shows nothing when the user sees no network device or the
// summary cannot be read: the overview must not grow an error for a feature nobody uses.
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { useNetworkSummary, type NetworkSummary } from '../../api/network';

/** The tone of the line: down devices or critical links are critical, collection problems warn. */
export function networkLineTone(summary: NetworkSummary): 'critical' | 'warn' | 'ok' {
  if ((summary.devices_by_state.down ?? 0) > 0 || summary.critical_links_down > 0) {
    return 'critical';
  }
  return summary.collection_errors > 0 || (summary.devices_by_state.unresponsive ?? 0) > 0
    ? 'warn'
    : 'ok';
}

export function NetworkStatusLine() {
  const { t } = useTranslation(['common', 'overview']);
  const query = useNetworkSummary();
  const summary = query.data?.data;
  if (summary === undefined || summary.devices_total <= 0) {
    return null;
  }
  const down = summary.devices_by_state.down ?? 0;
  const unresponsive = summary.devices_by_state.unresponsive ?? 0;
  const tone = networkLineTone(summary);
  const parts: string[] = [];
  if (down > 0) parts.push(t('overview:network.down', { count: down }));
  if (unresponsive > 0) parts.push(t('overview:network.unresponsive', { count: unresponsive }));
  if (summary.critical_links_down > 0) {
    parts.push(t('overview:network.criticalLinks', { count: summary.critical_links_down }));
  }
  if (summary.collection_errors > 0) {
    parts.push(t('overview:network.collection', { count: summary.collection_errors }));
  }
  return (
    <p
      className={`overview-network overview-network--${tone}`}
      data-testid="overview-network"
      data-tone={tone}
      data-down={down}
      data-critical-links={summary.critical_links_down}
      data-collection-errors={summary.collection_errors}
    >
      <span className="overview-network__label">{t('overview:network.label')}</span>
      <Link
        to={down > 0 ? '/network/devices?state=down' : '/network'}
        data-testid="overview-network-link"
      >
        {parts.length === 0
          ? t('overview:network.allUp', { count: summary.devices_total })
          : parts.join(' · ')}
      </Link>
    </p>
  );
}

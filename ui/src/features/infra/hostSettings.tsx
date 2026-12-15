// SPDX-License-Identifier: Apache-2.0
//
// The remote settings state of a host agent host (docs/27 §3.3.11, ADR-0011 C-342) as one badge,
// shared by the host list, the reporting hosts of the administration and the host page: "v3
// applied", "v4 pending", "v4 rejected" (the host's reason in a hint, as text), "Never synced", or
// "Local settings" for a host installed without --api-url. And the host agent's version with an
// "Outdated" mark when Argos pins a newer collector (C-342 (6)).
import type { ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import type { HostSettings } from '../../api/hosts';
import { Hint } from '../../components/Hint';
import { SafeText } from '../../components/SafeText';
import { MISSING_DASH } from '../../utils/missing';

import { InfraBadge, type InfraTone } from './parts';

import './hostSettings.css';

/** The shown state: the server's sync state, or `local` for a host in local mode. */
export type SettingsShownState = 'applied' | 'pending' | 'rejected' | 'never' | 'local';

const TONE: Readonly<Record<SettingsShownState, InfraTone>> = {
  applied: 'up',
  pending: 'stale',
  rejected: 'down',
  never: 'unknown',
  local: 'unknown',
};

/** The state a host's settings are shown in. */
export function settingsState(settings: HostSettings): SettingsShownState {
  const state = settings.sync_state;
  if (state === 'never' && (settings.mode === 'local' || settings.reported_mode === 'local')) {
    return 'local';
  }
  return state === 'applied' || state === 'pending' || state === 'rejected' ? state : 'never';
}

/** The settings state of a host as a badge; a dash for a host without a host agent. */
export function SettingsState({
  settings,
  withProfile = false,
}: {
  readonly settings: HostSettings | null | undefined;
  /** Prefix the profile's name and where it comes from. */
  readonly withProfile?: boolean;
}) {
  const { t } = useTranslation(['infra']);
  if (settings === null || settings === undefined) {
    return <span className="infra-muted">{MISSING_DASH}</span>;
  }
  const shown = settingsState(settings);
  const version = shown === 'applied' ? settings.applied_version : settings.desired_version;
  const badge = (
    <InfraBadge
      tone={TONE[shown]}
      state={shown}
      label={t(`infra:host.settings.state.${shown}`, { version })}
      data-testid="infra-host-settings-state"
    />
  );
  return (
    <span className="infra-settings-state">
      {withProfile ? (
        <span className="infra-settings-state__profile" data-testid="infra-host-settings-profile">
          <SafeText value={settings.profile_name} />
          <span className="infra-muted">
            {' '}
            ({t(`infra:host.settings.source.${settings.profile_source}`)})
          </span>
        </span>
      ) : null}
      {shown === 'rejected' && settings.reason !== null ? (
        <Hint
          title={
            <RejectReason>
              <SafeText value={settings.reason} maxLines={4} />
            </RejectReason>
          }
        >
          <span data-testid="infra-host-settings-rejected">{badge}</span>
        </Hint>
      ) : (
        badge
      )}
    </span>
  );
}

/** The host's reason for refusing a profile version: its own text, as a SafeText child. */
export function RejectReason({ children }: { readonly children: ReactNode }) {
  const { t } = useTranslation(['infra']);
  return (
    <span data-testid="infra-host-settings-reason">
      {t('infra:host.settings.reason')}: {children}
    </span>
  );
}

/**
 * The host agent's version (a SafeText child: the agent's own text), with "Outdated" when Argos
 * pins a newer collector.
 */
export function AgentVersion({
  outdated,
  expected,
  children,
}: {
  readonly outdated: boolean | null;
  /** The version Argos pins, for the hint. */
  readonly expected?: string;
  readonly children: ReactNode;
}) {
  const { t } = useTranslation(['infra']);
  return (
    <span className="infra-settings-state">
      {children}
      {outdated === true ? (
        <InfraBadge
          tone="warn"
          state="outdated"
          label={t('infra:host.agentOutdated')}
          title={
            expected === undefined
              ? t('infra:host.agentOutdatedHint')
              : t('infra:host.agentOutdatedExpected', { version: expected })
          }
          data-testid="infra-host-agent-outdated"
        />
      ) : null}
    </span>
  );
}

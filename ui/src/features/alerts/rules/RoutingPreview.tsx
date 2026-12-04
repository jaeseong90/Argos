// SPDX-License-Identifier: Apache-2.0
//
// Where the edited rule's notifications go now (docs/15 §9.9, ADR-0010 C-274 (4), POST
// /alerts/routing/preview): 500 ms after the last change of a valid rule it is sent (the previous
// request is cancelled), and per severity of its condition the answer lists the matched
// notification policies in order, the final channels with their source (the rule or a policy,
// each channel once) and the inhibition rules that can hold it (with the active alert that holds
// it now, if any). The rule's own labels and the built-in ones are evaluated; instance, service
// and host depend on the unit and are not part of the preview. Names are entered text (SafeText).
import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { previewRouting, type AlertRoutingPreviewResult } from '../../../api/alertRouting';
import type { AlertChannelChoice, AlertRuleRequest } from '../../../api/alertRules';
import { untrustedEntries } from '../../../api/untrusted';
import { LoadingState } from '../../../components/LoadingState';
import { SafeText } from '../../../components/SafeText';
import { severityLabel } from '../common/labels';

import '../routing/routing.css';

/** Wait after the last change before the request (as the metric preview). */
export const ROUTING_PREVIEW_DEBOUNCE_MS = 500;

type State =
  | { readonly status: 'waiting' }
  | { readonly status: 'loading'; readonly results?: readonly AlertRoutingPreviewResult[] }
  | { readonly status: 'ready'; readonly results: readonly AlertRoutingPreviewResult[] }
  | { readonly status: 'error' };

export interface RoutingPreviewProps {
  /** The rule to route, or null while it is not valid. */
  readonly request: AlertRuleRequest | null;
  readonly channels: readonly AlertChannelChoice[];
}

export function RoutingPreview({ request, channels }: RoutingPreviewProps) {
  const { t } = useTranslation(['common', 'alerts']);
  const key = request === null ? null : JSON.stringify(request);
  const [answer, setAnswer] = useState<{ readonly key: string | null; readonly state: State }>({
    key: null,
    state: { status: 'waiting' },
  });

  useEffect(() => {
    if (key === null) {
      return undefined;
    }
    const controller = new AbortController();
    const timer = window.setTimeout(() => {
      setAnswer((previous) => ({
        key,
        state:
          previous.state.status === 'ready'
            ? { status: 'loading', results: previous.state.results }
            : { status: 'loading' },
      }));
      previewRouting({ rule: JSON.parse(key) as Record<string, unknown> }, controller.signal).then(
        (results) => {
          if (!controller.signal.aborted) {
            setAnswer({ key, state: { status: 'ready', results } });
          }
        },
        () => {
          if (!controller.signal.aborted) {
            setAnswer({ key, state: { status: 'error' } });
          }
        },
      );
    }, ROUTING_PREVIEW_DEBOUNCE_MS);
    return () => {
      window.clearTimeout(timer);
      controller.abort();
    };
  }, [key]);

  const state: State =
    key === null
      ? { status: 'waiting' }
      : answer.key === key
        ? answer.state
        : answer.state.status === 'ready'
          ? { status: 'loading', results: answer.state.results }
          : { status: 'loading' };
  const channelName = (id: string) => channels.find((channel) => channel.id === id)?.name;
  const results =
    state.status === 'ready' || state.status === 'loading' ? (state.results ?? null) : null;

  return (
    <div className="routing-preview" data-testid="alert-rule-routing" data-state={state.status}>
      <p className="alert-rule-preview__muted">{t('alerts:rules.routing.description')}</p>
      {state.status === 'waiting' ? (
        <p className="alert-rule-preview__muted" data-testid="alert-rule-routing-waiting">
          {t('alerts:rules.routing.waiting')}
        </p>
      ) : state.status === 'error' ? (
        <p className="alert-rule-preview__muted" data-testid="alert-rule-routing-error">
          {t('alerts:rules.routing.error')}
        </p>
      ) : results === null ? (
        <LoadingState variant="block" data-testid="alert-rule-routing-loading" />
      ) : (
        results.map((result) => (
          <section
            key={result.severity ?? 'none'}
            className="routing-preview__result"
            data-testid="alert-rule-routing-result"
            data-severity={result.severity ?? undefined}
            data-inhibited={result.inhibited_by === null ? 'false' : 'true'}
          >
            <h3 className="routing-preview__head">
              <span className="routing-preview__term">{t('alerts:rules.routing.severity')}</span>
              <span>{severityLabel(t, result.severity)}</span>
            </h3>
            <div>
              <span className="routing-preview__term">{t('alerts:rules.routing.policies')}</span>
              {result.matched_policies.length === 0 ? (
                <p className="alert-rule-preview__muted" data-testid="alert-rule-routing-no-policy">
                  {t('alerts:rules.routing.noPolicy')}
                </p>
              ) : (
                <ol className="routing-preview__list">
                  {result.matched_policies.map((policy) => (
                    <li
                      key={policy.policy_id}
                      className="routing-chip"
                      data-testid="alert-rule-routing-policy"
                      data-policy-id={policy.policy_id}
                    >
                      <SafeText value={policy.name} />
                      {policy.continue ? (
                        <span className="routing-preview__source">
                          {t('alerts:rules.routing.continues')}
                        </span>
                      ) : null}
                    </li>
                  ))}
                </ol>
              )}
            </div>
            <div>
              <span className="routing-preview__term">{t('alerts:rules.routing.channels')}</span>
              {result.channels.length === 0 ? (
                <p
                  className="alert-rule-preview__muted"
                  data-testid="alert-rule-routing-no-channel"
                >
                  {t('alerts:rules.routing.noChannels')}
                </p>
              ) : (
                <ul className="routing-preview__list">
                  {result.channels.map((channel) => {
                    const name = channelName(channel.channel_id);
                    return (
                      <li
                        key={channel.channel_id}
                        className="routing-chip"
                        data-testid="alert-rule-routing-channel"
                        data-channel-id={channel.channel_id}
                        data-source={channel.source}
                      >
                        {name === undefined ? (
                          <span className="alerts-mono">{channel.channel_id.slice(0, 8)}</span>
                        ) : (
                          <SafeText value={name} />
                        )}
                        <span className="routing-preview__source">
                          {channel.source === 'rule'
                            ? t('alerts:rules.routing.fromRule')
                            : t('alerts:rules.routing.fromPolicy')}
                        </span>
                      </li>
                    );
                  })}
                </ul>
              )}
            </div>
            {result.inhibited_by === null ? null : (
              <p className="routing-preview__held" data-testid="alert-rule-routing-held">
                {t('alerts:rules.routing.inhibitedNow')}{' '}
                {result.inhibited_by.rule_name === null ? (
                  <span className="alerts-mono">{result.inhibited_by.event_id.slice(0, 8)}</span>
                ) : (
                  <SafeText value={result.inhibited_by.rule_name} />
                )}
              </p>
            )}
            {result.inhibition_rules.length === 0 ? null : (
              <div>
                <span className="routing-preview__term">
                  {t('alerts:rules.routing.inhibitionRules')}
                </span>
                <ul className="routing-preview__list">
                  {result.inhibition_rules.map((rule) => (
                    <li
                      key={rule.inhibition_id}
                      className="routing-chip"
                      data-testid="alert-rule-routing-inhibition"
                    >
                      <SafeText value={rule.name} />
                    </li>
                  ))}
                </ul>
              </div>
            )}
            <details>
              <summary className="routing-preview__term">
                {t('alerts:rules.routing.labels')}
              </summary>
              <ul className="routing-preview__list" data-testid="alert-rule-routing-labels">
                {untrustedEntries(result.labels).map(([labelKey, value]) => (
                  <li key={labelKey} className="routing-chip">
                    <SafeText value={labelKey} mono />
                    <span className="routing-chip__op">=</span>
                    <SafeText value={value} mono />
                  </li>
                ))}
              </ul>
            </details>
          </section>
        ))
      )}
      <p className="alert-rule-preview__muted">{t('alerts:rules.routing.unitLabels')}</p>
      <Link to="/alerts/routing" data-testid="alert-rule-routing-open">
        {t('alerts:rules.routing.open')}
      </Link>
    </div>
  );
}

// SPDX-License-Identifier: Apache-2.0
//
// Administration › Network devices › Traps (docs/24 §9, §12.7): whether the trap listener runs and
// why not, Argos's SNMP engine ID with a copy button (devices sending v3 informs must use it), the
// receive totals and the share of the last hour whose source address the container gateway
// rewrote, skipped definition files, retention and privacy modes, and per-OID overrides (severity,
// ignore). The override list is saved whole. Definition errors are file text: plain text only.
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { errorInfo } from '../../../api/errors';
import {
  getTrapSettings,
  listTrapOverrides,
  networkKeys,
  updateTrapOverrides,
  updateTrapSettings,
  useNetworkAdminRead,
  type NetworkPrivacyModes,
  type NetworkTrapOverride,
  type NetworkTrapOverrideRequest,
  type NetworkTrapSettings,
} from '../../../api/network';
import { Card } from '../../../components/Card';
import { CopyValueButton } from '../../../components/CopyValueButton';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { Notice } from '../../../components/Notice';
import { SafeText } from '../../../components/SafeText';
import { Select } from '../../../components/Select';
import { Switch } from '../../../components/Switch';
import { useFormat } from '../../../i18n/format';
import { formatPercent } from '../../../utils/format';
import { MISSING_DASH } from '../../../utils/missing';
import { TRAPS_PATH } from '../paths';

import { FormField } from './parts';

/** Retention bounds of stored traps in days (docs/24 §9.6). */
export const TRAP_RETENTION_MIN = 7;
export const TRAP_RETENTION_MAX = 90;
/** Most overrides the server keeps. */
export const TRAP_OVERRIDES_MAX = 2_000;
/** Receive results in the order the totals are shown. */
export const TRAP_RESULTS = [
  'accepted',
  'deduplicated',
  'rate_limited',
  'too_big',
  'auth_failed',
  'unknown_community',
  'malformed',
  'queue_full',
  'store_failed',
] as const;
const NUMERIC_OID = /^[0-2](\.(0|[1-9][0-9]{0,9})){1,127}$/;

type PrivacyField = keyof NetworkPrivacyModes;
const PRIVACY_FIELDS: readonly PrivacyField[] = [
  'if_alias',
  'sys_contact',
  'sys_location',
  'trap_varbinds',
];
const PRIVACY_CHOICES: Readonly<Record<PrivacyField, readonly string[]>> = {
  if_alias: ['masked', 'plain'],
  sys_contact: ['off', 'masked', 'plain'],
  sys_location: ['off', 'masked', 'plain'],
  trap_varbinds: ['masked', 'plain'],
};
type OverrideSeverity = NonNullable<NetworkTrapOverrideRequest['severity']>;
const SEVERITIES: readonly OverrideSeverity[] = ['critical', 'warning', 'info'];

/** Whether a text is a numeric OID the server accepts for an override. */
export function isNumericOid(text: string): boolean {
  return NUMERIC_OID.test(text.trim());
}

/** Share of the last hour whose source the gateway rewrote, 0..1; null without traps. */
export function rewrittenShare(
  settings: Pick<NetworkTrapSettings, 'last_hour_total' | 'last_hour_rewritten'>,
): number | null {
  return settings.last_hour_total <= 0
    ? null
    : settings.last_hour_rewritten / settings.last_hour_total;
}

export function TrapSettingsAdmin() {
  const settings = useNetworkAdminRead<NetworkTrapSettings>(
    'trap-settings',
    '',
    (signal) => getTrapSettings(signal),
    {
      refetchMs: 15_000,
    },
  );
  const data = settings.data?.data;
  if (data === undefined) {
    return settings.isPending ? (
      <LoadingState variant="block" slowHint="wait" />
    ) : (
      <ErrorState
        error={errorInfo(settings.error)}
        onRetry={() => {
          void settings.refetch();
        }}
      />
    );
  }
  return (
    <div className="ndm-form" data-testid="ndm-admin-traps">
      <ListenerCard settings={data} />
      <SettingsCard settings={data} />
      <OverridesCard />
    </div>
  );
}

/** The listener in one word: switched off, listening, or switched on but not listening. */
export function listenerState(
  settings: Pick<NetworkTrapSettings, 'enabled' | 'listening'>,
): 'off' | 'listening' | 'error' {
  if (!settings.enabled) return 'off';
  return settings.listening ? 'listening' : 'error';
}

function ListenerCard({ settings }: { readonly settings: NetworkTrapSettings }) {
  const { t } = useTranslation(['common', 'network']);
  const format = useFormat();
  const share = rewrittenShare(settings);
  return (
    <Card
      title={t('network:trapAdmin.listener')}
      actions={<Link to={TRAPS_PATH}>{t('network:trapAdmin.openTraps')}</Link>}
      data-testid="ndm-trap-listener"
    >
      <div className="ndm-form">
        {/* Notice renders only its own attributes: the state and the share sit on a wrapper. */}
        <div data-testid="ndm-trap-listener-state" data-state={listenerState(settings)}>
          {!settings.enabled ? (
            <Notice tone="muted">{t('network:trapAdmin.off')}</Notice>
          ) : settings.listening ? (
            <Notice tone="success">
              {t('network:trapAdmin.listening', { bind: settings.bind, port: settings.bound_port })}
            </Notice>
          ) : (
            <Notice tone="error">
              {settings.error === null
                ? t('network:trapAdmin.notListening')
                : t(`network:traps.listenerError.${settings.error}`)}
            </Notice>
          )}
        </div>
        {settings.store_failing && (
          <Notice tone="warn" data-testid="ndm-trap-store-failing">
            {t('network:trapAdmin.storeFailing', { count: settings.store_waiting })}
          </Notice>
        )}
        {share !== null && share > 0 && (
          <div data-testid="ndm-trap-rewritten" data-share={share.toFixed(3)}>
            <Notice tone="warn">
              {t('network:trapAdmin.rewritten', {
                count: settings.last_hour_rewritten,
                total: format.number(settings.last_hour_total),
                share: formatPercent(share, format.locale, 0),
              })}
            </Notice>
          </div>
        )}
        <dl className="ndm-facts">
          <div className="ndm-fact">
            <dt className="ndm-fact__label">{t('network:trapAdmin.engineId')}</dt>
            <dd>
              <code className="ndm-mono ndm-engine-id" data-testid="ndm-trap-engine-id">
                {settings.engine_id === '' ? MISSING_DASH : settings.engine_id}
              </code>{' '}
              {settings.engine_id !== '' && (
                <CopyValueButton
                  value={settings.engine_id}
                  label={t('network:trapAdmin.copyEngineId')}
                  data-testid="ndm-trap-engine-id-copy"
                />
              )}
            </dd>
          </div>
          <div className="ndm-fact">
            <dt className="ndm-fact__label">{t('network:trapAdmin.address')}</dt>
            <dd className="ndm-mono">
              {settings.bind}:{settings.port}
            </dd>
          </div>
          <div className="ndm-fact">
            <dt className="ndm-fact__label">{t('network:trapAdmin.definitions')}</dt>
            <dd>{format.number(settings.definitions)}</dd>
          </div>
          <div className="ndm-fact">
            <dt className="ndm-fact__label">{t('network:trapAdmin.queue')}</dt>
            <dd>{format.number(settings.queue_depth)}</dd>
          </div>
          <div className="ndm-fact">
            <dt className="ndm-fact__label">{t('network:trapAdmin.lastHour')}</dt>
            <dd>{format.number(settings.last_hour_total)}</dd>
          </div>
        </dl>
        <p className="ndm-muted">{t('network:trapAdmin.engineIdHelp')}</p>
        <table className="ndm-simple-table" data-testid="ndm-trap-results">
          <caption className="visually-hidden">{t('network:trapAdmin.results')}</caption>
          <thead>
            <tr>
              <th scope="col">{t('network:trapAdmin.result')}</th>
              <th scope="col">{t('network:trapAdmin.total')}</th>
            </tr>
          </thead>
          <tbody>
            {TRAP_RESULTS.map((result) => (
              <tr key={result} data-result={result}>
                <td>{t(`network:trapAdmin.resultOf.${result}`)}</td>
                <td className="ndm-num">{format.number(settings.results[result] ?? 0)}</td>
              </tr>
            ))}
          </tbody>
        </table>
        {settings.definition_errors.length > 0 && (
          <Notice
            tone="warn"
            title={t('network:trapAdmin.definitionErrors', {
              count: settings.definition_errors.length,
            })}
            data-testid="ndm-trap-definition-errors"
          >
            <ul>
              {settings.definition_errors.map((line, i) => (
                <li key={i}>
                  <SafeText value={line} mono />
                </li>
              ))}
            </ul>
          </Notice>
        )}
      </div>
    </Card>
  );
}

function SettingsCard({ settings }: { readonly settings: NetworkTrapSettings }) {
  const { t } = useTranslation(['common', 'network']);
  const client = useQueryClient();
  const [enabled, setEnabled] = useState(settings.enabled);
  const [retention, setRetention] = useState(String(settings.retention_days));
  const [privacy, setPrivacy] = useState<NetworkPrivacyModes>(settings.privacy);
  const save = useMutation({
    mutationFn: () =>
      updateTrapSettings({ enabled, retention_days: Number(retention), privacy: { ...privacy } }),
    onSuccess: (result) => {
      client.setQueryData(networkKeys.admin('trap-settings', ''), result);
    },
  });
  const days = Number(retention);
  const retentionError =
    !/^[0-9]{1,3}$/.test(retention) || days < TRAP_RETENTION_MIN || days > TRAP_RETENTION_MAX
      ? t('network:trapAdmin.retentionRange', { min: TRAP_RETENTION_MIN, max: TRAP_RETENTION_MAX })
      : null;
  const dirty =
    enabled !== settings.enabled ||
    days !== settings.retention_days ||
    PRIVACY_FIELDS.some((field) => privacy[field] !== settings.privacy[field]);
  const warnings = save.data?.data.warnings ?? settings.warnings;
  return (
    <Card title={t('network:trapAdmin.settings')} data-testid="ndm-trap-settings">
      <form
        className="ndm-form"
        onSubmit={(event) => {
          event.preventDefault();
          if (retentionError === null) save.mutate();
        }}
      >
        <Switch
          checked={enabled}
          onChange={setEnabled}
          label={t('network:trapAdmin.enabled')}
          data-testid="ndm-trap-settings-enabled"
        />
        <FormField label={t('network:trapAdmin.retention')} error={retentionError}>
          <input
            className="admin-input"
            inputMode="numeric"
            value={retention}
            onChange={(event) => {
              setRetention(event.target.value);
            }}
            data-testid="ndm-trap-settings-retention"
          />
        </FormField>
        <fieldset className="ndm-form">
          <legend>{t('network:trapAdmin.privacy')}</legend>
          <p className="admin-field__help">{t('network:trapAdmin.privacyHelp')}</p>
          <div className="admin-form-grid">
            {PRIVACY_FIELDS.map((field) => (
              <FormField key={field} label={t(`network:trapAdmin.privacyField.${field}`)}>
                <Select<string>
                  ariaLabel={t(`network:trapAdmin.privacyField.${field}`)}
                  value={privacy[field]}
                  options={PRIVACY_CHOICES[field].map((mode) => ({
                    value: mode,
                    label: t(`network:trapAdmin.privacyMode.${mode as 'off' | 'masked' | 'plain'}`),
                  }))}
                  onChange={(mode) => {
                    setPrivacy((prev) => ({ ...prev, [field]: mode }));
                  }}
                  data-testid={`ndm-trap-settings-privacy-${field}`}
                />
              </FormField>
            ))}
          </div>
        </fieldset>
        {warnings.includes('retention_not_applied') && (
          <Notice tone="warn" data-testid="ndm-trap-retention-not-applied">
            {t('network:trapAdmin.retentionNotApplied')}
          </Notice>
        )}
        {save.isError && <ErrorState error={errorInfo(save.error)} compact />}
        {save.isSuccess && !dirty && (
          <Notice tone="success" live="polite" data-testid="ndm-trap-settings-saved">
            {t('network:common.saved')}
          </Notice>
        )}
        <div className="admin-actions">
          <button
            type="submit"
            className="control-button control-button--primary"
            disabled={!dirty || retentionError !== null || save.isPending}
            data-testid="ndm-trap-settings-save"
          >
            {t('network:common.save')}
          </button>
        </div>
      </form>
    </Card>
  );
}

interface OverrideRow {
  readonly trap_oid: string;
  readonly severity: OverrideSeverity | null;
  readonly ignored: boolean;
  readonly definition: NetworkTrapOverride['definition'];
}

function rowsOf(list: readonly NetworkTrapOverride[]): OverrideRow[] {
  return list.map((o) => ({
    trap_oid: o.trap_oid,
    severity: SEVERITIES.includes(o.severity as OverrideSeverity)
      ? (o.severity as OverrideSeverity)
      : null,
    ignored: o.ignored,
    definition: o.definition,
  }));
}

function OverridesCard() {
  const { t } = useTranslation(['common', 'network']);
  const client = useQueryClient();
  const read = useNetworkAdminRead<NetworkTrapOverride[]>('trap-overrides', '', (signal) =>
    listTrapOverrides(signal),
  );
  const [edited, setEdited] = useState<OverrideRow[] | null>(null);
  const [oid, setOid] = useState('');
  const [oidTouched, setOidTouched] = useState(false);
  const save = useMutation({
    mutationFn: (rows: readonly OverrideRow[]) =>
      updateTrapOverrides(
        rows.map((row) => ({
          trap_oid: row.trap_oid,
          ignored: row.ignored,
          ...(row.severity === null ? {} : { severity: row.severity }),
        })),
      ),
    onSuccess: (result) => {
      client.setQueryData(networkKeys.admin('trap-overrides', ''), result);
      setEdited(null);
    },
  });
  const stored = read.data?.data;
  if (stored === undefined) {
    return (
      <Card title={t('network:trapAdmin.overrides')} data-testid="ndm-trap-overrides">
        {read.isPending ? (
          <LoadingState variant="table" rows={3} />
        ) : (
          <ErrorState
            error={errorInfo(read.error)}
            onRetry={() => {
              void read.refetch();
            }}
          />
        )}
      </Card>
    );
  }
  const rows = edited ?? rowsOf(stored);
  const update = (index: number, change: Partial<OverrideRow>) => {
    setEdited(rows.map((row, i) => (i === index ? { ...row, ...change } : row)));
  };
  const trimmed = oid.trim();
  const oidError = !isNumericOid(trimmed)
    ? t('network:trapAdmin.oidInvalid')
    : rows.some((row) => row.trap_oid === trimmed)
      ? t('network:trapAdmin.oidDuplicate')
      : null;
  return (
    <Card
      title={t('network:trapAdmin.overrides')}
      description={t('network:trapAdmin.overridesHelp')}
      data-testid="ndm-trap-overrides"
    >
      <div className="ndm-form">
        {rows.length === 0 ? (
          <p className="ndm-muted" data-testid="ndm-trap-overrides-empty">
            {t('network:trapAdmin.noOverrides')}
          </p>
        ) : (
          <table className="ndm-simple-table" data-testid="ndm-trap-overrides-table">
            <caption className="visually-hidden">{t('network:trapAdmin.overrides')}</caption>
            <thead>
              <tr>
                <th scope="col">{t('network:trapAdmin.oid')}</th>
                <th scope="col">{t('network:trapAdmin.definition')}</th>
                <th scope="col">{t('network:trapAdmin.severity')}</th>
                <th scope="col">{t('network:trapAdmin.ignored')}</th>
                <th scope="col">
                  <span className="visually-hidden">{t('network:common.actions')}</span>
                </th>
              </tr>
            </thead>
            <tbody>
              {rows.map((row, index) => (
                <tr key={row.trap_oid} data-oid={row.trap_oid} data-testid="ndm-trap-override-row">
                  <td className="ndm-mono">{row.trap_oid}</td>
                  <td>
                    {row.definition === null ? (
                      <span className="ndm-muted">{t('network:trapAdmin.noDefinition')}</span>
                    ) : (
                      <span className="ndm-cell-stack">
                        <SafeText value={row.definition.name} />
                        <span className="ndm-muted">
                          <SafeText value={row.definition.mib} /> ·{' '}
                          {t(`network:traps.severity.${row.definition.severity}`)}
                        </span>
                      </span>
                    )}
                  </td>
                  <td>
                    <Select<string>
                      ariaLabel={t('network:trapAdmin.severityOf', { oid: row.trap_oid })}
                      value={row.severity ?? 'keep'}
                      dense
                      options={[
                        { value: 'keep', label: t('network:trapAdmin.keepSeverity') },
                        ...SEVERITIES.map((s) => ({
                          value: s,
                          label: t(`network:traps.severity.${s}`),
                        })),
                      ]}
                      onChange={(value) => {
                        update(index, {
                          severity: value === 'keep' ? null : (value as OverrideSeverity),
                        });
                      }}
                      data-testid="ndm-trap-override-severity"
                    />
                  </td>
                  <td>
                    <Switch
                      dense
                      checked={row.ignored}
                      onChange={(ignored) => {
                        update(index, { ignored });
                      }}
                      label={t('network:trapAdmin.ignore')}
                      data-testid="ndm-trap-override-ignored"
                    />
                  </td>
                  <td>
                    <button
                      type="button"
                      className="control-button control-button--dense"
                      onClick={() => {
                        setEdited(rows.filter((_, i) => i !== index));
                      }}
                      data-testid="ndm-trap-override-remove"
                    >
                      {t('network:common.remove')}
                    </button>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
        <form
          className="ndm-toolbar ndm-toolbar--start"
          onSubmit={(event) => {
            event.preventDefault();
            setOidTouched(true);
            if (oidError !== null || rows.length >= TRAP_OVERRIDES_MAX) return;
            setEdited([
              ...rows,
              { trap_oid: trimmed, severity: null, ignored: false, definition: null },
            ]);
            setOid('');
            setOidTouched(false);
          }}
        >
          <FormField
            label={t('network:trapAdmin.addOid')}
            error={oidTouched ? oidError : null}
            inline
          >
            <input
              className="admin-input ndm-mono"
              value={oid}
              placeholder="1.3.6.1.4.1.9.9.41.2.0.1"
              onChange={(event) => {
                setOid(event.target.value);
              }}
              onBlur={() => {
                setOidTouched(oid !== '');
              }}
              data-testid="ndm-trap-override-oid"
            />
          </FormField>
          <button
            type="submit"
            className="control-button"
            disabled={rows.length >= TRAP_OVERRIDES_MAX}
            data-testid="ndm-trap-override-add"
          >
            {t('network:common.add')}
          </button>
        </form>
        {rows.length >= TRAP_OVERRIDES_MAX && (
          <Notice tone="warn">
            {t('network:trapAdmin.overridesMax', { max: TRAP_OVERRIDES_MAX })}
          </Notice>
        )}
        {save.isError && <ErrorState error={errorInfo(save.error)} compact />}
        {save.isSuccess && edited === null && (
          <Notice tone="success" live="polite" data-testid="ndm-trap-overrides-saved">
            {t('network:common.saved')}
          </Notice>
        )}
        <div className="admin-actions">
          <button
            type="button"
            className="control-button"
            disabled={edited === null || save.isPending}
            onClick={() => {
              setEdited(null);
            }}
            data-testid="ndm-trap-overrides-reset"
          >
            {t('network:common.reset')}
          </button>
          <button
            type="button"
            className="control-button control-button--primary"
            disabled={edited === null || save.isPending}
            onClick={() => {
              save.mutate(rows);
            }}
            data-testid="ndm-trap-overrides-save"
          >
            {t('network:common.save')}
          </button>
        </div>
      </div>
    </Card>
  );
}

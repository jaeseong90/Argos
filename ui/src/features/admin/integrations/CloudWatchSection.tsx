// SPDX-License-Identifier: Apache-2.0
//
// The CloudWatch part of the form of an RDS or Aurora database (docs/21 §5.4): how Argos signs in
// to AWS (off, an IAM user's access key, or the server's own role), an optional role to assume,
// the DB instance identifier and the interval; an access test of the values as typed and the
// read-only IAM policy to copy. The secret access key is write-only: answers carry `secret_set`
// only, the field starts empty and an empty field keeps the stored key. The typed secret lives in
// the form's state only while the drawer is open.
import { Fragment, useState } from 'react';
import { useTranslation } from 'react-i18next';

import {
  ACCESS_KEY_ID_PATTERN,
  CLOUDWATCH_IAM_POLICY,
  CLOUDWATCH_INTERVAL_MAX,
  CLOUDWATCH_INTERVAL_MIN,
  CLOUDWATCH_MODES,
  ROLE_ARN_PATTERN,
  SECRET_ACCESS_KEY_PATTERN,
  testCloudWatch,
  type CloudWatchInput,
  type CloudWatchMode,
  type CloudWatchTestResult,
  type Target,
  type TargetInput,
} from '../../../api/admin/integrations';
import { errorInfo } from '../../../api/errors';
import { ErrorState } from '../../../components/ErrorState';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';

import { StatusPill, useReasonText } from './parts';

/** An example role ARN (a placeholder, not translated). */
const ROLE_ARN_EXAMPLE = 'arn:aws:iam::123456789012:role/argos-cloudwatch';

/** The CloudWatch fields as typed. */
export interface CloudWatchForm {
  readonly mode: CloudWatchMode;
  readonly accessKeyId: string;
  readonly secretAccessKey: string;
  readonly roleArn: string;
  readonly externalId: string;
  readonly instanceIdentifier: string;
  readonly interval: string;
}

export function initialCloudWatch(target: Target | null): CloudWatchForm {
  const c = target?.cloudwatch ?? null;
  return {
    mode: c === null ? 'off' : c.auth,
    accessKeyId: '',
    secretAccessKey: '',
    roleArn: c?.roleArn ?? '',
    externalId: c?.externalId ?? '',
    instanceIdentifier: c?.instanceIdentifier ?? '',
    interval: c === null ? '' : String(c.intervalSeconds),
  };
}

/** The request input of the CloudWatch fields. */
export function cloudWatchInput(f: CloudWatchForm, target: Target | null): CloudWatchInput {
  const interval = f.interval.trim() === '' ? null : Number(f.interval);
  return {
    mode: f.mode,
    stored: target?.cloudwatch !== null && target?.cloudwatch !== undefined,
    accessKeyId: f.accessKeyId,
    secretAccessKey: f.secretAccessKey,
    roleArn: f.roleArn,
    externalId: f.roleArn.trim() === '' ? '' : f.externalId,
    instanceIdentifier: f.instanceIdentifier,
    intervalSeconds: interval !== null && Number.isFinite(interval) ? interval : null,
  };
}

/** Client checks before a request (the server checks again): the field and a form error key. */
export function cloudWatchProblems(
  f: CloudWatchForm,
  target: Target | null,
): Readonly<Record<string, string>> {
  const problems: Record<string, string> = {};
  if (f.mode === 'off') {
    return problems;
  }
  const stored = target?.cloudwatch ?? null;
  if (f.mode === 'access_key') {
    const id = f.accessKeyId.trim();
    const storedKey = stored !== null && stored.auth === 'access_key' && stored.secretSet;
    if (id === '' && !storedKey) {
      problems.access_key_id = 'required';
    } else if (id !== '' && !ACCESS_KEY_ID_PATTERN.test(id)) {
      problems.access_key_id = 'invalid';
    }
    if (f.secretAccessKey === '' && (!storedKey || id !== '')) {
      problems.secret_access_key = storedKey ? 'required_for_key_change' : 'required';
    } else if (f.secretAccessKey !== '' && !SECRET_ACCESS_KEY_PATTERN.test(f.secretAccessKey)) {
      problems.secret_access_key = 'invalid';
    }
  }
  if (f.roleArn.trim() !== '' && !ROLE_ARN_PATTERN.test(f.roleArn.trim())) {
    problems.role_arn = 'invalid';
  }
  const interval = f.interval.trim() === '' ? null : Number(f.interval);
  if (
    interval !== null &&
    (!Number.isInteger(interval) ||
      interval < CLOUDWATCH_INTERVAL_MIN ||
      interval > CLOUDWATCH_INTERVAL_MAX)
  ) {
    problems.interval_seconds = 'interval_out_of_range';
  }
  return problems;
}

export function CloudWatchSection({
  value,
  onChange,
  target,
  input,
  fieldError,
}: {
  readonly value: CloudWatchForm;
  readonly onChange: (patch: Partial<CloudWatchForm>) => void;
  readonly target: Target | null;
  /** The target fields of the form (region, host) for the access test. */
  readonly input: () => TargetInput;
  /** The server's error of an API field (`cloudwatch.<field>`), or null. */
  readonly fieldError: (field: string) => string | null;
}) {
  const { t } = useTranslation(['integrations']);
  const reasonText = useReasonText();
  const format = useFormat();
  const [testing, setTesting] = useState(false);
  const [result, setResult] = useState<CloudWatchTestResult | null>(null);
  const [error, setError] = useState<unknown>(null);
  const stored = target?.cloudwatch ?? null;
  const problems = cloudWatchProblems(value, target);
  const error_ = (field: string): string | null => {
    const local = problems[field];
    if (local !== undefined && (field !== 'access_key_id' || value.accessKeyId !== '')) {
      return t(`integrations:form.error.${local}` as never, {
        defaultValue: t('integrations:form.invalid'),
      });
    }
    return fieldError(`cloudwatch.${field}`);
  };
  const errors = {
    accessKeyId: error_('access_key_id'),
    secretAccessKey: error_('secret_access_key'),
    roleArn: error_('role_arn'),
    externalId: error_('external_id'),
    instanceIdentifier: error_('instance_identifier'),
    interval: error_('interval_seconds'),
  };

  const runTest = async (): Promise<void> => {
    setTesting(true);
    setError(null);
    setResult(null);
    try {
      const usesStored = target !== null && value.secretAccessKey === '';
      setResult(
        await testCloudWatch(
          input(),
          cloudWatchInput(value, target),
          usesStored ? target.id : undefined,
        ),
      );
    } catch (failure) {
      setError(failure);
    } finally {
      setTesting(false);
    }
  };

  return (
    <fieldset className="admin-panel" data-testid="integrations-cloudwatch">
      <legend className="admin-panel__title">{t('integrations:cloudwatch.title')}</legend>
      <p className="admin-field__help">{t('integrations:cloudwatch.help')}</p>
      <div className="admin-form-grid">
        <label className="admin-field">
          <span className="admin-field__label">{t('integrations:cloudwatch.mode')}</span>
          <select
            className="admin-select"
            value={value.mode}
            onChange={(e) => {
              onChange({ mode: e.target.value as CloudWatchMode });
              setResult(null);
            }}
            data-testid="integrations-cloudwatch-mode"
          >
            {CLOUDWATCH_MODES.map((m) => (
              <option key={m} value={m}>
                {t(`integrations:cloudwatch.modes.${m}`)}
              </option>
            ))}
          </select>
          <span className="admin-field__help">
            {t(`integrations:cloudwatch.modeHelp.${value.mode}`)}
          </span>
        </label>
        {value.mode !== 'access_key' ? null : (
          <>
            <label className="admin-field">
              <span className="admin-field__label">{t('integrations:cloudwatch.accessKeyId')}</span>
              <input
                className="admin-input admin-input--mono"
                maxLength={20}
                autoComplete="off"
                spellCheck={false}
                placeholder={
                  stored?.accessKeyId ?? t('integrations:cloudwatch.accessKeyIdPlaceholder')
                }
                value={value.accessKeyId}
                onChange={(e) => {
                  onChange({ accessKeyId: e.target.value.trim().toUpperCase() });
                }}
                data-testid="integrations-cloudwatch-key-id"
              />
              {errors.accessKeyId === null ? (
                stored?.accessKeyId === null || stored?.accessKeyId === undefined ? null : (
                  <span className="admin-field__help">
                    {t('integrations:cloudwatch.accessKeyIdStored')}
                  </span>
                )
              ) : (
                <span className="admin-error" role="alert">
                  {errors.accessKeyId}
                </span>
              )}
            </label>
            <label className="admin-field">
              <span className="admin-field__label">
                {t('integrations:cloudwatch.secretAccessKey')}
              </span>
              <input
                className="admin-input"
                type="password"
                maxLength={40}
                autoComplete="new-password"
                value={value.secretAccessKey}
                onChange={(e) => {
                  onChange({ secretAccessKey: e.target.value });
                }}
                data-testid="integrations-cloudwatch-secret"
              />
              {errors.secretAccessKey !== null &&
              (value.secretAccessKey !== '' || value.accessKeyId !== '' || stored === null) ? (
                <span className="admin-error" role="alert">
                  {errors.secretAccessKey}
                </span>
              ) : (
                <span className="admin-field__help">
                  {stored?.secretSet === true
                    ? t('integrations:cloudwatch.secretStored')
                    : t('integrations:cloudwatch.secretHelp')}
                </span>
              )}
            </label>
          </>
        )}
        {value.mode === 'off' ? null : (
          <>
            <label className="admin-field">
              <span className="admin-field__label">{t('integrations:cloudwatch.roleArn')}</span>
              <input
                className="admin-input admin-input--mono"
                maxLength={2048}
                spellCheck={false}
                placeholder={ROLE_ARN_EXAMPLE}
                value={value.roleArn}
                onChange={(e) => {
                  onChange({ roleArn: e.target.value });
                }}
                data-testid="integrations-cloudwatch-role"
              />
              {errors.roleArn === null ? (
                <span className="admin-field__help">
                  {t('integrations:cloudwatch.roleArnHelp')}
                </span>
              ) : (
                <span className="admin-error" role="alert">
                  {errors.roleArn}
                </span>
              )}
            </label>
            {value.roleArn.trim() === '' ? null : (
              <label className="admin-field">
                <span className="admin-field__label">
                  {t('integrations:cloudwatch.externalId')}
                </span>
                <input
                  className="admin-input admin-input--mono"
                  maxLength={1224}
                  spellCheck={false}
                  value={value.externalId}
                  onChange={(e) => {
                    onChange({ externalId: e.target.value });
                  }}
                  data-testid="integrations-cloudwatch-external-id"
                />
                {errors.externalId === null ? null : (
                  <span className="admin-error" role="alert">
                    {errors.externalId}
                  </span>
                )}
              </label>
            )}
            <label className="admin-field">
              <span className="admin-field__label">
                {t('integrations:cloudwatch.instanceIdentifier')}
              </span>
              <input
                className="admin-input admin-input--mono"
                maxLength={63}
                spellCheck={false}
                value={value.instanceIdentifier}
                onChange={(e) => {
                  onChange({ instanceIdentifier: e.target.value.trim().toLowerCase() });
                }}
                data-testid="integrations-cloudwatch-instance"
              />
              {errors.instanceIdentifier === null ? (
                <span className="admin-field__help">
                  {t('integrations:cloudwatch.instanceIdentifierHelp')}
                </span>
              ) : (
                <span className="admin-error" role="alert">
                  {errors.instanceIdentifier}
                </span>
              )}
            </label>
            <label className="admin-field">
              <span className="admin-field__label">{t('integrations:cloudwatch.interval')}</span>
              <input
                className="admin-input"
                inputMode="numeric"
                placeholder={String(CLOUDWATCH_INTERVAL_MIN)}
                value={value.interval}
                onChange={(e) => {
                  onChange({ interval: e.target.value.replace(/[^0-9]/g, '').slice(0, 4) });
                }}
                data-testid="integrations-cloudwatch-interval"
              />
              {errors.interval === null ? (
                <span className="admin-field__help">
                  {t('integrations:cloudwatch.intervalHelp', {
                    min: CLOUDWATCH_INTERVAL_MIN,
                    max: CLOUDWATCH_INTERVAL_MAX,
                  })}
                </span>
              ) : (
                <span className="admin-error" role="alert">
                  {errors.interval}
                </span>
              )}
            </label>
          </>
        )}
      </div>
      {value.mode === 'off' && stored !== null ? (
        <p className="admin-note" data-testid="integrations-cloudwatch-remove">
          {t('integrations:cloudwatch.removeNote')}
        </p>
      ) : null}
      {value.mode === 'off' ? null : (
        <>
          <details className="integrations-policy" data-testid="integrations-cloudwatch-policy">
            <summary>{t('integrations:cloudwatch.policy')}</summary>
            <p className="admin-field__help">{t('integrations:cloudwatch.policyHelp')}</p>
            <pre className="integrations-pre">{CLOUDWATCH_IAM_POLICY}</pre>
          </details>
          <div>
            <button
              type="button"
              className="control-button"
              disabled={testing || Object.keys(problems).length > 0}
              onClick={() => {
                void runTest();
              }}
              data-testid="integrations-cloudwatch-test"
            >
              {testing ? t('integrations:cloudwatch.testing') : t('integrations:cloudwatch.test')}
            </button>
          </div>
        </>
      )}
      {error === null ? null : (
        <ErrorState error={errorInfo(error)} data-testid="integrations-cloudwatch-test-error" />
      )}
      {result === null ? null : (
        <section
          className="integrations-test"
          aria-live="polite"
          data-testid="integrations-cloudwatch-result"
          data-status={result.status}
        >
          <div className="integrations-candidate__line">
            <strong>{t('integrations:cloudwatch.testTitle')}</strong>
            <StatusPill
              status={
                result.status === 'ok' ? 'ok' : result.status === 'warning' ? 'warning' : 'critical'
              }
              label={t(`integrations:test.status.${result.status}`)}
            />
            <span className="admin-muted">
              {t('integrations:test.duration', { duration: format.duration(result.durationMs) })}
            </span>
          </div>
          <ol className="integrations-steps">
            {result.steps.map((s) => (
              <li key={s.step} data-step={s.step} data-status={s.status}>
                <span>{t(`integrations:cloudwatch.step.${s.step}`)}</span>
                <span
                  className={
                    s.status === 'failed'
                      ? 'admin-badge admin-badge--sm admin-badge--error'
                      : s.status === 'warning'
                        ? 'admin-badge admin-badge--sm admin-badge--warn'
                        : 'admin-badge admin-badge--sm admin-badge--default'
                  }
                >
                  {t(`integrations:test.stepStatus.${s.status}`)}
                </span>
                {s.reason === null || s.status === 'ok' ? null : (
                  <span className="admin-muted"> {reasonText(s.reason)}</span>
                )}
              </li>
            ))}
          </ol>
          {result.reason === null ? null : (
            <p className="admin-note" data-testid="integrations-cloudwatch-reason">
              <strong>{reasonText(result.reason)}</strong>
              {result.hint === null ? null : (
                <>
                  {' — '}
                  <SafeText value={result.hint} maxLines={4} />
                </>
              )}
            </p>
          )}
          {result.facts.length === 0 ? null : (
            <dl className="integrations-facts">
              {result.facts.map(([k, v]) => (
                <Fragment key={k}>
                  <dt>{t(`integrations:cloudwatch.fact.${k}` as never, { defaultValue: k })}</dt>
                  <dd>
                    <SafeText value={v} mono />
                  </dd>
                </Fragment>
              ))}
            </dl>
          )}
        </section>
      )}
    </fieldset>
  );
}

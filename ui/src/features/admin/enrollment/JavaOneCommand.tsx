// SPDX-License-Identifier: Apache-2.0
//
// "Install with one command" in the agent install guide of an application (docs/27 §3.3.14 (8),
// ADR-0011 C-346, docs/15 §9.10): the environment, the user that runs the application (required:
// `--user`, the owner of the token and agent files, never root), how many hosts may use the code
// and its expiry, and the Argos address the hosts reach (this page's address unless changed).
// Creating it issues one new agent token of the application, which counts towards its 5 active
// tokens (the screen says so before and after; 409 token_limit says to revoke one and links to the
// application's tokens). The command is shown once with its copy button and the private CA
// variant, then the hosts that installed with it, live. The application's active codes are listed
// with revoke. Administrators only; others see it disabled. Texts: admin catalog only (the guide is
// also on routes that load no other screen catalog).
//
// The code and the commands live only in this component's state while the result shows.
import { useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { adminAppKeys } from '../../../api/admin/apps';
import {
  createEnrollmentCode,
  ENROLL_EXPIRY_HOURS_DEFAULT,
  ENROLL_EXPIRY_HOURS_MAX,
  ENROLL_LIVE_POLL_MS,
  ENROLL_MAX_USES_DEFAULT,
  ENROLL_MAX_USES_MAX,
  ENROLL_NAME_MAX,
  ENROLL_USES_LISTED,
  enrollmentKeys,
  isEnrollApiUrl,
  isEnrollEnv,
  isInstallableAppName,
  isRunAsUser,
  pageOrigin,
  useEnrollmentCodes,
  useEnrollmentUses,
  type EnrollmentCode,
  type EnrollmentCreated,
} from '../../../api/admin/enrollment';
import { adminTokenKeys } from '../../../api/admin/tokens';
import type { App } from '../../../api/apps';
import { errorInfo } from '../../../api/errors';
import { ErrorState } from '../../../components/ErrorState';
import { Notice } from '../../../components/Notice';
import { SafeText } from '../../../components/SafeText';
import { useClock } from '../../../state/useTimeRange';
import { RelativeTimeCell } from '../common/cells';

import {
  appTokensPath,
  CodeStatePill,
  CreatedCommand,
  enrollRefusal,
  RefusalNotice,
  RevokeCodeDialog,
  UsesCounter,
  UsesTable,
  type EnrollField,
} from './EnrollmentParts';

import './enrollment.css';

export interface JavaOneCommandProps {
  readonly app: Pick<App, 'app_id' | 'name' | 'env'>;
  /** Administrators create and revoke codes; others see the section disabled. */
  readonly allowed: boolean;
}

/** Whether a whole-number text is within 1..max. */
function inRange(text: string, max: number): boolean {
  const value = Number(text);
  return text !== '' && Number.isInteger(value) && value >= 1 && value <= max;
}

/** The name of a java code: the application and environment (at most 64 characters). */
export function javaCodeName(app: string, env: string): string {
  return `${app} ${env}`.slice(0, ENROLL_NAME_MAX).trim();
}

export function JavaOneCommand({ app, allowed }: JavaOneCommandProps) {
  const { t } = useTranslation(['common', 'admin']);
  const [created, setCreated] = useState<EnrollmentCreated | null>(null);
  return (
    <section
      className="admin-panel"
      aria-labelledby="enroll-java-title"
      data-testid="enroll-java"
      data-allowed={String(allowed)}
    >
      <h3 id="enroll-java-title" className="admin-panel__title">
        {t('admin:enroll.java.title')}
        <span className="enroll-recommended">{t('admin:enroll.java.recommended')}</span>
      </h3>
      {created === null ? (
        <JavaForm app={app} allowed={allowed} onCreated={setCreated} />
      ) : (
        <JavaCreated
          app={app}
          created={created}
          onDone={() => {
            setCreated(null);
          }}
        />
      )}
    </section>
  );
}

function JavaForm({
  app,
  allowed,
  onCreated,
}: {
  readonly app: JavaOneCommandProps['app'];
  readonly allowed: boolean;
  readonly onCreated: (created: EnrollmentCreated) => void;
}) {
  const { t } = useTranslation(['common', 'admin']);
  const queryClient = useQueryClient();
  const appName = String(app.name);
  const installable = isInstallableAppName(appName);
  const [env, setEnv] = useState(String(app.env));
  const [user, setUser] = useState('');
  const [maxUses, setMaxUses] = useState(String(ENROLL_MAX_USES_DEFAULT));
  const [hours, setHours] = useState(String(ENROLL_EXPIRY_HOURS_DEFAULT));
  const [apiUrl, setApiUrl] = useState(pageOrigin);
  const [shown, setShown] = useState(false);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const problems: Partial<Record<EnrollField, string>> = {};
  if (!isEnrollEnv(env.trim())) problems.env = t('admin:enroll.error.field.env');
  if (!isRunAsUser(user.trim())) problems.run_as_user = t('admin:enroll.error.field.run_as_user');
  if (!inRange(maxUses, ENROLL_MAX_USES_MAX)) {
    problems.max_uses = t('admin:enroll.form.maxUsesError', { max: ENROLL_MAX_USES_MAX });
  }
  if (!inRange(hours, ENROLL_EXPIRY_HOURS_MAX)) {
    problems.expires_in_hours = t('admin:enroll.form.expiryError', {
      max: ENROLL_EXPIRY_HOURS_MAX,
    });
  }
  if (!isEnrollApiUrl(apiUrl)) problems.api_url = t('admin:enroll.error.field.api_url');
  const refusal = enrollRefusal(error);
  const fieldError = (field: EnrollField): string | null => {
    if (shown && problems[field] !== undefined) return problems[field];
    if (refusal !== null && refusal.field === field) return t(refusal.key as never);
    return null;
  };
  const errorLine = (field: EnrollField, help: string) => {
    const message = fieldError(field);
    return message === null ? (
      <span className="admin-field__help">{help}</span>
    ) : (
      <span className="admin-error" role="alert" data-testid={`enroll-java-${field}-error`}>
        {message}
      </span>
    );
  };
  const submit = async (): Promise<void> => {
    setShown(true);
    setError(null);
    if (!allowed || !installable || Object.keys(problems).length > 0) return;
    setPending(true);
    try {
      const result = await createEnrollmentCode({
        kind: 'java',
        name: javaCodeName(appName, env.trim()),
        app_id: app.app_id,
        env: env.trim(),
        run_as_user: user.trim(),
        max_uses: Number(maxUses),
        expires_in_hours: Number(hours),
        api_url: apiUrl.trim().replace(/\/+$/, ''),
      });
      // A new agent token of the application exists now.
      void queryClient.invalidateQueries({ queryKey: enrollmentKeys.all() });
      void queryClient.invalidateQueries({ queryKey: adminTokenKeys.list(app.app_id) });
      void queryClient.invalidateQueries({ queryKey: adminAppKeys.all() });
      onCreated(result);
    } catch (failure) {
      setError(failure);
    } finally {
      setPending(false);
    }
  };
  const disabled = !allowed || !installable;
  return (
    <>
      <form
        className="enroll-form"
        noValidate
        onSubmit={(event) => {
          event.preventDefault();
          void submit();
        }}
        data-testid="enroll-java-form"
      >
        <p className="admin-note">{t('admin:enroll.java.intro')}</p>
        {!allowed ? (
          <p className="admin-muted" data-testid="enroll-not-allowed">
            {t('admin:enroll.notAllowed')}
          </p>
        ) : !installable ? (
          <Notice tone="warn" data-testid="enroll-java-not-installable">
            {t('admin:enroll.error.appNameNotInstallable')}
          </Notice>
        ) : null}
        <fieldset className="admin-form-grid enroll-fieldset" disabled={disabled}>
          <label className="admin-field">
            <span className="admin-field__label">{t('admin:enroll.form.env')}</span>
            <input
              className="admin-input"
              maxLength={32}
              value={env}
              aria-invalid={fieldError('env') !== null}
              onChange={(e) => {
                setEnv(e.target.value);
              }}
              data-testid="enroll-java-env"
            />
            {errorLine('env', t('admin:enroll.form.envHelp'))}
          </label>
          <label className="admin-field">
            <span className="admin-field__label">{t('admin:enroll.form.runAsUser')}</span>
            <input
              className="admin-input admin-input--mono"
              maxLength={32}
              value={user}
              required
              autoComplete="off"
              spellCheck={false}
              aria-invalid={fieldError('run_as_user') !== null}
              onChange={(e) => {
                setUser(e.target.value);
              }}
              data-testid="enroll-java-user"
            />
            {errorLine('run_as_user', t('admin:enroll.form.runAsUserHelp'))}
          </label>
          <label className="admin-field">
            <span className="admin-field__label">{t('admin:enroll.form.maxUses')}</span>
            <input
              className="admin-input"
              inputMode="numeric"
              value={maxUses}
              aria-invalid={fieldError('max_uses') !== null}
              onChange={(e) => {
                setMaxUses(e.target.value.replace(/[^0-9]/g, '').slice(0, 4));
              }}
              data-testid="enroll-java-max-uses"
            />
            {errorLine(
              'max_uses',
              t('admin:enroll.form.maxUsesHelp', {
                max: ENROLL_MAX_USES_MAX,
                default: ENROLL_MAX_USES_DEFAULT,
              }),
            )}
          </label>
          <label className="admin-field">
            <span className="admin-field__label">{t('admin:enroll.form.expiry')}</span>
            <input
              className="admin-input"
              inputMode="numeric"
              value={hours}
              aria-invalid={fieldError('expires_in_hours') !== null}
              onChange={(e) => {
                setHours(e.target.value.replace(/[^0-9]/g, '').slice(0, 3));
              }}
              data-testid="enroll-java-expiry"
            />
            {errorLine(
              'expires_in_hours',
              t('admin:enroll.form.expiryHelp', {
                max: ENROLL_EXPIRY_HOURS_MAX,
                default: ENROLL_EXPIRY_HOURS_DEFAULT,
              }),
            )}
          </label>
          <label className="admin-field">
            <span className="admin-field__label">{t('admin:enroll.form.apiUrl')}</span>
            <input
              className="admin-input admin-input--mono"
              value={apiUrl}
              aria-invalid={fieldError('api_url') !== null}
              onChange={(e) => {
                setApiUrl(e.target.value);
              }}
              data-testid="enroll-java-api-url"
            />
            {errorLine('api_url', t('admin:enroll.form.apiUrlHelp'))}
          </label>
        </fieldset>
        <Notice tone="info" data-testid="enroll-java-token-note">
          {t('admin:enroll.java.tokenNote')}
        </Notice>
        {refusal !== null && refusal.field === null ? (
          <RefusalNotice refusal={refusal} appId={app.app_id} data-testid="enroll-java-error" />
        ) : refusal === null && error !== null ? (
          <ErrorState error={errorInfo(error)} data-testid="enroll-java-error" />
        ) : null}
        <div className="admin-actions">
          <button
            type="submit"
            className="control-button control-button--primary"
            disabled={disabled || pending}
            data-testid="enroll-java-submit"
          >
            {pending ? t('admin:enroll.form.creating') : t('admin:enroll.form.createJava')}
          </button>
        </div>
      </form>
      {allowed ? <ActiveCodes appId={app.app_id} /> : null}
    </>
  );
}

/** The created java code: the command once, the token note, the hosts that used it, live. */
function JavaCreated({
  app,
  created,
  onDone,
}: {
  readonly app: JavaOneCommandProps['app'];
  readonly created: EnrollmentCreated;
  readonly onDone: () => void;
}) {
  const { t } = useTranslation(['common', 'admin']);
  const id = created.enrollment.id;
  const now = useClock(1_000);
  const codes = useEnrollmentCodes('java', { refetchMs: ENROLL_LIVE_POLL_MS });
  const code = codes.data?.data.find((row) => row.id === id) ?? created.enrollment;
  const active = code.state === 'active';
  const uses = useEnrollmentUses(id, { refetchMs: active ? ENROLL_LIVE_POLL_MS : false });
  const list = uses.data?.data ?? [];
  const used = Math.max(code.uses, list.length);
  const refusal = uses.isError ? enrollRefusal(uses.error) : null;
  return (
    <div className="enroll-created" data-testid="enroll-java-created">
      <CreatedCommand created={created} />
      <Notice tone="info" data-testid="enroll-java-token-issued">
        {t('admin:enroll.java.tokenIssued')}{' '}
        <Link to={appTokensPath(app.app_id)} data-testid="enroll-java-tokens-link">
          {t('admin:enroll.error.tokensLink')}
        </Link>
      </Notice>
      <section
        className="enroll-live"
        aria-label={t('admin:enroll.live.javaTitle')}
        data-testid="enroll-live"
      >
        <h4 className="admin-panel__title">{t('admin:enroll.live.javaTitle')}</h4>
        <UsesCounter code={code} used={used} reporting={null} now={now} />
        {uses.isError ? (
          refusal === null ? (
            <ErrorState error={errorInfo(uses.error)} />
          ) : (
            <RefusalNotice refusal={refusal} data-testid="enroll-uses-error" />
          )
        ) : (
          <UsesTable
            kind="java"
            uses={list}
            reporting={null}
            now={now}
            caption={t('admin:enroll.live.javaTitle')}
            truncated={list.length >= ENROLL_USES_LISTED}
          />
        )}
      </section>
      <div className="admin-actions">
        <button
          type="button"
          className="control-button"
          onClick={onDone}
          data-testid="enroll-java-done"
        >
          {t('admin:enroll.command.done')}
        </button>
      </div>
    </div>
  );
}

/** The application's active java codes: their commands were shown once; revoke what is unused. */
function ActiveCodes({ appId }: { readonly appId: number }) {
  const { t } = useTranslation(['common', 'admin']);
  const queryClient = useQueryClient();
  const now = useClock();
  const codes = useEnrollmentCodes('java');
  const [revoking, setRevoking] = useState<EnrollmentCode | null>(null);
  const mine = (codes.data?.data ?? []).filter(
    (code) => code.app_id === appId && code.state === 'active',
  );
  if (mine.length === 0) {
    return null;
  }
  return (
    <div className="enroll-live" data-testid="enroll-java-active">
      <p className="admin-note">{t('admin:enroll.java.active', { count: mine.length })}</p>
      <ul className="enroll-active-list">
        {mine.map((code) => (
          <li key={code.id} data-testid="enroll-java-active-code" data-code-id={code.id}>
            <span className="admin-code-word">{code.code_prefix}</span> ·{' '}
            <SafeText value={code.env} /> ·{' '}
            {t('admin:enroll.java.usedOf', { used: code.uses, count: code.max_uses })} ·{' '}
            {t('admin:enroll.live.expires')} <RelativeTimeCell iso={code.expires_at} now={now} />{' '}
            <CodeStatePill state={code.state} />{' '}
            <button
              type="button"
              className="enroll-link-button"
              onClick={() => {
                setRevoking(code);
              }}
              data-testid="enroll-java-revoke"
            >
              {t('admin:enroll.codes.revoke')}
            </button>
          </li>
        ))}
      </ul>
      <RevokeCodeDialog
        code={revoking}
        onCancel={() => {
          setRevoking(null);
        }}
        onDone={() => {
          setRevoking(null);
          void queryClient.invalidateQueries({ queryKey: enrollmentKeys.all() });
        }}
      />
    </div>
  );
}

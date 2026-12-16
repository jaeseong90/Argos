// SPDX-License-Identifier: Apache-2.0
//
// Shared parts of the one-command installation (docs/27 §3.3.14 (8), ADR-0011 C-346, docs/15
// §9.10): the command a new enrollment code comes with (shown once, with its copy button and the
// private CA variant behind a disclosure), the live counter and the list of the hosts that used a
// code, the state of a code, the revoke confirmation (the tokens a code issued stay valid: it says
// where to revoke them) and the translated text of the server's refusals. Used by the host agent tab
// of Administration > Integrations ("Add hosts") and by the agent install guide of an application
// ("Install with one command"), so its texts are in the admin catalog only.
//
// The command holds the enrollment code: it lives in the caller's component state while the view
// is open and nowhere else (no query cache, storage or URL); it is written to the clipboard only on
// the copy button. Host names, OS strings and creator names are collected or entered strings:
// text only (SafeText).
import { useEffect, useId, useRef, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import {
  revokeEnrollmentCode,
  type EnrollmentCode,
  type EnrollmentCreated,
  type EnrollmentState,
  type EnrollmentUse,
} from '../../../api/admin/enrollment';
import { isApiError } from '../../../api/errors';
import { CodeBlock } from '../../../components/CodeBlock';
import { Notice } from '../../../components/Notice';
import { SafeText } from '../../../components/SafeText';
import { hostPath } from '../../infra/paths';
import { RelativeTimeCell } from '../common/cells';
import { ConfirmDialog } from '../common/ConfirmDialog';

import './enrollment.css';

/** How long the copy result shows, ms. */
const COPY_FEEDBACK_MS = 2_000;

// ---------------------------------------------------------------------------------------------
// The server's refusals
// ---------------------------------------------------------------------------------------------

/** The form fields of a create request the server names in a 400 detail. */
export const ENROLL_FIELDS = [
  'name',
  'teams',
  'profile_id',
  'max_uses',
  'expires_in_hours',
  'api_url',
  'app_id',
  'env',
  'run_as_user',
] as const;
export type EnrollField = (typeof ENROLL_FIELDS)[number];

/** A refusal the screens explain in their own words. */
export interface EnrollRefusal {
  /** The i18n key of the sentence (admin namespace). */
  readonly key: string;
  /** The form field it belongs to, when the server named one. */
  readonly field: EnrollField | null;
  /** Whether the application's agent tokens are where to act (409 token_limit). */
  readonly tokensLink: boolean;
}

function isEnrollField(value: string | null): value is EnrollField {
  return value !== null && (ENROLL_FIELDS as readonly string[]).includes(value);
}

/**
 * The translated reason of a refused enrollment call, or null when the shared error state says
 * it better (429 with its wait, 5xx, network): 401 signed out, 403 administrators only, 404 the
 * code is gone, 409 `token_limit` (with the way to the application's tokens), 409
 * `secret_unavailable`, 409 `invalid_state` at 100 active codes, 400 or 422 with the field the
 * server named (the application name install.sh refuses has its own sentence).
 */
export function enrollRefusal(error: unknown): EnrollRefusal | null {
  if (!isApiError(error)) {
    return null;
  }
  const plain = (key: string): EnrollRefusal => ({ key, field: null, tokensLink: false });
  if (error.code === 'token_limit') {
    return { key: 'admin:enroll.error.tokenLimit', field: null, tokensLink: true };
  }
  if (error.code === 'secret_unavailable') {
    return plain('admin:enroll.error.secretUnavailable');
  }
  if (error.code === 'invalid_state' && error.hasDetail('active_limit')) {
    return plain('admin:enroll.error.activeLimit');
  }
  if (error.status === 401) {
    return plain('admin:enroll.error.signedOut');
  }
  if (error.status === 403) {
    return plain('admin:enroll.error.forbidden');
  }
  if (error.status === 404) {
    return plain('admin:enroll.error.notFound');
  }
  if (error.status === 400 || error.status === 422) {
    if (error.hasDetail('name_not_installable', 'app_id')) {
      return {
        key: 'admin:enroll.error.appNameNotInstallable',
        field: 'app_id',
        tokensLink: false,
      };
    }
    const detail = error.details.find((d) => isEnrollField(d.field));
    const field = detail === undefined ? null : (detail.field as EnrollField);
    return field === null
      ? plain('admin:enroll.error.invalid')
      : { key: `admin:enroll.error.field.${field}`, field, tokensLink: false };
  }
  return null;
}

/** The application's agent tokens (where a token_limit refusal is resolved). */
export function appTokensPath(appId: number): string {
  return `/admin/tokens?app=${String(appId)}`;
}

/** The refusal sentence of a whole request (not a field), with the tokens link when it helps. */
export function RefusalNotice({
  refusal,
  appId,
  'data-testid': testId,
}: {
  readonly refusal: EnrollRefusal;
  readonly appId?: number | null;
  readonly 'data-testid'?: string;
}) {
  const { t } = useTranslation(['common', 'admin']);
  return (
    <Notice tone="error" live="assertive" data-testid={testId}>
      <span>{t(refusal.key as never)}</span>
      {refusal.tokensLink && appId !== undefined && appId !== null ? (
        <>
          {' '}
          <Link to={appTokensPath(appId)} data-testid="enroll-tokens-link">
            {t('admin:enroll.error.tokensLink')}
          </Link>
        </>
      ) : null}
    </Notice>
  );
}

// ---------------------------------------------------------------------------------------------
// The command
// ---------------------------------------------------------------------------------------------

/** A command with its copy button; the result is announced next to the button. */
function CommandBlock({
  value,
  label,
  copyLabel,
  testId,
  focusOnShow = false,
}: {
  readonly value: string;
  readonly label: string;
  readonly copyLabel: string;
  readonly testId: string;
  /** Moves the focus to the copy button when shown (the command replaced the form). */
  readonly focusOnShow?: boolean;
}) {
  const { t } = useTranslation(['common', 'admin']);
  const [state, setState] = useState<'idle' | 'copied' | 'failed'>('idle');
  const timer = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const button = useRef<HTMLButtonElement>(null);
  useEffect(() => {
    if (focusOnShow) button.current?.focus();
    return () => {
      if (timer.current !== undefined) clearTimeout(timer.current);
    };
  }, [focusOnShow]);
  const finish = (next: 'copied' | 'failed'): void => {
    setState(next);
    if (timer.current !== undefined) clearTimeout(timer.current);
    timer.current = setTimeout(() => {
      setState('idle');
    }, COPY_FEEDBACK_MS);
  };
  const copy = (): void => {
    const clipboard = typeof navigator === 'undefined' ? undefined : navigator.clipboard;
    if (clipboard === undefined) {
      finish('failed');
      return;
    }
    clipboard.writeText(value).then(
      () => {
        finish('copied');
      },
      () => {
        finish('failed');
      },
    );
  };
  return (
    <div className="enroll-command">
      <CodeBlock
        value={value}
        language="text"
        foldLines={0}
        copyable={false}
        label={label}
        data-testid={testId}
      />
      <div className="admin-step__copy">
        {/* The focus stays on this button after a copy; the result is read out once. */}
        <button
          ref={button}
          type="button"
          className="control-button control-button--primary"
          onClick={copy}
          data-testid={`${testId}-copy`}
          data-copy-state={state}
        >
          {copyLabel}
        </button>
        <span className="admin-muted" role="status" data-testid={`${testId}-copy-status`}>
          {state === 'copied'
            ? t('admin:enroll.command.copied')
            : state === 'failed'
              ? t('admin:enroll.command.copyFailed')
              : ''}
        </span>
      </div>
    </div>
  );
}

/**
 * The command of a new code, once: the warning that it is shown once, the command with its copy
 * button, what the script does, and the private CA variant behind a disclosure.
 */
export function CreatedCommand({ created }: { readonly created: EnrollmentCreated }) {
  const { t } = useTranslation(['common', 'admin']);
  const kind = created.enrollment.kind;
  return (
    <div className="enroll-created" data-testid="enroll-created">
      <Notice tone="warn" data-testid="enroll-once">
        {t('admin:enroll.command.once')}
      </Notice>
      <h3 className="admin-panel__title">
        {kind === 'host'
          ? t('admin:enroll.command.hostTitle')
          : t('admin:enroll.command.javaTitle')}
      </h3>
      <CommandBlock
        value={created.install_command}
        label={t('admin:enroll.command.label')}
        copyLabel={t('admin:enroll.command.copy')}
        testId="enroll-command"
        focusOnShow
      />
      <p className="admin-note" data-testid="enroll-command-help">
        {kind === 'host' ? t('admin:enroll.command.hostHelp') : t('admin:enroll.command.javaHelp')}
      </p>
      <details className="admin-panel admin-manual" data-testid="enroll-private-ca">
        <summary data-testid="enroll-private-ca-toggle">
          {t('admin:enroll.command.privateCa')}
        </summary>
        <div className="admin-manual__body">
          <p className="admin-note">{t('admin:enroll.command.privateCaHelp')}</p>
          <CommandBlock
            value={created.install_command_private_ca}
            label={t('admin:enroll.command.privateCaLabel')}
            copyLabel={t('admin:enroll.command.copyCa')}
            testId="enroll-command-ca"
          />
        </div>
      </details>
    </div>
  );
}

// ---------------------------------------------------------------------------------------------
// State, counter and uses
// ---------------------------------------------------------------------------------------------

/** The state of a code with its dot; the label always carries the meaning. */
export function CodeStatePill({ state }: { readonly state: EnrollmentState }) {
  const { t } = useTranslation(['common', 'admin']);
  return (
    <span className="enroll-state" data-state={state} data-testid="enroll-code-state">
      <span className="enroll-state__dot" aria-hidden="true" />
      <span>{t(`admin:enroll.codes.stateValue.${state}`)}</span>
    </span>
  );
}

/**
 * "N of M hosts installed with this code" for a code being watched (announced politely as it
 * grows), the hosts reporting already when known, and the code's state and expiry.
 */
export function UsesCounter({
  code,
  used,
  reporting,
  now,
}: {
  readonly code: EnrollmentCode;
  readonly used: number;
  /** Hosts of the uses reporting now (host codes), null when not known. */
  readonly reporting: number | null;
  readonly now: number;
}) {
  const { t } = useTranslation(['common', 'admin']);
  return (
    <div className="enroll-counter" data-testid="enroll-counter">
      <p
        className="enroll-counter__value"
        role="status"
        aria-live="polite"
        data-testid="enroll-counter-used"
        data-used={String(used)}
        data-max={String(code.max_uses)}
      >
        {code.kind === 'host'
          ? t('admin:enroll.live.hostUsed', { used, count: code.max_uses })
          : t('admin:enroll.live.javaUsed', { used, count: code.max_uses })}
      </p>
      <p className="admin-muted enroll-counter__facts">
        {reporting === null ? null : (
          <span data-testid="enroll-counter-reporting" data-reporting={String(reporting)}>
            {t('admin:enroll.live.reporting', { count: reporting })}
          </span>
        )}
        <CodeStatePill state={code.state} />
        <span data-testid="enroll-counter-expires">
          {t('admin:enroll.live.expires')} <RelativeTimeCell iso={code.expires_at} now={now} />
        </span>
      </p>
      {used === 0 && code.state === 'active' ? (
        <p className="admin-muted" data-testid="enroll-counter-waiting">
          {t('admin:enroll.live.waiting')}
        </p>
      ) : null}
    </div>
  );
}

/** One result of a use, with the way to make a token bound elsewhere count. */
function UseResult({ use }: { readonly use: EnrollmentUse }) {
  const { t } = useTranslation(['common', 'admin']);
  return (
    <span data-testid="enroll-use-result" data-result={use.result}>
      {t(`admin:enroll.uses.resultValue.${use.result}`)}
      {use.result === 'bound_to_other_token' ? (
        <span className="admin-field__help"> {t('admin:enroll.uses.boundHelp')}</span>
      ) : null}
    </span>
  );
}

/**
 * The uses of a code, newest first: time, the host name it reported (a link to the host's page for
 * host codes), the address it came from, its OS and CPU, the result and, for host codes, whether
 * the host reports to Argos yet.
 */
export function UsesTable({
  kind,
  uses,
  reporting,
  now,
  caption,
  truncated = false,
}: {
  readonly kind: EnrollmentCode['kind'];
  readonly uses: readonly EnrollmentUse[];
  /** Host entity id → reporting now (host codes), null when not known. */
  readonly reporting: ReadonlyMap<string, boolean> | null;
  readonly now: number;
  readonly caption: ReactNode;
  readonly truncated?: boolean;
}) {
  const { t } = useTranslation(['common', 'admin']);
  if (uses.length === 0) {
    return (
      <p className="admin-muted" data-testid="enroll-uses-none">
        {t('admin:enroll.uses.none')}
      </p>
    );
  }
  const showStatus = kind === 'host' && reporting !== null;
  return (
    <div className="enroll-uses-wrap">
      <table className="enroll-uses" data-testid="enroll-uses">
        <caption className="visually-hidden">{caption}</caption>
        <thead>
          <tr>
            <th scope="col">{t('admin:enroll.uses.time')}</th>
            <th scope="col">{t('admin:enroll.uses.host')}</th>
            <th scope="col">{t('admin:enroll.uses.address')}</th>
            <th scope="col">{t('admin:enroll.uses.os')}</th>
            <th scope="col">{t('admin:enroll.uses.result')}</th>
            {showStatus ? <th scope="col">{t('admin:enroll.uses.status')}</th> : null}
          </tr>
        </thead>
        <tbody>
          {uses.map((use) => {
            const reports =
              use.entity_id === null || reporting === null
                ? false
                : (reporting.get(use.entity_id) ?? false);
            return (
              <tr key={use.id} data-testid="enroll-use" data-use-id={use.id}>
                <td>
                  <RelativeTimeCell iso={use.used_at} now={now} />
                </td>
                <td>
                  {kind === 'host' && use.entity_id !== null ? (
                    <Link to={hostPath(use.entity_id)} data-testid="enroll-use-host-link">
                      <SafeText value={use.host_name} />
                    </Link>
                  ) : (
                    <SafeText value={use.host_name} data-testid="enroll-use-host" />
                  )}
                </td>
                <td>
                  <SafeText value={use.address} mono />
                </td>
                <td>
                  <SafeText
                    value={[use.os ?? '', use.arch ?? ''].filter((v) => v !== '').join(' · ')}
                  />
                </td>
                <td>
                  <UseResult use={use} />
                </td>
                {showStatus ? (
                  <td data-testid="enroll-use-status" data-reporting={String(reports)}>
                    {reports
                      ? t('admin:enroll.uses.statusValue.reporting')
                      : t('admin:enroll.uses.statusValue.waiting')}
                  </td>
                ) : null}
              </tr>
            );
          })}
        </tbody>
      </table>
      {truncated ? (
        <p className="admin-field__help" data-testid="enroll-uses-truncated">
          {t('admin:enroll.uses.truncated', { count: uses.length })}
        </p>
      ) : null}
    </div>
  );
}

// ---------------------------------------------------------------------------------------------
// Revoke
// ---------------------------------------------------------------------------------------------

/**
 * Revokes a code after a confirmation that says what happens: no new host can use it, the tokens
 * it issued stay valid, and where to revoke those (the host tokens of the host agent tab, or the
 * application's agent tokens for a java code).
 */
export function RevokeCodeDialog({
  code,
  onCancel,
  onDone,
  onShowHostTokens,
}: {
  readonly code: EnrollmentCode | null;
  readonly onCancel: () => void;
  readonly onDone: (revoked: EnrollmentCode) => void;
  /** Host codes: shows the host token list (the dialog closes first). */
  readonly onShowHostTokens?: () => void;
}) {
  const { t } = useTranslation(['common', 'admin']);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const noteId = useId();
  const refusal = enrollRefusal(error);
  const close = (): void => {
    setError(null);
    onCancel();
  };
  return (
    <ConfirmDialog
      open={code !== null}
      title={t('admin:enroll.codes.revokeTitle')}
      impact={t('admin:enroll.codes.revokeImpact')}
      okLabel={t('admin:enroll.codes.revoke')}
      pending={pending}
      error={refusal === null ? error : null}
      onCancel={close}
      onOk={() => {
        if (code === null) return;
        setPending(true);
        setError(null);
        void revokeEnrollmentCode(code.id)
          .then((revoked) => {
            onDone(revoked);
          })
          .catch((failure: unknown) => {
            setError(failure);
          })
          .finally(() => {
            setPending(false);
          });
      }}
    >
      {code === null ? null : (
        <>
          <p className="admin-note" data-testid="enroll-revoke-code">
            <SafeText value={code.name} /> ·{' '}
            <span className="admin-code-word">{code.code_prefix}</span>
          </p>
          <p className="admin-note" id={noteId} data-testid="enroll-revoke-tokens">
            {code.kind === 'host'
              ? t('admin:enroll.codes.revokeHostTokens')
              : t('admin:enroll.codes.revokeJavaToken')}{' '}
            {code.kind === 'host' ? (
              onShowHostTokens === undefined ? null : (
                <button
                  type="button"
                  className="enroll-link-button"
                  aria-describedby={noteId}
                  onClick={() => {
                    setError(null);
                    onShowHostTokens();
                  }}
                  data-testid="enroll-revoke-host-tokens"
                >
                  {t('admin:enroll.codes.hostTokensLink')}
                </button>
              )
            ) : code.app_id === null ? null : (
              <Link to={appTokensPath(code.app_id)} data-testid="enroll-revoke-app-tokens">
                {t('admin:enroll.codes.appTokensLink')}
              </Link>
            )}
          </p>
          {refusal === null ? null : (
            <RefusalNotice refusal={refusal} data-testid="enroll-revoke-error" />
          )}
        </>
      )}
    </ConfirmDialog>
  );
}

// SPDX-License-Identifier: Apache-2.0
//
// "E-mail address" of the account page (docs/15 §9.11, ADR-0010 C-284 (4)): the caller's own address,
// changed or removed after confirming the current password (a wrong password counts towards the
// lockout like a failed login). Optional; used only for alert notifications. The address is
// personal data: it stays in this form and its query cache, never in storage or the URL.
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useId, useState, type SubmitEvent } from 'react';
import { useTranslation } from 'react-i18next';

import { isApiError } from '../../api/errors';
import { EMAIL_MAX, getAccountEmail, putAccountEmail, teamKeys, validEmail } from '../../api/teams';

type EmailError =
  | { readonly key: 'invalid' | 'required' | 'currentIncorrect' | 'locked' | 'failedNoId' }
  | { readonly key: 'failed'; readonly requestId: string };

/** The message of a refused change. */
export function emailErrorOf(failure: unknown): EmailError {
  if (isApiError(failure)) {
    if (failure.status === 423) {
      return { key: 'locked' };
    }
    if (failure.details.some((d) => d.field === 'current' && d.reason === 'incorrect')) {
      return { key: 'currentIncorrect' };
    }
    if (failure.details.some((d) => d.field === 'current' && d.reason === 'required')) {
      return { key: 'required' };
    }
    if (failure.details.some((d) => d.field === 'email')) {
      return { key: 'invalid' };
    }
    if (failure.requestId !== null && failure.requestId !== '') {
      return { key: 'failed', requestId: failure.requestId };
    }
  }
  return { key: 'failedNoId' };
}

export function AccountEmailForm() {
  const { t } = useTranslation(['common', 'auth']);
  const id = useId();
  const queryClient = useQueryClient();
  const stored = useQuery({ queryKey: teamKeys.email(), queryFn: getAccountEmail });
  // What the user typed; null shows the stored address (no copy kept in an effect).
  const [draft, setDraft] = useState<string | null>(null);
  const [current, setCurrent] = useState('');
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<EmailError | null>(null);
  const [done, setDone] = useState<'saved' | 'cleared' | null>(null);

  const address = draft ?? stored.data ?? '';

  const submit = (event: SubmitEvent<HTMLFormElement>): void => {
    event.preventDefault();
    if (submitting) {
      return;
    }
    if (!validEmail(address)) {
      setError({ key: 'invalid' });
      return;
    }
    if (current === '') {
      setError({ key: 'required' });
      return;
    }
    setSubmitting(true);
    setError(null);
    setDone(null);
    putAccountEmail(current, address.trim())
      .then((saved) => {
        setCurrent('');
        setDraft(null);
        setDone(saved === null ? 'cleared' : 'saved');
        queryClient.setQueryData(teamKeys.email(), saved);
      })
      .catch((failure: unknown) => {
        setError(emailErrorOf(failure));
      })
      .finally(() => {
        setSubmitting(false);
      });
  };

  const errorId = `${id}-error`;
  return (
    <form className="auth-form" onSubmit={submit} noValidate data-testid="account-email">
      <label className="auth-form__field">
        <span>{t('auth:account.email.address')}</span>
        <input
          type="email"
          autoComplete="email"
          spellCheck={false}
          maxLength={EMAIL_MAX}
          value={address}
          aria-describedby={error === null ? undefined : errorId}
          onChange={(e) => {
            setDraft(e.target.value);
            setDone(null);
          }}
          data-testid="account-email-address"
        />
      </label>
      <label className="auth-form__field">
        <span>{t('auth:account.email.current')}</span>
        <input
          type="password"
          autoComplete="current-password"
          value={current}
          onChange={(e) => {
            setCurrent(e.target.value);
          }}
          data-testid="account-email-current"
        />
      </label>
      <p className="auth-form__hint">{t('auth:account.email.currentHelp')}</p>
      {error !== null && (
        <p className="auth-form__error" role="alert" id={errorId} data-testid="account-email-error">
          {error.key === 'failed'
            ? t('auth:account.email.error.failed', { requestId: error.requestId })
            : t(`auth:account.email.error.${error.key}`)}
        </p>
      )}
      {done !== null && error === null && (
        <p className="auth-form__success" role="status" data-testid="account-email-success">
          {done === 'saved' ? t('auth:account.email.saved') : t('auth:account.email.cleared')}
        </p>
      )}
      <button
        type="submit"
        className="auth-form__submit"
        disabled={submitting || stored.isPending}
        data-testid="account-email-submit"
      >
        {submitting ? t('auth:account.email.submitting') : t('auth:account.email.submit')}
      </button>
    </form>
  );
}

// SPDX-License-Identifier: Apache-2.0
//
// /login (docs/15 §9.11, §4.3 deep link 1): user name and password; failures are generic, a lock
// and the rate limit say so; must_change_password leads to the forced password change before the
// shell opens; success returns to `next` (same-origin path only, docs/15 §4.3).
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  useEffect,
  useRef,
  useState,
  type KeyboardEvent,
  type ReactNode,
  type SubmitEvent,
} from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate, useSearchParams } from 'react-router';

import { fetchSetupStatus } from '../../api/auth';
import { queryKeys } from '../../api/queryKeys';
import { useDocumentTitle } from '../../app/useDocumentTitle';
import { BrandMark } from '../../components/BrandMark';
import { DemoBanner } from '../../components/DemoBanner';
import { supportedLanguages } from '../../i18n';
import { useLanguage } from '../../i18n/useLanguage';
import { useAuthStore } from '../../state/authStore';
import { safeNextPath } from '../../state/urlState';

import './auth.css';
import { loginErrorMessage, type AuthMessage } from './authErrors';
import { PasswordChangeForm } from './PasswordChangeForm';
import { signIn } from './session';

const LANGUAGE_LABEL_KEYS = { en: 'language.en', ko: 'language.ko' } as const;

export interface AuthPageFrameProps {
  /** Build version, rendered as text (DSN-19-10). */
  readonly version: string;
  readonly children: ReactNode;
}

/**
 * Decorative response-time scatter behind the auth card (an XLog motif, aria-hidden). Points come
 * from a fixed seed so every render, test and screenshot is the same. Decoration never uses the
 * signal colours (docs/15 §13.1: red and orange mean errors and slowness): the dense bottom band
 * is blue, the few high points a deeper or a lighter blue (no grey: it read as dust).
 */
type BackdropKind = 'normal' | 'accent' | 'quiet';

const BACKDROP_POINTS: readonly {
  x: number;
  y: number;
  r: number;
  kind: BackdropKind;
}[] = (() => {
  let seed = 20261202;
  const next = (): number => {
    seed = (seed * 1103515245 + 12345) % 2147483648;
    return seed / 2147483648;
  };
  const points: { x: number; y: number; r: number; kind: BackdropKind }[] = [];
  for (let i = 0; i < 140; i++) {
    const x = next() * 1440;
    const roll = next();
    const kind: BackdropKind = roll < 0.05 ? 'accent' : roll < 0.15 ? 'quiet' : 'normal';
    // most points sit near the bottom, a few reach up the plot
    const height = kind === 'normal' ? Math.pow(next(), 3) * 220 : 120 + next() * 260;
    points.push({ x, y: 400 - height, r: 2 + next() * 2.5, kind });
  }
  return points;
})();

function AuthBackdrop() {
  return (
    <svg
      className="auth-page__backdrop"
      viewBox="0 0 1440 400"
      preserveAspectRatio="xMidYMax slice"
      aria-hidden="true"
      focusable="false"
    >
      {BACKDROP_POINTS.map((p, i) => (
        <circle
          key={i}
          cx={p.x.toFixed(1)}
          cy={p.y.toFixed(1)}
          r={p.r.toFixed(1)}
          className={`auth-page__dot auth-page__dot--${p.kind}`}
        />
      ))}
    </svg>
  );
}

/** Shared frame of /login and /setup: product name, pre-release note, language, version. */
export function AuthPageFrame({ version, children }: AuthPageFrameProps) {
  const { t } = useTranslation();
  const { language, setLanguage } = useLanguage();
  return (
    <main className="auth-page">
      <AuthBackdrop />
      <div className="auth-page__panel">
        {/* Demo profile only (setup/status demo_mode, WO-41): also before sign-in. */}
        <DemoBanner placement="page" />
        <header className="auth-page__header">
          <div className="auth-brand">
            <BrandMark className="auth-brand__mark" />
            <h1>{t('app.name')}</h1>
          </div>
          <p>{t('app.tagline')}</p>
        </header>
        <p className="auth-page__notice">{t('app.status.preRelease')}</p>
        {children}
        <footer className="auth-page__footer">
          <nav
            aria-label={t('language.label')}
            className="auth-page__languages"
            data-testid="login-language"
          >
            {supportedLanguages.map((code) => (
              <button
                key={code}
                type="button"
                lang={code}
                aria-pressed={language === code}
                onClick={() => {
                  setLanguage(code);
                }}
              >
                {t(LANGUAGE_LABEL_KEYS[code])}
              </button>
            ))}
          </nav>
          <p className="auth-page__version">{t('app.version', { version })}</p>
        </footer>
      </div>
    </main>
  );
}

export interface LoginPageProps {
  readonly version: string;
}

export function LoginPage({ version }: LoginPageProps) {
  const { t } = useTranslation(['common', 'auth']);
  const navigate = useNavigate();
  const [params] = useSearchParams();
  // Without a `next`, the first screen: the live console (ADR-0011 C-329 (1)).
  const next = safeNextPath(params.get('next')) ?? '/live';
  const sessionEnded = useAuthStore((s) => s.status === 'expired');
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<AuthMessage | null>(null);
  const [mustChange, setMustChange] = useState(false);
  const [showPassword, setShowPassword] = useState(false);
  const [capsLock, setCapsLock] = useState(false);
  const usernameRef = useRef<HTMLInputElement>(null);
  useEffect(() => {
    // the first field takes the focus on arrival (keyboard sign-in without a click)
    usernameRef.current?.focus();
  }, []);
  const queryClient = useQueryClient();
  const setup = useQuery({
    queryKey: queryKeys.setup.status(),
    queryFn: fetchSetupStatus,
    staleTime: 60_000,
    retry: false,
  });
  useDocumentTitle(mustChange ? t('auth:forcedChange.title') : t('auth:login.documentTitle'));

  const trackCapsLock = (event: KeyboardEvent<HTMLInputElement>): void => {
    setCapsLock(event.getModifierState('CapsLock'));
  };

  const submit = (event: SubmitEvent<HTMLFormElement>): void => {
    event.preventDefault();
    if (submitting) {
      return;
    }
    if (username === '' || password === '') {
      setError({ key: 'login.error.required' });
      return;
    }
    setSubmitting(true);
    setError(null);
    signIn(username, password, queryClient)
      .then((result) => {
        setPassword('');
        setShowPassword(false);
        if (result.must_change_password) {
          setMustChange(true);
          return;
        }
        void navigate(next, { replace: true });
      })
      .catch((failure: unknown) => {
        setPassword('');
        setShowPassword(false);
        setError(loginErrorMessage(failure));
      })
      .finally(() => {
        setSubmitting(false);
      });
  };

  if (mustChange) {
    return (
      <AuthPageFrame version={version}>
        <section aria-labelledby="forced-change-title" className="auth-section">
          <h2 id="forced-change-title">{t('auth:forcedChange.title')}</h2>
          <p>{t('auth:forcedChange.description')}</p>
          <PasswordChangeForm
            onChanged={() => {
              useAuthStore.getState().setMustChangePassword(false);
              void navigate(next, { replace: true });
            }}
          />
        </section>
      </AuthPageFrame>
    );
  }

  return (
    <AuthPageFrame version={version}>
      <section aria-labelledby="login-title" className="auth-section">
        <h2 id="login-title">{t('auth:login.title')}</h2>
        {sessionEnded && (
          <p className="auth-form__info" role="status" data-testid="login-session-ended">
            {t('auth:login.sessionEnded')}
          </p>
        )}
        <form className="auth-form" onSubmit={submit} noValidate data-testid="login-form">
          <label className="auth-form__field">
            <span>{t('auth:login.username')}</span>
            <input
              type="text"
              name="username"
              autoComplete="username"
              autoCapitalize="none"
              spellCheck={false}
              maxLength={256}
              ref={usernameRef}
              value={username}
              onChange={(e) => {
                setUsername(e.target.value);
              }}
              data-testid="login-username"
            />
          </label>
          <div className="auth-form__field">
            <label htmlFor="login-password">{t('auth:login.password')}</label>
            <div className="auth-form__password">
              <input
                id="login-password"
                type={showPassword ? 'text' : 'password'}
                name="password"
                autoComplete="current-password"
                maxLength={512}
                value={password}
                onChange={(e) => {
                  setPassword(e.target.value);
                }}
                onKeyDown={trackCapsLock}
                onKeyUp={trackCapsLock}
                onBlur={() => {
                  setCapsLock(false);
                }}
                aria-describedby={capsLock ? 'login-caps-lock' : undefined}
                data-testid="login-password"
              />
              <button
                type="button"
                className="auth-form__reveal"
                aria-pressed={showPassword}
                aria-controls="login-password"
                aria-label={
                  showPassword ? t('auth:login.hidePassword') : t('auth:login.showPassword')
                }
                title={showPassword ? t('auth:login.hidePassword') : t('auth:login.showPassword')}
                onClick={() => {
                  setShowPassword((v) => !v);
                }}
                data-testid="login-password-reveal"
              >
                <svg
                  className="auth-form__reveal-icon"
                  viewBox="0 0 24 24"
                  aria-hidden="true"
                  focusable="false"
                >
                  <path d="M2 12s3.6-7 10-7 10 7 10 7-3.6 7-10 7S2 12 2 12Z" />
                  <circle cx="12" cy="12" r="3" />
                  {showPassword && <path d="M4 4l16 16" />}
                </svg>
              </button>
            </div>
            {capsLock && (
              <p
                id="login-caps-lock"
                className="auth-form__caps"
                role="status"
                data-testid="login-caps-lock"
              >
                {t('auth:login.capsLock')}
              </p>
            )}
          </div>
          {error !== null && (
            <p className="auth-form__error" role="alert" data-testid="login-error">
              {t(`auth:${error.key}`, error.values ?? {})}
            </p>
          )}
          <button
            type="submit"
            className="auth-form__submit"
            disabled={submitting}
            data-testid="login-submit"
          >
            {submitting ? t('auth:login.submitting') : t('auth:login.submit')}
          </button>
        </form>
        {setup.data?.needs_setup === true && (
          <p className="auth-form__info" data-testid="login-setup-hint">
            {t('auth:login.setupHint')} <Link to="/setup">{t('auth:login.setupLink')}</Link>
          </p>
        )}
      </section>
    </AuthPageFrame>
  );
}

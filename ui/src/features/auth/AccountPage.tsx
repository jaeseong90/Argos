// SPDX-License-Identifier: Apache-2.0
//
// /account (docs/15 §9.11, ADR-0010 C-168 (2), C-271): who is logged in and the role, the password
// change with the policy hint, "My sessions" (own live sessions, ending the others; docs/16 §7.10,
// C-136 (3)), the UI language and the colour theme, the user's teams and own e-mail address (ADR-0010
// C-284 (3), (4)). Every block is a white card on the canvas: the
// password beside the account facts and the display preferences, the sessions under both.
import { useQueryClient } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';

import { queryKeys } from '../../api/queryKeys';
import { Card } from '../../components/Card';
import { PageHeader } from '../../components/PageHeader';
import { SafeText } from '../../components/SafeText';
import { Segmented } from '../../components/Segmented';
import { ThemeSwitch } from '../../components/ThemeSwitch';
import { supportedLanguages } from '../../i18n';
import { useLanguage } from '../../i18n/useLanguage';
import { useAuthStore } from '../../state/authStore';
import { AlertSoundSettings } from '../alerts/sound/AlertSoundSettings';

import { AccountEmailForm } from './AccountEmailForm';
import './auth.css';
import { MyNotifications } from './MyNotifications';
import { MyTeams } from './MyTeams';
import { OwnSessions } from './OwnSessions';
import { PasswordChangeForm } from './PasswordChangeForm';

const LANGUAGE_LABEL_KEYS = { en: 'language.en', ko: 'language.ko' } as const;
const ROLE_KEYS = {
  viewer: 'shell:role.viewer',
  operator: 'shell:role.operator',
  admin: 'shell:role.admin',
} as const;

export function AccountPage() {
  const { t } = useTranslation(['common', 'auth', 'shell']);
  const user = useAuthStore((s) => s.user);
  const role = useAuthStore((s) => s.role);
  const { language, setLanguage } = useLanguage();
  const queryClient = useQueryClient();

  return (
    <div className="account-page" data-testid="account-page">
      <PageHeader title={t('auth:account.title')} description={t('auth:account.description')} />
      <div className="account-page__grid">
        <Card
          id="account-password"
          className="account-card account-card--password"
          title={t('auth:account.passwordTitle')}
          description={t('auth:account.passwordDescription')}
        >
          <PasswordChangeForm
            showSuccess
            onChanged={() => {
              // The change signed the other sessions out (16 §7.4): list what is left.
              void queryClient.invalidateQueries({ queryKey: queryKeys.auth.sessions() });
            }}
          />
        </Card>
        <div className="account-page__side">
          <Card
            id="account-profile"
            className="account-card"
            title={t('auth:account.profileTitle')}
          >
            <dl className="account-page__facts">
              <dt>{t('auth:account.user')}</dt>
              <dd>
                {/* User names are untrusted input (docs/16 §9.1) although the contract does not flag them. */}
                <SafeText value={user?.username} data-testid="account-username" />
              </dd>
              <dt>{t('auth:account.role')}</dt>
              <dd data-testid="account-role">
                {role === null ? t('shell:role.none') : t(ROLE_KEYS[role])}
              </dd>
              <dt>{t('auth:account.teams')}</dt>
              <dd>
                <MyTeams />
              </dd>
            </dl>
          </Card>
          <Card
            id="account-email"
            className="account-card account-card--email"
            title={t('auth:account.emailTitle')}
            description={t('auth:account.emailDescription')}
          >
            <AccountEmailForm />
          </Card>
          <Card
            id="account-display"
            className="account-card"
            title={t('auth:account.displayTitle')}
            description={t('auth:account.displayDescription')}
          >
            <div className="account-preference">
              <div className="account-preference__text">
                <h3 id="account-language" className="account-preference__title">
                  {t('auth:account.languageTitle')}
                </h3>
                <p className="account-preference__hint">{t('auth:account.languageDescription')}</p>
              </div>
              <Segmented
                ariaLabel={t('auth:account.languageTitle')}
                value={language}
                onChange={setLanguage}
                options={supportedLanguages.map((code) => ({
                  value: code,
                  label: <span lang={code}>{t(LANGUAGE_LABEL_KEYS[code])}</span>,
                  'data-testid': `account-language-${code}`,
                }))}
              />
            </div>
            <div className="account-preference">
              <div className="account-preference__text">
                <h3 id="account-theme" className="account-preference__title">
                  {t('auth:account.themeTitle')}
                </h3>
                <p className="account-preference__hint">{t('auth:account.themeDescription')}</p>
              </div>
              <ThemeSwitch ariaLabel={t('auth:account.themeTitle')} data-testid="account-theme" />
            </div>
          </Card>
        </div>
      </div>
      <MyNotifications />
      {/* Browser alert sound and desktop notifications (ADR-0011 C-313, C-314). */}
      <AlertSoundSettings />
      <OwnSessions />
    </div>
  );
}

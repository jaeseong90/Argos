// SPDX-License-Identifier: Apache-2.0
//
// An address that matches no screen, inside the shell (docs/15 §6.7, ADR-0010 C-271): the top bar
// and the menu stay, so the way on is in view; the page is a card with the brand mark, the fact,
// the address that was asked for (text only: it is whatever the link said), the next step and the
// way back. Before this it was a bare text page outside the shell.
import { useTranslation } from 'react-i18next';
import { Link, useLocation, useNavigate } from 'react-router';

import { useDocumentTitle } from '../app/useDocumentTitle';
import { BrandMark } from '../components/BrandMark';
import { Card } from '../components/Card';
import { SafeText } from '../components/SafeText';

/** The not-found page of the shell. */
export function ShellNotFound() {
  const { t } = useTranslation(['common', 'shell']);
  const location = useLocation();
  const navigate = useNavigate();
  const title = t('route.notFound.title');
  useDocumentTitle(title);
  // A history entry to go back to: the router's own index (0 on a direct visit).
  const index = (window.history.state as { idx?: number } | null)?.idx ?? 0;
  return (
    <div className="not-found" data-testid="route-not-found">
      <Card className="not-found__card" aria-label={title}>
        <div className="not-found__body">
          <BrandMark className="not-found__mark" />
          <h1 className="not-found__title">{title}</h1>
          <p className="not-found__text">{t('route.notFound.description')}</p>
          <p className="not-found__path" data-testid="route-not-found-path">
            <SafeText value={location.pathname} mono showTitle={false} />
          </p>
          <div className="not-found__actions">
            <Link className="control-button control-button--primary" to="/">
              {t('route.notFound.home')}
            </Link>
            {index > 0 ? (
              <button
                type="button"
                className="control-button"
                onClick={() => {
                  void navigate(-1);
                }}
                data-testid="route-not-found-back"
              >
                {t('route.notFound.back')}
              </button>
            ) : null}
          </div>
        </div>
      </Card>
    </div>
  );
}

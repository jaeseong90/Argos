// SPDX-License-Identifier: Apache-2.0
//
// Element of every screen route: checks the permission of the screen (a 403 state instead of the
// screen; the server enforces anyway, docs/15 §11) and renders the screen's component loaded by
// its registry entry (`load`, screens.ts), or its placeholder until its work order adds one
// (WO-31..39). It also titles the document with the screen's label (useDocumentTitle), so screen
// components do not set the title themselves. Lazy-loaded per route (docs/15 §14).
import type { ComponentType } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';

import { useUiMenu } from '../api/uiMenu';
import { useDocumentTitle } from '../app/useDocumentTitle';
import { ErrorState } from '../components/ErrorState';
import { useCan } from '../state/permissions';

import { hiddenFromMenu } from './menuVisibility';
import { useCurrentScreen } from './navigation';
import { RoutePending } from './RoutePending';
import type { ScreenDef } from './screens';

interface GuardedProps {
  readonly screen: ScreenDef;
  readonly body: ComponentType | null;
}

function Guarded({ screen, body: Body }: GuardedProps) {
  const allowed = useCan(screen.permission);
  const navigate = useNavigate();
  const { t } = useTranslation(['common', 'shell']);
  const title = t(`shell:screen.${screen.label}`);
  // Every screen (built, placeholder or refused) is titled by its registry label (WCAG 2.4.2).
  useDocumentTitle(title);
  if (!allowed) {
    return (
      <section data-testid="route-forbidden">
        <h1 className="route-pending__title">{title}</h1>
        <ErrorState
          error={{ status: 403, code: 'forbidden' }}
          onRetry={() => {
            void navigate(-1);
          }}
        />
      </section>
    );
  }
  return (
    <>
      <HiddenFromMenuNote screen={screen} />
      {Body === null ? <RoutePending screen={screen} /> : <Body />}
    </>
  );
}

/**
 * A screen an administrator hid from the menu still opens (bookmarks, links, ADR-0011 C-332 (1));
 * one muted line says why the menu does not show it. Kiosk and wall layouts leave it out (CSS).
 */
function HiddenFromMenuNote({ screen }: { readonly screen: ScreenDef }) {
  const { t } = useTranslation(['shell']);
  const menu = useUiMenu().data;
  if (!hiddenFromMenu(screen, menu)) {
    return null;
  }
  return (
    <p className="route-hidden-note" data-testid="route-hidden-note">
      {t('shell:menu.hiddenNote')}
    </p>
  );
}

export interface ScreenRouteProps {
  /** The screen's component, or null for the placeholder. */
  readonly body?: ComponentType | null;
}

export function ScreenRoute({ body = null }: ScreenRouteProps) {
  const screen = useCurrentScreen();
  return screen === null ? null : <Guarded screen={screen} body={body} />;
}

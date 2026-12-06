// SPDX-License-Identifier: Apache-2.0
//
// Test helpers of the SLO screens: the routes rendered in a memory router with the query client
// and the eager i18n catalogs (ADR-0010 C-285 (9)); the API fixtures are in fixtures.ts.
import { QueryClientProvider } from '@tanstack/react-query';
import type { ReactNode } from 'react';
import { I18nextProvider } from 'react-i18next';
import { createMemoryRouter, RouterProvider } from 'react-router';

import { createQueryClient } from '../../../api/queryClient';
import { installDomStubs } from '../../../components/testing/dom';
import { createI18n, type SupportedLanguage } from '../../../i18n';
import { CommonQ, SlosQ } from '../../../state/urlState';
import { SloPage } from '../SloPage';
import { SlosPage } from '../SlosPage';

/** The SLO screens at `path` (and an extra element at `/extra` for components). */
export function slosApp(
  path: string,
  options: { language?: SupportedLanguage; extra?: ReactNode } = {},
) {
  installDomStubs();
  const router = createMemoryRouter(
    [
      {
        path: '/slos',
        element: <SlosPage />,
        handle: { urlSchema: SlosQ, screen: { live: false } },
      },
      {
        path: '/slos/:sloId',
        element: <SloPage />,
        handle: { urlSchema: CommonQ, screen: { live: false } },
      },
      { path: '/extra', element: <>{options.extra}</> },
      { path: '/alerts/rules/:ruleId', element: <p data-testid="rule-screen-stub" /> },
    ],
    {
      initialEntries: [
        {
          pathname: path.split('?')[0] ?? path,
          search: path.includes('?') ? `?${path.split('?')[1] ?? ''}` : '',
        },
      ],
    },
  );
  const element = (
    <I18nextProvider i18n={createI18n(options.language ?? 'en')}>
      <QueryClientProvider client={createQueryClient()}>
        <RouterProvider router={router} />
      </QueryClientProvider>
    </I18nextProvider>
  );
  return {
    element,
    router,
    url: () => `${router.state.location.pathname}${router.state.location.search}`,
  };
}

export { appsBody, detailBody, seriesBody, sloBody, statusBody } from './fixtures';

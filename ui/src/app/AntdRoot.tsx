// SPDX-License-Identifier: Apache-2.0
//
// Ant Design root of every page except the WO-04 XLog PoC (docs/15 §2.1, §11, DSN-15-09):
// ConfigProvider with the per-request CSP nonce that the server writes into
// <meta name="csp-nonce"> (docs/16 §9.9, WO-24 IndexHtmlTemplate), the token theme and the UI
// language. Ant Design's CSS-in-JS style tags then carry the nonce, so style-src needs no
// 'unsafe-inline'. Kept out of /xlog-poc so that the PoC stays exactly as WO-04 left it.
// The theme follows the colour theme in effect (ADR-0010 C-271): on a change the token values are
// read again from the page (resolveColor) and the dark theme adds Ant Design's dark algorithm.
import { CheckOutlined } from '@ant-design/icons';
import { ConfigProvider, theme as antdTheme } from 'antd';
import enUS from 'antd/locale/en_US';
import koKR from 'antd/locale/ko_KR';
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { Outlet } from 'react-router';

import { useColorScheme } from '../state/theme';
import { createAntdTheme, prefersReducedMotion } from '../styles/antd-theme';
import { resolveColor } from '../styles/tokens';

import { readCspNonce } from './nonce';

/**
 * Every select marks its chosen option with a check, in single mode too (Ant Design shows it only
 * for multiple selection): the chosen option's background alone is close to the hover colour, so
 * an open list did not say clearly which entry is the current one. Decorative: the option carries
 * aria-selected.
 */
export const SELECT_CONFIG = { menuItemSelectedIcon: <CheckOutlined aria-hidden /> };

export function AntdRoot() {
  const { i18n } = useTranslation();
  const nonce = useMemo(() => readCspNonce(document), []);
  const scheme = useColorScheme();
  const theme = useMemo(() => {
    // Read when the scheme changes: <html data-theme> is already set, so the values are current.
    const base = createAntdTheme({
      reducedMotion: prefersReducedMotion(),
      scheme,
      color: (token) => resolveColor(token),
    });
    return scheme === 'dark' ? { ...base, algorithm: antdTheme.darkAlgorithm } : base;
  }, [scheme]);
  const locale = i18n.resolvedLanguage === 'ko' ? koKR : enUS;
  return (
    <ConfigProvider
      csp={nonce === undefined ? undefined : { nonce }}
      theme={theme}
      locale={locale}
      select={SELECT_CONFIG}
    >
      <Outlet />
    </ConfigProvider>
  );
}

// SPDX-License-Identifier: Apache-2.0
//
// Tabs of the XLog drag analysis (ADR-0011 C-331 (5), docs/15 §9.3): the transaction list (the
// existing list, default) and the selection grouped by service, instance, user, IP address, trace
// or error class (GET /xlog/groups). URL key `group`; the tab strip follows the WAI-ARIA tabs
// pattern (arrow keys, Home and End move and choose, one tab stop).
import { useRef, type KeyboardEvent, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import { XLOG_GROUP_TABS, type XLogGroupTab } from '../../../state/urlState';

import './groups.css';

export function analysisTabId(tab: XLogGroupTab): string {
  return `xlog-analysis-tab-${tab}`;
}

export function analysisPanelId(tab: XLogGroupTab): string {
  return `xlog-analysis-panel-${tab}`;
}

export interface AnalysisTabsProps {
  readonly active: XLogGroupTab;
  readonly onChange: (tab: XLogGroupTab) => void;
  readonly children: ReactNode;
}

export function AnalysisTabs({ active, onChange, children }: AnalysisTabsProps) {
  const { t } = useTranslation(['xlog']);
  const refs = useRef(new Map<XLogGroupTab, HTMLButtonElement | null>());
  const move = (event: KeyboardEvent<HTMLButtonElement>): void => {
    const index = XLOG_GROUP_TABS.indexOf(active);
    const last = XLOG_GROUP_TABS.length - 1;
    let next: number | null = null;
    if (event.key === 'ArrowRight') next = index === last ? 0 : index + 1;
    else if (event.key === 'ArrowLeft') next = index === 0 ? last : index - 1;
    else if (event.key === 'Home') next = 0;
    else if (event.key === 'End') next = last;
    if (next === null) {
      return;
    }
    event.preventDefault();
    const tab = XLOG_GROUP_TABS[next];
    if (tab !== undefined) {
      onChange(tab);
      refs.current.get(tab)?.focus();
    }
  };
  return (
    <div className="xlog-analysis" data-testid="xlog-analysis" data-tab={active}>
      <div
        role="tablist"
        aria-label={t('xlog:groups.tabsLabel')}
        className="xlog-analysis__tabs"
        data-testid="xlog-analysis-tabs"
      >
        {XLOG_GROUP_TABS.map((tab) => {
          const selected = tab === active;
          return (
            <button
              key={tab}
              ref={(element) => {
                refs.current.set(tab, element);
              }}
              type="button"
              role="tab"
              id={analysisTabId(tab)}
              aria-selected={selected}
              aria-controls={selected ? analysisPanelId(tab) : undefined}
              tabIndex={selected ? 0 : -1}
              className={`xlog-analysis__tab${selected ? ' xlog-analysis__tab--active' : ''}`}
              onClick={() => {
                onChange(tab);
              }}
              onKeyDown={move}
              data-testid={`xlog-analysis-tab-${tab}`}
            >
              {t(`xlog:groups.tab.${tab}`)}
            </button>
          );
        })}
      </div>
      <div
        role="tabpanel"
        id={analysisPanelId(active)}
        aria-labelledby={analysisTabId(active)}
        className="xlog-analysis__panel"
      >
        {children}
      </div>
    </div>
  );
}

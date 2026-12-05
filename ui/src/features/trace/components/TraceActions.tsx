// SPDX-License-Identifier: Apache-2.0
//
// Actions of the trace view (05 §2.8-5, docs/15 §9.5): open logs (F-U18: only when a log link of
// the root transaction is known; the trace response has none, so it is the server-built
// `links.logs` of the root's detail when that detail is already loaded in this session; otherwise
// the action stays visible but unavailable: aria-disabled, so it keeps focus and its tooltip can be
// read, with the reason as tooltip and accessible description and no sentence between the
// buttons, as in the transaction header, docs/15 §9.13), and a "more" menu with the JSON export
// (ADR-0010 C-207 (1): the response this page loaded, saved through saveFile; no new request) and
// query again (refetch; late callees appear). Design round 5 (audit X-07): one primary action (the
// logs of the whole request across applications) instead of four equal buttons; copying the trace
// ID is a copy button right after the ID in the page header (TracePage).
import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';

import { Hint } from '../../../components/Hint';
import { NavIcon } from '../../../components/NavIcon';
import { Popup } from '../../../components/Popup';
import { SafeLink } from '../../../components/SafeLink';

export interface TraceActionsProps {
  /** The root transaction's server-built log link, or null (disabled, with the reason). */
  readonly logsHref: string | null;
  /** Saves the loaded response; returns the file name. */
  readonly onExport: () => string;
  readonly onQueryAgain: () => void;
  readonly fetching: boolean;
}

const FEEDBACK_MS = 4000;

export function TraceActions({ logsHref, onExport, onQueryAgain, fetching }: TraceActionsProps) {
  const { t } = useTranslation(['common', 'trace']);
  const [exported, setExported] = useState<string | null>(null);
  const [menuOpen, setMenuOpen] = useState(false);
  const moreRef = useRef<HTMLButtonElement>(null);
  const timer = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  useEffect(
    () => () => {
      if (timer.current !== undefined) {
        clearTimeout(timer.current);
      }
    },
    [],
  );
  const showExported = (file: string): void => {
    if (timer.current !== undefined) {
      clearTimeout(timer.current);
    }
    setExported(file);
    timer.current = setTimeout(() => {
      setExported(null);
    }, FEEDBACK_MS);
  };

  return (
    <div
      className="trace-actions"
      role="group"
      aria-label={t('trace:actions.label')}
      data-testid="trace-actions"
    >
      {logsHref === null ? (
        <>
          <Hint title={t('trace:actions.openLogsUnavailable')}>
            <button
              type="button"
              className="control-button control-button--primary trace-action--unavailable"
              aria-disabled="true"
              aria-describedby="trace-open-logs-reason"
              data-testid="trace-open-logs-unavailable"
            >
              {t('trace:actions.openLogs')}
            </button>
          </Hint>
          <span
            id="trace-open-logs-reason"
            className="visually-hidden"
            data-testid="trace-open-logs-reason"
          >
            {t('trace:actions.openLogsUnavailable')}
          </span>
        </>
      ) : (
        <SafeLink
          href={logsHref}
          className="control-button control-button--primary"
          data-testid="trace-open-logs"
        >
          {t('trace:actions.openLogs')}
        </SafeLink>
      )}
      <span className="trace-more">
        <button
          ref={moreRef}
          type="button"
          className="control-button control-button--icon"
          aria-label={t('trace:actions.more')}
          aria-haspopup="menu"
          aria-expanded={menuOpen}
          onClick={() => {
            setMenuOpen((open) => !open);
          }}
          data-testid="trace-more"
        >
          <span aria-hidden="true">
            <NavIcon name="more" />
          </span>
        </button>
        <Popup
          open={menuOpen}
          onClose={() => {
            setMenuOpen(false);
          }}
          label={t('trace:actions.more')}
          triggerRef={moreRef}
          role="menu"
          align="end"
          className="tx-menu trace-menu"
          data-testid="trace-more-menu"
        >
          <button
            type="button"
            role="menuitem"
            className="tx-menu__item"
            title={t('trace:actions.exportJsonHint')}
            onClick={() => {
              setMenuOpen(false);
              showExported(onExport());
            }}
            data-testid="trace-export-json"
          >
            {t('trace:actions.exportJson')}
          </button>
          <button
            type="button"
            role="menuitem"
            className="tx-menu__item"
            disabled={fetching}
            onClick={() => {
              setMenuOpen(false);
              onQueryAgain();
            }}
            data-testid="trace-refetch"
          >
            {t('trace:actions.queryAgain')}
          </button>
        </Popup>
      </span>
      <span className="trace-actions__status" role="status" data-testid="trace-action-status">
        {exported === null ? null : t('trace:actions.exported', { file: exported })}
      </span>
    </div>
  );
}

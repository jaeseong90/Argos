// SPDX-License-Identifier: Apache-2.0
//
// Navigation and actions of the transaction detail (05 §2.2-10, docs/15 §8.6, §9.3, §9.13).
//
// DetailNav: back to the list the detail was opened from (the XLog list or the transaction explorer,
// ADR-0010 C-206, C-265 (2)), the position in it and previous / next in its order, and the
// transaction id. A previous/next that cannot be offered stays visible, disabled, with its reason
// (referenced by aria-describedby). When the detail was opened with a list, the reason is short
// visible text next to the buttons ("This is the last transaction of the loaded list"); when it was
// opened without one (a shared link, search), the long explanation is an info icon with a tooltip
// instead of a sentence across the page (ADR-0010 C-271), still the buttons' description.
//
// HeaderActions (the header card's toolbar, docs/15 §9.13): the trace view as the screen's one
// primary action, the log search link (`links.logs`, F-U18; only a configured template gives one,
// opened through SafeLink), copy the canonical link with `ts`, and a "more" menu with the JSON export
// (the server's audited GET /transactions/{txId}/export, C-176 (1), saved under its
// Content-Disposition name) and copying the transaction id. No explanatory sentences between the
// buttons: an unavailable trace or log action is an aria-disabled button with a tooltip, and its
// reason is also its accessible description.
import { useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';

import { isApiError } from '../../api/errors';
import { CopyValueButton } from '../../components/CopyValueButton';
import { Hint } from '../../components/Hint';
import { InfoTip } from '../../components/InfoTip';
import { NavIcon } from '../../components/NavIcon';
import { Popup } from '../../components/Popup';
import { safeHref } from '../../components/safeHref';
import { SafeLink } from '../../components/SafeLink';
import { SafeText } from '../../components/SafeText';
import type { TxDetailState } from '../../state/urlState';

import type { BackLink } from './data/listContext';
import {
  downloadTransactionExport,
  exportHref,
  type TransactionDetail,
} from './data/transactionApi';
import { canonicalHref, type DetailLinks } from './model/links';
import { CopyButton, useCopy } from './parts';
import type { AdjacentState, Neighbour } from './useAdjacent';

/** The reason text key of an unavailable previous/next. */
function adjacentReasonKey(adjacent: AdjacentState, which: 'previous' | 'next') {
  if (adjacent.status === 'pending') {
    return 'tx:actions.adjacent.pending' as const;
  }
  if (adjacent.status === 'unavailable') {
    switch (adjacent.reason) {
      case 'no_list':
        return 'tx:actions.adjacent.noList' as const;
      case 'not_xlog':
        return 'tx:actions.adjacent.notXlog' as const;
      case 'list_empty':
        return 'tx:actions.adjacent.listEmpty' as const;
      case 'not_in_list':
        return 'tx:actions.adjacent.notInList' as const;
      case 'list_error':
        return 'tx:actions.adjacent.listError' as const;
    }
  }
  return which === 'previous'
    ? ('tx:actions.adjacent.first' as const)
    : ('tx:actions.adjacent.last' as const);
}

/** The label of the way back: the explorer, the XLog, or another list. */
function backLabelKey(back: BackLink) {
  if (back.xlog === null) {
    return 'tx:notFound.backToList' as const;
  }
  return back.xlog.screen === 'explore'
    ? ('tx:nav.backToExplorer' as const)
    : ('tx:nav.backToXlog' as const);
}

export interface DetailNavProps {
  readonly detail: TransactionDetail;
  readonly back: BackLink | null;
  readonly adjacent: AdjacentState;
  readonly onNavigate: (path: string) => void;
  /** Opens a neighbour of the list. */
  readonly onAdjacent: (neighbour: Neighbour) => void;
}

/** The row above the header card: way back, position, previous / next, transaction id. */
export function DetailNav({ detail, back, adjacent, onNavigate, onAdjacent }: DetailNavProps) {
  const { t } = useTranslation(['common', 'tx']);
  const previous = adjacent.status === 'ready' ? adjacent.previous : null;
  const next = adjacent.status === 'ready' ? adjacent.next : null;
  const adjacentNote =
    previous !== null && next !== null
      ? null
      : previous === null
        ? t(adjacentReasonKey(adjacent, 'previous'))
        : t(adjacentReasonKey(adjacent, 'next'));
  const reasonState = adjacent.status === 'unavailable' ? adjacent.reason : adjacent.status;
  // Without a list there is nothing to step through: say why in a tooltip, not across the row.
  const quietReason = reasonState === 'no_list' || reasonState === 'not_xlog';
  return (
    <nav className="tx-nav" aria-label={t('tx:nav.label')} data-testid="transaction-nav">
      {back === null ? null : (
        <SafeLink
          href={back.href}
          onNavigate={onNavigate}
          className="tx-nav__back"
          data-testid="transaction-back-to-list"
        >
          <span className="tx-nav__icon" aria-hidden="true">
            <NavIcon name="arrow-left" />
          </span>
          {t(backLabelKey(back))}
        </SafeLink>
      )}
      {adjacent.status === 'ready' ? (
        <span className="tx-nav__position" data-testid="transaction-adjacent-position">
          {adjacent.total === null
            ? t('tx:actions.adjacent.position', { n: adjacent.index + 1 })
            : t('tx:actions.adjacent.positionOf', {
                n: adjacent.index + 1,
                total: adjacent.total,
              })}
        </span>
      ) : null}
      <button
        type="button"
        className="control-button control-button--icon tx-nav__step"
        disabled={previous === null}
        aria-label={t('tx:nav.previous')}
        aria-describedby={previous === null ? 'tx-adjacent-reason' : undefined}
        onClick={() => {
          if (previous !== null) {
            onAdjacent(previous);
          }
        }}
        data-testid="transaction-prev"
        data-target={previous?.txId ?? ''}
      >
        <span className="tx-nav__icon" aria-hidden="true">
          <NavIcon name="chevron-left" />
        </span>
      </button>
      <button
        type="button"
        className="control-button control-button--icon tx-nav__step"
        disabled={next === null}
        aria-label={t('tx:nav.next')}
        aria-describedby={next === null ? 'tx-adjacent-reason' : undefined}
        onClick={() => {
          if (next !== null) {
            onAdjacent(next);
          }
        }}
        data-testid="transaction-next"
        data-target={next?.txId ?? ''}
      >
        <span className="tx-nav__icon" aria-hidden="true">
          <NavIcon name="chevron-right" />
        </span>
      </button>
      {adjacentNote === null ? null : (
        <span
          id="tx-adjacent-reason"
          className={quietReason ? 'visually-hidden' : 'tx-nav__reason'}
          data-testid="transaction-adjacent-reason"
          data-state={reasonState}
        >
          {adjacentNote}
        </span>
      )}
      {adjacentNote !== null && quietReason ? (
        <InfoTip label={t('tx:nav.whyUnavailable')} data-testid="transaction-adjacent-info">
          {adjacentNote}
        </InfoTip>
      ) : null}
      <span className="tx-nav__id">
        <span>{t('tx:nav.id')}</span>
        <SafeText value={detail.tx_id} mono data-testid="transaction-id" />
        <CopyValueButton
          value={detail.tx_id}
          label={t('tx:nav.copyIdLabel')}
          data-testid="transaction-id-copy"
        />
      </span>
    </nav>
  );
}

type ActionStatus =
  | { readonly status: 'idle' }
  | { readonly status: 'busy' }
  | { readonly status: 'done'; readonly fileName: string }
  | { readonly status: 'error'; readonly retryAfter: number | null; readonly rateLimited: boolean };

export interface HeaderActionsProps {
  readonly detail: TransactionDetail;
  readonly tab: TxDetailState['tab'];
  readonly links: DetailLinks;
  readonly onNavigate: (path: string) => void;
}

/** An action that cannot be used here: aria-disabled (focusable, so its tooltip can be read). */
function UnavailableAction({
  label,
  reason,
  reasonId,
  testId,
  reasonTestId,
  primary = false,
}: {
  readonly label: string;
  readonly reason: string;
  readonly reasonId: string;
  readonly testId: string;
  readonly reasonTestId: string;
  readonly primary?: boolean;
}) {
  return (
    <>
      <Hint title={reason}>
        <button
          type="button"
          className={`control-button tx-action tx-action--unavailable${primary ? ' tx-action--primary-off' : ''}`}
          aria-disabled="true"
          aria-describedby={reasonId}
          data-testid={testId}
        >
          {label}
        </button>
      </Hint>
      <span id={reasonId} className="visually-hidden" data-testid={reasonTestId}>
        {reason}
      </span>
    </>
  );
}

/** The header card's toolbar. */
export function HeaderActions({ detail, tab, links, onNavigate }: HeaderActionsProps) {
  const { t } = useTranslation(['common', 'tx']);
  const [status, setStatus] = useState<ActionStatus>({ status: 'idle' });
  const [menuOpen, setMenuOpen] = useState(false);
  const moreRef = useRef<HTMLButtonElement>(null);
  const idCopy = useCopy();
  const logs = detail.links.logs;
  const copyText = `${window.location.origin}${canonicalHref(detail.app.app_id, detail.tx_id, detail.ts, tab)}`;

  const runExport = (): void => {
    setStatus({ status: 'busy' });
    downloadTransactionExport(detail.tx_id, detail.ts).then(
      (fileName) => {
        setStatus({ status: 'done', fileName });
      },
      (error: unknown) => {
        const rateLimited = isApiError(error) && error.status === 429;
        setStatus({
          status: 'error',
          rateLimited,
          retryAfter: isApiError(error) ? error.retryAfterSeconds : null,
        });
      },
    );
  };

  let statusText = '';
  if (status.status === 'done') {
    statusText = t('tx:actions.exported', { name: status.fileName });
  } else if (status.status === 'error') {
    statusText = status.rateLimited
      ? status.retryAfter === null
        ? t('common:component.error.rateLimitedNow')
        : t('common:component.error.rateLimited', { seconds: status.retryAfter })
      : t('tx:actions.exportFailed');
  } else if (idCopy.state === 'copied') {
    statusText = t('tx:head.idCopied');
  } else if (idCopy.state === 'failed') {
    statusText = t('tx:head.idCopyFailed');
  }

  return (
    <div
      className="tx-actions"
      role="toolbar"
      aria-label={t('tx:actions.label')}
      data-testid="transaction-actions"
    >
      {links.trace === null ? (
        <UnavailableAction
          label={t('tx:actions.trace')}
          reason={t('tx:head.noTrace')}
          reasonId="tx-trace-reason"
          testId="transaction-trace-unavailable"
          reasonTestId="transaction-trace-reason"
          primary
        />
      ) : (
        <SafeLink
          href={links.trace}
          onNavigate={onNavigate}
          className="control-button control-button--primary tx-action"
          data-testid="transaction-trace-link"
        >
          {t('tx:actions.trace')}
        </SafeLink>
      )}
      {logs === null ? (
        <UnavailableAction
          label={t('tx:actions.logs')}
          reason={t('tx:actions.logsUnavailable')}
          reasonId="tx-logs-reason"
          testId="transaction-logs-unavailable"
          reasonTestId="transaction-logs-reason"
        />
      ) : (
        <SafeLink href={logs} className="control-button tx-action" data-testid="transaction-logs">
          {t('tx:actions.logs')}
        </SafeLink>
      )}
      <CopyButton
        text={copyText}
        label={t('tx:actions.copyLink')}
        data-testid="transaction-copy-link"
      />
      <span className="tx-more">
        <button
          ref={moreRef}
          type="button"
          className="control-button control-button--icon tx-action"
          aria-label={t('tx:head.more')}
          aria-haspopup="menu"
          aria-expanded={menuOpen}
          onClick={() => {
            setMenuOpen((open) => !open);
          }}
          data-testid="transaction-more"
        >
          <span className="tx-more__dots" aria-hidden="true">
            <NavIcon name="more" />
          </span>
        </button>
        <Popup
          open={menuOpen}
          onClose={() => {
            setMenuOpen(false);
          }}
          label={t('tx:head.more')}
          triggerRef={moreRef}
          role="menu"
          align="end"
          className="tx-menu"
          data-testid="transaction-more-menu"
        >
          <a
            role="menuitem"
            tabIndex={0}
            className="tx-menu__item"
            href={safeHref(exportHref(detail.tx_id, detail.ts))}
            download
            aria-disabled={status.status === 'busy' ? true : undefined}
            onClick={(event) => {
              event.preventDefault();
              setMenuOpen(false);
              if (status.status !== 'busy') {
                runExport();
              }
            }}
            data-testid="transaction-export"
            data-state={status.status}
          >
            {t('tx:actions.export')}
          </a>
          <button
            type="button"
            role="menuitem"
            className="tx-menu__item"
            onClick={() => {
              setMenuOpen(false);
              setStatus({ status: 'idle' });
              idCopy.copy(detail.tx_id);
            }}
            data-testid="transaction-copy-id"
          >
            {t('tx:head.copyId')}
          </button>
        </Popup>
      </span>
      <p
        className="tx-actions__status"
        role="status"
        aria-live="polite"
        data-testid="transaction-export-status"
      >
        {statusText}
      </p>
    </div>
  );
}

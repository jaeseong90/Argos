// SPDX-License-Identifier: Apache-2.0
//
// Error issue status on the error screens (docs/15 §9.7, ADR-0010 C-266, §13.1 visual rules): the
// status pill (● label: open, regressed, resolved, ignored), the actions of operators and
// administrators (resolve with an optional version and note, ignore, reopen) through a modal
// dialog, and the history of changes for the detail. The status a group shows comes from the
// server (`status`, `regressed`, `issue`); a change is written with PUT .../status and the error
// list and detail of the application are queried again. A version, a note and a user name are
// user or collected text: SafeText only, never in a title attribute.
import { useMutation, useQueryClient } from '@tanstack/react-query';
import {
  useEffect,
  useId,
  useRef,
  useState,
  type KeyboardEvent as ReactKeyboardEvent,
  type ReactNode,
} from 'react';
import { createPortal } from 'react-dom';
import { useTranslation } from 'react-i18next';

import {
  ISSUE_NOTE_MAX,
  ISSUE_VERSION_MAX,
  setIssueStatus,
  type ErrorIssue,
  type ErrorIssueChange,
} from '../../../../api/errorIssues';
import { isApiError } from '../../../../api/errors';
import { SafeText } from '../../../../components/SafeText';
import { useFormat } from '../../../../i18n/format';

import {
  actionStatus,
  issueActions,
  issueChip,
  isErrorQueryKey,
  useCanSetIssueStatus,
  type IssueAction,
  type IssueState,
} from './issueModel';

import './issue.css';

/** The status pill of a group (and its stored status as a data attribute for tests). */
export function IssueStatusPill({
  state,
  'data-testid': testId,
}: {
  readonly state: IssueState;
  readonly 'data-testid'?: string;
}) {
  const { t } = useTranslation(['common', 'stats']);
  const chip = issueChip(state);
  return (
    <span
      className={`issue-pill issue-pill--${chip}`}
      data-testid={testId ?? 'issue-status'}
      data-status={state.status}
      data-regressed={String(state.regressed)}
    >
      <span className="issue-pill__dot" aria-hidden="true" />
      {t(`stats:errors.issue.status.${chip}`)}
    </span>
  );
}

/** The time and user of the last change, and its version and note (detail summary). */
export function IssueSummary({ issue }: { readonly issue: ErrorIssue | null }) {
  const { t } = useTranslation(['common', 'stats']);
  const format = useFormat();
  if (issue === null) {
    return (
      <p className="stats-note" data-testid="issue-summary" data-set="false">
        {t('stats:errors.issue.neverSet')}
      </p>
    );
  }
  const ms = Date.parse(issue.changed_at);
  return (
    <div className="issue-summary" data-testid="issue-summary" data-set="true">
      <p className="stats-note">
        {t(`stats:errors.issue.changedTo.${issue.stored_status}`)}{' '}
        <time dateTime={issue.changed_at}>
          {Number.isNaN(ms) ? issue.changed_at : format.dateTime(ms)}
        </time>
        {issue.changed_by_name === null ? null : (
          <>
            {' · '}
            <SafeText value={issue.changed_by_name} />
          </>
        )}
      </p>
      {issue.resolved_in_version === null ? null : (
        <p className="stats-note" data-testid="issue-summary-version">
          {t('stats:errors.issue.resolvedIn')} <SafeText value={issue.resolved_in_version} mono />
        </p>
      )}
      {issue.note === null ? null : (
        <div className="issue-note" data-testid="issue-summary-note">
          <SafeText value={issue.note} maxLines={0} />
        </div>
      )}
    </div>
  );
}

/** The changes of a group, newest first (detail). */
export function IssueHistory({ history }: { readonly history: readonly ErrorIssueChange[] }) {
  const { t } = useTranslation(['common', 'stats']);
  const format = useFormat();
  const headingId = useId();
  return (
    <section className="stats-section" aria-labelledby={headingId} data-testid="issue-history">
      <h2 id={headingId} className="stats-section__title">
        {t('stats:errors.issue.history')}
      </h2>
      {history.length === 0 ? (
        <p className="stats-note" data-testid="issue-history-empty">
          {t('stats:errors.issue.historyEmpty')}
        </p>
      ) : (
        <ol className="issue-history" data-count={history.length}>
          {history.map((change, index) => {
            const ms = Date.parse(change.changed_at);
            return (
              <li
                key={`${change.changed_at}-${String(index)}`}
                data-testid="issue-history-item"
                data-status={change.status}
              >
                <div className="issue-history__head">
                  <IssueStatusPill
                    state={{ status: change.status, regressed: false }}
                    data-testid="issue-history-status"
                  />
                  <time className="issue-history__time" dateTime={change.changed_at}>
                    {Number.isNaN(ms) ? change.changed_at : format.dateTime(ms)}
                  </time>
                  {change.changed_by_name === null ? null : (
                    <SafeText value={change.changed_by_name} />
                  )}
                  {change.resolved_in_version === null ? null : (
                    <span className="issue-history__version">
                      {t('stats:errors.issue.resolvedIn')}{' '}
                      <SafeText value={change.resolved_in_version} mono />
                    </span>
                  )}
                </div>
                {change.note === null ? null : (
                  <div className="issue-note">
                    <SafeText value={change.note} maxLines={0} />
                  </div>
                )}
              </li>
            );
          })}
        </ol>
      )}
    </section>
  );
}

export interface IssueActionsProps {
  readonly appId: number;
  readonly groupId: string;
  readonly state: IssueState;
  /** Small buttons for a table row. */
  readonly compact?: boolean;
}

/**
 * The status actions of a group (operators and administrators; nothing for viewers). Every action
 * opens the dialog (a note, and the version for "resolve").
 */
export function IssueActions({ appId, groupId, state, compact = false }: IssueActionsProps) {
  const { t } = useTranslation(['common', 'stats']);
  const canSet = useCanSetIssueStatus();
  const [action, setAction] = useState<IssueAction | null>(null);
  if (!canSet) {
    return null;
  }
  const actions = issueActions(state);
  return (
    <span
      className={`issue-actions${compact ? ' issue-actions--compact' : ''}`}
      data-testid="issue-actions"
    >
      {actions.map((a, index) => (
        <button
          key={a}
          type="button"
          className={`control-button${compact ? ' issue-actions__button' : ''}${
            index === 0 && !compact ? ' control-button--primary' : ''
          }`}
          onClick={(event) => {
            event.stopPropagation();
            setAction(a);
          }}
          onKeyDown={(event) => {
            // Enter and Space press this button, not the table row around it.
            event.stopPropagation();
          }}
          data-testid={`issue-action-${a}`}
        >
          {t(`stats:errors.issue.action.${a}`)}
        </button>
      ))}
      {action === null ? null : (
        <IssueDialog
          appId={appId}
          groupId={groupId}
          action={action}
          onClose={() => {
            setAction(null);
          }}
        />
      )}
    </span>
  );
}

const FOCUSABLE =
  'button:not([disabled]), input:not([disabled]), select:not([disabled]), textarea:not([disabled]), a[href], [tabindex]:not([tabindex="-1"])';

/**
 * Modal dialog (docs/15 §13, WAI-ARIA APG dialog pattern): role="dialog" with aria-modal, the first
 * field focused on open, Tab kept inside, Esc closes it and the focus goes back to the button that
 * opened it. It is put on document.body (a table row clips and transforms its cells), and its key
 * and click events stop at the dialog: a table row behind it must not open on Enter or a click.
 * No injected styles (CSP): classes only.
 */
function Dialog({
  title,
  onClose,
  children,
  footer,
  'data-testid': testId,
}: {
  readonly title: string;
  readonly onClose: () => void;
  readonly children: ReactNode;
  readonly footer: ReactNode;
  readonly 'data-testid'?: string;
}) {
  const titleId = useId();
  const panelRef = useRef<HTMLDivElement>(null);
  useEffect(() => {
    const opener = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    const panel = panelRef.current;
    const field = panel?.querySelector<HTMLElement>('input, textarea');
    (field ?? panel?.querySelector<HTMLElement>(FOCUSABLE) ?? panel)?.focus();
    return () => {
      if (opener !== null && opener.isConnected) {
        opener.focus();
      }
    };
  }, []);
  const onKeyDown = (event: ReactKeyboardEvent<HTMLDivElement>): void => {
    event.stopPropagation();
    const panel = panelRef.current;
    if (panel === null) {
      return;
    }
    if (event.key === 'Escape') {
      event.preventDefault();
      onClose();
      return;
    }
    if (event.key !== 'Tab') {
      return;
    }
    const items = Array.from(panel.querySelectorAll<HTMLElement>(FOCUSABLE));
    const first = items[0];
    const last = items[items.length - 1];
    if (first === undefined || last === undefined) {
      event.preventDefault();
      return;
    }
    const active = panel.ownerDocument.activeElement;
    if (event.shiftKey && (active === first || active === panel)) {
      event.preventDefault();
      last.focus();
    } else if (!event.shiftKey && active === last) {
      event.preventDefault();
      first.focus();
    }
  };
  return createPortal(
    <div
      className="issue-dialog__backdrop"
      role="presentation"
      onClick={(event) => {
        event.stopPropagation();
      }}
      onKeyDown={onKeyDown}
    >
      <div
        ref={panelRef}
        className="issue-dialog"
        role="dialog"
        aria-modal="true"
        aria-labelledby={titleId}
        tabIndex={-1}
        data-testid={testId}
      >
        <h2 id={titleId} className="issue-dialog__title">
          {title}
        </h2>
        <div className="issue-dialog__body">{children}</div>
        <div className="issue-dialog__footer">{footer}</div>
      </div>
    </div>,
    document.body,
  );
}

function IssueDialog({
  appId,
  groupId,
  action,
  onClose,
}: {
  readonly appId: number;
  readonly groupId: string;
  readonly action: IssueAction;
  readonly onClose: () => void;
}) {
  const { t } = useTranslation(['common', 'stats']);
  const client = useQueryClient();
  const versionId = useId();
  const noteId = useId();
  const [version, setVersion] = useState('');
  const [note, setNote] = useState('');
  const status = actionStatus(action);
  const mutation = useMutation({
    mutationFn: () => setIssueStatus({ appId, groupId, status, resolvedInVersion: version, note }),
    onSuccess: async () => {
      await client.invalidateQueries({
        predicate: (query) => isErrorQueryKey(query.queryKey, appId),
      });
      onClose();
    },
  });
  let errorText: string | null = null;
  if (mutation.isError) {
    const error = mutation.error;
    if (isApiError(error) && error.status === 403) {
      errorText = t('stats:errors.issue.error.forbidden');
    } else if (isApiError(error) && error.status === 404) {
      errorText = t('stats:errors.issue.error.notFound');
    } else if (isApiError(error) && error.status === 400) {
      errorText = t('stats:errors.issue.error.invalid');
    } else {
      errorText = t('stats:errors.issue.error.failed');
    }
  }
  return (
    <Dialog
      title={t(`stats:errors.issue.dialog.${action}`)}
      onClose={onClose}
      data-testid="issue-dialog"
      footer={
        <>
          <button
            type="button"
            className="control-button"
            onClick={onClose}
            data-testid="issue-dialog-cancel"
          >
            {t('stats:errors.issue.cancel')}
          </button>
          <button
            type="button"
            className="control-button control-button--primary"
            disabled={mutation.isPending}
            onClick={() => {
              mutation.mutate();
            }}
            data-testid="issue-dialog-submit"
          >
            {t(`stats:errors.issue.submit.${action}`)}
          </button>
        </>
      }
    >
      <p className="stats-note">{t(`stats:errors.issue.explain.${action}`)}</p>
      {action === 'resolve' ? (
        <div className="issue-field">
          <label htmlFor={versionId}>{t('stats:errors.issue.versionLabel')}</label>
          <input
            id={versionId}
            type="text"
            className="issue-input"
            value={version}
            maxLength={ISSUE_VERSION_MAX}
            autoComplete="off"
            onChange={(event) => {
              setVersion(event.target.value);
            }}
            data-testid="issue-dialog-version"
          />
          <span className="stats-note">{t('stats:errors.issue.versionHint')}</span>
        </div>
      ) : null}
      <div className="issue-field">
        <label htmlFor={noteId}>{t('stats:errors.issue.noteLabel')}</label>
        <textarea
          id={noteId}
          className="issue-input issue-input--note"
          value={note}
          maxLength={ISSUE_NOTE_MAX}
          rows={3}
          onChange={(event) => {
            setNote(event.target.value);
          }}
          data-testid="issue-dialog-note"
        />
        <span className="stats-note">
          {t('stats:errors.issue.noteCount', { used: note.length, max: ISSUE_NOTE_MAX })}
        </span>
      </div>
      {errorText === null ? null : (
        <p className="issue-error" role="alert" data-testid="issue-dialog-error">
          {errorText}
        </p>
      )}
    </Dialog>
  );
}

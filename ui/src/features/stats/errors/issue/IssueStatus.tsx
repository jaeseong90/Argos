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
  type CSSProperties,
  type KeyboardEvent as ReactKeyboardEvent,
  type ReactNode,
} from 'react';
import { createPortal } from 'react-dom';
import { useTranslation } from 'react-i18next';

import {
  ISSUE_NOTE_MAX,
  ISSUE_VERSION_MAX,
  setIssueStatus,
  type ErrorIssueChange,
} from '../../../../api/errorIssues';
import { isApiError } from '../../../../api/errors';
import { Card } from '../../../../components/Card';
import { EmptyState } from '../../../../components/EmptyState';
import { Popup } from '../../../../components/Popup';
import { RowActions, type RowAction } from '../../../../components/RowActions';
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

/** The changes of a group, newest first (detail). */
export function IssueHistory({ history }: { readonly history: readonly ErrorIssueChange[] }) {
  const { t } = useTranslation(['common', 'stats']);
  const format = useFormat();
  return (
    <Card title={t('stats:errors.issue.history')} data-testid="issue-history">
      {history.length === 0 ? (
        <EmptyState
          compact
          title={t('stats:errors.issue.historyEmpty')}
          description={t('stats:errors.issue.historyEmptyNext')}
          data-testid="issue-history-empty"
        />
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
    </Card>
  );
}

export interface IssueActionsProps {
  readonly appId: number;
  readonly groupId: string;
  readonly state: IssueState;
  /**
   * A table row: the main action as one small button and the others in the shared "⋯" menu
   * (RowActions), instead of a button per action.
   */
  readonly compact?: boolean;
  /** Accessible name of the row's "⋯" button (default "Actions for this error group"). */
  readonly rowLabel?: string;
}

/**
 * The status actions of a group (operators and administrators; nothing for viewers). Every action
 * opens the dialog (a note, and the version for "resolve"). Every action keeps its test id
 * `issue-action-<action>`, on a button or on a menu item.
 */
export function IssueActions({
  appId,
  groupId,
  state,
  compact = false,
  rowLabel,
}: IssueActionsProps) {
  const { t } = useTranslation(['common', 'stats']);
  const canSet = useCanSetIssueStatus();
  const [action, setAction] = useState<IssueAction | null>(null);
  if (!canSet) {
    return null;
  }
  const actions = issueActions(state);
  const dialog =
    action === null ? null : (
      <IssueDialog
        appId={appId}
        groupId={groupId}
        action={action}
        onClose={() => {
          setAction(null);
        }}
      />
    );
  if (compact) {
    const rowAction = (a: IssueAction): RowAction => ({
      label: t(`stats:errors.issue.action.${a}`),
      onClick: () => {
        setAction(a);
      },
      'data-testid': `issue-action-${a}`,
    });
    const [first, ...rest] = actions;
    return (
      // The table row ignores clicks on buttons and on the menu (a popup) and keys not aimed at
      // the row itself, so these never open the row; the dialog stops its own events.
      <span className="issue-actions issue-actions--compact" data-testid="issue-actions">
        <RowActions
          label={rowLabel ?? t('stats:errors.issue.rowActions')}
          primary={first === undefined ? undefined : rowAction(first)}
          items={rest.map(rowAction)}
        />
        {dialog}
      </span>
    );
  }
  return (
    <span className="issue-actions" data-testid="issue-actions">
      {actions.map((a, index) => (
        <button
          key={a}
          type="button"
          className={`control-button${index === 0 ? ' control-button--primary' : ''}`}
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
      {dialog}
    </span>
  );
}

const MENU_GAP_PX = 4;

export interface IssueStatusMenuProps {
  readonly appId: number;
  readonly groupId: string;
  readonly state: IssueState;
  /** Accessible name of the chip button (names the group: "Status of <class>: Open"). */
  readonly label: string;
}

/**
 * The status of a list row as a chip that opens its actions (round 3 review P3 3, an issue
 * tracker's status dropdown instead of a Resolve button per row): the chip shows the status like
 * IssueStatusPill (`issue-status` with its data attributes) inside a button
 * (`issue-status-menu`); the menu (`issue-status-menu-list`) lists the actions of that status,
 * each keeping its test id `issue-action-<action>`; every action opens the dialog. Viewers get
 * the plain pill (no button).
 */
export function IssueStatusMenu({ appId, groupId, state, label }: IssueStatusMenuProps) {
  const { t } = useTranslation(['common', 'stats']);
  const canSet = useCanSetIssueStatus();
  const trigger = useRef<HTMLButtonElement>(null);
  const [position, setPosition] = useState<CSSProperties | null>(null);
  const [action, setAction] = useState<IssueAction | null>(null);
  const open = position !== null;
  useEffect(() => {
    if (!open) {
      return undefined;
    }
    // A fixed menu would drift from its row while the page or the table scrolls: close it.
    const close = (): void => {
      setPosition(null);
    };
    window.addEventListener('scroll', close, true);
    window.addEventListener('resize', close);
    return () => {
      window.removeEventListener('scroll', close, true);
      window.removeEventListener('resize', close);
    };
  }, [open]);
  if (!canSet) {
    return <IssueStatusPill state={state} />;
  }
  const actions = issueActions(state);
  const toggle = (): void => {
    if (open) {
      setPosition(null);
      return;
    }
    const rect = trigger.current?.getBoundingClientRect();
    if (rect === undefined) {
      return;
    }
    setPosition({ position: 'fixed', top: rect.bottom + MENU_GAP_PX, left: rect.left });
  };
  return (
    // The table row ignores clicks on buttons and on popups, so the chip never opens the row.
    <span className="issue-actions issue-status-menu" data-testid="issue-actions">
      <button
        ref={trigger}
        type="button"
        className="issue-status-menu__chip"
        aria-haspopup="menu"
        aria-expanded={open}
        aria-label={label}
        onClick={(event) => {
          event.stopPropagation();
          toggle();
        }}
        onKeyDown={(event) => {
          // Enter and Space press this button, not the table row around it.
          event.stopPropagation();
        }}
        data-testid="issue-status-menu"
      >
        <IssueStatusPill state={state} />
        <span className="issue-status-menu__caret" aria-hidden="true" />
      </button>
      {open
        ? createPortal(
            <Popup
              open
              role="menu"
              label={label}
              align="start"
              triggerRef={trigger}
              onClose={() => {
                setPosition(null);
              }}
              className="issue-status-menu__list"
              style={position}
              data-testid="issue-status-menu-list"
            >
              {actions.map((a) => (
                <button
                  key={a}
                  type="button"
                  role="menuitem"
                  className="popup__menu-item"
                  onClick={() => {
                    setPosition(null);
                    setAction(a);
                  }}
                  data-testid={`issue-action-${a}`}
                >
                  {t(`stats:errors.issue.action.${a}`)}
                </button>
              ))}
            </Popup>,
            document.body,
          )
        : null}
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

// SPDX-License-Identifier: Apache-2.0
//
// Parts of Administration › Network devices: the side drawer of the forms (Esc and Close leave
// without saving; nothing typed survives it: the form state lives in the drawer's component), a
// labelled field with its help and error, and a protocol choice with its warning.
import { useEffect, useId, useRef, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import '../../admin/common/admin.css';

export function Drawer({
  title,
  onClose,
  children,
  footer,
  'data-testid': testId,
}: {
  readonly title: ReactNode;
  readonly onClose: () => void;
  readonly children: ReactNode;
  readonly footer?: ReactNode;
  readonly 'data-testid'?: string;
}) {
  const { t } = useTranslation(['common', 'network']);
  const titleId = useId();
  const panel = useRef<HTMLDivElement>(null);
  const onCloseRef = useRef(onClose);
  useEffect(() => {
    onCloseRef.current = onClose;
  }, [onClose]);
  useEffect(() => {
    const opener = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    const first = panel.current?.querySelector<HTMLElement>(
      'input:not([disabled]), textarea:not([disabled]), select:not([disabled])',
    );
    (first ?? panel.current)?.focus();
    const onKey = (event: KeyboardEvent): void => {
      if (event.key !== 'Escape' || event.defaultPrevented) {
        return;
      }
      // A dialog opened over the drawer closes first.
      const dialogs = document.querySelectorAll('[role="dialog"][aria-modal="true"]');
      if (dialogs[dialogs.length - 1] !== panel.current) {
        return;
      }
      event.stopPropagation();
      onCloseRef.current();
    };
    document.addEventListener('keydown', onKey);
    return () => {
      document.removeEventListener('keydown', onKey);
      opener?.focus();
    };
  }, []);
  return (
    <div className="admin-drawer__backdrop">
      <div
        ref={panel}
        className="admin-drawer ndm-drawer"
        role="dialog"
        aria-modal="true"
        aria-labelledby={titleId}
        tabIndex={-1}
        data-testid={testId}
      >
        <div className="admin-drawer__header">
          <h2 id={titleId} className="admin-drawer__title">
            {title}
          </h2>
          <button
            type="button"
            className="control-button"
            onClick={onClose}
            data-testid={testId === undefined ? undefined : `${testId}-close`}
          >
            {t('network:common.close')}
          </button>
        </div>
        <div className="ndm-drawer__body">{children}</div>
        {footer === undefined ? null : <div className="admin-actions">{footer}</div>}
      </div>
    </div>
  );
}

/** A labelled form field with an optional help line and error. */
export function FormField({
  label,
  help,
  error,
  children,
  inline = false,
}: {
  readonly label: string;
  readonly help?: ReactNode;
  readonly error?: string | null;
  readonly children: ReactNode;
  readonly inline?: boolean;
}) {
  return (
    <label className={`admin-field${inline ? ' admin-field--inline' : ''}`}>
      <span className="admin-field__label">{label}</span>
      {children}
      {help !== undefined && <span className="admin-field__help">{help}</span>}
      {error !== undefined && error !== null && (
        <span className="ndm-field__error" role="alert">
          {error}
        </span>
      )}
    </label>
  );
}

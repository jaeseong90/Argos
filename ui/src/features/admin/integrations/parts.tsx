// SPDX-License-Identifier: Apache-2.0
//
// Small parts of the database monitoring screen (ADR-0011 C-295 (4)): the status pill, the reason
// text (the server's code translated, the server's English hint as the fallback), the drawer
// frame and the drivers panel.
import { useEffect, useRef, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import type { DriverCandidate, Drivers, ItemStatus, Vendor } from '../../../api/admin/integrations';
import { Hint } from '../../../components/Hint';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';

import './integrations.css';

/** The translation of a reason code, else the server's hint, else the code. */
export function useReasonText(): (code: string | null) => string | null {
  const { t, i18n } = useTranslation(['integrations']);
  return (code) => {
    if (code === null) {
      return null;
    }
    const key = `integrations:reason.${code}`;
    return i18n.exists(key) ? t(key as never) : code;
  };
}

export function StatusPill({
  status,
  label,
  'data-testid': testId,
}: {
  readonly status: ItemStatus;
  readonly label: string;
  readonly 'data-testid'?: string;
}) {
  return (
    <span className="integrations-status" data-status={status} data-testid={testId}>
      <span className="integrations-status__dot" aria-hidden="true" />
      <span>{label}</span>
    </span>
  );
}

/** A right-side drawer with a title, Escape to close and the focus moved into it. */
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
  const { t } = useTranslation(['integrations']);
  const panel = useRef<HTMLDivElement>(null);
  useEffect(() => {
    panel.current?.focus();
    const onKey = (event: KeyboardEvent): void => {
      if (event.key === 'Escape') {
        event.stopPropagation();
        onClose();
      }
    };
    document.addEventListener('keydown', onKey);
    return () => {
      document.removeEventListener('keydown', onKey);
    };
  }, [onClose]);
  return (
    <div className="admin-drawer__backdrop">
      <div
        ref={panel}
        className="admin-drawer"
        role="dialog"
        aria-modal="true"
        aria-labelledby="integrations-drawer-title"
        tabIndex={-1}
        data-testid={testId}
      >
        <div className="admin-drawer__header">
          <h2 id="integrations-drawer-title" className="admin-drawer__title">
            {title}
          </h2>
          <button
            type="button"
            className="control-button"
            onClick={onClose}
            data-testid="integrations-drawer-close"
          >
            {t('integrations:form.close')}
          </button>
        </div>
        {children}
        {footer === undefined ? null : <div className="admin-actions">{footer}</div>}
      </div>
    </div>
  );
}

function shortSha(sha: string | null): string {
  return sha === null ? '' : `${sha.slice(0, 12)}…`;
}

function Candidate({ c }: { readonly c: DriverCandidate }) {
  const { t } = useTranslation(['integrations']);
  const reasonText = useReasonText();
  const format = useFormat();
  return (
    <div
      className="integrations-candidate"
      data-testid="integrations-driver"
      data-usable={String(c.usable)}
    >
      <div className="integrations-candidate__line">
        {c.source === 'shipped' ? (
          <span className="admin-badge admin-badge--sm admin-badge--info">
            {t('integrations:drivers.shipped')}
          </span>
        ) : (
          <SafeText value={c.id} mono data-testid="integrations-driver-file" />
        )}
        {c.version === null ? null : <SafeText value={c.version} mono />}
        {c.usable ? null : (
          <span
            className="admin-badge admin-badge--sm admin-badge--error"
            data-testid="integrations-driver-reason"
          >
            {reasonText(c.reason) ?? t('integrations:drivers.notUsable')}
          </span>
        )}
      </div>
      {c.supportedServers === null ? null : (
        <span className="admin-muted">
          {t('integrations:drivers.supports', { range: c.supportedServers })}
        </span>
      )}
      {c.jar === null ? null : (
        <span className="admin-muted">
          {format.bytes(c.jar.sizeBytes)}
          {c.jar.sha256 === null ? null : (
            <>
              {' · '}
              <Hint title={`${t('integrations:drivers.sha256')} ${c.jar.sha256}`}>
                <span className="admin-code-word" data-testid="integrations-driver-sha256">
                  {shortSha(c.jar.sha256)}
                </span>
              </Hint>
            </>
          )}
        </span>
      )}
      {c.helpers.length === 0 ? null : (
        <span className="admin-muted">
          {t('integrations:drivers.helpers', {
            files: c.helpers.map((h) => String(h.file)).join(', '),
          })}
        </span>
      )}
      {c.usedBy.length === 0 ? null : (
        <span className="admin-muted" data-testid="integrations-driver-used">
          {t('integrations:drivers.usedBy', { count: c.usedBy.length })}
        </span>
      )}
    </div>
  );
}

const VENDOR_ORDER: readonly Vendor[] = ['postgresql', 'mysql', 'sqlserver', 'oracle'];

export function DriversBody({ drivers }: { readonly drivers: Drivers }) {
  const { t } = useTranslation(['integrations']);
  return (
    <>
      <p className="admin-note">
        {t('integrations:drivers.directory')}:{' '}
        <SafeText value={drivers.directory} mono data-testid="integrations-driver-dir" />{' '}
        <span
          className={`admin-badge admin-badge--sm ${drivers.directoryState === 'ok' ? 'admin-badge--default' : 'admin-badge--warn'}`}
          data-testid="integrations-driver-dir-state"
        >
          {t(`integrations:drivers.state.${drivers.directoryState}`)}
        </span>
      </p>
      <div className="integrations-drivers">
        {VENDOR_ORDER.map((vendor) => {
          const v = drivers.vendors.find((x) => x.vendor === vendor);
          const candidates = v?.candidates ?? [];
          return (
            <section key={vendor} className="integrations-vendor" data-vendor={vendor}>
              <h3 className="integrations-vendor__title">{t(`integrations:vendor.${vendor}`)}</h3>
              {candidates.length === 0 ? (
                <p className="admin-muted" data-testid="integrations-driver-none">
                  {t('integrations:drivers.none')}
                </p>
              ) : (
                candidates.map((c) => <Candidate key={String(c.id)} c={c} />)
              )}
            </section>
          );
        })}
      </div>
      {drivers.ignored.length === 0 ? null : (
        <details className="admin-manual" data-testid="integrations-driver-ignored">
          <summary>{t('integrations:drivers.ignored')}</summary>
          <ul className="admin-links">
            {drivers.ignored.map((j) => (
              <li key={String(j.file)}>
                <SafeText value={j.file} mono />{' '}
                <span className="admin-muted">
                  {j.note === null
                    ? ''
                    : t(`integrations:drivers.note.${j.note}` as never, { defaultValue: j.note })}
                </span>
              </li>
            ))}
          </ul>
        </details>
      )}
    </>
  );
}

// SPDX-License-Identifier: Apache-2.0
//
// A secret shown once (docs/16 §2.1, SEC-02, 05 §2.11-4, WO-39 §1.4 `admin-token-once`): an agent
// token after issue, rotation or approval, or a user's initial password. The value lives only in
// the parent's state while this dialog is open; the parent drops it on close, so afterwards it is in
// no DOM node, query or mutation cache, browser storage or URL. The server cannot show it again.
// A token for a known application also shows how to install the agent with it (ADR-0010 C-273):
// download from this server, `install.sh` (which asks for this token), the `-javaagent` option. The
// commands never contain the token.
import { useState } from 'react';
import { useTranslation } from 'react-i18next';

import { CodeBlock } from '../../../components/CodeBlock';
import { Notice } from '../../../components/Notice';
import { useFormat } from '../../../i18n/format';
import { AlertDialog } from '../../alerts/common/AlertDialog';
import { downloadCommands, installCommand, javaagentLine } from '../install/javaagent';

import './admin.css';

export interface OnceSecret {
  readonly kind: 'token' | 'password';
  readonly value: string;
  /** Token expiry (ISO), null for none. */
  readonly expiresAt?: string | null;
  /** Rotation: the previous token keeps working until this instant (ISO). */
  readonly previousValidUntil?: string | null;
  /** The application of a token: the dialog then shows the install commands for it. */
  readonly install?: {
    readonly name: string;
    readonly env: string;
    /** argos.collector.public-address from the issue answer, null when not set. */
    readonly collectorAddress: string | null;
  };
}

export interface OnceSecretDialogProps {
  readonly secret: OnceSecret | null;
  readonly onClose: () => void;
}

function timeOf(iso: string | null | undefined): number {
  return iso === null || iso === undefined ? Number.NaN : Date.parse(iso);
}

export function OnceSecretDialog({ secret, onClose }: OnceSecretDialogProps) {
  const { t } = useTranslation(['common', 'admin']);
  const format = useFormat();
  const [copied, setCopied] = useState<'idle' | 'done' | 'failed'>('idle');
  if (secret === null) {
    return null;
  }
  const close = (): void => {
    setCopied('idle');
    onClose();
  };
  const expires = timeOf(secret.expiresAt);
  const previous = timeOf(secret.previousValidUntil);
  const isToken = secret.kind === 'token';
  return (
    <AlertDialog
      open
      size={isToken && secret.install !== undefined ? 'wide' : 'narrow'}
      title={isToken ? t('admin:common.once.tokenTitle') : t('admin:common.once.passwordTitle')}
      onClose={close}
      data-testid="admin-token-once"
      footer={
        <button
          type="button"
          className="control-button control-button--primary"
          onClick={close}
          data-testid="admin-token-once-close"
        >
          {t('admin:common.once.close')}
        </button>
      }
    >
      <Notice tone="warn" data-testid="admin-token-once-notice">
        {t('admin:common.once.notice')}
      </Notice>
      <input
        className="admin-input admin-secret"
        type="text"
        readOnly
        autoComplete="off"
        spellCheck={false}
        value={secret.value}
        aria-label={
          isToken ? t('admin:common.once.tokenLabel') : t('admin:common.once.passwordLabel')
        }
        onFocus={(event) => {
          event.currentTarget.select();
        }}
        data-testid="admin-token-once-value"
      />
      <div className="admin-toolbar">
        <button
          type="button"
          className="control-button"
          onClick={() => {
            const clipboard = typeof navigator === 'undefined' ? undefined : navigator.clipboard;
            if (clipboard === undefined) {
              setCopied('failed');
              return;
            }
            clipboard.writeText(secret.value).then(
              () => {
                setCopied('done');
              },
              () => {
                setCopied('failed');
              },
            );
          }}
          data-testid="admin-token-once-copy"
        >
          {t('admin:common.once.copy')}
        </button>
        <span className="admin-muted" role="status">
          {copied === 'done'
            ? t('admin:common.once.copied')
            : copied === 'failed'
              ? t('admin:common.once.copyFailed')
              : null}
        </span>
      </div>
      {isToken ? (
        <p className="admin-note" data-testid="admin-token-once-expiry">
          {Number.isNaN(expires)
            ? t('admin:common.once.noExpiry')
            : t('admin:common.once.expires', { time: format.dateTime(expires) })}
        </p>
      ) : (
        <p className="admin-note">{t('admin:common.once.passwordChange')}</p>
      )}
      {Number.isNaN(previous) ? null : (
        <p className="admin-note" data-testid="admin-token-once-previous">
          {t('admin:common.once.previousValid', { time: format.dateTime(previous) })}
        </p>
      )}
      {isToken && secret.install === undefined ? (
        <p className="admin-note">{t('admin:common.once.store')}</p>
      ) : null}
      {isToken && secret.install !== undefined ? (
        <section
          className="admin-field"
          aria-label={t('admin:common.once.installTitle')}
          data-testid="admin-token-once-install"
        >
          <h3 className="admin-panel__title">{t('admin:common.once.installTitle')}</h3>
          <p className="admin-note">{t('admin:common.once.installHelp')}</p>
          <CodeBlock
            value={[
              downloadCommands(),
              installCommand(
                secret.install.name,
                secret.install.env,
                undefined,
                secret.install.collectorAddress,
              ),
            ].join('\n')}
            label={t('admin:common.once.installTitle')}
            foldLines={0}
            data-testid="admin-token-once-commands"
          />
          <p className="admin-note">{t('admin:common.once.lineHelp')}</p>
          <CodeBlock
            value={javaagentLine()}
            label={t('admin:common.once.lineHelp')}
            foldLines={0}
            data-testid="admin-token-once-line"
          />
          <p className="admin-field__help">{t('admin:common.once.upgradeHelp')}</p>
        </section>
      ) : null}
    </AlertDialog>
  );
}

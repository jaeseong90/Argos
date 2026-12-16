// SPDX-License-Identifier: Apache-2.0
//
// Agent install guide drawer (05 §2.11-7, docs/15 §9.10 "설치 안내", WO-39 §1.4 `admin-install`,
// ADR-0010 C-273, docs/install/agent.md). The main path, in four numbered steps with a copy button
// each: the token (install.sh asks for it; administrators get a link to issue one), download the
// agent from this server (`wget <this server>/downloads/argos-agent.tar.gz`, then `sha256sum -c`
// against the SHA-256 the server publishes in `GET /about` (ADR-0011 C-339 (7)), `tar xzf`), run
// `install.sh` as root with the application, environment, application user and the collector
// address, and add the one `-javaagent` option. Then how to upgrade (the same commands again;
// `--status`, `--rollback`; a new version applies at the next restart). The manual path for other
// systems and container images (JVM options, argos-agent.yml, `--check`) is folded below, then
// where the compatibility table is and the canary checklist. The checklist state is this
// component's only; nothing is stored. No token is ever shown here. Application names are entered
// strings: text only (SafeText, CodeBlock).
// ADR-0011 C-346: "Install with one command" (JavaOneCommand) comes first for administrators: an
// enrollment code of the application and its one-line command; the four steps follow as the
// manual install. Operators see it disabled; the "new token" dialog does not show it.
import { useEffect, useId, useRef, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { useAbout } from '../../../api/admin/about';
import type { App } from '../../../api/apps';
import { CodeBlock } from '../../../components/CodeBlock';
import { Notice } from '../../../components/Notice';
import { SafeText } from '../../../components/SafeText';
import { JavaOneCommand } from '../enrollment/JavaOneCommand';

import {
  agentYaml,
  checkCommand,
  collectorAddress,
  downloadCommands,
  installCommand,
  javaagentLine,
  javaagentOptions,
  plainHttp,
  statusCommands,
  TOKEN_FILE,
  upgradeCommands,
} from './javaagent';

import '../common/admin.css';

type SnippetKind =
  'download' | 'install' | 'line' | 'upgrade' | 'status' | 'javaagent' | 'yml' | 'check';

const CANARY_STEPS = ['one', 'selfDiag', 'compare', 'rollout'] as const;

export interface InstallGuideProps {
  readonly app: Pick<App, 'app_id' | 'name' | 'env'>;
  /** argos.collector.public-address of the server when known (a token issue answer), else null. */
  readonly publicAddress?: string | null;
  /** Shows the link to the token screen (administrators). */
  readonly canIssueTokens?: boolean;
  /**
   * "Install with one command" (C-346): `allowed` for administrators, `not-allowed` shows it
   * disabled, absent hides it (the guide after a token was just issued).
   */
  readonly enrollment?: 'allowed' | 'not-allowed';
  readonly onClose: () => void;
}

export function InstallGuide({
  app,
  publicAddress = null,
  canIssueTokens = false,
  enrollment,
  onClose,
}: InstallGuideProps) {
  const { t } = useTranslation(['common', 'admin']);
  const titleId = useId();
  const panelRef = useRef<HTMLDivElement>(null);
  const [copied, setCopied] = useState<{ kind: SnippetKind; ok: boolean } | null>(null);
  const [checked, setChecked] = useState<ReadonlySet<string>>(new Set());
  const onCloseRef = useRef(onClose);
  useEffect(() => {
    onCloseRef.current = onClose;
  }, [onClose]);

  useEffect(() => {
    const opener = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    panelRef.current?.focus();
    const onKeyDown = (event: KeyboardEvent): void => {
      if (event.key === 'Escape' && !event.defaultPrevented) {
        event.preventDefault();
        onCloseRef.current();
      }
    };
    document.addEventListener('keydown', onKeyDown);
    return () => {
      document.removeEventListener('keydown', onKeyDown);
      if (opener !== null && opener.isConnected) {
        opener.focus();
      }
    };
  }, []);

  const name = String(app.name);
  const env = String(app.env);
  // ADR-0011 C-339 (7): the SHA-256 the server publishes for its agent files.
  const about = useAbout();
  const published = about.data?.data.agent_download ?? null;
  const tarballSha = published?.tarball_sha256 ?? null;
  const jarSha = published?.jar_sha256 ?? null;
  const snippets: Record<SnippetKind, string> = {
    download: downloadCommands(undefined, tarballSha),
    install: installCommand(name, env, undefined, publicAddress, jarSha),
    line: javaagentLine(),
    upgrade: upgradeCommands(undefined, { tarball: tarballSha, jar: jarSha }),
    status: statusCommands(),
    javaagent: javaagentOptions(name, env, undefined, publicAddress),
    yml: agentYaml(name, env, undefined, publicAddress),
    check: checkCommand(),
  };
  const addressKnown = publicAddress !== null && publicAddress.trim() !== '';

  const copy = (kind: SnippetKind): void => {
    const clipboard = typeof navigator === 'undefined' ? undefined : navigator.clipboard;
    if (clipboard === undefined) {
      setCopied({ kind, ok: false });
      return;
    }
    clipboard.writeText(snippets[kind]).then(
      () => {
        setCopied({ kind, ok: true });
      },
      () => {
        setCopied({ kind, ok: false });
      },
    );
  };

  const copyRow = (kind: SnippetKind) => (
    <div className="admin-step__copy">
      <button
        type="button"
        className="control-button"
        onClick={() => {
          copy(kind);
        }}
        data-testid={`admin-install-copy-${kind}`}
      >
        {t('admin:install.copy')}
      </button>
      <span className="admin-muted" role="status">
        {copied?.kind === kind
          ? copied.ok
            ? t('admin:install.copied')
            : t('admin:install.copyFailed')
          : null}
      </span>
    </div>
  );

  const code = (kind: SnippetKind, label: string) => (
    <>
      <CodeBlock
        value={snippets[kind]}
        label={label}
        foldLines={0}
        copyable={false}
        data-testid={`admin-install-${kind}`}
      />
      {copyRow(kind)}
    </>
  );

  /** A numbered step of the main path. */
  const step = (number: number, title: string, body: ReactNode, testId?: string) => (
    <section className="admin-panel" aria-label={title} data-testid={testId}>
      <h3 className="admin-panel__title admin-step__title">
        <span className="admin-step__number" aria-hidden="true">
          {number}
        </span>
        {title}
      </h3>
      {body}
    </section>
  );

  /** A snippet of the manual path. */
  const manual = (kind: SnippetKind, label: string, help: string) => (
    <section className="admin-panel" aria-label={label}>
      <h4 className="admin-panel__title">{label}</h4>
      <p className="admin-note">{help}</p>
      {code(kind, label)}
    </section>
  );

  return (
    <div className="admin-drawer__backdrop">
      <div
        ref={panelRef}
        className="admin-drawer"
        role="dialog"
        aria-modal="true"
        aria-labelledby={titleId}
        tabIndex={-1}
        data-testid="admin-install"
        data-app-id={String(app.app_id)}
        data-collector-address={collectorAddress(undefined, publicAddress)}
      >
        <div className="admin-drawer__header">
          <h2 id={titleId} className="admin-drawer__title">
            {t('admin:install.title')} <SafeText value={app.name} /> · <SafeText value={app.env} />
          </h2>
          <button
            type="button"
            className="control-button"
            onClick={onClose}
            data-testid="admin-install-close"
          >
            {t('admin:install.close')}
          </button>
        </div>
        {enrollment === undefined ? null : (
          <>
            <JavaOneCommand app={app} allowed={enrollment === 'allowed'} />
            <h3 className="admin-panel__title" data-testid="admin-install-manual-steps">
              {t('admin:enroll.java.manualTitle')}
            </h3>
          </>
        )}
        <p className="admin-note">{t('admin:install.intro')}</p>
        {step(
          1,
          t('admin:install.tokenTitle'),
          <>
            <p className="admin-note" data-testid="admin-install-token">
              {t('admin:install.token')}
            </p>
            {canIssueTokens ? (
              <Link
                to={`/admin/tokens?app=${String(app.app_id)}`}
                data-testid="admin-install-tokens-link"
              >
                {t('admin:install.tokensLink')}
              </Link>
            ) : null}
          </>,
        )}
        {step(
          2,
          t('admin:install.downloadTitle'),
          <>
            <p className="admin-note">{t('admin:install.downloadHelp')}</p>
            {plainHttp() ? (
              <Notice tone="warn" data-testid="admin-install-http-warning">
                {t('admin:install.httpWarning')}
              </Notice>
            ) : null}
            {code('download', t('admin:install.downloadTitle'))}
            {tarballSha === null ? (
              <p className="admin-field__help" data-testid="admin-install-checksum-unknown">
                {t('admin:install.checksumUnknown')}
              </p>
            ) : (
              <p className="admin-field__help" data-testid="admin-install-checksum">
                {t('admin:install.checksumHelp')}
              </p>
            )}
          </>,
        )}
        {step(
          3,
          t('admin:install.installTitle'),
          <>
            <p className="admin-note">{t('admin:install.installHelp')}</p>
            {code('install', t('admin:install.installTitle'))}
            <p className="admin-field__help">{t('admin:install.userHelp')}</p>
            {addressKnown ? null : (
              <p className="admin-field__help" data-testid="admin-install-address-note">
                {t('admin:install.addressNote')}
              </p>
            )}
          </>,
        )}
        {step(
          4,
          t('admin:install.lineTitle'),
          <>
            <p className="admin-note">{t('admin:install.lineHelp')}</p>
            {code('line', t('admin:install.lineTitle'))}
            <p className="admin-field__help">{t('admin:install.lineWhere')}</p>
          </>,
        )}
        <section
          className="admin-panel"
          aria-label={t('admin:install.upgradeTitle')}
          data-testid="admin-install-upgrade-section"
        >
          <h3 className="admin-panel__title">{t('admin:install.upgradeTitle')}</h3>
          <Notice tone="info">{t('admin:install.upgradeNote')}</Notice>
          {code('upgrade', t('admin:install.upgradeTitle'))}
          <p className="admin-note">{t('admin:install.statusHelp')}</p>
          {code('status', t('admin:install.statusTitle'))}
        </section>
        <details className="admin-panel admin-manual" data-testid="admin-install-manual">
          <summary data-testid="admin-install-manual-toggle">
            {t('admin:install.manualTitle')}
          </summary>
          <div className="admin-manual__body">
            <p className="admin-note">{t('admin:install.manualHelp', { file: TOKEN_FILE })}</p>
            {manual(
              'javaagent',
              t('admin:install.javaagentTitle'),
              t('admin:install.javaagentHelp'),
            )}
            {manual(
              'yml',
              t('admin:install.ymlTitle'),
              t('admin:install.ymlHelp', { line: javaagentLine() }),
            )}
            {manual('check', t('admin:install.checkTitle'), t('admin:install.checkHelp'))}
          </div>
        </details>
        <section className="admin-panel">
          <h3 className="admin-panel__title">{t('admin:install.compatTitle')}</h3>
          <p className="admin-note" data-testid="admin-install-compat">
            {t('admin:install.compat')}
          </p>
        </section>
        <section className="admin-panel" data-testid="admin-install-canary">
          <h3 className="admin-panel__title">{t('admin:install.canaryTitle')}</h3>
          <ol className="admin-checklist">
            {CANARY_STEPS.map((item) => (
              <li key={item} data-testid="admin-install-canary-item" data-step={item}>
                <label>
                  <input
                    type="checkbox"
                    checked={checked.has(item)}
                    onChange={(event) => {
                      const next = new Set(checked);
                      if (event.target.checked) {
                        next.add(item);
                      } else {
                        next.delete(item);
                      }
                      setChecked(next);
                    }}
                  />
                  <span>{t(`admin:install.canary.${item}`)}</span>
                </label>
              </li>
            ))}
          </ol>
        </section>
      </div>
    </div>
  );
}

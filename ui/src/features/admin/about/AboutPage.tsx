// SPDX-License-Identifier: Apache-2.0
//
// About this installation `/admin/about` (docs/15 §9.10, WO-39): server version and commit, the UI
// build version (the UI is served by the server), the agent protocol version, the agent versions
// of the connected (non-archived) instances with their counts, the server uptime and the support
// policy document (a path of the source distribution; no outbound call). Every user can see it.
//
// Look (docs/15 §13.1, ADR-0010 C-271): the shared page header, the versions as key figures in a
// card, the agent versions in use in a table card (a version older than the server marked "Update
// available": the server serves the agent of its own version, C-273), and a card of links: the open
// source licenses, the agent download of this server, the install guide and the support policy (a
// link when it is a web address, else the document name in the Argos distribution).
import { Fragment } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { useAbout, type About } from '../../../api/admin/about';
import { errorInfo } from '../../../api/errors';
import { Card } from '../../../components/Card';
import { DataTable, type DataTableColumn } from '../../../components/DataTable';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { Notice } from '../../../components/Notice';
import { PageHeader } from '../../../components/PageHeader';
import { SafeLink } from '../../../components/SafeLink';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';
import { olderThanServer } from '../instances/agentVersion';

import '../common/admin.css';

type AgentVersionRow = About['agent_versions'][number];

/** The UI build version (Vite define, the same value the login page shows). */
export const UI_VERSION: string = __ARGOS_VERSION__;

/** The agent jar alone (C-273 (1)), for container images and configuration management. */
const JAR_DOWNLOAD_PATH = '/downloads/argos-agent.jar';

/** True when the support policy is a web address (a link), not a document path. */
function isWebAddress(value: string): boolean {
  return /^https?:\/\//i.test(value.trim());
}

export function AboutPage() {
  const { t } = useTranslation(['common', 'admin']);
  const format = useFormat();
  const query = useAbout();
  const about = query.data?.data ?? null;
  const serverVersion = about === null ? null : String(about.version);

  const columns: DataTableColumn<AgentVersionRow>[] = [
    {
      id: 'version',
      header: t('admin:about.agentVersion'),
      value: (row) => row.version,
      width: 220,
      grow: 1,
      render: (row) =>
        row.version === null ? (
          <span className="admin-muted">{t('admin:about.unknownVersion')}</span>
        ) : (
          <span className="admin-cell-line">
            <SafeText value={row.version} mono />
            {olderThanServer(String(row.version), serverVersion) ? (
              <span className="admin-badge admin-badge--info" data-testid="admin-about-update">
                {' '}
                {t('admin:instances.updateAvailable')}
              </span>
            ) : null}
          </span>
        ),
    },
    {
      id: 'count',
      header: t('admin:about.instances'),
      value: (row) => row.count,
      kind: 'count',
      width: 120,
    },
  ];

  const state = query.isPending ? 'loading' : query.isError ? 'error' : 'ready';
  return (
    <section
      className="admin-page"
      aria-labelledby="admin-about-title"
      aria-busy={state === 'loading' || undefined}
      data-testid="admin-about"
      data-state={state}
    >
      <PageHeader
        titleId="admin-about-title"
        title={t('admin:about.title')}
        description={t('admin:about.description')}
      />
      {state === 'loading' ? (
        <Card aria-label={t('admin:about.versionsTitle')}>
          <LoadingState variant="table" data-testid="admin-about-loading" />
        </Card>
      ) : state === 'error' || about === null ? (
        <Card aria-label={t('admin:about.versionsTitle')}>
          <ErrorState
            error={errorInfo(query.error)}
            onRetry={() => {
              void query.refetch();
            }}
            data-testid="admin-about-error"
          />
        </Card>
      ) : (
        <>
          <Card
            title={t('admin:about.versionsTitle')}
            description={t('admin:about.versionsDescription')}
          >
            <dl className="admin-figures">
              <div className="admin-figure">
                <dt>{t('admin:about.serverVersion')}</dt>
                <dd className="admin-figure__value" data-testid="admin-about-version">
                  <SafeText value={about.version} />
                </dd>
              </div>
              <div className="admin-figure">
                <dt>{t('admin:about.uiVersion')}</dt>
                <dd className="admin-figure__value" data-testid="admin-about-ui_version">
                  {UI_VERSION}
                </dd>
              </div>
              <div className="admin-figure">
                <dt>{t('admin:about.protocol')}</dt>
                <dd className="admin-figure__value" data-testid="admin-about-protocol_version">
                  {about.protocol_version}
                </dd>
              </div>
              <div className="admin-figure">
                <dt>{t('admin:about.uptime')}</dt>
                <dd
                  className="admin-figure__value"
                  data-testid="admin-about-uptime_s"
                  data-value={String(about.uptime_s)}
                >
                  {format.duration(about.uptime_s * 1000)}
                </dd>
              </div>
              <div className="admin-figure admin-figure--wide">
                <dt>{t('admin:about.commit')}</dt>
                <dd data-testid="admin-about-commit">
                  <SafeText value={about.commit} mono />
                </dd>
              </div>
            </dl>
          </Card>
          {UI_VERSION !== about.version ? (
            <Notice tone="warn" data-testid="admin-about-mismatch">
              {t('admin:about.versionMismatch')}
            </Notice>
          ) : null}
          <div className="admin-cards">
            <Card
              className="admin-table-card"
              flush
              title={t('admin:about.agentVersions')}
              description={t('admin:about.agentVersionsDescription')}
            >
              <DataTable
                tableId="admin-about-agents"
                caption={t('admin:about.agentVersions')}
                columns={columns}
                rows={about.agent_versions}
                rowKey={(row) => (row.version === null ? '' : String(row.version))}
                dataComplete
                empty={{
                  title: t('admin:about.noAgents.title'),
                  description: t('admin:about.noAgents.description'),
                }}
              />
            </Card>
            <Card title={t('admin:about.linksTitle')}>
              <ul className="admin-links">
                <li>
                  <Link to="/admin/licenses" data-testid="admin-about-licenses-link">
                    {t('admin:about.licensesLink')}
                  </Link>
                  <span className="admin-figure__sub">{t('admin:about.licensesHelp')}</span>
                </li>
                <li>
                  <a
                    href="/downloads/argos-agent.tar.gz"
                    download
                    data-testid="admin-about-download"
                  >
                    {t('admin:about.downloadLink')}
                  </a>
                  <span className="admin-figure__sub">
                    {/* The jar path is one unbreakable code word ("/downloads/argos-agent.jar"
                        wrapped after "argos-" in Korean, round 4 review). */}
                    {t('admin:about.downloadHelpJar')
                      .split(/(\[\[jar\]\])/)
                      .map((part, index) =>
                        part === '[[jar]]' ? (
                          <code key={index} className="admin-code-word">
                            {JAR_DOWNLOAD_PATH}
                          </code>
                        ) : (
                          <Fragment key={index}>{part}</Fragment>
                        ),
                      )}
                  </span>
                </li>
                <li>
                  <Link to="/admin/apps" data-testid="admin-about-install-link">
                    {t('admin:about.installLink')}
                  </Link>
                  <span className="admin-figure__sub">{t('admin:about.installHelp')}</span>
                </li>
                <li data-testid="admin-about-support_policy_url">
                  <span>{t('admin:about.supportPolicy')}</span>
                  {about.support_policy_url === null ? (
                    <span className="admin-figure__sub">{t('admin:about.noSupportPolicy')}</span>
                  ) : isWebAddress(about.support_policy_url) ? (
                    <SafeLink href={about.support_policy_url} />
                  ) : (
                    <span className="admin-figure__sub">
                      {t('admin:about.supportPolicyAt')}{' '}
                      <SafeText value={about.support_policy_url} mono />
                    </span>
                  )}
                </li>
              </ul>
            </Card>
          </div>
        </>
      )}
    </section>
  );
}

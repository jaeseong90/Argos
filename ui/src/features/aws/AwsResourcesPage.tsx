// SPDX-License-Identifier: Apache-2.0
//
// Infrastructure > AWS resources `/aws/resources` (docs/27 §3.1.8 item 10, ADR-0011 C-347): the
// resources the extra CloudWatch metrics of the AWS account connections found (a load balancer, a
// NAT gateway, a queue, a function: one per value of the entry's resource dimension) and each
// connection's collection (the account and region that carries `aws_collection_ok`), as the
// caller's teams see them. Columns: name, namespace, resource dimension, AWS account, region,
// tags, status (open alerts, not seen for an hour) and last seen. Search is the server's (name,
// identity, tag value); the namespace and account filters narrow the list in place; all three live
// in the URL. Resources with open alerts first, then by name. Names, namespaces, dimensions and
// tags are collected strings (SafeText only, SEC-60).
import { useEffect, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router';

import { AWS_RESOURCES_LIMIT, useAwsResources, type AwsResource } from '../../api/awsResources';
import { errorInfo } from '../../api/errors';
import { untrusted } from '../../api/untrusted';
import { DataTable, type DataTableColumn } from '../../components/DataTable';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { Notice } from '../../components/Notice';
import { PageHeader } from '../../components/PageHeader';
import { SafeText } from '../../components/SafeText';
import { Select } from '../../components/Select';
import { hrefWithState } from '../../routes/navigation';
import { AwsResourcesQ } from '../../state/infraUrlState';
import { useCan } from '../../state/permissions';
import { useClock } from '../../state/useTimeRange';
import { useUrlState } from '../../state/useUrlState';
import { MISSING_DASH } from '../../utils/missing';
import { Ago, InfraBadge } from '../infra/parts';
import { awsResourcePath, integrationsTabPath } from '../infra/paths';

import '../../components/controls.css';
import '../infra/infra.css';

const SEARCH_DEBOUNCE_MS = 300;
/** Tags shown in a row before "+N". */
const ROW_TAGS = 3;
/** A resource not seen for this long is shown as such (the poll is every few minutes). */
export const AWS_RESOURCE_STALE_MS = 60 * 60 * 1000;

/**
 * The resource dimension of a resource from its identity key
 * (`aws:<account>:<region>:<namespace>:<dimension>=<value>`), or null for a namespace or
 * collection entity.
 */
export function resourceDimension(resource: AwsResource): string | null {
  if (resource.namespace === null) {
    return null;
  }
  const identity = String(resource.identity_key);
  const marker = `:${String(resource.namespace)}:`;
  const at = identity.indexOf(marker);
  if (at < 0) {
    return null;
  }
  const rest = identity.slice(at + marker.length);
  const eq = rest.indexOf('=');
  return eq <= 0 ? null : rest.slice(0, eq);
}

export type AwsResourceStatus = 'alerts' | 'stale' | 'ok';

/** The status of a row: open alerts first, then whether it was seen in the last hour. */
export function awsResourceStatus(resource: AwsResource, now: number): AwsResourceStatus {
  if (resource.open_alerts > 0) {
    return 'alerts';
  }
  const seen = Date.parse(resource.last_seen);
  return !Number.isNaN(seen) && now - seen > AWS_RESOURCE_STALE_MS ? 'stale' : 'ok';
}

export function AwsResourceStatusBadge({
  resource,
  now,
}: {
  readonly resource: AwsResource;
  readonly now: number;
}) {
  const { t } = useTranslation(['common', 'infra']);
  const status = awsResourceStatus(resource, now);
  return (
    <InfraBadge
      tone={status === 'alerts' ? 'down' : status === 'stale' ? 'stale' : 'up'}
      state={status}
      label={
        status === 'alerts'
          ? t('infra:awsResources.status.alerts', { count: resource.open_alerts })
          : t(`infra:awsResources.status.${status}`)
      }
      data-testid="infra-aws-resource-status"
    />
  );
}

/** A row's tags: the first few as `key: value`, then how many more. */
export function ResourceTags({
  tags,
  limit = ROW_TAGS,
}: {
  readonly tags: AwsResource['tags'];
  readonly limit?: number;
}) {
  const { t } = useTranslation(['common', 'infra']);
  const entries = Object.entries(tags);
  if (entries.length === 0) {
    return <span className="infra-muted">{MISSING_DASH}</span>;
  }
  const shown = entries.slice(0, limit);
  return (
    <span className="infra-tags" data-testid="infra-aws-resource-tags">
      {shown.map(([key, value]) => (
        <span key={key} className="infra-source">
          <SafeText value={key} />: <SafeText value={value} />
        </span>
      ))}
      {entries.length > shown.length ? (
        <span className="infra-muted">
          {t('infra:awsResources.moreTags', { count: entries.length - shown.length })}
        </span>
      ) : null}
    </span>
  );
}

export function AwsResourcesPage() {
  const { t } = useTranslation(['common', 'infra']);
  const navigate = useNavigate();
  const { state, set } = useUrlState(AwsResourcesQ);
  const canManage = useCan('integrations.manage');
  const now = useClock(10_000);
  const q = state.q === undefined ? undefined : String(state.q);
  const namespace = state.namespace === undefined ? undefined : String(state.namespace);
  const account = state.account === undefined ? undefined : String(state.account);
  const params = useMemo(() => (q === undefined ? {} : { q }), [q]);
  const resources = useAwsResources(params);

  const [typed, setTyped] = useState(q ?? '');
  useEffect(() => {
    const next = typed.trim();
    if (next === (q ?? '')) {
      return undefined;
    }
    const timer = window.setTimeout(() => {
      set({ q: next === '' ? undefined : untrusted(next) }, { replace: true });
    }, SEARCH_DEBOUNCE_MS);
    return () => {
      window.clearTimeout(timer);
    };
  }, [typed, q, set]);

  const all = resources.data?.resources;
  const truncated = resources.data?.truncated === true;
  const namespaces = useMemo(
    () =>
      [...new Set((all ?? []).map((r) => (r.namespace === null ? null : String(r.namespace))))]
        .filter((v): v is string => v !== null)
        .sort(),
    [all],
  );
  const accounts = useMemo(
    () =>
      [...new Set((all ?? []).map((r) => r.aws_account))]
        .filter((v): v is string => v !== null)
        .sort(),
    [all],
  );
  const rows = useMemo(
    () =>
      (all ?? [])
        .filter(
          (r) =>
            (namespace === undefined ||
              (r.namespace !== null && String(r.namespace) === namespace)) &&
            (account === undefined || r.aws_account === account),
        )
        .sort(
          (a, b) =>
            Number(b.open_alerts > 0) - Number(a.open_alerts > 0) ||
            String(a.name).localeCompare(String(b.name)),
        ),
    [all, namespace, account],
  );

  const columns = useMemo(
    (): DataTableColumn<AwsResource>[] => [
      {
        id: 'name',
        header: t('infra:awsResources.column.name'),
        value: (row) => row.name,
        grow: 2,
        render: (row) => (
          <span className="infra-list-rows">
            <Link
              to={hrefWithState(awsResourcePath(row.entity_id), state)}
              data-testid="infra-aws-resource-link"
            >
              <SafeText value={row.name} />
            </Link>
            {row.namespace === null ? (
              <span className="infra-muted" data-testid="infra-aws-resource-collection">
                {t('infra:awsResources.collection')}
              </span>
            ) : null}
          </span>
        ),
      },
      {
        id: 'namespace',
        header: t('infra:awsResources.column.namespace'),
        value: (row) => row.namespace,
        width: 180,
        render: (row) =>
          row.namespace === null ? (
            <span className="infra-muted">{MISSING_DASH}</span>
          ) : (
            <SafeText value={row.namespace} mono />
          ),
      },
      {
        id: 'dimension',
        header: t('infra:awsResources.column.dimension'),
        value: (row) => resourceDimension(row),
        width: 150,
        render: (row) => {
          const dimension = resourceDimension(row);
          return dimension === null ? (
            <span className="infra-muted">{MISSING_DASH}</span>
          ) : (
            <SafeText value={untrusted(dimension)} mono />
          );
        },
      },
      {
        id: 'account',
        header: t('infra:awsResources.column.account'),
        value: (row) => row.aws_account,
        width: 130,
        mono: true,
        render: (row) =>
          row.aws_account === null ? (
            <span className="infra-muted">{MISSING_DASH}</span>
          ) : (
            <span className="admin-code-word">{row.aws_account}</span>
          ),
      },
      {
        id: 'region',
        header: t('infra:awsResources.column.region'),
        value: (row) => row.region,
        width: 130,
        render: (row) => <span>{row.region ?? MISSING_DASH}</span>,
      },
      {
        id: 'tags',
        header: t('infra:awsResources.column.tags'),
        value: (row) => Object.keys(row.tags).length,
        grow: 1,
        render: (row) => <ResourceTags tags={row.tags} />,
      },
      {
        id: 'status',
        header: t('infra:awsResources.column.status'),
        value: (row) => row.open_alerts,
        width: 150,
        render: (row) => <AwsResourceStatusBadge resource={row} now={now} />,
      },
      {
        id: 'seen',
        header: t('infra:awsResources.column.seen'),
        value: (row) => row.last_seen,
        width: 120,
        timeZone: false,
        render: (row) => <Ago iso={row.last_seen} now={now} />,
      },
    ],
    [t, now, state],
  );

  const filtered = q !== undefined || namespace !== undefined || account !== undefined;
  const screenState: 'loading' | 'error' | 'empty' | 'none' | 'ready' =
    all === undefined
      ? resources.isError
        ? 'error'
        : 'loading'
      : rows.length > 0
        ? 'ready'
        : all.length > 0 || filtered
          ? 'none'
          : 'empty';

  return (
    <section
      className="infra"
      aria-labelledby="infra-aws-resources-title"
      data-testid="infra-aws-resources-page"
      data-state={screenState}
    >
      <PageHeader
        titleId="infra-aws-resources-title"
        title={t('infra:awsResources.title')}
        description={t('infra:awsResources.description')}
        meta={
          screenState === 'ready' ? (
            <span className="infra-muted" data-testid="infra-aws-resources-count">
              {t('infra:awsResources.count', { count: rows.length })}
            </span>
          ) : undefined
        }
        actions={
          canManage ? (
            <Link
              to={integrationsTabPath('aws')}
              className="control-button"
              data-testid="infra-aws-resources-setup"
            >
              {t('infra:awsResources.setup')}
            </Link>
          ) : undefined
        }
      />
      <div className="infra-toolbar" role="search">
        <label className="infra-field">
          <span className="infra-field__label">{t('infra:awsResources.search')}</span>
          <input
            className="infra-input"
            type="search"
            maxLength={128}
            value={typed}
            onChange={(event) => {
              setTyped(event.target.value);
            }}
            data-testid="infra-aws-resources-search"
          />
        </label>
        <div className="infra-field">
          <span className="infra-field__label">{t('infra:awsResources.filter.namespace')}</span>
          <Select<string>
            ariaLabel={t('infra:awsResources.filter.namespace')}
            value={namespace ?? ''}
            options={[
              { value: '', label: t('infra:awsResources.filter.all') },
              ...[...new Set([...namespaces, ...(namespace === undefined ? [] : [namespace])])].map(
                (ns) => ({
                  value: ns,
                  label: <SafeText value={untrusted(ns)} mono />,
                  search: ns.toLowerCase(),
                }),
              ),
            ]}
            onChange={(v) => {
              set({ namespace: v === '' ? undefined : untrusted(v) }, { replace: false });
            }}
            searchable
            width="lg"
            data-testid="infra-aws-resources-namespace"
          />
        </div>
        <div className="infra-field">
          <span className="infra-field__label">{t('infra:awsResources.filter.account')}</span>
          <Select<string>
            ariaLabel={t('infra:awsResources.filter.account')}
            value={account ?? ''}
            options={[
              { value: '', label: t('infra:awsResources.filter.all') },
              ...[...new Set([...accounts, ...(account === undefined ? [] : [account])])].map(
                (a) => ({ value: a, label: <SafeText value={untrusted(a)} mono />, search: a }),
              ),
            ]}
            onChange={(v) => {
              set({ account: v === '' ? undefined : untrusted(v) }, { replace: false });
            }}
            width="md"
            data-testid="infra-aws-resources-account"
          />
        </div>
      </div>
      {truncated ? (
        <Notice tone="warn" data-testid="infra-aws-resources-truncated">
          {t('infra:awsResources.truncated', { count: AWS_RESOURCES_LIMIT })}
        </Notice>
      ) : null}
      {screenState === 'loading' ? (
        <LoadingState variant="table" />
      ) : screenState === 'error' ? (
        <ErrorState
          error={errorInfo(resources.error)}
          onRetry={() => {
            void resources.refetch();
          }}
          data-testid="infra-aws-resources-error"
        />
      ) : screenState === 'empty' ? (
        <EmptyState
          title={t('infra:awsResources.empty.title')}
          description={t(
            canManage
              ? 'infra:awsResources.empty.description'
              : 'infra:awsResources.empty.descriptionViewer',
          )}
          actions={
            canManage
              ? [
                  {
                    label: t('infra:awsResources.setup'),
                    primary: true,
                    onClick: () => {
                      void navigate(integrationsTabPath('aws'));
                    },
                    'data-testid': 'infra-aws-resources-empty-setup',
                  },
                ]
              : []
          }
          data-testid="infra-aws-resources-empty"
        />
      ) : screenState === 'none' ? (
        <EmptyState
          title={t('infra:awsResources.none.title')}
          data-testid="infra-aws-resources-none"
        />
      ) : (
        <DataTable
          tableId="infra-aws-resources"
          caption={t('infra:awsResources.title')}
          columns={columns}
          rows={rows}
          rowKey={(row) => row.entity_id}
          dataComplete={!truncated}
          rowAttributes={(row) => ({
            'data-entity-id': row.entity_id,
            'data-status': awsResourceStatus(row, now),
          })}
        />
      )}
    </section>
  );
}

// SPDX-License-Identifier: Apache-2.0
//
// Administration > Integrations > AWS accounts (docs/27 §3.1, §4, ADR-0011 C-333, C-334): the AWS
// connections that discover EC2 instances and MSK clusters and poll their CloudWatch metrics, with
// each connection's health per region and item (EC2, MSK, CloudWatch: reason, hint and the IAM
// action that failed), its monthly CloudWatch cost (the estimate, the cap and, when the cap
// trims the requests, what was left out: `cost_limited`) and what it found. The form takes the
// authentication (an IAM user's access key, stored encrypted and never shown again, or the server's
// own role), regions, services, the EC2 tag filter, the tag keys that become env, team and name,
// the MSK clusters whose total inflow is watched, the intervals and the cost cap; the estimate
// of the last test follows the CloudWatch interval as it changes, and a save the cap refuses
// (422 cost_limit) says by how much. The connection test lists every region and item with the
// IAM action to grant. The read-only IAM policy is shown to copy. Administrators only.
// ADR-0011 C-347 (docs/27 §3.1.8): the form's CloudWatch depth sections (AwsDepthSections.tsx:
// collection period and settle time, CloudWatch agent, extra metrics with presets, tag import,
// teams, endpoint overrides, the cross-account role with the external ID to copy or regenerate and
// the CloudFormation template); the health drawer names each item's last success, the reasons of
// the agent and extra metrics and what each region found.
import { useQueryClient } from '@tanstack/react-query';
import { useMemo, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import {
  ACCESS_KEY_ID_PATTERN,
  AWS_ACCOUNTS_MAX,
  AWS_AUTH_MODES,
  AWS_COST_LIMIT_MAX,
  AWS_COST_LIMIT_MIN,
  AWS_DEFAULT_CLOUDWATCH_INTERVAL,
  AWS_DEFAULT_COST_LIMIT_USD,
  AWS_DEFAULT_STATUS_INTERVAL,
  AWS_IAM_POLICY,
  AWS_INTERVAL_MAX,
  AWS_INTERVAL_MIN,
  AWS_REGIONS_MAX,
  awsAccountKeys,
  costLimitRefusal,
  createAwsAccount,
  deleteAwsAccount,
  monthlyEstimateUsd,
  REGION_PATTERN,
  ROLE_ARN_PATTERN,
  SECRET_ACCESS_KEY_PATTERN,
  testAwsAccount,
  testSavedAwsAccount,
  updateAwsAccount,
  useAwsAccounts,
  type AwsAccount,
  type AwsAccountItemHealth,
  type AwsAccountRequest,
  type AwsAccountTestResult,
  type AwsAuthMode,
  type AwsService,
} from '../../../api/admin/awsAccounts';
import { errorInfo, isApiError } from '../../../api/errors';
import { Card } from '../../../components/Card';
import { CodeBlock } from '../../../components/CodeBlock';
import { DataTable, type DataTableColumn } from '../../../components/DataTable';
import { EmptyState } from '../../../components/EmptyState';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { Notice } from '../../../components/Notice';
import { PageHeader } from '../../../components/PageHeader';
import { RowActions } from '../../../components/RowActions';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';
import { useClock } from '../../../state/useTimeRange';
import { RelativeTimeCell } from '../common/cells';
import { ConfirmDialog } from '../common/ConfirmDialog';

import {
  CollectionSection,
  CrossAccountSection,
  CwAgentSection,
  depthProblems,
  depthRequest,
  depthServerKey,
  EndpointsSection,
  externalIdProblem,
  ExtraMetricsSection,
  initialDepth,
  RegenerateNotice,
  TagsSection,
  TeamsSection,
  type AwsDepthState,
} from './AwsDepthSections';
import { Drawer, StatusPill, useReasonText } from './parts';

/** Example values shown in empty fields (AWS syntax, not translated). */
const REGION_EXAMPLE = 'ap-northeast-2';
const TAG_FILTER_EXAMPLE = 'Environment=prod';

type ItemStatus = 'ok' | 'warning' | 'critical' | 'pending';

const STATUS_RANK: Readonly<Record<ItemStatus, number>> = {
  critical: 0,
  warning: 1,
  pending: 2,
  ok: 3,
};

/** The worst item of a connection over every region, or null before the first run. */
export function worstAwsItem(account: AwsAccount): AwsAccountItemHealth | null {
  let worst: AwsAccountItemHealth | null = null;
  for (const region of account.region_status) {
    for (const item of region.items) {
      if (worst === null || STATUS_RANK[item.status] < STATUS_RANK[worst.status]) {
        worst = item;
      }
    }
  }
  return worst;
}

/**
 * The reason text of a connection's item: the monthly cost cap of an account connection reads as
 * such (the shared text names the daily cap of the database targets); other codes as everywhere.
 */
function useAccountReasonText(): (reason: string | null) => string | null {
  const { t } = useTranslation(['infra']);
  const reasonText = useReasonText();
  return (reason) =>
    reason === 'aws_cost_limit' ? t('infra:aws.health.costLimitReason') : reasonText(reason);
}

function usd(
  value: number,
  format: { readonly number: (v: number, d?: number) => string },
): string {
  return `$${format.number(value, 2)}`;
}

export function AwsAccountsTab({ tabs }: { readonly tabs: ReactNode }) {
  const { t } = useTranslation(['integrations', 'admin', 'infra']);
  const queryClient = useQueryClient();
  const accounts = useAwsAccounts();
  const format = useFormat();
  const reasonText = useAccountReasonText();
  const now = useClock();
  const [editing, setEditing] = useState<{ readonly account: AwsAccount | null } | null>(null);
  const [healthOf, setHealthOf] = useState<AwsAccount | null>(null);
  const [deleting, setDeleting] = useState<AwsAccount | null>(null);
  const [deletePending, setDeletePending] = useState(false);
  const [deleteError, setDeleteError] = useState<unknown>(null);
  const [testing, setTesting] = useState<string | null>(null);
  const [rowTest, setRowTest] = useState<{
    readonly account: AwsAccount;
    readonly result: AwsAccountTestResult | null;
    readonly error: unknown;
  } | null>(null);

  const list = accounts.data?.data ?? [];
  const atLimit = list.length >= AWS_ACCOUNTS_MAX;
  const refresh = (): void => {
    void queryClient.invalidateQueries({ queryKey: awsAccountKeys.all() });
  };

  const runRowTest = async (account: AwsAccount): Promise<void> => {
    setTesting(account.id);
    try {
      setRowTest({ account, result: await testSavedAwsAccount(account.id), error: null });
    } catch (failure) {
      setRowTest({ account, result: null, error: failure });
    } finally {
      setTesting(null);
    }
  };

  const columns = useMemo(
    (): DataTableColumn<AwsAccount>[] => [
      {
        id: 'name',
        header: t('infra:aws.column.name'),
        value: (row) => row.name,
        grow: 1,
        render: (row) => (
          <span className="infra-list-rows">
            <SafeText value={row.name} />
            {row.enabled ? null : <span className="admin-muted">{t('infra:aws.disabled')}</span>}
          </span>
        ),
      },
      {
        id: 'auth',
        header: t('infra:aws.column.auth'),
        value: (row) => row.auth,
        width: 170,
        render: (row) => (
          <span className="infra-list-rows">
            <span>{t(`infra:aws.auth.${row.auth}`)}</span>
            {row.access_key_id === null ? null : (
              <span className="admin-muted admin-code-word">{row.access_key_id}</span>
            )}
          </span>
        ),
      },
      {
        id: 'regions',
        header: t('infra:aws.column.regions'),
        value: (row) => row.regions.join(', '),
        width: 160,
        render: (row) => (
          <span className="infra-list-rows">
            <span>{row.regions.join(', ')}</span>
            <span className="admin-muted">
              {row.services.map((s) => t(`infra:aws.service.${s as AwsService}`)).join(', ')}
            </span>
          </span>
        ),
      },
      {
        id: 'status',
        header: t('infra:aws.column.status'),
        value: (row) => worstAwsItem(row)?.status ?? 'pending',
        width: 220,
        render: (row) => {
          const worst = worstAwsItem(row);
          const status: ItemStatus = row.enabled ? (worst?.status ?? 'pending') : 'pending';
          return (
            <button
              type="button"
              className="integrations-status-button"
              onClick={() => {
                setHealthOf(row);
              }}
              data-testid="infra-aws-status"
            >
              <StatusPill
                status={status === 'pending' ? 'unknown' : status}
                label={t(`infra:aws.status.${status}`)}
              />
              {worst === null || worst.status === 'ok' ? null : (
                <span className="admin-muted">{reasonText(worst.reason)}</span>
              )}
            </button>
          );
        },
      },
      {
        id: 'cost',
        header: t('infra:aws.column.cost'),
        value: (row) => row.cost.estimate_usd,
        width: 200,
        render: (row) => <CostCell account={row} />,
      },
      {
        id: 'inventory',
        header: t('infra:aws.column.found'),
        value: (row) => row.inventory.instances,
        width: 170,
        render: (row) => (
          <span data-testid="infra-aws-found">
            {t('infra:aws.found', {
              instances: format.number(row.inventory.instances),
              clusters: format.number(row.inventory.clusters),
            })}
          </span>
        ),
      },
      {
        id: 'updated',
        header: t('infra:aws.column.updated'),
        value: (row) => row.updated_at,
        width: 120,
        timeZone: false,
        render: (row) => <RelativeTimeCell iso={row.updated_at} now={now} />,
      },
      {
        id: 'actions',
        header: t('admin:common.actions'),
        value: () => null,
        width: 64,
        pin: 'end',
        render: (row) => (
          <RowActions
            label={t('infra:common.more')}
            primary={{
              label: t('infra:common.edit'),
              onClick: () => {
                setEditing({ account: row });
              },
              'data-testid': 'infra-aws-edit',
            }}
            items={[
              {
                label: testing === row.id ? t('infra:common.testing') : t('infra:common.test'),
                disabled: testing !== null,
                onClick: () => {
                  void runRowTest(row);
                },
                'data-testid': 'infra-aws-test-saved',
              },
              {
                label: t('infra:common.delete'),
                danger: true,
                onClick: () => {
                  setDeleteError(null);
                  setDeleting(row);
                },
                'data-testid': 'infra-aws-delete',
              },
            ]}
          />
        ),
      },
    ],
    [t, format, reasonText, now, testing],
  );

  const screenState = accounts.isPending
    ? 'loading'
    : accounts.isError
      ? 'error'
      : list.length === 0
        ? 'empty'
        : 'ready';

  return (
    <section
      className="admin-page"
      aria-labelledby="infra-aws-title"
      data-testid="infra-aws-tab"
      data-state={screenState}
    >
      <PageHeader
        titleId="infra-aws-title"
        title={t('infra:aws.title')}
        description={t('infra:aws.description')}
        meta={
          screenState === 'ready' ? (
            <span className="admin-muted">
              {t('infra:aws.limit', { count: list.length, max: AWS_ACCOUNTS_MAX })}
            </span>
          ) : undefined
        }
        actions={
          <button
            type="button"
            className="control-button control-button--primary"
            disabled={atLimit || accounts.isPending}
            onClick={() => {
              setEditing({ account: null });
            }}
            data-testid="infra-aws-add"
          >
            {t('infra:aws.add')}
          </button>
        }
      />
      {tabs}
      <Card className="admin-table-card" flush aria-label={t('infra:aws.title')}>
        {screenState === 'loading' ? (
          <div className="admin-table-card__state">
            <LoadingState variant="table" />
          </div>
        ) : screenState === 'error' ? (
          <div className="admin-table-card__state">
            <ErrorState
              error={errorInfo(accounts.error)}
              onRetry={() => {
                void accounts.refetch();
              }}
              data-testid="infra-aws-error"
            />
          </div>
        ) : screenState === 'empty' ? (
          <div className="admin-table-card__state">
            <EmptyState
              title={t('infra:aws.empty.title')}
              description={t('infra:aws.empty.description')}
              data-testid="infra-aws-empty"
            />
          </div>
        ) : (
          <DataTable
            tableId="infra-aws-accounts"
            caption={t('infra:aws.title')}
            columns={columns}
            rows={list}
            rowKey={(row) => row.id}
            dataComplete
            rowAttributes={(row) => ({
              'data-account-id': row.id,
              'data-cost': row.cost.status,
            })}
          />
        )}
      </Card>
      {rowTest === null ? null : (
        <Card
          compact
          title={
            <>
              <SafeText value={rowTest.account.name} /> · {t('infra:aws.test.title')}
            </>
          }
          data-testid="infra-aws-row-test"
          actions={
            <button
              type="button"
              className="control-button"
              onClick={() => {
                setRowTest(null);
              }}
            >
              {t('infra:common.close')}
            </button>
          }
        >
          {rowTest.result === null ? (
            <ErrorState error={errorInfo(rowTest.error)} />
          ) : (
            <AwsTestResult
              result={rowTest.result}
              intervalSeconds={rowTest.account.cloudwatch_interval_seconds}
              limitUsd={rowTest.account.monthly_cost_limit_usd}
            />
          )}
        </Card>
      )}
      <Card
        compact
        title={t('infra:aws.policy.title')}
        description={t('infra:aws.policy.description')}
        data-testid="infra-aws-policy"
      >
        <CodeBlock
          value={AWS_IAM_POLICY}
          language="config"
          foldLines={0}
          label={t('infra:aws.policy.title')}
          data-testid="infra-aws-policy-json"
        />
      </Card>
      {editing === null ? null : (
        <AwsAccountForm
          account={editing.account}
          onClose={() => {
            setEditing(null);
          }}
          onSaved={() => {
            setEditing(null);
            refresh();
          }}
        />
      )}
      {healthOf === null ? null : (
        <Drawer
          title={
            <>
              <SafeText value={healthOf.name} /> · {t('infra:aws.health.title')}
            </>
          }
          onClose={() => {
            setHealthOf(null);
          }}
          data-testid="infra-aws-health"
        >
          <RegionHealth account={healthOf} />
        </Drawer>
      )}
      <ConfirmDialog
        open={deleting !== null}
        title={t('infra:aws.delete.title')}
        impact={t('infra:aws.delete.impact')}
        okLabel={t('infra:common.delete')}
        pending={deletePending}
        error={deleteError}
        onCancel={() => {
          setDeleting(null);
        }}
        onOk={() => {
          if (deleting === null) return;
          setDeletePending(true);
          setDeleteError(null);
          void deleteAwsAccount(deleting.id)
            .then(() => {
              setDeleting(null);
              refresh();
            })
            .catch((failure: unknown) => {
              setDeleteError(failure);
            })
            .finally(() => {
              setDeletePending(false);
            });
        }}
      >
        {deleting === null ? null : (
          <p className="admin-note" data-testid="infra-aws-delete-name">
            <SafeText value={deleting.name} />
          </p>
        )}
      </ConfirmDialog>
    </section>
  );
}

/** The cost of a connection: the estimate of the cap; the cap's trim when it applies. */
function CostCell({ account }: { readonly account: AwsAccount }) {
  const { t } = useTranslation(['infra']);
  const format = useFormat();
  const cost = account.cost;
  if (cost.status === 'pending') {
    return (
      <span className="admin-muted" data-testid="infra-aws-cost" data-status="pending">
        {t('infra:aws.cost.pending', { limit: usd(cost.limit_usd, format) })}
      </span>
    );
  }
  return (
    <span className="infra-list-rows" data-testid="infra-aws-cost" data-status={cost.status}>
      <span>
        {t('infra:aws.cost.ofLimit', {
          estimate: usd(cost.estimate_usd, format),
          limit: usd(cost.limit_usd, format),
        })}
      </span>
      {cost.status === 'cost_limited' ? (
        <span className="infra-warn" data-testid="infra-aws-cost-limited">
          {t('infra:aws.cost.limited', {
            requested: usd(cost.requested_usd, format),
            dropped: format.number(cost.dropped_per_poll),
            targets: format.number(cost.dropped_targets),
          })}
        </span>
      ) : null}
    </span>
  );
}

/** Every region's items: state, reason, hint and the IAM action that failed. */
function RegionHealth({ account }: { readonly account: AwsAccount }) {
  const { t } = useTranslation(['integrations', 'infra']);
  const reasonText = useAccountReasonText();
  const format = useFormat();
  const now = useClock();
  if (account.region_status.length === 0) {
    return <p className="admin-muted">{t('infra:aws.health.none')}</p>;
  }
  return (
    <div className="infra-list-rows">
      {account.cost.status === 'cost_limited' ? (
        <Notice tone="warn" data-testid="infra-aws-health-cost">
          {t('infra:aws.cost.limitedLong', {
            estimate: usd(account.cost.estimate_usd, format),
            limit: usd(account.cost.limit_usd, format),
            dropped: format.number(account.cost.dropped_per_poll),
            targets: format.number(account.cost.dropped_targets),
          })}
        </Notice>
      ) : null}
      {account.region_status.map((region) => (
        <section key={region.region} className="admin-panel" data-testid="infra-aws-region">
          <h3 className="admin-panel__title">
            {region.region}
            {region.aws_account === null ? null : (
              <span className="admin-muted"> · {region.aws_account}</span>
            )}
          </h3>
          <ul className="infra-steps">
            {region.items.map((item) => (
              <li key={item.item} data-testid="infra-aws-item" data-status={item.status}>
                <StatusPill
                  status={item.status === 'pending' ? 'unknown' : item.status}
                  label={`${t(`infra:aws.item.${item.item}`)}: ${t(`infra:aws.status.${item.status}`)}`}
                />
                {item.reason === null ? null : <span>{reasonText(item.reason)}</span>}
                {item.permission === null ? null : (
                  <span className="admin-code-word" data-testid="infra-aws-permission">
                    {item.permission}
                  </span>
                )}
                {item.hint === null ? null : <span className="admin-muted">{item.hint}</span>}
                {item.detail === null ? null : (
                  <span className="admin-muted">
                    <SafeText value={item.detail} />
                  </span>
                )}
                <span className="admin-muted" data-testid="infra-aws-item-last-ok">
                  {item.last_ok_at === null ? (
                    t('infra:aws.health.neverOk')
                  ) : (
                    <>
                      {t('infra:aws.health.lastOk')}{' '}
                      <RelativeTimeCell iso={item.last_ok_at} now={now} />
                    </>
                  )}
                </span>
                <span className="admin-muted">
                  {t('infra:aws.health.checked')}{' '}
                  <RelativeTimeCell iso={item.checked_at} now={now} />
                </span>
              </li>
            ))}
          </ul>
          <p className="admin-muted" data-testid="infra-aws-region-found">
            {t('infra:aws.health.found', {
              instances: format.number(region.inventory.instances),
              clusters: format.number(region.inventory.clusters),
              cwagent: format.number(region.inventory.cwagent_series),
              extra: format.number(region.inventory.extra_series),
              metrics: format.number(region.inventory.metrics_per_poll),
            })}
          </p>
          {region.extra_metrics.length === 0 ? null : (
            <ul className="infra-steps" data-testid="infra-aws-region-extra">
              {region.extra_metrics.map((count) => {
                const entry = account.extra_metrics[count.index];
                return (
                  <li
                    key={count.index}
                    data-testid="infra-aws-region-extra-entry"
                    data-capped={String(count.found > count.polled)}
                  >
                    <span className="admin-code-word">
                      {entry === undefined ? `#${String(count.index + 1)}` : entry.stored_name}
                    </span>
                    <span className={count.found > count.polled ? 'infra-warn' : 'admin-muted'}>
                      {t('infra:aws.depth.extra.series', {
                        found: format.number(count.found),
                        polled: format.number(count.polled),
                      })}
                    </span>
                  </li>
                );
              })}
            </ul>
          )}
          {region.serverless_clusters > 0 ? (
            <p className="admin-muted">
              {t('infra:aws.health.serverless', { count: region.serverless_clusters })}
            </p>
          ) : null}
        </section>
      ))}
    </div>
  );
}

/** A connection test: overall result, the AWS account, every region's steps, what was found. */
export function AwsTestResult({
  result,
  intervalSeconds,
  limitUsd,
}: {
  readonly result: AwsAccountTestResult;
  readonly intervalSeconds: number;
  readonly limitUsd: number;
}) {
  const { t } = useTranslation(['integrations', 'infra']);
  const reasonText = useAccountReasonText();
  const format = useFormat();
  const estimate = monthlyEstimateUsd(result.inventory.metrics_per_poll, intervalSeconds);
  return (
    <div
      className="integrations-test"
      data-testid="infra-aws-test-result"
      data-ok={String(result.ok)}
    >
      <p>
        <StatusPill
          status={result.ok ? 'ok' : 'critical'}
          label={result.ok ? t('infra:aws.test.ok') : t('infra:aws.test.failed')}
        />
        {result.aws_account === null ? null : (
          <span className="admin-muted">
            {' '}
            {t('infra:aws.test.account', { account: result.aws_account })}
          </span>
        )}
      </p>
      <ul className="infra-steps">
        {result.steps.map((step, index) => (
          <li
            key={`${step.region}-${step.item}-${String(index)}`}
            data-testid="infra-aws-test-step"
            data-status={step.status}
          >
            <StatusPill
              status={step.status}
              label={`${step.region} · ${t(`infra:aws.item.${step.item}`)}`}
            />
            {step.reason === null ? null : (
              <span data-testid="infra-aws-test-reason">{reasonText(step.reason)}</span>
            )}
            {step.permission === null ? null : (
              <span className="admin-code-word">{step.permission}</span>
            )}
            {step.hint === null ? null : <span className="admin-muted">{step.hint}</span>}
            {step.detail === null ? null : (
              <span className="admin-muted">
                <SafeText value={step.detail} />
              </span>
            )}
            {Object.keys(step.found).length === 0 ? null : (
              <span className="admin-muted">
                {Object.entries(step.found)
                  .map(([key, value]) => `${key} ${format.number(value)}`)
                  .join(', ')}
              </span>
            )}
          </li>
        ))}
      </ul>
      <p data-testid="infra-aws-test-estimate" data-over={String(estimate > limitUsd)}>
        {t('infra:aws.test.found', {
          instances: format.number(result.inventory.instances),
          clusters: format.number(result.inventory.clusters),
          brokers: format.number(result.inventory.brokers),
          metrics: format.number(result.inventory.metrics_per_poll),
        })}{' '}
        <span className={estimate > limitUsd ? 'infra-bad' : undefined}>
          {t('infra:aws.cost.ofLimit', {
            estimate: usd(estimate, format),
            limit: usd(limitUsd, format),
          })}
        </span>
      </p>
      {estimate > limitUsd ? (
        <Notice tone="warn" data-testid="infra-aws-test-over">
          {t('infra:aws.cost.overHint')}
        </Notice>
      ) : null}
    </div>
  );
}

// ---------------------------------------------------------------------------------------------
// Form
// ---------------------------------------------------------------------------------------------

export interface AwsFormState extends AwsDepthState {
  readonly name: string;
  readonly enabled: boolean;
  readonly auth: AwsAuthMode;
  readonly accessKeyId: string;
  readonly secretAccessKey: string;
  readonly roleArn: string;
  readonly externalId: string;
  /** Regions separated by commas, spaces or lines. */
  readonly regions: string;
  readonly ec2: boolean;
  readonly msk: boolean;
  /** One `key=value` per line. */
  readonly tagFilters: string;
  readonly envTag: string;
  readonly teamTag: string;
  readonly nameTag: string;
  /** One MSK cluster name per line. */
  readonly flowWatch: string;
  readonly statusInterval: string;
  readonly cloudwatchInterval: string;
  readonly costLimit: string;
}

export function initialAwsForm(account: AwsAccount | null): AwsFormState {
  if (account === null) {
    return {
      name: '',
      enabled: true,
      auth: 'access_key',
      accessKeyId: '',
      secretAccessKey: '',
      roleArn: '',
      externalId: '',
      regions: '',
      ec2: true,
      msk: true,
      tagFilters: '',
      envTag: '',
      teamTag: '',
      nameTag: '',
      flowWatch: '',
      statusInterval: String(AWS_DEFAULT_STATUS_INTERVAL),
      cloudwatchInterval: String(AWS_DEFAULT_CLOUDWATCH_INTERVAL),
      costLimit: String(AWS_DEFAULT_COST_LIMIT_USD),
      ...initialDepth(null),
    };
  }
  return {
    name: String(account.name),
    enabled: account.enabled,
    auth: account.auth,
    accessKeyId: '',
    secretAccessKey: '',
    roleArn: account.role_arn === null ? '' : String(account.role_arn),
    externalId: account.external_id === null ? '' : String(account.external_id),
    regions: account.regions.join(', '),
    ec2: account.services.includes('ec2'),
    msk: account.services.includes('msk'),
    tagFilters: Object.entries(account.ec2_tag_filters)
      .map(([key, value]) => `${key}=${String(value)}`)
      .join('\n'),
    envTag: account.env_tag === null ? '' : String(account.env_tag),
    teamTag: account.team_tag === null ? '' : String(account.team_tag),
    nameTag: account.name_tag === null ? '' : String(account.name_tag),
    flowWatch: account.flow_watch_clusters.map(String).join('\n'),
    statusInterval: String(account.status_interval_seconds),
    cloudwatchInterval: String(account.cloudwatch_interval_seconds),
    costLimit: String(account.monthly_cost_limit_usd),
    ...initialDepth(account),
  };
}

function splitList(text: string): string[] {
  return text
    .split(/[\s,]+/)
    .map((v) => v.trim())
    .filter((v) => v !== '');
}

function lines(text: string): string[] {
  return text
    .split('\n')
    .map((v) => v.trim())
    .filter((v) => v !== '');
}

/** The `key=value` lines as a map (a line without `=` is a problem the form names). */
export function parseTagFilters(text: string): { map: Record<string, string>; bad: string[] } {
  const map: Record<string, string> = {};
  const bad: string[] = [];
  for (const line of lines(text)) {
    const eq = line.indexOf('=');
    if (eq <= 0) {
      bad.push(line);
    } else {
      map[line.slice(0, eq).trim()] = line.slice(eq + 1).trim();
    }
  }
  return { map, bad };
}

/** Problems of the form the browser can see before asking the server (field → i18n key). */
export function awsFormProblems(
  s: AwsFormState,
  account: AwsAccount | null,
): Partial<Record<string, string>> {
  const out: Partial<Record<string, string>> = {};
  if (s.name.trim() === '' || s.name.trim().length > 64) out.name = 'infra:aws.form.error.name';
  const regions = splitList(s.regions);
  if (regions.length === 0 || regions.length > AWS_REGIONS_MAX) {
    out.regions = 'infra:aws.form.error.regions';
  } else if (regions.some((r) => !REGION_PATTERN.test(r))) {
    out.regions = 'infra:aws.form.error.regionFormat';
  }
  if (!s.ec2 && !s.msk) out.services = 'infra:aws.form.error.services';
  if (s.auth === 'access_key') {
    const keyId = s.accessKeyId.trim();
    if (keyId === '' && account === null) {
      out.accessKeyId = 'infra:aws.form.error.accessKeyRequired';
    } else if (keyId !== '' && !ACCESS_KEY_ID_PATTERN.test(keyId)) {
      out.accessKeyId = 'infra:aws.form.error.accessKeyFormat';
    }
    const secret = s.secretAccessKey;
    if (secret === '' && (account === null || !account.secret_set)) {
      out.secretAccessKey = 'infra:aws.form.error.secretRequired';
    } else if (secret !== '' && !SECRET_ACCESS_KEY_PATTERN.test(secret)) {
      out.secretAccessKey = 'infra:aws.form.error.secretFormat';
    }
  }
  if (s.roleArn.trim() !== '' && !ROLE_ARN_PATTERN.test(s.roleArn.trim())) {
    out.roleArn = 'infra:aws.form.error.roleArn';
  }
  const idProblem = externalIdProblem(s.externalId);
  if (idProblem !== null) out.externalId = idProblem;
  if (parseTagFilters(s.tagFilters).bad.length > 0) out.tagFilters = 'infra:aws.form.error.tags';
  for (const [field, value] of [
    ['statusInterval', s.statusInterval],
    ['cloudwatchInterval', s.cloudwatchInterval],
  ] as const) {
    const n = Number(value);
    if (!Number.isInteger(n) || n < AWS_INTERVAL_MIN || n > AWS_INTERVAL_MAX) {
      out[field] = 'infra:aws.form.error.interval';
    }
  }
  const limit = Number(s.costLimit);
  if (!Number.isFinite(limit) || limit < AWS_COST_LIMIT_MIN || limit > AWS_COST_LIMIT_MAX) {
    out.costLimit = 'infra:aws.form.error.costLimit';
  }
  return { ...out, ...depthProblems(s, regions) };
}

/** The request of the form (an empty secret keeps the stored one). */
export function toAwsRequest(s: AwsFormState): AwsAccountRequest {
  const services: AwsService[] = [];
  if (s.ec2) services.push('ec2');
  if (s.msk) services.push('msk');
  const body: AwsAccountRequest = {
    name: s.name.trim(),
    enabled: s.enabled,
    auth: s.auth,
    regions: splitList(s.regions),
    services,
    ec2_tag_filters: parseTagFilters(s.tagFilters).map,
    flow_watch_clusters: lines(s.flowWatch),
    status_interval_seconds: Number(s.statusInterval),
    cloudwatch_interval_seconds: Number(s.cloudwatchInterval),
    monthly_cost_limit_usd: Number(s.costLimit),
    ...depthRequest(s),
  };
  if (s.auth === 'access_key') {
    if (s.accessKeyId.trim() !== '') body.access_key_id = s.accessKeyId.trim();
    if (s.secretAccessKey !== '') body.secret_access_key = s.secretAccessKey;
  }
  if (s.roleArn.trim() !== '') body.role_arn = s.roleArn.trim();
  if (s.externalId.trim() !== '') body.external_id = s.externalId.trim();
  if (s.envTag.trim() !== '') body.env_tag = s.envTag.trim();
  if (s.teamTag.trim() !== '') body.team_tag = s.teamTag.trim();
  if (s.nameTag.trim() !== '') body.name_tag = s.nameTag.trim();
  return body;
}

function Field({
  label,
  help,
  error,
  children,
}: {
  readonly label: string;
  readonly help?: ReactNode;
  readonly error?: string | null;
  readonly children: ReactNode;
}) {
  return (
    <label className="admin-field">
      <span className="admin-field__label">{label}</span>
      {children}
      {error ? (
        <span className="admin-error" role="alert">
          {error}
        </span>
      ) : help === undefined ? null : (
        <span className="admin-field__help">{help}</span>
      )}
    </label>
  );
}

export function AwsAccountForm({
  account,
  onClose,
  onSaved,
}: {
  readonly account: AwsAccount | null;
  readonly onClose: () => void;
  readonly onSaved: () => void;
}) {
  const { t } = useTranslation(['integrations', 'infra']);
  const format = useFormat();
  const queryClient = useQueryClient();
  const [s, setS] = useState<AwsFormState>(() => initialAwsForm(account));
  const [shown, setShown] = useState(false);
  const [regenerating, setRegenerating] = useState(false);
  const [regeneratePending, setRegeneratePending] = useState(false);
  const [regenerateError, setRegenerateError] = useState<unknown>(null);
  const [saving, setSaving] = useState(false);
  const [testingNow, setTestingNow] = useState(false);
  const [result, setResult] = useState<AwsAccountTestResult | null>(null);
  const [testedSaved, setTestedSaved] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const set = (patch: Partial<AwsFormState>): void => {
    setS((prev) => ({ ...prev, ...patch }));
  };
  const problems = awsFormProblems(s, account);
  const problem = (field: string): string | null => {
    const key = problems[field];
    if (shown && key !== undefined) {
      return t(key as never);
    }
    if (isApiError(error)) {
      const detail = error.details.find((d) => d.field === toServerField(field));
      if (detail !== undefined && error.code !== 'cost_limit') {
        const key = depthServerKey(detail.field ?? '', detail.reason);
        return key === null
          ? t('infra:aws.form.error.server', { reason: detail.reason })
          : t(key as never);
      }
    }
    return null;
  };
  const setDepth = (patch: Partial<AwsDepthState>): void => {
    setS((prev) => ({ ...prev, ...patch }));
  };
  const regions = s.regions
    .split(/[\s,]+/)
    .map((v) => v.trim())
    .filter((v) => v !== '');
  // A new external ID is saved at once from the stored values (the form's other edits stay).
  const regenerate = async (): Promise<void> => {
    if (account === null) return;
    setRegeneratePending(true);
    setRegenerateError(null);
    try {
      const stored = toAwsRequest(initialAwsForm(account));
      delete stored.external_id;
      const saved = await updateAwsAccount(account.id, {
        ...stored,
        regenerate_external_id: true,
      });
      setS((prev) => ({
        ...prev,
        externalId: saved.external_id === null ? '' : String(saved.external_id),
      }));
      setRegenerating(false);
      void queryClient.invalidateQueries({ queryKey: awsAccountKeys.all() });
    } catch (failure) {
      setRegenerateError(failure);
    } finally {
      setRegeneratePending(false);
    }
  };
  const servicesProblem = problem('services');
  const refusal = costLimitRefusal(error);
  const generalError =
    error !== null &&
    refusal === null &&
    !(isApiError(error) && error.details.some((d) => d.field !== null))
      ? error
      : null;
  const interval = Number(s.cloudwatchInterval);
  const limit = Number(s.costLimit);
  // The last test's metrics at the interval of the form: the estimate follows the field.
  const liveEstimate =
    result === null || !Number.isFinite(interval) || interval <= 0
      ? null
      : monthlyEstimateUsd(result.inventory.metrics_per_poll, interval);
  // Editing an access key connection without a new key id tests the saved connection.
  const testsSaved = account !== null && s.auth === 'access_key' && s.accessKeyId.trim() === '';

  const runTest = async (): Promise<void> => {
    setError(null);
    setResult(null);
    if (!testsSaved && Object.keys(problems).length > 0) {
      setShown(true);
      return;
    }
    setTestingNow(true);
    try {
      if (testsSaved) {
        setResult(await testSavedAwsAccount(account.id));
        setTestedSaved(true);
      } else {
        const body = toAwsRequest(s);
        setResult(
          await testAwsAccount({
            ...(account === null ? {} : { account_id: account.id }),
            name: body.name,
            auth: body.auth,
            regions: body.regions,
            services: body.services,
            ...(body.access_key_id === undefined ? {} : { access_key_id: body.access_key_id }),
            ...(body.secret_access_key === undefined
              ? {}
              : { secret_access_key: body.secret_access_key }),
            ...(body.role_arn === undefined ? {} : { role_arn: body.role_arn }),
            ...(body.external_id === undefined ? {} : { external_id: body.external_id }),
            ...(body.ec2_tag_filters === undefined
              ? {}
              : { ec2_tag_filters: body.ec2_tag_filters }),
            cloudwatch_interval_seconds: Number(s.cloudwatchInterval),
            monthly_cost_limit_usd: Number(s.costLimit),
            ...(body.period === undefined ? {} : { period: body.period }),
            ...(body.cwagent_namespace === undefined
              ? {}
              : { cwagent_namespace: body.cwagent_namespace }),
            ...(body.extra_metrics === undefined ? {} : { extra_metrics: body.extra_metrics }),
            ...(body.endpoints === undefined ? {} : { endpoints: body.endpoints }),
          }),
        );
        setTestedSaved(false);
      }
    } catch (failure) {
      setError(failure);
    } finally {
      setTestingNow(false);
    }
  };

  const save = async (): Promise<void> => {
    setShown(true);
    setError(null);
    if (Object.keys(problems).length > 0) {
      return;
    }
    setSaving(true);
    try {
      const body = toAwsRequest(s);
      if (account === null) {
        await createAwsAccount(body);
      } else {
        await updateAwsAccount(account.id, body);
      }
      setS((prev) => ({ ...prev, secretAccessKey: '' }));
      onSaved();
    } catch (failure) {
      setError(failure);
    } finally {
      setSaving(false);
    }
  };

  return (
    <Drawer
      title={
        account === null ? (
          t('infra:aws.form.createTitle')
        ) : (
          <>
            <SafeText value={account.name} /> · {t('infra:aws.form.editTitle')}
          </>
        )
      }
      onClose={onClose}
      data-testid="infra-aws-form"
      footer={
        <>
          <button
            type="button"
            className="control-button"
            disabled={testingNow || saving}
            onClick={() => {
              void runTest();
            }}
            data-testid="infra-aws-test"
          >
            {testingNow ? t('infra:common.testing') : t('infra:common.test')}
          </button>
          <button
            type="button"
            className="control-button control-button--primary"
            disabled={saving || testingNow}
            onClick={() => {
              void save();
            }}
            data-testid="infra-aws-save"
          >
            {saving ? t('infra:common.saving') : t('infra:common.save')}
          </button>
          <button type="button" className="control-button" onClick={onClose}>
            {t('infra:common.cancel')}
          </button>
        </>
      }
    >
      <div className="admin-form-grid">
        <Field label={t('infra:aws.form.name')} error={problem('name')}>
          <input
            className="admin-input"
            maxLength={64}
            value={s.name}
            onChange={(e) => {
              set({ name: e.target.value });
            }}
            data-testid="infra-aws-name"
          />
        </Field>
        <label className="admin-field--inline">
          <input
            type="checkbox"
            checked={s.enabled}
            onChange={(e) => {
              set({ enabled: e.target.checked });
            }}
            data-testid="infra-aws-enabled"
          />
          {t('infra:aws.form.enabled')}
        </label>
        <div className="admin-field" role="group" aria-label={t('infra:aws.form.auth')}>
          <span className="admin-field__label">{t('infra:aws.form.auth')}</span>
          {AWS_AUTH_MODES.map((mode) => (
            <label key={mode} className="admin-field--inline">
              <input
                type="radio"
                name="infra-aws-auth"
                checked={s.auth === mode}
                onChange={() => {
                  set({ auth: mode });
                }}
                data-testid={`infra-aws-auth-${mode}`}
              />
              {t(`infra:aws.auth.${mode}`)}
            </label>
          ))}
          <span className="admin-field__help">{t(`infra:aws.authHelp.${s.auth}`)}</span>
        </div>
        {s.auth === 'access_key' ? (
          <>
            <Field
              label={t('infra:aws.form.accessKeyId')}
              help={
                account?.access_key_id === null || account === null
                  ? t('infra:aws.form.accessKeyIdHelp')
                  : t('infra:aws.form.accessKeyIdKeep', { masked: account.access_key_id })
              }
              error={problem('accessKeyId')}
            >
              <input
                className="admin-input admin-input--mono"
                autoComplete="off"
                maxLength={20}
                value={s.accessKeyId}
                onChange={(e) => {
                  set({ accessKeyId: e.target.value.trim() });
                }}
                data-testid="infra-aws-access-key-id"
              />
            </Field>
            <Field
              label={t('infra:aws.form.secretAccessKey')}
              help={
                account?.secret_set === true
                  ? t('infra:aws.form.secretKeep')
                  : t('infra:aws.form.secretHelp')
              }
              error={problem('secretAccessKey')}
            >
              <input
                className="admin-input"
                type="password"
                autoComplete="new-password"
                maxLength={40}
                value={s.secretAccessKey}
                onChange={(e) => {
                  set({ secretAccessKey: e.target.value });
                }}
                data-testid="infra-aws-secret"
              />
            </Field>
          </>
        ) : null}
        <Field
          label={t('infra:aws.form.regions')}
          help={t('infra:aws.form.regionsHelp')}
          error={problem('regions')}
        >
          <input
            className="admin-input admin-input--mono"
            value={s.regions}
            placeholder={REGION_EXAMPLE}
            onChange={(e) => {
              set({ regions: e.target.value });
            }}
            data-testid="infra-aws-regions"
          />
        </Field>
        <div className="admin-field" role="group" aria-label={t('infra:aws.form.services')}>
          <span className="admin-field__label">{t('infra:aws.form.services')}</span>
          <label className="admin-field--inline">
            <input
              type="checkbox"
              checked={s.ec2}
              onChange={(e) => {
                set({ ec2: e.target.checked });
              }}
              data-testid="infra-aws-service-ec2"
            />
            {t('infra:aws.service.ec2')}
          </label>
          <label className="admin-field--inline">
            <input
              type="checkbox"
              checked={s.msk}
              onChange={(e) => {
                set({ msk: e.target.checked });
              }}
              data-testid="infra-aws-service-msk"
            />
            {t('infra:aws.service.msk')}
          </label>
          {servicesProblem === null ? null : (
            <span className="admin-error" role="alert">
              {servicesProblem}
            </span>
          )}
        </div>
        {s.ec2 ? (
          <>
            <Field
              label={t('infra:aws.form.tagFilters')}
              help={t('infra:aws.form.tagFiltersHelp')}
              error={problem('tagFilters')}
            >
              <textarea
                className="admin-input admin-input--mono"
                rows={3}
                value={s.tagFilters}
                placeholder={TAG_FILTER_EXAMPLE}
                onChange={(e) => {
                  set({ tagFilters: e.target.value });
                }}
                data-testid="infra-aws-tag-filters"
              />
            </Field>
            <Field label={t('infra:aws.form.envTag')} help={t('infra:aws.form.envTagHelp')}>
              <input
                className="admin-input admin-input--mono"
                maxLength={128}
                value={s.envTag}
                onChange={(e) => {
                  set({ envTag: e.target.value });
                }}
                data-testid="infra-aws-env-tag"
              />
            </Field>
            <Field label={t('infra:aws.form.teamTag')} help={t('infra:aws.form.teamTagHelp')}>
              <input
                className="admin-input admin-input--mono"
                maxLength={128}
                value={s.teamTag}
                onChange={(e) => {
                  set({ teamTag: e.target.value });
                }}
                data-testid="infra-aws-team-tag"
              />
            </Field>
            <Field label={t('infra:aws.form.nameTag')} help={t('infra:aws.form.nameTagHelp')}>
              <input
                className="admin-input admin-input--mono"
                maxLength={128}
                value={s.nameTag}
                onChange={(e) => {
                  set({ nameTag: e.target.value });
                }}
                data-testid="infra-aws-name-tag"
              />
            </Field>
          </>
        ) : null}
        {s.msk ? (
          <Field label={t('infra:aws.form.flowWatch')} help={t('infra:aws.form.flowWatchHelp')}>
            <textarea
              className="admin-input admin-input--mono"
              rows={3}
              value={s.flowWatch}
              onChange={(e) => {
                set({ flowWatch: e.target.value });
              }}
              data-testid="infra-aws-flow-watch"
            />
          </Field>
        ) : null}
        <Field
          label={t('infra:aws.form.statusInterval')}
          help={t('infra:aws.form.statusIntervalHelp')}
          error={problem('statusInterval')}
        >
          <input
            className="admin-input"
            inputMode="numeric"
            value={s.statusInterval}
            onChange={(e) => {
              set({ statusInterval: e.target.value.replace(/[^0-9]/g, '').slice(0, 4) });
            }}
            data-testid="infra-aws-status-interval"
          />
        </Field>
        <Field
          label={t('infra:aws.form.cloudwatchInterval')}
          help={t('infra:aws.form.cloudwatchIntervalHelp')}
          error={problem('cloudwatchInterval')}
        >
          <input
            className="admin-input"
            inputMode="numeric"
            value={s.cloudwatchInterval}
            onChange={(e) => {
              set({ cloudwatchInterval: e.target.value.replace(/[^0-9]/g, '').slice(0, 4) });
            }}
            data-testid="infra-aws-cloudwatch-interval"
          />
        </Field>
        <Field
          label={t('infra:aws.form.costLimit')}
          help={t('infra:aws.form.costLimitHelp')}
          error={problem('costLimit')}
        >
          <input
            className="admin-input"
            inputMode="decimal"
            value={s.costLimit}
            onChange={(e) => {
              set({ costLimit: e.target.value.replace(/[^0-9.]/g, '').slice(0, 8) });
            }}
            data-testid="infra-aws-cost-limit"
          />
        </Field>
      </div>
      <CrossAccountSection
        account={account}
        roleArn={s.roleArn}
        externalId={s.externalId}
        onRoleArn={(roleArn) => {
          set({ roleArn });
        }}
        onExternalId={(externalId) => {
          set({ externalId });
        }}
        onRegenerate={() => {
          setRegenerateError(null);
          setRegenerating(true);
        }}
        problem={problem}
      />
      <CollectionSection s={s} set={setDepth} problem={problem} intervalSeconds={interval} />
      {s.ec2 ? <CwAgentSection s={s} set={setDepth} problem={problem} /> : null}
      <ExtraMetricsSection s={s} set={setDepth} problem={problem} account={account} />
      {s.ec2 ? <TagsSection s={s} set={setDepth} problem={problem} /> : null}
      <TeamsSection s={s} set={setDepth} problem={problem} />
      <EndpointsSection s={s} set={setDepth} problem={problem} regions={regions} />
      <p
        className={liveEstimate !== null && liveEstimate > limit ? 'infra-bad' : 'admin-muted'}
        data-testid="infra-aws-estimate"
      >
        {liveEstimate === null
          ? t('infra:aws.form.estimateUnknown')
          : t('infra:aws.form.estimate', {
              estimate: usd(liveEstimate, format),
              limit: Number.isFinite(limit) ? usd(limit, format) : '-',
              metrics: format.number(result?.inventory.metrics_per_poll ?? 0),
            })}
      </p>
      {refusal === null ? null : (
        <Notice tone="error" live="assertive" data-testid="infra-aws-cost-refused">
          {refusal.estimateUsd === null || refusal.limitUsd === null
            ? t('infra:aws.form.costRefused')
            : t('infra:aws.form.costRefusedBy', {
                estimate: usd(refusal.estimateUsd, format),
                limit: usd(refusal.limitUsd, format),
              })}
        </Notice>
      )}
      {generalError === null ? null : <ErrorState error={errorInfo(generalError)} />}
      {result === null ? null : (
        <>
          {testedSaved ? (
            <p className="admin-muted" data-testid="infra-aws-tested-saved">
              {t('infra:aws.test.testedSaved')}
            </p>
          ) : null}
          <AwsTestResult
            result={result}
            intervalSeconds={
              Number.isFinite(interval) && interval > 0 ? interval : AWS_DEFAULT_CLOUDWATCH_INTERVAL
            }
            limitUsd={Number.isFinite(limit) ? limit : AWS_DEFAULT_COST_LIMIT_USD}
          />
        </>
      )}
      <ConfirmDialog
        open={regenerating}
        title={t('infra:aws.depth.role.regenerateTitle')}
        impact={t('infra:aws.depth.role.regenerateImpact')}
        okLabel={t('infra:aws.depth.role.regenerate')}
        pending={regeneratePending}
        error={regenerateError}
        onCancel={() => {
          setRegenerating(false);
        }}
        onOk={() => {
          void regenerate();
        }}
      >
        <RegenerateNotice />
      </ConfirmDialog>
    </Drawer>
  );
}

function toServerField(field: string): string {
  switch (field) {
    case 'accessKeyId':
      return 'access_key_id';
    case 'secretAccessKey':
      return 'secret_access_key';
    case 'roleArn':
      return 'role_arn';
    case 'externalId':
      return 'external_id';
    case 'tagFilters':
      return 'ec2_tag_filters';
    case 'statusInterval':
      return 'status_interval_seconds';
    case 'cloudwatchInterval':
      return 'cloudwatch_interval_seconds';
    case 'costLimit':
      return 'monthly_cost_limit_usd';
    default:
      return field;
  }
}

// SPDX-License-Identifier: Apache-2.0
//
// The ordered notification policies (docs/15 §9.9 routing, ADR-0010 C-274 (2)): order, name,
// conditions, the channels they add, continue, grouping and their own renotify interval, in
// evaluation order (the table does not sort). Operators move a policy up or down (one reorder
// request with every id), edit it in a dialog and delete it after a confirmation; viewers see the
// list only. Names, conditions and channel names are entered text (SafeText).
import { useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';

import { useRecipients } from '../../../api/alertAudience';
import {
  deletePolicy,
  reorderPolicies,
  ROUTING_LIMITS,
  routingKeys,
  type AlertPolicy,
} from '../../../api/alertRouting';
import type { AlertChannel } from '../../../api/alerts';
import { errorInfo, isApiError } from '../../../api/errors';
import { Card } from '../../../components/Card';
import { DataTable, type DataTableColumn } from '../../../components/DataTable';
import { EmptyState } from '../../../components/EmptyState';
import { ErrorState } from '../../../components/ErrorState';
import { InfoTip } from '../../../components/InfoTip';
import { LoadingState } from '../../../components/LoadingState';
import { Notice } from '../../../components/Notice';
import { RowActions } from '../../../components/RowActions';
import { SafeText } from '../../../components/SafeText';
import { AlertDialog } from '../common/AlertDialog';

import { MatcherChips } from './MatcherChips';
import { PolicyEditor } from './PolicyEditor';
import { moved } from './routingModel';

export interface PoliciesPanelProps {
  readonly policies: readonly AlertPolicy[] | undefined;
  readonly loading: boolean;
  readonly error: unknown;
  readonly onRetry: () => void;
  readonly channels: readonly AlertChannel[];
  readonly canEdit: boolean;
  /** The "new policy" request of the page header (a counter: each change opens the editor). */
  readonly editorRequest: number;
}

type EditorState = { readonly policy: AlertPolicy | null } | null;

export function PoliciesPanel({
  policies,
  loading,
  error,
  onRetry,
  channels,
  canEdit,
  editorRequest,
}: PoliciesPanelProps) {
  const { t } = useTranslation(['common', 'alerts']);
  const queryClient = useQueryClient();
  const [editor, setEditor] = useState<EditorState>(null);
  const [seenRequest, setSeenRequest] = useState(editorRequest);
  const [confirm, setConfirm] = useState<AlertPolicy | null>(null);
  const [actionError, setActionError] = useState<unknown>(null);
  const [busy, setBusy] = useState(false);
  const [toolbar, setToolbar] = useState<HTMLElement | null>(null);
  if (editorRequest !== seenRequest) {
    setSeenRequest(editorRequest);
    setEditor({ policy: null });
  }

  const list = policies ?? [];
  const channelName = new Map(channels.map((channel) => [channel.channel_id, channel.name]));
  const recipients = useRecipients();
  const teamName = new Map((recipients.data?.teams ?? []).map((team) => [team.team_id, team.name]));
  const userName = new Map((recipients.data?.users ?? []).map((user) => [user.id, user.name]));
  const refresh = (): void => {
    void queryClient.invalidateQueries({ queryKey: routingKeys.all() });
  };

  const move = async (index: number, delta: -1 | 1): Promise<void> => {
    setBusy(true);
    setActionError(null);
    try {
      const order = moved(
        list.map((p) => p.policy_id),
        index,
        delta,
      );
      const next = await reorderPolicies(order);
      queryClient.setQueryData(routingKeys.policies(), next);
    } catch (caught) {
      setActionError(caught);
    } finally {
      setBusy(false);
      refresh();
    }
  };

  const remove = async (): Promise<void> => {
    if (confirm === null) {
      return;
    }
    setBusy(true);
    setActionError(null);
    try {
      await deletePolicy(confirm.policy_id);
      setConfirm(null);
    } catch (caught) {
      setActionError(caught);
    } finally {
      setBusy(false);
      refresh();
    }
  };

  const columns: DataTableColumn<AlertPolicy>[] = [
    {
      id: 'order',
      header: t('alerts:routing.policies.column.order'),
      value: (row) => row.position + 1,
      width: canEdit ? 104 : 64,
      sortable: false,
      hideable: false,
      render: (row) => {
        const index = list.indexOf(row);
        return (
          <span className="routing-order" data-testid="routing-policy-position">
            <span className="routing-order__number">{row.position + 1}</span>
            {canEdit ? (
              <>
                <button
                  type="button"
                  className="control-button control-button--dense routing-order__move"
                  aria-label={`${t('alerts:routing.policies.action.moveUp')} ${String(row.position + 1)}`}
                  disabled={busy || index <= 0}
                  data-testid="routing-policy-up"
                  onClick={() => {
                    void move(index, -1);
                  }}
                >
                  ↑
                </button>
                <button
                  type="button"
                  className="control-button control-button--dense routing-order__move"
                  aria-label={`${t('alerts:routing.policies.action.moveDown')} ${String(row.position + 1)}`}
                  disabled={busy || index >= list.length - 1}
                  data-testid="routing-policy-down"
                  onClick={() => {
                    void move(index, 1);
                  }}
                >
                  ↓
                </button>
              </>
            ) : null}
          </span>
        );
      },
    },
    {
      id: 'name',
      header: t('alerts:routing.policies.column.name'),
      value: (row) => row.name,
      width: 160,
      grow: 1,
      sortable: false,
      render: (row) => (
        <span className="routing-name">
          <SafeText
            value={row.name}
            className="routing-name__text"
            data-testid="routing-policy-name-cell"
          />
          {row.enabled ? null : (
            <span className="routing-pill" data-testid="routing-policy-disabled">
              {t('alerts:routing.policies.disabled')}
            </span>
          )}
        </span>
      ),
    },
    {
      id: 'matchers',
      header: t('alerts:routing.policies.column.matchers'),
      value: (row) => row.matchers.length,
      width: 200,
      grow: 2,
      sortable: false,
      render: (row) => <MatcherChips matchers={row.matchers} />,
    },
    {
      id: 'channels',
      header: t('alerts:routing.policies.column.channels'),
      value: (row) => row.channels.length,
      width: 150,
      grow: 1,
      sortable: false,
      render: (row) =>
        row.channels.length === 0 && row.teams.length === 0 && row.users.length === 0 ? (
          <span className="alerts-muted">{t('alerts:routing.policies.noTargets')}</span>
        ) : (
          <span className="routing-chips routing-chips--list">
            {row.channels.map((id) => {
              const name = channelName.get(id);
              return name === undefined ? (
                <span key={id} className="alerts-muted">
                  {t('alerts:routing.policies.missingChannel')}
                </span>
              ) : (
                <SafeText key={id} value={name} />
              );
            })}
            {row.teams.map((id) => {
              const name = teamName.get(id);
              return (
                <span key={id} data-testid="routing-policy-row-team" data-team-id={id}>
                  <span className="alerts-muted">{t('alerts:routing.policies.teamPrefix')} </span>
                  {name === undefined ? (
                    <span className="alerts-muted">{t('alerts:routing.editor.teamGone')}</span>
                  ) : (
                    <SafeText value={name} />
                  )}
                </span>
              );
            })}
            {row.users.map((id) => {
              const name = userName.get(id);
              return (
                <span key={id} data-testid="routing-policy-row-user" data-user-id={id}>
                  <span className="alerts-muted">{t('alerts:routing.policies.userPrefix')} </span>
                  {name === undefined ? (
                    <span className="alerts-muted">{t('alerts:routing.editor.userGone')}</span>
                  ) : (
                    <SafeText value={name} />
                  )}
                </span>
              );
            })}
          </span>
        ),
    },
    {
      id: 'continue',
      header: t('alerts:routing.policies.column.continue'),
      value: (row) => (row.continue ? 1 : 0),
      width: 88,
      sortable: false,
      render: (row) =>
        row.continue ? (
          <span data-testid="routing-policy-continues">
            {t('alerts:routing.policies.continueYes')}
          </span>
        ) : (
          <span className="alerts-muted">{t('alerts:routing.policies.continueNo')}</span>
        ),
    },
    {
      id: 'group_by',
      header: t('alerts:routing.policies.column.groupBy'),
      value: (row) => (row.group_by === null ? null : row.group_by.join(', ')),
      width: 130,
      sortable: false,
      render: (row) =>
        row.group_by === null ? (
          <span className="alerts-muted">{t('alerts:routing.policies.groupByDefault')}</span>
        ) : (
          <span className="alerts-mono">{row.group_by.join(', ')}</span>
        ),
    },
    {
      id: 'renotify',
      header: t('alerts:routing.policies.column.renotify'),
      value: (row) => row.renotify_interval,
      width: 110,
      sortable: false,
      render: (row) =>
        row.renotify_interval === null ? (
          <span className="alerts-muted">{t('alerts:routing.policies.renotifyRule')}</span>
        ) : row.renotify_interval === '0s' || row.renotify_interval === '0' ? (
          <span>{t('alerts:routing.policies.renotifyNever')}</span>
        ) : (
          <span className="alerts-mono">{row.renotify_interval}</span>
        ),
    },
  ];
  if (canEdit) {
    columns.push({
      id: 'actions',
      header: t('alerts:routing.policies.column.actions'),
      value: () => null,
      width: 104,
      hideable: false,
      sortable: false,
      render: (row) => (
        <RowActions
          label={t('alerts:routing.policies.action.more')}
          primary={{
            label: t('alerts:routing.policies.action.edit'),
            onClick: () => {
              setEditor({ policy: row });
            },
            'data-testid': 'routing-policy-edit',
          }}
          items={[
            {
              label: t('alerts:routing.policies.action.delete'),
              danger: true,
              onClick: () => {
                setActionError(null);
                setConfirm(row);
              },
              'data-testid': 'routing-policy-delete',
            },
          ]}
        />
      ),
    });
  }

  const reorderConflict = isApiError(actionError) && actionError.status === 409;

  return (
    <>
      <Card
        id="routing-policies"
        title={t('alerts:routing.policies.caption')}
        // One readable line and the whole explanation behind the (i) (audit S-03: the long
        // sentence was cut by the one-line card description).
        description={
          <>
            {t('alerts:routing.policies.helpShort')}{' '}
            <InfoTip label={t('alerts:routing.more')}>{t('alerts:routing.policies.help')}</InfoTip>
          </>
        }
        flush
        actions={
          <span className="alerts-card-toolbar">
            <span className="alerts-muted" data-testid="routing-policy-count">
              {t('alerts:routing.policies.count', {
                count: list.length,
                max: ROUTING_LIMITS.policies,
              })}
            </span>
            <span ref={setToolbar} />
          </span>
        }
        data-testid="routing-policies"
      >
        {reorderConflict ? (
          <Notice tone="warn" live="polite" data-testid="routing-reorder-conflict">
            {t('alerts:routing.policies.reorderConflict')}
          </Notice>
        ) : actionError !== null && confirm === null ? (
          <ErrorState compact error={errorInfo(actionError)} data-testid="routing-policy-error" />
        ) : null}
        {loading ? (
          <LoadingState variant="table" data-testid="routing-policies-loading" />
        ) : error !== null ? (
          <ErrorState
            error={errorInfo(error)}
            onRetry={onRetry}
            data-testid="routing-policies-error"
          />
        ) : list.length === 0 ? (
          <EmptyState
            title={t('alerts:routing.policies.empty.title')}
            description={
              canEdit
                ? t('alerts:routing.policies.empty.description')
                : t('alerts:routing.policies.empty.descriptionReadOnly')
            }
            actions={
              canEdit
                ? [
                    {
                      label: t('alerts:routing.policies.action.new'),
                      primary: true,
                      onClick: () => {
                        setEditor({ policy: null });
                      },
                      'data-testid': 'routing-policy-new-empty',
                    },
                  ]
                : []
            }
            data-testid="routing-policies-empty"
          />
        ) : (
          <DataTable
            tableId="alert-routing-policies"
            caption={t('alerts:routing.policies.caption')}
            columns={columns}
            rows={list}
            rowKey={(row) => row.policy_id}
            dataComplete
            toolbarTarget={toolbar}
            // The card header already says "4 of 100 policies" (audit S-03: one count).
            showRowCount={false}
            rowAttributes={(row) => ({
              'data-policy-id': row.policy_id,
              'data-position': String(row.position),
              'data-enabled': row.enabled ? 'true' : 'false',
            })}
          />
        )}
      </Card>
      {editor === null ? null : (
        <PolicyEditor
          policy={editor.policy}
          channels={channels}
          onClose={() => {
            setEditor(null);
          }}
          onSaved={() => {
            setEditor(null);
            refresh();
          }}
        />
      )}
      <AlertDialog
        open={confirm !== null}
        size="narrow"
        title={t('alerts:routing.policies.confirmDelete.title')}
        onClose={() => {
          setConfirm(null);
        }}
        data-testid="routing-policy-confirm"
        footer={
          <>
            <button
              type="button"
              className="control-button"
              onClick={() => {
                setConfirm(null);
              }}
            >
              {t('alerts:common.cancel')}
            </button>
            <button
              type="button"
              className="control-button control-button--primary"
              disabled={busy}
              onClick={() => {
                void remove();
              }}
              data-testid="routing-policy-confirm-ok"
            >
              {t('alerts:routing.policies.confirmDelete.delete')}
            </button>
          </>
        }
      >
        {confirm === null ? null : (
          <>
            <p className="alerts-dialog__subject">
              <SafeText value={confirm.name} maxLines={2} />
            </p>
            <p className="alerts-field__help">{t('alerts:routing.policies.confirmDelete.help')}</p>
            {actionError === null ? null : <ErrorState compact error={errorInfo(actionError)} />}
          </>
        )}
      </AlertDialog>
    </>
  );
}

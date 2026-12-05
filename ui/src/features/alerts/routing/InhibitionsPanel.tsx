// SPDX-License-Identifier: Apache-2.0
//
// The inhibition rules (docs/15 §9.9 routing, ADR-0010 C-274 (3)): name, source conditions, target
// conditions and the labels both alerts share. Operators add the recommended rule in one step
// (instance DOWN holds the other alerts of the same app, env and instance), create, edit and
// delete; viewers see the list only. Names and conditions are entered text (SafeText).
import { useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';

import {
  createInhibition,
  deleteInhibition,
  ROUTING_LIMITS,
  routingKeys,
  type AlertInhibition,
} from '../../../api/alertRouting';
import { errorInfo } from '../../../api/errors';
import { Card } from '../../../components/Card';
import { DataTable, type DataTableColumn } from '../../../components/DataTable';
import { EmptyState } from '../../../components/EmptyState';
import { ErrorState } from '../../../components/ErrorState';
import { InfoTip } from '../../../components/InfoTip';
import { LoadingState } from '../../../components/LoadingState';
import { RowActions } from '../../../components/RowActions';
import { SafeText } from '../../../components/SafeText';
import { AlertDialog } from '../common/AlertDialog';

import { InhibitionEditor } from './InhibitionEditor';
import { MatcherChips } from './MatcherChips';
import { hasRecommended, isLimit, recommendedInhibition } from './routingModel';

export interface InhibitionsPanelProps {
  readonly rules: readonly AlertInhibition[] | undefined;
  readonly loading: boolean;
  readonly error: unknown;
  readonly onRetry: () => void;
  readonly canEdit: boolean;
  /** The "new rule" request of the page header (a counter: each change opens the editor). */
  readonly editorRequest: number;
}

type EditorState = { readonly rule: AlertInhibition | null } | null;

export function InhibitionsPanel({
  rules,
  loading,
  error,
  onRetry,
  canEdit,
  editorRequest,
}: InhibitionsPanelProps) {
  const { t } = useTranslation(['common', 'alerts']);
  const queryClient = useQueryClient();
  const [editor, setEditor] = useState<EditorState>(null);
  const [seenRequest, setSeenRequest] = useState(editorRequest);
  const [confirm, setConfirm] = useState<AlertInhibition | null>(null);
  const [actionError, setActionError] = useState<unknown>(null);
  const [busy, setBusy] = useState(false);
  const [toolbar, setToolbar] = useState<HTMLElement | null>(null);
  if (editorRequest !== seenRequest) {
    setSeenRequest(editorRequest);
    setEditor({ rule: null });
  }

  const list = rules ?? [];
  const recommendedExists = hasRecommended(list);
  const refresh = (): void => {
    void queryClient.invalidateQueries({ queryKey: routingKeys.all() });
  };

  const addRecommended = async (): Promise<void> => {
    setBusy(true);
    setActionError(null);
    try {
      await createInhibition(
        recommendedInhibition(t('alerts:routing.inhibitions.recommendedName')),
      );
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
      await deleteInhibition(confirm.inhibition_id);
      setConfirm(null);
    } catch (caught) {
      setActionError(caught);
    } finally {
      setBusy(false);
      refresh();
    }
  };

  const columns: DataTableColumn<AlertInhibition>[] = [
    {
      id: 'name',
      header: t('alerts:routing.inhibitions.column.name'),
      value: (row) => row.name,
      width: 200,
      grow: 1,
      render: (row) => (
        <span className="routing-name">
          <SafeText
            value={row.name}
            className="routing-name__text"
            data-testid="routing-inhibition-name-cell"
          />
          {row.enabled ? null : (
            <span className="routing-pill" data-testid="routing-inhibition-disabled">
              {t('alerts:routing.policies.disabled')}
            </span>
          )}
        </span>
      ),
    },
    {
      id: 'source',
      header: t('alerts:routing.inhibitions.column.source'),
      value: (row) => row.source.length,
      width: 200,
      grow: 1,
      sortable: false,
      render: (row) => (
        <MatcherChips matchers={row.source} data-testid="routing-inhibition-source" />
      ),
    },
    {
      id: 'target',
      header: t('alerts:routing.inhibitions.column.target'),
      value: (row) => row.target.length,
      width: 200,
      grow: 1,
      sortable: false,
      render: (row) => (
        <MatcherChips matchers={row.target} data-testid="routing-inhibition-target" />
      ),
    },
    {
      id: 'equal',
      header: t('alerts:routing.inhibitions.column.equal'),
      value: (row) => row.equal.join(', '),
      width: 160,
      render: (row) =>
        row.equal.length === 0 ? (
          <span className="alerts-muted">—</span>
        ) : (
          <span className="alerts-mono">{row.equal.join(', ')}</span>
        ),
    },
  ];
  if (canEdit) {
    columns.push({
      id: 'actions',
      header: t('alerts:routing.inhibitions.column.actions'),
      value: () => null,
      width: 112,
      hideable: false,
      sortable: false,
      render: (row) => (
        <RowActions
          label={t('alerts:routing.inhibitions.action.more')}
          primary={{
            label: t('alerts:routing.inhibitions.action.edit'),
            onClick: () => {
              setEditor({ rule: row });
            },
            'data-testid': 'routing-inhibition-edit',
          }}
          items={[
            {
              label: t('alerts:routing.inhibitions.action.delete'),
              danger: true,
              onClick: () => {
                setActionError(null);
                setConfirm(row);
              },
              'data-testid': 'routing-inhibition-delete',
            },
          ]}
        />
      ),
    });
  }

  const recommendButton = canEdit ? (
    <span className="routing-recommended">
      <button
        type="button"
        className="control-button control-button--dense"
        disabled={busy || recommendedExists || list.length >= ROUTING_LIMITS.inhibitions}
        title={recommendedExists ? t('alerts:routing.inhibitions.recommendedExists') : undefined}
        onClick={() => {
          void addRecommended();
        }}
        data-testid="routing-inhibition-recommended"
      >
        {t('alerts:routing.inhibitions.action.recommended')}
      </button>
      <InfoTip>{t('alerts:routing.inhibitions.recommendedHelp')}</InfoTip>
    </span>
  ) : null;

  return (
    <>
      <Card
        id="routing-inhibitions"
        title={t('alerts:routing.inhibitions.caption')}
        // One readable line and the whole explanation behind the (i) (audit S-03: the long
        // sentence was cut by the one-line card description).
        description={
          <>
            {t('alerts:routing.inhibitions.helpShort')}{' '}
            <InfoTip label={t('alerts:routing.more')}>
              {t('alerts:routing.inhibitions.help')}
            </InfoTip>
          </>
        }
        flush
        actions={
          <span className="alerts-card-toolbar">
            <span className="alerts-muted" data-testid="routing-inhibition-count">
              {t('alerts:routing.inhibitions.count', {
                count: list.length,
                max: ROUTING_LIMITS.inhibitions,
              })}
            </span>
            {recommendButton}
            <span ref={setToolbar} />
          </span>
        }
        data-testid="routing-inhibitions"
      >
        {actionError !== null && confirm === null ? (
          isLimit(actionError) ? (
            <p className="alerts-field__error" role="alert" data-testid="routing-inhibition-limit">
              {t('alerts:routing.errors.limit')}
            </p>
          ) : (
            <ErrorState
              compact
              error={errorInfo(actionError)}
              data-testid="routing-inhibition-error"
            />
          )
        ) : null}
        {loading ? (
          <LoadingState variant="table" data-testid="routing-inhibitions-loading" />
        ) : error !== null ? (
          <ErrorState
            error={errorInfo(error)}
            onRetry={onRetry}
            data-testid="routing-inhibitions-error"
          />
        ) : list.length === 0 ? (
          <EmptyState
            title={t('alerts:routing.inhibitions.empty.title')}
            description={
              canEdit
                ? t('alerts:routing.inhibitions.empty.description')
                : t('alerts:routing.inhibitions.empty.descriptionReadOnly')
            }
            actions={
              canEdit
                ? [
                    {
                      label: t('alerts:routing.inhibitions.action.recommended'),
                      primary: true,
                      onClick: () => {
                        void addRecommended();
                      },
                      'data-testid': 'routing-inhibition-recommended-empty',
                    },
                    {
                      label: t('alerts:routing.inhibitions.action.new'),
                      onClick: () => {
                        setEditor({ rule: null });
                      },
                      'data-testid': 'routing-inhibition-new-empty',
                    },
                  ]
                : []
            }
            data-testid="routing-inhibitions-empty"
          />
        ) : (
          <DataTable
            tableId="alert-routing-inhibitions"
            caption={t('alerts:routing.inhibitions.caption')}
            columns={columns}
            rows={list}
            rowKey={(row) => row.inhibition_id}
            dataComplete
            toolbarTarget={toolbar}
            // The card header already says "4 of 100 policies" (audit S-03: one count).
            showRowCount={false}
            rowAttributes={(row) => ({
              'data-inhibition-id': row.inhibition_id,
              'data-enabled': row.enabled ? 'true' : 'false',
            })}
          />
        )}
      </Card>
      {editor === null ? null : (
        <InhibitionEditor
          rule={editor.rule}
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
        title={t('alerts:routing.inhibitions.confirmDelete.title')}
        onClose={() => {
          setConfirm(null);
        }}
        data-testid="routing-inhibition-confirm"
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
              data-testid="routing-inhibition-confirm-ok"
            >
              {t('alerts:routing.inhibitions.confirmDelete.delete')}
            </button>
          </>
        }
      >
        {confirm === null ? null : (
          <>
            <p className="alerts-dialog__subject">
              <SafeText value={confirm.name} maxLines={2} />
            </p>
            <p className="alerts-field__help">
              {t('alerts:routing.inhibitions.confirmDelete.help')}
            </p>
            {actionError === null ? null : <ErrorState compact error={errorInfo(actionError)} />}
          </>
        )}
      </AlertDialog>
    </>
  );
}

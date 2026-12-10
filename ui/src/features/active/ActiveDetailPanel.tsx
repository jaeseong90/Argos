// SPDX-License-Identifier: Apache-2.0
//
// The opened row of a running transaction (docs/15 §9.6 "행 펼침", JENNIFER P0 (5), ADR-0011
// C-319): `GET /apps/{appId}/active/{txId}` once, the normalized SQL of a running SQL or fetch as
// a code block, its bind values with the mode badge (masked, partial, full, masked by role) and,
// when the instance sends full values and the user lacks pii.view, "permission needed" instead of
// values (step_detail_restricted). Bind values exist only here, never in the list or the push.
// [Profile so far] runs the active_profile command (operator and above; viewers see it disabled
// with the reason) and opens its modal. Collected strings render through SafeText or CodeBlock.
import { useState } from 'react';
import { useTranslation } from 'react-i18next';

import { useActiveDetail, type ActiveItem } from '../../api/active';
import { errorInfo } from '../../api/errors';
import { CodeBlock } from '../../components/CodeBlock';
import { ErrorState } from '../../components/ErrorState';
import { Hint } from '../../components/Hint';
import { LoadingState } from '../../components/LoadingState';
import { SafeText } from '../../components/SafeText';
import { useFormat } from '../../i18n/format';
import { useCan } from '../../state/permissions';
import { useCommandRun } from '../instances/commands/useCommands';

import { ActiveDbSessions } from './ActiveDbSessions';
import { ActiveProfileModal } from './ActiveProfileModal';
import { activeState } from './labels';

/** The bind parameter modes of docs/14 §4.6 and their label keys. */
const MODE_KEYS = {
  masked: 'active:detail.mode.masked',
  partial: 'active:detail.mode.partial',
  full: 'active:detail.mode.full',
  masked_by_role: 'active:detail.mode.maskedByRole',
} as const;

export interface ActiveDetailPanelProps {
  readonly appId: number;
  readonly item: ActiveItem;
  /** False when the transaction is no longer in the latest snapshot. */
  readonly running: boolean;
}

export function ActiveDetailPanel({ appId, item, running }: ActiveDetailPanelProps) {
  const { t } = useTranslation(['common', 'active']);
  const format = useFormat();
  const detail = useActiveDetail(appId, item.tx_id, item.instance_id);
  const canProfile = useCan('commands.active-profile');
  const runner = useCommandRun(item.instance_id);
  const [profileOpen, setProfileOpen] = useState(false);
  const state = activeState(item.state);
  const sqlRow = state === 'SQL' || state === 'FETCH';

  const runProfile = (): void => {
    setProfileOpen(true);
    void runner.run('active_profile', { tx_id: item.tx_id });
  };

  let body;
  if (detail.isPending) {
    body = <LoadingState variant="block" slowHint="wait" />;
  } else if (detail.isError) {
    const info = errorInfo(detail.error);
    body =
      info.status === 404 ? (
        <p className="active-muted" data-testid="active-detail-gone">
          {t('active:detail.gone')}
        </p>
      ) : (
        <ErrorState
          compact
          error={info}
          onRetry={() => {
            void detail.refetch();
          }}
        />
      );
  } else {
    const d = detail.data.data;
    const mode = d.params_mode ?? null;
    const modeKey =
      mode !== null && mode in MODE_KEYS ? MODE_KEYS[mode as keyof typeof MODE_KEYS] : null;
    body = (
      <div className="active-detail__content">
        {d.step_elapsed_ms == null ? null : (
          <p className="active-muted" data-testid="active-detail-step">
            {t('active:detail.stepFor', { duration: format.duration(d.step_elapsed_ms) })}
          </p>
        )}
        {d.http_detail == null ? null : (
          <SafeText value={d.http_detail} mono data-testid="active-detail-http" />
        )}
        {sqlRow && d.sql_text != null ? (
          <CodeBlock
            value={d.sql_text}
            language="sql"
            label={t('active:detail.sql')}
            data-testid="active-detail-sql"
          />
        ) : null}
        {sqlRow ? (
          <ActiveDbSessions appId={appId} txId={item.tx_id} instanceId={item.instance_id} />
        ) : null}
        {sqlRow ? (
          <div
            className="active-detail__binds"
            data-testid="active-detail-binds"
            data-mode={mode ?? 'none'}
          >
            <span className="active-detail__label">{t('active:detail.binds')}</span>
            {modeKey === null ? null : (
              <span className="cmd-badge" data-testid="active-detail-mode">
                {t(modeKey)}
              </span>
            )}
            {d.step_detail_restricted ? (
              <span className="cmd-notice" data-testid="active-detail-restricted">
                {t('active:detail.restricted')}
              </span>
            ) : d.binds != null && d.binds.length > 0 ? (
              <ol className="active-detail__bind-list">
                {d.binds.map((bind, index) => (
                  <li key={String(index)}>
                    <SafeText
                      value={bind}
                      mono
                      data-testid={`active-detail-bind-${String(index)}`}
                    />
                  </li>
                ))}
              </ol>
            ) : (
              <span className="active-muted" data-testid="active-detail-no-binds">
                {mode === 'masked' ? t('active:detail.maskedMode') : t('active:detail.noBinds')}
              </span>
            )}
          </div>
        ) : null}
      </div>
    );
  }

  const reason = t('active:actions.operatorRequired');
  return (
    <section
      className="active-detail"
      aria-label={t('active:detail.title')}
      data-testid="active-detail"
      data-tx-id={item.tx_id}
    >
      {body}
      <div className="active-detail__actions">
        {canProfile ? (
          <button
            type="button"
            className="control-button"
            disabled={!running || runner.requesting}
            title={t('active:detail.profileHint')}
            onClick={runProfile}
            data-testid="active-action-profile"
          >
            {t('active:detail.profile')}
          </button>
        ) : (
          <Hint title={reason}>
            <button
              type="button"
              className="control-button active-actions__unavailable"
              aria-disabled="true"
              data-reason={reason}
              onClick={(event) => {
                event.preventDefault();
              }}
              data-testid="active-action-profile"
            >
              {t('active:detail.profile')}
            </button>
          </Hint>
        )}
      </div>
      {profileOpen ? (
        <ActiveProfileModal
          appId={appId}
          txId={item.tx_id}
          commandId={runner.commandId}
          requestError={runner.requestError}
          requesting={runner.requesting}
          onRefetch={() => {
            void runner.run('active_profile', { tx_id: item.tx_id });
          }}
          onClose={() => {
            setProfileOpen(false);
            runner.reset();
          }}
        />
      ) : null}
    </section>
  );
}

// SPDX-License-Identifier: Apache-2.0
//
// Administration › Network devices › Alert rules (docs/24 §10, §12.7): the recommended network
// alert templates (device down, SNMP not responding, critical link down, flaps, utilisation, errors,
// CPU, memory, hardware, BGP, collection) with whether each exists already, and one action that
// creates the missing recommended rules. Existing rules are never changed.
import { useMutation, useQueryClient } from '@tanstack/react-query';
import type { TFunction } from 'i18next';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { errorInfo } from '../../../api/errors';
import {
  applyRecommendedRules,
  getRecommendedRules,
  networkKeys,
  useNetworkAdminRead,
  type NetworkRecommendedRules,
} from '../../../api/network';
import { Card } from '../../../components/Card';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { Notice } from '../../../components/Notice';

/** The template name by key (docs/24 §10); the server's English name for a key this build does not know. */
export function templateName(
  t: TFunction<['common', 'network']>,
  key: string,
  name: string,
): string {
  return t(`network:rules.template.${key}` as never, { defaultValue: name });
}

export function RulesAdmin() {
  const { t } = useTranslation(['common', 'network']);
  const client = useQueryClient();
  const rules = useNetworkAdminRead<NetworkRecommendedRules>('recommended', '', (signal) =>
    getRecommendedRules(signal),
  );
  const apply = useMutation({
    mutationFn: () => applyRecommendedRules(),
    onSuccess: () => {
      void client.invalidateQueries({ queryKey: networkKeys.admin('recommended') });
    },
  });
  const data = rules.data?.data;
  return (
    <Card
      title={t('network:rules.recommended')}
      description={t('network:rules.recommendedHint')}
      actions={
        <button
          type="button"
          className="control-button control-button--primary"
          disabled={apply.isPending || data === undefined || data.missing === 0}
          onClick={() => {
            apply.mutate();
          }}
          data-testid="ndm-rules-apply"
        >
          {t('network:rules.apply', { count: data?.missing ?? 0 })}
        </button>
      }
      data-testid="ndm-admin-rules"
    >
      {data === undefined ? (
        rules.isPending ? (
          <LoadingState variant="block" slowHint="wait" />
        ) : (
          <ErrorState
            error={errorInfo(rules.error)}
            onRetry={() => {
              void rules.refetch();
            }}
          />
        )
      ) : (
        <div className="ndm-form">
          {apply.isSuccess && (
            <Notice tone="success" live="polite" data-testid="ndm-rules-applied">
              {t('network:rules.applied', {
                created: apply.data.data.created.length,
                skipped: apply.data.data.skipped.length,
              })}
            </Notice>
          )}
          {apply.isError && <ErrorState error={errorInfo(apply.error)} compact />}
          <table className="ndm-simple-table" data-testid="ndm-rules-table">
            <caption className="visually-hidden">{t('network:rules.recommended')}</caption>
            <thead>
              <tr>
                <th scope="col">{t('network:rules.col.name')}</th>
                <th scope="col">{t('network:rules.col.recommended')}</th>
                <th scope="col">{t('network:rules.col.state')}</th>
              </tr>
            </thead>
            <tbody>
              {data.templates.map((template) => (
                <tr
                  key={template.key}
                  data-key={template.key}
                  data-created={template.created ? 'true' : 'false'}
                >
                  <td>{templateName(t, template.key, template.name)}</td>
                  <td>{template.recommended ? t('network:common.yes') : t('network:common.no')}</td>
                  <td>
                    {template.created ? (
                      <span className="pill">{t('network:rules.exists')}</span>
                    ) : (
                      <span className="ndm-muted">{t('network:rules.missing')}</span>
                    )}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
          <p className="ndm-muted">
            {t('network:rules.devices', { count: data.devices })}{' '}
            <Link to="/alerts/rules">{t('network:rules.openRules')}</Link>
          </p>
        </div>
      )}
    </Card>
  );
}

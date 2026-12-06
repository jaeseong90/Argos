// SPDX-License-Identifier: Apache-2.0
//
// The SLO of an alert rule with the target type `slo` (docs/15 §9.9, ADR-0010 C-285 (9)): a select
// of the chosen application's SLOs (status and target in the option), the window rule of the
// metric (slo_burn_rate: 1h, 6h or 24h with their short windows; slo_budget_remaining: the SLO
// window) and the highest possible burn rate of the chosen SLO (a threshold above it is refused by
// the server). Imported by the rule editor; its texts are in the `slos` namespace.
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { useSlos } from '../../api/slos';
import { SafeText } from '../../components/SafeText';
import { Select, type SelectOption } from '../../components/Select';

import { formatBurn, formatTarget } from './model';

import './slos.css';

export interface SloPickerProps {
  /** The rule's application; null shows a hint instead of the select. */
  readonly appId: number | null;
  /** The chosen SLO id (decimal text), or empty. */
  readonly value: string;
  readonly onChange: (sloId: string) => void;
  /** The rule's metric (the hint under the select). */
  readonly metric: string;
  readonly disabled?: boolean;
  readonly id?: string;
}

export function SloPicker({
  appId,
  value,
  onChange,
  metric,
  disabled = false,
  id,
}: SloPickerProps) {
  const { t, i18n } = useTranslation(['common', 'slos']);
  const locale = i18n.resolvedLanguage ?? 'en';
  const list = useSlos({ app: appId ?? undefined }, appId !== null && !disabled);
  const slos = useMemo(() => list.data?.data ?? [], [list.data]);
  const options: SelectOption<string>[] = useMemo(
    () =>
      slos.map((slo) => ({
        value: String(slo.id),
        label: (
          <span>
            <SafeText value={slo.name} peek={false} />{' '}
            <span className="slo-muted">
              {formatTarget(slo.target_percent, locale)} · {t(`slos:state.${slo.status.state}`)}
            </span>
          </span>
        ),
        search: slo.name.toLowerCase(),
      })),
    [slos, locale, t],
  );
  const chosen = slos.find((slo) => String(slo.id) === value) ?? null;
  if (disabled) {
    return null;
  }
  if (appId === null) {
    return <p className="slo-muted">{t('slos:picker.chooseApp')}</p>;
  }
  return (
    <div className="slo-picker" data-testid="slo-picker">
      {list.isPending ? (
        <p className="slo-muted">{t('slos:picker.loading')}</p>
      ) : slos.length === 0 ? (
        <p className="slo-muted" data-testid="slo-picker-none">
          {t('slos:picker.none')}{' '}
          <Link to={`/slos?app=${String(appId)}`}>{t('slos:picker.create')}</Link>
        </p>
      ) : (
        <Select
          id={id}
          ariaLabel={t('slos:picker.label')}
          value={value === '' ? null : value}
          options={options}
          placeholder={t('slos:picker.placeholder')}
          searchable
          width="block"
          onChange={onChange}
          data-testid="slo-picker-select"
        />
      )}
      <p className="slo-field__help" data-testid="slo-picker-help">
        {metric === 'slo_budget_remaining'
          ? t('slos:picker.budgetHelp')
          : t('slos:picker.burnHelp', {
              max: chosen === null ? '—' : (formatBurn(chosen.max_burn_rate, locale) ?? '—'),
            })}
      </p>
    </div>
  );
}

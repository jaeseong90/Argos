// SPDX-License-Identifier: Apache-2.0
//
// The escalation steps editor of a notification policy and of a team's notification settings
// (ADR-0010 C-285 (3)): per step the delay in minutes, whether warn alerts escalate too, and its
// channels, teams and users (chip pickers). An acknowledgement, a recovery and a maintenance window
// stop the clock; taking the acknowledgement back and its expiry restart it (the help text says
// so). Names are entered strings (SafeText inside the pickers).
import { useTranslation } from 'react-i18next';

import { ChipPicker, type ChipOption } from './ChipPicker';
import { ESCALATION_LIMITS, nextRow, type EscalationError, type EscalationRow } from './escalation';

const KNOWN_ERRORS: readonly EscalationError[] = ['outOfRange', 'notAscending', 'tooMany'];

export interface EscalationStepsFieldProps {
  readonly rows: readonly EscalationRow[];
  readonly maxSteps: number;
  readonly channels: readonly ChipOption<string>[];
  readonly teams: readonly ChipOption<string>[];
  readonly users: readonly ChipOption<string>[];
  /** Errors by field (`escalation[1].after_minutes`), the client's or the server's reason. */
  readonly errors: Readonly<Record<string, string>>;
  readonly onChange: (rows: EscalationRow[]) => void;
  readonly disabled?: boolean;
}

export function EscalationStepsField({
  rows,
  maxSteps,
  channels,
  teams,
  users,
  errors,
  onChange,
  disabled = false,
}: EscalationStepsFieldProps) {
  const { t } = useTranslation(['common', 'alerts']);
  const update = (i: number, patch: Partial<EscalationRow>): void => {
    onChange(rows.map((r, j) => (j === i ? { ...r, ...patch } : r)));
  };
  const errorText = (field: string): string | null => {
    const e = errors[field];
    if (e === undefined) {
      return null;
    }
    const known = KNOWN_ERRORS.find((k) => k === e);
    return known === undefined
      ? t('alerts:escalation.error.invalid')
      : t(`alerts:escalation.error.${known}`);
  };
  const stepErrors = rows.map((_, i) => errorText(`escalation[${String(i)}].after_minutes`));
  const listError = errorText('escalation');
  return (
    <fieldset className="alerts-fieldset" data-testid="escalation-steps">
      <legend>{t('alerts:escalation.title')}</legend>
      <p className="alerts-field__help">{t('alerts:escalation.help', { max: maxSteps })}</p>
      {rows.map((row, i) => (
        <div key={i} className="alerts-fieldset" data-testid="escalation-step" data-step={i + 1}>
          <span className="alerts-field__label">{t('alerts:escalation.step', { n: i + 1 })}</span>
          <label className="alerts-field">
            <span className="alerts-field__label">{t('alerts:escalation.afterMinutes')}</span>
            <input
              type="number"
              className="alerts-input"
              min={ESCALATION_LIMITS.minMinutes}
              max={ESCALATION_LIMITS.maxMinutes}
              value={row.afterMinutes}
              disabled={disabled}
              onChange={(e) => {
                update(i, { afterMinutes: e.target.value });
              }}
              data-testid="escalation-after"
            />
          </label>
          {stepErrors[i] === null ? null : (
            <p className="alerts-field__error" role="alert">
              {stepErrors[i]}
            </p>
          )}
          <label className="alerts-check">
            <input
              type="checkbox"
              checked={row.includeWarn}
              disabled={disabled}
              onChange={(e) => {
                update(i, { includeWarn: e.target.checked });
              }}
              data-testid="escalation-include-warn"
            />
            {t('alerts:escalation.includeWarn')}
          </label>
          <ChipPicker<string>
            label={t('alerts:escalation.channels')}
            values={row.channels}
            options={channels}
            max={ESCALATION_LIMITS.channels}
            disabled={disabled}
            onChange={(v) => {
              update(i, { channels: v });
            }}
            data-testid="escalation-channels"
          />
          <ChipPicker<string>
            label={t('alerts:escalation.teams')}
            values={row.teams}
            options={teams}
            max={ESCALATION_LIMITS.teams}
            disabled={disabled}
            onChange={(v) => {
              update(i, { teams: v });
            }}
            data-testid="escalation-teams"
          />
          <ChipPicker<string>
            label={t('alerts:escalation.users')}
            values={row.users}
            options={users}
            max={ESCALATION_LIMITS.users}
            disabled={disabled}
            onChange={(v) => {
              update(i, { users: v });
            }}
            data-testid="escalation-users"
          />
          {row.channels.length + row.teams.length + row.users.length === 0 ? (
            <p className="alerts-field__help">{t('alerts:escalation.empty')}</p>
          ) : null}
          <button
            type="button"
            className="control-button control-button--dense"
            disabled={disabled}
            onClick={() => {
              onChange(rows.filter((_, j) => j !== i));
            }}
            data-testid="escalation-remove"
          >
            {t('alerts:escalation.remove')}
          </button>
        </div>
      ))}
      {listError === null ? null : (
        <p className="alerts-field__error" role="alert">
          {listError}
        </p>
      )}
      <button
        type="button"
        className="control-button control-button--dense"
        disabled={disabled || rows.length >= maxSteps}
        onClick={() => {
          onChange([...rows, nextRow(rows)]);
        }}
        data-testid="escalation-add"
      >
        {t('alerts:escalation.add')}
      </button>
    </fieldset>
  );
}

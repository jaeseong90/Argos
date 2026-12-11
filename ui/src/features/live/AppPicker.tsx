// SPDX-License-Identifier: Apache-2.0
//
// The application selector of the live console (docs/15 §9.24, ADR-0011 C-329 (1)): a button with
// the count shown, opening a checkbox list of the visible applications (by name). At most 12 can be
// checked (the others are disabled with the reason); "By traffic" goes back to the default choice
// (the busiest 12, the `apps` key removed). Every change writes the `apps` key (a new history
// entry), so the choice is shareable and survives a reload. Names are collected text (SafeText).
import { useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';

import type { Untrusted } from '../../api/untrusted';
import { Popup } from '../../components/Popup';
import { SafeText } from '../../components/SafeText';
import { LIVE_MAX_APPS } from '../../state/liveUrlState';

export interface PickerApp {
  readonly app_id: number;
  readonly name: Untrusted;
}

export interface AppPickerProps {
  /** Visible applications (any order; listed by name). */
  readonly apps: readonly PickerApp[];
  /** The applications shown now, in display order. */
  readonly selected: readonly number[];
  /** The viewer chose them (the `apps` key), else the default choice. */
  readonly chosen: boolean;
  /** New choice (undefined: back to the default). */
  readonly onChange: (appIds: readonly number[] | undefined) => void;
}

export function AppPicker({ apps, selected, chosen, onChange }: AppPickerProps) {
  const { t } = useTranslation(['common', 'live']);
  const [open, setOpen] = useState(false);
  const triggerRef = useRef<HTMLButtonElement>(null);
  const byName = [...apps].sort((a, b) => a.name.localeCompare(b.name) || a.app_id - b.app_id);
  const full = selected.length >= LIVE_MAX_APPS;
  return (
    <span className="live-picker">
      <button
        ref={triggerRef}
        type="button"
        className="control-button"
        aria-haspopup="dialog"
        aria-expanded={open}
        onClick={() => {
          setOpen((current) => !current);
        }}
        data-testid="live-app-picker"
      >
        {t('live:picker.button', { count: selected.length })}
      </button>
      <Popup
        open={open}
        onClose={() => {
          setOpen(false);
        }}
        label={t('live:picker.label')}
        triggerRef={triggerRef}
        align="end"
        className="live-picker__popup"
        data-testid="live-app-picker-popup"
      >
        <p className="live-picker__hint">{t('live:picker.hint', { max: LIVE_MAX_APPS })}</p>
        <ul className="popup__menu live-picker__list" data-testid="live-app-picker-list">
          {byName.map((app) => {
            const checked = selected.includes(app.app_id);
            const disabled = !checked && full;
            return (
              <li key={app.app_id}>
                <label
                  className="popup__menu-item"
                  title={disabled ? t('live:picker.full', { max: LIVE_MAX_APPS }) : undefined}
                >
                  <input
                    type="checkbox"
                    checked={checked}
                    disabled={disabled}
                    onChange={() => {
                      onChange(
                        checked
                          ? selected.filter((id) => id !== app.app_id)
                          : [...selected, app.app_id],
                      );
                    }}
                    data-testid={`live-app-picker-${String(app.app_id)}`}
                  />
                  <SafeText value={app.name} />
                </label>
              </li>
            );
          })}
        </ul>
        <div className="live-picker__actions">
          <button
            type="button"
            className="control-button"
            disabled={!chosen}
            onClick={() => {
              onChange(undefined);
              setOpen(false);
            }}
            data-testid="live-app-picker-default"
          >
            {t('live:picker.default')}
          </button>
        </div>
      </Popup>
    </span>
  );
}

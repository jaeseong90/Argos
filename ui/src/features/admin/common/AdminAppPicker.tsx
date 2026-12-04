// SPDX-License-Identifier: Apache-2.0
//
// Application choice of the administration screens (instances, tokens, configuration, privacy;
// docs/15 §9.10): the shared Select (ADR-0010 C-271, one select style) over every application
// ("name · env", searchable by name or environment), written to the screen's `app=` URL key.
// Application names are entered strings: option labels are SafeText nodes, never plain strings
// (Ant Design would copy a string label into a `title` attribute).
import { useTranslation } from 'react-i18next';

import type { App } from '../../../api/apps';
import { SafeText } from '../../../components/SafeText';
import { Select } from '../../../components/Select';

import './admin.css';

export interface AdminAppPickerProps {
  readonly apps: readonly App[];
  readonly value: number | null;
  readonly onChange: (appId: number) => void;
  readonly disabled?: boolean;
}

/** Option text of an application: name and environment (text only). */
export function appOptionText(app: Pick<App, 'name' | 'env'>): string {
  return `${String(app.name)} · ${String(app.env)}`;
}

export function AdminAppPicker({ apps, value, onChange, disabled = false }: AdminAppPickerProps) {
  const { t } = useTranslation(['common', 'admin']);
  const known = value !== null && apps.some((app) => app.app_id === value);
  return (
    <span className="admin-field admin-field--inline">
      <span className="admin-field__label" aria-hidden="true">
        {t('admin:common.application')}
      </span>
      <Select<number>
        ariaLabel={t('admin:common.application')}
        value={known ? value : null}
        placeholder={t('admin:common.chooseApplication')}
        disabled={disabled}
        searchable
        width="lg"
        options={apps.map((app) => ({
          value: app.app_id,
          label: <SafeText value={appOptionText(app)} />,
          search: appOptionText(app).toLowerCase(),
          'data-testid': `admin-app-option-${String(app.app_id)}`,
        }))}
        onChange={(next) => {
          if (Number.isInteger(next) && next > 0) {
            onChange(next);
          }
        }}
        data-testid="admin-app-select"
      />
    </span>
  );
}

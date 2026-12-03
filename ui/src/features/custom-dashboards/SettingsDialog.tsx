// SPDX-License-Identifier: Apache-2.0
//
// Name, description and sharing of a dashboard: the create dialog of the list (with the starting
// template and its applications) and the "rename and share" dialog of the editor. The limits are
// the server's (title 1 to 120 characters, description at most 500, private or shared).
import { useId, useState } from 'react';
import { useTranslation } from 'react-i18next';

import type { App } from '../../api/apps';
import type { Visibility } from '../../api/customDashboards';

import { AppsSelect } from './AppsSelect';
import { MAX_DESCRIPTION_CHARS, MAX_TITLE_CHARS } from './definition';
import { Dialog } from './Dialog';
import { TEMPLATE_KINDS, type TemplateKind } from './templates';

/** What the dialog returns. */
export interface SettingsValue {
  readonly title: string;
  readonly description: string;
  readonly visibility: Visibility;
  /** Create dialog only: the starting point ('empty' or a template) and its applications. */
  readonly start: 'empty' | TemplateKind;
  readonly apps: readonly number[];
}

export interface SettingsDialogProps {
  readonly open: boolean;
  readonly mode: 'create' | 'edit';
  readonly initial: SettingsValue;
  /** Applications for the template's variables (create mode). */
  readonly apps?: readonly App[];
  readonly busy?: boolean;
  /** A server error to show under the fields (already translated). */
  readonly error?: string | null;
  readonly onSubmit: (value: SettingsValue) => void;
  readonly onClose: () => void;
}

const VISIBILITIES: readonly Visibility[] = ['private', 'shared'];
const STARTS: readonly ('empty' | TemplateKind)[] = ['empty', ...TEMPLATE_KINDS];

/** One radio choice with its name and a help line (the help describes the radio). */
function Choice({
  id,
  name,
  checked,
  label,
  help,
  onSelect,
  'data-testid': testId,
}: {
  readonly id: string;
  readonly name: string;
  readonly checked: boolean;
  readonly label: string;
  readonly help: string;
  readonly onSelect: () => void;
  readonly 'data-testid'?: string;
}) {
  return (
    <div className="cdash-radio">
      <input
        id={id}
        type="radio"
        name={name}
        checked={checked}
        aria-describedby={`${id}-help`}
        data-testid={testId}
        onChange={onSelect}
      />
      <span className="cdash-radio__text">
        <label htmlFor={id} className="cdash-radio__label">
          {label}
        </label>
        <span id={`${id}-help`} className="cdash-muted">
          {help}
        </span>
      </span>
    </div>
  );
}

/** The dialog; its fields start from `initial` every time it opens (mounted only while open). */
export function SettingsDialog(props: SettingsDialogProps) {
  return props.open ? <SettingsForm {...props} /> : null;
}

function SettingsForm({
  mode,
  initial,
  apps = [],
  busy = false,
  error = null,
  onSubmit,
  onClose,
}: SettingsDialogProps) {
  const { t } = useTranslation(['common', 'dashboards']);
  const ids = useId();
  const [value, setValue] = useState<SettingsValue>(initial);
  const [touched, setTouched] = useState(false);

  const title = value.title.trim();
  const titleError = title === '' ? t('dashboards:settings.titleRequired') : null;
  const submit = (): void => {
    setTouched(true);
    if (titleError !== null) {
      return;
    }
    onSubmit({ ...value, title, description: value.description.trim() });
  };

  return (
    <Dialog
      open
      title={
        mode === 'create'
          ? t('dashboards:settings.createTitle')
          : t('dashboards:settings.editTitle')
      }
      onClose={onClose}
      data-testid="cdash-settings-dialog"
      footer={
        <>
          <button type="button" className="control-button" onClick={onClose}>
            {t('dashboards:actions.cancel')}
          </button>
          <button
            type="button"
            className="control-button control-button--primary"
            disabled={busy}
            onClick={submit}
            data-testid="cdash-settings-submit"
          >
            {mode === 'create' ? t('dashboards:settings.create') : t('dashboards:settings.apply')}
          </button>
        </>
      }
    >
      <form
        className="cdash-form"
        onSubmit={(event) => {
          event.preventDefault();
          submit();
        }}
      >
        <label className="cdash-field" htmlFor={`${ids}-title`}>
          <span className="cdash-field__label">{t('dashboards:settings.name')}</span>
          <input
            id={`${ids}-title`}
            className="cdash-input"
            value={value.title}
            maxLength={MAX_TITLE_CHARS}
            aria-invalid={touched && titleError !== null}
            data-testid="cdash-settings-title"
            onChange={(event) => {
              setValue({ ...value, title: event.target.value });
            }}
          />
          {touched && titleError !== null ? (
            <span className="cdash-field__error" role="alert">
              {titleError}
            </span>
          ) : null}
        </label>
        <label className="cdash-field" htmlFor={`${ids}-description`}>
          <span className="cdash-field__label">{t('dashboards:settings.description')}</span>
          <textarea
            id={`${ids}-description`}
            className="cdash-input cdash-input--area"
            value={value.description}
            maxLength={MAX_DESCRIPTION_CHARS}
            rows={3}
            data-testid="cdash-settings-description"
            onChange={(event) => {
              setValue({ ...value, description: event.target.value });
            }}
          />
        </label>
        <fieldset className="cdash-field cdash-fieldset">
          <legend className="cdash-field__label">{t('dashboards:settings.visibility')}</legend>
          {VISIBILITIES.map((visibility) => (
            <Choice
              key={visibility}
              id={`${ids}-visibility-${visibility}`}
              name={`${ids}-visibility`}
              checked={value.visibility === visibility}
              label={t(`dashboards:visibility.${visibility}`)}
              help={t(`dashboards:visibility.${visibility}Help`)}
              data-testid={`cdash-settings-visibility-${visibility}`}
              onSelect={() => {
                setValue({ ...value, visibility });
              }}
            />
          ))}
        </fieldset>
        {mode === 'create' ? (
          <>
            <fieldset className="cdash-field cdash-fieldset">
              <legend className="cdash-field__label">{t('dashboards:settings.start')}</legend>
              {STARTS.map((start) => (
                <Choice
                  key={start}
                  id={`${ids}-start-${start}`}
                  name={`${ids}-start`}
                  checked={value.start === start}
                  label={t(`dashboards:templates.${start}.name`)}
                  help={t(`dashboards:templates.${start}.description`)}
                  data-testid={`cdash-settings-start-${start}`}
                  onSelect={() => {
                    setValue({ ...value, start });
                  }}
                />
              ))}
            </fieldset>
            <div className="cdash-field">
              <span className="cdash-field__label">{t('dashboards:variables.apps')}</span>
              <AppsSelect
                apps={apps}
                value={value.apps}
                label={t('dashboards:variables.apps')}
                placeholder={t('dashboards:variables.appsPlaceholder')}
                onChange={(next) => {
                  setValue({ ...value, apps: next });
                }}
                data-testid="cdash-settings-apps"
              />
              <span className="cdash-muted">{t('dashboards:settings.appsHelp')}</span>
            </div>
          </>
        ) : null}
        {error === null ? null : (
          <p className="cdash-field__error" role="alert" data-testid="cdash-settings-error">
            {error}
          </p>
        )}
      </form>
    </Dialog>
  );
}

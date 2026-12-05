// SPDX-License-Identifier: Apache-2.0
//
// Name, description and sharing of a dashboard: the create dialog of the list (with the starting
// template and its applications) and the "rename and share" dialog of the editor. The limits are
// the server's (title 1 to 120 characters, description at most 500, private, shared or shared with
// 1 to 10 teams: ADR-0010 C-284 (3)). Team names are typed strings: SafeText only.
import { useId, useState } from 'react';
import { useTranslation } from 'react-i18next';

import type { App } from '../../api/apps';
import type { Visibility } from '../../api/customDashboards';
import { useTeams } from '../../api/teams';
import { SafeText } from '../../components/SafeText';

import { AppsSelect } from './AppsSelect';
import { MAX_DESCRIPTION_CHARS, MAX_TITLE_CHARS } from './definition';
import { Dialog } from './Dialog';
import { TEMPLATE_KINDS, type TemplateKind } from './templates';

/** What the dialog returns. */
export interface SettingsValue {
  readonly title: string;
  readonly description: string;
  readonly visibility: Visibility;
  /** The teams of a team dashboard (1 to 10). */
  readonly teamIds: readonly string[];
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

const VISIBILITIES: readonly Visibility[] = ['private', 'team', 'shared'];

/** Teams a dashboard is shared with at most (server limit). */
export const DASHBOARD_TEAMS_MAX = 10;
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
  const teamsError =
    value.visibility === 'team' && value.teamIds.length === 0
      ? t('dashboards:settings.teamsRequired')
      : null;
  const submit = (): void => {
    setTouched(true);
    if (titleError !== null || teamsError !== null) {
      return;
    }
    onSubmit({
      ...value,
      title,
      description: value.description.trim(),
      teamIds: value.visibility === 'team' ? value.teamIds : [],
    });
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
          {value.visibility === 'team' ? (
            <TeamChoices
              value={value.teamIds}
              onChange={(teamIds) => {
                setValue({ ...value, teamIds });
              }}
            />
          ) : null}
          {touched && teamsError !== null ? (
            <span
              className="cdash-field__error"
              role="alert"
              data-testid="cdash-settings-teams-error"
            >
              {teamsError}
            </span>
          ) : null}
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

/** The teams of a team dashboard: every team with a checkbox, at most 10 chosen. */
function TeamChoices({
  value,
  onChange,
}: {
  readonly value: readonly string[];
  readonly onChange: (value: readonly string[]) => void;
}) {
  const { t } = useTranslation(['common', 'dashboards']);
  const teams = useTeams();
  const rows = [...(teams.data?.data ?? [])].sort((a, b) =>
    String(a.name).localeCompare(String(b.name)),
  );
  const full = value.length >= DASHBOARD_TEAMS_MAX;
  if (rows.length === 0) {
    return (
      <span className="cdash-muted" data-testid="cdash-settings-teams-none">
        {teams.isPending ? t('common:component.loading.label') : t('dashboards:settings.noTeams')}
      </span>
    );
  }
  return (
    <span className="cdash-team-choices" data-testid="cdash-settings-teams">
      {rows.map((team) => {
        const checked = value.includes(team.id);
        return (
          <label key={team.id} className="cdash-team-choice">
            <input
              type="checkbox"
              checked={checked}
              disabled={!checked && full}
              onChange={(event) => {
                onChange(
                  event.target.checked ? [...value, team.id] : value.filter((v) => v !== team.id),
                );
              }}
              data-testid={`cdash-settings-team-${team.id}`}
            />
            <SafeText value={team.name} />
          </label>
        );
      })}
      <span className="cdash-muted">
        {t('dashboards:settings.teamsHelp', { max: DASHBOARD_TEAMS_MAX })}
      </span>
    </span>
  );
}

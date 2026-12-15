// SPDX-License-Identifier: Apache-2.0
//
// Administration > Integrations > Host agents: the collection profiles of remote settings
// (docs/27 §3.3.11, ADR-0011 C-342, C-345 (1)). The list shows each profile's version, the hosts
// and tokens that use it and who changed it last; the editor builds the option lines from fields
// (environment, watched and top processes, log files, nginx logs and status pages, the journal,
// HTTP checks, custom metrics), asks the server for a preview while typing (the normalised lines,
// the configuration a host renders, problems with the rules of install.sh and warnings for paths
// hosts with the default local policy refuse) and shows each problem at the field whose line it is
// about; a save that the server refuses does the same with the 400 details, a change someone else
// made meanwhile is a conflict with a reload. Profiles are assigned to hosts in bulk; a token's
// default profile is chosen when it is issued or later. Administrators only. A profile holds
// collection options only, never a token, a server address or a policy.
import { useQueryClient } from '@tanstack/react-query';
import { useMemo, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import {
  assignHostAgentProfile,
  createHostAgentProfile,
  deleteHostAgentProfile,
  getHostAgentProfile,
  hostAgentProfileKeys,
  PROFILE_ASSIGN_MAX,
  PROFILE_DESCRIPTION_MAX,
  PROFILE_NAME_MAX,
  setHostTokenDefaultProfile,
  updateHostAgentProfile,
  useHostAgentProfilePreview,
  useHostAgentProfiles,
  type HostAgentProfile,
  type OptionProblem,
} from '../../../api/admin/hostAgentProfiles';
import { hostAgentKeys, useHostAgents, type HostToken } from '../../../api/admin/hostAgents';
import { errorInfo, isApiError } from '../../../api/errors';
import { hostKeys } from '../../../api/hosts';
import { Card } from '../../../components/Card';
import { CodeBlock } from '../../../components/CodeBlock';
import { DataTable, type DataTableColumn } from '../../../components/DataTable';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { Notice } from '../../../components/Notice';
import { RowActions } from '../../../components/RowActions';
import { SafeText } from '../../../components/SafeText';
import { Select, type SelectOption } from '../../../components/Select';
import { useClock } from '../../../state/useTimeRange';
import { SettingsState } from '../../infra/hostSettings';
import { RelativeTimeCell } from '../common/cells';
import { ConfirmDialog } from '../common/ConfirmDialog';

import { Drawer } from './parts';
import {
  buildOptions,
  detailNotes,
  EMPTY_PROFILE_FIELDS,
  fieldsFromLines,
  notesByField,
  type BuiltOptions,
  type FieldNote,
  type NoteField,
  type ProfileField,
  type ProfileFields,
} from './profileOptions';
import { useSettled } from './useSettled';

/** Example values shown in empty fields (syntax, not translated). */
const EXAMPLES: Partial<Record<ProfileField, string>> = {
  env: 'prod',
  topProcesses: '10',
  processes: 'java\nnginx',
  nginxStatusUrls: 'http://127.0.0.1:8080/nginx_status',
  logs: '/var/log/myapp/*.log=myapp',
  nginxAccessLogs: '/var/log/nginx/access.log',
  nginxErrorLogs: '/var/log/nginx/error.log',
  journaldUnits: 'sshd.service, crond.service',
  httpChecks: 'health=http://127.0.0.1:8080/health',
  customStatsd: '8125',
};

/** The test id part of each field. */
const FIELD_IDS: Readonly<Record<NoteField, string>> = {
  env: 'env',
  topProcesses: 'top',
  processes: 'processes',
  nginxStatusUrls: 'nginx',
  logs: 'logs',
  nginxAccessLogs: 'nginx-access',
  nginxErrorLogs: 'nginx-error',
  journald: 'journald',
  journaldUnits: 'journald-units',
  httpChecks: 'checks',
  customOtlp: 'otlp',
  customStatsd: 'statsd',
  other: 'other',
  general: 'general',
};

// ---------------------------------------------------------------------------------------------
// Profile choices (token default, assignment, install guide)
// ---------------------------------------------------------------------------------------------

/** The name of a profile with its built-in mark. */
export function ProfileName({ profile }: { readonly profile: HostAgentProfile }) {
  const { t } = useTranslation(['infra']);
  return (
    <span className="admin-cell-split">
      <SafeText value={profile.name} />
      {profile.built_in ? (
        <span className="admin-badge admin-badge--sm admin-badge--info admin-cell-split__fixed">
          {t('infra:hostAdmin.profile.builtIn')}
        </span>
      ) : null}
    </span>
  );
}

/**
 * The profiles as select options: the built-in profile as `''` (what null means for a token
 * default and the install guide), the others by id.
 */
export function useProfileChoices(): {
  readonly options: SelectOption<string>[];
  readonly byId: ReadonlyMap<string, HostAgentProfile>;
  readonly loaded: boolean;
} {
  const { t } = useTranslation(['infra']);
  const profiles = useHostAgentProfiles();
  return useMemo(() => {
    const rows = profiles.data?.data ?? [];
    const options: SelectOption<string>[] = [];
    if (!rows.some((p) => p.built_in)) {
      options.push({
        value: '',
        label: t('infra:hostAdmin.profile.defaultBuiltIn'),
        'data-testid': 'infra-host-profile-choice-default',
      });
    }
    for (const p of rows) {
      options.push({
        value: p.built_in ? '' : p.id,
        label: <ProfileName profile={p} />,
        search: p.name,
        'data-testid': `infra-host-profile-choice-${p.built_in ? 'default' : p.id}`,
      });
    }
    return {
      options,
      byId: new Map(rows.map((p) => [p.id, p])),
      loaded: profiles.data !== undefined,
    };
  }, [profiles.data, t]);
}

// ---------------------------------------------------------------------------------------------
// The list
// ---------------------------------------------------------------------------------------------

/** What the list says after a save: the version and the save's warnings. */
interface SavedNote {
  readonly name: string;
  readonly version: number;
  readonly warnings: readonly OptionProblem[];
}

export function ProfilesCard() {
  const { t } = useTranslation(['admin', 'infra']);
  const queryClient = useQueryClient();
  const profiles = useHostAgentProfiles();
  const now = useClock();
  const [editing, setEditing] = useState<HostAgentProfile | 'new' | null>(null);
  const [assigning, setAssigning] = useState<HostAgentProfile | null>(null);
  const [deleting, setDeleting] = useState<HostAgentProfile | null>(null);
  const [deletePending, setDeletePending] = useState(false);
  const [deleteError, setDeleteError] = useState<unknown>(null);
  const [saved, setSaved] = useState<SavedNote | null>(null);
  const rows = profiles.data?.data ?? [];
  const refresh = (): void => {
    void queryClient.invalidateQueries({ queryKey: hostAgentProfileKeys.all() });
  };
  const columns = useMemo(
    (): DataTableColumn<HostAgentProfile>[] => [
      {
        id: 'name',
        header: t('infra:hostAdmin.profile.name'),
        value: (row) => row.name,
        width: 200,
        render: (row) => <ProfileName profile={row} />,
      },
      {
        id: 'description',
        header: t('infra:hostAdmin.profile.descriptionLabel'),
        value: (row) => row.description,
        grow: 1,
        render: (row) =>
          row.description === '' ? null : <SafeText value={row.description} maxLines={1} />,
      },
      {
        id: 'version',
        header: t('infra:hostAdmin.profile.version'),
        value: (row) => row.version,
        width: 90,
        render: (row) => (
          <span data-testid="infra-host-profile-version">
            {t('infra:hostAdmin.profile.versionValue', { version: row.version })}
          </span>
        ),
      },
      {
        id: 'options',
        header: t('infra:hostAdmin.profile.options'),
        value: (row) => row.lines.length,
        kind: 'count',
        width: 90,
      },
      {
        id: 'hosts',
        header: t('infra:hostAdmin.profile.hosts'),
        value: (row) => row.hosts,
        kind: 'count',
        width: 80,
      },
      {
        id: 'tokens',
        header: t('infra:hostAdmin.profile.tokens'),
        value: (row) => row.tokens,
        kind: 'count',
        width: 80,
      },
      {
        id: 'updated',
        header: t('infra:hostAdmin.profile.updated'),
        value: (row) => row.updated_at,
        width: 200,
        timeZone: false,
        render: (row) => (
          <span className="admin-cell-split" data-testid="infra-host-profile-updated">
            <RelativeTimeCell iso={row.updated_at} now={now} />
            <span className="admin-muted">
              {row.updated_by === null ? (
                t('infra:hostAdmin.profile.bySystem')
              ) : (
                <>
                  {t('infra:hostAdmin.profile.by')} <SafeText value={row.updated_by} />
                </>
              )}
            </span>
          </span>
        ),
      },
      {
        id: 'actions',
        header: t('admin:common.actions'),
        value: () => null,
        width: 64,
        pin: 'end',
        render: (row) => (
          <RowActions
            label={t('infra:common.more')}
            items={[
              {
                label: t('infra:common.edit'),
                onClick: () => {
                  setSaved(null);
                  setEditing(row);
                },
                'data-testid': 'infra-host-profile-edit',
              },
              {
                label: t('infra:hostAdmin.assign.action'),
                onClick: () => {
                  setAssigning(row);
                },
                'data-testid': 'infra-host-profile-assign',
              },
              ...(row.built_in
                ? []
                : [
                    {
                      label: t('infra:common.delete'),
                      danger: true,
                      onClick: () => {
                        setDeleteError(null);
                        setDeleting(row);
                      },
                      'data-testid': 'infra-host-profile-delete',
                    },
                  ]),
            ]}
          />
        ),
      },
    ],
    [t, now],
  );
  const deleteMessage =
    isApiError(deleteError) && deleteError.hasDetail('in_use')
      ? t('infra:hostAdmin.profile.inUse')
      : isApiError(deleteError) && deleteError.hasDetail('built_in')
        ? t('infra:hostAdmin.profile.builtInDelete')
        : null;
  return (
    <Card
      compact
      flush
      title={t('infra:hostAdmin.profile.title')}
      description={t('infra:hostAdmin.profile.description')}
      data-testid="infra-host-profiles"
      actions={
        <button
          type="button"
          className="control-button control-button--primary"
          onClick={() => {
            setSaved(null);
            setEditing('new');
          }}
          data-testid="infra-host-profile-new"
        >
          {t('infra:hostAdmin.profile.new')}
        </button>
      }
    >
      {saved === null ? null : (
        <Notice
          tone={saved.warnings.length === 0 ? 'success' : 'warn'}
          onDismiss={() => {
            setSaved(null);
          }}
          data-testid="infra-host-profile-saved"
        >
          <span>
            {t('infra:hostAdmin.profile.saved', { version: saved.version })}{' '}
            <SafeText value={saved.name} />
          </span>
          {saved.warnings.length === 0 ? null : (
            <>
              <span> {t('infra:hostAdmin.profile.savedWarnings')}</span>
              <ul className="integrations-steps">
                {saved.warnings.map((w) => (
                  <li
                    key={`${String(w.line)}-${w.code}`}
                    data-testid="infra-host-profile-saved-warning"
                    data-code={w.code}
                  >
                    {t('infra:hostAdmin.profile.line', { line: w.line })} {w.message}
                  </li>
                ))}
              </ul>
            </>
          )}
        </Notice>
      )}
      {profiles.isPending ? (
        <LoadingState variant="table" />
      ) : profiles.isError ? (
        <ErrorState
          error={errorInfo(profiles.error)}
          onRetry={() => {
            void profiles.refetch();
          }}
          data-testid="infra-host-profiles-error"
        />
      ) : (
        <DataTable
          tableId="infra-host-profiles"
          caption={t('infra:hostAdmin.profile.title')}
          columns={columns}
          rows={rows}
          rowKey={(row) => row.id}
          dataComplete
          rowAttributes={(row) => ({
            'data-profile-id': row.id,
            'data-built-in': String(row.built_in),
          })}
        />
      )}
      {editing === null ? null : (
        <ProfileEditor
          profile={editing === 'new' ? null : editing}
          onClose={() => {
            setEditing(null);
          }}
          onSaved={(profile) => {
            setEditing(null);
            setSaved({ name: profile.name, version: profile.version, warnings: profile.warnings });
            refresh();
            void queryClient.invalidateQueries({ queryKey: hostAgentKeys.agents() });
          }}
        />
      )}
      {assigning === null ? null : (
        <AssignProfileDrawer
          initialProfileId={assigning.id}
          onClose={() => {
            setAssigning(null);
          }}
        />
      )}
      <ConfirmDialog
        open={deleting !== null}
        title={t('infra:hostAdmin.profile.deleteTitle')}
        impact={t('infra:hostAdmin.profile.deleteImpact')}
        okLabel={t('infra:common.delete')}
        pending={deletePending}
        error={deleteMessage === null ? deleteError : null}
        onCancel={() => {
          setDeleting(null);
        }}
        onOk={() => {
          if (deleting === null) return;
          setDeletePending(true);
          setDeleteError(null);
          void deleteHostAgentProfile(deleting.id)
            .then(() => {
              setDeleting(null);
              refresh();
            })
            .catch((failure: unknown) => {
              setDeleteError(failure);
            })
            .finally(() => {
              setDeletePending(false);
            });
        }}
      >
        {deleting === null ? null : (
          <p className="admin-note">
            <SafeText value={deleting.name} />
          </p>
        )}
        {deleteMessage === null ? null : (
          <p className="admin-error" role="alert" data-testid="infra-host-profile-delete-refused">
            {deleteMessage}
          </p>
        )}
      </ConfirmDialog>
    </Card>
  );
}

// ---------------------------------------------------------------------------------------------
// The editor
// ---------------------------------------------------------------------------------------------

/** Problems or warnings at one field: the line and the server's fixed text. */
function FieldNotes({
  field,
  problems,
  warnings,
}: {
  readonly field: NoteField;
  readonly problems: readonly FieldNote[] | undefined;
  readonly warnings: readonly FieldNote[] | undefined;
}) {
  const { t } = useTranslation(['infra']);
  const id = FIELD_IDS[field];
  const label = (note: FieldNote): string =>
    note.line === 0
      ? t('infra:hostAdmin.profile.wholeText')
      : t('infra:hostAdmin.profile.line', { line: note.line });
  return (
    <>
      {(problems ?? []).map((note) => (
        <span
          key={`p-${String(note.line)}-${note.code}`}
          className="admin-error"
          role="alert"
          data-testid={`infra-host-profile-${id}-problem`}
          data-line={note.line}
          data-code={note.code}
        >
          {label(note)} {note.message}
        </span>
      ))}
      {(warnings ?? []).map((note) => (
        <span
          key={`w-${String(note.line)}-${note.code}`}
          className="admin-warn-text"
          data-testid={`infra-host-profile-${id}-warning`}
          data-line={note.line}
          data-code={note.code}
        >
          {label(note)} {note.message}
        </span>
      ))}
    </>
  );
}

/** The 400 details of a refused save, placed with the lines of the text that was sent. */
interface SaveNotes {
  readonly built: BuiltOptions;
  readonly problems: readonly OptionProblem[];
}

export function ProfileEditor({
  profile,
  onClose,
  onSaved,
}: {
  readonly profile: HostAgentProfile | null;
  readonly onClose: () => void;
  readonly onSaved: (profile: HostAgentProfile) => void;
}) {
  const { t } = useTranslation(['infra']);
  const now = useClock();
  const [base, setBase] = useState(profile);
  const [name, setName] = useState(profile?.name ?? '');
  const [description, setDescription] = useState(profile?.description ?? '');
  const [fields, setFields] = useState<ProfileFields>(() =>
    profile === null ? EMPTY_PROFILE_FIELDS : fieldsFromLines(profile.lines),
  );
  const [shown, setShown] = useState(false);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const [conflict, setConflict] = useState(false);
  const [nameTaken, setNameTaken] = useState(false);
  const [saveNotes, setSaveNotes] = useState<SaveNotes | null>(null);
  const built = useMemo(() => buildOptions(fields), [fields]);
  const settled = useSettled(built, 400);
  const preview = useHostAgentProfilePreview(settled.text);
  // Notes of the preview of the text as it is now (an older answer shown while the next one
  // loads would put its lines at the wrong fields).
  const current =
    preview.data !== undefined && !preview.isPlaceholderData && settled.text === built.text
      ? preview.data
      : null;
  const problems = useMemo(() => {
    if (saveNotes !== null && saveNotes.built.text === built.text) {
      return notesByField(saveNotes.problems, saveNotes.built.lineFields);
    }
    return current === null ? {} : notesByField(current.problems, settled.lineFields);
  }, [saveNotes, built.text, current, settled.lineFields]);
  const warnings = useMemo(
    () => (current === null ? {} : notesByField(current.warnings, settled.lineFields)),
    [current, settled.lineFields],
  );
  const trimmedName = name.trim();
  const nameProblem = trimmedName === '' || trimmedName.length > PROFILE_NAME_MAX;
  const descriptionProblem = description.trim().length > PROFILE_DESCRIPTION_MAX;
  const invalid = current !== null && !current.valid;
  const set =
    <K extends ProfileField>(key: K) =>
    (value: ProfileFields[K]): void => {
      setSaveNotes(null);
      setFields((prev) => ({ ...prev, [key]: value }));
    };
  const reload = async (): Promise<void> => {
    if (base === null) return;
    setError(null);
    try {
      const fresh = await getHostAgentProfile(base.id);
      setBase(fresh);
      setName(fresh.name);
      setDescription(fresh.description);
      setFields(fieldsFromLines(fresh.lines));
      setConflict(false);
      setSaveNotes(null);
    } catch (failure) {
      setError(failure);
    }
  };
  const save = async (): Promise<void> => {
    setShown(true);
    setError(null);
    setConflict(false);
    setNameTaken(false);
    setSaveNotes(null);
    if (nameProblem || descriptionProblem) return;
    setPending(true);
    const draft = { name: trimmedName, description: description.trim(), options: built.text };
    try {
      onSaved(
        base === null
          ? await createHostAgentProfile(draft)
          : await updateHostAgentProfile(base.id, base.version, draft),
      );
    } catch (failure) {
      if (isApiError(failure) && failure.code === 'version_conflict') {
        setConflict(true);
      } else if (isApiError(failure) && failure.hasDetail('already_exists', 'name')) {
        setNameTaken(true);
      } else if (
        isApiError(failure) &&
        failure.details.some((d) => d.field?.startsWith('options[') === true)
      ) {
        setSaveNotes({
          built,
          problems: detailNotes(failure.details, current?.problems ?? []),
        });
      } else {
        setError(failure);
      }
    } finally {
      setPending(false);
    }
  };

  const textField = (
    field: Exclude<ProfileField, 'journald' | 'customOtlp'>,
    rows: number,
    help: ReactNode,
  ): ReactNode => {
    const id = FIELD_IDS[field];
    const example = EXAMPLES[field];
    const value = fields[field];
    const onChange = (next: string): void => {
      set(field)(next);
    };
    return (
      <label className="admin-field">
        <span className="admin-field__label">{t(`infra:hostAdmin.profile.field.${field}`)}</span>
        {rows <= 1 ? (
          <input
            className="admin-input admin-input--mono"
            value={value}
            placeholder={example}
            onChange={(e) => {
              onChange(e.target.value);
            }}
            data-testid={`infra-host-profile-${id}`}
          />
        ) : (
          <textarea
            className="admin-input admin-input--mono"
            rows={rows}
            value={value}
            placeholder={example}
            onChange={(e) => {
              onChange(e.target.value);
            }}
            data-testid={`infra-host-profile-${id}`}
          />
        )}
        <span className="admin-field__help">{help}</span>
        <FieldNotes field={field} problems={problems[field]} warnings={warnings[field]} />
      </label>
    );
  };

  const title =
    base === null ? t('infra:hostAdmin.profile.newTitle') : t('infra:hostAdmin.profile.editTitle');
  return (
    <Drawer
      title={title}
      onClose={onClose}
      data-testid="infra-host-profile-form"
      footer={
        <>
          <button
            type="button"
            className="control-button control-button--primary"
            disabled={pending || invalid || conflict}
            onClick={() => {
              void save();
            }}
            data-testid="infra-host-profile-save"
          >
            {pending ? t('infra:common.saving') : t('infra:common.save')}
          </button>
          <button type="button" className="control-button" onClick={onClose}>
            {t('infra:common.cancel')}
          </button>
        </>
      }
    >
      {base === null ? null : (
        <p className="admin-muted" data-testid="infra-host-profile-meta">
          {t('infra:hostAdmin.profile.versionValue', { version: base.version })} ·{' '}
          {base.updated_by === null ? (
            t('infra:hostAdmin.profile.bySystem')
          ) : (
            <>
              {t('infra:hostAdmin.profile.by')} <SafeText value={base.updated_by} />
            </>
          )}{' '}
          · <RelativeTimeCell iso={base.updated_at} now={now} /> ·{' '}
          {t('infra:hostAdmin.profile.usage', { hosts: base.hosts, tokens: base.tokens })}
        </p>
      )}
      {conflict ? (
        <Notice
          tone="warn"
          data-testid="infra-host-profile-conflict"
          actions={
            <button
              type="button"
              className="control-button"
              onClick={() => {
                void reload();
              }}
              data-testid="infra-host-profile-reload"
            >
              {t('infra:hostAdmin.profile.reload')}
            </button>
          }
        >
          {t('infra:hostAdmin.profile.conflict')}
        </Notice>
      ) : null}
      <div className="admin-form-grid">
        <label className="admin-field">
          <span className="admin-field__label">{t('infra:hostAdmin.profile.name')}</span>
          <input
            className="admin-input"
            maxLength={PROFILE_NAME_MAX}
            value={name}
            onChange={(e) => {
              setName(e.target.value);
              setNameTaken(false);
            }}
            data-testid="infra-host-profile-name"
          />
          {nameTaken ? (
            <span className="admin-error" role="alert" data-testid="infra-host-profile-name-error">
              {t('infra:hostAdmin.profile.nameTaken')}
            </span>
          ) : shown && nameProblem ? (
            <span className="admin-error" role="alert" data-testid="infra-host-profile-name-error">
              {t('infra:hostAdmin.profile.nameError', { max: PROFILE_NAME_MAX })}
            </span>
          ) : null}
        </label>
        <label className="admin-field">
          <span className="admin-field__label">
            {t('infra:hostAdmin.profile.descriptionLabel')}
          </span>
          <textarea
            className="admin-input"
            rows={2}
            maxLength={PROFILE_DESCRIPTION_MAX}
            value={description}
            onChange={(e) => {
              setDescription(e.target.value);
            }}
            data-testid="infra-host-profile-description"
          />
          {shown && descriptionProblem ? (
            <span className="admin-error" role="alert">
              {t('infra:hostAdmin.profile.descriptionError', { max: PROFILE_DESCRIPTION_MAX })}
            </span>
          ) : null}
        </label>
      </div>

      <h3 className="admin-panel__title">{t('infra:hostAdmin.profile.sectionProcesses')}</h3>
      <div className="admin-form-grid">
        {textField('env', 1, t('infra:hostAdmin.profile.help.env'))}
        {textField('topProcesses', 1, t('infra:hostAdmin.profile.help.topProcesses'))}
        {textField('processes', 3, t('infra:hostAdmin.profile.help.processes'))}
        {textField('nginxStatusUrls', 2, t('infra:hostAdmin.profile.help.nginxStatusUrls'))}
      </div>

      <h3 className="admin-panel__title">{t('infra:hostAdmin.profile.sectionLogs')}</h3>
      <div className="admin-form-grid">
        {textField('logs', 3, t('infra:hostAdmin.profile.help.logs'))}
        {textField('nginxAccessLogs', 2, t('infra:hostAdmin.profile.help.nginxAccessLogs'))}
        {textField('nginxErrorLogs', 2, t('infra:hostAdmin.profile.help.nginxErrorLogs'))}
        <div className="admin-field">
          <label className="admin-field--inline">
            <input
              type="checkbox"
              checked={fields.journald}
              onChange={(e) => {
                set('journald')(e.target.checked);
              }}
              data-testid="infra-host-profile-journald"
            />
            {t('infra:hostAdmin.profile.field.journald')}
          </label>
          {fields.journald ? (
            <input
              className="admin-input admin-input--mono"
              aria-label={t('infra:hostAdmin.profile.field.journaldUnits')}
              value={fields.journaldUnits}
              placeholder={EXAMPLES.journaldUnits}
              onChange={(e) => {
                set('journaldUnits')(e.target.value);
              }}
              data-testid="infra-host-profile-journald-units"
            />
          ) : null}
          <span className="admin-field__help">{t('infra:hostAdmin.profile.help.journald')}</span>
          <FieldNotes field="journald" problems={problems.journald} warnings={warnings.journald} />
        </div>
      </div>

      <h3 className="admin-panel__title">{t('infra:hostAdmin.profile.sectionChecks')}</h3>
      <div className="admin-form-grid">
        {textField('httpChecks', 3, t('infra:hostAdmin.profile.help.httpChecks'))}
        <div className="admin-field">
          <label className="admin-field--inline">
            <input
              type="checkbox"
              checked={fields.customOtlp}
              onChange={(e) => {
                set('customOtlp')(e.target.checked);
              }}
              data-testid="infra-host-profile-otlp"
            />
            {t('infra:hostAdmin.profile.field.customOtlp')}
          </label>
          <span className="admin-field__help">{t('infra:hostAdmin.profile.help.customOtlp')}</span>
          <FieldNotes
            field="customOtlp"
            problems={problems.customOtlp}
            warnings={warnings.customOtlp}
          />
        </div>
        {textField('customStatsd', 1, t('infra:hostAdmin.profile.help.customStatsd'))}
        {fields.other === '' && problems.other === undefined
          ? null
          : textField('other', 2, t('infra:hostAdmin.profile.help.other'))}
      </div>
      <FieldNotes field="general" problems={problems.general} warnings={warnings.general} />

      <h3 className="admin-panel__title">{t('infra:hostAdmin.profile.preview')}</h3>
      {preview.isError ? (
        <ErrorState
          error={errorInfo(preview.error)}
          data-testid="infra-host-profile-preview-error"
        />
      ) : preview.data === undefined ? (
        <LoadingState variant="block" />
      ) : (
        <div className="infra-list-rows" data-testid="infra-host-profile-preview">
          {current !== null && !current.valid ? (
            <Notice tone="error" data-testid="infra-host-profile-invalid">
              {t('infra:hostAdmin.profile.invalid', { count: current.problems.length })}
            </Notice>
          ) : null}
          <span className="admin-field__label">{t('infra:hostAdmin.profile.previewLines')}</span>
          {preview.data.lines.length === 0 ? (
            <p className="admin-muted" data-testid="infra-host-profile-preview-empty">
              {t('infra:hostAdmin.profile.previewEmpty')}
            </p>
          ) : (
            <CodeBlock
              value={preview.data.lines.join('\n')}
              language="text"
              foldLines={0}
              label={t('infra:hostAdmin.profile.previewLines')}
              data-testid="infra-host-profile-preview-lines"
            />
          )}
          {preview.data.config === null ? null : (
            <>
              <span className="admin-field__label">
                {t('infra:hostAdmin.profile.previewConfig', {
                  version: preview.data.collector_version,
                })}
              </span>
              <CodeBlock
                value={preview.data.config}
                language="config"
                label={t('infra:hostAdmin.profile.previewConfig', {
                  version: preview.data.collector_version,
                })}
                data-testid="infra-host-profile-preview-config"
              />
            </>
          )}
        </div>
      )}
      {error === null ? null : (
        <ErrorState error={errorInfo(error)} data-testid="infra-host-profile-error" />
      )}
    </Drawer>
  );
}

// ---------------------------------------------------------------------------------------------
// Assignment
// ---------------------------------------------------------------------------------------------

/** The assignment choice that removes a host's own profile (it then uses its token's default). */
const NO_ASSIGNMENT = '';

/**
 * Assigns a profile to hosts in bulk (at most 1,000 a request): the hosts reporting through a
 * host agent with their current profile and its source, a filter, "select shown" and "clear".
 */
export function AssignProfileDrawer({
  initialProfileId,
  onClose,
}: {
  readonly initialProfileId: string | null;
  readonly onClose: () => void;
}) {
  const { t } = useTranslation(['infra']);
  const queryClient = useQueryClient();
  const profiles = useHostAgentProfiles();
  const agents = useHostAgents();
  const [profileId, setProfileId] = useState<string>(initialProfileId ?? NO_ASSIGNMENT);
  const [filter, setFilter] = useState('');
  const [selected, setSelected] = useState<ReadonlySet<string>>(new Set());
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const [done, setDone] = useState<{ changed: number; hosts: number } | null>(null);
  const hosts = useMemo(
    () =>
      [...(agents.data?.data ?? [])]
        .filter((a) => a.state !== 'retired')
        .sort((a, b) => String(a.host).localeCompare(String(b.host))),
    [agents.data],
  );
  const needle = filter.trim().toLowerCase();
  const shown = hosts.filter(
    (a) =>
      needle === '' ||
      String(a.host).toLowerCase().includes(needle) ||
      (a.settings?.profile_name.toLowerCase().includes(needle) ?? false),
  );
  const options = useMemo((): SelectOption<string>[] => {
    const out: SelectOption<string>[] = [
      {
        value: NO_ASSIGNMENT,
        label: t('infra:hostAdmin.assign.none'),
        'data-testid': 'infra-host-assign-none',
      },
    ];
    for (const p of profiles.data?.data ?? []) {
      out.push({
        value: p.id,
        label: <ProfileName profile={p} />,
        search: p.name,
        'data-testid': `infra-host-assign-profile-${p.id}`,
      });
    }
    return out;
  }, [profiles.data, t]);
  const tooMany = selected.size > PROFILE_ASSIGN_MAX;
  const run = async (): Promise<void> => {
    setPending(true);
    setError(null);
    setDone(null);
    try {
      const result = await assignHostAgentProfile(
        [...selected],
        profileId === NO_ASSIGNMENT ? null : profileId,
      );
      setDone(result);
      setSelected(new Set());
      void queryClient.invalidateQueries({ queryKey: hostAgentKeys.agents() });
      void queryClient.invalidateQueries({ queryKey: hostAgentProfileKeys.all() });
      void queryClient.invalidateQueries({ queryKey: hostKeys.all() });
    } catch (failure) {
      setError(failure);
    } finally {
      setPending(false);
    }
  };
  return (
    <Drawer
      title={t('infra:hostAdmin.assign.title')}
      onClose={onClose}
      data-testid="infra-host-assign"
      footer={
        <>
          <button
            type="button"
            className="control-button control-button--primary"
            disabled={pending || selected.size === 0 || tooMany}
            onClick={() => {
              void run();
            }}
            data-testid="infra-host-assign-submit"
          >
            {t('infra:hostAdmin.assign.submit', { count: selected.size })}
          </button>
          <button type="button" className="control-button" onClick={onClose}>
            {t('infra:common.close')}
          </button>
        </>
      }
    >
      <p className="admin-note">{t('infra:hostAdmin.assign.impact')}</p>
      <div className="admin-field">
        <span className="admin-field__label">{t('infra:hostAdmin.assign.profile')}</span>
        <Select<string>
          ariaLabel={t('infra:hostAdmin.assign.profile')}
          value={profileId}
          options={options}
          onChange={setProfileId}
          searchable
          width="block"
          data-testid="infra-host-assign-choice"
        />
      </div>
      {done === null ? null : (
        <Notice tone="success" data-testid="infra-host-assign-done">
          {t('infra:hostAdmin.assign.done', { count: done.changed, hosts: done.hosts })}
        </Notice>
      )}
      {agents.isPending ? (
        <LoadingState variant="table" />
      ) : agents.isError ? (
        <ErrorState error={errorInfo(agents.error)} />
      ) : hosts.length === 0 ? (
        <p className="admin-muted">{t('infra:hostAdmin.agent.none')}</p>
      ) : (
        <div className="admin-field" role="group" aria-label={t('infra:hostAdmin.assign.hosts')}>
          <span className="admin-field__label">{t('infra:hostAdmin.assign.hosts')}</span>
          <div className="admin-toolbar">
            <input
              className="admin-input"
              aria-label={t('infra:hostAdmin.assign.filter')}
              placeholder={t('infra:hostAdmin.assign.filter')}
              value={filter}
              onChange={(e) => {
                setFilter(e.target.value);
              }}
              data-testid="infra-host-assign-filter"
            />
            <button
              type="button"
              className="control-button"
              onClick={() => {
                setSelected((prev) => new Set([...prev, ...shown.map((a) => a.entity_id)]));
              }}
              data-testid="infra-host-assign-select-shown"
            >
              {t('infra:hostAdmin.assign.selectShown', { count: shown.length })}
            </button>
            <button
              type="button"
              className="control-button"
              onClick={() => {
                setSelected(new Set());
              }}
              data-testid="infra-host-assign-clear"
            >
              {t('infra:hostAdmin.assign.clear')}
            </button>
          </div>
          <span className="admin-muted" data-testid="infra-host-assign-count">
            {t('infra:hostAdmin.assign.selected', { count: selected.size })}
          </span>
          {tooMany ? (
            <span className="admin-error" role="alert" data-testid="infra-host-assign-too-many">
              {t('infra:hostAdmin.assign.tooMany', { max: PROFILE_ASSIGN_MAX })}
            </span>
          ) : null}
          <ul className="admin-checklist">
            {shown.map((agent) => (
              <li key={agent.entity_id}>
                <label>
                  <input
                    type="checkbox"
                    checked={selected.has(agent.entity_id)}
                    onChange={(e) => {
                      const on = e.target.checked;
                      setSelected((prev) => {
                        const next = new Set(prev);
                        if (on) next.add(agent.entity_id);
                        else next.delete(agent.entity_id);
                        return next;
                      });
                    }}
                    data-testid="infra-host-assign-host"
                    data-entity-id={agent.entity_id}
                  />
                  <span className="integrations-assign-host">
                    <SafeText value={agent.host} />
                    <SettingsState settings={agent.settings} withProfile />
                  </span>
                </label>
              </li>
            ))}
          </ul>
        </div>
      )}
      {error === null ? null : (
        <ErrorState error={errorInfo(error)} data-testid="infra-host-assign-error" />
      )}
    </Drawer>
  );
}

// ---------------------------------------------------------------------------------------------
// Token default profile
// ---------------------------------------------------------------------------------------------

/** Changes a token's default profile (C-342 (3)): its hosts without a profile of their own. */
export function TokenDefaultDialog({
  token,
  onCancel,
  onDone,
}: {
  readonly token: HostToken;
  readonly onCancel: () => void;
  readonly onDone: () => void;
}) {
  const { t } = useTranslation(['infra']);
  const choices = useProfileChoices();
  const [choice, setChoice] = useState<string>(token.default_profile_id ?? '');
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<unknown>(null);
  // A built-in id stored as a token's default reads as the built-in choice.
  const value = choices.byId.get(choice)?.built_in === true ? '' : choice;
  const run = (): void => {
    setPending(true);
    setError(null);
    void setHostTokenDefaultProfile(token.token_id, value === '' ? null : value)
      .then(onDone)
      .catch((failure: unknown) => {
        setError(failure);
      })
      .finally(() => {
        setPending(false);
      });
  };
  return (
    <ConfirmDialog
      open
      title={t('infra:hostAdmin.token.defaultProfileTitle')}
      impact={t('infra:hostAdmin.token.defaultProfileImpact')}
      okLabel={t('infra:common.save')}
      pending={pending}
      error={error}
      onCancel={onCancel}
      onOk={run}
    >
      <p className="admin-note" data-testid="infra-host-token-default-token">
        <SafeText value={token.name} /> <span className="admin-code-word">{token.prefix}</span>
      </p>
      <div className="admin-field">
        <span className="admin-field__label">{t('infra:hostAdmin.token.defaultProfile')}</span>
        <Select<string>
          ariaLabel={t('infra:hostAdmin.token.defaultProfile')}
          value={value}
          options={choices.options}
          onChange={setChoice}
          searchable
          width="block"
          data-testid="infra-host-token-default-choice"
        />
      </div>
    </ConfirmDialog>
  );
}

/** A token's default profile in the token list: its name, or the built-in Default. */
export function TokenDefaultName({
  profileId,
  byId,
}: {
  readonly profileId: string | null;
  readonly byId: ReadonlyMap<string, HostAgentProfile>;
}) {
  const { t } = useTranslation(['infra']);
  const profile = profileId === null ? undefined : byId.get(profileId);
  if (profileId === null || profile?.built_in === true) {
    return (
      <span className="admin-muted" data-testid="infra-host-token-default">
        {t('infra:hostAdmin.profile.defaultBuiltIn')}
      </span>
    );
  }
  return (
    <span data-testid="infra-host-token-default">
      {profile === undefined ? (
        <span className="admin-code-word">{profileId.slice(0, 8)}</span>
      ) : (
        <SafeText value={profile.name} />
      )}
    </span>
  );
}

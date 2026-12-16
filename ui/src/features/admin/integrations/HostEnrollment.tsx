// SPDX-License-Identifier: Apache-2.0
//
// Administration > Integrations > Host agents, "Add hosts" (docs/27 §3.3.14 (8), ADR-0011 C-346,
// docs/15 §9.10): the recommended way to install host agents. "Add hosts" opens a drawer: a name,
// the teams the hosts join, the collection profile their tokens default to, how many hosts may use
// the code (1 to 1,000, default 50), its expiry (1 to 168 hours, default 24) and the Argos address
// the hosts reach (this page's address unless changed). Created, the drawer shows the one-line
// command once (copy button, the private CA variant behind a disclosure) and counts the hosts that
// install with it, live, with links to their pages. Under the button, the enrollment codes of both
// kinds: name, prefix, kind, used of max (a button that shows the uses below the table), expiry,
// state, creator and time; revoke after a confirmation that says the issued tokens stay valid and
// where to revoke them. Administrators only (the server enforces it; others see it disabled).
//
// The code and its commands live only in the drawer's state: nothing else holds them (no query
// cache, storage or URL), and closing the drawer drops them.
import { useQueryClient } from '@tanstack/react-query';
import { useCallback, useId, useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';

import {
  createEnrollmentCode,
  ENROLL_EXPIRY_HOURS_DEFAULT,
  ENROLL_EXPIRY_HOURS_MAX,
  ENROLL_LIVE_POLL_MS,
  ENROLL_MAX_USES_DEFAULT,
  ENROLL_MAX_USES_MAX,
  ENROLL_NAME_MAX,
  ENROLL_TEAMS_MAX,
  ENROLL_USES_LISTED,
  enrollmentKeys,
  isEnrollApiUrl,
  pageOrigin,
  useEnrollmentCodes,
  useEnrollmentUses,
  type EnrollmentCode,
  type EnrollmentCreated,
} from '../../../api/admin/enrollment';
import { hostAgentKeys, useHostAgents, type HostAgent } from '../../../api/admin/hostAgents';
import { errorInfo } from '../../../api/errors';
import { useTeams } from '../../../api/teams';
import { Card } from '../../../components/Card';
import { DataTable, type DataTableColumn } from '../../../components/DataTable';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { RowActions } from '../../../components/RowActions';
import { SafeText } from '../../../components/SafeText';
import { Select } from '../../../components/Select';
import { useCan } from '../../../state/permissions';
import { useClock } from '../../../state/useTimeRange';
import { RelativeTimeCell } from '../common/cells';
import {
  CodeStatePill,
  CreatedCommand,
  enrollRefusal,
  RefusalNotice,
  RevokeCodeDialog,
  UsesCounter,
  UsesTable,
  type EnrollField,
} from '../enrollment/EnrollmentParts';

import { useProfileChoices } from './HostAgentProfiles';
import { Drawer } from './parts';

import '../enrollment/enrollment.css';

/** The id of the host token card, where the revoke dialog sends an administrator. */
export const HOST_TOKENS_CARD_ID = 'infra-host-tokens-card';

/** How often the "Add hosts" view asks for the reporting hosts, ms. */
const HOSTS_POLL_MS = 5_000;
/** How often an expanded active code asks for its uses, ms. */
const EXPANDED_POLL_MS = 15_000;

/** Whether a whole-number text is within 1..max. */
function inRange(text: string, max: number): boolean {
  const value = Number(text);
  return text !== '' && Number.isInteger(value) && value >= 1 && value <= max;
}

/** Host entity id → reporting now (an active host whose agent is up). */
function reportingOf(
  agents: readonly HostAgent[] | undefined,
): ReadonlyMap<string, boolean> | null {
  if (agents === undefined) return null;
  return new Map(agents.map((a) => [a.entity_id, a.up && a.state !== 'retired']));
}

function scrollToHostTokens(): void {
  const card = document.getElementById(HOST_TOKENS_CARD_ID);
  if (card !== null && typeof card.scrollIntoView === 'function') {
    card.scrollIntoView({ block: 'start' });
  }
}

// ---------------------------------------------------------------------------------------------
// The card: "Add hosts" and the codes
// ---------------------------------------------------------------------------------------------

export function EnrollmentCard() {
  const { t } = useTranslation(['common', 'admin']);
  const queryClient = useQueryClient();
  const allowed = useCan('integrations.manage');
  const codes = useEnrollmentCodes(null, { enabled: allowed });
  const now = useClock();
  const [adding, setAdding] = useState(false);
  const [expanded, setExpanded] = useState<string | null>(null);
  const [revoking, setRevoking] = useState<EnrollmentCode | null>(null);
  const expandedId = useId();
  const addButton = useRef<HTMLButtonElement>(null);
  const rows = useMemo(() => codes.data?.data ?? [], [codes.data]);
  const expandedCode = rows.find((row) => row.id === expanded) ?? null;
  const refresh = useCallback((): void => {
    void queryClient.invalidateQueries({ queryKey: enrollmentKeys.all() });
  }, [queryClient]);
  const closeAdding = useCallback((): void => {
    setAdding(false);
    refresh();
    // The host tokens the code issued are in the token list.
    void queryClient.invalidateQueries({ queryKey: hostAgentKeys.tokens() });
    addButton.current?.focus();
  }, [queryClient, refresh]);

  const columns = useMemo(
    (): DataTableColumn<EnrollmentCode>[] => [
      {
        id: 'name',
        header: t('admin:enroll.codes.name'),
        value: (row) => row.name,
        grow: 1,
        render: (row) => <SafeText value={row.name} data-testid="enroll-code-name" />,
      },
      {
        id: 'prefix',
        header: t('admin:enroll.codes.prefix'),
        value: (row) => row.code_prefix,
        width: 150,
        mono: true,
      },
      {
        id: 'kind',
        header: t('admin:enroll.codes.kind'),
        value: (row) => row.kind,
        width: 200,
        render: (row) => (
          <span data-testid="enroll-code-kind" data-kind={row.kind}>
            {t(`admin:enroll.codes.kindValue.${row.kind}`)}
            {row.kind === 'java' && row.app !== null ? (
              <span className="admin-muted">
                {' · '}
                <SafeText value={row.app} />
                {row.env === null ? null : (
                  <>
                    {' · '}
                    <SafeText value={row.env} />
                  </>
                )}
              </span>
            ) : null}
          </span>
        ),
      },
      {
        id: 'used',
        header: t('admin:enroll.codes.used'),
        value: (row) => row.uses,
        width: 120,
        render: (row) => {
          const open = expanded === row.id;
          return (
            <button
              type="button"
              className="enroll-toggle"
              aria-expanded={open}
              aria-controls={open ? expandedId : undefined}
              aria-label={t('admin:enroll.codes.usesToggle', {
                used: row.uses,
                count: row.max_uses,
              })}
              onClick={() => {
                setExpanded(open ? null : row.id);
              }}
              data-testid="enroll-code-uses-toggle"
            >
              <span className="enroll-toggle__mark" aria-hidden="true" />
              <span data-testid="enroll-code-used">
                {row.uses} / {row.max_uses}
              </span>
            </button>
          );
        },
      },
      {
        id: 'expires',
        header: t('admin:enroll.codes.expires'),
        value: (row) => row.expires_at,
        width: 130,
        timeZone: false,
        render: (row) => <RelativeTimeCell iso={row.expires_at} now={now} />,
      },
      {
        id: 'state',
        header: t('admin:enroll.codes.state'),
        value: (row) => row.state,
        width: 120,
        render: (row) => <CodeStatePill state={row.state} />,
      },
      {
        id: 'createdBy',
        header: t('admin:enroll.codes.createdBy'),
        value: (row) => row.created_by_name,
        width: 140,
        render: (row) => <SafeText value={row.created_by_name} />,
      },
      {
        id: 'created',
        header: t('admin:enroll.codes.created'),
        value: (row) => row.created_at,
        width: 130,
        timeZone: false,
        render: (row) => <RelativeTimeCell iso={row.created_at} now={now} />,
      },
      {
        id: 'actions',
        header: t('admin:common.actions'),
        value: () => null,
        width: 64,
        pin: 'end',
        render: (row) =>
          row.state === 'active' && allowed ? (
            <RowActions
              label={t('admin:enroll.codes.more')}
              items={[
                {
                  label: t('admin:enroll.codes.revoke'),
                  danger: true,
                  onClick: () => {
                    setRevoking(row);
                  },
                  'data-testid': 'enroll-code-revoke',
                },
              ]}
            />
          ) : null,
      },
    ],
    [t, now, expanded, expandedId, allowed],
  );

  return (
    <Card
      compact
      flush
      title={t('admin:enroll.card.title')}
      description={t('admin:enroll.card.description')}
      data-testid="enroll-card"
      actions={
        <button
          ref={addButton}
          type="button"
          className="control-button control-button--primary"
          disabled={!allowed}
          title={allowed ? undefined : t('admin:enroll.notAllowed')}
          onClick={() => {
            setAdding(true);
          }}
          data-testid="enroll-add-hosts"
        >
          {t('admin:enroll.card.addHosts')}
        </button>
      }
    >
      {!allowed ? (
        <p className="admin-muted infra-card-note" data-testid="enroll-not-allowed">
          {t('admin:enroll.notAllowed')}
        </p>
      ) : codes.isPending ? (
        <LoadingState variant="table" />
      ) : codes.isError ? (
        <ErrorState
          error={errorInfo(codes.error)}
          onRetry={() => {
            void codes.refetch();
          }}
        />
      ) : rows.length === 0 ? (
        <p className="admin-muted infra-card-note" data-testid="enroll-codes-empty">
          {t('admin:enroll.codes.none')}
        </p>
      ) : (
        <DataTable
          tableId="enroll-codes"
          caption={t('admin:enroll.codes.title')}
          columns={columns}
          rows={rows}
          rowKey={(row) => row.id}
          dataComplete
          rowAttributes={(row) => ({
            'data-code-id': row.id,
            'data-state': row.state,
            'data-kind': row.kind,
          })}
        />
      )}
      {expandedCode === null ? null : (
        <ExpandedUses
          id={expandedId}
          code={expandedCode}
          now={now}
          onHide={() => {
            setExpanded(null);
          }}
        />
      )}
      {adding ? <AddHostsDrawer onClose={closeAdding} /> : null}
      <RevokeCodeDialog
        code={revoking}
        onCancel={() => {
          setRevoking(null);
        }}
        onDone={() => {
          setRevoking(null);
          refresh();
        }}
        onShowHostTokens={() => {
          setRevoking(null);
          scrollToHostTokens();
        }}
      />
    </Card>
  );
}

/** The uses of the code a row expanded: last used, then the list (asked again while active). */
function ExpandedUses({
  id,
  code,
  now,
  onHide,
}: {
  readonly id: string;
  readonly code: EnrollmentCode;
  readonly now: number;
  readonly onHide: () => void;
}) {
  const { t } = useTranslation(['common', 'admin']);
  const uses = useEnrollmentUses(code.id, {
    refetchMs: code.state === 'active' ? EXPANDED_POLL_MS : false,
  });
  const agents = useHostAgents(code.kind === 'host');
  const list = uses.data?.data ?? [];
  const last = list[0] ?? null;
  return (
    <section
      id={id}
      className="enroll-expanded"
      aria-label={t('admin:enroll.uses.title')}
      data-testid="enroll-code-expanded"
      data-code-id={code.id}
    >
      <div className="admin-drawer__header">
        <h3 className="admin-panel__title">
          {t('admin:enroll.uses.title')}: <SafeText value={code.name} /> ·{' '}
          <span className="admin-code-word">{code.code_prefix}</span>
        </h3>
        <button
          type="button"
          className="control-button"
          onClick={onHide}
          data-testid="enroll-code-expanded-hide"
        >
          {t('admin:enroll.uses.hide')}
        </button>
      </div>
      {uses.isPending ? (
        <LoadingState variant="block" />
      ) : uses.isError ? (
        <ExpandedError error={uses.error} />
      ) : (
        <>
          <p className="admin-muted" data-testid="enroll-code-last-used">
            {t('admin:enroll.uses.lastUsed')}{' '}
            {last === null ? (
              t('admin:enroll.uses.never')
            ) : (
              <RelativeTimeCell iso={last.used_at} now={now} />
            )}
          </p>
          <UsesTable
            kind={code.kind}
            uses={list}
            reporting={code.kind === 'host' ? reportingOf(agents.data?.data) : null}
            now={now}
            caption={t('admin:enroll.uses.title')}
            truncated={list.length >= ENROLL_USES_LISTED}
          />
        </>
      )}
    </section>
  );
}

function ExpandedError({ error }: { readonly error: unknown }) {
  const refusal = enrollRefusal(error);
  return refusal === null ? (
    <ErrorState error={errorInfo(error)} />
  ) : (
    <RefusalNotice refusal={refusal} data-testid="enroll-uses-error" />
  );
}

// ---------------------------------------------------------------------------------------------
// The "Add hosts" drawer
// ---------------------------------------------------------------------------------------------

/** The form, then (created) the command once and the hosts that use it, live. */
function AddHostsDrawer({ onClose }: { readonly onClose: () => void }) {
  const { t } = useTranslation(['common', 'admin']);
  const [created, setCreated] = useState<EnrollmentCreated | null>(null);
  const close = useCallback((): void => {
    setCreated(null);
    onClose();
  }, [onClose]);
  return (
    <Drawer
      title={
        created === null ? (
          t('admin:enroll.host.title')
        ) : (
          <>
            {t('admin:enroll.host.createdTitle')}: <SafeText value={created.enrollment.name} />
          </>
        )
      }
      onClose={close}
      data-testid="enroll-host-drawer"
      footer={
        created === null ? undefined : (
          <button
            type="button"
            className="control-button"
            onClick={close}
            data-testid="enroll-done"
          >
            {t('admin:enroll.command.done')}
          </button>
        )
      }
    >
      {created === null ? (
        <AddHostsForm onCreated={setCreated} onCancel={close} />
      ) : (
        <>
          <CreatedCommand created={created} />
          <HostLive created={created} />
        </>
      )}
    </Drawer>
  );
}

function AddHostsForm({
  onCreated,
  onCancel,
}: {
  readonly onCreated: (created: EnrollmentCreated) => void;
  readonly onCancel: () => void;
}) {
  const { t } = useTranslation(['common', 'admin']);
  const teams = useTeams();
  const profiles = useProfileChoices();
  const [name, setName] = useState('');
  const [teamIds, setTeamIds] = useState<readonly string[]>([]);
  const [profileId, setProfileId] = useState('');
  const [maxUses, setMaxUses] = useState(String(ENROLL_MAX_USES_DEFAULT));
  const [hours, setHours] = useState(String(ENROLL_EXPIRY_HOURS_DEFAULT));
  const [apiUrl, setApiUrl] = useState(pageOrigin);
  const [shown, setShown] = useState(false);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const problems: Partial<Record<EnrollField, string>> = {};
  if (name.trim() === '' || name.trim().length > ENROLL_NAME_MAX) {
    problems.name = t('admin:enroll.form.nameError', { max: ENROLL_NAME_MAX });
  }
  if (teamIds.length > ENROLL_TEAMS_MAX) {
    problems.teams = t('admin:enroll.form.teamsError', { max: ENROLL_TEAMS_MAX });
  }
  if (!inRange(maxUses, ENROLL_MAX_USES_MAX)) {
    problems.max_uses = t('admin:enroll.form.maxUsesError', { max: ENROLL_MAX_USES_MAX });
  }
  if (!inRange(hours, ENROLL_EXPIRY_HOURS_MAX)) {
    problems.expires_in_hours = t('admin:enroll.form.expiryError', {
      max: ENROLL_EXPIRY_HOURS_MAX,
    });
  }
  if (!isEnrollApiUrl(apiUrl)) {
    problems.api_url = t('admin:enroll.error.field.api_url');
  }
  const refusal = enrollRefusal(error);
  const fieldError = (field: EnrollField): string | null => {
    if (shown && problems[field] !== undefined) return problems[field];
    if (refusal !== null && refusal.field === field) return t(refusal.key as never);
    return null;
  };
  const errorLine = (field: EnrollField, help: string) => {
    const message = fieldError(field);
    return message === null ? (
      <span className="admin-field__help">{help}</span>
    ) : (
      <span className="admin-error" role="alert" data-testid={`enroll-form-${field}-error`}>
        {message}
      </span>
    );
  };
  const submit = async (): Promise<void> => {
    setShown(true);
    setError(null);
    if (Object.keys(problems).length > 0) return;
    setPending(true);
    try {
      onCreated(
        await createEnrollmentCode({
          kind: 'host',
          name: name.trim(),
          ...(teamIds.length === 0 ? {} : { teams: [...teamIds] }),
          ...(profileId === '' ? {} : { profile_id: profileId }),
          max_uses: Number(maxUses),
          expires_in_hours: Number(hours),
          api_url: apiUrl.trim().replace(/\/+$/, ''),
        }),
      );
    } catch (failure) {
      setError(failure);
    } finally {
      setPending(false);
    }
  };
  const teamRows = teams.data?.data ?? [];
  return (
    <form
      className="enroll-form"
      noValidate
      onSubmit={(event) => {
        event.preventDefault();
        void submit();
      }}
      data-testid="enroll-host-form"
    >
      <p className="admin-note">{t('admin:enroll.host.intro')}</p>
      <div className="admin-form-grid">
        <label className="admin-field">
          <span className="admin-field__label">{t('admin:enroll.form.name')}</span>
          <input
            className="admin-input"
            maxLength={ENROLL_NAME_MAX}
            value={name}
            required
            aria-invalid={fieldError('name') !== null}
            onChange={(e) => {
              setName(e.target.value);
            }}
            data-testid="enroll-form-name"
          />
          {errorLine('name', t('admin:enroll.form.nameHelp'))}
        </label>
        <label className="admin-field">
          <span className="admin-field__label">{t('admin:enroll.form.maxUses')}</span>
          <input
            className="admin-input"
            inputMode="numeric"
            value={maxUses}
            aria-invalid={fieldError('max_uses') !== null}
            onChange={(e) => {
              setMaxUses(e.target.value.replace(/[^0-9]/g, '').slice(0, 4));
            }}
            data-testid="enroll-form-max-uses"
          />
          {errorLine(
            'max_uses',
            t('admin:enroll.form.maxUsesHelp', {
              max: ENROLL_MAX_USES_MAX,
              default: ENROLL_MAX_USES_DEFAULT,
            }),
          )}
        </label>
        <label className="admin-field">
          <span className="admin-field__label">{t('admin:enroll.form.expiry')}</span>
          <input
            className="admin-input"
            inputMode="numeric"
            value={hours}
            aria-invalid={fieldError('expires_in_hours') !== null}
            onChange={(e) => {
              setHours(e.target.value.replace(/[^0-9]/g, '').slice(0, 3));
            }}
            data-testid="enroll-form-expiry"
          />
          {errorLine(
            'expires_in_hours',
            t('admin:enroll.form.expiryHelp', {
              max: ENROLL_EXPIRY_HOURS_MAX,
              default: ENROLL_EXPIRY_HOURS_DEFAULT,
            }),
          )}
        </label>
        <label className="admin-field">
          <span className="admin-field__label">{t('admin:enroll.form.apiUrl')}</span>
          <input
            className="admin-input admin-input--mono"
            value={apiUrl}
            aria-invalid={fieldError('api_url') !== null}
            onChange={(e) => {
              setApiUrl(e.target.value);
            }}
            data-testid="enroll-form-api-url"
          />
          {errorLine('api_url', t('admin:enroll.form.apiUrlHelp'))}
        </label>
      </div>
      <div
        className="admin-field"
        role="group"
        aria-label={t('admin:enroll.form.teams')}
        data-testid="enroll-form-teams"
      >
        <span className="admin-field__label">{t('admin:enroll.form.teams')}</span>
        {teamRows.length === 0 ? (
          <span className="admin-field__help">{t('admin:enroll.form.noTeamsYet')}</span>
        ) : (
          teamRows.map((team) => (
            <label key={team.id} className="admin-field--inline">
              <input
                type="checkbox"
                checked={teamIds.includes(team.id)}
                disabled={!teamIds.includes(team.id) && teamIds.length >= ENROLL_TEAMS_MAX}
                onChange={(e) => {
                  const on = e.target.checked;
                  setTeamIds((prev) =>
                    on ? [...prev, team.id] : prev.filter((id) => id !== team.id),
                  );
                }}
                data-testid="enroll-form-team"
              />
              <SafeText value={team.name} />
            </label>
          ))
        )}
        {errorLine('teams', t('admin:enroll.form.teamsHelp', { max: ENROLL_TEAMS_MAX }))}
      </div>
      <div className="admin-field">
        <span className="admin-field__label">{t('admin:enroll.form.profile')}</span>
        <Select<string>
          ariaLabel={t('admin:enroll.form.profile')}
          value={profileId}
          options={profiles.options}
          onChange={setProfileId}
          searchable
          width="block"
          data-testid="enroll-form-profile"
        />
        {errorLine('profile_id', t('admin:enroll.form.profileHelp'))}
      </div>
      {refusal !== null && refusal.field === null ? (
        <RefusalNotice refusal={refusal} data-testid="enroll-form-error" />
      ) : refusal === null && error !== null ? (
        <ErrorState error={errorInfo(error)} data-testid="enroll-form-error" />
      ) : null}
      <div className="admin-actions">
        <button
          type="submit"
          className="control-button control-button--primary"
          disabled={pending}
          data-testid="enroll-form-submit"
        >
          {pending ? t('admin:enroll.form.creating') : t('admin:enroll.form.createHost')}
        </button>
        <button type="button" className="control-button" onClick={onCancel}>
          {t('admin:enroll.form.cancel')}
        </button>
      </div>
    </form>
  );
}

/** The live part of a created host code: the counter and the hosts that used it. */
function HostLive({ created }: { readonly created: EnrollmentCreated }) {
  const { t } = useTranslation(['common', 'admin']);
  const id = created.enrollment.id;
  const now = useClock(1_000);
  const codes = useEnrollmentCodes(null, { refetchMs: ENROLL_LIVE_POLL_MS });
  const code = codes.data?.data.find((row) => row.id === id) ?? created.enrollment;
  const active = code.state === 'active';
  const uses = useEnrollmentUses(id, { refetchMs: active ? ENROLL_LIVE_POLL_MS : false });
  const agents = useHostAgents(true, HOSTS_POLL_MS);
  const list = uses.data?.data ?? [];
  const reporting = reportingOf(agents.isError ? undefined : agents.data?.data);
  const reportingCount =
    reporting === null
      ? null
      : list.filter((use) => use.entity_id !== null && reporting.get(use.entity_id) === true)
          .length;
  // The counter is a polite live region: a new host is read out once.
  const used = Math.max(code.uses, list.length);
  return (
    <section
      className="enroll-live"
      aria-label={t('admin:enroll.live.title')}
      data-testid="enroll-live"
    >
      <h3 className="admin-panel__title">{t('admin:enroll.live.title')}</h3>
      <UsesCounter code={code} used={used} reporting={reportingCount} now={now} />
      {uses.isError ? (
        <ExpandedError error={uses.error} />
      ) : (
        <UsesTable
          kind="host"
          uses={list}
          reporting={reporting}
          now={now}
          caption={t('admin:enroll.live.title')}
          truncated={list.length >= ENROLL_USES_LISTED}
        />
      )}
    </section>
  );
}

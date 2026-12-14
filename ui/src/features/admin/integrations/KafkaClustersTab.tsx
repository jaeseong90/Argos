// SPDX-License-Identifier: Apache-2.0
//
// Administration > Integrations > Kafka clusters (docs/27 §3.3, §4, ADR-0011 C-335): the Kafka
// and MSK clusters Argos reads over the Admin API, with each one's last poll (state, reason,
// hint, cluster id and broker count) and the form: bootstrap servers, security (PLAINTEXT, SSL,
// SASL with SCRAM-SHA-512/256 or PLAIN and a write-only password, AWS MSK IAM with an optional
// role), a CA certificate (pasted or read from a PEM file in the browser) and host name check,
// the topic and group include and exclude patterns, the watched topics with the idle seconds
// each may stay without new messages, the stall window, the expected broker count, the poll
// interval, the environment and the teams. "Test connection" runs the read-only steps (connect,
// topics, offsets, groups, configs) and shows each with its reason. Administrators only.
import { useQueryClient } from '@tanstack/react-query';
import { useMemo, useState, type ChangeEvent, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import {
  createKafkaCluster,
  deleteKafkaCluster,
  KAFKA_BOOTSTRAP_MAX,
  KAFKA_CA_BUNDLE_MAX_BYTES,
  KAFKA_CLUSTERS_MAX,
  KAFKA_DEFAULT_IDLE,
  KAFKA_DEFAULT_INTERVAL,
  KAFKA_DEFAULT_STALL,
  KAFKA_EXPECTED_BROKERS_MAX,
  KAFKA_IDLE_MAX,
  KAFKA_IDLE_MIN,
  KAFKA_INTERVAL_MAX,
  KAFKA_INTERVAL_MIN,
  KAFKA_SASL_MECHANISMS,
  KAFKA_SECURITY_PROTOCOLS,
  KAFKA_STALL_MAX,
  KAFKA_STALL_MIN,
  KAFKA_WATCHED_TOPICS_MAX,
  kafkaClusterKeys,
  testKafkaCluster,
  testSavedKafkaCluster,
  updateKafkaCluster,
  useKafkaClusterConfigs,
  usesPassword,
  usesSasl,
  usesTls,
  type KafkaClusterConfig,
  type KafkaClusterRequest,
  type KafkaClusterTestResult,
  type KafkaSaslMechanism,
  type KafkaSecurityProtocol,
} from '../../../api/admin/kafkaClusters';
import { errorInfo, isApiError } from '../../../api/errors';
import { useTeams } from '../../../api/teams';
import { Card } from '../../../components/Card';
import { DataTable, type DataTableColumn } from '../../../components/DataTable';
import { EmptyState } from '../../../components/EmptyState';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { PageHeader } from '../../../components/PageHeader';
import { RowActions } from '../../../components/RowActions';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';
import { useClock } from '../../../state/useTimeRange';
import { useKafkaReason } from '../../infra/parts';
import { RelativeTimeCell } from '../common/cells';
import { ConfirmDialog } from '../common/ConfirmDialog';

import { Drawer, StatusPill } from './parts';

/** Example values shown in empty fields (syntax, not translated). */
const BOOTSTRAP_EXAMPLE = 'b-1.kafka.internal:9096, b-2.kafka.internal:9096';
const PEM_EXAMPLE = '-----BEGIN CERTIFICATE-----';

type PillStatus = 'ok' | 'warning' | 'critical' | 'unknown';

function healthPill(state: KafkaClusterConfig['health']['state']): PillStatus {
  switch (state) {
    case 'ok':
      return 'ok';
    case 'warning':
      return 'warning';
    case 'critical':
      return 'critical';
    default:
      return 'unknown';
  }
}

function stepPill(status: string): PillStatus {
  return status === 'ok'
    ? 'ok'
    : status === 'warning'
      ? 'warning'
      : status === 'failed'
        ? 'critical'
        : 'unknown';
}

export function KafkaClustersTab({ tabs }: { readonly tabs: ReactNode }) {
  const { t } = useTranslation(['integrations', 'admin', 'infra']);
  const queryClient = useQueryClient();
  const clusters = useKafkaClusterConfigs();
  const reason = useKafkaReason();
  const now = useClock();
  const [editing, setEditing] = useState<{ readonly cluster: KafkaClusterConfig | null } | null>(
    null,
  );
  const [deleting, setDeleting] = useState<KafkaClusterConfig | null>(null);
  const [deletePending, setDeletePending] = useState(false);
  const [deleteError, setDeleteError] = useState<unknown>(null);
  const list = clusters.data?.data ?? [];
  const atLimit = list.length >= KAFKA_CLUSTERS_MAX;
  const refresh = (): void => {
    void queryClient.invalidateQueries({ queryKey: kafkaClusterKeys.all() });
  };

  const columns = useMemo(
    (): DataTableColumn<KafkaClusterConfig>[] => [
      {
        id: 'name',
        header: t('infra:kafkaAdmin.column.name'),
        value: (row) => row.name,
        grow: 1,
        render: (row) => (
          <span className="infra-list-rows">
            <SafeText value={row.name} />
            <span className="admin-muted">
              <SafeText value={row.bootstrap_servers.join(', ')} mono maxLines={1} />
            </span>
          </span>
        ),
      },
      {
        id: 'security',
        header: t('infra:kafkaAdmin.column.security'),
        value: (row) => row.security_protocol,
        width: 170,
        render: (row) => (
          <span className="infra-list-rows">
            <span>
              {t(`infra:kafkaAdmin.protocol.${row.security_protocol as KafkaSecurityProtocol}`)}
            </span>
            {row.sasl_mechanism === null ? null : (
              <span className="admin-muted">
                {t(`infra:kafkaAdmin.mechanism.${row.sasl_mechanism as KafkaSaslMechanism}`)}
              </span>
            )}
          </span>
        ),
      },
      {
        id: 'env',
        header: t('infra:kafka.column.env'),
        value: (row) => row.env,
        width: 100,
        render: (row) => <SafeText value={row.env} />,
      },
      {
        id: 'status',
        header: t('infra:kafkaAdmin.column.status'),
        value: (row) => row.health.state,
        width: 260,
        render: (row) => (
          <span
            className="infra-list-rows"
            data-testid="infra-kafka-admin-status"
            data-state={row.health.state}
          >
            <StatusPill
              status={healthPill(row.health.state)}
              label={t(`infra:kafkaAdmin.health.${row.health.state}`)}
            />
            {row.health.reason === null ? null : (
              <span data-testid="infra-kafka-admin-reason">{reason(row.health.reason)}</span>
            )}
            {row.health.hint === null ? null : (
              <span className="admin-muted">{row.health.hint}</span>
            )}
          </span>
        ),
      },
      {
        id: 'watched',
        header: t('infra:kafkaAdmin.column.watched'),
        value: (row) => row.watched_topics.length,
        kind: 'count',
        width: 110,
      },
      {
        id: 'last',
        header: t('infra:kafkaAdmin.column.lastPoll'),
        value: (row) => row.health.last_run_at,
        width: 120,
        timeZone: false,
        render: (row) => <RelativeTimeCell iso={row.health.last_run_at} now={now} />,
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
            primary={{
              label: t('infra:common.edit'),
              onClick: () => {
                setEditing({ cluster: row });
              },
              'data-testid': 'infra-kafka-admin-edit',
            }}
            items={[
              {
                label: t('infra:common.delete'),
                danger: true,
                onClick: () => {
                  setDeleteError(null);
                  setDeleting(row);
                },
                'data-testid': 'infra-kafka-admin-delete',
              },
            ]}
          />
        ),
      },
    ],
    [t, reason, now],
  );

  const screenState = clusters.isPending
    ? 'loading'
    : clusters.isError
      ? 'error'
      : list.length === 0
        ? 'empty'
        : 'ready';

  return (
    <section
      className="admin-page"
      aria-labelledby="infra-kafka-admin-title"
      data-testid="infra-kafka-admin-tab"
      data-state={screenState}
    >
      <PageHeader
        titleId="infra-kafka-admin-title"
        title={t('infra:kafkaAdmin.title')}
        description={t('infra:kafkaAdmin.description')}
        meta={
          screenState === 'ready' ? (
            <span className="admin-muted">
              {t('infra:kafkaAdmin.limit', { count: list.length, max: KAFKA_CLUSTERS_MAX })}
            </span>
          ) : undefined
        }
        actions={
          <button
            type="button"
            className="control-button control-button--primary"
            disabled={atLimit || clusters.isPending}
            onClick={() => {
              setEditing({ cluster: null });
            }}
            data-testid="infra-kafka-admin-add"
          >
            {t('infra:kafkaAdmin.add')}
          </button>
        }
      />
      {tabs}
      <Card className="admin-table-card" flush aria-label={t('infra:kafkaAdmin.title')}>
        {screenState === 'loading' ? (
          <div className="admin-table-card__state">
            <LoadingState variant="table" />
          </div>
        ) : screenState === 'error' ? (
          <div className="admin-table-card__state">
            <ErrorState
              error={errorInfo(clusters.error)}
              onRetry={() => {
                void clusters.refetch();
              }}
              data-testid="infra-kafka-admin-error"
            />
          </div>
        ) : screenState === 'empty' ? (
          <div className="admin-table-card__state">
            <EmptyState
              title={t('infra:kafkaAdmin.empty.title')}
              description={t('infra:kafkaAdmin.empty.description')}
              data-testid="infra-kafka-admin-empty"
            />
          </div>
        ) : (
          <DataTable
            tableId="infra-kafka-admin"
            caption={t('infra:kafkaAdmin.title')}
            columns={columns}
            rows={list}
            rowKey={(row) => row.id}
            dataComplete
            rowAttributes={(row) => ({ 'data-cluster-id': row.id })}
          />
        )}
      </Card>
      {editing === null ? null : (
        <KafkaClusterForm
          cluster={editing.cluster}
          onClose={() => {
            setEditing(null);
          }}
          onSaved={() => {
            setEditing(null);
            refresh();
          }}
        />
      )}
      <ConfirmDialog
        open={deleting !== null}
        title={t('infra:kafkaAdmin.delete.title')}
        impact={t('infra:kafkaAdmin.delete.impact')}
        okLabel={t('infra:common.delete')}
        pending={deletePending}
        error={deleteError}
        onCancel={() => {
          setDeleting(null);
        }}
        onOk={() => {
          if (deleting === null) return;
          setDeletePending(true);
          setDeleteError(null);
          void deleteKafkaCluster(deleting.id)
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
      </ConfirmDialog>
    </section>
  );
}

// ---------------------------------------------------------------------------------------------
// Form
// ---------------------------------------------------------------------------------------------

export interface WatchedRow {
  readonly pattern: string;
  readonly regex: boolean;
  readonly maxIdle: string;
}

export interface KafkaFormState {
  readonly name: string;
  readonly enabled: boolean;
  readonly env: string;
  /** Bootstrap servers separated by commas, spaces or lines. */
  readonly bootstrap: string;
  readonly protocol: KafkaSecurityProtocol;
  readonly mechanism: KafkaSaslMechanism;
  readonly username: string;
  readonly password: string;
  readonly awsRoleArn: string;
  readonly mskArn: string;
  readonly caBundle: string;
  readonly verifyHostname: boolean;
  readonly topicInclude: string;
  readonly topicExclude: string;
  readonly groupInclude: string;
  readonly groupExclude: string;
  readonly watched: readonly WatchedRow[];
  readonly stallWindow: string;
  readonly expectedBrokers: string;
  readonly interval: string;
  readonly teamIds: readonly string[];
}

export function initialKafkaForm(cluster: KafkaClusterConfig | null): KafkaFormState {
  if (cluster === null) {
    return {
      name: '',
      enabled: true,
      env: '',
      bootstrap: '',
      protocol: 'sasl_ssl',
      mechanism: 'scram_sha_512',
      username: '',
      password: '',
      awsRoleArn: '',
      mskArn: '',
      caBundle: '',
      verifyHostname: true,
      topicInclude: '',
      topicExclude: '',
      groupInclude: '',
      groupExclude: '',
      watched: [],
      stallWindow: String(KAFKA_DEFAULT_STALL),
      expectedBrokers: '',
      interval: String(KAFKA_DEFAULT_INTERVAL),
      teamIds: [],
    };
  }
  const text = (v: string | null): string => v ?? '';
  return {
    name: text(cluster.name),
    enabled: cluster.enabled,
    env: text(cluster.env),
    bootstrap: cluster.bootstrap_servers.map(String).join(', '),
    protocol: cluster.security_protocol as KafkaSecurityProtocol,
    mechanism: (cluster.sasl_mechanism ?? 'scram_sha_512') as KafkaSaslMechanism,
    username: text(cluster.username),
    password: '',
    awsRoleArn: text(cluster.aws_role_arn),
    mskArn: text(cluster.msk_cluster_arn),
    caBundle: text(cluster.ca_bundle),
    verifyHostname: cluster.tls_verify_hostname,
    topicInclude: text(cluster.topic_include),
    topicExclude: text(cluster.topic_exclude),
    groupInclude: text(cluster.group_include),
    groupExclude: text(cluster.group_exclude),
    watched: cluster.watched_topics.map((w) => ({
      pattern: String(w.pattern),
      regex: w.regex,
      maxIdle: String(w.max_idle_seconds),
    })),
    stallWindow: String(cluster.stall_window_seconds),
    expectedBrokers: cluster.expected_brokers === null ? '' : String(cluster.expected_brokers),
    interval: String(cluster.interval_seconds),
    teamIds: cluster.team_ids,
  };
}

const BOOTSTRAP = /^[A-Za-z0-9.-]+:\d{1,5}$|^\[[0-9A-Fa-f:]+\]:\d{1,5}$/;
const TOPIC_NAME = /^[A-Za-z0-9._-]{1,249}$/;

function splitList(text: string): string[] {
  return text
    .split(/[\s,]+/)
    .map((v) => v.trim())
    .filter((v) => v !== '');
}

function validRegex(value: string): boolean {
  if (value.trim() === '') return true;
  if (value.length > 256) return false;
  try {
    new RegExp(value);
    return true;
  } catch {
    return false;
  }
}

function inRange(value: string, min: number, max: number): boolean {
  const n = Number(value);
  return Number.isInteger(n) && n >= min && n <= max;
}

/** Problems the browser can see before asking the server (field → i18n key). */
export function kafkaFormProblems(
  s: KafkaFormState,
  cluster: KafkaClusterConfig | null,
): Partial<Record<string, string>> {
  const out: Partial<Record<string, string>> = {};
  if (s.name.trim() === '' || s.name.trim().length > 64) out.name = 'infra:kafkaAdmin.error.name';
  const servers = splitList(s.bootstrap);
  if (servers.length === 0 || servers.length > KAFKA_BOOTSTRAP_MAX) {
    out.bootstrap = 'infra:kafkaAdmin.error.bootstrap';
  } else if (servers.some((v) => !BOOTSTRAP.test(v))) {
    out.bootstrap = 'infra:kafkaAdmin.error.bootstrapFormat';
  }
  if (usesSasl(s.protocol)) {
    if (s.mechanism === 'aws_msk_iam' && s.protocol !== 'sasl_ssl') {
      out.mechanism = 'infra:kafkaAdmin.error.iamNeedsSsl';
    }
    if (usesPassword(s.mechanism)) {
      if (s.username.trim() === '') out.username = 'infra:kafkaAdmin.error.username';
      if (s.password === '' && (cluster === null || !cluster.password_set)) {
        out.password = 'infra:kafkaAdmin.error.password';
      }
    }
  }
  if (usesTls(s.protocol) && s.caBundle.trim() !== '') {
    if (!s.caBundle.includes('-----BEGIN CERTIFICATE-----')) {
      out.caBundle = 'infra:kafkaAdmin.error.caBundle';
    } else if (new TextEncoder().encode(s.caBundle).length > KAFKA_CA_BUNDLE_MAX_BYTES) {
      out.caBundle = 'infra:kafkaAdmin.error.caBundleSize';
    }
  }
  for (const field of ['topicInclude', 'topicExclude', 'groupInclude', 'groupExclude'] as const) {
    if (!validRegex(s[field])) out[field] = 'infra:kafkaAdmin.error.regex';
  }
  if (s.watched.length > KAFKA_WATCHED_TOPICS_MAX) {
    out.watched = 'infra:kafkaAdmin.error.watchedMax';
  } else if (
    s.watched.some(
      (w) =>
        w.pattern.trim() === '' ||
        (w.regex ? !validRegex(w.pattern) : !TOPIC_NAME.test(w.pattern.trim())) ||
        !inRange(w.maxIdle, KAFKA_IDLE_MIN, KAFKA_IDLE_MAX),
    )
  ) {
    out.watched = 'infra:kafkaAdmin.error.watched';
  }
  if (!inRange(s.interval, KAFKA_INTERVAL_MIN, KAFKA_INTERVAL_MAX)) {
    out.interval = 'infra:kafkaAdmin.error.interval';
  }
  if (!inRange(s.stallWindow, KAFKA_STALL_MIN, KAFKA_STALL_MAX)) {
    out.stallWindow = 'infra:kafkaAdmin.error.stallWindow';
  }
  if (s.expectedBrokers !== '' && !inRange(s.expectedBrokers, 1, KAFKA_EXPECTED_BROKERS_MAX)) {
    out.expectedBrokers = 'infra:kafkaAdmin.error.expectedBrokers';
  }
  return out;
}

/** The request of the form (an empty password keeps the stored one). */
export function toKafkaRequest(s: KafkaFormState): KafkaClusterRequest {
  const sasl = usesSasl(s.protocol);
  const tls = usesTls(s.protocol);
  const body: KafkaClusterRequest = {
    name: s.name.trim(),
    enabled: s.enabled,
    bootstrap_servers: splitList(s.bootstrap),
    security_protocol: s.protocol,
    interval_seconds: Number(s.interval),
    stall_window_seconds: Number(s.stallWindow),
    team_ids: [...s.teamIds],
    watched_topics: s.watched.map((w) => ({
      ...(w.regex ? { regex: w.pattern } : { topic: w.pattern.trim() }),
      max_idle_seconds: Number(w.maxIdle),
    })),
  };
  if (s.env.trim() !== '') body.env = s.env.trim();
  if (sasl) {
    body.sasl_mechanism = s.mechanism;
    if (usesPassword(s.mechanism)) {
      body.username = s.username.trim();
      if (s.password !== '') body.password = s.password;
    }
    if (s.mechanism === 'aws_msk_iam' && s.awsRoleArn.trim() !== '') {
      body.aws_role_arn = s.awsRoleArn.trim();
    }
  }
  if (tls) {
    body.tls_verify_hostname = s.verifyHostname;
    if (s.caBundle.trim() !== '') body.ca_bundle = s.caBundle;
  }
  if (s.mskArn.trim() !== '') body.msk_cluster_arn = s.mskArn.trim();
  if (s.topicInclude.trim() !== '') body.topic_include = s.topicInclude;
  if (s.topicExclude.trim() !== '') body.topic_exclude = s.topicExclude;
  if (s.groupInclude.trim() !== '') body.group_include = s.groupInclude;
  if (s.groupExclude.trim() !== '') body.group_exclude = s.groupExclude;
  if (s.expectedBrokers !== '') body.expected_brokers = Number(s.expectedBrokers);
  return body;
}

const SERVER_FIELDS: Readonly<Record<string, string>> = {
  bootstrap: 'bootstrap_servers',
  mechanism: 'sasl_mechanism',
  awsRoleArn: 'aws_role_arn',
  mskArn: 'msk_cluster_arn',
  caBundle: 'ca_bundle',
  topicInclude: 'topic_include',
  topicExclude: 'topic_exclude',
  groupInclude: 'group_include',
  groupExclude: 'group_exclude',
  watched: 'watched_topics',
  stallWindow: 'stall_window_seconds',
  expectedBrokers: 'expected_brokers',
  interval: 'interval_seconds',
  teamIds: 'team_ids',
};

function Field({
  label,
  help,
  error,
  children,
}: {
  readonly label: string;
  readonly help?: ReactNode;
  readonly error?: string | null;
  readonly children: ReactNode;
}) {
  return (
    <label className="admin-field">
      <span className="admin-field__label">{label}</span>
      {children}
      {error ? (
        <span className="admin-error" role="alert">
          {error}
        </span>
      ) : help === undefined ? null : (
        <span className="admin-field__help">{help}</span>
      )}
    </label>
  );
}

export function KafkaClusterForm({
  cluster,
  onClose,
  onSaved,
}: {
  readonly cluster: KafkaClusterConfig | null;
  readonly onClose: () => void;
  readonly onSaved: () => void;
}) {
  const { t } = useTranslation(['integrations', 'infra']);
  const teams = useTeams();
  const [s, setS] = useState<KafkaFormState>(() => initialKafkaForm(cluster));
  const [shown, setShown] = useState(false);
  const [saving, setSaving] = useState(false);
  const [testing, setTesting] = useState(false);
  const [result, setResult] = useState<KafkaClusterTestResult | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [fileError, setFileError] = useState(false);
  const set = (patch: Partial<KafkaFormState>): void => {
    setS((prev) => ({ ...prev, ...patch }));
  };
  const problems = kafkaFormProblems(s, cluster);
  const problem = (field: string): string | null => {
    const key = problems[field];
    if (shown && key !== undefined) return t(key as never);
    if (isApiError(error)) {
      const serverField = SERVER_FIELDS[field] ?? field;
      const detail = error.details.find((d) => d.field === serverField);
      if (detail !== undefined) {
        return t('infra:kafkaAdmin.error.server', { reason: detail.reason });
      }
    }
    return null;
  };
  const watchedProblem = problem('watched');
  const generalError =
    error !== null && !(isApiError(error) && error.details.some((d) => d.field !== null))
      ? error
      : null;
  const tls = usesTls(s.protocol);
  const sasl = usesSasl(s.protocol);

  const runTest = async (): Promise<void> => {
    setShown(true);
    setError(null);
    setResult(null);
    if (Object.keys(problems).length > 0) return;
    setTesting(true);
    try {
      const body = toKafkaRequest(s);
      setResult(
        cluster === null
          ? await testKafkaCluster(body)
          : await testSavedKafkaCluster(cluster.id, body),
      );
    } catch (failure) {
      setError(failure);
    } finally {
      setTesting(false);
    }
  };

  const save = async (): Promise<void> => {
    setShown(true);
    setError(null);
    if (Object.keys(problems).length > 0) return;
    setSaving(true);
    try {
      const body = toKafkaRequest(s);
      if (cluster === null) {
        await createKafkaCluster(body);
      } else {
        await updateKafkaCluster(cluster.id, body);
      }
      setS((prev) => ({ ...prev, password: '' }));
      onSaved();
    } catch (failure) {
      setError(failure);
    } finally {
      setSaving(false);
    }
  };

  const readCa = (event: ChangeEvent<HTMLInputElement>): void => {
    const file = event.target.files?.[0];
    setFileError(false);
    if (file === undefined) return;
    if (file.size > KAFKA_CA_BUNDLE_MAX_BYTES) {
      setFileError(true);
      return;
    }
    void file.text().then(
      (text) => {
        set({ caBundle: text });
      },
      () => {
        setFileError(true);
      },
    );
  };

  const setWatched = (index: number, patch: Partial<WatchedRow>): void => {
    setS((prev) => ({
      ...prev,
      watched: prev.watched.map((w, i) => (i === index ? { ...w, ...patch } : w)),
    }));
  };

  return (
    <Drawer
      title={
        cluster === null ? (
          t('infra:kafkaAdmin.form.createTitle')
        ) : (
          <>
            <SafeText value={cluster.name} /> · {t('infra:kafkaAdmin.form.editTitle')}
          </>
        )
      }
      onClose={onClose}
      data-testid="infra-kafka-admin-form"
      footer={
        <>
          <button
            type="button"
            className="control-button"
            disabled={testing || saving}
            onClick={() => {
              void runTest();
            }}
            data-testid="infra-kafka-admin-test"
          >
            {testing ? t('infra:common.testing') : t('infra:common.test')}
          </button>
          <button
            type="button"
            className="control-button control-button--primary"
            disabled={saving || testing}
            onClick={() => {
              void save();
            }}
            data-testid="infra-kafka-admin-save"
          >
            {saving ? t('infra:common.saving') : t('infra:common.save')}
          </button>
          <button type="button" className="control-button" onClick={onClose}>
            {t('infra:common.cancel')}
          </button>
        </>
      }
    >
      <div className="admin-form-grid">
        <Field label={t('infra:kafkaAdmin.form.name')} error={problem('name')}>
          <input
            className="admin-input"
            maxLength={64}
            value={s.name}
            onChange={(e) => {
              set({ name: e.target.value });
            }}
            data-testid="infra-kafka-admin-name"
          />
        </Field>
        <label className="admin-field--inline">
          <input
            type="checkbox"
            checked={s.enabled}
            onChange={(e) => {
              set({ enabled: e.target.checked });
            }}
            data-testid="infra-kafka-admin-enabled"
          />
          {t('infra:kafkaAdmin.form.enabled')}
        </label>
        <Field
          label={t('infra:kafkaAdmin.form.bootstrap')}
          help={t('infra:kafkaAdmin.form.bootstrapHelp')}
          error={problem('bootstrap')}
        >
          <input
            className="admin-input admin-input--mono"
            value={s.bootstrap}
            placeholder={BOOTSTRAP_EXAMPLE}
            onChange={(e) => {
              set({ bootstrap: e.target.value });
            }}
            data-testid="infra-kafka-admin-bootstrap"
          />
        </Field>
        <Field label={t('infra:kafkaAdmin.form.protocol')} error={problem('protocol')}>
          <select
            className="admin-select"
            value={s.protocol}
            onChange={(e) => {
              set({ protocol: e.target.value as KafkaSecurityProtocol });
            }}
            data-testid="infra-kafka-admin-protocol"
          >
            {KAFKA_SECURITY_PROTOCOLS.map((p) => (
              <option key={p} value={p}>
                {t(`infra:kafkaAdmin.protocol.${p}`)}
              </option>
            ))}
          </select>
        </Field>
        {sasl ? (
          <Field label={t('infra:kafkaAdmin.form.mechanism')} error={problem('mechanism')}>
            <select
              className="admin-select"
              value={s.mechanism}
              onChange={(e) => {
                set({ mechanism: e.target.value as KafkaSaslMechanism });
              }}
              data-testid="infra-kafka-admin-mechanism"
            >
              {KAFKA_SASL_MECHANISMS.map((m) => (
                <option key={m} value={m}>
                  {t(`infra:kafkaAdmin.mechanism.${m}`)}
                </option>
              ))}
            </select>
          </Field>
        ) : null}
        {sasl && usesPassword(s.mechanism) ? (
          <>
            <Field label={t('infra:kafkaAdmin.form.username')} error={problem('username')}>
              <input
                className="admin-input"
                autoComplete="off"
                maxLength={256}
                value={s.username}
                onChange={(e) => {
                  set({ username: e.target.value });
                }}
                data-testid="infra-kafka-admin-username"
              />
            </Field>
            <Field
              label={t('infra:kafkaAdmin.form.password')}
              help={
                cluster?.password_set === true
                  ? t('infra:kafkaAdmin.form.passwordKeep')
                  : t('infra:kafkaAdmin.form.passwordHelp')
              }
              error={problem('password')}
            >
              <input
                className="admin-input"
                type="password"
                autoComplete="new-password"
                value={s.password}
                onChange={(e) => {
                  set({ password: e.target.value });
                }}
                data-testid="infra-kafka-admin-password"
              />
            </Field>
          </>
        ) : null}
        {sasl && s.mechanism === 'aws_msk_iam' ? (
          <Field
            label={t('infra:kafkaAdmin.form.awsRoleArn')}
            help={t('infra:kafkaAdmin.form.awsRoleArnHelp')}
            error={problem('awsRoleArn')}
          >
            <input
              className="admin-input admin-input--mono"
              value={s.awsRoleArn}
              onChange={(e) => {
                set({ awsRoleArn: e.target.value });
              }}
              data-testid="infra-kafka-admin-role-arn"
            />
          </Field>
        ) : null}
        <Field
          label={t('infra:kafkaAdmin.form.mskArn')}
          help={t('infra:kafkaAdmin.form.mskArnHelp')}
          error={problem('mskArn')}
        >
          <input
            className="admin-input admin-input--mono"
            value={s.mskArn}
            onChange={(e) => {
              set({ mskArn: e.target.value });
            }}
            data-testid="infra-kafka-admin-msk-arn"
          />
        </Field>
        {tls ? (
          <>
            <Field
              label={t('infra:kafkaAdmin.form.caBundle')}
              help={t('infra:kafkaAdmin.form.caBundleHelp')}
              error={fileError ? t('infra:kafkaAdmin.error.caBundleFile') : problem('caBundle')}
            >
              <textarea
                className="admin-input admin-input--mono"
                rows={4}
                value={s.caBundle}
                placeholder={PEM_EXAMPLE}
                onChange={(e) => {
                  set({ caBundle: e.target.value });
                }}
                data-testid="infra-kafka-admin-ca"
              />
            </Field>
            <label className="admin-field">
              <span className="admin-field__label">{t('infra:kafkaAdmin.form.caFile')}</span>
              <input
                type="file"
                accept=".pem,.crt,.cer"
                onChange={readCa}
                data-testid="infra-kafka-admin-ca-file"
              />
            </label>
            <label className="admin-field--inline">
              <input
                type="checkbox"
                checked={s.verifyHostname}
                onChange={(e) => {
                  set({ verifyHostname: e.target.checked });
                }}
                data-testid="infra-kafka-admin-verify-hostname"
              />
              {t('infra:kafkaAdmin.form.verifyHostname')}
            </label>
          </>
        ) : null}
        <Field
          label={t('infra:kafkaAdmin.form.topicInclude')}
          help={t('infra:kafkaAdmin.form.patternHelp')}
          error={problem('topicInclude')}
        >
          <input
            className="admin-input admin-input--mono"
            maxLength={256}
            value={s.topicInclude}
            onChange={(e) => {
              set({ topicInclude: e.target.value });
            }}
            data-testid="infra-kafka-admin-topic-include"
          />
        </Field>
        <Field label={t('infra:kafkaAdmin.form.topicExclude')} error={problem('topicExclude')}>
          <input
            className="admin-input admin-input--mono"
            maxLength={256}
            value={s.topicExclude}
            onChange={(e) => {
              set({ topicExclude: e.target.value });
            }}
            data-testid="infra-kafka-admin-topic-exclude"
          />
        </Field>
        <Field label={t('infra:kafkaAdmin.form.groupInclude')} error={problem('groupInclude')}>
          <input
            className="admin-input admin-input--mono"
            maxLength={256}
            value={s.groupInclude}
            onChange={(e) => {
              set({ groupInclude: e.target.value });
            }}
            data-testid="infra-kafka-admin-group-include"
          />
        </Field>
        <Field label={t('infra:kafkaAdmin.form.groupExclude')} error={problem('groupExclude')}>
          <input
            className="admin-input admin-input--mono"
            maxLength={256}
            value={s.groupExclude}
            onChange={(e) => {
              set({ groupExclude: e.target.value });
            }}
            data-testid="infra-kafka-admin-group-exclude"
          />
        </Field>
      </div>
      <fieldset className="admin-panel" data-testid="infra-kafka-admin-watched">
        <legend className="admin-field__label">{t('infra:kafkaAdmin.form.watched')}</legend>
        <p className="admin-field__help">{t('infra:kafkaAdmin.form.watchedHelp')}</p>
        {s.watched.map((w, index) => (
          <div key={index} className="infra-toolbar" data-testid="infra-kafka-admin-watched-row">
            <input
              className="admin-input admin-input--mono"
              aria-label={t('infra:kafkaAdmin.form.watchedTopic')}
              value={w.pattern}
              onChange={(e) => {
                setWatched(index, { pattern: e.target.value });
              }}
              data-testid="infra-kafka-admin-watched-topic"
            />
            <label className="admin-field--inline">
              <input
                type="checkbox"
                checked={w.regex}
                onChange={(e) => {
                  setWatched(index, { regex: e.target.checked });
                }}
              />
              {t('infra:kafkaAdmin.form.watchedRegex')}
            </label>
            <input
              className="admin-input"
              inputMode="numeric"
              aria-label={t('infra:kafkaAdmin.form.watchedIdle')}
              value={w.maxIdle}
              onChange={(e) => {
                setWatched(index, { maxIdle: e.target.value.replace(/[^0-9]/g, '').slice(0, 5) });
              }}
              data-testid="infra-kafka-admin-watched-idle"
            />
            <button
              type="button"
              className="control-button"
              onClick={() => {
                setS((prev) => ({ ...prev, watched: prev.watched.filter((_, i) => i !== index) }));
              }}
            >
              {t('infra:common.remove')}
            </button>
          </div>
        ))}
        <button
          type="button"
          className="control-button"
          disabled={s.watched.length >= KAFKA_WATCHED_TOPICS_MAX}
          onClick={() => {
            setS((prev) => ({
              ...prev,
              watched: [
                ...prev.watched,
                { pattern: '', regex: false, maxIdle: String(KAFKA_DEFAULT_IDLE) },
              ],
            }));
          }}
          data-testid="infra-kafka-admin-watched-add"
        >
          {t('infra:kafkaAdmin.form.watchedAdd')}
        </button>
        {watchedProblem === null ? null : (
          <span className="admin-error" role="alert">
            {watchedProblem}
          </span>
        )}
      </fieldset>
      <div className="admin-form-grid">
        <Field
          label={t('infra:kafkaAdmin.form.stallWindow')}
          help={t('infra:kafkaAdmin.form.stallWindowHelp')}
          error={problem('stallWindow')}
        >
          <input
            className="admin-input"
            inputMode="numeric"
            value={s.stallWindow}
            onChange={(e) => {
              set({ stallWindow: e.target.value.replace(/[^0-9]/g, '').slice(0, 4) });
            }}
            data-testid="infra-kafka-admin-stall"
          />
        </Field>
        <Field
          label={t('infra:kafkaAdmin.form.expectedBrokers')}
          help={t('infra:kafkaAdmin.form.expectedBrokersHelp')}
          error={problem('expectedBrokers')}
        >
          <input
            className="admin-input"
            inputMode="numeric"
            value={s.expectedBrokers}
            onChange={(e) => {
              set({ expectedBrokers: e.target.value.replace(/[^0-9]/g, '').slice(0, 4) });
            }}
            data-testid="infra-kafka-admin-expected"
          />
        </Field>
        <Field label={t('infra:kafkaAdmin.form.interval')} error={problem('interval')}>
          <input
            className="admin-input"
            inputMode="numeric"
            value={s.interval}
            onChange={(e) => {
              set({ interval: e.target.value.replace(/[^0-9]/g, '').slice(0, 3) });
            }}
            data-testid="infra-kafka-admin-interval"
          />
        </Field>
        <Field
          label={t('infra:kafkaAdmin.form.env')}
          help={t('infra:kafkaAdmin.form.envHelp')}
          error={problem('env')}
        >
          <input
            className="admin-input"
            maxLength={64}
            value={s.env}
            onChange={(e) => {
              set({ env: e.target.value });
            }}
            data-testid="infra-kafka-admin-env"
          />
        </Field>
        <div className="admin-field" role="group" aria-label={t('infra:kafkaAdmin.form.teams')}>
          <span className="admin-field__label">{t('infra:kafkaAdmin.form.teams')}</span>
          {(teams.data?.data ?? []).length === 0 ? (
            <span className="admin-field__help">{t('infra:kafkaAdmin.form.noTeams')}</span>
          ) : (
            (teams.data?.data ?? []).map((team) => (
              <label key={team.id} className="admin-field--inline">
                <input
                  type="checkbox"
                  checked={s.teamIds.includes(team.id)}
                  onChange={(e) => {
                    const on = e.target.checked;
                    setS((prev) => ({
                      ...prev,
                      teamIds: on
                        ? [...prev.teamIds, team.id]
                        : prev.teamIds.filter((id) => id !== team.id),
                    }));
                  }}
                />
                <SafeText value={team.name} />
              </label>
            ))
          )}
        </div>
      </div>
      {generalError === null ? null : <ErrorState error={errorInfo(generalError)} />}
      {result === null ? null : <KafkaTestResult result={result} />}
    </Drawer>
  );
}

/** A connection test: overall status and reason, then every step. */
export function KafkaTestResult({ result }: { readonly result: KafkaClusterTestResult }) {
  const { t } = useTranslation(['infra']);
  const reason = useKafkaReason();
  const format = useFormat();
  return (
    <div
      className="integrations-test"
      data-testid="infra-kafka-admin-test-result"
      data-status={result.status}
    >
      <p>
        <StatusPill
          status={stepPill(result.status)}
          label={t(`infra:kafkaAdmin.test.${result.status}`)}
        />
        {result.reason === null ? null : (
          <span data-testid="infra-kafka-admin-test-reason"> {reason(result.reason)}</span>
        )}
      </p>
      {result.hint === null ? null : <p className="admin-muted">{result.hint}</p>}
      <ul className="infra-steps">
        {result.steps.map((step) => (
          <li key={step.step} data-testid="infra-kafka-admin-test-step" data-status={step.status}>
            <StatusPill
              status={stepPill(step.status)}
              label={`${t(`infra:kafkaAdmin.step.${step.step}`)}: ${t(`infra:kafkaAdmin.test.${step.status}`)}`}
            />
            {step.reason === null ? null : <span>{reason(step.reason)}</span>}
            {step.detail === null ? null : (
              <span className="admin-muted">
                <SafeText value={step.detail} />
              </span>
            )}
            <span className="admin-muted">{format.duration(step.duration_ms)}</span>
          </li>
        ))}
      </ul>
      {Object.keys(result.facts).length === 0 ? null : (
        <dl className="integrations-facts">
          {Object.entries(result.facts).map(([key, value]) => (
            <div key={key}>
              <dt>{key}</dt>
              <dd>
                <SafeText value={value} />
              </dd>
            </div>
          ))}
        </dl>
      )}
    </div>
  );
}

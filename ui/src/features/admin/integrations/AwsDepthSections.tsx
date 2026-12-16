// SPDX-License-Identifier: Apache-2.0
//
// The CloudWatch depth sections of the AWS account form (docs/27 §3.1.8, ADR-0011 C-347), so that
// an operator sets up what the group companies pushed from CloudWatch to Datadog without reading a
// guide:
//   - Collection: the period of the EC2 and agent metrics (auto, 60 s with detailed monitoring,
//     300 s), the settle time before a point is written, and what a shorter poll interval costs.
//   - CloudWatch agent: the namespace the agent publishes to (memory, swap, disk used and free inodes
//     per path); empty turns it off.
//   - Extra metrics: entries of any CloudWatch namespace, from presets (ALB, NLB, NAT gateway, EBS,
//     SQS, Lambda, `GET .../presets`) or typed, each with its statistic, dimensions, resource
//     dimension, per second, period and stored name (aws_cw_*); at most 50, with the series each
//     found and polled, the connection's series and cost, and the note that the cost cap trims them
//     first.
//   - Tags: import the EC2 tags or not, and the tag keys never imported.
//   - Teams: who sees the connection's AWS resources besides administrators.
//   - Endpoints (advanced): VPC interface or FIPS endpoint overrides per service and region, with the
//     server's host rule.
//   - Cross-account role: the role ARN, the external ID with copy and regenerate (after a
//     confirmation, saved at once), the CloudFormation template and its deploy command.
// The browser checks the simple rules the server checks (AwsAccountRules, AwsExtraMetrics,
// AwsRules.endpointOverride) and names each problem under its field; the server's 400 details
// (`extra_metrics[<i>].<field>`, `endpoints[<i>].url`, ...) land under the same fields. Collected
// strings (stored dimension values, names) are form values or SafeText, never markup.
import { useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import {
  AWS_DEFAULT_CWAGENT_NAMESPACE,
  AWS_DEFAULT_SETTLE_MINUTES,
  AWS_ENDPOINT_SERVICES,
  AWS_EXCLUDE_TAG_KEY_LENGTH,
  AWS_EXCLUDE_TAG_KEYS_MAX,
  AWS_EXTRA_DIMENSIONS_MAX,
  AWS_EXTRA_METRICS_MAX,
  AWS_EXTRA_NAME_PREFIX,
  AWS_EXTRA_SERIES_PER_ENTRY,
  AWS_EXTRA_STATS,
  AWS_NAMESPACE_PATTERN,
  AWS_PERIODS,
  AWS_ROLE_TEMPLATE,
  AWS_SETTLE_MAX,
  AWS_SETTLE_MIN,
  AWS_STAT_PATTERN,
  AWS_TEAMS_MAX,
  derivedExtraName,
  endpointUrlProblem,
  EXTERNAL_ID_PATTERN,
  METRIC_NAME_PATTERN,
  roleDeployCommand,
  useAwsPresets,
  type AwsAccount,
  type AwsAccountRequest,
  type AwsEndpointRequest,
  type AwsEndpointService,
  type AwsExtraMetricPreset,
  type AwsExtraMetricRequest,
  type AwsPeriod,
} from '../../../api/admin/awsAccounts';
import { useTeams } from '../../../api/teams';
import { CodeBlock } from '../../../components/CodeBlock';
import { CopyValueButton } from '../../../components/CopyValueButton';
import { Notice } from '../../../components/Notice';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';

// ---------------------------------------------------------------------------------------------
// State
// ---------------------------------------------------------------------------------------------

/** One extra metric entry as the form edits it. */
export interface ExtraMetricDraft {
  /** A React key that stays with the entry while others are added or removed. */
  readonly key: string;
  /** The entry's index in the saved connection (its series counts), or null for a new one. */
  readonly savedIndex: number | null;
  readonly namespace: string;
  readonly metric: string;
  readonly stat: string;
  /** One `Name=value` (or `Name=*`) per line. */
  readonly dimensions: string;
  readonly resourceDimension: string;
  readonly perSecond: boolean;
  readonly period: '60' | '300';
  /** Empty: the derived name aws_cw_<namespace>_<metric>. */
  readonly name: string;
}

/** One endpoint override as the form edits it. */
export interface EndpointDraft {
  readonly key: string;
  readonly service: AwsEndpointService;
  /** Empty: every region of the connection. */
  readonly region: string;
  readonly url: string;
}

/** The CloudWatch depth fields of the AWS account form. */
export interface AwsDepthState {
  readonly period: AwsPeriod;
  readonly settleMinutes: string;
  /** Empty: the CloudWatch agent metrics are off. */
  readonly cwagentNamespace: string;
  readonly extraMetrics: readonly ExtraMetricDraft[];
  readonly importTags: boolean;
  /** One glob per line. */
  readonly excludeTagKeys: string;
  readonly teamIds: readonly string[];
  readonly endpoints: readonly EndpointDraft[];
}

let draftSeq = 0;

function draftKey(): string {
  draftSeq += 1;
  return `d${String(draftSeq)}`;
}

function formatDimensions(dimensions: Readonly<Record<string, string>>): string {
  return Object.entries(dimensions)
    .map(([name, value]) => `${name}=${value}`)
    .join('\n');
}

/** A new, empty extra metric entry. */
export function emptyExtraMetric(): ExtraMetricDraft {
  return {
    key: draftKey(),
    savedIndex: null,
    namespace: '',
    metric: '',
    stat: 'Average',
    dimensions: '',
    resourceDimension: '',
    perSecond: false,
    period: '300',
    name: '',
  };
}

/** The depth fields of a saved connection, or the defaults of a new one. */
export function initialDepth(account: AwsAccount | null): AwsDepthState {
  if (account === null) {
    return {
      period: 'auto',
      settleMinutes: String(AWS_DEFAULT_SETTLE_MINUTES),
      cwagentNamespace: AWS_DEFAULT_CWAGENT_NAMESPACE,
      extraMetrics: [],
      importTags: true,
      excludeTagKeys: '',
      teamIds: [],
      endpoints: [],
    };
  }
  return {
    period: account.period,
    settleMinutes: String(account.settle_minutes),
    cwagentNamespace: String(account.cwagent_namespace),
    extraMetrics: account.extra_metrics.map((m, index) => ({
      key: draftKey(),
      savedIndex: index,
      namespace: String(m.namespace),
      metric: String(m.metric),
      stat: m.stat,
      dimensions: formatDimensions(
        Object.fromEntries(Object.entries(m.dimensions).map(([k, v]) => [k, String(v)])),
      ),
      resourceDimension: m.resource_dimension === null ? '' : String(m.resource_dimension),
      perSecond: m.per_second,
      period: m.period === 60 ? '60' : '300',
      name: m.name ?? '',
    })),
    importTags: account.import_tags,
    excludeTagKeys: account.exclude_tag_keys.map(String).join('\n'),
    teamIds: [...account.teams],
    endpoints: account.endpoints.map((e) => ({
      key: draftKey(),
      service: e.service,
      region: e.region ?? '',
      url: String(e.url),
    })),
  };
}

function lines(text: string): string[] {
  return text
    .split('\n')
    .map((v) => v.trim())
    .filter((v) => v !== '');
}

/** The `Name=value` lines of an entry: the map, and whether a line is not one. */
export function parseDimensions(text: string): {
  readonly map: Record<string, string>;
  readonly bad: boolean;
} {
  const map: Record<string, string> = {};
  let bad = false;
  for (const line of lines(text)) {
    const eq = line.indexOf('=');
    const name = eq < 0 ? '' : line.slice(0, eq).trim();
    const value = eq < 0 ? '' : line.slice(eq + 1).trim();
    if (name === '' || value === '') {
      bad = true;
    } else {
      map[name] = value;
    }
  }
  return { map, bad };
}

/** The name the entry's series are stored under (its own name, or the derived one). */
export function storedName(entry: ExtraMetricDraft): string {
  const name = entry.name.trim();
  return name === '' ? derivedExtraName(entry.namespace.trim(), entry.metric.trim()) : name;
}

/** True if the text holds a C0 or C1 control character or DEL (the server refuses them). */
function hasControl(text: string): boolean {
  for (let i = 0; i < text.length; i += 1) {
    const code = text.charCodeAt(i);
    if (code < 0x20 || (code >= 0x7f && code <= 0x9f)) {
      return true;
    }
  }
  return false;
}

/** Examples shown as placeholders (AWS names, not translated). */
const NAMESPACE_EXAMPLE = 'AWS/ApplicationELB';
const DIMENSIONS_EXAMPLE = 'LoadBalancer=*';
const EXCLUDE_TAG_EXAMPLE = 'kubernetes.io/*';
/** The statistics offered in the editor's list (any pNN the pattern accepts can be typed). */
const STAT_SUGGESTIONS: readonly string[] = [...AWS_EXTRA_STATS, 'p90', 'p95', 'p99'];
/** The periods an entry can read, with their option text. */
const ENTRY_PERIODS: readonly { value: string; text: string }[] = [
  { value: '300', text: '300 s' },
  { value: '60', text: '60 s' },
];

/** The server's field prefix of an extra metric entry. */
function extraField(index: number): string {
  return `extra_metrics[${String(index)}].`;
}

/** The server's field prefix of an endpoint row. */
function endpointField(index: number): string {
  return `endpoints[${String(index)}].`;
}

/**
 * The placeholder of an endpoint row: a VPC interface endpoint URL of its service. Fixed strings,
 * each listed in scripts/external-allowlist.json (text only, never requested).
 */
const ENDPOINT_EXAMPLES: Readonly<Record<AwsEndpointService, string>> = {
  monitoring: 'https://vpce-0123abcd.monitoring.ap-northeast-2.vpce.amazonaws.com',
  ec2: 'https://vpce-0123abcd.ec2.ap-northeast-2.vpce.amazonaws.com',
  sts: 'https://vpce-0123abcd.sts.ap-northeast-2.vpce.amazonaws.com',
  kafka: 'https://vpce-0123abcd.kafka.ap-northeast-2.vpce.amazonaws.com',
};

/**
 * Problems the browser sees in the depth fields (field → i18n key), named by the server's field
 * names so its 400 details land on the same fields.
 */
export function depthProblems(
  s: AwsDepthState,
  regions: readonly string[],
): Partial<Record<string, string>> {
  const out: Partial<Record<string, string>> = {};
  const settle = Number(s.settleMinutes);
  if (!Number.isInteger(settle) || settle < AWS_SETTLE_MIN || settle > AWS_SETTLE_MAX) {
    out.settle_minutes = 'infra:aws.depth.collection.settleError';
  }
  const ns = s.cwagentNamespace.trim();
  if (ns !== '' && (!AWS_NAMESPACE_PATTERN.test(ns) || ns.startsWith(':'))) {
    out.cwagent_namespace = 'infra:aws.depth.cwagent.error';
  }
  if (s.extraMetrics.length > AWS_EXTRA_METRICS_MAX) {
    out.extra_metrics = 'infra:aws.depth.error.tooMany';
  }
  const names = new Set<string>();
  s.extraMetrics.forEach((entry, index) => {
    const f = extraField(index);
    const namespace = entry.namespace.trim();
    if (namespace === '') {
      out[`${f}namespace`] = 'infra:aws.depth.error.required';
    } else if (!AWS_NAMESPACE_PATTERN.test(namespace) || namespace.startsWith(':')) {
      out[`${f}namespace`] = 'infra:aws.depth.extra.error.namespace';
    }
    const metric = entry.metric.trim();
    if (metric === '') {
      out[`${f}metric`] = 'infra:aws.depth.error.required';
    } else if (metric.length > 255 || hasControl(metric)) {
      out[`${f}metric`] = 'infra:aws.depth.error.invalid';
    }
    const stat = entry.stat.trim();
    if (stat === '') {
      out[`${f}stat`] = 'infra:aws.depth.error.required';
    } else if (!AWS_STAT_PATTERN.test(stat)) {
      out[`${f}stat`] = 'infra:aws.depth.extra.error.stat';
    }
    const dims = parseDimensions(entry.dimensions);
    const dimNames = Object.keys(dims.map);
    if (dims.bad) {
      out[`${f}dimensions`] = 'infra:aws.depth.extra.error.dimensions';
    } else if (dimNames.length > AWS_EXTRA_DIMENSIONS_MAX) {
      out[`${f}dimensions`] = 'infra:aws.depth.extra.error.dimensionsTooMany';
    } else if (
      Object.entries(dims.map).some(
        ([k, v]) => k.length > 255 || v.length > 1024 || hasControl(k) || hasControl(v),
      )
    ) {
      out[`${f}dimensions`] = 'infra:aws.depth.extra.error.dimensions';
    }
    const resource = entry.resourceDimension.trim();
    if (resource !== '' && dimNames.length > 0 && !dimNames.includes(resource)) {
      out[`${f}resource_dimension`] = 'infra:aws.depth.error.not_in_dimensions';
    }
    if (entry.perSecond && stat !== 'Sum') {
      out[`${f}per_second`] = 'infra:aws.depth.error.sum_only';
    }
    const name = entry.name.trim();
    if (
      name !== '' &&
      (!METRIC_NAME_PATTERN.test(name) ||
        !name.startsWith(AWS_EXTRA_NAME_PREFIX) ||
        name.length === AWS_EXTRA_NAME_PREFIX.length)
    ) {
      out[`${f}name`] = 'infra:aws.depth.extra.error.name';
    } else if (namespace !== '' && metric !== '') {
      const stored = storedName(entry);
      if (names.has(stored)) {
        out[`${f}name`] = 'infra:aws.depth.error.name_conflict';
      }
      names.add(stored);
    }
  });
  const excludes = lines(s.excludeTagKeys);
  if (excludes.length > AWS_EXCLUDE_TAG_KEYS_MAX) {
    out.exclude_tag_keys = 'infra:aws.depth.error.tooMany';
  } else if (excludes.some((g) => g.length > AWS_EXCLUDE_TAG_KEY_LENGTH || hasControl(g))) {
    out.exclude_tag_keys = 'infra:aws.depth.tags.excludeError';
  }
  if (s.teamIds.length > AWS_TEAMS_MAX) {
    out.teams = 'infra:aws.depth.error.tooMany';
  }
  const seen = new Set<string>();
  s.endpoints.forEach((endpoint, index) => {
    const f = endpointField(index);
    const urlProblem = endpointUrlProblem(endpoint.service, endpoint.url);
    if (urlProblem !== null) {
      out[`${f}url`] = `infra:aws.depth.error.${urlProblem}`;
    }
    const region = endpoint.region.trim().toLowerCase();
    if (region !== '' && !regions.map((r) => r.toLowerCase()).includes(region)) {
      out[`${f}region`] = 'infra:aws.depth.error.not_in_regions';
    }
    const key = `${endpoint.service}|${region}`;
    if (seen.has(key)) {
      out[`${f}service`] = 'infra:aws.depth.error.duplicate';
    }
    seen.add(key);
  });
  return out;
}

/** The external ID problem of the form (empty is fine: the server keeps or makes one). */
export function externalIdProblem(value: string): string | null {
  const v = value.trim();
  return v !== '' && !EXTERNAL_ID_PATTERN.test(v) ? 'infra:aws.depth.role.externalIdError' : null;
}

/** An extra metric entry of the request. */
export function extraMetricRequest(entry: ExtraMetricDraft): AwsExtraMetricRequest {
  const dims = parseDimensions(entry.dimensions).map;
  const out: AwsExtraMetricRequest = {
    namespace: entry.namespace.trim(),
    metric: entry.metric.trim(),
    stat: entry.stat.trim(),
    dimensions: dims,
    per_second: entry.perSecond,
    // The server's period is an integer (the generated type renders its enum as text).
    period: Number(entry.period) as unknown as '60' | '300',
  };
  if (entry.resourceDimension.trim() !== '') {
    out.resource_dimension = entry.resourceDimension.trim();
  }
  if (entry.name.trim() !== '') {
    out.name = entry.name.trim();
  }
  return out;
}

/** An endpoint override of the request. */
export function endpointRequest(endpoint: EndpointDraft): AwsEndpointRequest {
  const region = endpoint.region.trim();
  return {
    service: endpoint.service,
    url: endpoint.url.trim(),
    ...(region === '' ? {} : { region }),
  };
}

/** The depth fields of the request (always sent: a save replaces them). */
export function depthRequest(
  s: AwsDepthState,
): Pick<
  AwsAccountRequest,
  | 'period'
  | 'settle_minutes'
  | 'cwagent_namespace'
  | 'extra_metrics'
  | 'import_tags'
  | 'exclude_tag_keys'
  | 'teams'
  | 'endpoints'
> {
  return {
    period: s.period,
    settle_minutes: Number(s.settleMinutes),
    cwagent_namespace: s.cwagentNamespace.trim(),
    extra_metrics: s.extraMetrics.map(extraMetricRequest),
    import_tags: s.importTags,
    exclude_tag_keys: lines(s.excludeTagKeys),
    teams: [...s.teamIds],
    endpoints: s.endpoints.map(endpointRequest),
  };
}

/**
 * The server's codes of the depth fields that have their own text. The key of `too_many` is
 * `tooMany` (a `_many` suffix reads as a plural form to i18next).
 */
const DEPTH_CODES = new Set([
  'required',
  'invalid',
  'too_many',
  'sum_only',
  'not_in_dimensions',
  'name_conflict',
  'https_required',
  'host_not_allowed',
  'port_not_allowed',
  'path_not_allowed',
  'not_in_regions',
  'duplicate',
  'not_found',
  'out_of_range',
]);

const DEPTH_FIELD =
  /^(?:period|settle_minutes|cwagent_namespace|extra_metrics|exclude_tag_keys|teams|endpoints|external_id)\b/;

/** The i18n key of a server 400 detail of a depth field, or null for the generic text. */
export function depthServerKey(field: string, reason: string): string | null {
  return DEPTH_FIELD.test(field) && DEPTH_CODES.has(reason)
    ? `infra:aws.depth.error.${reason === 'too_many' ? 'tooMany' : reason}`
    : null;
}

/**
 * The entries a preset adds (its metrics with the preset's namespace and resource dimension),
 * leaving out those whose stored name is already there and those past the limit.
 */
export function presetEntries(
  preset: AwsExtraMetricPreset,
  current: readonly ExtraMetricDraft[],
): { readonly added: ExtraMetricDraft[]; readonly skipped: number } {
  const taken = new Set(current.map(storedName));
  const added: ExtraMetricDraft[] = [];
  let skipped = 0;
  for (const metric of preset.metrics) {
    const entry: ExtraMetricDraft = {
      key: draftKey(),
      savedIndex: null,
      namespace: preset.namespace,
      metric: metric.metric,
      stat: metric.stat,
      dimensions: formatDimensions(metric.dimensions),
      resourceDimension: preset.resource_dimension,
      perSecond: false,
      period: '300',
      name: '',
    };
    const stored = storedName(entry);
    if (taken.has(stored) || current.length + added.length >= AWS_EXTRA_METRICS_MAX) {
      skipped += 1;
    } else {
      taken.add(stored);
      added.push(entry);
    }
  }
  return { added, skipped };
}

// ---------------------------------------------------------------------------------------------
// Sections
// ---------------------------------------------------------------------------------------------

export interface DepthSectionProps {
  readonly s: AwsDepthState;
  readonly set: (patch: Partial<AwsDepthState>) => void;
  /** The text of a field's problem (the browser's once shown, else the server's), or null. */
  readonly problem: (field: string) => string | null;
}

function FieldError({ text, testId }: { readonly text: string | null; readonly testId?: string }) {
  return text === null ? null : (
    <span className="admin-error" role="alert" data-testid={testId}>
      {text}
    </span>
  );
}

function Section({
  title,
  help,
  testId,
  children,
}: {
  readonly title: string;
  readonly help?: ReactNode;
  readonly testId: string;
  readonly children: ReactNode;
}) {
  return (
    <fieldset className="admin-panel aws-depth" data-testid={testId}>
      <legend className="admin-field__label aws-depth__legend">{title}</legend>
      {help === undefined ? null : <p className="admin-field__help">{help}</p>}
      {children}
    </fieldset>
  );
}

/** Period, settle time and what the poll interval costs. */
export function CollectionSection({
  s,
  set,
  problem,
  intervalSeconds,
}: DepthSectionProps & { readonly intervalSeconds: number }) {
  const { t } = useTranslation(['infra']);
  const settleProblem = problem('settle_minutes');
  return (
    <Section
      title={t('infra:aws.depth.collection.title')}
      help={t('infra:aws.depth.collection.help')}
      testId="infra-aws-collection"
    >
      <div className="admin-form-grid">
        <label className="admin-field">
          <span className="admin-field__label">{t('infra:aws.depth.collection.period')}</span>
          <select
            className="admin-select"
            value={s.period}
            onChange={(e) => {
              set({ period: e.target.value as AwsPeriod });
            }}
            data-testid="infra-aws-period"
          >
            {AWS_PERIODS.map((p) => (
              <option key={p} value={p}>
                {t(`infra:aws.depth.collection.periods.${p}`)}
              </option>
            ))}
          </select>
          <FieldError text={problem('period')} />
          <span className="admin-field__help" data-testid="infra-aws-period-help">
            {t(`infra:aws.depth.collection.periodHelp.${s.period}`)}
          </span>
        </label>
        <label className="admin-field">
          <span className="admin-field__label">{t('infra:aws.depth.collection.settle')}</span>
          <input
            className="admin-input"
            inputMode="numeric"
            value={s.settleMinutes}
            onChange={(e) => {
              set({ settleMinutes: e.target.value.replace(/[^0-9]/g, '').slice(0, 2) });
            }}
            data-testid="infra-aws-settle"
          />
          {settleProblem === null ? (
            <span className="admin-field__help">{t('infra:aws.depth.collection.settleHelp')}</span>
          ) : (
            <FieldError text={settleProblem} />
          )}
        </label>
      </div>
      <p className="admin-field__help" data-testid="infra-aws-poll-hint">
        {Number.isFinite(intervalSeconds) && intervalSeconds > 0
          ? t('infra:aws.depth.collection.pollHint', { interval: intervalSeconds })
          : t('infra:aws.depth.collection.pollHintNone')}
      </p>
    </Section>
  );
}

/** The CloudWatch agent's namespace (empty: off) and what it adds. */
export function CwAgentSection({ s, set, problem }: DepthSectionProps) {
  const { t } = useTranslation(['infra']);
  const error = problem('cwagent_namespace');
  const off = s.cwagentNamespace.trim() === '';
  return (
    <Section
      title={t('infra:aws.depth.cwagent.title')}
      help={t('infra:aws.depth.cwagent.help')}
      testId="infra-aws-cwagent"
    >
      <label className="admin-field">
        <span className="admin-field__label">{t('infra:aws.depth.cwagent.namespace')}</span>
        <input
          className="admin-input admin-input--mono"
          maxLength={255}
          value={s.cwagentNamespace}
          placeholder={AWS_DEFAULT_CWAGENT_NAMESPACE}
          onChange={(e) => {
            set({ cwagentNamespace: e.target.value });
          }}
          data-testid="infra-aws-cwagent-namespace"
        />
        {error === null ? (
          <span className="admin-field__help" data-testid="infra-aws-cwagent-state">
            {off ? t('infra:aws.depth.cwagent.off') : t('infra:aws.depth.cwagent.on')}
          </span>
        ) : (
          <FieldError text={error} />
        )}
      </label>
    </Section>
  );
}

/** Extra metric entries: presets, the table editor, series counts, cost and the limit. */
export function ExtraMetricsSection({
  s,
  set,
  problem,
  account,
}: DepthSectionProps & { readonly account: AwsAccount | null }) {
  const { t } = useTranslation(['infra']);
  const format = useFormat();
  const presets = useAwsPresets();
  const [presetKey, setPresetKey] = useState('');
  const [presetNote, setPresetNote] = useState<{ added: number; skipped: number } | null>(null);
  const entries = s.extraMetrics;
  const full = entries.length >= AWS_EXTRA_METRICS_MAX;
  const setEntry = (index: number, patch: Partial<ExtraMetricDraft>): void => {
    set({ extraMetrics: entries.map((e, i) => (i === index ? { ...e, ...patch } : e)) });
  };
  const counts = (savedIndex: number | null): { found: number; polled: number } | null => {
    if (account === null || savedIndex === null) return null;
    let found = 0;
    let polled = 0;
    let any = false;
    for (const region of account.region_status) {
      for (const c of region.extra_metrics) {
        if (c.index === savedIndex) {
          found += c.found;
          polled += c.polled;
          any = true;
        }
      }
    }
    return any ? { found, polled } : null;
  };
  const addPreset = (): void => {
    const preset = (presets.data ?? []).find((p) => p.key === presetKey);
    if (preset === undefined) return;
    const { added, skipped } = presetEntries(preset, entries);
    set({ extraMetrics: [...entries, ...added] });
    setPresetNote({ added: added.length, skipped });
  };
  const listProblem = problem('extra_metrics');
  return (
    <Section
      title={t('infra:aws.depth.extra.title')}
      help={t('infra:aws.depth.extra.help')}
      testId="infra-aws-extra"
    >
      <div className="aws-depth__toolbar">
        <label className="admin-field">
          <span className="admin-field__label">{t('infra:aws.depth.extra.preset')}</span>
          <select
            className="admin-select"
            value={presetKey}
            disabled={presets.data === undefined || presets.data.length === 0}
            onChange={(e) => {
              setPresetKey(e.target.value);
              setPresetNote(null);
            }}
            data-testid="infra-aws-preset"
          >
            <option value="">{t('infra:aws.depth.extra.presetChoose')}</option>
            {(presets.data ?? []).map((p) => (
              <option key={p.key} value={p.key}>
                {t(`infra:aws.depth.extra.presets.${p.key}`, { defaultValue: p.name })} (
                {t('infra:aws.depth.extra.presetMetrics', { count: p.metrics.length })})
              </option>
            ))}
          </select>
        </label>
        <button
          type="button"
          className="control-button"
          disabled={presetKey === '' || full}
          onClick={addPreset}
          data-testid="infra-aws-preset-add"
        >
          {t('infra:aws.depth.extra.presetAdd')}
        </button>
        <button
          type="button"
          className="control-button"
          disabled={full}
          onClick={() => {
            set({ extraMetrics: [...entries, emptyExtraMetric()] });
            setPresetNote(null);
          }}
          data-testid="infra-aws-extra-add"
        >
          {t('infra:aws.depth.extra.add')}
        </button>
        <span className="admin-muted" data-testid="infra-aws-extra-count" data-full={String(full)}>
          {t('infra:aws.depth.extra.count', {
            count: entries.length,
            max: AWS_EXTRA_METRICS_MAX,
          })}
        </span>
      </div>
      {presets.isError ? (
        <p className="admin-muted" data-testid="infra-aws-preset-error">
          {t('infra:aws.depth.extra.presetError')}
        </p>
      ) : null}
      {presetNote === null ? null : (
        <p className="admin-muted" role="status" data-testid="infra-aws-preset-note">
          {t('infra:aws.depth.extra.presetAdded', { count: presetNote.added })}
          {presetNote.skipped > 0
            ? ` ${t('infra:aws.depth.extra.presetSkipped', { count: presetNote.skipped })}`
            : ''}
        </p>
      )}
      <FieldError text={listProblem} testId="infra-aws-extra-error" />
      {entries.length === 0 ? (
        <p className="admin-muted" data-testid="infra-aws-extra-empty">
          {t('infra:aws.depth.extra.empty')}
        </p>
      ) : (
        <div className="aws-depth__scroll">
          <table className="aws-depth__table" data-testid="infra-aws-extra-table">
            <caption className="visually-hidden">{t('infra:aws.depth.extra.title')}</caption>
            <thead>
              <tr>
                <th scope="col">{t('infra:aws.depth.extra.column.namespace')}</th>
                <th scope="col">{t('infra:aws.depth.extra.column.metric')}</th>
                <th scope="col">{t('infra:aws.depth.extra.column.stat')}</th>
                <th scope="col">{t('infra:aws.depth.extra.column.dimensions')}</th>
                <th scope="col">{t('infra:aws.depth.extra.column.resource')}</th>
                <th scope="col">{t('infra:aws.depth.extra.column.perSecond')}</th>
                <th scope="col">{t('infra:aws.depth.extra.column.period')}</th>
                <th scope="col">{t('infra:aws.depth.extra.column.name')}</th>
                <th scope="col">{t('infra:aws.depth.extra.column.series')}</th>
                <th scope="col">
                  <span className="visually-hidden">{t('infra:common.delete')}</span>
                </th>
              </tr>
            </thead>
            <tbody>
              {entries.map((entry, index) => {
                const f = extraField(index);
                const n = counts(entry.savedIndex);
                const row = index + 1;
                return (
                  <tr key={entry.key} data-testid="infra-aws-extra-row" data-index={index}>
                    <td>
                      <input
                        className="admin-input admin-input--mono"
                        maxLength={255}
                        aria-label={t('infra:aws.depth.extra.label.namespace', { row })}
                        placeholder={NAMESPACE_EXAMPLE}
                        value={entry.namespace}
                        onChange={(e) => {
                          setEntry(index, { namespace: e.target.value });
                        }}
                        data-testid="infra-aws-extra-namespace"
                      />
                      <FieldError text={problem(`${f}namespace`)} />
                    </td>
                    <td>
                      <input
                        className="admin-input admin-input--mono"
                        maxLength={255}
                        aria-label={t('infra:aws.depth.extra.label.metric', { row })}
                        value={entry.metric}
                        onChange={(e) => {
                          setEntry(index, { metric: e.target.value });
                        }}
                        data-testid="infra-aws-extra-metric"
                      />
                      <FieldError text={problem(`${f}metric`)} />
                    </td>
                    <td>
                      <input
                        className="admin-input admin-input--mono aws-depth__narrow"
                        maxLength={16}
                        list="infra-aws-stats"
                        aria-label={t('infra:aws.depth.extra.label.stat', { row })}
                        value={entry.stat}
                        onChange={(e) => {
                          setEntry(index, { stat: e.target.value });
                        }}
                        data-testid="infra-aws-extra-stat"
                      />
                      <FieldError text={problem(`${f}stat`)} />
                    </td>
                    <td>
                      <textarea
                        className="admin-input admin-input--mono"
                        rows={2}
                        aria-label={t('infra:aws.depth.extra.label.dimensions', { row })}
                        placeholder={DIMENSIONS_EXAMPLE}
                        value={entry.dimensions}
                        onChange={(e) => {
                          setEntry(index, { dimensions: e.target.value });
                        }}
                        data-testid="infra-aws-extra-dimensions"
                      />
                      <FieldError text={problem(`${f}dimensions`)} />
                    </td>
                    <td>
                      <input
                        className="admin-input admin-input--mono"
                        maxLength={255}
                        aria-label={t('infra:aws.depth.extra.label.resource', { row })}
                        value={entry.resourceDimension}
                        onChange={(e) => {
                          setEntry(index, { resourceDimension: e.target.value });
                        }}
                        data-testid="infra-aws-extra-resource"
                      />
                      <FieldError text={problem(`${f}resource_dimension`)} />
                    </td>
                    <td>
                      <input
                        type="checkbox"
                        aria-label={t('infra:aws.depth.extra.label.perSecond', { row })}
                        checked={entry.perSecond}
                        onChange={(e) => {
                          setEntry(index, { perSecond: e.target.checked });
                        }}
                        data-testid="infra-aws-extra-per-second"
                      />
                      <FieldError text={problem(`${f}per_second`)} />
                    </td>
                    <td>
                      <select
                        className="admin-select"
                        aria-label={t('infra:aws.depth.extra.label.period', { row })}
                        value={entry.period}
                        onChange={(e) => {
                          setEntry(index, { period: e.target.value === '60' ? '60' : '300' });
                        }}
                        data-testid="infra-aws-extra-period"
                      >
                        {ENTRY_PERIODS.map((p) => (
                          <option key={p.value} value={p.value}>
                            {p.text}
                          </option>
                        ))}
                      </select>
                      <FieldError text={problem(`${f}period`)} />
                    </td>
                    <td>
                      <input
                        className="admin-input admin-input--mono"
                        maxLength={128}
                        aria-label={t('infra:aws.depth.extra.label.name', { row })}
                        placeholder={
                          entry.namespace.trim() === '' || entry.metric.trim() === ''
                            ? AWS_EXTRA_NAME_PREFIX
                            : derivedExtraName(entry.namespace.trim(), entry.metric.trim())
                        }
                        value={entry.name}
                        onChange={(e) => {
                          setEntry(index, { name: e.target.value });
                        }}
                        data-testid="infra-aws-extra-name"
                      />
                      <FieldError text={problem(`${f}name`)} />
                    </td>
                    <td data-testid="infra-aws-extra-series">
                      {n === null ? (
                        <span className="admin-muted">{t('infra:aws.depth.extra.seriesNone')}</span>
                      ) : (
                        <span className={n.found > n.polled ? 'infra-warn' : undefined}>
                          {t('infra:aws.depth.extra.series', {
                            found: format.number(n.found),
                            polled: format.number(n.polled),
                          })}
                        </span>
                      )}
                    </td>
                    <td>
                      <button
                        type="button"
                        className="control-button control-button--dense"
                        aria-label={t('infra:aws.depth.extra.label.remove', { row })}
                        onClick={() => {
                          set({ extraMetrics: entries.filter((_, i) => i !== index) });
                        }}
                        data-testid="infra-aws-extra-remove"
                      >
                        {t('infra:common.delete')}
                      </button>
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
          <datalist id="infra-aws-stats">
            {STAT_SUGGESTIONS.map((stat) => (
              <option key={stat} value={stat} />
            ))}
          </datalist>
        </div>
      )}
      <p className="admin-field__help">
        {t('infra:aws.depth.extra.rules', {
          perEntry: format.number(AWS_EXTRA_SERIES_PER_ENTRY),
        })}
      </p>
      <ExtraFigures account={account} />
    </Section>
  );
}

/** The connection's series and cost as last measured, and the cap's order of trimming. */
function ExtraFigures({ account }: { readonly account: AwsAccount | null }) {
  const { t } = useTranslation(['infra']);
  const format = useFormat();
  return (
    <div className="infra-list-rows" data-testid="infra-aws-extra-figures">
      {account === null ? null : (
        <span data-testid="infra-aws-extra-discovered">
          {t('infra:aws.depth.extra.discovered', {
            extra: format.number(account.inventory.extra_series),
            cwagent: format.number(account.inventory.cwagent_series),
            metrics: format.number(account.inventory.metrics_per_poll),
          })}{' '}
          {t('infra:aws.depth.extra.costNow', {
            cost:
              account.cost.status === 'pending'
                ? t('infra:aws.cost.pending', {
                    limit: `$${format.number(account.cost.limit_usd, 2)}`,
                  })
                : t('infra:aws.cost.ofLimit', {
                    estimate: `$${format.number(account.cost.estimate_usd, 2)}`,
                    limit: `$${format.number(account.cost.limit_usd, 2)}`,
                  }),
          })}
        </span>
      )}
      <span className="admin-muted" data-testid="infra-aws-extra-trim">
        {t('infra:aws.depth.extra.trimFirst')}
      </span>
    </div>
  );
}

/** Tag import and the tag keys never imported. */
export function TagsSection({ s, set, problem }: DepthSectionProps) {
  const { t } = useTranslation(['infra']);
  const error = problem('exclude_tag_keys');
  return (
    <Section title={t('infra:aws.depth.tags.title')} testId="infra-aws-tags">
      <label className="admin-field--inline">
        <input
          type="checkbox"
          checked={s.importTags}
          onChange={(e) => {
            set({ importTags: e.target.checked });
          }}
          data-testid="infra-aws-import-tags"
        />
        {t('infra:aws.depth.tags.import')}
      </label>
      <span className="admin-field__help">{t('infra:aws.depth.tags.importHelp')}</span>
      <label className="admin-field">
        <span className="admin-field__label">{t('infra:aws.depth.tags.exclude')}</span>
        <textarea
          className="admin-input admin-input--mono"
          rows={3}
          disabled={!s.importTags}
          placeholder={EXCLUDE_TAG_EXAMPLE}
          value={s.excludeTagKeys}
          onChange={(e) => {
            set({ excludeTagKeys: e.target.value });
          }}
          data-testid="infra-aws-exclude-tags"
        />
        {error === null ? (
          <span className="admin-field__help">{t('infra:aws.depth.tags.excludeHelp')}</span>
        ) : (
          <FieldError text={error} />
        )}
      </label>
    </Section>
  );
}

/** The teams whose members see the connection's AWS resources. */
export function TeamsSection({ s, set, problem }: DepthSectionProps) {
  const { t } = useTranslation(['infra']);
  const teams = useTeams();
  const list = teams.data?.data ?? [];
  return (
    <Section
      title={t('infra:aws.depth.teams.title')}
      help={t('infra:aws.depth.teams.help')}
      testId="infra-aws-teams"
    >
      {list.length === 0 ? (
        <span className="admin-field__help">{t('infra:aws.depth.teams.none')}</span>
      ) : (
        <div
          className="aws-depth__checks"
          role="group"
          aria-label={t('infra:aws.depth.teams.title')}
        >
          {list.map((team) => (
            <label key={team.id} className="admin-field--inline">
              <input
                type="checkbox"
                checked={s.teamIds.includes(team.id)}
                onChange={(e) => {
                  const on = e.target.checked;
                  set({
                    teamIds: on
                      ? [...s.teamIds, team.id]
                      : s.teamIds.filter((id) => id !== team.id),
                  });
                }}
                data-testid="infra-aws-team"
              />
              <SafeText value={team.name} />
            </label>
          ))}
        </div>
      )}
      <FieldError text={problem('teams')} testId="infra-aws-teams-error" />
    </Section>
  );
}

/** Endpoint overrides per service and region, with the server's host rule. */
export function EndpointsSection({
  s,
  set,
  problem,
  regions,
}: DepthSectionProps & { readonly regions: readonly string[] }) {
  const { t } = useTranslation(['infra']);
  const setEndpoint = (index: number, patch: Partial<EndpointDraft>): void => {
    set({ endpoints: s.endpoints.map((e, i) => (i === index ? { ...e, ...patch } : e)) });
  };
  return (
    <Section
      title={t('infra:aws.depth.endpoints.title')}
      help={t('infra:aws.depth.endpoints.help')}
      testId="infra-aws-endpoints"
    >
      <p className="admin-field__help" data-testid="infra-aws-endpoints-rule">
        {t('infra:aws.depth.endpoints.rule')}
      </p>
      {s.endpoints.map((endpoint, index) => {
        const f = endpointField(index);
        const row = index + 1;
        return (
          <div key={endpoint.key} className="aws-depth__endpoint" data-testid="infra-aws-endpoint">
            <label className="admin-field">
              <span className="admin-field__label">{t('infra:aws.depth.endpoints.service')}</span>
              <select
                className="admin-select"
                value={endpoint.service}
                onChange={(e) => {
                  setEndpoint(index, { service: e.target.value as AwsEndpointService });
                }}
                data-testid="infra-aws-endpoint-service"
              >
                {AWS_ENDPOINT_SERVICES.map((service) => (
                  <option key={service} value={service}>
                    {t(`infra:aws.depth.endpoints.services.${service}`)}
                  </option>
                ))}
              </select>
              <FieldError text={problem(`${f}service`)} />
            </label>
            <label className="admin-field">
              <span className="admin-field__label">{t('infra:aws.depth.endpoints.region')}</span>
              <select
                className="admin-select"
                value={endpoint.region}
                onChange={(e) => {
                  setEndpoint(index, { region: e.target.value });
                }}
                data-testid="infra-aws-endpoint-region"
              >
                <option value="">{t('infra:aws.depth.endpoints.everyRegion')}</option>
                {[
                  ...new Set([...regions, ...(endpoint.region === '' ? [] : [endpoint.region])]),
                ].map((region) => (
                  <option key={region} value={region}>
                    {region}
                  </option>
                ))}
              </select>
              <FieldError text={problem(`${f}region`)} />
            </label>
            <label className="admin-field aws-depth__url">
              <span className="admin-field__label">{t('infra:aws.depth.endpoints.url')}</span>
              <input
                className="admin-input admin-input--mono"
                maxLength={300}
                placeholder={ENDPOINT_EXAMPLES[endpoint.service]}
                value={endpoint.url}
                onChange={(e) => {
                  setEndpoint(index, { url: e.target.value });
                }}
                data-testid="infra-aws-endpoint-url"
              />
              <FieldError text={problem(`${f}url`)} testId="infra-aws-endpoint-url-error" />
            </label>
            <button
              type="button"
              className="control-button control-button--dense"
              aria-label={t('infra:aws.depth.endpoints.remove', { row })}
              onClick={() => {
                set({ endpoints: s.endpoints.filter((_, i) => i !== index) });
              }}
              data-testid="infra-aws-endpoint-remove"
            >
              {t('infra:common.delete')}
            </button>
          </div>
        );
      })}
      <div>
        <button
          type="button"
          className="control-button"
          onClick={() => {
            set({
              endpoints: [
                ...s.endpoints,
                { key: draftKey(), service: 'monitoring', region: '', url: '' },
              ],
            });
          }}
          data-testid="infra-aws-endpoint-add"
        >
          {t('infra:aws.depth.endpoints.add')}
        </button>
      </div>
    </Section>
  );
}

/**
 * The role to assume, the external ID (copy; regenerate after a confirmation, saved at once) and
 * the CloudFormation template with its deploy command.
 */
export function CrossAccountSection({
  account,
  roleArn,
  externalId,
  onRoleArn,
  onExternalId,
  onRegenerate,
  problem,
}: {
  readonly account: AwsAccount | null;
  readonly roleArn: string;
  readonly externalId: string;
  readonly onRoleArn: (value: string) => void;
  readonly onExternalId: (value: string) => void;
  /** Asks for the confirmation of a new external ID (saved connections only). */
  readonly onRegenerate: () => void;
  readonly problem: (field: string) => string | null;
}) {
  const { t } = useTranslation(['infra']);
  const roleProblem = problem('roleArn');
  const idProblem = problem('externalId');
  return (
    <Section
      title={t('infra:aws.depth.role.title')}
      help={t('infra:aws.depth.role.help')}
      testId="infra-aws-role"
    >
      <div className="admin-form-grid">
        <label className="admin-field">
          <span className="admin-field__label">{t('infra:aws.form.roleArn')}</span>
          <input
            className="admin-input admin-input--mono"
            maxLength={2048}
            value={roleArn}
            onChange={(e) => {
              onRoleArn(e.target.value);
            }}
            data-testid="infra-aws-role-arn"
          />
          {roleProblem === null ? (
            <span className="admin-field__help">{t('infra:aws.form.roleArnHelp')}</span>
          ) : (
            <FieldError text={roleProblem} />
          )}
        </label>
        <div className="admin-field">
          <label className="admin-field__label" htmlFor="infra-aws-external-id">
            {t('infra:aws.depth.role.externalId')}
          </label>
          <span className="aws-depth__inline">
            <input
              id="infra-aws-external-id"
              className="admin-input admin-input--mono"
              maxLength={1224}
              autoComplete="off"
              value={externalId}
              placeholder={account === null ? t('infra:aws.depth.role.externalIdAuto') : undefined}
              onChange={(e) => {
                onExternalId(e.target.value);
              }}
              data-testid="infra-aws-external-id"
            />
            {externalId.trim() === '' ? null : (
              <CopyValueButton
                value={externalId.trim()}
                label={t('infra:aws.depth.role.externalId')}
                data-testid="infra-aws-external-id-copy"
              />
            )}
          </span>
          {idProblem === null ? (
            <span className="admin-field__help">
              {account === null
                ? t('infra:aws.depth.role.externalIdCreateHelp')
                : t('infra:aws.depth.role.externalIdHelp')}
            </span>
          ) : (
            <FieldError text={idProblem} />
          )}
          {account === null ? null : (
            <span>
              <button
                type="button"
                className="control-button control-button--dense"
                onClick={onRegenerate}
                data-testid="infra-aws-external-id-regenerate"
              >
                {t('infra:aws.depth.role.regenerate')}
              </button>
            </span>
          )}
        </div>
      </div>
      <details className="admin-manual" data-testid="infra-aws-role-template">
        <summary>{t('infra:aws.depth.role.templateTitle')}</summary>
        <div className="admin-manual__body">
          <p className="admin-field__help">{t('infra:aws.depth.role.templateHelp')}</p>
          <CodeBlock
            value={AWS_ROLE_TEMPLATE}
            language="config"
            foldLines={0}
            label={t('infra:aws.depth.role.templateTitle')}
            data-testid="infra-aws-role-template-yaml"
          />
          <CodeBlock
            // An ID the server would refuse is not put into a command to paste.
            value={roleDeployCommand(externalIdProblem(externalId) === null ? externalId : '')}
            language="text"
            foldLines={0}
            label={t('infra:aws.depth.role.deploy')}
            data-testid="infra-aws-role-deploy"
          />
          <p className="admin-muted" data-testid="infra-aws-role-guide">
            {t('infra:aws.depth.role.guide')}
          </p>
        </div>
      </details>
    </Section>
  );
}

/** The confirmation of a new external ID. */
export function RegenerateNotice() {
  const { t } = useTranslation(['infra']);
  return (
    <Notice tone="warn" data-testid="infra-aws-regenerate-warning">
      {t('infra:aws.depth.role.regenerateWarning')}
    </Notice>
  );
}

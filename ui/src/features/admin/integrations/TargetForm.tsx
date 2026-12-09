// SPDX-License-Identifier: Apache-2.0
//
// The add and edit form of a monitored database (ADR-0011 C-295 (4)): engine, where it runs (AWS
// region and cluster for RDS and Aurora), address, account, the write-only password, encryption
// (with an optional CA bundle), the JDBC driver, the collected items; a dry connection test of the
// values as typed, then Save. The password lives in this component's state only while the drawer
// is open (never in a query cache, browser storage or the URL) and is dropped on close.
import { useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import {
  CA_BUNDLE_MAX_BYTES,
  DEFAULT_PORT,
  HOST_MAX,
  IDENTIFIER_MAX,
  NAME_MAX,
  PASSWORD_MAX,
  VENDORS,
  createTarget,
  driverChoices,
  looksLikeClusterEndpoint,
  testConnection,
  tlsModesFor,
  updateTarget,
  variantsFor,
  type CollectionItem,
  type Drivers,
  type Target,
  type TargetInput,
  type TestResult,
  type TlsMode,
  type Variant,
  type Vendor,
} from '../../../api/admin/integrations';
import { errorInfo, isApiError } from '../../../api/errors';
import { ErrorState } from '../../../components/ErrorState';
import { Notice } from '../../../components/Notice';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';
import { InstallSqlFormStep } from '../../databases/dbm/InstallSqlSection';

import {
  CloudWatchSection,
  cloudWatchInput,
  cloudWatchProblems,
  initialCloudWatch,
  type CloudWatchForm,
} from './CloudWatchSection';
import { Drawer, StatusPill, useReasonText } from './parts';

/** The API field of the item settings. */
const ITEMS_FIELD = 'items';

interface FormState {
  vendor: Vendor;
  variant: Variant;
  name: string;
  host: string;
  port: string;
  oracleService: string;
  database: string;
  username: string;
  password: string;
  tlsMode: TlsMode;
  caBundle: string | null;
  driver: string;
  awsRegion: string;
  clusterIdentifier: string;
  clusterEndpoint: string;
  readerEndpoint: string;
  items: Record<string, { enabled: boolean; interval: string }>;
  enabled: boolean;
  /** AWS variants: the CloudWatch fields (docs/21 §5.4). */
  cloudwatch: CloudWatchForm;
}

function initial(target: Target | null): FormState {
  if (target === null) {
    return {
      vendor: 'postgresql',
      variant: 'self_hosted',
      name: '',
      host: '',
      port: '',
      oracleService: '',
      database: '',
      username: '',
      password: '',
      tlsMode: 'verify_full',
      caBundle: null,
      driver: 'auto',
      awsRegion: '',
      clusterIdentifier: '',
      clusterEndpoint: '',
      readerEndpoint: '',
      items: {},
      enabled: true,
      cloudwatch: initialCloudWatch(null),
    };
  }
  const items: FormState['items'] = {};
  for (const i of target.items) {
    items[i.id] = {
      enabled: i.enabled,
      interval: i.intervalSeconds === null ? '' : String(i.intervalSeconds),
    };
  }
  return {
    vendor: target.vendor,
    variant: target.variant,
    name: target.name,
    host: target.host,
    port: String(target.port),
    oracleService: target.oracleService ?? '',
    database: target.database ?? '',
    username: target.username,
    password: '',
    tlsMode: target.tlsMode,
    caBundle: null,
    driver: target.driver,
    awsRegion: target.awsRegion ?? '',
    clusterIdentifier: target.clusterIdentifier ?? '',
    clusterEndpoint: target.clusterEndpoint ?? '',
    readerEndpoint: target.readerEndpoint ?? '',
    items,
    enabled: target.enabled,
    cloudwatch: initialCloudWatch(target),
  };
}

/** The request input of the form (the port parsed; empty means the vendor default). */
export function toInput(s: FormState, target: Target | null = null): TargetInput {
  const port = s.port.trim() === '' ? null : Number(s.port);
  const items: Record<string, { enabled: boolean; intervalSeconds: number | null }> = {};
  for (const [id, v] of Object.entries(s.items)) {
    items[id] = {
      enabled: v.enabled,
      intervalSeconds: v.interval.trim() === '' ? null : Number(v.interval),
    };
  }
  return {
    vendor: s.vendor,
    variant: s.variant,
    name: s.name,
    host: s.host,
    port: port !== null && Number.isFinite(port) ? port : null,
    oracleService: s.oracleService,
    database: s.database,
    username: s.username,
    password: s.password,
    tlsMode: s.tlsMode,
    caBundle: s.caBundle,
    driver: s.driver,
    awsRegion: s.awsRegion,
    clusterIdentifier: s.clusterIdentifier,
    clusterEndpoint: s.clusterEndpoint,
    readerEndpoint: s.readerEndpoint,
    items,
    enabled: s.enabled,
    ...(s.variant === 'self_hosted' ? {} : { cloudwatch: cloudWatchInput(s.cloudwatch, target) }),
  };
}

/** Whether the destination differs from the saved one (the password must be typed again). */
export function destinationChanged(target: Target, s: FormState): boolean {
  const weaker: Record<TlsMode, number> = {
    verify_full: 0,
    require: 1,
    native_encryption: 1,
    disable: 2,
  };
  return (
    s.vendor !== target.vendor ||
    s.host.trim().toLowerCase().replace(/\.$/, '') !== String(target.host) ||
    (s.port.trim() === '' ? DEFAULT_PORT[s.vendor] : Number(s.port)) !== target.port ||
    (s.vendor === 'oracle' &&
      s.oracleService.trim().toUpperCase() !== String(target.oracleService ?? '').toUpperCase()) ||
    s.username !== String(target.username) ||
    s.caBundle !== null ||
    weaker[s.tlsMode] > weaker[target.tlsMode] ||
    (weaker[s.tlsMode] === weaker[target.tlsMode] &&
      s.tlsMode !== target.tlsMode &&
      weaker[s.tlsMode] > 0)
  );
}

function Field({
  label,
  help,
  error,
  group = false,
  children,
}: {
  readonly label: string;
  readonly help?: ReactNode;
  readonly error?: string | null;
  /** Several controls: a group with a heading instead of one label. */
  readonly group?: boolean;
  readonly children: ReactNode;
}) {
  const Tag = group ? 'div' : 'label';
  return (
    <Tag
      className="admin-field"
      role={group ? 'group' : undefined}
      aria-label={group ? label : undefined}
    >
      <span className="admin-field__label">{label}</span>
      {children}
      {error ? (
        <span className="admin-error" role="alert">
          {error}
        </span>
      ) : help === undefined ? null : (
        <span className="admin-field__help">{help}</span>
      )}
    </Tag>
  );
}

export function TargetForm({
  target,
  drivers,
  catalog,
  onClose,
  onSaved,
}: {
  readonly target: Target | null;
  readonly drivers: Drivers | undefined;
  readonly catalog: readonly CollectionItem[];
  readonly onClose: () => void;
  readonly onSaved: () => void;
}) {
  const { t } = useTranslation(['integrations']);
  const format = useFormat();
  const reasonText = useReasonText();
  const [s, setS] = useState<FormState>(() => initial(target));
  const [saving, setSaving] = useState(false);
  const [testing, setTesting] = useState(false);
  const [result, setResult] = useState<TestResult | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [caError, setCaError] = useState<string | null>(null);

  const set = (patch: Partial<FormState>): void => {
    setS((prev) => ({ ...prev, ...patch }));
  };
  const fieldError = (field: string): string | null => {
    if (!isApiError(error)) {
      return null;
    }
    const detail = error.details.find((d) => d.field === field);
    if (detail === undefined) {
      return null;
    }
    return t(`integrations:form.error.${detail.reason}` as never, {
      defaultValue: t('integrations:form.invalid'),
    });
  };
  const generalError =
    error !== null && !(isApiError(error) && error.details.some((d) => d.field !== null))
      ? error
      : null;

  const needsPasswordAgain = target !== null && s.password === '' && destinationChanged(target, s);
  const cloudWatchBlocked =
    s.variant !== 'self_hosted' && Object.keys(cloudWatchProblems(s.cloudwatch, target)).length > 0;
  const items = catalog.filter((i) => i.vendors.includes(s.vendor));
  const candidates = driverChoices(drivers, s.vendor);
  const clusterHost = s.variant !== 'self_hosted' && looksLikeClusterEndpoint(s.host);

  const changeVendor = (vendor: Vendor): void => {
    set({
      vendor,
      tlsMode: tlsModesFor(vendor).includes(s.tlsMode) ? s.tlsMode : 'verify_full',
      variant: variantsFor(vendor).includes(s.variant) ? s.variant : 'self_hosted',
      driver: 'auto',
    });
    setResult(null);
  };

  const runTest = async (): Promise<void> => {
    setTesting(true);
    setError(null);
    setResult(null);
    try {
      const usesStored = target !== null && s.password === '';
      setResult(await testConnection(toInput(s), usesStored ? target.id : undefined));
    } catch (failure) {
      setError(failure);
    } finally {
      setTesting(false);
    }
  };

  const save = async (): Promise<void> => {
    setSaving(true);
    setError(null);
    try {
      if (target === null) {
        await createTarget(toInput(s));
      } else {
        await updateTarget(target.id, toInput(s, target));
      }
      setS((prev) => ({
        ...prev,
        password: '',
        cloudwatch: { ...prev.cloudwatch, secretAccessKey: '' },
      }));
      onSaved();
    } catch (failure) {
      setError(failure);
    } finally {
      setSaving(false);
    }
  };

  const readCaFile = (file: File | undefined): void => {
    setCaError(null);
    if (file === undefined) {
      return;
    }
    if (file.size > CA_BUNDLE_MAX_BYTES) {
      setCaError(t('integrations:form.caBundleTooLarge'));
      return;
    }
    void file.text().then((text) => {
      set({ caBundle: text });
    });
  };

  return (
    <Drawer
      title={
        target === null ? (
          t('integrations:form.createTitle')
        ) : (
          <>
            <SafeText value={target.name} /> · {t('integrations:form.editTitle')}
          </>
        )
      }
      onClose={onClose}
      data-testid="integrations-form"
      footer={
        <>
          <button
            type="button"
            className="control-button"
            disabled={testing || saving}
            onClick={() => {
              void runTest();
            }}
            data-testid="integrations-test"
          >
            {testing ? t('integrations:form.testing') : t('integrations:form.test')}
          </button>
          <button
            type="button"
            className="control-button control-button--primary"
            disabled={saving || testing || needsPasswordAgain || cloudWatchBlocked}
            onClick={() => {
              void save();
            }}
            data-testid="integrations-save"
          >
            {saving ? t('integrations:form.saving') : t('integrations:form.save')}
          </button>
          <button
            type="button"
            className="control-button"
            onClick={onClose}
            data-testid="integrations-cancel"
          >
            {t('integrations:form.cancel')}
          </button>
        </>
      }
    >
      <div className="admin-form-grid">
        <Field label={t('integrations:form.vendor')} error={fieldError('vendor')}>
          <select
            className="admin-select"
            value={s.vendor}
            onChange={(e) => {
              changeVendor(e.target.value as Vendor);
            }}
            data-testid="integrations-vendor"
          >
            {VENDORS.map((v) => (
              <option key={v} value={v}>
                {t(`integrations:vendor.${v}`)}
              </option>
            ))}
          </select>
        </Field>
        <Field label={t('integrations:form.variant')} error={fieldError('variant')}>
          <select
            className="admin-select"
            value={s.variant}
            onChange={(e) => {
              set({ variant: e.target.value as Variant });
            }}
            data-testid="integrations-variant"
          >
            {variantsFor(s.vendor).map((v) => (
              <option key={v} value={v}>
                {t(`integrations:variant.${v}`)}
              </option>
            ))}
          </select>
        </Field>
        <Field
          label={t('integrations:form.name')}
          help={t('integrations:form.nameHelp')}
          error={fieldError('name')}
        >
          <input
            className="admin-input"
            maxLength={NAME_MAX}
            value={s.name}
            onChange={(e) => {
              set({ name: e.target.value });
            }}
            data-testid="integrations-name"
          />
        </Field>
        <Field
          label={t('integrations:form.host')}
          help={t('integrations:form.hostHelp')}
          error={fieldError('host')}
        >
          <input
            className="admin-input admin-input--mono"
            maxLength={HOST_MAX + 2}
            value={s.host}
            autoComplete="off"
            onChange={(e) => {
              set({ host: e.target.value });
            }}
            data-testid="integrations-host"
          />
        </Field>
        <Field label={t('integrations:form.port')} error={fieldError('port')}>
          <input
            className="admin-input"
            inputMode="numeric"
            placeholder={String(DEFAULT_PORT[s.vendor])}
            value={s.port}
            onChange={(e) => {
              set({ port: e.target.value.replace(/[^0-9]/g, '').slice(0, 5) });
            }}
            data-testid="integrations-port"
          />
        </Field>
        {s.vendor === 'oracle' ? (
          <Field
            label={t('integrations:form.oracleService')}
            help={t('integrations:form.oracleServiceHelp')}
            error={fieldError('oracle_service')}
          >
            <input
              className="admin-input admin-input--mono"
              maxLength={IDENTIFIER_MAX}
              value={s.oracleService}
              onChange={(e) => {
                set({ oracleService: e.target.value });
              }}
              data-testid="integrations-oracle-service"
            />
          </Field>
        ) : (
          <Field
            label={t('integrations:form.database')}
            help={t('integrations:form.databaseHelp', {
              value:
                s.vendor === 'postgresql' ? 'postgres' : s.vendor === 'sqlserver' ? 'master' : '-',
            })}
            error={fieldError('database')}
          >
            <input
              className="admin-input admin-input--mono"
              maxLength={IDENTIFIER_MAX}
              value={s.database}
              onChange={(e) => {
                set({ database: e.target.value });
              }}
              data-testid="integrations-database"
            />
          </Field>
        )}
        <Field
          label={t('integrations:form.username')}
          help={t('integrations:form.usernameHelp')}
          error={fieldError('username')}
        >
          <input
            className="admin-input admin-input--mono"
            maxLength={IDENTIFIER_MAX}
            autoComplete="off"
            value={s.username}
            onChange={(e) => {
              set({ username: e.target.value });
            }}
            data-testid="integrations-username"
          />
        </Field>
        <Field
          label={t('integrations:form.password')}
          help={target === null ? undefined : t('integrations:form.passwordSet')}
          error={
            fieldError('password') ??
            (needsPasswordAgain ? t('integrations:form.passwordRequiredAgain') : null)
          }
        >
          <input
            className="admin-input"
            type="password"
            maxLength={PASSWORD_MAX}
            autoComplete="new-password"
            value={s.password}
            onChange={(e) => {
              set({ password: e.target.value });
            }}
            data-testid="integrations-password"
          />
        </Field>
        <Field
          label={t('integrations:form.tls')}
          help={t(`integrations:tlsHelp.${s.tlsMode}`)}
          error={fieldError('tls_mode')}
        >
          <select
            className="admin-select"
            value={s.tlsMode}
            onChange={(e) => {
              set({ tlsMode: e.target.value as TlsMode });
            }}
            data-testid="integrations-tls"
          >
            {tlsModesFor(s.vendor).map((m) => (
              <option key={m} value={m}>
                {t(`integrations:tls.${m}`)}
              </option>
            ))}
          </select>
        </Field>
        <Field
          group
          label={t('integrations:form.driver')}
          help={s.driver === 'auto' ? t('integrations:driverAutoHelp') : undefined}
          error={fieldError('driver')}
        >
          <div className="integrations-items" data-testid="integrations-driver-select">
            <label className="admin-field--inline">
              <input
                type="radio"
                name="integrations-driver"
                checked={s.driver === 'auto'}
                onChange={() => {
                  set({ driver: 'auto' });
                }}
                data-testid="integrations-driver-auto"
              />{' '}
              {t('integrations:driverAuto')}
            </label>
            {candidates.map((c, index) => (
              <label key={index} className="admin-field--inline" data-driver-index={index}>
                <input
                  type="radio"
                  name="integrations-driver"
                  disabled={!c.usable}
                  checked={s.driver === c.id}
                  onChange={() => {
                    set({ driver: c.id });
                  }}
                />{' '}
                {c.source === 'shipped' ? (
                  t('integrations:driverShipped')
                ) : (
                  <SafeText value={c.id} mono />
                )}
                {c.version === null ? null : (
                  <>
                    {' '}
                    <SafeText value={c.version} mono />
                  </>
                )}
                {c.usable ? null : (
                  <span className="admin-muted"> · {t('integrations:drivers.notUsable')}</span>
                )}
              </label>
            ))}
          </div>
        </Field>
      </div>
      {s.tlsMode === 'verify_full' ? (
        <Field
          group
          label={t('integrations:form.caBundle')}
          help={t('integrations:form.caBundleHelp')}
          error={caError ?? fieldError('ca_bundle')}
        >
          <>
            {target?.caBundle && s.caBundle === null ? (
              <span className="admin-note" data-testid="integrations-ca-saved">
                {t('integrations:form.caBundleSaved', {
                  count: target.caBundle.certificates,
                  time: format.dateTime(Date.parse(target.caBundle.earliestExpiry)),
                })}{' '}
                <button
                  type="button"
                  className="control-button"
                  onClick={() => {
                    set({ caBundle: '' });
                  }}
                >
                  {t('integrations:form.caBundleRemove')}
                </button>
              </span>
            ) : null}
            {s.caBundle === '' && target?.caBundle ? (
              <span className="admin-note">{t('integrations:form.caBundleRemoved')}</span>
            ) : null}
            <textarea
              aria-label={t('integrations:form.caBundle')}
              className="admin-input integrations-textarea"
              spellCheck={false}
              value={s.caBundle ?? ''}
              placeholder={t('integrations:form.caBundlePlaceholder')}
              onChange={(e) => {
                set({
                  caBundle:
                    e.target.value === '' && target?.caBundle === null ? null : e.target.value,
                });
              }}
              data-testid="integrations-ca-bundle"
            />
            <input
              type="file"
              accept=".pem,.crt,.cer,text/plain"
              aria-label={t('integrations:form.caBundleFile')}
              onChange={(e) => {
                readCaFile(e.target.files?.[0]);
              }}
              data-testid="integrations-ca-file"
            />
          </>
        </Field>
      ) : (
        <Notice tone="warn" data-testid="integrations-tls-warning">
          {t(`integrations:tlsHelp.${s.tlsMode}`)}
        </Notice>
      )}
      {s.variant === 'self_hosted' ? null : (
        <fieldset className="admin-panel" data-testid="integrations-aws">
          <legend className="admin-panel__title">{t('integrations:form.aws')}</legend>
          <p className="admin-field__help">{t('integrations:form.awsHelp')}</p>
          <div className="admin-form-grid">
            <Field label={t('integrations:form.awsRegion')} error={fieldError('aws_region')}>
              <input
                className="admin-input admin-input--mono"
                placeholder={t('integrations:form.awsRegionPlaceholder')}
                maxLength={32}
                value={s.awsRegion}
                onChange={(e) => {
                  set({ awsRegion: e.target.value });
                }}
                data-testid="integrations-aws-region"
              />
            </Field>
            <Field
              label={t('integrations:form.clusterIdentifier')}
              error={fieldError('cluster_identifier')}
            >
              <input
                className="admin-input admin-input--mono"
                maxLength={63}
                value={s.clusterIdentifier}
                onChange={(e) => {
                  set({ clusterIdentifier: e.target.value });
                }}
                data-testid="integrations-cluster-id"
              />
            </Field>
            <Field
              label={t('integrations:form.clusterEndpoint')}
              error={fieldError('cluster_endpoint')}
            >
              <input
                className="admin-input admin-input--mono"
                maxLength={HOST_MAX}
                value={s.clusterEndpoint}
                onChange={(e) => {
                  set({ clusterEndpoint: e.target.value });
                }}
                data-testid="integrations-cluster-endpoint"
              />
            </Field>
            <Field
              label={t('integrations:form.readerEndpoint')}
              error={fieldError('reader_endpoint')}
            >
              <input
                className="admin-input admin-input--mono"
                maxLength={HOST_MAX}
                value={s.readerEndpoint}
                onChange={(e) => {
                  set({ readerEndpoint: e.target.value });
                }}
                data-testid="integrations-reader-endpoint"
              />
            </Field>
          </div>
        </fieldset>
      )}
      {s.variant === 'self_hosted' ? null : (
        <CloudWatchSection
          value={s.cloudwatch}
          onChange={(patch) => {
            setS((prev) => ({ ...prev, cloudwatch: { ...prev.cloudwatch, ...patch } }));
          }}
          target={target}
          input={() => toInput(s, target)}
          fieldError={fieldError}
        />
      )}
      {clusterHost ? (
        <Notice tone="warn" data-testid="integrations-cluster-warning">
          {t('integrations:warning.cluster_endpoint_host')}
        </Notice>
      ) : null}
      {/* Before the items: the setup SQL the DBA runs once (docs/21 §5.1, ADR-0011 C-306). */}
      <InstallSqlFormStep vendor={s.vendor} variant={s.variant} />
      {items.length === 0 ? null : (
        <fieldset className="admin-panel">
          <legend className="admin-panel__title">{t('integrations:form.items')}</legend>
          <div className="integrations-items">
            {items.map((item) => {
              const v = s.items[item.id] ?? { enabled: item.enabled_by_default, interval: '' };
              return (
                <div key={item.id} className="integrations-item-row" data-item={item.id}>
                  <label className="admin-field--inline">
                    <input
                      type="checkbox"
                      checked={v.enabled || !item.optional}
                      disabled={!item.optional}
                      onChange={(e) => {
                        set({
                          items: { ...s.items, [item.id]: { ...v, enabled: e.target.checked } },
                        });
                      }}
                    />{' '}
                    <span className="admin-code-word">{item.id}</span>
                  </label>
                  <span className="admin-muted">
                    {item.optional ? '' : t('integrations:form.itemRequired')}
                  </span>
                  <input
                    className="admin-input"
                    inputMode="numeric"
                    aria-label={t('integrations:form.itemInterval')}
                    placeholder={String(item.default_interval_seconds)}
                    value={v.interval}
                    onChange={(e) => {
                      set({
                        items: {
                          ...s.items,
                          [item.id]: {
                            ...v,
                            interval: e.target.value.replace(/[^0-9]/g, '').slice(0, 5),
                          },
                        },
                      });
                    }}
                  />
                </div>
              );
            })}
          </div>
          {fieldError(ITEMS_FIELD) === null ? null : (
            <span className="admin-error">{fieldError(ITEMS_FIELD)}</span>
          )}
        </fieldset>
      )}
      <label className="admin-field--inline">
        <input
          type="checkbox"
          checked={s.enabled}
          onChange={(e) => {
            set({ enabled: e.target.checked });
          }}
          data-testid="integrations-enabled"
        />{' '}
        {t('integrations:form.enabled')}
      </label>
      {generalError === null ? null : (
        <ErrorState error={errorInfo(generalError)} data-testid="integrations-form-error" />
      )}
      {result === null ? null : <TestResultView result={result} reasonText={reasonText} />}
    </Drawer>
  );
}

function TestResultView({
  result,
  reasonText,
}: {
  readonly result: TestResult;
  readonly reasonText: ReturnType<typeof useReasonText>;
}) {
  const { t } = useTranslation(['integrations']);
  const format = useFormat();
  const pill = result.status === 'ok' ? 'ok' : result.status === 'warning' ? 'warning' : 'critical';
  return (
    <section
      className="integrations-test"
      aria-live="polite"
      data-testid="integrations-test-result"
      data-status={result.status}
    >
      <div className="integrations-candidate__line">
        <strong>{t('integrations:test.title')}</strong>
        <StatusPill status={pill} label={t(`integrations:test.status.${result.status}`)} />
        <span className="admin-muted">
          {t('integrations:test.duration', { duration: format.duration(result.durationMs) })}
        </span>
      </div>
      <ol className="integrations-steps">
        {result.steps.map((s) => (
          <li key={s.step} data-step={s.step} data-status={s.status}>
            <span>{t(`integrations:test.step.${s.step}`)}</span>
            <span
              className={
                s.status === 'failed'
                  ? 'admin-badge admin-badge--sm admin-badge--error'
                  : s.status === 'warning'
                    ? 'admin-badge admin-badge--sm admin-badge--warn'
                    : 'admin-badge admin-badge--sm admin-badge--default'
              }
            >
              {t(`integrations:test.stepStatus.${s.status}`)}
            </span>
          </li>
        ))}
      </ol>
      {result.reason === null ? null : (
        <p className="admin-note" data-testid="integrations-test-reason">
          <strong>{reasonText(result.reason)}</strong>
          {result.hint === null ? null : (
            <>
              {' — '}
              <SafeText value={result.hint} maxLines={4} />
            </>
          )}
        </p>
      )}
      <dl className="integrations-facts">
        {result.serverVersionText === null ? null : (
          <>
            <dt>{t('integrations:test.serverVersion')}</dt>
            <dd>
              <SafeText
                value={result.serverVersionText}
                maxLines={2}
                data-testid="integrations-test-version"
              />
            </dd>
          </>
        )}
        {result.driver === null ? null : (
          <>
            <dt>{t('integrations:test.driver')}</dt>
            <dd>
              <SafeText value={result.driver} mono />{' '}
              {result.driverVersion === null ? null : (
                <SafeText value={result.driverVersion} mono />
              )}{' '}
              <span className="admin-muted" data-testid="integrations-test-support">
                {t(`integrations:support.${result.driverSupport}`)}
              </span>
            </dd>
          </>
        )}
        {result.detail === null ? null : (
          <>
            <dt>{t('integrations:test.detail')}</dt>
            <dd>
              <SafeText value={result.detail} maxLines={4} data-testid="integrations-test-detail" />
            </dd>
          </>
        )}
        {result.unsupportedSettings.length === 0 ? null : (
          <>
            <dt>{t('integrations:test.unsupportedSettings')}</dt>
            <dd>
              {result.unsupportedSettings.map((x, i) => (
                <SafeText key={i} value={x} mono />
              ))}
            </dd>
          </>
        )}
        {result.refusedSettings.length === 0 ? null : (
          <>
            <dt>{t('integrations:test.refusedSettings')}</dt>
            <dd>
              {result.refusedSettings.map((x, i) => (
                <SafeText key={i} value={x} mono />
              ))}
            </dd>
          </>
        )}
      </dl>
      {result.warnings.map((w) => (
        <Notice key={w} tone="warn">
          {t(`integrations:warning.${w}` as never, { defaultValue: w })}
        </Notice>
      ))}
    </section>
  );
}

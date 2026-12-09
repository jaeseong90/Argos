// SPDX-License-Identifier: Apache-2.0
//
// Administration › Network devices › Devices (docs/24 §3, §5, §12.7): the registered devices with
// their state, credential and profile; registration and change in a drawer (address, port,
// namespace, name, credential (automatic: the first credential whose scope holds the address),
// profile (automatic or pinned), ping, item intervals, interface rules, tags, teams (PD-5) and
// the upstream devices of topology inhibition) with a connection test that reports each step
// (address, scope, engine, system, profile, sample) and the privacy protocol that worked when
// another one was chosen; the CSV import with a dry run first (an optional teams column: team
// names a;b); removal with a confirmation. The test never sends to an address the server refuses
// (loopback, link-local, multicast, reserved).
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { errorInfo } from '../../../api/errors';
import {
  createNetworkDevice,
  deleteNetworkDevice,
  getNetworkDependencies,
  importNetworkDevices,
  listAdminDevices,
  listNetworkCredentials,
  networkKeys,
  testNetworkDevice,
  updateNetworkDependencies,
  updateNetworkDevice,
  useNetworkAdminRead,
  useNetworkProfiles,
  type NetworkCredential,
  type NetworkDependencies,
  type NetworkDeviceRequest,
  type NetworkDeviceSettings,
  type NetworkImportResult,
  type NetworkTestResult,
} from '../../../api/network';
import { Card } from '../../../components/Card';
import { DataTable, type DataTableColumn } from '../../../components/DataTable';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { Notice } from '../../../components/Notice';
import { SafeText } from '../../../components/SafeText';
import { Select } from '../../../components/Select';
import { Switch } from '../../../components/Switch';
import { useFormat } from '../../../i18n/format';
import { MISSING_DASH } from '../../../utils/missing';
import { ConfirmDialog } from '../../admin/common/ConfirmDialog';
import { DeviceTeamsField } from '../DeviceTeamsField';
import { addressText, CSV_HEADER, csvDataRows, KNOWN_ITEMS, splitList } from '../model';
import { DeviceStateBadge, useItemName, useReason } from '../parts';
import { devicePath } from '../paths';

import { Drawer, FormField } from './parts';

/** Item intervals the server takes (docs/24 §5.1); 10 s for reachability and ping only. */
export const ITEM_INTERVALS = [10, 15, 20, 30, 60, 120, 300, 900, 3600] as const;
const FAST_ITEMS = new Set(['snmp_reachability', 'ping']);
/** Most upstream devices of one device (the dependencies API). */
export const MAX_PARENTS = 8;
/** The regular-expression interface rules of the form, with their labels. */
const REGEX_RULE_FIELDS = [
  ['includeName', 'network:rules.includeName'],
  ['excludeName', 'network:rules.excludeName'],
  ['includeAlias', 'network:rules.includeAlias'],
  ['excludeAlias', 'network:rules.excludeAlias'],
] as const;

/** Marks of a connection test step (the step name says the same in words). */
const STEP_MARK = { ok: '✓', failed: '✗' } as const;

/** Most data rows of one CSV import. */
export const CSV_MAX_ROWS = 500;

export function DevicesAdmin({
  editId,
  onEdit,
  register,
  onRegisterClosed,
}: {
  readonly editId: string | undefined;
  readonly onEdit: (id: string | undefined) => void;
  /** Open the registration form: an address to fill in, or '1' for an empty form (C-322). */
  readonly register?: string | undefined;
  readonly onRegisterClosed?: () => void;
}) {
  const { t } = useTranslation(['common', 'admin', 'network']);
  const client = useQueryClient();
  const devices = useNetworkAdminRead<NetworkDeviceSettings[]>('devices', '', (signal) =>
    listAdminDevices(signal),
  );
  const credentials = useNetworkAdminRead<NetworkCredential[]>('credentials', '', (signal) =>
    listNetworkCredentials(signal),
  );
  const [creating, setCreating] = useState(register !== undefined);
  const [importing, setImporting] = useState(false);
  const [deleting, setDeleting] = useState<NetworkDeviceSettings | null>(null);
  const [search, setSearch] = useState('');
  const remove = useMutation({
    mutationFn: (id: string) => deleteNetworkDevice(id),
    onSuccess: () => {
      setDeleting(null);
      void client.invalidateQueries({ queryKey: networkKeys.all() });
    },
  });
  const all = useMemo(() => devices.data?.data ?? [], [devices.data]);
  const needle = search.trim().toLowerCase();
  const rows = useMemo(
    () =>
      needle === ''
        ? all
        : all.filter(
            (d) =>
              d.name.toLowerCase().includes(needle) ||
              d.address.includes(needle) ||
              d.namespace.toLowerCase().includes(needle),
          ),
    [all, needle],
  );
  const credentialName = (id: string | null): string | null =>
    id === null ? null : ((credentials.data?.data ?? []).find((c) => c.id === id)?.name ?? id);
  const editing = editId === undefined ? null : (all.find((d) => d.device_id === editId) ?? null);
  const columns: DataTableColumn<NetworkDeviceSettings>[] = [
    {
      id: 'name',
      header: t('network:admin.devices.col.name'),
      value: (row) => row.name,
      sortable: true,
      grow: 2,
      minWidth: 160,
      render: (row) => (
        <Link to={devicePath(row.entity_id)} data-testid="ndm-admin-device-link">
          <SafeText value={row.name} />
        </Link>
      ),
    },
    {
      id: 'address',
      header: t('network:admin.devices.col.address'),
      value: (row) => addressText(row.address, row.port),
      sortable: true,
      width: 140,
      mono: true,
    },
    {
      id: 'namespace',
      header: t('network:admin.devices.col.namespace'),
      value: (row) => row.namespace,
      sortable: true,
      width: 112,
    },
    {
      id: 'state',
      header: t('network:admin.devices.col.state'),
      value: (row) => (row.enabled ? row.state : 'disabled'),
      width: 168,
      render: (row) => <DeviceStateBadge state={row.enabled ? row.state : 'disabled'} />,
    },
    {
      id: 'credential',
      header: t('network:admin.devices.col.credential'),
      value: (row) => credentialName(row.credential_id ?? row.credential_learnt),
      width: 160,
      render: (row) =>
        row.credential_id !== null ? (
          <span>{credentialName(row.credential_id)}</span>
        ) : row.credential_learnt !== null ? (
          <span>
            {credentialName(row.credential_learnt)}{' '}
            <span className="ndm-muted">{t('network:admin.devices.learnt')}</span>
          </span>
        ) : (
          <span className="ndm-muted">{t('network:admin.devices.auto')}</span>
        ),
    },
    {
      id: 'profile',
      header: t('network:admin.devices.col.profile'),
      value: (row) => row.profile_pin,
      width: 140,
      render: (row) =>
        row.profile_pin === null ? (
          <span className="ndm-muted">{t('network:admin.devices.auto')}</span>
        ) : (
          <span className="ndm-mono">{row.profile_pin}</span>
        ),
    },
    {
      id: 'source',
      header: t('network:admin.devices.col.source'),
      value: (row) => row.source,
      width: 104,
      render: (row) => <span>{t(`network:device.sourceOf.${row.source}`)}</span>,
    },
    {
      id: 'actions',
      header: t('network:admin.devices.col.actions'),
      value: () => null,
      width: 152,
      hideable: false,
      render: (row) => (
        <span className="admin-actions">
          <button
            type="button"
            className="control-button control-button--dense"
            onClick={() => {
              onEdit(row.device_id);
            }}
            data-testid="ndm-admin-device-edit"
          >
            {t('network:common.edit')}
          </button>
          <button
            type="button"
            className="control-button control-button--dense control-button--danger"
            onClick={() => {
              remove.reset();
              setDeleting(row);
            }}
            data-testid="ndm-admin-device-delete"
          >
            {t('network:common.delete')}
          </button>
        </span>
      ),
    },
  ];
  return (
    <>
      <Card
        title={t('network:admin.devices.title')}
        description={t('network:admin.devices.hint')}
        flush={devices.data !== undefined}
        actions={
          <span className="ndm-toolbar">
            <input
              className="ndm-input ndm-search"
              type="search"
              maxLength={128}
              value={search}
              placeholder={t('network:admin.devices.search')}
              aria-label={t('network:admin.devices.search')}
              onChange={(event) => {
                setSearch(event.target.value);
              }}
              data-testid="ndm-admin-devices-search"
            />
            <button
              type="button"
              className="control-button"
              onClick={() => {
                setImporting(true);
              }}
              data-testid="ndm-admin-import"
            >
              {t('network:admin.devices.import')}
            </button>
            <button
              type="button"
              className="control-button control-button--primary"
              onClick={() => {
                setCreating(true);
              }}
              data-testid="ndm-admin-add"
            >
              {t('network:admin.devices.add')}
            </button>
          </span>
        }
        data-testid="ndm-admin-devices"
      >
        {devices.data === undefined ? (
          devices.isPending ? (
            <LoadingState variant="table" slowHint="wait" />
          ) : (
            <ErrorState
              error={errorInfo(devices.error)}
              onRetry={() => {
                void devices.refetch();
              }}
            />
          )
        ) : (
          <DataTable
            tableId="network-admin-devices"
            caption={t('network:admin.devices.title')}
            columns={columns}
            rows={rows}
            rowKey={(row) => row.device_id}
            rowAttributes={(row) => ({ 'data-device-id': row.device_id })}
            empty={{
              title: t('network:admin.devices.none'),
              description: t('network:admin.devices.noneHint'),
            }}
          />
        )}
      </Card>
      {(creating || editing !== null) && (
        <DeviceDrawer
          device={editing}
          devices={all}
          credentials={credentials.data?.data ?? []}
          address={editing === null && register !== undefined && register !== '1' ? register : ''}
          onClose={() => {
            setCreating(false);
            if (register !== undefined) {
              onRegisterClosed?.();
            }
            onEdit(undefined);
          }}
        />
      )}
      {importing && (
        <ImportDrawer
          onClose={() => {
            setImporting(false);
          }}
        />
      )}
      <ConfirmDialog
        open={deleting !== null}
        title={t('network:admin.devices.deleteTitle')}
        impact={
          deleting === null ? null : (
            <>
              <SafeText value={deleting.name} />{' '}
              <span className="ndm-mono">{addressText(deleting.address, deleting.port)}</span>
              <span className="ndm-confirm-line">{t('network:admin.devices.deleteImpact')}</span>
            </>
          )
        }
        okLabel={t('network:common.delete')}
        pending={remove.isPending}
        error={remove.error}
        onOk={() => {
          if (deleting !== null) {
            remove.mutate(deleting.device_id);
          }
        }}
        onCancel={() => {
          setDeleting(null);
        }}
      />
    </>
  );
}

export interface DeviceFormState {
  readonly address: string;
  readonly port: string;
  readonly namespace: string;
  readonly name: string;
  readonly credentialId: string;
  readonly profilePin: string;
  readonly enabled: boolean;
  readonly pingMethod: 'auto' | 'tcp' | 'off';
  readonly tcpPorts: string;
  readonly tags: string;
  /** Team ids (PD-5: members of these teams see the device). */
  readonly teams: readonly string[];
  readonly includeName: string;
  readonly excludeName: string;
  readonly includeAlias: string;
  readonly excludeAlias: string;
  readonly includeTypes: string;
  readonly excludeTypes: string;
  readonly extended: boolean;
  readonly items: Readonly<
    Record<string, { readonly enabled: boolean; readonly interval: string }>
  >;
}

export function initialForm(device: NetworkDeviceSettings | null): DeviceFormState {
  const items: Record<string, { enabled: boolean; interval: string }> = {};
  for (const item of KNOWN_ITEMS) {
    const setting = device?.items[item];
    items[item] = {
      enabled: setting?.enabled ?? true,
      interval:
        setting?.interval_seconds === null || setting?.interval_seconds === undefined
          ? ''
          : String(setting.interval_seconds),
    };
  }
  const rules = device?.interface_rules;
  return {
    address: device?.address ?? '',
    port: String(device?.port ?? 161),
    namespace: device?.namespace ?? 'default',
    name: device === null ? '' : String(device.name),
    credentialId: device?.credential_id ?? '',
    profilePin: device?.profile_pin ?? '',
    enabled: device?.enabled ?? true,
    pingMethod: device?.ping.method ?? 'auto',
    tcpPorts: device?.ping.tcp_ports.join(', ') ?? '',
    tags:
      device === null
        ? ''
        : Object.entries(device.tags)
            .map(([k, v]) => `${k}=${String(v)}`)
            .join('\n'),
    teams: device?.teams.map((team) => team.id) ?? [],
    includeName: rules?.include_name ?? '',
    excludeName: rules?.exclude_name ?? '',
    includeAlias: rules?.include_alias ?? '',
    excludeAlias: rules?.exclude_alias ?? '',
    includeTypes: rules?.include_types.join(', ') ?? '',
    excludeTypes: rules?.exclude_types.join(', ') ?? '',
    extended: rules?.extended ?? true,
    items,
  };
}

const FORM_ERROR_KEYS = {
  required: 'network:admin.form.error.required',
  ip_literal: 'network:admin.form.error.ip_literal',
  port: 'network:admin.form.error.port',
  tag: 'network:admin.form.error.tag',
  tcp_ports: 'network:admin.form.error.tcp_ports',
  types: 'network:admin.form.error.types',
} as const;

type FormErrorCode = keyof typeof FORM_ERROR_KEYS;
type DeviceFormField = 'address' | 'port' | 'tags' | 'tcpPorts' | 'types';

/** The form's problems before sending (the server checks again). */
export function deviceFormErrors(
  form: DeviceFormState,
): Partial<Record<DeviceFormField, FormErrorCode>> {
  const errors: Partial<Record<DeviceFormField, FormErrorCode>> = {};
  if (form.address.trim() === '') errors.address = 'required';
  else if (!/^[0-9a-fA-F:.]{2,45}$/.test(form.address.trim())) errors.address = 'ip_literal';
  const port = Number(form.port);
  if (!Number.isInteger(port) || port < 1 || port > 65535) errors.port = 'port';
  for (const line of splitLines(form.tags)) {
    if (!/^[a-z_][a-z0-9_]{0,31}=.{1,128}$/.test(line)) {
      errors.tags = 'tag';
      break;
    }
  }
  if (form.pingMethod === 'tcp') {
    const ports = splitList(form.tcpPorts);
    if (
      ports.length < 1 ||
      ports.length > 4 ||
      ports.some((p) => !/^\d{1,5}$/.test(p) || Number(p) < 1 || Number(p) > 65535)
    ) {
      errors.tcpPorts = 'tcp_ports';
    }
  }
  for (const list of [form.includeTypes, form.excludeTypes]) {
    if (splitList(list).some((v) => !/^\d{1,4}$/.test(v))) errors.types = 'types';
  }
  return errors;
}

function splitLines(text: string): string[] {
  return text
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter((line) => line !== '');
}

/** The request of a valid form. */
export function deviceRequest(form: DeviceFormState): NetworkDeviceRequest {
  const tags: Record<string, string> = {};
  for (const line of splitLines(form.tags)) {
    const at = line.indexOf('=');
    tags[line.slice(0, at)] = line.slice(at + 1);
  }
  const items: NonNullable<NetworkDeviceRequest['items']> = {};
  for (const [item, setting] of Object.entries(form.items)) {
    items[item] = {
      enabled: setting.enabled,
      ...(setting.interval === '' ? {} : { interval_seconds: Number(setting.interval) }),
    };
  }
  const optional = (value: string): string | undefined =>
    value.trim() === '' ? undefined : value.trim();
  const rules: NonNullable<NetworkDeviceRequest['interface_rules']> = {
    extended: form.extended,
    include_types: splitList(form.includeTypes).map(Number),
    exclude_types: splitList(form.excludeTypes).map(Number),
  };
  const includeName = optional(form.includeName);
  const excludeName = optional(form.excludeName);
  const includeAlias = optional(form.includeAlias);
  const excludeAlias = optional(form.excludeAlias);
  return {
    address: form.address.trim(),
    port: Number(form.port),
    namespace: form.namespace.trim() === '' ? 'default' : form.namespace.trim(),
    ...(form.name.trim() === '' ? {} : { name: form.name.trim() }),
    ...(form.credentialId === '' ? {} : { credential_id: form.credentialId }),
    ...(form.profilePin === '' ? {} : { profile_pin: form.profilePin }),
    enabled: form.enabled,
    ping: {
      method: form.pingMethod,
      ...(form.pingMethod === 'tcp' ? { tcp_ports: splitList(form.tcpPorts).map(Number) } : {}),
    },
    tags,
    teams: [...form.teams],
    items,
    interface_rules: {
      ...rules,
      ...(includeName === undefined ? {} : { include_name: includeName }),
      ...(excludeName === undefined ? {} : { exclude_name: excludeName }),
      ...(includeAlias === undefined ? {} : { include_alias: includeAlias }),
      ...(excludeAlias === undefined ? {} : { exclude_alias: excludeAlias }),
    },
  };
}

function DeviceDrawer({
  device,
  devices,
  credentials,
  address = '',
  onClose,
}: {
  readonly device: NetworkDeviceSettings | null;
  readonly devices: readonly NetworkDeviceSettings[];
  readonly credentials: readonly NetworkCredential[];
  /** The address a new device's form starts with (a neighbour of the topology map). */
  readonly address?: string;
  readonly onClose: () => void;
}) {
  const { t } = useTranslation(['common', 'admin', 'network']);
  const client = useQueryClient();
  const itemName = useItemName();
  const profiles = useNetworkProfiles();
  const [form, setForm] = useState<DeviceFormState>(() =>
    device === null && address !== '' ? { ...initialForm(null), address } : initialForm(device),
  );
  const [touched, setTouched] = useState(false);
  const errors = deviceFormErrors(form);
  const valid = Object.keys(errors).length === 0;
  const patch = (next: Partial<DeviceFormState>): void => {
    setForm((current) => ({ ...current, ...next }));
  };
  const deviceId = device?.device_id ?? null;
  const dependencies = useNetworkAdminRead<NetworkDependencies>(
    'dependencies',
    deviceId ?? '',
    (signal) => getNetworkDependencies(deviceId ?? '', signal),
    { enabled: deviceId !== null },
  );
  const [parents, setParents] = useState<string[] | null>(null);
  const currentParents =
    parents ??
    (dependencies.data?.data.parents ?? [])
      .map((ref) => devices.find((d) => d.entity_id === ref.entity_id)?.device_id)
      .filter((id): id is string => id !== undefined);
  const save = useMutation({
    mutationFn: async () => {
      const body = deviceRequest(form);
      const saved =
        deviceId === null
          ? await createNetworkDevice(body)
          : await updateNetworkDevice(deviceId, body);
      if (parents !== null) {
        await updateNetworkDependencies(saved.data.device_id, parents);
      }
      return saved;
    },
    onSuccess: () => {
      void client.invalidateQueries({ queryKey: networkKeys.all() });
      onClose();
    },
  });
  const test = useMutation({
    mutationFn: () =>
      testNetworkDevice({
        address: form.address.trim(),
        port: Number(form.port),
        ...(form.credentialId === '' ? {} : { credential_id: form.credentialId }),
        ...(form.profilePin === '' ? {} : { profile_pin: form.profilePin }),
        ...(deviceId === null ? {} : { device_id: deviceId }),
      }),
  });
  const show = (field: DeviceFormField): string | null => {
    const code = errors[field];
    return touched && code !== undefined ? t(FORM_ERROR_KEYS[code]) : null;
  };
  const profileNames = (profiles.data?.data.profiles ?? []).map((p) => p.name).sort();
  const candidates = devices.filter(
    (d) => d.device_id !== deviceId && !currentParents.includes(d.device_id),
  );
  return (
    <Drawer
      title={device === null ? t('network:admin.form.addTitle') : t('network:admin.form.editTitle')}
      onClose={onClose}
      data-testid="ndm-device-form"
      footer={
        <>
          <button
            type="button"
            className="control-button"
            onClick={onClose}
            data-testid="ndm-device-form-cancel"
          >
            {t('network:common.cancel')}
          </button>
          <button
            type="button"
            className="control-button control-button--primary"
            disabled={save.isPending}
            onClick={() => {
              setTouched(true);
              if (valid) {
                save.mutate();
              }
            }}
            data-testid="ndm-device-form-save"
          >
            {save.isPending ? t('network:common.saving') : t('network:common.save')}
          </button>
        </>
      }
    >
      {device !== null && (
        <p className="ndm-muted">
          <SafeText value={device.name} />
        </p>
      )}
      <div className="admin-form-grid">
        <FormField
          label={t('network:admin.form.address')}
          help={t('network:admin.form.addressHelp')}
          error={show('address')}
        >
          <input
            className="admin-input admin-input--mono"
            value={form.address}
            maxLength={45}
            autoComplete="off"
            onChange={(event) => {
              patch({ address: event.target.value });
            }}
            data-testid="ndm-device-form-address"
          />
        </FormField>
        <FormField label={t('network:admin.form.port')} error={show('port')}>
          <input
            className="admin-input"
            inputMode="numeric"
            value={form.port}
            maxLength={5}
            onChange={(event) => {
              patch({ port: event.target.value });
            }}
            data-testid="ndm-device-form-port"
          />
        </FormField>
        <FormField
          label={t('network:admin.form.namespace')}
          help={t('network:admin.form.namespaceHelp')}
        >
          <input
            className="admin-input"
            value={form.namespace}
            maxLength={64}
            onChange={(event) => {
              patch({ namespace: event.target.value });
            }}
            data-testid="ndm-device-form-namespace"
          />
        </FormField>
        <FormField label={t('network:admin.form.name')} help={t('network:admin.form.nameHelp')}>
          <input
            className="admin-input"
            value={form.name}
            maxLength={128}
            onChange={(event) => {
              patch({ name: event.target.value });
            }}
            data-testid="ndm-device-form-name"
          />
        </FormField>
        <FormField
          label={t('network:admin.form.credential')}
          help={t('network:admin.form.credentialHelp')}
        >
          <Select<string>
            ariaLabel={t('network:admin.form.credential')}
            value={form.credentialId}
            options={[
              { value: '', label: t('network:admin.form.credentialAuto') },
              ...credentials
                .filter((c) => c.usage.includes('poll'))
                .map((c) => ({ value: c.id, label: `${c.name} (${c.version})` })),
            ]}
            width="block"
            onChange={(next) => {
              patch({ credentialId: next });
            }}
            data-testid="ndm-device-form-credential"
          />
        </FormField>
        <FormField
          label={t('network:admin.form.profile')}
          help={t('network:admin.form.profileHelp')}
        >
          <Select<string>
            ariaLabel={t('network:admin.form.profile')}
            value={form.profilePin}
            options={[
              { value: '', label: t('network:admin.form.profileAuto') },
              ...profileNames.map((name) => ({ value: name, label: name, search: name })),
            ]}
            searchable
            width="block"
            onChange={(next) => {
              patch({ profilePin: next });
            }}
            data-testid="ndm-device-form-profile"
          />
        </FormField>
        <FormField label={t('network:admin.form.ping')}>
          <Select<'auto' | 'tcp' | 'off'>
            ariaLabel={t('network:admin.form.ping')}
            value={form.pingMethod}
            options={(['auto', 'tcp', 'off'] as const).map((value) => ({
              value,
              label: t(`network:settings.pingMethod.${value}`),
            }))}
            width="block"
            onChange={(next) => {
              patch({ pingMethod: next });
            }}
            data-testid="ndm-device-form-ping"
          />
        </FormField>
        {form.pingMethod === 'tcp' && (
          <FormField label={t('network:admin.form.tcpPorts')} error={show('tcpPorts')}>
            <input
              className="admin-input"
              value={form.tcpPorts}
              maxLength={32}
              onChange={(event) => {
                patch({ tcpPorts: event.target.value });
              }}
              data-testid="ndm-device-form-tcp-ports"
            />
          </FormField>
        )}
      </div>
      <DeviceTeamsField
        value={form.teams}
        onChange={(next) => {
          patch({ teams: next });
        }}
      />
      <Switch
        checked={form.enabled}
        label={t('network:admin.form.enabled')}
        onChange={(next) => {
          patch({ enabled: next });
        }}
        data-testid="ndm-device-form-enabled"
      />
      <ConnectionTest
        pending={test.isPending}
        result={test.data?.data ?? null}
        error={test.error}
        disabled={errors.address !== undefined || errors.port !== undefined}
        onRun={() => {
          test.mutate();
        }}
      />
      <details className="admin-disclosure" data-testid="ndm-device-form-advanced">
        <summary>{t('network:admin.form.advanced')}</summary>
        <div className="ndm-form">
          <table className="ndm-simple-table" data-testid="ndm-device-form-items">
            <caption className="visually-hidden">{t('network:settings.items')}</caption>
            <thead>
              <tr>
                <th scope="col">{t('network:collection.col.item')}</th>
                <th scope="col">{t('network:settings.enabled')}</th>
                <th scope="col">{t('network:collection.col.interval')}</th>
              </tr>
            </thead>
            <tbody>
              {KNOWN_ITEMS.map((item) => {
                const setting = form.items[item] ?? { enabled: true, interval: '' };
                return (
                  <tr key={item}>
                    <td>{itemName(item)}</td>
                    <td>
                      <input
                        type="checkbox"
                        checked={setting.enabled}
                        aria-label={t('network:admin.form.itemEnabled', { item: itemName(item) })}
                        onChange={(event) => {
                          patch({
                            items: {
                              ...form.items,
                              [item]: { ...setting, enabled: event.target.checked },
                            },
                          });
                        }}
                      />
                    </td>
                    <td>
                      <Select<string>
                        ariaLabel={t('network:admin.form.itemInterval', { item: itemName(item) })}
                        value={setting.interval}
                        options={[
                          { value: '', label: t('network:settings.intervalDefault') },
                          ...ITEM_INTERVALS.filter((s) => s > 10 || FAST_ITEMS.has(item)).map(
                            (s) => ({
                              value: String(s),
                              label: t('network:settings.seconds', { count: s }),
                            }),
                          ),
                        ]}
                        dense
                        onChange={(next) => {
                          patch({
                            items: { ...form.items, [item]: { ...setting, interval: next } },
                          });
                        }}
                      />
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
          <div className="admin-form-grid" data-testid="ndm-device-form-rules">
            {REGEX_RULE_FIELDS.map(([field, label]) => (
              <FormField key={field} label={t(label)} help={t('network:admin.form.regexHelp')}>
                <input
                  className="admin-input admin-input--mono"
                  value={form[field]}
                  maxLength={256}
                  onChange={(event) => {
                    patch({ [field]: event.target.value });
                  }}
                />
              </FormField>
            ))}
            <FormField
              label={t('network:rules.includeTypes')}
              help={t('network:admin.form.typesHelp')}
              error={show('types')}
            >
              <input
                className="admin-input"
                value={form.includeTypes}
                maxLength={128}
                onChange={(event) => {
                  patch({ includeTypes: event.target.value });
                }}
              />
            </FormField>
            <FormField
              label={t('network:rules.excludeTypes')}
              help={t('network:admin.form.typesHelp')}
            >
              <input
                className="admin-input"
                value={form.excludeTypes}
                maxLength={128}
                onChange={(event) => {
                  patch({ excludeTypes: event.target.value });
                }}
              />
            </FormField>
          </div>
          <Switch
            checked={form.extended}
            label={t('network:rules.extended')}
            onChange={(next) => {
              patch({ extended: next });
            }}
          />
          <FormField
            label={t('network:admin.form.tags')}
            help={t('network:admin.form.tagsHelp')}
            error={show('tags')}
          >
            <textarea
              className="admin-input ndm-csv"
              value={form.tags}
              maxLength={8192}
              onChange={(event) => {
                patch({ tags: event.target.value });
              }}
              data-testid="ndm-device-form-tags"
            />
          </FormField>
        </div>
      </details>
      {deviceId !== null && (
        <div className="ndm-form" data-testid="ndm-device-form-parents">
          <strong>{t('network:settings.parents')}</strong>
          <p className="admin-field__help">{t('network:admin.form.parentsHelp')}</p>
          <div className="ndm-chips">
            {currentParents.length === 0 && (
              <span className="ndm-muted">{t('network:settings.noParents')}</span>
            )}
            {currentParents.map((id) => {
              const parent = devices.find((d) => d.device_id === id);
              return (
                <span key={id} className="admin-chip" data-testid="ndm-device-form-parent">
                  {parent === undefined ? id : <SafeText value={parent.name} />}{' '}
                  <button
                    type="button"
                    className="control-button control-button--dense"
                    aria-label={t('network:admin.form.removeParent')}
                    onClick={() => {
                      setParents(currentParents.filter((p) => p !== id));
                    }}
                  >
                    ×
                  </button>
                </span>
              );
            })}
          </div>
          {currentParents.length < MAX_PARENTS && candidates.length > 0 && (
            <Select<string>
              ariaLabel={t('network:admin.form.addParent')}
              value={null}
              placeholder={t('network:admin.form.addParent')}
              options={candidates.map((d) => ({
                value: d.device_id,
                label: (
                  <>
                    <SafeText value={d.name} />{' '}
                    <span className="ndm-muted ndm-mono">{d.address}</span>
                  </>
                ),
                search: `${d.name.toLowerCase()} ${d.address}`,
              }))}
              searchable
              width="lg"
              onChange={(next) => {
                setParents([...currentParents, next]);
              }}
              data-testid="ndm-device-form-add-parent"
            />
          )}
        </div>
      )}
      {save.isError && (
        <ErrorState error={errorInfo(save.error)} compact data-testid="ndm-device-form-error" />
      )}
    </Drawer>
  );
}

/** The connection test and its steps (docs/24 §3.5). */
function ConnectionTest({
  pending,
  result,
  error,
  disabled,
  onRun,
}: {
  readonly pending: boolean;
  readonly result: NetworkTestResult | null;
  readonly error: unknown;
  readonly disabled: boolean;
  readonly onRun: () => void;
}) {
  const { t } = useTranslation(['common', 'network']);
  const format = useFormat();
  const reasonOf = useReason();
  return (
    <div className="ndm-form" data-testid="ndm-device-test">
      <span className="ndm-toolbar ndm-toolbar--start">
        <button
          type="button"
          className="control-button"
          disabled={pending || disabled}
          onClick={onRun}
          data-testid="ndm-device-test-run"
        >
          {pending ? t('network:test.running') : t('network:test.run')}
        </button>
        <span className="admin-field__help">{t('network:test.help')}</span>
      </span>
      {error !== null && error !== undefined && <ErrorState error={errorInfo(error)} compact />}
      {result !== null && (
        <>
          <Notice
            tone={result.ok ? 'success' : 'error'}
            data-testid="ndm-device-test-result"
            live="polite"
          >
            {result.ok ? t('network:test.ok') : t('network:test.failed')}
          </Notice>
          <ol className="ndm-steps" data-testid="ndm-device-test-steps">
            {result.steps.map((step) => {
              const reason = reasonOf(step.reason);
              return (
                <li
                  key={step.step}
                  data-step={step.step}
                  data-ok={step.ok ? 'true' : 'false'}
                  data-testid="ndm-device-test-step"
                >
                  <span className={step.ok ? 'ndm-step--ok' : 'ndm-step--fail'}>
                    {step.ok ? STEP_MARK.ok : STEP_MARK.failed}{' '}
                    {t(`network:test.step.${step.step}`)}
                  </span>
                  <span className="ndm-muted ndm-num">{format.duration(step.millis)}</span>
                  {reason.text !== null && (
                    <span className="ndm-reason">
                      <span data-reason={step.reason ?? ''}>{reason.text}</span>
                      {reason.hint !== null && (
                        <span className="ndm-reason__hint">{reason.hint}</span>
                      )}
                    </span>
                  )}
                </li>
              );
            })}
          </ol>
          {result.suggestion !== null && (
            <Notice tone="warn" data-testid="ndm-device-test-suggestion">
              {t('network:test.suggestion', { protocol: result.suggestion })}
            </Notice>
          )}
          <div className="ndm-facts">
            {result.sys_name !== null && (
              <span className="ndm-fact">
                <span className="ndm-fact__label">{t('network:device.sysName')}</span>
                <SafeText value={result.sys_name} />
              </span>
            )}
            {result.sys_object_id !== null && (
              <span className="ndm-fact">
                <span className="ndm-fact__label">{t('network:device.sysObjectId')}</span>
                <span className="ndm-mono">{result.sys_object_id}</span>
              </span>
            )}
            <span className="ndm-fact">
              <span className="ndm-fact__label">{t('network:device.profile')}</span>
              <span className="ndm-mono" data-testid="ndm-device-test-profile">
                {result.profile ?? MISSING_DASH}
              </span>
            </span>
            {result.missing_oids > 0 && (
              <span className="ndm-fact" data-testid="ndm-device-test-missing">
                {t('network:test.missing', { count: result.missing_oids })}
              </span>
            )}
          </div>
          {result.sys_descr !== null && (
            <p className="ndm-muted">
              <SafeText value={result.sys_descr} maxLines={2} />
            </p>
          )}
        </>
      )}
    </div>
  );
}

/** CSV import: paste, check (dry run), then import what the check accepted. */
function ImportDrawer({ onClose }: { readonly onClose: () => void }) {
  const { t } = useTranslation(['common', 'network']);
  const client = useQueryClient();
  const [csv, setCsv] = useState(`${CSV_HEADER}\n`);
  const [checked, setChecked] = useState<NetworkImportResult | null>(null);
  const rows = csvDataRows(csv);
  const run = useMutation({
    mutationFn: (dryRun: boolean) => importNetworkDevices(csv, dryRun),
    onSuccess: (answer) => {
      if (answer.data.dry_run) {
        setChecked(answer.data);
      } else {
        void client.invalidateQueries({ queryKey: networkKeys.all() });
        setChecked(answer.data);
      }
    },
  });
  const done = checked !== null && !checked.dry_run;
  const refused =
    checked === null
      ? []
      : Object.entries(checked.refused).sort(([a], [b]) => Number(a) - Number(b));
  return (
    <Drawer
      title={t('network:admin.import.title')}
      onClose={onClose}
      data-testid="ndm-import"
      footer={
        done ? (
          <button
            type="button"
            className="control-button control-button--primary"
            onClick={onClose}
            data-testid="ndm-import-done"
          >
            {t('network:common.close')}
          </button>
        ) : (
          <>
            <button
              type="button"
              className="control-button"
              disabled={run.isPending || rows === 0 || rows > CSV_MAX_ROWS}
              onClick={() => {
                run.mutate(true);
              }}
              data-testid="ndm-import-check"
            >
              {t('network:admin.import.check')}
            </button>
            <button
              type="button"
              className="control-button control-button--primary"
              disabled={run.isPending || checked === null || checked.rows - refused.length === 0}
              onClick={() => {
                run.mutate(false);
              }}
              data-testid="ndm-import-run"
            >
              {t('network:admin.import.run', {
                count: checked === null ? 0 : checked.rows - refused.length,
              })}
            </button>
          </>
        )
      }
    >
      <p className="admin-field__help">
        {t('network:admin.import.help', { header: CSV_HEADER, max: CSV_MAX_ROWS })}
      </p>
      <textarea
        className="admin-input ndm-csv"
        value={csv}
        spellCheck={false}
        maxLength={512 * 1024}
        aria-label={t('network:admin.import.title')}
        onChange={(event) => {
          setCsv(event.target.value);
          setChecked(null);
        }}
        data-testid="ndm-import-csv"
      />
      <p className="ndm-muted" data-testid="ndm-import-rows">
        {rows > CSV_MAX_ROWS
          ? t('network:admin.import.tooMany', { count: rows, max: CSV_MAX_ROWS })
          : t('network:admin.import.rows', { count: rows })}
      </p>
      {run.isError && <ErrorState error={errorInfo(run.error)} compact />}
      {checked !== null && (
        <div
          className="ndm-form"
          data-testid="ndm-import-result"
          data-dry-run={checked.dry_run ? 'true' : 'false'}
        >
          <Notice tone={refused.length === 0 ? 'success' : 'warn'}>
            {checked.dry_run
              ? t('network:admin.import.checked', { rows: checked.rows, refused: refused.length })
              : t('network:admin.import.created', {
                  count: checked.created,
                  refused: refused.length,
                })}
          </Notice>
          {refused.length > 0 && (
            <table className="ndm-simple-table" data-testid="ndm-import-refused">
              <caption className="visually-hidden">{t('network:admin.import.refusedRows')}</caption>
              <thead>
                <tr>
                  <th scope="col">{t('network:admin.import.row')}</th>
                  <th scope="col">{t('network:admin.import.reason')}</th>
                </tr>
              </thead>
              <tbody>
                {refused.map(([row, reason]) => (
                  <tr key={row} data-testid="ndm-import-refused-row">
                    <td className="ndm-num">{row}</td>
                    <td className="ndm-mono">{reason}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
        </div>
      )}
    </Drawer>
  );
}

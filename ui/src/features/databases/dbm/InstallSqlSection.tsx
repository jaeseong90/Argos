// SPDX-License-Identifier: Apache-2.0
//
// The setup SQL of one engine with its own hosting and version choice (docs/21 §5.1, ADR-0011
// C-306): the registration form of Admin › Database monitoring (step "prepare the database") and
// the collection tab of a database use it. The script comes from the administrator-only reader
// GET /admin/integrations/install-sql; the choice starts at the target's hosting and the reported
// server version, and the DBA may pick another (e.g. an RDS target before its first connection).
import { useId, useState } from 'react';
import { useTranslation } from 'react-i18next';

import { variantsFor, type Vendor } from '../../../api/admin/integrations';
import { useInstallSql } from '../../../api/dbm';

import { installScriptOf } from './adapters';
import { InstallSqlPanel } from './InstallSqlPanel';

/** A version choice: the server's form (major[.minor]) and the name operators know it by. */
export interface InstallVersion {
  readonly value: string;
  readonly label: string;
}

function same(...values: string[]): InstallVersion[] {
  return values.map((value) => ({ value, label: value }));
}

/**
 * The versions the setup scripts know, newest first, in the reader's `version` form (major[.minor]:
 * the server rejects anything else): SQL Server by its major version (17 is 2025, 16 is 2022, ...)
 * and Oracle by its release (23 is 23ai, 19 is 19c), each named as operators know it.
 */
export const INSTALL_VERSIONS: Readonly<Record<Vendor, readonly InstallVersion[]>> = {
  postgresql: same('18', '17', '16', '15', '14', '13', '12', '11', '10', '9.6'),
  mysql: same('8.4', '8.0', '5.7', '5.6'),
  sqlserver: [
    { value: '17', label: '2025' },
    { value: '16', label: '2022' },
    { value: '15', label: '2019' },
    { value: '14', label: '2017' },
    { value: '13', label: '2016' },
    { value: '12', label: '2014' },
    { value: '11', label: '2012' },
  ],
  oracle: [
    { value: '23', label: '23ai' },
    { value: '21', label: '21c' },
    { value: '19', label: '19c' },
    { value: '18', label: '18c' },
    { value: '12', label: '12c' },
    { value: '11', label: '11g' },
  ],
};

/**
 * The script version of a reported server version, in the reader's form: "16.4" -> "16"
 * (PostgreSQL), "9.6.24" -> "9.6", "8.0.36" -> "8.0" (MySQL), "16.0" -> "16" (SQL Server 2022),
 * "19.0" or "19c" -> "19" (Oracle); a product year or release name ("2022", "23ai") finds its
 * version too. Null when the version is not one the scripts know (the newest script is then
 * offered first).
 */
export function installVersionOf(vendor: Vendor, reported: string | null): string | null {
  if (reported === null || reported.trim() === '') {
    return null;
  }
  const text = reported.trim().toLowerCase();
  const known = INSTALL_VERSIONS[vendor];
  const byLabel = known.find((v) => v.label.toLowerCase() === text);
  if (byLabel !== undefined) {
    return byLabel.value;
  }
  const parts = /^(\d{1,4})(?:\.(\d{1,3}))?/.exec(text);
  if (parts === null) {
    return null;
  }
  const major = parts[1] ?? '';
  const minor = parts[2];
  const values = new Set(known.map((v) => v.value));
  const full = minor === undefined ? null : `${String(Number(major))}.${String(Number(minor))}`;
  if (full !== null && values.has(full)) {
    return full;
  }
  const plain = String(Number(major));
  if (values.has(plain)) {
    return plain;
  }
  // A product year (SQL Server "2019") names its version by label.
  return known.find((v) => v.label === major)?.value ?? null;
}

export interface InstallSqlSectionProps {
  readonly vendor: Vendor;
  /** The target's hosting (self_hosted, aws_rds, aws_aurora), when known. */
  readonly variant?: string | null;
  /** The server version the target reported, when known. */
  readonly serverVersion?: string | null;
  /** Only the steps this collection item needs. */
  readonly item?: string | null;
  readonly 'data-testid'?: string;
}

interface InstallChoice {
  /** The engine, hosting and reported version the choice was made from. */
  readonly base: string;
  readonly variant: string;
  readonly version: string | null;
}

export function InstallSqlSection({
  vendor,
  variant: initialVariant = null,
  serverVersion = null,
  item = null,
  'data-testid': testId,
}: InstallSqlSectionProps) {
  const variants = variantsFor(vendor);
  const startVariant =
    initialVariant !== null && (variants as readonly string[]).includes(initialVariant)
      ? initialVariant
      : (variants[0] ?? 'self_hosted');
  const startVersion =
    installVersionOf(vendor, serverVersion) ?? INSTALL_VERSIONS[vendor][0]?.value ?? null;
  // The DBA's choice holds while the engine, hosting and reported version stay; a change of any
  // (the form changed) starts the choice again from them.
  const base = `${vendor}|${startVariant}|${startVersion ?? ''}`;
  const [picked, setPicked] = useState<InstallChoice | null>(null);
  const choice: InstallChoice =
    picked !== null && picked.base === base
      ? picked
      : { base, variant: startVariant, version: startVersion };
  const { variant, version } = choice;
  const install = useInstallSql({ vendor, variant, version });
  const script = install.data === undefined ? null : installScriptOf(install.data.data);
  return (
    <InstallSqlPanel
      script={script}
      variants={variants}
      variant={variant}
      onVariantChange={(next) => {
        setPicked({ ...choice, variant: next });
      }}
      versions={INSTALL_VERSIONS[vendor]}
      version={version}
      onVersionChange={(next) => {
        setPicked({ ...choice, version: next });
      }}
      item={item}
      loading={install.isPending}
      data-testid={testId}
    />
  );
}

/**
 * The "prepare the database" step of the registration form: closed until asked for (the form stays
 * short), then the setup SQL of the form's engine and hosting.
 */
export function InstallSqlFormStep({
  vendor,
  variant,
}: {
  readonly vendor: Vendor;
  readonly variant: string;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const [open, setOpen] = useState(false);
  const bodyId = useId();
  return (
    <fieldset className="admin-panel dbm-install-step" data-testid="integrations-install-sql">
      <legend className="admin-panel__title">{t('dbm:install.formTitle')}</legend>
      <p className="dbm-muted">{t('dbm:install.formHint')}</p>
      <button
        type="button"
        className="control-button"
        aria-expanded={open}
        aria-controls={bodyId}
        onClick={() => {
          setOpen((v) => !v);
        }}
        data-testid="integrations-install-sql-toggle"
      >
        {open ? t('dbm:install.hide') : t('dbm:install.show')}
      </button>
      <div id={bodyId} hidden={!open}>
        {open && (
          <InstallSqlSection
            vendor={vendor}
            variant={variant}
            data-testid="integrations-install-sql-panel"
          />
        )}
      </div>
    </fieldset>
  );
}

/**
 * The fix SQL of one reduced collection item (Admin › Database monitoring health drawer): closed
 * until asked for, then the setup steps that item needs.
 */
export function InstallSqlFix({
  vendor,
  variant,
  serverVersion,
  item,
}: {
  readonly vendor: Vendor;
  readonly variant: string;
  readonly serverVersion: string | null;
  readonly item: string;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const [open, setOpen] = useState(false);
  const bodyId = useId();
  return (
    <div className="dbm-install-fix" data-testid="integrations-fix-sql">
      <button
        type="button"
        className="dbm-text-button"
        aria-expanded={open}
        aria-controls={bodyId}
        onClick={() => {
          setOpen((v) => !v);
        }}
        data-testid="integrations-fix-sql-toggle"
      >
        {open ? t('dbm:install.hideFix') : t('dbm:install.showFix')}
      </button>
      <div id={bodyId} hidden={!open}>
        {open && (
          <InstallSqlSection
            vendor={vendor}
            variant={variant}
            serverVersion={serverVersion}
            item={item}
            data-testid="integrations-fix-sql-panel"
          />
        )}
      </div>
    </div>
  );
}

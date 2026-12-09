// SPDX-License-Identifier: Apache-2.0
//
// Setup SQL of a database engine (docs/21 §5.1, ADR-0011 C-306): the ordered statements a DBA runs
// once so the monitoring account can read what Argos collects, each with why it is needed, who
// runs it in which database and which collection items it enables. The variant (self-hosted, RDS,
// Aurora) and the server version pick the script; "copy all" copies the script with the reasons
// as SQL comments. The password stays the placeholder `<password>`: this screen never asks for
// it and Argos never runs the script (the notice says so). With `item`, only the steps that item
// needs are shown (the fix SQL of a reduced item).
//
// Script texts come from the server and are shown as code (CodeBlock, text only).
import { useTranslation } from 'react-i18next';

import { CodeBlock } from '../../../components/CodeBlock';
import { CopyValueButton } from '../../../components/CopyValueButton';
import { Notice } from '../../../components/Notice';
import { SafeText } from '../../../components/SafeText';
import { Select, type SelectOption } from '../../../components/Select';

import {
  itemKind,
  needsPassword,
  scriptText,
  stepsFor,
  type InstallScript,
  type InstallStep,
} from './collection';

export interface InstallSqlPanelProps {
  readonly script: InstallScript | null;
  /** The variants the engine has (self_hosted, aws_rds, aws_aurora, ...) and the chosen one. */
  readonly variants?: readonly string[];
  readonly variant?: string | null;
  readonly onVariantChange?: (variant: string) => void;
  /**
   * The versions the engine's scripts differ by (the reader's major[.minor] form and the name
   * operators know it by: 16 is "2022" for SQL Server) and the chosen one (a value).
   */
  readonly versions?: readonly { readonly value: string; readonly label: string }[];
  readonly version?: string | null;
  readonly onVersionChange?: (version: string) => void;
  /** Only the steps this item needs (a reduced item's fix). */
  readonly item?: string | null;
  readonly loading?: boolean;
  readonly 'data-testid'?: string;
}

export function InstallSqlPanel({
  script,
  variants = [],
  variant = null,
  onVariantChange,
  versions = [],
  version = null,
  onVersionChange,
  item = null,
  loading = false,
  'data-testid': testId = 'dbm-install-sql',
}: InstallSqlPanelProps) {
  const { t, i18n } = useTranslation(['common', 'dbm']);
  const steps: readonly InstallStep[] =
    script === null ? [] : item === null ? script.steps : stepsFor(script, item);
  const shown: InstallScript | null = script === null ? null : { steps, notes: script.notes };
  const itemName = (id: string): string => {
    const key = `collection.item.${itemKind(id)}`;
    return i18n.exists(`dbm:${key}`) ? t(`dbm:${key}` as never) : id;
  };
  const header = (step: InstallStep, index: number): string =>
    [
      `${String(index + 1)}. ${step.purpose}`,
      t('dbm:install.connectAs', { account: String(step.connectAs) }) +
        (step.database === null
          ? ''
          : ` · ${t('dbm:install.inDatabase', { database: String(step.database) })}`),
    ].join('\n');
  const variantOptions: SelectOption<string>[] = variants.map((v) => ({
    value: v,
    label: i18n.exists(`dbm:install.variant.${v}`) ? t(`dbm:install.variant.${v}` as never) : v,
  }));
  const versionOptions: SelectOption<string>[] = versions.map((v) => ({
    value: v.value,
    label: v.label,
  }));
  return (
    <section className="dbm-install" data-testid={testId} aria-label={t('dbm:install.title')}>
      <Notice tone="info" data-testid={`${testId}-password-notice`}>
        {t('dbm:install.passwordNotice')}
      </Notice>
      {(variantOptions.length > 1 || versionOptions.length > 1) && (
        <div className="dbm-toolbar">
          {variantOptions.length > 1 && onVariantChange !== undefined && (
            <label className="dbm-fact">
              <span className="dbm-fact__label">{t('dbm:install.variantLabel')}</span>
              <Select
                ariaLabel={t('dbm:install.variantLabel')}
                value={variant}
                options={variantOptions}
                onChange={onVariantChange}
                dense
                data-testid={`${testId}-variant`}
              />
            </label>
          )}
          {versionOptions.length > 1 && onVersionChange !== undefined && (
            <label className="dbm-fact">
              <span className="dbm-fact__label">{t('dbm:install.versionLabel')}</span>
              <Select
                ariaLabel={t('dbm:install.versionLabel')}
                value={version}
                options={versionOptions}
                onChange={onVersionChange}
                dense
                data-testid={`${testId}-version`}
              />
            </label>
          )}
          <span className="dbm-toolbar__spacer" />
          {shown !== null && steps.length > 0 && (
            <CopyValueButton
              value={scriptText(shown, header)}
              label={t('dbm:install.copyAll')}
              data-testid={`${testId}-copy-all`}
            />
          )}
        </div>
      )}
      {loading ? (
        <p className="dbm-muted">{t('dbm:install.loading')}</p>
      ) : script === null ? (
        <p className="dbm-pending-api" data-testid={`${testId}-unavailable`}>
          {t('dbm:install.unavailable')}
        </p>
      ) : steps.length === 0 ? (
        <p className="dbm-muted" data-testid={`${testId}-none`}>
          {item === null
            ? t('dbm:install.empty')
            : t('dbm:install.noneForItem', { item: itemName(item) })}
        </p>
      ) : (
        <>
          {variantOptions.length <= 1 && versionOptions.length <= 1 && shown !== null && (
            <div className="dbm-toolbar">
              <span className="dbm-toolbar__spacer" />
              <CopyValueButton
                value={scriptText(shown, header)}
                label={t('dbm:install.copyAll')}
                data-testid={`${testId}-copy-all`}
              />
            </div>
          )}
          <ol className="dbm-install__steps">
            {steps.map((step, i) => (
              <li key={String(i)} className="dbm-install__step" data-testid={`${testId}-step`}>
                <span className="dbm-install__purpose">
                  <SafeText value={step.purpose} />
                </span>
                <span className="dbm-install__meta">
                  <span>
                    {t('dbm:install.connectAsLabel')} <SafeText value={step.connectAs} mono />
                  </span>
                  {step.database !== null && (
                    <span>
                      {t('dbm:install.databaseLabel')} <SafeText value={step.database} mono />
                    </span>
                  )}
                  {step.requiredFor.length > 0 && (
                    <span data-testid={`${testId}-required-for`}>
                      {t('dbm:install.enables', {
                        items: step.requiredFor.map((r) => itemName(r)).join(', '),
                      })}
                    </span>
                  )}
                </span>
                <CodeBlock
                  value={step.sql}
                  language="sql"
                  copyable
                  label={t('dbm:install.stepLabel', { index: i + 1 })}
                />
              </li>
            ))}
          </ol>
          {needsPassword({ steps, notes: [] }) && (
            <p className="dbm-muted" data-testid={`${testId}-placeholder`}>
              {t('dbm:install.placeholderHint')}
            </p>
          )}
          {script.notes.length > 0 && (
            <ul className="dbm-muted" data-testid={`${testId}-notes`}>
              {script.notes.map((note, i) => (
                <li key={String(i)}>
                  <SafeText value={note} />
                </li>
              ))}
            </ul>
          )}
        </>
      )}
    </section>
  );
}

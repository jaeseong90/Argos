// SPDX-License-Identifier: Apache-2.0
//
// The room template dialog (docs/26 4.3 (2), ADR-0011 C-328): rows × racks per row, rack depth,
// the aisle mode (hot and cold aisles alternating with the rows facing automatically, one aisle in
// front of every row, or none), aisle width, cooling units and UPS along the walls, a door, the
// rack names (prefix, digits; rows A, B, C, ...) and U height. It says how large the room becomes
// and how many racks it gets before anything changes; applying replaces the layout of the draft
// (one undo step; nothing is saved until Save).
import { useId, useState } from 'react';
import { useTranslation } from 'react-i18next';

import { Dialog } from '../custom-dashboards/Dialog';

import { ChoiceField } from './EditorFields';
import {
  templateLayout,
  TEMPLATE_PER_ROW_MAX,
  TEMPLATE_ROWS_MAX,
  TEMPLATE_UNITS_MAX,
  type AisleMode,
  type TemplateLayout,
  type TemplateSpec,
} from './model/template';

import '../custom-dashboards/customDashboards.css';
import './facility.css';

export interface TemplateDialogProps {
  readonly open: boolean;
  /** Objects of the current layout (replaced by the template). */
  readonly existing: number;
  readonly minimum: { readonly cols: number; readonly rows: number };
  readonly onApply: (layout: TemplateLayout) => void;
  readonly onClose: () => void;
}

type Numbers = 'rackRows' | 'racksPerRow' | 'cooling' | 'ups' | 'digits' | 'uHeight';

export function TemplateDialog({ open, existing, minimum, onApply, onClose }: TemplateDialogProps) {
  const { t } = useTranslation(['common', 'topology']);
  const ids = useId();
  const [form, setForm] = useState({
    rackRows: '4',
    racksPerRow: '10',
    depth: '1' as '1' | '2',
    aisle: 'hotCold' as AisleMode,
    aisleWidth: '1' as '1' | '2',
    cooling: '2',
    ups: '2',
    door: true,
    prefix: '',
    digits: '2',
    uHeight: '42',
  });
  const spec: TemplateSpec = {
    rackRows: Number(form.rackRows),
    racksPerRow: Number(form.racksPerRow),
    depth: form.depth === '2' ? 2 : 1,
    aisle: form.aisle,
    aisleWidth: form.aisleWidth === '2' ? 2 : 1,
    cooling: Number(form.cooling),
    ups: Number(form.ups),
    door: form.door,
    prefix: form.prefix.trim(),
    digits: Number(form.digits),
    uHeight: Number(form.uHeight),
    labels: {
      cold: t('topology:facilityEditor.template.cold'),
      hot: t('topology:facilityEditor.template.hot'),
      aisle: t('topology:facilityEditor.template.aisleLabel'),
    },
  };
  const layout = templateLayout(spec, minimum);
  const racks =
    typeof layout === 'string' ? 0 : layout.items.filter((i) => i.kind === 'rack').length;

  const number = (key: Numbers, max: number, min = 0) => (
    <div className="cdash-field facility-prop">
      <label className="cdash-field__label" htmlFor={`${ids}-${key}`}>
        {t(`topology:facilityEditor.template.${key}`)}
      </label>
      <input
        id={`${ids}-${key}`}
        className="ndm-input"
        type="number"
        inputMode="numeric"
        min={min}
        max={max}
        value={form[key]}
        onChange={(event) => {
          setForm({ ...form, [key]: event.target.value });
        }}
        data-testid={`facility-template-${key}`}
      />
    </div>
  );

  return (
    <Dialog
      open={open}
      title={t('topology:facilityEditor.template.title')}
      onClose={onClose}
      data-testid="facility-template"
      footer={
        <>
          <button type="button" className="control-button" onClick={onClose}>
            {t('topology:facilityEditor.template.cancel')}
          </button>
          <button
            type="button"
            className="control-button control-button--primary"
            disabled={typeof layout === 'string'}
            onClick={() => {
              if (typeof layout !== 'string') onApply(layout);
            }}
            data-testid="facility-template-apply"
          >
            {t('topology:facilityEditor.template.apply')}
          </button>
        </>
      }
    >
      <div className="facility-props__grid">
        {number('rackRows', TEMPLATE_ROWS_MAX, 1)}
        {number('racksPerRow', TEMPLATE_PER_ROW_MAX, 1)}
      </div>
      <div className="facility-props__grid">
        <ChoiceField
          label={t('topology:facilityEditor.template.aisle')}
          value={form.aisle}
          options={(['hotCold', 'same', 'none'] as const).map((m) => ({
            value: m,
            label: t(`topology:facilityEditor.template.aisleModes.${m}`),
          }))}
          onCommit={(aisle) => {
            setForm({ ...form, aisle });
          }}
          data-testid="facility-template-aisle"
        />
        <ChoiceField
          label={t('topology:facilityEditor.template.aisleWidth')}
          value={form.aisleWidth}
          options={[
            { value: '1', label: t('topology:facilityEditor.row.depthCells', { count: 1 }) },
            { value: '2', label: t('topology:facilityEditor.row.depthCells', { count: 2 }) },
          ]}
          onCommit={(aisleWidth) => {
            setForm({ ...form, aisleWidth });
          }}
          data-testid="facility-template-aisle-width"
        />
        <ChoiceField
          label={t('topology:facilityEditor.template.depth')}
          value={form.depth}
          options={[
            { value: '1', label: t('topology:facilityEditor.row.depthCells', { count: 1 }) },
            { value: '2', label: t('topology:facilityEditor.row.depthCells', { count: 2 }) },
          ]}
          onCommit={(depth) => {
            setForm({ ...form, depth });
          }}
          data-testid="facility-template-depth"
        />
        {number('uHeight', 60, 1)}
      </div>
      <p className="ndm-muted">{t(`topology:facilityEditor.template.aisleHelp.${form.aisle}`)}</p>
      <div className="facility-props__grid">
        {number('cooling', TEMPLATE_UNITS_MAX)}
        {number('ups', TEMPLATE_UNITS_MAX)}
        <div className="cdash-field facility-prop">
          <label className="topo-toolbar__check">
            <input
              type="checkbox"
              checked={form.door}
              onChange={(event) => {
                setForm({ ...form, door: event.target.checked });
              }}
              data-testid="facility-template-door"
            />{' '}
            {t('topology:facilityEditor.template.door')}
          </label>
        </div>
      </div>
      <div className="facility-props__grid">
        <div className="cdash-field facility-prop">
          <label className="cdash-field__label" htmlFor={`${ids}-prefix`}>
            {t('topology:facilityEditor.template.prefix')}
          </label>
          <input
            id={`${ids}-prefix`}
            className="ndm-input"
            maxLength={16}
            value={form.prefix}
            onChange={(event) => {
              setForm({ ...form, prefix: event.target.value });
            }}
            data-testid="facility-template-prefix"
          />
        </div>
        {number('digits', 4, 1)}
      </div>
      <p role="status" data-testid="facility-template-summary">
        {typeof layout === 'string'
          ? t(`topology:facilityEditor.template.problem.${layout}`)
          : t('topology:facilityEditor.template.summary', {
              cols: layout.cols,
              rows: layout.rows,
              count: racks,
              first: layout.items.find((i) => i.kind === 'rack')?.name ?? '',
            })}
      </p>
      {existing > 0 ? (
        <p className="cdash-field__error" data-testid="facility-template-replace">
          <span aria-hidden="true">! </span>
          {t('topology:facilityEditor.template.replace', { count: existing })}
        </p>
      ) : null}
    </Dialog>
  );
}

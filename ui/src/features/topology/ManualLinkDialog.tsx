// SPDX-License-Identifier: Apache-2.0
//
// The form of a manual link (docs/26 §3.3 and §3.4, ADR-0011 C-327): the two devices picked on
// the map, optionally an interface of each (the device's interfaces, monitored or not, by name;
// the link's state then follows those interfaces), and a description of at most 128 characters.
// A new link is drawn with POST, a change is the whole link with the version read (PUT), a delete
// asks first and sends the version; a version conflict says the link changed and offers a reload.
// The link is a fact of the network, not of one map: every map with both devices draws it, which
// the form says before a delete. Device and interface names are collected (SafeText only, SEC-131).
import { useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';

import { useNetworkInterfaces } from '../../api/network';
import {
  createManualLink,
  deleteManualLink,
  topologyKeys,
  updateManualLink,
  type TopologyManualLink,
} from '../../api/topology';
import { Notice } from '../../components/Notice';
import { SafeText } from '../../components/SafeText';
import { Select } from '../../components/Select';
import { Dialog } from '../custom-dashboards/Dialog';

import {
  draftOf,
  manualProblem,
  manualRefusal,
  manualRequest,
  MAX_MANUAL_DESCRIPTION,
  type ManualDevice,
  type ManualDraft,
  type ManualLinkModel,
  type ManualProblem,
  type ManualRefusal,
} from './model/manualLinks';

/** Interfaces the picker loads (one page by name; the note says when there are more). */
const INTERFACE_LIMIT = 200;
const NO_INTERFACE = -1;

export type ManualLinkTarget =
  | { readonly kind: 'new'; readonly a: ManualDevice; readonly b: ManualDevice }
  | { readonly kind: 'edit'; readonly link: ManualLinkModel };

export type ManualLinkDone =
  | { readonly kind: 'saved'; readonly link: TopologyManualLink }
  | { readonly kind: 'deleted'; readonly id: string };

export interface ManualLinkDialogProps {
  readonly target: ManualLinkTarget;
  readonly onDone: (done: ManualLinkDone) => void;
  readonly onClose: () => void;
}

function InterfacePicker({
  device,
  value,
  onChange,
  label,
  testId,
}: {
  readonly device: ManualDevice;
  readonly value: number | null;
  readonly onChange: (ifIndex: number | null) => void;
  readonly label: string;
  readonly testId: string;
}) {
  const { t } = useTranslation(['common', 'topology']);
  const query = useNetworkInterfaces(device.id, {
    monitored: 'all',
    sort: 'name',
    limit: INTERFACE_LIMIT,
  });
  const rows = query.data?.data ?? [];
  const more = (query.data?.meta.next_cursor ?? null) !== null;
  const options = [
    {
      value: NO_INTERFACE,
      label: t('topology:topologyEditor.manual.noInterface'),
      search: t('topology:topologyEditor.manual.noInterface').toLowerCase(),
      'data-testid': `${testId}-none`,
    },
    ...rows.map((row) => ({
      value: row.if_index,
      label: (
        <span className="topo-manual__if">
          <SafeText value={row.name} />
          {row.if_alias === null || String(row.if_alias) === '' ? null : (
            <span className="ndm-muted">
              {' · '}
              <SafeText value={row.if_alias} />
            </span>
          )}
        </span>
      ),
      search:
        `${String(row.name)} ${row.if_alias === null ? '' : String(row.if_alias)}`.toLowerCase(),
      'data-testid': `${testId}-option-${String(row.if_index)}`,
    })),
  ];
  // A chosen interface the page does not hold (beyond the first 200) stays chosen by its index.
  const known = value === null || rows.some((row) => row.if_index === value);
  return (
    <div className="topo-manual__end">
      <span className="topo-manual__label">{label}</span>
      <span className="topo-manual__device" data-testid={`${testId}-device`}>
        <SafeText value={device.name} />
      </span>
      <Select<number>
        ariaLabel={t('topology:topologyEditor.manual.interfaceOf', { end: label })}
        value={value ?? NO_INTERFACE}
        options={
          known
            ? options
            : [
                ...options,
                {
                  value: value,
                  label: t('topology:topologyEditor.manual.ifIndex', { index: value }),
                  search: String(value),
                  'data-testid': `${testId}-option-${String(value)}`,
                },
              ]
        }
        searchable
        width="block"
        disabled={query.isPending}
        onChange={(next) => {
          onChange(next === NO_INTERFACE ? null : next);
        }}
        data-testid={testId}
      />
      {query.isError ? (
        <p className="topo-panel__warn" role="alert" data-testid={`${testId}-failed`}>
          {t('topology:topologyEditor.manual.interfacesFailed')}
        </p>
      ) : more ? (
        <p className="ndm-muted">
          {t('topology:topologyEditor.manual.interfacesMore', { count: INTERFACE_LIMIT })}
        </p>
      ) : null}
    </div>
  );
}

export function ManualLinkDialog({ target, onDone, onClose }: ManualLinkDialogProps) {
  const { t } = useTranslation(['common', 'topology']);
  const queryClient = useQueryClient();
  const [draft, setDraft] = useState<ManualDraft>(() =>
    target.kind === 'edit'
      ? draftOf(target.link)
      : { a: target.a, aIfIndex: null, b: target.b, bIfIndex: null, description: '' },
  );
  const [busy, setBusy] = useState(false);
  const [tried, setTried] = useState(false);
  const [refusal, setRefusal] = useState<ManualRefusal | null>(null);
  const [confirmDelete, setConfirmDelete] = useState(false);
  const problem: ManualProblem | null = manualProblem(draft);
  const descriptionLength = draft.description.trim().length;
  const descriptionProblem =
    problem === 'descriptionLength' || problem === 'descriptionControl' ? problem : null;

  const refresh = async (): Promise<void> => {
    const devices = [draft.a?.id, draft.b?.id].filter((id): id is string => id !== undefined);
    await Promise.all([
      queryClient.invalidateQueries({ queryKey: topologyKeys.all() }),
      ...devices.map((id) =>
        queryClient.invalidateQueries({ queryKey: ['network', 'device', id] }),
      ),
    ]);
  };

  const submit = async (): Promise<void> => {
    setTried(true);
    if (problem !== null || busy) return;
    setBusy(true);
    setRefusal(null);
    try {
      const answer =
        target.kind === 'edit'
          ? await updateManualLink(target.link.id, manualRequest(draft, target.link.version))
          : await createManualLink(manualRequest(draft));
      await refresh();
      onDone({ kind: 'saved', link: answer.data });
    } catch (error) {
      setRefusal(manualRefusal(error));
    } finally {
      setBusy(false);
    }
  };

  const remove = async (): Promise<void> => {
    if (target.kind !== 'edit' || busy) return;
    setBusy(true);
    setRefusal(null);
    try {
      await deleteManualLink(target.link.id, target.link.version);
      await refresh();
      onDone({ kind: 'deleted', id: target.link.id });
    } catch (error) {
      setRefusal(manualRefusal(error));
      setConfirmDelete(false);
    } finally {
      setBusy(false);
    }
  };

  const shownProblem = tried ? problem : descriptionProblem;
  const title =
    target.kind === 'edit'
      ? t('topology:topologyEditor.manual.editTitle')
      : t('topology:topologyEditor.manual.newTitle');
  const a = draft.a;
  const b = draft.b;

  return (
    <Dialog
      open
      title={title}
      onClose={onClose}
      data-testid="topo-manual-dialog"
      footer={
        confirmDelete ? (
          <div className="topo-manual__confirm" role="group" data-testid="topo-manual-confirm">
            <span>{t('topology:topologyEditor.manual.deleteQuestion')}</span>
            <button
              type="button"
              className="control-button"
              onClick={() => {
                setConfirmDelete(false);
              }}
              disabled={busy}
              data-testid="topo-manual-delete-keep"
            >
              {t('topology:topologyEditor.manual.keep')}
            </button>
            <button
              type="button"
              className="control-button control-button--danger"
              onClick={() => {
                void remove();
              }}
              disabled={busy}
              data-testid="topo-manual-delete-confirm"
            >
              {t('topology:topologyEditor.manual.delete')}
            </button>
          </div>
        ) : (
          <>
            {target.kind === 'edit' ? (
              <button
                type="button"
                className="control-button control-button--danger topo-manual__delete"
                onClick={() => {
                  setConfirmDelete(true);
                }}
                disabled={busy}
                data-testid="topo-manual-delete"
              >
                {t('topology:topologyEditor.manual.delete')}
              </button>
            ) : null}
            <button
              type="button"
              className="control-button"
              onClick={onClose}
              disabled={busy}
              data-testid="topo-manual-cancel"
            >
              {t('topology:topologyEditor.manual.cancel')}
            </button>
            <button
              type="button"
              className="control-button control-button--primary"
              onClick={() => {
                void submit();
              }}
              disabled={busy}
              data-testid="topo-manual-save"
            >
              {target.kind === 'edit'
                ? t('topology:topologyEditor.manual.save')
                : t('topology:topologyEditor.manual.create')}
            </button>
          </>
        )
      }
    >
      <p className="topo-manual__intro">{t('topology:topologyEditor.manual.intro')}</p>
      <div className="topo-manual__ends">
        {a === null ? null : (
          <InterfacePicker
            device={a}
            value={draft.aIfIndex}
            onChange={(ifIndex) => {
              setDraft((d) => ({ ...d, aIfIndex: ifIndex }));
            }}
            label={t('topology:topologyEditor.manual.endA')}
            testId="topo-manual-a-if"
          />
        )}
        {b === null ? null : (
          <InterfacePicker
            device={b}
            value={draft.bIfIndex}
            onChange={(ifIndex) => {
              setDraft((d) => ({ ...d, bIfIndex: ifIndex }));
            }}
            label={t('topology:topologyEditor.manual.endB')}
            testId="topo-manual-b-if"
          />
        )}
      </div>
      <p className="ndm-muted">{t('topology:topologyEditor.manual.stateFromInterfaces')}</p>
      <label className="topo-manual__field">
        <span>{t('topology:topologyEditor.manual.description')}</span>
        <input
          type="text"
          className="ndm-input"
          value={draft.description}
          aria-invalid={descriptionProblem !== null}
          aria-describedby="topo-manual-description-count"
          onChange={(event) => {
            const description = event.target.value;
            setDraft((d) => ({ ...d, description }));
          }}
          data-testid="topo-manual-description"
        />
      </label>
      <p
        id="topo-manual-description-count"
        className={`topo-editor__count${descriptionLength > MAX_MANUAL_DESCRIPTION ? ' topo-editor__count--over' : ''}`}
        data-testid="topo-manual-description-count"
      >
        {t('topology:topologyEditor.count', {
          value: descriptionLength,
          max: MAX_MANUAL_DESCRIPTION,
        })}
      </p>
      {shownProblem === null ? null : (
        <p
          className="topo-panel__warn"
          role="alert"
          data-testid="topo-manual-problem"
          data-reason={shownProblem}
        >
          {t(`topology:topologyEditor.manual.problem.${shownProblem}`, {
            max: MAX_MANUAL_DESCRIPTION,
          })}
        </p>
      )}
      {refusal === null ? null : (
        <Notice
          tone="error"
          live="assertive"
          data-testid="topo-manual-refused"
          actions={
            refusal === 'versionConflict' ? (
              <button
                type="button"
                className="control-button"
                onClick={() => {
                  void refresh();
                  onClose();
                }}
                data-testid="topo-manual-reload"
              >
                {t('topology:topologyEditor.manual.reload')}
              </button>
            ) : undefined
          }
        >
          <span data-reason={refusal}>
            {t(`topology:topologyEditor.manual.refused.${refusal}`, {
              max: MAX_MANUAL_DESCRIPTION,
            })}
          </span>
        </Notice>
      )}
    </Dialog>
  );
}

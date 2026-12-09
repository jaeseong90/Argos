// SPDX-License-Identifier: Apache-2.0
//
// The options of the view widgets in the widget panel (docs/25 §4.1, ADR-0011 C-322): the saved map
// (or every visible device), device names and "problems only" of a topology widget; the equipment
// room of a floor plan widget; up to four racks (chosen room by room) and the face of a rack
// widget. A saved map, room or rack the widget names that no longer exists stays chosen and reads
// "Deleted (id)" until another is chosen (the dashboard shows "Deleted" too). Names are collected
// text: SafeText only (SEC-131).
import { useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import { useFacilityRack, useFacilityRoom, useFacilitySites } from '../../api/facility';
import { useTopologyMaps } from '../../api/topology';
import { SafeText } from '../../components/SafeText';
import { Select, type SelectOption } from '../../components/Select';

import {
  ALL_DEVICES_MAP,
  MAX_WIDGET_RACKS,
  type FacilityRackOptions,
  type FacilityRoomOptions,
  type NetworkTopologyOptions,
} from './definition';

const LABEL_MODES = ['always', 'auto', 'never'] as const;
const RACK_FACES = ['front', 'rear', 'both'] as const;

function PanelField({
  label,
  htmlFor,
  children,
}: {
  readonly label: string;
  readonly htmlFor?: string;
  readonly children: ReactNode;
}) {
  return htmlFor === undefined ? (
    <div className="cdash-field">
      <span className="cdash-field__label">{label}</span>
      {children}
    </div>
  ) : (
    <label className="cdash-field" htmlFor={htmlFor}>
      <span className="cdash-field__label">{label}</span>
      {children}
    </label>
  );
}

function ListState({ failed }: { readonly failed: boolean }) {
  const { t } = useTranslation(['common', 'dashboards']);
  return (
    <span className="cdash-muted" role="status">
      {failed ? t('dashboards:panel.view.failed') : t('dashboards:panel.view.loading')}
    </span>
  );
}

export function TopologyFields({
  options,
  onChange,
  ids,
}: {
  readonly options: NetworkTopologyOptions;
  readonly onChange: (options: NetworkTopologyOptions) => void;
  readonly ids: string;
}) {
  const { t } = useTranslation(['common', 'dashboards']);
  const maps = useTopologyMaps();
  const list = maps.data?.data ?? null;
  const choices: SelectOption<string>[] = [
    {
      value: ALL_DEVICES_MAP,
      label: t('dashboards:panel.view.allDevices'),
      'data-testid': 'cdash-panel-map-all',
    },
    ...(list ?? []).map((m) => ({
      value: m.id,
      label: <SafeText value={m.name} />,
      search: String(m.name).toLowerCase(),
      'data-testid': `cdash-panel-map-${m.id}`,
    })),
  ];
  if (list !== null && options.map !== ALL_DEVICES_MAP && !list.some((m) => m.id === options.map)) {
    choices.push({
      value: options.map,
      label: t('dashboards:panel.view.deleted', { id: options.map }),
    });
  }
  return (
    <>
      <PanelField label={t('dashboards:panel.view.map')}>
        {list === null && maps.isError ? <ListState failed /> : null}
        <Select<string>
          ariaLabel={t('dashboards:panel.view.map')}
          value={options.map}
          options={choices}
          searchable
          width="block"
          disabled={list === null && !maps.isError}
          data-testid="cdash-panel-map"
          onChange={(map) => {
            onChange({ ...options, map });
          }}
        />
        {list !== null && list.length === 0 ? (
          <span className="cdash-muted">{t('dashboards:panel.view.noMaps')}</span>
        ) : null}
      </PanelField>
      <PanelField label={t('dashboards:panel.view.labels')}>
        <Select<(typeof LABEL_MODES)[number]>
          ariaLabel={t('dashboards:panel.view.labels')}
          value={options.labels ?? 'auto'}
          options={LABEL_MODES.map((mode) => ({
            value: mode,
            label: t(`dashboards:panel.view.labelsOptions.${mode}`),
          }))}
          width="md"
          data-testid="cdash-panel-map-labels"
          onChange={(labels) => {
            onChange({ ...options, labels });
          }}
        />
      </PanelField>
      <label className="cdash-check" htmlFor={`${ids}-problems`}>
        <input
          id={`${ids}-problems`}
          type="checkbox"
          checked={options.problems_only === true}
          data-testid="cdash-panel-map-problems"
          onChange={(event) => {
            onChange({ ...options, problems_only: event.target.checked });
          }}
        />{' '}
        {t('dashboards:panel.view.problemsOnly')}
      </label>
    </>
  );
}

/** The rooms of every site as select options ("site / room"). */
function useRoomChoices(): {
  readonly choices: SelectOption<string>[] | null;
  readonly failed: boolean;
} {
  const sites = useFacilitySites();
  const list = sites.data?.data ?? null;
  return {
    failed: list === null && sites.isError,
    choices:
      list === null
        ? null
        : list.flatMap((site) =>
            site.rooms.map((room) => ({
              value: room.id,
              label: (
                <span>
                  <SafeText value={site.name} />
                  {' / '}
                  <SafeText value={room.name} />
                </span>
              ),
              search: `${String(site.name)} ${String(room.name)}`.toLowerCase(),
              'data-testid': `cdash-panel-room-${room.id}`,
            })),
          ),
  };
}

export function RoomFields({
  options,
  onChange,
}: {
  readonly options: FacilityRoomOptions;
  readonly onChange: (options: FacilityRoomOptions) => void;
}) {
  const { t } = useTranslation(['common', 'dashboards']);
  const { choices, failed } = useRoomChoices();
  const shown = [...(choices ?? [])];
  if (choices !== null && options.room !== '' && !choices.some((c) => c.value === options.room)) {
    shown.push({
      value: options.room,
      label: t('dashboards:panel.view.deleted', { id: options.room }),
    });
  }
  return (
    <PanelField label={t('dashboards:panel.view.room')}>
      {failed ? <ListState failed /> : null}
      <Select<string>
        ariaLabel={t('dashboards:panel.view.room')}
        value={options.room === '' ? null : options.room}
        options={shown}
        searchable
        width="block"
        disabled={choices === null && !failed}
        data-testid="cdash-panel-room"
        onChange={(room) => {
          onChange({ room });
        }}
      />
      {choices !== null && choices.length === 0 ? (
        <span className="cdash-muted">{t('dashboards:panel.view.noRooms')}</span>
      ) : null}
    </PanelField>
  );
}

/** One chosen rack: its name (read), or "Deleted (id)", and the remove button. */
function ChosenRack({
  rackId,
  onRemove,
}: {
  readonly rackId: string;
  readonly onRemove: () => void;
}) {
  const { t } = useTranslation(['common', 'dashboards']);
  const rack = useFacilityRack(rackId);
  const data = rack.data?.data ?? null;
  const name =
    data === null
      ? rack.isError
        ? t('dashboards:panel.view.deleted', { id: rackId })
        : rackId
      : String(data.name);
  return (
    <li className="cdash-chosen" data-testid="cdash-panel-rack-chosen">
      {data === null ? (
        <span>{name}</span>
      ) : (
        <span>
          <SafeText value={data.room_name} />
          {' / '}
          <SafeText value={data.name} />
        </span>
      )}{' '}
      <button
        type="button"
        className="control-button control-button--ghost"
        onClick={onRemove}
        data-testid="cdash-panel-rack-remove"
      >
        {t('dashboards:panel.view.removeRack', { name })}
      </button>
    </li>
  );
}

export function RackFields({
  options,
  onChange,
}: {
  readonly options: FacilityRackOptions;
  readonly onChange: (options: FacilityRackOptions) => void;
}) {
  const { t } = useTranslation(['common', 'dashboards']);
  const rooms = useRoomChoices();
  const [room, setRoom] = useState<string | null>(null);
  const [rack, setRack] = useState<string | null>(null);
  const roomQuery = useFacilityRoom(room);
  const racks = roomQuery.data?.data.racks ?? null;
  const full = options.racks.length >= MAX_WIDGET_RACKS;
  return (
    <>
      <PanelField label={t('dashboards:panel.view.racks', { max: MAX_WIDGET_RACKS })}>
        {options.racks.length === 0 ? null : (
          <ul className="cdash-chosen-list" data-testid="cdash-panel-racks">
            {options.racks.map((id) => (
              <ChosenRack
                key={id}
                rackId={id}
                onRemove={() => {
                  onChange({ ...options, racks: options.racks.filter((x) => x !== id) });
                }}
              />
            ))}
          </ul>
        )}
        {rooms.failed ? <ListState failed /> : null}
        <Select<string>
          ariaLabel={t('dashboards:panel.view.room')}
          value={room}
          options={rooms.choices ?? []}
          searchable
          width="block"
          placeholder={t('dashboards:panel.view.room')}
          disabled={full || rooms.choices === null}
          data-testid="cdash-panel-rack-room"
          onChange={(next) => {
            setRoom(next);
            setRack(null);
          }}
        />
        {room === null ? null : racks === null ? (
          <ListState failed={roomQuery.isError} />
        ) : (
          <span className="cdash-inline">
            <Select<string>
              ariaLabel={t('dashboards:panel.view.addRack')}
              value={rack}
              options={racks.map((r) => ({
                value: r.id,
                label: <SafeText value={r.name} />,
                disabled: options.racks.includes(r.id),
                search: String(r.name).toLowerCase(),
                'data-testid': `cdash-panel-rack-${r.id}`,
              }))}
              searchable
              width="md"
              disabled={full}
              data-testid="cdash-panel-rack"
              onChange={setRack}
            />
            <button
              type="button"
              className="control-button"
              disabled={full || rack === null || options.racks.includes(rack)}
              onClick={() => {
                if (rack !== null) {
                  onChange({ ...options, racks: [...options.racks, rack] });
                  setRack(null);
                }
              }}
              data-testid="cdash-panel-rack-add"
            >
              {t('dashboards:panel.view.addRack')}
            </button>
          </span>
        )}
      </PanelField>
      <PanelField label={t('dashboards:panel.view.face')}>
        <Select<(typeof RACK_FACES)[number]>
          ariaLabel={t('dashboards:panel.view.face')}
          value={options.face ?? 'front'}
          options={RACK_FACES.map((face) => ({
            value: face,
            label: t(`dashboards:panel.view.faces.${face}`),
          }))}
          width="md"
          data-testid="cdash-panel-rack-face"
          onChange={(face) => {
            onChange({ ...options, face });
          }}
        />
      </PanelField>
    </>
  );
}

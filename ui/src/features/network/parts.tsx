// SPDX-License-Identifier: Apache-2.0
//
// Small parts shared by the Network screens (docs/24 §12, ADR-0011 C-307): the state badges of a
// device, an interface and a collection item (one vocabulary with a coloured dot and a word, never
// colour alone, docs/15 §6.4), the keyboard tab strip (`role=tablist`, arrows, Home, End), a
// read's loading / error / data states, relative times with the exact time as a hint, a reason
// code in words with its hint, the three availability figures and a bit rate.
import { useRef, type KeyboardEvent, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import { errorInfo } from '../../api/errors';
import type { NetworkAvailability } from '../../api/network';
import { ErrorState } from '../../components/ErrorState';
import { Hint } from '../../components/Hint';
import { LoadingState } from '../../components/LoadingState';
import { useFormat } from '../../i18n/format';
import { formatBitRate, formatPercent } from '../../utils/format';
import { MISSING_DASH } from '../../utils/missing';

import {
  availabilityDigits,
  deviceStateTone,
  interfaceStateTone,
  isKnownItem,
  isKnownReason,
  itemTone,
  type StateTone,
} from './model';

import '../../components/badges.css';

function Badge({
  tone,
  label,
  state,
  'data-testid': testId,
}: {
  readonly tone: StateTone;
  readonly label: string;
  readonly state: string;
  readonly 'data-testid'?: string;
}) {
  return (
    <span className={`status-badge status-badge--${tone}`} data-state={state} data-testid={testId}>
      <span className="status-badge__dot" aria-hidden="true" />
      {label}
    </span>
  );
}

const DEVICE_STATE_KEYS = {
  up: 'network:state.device.up',
  down: 'network:state.device.down',
  unresponsive: 'network:state.device.unresponsive',
  unknown: 'network:state.device.unknown',
  disabled: 'network:state.device.disabled',
} as const;

/** A device state: Up, Down, SNMP not responding, Unknown, Disabled. */
export function DeviceStateBadge({
  state,
  'data-testid': testId,
}: {
  readonly state: string;
  readonly 'data-testid'?: string;
}) {
  const { t } = useTranslation(['common', 'network']);
  const key =
    state in DEVICE_STATE_KEYS
      ? DEVICE_STATE_KEYS[state as keyof typeof DEVICE_STATE_KEYS]
      : DEVICE_STATE_KEYS.unknown;
  return <Badge tone={deviceStateTone(state)} label={t(key)} state={state} data-testid={testId} />;
}

const INTERFACE_STATE_KEYS = {
  up: 'network:state.interface.up',
  down: 'network:state.interface.down',
  degraded: 'network:state.interface.degraded',
  off: 'network:state.interface.off',
  absent: 'network:state.interface.absent',
  unknown: 'network:state.interface.unknown',
} as const;

/** An interface state (docs/24 §6.4): Up, Down, Degraded, Admin down, Not present, Unknown. */
export function InterfaceStateBadge({
  status,
  'data-testid': testId,
}: {
  readonly status: string;
  readonly 'data-testid'?: string;
}) {
  const { t } = useTranslation(['common', 'network']);
  const key =
    status in INTERFACE_STATE_KEYS
      ? INTERFACE_STATE_KEYS[status as keyof typeof INTERFACE_STATE_KEYS]
      : INTERFACE_STATE_KEYS.unknown;
  return (
    <Badge tone={interfaceStateTone(status)} label={t(key)} state={status} data-testid={testId} />
  );
}

const ITEM_STATE_KEYS = {
  ok: 'network:state.item.ok',
  warning: 'network:state.item.warning',
  critical: 'network:state.item.critical',
  unknown: 'network:state.item.unknown',
} as const;

/** A collection item's health: OK, Warning, Failing, Unknown. */
export function ItemStatusBadge({
  status,
  'data-testid': testId,
}: {
  readonly status: string;
  readonly 'data-testid'?: string;
}) {
  const { t } = useTranslation(['common', 'network']);
  const key =
    status in ITEM_STATE_KEYS
      ? ITEM_STATE_KEYS[status as keyof typeof ITEM_STATE_KEYS]
      : ITEM_STATE_KEYS.unknown;
  return <Badge tone={itemTone(status)} label={t(key)} state={status} data-testid={testId} />;
}

/** A collection item's name in words ("Reachability", "Interface counters"), or its id. */
export function useItemName(): (item: string) => string {
  const { t } = useTranslation(['common', 'network']);
  return (item) => (isKnownItem(item) ? t(`network:item.${item}`) : item);
}

/**
 * A reason code (docs/24 §3.6) in words and what to do about it: the UI's own text for the codes
 * it knows; for another code, the code itself and the server's English hint.
 */
export function useReason(): (
  code: string | null | undefined,
  serverHint?: string | null,
) => { readonly text: string | null; readonly hint: string | null } {
  const { t } = useTranslation(['common', 'network']);
  return (code, serverHint = null) => {
    if (code === null || code === undefined || code === '') {
      return { text: null, hint: serverHint };
    }
    if (isKnownReason(code)) {
      return { text: t(`network:reason.${code}.text`), hint: t(`network:reason.${code}.hint`) };
    }
    return { text: code, hint: serverHint };
  };
}

export interface NetworkTab<T extends string> {
  readonly id: T;
  readonly label: string;
  /** A count next to the label (problem items), or null. */
  readonly count?: number | null;
}

/** A tab strip (`role=tablist`): arrows, Home and End move and open, the panel follows. */
export function NetworkTabs<T extends string>({
  tabs,
  value,
  onChange,
  label,
  idPrefix,
}: {
  readonly tabs: readonly NetworkTab<T>[];
  readonly value: T;
  readonly onChange: (tab: T) => void;
  readonly label: string;
  readonly idPrefix: string;
}) {
  const refs = useRef<(HTMLButtonElement | null)[]>([]);
  const move = (event: KeyboardEvent<HTMLButtonElement>, index: number): void => {
    let next: number;
    switch (event.key) {
      case 'ArrowRight':
        next = (index + 1) % tabs.length;
        break;
      case 'ArrowLeft':
        next = (index - 1 + tabs.length) % tabs.length;
        break;
      case 'Home':
        next = 0;
        break;
      case 'End':
        next = tabs.length - 1;
        break;
      default:
        return;
    }
    event.preventDefault();
    const tab = tabs[next];
    if (tab !== undefined) {
      onChange(tab.id);
      refs.current[next]?.focus();
    }
  };
  return (
    <div className="ndm-tabs" role="tablist" aria-label={label} data-testid={`${idPrefix}-tabs`}>
      {tabs.map((tab, index) => (
        <button
          key={tab.id}
          ref={(el) => {
            refs.current[index] = el;
          }}
          type="button"
          role="tab"
          id={`${idPrefix}-tab-${tab.id}`}
          aria-selected={tab.id === value}
          aria-controls={`${idPrefix}-panel`}
          tabIndex={tab.id === value ? 0 : -1}
          className="ndm-tab"
          onClick={() => {
            onChange(tab.id);
          }}
          onKeyDown={(event) => {
            move(event, index);
          }}
          data-testid={`${idPrefix}-tab-${tab.id}`}
        >
          {tab.label}
          {tab.count !== undefined && tab.count !== null && tab.count > 0 && (
            <span className="ndm-tab__count">{tab.count}</span>
          )}
        </button>
      ))}
    </div>
  );
}

/** The state of one read: children with data; else loading, or the error with retry. */
export function ReadState({
  query,
  children,
  variant = 'block',
  'data-testid': testId,
}: {
  readonly query: {
    readonly isPending: boolean;
    readonly isError: boolean;
    readonly error: unknown;
    readonly data?: unknown;
    readonly refetch: () => unknown;
  };
  readonly children: () => ReactNode;
  readonly variant?: 'table' | 'chart' | 'block';
  readonly 'data-testid'?: string;
}) {
  if (query.data !== undefined) {
    return <>{children()}</>;
  }
  if (query.isPending) {
    return <LoadingState variant={variant} />;
  }
  return (
    <ErrorState
      error={errorInfo(query.error)}
      compact
      onRetry={() => {
        void query.refetch();
      }}
      data-testid={testId === undefined ? undefined : `${testId}-error`}
    />
  );
}

/** A relative time ("2 min ago") with the exact time and zone as a hint; the dash when absent. */
export function Ago({
  iso,
  now,
  'data-testid': testId,
}: {
  readonly iso: string | null | undefined;
  readonly now: number;
  readonly 'data-testid'?: string;
}) {
  const format = useFormat();
  const ms = iso === null || iso === undefined ? Number.NaN : Date.parse(iso);
  if (Number.isNaN(ms)) {
    return (
      <span className="ndm-muted" data-testid={testId}>
        {MISSING_DASH}
      </span>
    );
  }
  return (
    <Hint title={format.dateTimeWithOffset(ms)}>
      <time dateTime={new Date(ms).toISOString()} data-testid={testId}>
        {format.relative(ms, now)}
      </time>
    </Hint>
  );
}

/** A bit rate ("1.24Gbps"), or the dash. */
export function BitRate({
  value,
  'data-testid': testId,
}: {
  readonly value: number | null | undefined;
  readonly 'data-testid'?: string;
}) {
  const format = useFormat();
  if (value === null || value === undefined || !Number.isFinite(value)) {
    return (
      <span className="ndm-muted" data-testid={testId}>
        {MISSING_DASH}
      </span>
    );
  }
  return (
    <span className="ndm-num" data-testid={testId}>
      {formatBitRate(value, format.locale)}
    </span>
  );
}

/** An availability ratio (0..1) as a percentage with the nines it needs, or the dash. */
export function availabilityText(ratio: number | null | undefined, locale: string): string {
  if (ratio === null || ratio === undefined || !Number.isFinite(ratio)) {
    return MISSING_DASH;
  }
  return formatPercent(ratio, locale, availabilityDigits(ratio));
}

/** The three availability windows (24 hours, 7 and 30 days). */
export function AvailabilityFigures({
  availability,
  'data-testid': testId,
}: {
  readonly availability: NetworkAvailability;
  readonly 'data-testid'?: string;
}) {
  const { t } = useTranslation(['common', 'network']);
  const format = useFormat();
  const windows = [
    ['h24', t('network:availability.h24'), availability.h24],
    ['d7', t('network:availability.d7'), availability.d7],
    ['d30', t('network:availability.d30'), availability.d30],
  ] as const;
  return (
    <dl className="ndm-availability" data-testid={testId}>
      {windows.map(([id, label, value]) => (
        <div
          key={id}
          className={`ndm-availability__item${
            value !== null && value < 0.99 ? ' ndm-availability__item--low' : ''
          }`}
          data-testid={testId === undefined ? undefined : `${testId}-${id}`}
          data-value={value === null ? 'null' : String(value)}
        >
          <dt>{label}</dt>
          <dd>{availabilityText(value, format.locale)}</dd>
        </div>
      ))}
    </dl>
  );
}

/** A fact of a header line: a muted label and its value. */
export function Fact({
  label,
  children,
  'data-testid': testId,
}: {
  readonly label: string;
  readonly children: ReactNode;
  readonly 'data-testid'?: string;
}) {
  return (
    <span className="ndm-fact" data-testid={testId}>
      <span className="ndm-fact__label">{label}</span>
      {children}
    </span>
  );
}

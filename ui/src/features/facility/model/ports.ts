// SPDX-License-Identifier: Apache-2.0
//
// The port panel of a switch in a rack (docs/25 §3.2, ADR-0011 C-322): the device's interfaces
// (`GET /network/devices/{id}/interfaces?monitored=all`) on a faceplate-like grid in ifIndex order,
// odd positions on the top row and even ones on the bottom row, in groups of six columns,
// at most MAX_PORTS cells ("+n" for the rest). A cell's state: up, down, administratively down,
// not monitored (and degraded or unknown for the rest), each with a colour and a glyph (never
// colour alone, docs/25 §5).

/** Most cells of the panel (docs/25 §3.2). */
export const MAX_PORTS = 96;
/** Columns of one group of the faceplate. */
export const GROUP_COLUMNS = 6;

export type PortState = 'up' | 'down' | 'admin_down' | 'degraded' | 'unmonitored' | 'unknown';

export interface PortInput {
  readonly ifIndex: number;
  /** The interface entity (its screen), null when it has none. */
  readonly entityId: string | null;
  /** docs/24 §6.4 state: up, down, degraded, off, absent, unknown. */
  readonly status: string;
  readonly monitored: boolean;
}

export interface PortCell<T extends PortInput = PortInput> {
  readonly port: T;
  readonly state: PortState;
  /** 0 = top row, 1 = bottom row. */
  readonly row: 0 | 1;
  /** Column on the faceplate (0-based). */
  readonly column: number;
  /** Group of GROUP_COLUMNS columns (a gap is drawn between groups). */
  readonly group: number;
  /** Position on the panel (1-based, the label under the cell). */
  readonly position: number;
}

export interface PortPanel<T extends PortInput = PortInput> {
  readonly cells: readonly PortCell<T>[];
  readonly columns: number;
  /** Interfaces not shown (beyond MAX_PORTS). */
  readonly overflow: number;
  readonly counts: Readonly<Record<PortState, number>>;
}

/** The state of one port (docs/25 §3.2: up, down, admin down, not monitored). */
export function portState(port: Pick<PortInput, 'status' | 'monitored'>): PortState {
  if (!port.monitored) {
    return 'unmonitored';
  }
  switch (port.status) {
    case 'up':
      return 'up';
    case 'down':
      return 'down';
    case 'off':
      return 'admin_down';
    case 'degraded':
      return 'degraded';
    default:
      return 'unknown';
  }
}

/** The glyph drawn in a cell next to its colour. */
export function portGlyph(state: PortState): string {
  switch (state) {
    case 'up':
      return '';
    case 'down':
      return '✕';
    case 'admin_down':
      return '–';
    case 'degraded':
      return '!';
    case 'unmonitored':
      return '·';
    case 'unknown':
      return '?';
  }
}

/** Lays the ports out on the faceplate (ifIndex order, ties by entity id). */
export function portPanel<T extends PortInput>(ports: readonly T[]): PortPanel<T> {
  const sorted = [...ports].sort(
    (a, b) => a.ifIndex - b.ifIndex || (a.entityId ?? '').localeCompare(b.entityId ?? ''),
  );
  const shown = sorted.slice(0, MAX_PORTS);
  const counts: Record<PortState, number> = {
    up: 0,
    down: 0,
    admin_down: 0,
    degraded: 0,
    unmonitored: 0,
    unknown: 0,
  };
  const cells = shown.map((port, index): PortCell<T> => {
    const state = portState(port);
    counts[state] += 1;
    const column = Math.floor(index / 2);
    return {
      port,
      state,
      row: index % 2 === 0 ? 0 : 1,
      column,
      group: Math.floor(column / GROUP_COLUMNS),
      position: index + 1,
    };
  });
  return {
    cells,
    columns: Math.ceil(shown.length / 2),
    overflow: Math.max(0, sorted.length - MAX_PORTS),
    counts,
  };
}

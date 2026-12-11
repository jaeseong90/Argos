// SPDX-License-Identifier: Apache-2.0
//
// Drag mode of the XLog screen (ADR-0011 C-331 (4)): a drag selects a region (default, the
// existing analysis) or zooms the time range. A view choice, not URL state: kept for the session
// so that it survives moving between screens. The toolbar switches it, and the `m` shortcut
// (utils/shortcuts.ts, app/GlobalShortcuts.tsx) toggles it on the XLog screen.
import { create } from 'zustand';

export type XLogDragMode = 'select' | 'zoom';

interface DragModeState {
  readonly mode: XLogDragMode;
  readonly setMode: (mode: XLogDragMode) => void;
}

export const useXLogDragMode = create<DragModeState>()((set) => ({
  mode: 'select',
  setMode: (mode) => {
    set({ mode });
  },
}));

/** Switches between select and zoom (the `m` shortcut). */
export function toggleXLogDragMode(): void {
  const state = useXLogDragMode.getState();
  state.setMode(state.mode === 'select' ? 'zoom' : 'select');
}

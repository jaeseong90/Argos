// SPDX-License-Identifier: Apache-2.0
//
// T-UI-578: the `m` shortcut switches the XLog drag between selecting a region and zooming the
// time range (ADR-0011 C-331 (4)) on the XLog screen only; the toolbar shows the mode, the
// perspective selector and, after a zoom, Back and Reset (docs/15 §13 shortcut table).
// Requirements (test/README.md §5): { type: 'req', description: 'F-U02' }, { type: 'req', description: 'F-U14' }
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { I18nextProvider } from 'react-i18next';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { installApiStub, uninstallApiStub, type ApiStub } from '../../../../test/apiStub';
import { renderApp, resetShellState, signedIn } from '../../../../test/renderApp';
import { createI18n } from '../../../i18n';
import { XLogToolbar, type XLogToolbarProps } from '../toolbar/XLogToolbar';

import { useXLogDragMode } from './dragMode';

// The shell and the lazily loaded XLog screen take longer when the whole suite runs in parallel.
const FIND = { timeout: 12_000 };
let stub: ApiStub;

beforeEach(() => {
  resetShellState();
  stub = installApiStub();
  useXLogDragMode.setState({ mode: 'select' });
});

afterEach(() => {
  uninstallApiStub();
  useXLogDragMode.setState({ mode: 'select' });
});

function toolbarProps(overrides: Partial<XLogToolbarProps> = {}): XLogToolbarProps {
  return {
    colorBy: 'status',
    onColorBy: vi.fn(),
    yField: 'elapsed',
    onYField: vi.fn(),
    yAxis: 'lin',
    onYAxis: vi.fn(),
    dragMode: 'select',
    onDragMode: vi.fn(),
    live: false,
    paused: false,
    onPause: vi.fn(),
    onResume: vi.fn(),
    onSelectVisible: vi.fn(),
    selectVisibleDisabled: false,
    ...overrides,
  };
}

describe('T-UI-578 XLog toolbar: perspective, drag mode and zoom (C-331 (1)(4))', () => {
  it('T-UI-578 offers the seven perspectives and the two drag modes', () => {
    const props = toolbarProps();
    render(
      <I18nextProvider i18n={createI18n('en')}>
        <XLogToolbar {...props} />
      </I18nextProvider>,
    );
    expect(screen.getByTestId('xlog-perspective')).toBeInTheDocument();
    const drag = screen.getByRole('radiogroup', { name: 'Drag action' });
    expect(within(drag).getByTestId('xlog-drag-select')).toHaveAttribute('aria-checked', 'true');
    fireEvent.click(within(drag).getByTestId('xlog-drag-zoom'));
    expect(props.onDragMode).toHaveBeenCalledWith('zoom');
    // Without a zoom there is nothing to go back to.
    expect(screen.queryByTestId('xlog-zoom-back')).toBeNull();
    expect(screen.queryByTestId('xlog-zoom-reset')).toBeNull();
  });

  it('T-UI-578 shows Back and Reset after a zoom, in English and Korean', () => {
    const props = toolbarProps({ zoomDepth: 2, onZoomBack: vi.fn(), onZoomReset: vi.fn() });
    const { unmount } = render(
      <I18nextProvider i18n={createI18n('en')}>
        <XLogToolbar {...props} />
      </I18nextProvider>,
    );
    fireEvent.click(screen.getByTestId('xlog-zoom-back'));
    expect(props.onZoomBack).toHaveBeenCalledTimes(1);
    expect(screen.getByTestId('xlog-zoom-reset')).toHaveTextContent('Reset (2 steps)');
    fireEvent.click(screen.getByTestId('xlog-zoom-reset'));
    expect(props.onZoomReset).toHaveBeenCalledTimes(1);
    unmount();
    render(
      <I18nextProvider i18n={createI18n('ko')}>
        <XLogToolbar {...props} />
      </I18nextProvider>,
    );
    expect(screen.getByTestId('xlog-zoom-back')).toHaveTextContent('뒤로');
    expect(screen.getByTestId('xlog-zoom-reset')).toHaveTextContent('처음으로(2단계)');
  });

  it('T-UI-578 m switches the drag mode on the XLog screen and nowhere else', async () => {
    signedIn(stub, { roles: ['viewer'] });
    const app = renderApp('/apps/1/stats/services?from=now-1h');
    await screen.findByTestId('app-shell', {}, FIND);
    fireEvent.keyDown(window, { key: 'm' });
    expect(useXLogDragMode.getState().mode).toBe('select');
    app.unmount();

    signedIn(stub, { roles: ['viewer'] });
    renderApp('/apps/1/xlog?from=now-1h');
    await screen.findByTestId('xlog-page', {}, FIND);
    fireEvent.keyDown(window, { key: 'm' });
    expect(useXLogDragMode.getState().mode).toBe('zoom');
    await waitFor(() => {
      expect(screen.getByTestId('xlog-drag-zoom')).toHaveAttribute('aria-checked', 'true');
    });
    fireEvent.keyDown(window, { key: 'm' });
    expect(useXLogDragMode.getState().mode).toBe('select');
  }, 40_000);
});

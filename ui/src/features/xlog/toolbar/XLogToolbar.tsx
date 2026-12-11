// SPDX-License-Identifier: Apache-2.0
//
// Chart options of the XLog screen (docs/15 §9.3 top line, 05 §2.1-1/-3/-4): colour basis (status,
// instance, top services), the y perspective (ADR-0011 C-331 (1): response time, SQL, call or CPU
// time, connection wait, SQL or call count) and its scale (linear, log), the drag mode (select a
// region or zoom the time, C-331 (4), shortcut `m`) with Back and Reset of the zoom, pause/resume
// of the realtime window while live and "select the visible range" (the keyboard alternative of a
// drag, WO-04 C-12). Every control is one tab stop; inside a segmented control the arrow keys move
// the choice (docs/15 §13.1 "같은 성격의 선택은 세그먼트 컨트롤", ADR-0010 C-271). Colour,
// perspective and scale are URL state (`color`, `y`, `scale`); the drag mode is a session choice;
// live is the global time state, switched by the top bar only (round 3: no second live control on
// the page); pause is local to the page (docs/15 §7.5). The latency threshold of the response
// (`meta.slow_threshold_ms`) is shown in the chart card's header next to the legend
// (XLogThreshold).
import { useTranslation } from 'react-i18next';

import { Segmented } from '../../../components/Segmented';
import { Select } from '../../../components/Select';
import { Y_FIELDS, type YField } from '../../../xlog/perspective';
import { useXLogFormat } from '../../../xlog/useXLogFormat';
import type { XLogDragMode } from '../zoom/dragMode';

export type ColorBasis = 'status' | 'instance' | 'service';
export type YAxis = 'lin' | 'log';

export interface XLogToolbarProps {
  readonly colorBy: ColorBasis;
  readonly onColorBy: (value: ColorBasis) => void;
  /** The y perspective (C-331 (1)); the response time when omitted (no selector). */
  readonly yField?: YField;
  readonly onYField?: (value: YField) => void;
  readonly yAxis: YAxis;
  readonly onYAxis: (value: YAxis) => void;
  /** Drag mode (C-331 (4)); no switch when omitted. */
  readonly dragMode?: XLogDragMode;
  readonly onDragMode?: (value: XLogDragMode) => void;
  /** Zooms to go back through (0 = Back and Reset hidden). */
  readonly zoomDepth?: number;
  readonly onZoomBack?: () => void;
  readonly onZoomReset?: () => void;
  /** The global live state (the top bar switches it). */
  readonly live: boolean;
  readonly paused: boolean;
  readonly onPause: () => void;
  readonly onResume: () => void;
  readonly onSelectVisible: () => void;
  /** No point to select (nothing loaded yet). */
  readonly selectVisibleDisabled: boolean;
}

const COLOR_BASES: readonly ColorBasis[] = ['status', 'instance', 'service'];

export function XLogToolbar(props: XLogToolbarProps) {
  const { t } = useTranslation(['common', 'xlog']);
  const colorLabel = t('xlog:toolbar.colorBy.label');
  const axisLabel = t('xlog:toolbar.yScale.label');
  const perspectiveLabel = t('xlog:toolbar.perspective.label');
  const dragLabel = t('xlog:toolbar.drag.label');
  const zoomDepth = props.zoomDepth ?? 0;

  return (
    <div
      className="xlog-toolbar"
      role="group"
      aria-label={t('xlog:toolbar.label')}
      data-testid="xlog-toolbar"
    >
      <span className="xlog-toolbar__field">
        <span className="xlog-toolbar__label" aria-hidden="true">
          {colorLabel}
        </span>
        <Segmented<ColorBasis>
          ariaLabel={colorLabel}
          value={props.colorBy}
          onChange={props.onColorBy}
          options={COLOR_BASES.map((value) => ({
            value,
            label: t(`xlog:toolbar.colorBy.${value}`),
            'data-testid': `xlog-colorby-${value}`,
          }))}
          data-testid="xlog-colorby"
        />
      </span>
      {props.yField !== undefined && props.onYField !== undefined ? (
        <span className="xlog-toolbar__field">
          <span className="xlog-toolbar__label" aria-hidden="true">
            {perspectiveLabel}
          </span>
          <Select<YField>
            ariaLabel={perspectiveLabel}
            value={props.yField}
            onChange={props.onYField}
            options={Y_FIELDS.map((value) => ({
              value,
              label: t(`xlog:perspective.${value}`),
              'data-testid': `xlog-perspective-${value}`,
            }))}
            data-testid="xlog-perspective"
          />
        </span>
      ) : null}
      <span className="xlog-toolbar__field">
        <span className="xlog-toolbar__label" aria-hidden="true">
          {axisLabel}
        </span>
        <Segmented<YAxis>
          ariaLabel={axisLabel}
          value={props.yAxis}
          onChange={props.onYAxis}
          options={[
            {
              value: 'lin',
              label: t('xlog:toolbar.yScale.linear'),
              'data-testid': 'xlog-yscale-linear',
            },
            { value: 'log', label: t('xlog:toolbar.yScale.log'), 'data-testid': 'xlog-yscale-log' },
          ]}
          data-testid="xlog-yscale"
        />
      </span>
      {props.dragMode !== undefined && props.onDragMode !== undefined ? (
        <span className="xlog-toolbar__field">
          <span className="xlog-toolbar__label" aria-hidden="true">
            {dragLabel}
          </span>
          <Segmented<XLogDragMode>
            ariaLabel={t('xlog:toolbar.drag.aria')}
            value={props.dragMode}
            onChange={props.onDragMode}
            options={[
              {
                value: 'select',
                label: t('xlog:toolbar.drag.select'),
                'data-testid': 'xlog-drag-select',
              },
              {
                value: 'zoom',
                label: t('xlog:toolbar.drag.zoom'),
                'data-testid': 'xlog-drag-zoom',
              },
            ]}
            data-testid="xlog-drag-mode"
          />
        </span>
      ) : null}
      {zoomDepth > 0 ? (
        <span className="xlog-toolbar__field" data-testid="xlog-zoom-controls">
          <button
            type="button"
            className="control-button"
            data-testid="xlog-zoom-back"
            onClick={props.onZoomBack}
          >
            {t('xlog:toolbar.zoom.back')}
          </button>
          <button
            type="button"
            className="control-button"
            data-testid="xlog-zoom-reset"
            onClick={props.onZoomReset}
          >
            {t('xlog:toolbar.zoom.reset', { count: zoomDepth })}
          </button>
        </span>
      ) : null}
      {props.live ? (
        props.paused ? (
          <button
            type="button"
            className="control-button"
            data-testid="xlog-resume-button"
            onClick={props.onResume}
          >
            {t('xlog:toolbar.resumeWindow')}
          </button>
        ) : (
          <button
            type="button"
            className="control-button"
            data-testid="xlog-pause-button"
            onClick={props.onPause}
          >
            {t('xlog:toolbar.pause')}
          </button>
        )
      ) : null}
      {props.live ? (
        <span className="xlog-toolbar__status" role="status" data-testid="xlog-live-status">
          {props.paused ? t('xlog:live.paused') : t('xlog:live.running')}
        </span>
      ) : null}
      {props.live && props.paused ? (
        // The chart keeps its 5-minute live window (docs/15 §7.5), whatever range the top bar's
        // picker shows ("running" already says "the last 5 minutes").
        <span className="xlog-toolbar__label" data-testid="xlog-live-window">
          {t('xlog:live.window')}
        </span>
      ) : null}
      <button
        type="button"
        className="control-button"
        // aria-disabled keeps the button in the tab order with its name while nothing is loaded.
        aria-disabled={props.selectVisibleDisabled ? true : undefined}
        data-testid="xlog-select-visible"
        onClick={() => {
          if (!props.selectVisibleDisabled) {
            props.onSelectVisible();
          }
        }}
      >
        {t('xlog:toolbar.selectVisible')}
      </button>
    </div>
  );
}

export interface XLogThresholdProps {
  /** Latency threshold of the response (ms); null when the server sent none. */
  readonly threshold: number | null;
}

/** The latency threshold line's key: a dashed swatch and the value of the response. */
export function XLogThreshold({ threshold }: XLogThresholdProps) {
  const { t } = useTranslation(['common', 'xlog']);
  const format = useXLogFormat();
  return (
    <span className="xlog-toolbar__threshold" data-testid="xlog-threshold">
      <span className="xlog-toolbar__threshold-swatch" aria-hidden="true" />
      {threshold === null
        ? t('xlog:toolbar.thresholdUnknown')
        : t('xlog:toolbar.threshold', { value: format.duration(threshold) })}
    </span>
  );
}

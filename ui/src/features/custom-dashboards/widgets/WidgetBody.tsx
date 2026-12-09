// SPDX-License-Identifier: Apache-2.0
//
// The body of a widget card by its type (docs/15 §9.14): every renderer reuses the shared screens'
// components and API wrappers (TimeSeriesChart, ValueText, DataTable, XLogCanvas, InstanceBars, the
// topology canvas, floor plan and rack elevation of the network views).
import type { Widget } from '../definition';

import { ActiveWidget } from './ActiveWidget';
import { AlertsWidget } from './AlertsWidget';
import type { WidgetEnv } from './data';
import { MetricQueryWidget } from './MetricQueryWidget';
import { NoteWidget } from './NoteWidget';
import { NumberWidget } from './NumberWidget';
import { TableWidget, TopListWidget } from './StatsWidgets';
import { TimeseriesWidget } from './TimeseriesWidget';
import { RackWidget, RoomWidget, StatusGridWidget, TopologyWidget } from './ViewWidgets';
import { XLogWidget } from './XLogWidget';

export interface WidgetBodyProps {
  readonly widget: Widget;
  /** The widget's title, or its type's name when it has none (charts are named by it). */
  readonly title: string;
  readonly env: WidgetEnv;
  /** Height in px available to the body. */
  readonly height: number;
}

export function WidgetBody({ widget, title, env, height }: WidgetBodyProps) {
  switch (widget.type) {
    case 'timeseries':
      // The chart's legend and axis take about 56 px under the plot.
      return (
        <TimeseriesWidget
          title={title}
          options={widget.options}
          env={env}
          height={Math.max(60, height - 56)}
        />
      );
    case 'number':
      return <NumberWidget options={widget.options} env={env} />;
    case 'toplist':
      return <TopListWidget options={widget.options} env={env} />;
    case 'table':
      return <TableWidget options={widget.options} env={env} height={height} />;
    case 'xlog':
      return <XLogWidget app={widget.options.app} env={env} height={height} />;
    case 'active':
      return <ActiveWidget app={widget.options.app} env={env} />;
    case 'alerts':
      return <AlertsWidget app={widget.options.app} env={env} />;
    case 'note':
      return <NoteWidget text={widget.options.text} />;
    case 'metric_query':
      // The chart's legend and axis take about 56 px under the plot (as the time series).
      return (
        <MetricQueryWidget
          title={title}
          options={widget.options}
          env={env}
          height={Math.max(60, height - 56)}
        />
      );
    case 'network_topology':
      return <TopologyWidget options={widget.options} height={height} />;
    case 'facility_room':
      return <RoomWidget room={widget.options.room} height={height} />;
    case 'facility_rack':
      return <RackWidget options={widget.options} height={height} />;
    case 'status_grid':
      return <StatusGridWidget options={widget.options} />;
    default:
      return null;
  }
}

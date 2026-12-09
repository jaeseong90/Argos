// SPDX-License-Identifier: Apache-2.0
//
// A SQL Server deadlock as a wait-for graph (docs/21 §1, ADR-0011 C-323): the processes (victim
// marked in words and with a strong border), the resources they fought over and the arrows between
// them ("waits for" dashed, "held by" solid, each with its lock mode), drawn from the server's
// graph of the masked report, and the same facts as two tables (processes, resources) for reading
// and for screen readers. Every name in the drawing is a collected string: one SVG text node each
// (SafeSvgText), never markup, never a `title` attribute; the tables use SafeText.
import { useId } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import type {
  DbmDeadlockGraph,
  DbmDeadlockGraphProcess,
  DbmDeadlockGraphResource,
} from '../../../api/dbm';
import { SafeSvgText } from '../../../components/SafeSvgText';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';

import { textOrNull } from './adapters';
import { cycleProcesses, layoutDeadlock } from './deadlockGraph';

export function DeadlockGraphView({
  graph,
  queryHref,
}: {
  readonly graph: DbmDeadlockGraph;
  readonly queryHref: (signature: string) => string;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const id = useId();
  const layout = layoutDeadlock(graph);
  const cycle = cycleProcesses(graph);
  const process = new Map<string, DbmDeadlockGraphProcess>(graph.processes.map((p) => [p.id, p]));
  const resource = new Map<string, DbmDeadlockGraphResource>(graph.resources.map((r) => [r.id, r]));
  const sessionOf = (pid: string): string => {
    const p = process.get(pid);
    const session = p === undefined ? null : textOrNull(p.session_id);
    return session === null ? pid : session;
  };
  return (
    <div className="dbm-panel" data-testid="dbm-deadlock-graph">
      <svg
        className="dbm-deadlock-graph"
        viewBox={`0 0 ${String(layout.width)} ${String(layout.height)}`}
        role="img"
        aria-labelledby={`${id}-title`}
        data-testid="dbm-deadlock-svg"
      >
        <title id={`${id}-title`}>
          {t('dbm:deadlocks.graphTitle', {
            processes: graph.processes.length,
            resources: graph.resources.length,
          })}
        </title>
        <defs>
          <marker
            id={`${id}-wait`}
            viewBox="0 0 10 10"
            refX="9"
            refY="5"
            markerWidth="7"
            markerHeight="7"
            orient="auto-start-reverse"
          >
            <path d="M0,0 L10,5 L0,10 z" className="dbm-dl-arrow--wait" />
          </marker>
          <marker
            id={`${id}-hold`}
            viewBox="0 0 10 10"
            refX="9"
            refY="5"
            markerWidth="7"
            markerHeight="7"
            orient="auto-start-reverse"
          >
            <path d="M0,0 L10,5 L0,10 z" className="dbm-dl-arrow--hold" />
          </marker>
        </defs>
        {layout.edges.map((e) => (
          <g key={`${e.kind}-${e.from}-${e.to}`} data-testid="dbm-dl-edge" data-kind={e.kind}>
            <path
              d={e.path}
              className={`dbm-dl-edge dbm-dl-edge--${e.kind === 'waits' ? 'wait' : 'hold'}`}
              markerEnd={`url(#${id}-${e.kind === 'waits' ? 'wait' : 'hold'})`}
            />
            {e.mode !== null && (
              <SafeSvgText
                value={e.mode}
                x={e.labelX}
                y={e.labelY}
                textAnchor="middle"
                className="dbm-dl-sub"
                maxChars={8}
              />
            )}
          </g>
        ))}
        {layout.processes.map((n) => {
          const p = process.get(n.id);
          if (p === undefined) return null;
          return (
            <g
              key={n.id}
              className={`dbm-dl-node${p.victim ? ' dbm-dl-node--victim' : ''}`}
              data-testid="dbm-dl-process"
              data-victim={p.victim ? 'true' : undefined}
            >
              <rect x={n.x} y={n.y} width={n.width} height={n.height} rx={8} />
              <SafeSvgText value={sessionOf(n.id)} x={n.x + 8} y={n.y + 17} maxChars={20} />
              <text x={n.x + n.width - 8} y={n.y + 17} textAnchor="end" className="dbm-dl-sub">
                {p.victim ? t('dbm:deadlocks.victimPill') : t('dbm:deadlocks.survivor')}
              </text>
              <SafeSvgText
                value={[textOrNull(p.login), textOrNull(p.application)]
                  .filter((v) => v !== null)
                  .join(' · ')}
                x={n.x + 8}
                y={n.y + 35}
                className="dbm-dl-sub"
                maxChars={32}
              />
              <SafeSvgText
                value={textOrNull(p.text)}
                x={n.x + 8}
                y={n.y + 53}
                className="dbm-dl-sub"
                maxChars={32}
              />
            </g>
          );
        })}
        {layout.resources.map((n) => {
          const r = resource.get(n.id);
          if (r === undefined) return null;
          return (
            <g
              key={n.id}
              className="dbm-dl-node dbm-dl-node--resource"
              data-testid="dbm-dl-resource"
            >
              <rect x={n.x} y={n.y} width={n.width} height={n.height} rx={2} />
              <SafeSvgText value={r.type} x={n.x + 8} y={n.y + 17} maxChars={30} />
              <SafeSvgText
                value={textOrNull(r.object)}
                x={n.x + 8}
                y={n.y + 35}
                className="dbm-dl-sub"
                maxChars={32}
              />
              <SafeSvgText
                value={textOrNull(r.index)}
                x={n.x + 8}
                y={n.y + 53}
                className="dbm-dl-sub"
                maxChars={32}
              />
            </g>
          );
        })}
      </svg>
      <p className="dbm-dl-legend">
        <span>{t('dbm:deadlocks.legendWaits')}</span>
        <span>{t('dbm:deadlocks.legendHolds')}</span>
        {graph.truncated && (
          <span data-testid="dbm-dl-truncated">{t('dbm:deadlocks.graphTruncated')}</span>
        )}
      </p>
      <table className="db-tags" data-testid="dbm-dl-processes">
        <caption className="visually-hidden">{t('dbm:deadlocks.processes')}</caption>
        <thead>
          <tr>
            <th scope="col">{t('dbm:activity.session')}</th>
            <th scope="col">{t('dbm:deadlocks.outcome')}</th>
            <th scope="col">{t('dbm:deadlocks.login')}</th>
            <th scope="col">{t('dbm:activity.application')}</th>
            <th scope="col">{t('dbm:deadlocks.waitResource')}</th>
            <th scope="col">{t('dbm:deadlocks.waitTime')}</th>
            <th scope="col">{t('dbm:deadlocks.isolation')}</th>
            <th scope="col">{t('dbm:activity.statement')}</th>
          </tr>
        </thead>
        <tbody>
          {graph.processes.map((p) => {
            const login = textOrNull(p.login);
            const app = textOrNull(p.application);
            const wait = textOrNull(p.wait_resource);
            const isolation = textOrNull(p.isolation_level);
            return (
              <tr
                key={p.id}
                data-testid="dbm-dl-process-row"
                data-victim={p.victim ? 'true' : undefined}
              >
                <td className="dbm-mono">
                  <SafeText value={sessionOf(p.id)} mono />
                </td>
                <td>
                  {p.victim ? (
                    <span className="dbm-lock__role dbm-lock__role--root">
                      {t('dbm:deadlocks.victimPill')}
                    </span>
                  ) : (
                    t('dbm:deadlocks.survivor')
                  )}
                  {cycle.has(p.id) && (
                    <span className="dbm-lock__role dbm-lock__role--cycle">
                      {' '}
                      {t('dbm:deadlocks.inCycle')}
                    </span>
                  )}
                </td>
                <td>{login === null ? '—' : <SafeText value={login} />}</td>
                <td>{app === null ? '—' : <SafeText value={app} maxLines={1} />}</td>
                <td>{wait === null ? '—' : <SafeText value={wait} mono />}</td>
                <td className="dbm-num">
                  {p.wait_time_ms === null ? '—' : format.duration(p.wait_time_ms)}
                </td>
                <td>{isolation === null ? '—' : <SafeText value={isolation} />}</td>
                <td className="dbm-lock__text">
                  {p.text === null ? (
                    '—'
                  ) : p.signature !== null ? (
                    <Link to={queryHref(p.signature)} data-testid="dbm-dl-query">
                      <SafeText value={p.text} maxLines={1} mono />
                    </Link>
                  ) : (
                    <SafeText value={p.text} maxLines={1} mono />
                  )}
                </td>
              </tr>
            );
          })}
        </tbody>
      </table>
      <table className="db-tags" data-testid="dbm-dl-resources">
        <caption className="visually-hidden">{t('dbm:deadlocks.resources')}</caption>
        <thead>
          <tr>
            <th scope="col">{t('dbm:deadlocks.resourceType')}</th>
            <th scope="col">{t('dbm:deadlocks.object')}</th>
            <th scope="col">{t('dbm:deadlocks.index')}</th>
            <th scope="col">{t('dbm:deadlocks.heldBy')}</th>
            <th scope="col">{t('dbm:deadlocks.waitedBy')}</th>
          </tr>
        </thead>
        <tbody>
          {graph.resources.map((r) => {
            const object = textOrNull(r.object);
            const index = textOrNull(r.index);
            const holders = (list: typeof r.owners) =>
              list.length === 0 ? (
                '—'
              ) : (
                <SafeText
                  value={list
                    .map((h) =>
                      h.mode === null
                        ? sessionOf(h.process)
                        : `${sessionOf(h.process)} (${h.mode})`,
                    )
                    .join(', ')}
                  mono
                />
              );
            return (
              <tr key={r.id} data-testid="dbm-dl-resource-row">
                <td>
                  <SafeText value={r.type} mono />
                </td>
                <td>{object === null ? '—' : <SafeText value={object} mono />}</td>
                <td>{index === null ? '—' : <SafeText value={index} mono />}</td>
                <td>{holders(r.owners)}</td>
                <td>{holders(r.waiters)}</td>
              </tr>
            );
          })}
        </tbody>
      </table>
    </div>
  );
}

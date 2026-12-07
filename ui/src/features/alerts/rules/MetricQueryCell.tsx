// SPDX-License-Identifier: Apache-2.0
//
// The evaluation state of a `metric_query` rule (ADR-0011 C-295 (3), docs/14 §4.13 `evaluation`):
// the rule list's metric cell (the queried metric, its group-by and a state pill) and the editor's
// state notice (state, message, groups, alerting groups, last evaluation and its duration). The
// states are pending (not evaluated yet), ok, no_series (no series matched the query), group_limit
// (more than 500 groups: the highest 500 evaluated), rule_limit (beyond 200 metric query rules: not
// evaluated) and error (the last query failed; no alert changed). The message is the server's
// English sentence (it names the metric: collected text, rendered as text).
import { useTranslation } from 'react-i18next';

import type { AlertRuleEvaluation, AlertRuleQuery } from '../../../api/alertRules';
import { untrusted } from '../../../api/untrusted';
import { Notice, type NoticeTone } from '../../../components/Notice';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';

export type EvaluationState =
  'pending' | 'ok' | 'no_series' | 'group_limit' | 'rule_limit' | 'error';

const STATES: readonly EvaluationState[] = [
  'pending',
  'ok',
  'no_series',
  'group_limit',
  'rule_limit',
  'error',
];

/** The state of an evaluation (an unknown one of a newer server reads as pending). */
export function evaluationState(evaluation: AlertRuleEvaluation | null): EvaluationState {
  const state = evaluation?.state;
  return STATES.find((s) => s === state) ?? 'pending';
}

/** The tone of a state: problems that leave alerts unevaluated are errors. */
export function evaluationTone(state: EvaluationState): NoticeTone {
  switch (state) {
    case 'ok':
      return 'success';
    case 'pending':
      return 'muted';
    case 'no_series':
    case 'group_limit':
      return 'warn';
    case 'rule_limit':
    case 'error':
      return 'error';
  }
}

function useStateLabel(): (state: EvaluationState) => string {
  const { t } = useTranslation(['common', 'alerts']);
  return (state) => {
    switch (state) {
      case 'pending':
        return t('alerts:rules.evaluation.state.pending');
      case 'ok':
        return t('alerts:rules.evaluation.state.ok');
      case 'no_series':
        return t('alerts:rules.evaluation.state.noSeries');
      case 'group_limit':
        return t('alerts:rules.evaluation.state.groupLimit');
      case 'rule_limit':
        return t('alerts:rules.evaluation.state.ruleLimit');
      case 'error':
        return t('alerts:rules.evaluation.state.error');
    }
  };
}

export interface MetricQueryCellProps {
  readonly query: AlertRuleQuery;
  readonly evaluation: AlertRuleEvaluation | null;
}

/** The metric of a metric query rule with its group-by and evaluation state. */
export function MetricQueryCell({ query, evaluation }: MetricQueryCellProps) {
  const { t } = useTranslation(['common', 'alerts']);
  const stateLabel = useStateLabel();
  const state = evaluationState(evaluation);
  const groupBy = query.group_by;
  return (
    <span className="alert-rule-query-cell" data-testid="alert-rule-query-cell">
      <SafeText value={untrusted(query.name)} className="alert-rule-query-cell__name" />
      {groupBy.length === 0 ? null : (
        <span className="alert-rule-query-cell__group">
          {t('alerts:rules.evaluation.byKeys', { keys: groupBy.join(', ') })}
        </span>
      )}
      {evaluation === null ? null : (
        <span
          className={`alert-rule-eval-pill alert-rule-eval-pill--${evaluationTone(state)}`}
          data-testid="alert-rule-evaluation"
          data-state={state}
        >
          {state === 'ok'
            ? t('alerts:rules.evaluation.groups', { count: evaluation.groups })
            : stateLabel(state)}
        </span>
      )}
    </span>
  );
}

export interface EvaluationNoticeProps {
  readonly evaluation: AlertRuleEvaluation | null;
  readonly enabled: boolean;
}

/** The evaluation state of a saved metric query rule (editor). */
export function EvaluationNotice({ evaluation, enabled }: EvaluationNoticeProps) {
  const { t } = useTranslation(['common', 'alerts']);
  const format = useFormat();
  const stateLabel = useStateLabel();
  if (!enabled) {
    return (
      <Notice tone="muted" data-testid="alert-rule-evaluation-notice" className="alert-rule-eval">
        {t('alerts:rules.evaluation.disabled')}
      </Notice>
    );
  }
  const state = evaluationState(evaluation);
  const last =
    evaluation?.last_evaluated_at === null || evaluation?.last_evaluated_at === undefined
      ? null
      : Date.parse(evaluation.last_evaluated_at);
  return (
    <Notice
      tone={evaluationTone(state)}
      title={stateLabel(state)}
      data-testid="alert-rule-evaluation-notice"
      className="alert-rule-eval"
    >
      <div data-state={state}>
        {evaluation?.message === null || evaluation?.message === undefined ? null : (
          <p className="alert-rule-eval__message" data-testid="alert-rule-evaluation-message">
            <SafeText value={untrusted(evaluation.message)} />
          </p>
        )}
        {state === 'pending' ? (
          <p className="alert-rule-eval__facts">{t('alerts:rules.evaluation.pendingHint')}</p>
        ) : (
          <p className="alert-rule-eval__facts" data-testid="alert-rule-evaluation-facts">
            {t('alerts:rules.evaluation.facts', {
              groups: evaluation?.groups ?? 0,
              alerting: evaluation?.alerting ?? 0,
            })}
            {last === null || !Number.isFinite(last)
              ? ` · ${t('alerts:rules.evaluation.neverEvaluated')}`
              : ` · ${t('alerts:rules.evaluation.lastEvaluated', { at: format.dateTime(last) })}`}
            {evaluation?.duration_ms === null || evaluation?.duration_ms === undefined
              ? ''
              : ` · ${t('alerts:rules.evaluation.duration', { ms: evaluation.duration_ms })}`}
          </p>
        )}
      </div>
    </Notice>
  );
}

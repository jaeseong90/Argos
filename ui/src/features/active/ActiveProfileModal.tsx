// SPDX-License-Identifier: Apache-2.0
//
// "Profile so far" of a running transaction (docs/15 §9.6, JENNIFER P0 (5), ADR-0011 C-319): the
// active_profile command (operator and above) asks the agent for an approximate copy of the steps
// recorded so far; the modal follows the command (polled every second, C-231 (3)) and draws the
// steps in their start order, indented by parent, with a bar on the time axis. A step that had not
// ended is drawn with a dashed bar and a "Running" badge. The header says the copy is approximate
// and how old it is, and when the agent folded steps into its summary (max-steps) or the result
// was cut. "Fetch again" runs the command again (the agent cools down 1 second). A transaction that
// ended meanwhile says so and links its detail. Collected strings render through SafeText; bind
// values come as the server allowed them (masked_by_role without pii.view).
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import {
  useCommand,
  useCommandResult,
  type ActiveProfile,
  type ActiveProfileStep,
  type CommandView,
} from '../../api/commands';
import { errorInfo } from '../../api/errors';
import { untrusted } from '../../api/untrusted';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { SafeText } from '../../components/SafeText';
import { useFormat } from '../../i18n/format';
import { CommandDialog } from '../instances/commands/CommandDialog';
import { CommandFeedback } from '../instances/commands/CommandFeedback';
import { transactionHref } from '../instances/dumps/links';

/**
 * The agent's reason of a failed active_profile (11 §8.2, the server's `error`): the transaction
 * ended meanwhile, or the agent does not know it.
 */
export function profileFailure(view: CommandView | undefined): 'not_active' | 'not_found' | null {
  if (view?.status !== 'failed') {
    return null;
  }
  return view.error === 'not_active' || view.error === 'not_found' ? view.error : null;
}

/** Depth of each step by its parent chain (cycles and unknown parents end at the top). */
export function stepDepths(steps: readonly ActiveProfileStep[]): Map<number, number> {
  const parent = new Map(steps.map((s) => [s.seq, s.parent_seq] as const));
  const depths = new Map<number, number>();
  for (const step of steps) {
    let depth = 0;
    let at = step.parent_seq;
    const seen = new Set<number>([step.seq]);
    while (at > 0 && parent.has(at) && !seen.has(at) && depth < 64) {
      seen.add(at);
      depth++;
      at = parent.get(at) ?? 0;
    }
    depths.set(step.seq, depth);
  }
  return depths;
}

/** The text a step is named by: the SQL, the call, the name, else its type. */
function stepName(step: ActiveProfileStep): string | null {
  return step.sql ?? step.url ?? step.name ?? step.target ?? null;
}

export interface ActiveProfileViewProps {
  readonly profile: ActiveProfile;
  /** When the result was read (ms), for "as of N s ago". */
  readonly now: number;
}

/** The steps of an active profile, in progress mode. */
export function ActiveProfileSteps({ profile, now }: ActiveProfileViewProps) {
  const { t } = useTranslation(['common', 'active']);
  const format = useFormat();
  const total = Math.max(1, profile.elapsed_ms);
  const depths = stepDepths(profile.steps);
  const captured = Date.parse(profile.captured_at);
  const ageS = Number.isFinite(captured) ? Math.max(0, Math.round((now - captured) / 1000)) : null;
  return (
    <div className="active-profile" data-testid="active-profile" data-approximate="true">
      <p className="active-profile__head" data-testid="active-profile-approximate">
        {ageS === null
          ? t('active:profile.approximate')
          : t('active:profile.approximateAge', { seconds: ageS })}{' '}
        <span className="active-muted">
          {t('active:profile.totals', {
            elapsed: format.duration(profile.elapsed_ms),
            count: profile.total_steps,
          })}
        </span>
      </p>
      {profile.summarized ? (
        <p className="cmd-notice" data-testid="active-profile-summarized">
          {t('active:profile.summarized')}
        </p>
      ) : null}
      {profile.truncated ? (
        <p className="cmd-notice" data-testid="active-profile-truncated">
          {t('active:profile.truncated')}
        </p>
      ) : null}
      {profile.params_mode === 'masked_by_role' ? (
        <p className="cmd-notice" data-testid="active-profile-masked">
          {t('active:detail.restricted')}
        </p>
      ) : null}
      {profile.steps.length === 0 ? (
        <p className="active-muted" data-testid="active-profile-empty">
          {t('active:profile.empty')}
        </p>
      ) : (
        <ol className="active-profile__steps" aria-label={t('active:profile.title')}>
          {profile.steps.map((step) => {
            const left = Math.min(100, (100 * step.start_offset_ms) / total);
            const width = Math.max(0.5, Math.min(100 - left, (100 * step.elapsed_ms) / total));
            const name = stepName(step);
            return (
              <li
                key={step.seq}
                className="active-profile__step"
                data-running={String(step.running)}
                data-type={step.type}
                data-testid={`active-profile-step-${String(step.seq)}`}
                style={{ paddingInlineStart: `${String((depths.get(step.seq) ?? 0) * 12)}px` }}
              >
                <span className="active-profile__type">{step.type}</span>
                <SafeText
                  value={name === null ? null : untrusted(name)}
                  mono={step.sql != null}
                  className="active-profile__name"
                />
                {step.repeat > 1 ? (
                  <span className="active-muted">
                    {t('active:profile.repeat', { count: step.repeat })}
                  </span>
                ) : null}
                {step.params == null ? null : (
                  <SafeText
                    value={untrusted(step.params)}
                    mono
                    className="active-profile__params"
                    data-testid={`active-profile-params-${String(step.seq)}`}
                  />
                )}
                <span className="active-profile__time">{format.duration(step.elapsed_ms)}</span>
                {step.running ? (
                  <span
                    className="active-running__badge"
                    data-testid={`active-profile-running-${String(step.seq)}`}
                  >
                    {t('active:profile.running')}
                  </span>
                ) : null}
                <span className="active-profile__axis" aria-hidden="true">
                  <span
                    className={`active-profile__bar${step.running ? ' active-profile__bar--running' : ''}`}
                    style={{ left: `${String(left)}%`, width: `${String(width)}%` }}
                  />
                </span>
              </li>
            );
          })}
        </ol>
      )}
    </div>
  );
}

export interface ActiveProfileModalProps {
  readonly appId: number;
  readonly txId: string;
  /** The active_profile command to follow; null while it is being requested. */
  readonly commandId: string | null;
  readonly requestError: unknown;
  readonly requesting: boolean;
  /** Runs the command again (the agent cools down 1 second). */
  readonly onRefetch: () => void;
  readonly onClose: () => void;
}

export function ActiveProfileModal({
  appId,
  txId,
  commandId,
  requestError,
  requesting,
  onRefetch,
  onClose,
}: ActiveProfileModalProps) {
  const { t } = useTranslation(['common', 'active', 'commands']);
  const command = useCommand(commandId);
  const view = command.data;
  const done = view?.status === 'done';
  const result = useCommandResult(commandId, 'json', done);
  const failure = profileFailure(view);
  const profile: ActiveProfile | null = result.data?.active_profile ?? null;

  let body;
  if (failure === 'not_active') {
    body = (
      <p data-testid="active-profile-ended">
        {t('active:profile.ended')}{' '}
        <Link to={transactionHref(appId, txId)} data-testid="active-profile-ended-link">
          {t('active:profile.openDetail')}
        </Link>
      </p>
    );
  } else if (failure === 'not_found') {
    body = <p data-testid="active-profile-not-found">{t('active:profile.notFound')}</p>;
  } else if (done && result.isPending) {
    body = <LoadingState variant="block" slowHint="wait" />;
  } else if (done && result.isError) {
    body = (
      <ErrorState
        compact
        error={errorInfo(result.error)}
        onRetry={() => {
          void result.refetch();
        }}
      />
    );
  } else if (done && profile !== null) {
    body = <ActiveProfileSteps profile={profile} now={result.dataUpdatedAt} />;
  } else if (done) {
    body = <p data-testid="active-profile-unreadable">{t('active:profile.unreadable')}</p>;
  } else {
    body = (
      <CommandFeedback
        view={view}
        requestError={requestError}
        pollError={command.error}
        requesting={requesting}
        data-testid="active-profile-feedback"
      />
    );
  }
  const busy =
    requesting ||
    (view !== undefined && !done && view.status !== 'failed' && view.status !== 'expired');
  return (
    <CommandDialog
      open
      title={t('active:profile.title')}
      onClose={onClose}
      size="wide"
      data-testid="active-profile-modal"
      footer={
        <>
          <button
            type="button"
            className="control-button"
            disabled={busy}
            onClick={onRefetch}
            data-testid="active-profile-refetch"
          >
            {t('active:profile.refetch')}
          </button>
          <button
            type="button"
            className="control-button"
            onClick={onClose}
            data-testid="active-profile-close"
          >
            {t('commands:result.close')}
          </button>
        </>
      }
    >
      <div
        data-testid="active-profile-body"
        data-state={done ? 'done' : (view?.status ?? 'pending')}
      >
        {body}
      </div>
    </CommandDialog>
  );
}

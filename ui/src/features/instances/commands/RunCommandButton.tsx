// SPDX-License-Identifier: Apache-2.0
//
// A command button with its confirmation (05 §2.7-4, docs/15 §9.8): the dialog says what the
// command does to the instance and who can read its result; thread_stack asks for a transaction id
// or a thread id (digits, docs/14 §4.10); loaded_classes takes an optional package prefix. The
// heap histogram and the GC run (ADR-0010 C-279 (5)) warn that they load the JVM, and while their
// 10-minute cooldown runs the button is disabled and says when they may run again. Confirming
// requests the command; the caller follows it through the shared CommandRun.
import { useEffect, useId, useState } from 'react';
import { useTranslation } from 'react-i18next';

import { HEAVY_COMMANDS, type CommandType } from '../../../api/commands';
import { Notice } from '../../../components/Notice';
import { useFormat } from '../../../i18n/format';

import { CommandDialog } from './CommandDialog';
import { validPrefix } from './diagnostics';
import type { CommandRun } from './useCommands';

const DIGITS = /^[0-9]{1,20}$/;

/** The two ways to name the thread of a single-thread stack (docs/14 §4.10 args). */
const STACK_ARGS = ['tx_id', 'thread_id'] as const;

export interface RunCommandButtonProps {
  readonly type: CommandType;
  readonly runner: CommandRun;
  /** Label of the button (default: the command's name). */
  readonly label?: string;
  readonly disabled?: boolean;
  /** Called with the new command id after a successful request. */
  readonly onQueued?: (commandId: string) => void;
  /** Epoch ms until which the server's cooldown holds the command back (null: may run now). */
  readonly availableAt?: number | null;
}

export function RunCommandButton({
  type,
  runner,
  label,
  disabled = false,
  onQueued,
  availableAt = null,
}: RunCommandButtonProps) {
  const { t } = useTranslation(['common', 'commands']);
  const format = useFormat();
  const [open, setOpen] = useState(false);
  const [argKind, setArgKind] = useState<'tx_id' | 'thread_id'>('tx_id');
  const [argValue, setArgValue] = useState('');
  const [prefix, setPrefix] = useState('');
  const fieldId = useId();
  const errorId = useId();
  const prefixId = useId();
  const prefixHintId = useId();
  const needsArg = type === 'thread_stack';
  const takesPrefix = type === 'loaded_classes';
  const heavy = HEAVY_COMMANDS.includes(type);
  const prefixValid = !takesPrefix || validPrefix(prefix.trim());
  const argValid = (!needsArg || DIGITS.test(argValue.trim())) && prefixValid;
  const busy = runner.requesting || runner.inFlight;
  // The cooldown ends while the page is open: re-render once at its end.
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    if (availableAt === null) {
      return undefined;
    }
    const id = setTimeout(
      () => {
        setNow(Date.now());
      },
      Math.max(0, availableAt - Date.now()) + 50,
    );
    return () => {
      clearTimeout(id);
    };
  }, [availableAt]);
  const cooling = availableAt !== null && availableAt > now;

  const argsOf = (): Readonly<Record<string, string>> | undefined => {
    if (needsArg) {
      return { [argKind]: argValue.trim() };
    }
    if (takesPrefix && prefix.trim() !== '') {
      return { prefix: prefix.trim() };
    }
    return undefined;
  };

  const confirm = async (): Promise<void> => {
    if (!argValid) {
      return;
    }
    const id = await runner.run(type, argsOf());
    setOpen(false);
    if (id !== null) {
      onQueued?.(id);
    }
  };

  return (
    <>
      <button
        type="button"
        className="control-button"
        disabled={disabled || busy || cooling}
        onClick={() => {
          setOpen(true);
        }}
        data-testid={`command-run-${type}`}
        data-cooldown-until={cooling ? String(availableAt) : undefined}
      >
        {label ?? t(`commands:type.${type}`)}
      </button>
      {cooling ? (
        <span className="cmd-muted" data-testid={`command-cooldown-${type}`}>
          {t('commands:tab.cooldownUntil', { time: format.time(availableAt) })}
        </span>
      ) : null}
      <CommandDialog
        open={open}
        title={t('commands:dialog.title', { command: t(`commands:type.${type}`) })}
        onClose={() => {
          setOpen(false);
        }}
        data-testid={`command-dialog-${type}`}
        footer={
          <>
            <button
              type="button"
              className="control-button"
              onClick={() => {
                setOpen(false);
              }}
              data-testid="command-dialog-cancel"
            >
              {t('commands:dialog.cancel')}
            </button>
            <button
              type="button"
              className="control-button control-button--primary"
              disabled={!argValid || runner.requesting}
              onClick={() => {
                void confirm();
              }}
              data-testid="command-dialog-confirm"
            >
              {t('commands:dialog.confirm')}
            </button>
          </>
        }
      >
        {heavy ? (
          <Notice tone="warn" data-testid="command-dialog-warning">
            {t(`commands:warning.${type === 'gc_run' ? 'gc_run' : 'heap_histogram'}`)}
          </Notice>
        ) : null}
        <p data-testid="command-dialog-impact">{t(`commands:impact.${type}`)}</p>
        <p className="cmd-muted">{t(`commands:visibility.${type}`)}</p>
        {takesPrefix ? (
          <div className="cmd-field">
            <label htmlFor={prefixId}>{t('commands:dialog.prefix')}</label>
            <input
              id={prefixId}
              className="cmd-input"
              autoComplete="off"
              spellCheck={false}
              maxLength={256}
              placeholder={t('commands:dialog.prefixPlaceholder')}
              value={prefix}
              aria-invalid={!prefixValid}
              aria-describedby={prefixHintId}
              onChange={(event) => {
                setPrefix(event.target.value);
              }}
              data-testid="command-dialog-prefix"
            />
            <span id={prefixHintId} className="cmd-muted">
              {prefixValid ? t('commands:dialog.prefixHint') : t('commands:dialog.prefixInvalid')}
            </span>
          </div>
        ) : null}
        {needsArg ? (
          <div className="cmd-field">
            <fieldset className="cmd-field__kinds">
              <legend>{t('commands:dialog.stackTarget')}</legend>
              {STACK_ARGS.map((kind) => (
                <label key={kind} className="cmd-field__kind">
                  <input
                    type="radio"
                    name={`${fieldId}-kind`}
                    value={kind}
                    checked={argKind === kind}
                    onChange={() => {
                      setArgKind(kind);
                    }}
                    data-testid={`command-dialog-kind-${kind}`}
                  />
                  {t(`commands:dialog.${kind}`)}
                </label>
              ))}
            </fieldset>
            <label htmlFor={fieldId}>{t(`commands:dialog.${argKind}`)}</label>
            <input
              id={fieldId}
              className="cmd-input"
              inputMode="numeric"
              autoComplete="off"
              maxLength={20}
              value={argValue}
              aria-invalid={argValue !== '' && !argValid}
              aria-describedby={errorId}
              onChange={(event) => {
                setArgValue(event.target.value);
              }}
              onKeyDown={(event) => {
                if (event.key === 'Enter') {
                  event.preventDefault();
                  void confirm();
                }
              }}
              data-testid="command-dialog-arg"
            />
            <span id={errorId} className="cmd-muted">
              {argValue !== '' && !argValid
                ? t('commands:dialog.digitsOnly')
                : t('commands:dialog.argHint')}
            </span>
          </div>
        ) : null}
      </CommandDialog>
    </>
  );
}

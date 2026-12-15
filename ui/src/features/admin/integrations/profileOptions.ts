// SPDX-License-Identifier: Apache-2.0
//
// The option builder of a host agent collection profile (docs/27 §3.3.11, ADR-0011 C-342): the
// fields an administrator fills in turn into the option lines in the syntax of install.sh, in the
// server's order (HostSettingsOptions.ORDER), one option a line; every line remembers the field it
// came from, so a problem or warning the server reports for line N (preview `problems` and
// `warnings`, or a save's 400 detail `options[N]`) is shown at that field. A stored profile (its
// normalised lines) turns back into the fields; a line the builder has no field for stays as it
// is in "Other option lines", so nothing is lost. The server checks everything: the builder only
// puts the lines together.
import type { OptionProblem } from '../../../api/admin/hostAgentProfiles';

/** The builder's fields (text fields hold one value per line). */
export interface ProfileFields {
  readonly env: string;
  /** 0 to 50; empty or 0: off. */
  readonly topProcesses: string;
  /** `name` or `name=regex` per line. */
  readonly processes: string;
  readonly nginxStatusUrls: string;
  /** `glob` or `glob=source` per line. */
  readonly logs: string;
  readonly nginxAccessLogs: string;
  readonly nginxErrorLogs: string;
  readonly journald: boolean;
  /** Journal units, separated by commas, spaces or new lines; empty: every unit. */
  readonly journaldUnits: string;
  /** `name=url` per line. */
  readonly httpChecks: string;
  readonly customOtlp: boolean;
  /** The DogStatsD port; empty: off. */
  readonly customStatsd: string;
  /** Option lines without a field of their own, kept verbatim. */
  readonly other: string;
}

export type ProfileField = keyof ProfileFields;

export const EMPTY_PROFILE_FIELDS: ProfileFields = {
  env: '',
  topProcesses: '',
  processes: '',
  nginxStatusUrls: '',
  logs: '',
  nginxAccessLogs: '',
  nginxErrorLogs: '',
  journald: false,
  journaldUnits: '',
  httpChecks: '',
  customOtlp: false,
  customStatsd: '',
  other: '',
};

/** The fields of one value per line. */
type ListField = 'processes' | 'nginxStatusUrls' | 'logs' | 'nginxAccessLogs' | 'nginxErrorLogs';

/** The option name of each list field, in the order of the option text. */
const LIST_OPTIONS: readonly (readonly [ListField, string])[] = [
  ['processes', '--process'],
  ['nginxStatusUrls', '--nginx-status-url'],
  ['logs', '--log'],
  ['nginxAccessLogs', '--nginx-access-log'],
  ['nginxErrorLogs', '--nginx-error-log'],
];

function lines(text: string): string[] {
  return text
    .split('\n')
    .map((v) => v.trim())
    .filter((v) => v !== '');
}

function units(text: string): string[] {
  return text
    .split(/[\s,]+/)
    .map((v) => v.trim())
    .filter((v) => v !== '');
}

/** The option text of the fields and the field of each line (index 0 is line 1). */
export interface BuiltOptions {
  readonly text: string;
  readonly lineFields: readonly ProfileField[];
}

/** Puts the option lines together in the server's order (HostSettingsOptions.ORDER). */
export function buildOptions(fields: ProfileFields): BuiltOptions {
  const out: string[] = [];
  const at: ProfileField[] = [];
  const add = (field: ProfileField, line: string): void => {
    out.push(line);
    at.push(field);
  };
  const env = fields.env.trim();
  if (env !== '') add('env', `--env ${env}`);
  const top = fields.topProcesses.trim();
  if (top !== '') add('topProcesses', `--top-processes ${top}`);
  for (const [field, option] of LIST_OPTIONS) {
    for (const value of lines(fields[field])) add(field, `${option} ${value}`);
  }
  if (fields.journald) {
    const list = units(fields.journaldUnits);
    add('journald', list.length === 0 ? '--journald' : `--journald=${list.join(',')}`);
  }
  for (const value of lines(fields.httpChecks)) add('httpChecks', `--http-check ${value}`);
  if (fields.customOtlp) add('customOtlp', '--custom-metrics-otlp');
  const statsd = fields.customStatsd.trim();
  if (statsd !== '') add('customStatsd', `--custom-metrics-statsd ${statsd}`);
  for (const line of lines(fields.other)) add('other', line);
  return { text: out.length === 0 ? '' : `${out.join('\n')}\n`, lineFields: at };
}

/** The regular expression install.sh makes of a bare process name (`^name$`, dots escaped). */
function bareRegex(name: string): string {
  return `^${name.replace(/\./g, '\\.')}$`;
}

/** The fields of stored option lines (the normalised lines of a profile). */
export function fieldsFromLines(optionLines: readonly string[]): ProfileFields {
  const list: Record<string, string[]> = {
    processes: [],
    nginxStatusUrls: [],
    logs: [],
    nginxAccessLogs: [],
    nginxErrorLogs: [],
    httpChecks: [],
    other: [],
  };
  let env = '';
  let topProcesses = '';
  let journald = false;
  let journaldUnits = '';
  let customOtlp = false;
  let customStatsd = '';
  for (const raw of optionLines) {
    const line = raw.trim();
    if (line === '') continue;
    if (line === '--journald' || line.startsWith('--journald=')) {
      journald = true;
      journaldUnits = line === '--journald' ? '' : line.slice('--journald='.length);
      continue;
    }
    if (line === '--custom-metrics-otlp') {
      customOtlp = true;
      continue;
    }
    const space = line.indexOf(' ');
    const name = space < 0 ? line : line.slice(0, space);
    const value = space < 0 ? '' : line.slice(space + 1).trim();
    const listed = LIST_OPTIONS.find(([, option]) => option === name);
    if (name === '--env' && value !== '' && env === '') {
      env = value;
    } else if (name === '--top-processes' && value !== '' && topProcesses === '') {
      topProcesses = value;
    } else if (name === '--custom-metrics-statsd' && value !== '' && customStatsd === '') {
      customStatsd = value;
    } else if (name === '--http-check' && value !== '') {
      list.httpChecks?.push(value);
    } else if (name === '--process' && value !== '') {
      // The normalised `name=^name$` of a bare name reads back as the name.
      const eq = value.indexOf('=');
      const shortName = eq < 0 ? value : value.slice(0, eq);
      list.processes?.push(
        eq >= 0 && value.slice(eq + 1) === bareRegex(shortName) ? shortName : value,
      );
    } else if (name === '--log' && value !== '') {
      // The normalised `glob=file` of a log without a source reads back as the glob.
      list.logs?.push(value.endsWith('=file') ? value.slice(0, -'=file'.length) : value);
    } else if (listed !== undefined && value !== '') {
      list[listed[0]]?.push(value);
    } else {
      list.other?.push(line);
    }
  }
  const join = (key: string): string => (list[key] ?? []).join('\n');
  return {
    env,
    topProcesses,
    processes: join('processes'),
    nginxStatusUrls: join('nginxStatusUrls'),
    logs: join('logs'),
    nginxAccessLogs: join('nginxAccessLogs'),
    nginxErrorLogs: join('nginxErrorLogs'),
    journald,
    journaldUnits,
    httpChecks: join('httpChecks'),
    customOtlp,
    customStatsd,
    other: join('other'),
  };
}

/** A problem or warning placed at a field: the line and the server's fixed text. */
export interface FieldNote {
  readonly line: number;
  readonly code: string;
  readonly message: string;
}

/** `general`: the text as a whole (line 0) or a line the builder did not write. */
export type NoteField = ProfileField | 'general';

/** The server's problems or warnings by the field their line came from. */
export function notesByField(
  notes: readonly OptionProblem[],
  lineFields: readonly ProfileField[],
): Partial<Record<NoteField, FieldNote[]>> {
  const out: Partial<Record<NoteField, FieldNote[]>> = {};
  for (const note of notes) {
    const field: NoteField = note.line >= 1 ? (lineFields[note.line - 1] ?? 'general') : 'general';
    (out[field] ??= []).push({ line: note.line, code: note.code, message: note.message });
  }
  return out;
}

/**
 * The lines of a save's 400 details (`options[<line>]` with the problem code): placed at the
 * fields like the preview's problems; the preview's text for the same line and code is used when
 * there is one, else the code.
 */
export function detailNotes(
  details: readonly { readonly field: string | null; readonly reason: string }[],
  preview: readonly OptionProblem[],
): OptionProblem[] {
  const out: OptionProblem[] = [];
  for (const detail of details) {
    const match = /^options\[(\d+)\]$/.exec(detail.field ?? '');
    if (match === null) continue;
    const line = Number(match[1]);
    const known = preview.find((p) => p.line === line && p.code === detail.reason);
    out.push({
      line,
      option: known?.option ?? '',
      code: detail.reason,
      message: known?.message ?? detail.reason,
    });
  }
  return out;
}

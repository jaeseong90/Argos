// SPDX-License-Identifier: Apache-2.0
//
// Seed (g): SNMP devices of network device monitoring (ADR-0011 C-307, docs/24, docs/18 A.27;
// T-E2E-ndm-1 .. 18, T-SEC-120a). The setup builds the snmpsim test image (test/ndm/snmpsim, the
// self-generated recordings of test/ndm/recordings; the Docker cache makes a rebuild a no-op) and
// starts three simulated devices on the stack network, each a container of its own (labelled and
// named like every stack container, no published port: the server polls their private addresses,
// so the loopback development key is not needed):
//   router    cisco-ios over SNMPv3 (auth-sha256 / AES-128, context cisco-ios, ping auto: the
//             collection shows the "no ICMP" hint of docs/24 5.3)
//   firewall  fortinet-fortigate over SNMPv2c (community = recording name, usage poll and trap:
//             the trap sender)
//   xss       a per-run copy of the cisco-ios recording whose device strings (sysDescr, sysName,
//             sysContact, sysLocation, ifAlias, LLDP remote names) carry the XSS seed payloads
//             (T-SEC-120a), served as community e2e-xss
// The router and the firewall serve per-run copies of their recordings whose LLDP remote rows point
// at each other (lldpPeerRecording, ADR-0011 C-322, docs/25 §2.1): the router's ports 1 and 2 see
// the firewall's port1 and port2 and the other way round, so the topology map has one link of two
// parallel members between two Argos devices, seen from both sides; the XSS device keeps the
// original rows (two unmanaged neighbours, one with an XSS system name).
// Before the devices it turns trap reception on and the privacy modes of device strings to plain
// (PUT /admin/network/traps/settings; masked ifAlias and varbinds would hide the payloads). It
// creates one credential per device (scope = the stack network's subnet), registers the devices
// (POST /admin/network/devices), waits for each first poll (state up, interfaces known), then sends
// traps from inside the firewall container with net-snmp's snmptrap (no external network): a
// coldStart (a reboot event of the device), the same linkDown three times (one stored, one
// dedup_summary row 60 s later), an enterprise trap with an XSS payload varbind, and one coldStart
// from a short-lived container of the same image that is no device (an unmatched trap). The setup
// records it all in the manifest (`ndm`).
//
// Secrets: the SNMPv3 passphrases are random per run, handed to the containers through an env file
// (0600, the run's targets directory, deleted at teardown) and to Argos in the request body; never
// on a command line, in the image or in a log line. The communities are the recording names
// (snmpsim's convention), not secrets of the run.
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';

import { XSS_PAYLOADS } from '../../fixtures/xssPayloads.ts';
import { docker, NAME_PREFIX, run, STACK_LABEL } from '../docker.ts';
import { REPO_ROOT } from '../paths.ts';
import { FatalWait, waitFor } from '../wait.ts';

const MIB = 1024 * 1024;

/** The test image (development only, never published). */
export const SNMPSIM_IMAGE = 'argos-test/snmpsim:dev';
/** snmpsim's UDP port in the containers. */
export const SNMPSIM_PORT = 1161;
/** One snmpsim process with the recordings indexed (measured about 45 MiB). */
export const SNMPSIM_MEMORY_BYTES = 80 * MIB;
/** The short-lived unmatched trap sender (net-snmp's snmptrap only). */
export const TRAPPER_MEMORY_BYTES = 32 * MIB;
/** The trap listener of the server container (argos.ndm.trap-port). */
export const SERVER_TRAP_PORT = 9162;

/** The recording the XSS device serves (generated per run from cisco-ios). */
export const XSS_RECORDING = 'e2e-xss';
/** The SNMPv3 user of the router (test/ndm/snmpsim README). */
export const V3_USER = 'auth-sha256';

export type DeviceKey = 'router' | 'firewall' | 'xss';

export interface DeviceSpec {
  readonly key: DeviceKey;
  readonly recording: string;
  readonly version: 'v2c' | 'v3';
  /** The device name in Argos. */
  readonly name: string;
  /** docs/24 5.3: `auto` reports UNKNOWN icmp_unavailable (no ICMP in v1); `off`: no ping. */
  readonly ping: 'auto' | 'off';
  readonly usage: readonly ('poll' | 'trap')[];
}

export const DEVICES: readonly DeviceSpec[] = [
  {
    key: 'router',
    recording: 'cisco-ios',
    version: 'v3',
    name: 'e2e-router',
    ping: 'auto',
    usage: ['poll'],
  },
  {
    key: 'firewall',
    recording: 'fortinet-fortigate',
    version: 'v2c',
    name: 'e2e-firewall',
    ping: 'off',
    usage: ['poll', 'trap'],
  },
  {
    key: 'xss',
    recording: XSS_RECORDING,
    version: 'v2c',
    name: 'e2e-xss-device',
    ping: 'off',
    usage: ['poll'],
  },
];

/** The device strings of the XSS recording and their payloads (docs/18 §4.3, T-SEC-120a). */
export const XSS_DEVICE_STRINGS = {
  /** sysDescr: the original text, then the payload (the profile still matches by sysObjectID). */
  sys_descr: XSS_PAYLOADS[3] ?? '',
  sys_name: XSS_PAYLOADS[9] ?? '',
  sys_contact: XSS_PAYLOADS[4] ?? '',
  sys_location: XSS_PAYLOADS[0] ?? '',
  if_alias_1: XSS_PAYLOADS[10] ?? '',
  if_alias_2: XSS_PAYLOADS[1] ?? '',
  lldp_remote_sys_name: XSS_PAYLOADS[12] ?? '',
  lldp_remote_port_desc: XSS_PAYLOADS[11] ?? '',
} as const;

/** The varbind payload of the enterprise trap (T-SEC-120a). */
export const XSS_TRAP_PAYLOAD = XSS_PAYLOADS[9] ?? '';

/** OIDs of the XSS recording's strings. */
const XSS_OIDS: Readonly<Record<keyof typeof XSS_DEVICE_STRINGS, string>> = {
  sys_descr: '1.3.6.1.2.1.1.1.0',
  sys_contact: '1.3.6.1.2.1.1.4.0',
  sys_name: '1.3.6.1.2.1.1.5.0',
  sys_location: '1.3.6.1.2.1.1.6.0',
  if_alias_1: '1.3.6.1.2.1.31.1.1.1.18.1',
  if_alias_2: '1.3.6.1.2.1.31.1.1.1.18.2',
  lldp_remote_sys_name: '1.0.8802.1.1.2.1.4.1.1.9.0.1.1',
  lldp_remote_port_desc: '1.0.8802.1.1.2.1.4.1.1.8.0.1.1',
};

/** Notification OIDs of the traps the seed sends (SNMPv2-MIB, IF-MIB, the documentation PEN). */
export const TRAP_OIDS = {
  coldStart: '1.3.6.1.6.3.1.1.5.1',
  linkDown: '1.3.6.1.6.3.1.1.5.3',
  /** An enterprise notification under the documentation enterprise number 32473 (RFC 5612). */
  enterprise: '1.3.6.1.4.1.32473.1.0.1',
  /** Its string varbind. */
  enterpriseText: '1.3.6.1.4.1.32473.1.1.1',
} as const;

/** How many identical linkDown traps the seed sends (one stored, the rest in a summary row). */
export const LINK_DOWN_REPEATS = 3;

/** The container of a device. */
export function snmpContainerName(runId: string, key: DeviceKey | 'trapper'): string {
  return `${NAME_PREFIX}${runId}-snmp-${key}`;
}

/** The value of one snmprec line, hex-encoded (any byte, also NUL and `|`). */
export function snmprecString(oid: string, value: string): string {
  return `${oid}|4x|${Buffer.from(value, 'utf8').toString('hex')}`;
}

/**
 * The XSS recording: the cisco-ios recording with the payloads of XSS_DEVICE_STRINGS in place of
 * those strings (sysDescr keeps its text before the payload).
 */
export function xssRecording(base: string): string {
  const lines = base.split(/\r?\n/);
  const replaced = new Set<string>();
  const out = lines.map((line) => {
    for (const [field, oid] of Object.entries(XSS_OIDS) as [
      keyof typeof XSS_DEVICE_STRINGS,
      string,
    ][]) {
      if (line.startsWith(`${oid}|`)) {
        replaced.add(field);
        const payload = XSS_DEVICE_STRINGS[field];
        if (field === 'sys_descr') {
          const original = line.split('|').slice(2).join('|');
          return snmprecString(oid, `${original} ${payload}`);
        }
        return snmprecString(oid, payload);
      }
    }
    return line;
  });
  const missing = Object.keys(XSS_OIDS).filter((f) => !replaced.has(f));
  if (missing.length > 0) {
    throw new Error(`the base recording has no ${missing.join(', ')}`);
  }
  return out.join('\n');
}

/** A random SNMP engine ID under the documentation enterprise number (format 5: octets). */
export function engineId(random: () => Buffer): string {
  return `80007ed905${random().subarray(0, 6).toString('hex')}`;
}

/** The IPv4 subnet of the stack network (docker network inspect output, one per line). */
export function ipv4Subnet(inspectOutput: string): string {
  for (const token of inspectOutput.split(/\s+/)) {
    if (/^\d{1,3}(\.\d{1,3}){3}\/\d{1,2}$/.test(token)) {
      return token;
    }
  }
  throw new Error(`the stack network has no IPv4 subnet: ${inspectOutput}`);
}

/** The env file of a device container (0600, in the run's targets directory). */
export function snmpEnvFile(secretsDir: string, key: DeviceKey): string {
  return join(secretsDir, `snmp-${key}.env`);
}

/**
 * The SNMPv3 passphrases of the run, read back from the router's env file: the negative checks
 * look for them on the screens and in the API answers (they must never appear).
 */
export function snmpSecrets(secretsDir: string): string[] {
  const text = readFileSync(snmpEnvFile(secretsDir, 'router'), 'utf8');
  return text
    .split(/\r?\n/)
    .filter((line) => line.startsWith('SNMPSIM_AUTH_KEY=') || line.startsWith('SNMPSIM_PRIV_KEY='))
    .map((line) => line.slice(line.indexOf('=') + 1))
    .filter((value) => value !== '');
}

/** LLDP remote rows each of the router and firewall copies rewrites (local ports 1 and 2). */
export const LLDP_PEER_PORTS = [1, 2] as const;

const LLDP_REM = '1.0.8802.1.1.2.1.4.1.1';
const LLDP_LOC_CHASSIS_ID = '1.0.8802.1.1.2.1.3.2.0';
const SYS_NAME = '1.3.6.1.2.1.1.5.0';
const IF_NAME = '1.3.6.1.2.1.31.1.1.1.1';

/** The decoded value of `oid` in an snmprec text (`4` plain or `4x` hex), or undefined. */
export function snmprecValue(recording: string, oid: string): string | undefined {
  const line = recording.split(/\r?\n/).find((l) => l.startsWith(`${oid}|`));
  if (line === undefined) {
    return undefined;
  }
  const [, type = '', ...rest] = line.split('|');
  const raw = rest.join('|');
  return type.endsWith('x') ? Buffer.from(raw, 'hex').toString('utf8') : raw;
}

/** The raw hex of `oid` (a `4x` value), or the plain value hex-encoded. */
function snmprecHex(recording: string, oid: string): string | undefined {
  const line = recording.split(/\r?\n/).find((l) => l.startsWith(`${oid}|`));
  if (line === undefined) {
    return undefined;
  }
  const [, type = '', ...rest] = line.split('|');
  const raw = rest.join('|');
  return type.endsWith('x') ? raw : Buffer.from(raw, 'utf8').toString('hex');
}

/**
 * `own` with its LLDP remote rows of local ports 1 and 2 pointing at `peer`'s ports 1 and 2:
 * the peer's chassis id (lldpLocChassisId), its interface names as port ids (the server matches
 * the remote port by ifName or ifDescr) and its sysName as the remote system name (the server
 * matches the device by management address, else by sysName). Throws when a row is missing.
 */
export function lldpPeerRecording(own: string, peer: string): string {
  const peerName = snmprecValue(peer, SYS_NAME);
  const peerChassis = snmprecHex(peer, LLDP_LOC_CHASSIS_ID);
  const peerPorts = LLDP_PEER_PORTS.map((n) => snmprecValue(peer, `${IF_NAME}.${String(n)}`));
  if (peerName === undefined || peerChassis === undefined || peerPorts.includes(undefined)) {
    throw new Error('the peer recording has no sysName, lldpLocChassisId or ifName 1 and 2');
  }
  const rows = new Map<string, string>();
  LLDP_PEER_PORTS.forEach((n, i) => {
    const index = `0.${String(n)}.1`;
    rows.set(`${LLDP_REM}.5.${index}`, `${LLDP_REM}.5.${index}|4x|${peerChassis}`);
    rows.set(`${LLDP_REM}.7.${index}`, snmprecString(`${LLDP_REM}.7.${index}`, peerPorts[i] ?? ''));
    rows.set(`${LLDP_REM}.9.${index}`, snmprecString(`${LLDP_REM}.9.${index}`, peerName));
  });
  const replaced = new Set<string>();
  const out = own.split(/\r?\n/).map((line) => {
    const oid = line.slice(0, line.indexOf('|'));
    const next = rows.get(oid);
    if (next === undefined) {
      return line;
    }
    replaced.add(oid);
    return next;
  });
  const missing = [...rows.keys()].filter((oid) => !replaced.has(oid));
  if (missing.length > 0) {
    throw new Error(`the recording has no LLDP remote row ${missing.join(', ')}`);
  }
  return out.join('\n');
}

/** `docker run` arguments of a device container (passphrases through `envFile` only). */
export function snmpContainerArgs(
  runId: string,
  network: string,
  spec: DeviceSpec,
  envFile: string,
  recordingFile: string | null,
): string[] {
  return [
    'run',
    '-d',
    '--name',
    snmpContainerName(runId, spec.key),
    '--label',
    `${STACK_LABEL}=${runId}`,
    '--network',
    network,
    '--memory',
    String(SNMPSIM_MEMORY_BYTES),
    '--memory-swap',
    String(SNMPSIM_MEMORY_BYTES),
    '--env-file',
    envFile,
    ...(recordingFile === null
      ? []
      : [
          '--mount',
          `type=bind,source=${recordingFile},target=/usr/local/share/argos-snmpsim/data/${spec.recording}.snmprec,readonly`,
        ]),
    SNMPSIM_IMAGE,
  ];
}

/** snmptrap (SNMPv2c) arguments after the image or container: target, uptime '', OID, varbinds. */
export function snmptrapArgs(
  community: string,
  target: string,
  oid: string,
  varbinds: readonly string[] = [],
): string[] {
  return ['snmptrap', '-v', '2c', '-c', community, target, '', oid, ...varbinds];
}

/** How often the open trap listener reloads the credentials (TrapService.checkCredentials). */
export const TRAP_CREDENTIAL_RELOAD_MS = 5000;

/**
 * How long to wait before sending traps so that the listener has the credentials written at
 * `writtenAt`: one reload period and a second of margin after the last write, 0 once past it.
 */
export function trapCredentialWaitMs(writtenAt: number, now: number): number {
  return Math.max(0, writtenAt + TRAP_CREDENTIAL_RELOAD_MS + 1000 - now);
}

/** The varbinds of the repeated linkDown (ifIndex 1, admin up, oper down: identical each time). */
export const LINK_DOWN_VARBINDS = [
  '1.3.6.1.2.1.2.2.1.1.1',
  'i',
  '1',
  '1.3.6.1.2.1.2.2.1.7.1',
  'i',
  '1',
  '1.3.6.1.2.1.2.2.1.8.1',
  'i',
  '2',
];

/** The body of POST /admin/network/credentials for a device. */
export function credentialRequest(
  spec: DeviceSpec,
  subnet: string,
  keys: { readonly auth: string; readonly priv: string },
): Record<string, unknown> {
  const common = {
    name: `e2e-${spec.key}`,
    version: spec.version,
    usage: [...spec.usage],
    scope: [subnet],
    priority: 10,
  };
  if (spec.version === 'v3') {
    return {
      ...common,
      user: V3_USER,
      auth_protocol: 'sha256',
      auth_passphrase: keys.auth,
      priv_protocol: 'aes128',
      priv_passphrase: keys.priv,
      context_name: spec.recording,
    };
  }
  return { ...common, community: spec.recording };
}

/** The body of POST /admin/network/devices. */
export function deviceRequest(
  spec: DeviceSpec,
  address: string,
  credentialId: string,
): Record<string, unknown> {
  return {
    address,
    port: SNMPSIM_PORT,
    name: spec.name,
    credential_id: credentialId,
    ping: { method: spec.ping },
    tags: { e2e: spec.key },
  };
}

/** One seeded device (manifest `ndm.devices`). */
export interface SeedNdmDevice {
  readonly key: DeviceKey;
  readonly entity_id: string;
  readonly device_id: string;
  readonly name: string;
  readonly address: string;
  readonly port: number;
  readonly recording: string;
  readonly version: 'v2c' | 'v3';
  readonly container: string;
  readonly credential_id: string;
  /** The first monitored interface (by ifIndex) with an entity, or null. */
  readonly interface_entity_id: string | null;
}

/** The traps the seed sent (manifest `ndm.traps`). */
export interface SeedNdmTraps {
  readonly sent_at: string;
  readonly from: DeviceKey;
  readonly cold_start: number;
  readonly link_down: number;
  readonly enterprise: number;
  /** The address of the unmatched sender, or null when it could not be sent. */
  readonly unmatched_source: string | null;
}

/** What the manifest records (e2e/stack/manifest.ts ManifestNdm). */
export interface SeedNdm {
  readonly subnet: string;
  readonly server_trap_target: string;
  readonly devices: readonly SeedNdmDevice[];
  readonly traps: SeedNdmTraps | null;
  readonly ready_at: string;
}

/** The part of ApiSession the seed uses. */
export interface NdmSeedApi {
  request(
    method: string,
    path: string,
    options?: { readonly body?: unknown; readonly expect?: readonly number[] },
  ): Promise<{ readonly status: number; readonly body: unknown }>;
  data<T>(
    path: string,
    query?: Readonly<Record<string, string | number | boolean | undefined>>,
  ): Promise<T>;
}

export interface NdmSeedOptions {
  readonly runId: string;
  readonly network: string;
  /** The server container (the trap target on the stack network). */
  readonly serverContainer: string;
  /** Directory of the run's target secrets (0600 files, deleted at teardown). */
  readonly secretsDir: string;
  /** Directory of the generated recordings (deleted at teardown). */
  readonly workDir: string;
  readonly api: NdmSeedApi;
  /** A random passphrase (letters and digits, 16 or more). */
  readonly newPassphrase: () => string;
  readonly randomBytes: () => Buffer;
  readonly log: (line: string) => void;
  /** Longest wait for each first poll (default 180 s). */
  readonly timeoutMs?: number;
}

/** GET /network/devices/{entityId} (the part the seed reads). */
interface DeviceDetailPart {
  readonly device: {
    readonly state: string;
    readonly interfaces_total: number;
    readonly last_poll_at: string | null;
  };
}

/** Whether a first poll has completed: up, interfaces known, a last poll time. */
export function firstPollDone(detail: DeviceDetailPart): string | null {
  const d = detail.device;
  if (d.state !== 'up') {
    return `state ${d.state}`;
  }
  if (d.interfaces_total <= 0) {
    return 'no interfaces yet';
  }
  if (d.last_poll_at === null) {
    return 'no poll yet';
  }
  return null;
}

/** Builds the test image (the Docker cache makes it quick after the first build). */
export async function buildSnmpsimImage(log: (line: string) => void): Promise<void> {
  const context = join(REPO_ROOT, 'test', 'ndm');
  const started = Date.now();
  await run(
    'docker',
    [
      'build',
      '--pull=false',
      '-q',
      '-f',
      join(context, 'snmpsim', 'Dockerfile'),
      '-t',
      SNMPSIM_IMAGE,
      context,
    ],
    { timeoutMs: 900_000 },
  );
  log(`snmpsim image ${SNMPSIM_IMAGE} built in ${String((Date.now() - started) / 1000)} s`);
}

async function containerAddress(container: string, network: string): Promise<string> {
  const address = await docker([
    'inspect',
    '-f',
    `{{(index .NetworkSettings.Networks "${network}").IPAddress}}`,
    container,
  ]);
  if (!/^\d{1,3}(\.\d{1,3}){3}$/.test(address)) {
    throw new Error(`${container} has no IPv4 address on ${network}: ${address}`);
  }
  return address;
}

async function waitSnmpsim(container: string, community: string): Promise<void> {
  await waitFor(
    async () => {
      const state = await docker(['inspect', '-f', '{{.State.Status}}', container], {
        allowFailure: true,
      });
      if (state !== 'running') {
        throw new FatalWait(`container ${container} is ${state === '' ? 'gone' : state}`);
      }
      const answer = await run(
        'docker',
        [
          'exec',
          container,
          'snmpget',
          '-v',
          '2c',
          '-c',
          community,
          '-t',
          '1',
          '-r',
          '0',
          `127.0.0.1:${String(SNMPSIM_PORT)}`,
          '1.3.6.1.2.1.1.3.0',
        ],
        { allowFailure: true },
      );
      return answer.code === 0 ? true : undefined;
    },
    { timeoutMs: 60_000, what: `snmpsim in ${container}` },
  );
}

/**
 * Starts the devices, registers them and sends the traps; resolves with what the manifest records,
 * or throws with the reason (the caller records it in missing_optional, category ndm_devices).
 */
export async function seedNdmDevices(options: NdmSeedOptions): Promise<SeedNdm> {
  const { runId, api, log, network } = options;
  const timeoutMs = options.timeoutMs ?? 180_000;
  await buildSnmpsimImage(log);

  mkdirSync(options.secretsDir, { recursive: true, mode: 0o700 });
  mkdirSync(options.workDir, { recursive: true });
  const keys = { auth: options.newPassphrase(), priv: options.newPassphrase() };
  const secrets = [keys.auth, keys.priv];
  // Per-run recordings: the XSS device's payloads, and the router and firewall seeing each other
  // over LLDP (the topology map's link between two Argos devices, docs/25 §2.1).
  const original = (name: string): string =>
    readFileSync(join(REPO_ROOT, 'test', 'ndm', 'recordings', `${name}.snmprec`), 'utf8');
  const cisco = original('cisco-ios');
  const fortigate = original('fortinet-fortigate');
  const generated = new Map<DeviceKey, string>([
    ['router', lldpPeerRecording(cisco, fortigate)],
    ['firewall', lldpPeerRecording(fortigate, cisco)],
    ['xss', xssRecording(cisco)],
  ]);
  const recordings = new Map<DeviceKey, string>();
  for (const spec of DEVICES) {
    const text = generated.get(spec.key);
    if (text === undefined) {
      continue;
    }
    const file = join(options.workDir, `${spec.recording}.snmprec`);
    writeFileSync(file, text, { encoding: 'utf8', mode: 0o644 });
    recordings.set(spec.key, file);
  }
  const subnet = ipv4Subnet(
    await docker([
      'network',
      'inspect',
      '-f',
      '{{range .IPAM.Config}}{{.Subnet}} {{end}}',
      network,
    ]),
  );

  // Trap reception on and plain device strings, before the first poll stores them.
  await api.request('PUT', '/admin/network/traps/settings', {
    body: {
      enabled: true,
      privacy: {
        sys_contact: 'plain',
        sys_location: 'plain',
        if_alias: 'plain',
        trap_varbinds: 'plain',
      },
    },
  });

  const addresses = new Map<DeviceKey, string>();
  for (const spec of DEVICES) {
    const envFile = snmpEnvFile(options.secretsDir, spec.key);
    const lines = [`SNMPSIM_ENGINE_ID=${engineId(options.randomBytes)}`];
    if (spec.version === 'v3') {
      lines.push(`SNMPSIM_AUTH_KEY=${keys.auth}`, `SNMPSIM_PRIV_KEY=${keys.priv}`);
    }
    writeFileSync(envFile, `${lines.join('\n')}\n`, { encoding: 'utf8', mode: 0o600 });
    await docker(
      snmpContainerArgs(runId, network, spec, envFile, recordings.get(spec.key) ?? null),
    );
  }
  for (const spec of DEVICES) {
    const container = snmpContainerName(runId, spec.key);
    await waitSnmpsim(container, spec.recording);
    addresses.set(spec.key, await containerAddress(container, network));
  }
  log(
    `snmpsim devices answer: ${DEVICES.map((d) => `${d.key}=${addresses.get(d.key) ?? '?'}`).join(', ')}`,
  );

  const devices: SeedNdmDevice[] = [];
  let credentialsWrittenAt = Date.now();
  for (const spec of DEVICES) {
    const address = addresses.get(spec.key) ?? '';
    const credential = await api
      .request('POST', '/admin/network/credentials', {
        body: credentialRequest(spec, subnet, keys),
        expect: [201],
      })
      .catch((error: unknown) => {
        throw new Error(
          `credential e2e-${spec.key}: ${error instanceof Error ? error.message : String(error)}`,
        );
      });
    const credentialId = (credential.body as { data?: { id?: string } }).data?.id;
    if (credentialId === undefined) {
      throw new Error(`POST /admin/network/credentials answered no id for e2e-${spec.key}`);
    }
    credentialsWrittenAt = Date.now();
    const created = await api.request('POST', '/admin/network/devices', {
      body: deviceRequest(spec, address, credentialId),
      expect: [201],
    });
    const settings = (created.body as { data?: { entity_id?: string; device_id?: string } }).data;
    if (settings?.entity_id === undefined || settings.device_id === undefined) {
      throw new Error(`POST /admin/network/devices answered no entity_id for ${spec.name}`);
    }
    devices.push({
      key: spec.key,
      entity_id: settings.entity_id,
      device_id: settings.device_id,
      name: spec.name,
      address,
      port: SNMPSIM_PORT,
      recording: spec.recording,
      version: spec.version,
      container: snmpContainerName(runId, spec.key),
      credential_id: credentialId,
      interface_entity_id: null,
    });
  }
  for (const [i, device] of devices.entries()) {
    const id = encodeURIComponent(device.entity_id);
    await waitFor(
      async () => {
        const detail = await api.data<DeviceDetailPart>(`/network/devices/${id}`);
        const pending = firstPollDone(detail);
        if (pending !== null) {
          throw new Error(pending);
        }
        return true;
      },
      { timeoutMs, intervalMs: 2000, what: `the first poll of ${device.name}` },
    );
    const interfaces = await api.data<{ entity_id: string | null }[]>(
      `/network/devices/${id}/interfaces`,
      { monitored: 'true', sort: 'index', limit: 50 },
    );
    devices[i] = {
      ...device,
      interface_entity_id: interfaces.find((row) => row.entity_id !== null)?.entity_id ?? null,
    };
  }
  log(`network devices polled: ${devices.map((d) => `${d.name}=${d.entity_id}`).join(', ')}`);

  let traps: SeedNdmTraps | null = null;
  const target = `${options.serverContainer}:${String(SERVER_TRAP_PORT)}`;
  const firewall = devices.find((d) => d.key === 'firewall');
  if (firewall !== undefined) {
    await waitFor(
      async () => {
        const settings = await api.data<{ listening: boolean; error: string | null }>(
          '/admin/network/traps/settings',
        );
        if (settings.error !== null) {
          throw new FatalWait(`the trap listener does not run: ${settings.error}`);
        }
        return settings.listening ? true : undefined;
      },
      { timeoutMs: 30_000, what: 'the trap listener' },
    );
    // The open listener takes new credentials on its next check (TrapService, every 5 s): a trap
    // sent before it counts as unknown_community and is not stored.
    const reload = trapCredentialWaitMs(credentialsWrittenAt, Date.now());
    if (reload > 0) {
      await new Promise((resolve) => setTimeout(resolve, reload));
    }
    const send = async (oid: string, varbinds: readonly string[] = []): Promise<void> => {
      await run(
        'docker',
        ['exec', firewall.container, ...snmptrapArgs(firewall.recording, target, oid, varbinds)],
        { timeoutMs: 30_000, secrets },
      );
    };
    const sentAt = Date.now();
    await send(TRAP_OIDS.coldStart);
    for (let i = 0; i < LINK_DOWN_REPEATS; i++) {
      await send(TRAP_OIDS.linkDown, LINK_DOWN_VARBINDS);
    }
    await send(TRAP_OIDS.enterprise, [TRAP_OIDS.enterpriseText, 's', XSS_TRAP_PAYLOAD]);
    let unmatchedSource: string | null;
    const trapper = snmpContainerName(runId, 'trapper');
    try {
      await docker([
        'run',
        '-d',
        '--name',
        trapper,
        '--label',
        `${STACK_LABEL}=${runId}`,
        '--network',
        network,
        '--memory',
        String(TRAPPER_MEMORY_BYTES),
        '--memory-swap',
        String(TRAPPER_MEMORY_BYTES),
        '--entrypoint',
        'sleep',
        SNMPSIM_IMAGE,
        '60',
      ]);
      unmatchedSource = await containerAddress(trapper, network);
      await run(
        'docker',
        ['exec', trapper, ...snmptrapArgs(firewall.recording, target, TRAP_OIDS.coldStart)],
        { timeoutMs: 30_000 },
      );
    } catch (error) {
      log(`unmatched trap not sent: ${error instanceof Error ? error.message : String(error)}`);
      unmatchedSource = null;
    } finally {
      await docker(['rm', '-f', trapper], { allowFailure: true });
    }
    traps = {
      sent_at: new Date(sentAt).toISOString(),
      from: 'firewall',
      cold_start: 1,
      link_down: LINK_DOWN_REPEATS,
      enterprise: 1,
      unmatched_source: unmatchedSource,
    };
    // The first ones stored (the dedup summary row follows at the end of its 60 s window).
    await waitFor(
      async () => {
        const rows = await api.data<{ trap_oid: string }[]>('/network/traps', {
          from: new Date(sentAt - 60_000).toISOString(),
          to: new Date(Date.now() + 60_000).toISOString(),
          device: firewall.entity_id,
          limit: 100,
        });
        const oids = new Set(rows.map((r) => r.trap_oid));
        const missing = [TRAP_OIDS.coldStart, TRAP_OIDS.linkDown, TRAP_OIDS.enterprise].filter(
          (oid) => !oids.has(oid),
        );
        if (missing.length > 0) {
          throw new Error(`traps not stored yet: ${missing.join(', ')}`);
        }
        return true;
      },
      { timeoutMs: 60_000, intervalMs: 2000, what: 'the traps of the firewall' },
    );
    log(`traps sent to ${target} and stored`);
  }
  return {
    subnet,
    server_trap_target: target,
    devices,
    traps,
    ready_at: new Date().toISOString(),
  };
}

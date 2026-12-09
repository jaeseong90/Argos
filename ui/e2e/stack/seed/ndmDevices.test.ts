// SPDX-License-Identifier: Apache-2.0
//
// The SNMP device seed (e2e/stack/seed/ndmDevices.ts, ADR-0011 C-307): three devices on the stack
// network with labelled, limited containers and no published port, passphrases through the env
// file only (never in the arguments), the XSS recording with every payload hex-encoded in place
// of the device strings, credentials scoped to the stack subnet, devices registered by address,
// and the traps sent with net-snmp's snmptrap to the server container.
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

import { describe, expect, it } from 'vitest';

import { XSS_PAYLOADS } from '../../fixtures/xssPayloads';
import { NAME_PREFIX, STACK_LABEL } from '../docker';
import { REPO_ROOT } from '../paths';

import {
  credentialRequest,
  DEVICES,
  deviceRequest,
  engineId,
  firstPollDone,
  ipv4Subnet,
  LINK_DOWN_VARBINDS,
  LLDP_PEER_PORTS,
  lldpPeerRecording,
  SERVER_TRAP_PORT,
  SNMPSIM_IMAGE,
  SNMPSIM_MEMORY_BYTES,
  SNMPSIM_PORT,
  snmpContainerArgs,
  snmpContainerName,
  snmpEnvFile,
  snmprecString,
  snmprecValue,
  snmpSecrets,
  snmptrapArgs,
  TRAP_CREDENTIAL_RELOAD_MS,
  TRAP_OIDS,
  trapCredentialWaitMs,
  XSS_DEVICE_STRINGS,
  XSS_RECORDING,
  XSS_TRAP_PAYLOAD,
  xssRecording,
} from './ndmDevices';

const RUN = 'r20301231-0000-abcd';
const NETWORK = `${NAME_PREFIX}${RUN}`;
const KEYS = { auth: 'authpassphrase0123456789', priv: 'privpassphrase0123456789' };

function spec(key: string) {
  const found = DEVICES.find((d) => d.key === key);
  if (found === undefined) {
    throw new Error(key);
  }
  return found;
}

/** The value of `oid` in an snmprec text, decoded. */
function value(recording: string, oid: string): string | undefined {
  const line = recording.split('\n').find((l) => l.startsWith(`${oid}|`));
  if (line === undefined) {
    return undefined;
  }
  const [, type, ...rest] = line.split('|');
  const raw = rest.join('|');
  return type === '4x' ? Buffer.from(raw, 'hex').toString('utf8') : raw;
}

describe('the devices', () => {
  it('are a v3 router, a v2c firewall that sends traps and the v2c XSS device', () => {
    expect(DEVICES.map((d) => [d.key, d.recording, d.version, d.usage.join('+')])).toEqual([
      ['router', 'cisco-ios', 'v3', 'poll'],
      ['firewall', 'fortinet-fortigate', 'v2c', 'poll+trap'],
      ['xss', XSS_RECORDING, 'v2c', 'poll'],
    ]);
    expect(new Set(DEVICES.map((d) => d.name)).size).toBe(DEVICES.length);
  });

  it('run in labelled, limited containers on the stack network without a published port', () => {
    const args = snmpContainerArgs(
      RUN,
      NETWORK,
      spec('router'),
      '/x/targets/snmp-router.env',
      null,
    );
    expect(snmpContainerName(RUN, 'router')).toBe(`${NAME_PREFIX}${RUN}-snmp-router`);
    expect(args.slice(0, 4)).toEqual(['run', '-d', '--name', `${NAME_PREFIX}${RUN}-snmp-router`]);
    expect(args).toContain(`${STACK_LABEL}=${RUN}`);
    expect(args[args.indexOf('--network') + 1]).toBe(NETWORK);
    expect(args[args.indexOf('--memory') + 1]).toBe(String(SNMPSIM_MEMORY_BYTES));
    expect(args[args.indexOf('--env-file') + 1]).toBe('/x/targets/snmp-router.env');
    expect(args).not.toContain('-p');
    expect(args.at(-1)).toBe(SNMPSIM_IMAGE);
    for (const secret of Object.values(KEYS)) {
      expect(args.join(' ')).not.toContain(secret);
    }
  });

  it('mount the generated XSS recording read-only into the data directory', () => {
    const args = snmpContainerArgs(
      RUN,
      NETWORK,
      spec('xss'),
      '/x/e.env',
      '/x/targets/e2e-xss.snmprec',
    );
    expect(args[args.indexOf('--mount') + 1]).toBe(
      'type=bind,source=/x/targets/e2e-xss.snmprec,target=/usr/local/share/argos-snmpsim/data/e2e-xss.snmprec,readonly',
    );
  });

  it('mount the router and firewall copies over their recordings', () => {
    const args = snmpContainerArgs(
      RUN,
      NETWORK,
      spec('firewall'),
      '/x/f.env',
      '/x/targets/fortinet-fortigate.snmprec',
    );
    expect(args[args.indexOf('--mount') + 1]).toBe(
      'type=bind,source=/x/targets/fortinet-fortigate.snmprec,target=/usr/local/share/argos-snmpsim/data/fortinet-fortigate.snmprec,readonly',
    );
  });

  it('get a random engine ID under the documentation enterprise number', () => {
    const id = engineId(() => Buffer.from('0102030405060708', 'hex'));
    expect(id).toBe('80007ed905010203040506');
    expect(id).toMatch(/^[0-9a-f]{10,64}$/);
  });
});

// T-E2E-topo-1 seed (ADR-0011 C-322, docs/25 §2.1): the router and the firewall see each other
// over LLDP on two ports, so the map has a link of two members between two Argos devices.
describe('the LLDP peer recordings', () => {
  const read = (name: string) =>
    readFileSync(join(REPO_ROOT, 'test', 'ndm', 'recordings', `${name}.snmprec`), 'utf8');
  const cisco = read('cisco-ios');
  const fortigate = read('fortinet-fortigate');
  const router = lldpPeerRecording(cisco, fortigate);
  const firewall = lldpPeerRecording(fortigate, cisco);
  const rem = '1.0.8802.1.1.2.1.4.1.1';

  it('point the router ports 1 and 2 at the firewall ports by name and system name', () => {
    for (const n of LLDP_PEER_PORTS) {
      expect(snmprecValue(router, `${rem}.9.0.${String(n)}.1`)).toBe(
        snmprecValue(fortigate, '1.3.6.1.2.1.1.5.0'),
      );
      expect(snmprecValue(router, `${rem}.7.0.${String(n)}.1`)).toBe(
        snmprecValue(fortigate, `1.3.6.1.2.1.31.1.1.1.1.${String(n)}`),
      );
      expect(snmprecValue(firewall, `${rem}.9.0.${String(n)}.1`)).toBe(
        snmprecValue(cisco, '1.3.6.1.2.1.1.5.0'),
      );
      expect(snmprecValue(firewall, `${rem}.7.0.${String(n)}.1`)).toBe(
        snmprecValue(cisco, `1.3.6.1.2.1.31.1.1.1.1.${String(n)}`),
      );
    }
  });

  it('use the peer chassis id and keep every other line', () => {
    const chassis = (text: string, oid: string) =>
      text
        .split('\n')
        .find((l) => l.startsWith(`${oid}|`))
        ?.split('|')[2];
    expect(chassis(router, `${rem}.5.0.1.1`)).toBe(chassis(fortigate, '1.0.8802.1.1.2.1.3.2.0'));
    expect(router.split('\n')).toHaveLength(cisco.split(/\r?\n/).length);
    expect(snmprecValue(router, '1.3.6.1.2.1.1.5.0')).toBe(
      snmprecValue(cisco, '1.3.6.1.2.1.1.5.0'),
    );
    // The XSS device keeps the original neighbours (unmanaged nodes of the map).
    expect(snmprecValue(xssRecording(cisco), `${rem}.9.0.2.1`)).toBe(
      snmprecValue(cisco, `${rem}.9.0.2.1`),
    );
  });

  it('refuse a recording without the rows', () => {
    expect(() => lldpPeerRecording('1.3.6.1.2.1.1.5.0|4|x', fortigate)).toThrow(
      /no LLDP remote row/,
    );
    expect(() => lldpPeerRecording(cisco, '1.3.6.1.2.1.1.5.0|4|x')).toThrow(/peer recording/);
  });
});

describe('the XSS recording', () => {
  const base = readFileSync(
    join(REPO_ROOT, 'test', 'ndm', 'recordings', 'cisco-ios.snmprec'),
    'utf8',
  );
  const recording = xssRecording(base);

  it('puts a payload in every device string and keeps the rest of cisco-ios', () => {
    expect(value(recording, '1.3.6.1.2.1.1.5.0')).toBe(XSS_DEVICE_STRINGS.sys_name);
    expect(value(recording, '1.3.6.1.2.1.1.4.0')).toBe(XSS_DEVICE_STRINGS.sys_contact);
    expect(value(recording, '1.3.6.1.2.1.1.6.0')).toBe(XSS_DEVICE_STRINGS.sys_location);
    expect(value(recording, '1.3.6.1.2.1.31.1.1.1.18.1')).toBe(XSS_DEVICE_STRINGS.if_alias_1);
    expect(value(recording, '1.3.6.1.2.1.31.1.1.1.18.2')).toBe(XSS_DEVICE_STRINGS.if_alias_2);
    expect(value(recording, '1.0.8802.1.1.2.1.4.1.1.9.0.1.1')).toBe(
      XSS_DEVICE_STRINGS.lldp_remote_sys_name,
    );
    expect(value(recording, '1.3.6.1.2.1.1.1.0')).toMatch(
      /^Cisco IOS XE Software, .* '"><script>window\.__xss=1<\/script>$/,
    );
    // The profile still matches by sysObjectID.
    expect(value(recording, '1.3.6.1.2.1.1.2.0')).toBe(value(base, '1.3.6.1.2.1.1.2.0'));
    expect(recording.split('\n')).toHaveLength(base.split(/\r?\n/).length);
  });

  it('uses payloads of the seed set, all different', () => {
    const values = Object.values(XSS_DEVICE_STRINGS);
    for (const v of values) {
      expect(XSS_PAYLOADS).toContain(v);
    }
    expect(new Set(values).size).toBe(values.length);
    expect(XSS_PAYLOADS).toContain(XSS_TRAP_PAYLOAD);
  });

  it('hex-encodes every replaced value (NUL, bars and quotes survive)', () => {
    expect(snmprecString('1.2.3', 'a|b\u0000"')).toBe('1.2.3|4x|617c6200' + '22');
  });

  it('fails on a base recording without one of the strings', () => {
    expect(() => xssRecording('1.3.6.1.2.1.1.5.0|4|name')).toThrow(/has no sys_descr/);
  });
});

describe('credentials, devices and traps', () => {
  it('scope each credential to the stack subnet; the v3 one carries both passphrases', () => {
    expect(credentialRequest(spec('router'), '172.30.0.0/16', KEYS)).toEqual({
      name: 'e2e-router',
      version: 'v3',
      usage: ['poll'],
      scope: ['172.30.0.0/16'],
      priority: 10,
      user: 'auth-sha256',
      auth_protocol: 'sha256',
      auth_passphrase: KEYS.auth,
      priv_protocol: 'aes128',
      priv_passphrase: KEYS.priv,
      context_name: 'cisco-ios',
    });
    expect(credentialRequest(spec('firewall'), '172.30.0.0/16', KEYS)).toEqual({
      name: 'e2e-firewall',
      version: 'v2c',
      usage: ['poll', 'trap'],
      scope: ['172.30.0.0/16'],
      priority: 10,
      community: 'fortinet-fortigate',
    });
  });

  it('register a device by its address, snmpsim port, pinned credential and ping method', () => {
    expect(deviceRequest(spec('firewall'), '172.30.0.5', 'c-1')).toEqual({
      address: '172.30.0.5',
      port: SNMPSIM_PORT,
      name: 'e2e-firewall',
      credential_id: 'c-1',
      ping: { method: 'off' },
      tags: { e2e: 'firewall' },
    });
    expect(deviceRequest(spec('router'), '172.30.0.4', 'c-0').ping).toEqual({ method: 'auto' });
  });

  it('read the IPv4 subnet of the network inspection', () => {
    expect(ipv4Subnet('172.30.0.0/16 fd00:1::/64 ')).toBe('172.30.0.0/16');
    expect(() => ipv4Subnet('fd00:1::/64')).toThrow(/no IPv4 subnet/);
  });

  it('count a first poll only when the device is up with interfaces and a poll time', () => {
    const device = { state: 'up', interfaces_total: 7, last_poll_at: '2030-01-01T00:00:00Z' };
    expect(firstPollDone({ device })).toBeNull();
    expect(firstPollDone({ device: { ...device, state: 'unknown' } })).toBe('state unknown');
    expect(firstPollDone({ device: { ...device, interfaces_total: 0 } })).toBe('no interfaces yet');
    expect(firstPollDone({ device: { ...device, last_poll_at: null } })).toBe('no poll yet');
  });

  it('send SNMPv2c traps to the server container with the empty uptime and the varbinds', () => {
    expect(
      snmptrapArgs(
        'fortinet-fortigate',
        `srv:${String(SERVER_TRAP_PORT)}`,
        TRAP_OIDS.linkDown,
        LINK_DOWN_VARBINDS,
      ),
    ).toEqual([
      'snmptrap',
      '-v',
      '2c',
      '-c',
      'fortinet-fortigate',
      'srv:9162',
      '',
      '1.3.6.1.6.3.1.1.5.3',
      ...LINK_DOWN_VARBINDS,
    ]);
    expect(TRAP_OIDS.enterprise.startsWith('1.3.6.1.4.1.32473.')).toBe(true);
  });
});

describe('the SNMP secrets', () => {
  it('live in one env file per device in the secrets directory; the spec reads the router keys', () => {
    const dir = mkdtempSync(join(tmpdir(), 'argos-ndm-secrets-'));
    try {
      expect(snmpEnvFile(dir, 'router')).toBe(join(dir, 'snmp-router.env'));
      writeFileSync(
        snmpEnvFile(dir, 'router'),
        [
          'SNMPSIM_ENGINE_ID=0x80007e5903aa',
          `SNMPSIM_AUTH_KEY=${KEYS.auth}`,
          `SNMPSIM_PRIV_KEY=${KEYS.priv}`,
          '',
        ].join('\r\n'),
        { encoding: 'utf8', mode: 0o600 },
      );
      expect(snmpSecrets(dir)).toEqual([KEYS.auth, KEYS.priv]);
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });
});

describe('trapCredentialWaitMs', () => {
  it('waits one reload period and a second after the last credential write, then nothing', () => {
    const written = 1_000_000;
    expect(trapCredentialWaitMs(written, written)).toBe(TRAP_CREDENTIAL_RELOAD_MS + 1000);
    expect(trapCredentialWaitMs(written, written + 2000)).toBe(TRAP_CREDENTIAL_RELOAD_MS - 1000);
    expect(trapCredentialWaitMs(written, written + TRAP_CREDENTIAL_RELOAD_MS + 1000)).toBe(0);
    expect(trapCredentialWaitMs(written, written + 60_000)).toBe(0);
  });
});

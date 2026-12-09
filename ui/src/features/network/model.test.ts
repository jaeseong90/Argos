// SPDX-License-Identifier: Apache-2.0
//
// The Network screens' pure rules (docs/24 §12, ADR-0011 C-307): state colours, link speeds,
// availability digits, the hardware tree of a device that answers with a loop, the interface state
// spans, the weak SNMPv3 protocol warnings (T-UI-ndm-30), the discovery estimate (T-UI-ndm-33), the
// device and credential form checks and the trap OID check (T-UI-ndm-35).
// Requirements (test/README.md §5): { type: 'req', description: 'C-307' }, { type: 'req', description: 'SEC-120' }
import { describe, expect, it, vi } from 'vitest';

import type { NetworkHardware } from '../../api/network';
import { networkLineTone } from '../overview/NetworkStatusLine';

import { credentialFormErrors, protocolLabel, securityText } from './admin/CredentialsAdmin';
import { deviceFormErrors, deviceRequest, initialForm } from './admin/DevicesAdmin';
import { rangeEstimate, RANGE_MAX_ADDRESSES } from './admin/DiscoveryAdmin';
import { isNumericOid, listenerState, rewrittenShare } from './admin/TrapSettingsAdmin';
import { deviceTrapsHref } from './DevicePage';
import {
  addressText,
  AUTH_PROTOCOLS,
  availabilityDigits,
  cidrSize,
  credentialWarnings,
  csvDataRows,
  deviceStateTone,
  formatSpeed,
  hardwareTree,
  interfaceStateTone,
  isKnownReason,
  lastChangeAgoSeconds,
  PRIV_PROTOCOLS,
  rangeAddresses,
  ratePair,
  splitList,
  stateSpans,
  utilizationLevel,
} from './model';
import { sortColumnOf, teamNamesOf } from './NetworkListPage';
import { availabilityText } from './parts';

// The screens these rules come from import the uPlot charts.
await vi.hoisted(async () => {
  (await import('../../charts/testing/uplotDom')).installUplotDom();
});

function part(index: number, parent: number, name: string): NetworkHardware {
  return {
    index,
    parent_index: parent,
    class: 'module',
    name: name as NetworkHardware['name'],
    descr: null,
    model: null,
    serial: null,
    hardware_rev: null,
    firmware: null,
    software: null,
    fru: null,
  };
}

const SECRETS = { community: '', authPassphrase: '', privPassphrase: '' };

describe('Network model (C-307)', () => {
  it('T-UI-ndm-4 colours: device down red, SNMP not responding yellow, interface degraded orange', () => {
    expect(deviceStateTone('down')).toBe('down');
    expect(deviceStateTone('unresponsive')).toBe('stale');
    expect(deviceStateTone('up')).toBe('up');
    expect(deviceStateTone('disabled')).toBe('unknown');
    expect(deviceStateTone('something-new')).toBe('unknown');
    expect(interfaceStateTone('degraded')).toBe('warn');
    expect(interfaceStateTone('off')).toBe('unknown');
    expect(utilizationLevel(69.9)).toBe('ok');
    expect(utilizationLevel(70)).toBe('warn');
    expect(utilizationLevel(90)).toBe('critical');
    expect(utilizationLevel(null)).toBe('ok');
  });

  it('T-UI-ndm-2 link speeds the way ports print them and the address with a non-default port', () => {
    expect(formatSpeed(1e9)).toBe('1Gbps');
    expect(formatSpeed(2.5e9)).toBe('2.5Gbps');
    expect(formatSpeed(100e6)).toBe('100Mbps');
    expect(formatSpeed(0)).toBeNull();
    expect(formatSpeed(null)).toBeNull();
    expect(addressText('10.0.0.1', 161)).toBe('10.0.0.1');
    expect(addressText('10.0.0.1', 1161)).toBe('10.0.0.1:1161');
    expect(addressText('2001:db8::1', 1161)).toBe('[2001:db8::1]:1161');
    expect(ratePair(null, 'bps')).toEqual({ in: null, out: null, max: null });
  });

  it('T-UI-ndm-24 availability shows the nines it needs, the dash when unknown', () => {
    expect(availabilityDigits(0.9995)).toBe(2);
    expect(availabilityDigits(1)).toBe(3);
    expect(availabilityDigits(0.98)).toBe(1);
    expect(availabilityText(0.9995, 'en')).toBe('99.95%');
    expect(availabilityText(1, 'en')).toBe('100.000%');
    expect(availabilityText(0.98, 'en')).toBe('98.0%');
    expect(availabilityText(null, 'en')).toBe('—');
    expect(availabilityText(Number.NaN, 'en')).toBe('—');
  });

  it('T-UI-ndm-11 last change is uptime minus ifLastChange, unknown before the last reboot', () => {
    expect(lastChangeAgoSeconds(1000, 50_000)).toBe(500);
    expect(lastChangeAgoSeconds(1000, 0)).toBeNull();
    expect(lastChangeAgoSeconds(1000, 200_000)).toBeNull();
    expect(lastChangeAgoSeconds(null, 100)).toBeNull();
  });

  it('T-UI-ndm-12 the hardware tree: containers first, siblings by index, a loop places each part once', () => {
    const tree = hardwareTree([
      part(3, 1, 'fan-1'),
      part(1, 0, 'chassis'),
      part(2, 1, 'psu-1'),
      part(4, 2, 'psu-sensor'),
      // A loop the device reported: 7 in 8 and 8 in 7.
      part(7, 8, 'loop-a'),
      part(8, 7, 'loop-b'),
      // A duplicate index is ignored.
      part(2, 1, 'duplicate'),
    ]);
    expect(tree.map((node) => [String(node.item.name), node.depth])).toEqual([
      ['chassis', 0],
      ['psu-1', 1],
      ['psu-sensor', 2],
      ['fan-1', 1],
      ['loop-a', 0],
      ['loop-b', 1],
    ]);
    expect(tree[0]?.children).toBe(2);
  });

  it('T-UI-ndm-20 interface state spans from if_state events, clipped to the range', () => {
    const range = { from: 0, to: 1000 };
    expect(stateSpans([], range, 'up')).toEqual([{ from: 0, to: 1000, state: 'up' }]);
    const at = (ms: number): string => new Date(ms).toISOString();
    expect(
      stateSpans(
        [
          { ts: at(600), type: 'if_state', from: 'down', to: 'up' },
          { ts: at(200), type: 'if_state', from: 'up', to: 'down' },
          { ts: at(400), type: 'speed_change', from: null, to: null },
          { ts: at(5000), type: 'if_state', from: 'up', to: 'down' },
        ],
        range,
        'up',
      ),
    ).toEqual([
      { from: 0, to: 200, state: 'up' },
      { from: 200, to: 600, state: 'down' },
      { from: 600, to: 1000, state: 'up' },
    ]);
    expect(stateSpans([], { from: 10, to: 10 }, 'up')).toEqual([]);
  });

  it('T-UI-ndm-30 the 12 SNMPv3 protocols, the weak ones warned', () => {
    expect(AUTH_PROTOCOLS).toHaveLength(6);
    expect(PRIV_PROTOCOLS.filter((p) => p !== 'none')).toHaveLength(6);
    expect([...AUTH_PROTOCOLS, ...PRIV_PROTOCOLS].map(protocolLabel)).toEqual([
      'SHA-256',
      'SHA-384',
      'SHA-512',
      'SHA-224',
      'SHA-1',
      'MD5',
      'AES-128',
      'AES-192 (Blumenthal)',
      'AES-256 (Blumenthal)',
      'AES-192 (Cisco)',
      'AES-256 (Cisco)',
      'DES',
      'none',
    ]);
    expect(credentialWarnings({ version: 'v2c', auth: 'sha256', priv: 'aes128' })).toEqual([
      'v2c_plaintext',
    ]);
    expect(credentialWarnings({ version: 'v3', auth: 'sha256', priv: 'aes128' })).toEqual([]);
    expect(credentialWarnings({ version: 'v3', auth: 'md5', priv: 'des' })).toEqual([
      'weak_auth',
      'weak_privacy',
    ]);
    expect(credentialWarnings({ version: 'v3', auth: 'sha1', priv: 'none' })).toEqual([
      'weak_auth',
      'v3_no_privacy',
    ]);
    for (const auth of AUTH_PROTOCOLS) {
      const weak = auth === 'md5' || auth === 'sha1';
      expect(credentialWarnings({ version: 'v3', auth, priv: 'aes256-cisco' })).toEqual(
        weak ? ['weak_auth'] : [],
      );
    }
  });

  it('T-UI-ndm-32 the credential form: secrets required when new, kept when stored, 8 characters', () => {
    const base = {
      creating: true,
      name: 'core-ro',
      version: 'v3' as const,
      user: 'argos',
      priv: 'aes128' as const,
      scope: '10.0.0.0/24',
      usagePoll: true,
      usageTrap: false,
      priority: '100',
      secrets: SECRETS,
      hadAuth: false,
      hadPriv: false,
      hadCommunity: false,
    };
    expect(credentialFormErrors(base)).toEqual({ auth: 'required', priv: 'required' });
    expect(
      credentialFormErrors({
        ...base,
        secrets: { ...SECRETS, authPassphrase: 'short', privPassphrase: 'long enough' },
      }),
    ).toEqual({ auth: 'short' });
    // Editing a credential whose secrets are stored: empty fields keep them.
    expect(
      credentialFormErrors({ ...base, creating: false, hadAuth: true, hadPriv: true }),
    ).toEqual({});
    expect(
      credentialFormErrors({
        ...base,
        version: 'v2c',
        scope: 'not-a-range',
        usagePoll: false,
        priority: 'x',
      }),
    ).toEqual({ scope: 'cidr', usage: 'required', priority: 'required', community: 'required' });
    expect(
      credentialFormErrors({
        ...base,
        priv: 'none',
        secrets: { ...SECRETS, authPassphrase: 'longenough' },
      }),
    ).toEqual({});
    expect(securityText({ version: 'v3', security_level: 'auth_no_priv' })).toBe('v3 · authNoPriv');
    expect(securityText({ version: 'v2c', security_level: null })).toBe('v2c');
  });

  it('T-UI-ndm-31 the device form: IP literal, port, tags and TCP ports checked before sending', () => {
    const form = initialForm(null);
    expect(form.port).toBe('161');
    expect(form.namespace).toBe('default');
    expect(deviceFormErrors(form)).toEqual({ address: 'required' });
    expect(deviceFormErrors({ ...form, address: 'core.example' })).toEqual({
      address: 'ip_literal',
    });
    expect(
      deviceFormErrors({
        ...form,
        address: '10.0.0.9',
        port: '70000',
        tags: 'Bad Key=x',
        pingMethod: 'tcp',
        tcpPorts: '22, 99999',
        includeTypes: '6, ethernet',
      }),
    ).toEqual({ port: 'port', tags: 'tag', tcpPorts: 'tcp_ports', types: 'types' });
    const body = deviceRequest({
      ...form,
      address: ' 10.0.0.9 ',
      name: 'core-sw-9',
      tags: 'site=seoul\nrack=4',
      pingMethod: 'tcp',
      tcpPorts: '22,443',
      includeName: '^Gi',
    });
    expect(body).toMatchObject({
      address: '10.0.0.9',
      port: 161,
      namespace: 'default',
      name: 'core-sw-9',
      tags: { site: 'seoul', rack: '4' },
      ping: { method: 'tcp', tcp_ports: [22, 443] },
      interface_rules: { include_name: '^Gi', extended: true },
    });
    expect(body).not.toHaveProperty('credential_id');
  });

  it('T-UI-ndm-33 discovery ranges: CIDR sizes, excludes and the estimated time', () => {
    expect(cidrSize('10.0.0.0/24')).toBe(256);
    expect(cidrSize('10.0.0.7')).toBe(1);
    expect(cidrSize('10.0.0.0/33')).toBeNull();
    expect(cidrSize('300.0.0.0/24')).toBeNull();
    expect(rangeAddresses(['10.0.0.0/24', '10.0.1.0/30', '10.0.2.1'])).toBe(254 + 2 + 1);
    expect(rangeAddresses(['10.0.0.0/24', 'fd00::/64'])).toBeNull();
    expect(rangeEstimate('10.0.0.0/24', '10.0.0.0/30', 50, 2)).toEqual({
      addresses: 252,
      seconds: Math.ceil((252 * 2) / 50),
    });
    expect(rangeEstimate('', '', 50, 1)).toEqual({ addresses: 0, seconds: 0 });
    expect(rangeEstimate('bad', '', 50, 1)).toEqual({ addresses: null, seconds: null });
    expect(rangeEstimate('10.0.0.0/24', '', 0, 1).seconds).toBeNull();
    expect(RANGE_MAX_ADDRESSES).toBe(65_536);
    expect(splitList('a, b\n\n c ,')).toEqual(['a', 'b', 'c']);
    expect(csvDataRows('address,port\n10.0.0.1,161\n\n10.0.0.2,161\n')).toBe(2);
    expect(csvDataRows('address,port\n')).toBe(0);
  });

  it('T-UI-ndm-35 trap overrides take numeric OIDs only; the rewritten share of the last hour', () => {
    expect(isNumericOid('1.3.6.1.6.3.1.1.5.3')).toBe(true);
    expect(isNumericOid('1.3.6.1.4.1.9.0.1')).toBe(true);
    expect(isNumericOid('linkDown')).toBe(false);
    expect(isNumericOid('1.3.06.1')).toBe(false);
    expect(isNumericOid('3.1')).toBe(false);
    expect(isNumericOid('1')).toBe(false);
    expect(rewrittenShare({ last_hour_total: 40, last_hour_rewritten: 10 })).toBe(0.25);
    expect(rewrittenShare({ last_hour_total: 0, last_hour_rewritten: 0 })).toBeNull();
    expect(listenerState({ enabled: false, listening: false })).toBe('off');
    expect(listenerState({ enabled: true, listening: true })).toBe('listening');
    expect(listenerState({ enabled: true, listening: false })).toBe('error');
  });

  it('T-UI-ndm-3 list helpers: the URL sort, the team names, the device trap link', () => {
    expect(sortColumnOf(undefined)).toBe('state');
    expect(sortColumnOf('cpu:desc')).toBe('cpu');
    expect(sortColumnOf('last_poll:desc')).toBe('lastPoll');
    expect(sortColumnOf('nonsense:asc')).toBe('state');
    const teams = [
      { id: 't-1', name: 'Network', mine: true },
      { id: 't-2', name: 'Payments', mine: true },
      { id: 't-3', name: 'Data', mine: false },
    ];
    expect(teamNamesOf(undefined, teams)).toBeNull();
    expect(teamNamesOf('mine', teams)).toEqual(['Network', 'Payments']);
    expect(teamNamesOf('t-3', teams)).toEqual(['Data']);
    expect(teamNamesOf('t-9', teams)).toBeNull();
    expect(deviceTrapsHref('/network/traps', '501')).toBe('/network/traps?device=501');
    expect(deviceTrapsHref('/network/traps?from=now-6h', '501')).toBe(
      '/network/traps?from=now-6h&device=501',
    );
    expect(isKnownReason('usm_wrong_digest')).toBe(true);
    expect(isKnownReason('vendor_specific')).toBe(false);
  });

  it('T-UI-ndm-1 the overview line: down devices or critical links are critical, collection warns', () => {
    const summary = (overrides: Record<string, unknown>) =>
      ({
        devices_total: 3,
        devices_by_state: { up: 3 },
        down_devices: [],
        critical_links_down: 0,
        collection_errors: 0,
        traps_1h: null,
        ...overrides,
      }) as Parameters<typeof networkLineTone>[0];
    expect(networkLineTone(summary({}))).toBe('ok');
    expect(networkLineTone(summary({ devices_by_state: { down: 1 } }))).toBe('critical');
    expect(networkLineTone(summary({ critical_links_down: 2 }))).toBe('critical');
    expect(networkLineTone(summary({ collection_errors: 1 }))).toBe('warn');
    expect(networkLineTone(summary({ devices_by_state: { unresponsive: 1 } }))).toBe('warn');
  });
});

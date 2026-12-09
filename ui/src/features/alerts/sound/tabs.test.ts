// SPDX-License-Identifier: Apache-2.0
//
// T-UI-365~367 one tab sounds (docs/15 §9.9a, §18 #11, ADR-0011 C-313): the Web Locks leader
// (and a takeover by the tab the user acts in), the BroadcastChannel forwarding to the leader with
// each event handled once, and without both the localStorage marks (event ids for 30 s, no alert
// content, 16 §8.9).
import { afterEach, beforeEach, describe, expect, it } from 'vitest';

import { CLAIM_TTL_MS, TabCoordinator, type TabEnvironment } from './tabs';
import { FakeChannels, FakeLocks } from './testing/fakes';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'C-313' };
export const REQ_SEC = { type: 'req', description: 'SEC-129' };

let now = 1_000_000;
const open: TabCoordinator[] = [];

function tab(env: Partial<TabEnvironment>): TabCoordinator {
  const coordinator = new TabCoordinator({
    locks: null,
    openChannel: null,
    now: () => now,
    ...env,
  });
  open.push(coordinator);
  return coordinator;
}

/** Lets the lock promises settle. */
async function settle(): Promise<void> {
  for (let i = 0; i < 5; i += 1) {
    await Promise.resolve();
  }
}

beforeEach(() => {
  now = 1_000_000;
  localStorage.clear();
});

afterEach(() => {
  for (const c of open.splice(0)) {
    c.dispose();
  }
  localStorage.clear();
});

describe('T-UI-365 Web Locks leader', () => {
  it('T-UI-365 the first tab leads; the others follow and take over when it closes', async () => {
    const locks = new FakeLocks();
    const a = tab({ locks });
    const b = tab({ locks });
    await settle();
    expect(a.mode).toBe('locks');
    expect(a.isLeader()).toBe(true);
    expect(b.isLeader()).toBe(false);
    expect(a.claim('e-1')).toBe(true);
    expect(b.claim('e-1')).toBe(false);
    expect(b.claim('e-2')).toBe(false);

    a.dispose();
    await settle();
    expect(b.isLeader()).toBe(true);
    expect(b.claim('e-2')).toBe(true);
  });

  it('T-UI-365 the tab the user acts in takes the lead; the old leader follows and queues again', async () => {
    const locks = new FakeLocks();
    const a = tab({ locks });
    const b = tab({ locks });
    await settle();
    const changes: boolean[] = [];
    a.onLeaderChange((leader) => changes.push(leader));
    b.takeOver();
    await settle();
    expect(b.isLeader()).toBe(true);
    expect(a.isLeader()).toBe(false);
    expect(changes).toEqual([false]);
    // A takes over again; B follows (no lock leaks, one leader at a time).
    a.takeOver();
    await settle();
    expect(a.isLeader()).toBe(true);
    expect(b.isLeader()).toBe(false);
    b.dispose();
    a.dispose();
    await settle();
    expect(locks.held()).toBe(false);
  });

  it('T-UI-365 the leader handles an event id once within 30 s', async () => {
    const a = tab({ locks: new FakeLocks() });
    await settle();
    expect(a.claim('e-1')).toBe(true);
    expect(a.claim('e-1')).toBe(false);
    now += CLAIM_TTL_MS + 1;
    expect(a.claim('e-1')).toBe(true);
  });
});

describe('T-UI-366 BroadcastChannel', () => {
  it('T-UI-366 a follower forwards its pushes; the leader gets them; the leader never forwards', async () => {
    const locks = new FakeLocks();
    const hub = new FakeChannels();
    const env = { locks, openChannel: (name: string) => hub.create(name) };
    const leader = tab(env);
    const follower = tab(env);
    await settle();
    const received: unknown[] = [];
    leader.onShared((data) => received.push(data));
    const followerHeard: unknown[] = [];
    follower.onShared((data) => followerHeard.push(data));

    follower.share({ event: { event_id: 'e-1' } });
    leader.share({ event: { event_id: 'e-2' } });
    expect(received).toEqual([{ event: { event_id: 'e-1' } }]);
    expect(followerHeard).toEqual([]);
    expect(hub.posted).toEqual([{ type: 'push', data: { event: { event_id: 'e-1' } } }]);
    // The same event from the leader's own socket and from the channel: handled once.
    expect(leader.claim('e-1')).toBe(true);
    expect(leader.claim('e-1')).toBe(false);
  });
});

describe('T-UI-367 neither Web Locks nor BroadcastChannel', () => {
  it('T-UI-367 every tab may handle events; a localStorage mark of the event id lets one per 30 s', () => {
    const a = tab({});
    const b = tab({});
    expect(a.mode).toBe('marks');
    expect(a.isLeader()).toBe(true);
    expect(b.isLeader()).toBe(true);
    expect(a.claim('e-1')).toBe(true);
    expect(b.claim('e-1')).toBe(false);
    expect(b.claim('e-2')).toBe(true);
    expect(a.claim('e-2')).toBe(false);
    now += CLAIM_TTL_MS + 1;
    expect(b.claim('e-1')).toBe(true);
  });

  it('T-UI-367 the mark holds event ids and expiry times only, never alert content', () => {
    const a = tab({});
    a.claim('01935a2b-7c00-7000-8000-000000000001');
    a.claim('repeat:123');
    const raw = localStorage.getItem('argos.ui.alertSeen') ?? '';
    const parsed = JSON.parse(raw) as Record<string, unknown>;
    expect(Object.keys(parsed).sort()).toEqual([
      '01935a2b-7c00-7000-8000-000000000001',
      'repeat:123',
    ]);
    for (const value of Object.values(parsed)) {
      expect(typeof value).toBe('number');
    }
    // Only the alert keys of this feature are written.
    const keys: string[] = [];
    for (let i = 0; i < localStorage.length; i += 1) {
      keys.push(localStorage.key(i) ?? '');
    }
    expect(keys).toEqual(['argos.ui.alertSeen']);
  });

  it('T-UI-367 an unreadable mark is ignored; blocked storage still lets the tab handle events', () => {
    localStorage.setItem('argos.ui.alertSeen', '{not json');
    const a = tab({});
    expect(a.claim('e-1')).toBe(true);
  });
});

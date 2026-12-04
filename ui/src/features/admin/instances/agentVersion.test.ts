// SPDX-License-Identifier: Apache-2.0
//
// Agent version against the server version (ADR-0010 C-273): SemVer numbers first, a release newer
// than its pre-release, snapshots of the same numbers equal, unparsable versions not comparable.
// Requirements (test/README.md §5): { type: 'req', description: 'F-S28' }
import { describe, expect, it } from 'vitest';

import { compareVersions, olderThanServer, parseVersion } from './agentVersion';

describe('agent version against the server version (C-273)', () => {
  it('compares major, minor and patch as numbers', () => {
    expect(compareVersions('0.9.0', '0.10.0')).toBeLessThan(0);
    expect(compareVersions('1.2.10', '1.2.9')).toBeGreaterThan(0);
    expect(compareVersions('1.2', '1.2.0')).toBe(0);
    expect(compareVersions('v1.0.1', '1.0.1')).toBe(0);
  });

  it('puts a pre-release before its release and treats snapshots of one version as equal', () => {
    expect(compareVersions('0.1.0-SNAPSHOT', '0.1.0')).toBeLessThan(0);
    expect(compareVersions('0.1.0', '0.1.0-rc.1')).toBeGreaterThan(0);
    expect(compareVersions('0.0.0-SNAPSHOT', '0.0.0-SNAPSHOT')).toBe(0);
    expect(compareVersions('0.1.0+build.7', '0.1.0')).toBe(0);
  });

  it('marks only agents that are older than the server', () => {
    expect(olderThanServer('0.1.0', '0.2.0')).toBe(true);
    expect(olderThanServer('0.2.0', '0.2.0')).toBe(false);
    expect(olderThanServer('0.3.0', '0.2.0')).toBe(false);
    expect(olderThanServer(null, '0.2.0')).toBe(false);
    expect(olderThanServer('custom-build', '0.2.0')).toBe(false);
    expect(parseVersion('not a version')).toBeNull();
  });
});

// SPDX-License-Identifier: Apache-2.0
//
// Agent version against the server version (ADR-0010 C-273: the server serves the agent of its own
// version, so an agent older than the server can be upgraded from it). Versions are compared as
// SemVer "major.minor[.patch][-pre][+build]": numbers first, then a release is newer than a
// pre-release of the same numbers (0.1.0-SNAPSHOT < 0.1.0). Two pre-releases of the same numbers
// are the same version here (a snapshot build carries no order). A version that does not parse is
// not comparable (null): the screen then marks nothing.

interface ParsedVersion {
  readonly numbers: readonly [number, number, number];
  readonly pre: boolean;
}

const VERSION =
  /^v?(\d{1,9})\.(\d{1,9})(?:\.(\d{1,9}))?(?:-([0-9A-Za-z.-]+))?(?:\+[0-9A-Za-z.-]+)?$/;

export function parseVersion(value: string | null | undefined): ParsedVersion | null {
  if (value === null || value === undefined) {
    return null;
  }
  const match = VERSION.exec(value.trim());
  if (match === null) {
    return null;
  }
  return {
    numbers: [Number(match[1]), Number(match[2]), match[3] === undefined ? 0 : Number(match[3])],
    pre: match[4] !== undefined,
  };
}

/** Negative when `a` is older than `b`, 0 when the same, positive when newer; null if unknown. */
export function compareVersions(
  a: string | null | undefined,
  b: string | null | undefined,
): number | null {
  const left = parseVersion(a);
  const right = parseVersion(b);
  if (left === null || right === null) {
    return null;
  }
  const [major, minor, patch] = left.numbers;
  const [otherMajor, otherMinor, otherPatch] = right.numbers;
  const difference =
    major !== otherMajor
      ? major - otherMajor
      : minor !== otherMinor
        ? minor - otherMinor
        : patch - otherPatch;
  if (difference !== 0) {
    return difference;
  }
  if (left.pre === right.pre) {
    return 0;
  }
  return left.pre ? -1 : 1;
}

/** True when the agent runs a version older than the server's (an upgrade is available). */
export function olderThanServer(
  agentVersion: string | null | undefined,
  serverVersion: string | null | undefined,
): boolean {
  const order = compareVersions(agentVersion, serverVersion);
  return order !== null && order < 0;
}

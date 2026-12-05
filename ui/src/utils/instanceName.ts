// SPDX-License-Identifier: Apache-2.0
//
// The distinguishing tail of an instance name (readability audit X-01, ADR-0010 C-283 (3)).
// Instances of one application usually share a long front and differ at the end: a Kubernetes pod
// `order-api-7d9f8c6b5-x2k4p` (and the default name `host:port`, docs/02 data table, so
// `order-api-7d9f8c6b5-x2k4p:8080`), `order-api-1`, an address `10.0.1.23:8080`. A plain end
// ellipsis keeps the shared front ("order-api…") and drops the only part that tells two instances
// apart. InstanceName splits the name into a head that may be cut and a tail that is always shown
// ("order-api-7d9…-x2k4p"); the full name stays the element's text, so the truncation peek shows
// it and copies it. A host name with dots (`app01.prod.example.com:8080`) differs at its start,
// so only the port is kept and the domain is cut instead.

/** Longest last segment that is kept whole (a pod suffix, a replica number, an octet). */
const MAX_TAIL_SEGMENT = 12;

const PORT = /:\d{1,5}$/;
const IPV4 = /^\d{1,3}(?:\.\d{1,3}){3}$/;

/**
 * A last segment that tells instances apart: a number or anything with a digit ("1", "03",
 * "x2k4p") or a five-character pod suffix ("hwnbq"). A word ("api", "auth") is part of the name.
 */
function isSuffix(segment: string): boolean {
  return /\d/.test(segment) || /^[a-z0-9]{5}$/.test(segment);
}

export interface InstanceNameParts {
  /** The front that may be cut with an ellipsis. */
  readonly head: string;
  /** The end that is always shown ('' when the name has none worth keeping). */
  readonly tail: string;
}

/**
 * Splits an instance name into the part that may be cut and the distinguishing tail.
 * `head + tail` is always the whole name.
 */
export function instanceNameParts(name: string): InstanceNameParts {
  const portMatch = PORT.exec(name);
  const port = portMatch === null ? '' : portMatch[0];
  const host = name.slice(0, name.length - port.length);
  if (host === '') {
    return { head: name, tail: '' };
  }
  let tailStart: number;
  if (IPV4.test(host)) {
    // Neighbouring addresses differ in the last octet: keep ".23" (and the port).
    tailStart = host.lastIndexOf('.');
  } else if (host.includes('.')) {
    // A DNS name differs at its first label; the shared domain is what gets cut.
    tailStart = host.length;
  } else {
    const separator = Math.max(
      host.lastIndexOf('-'),
      host.lastIndexOf('_'),
      host.lastIndexOf('@'),
      host.lastIndexOf('/'),
    );
    const segment = separator < 0 ? '' : host.slice(separator + 1);
    tailStart =
      separator > 0 && segment.length > 0 && segment.length <= MAX_TAIL_SEGMENT && isSuffix(segment)
        ? separator
        : host.length;
  }
  const tail = host.slice(tailStart) + port;
  const head = host.slice(0, tailStart);
  // Nothing to cut, or nothing to keep: the plain end ellipsis is the right display.
  if (head === '' || tail === '' || tail.length >= name.length) {
    return { head: name, tail: '' };
  }
  return { head, tail };
}

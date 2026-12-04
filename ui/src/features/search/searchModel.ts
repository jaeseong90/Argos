// SPDX-License-Identifier: Apache-2.0
//
// Order of the search results on screen (docs/15 §9.12, ADR-0010 C-271 round 3): grouped by type,
// the types in the order the server's answer first names them and the matches of a type in the
// server's order, so the best matches stay first inside each group.

/** The matches grouped by type (stable: types by first appearance, matches in answer order). */
export function groupByType<Match extends { readonly type: string }>(
  matches: readonly Match[],
): Match[] {
  const order = new Map<string, number>();
  for (const match of matches) {
    if (!order.has(match.type)) {
      order.set(match.type, order.size);
    }
  }
  return matches
    .map((match, index) => ({ match, index }))
    .sort(
      (a, b) =>
        (order.get(a.match.type) ?? 0) - (order.get(b.match.type) ?? 0) || a.index - b.index,
    )
    .map((entry) => entry.match);
}

/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.entity.api;

import io.argos.server.ingest.hash.Xxh3;

/**
 * Entity ids (ADR-0011 C-288): {@code xxh3_64(kind.key + ":" + identityKey)}, so every producer
 * gives the same entity the same id without a round trip (as the dictionary keys, DSN-02-10). In
 * the API an id is an unsigned decimal string (64 bits do not fit a JavaScript number).
 */
public final class EntityIds {
  private EntityIds() {}

  /** The id of an entity. */
  public static long of(EntityKind kind, String identityKey) {
    return Xxh3.hash64(kind.key() + ':' + identityKey);
  }

  /** The API form: unsigned decimal. */
  public static String format(long entityId) {
    return Long.toUnsignedString(entityId);
  }

  /** Parses the API form; IllegalArgumentException for anything else. */
  public static long parse(String text) {
    if (text == null || text.isEmpty() || text.length() > 20) {
      throw new IllegalArgumentException("entity id must be an unsigned decimal");
    }
    try {
      return Long.parseUnsignedLong(text);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("entity id must be an unsigned decimal", e);
    }
  }
}

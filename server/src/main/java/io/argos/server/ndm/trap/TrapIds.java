/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.UUID;

/**
 * Row ids of {@code ndm_trap}: UUIDv7 (RFC 9562) whose first 48 bits are the row time in
 * milliseconds, so that {@code GET /network/traps/{id}} reads one day partition and one time.
 */
public final class TrapIds {

  private static final SecureRandom RANDOM = new SecureRandom();

  private TrapIds() {}

  /** A new id for a row at {@code ts}. */
  public static UUID next(Instant ts) {
    long ms = ts.toEpochMilli() & 0xFFFF_FFFF_FFFFL;
    byte[] r = new byte[10];
    RANDOM.nextBytes(r);
    long hi = (ms << 16) | 0x7000L | ((r[0] & 0x0FL) << 8) | (r[1] & 0xFFL);
    long lo = 0x8000_0000_0000_0000L | ((r[2] & 0x3FL) << 56);
    for (int i = 3; i < 10; i++) {
      lo |= (r[i] & 0xFFL) << (8 * (9 - i));
    }
    return new UUID(hi, lo);
  }

  /** The milliseconds of a UUIDv7, or -1 for another version. */
  public static long millis(UUID id) {
    if (id.version() != 7) {
      return -1;
    }
    return id.getMostSignificantBits() >>> 16;
  }
}

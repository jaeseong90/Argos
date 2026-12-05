/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import io.argos.server.auth.Sensitive;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The per-address cap of personal alert e-mails (ADR-0010 C-284 (6)): at most {@link #MAX_PER_HOUR}
 * mails to one address in any hour (a sliding window). The addresses are kept only as SHA-256
 * hashes of their lower-case form; at most {@link #MAX_ADDRESSES} are tracked (the least recently
 * used is forgotten first). Thread-safe.
 */
final class AddressRateLimiter {

  /** Mails per address and hour at most. */
  static final int MAX_PER_HOUR = 60;

  /** Addresses tracked at most. */
  static final int MAX_ADDRESSES = 10_000;

  private static final long HOUR_MS = 3_600_000L;

  private final int max;
  private final Map<String, ArrayDeque<Long>> sends =
      new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, ArrayDeque<Long>> eldest) {
          return size() > MAX_ADDRESSES;
        }
      };

  AddressRateLimiter() {
    this(MAX_PER_HOUR);
  }

  AddressRateLimiter(int max) {
    this.max = max;
  }

  /**
   * Takes one mail of the address's hourly allowance.
   *
   * @return false when {@link #MAX_PER_HOUR} mails went to the address in the last hour (nothing is
   *     taken)
   */
  synchronized boolean tryAcquire(@Sensitive String address, long nowMs) {
    ArrayDeque<Long> times = sends.computeIfAbsent(key(address), k -> new ArrayDeque<>());
    while (!times.isEmpty() && times.peekFirst() <= nowMs - HOUR_MS) {
      times.pollFirst();
    }
    if (times.size() >= max) {
      return false;
    }
    times.addLast(nowMs);
    return true;
  }

  /** Addresses tracked now. */
  synchronized int tracked() {
    return sends.size();
  }

  private static String key(@Sensitive String address) {
    try {
      MessageDigest sha = MessageDigest.getInstance("SHA-256");
      byte[] d =
          sha.digest(address.strip().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(d);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is missing", e);
    }
  }
}

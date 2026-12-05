/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The per-address cap of personal alert e-mails (ADR-0010 C-284 (6)). */
@Tag("req:F-S27")
@Tag("req:SEC-96")
class AddressRateLimiterTest {

  private static final long HOUR = 3_600_000L;

  @Test
  @DisplayName(
      "T-SV-071e at most 60 mails per address in any hour (sliding), addresses compared ignoring"
          + " case and surrounding blanks, other addresses unaffected")
  void sixtyPerHour() {
    AddressRateLimiter limiter = new AddressRateLimiter();
    long t0 = 1_000_000L;
    for (int i = 0; i < AddressRateLimiter.MAX_PER_HOUR; i++) {
      assertThat(limiter.tryAcquire(i % 2 == 0 ? "ops@example.test" : " OPS@Example.TEST ", t0 + i))
          .as("mail " + (i + 1))
          .isTrue();
    }
    assertThat(limiter.tryAcquire("ops@example.test", t0 + 100)).as("61st").isFalse();
    assertThat(limiter.tryAcquire("dev@example.test", t0 + 100)).as("another address").isTrue();
    assertThat(limiter.tryAcquire("ops@example.test", t0 + HOUR - 1))
        .as("the first mail is still within the hour")
        .isFalse();
    assertThat(limiter.tryAcquire("ops@example.test", t0 + HOUR))
        .as("the first mail left the window")
        .isTrue();
    assertThat(limiter.tryAcquire("ops@example.test", t0 + HOUR))
        .as("one slot freed, one taken")
        .isFalse();
    assertThat(limiter.tracked()).isEqualTo(2);
  }

  @Test
  @DisplayName("T-SV-071e a refused mail takes nothing of the allowance")
  void refusedTakesNothing() {
    AddressRateLimiter limiter = new AddressRateLimiter(2);
    assertThat(limiter.tryAcquire("a@example.test", 0)).isTrue();
    assertThat(limiter.tryAcquire("a@example.test", 10)).isTrue();
    for (int i = 0; i < 5; i++) {
      assertThat(limiter.tryAcquire("a@example.test", 20 + i)).isFalse();
    }
    assertThat(limiter.tryAcquire("a@example.test", HOUR)).isTrue();
    assertThat(limiter.tryAcquire("a@example.test", HOUR + 10)).isTrue();
    assertThat(limiter.tryAcquire("a@example.test", HOUR + 11)).isFalse();
  }
}

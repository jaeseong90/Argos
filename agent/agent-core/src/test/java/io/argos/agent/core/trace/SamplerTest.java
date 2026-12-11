/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.trace;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.core.config.AgentConfig;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Sampler (10 §9.2 step 3, DSN-10-08): error, slow per service, then normal rate. */
@Tag("req:DSN-10-08")
class SamplerTest {
  private static final long MS = TimeUnit.MILLISECONDS.toNanos(1);

  private static Sampler.RandomSource fixed(final double value) {
    return new Sampler.RandomSource() {
      @Override
      public double nextDouble() {
        return value;
      }
    };
  }

  @Test
  @DisplayName("error first, then elapsed >= slow threshold of the service, then random < rate")
  void decisions() {
    Map<String, Integer> services = new HashMap<String, Integer>();
    services.put("GET /fast-limit", 50);
    Sampler sampler = new Sampler(1000, services, 0.1, fixed(0.5));
    assertThat(sampler.decide(true, 0, "GET /x")).isEqualTo(Sampler.ERROR);
    assertThat(sampler.decide(false, 1000 * MS, "GET /x")).isEqualTo(Sampler.SLOW);
    assertThat(sampler.decide(false, 999 * MS, "GET /x")).isEqualTo(Sampler.NONE);
    assertThat(sampler.decide(false, 50 * MS, "GET /fast-limit")).isEqualTo(Sampler.SLOW);
    assertThat(sampler.decide(false, 49 * MS, "GET /fast-limit")).isEqualTo(Sampler.NONE);
    assertThat(sampler.decide(false, 999 * MS, null)).isEqualTo(Sampler.NONE);
    assertThat(sampler.slowThresholdNanos("GET /fast-limit")).isEqualTo(50 * MS);
    assertThat(sampler.slowThresholdNanos("unknown")).isEqualTo(1000 * MS);

    Sampler lucky = new Sampler(1000, services, 0.1, fixed(0.0999));
    assertThat(lucky.decide(false, 1, "GET /x")).isEqualTo(Sampler.RANDOM);
    Sampler never = new Sampler(1000, null, 0.0, fixed(0.0));
    assertThat(never.decide(false, 1, "GET /x")).isEqualTo(Sampler.NONE);
    Sampler always = new Sampler(1000, null, 1.0, fixed(0.9999));
    assertThat(always.decide(false, 1, "GET /x")).isEqualTo(Sampler.RANDOM);
    assertThat(new Sampler(1000, null, Double.NaN).normalRate()).isZero();
    assertThat(new Sampler(1000, null, 7).normalRate()).isEqualTo(1.0);
  }

  @Test
  @Tag("req:C-330")
  @DisplayName(
      "T-AG-136a defaults: 1,000 ms, normal rate 1.0 and at most 50 normal profiles a second"
          + " (ADR-0011 C-330); the configuration's per-service map is copied, capped")
  void configuration() {
    Sampler defaults = Sampler.defaults();
    assertThat(defaults.slowThresholdNanos("any")).isEqualTo(1000 * MS);
    assertThat(defaults.normalRate()).isEqualTo(1.0);
    assertThat(defaults.normalMaxPerSecond()).isEqualTo(50);
    Sampler configured = Sampler.of(AgentConfig.of(Collections.<String, String>emptyMap()));
    assertThat(configured.slowThresholdNanos("any")).isEqualTo(1000 * MS);
    assertThat(configured.normalRate()).isEqualTo(1.0);
    assertThat(configured.normalMaxPerSecond()).isEqualTo(50);
    Map<String, String> values = new HashMap<String, String>();
    values.put("sampling.profile.normal-rate", "0.25");
    values.put("sampling.profile.normal-max-per-second", "0");
    Sampler set = Sampler.of(AgentConfig.of(values));
    assertThat(set.normalRate()).isEqualTo(0.25);
    assertThat(set.normalMaxPerSecond()).isZero();
    Map<String, Integer> many = new HashMap<String, Integer>();
    for (int i = 0; i < Sampler.MAX_SERVICES + 50; i++) {
      many.put("GET /" + i, 5);
    }
    Sampler capped = new Sampler(1000, many, 0.1);
    int own = 0;
    for (int i = 0; i < Sampler.MAX_SERVICES + 50; i++) {
      if (capped.slowThresholdNanos("GET /" + i) == 5 * MS) {
        own++;
      }
    }
    assertThat(own).isEqualTo(Sampler.MAX_SERVICES);
    // Statistically: about 10 % of normal transactions with the thread-local random source.
    Sampler tenth = new Sampler(1000, null, 0.1);
    int captured = 0;
    for (int i = 0; i < 20_000; i++) {
      if (tenth.decide(false, 1, "GET /n") == Sampler.RANDOM) {
        captured++;
      }
    }
    assertThat(captured).isBetween(1_600, 2_400);
    // The defaults keep every normal transaction of a second up to the cap.
    long second = 1_765_400_000_000L;
    int kept = 0;
    for (int i = 0; i < 200; i++) {
      if (defaults.decide(false, 1, "GET /n", second + i) == Sampler.RANDOM) {
        kept++;
      }
    }
    assertThat(kept).isEqualTo(Sampler.DEFAULT_NORMAL_MAX_PER_SECOND);
  }

  @Test
  @Tag("req:C-330")
  @DisplayName(
      "T-AG-135a normal-max-per-second: once the cap of the wall-clock second is reached further"
          + " normal transactions of that second are NONE; the next second starts anew; slow and"
          + " error ones bypass the cap and do not count against it")
  void perSecondCap() {
    Sampler sampler = new Sampler(1000, null, 1.0, 3, fixed(0.5));
    long t = 1_765_400_000_000L; // a full second
    assertThat(sampler.normalMaxPerSecond()).isEqualTo(3);
    assertThat(sampler.decide(false, 1, "GET /a", t)).isEqualTo(Sampler.RANDOM);
    // Error and slow transactions in between: always captured, not counted.
    assertThat(sampler.decide(true, 1, "GET /a", t + 1)).isEqualTo(Sampler.ERROR);
    assertThat(sampler.decide(false, 1000 * MS, "GET /a", t + 2)).isEqualTo(Sampler.SLOW);
    assertThat(sampler.decide(false, 1, "GET /a", t + 3)).isEqualTo(Sampler.RANDOM);
    assertThat(sampler.decide(false, 1, "GET /a", t + 999)).isEqualTo(Sampler.RANDOM);
    assertThat(sampler.decide(false, 1, "GET /a", t + 999))
        .as("4th normal")
        .isEqualTo(Sampler.NONE);
    assertThat(sampler.decide(false, 1, "GET /b", t + 999)).isEqualTo(Sampler.NONE);
    assertThat(sampler.decide(true, 1, "GET /a", t + 999))
        .as("cap reached")
        .isEqualTo(Sampler.ERROR);
    assertThat(sampler.decide(false, 5000 * MS, "GET /a", t + 999)).isEqualTo(Sampler.SLOW);
    // The next second resets the count.
    assertThat(sampler.decide(false, 1, "GET /a", t + 1_000)).isEqualTo(Sampler.RANDOM);
    assertThat(sampler.decide(false, 1, "GET /a", t + 1_500)).isEqualTo(Sampler.RANDOM);
    assertThat(sampler.decide(false, 1, "GET /a", t + 1_999)).isEqualTo(Sampler.RANDOM);
    assertThat(sampler.decide(false, 1, "GET /a", t + 1_999)).isEqualTo(Sampler.NONE);
    // A wall clock stepped back starts the count of that second anew (never blocks).
    assertThat(sampler.decide(false, 1, "GET /a", t - 5_000)).isEqualTo(Sampler.RANDOM);
    // The rate still applies first: a roll above the rate is NONE and is not counted.
    Sampler half = new Sampler(1000, null, 0.4, 1, fixed(0.5));
    assertThat(half.decide(false, 1, "GET /a", t)).isEqualTo(Sampler.NONE);
    Sampler lucky = new Sampler(1000, null, 0.6, 1, fixed(0.5));
    assertThat(lucky.decide(false, 1, "GET /a", t)).isEqualTo(Sampler.RANDOM);
    assertThat(lucky.decide(false, 1, "GET /a", t)).isEqualTo(Sampler.NONE);
  }

  @Test
  @Tag("req:C-330")
  @DisplayName(
      "T-AG-135b normal-max-per-second 0 is no cap; a throttle or overhead cap of the rate keeps"
          + " the count of the second (withMaxNormalRate shares it)")
  void noCapAndDerivedSamplers() {
    Sampler unlimited = new Sampler(1000, null, 1.0, 0, fixed(0.5));
    long t = 1_765_400_000_000L;
    for (int i = 0; i < 10_000; i++) {
      assertThat(unlimited.decide(false, 1, "GET /a", t)).isEqualTo(Sampler.RANDOM);
    }
    assertThat(unlimited.normalMaxPerSecond()).isZero();
    assertThat(new Sampler(1000, null, 1.0, -4, null).normalMaxPerSecond()).isZero();

    Sampler base = new Sampler(1000, null, 1.0, 2, fixed(0.1));
    assertThat(base.decide(false, 1, "GET /a", t)).isEqualTo(Sampler.RANDOM);
    Sampler halved = base.withMaxNormalRate(0.5);
    assertThat(halved.normalRate()).isEqualTo(0.5);
    assertThat(halved.normalMaxPerSecond()).isEqualTo(2);
    assertThat(halved.decide(false, 1, "GET /a", t)).isEqualTo(Sampler.RANDOM);
    assertThat(halved.decide(false, 1, "GET /a", t)).as("shared count").isEqualTo(Sampler.NONE);
    assertThat(base.decide(false, 1, "GET /a", t)).isEqualTo(Sampler.NONE);
  }

  @Test
  @Tag("req:C-330")
  @DisplayName(
      "T-AG-135c the cap holds under concurrent ends: 8 threads, 4,000 normal ends in one second,"
          + " exactly normal-max-per-second captured")
  void capUnderContention() throws Exception {
    final Sampler sampler = new Sampler(1000, null, 1.0, 50, fixed(0.0));
    final long t = 1_765_400_000_000L;
    final java.util.concurrent.atomic.AtomicInteger captured =
        new java.util.concurrent.atomic.AtomicInteger();
    final java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
    Thread[] threads = new Thread[8];
    for (int i = 0; i < threads.length; i++) {
      threads[i] =
          new Thread(
              () -> {
                try {
                  start.await();
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  return;
                }
                for (int n = 0; n < 500; n++) {
                  if (sampler.decide(false, 1, "GET /c", t + (n % 1000)) == Sampler.RANDOM) {
                    captured.incrementAndGet();
                  }
                }
              });
      threads[i].start();
    }
    start.countDown();
    for (Thread thread : threads) {
      thread.join(10_000);
    }
    assertThat(captured.get()).isEqualTo(50);
  }
}

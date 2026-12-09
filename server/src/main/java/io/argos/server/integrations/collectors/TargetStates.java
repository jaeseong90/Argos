/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * The per-target state of a collector (previous counters, budgets, cached probes). Items are
 * singletons shared by every target of the runner; the runner runs one cycle per target at a time,
 * so a state is used by one worker at a time (its methods still synchronize for visibility). States
 * of targets not seen for {@link #IDLE} are dropped, and there are at most {@code max} of them (the
 * runner has at most 200 targets).
 *
 * @param <S> the state of one target
 */
public final class TargetStates<S> {

  /** A state not used for this long is dropped (a removed target). */
  public static final Duration IDLE = Duration.ofHours(3);

  private final Map<UUID, Holder<S>> states = new ConcurrentHashMap<>();
  private final Supplier<S> factory;
  private final int max;

  /**
   * States made by {@code factory}.
   *
   * @param max most states kept (the least recently used ones go first)
   */
  public TargetStates(Supplier<S> factory, int max) {
    this.factory = Objects.requireNonNull(factory, "factory");
    if (max < 1) {
      throw new IllegalArgumentException("max must be positive");
    }
    this.max = max;
  }

  /** The state of a target, made on first use. */
  public S get(UUID target, Instant now) {
    Holder<S> h = states.computeIfAbsent(target, id -> new Holder<>(factory.get(), now));
    h.usedAt = now;
    if (states.size() > max) {
      evict(now);
    }
    return h.state;
  }

  /** Drops the state of a target (removed, or its server changed). */
  public void remove(UUID target) {
    states.remove(target);
  }

  /** How many states are kept (tests). */
  public int size() {
    return states.size();
  }

  private void evict(Instant now) {
    states.entrySet().removeIf(e -> e.getValue().usedAt.plus(IDLE).isBefore(now));
    while (states.size() > max) {
      UUID oldest = null;
      Instant at = Instant.MAX;
      for (Map.Entry<UUID, Holder<S>> e : states.entrySet()) {
        if (e.getValue().usedAt.isBefore(at)) {
          at = e.getValue().usedAt;
          oldest = e.getKey();
        }
      }
      if (oldest == null) {
        return;
      }
      states.remove(oldest);
    }
  }

  private static final class Holder<S> {
    final S state;
    volatile Instant usedAt;

    Holder(S state, Instant usedAt) {
      this.state = state;
      this.usedAt = usedAt;
    }
  }
}

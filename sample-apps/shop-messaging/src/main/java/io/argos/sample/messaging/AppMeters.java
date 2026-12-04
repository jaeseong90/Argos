/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.sample.messaging;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Component;

/**
 * Application meters on the app's {@code MeterRegistry} (ADR-0010 C-279 A (4)): a counter with a
 * tag, a gauge, a timer and a distribution summary, plus a counter whose tag key names personal
 * data ({@code user.email}; the agent drops that tag) and one with a tag value of 100 characters
 * (cut at 64). {@link #record} moves them.
 */
@Component
public class AppMeters {
  private final AtomicInteger queueDepth = new AtomicInteger();
  private final Counter created;
  private final Counter logins;
  private final Counter labelled;
  private final Timer checkout;
  private final DistributionSummary amount;

  public AppMeters(MeterRegistry registry) {
    created = Counter.builder("shop.orders.created").tag("region", "kr").register(registry);
    Gauge.builder("shop.queue.depth", queueDepth, AtomicInteger::get).register(registry);
    checkout = Timer.builder("shop.checkout").tag("outcome", "ok").register(registry);
    amount = DistributionSummary.builder("shop.order.amount").register(registry);
    logins =
        Counter.builder("shop.logins")
            .tag("user.email", "seed@example.com")
            .tag("channel", "web")
            .register(registry);
    labelled = Counter.builder("shop.labelled").tag("note", "n".repeat(100)).register(registry);
  }

  /** One order of {@code amountValue} taking {@code millis}, queue depth {@code depth}. */
  public void record(double amountValue, long millis, int depth) {
    created.increment();
    logins.increment();
    labelled.increment();
    checkout.record(Duration.ofMillis(millis));
    amount.record(amountValue);
    queueDepth.set(depth);
  }
}

/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.micrometer;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.micrometer.MeterFixtures;
import io.argos.agent.bootstrap.ModuleHealth;
import io.argos.agent.core.metric.MetricRegistry;
import io.argos.agent.core.metric.MicrometerRegistry;
import io.argos.proto.v1.MetricBatch;
import io.argos.proto.v1.MetricSeries;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * T-AG-081i (unit part, ADR-0010 C-279 A (4)): real Micrometer registries (1.9.17 in {@code test},
 * 1.17.2 in {@code testModern}) register themselves through the constructor advice; the core reads
 * their meters as {@code app_} series.
 */
@Tag("req:F-A16")
@Timeout(60)
class MicrometerAdviceTest extends MicrometerTestSupport {

  private static List<String> names(MicrometerRegistry meters) {
    MetricRegistry out = new MetricRegistry(500);
    meters.collect(out, 200);
    MetricBatch batch = out.drain(5_000L);
    List<String> names = new ArrayList<String>();
    for (MetricSeries s : batch.getSeriesList()) {
      if (s.getName().startsWith(MicrometerRegistry.PREFIX)) {
        names.add(s.getName());
      }
    }
    return names;
  }

  @Test
  @DisplayName(
      "T-AG-081i: a new MeterRegistry registers itself at construction; its meters become app_"
          + " series (counter, gauge, timer count/sum/max, summary count/sum/max), jvm.* skipped")
  void registryRegistersItself() {
    Object registry = MeterFixtures.simpleWithMeters();
    try {
      MicrometerRegistry meters = tracer.meterRegistries();
      assertThat(meters.size()).isEqualTo(1);
      assertThat(names(meters))
          .containsExactlyInAnyOrder(
              "app_orders_created_total{region=\"kr\"}",
              "app_orders_queue_depth",
              "app_orders_checkout_seconds_count",
              "app_orders_checkout_seconds_sum",
              "app_orders_checkout_seconds_max",
              "app_orders_amount_count",
              "app_orders_amount_sum",
              "app_orders_amount_max");
      assertThat(meters.getterErrorsTotal()).isZero();
    } finally {
      MeterFixtures.close(registry);
    }
  }

  @Test
  @DisplayName(
      "T-AG-081i: a composite registry is not registered; a disabled module registers nothing")
  void compositeAndDisabled() {
    Object child = MeterFixtures.simpleWithMeters();
    Object composite = MeterFixtures.composite(child);
    assertThat(tracer.meterRegistries().size()).as("the child only").isEqualTo(1);

    control().setModuleState(MicrometerModule.MODULE_ID, ModuleHealth.DISABLED_BY_REMOTE);
    Object ignored = MeterFixtures.simpleWithMeters();
    assertThat(tracer.meterRegistries().size()).isEqualTo(1);
    control().setModuleState(MicrometerModule.MODULE_ID, ModuleHealth.ENABLED);
    MeterFixtures.close(ignored);
    MeterFixtures.close(composite);
    MeterFixtures.close(child);
  }
}

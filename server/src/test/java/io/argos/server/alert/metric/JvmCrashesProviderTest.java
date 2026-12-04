/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.metric;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.alert.rule.RuleSpec;
import io.argos.server.alert.rule.RuleSpec.TargetType;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The alert metric {@code jvm_crashes} (ADR-0010 C-282 (2)). */
@Tag("req:F-A38")
@Tag("req:F-S24")
class JvmCrashesProviderTest {

  private record Call(int appId, Integer instanceId, Instant from, Instant to) {}

  private static MetricRequest request(TargetType type, String target, long nowMs) {
    return new MetricRequest(
        AlertMetric.JVM_CRASHES,
        5,
        RuleSpec.Kind.HTTP,
        type,
        target,
        Duration.ofMinutes(10),
        nowMs,
        Set.of());
  }

  @Test
  @DisplayName(
      "T-SV-068f jvm_crashes counts the reports of the window (application or one instance), 0 is"
          + " a value, a failure is no data, results are reused for 10 s")
  void counts() {
    List<Call> calls = new ArrayList<>();
    JvmCrashesProvider provider =
        new JvmCrashesProvider(
            (app, instance, from, to) -> {
              calls.add(new Call(app, instance, from, to));
              return instance == null ? 2 : 0;
            });
    MetricValue app = provider.read(request(TargetType.APP, null, 600_000));
    assertThat(app.present()).isTrue();
    assertThat(app.value()).isEqualTo(2.0);
    assertThat(calls.get(0).from()).isEqualTo(Instant.ofEpochMilli(0));
    assertThat(calls.get(0).to()).isEqualTo(Instant.ofEpochMilli(600_000));
    MetricValue instance = provider.read(request(TargetType.INSTANCE, "9", 600_000));
    assertThat(instance.value()).isZero();
    assertThat(calls.get(1).instanceId()).isEqualTo(9);
    provider.read(request(TargetType.APP, null, 605_000));
    assertThat(calls).as("cached for 10 s").hasSize(2);
    provider.read(request(TargetType.APP, null, 611_000));
    assertThat(calls).hasSize(3);

    JvmCrashesProvider failing =
        new JvmCrashesProvider(
            (a, i, f, t) -> {
              throw new IllegalStateException("database down");
            });
    assertThat(failing.read(request(TargetType.APP, null, 1)).present()).isFalse();
    assertThat(AlertMetric.of("jvm_crashes")).isEqualTo(AlertMetric.JVM_CRASHES);
    assertThat(AlertMetric.JVM_CRASHES.source()).isEqualTo(AlertMetric.Source.CRASH);
  }
}

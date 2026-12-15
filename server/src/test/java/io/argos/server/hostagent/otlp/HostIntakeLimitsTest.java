/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.otlp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The per-token and per-report limits of the host agent's OTLP intake (ADR-0011 C-339 (3)) and its
 * {@code os} tag (C-341 (5)).
 */
@Tag("req:C-339")
class HostIntakeLimitsTest {

  private static final Instant T0 = Instant.parse("2026-12-14T00:00:00Z");

  private static MetricPoint p(String name, Map<String, String> labels) {
    return new MetricPoint(1, name, labels, MetricKind.GAUGE, "percent", T0, 1);
  }

  @Test
  @DisplayName(
      "T-SV-710: a token's data point budget holds a minute of points-per-second, refills at that"
          + " rate, and is per token")
  void tokenPointBudget() {
    TokenPointBudget budget = new TokenPointBudget(100);
    UUID a = UUID.randomUUID();
    UUID b = UUID.randomUUID();
    long t = T0.toEpochMilli();
    assertThat(budget.take(a, 6_000, t)).isTrue();
    assertThat(budget.take(a, 1, t)).isFalse();
    assertThat(budget.take(b, 6_000, t)).isTrue();
    // 10 s later: 1,000 points back
    assertThat(budget.take(a, 1_001, t + 10_000)).isFalse();
    assertThat(budget.take(a, 1_000, t + 10_000)).isTrue();
    // never more than a minute's worth, however long the token was silent
    assertThat(budget.take(a, 6_001, t + 3_600_000)).isFalse();
    assertThat(budget.take(a, 6_000, t + 3_600_000)).isTrue();
    // a clock that goes back refills nothing
    assertThat(budget.take(a, 1, t)).isFalse();
    assertThatThrownBy(() -> new TokenPointBudget(0)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  @DisplayName(
      "T-SV-711: a report's points with a label value over 128 characters are dropped, and those"
          + " beyond the first 64 file systems, disks or network interfaces; counted apart")
  void labelLimits() {
    List<MetricPoint> points = new ArrayList<>();
    points.add(p("host_cpu_utilization", Map.of()));
    points.add(p("host_filesystem_utilization", Map.of("mountpoint", "/" + "a".repeat(128))));
    points.add(p("host_filesystem_utilization", Map.of("mountpoint", "/" + "b".repeat(127))));
    for (int i = 0; i < 70; i++) {
      points.add(p("host_network_receive_bytes", Map.of("net_interface", "veth" + i)));
      // the same interface again is not a new value
      points.add(p("host_network_transmit_bytes", Map.of("net_interface", "veth" + i)));
    }
    for (int i = 0; i < 64; i++) {
      points.add(p("host_disk_read_bytes", Map.of("disk_device", "sd" + i)));
    }
    HostIntake.Filtered f = HostIntake.filter(points);
    assertThat(f.tooLong()).isEqualTo(1);
    assertThat(f.tooMany()).isEqualTo(12);
    assertThat(f.kept()).hasSize(points.size() - 13);
    assertThat(f.kept())
        .filteredOn(x -> x.labels().containsKey("net_interface"))
        .extracting(x -> x.labels().get("net_interface"))
        .doesNotContain("veth64", "veth69")
        .contains("veth0", "veth63");
    assertThat(f.kept()).filteredOn(x -> x.labels().containsKey("disk_device")).hasSize(64);
    assertThat(HostIntake.MAX_LABEL_CHARS).isEqualTo(128);
    assertThat(HostIntake.MAX_LABEL_VALUES).isEqualTo(64);
  }

  @Test
  @DisplayName(
      "T-SV-714: the os tag is the distribution's name and version: the collector's"
          + " '<PRETTY_NAME> (<uname -a>)' loses the uname and the code name, a bare uname gives"
          + " the kernel name and release (never the host name), and os.type is the fallback")
  void osName() {
    assertThat(
            HostIntake.osName(
                "Rocky Linux 9.4 (Blue Onyx) (Linux web-1 5.14.0-427.13.1.el9_4.x86_64 #1 SMP"
                    + " PREEMPT_DYNAMIC Wed May 1 19:11:28 UTC 2024 x86_64)",
                "linux"))
        .isEqualTo("Rocky Linux 9.4");
    assertThat(
            HostIntake.osName(
                "Ubuntu 22.04.4 LTS (Linux db-2 6.5.0-1018-aws #18~22.04.1-Ubuntu SMP Fri Apr 5"
                    + " 17:44:33 UTC 2024 x86_64)",
                "linux"))
        .isEqualTo("Ubuntu 22.04.4 LTS");
    assertThat(
            HostIntake.osName(
                "Amazon Linux 2023.4.20240401 (Linux ip-10-0-1-2 6.1.82-99.168.amzn2023.x86_64 #1"
                    + " SMP PREEMPT_DYNAMIC Thu Mar 21 2024 x86_64)",
                "linux"))
        .isEqualTo("Amazon Linux 2023.4.20240401");
    assertThat(
            HostIntake.osName(
                "Linux secret-host 5.14.0-427.el9.x86_64 #1 SMP PREEMPT_DYNAMIC Wed May 1 2024"
                    + " x86_64",
                "linux"))
        .isEqualTo("Linux 5.14.0-427.el9.x86_64")
        .doesNotContain("secret-host");
    assertThat(HostIntake.osName("Debian GNU/Linux 12 (bookworm)", "linux"))
        .isEqualTo("Debian GNU/Linux 12");
    assertThat(HostIntake.osName(null, "linux")).isEqualTo("linux");
    assertThat(HostIntake.osName("  ", null)).isNull();
    assertThat(HostIntake.osName("x".repeat(300), null)).hasSize(128);
  }
}

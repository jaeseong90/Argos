/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.report;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.report.ReportFormat.Change;
import io.argos.server.report.ReportFormat.Good;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-061b: the change rules of 15 §13.1 in the report messages (ADR-0010 C-275 (2)): rounding to
 * the shown precision before the sign and the arrow, percentage points for ratios, ×N from ten
 * times, few samples without an arrow, the dash without a comparison.
 */
@Tag("req:F-S12")
class ReportFormatTest {

  private static final long[] MANY = {1_000, 900};

  @Test
  @DisplayName("T-SV-061b values: no space before the unit, grouping, the dash for none")
  void values() {
    assertThat(ReportFormat.count(1_234_567)).isEqualTo("1,234,567");
    assertThat(ReportFormat.duration(0.42)).isEqualTo("0.42ms");
    assertThat(ReportFormat.duration(5.34)).isEqualTo("5.3ms");
    assertThat(ReportFormat.duration(850.0)).isEqualTo("850ms");
    assertThat(ReportFormat.duration(999.6)).isEqualTo("1.00s");
    assertThat(ReportFormat.duration(2_374.0)).isEqualTo("2.37s");
    assertThat(ReportFormat.duration(12_345.0)).isEqualTo("12.3s");
    assertThat(ReportFormat.duration(192_000.0)).isEqualTo("3m 12s");
    assertThat(ReportFormat.duration(7_500_000.0)).isEqualTo("2h 5m");
    assertThat(ReportFormat.minutes(90.0)).isEqualTo("1h 30m");
    assertThat(ReportFormat.percent(0.0123)).isEqualTo("1.23%");
    assertThat(ReportFormat.percent(0.456)).isEqualTo("45.6%");
    assertThat(ReportFormat.percent(0.0)).isEqualTo("0%");
    assertThat(ReportFormat.apdex(0.9412)).isEqualTo("0.94");
    assertThat(ReportFormat.duration(null)).isEqualTo("—");
    assertThat(ReportFormat.percent(null)).isEqualTo("—");
  }

  @Test
  @DisplayName(
      "T-SV-061b a change is rounded before its sign and arrow: +0.04% is shown as 0% and neutral")
  void roundingBeforeSign() {
    Change tiny = ReportFormat.relative(1000.4, 1000.0, Good.DOWN, MANY);
    assertThat(tiny.text()).isEqualTo("0%");
    assertThat(tiny.arrow()).isEmpty();
    assertThat(tiny.tone()).isEqualTo("neutral");

    Change up = ReportFormat.relative(112.0, 100.0, Good.DOWN, MANY);
    assertThat(up.text()).isEqualTo("+12%");
    assertThat(up.arrow()).isEqualTo("▲");
    assertThat(up.tone()).isEqualTo("bad");

    Change down = ReportFormat.relative(95.0, 100.0, Good.DOWN, MANY);
    assertThat(down.text()).isEqualTo("−5%");
    assertThat(ReportFormat.relative(95.5, 100.0, Good.DOWN, MANY).text()).isEqualTo("−4.5%");
    assertThat(down.arrow()).isEqualTo("▼");
    assertThat(down.tone()).isEqualTo("good");

    Change requests = ReportFormat.relative(150.0, 100.0, Good.NEUTRAL, null);
    assertThat(requests.compact()).isEqualTo("▲ +50%");
    assertThat(requests.tone()).isEqualTo("neutral");
  }

  @Test
  @DisplayName("T-SV-061b ten times or more is ×N")
  void multiple() {
    assertThat(ReportFormat.relative(1_130.0, 100.0, Good.DOWN, MANY).text()).isEqualTo("×11");
    assertThat(ReportFormat.relative(999.0, 100.0, Good.DOWN, MANY).text()).isEqualTo("+899%");
  }

  @Test
  @DisplayName("T-SV-061b ratios change in percentage points; 0.00004 rounds to 0pp (neutral)")
  void points() {
    Change rise = ReportFormat.points(0.0123, 0.0109, Good.DOWN, MANY);
    assertThat(rise.text()).isEqualTo("+0.14pp");
    assertThat(rise.tone()).isEqualTo("bad");
    Change none = ReportFormat.points(0.01004, 0.01, Good.DOWN, MANY);
    assertThat(none.text()).isEqualTo("0pp");
    assertThat(none.arrow()).isEmpty();
    assertThat(ReportFormat.points(0.01, 0.011, Good.DOWN, MANY).text()).isEqualTo("−0.10pp");
  }

  @Test
  @DisplayName(
      "T-SV-061b fewer than 30 requests in either period: the change is muted, no arrow; no"
          + " previous value: the dash")
  void smallSampleAndMissing() {
    Change few = ReportFormat.relative(300.0, 100.0, Good.DOWN, new long[] {29, 500});
    assertThat(few.arrow()).isEmpty();
    assertThat(few.tone()).isEqualTo("muted");
    assertThat(few.text()).isEqualTo("+200%");
    assertThat(ReportFormat.relative(5.0, null, Good.DOWN, MANY).text()).isEqualTo("—");
    assertThat(ReportFormat.relative(5.0, 0.0, Good.DOWN, MANY).text()).isEqualTo("—");
    assertThat(ReportFormat.points(null, 0.1, Good.DOWN, MANY).text()).isEqualTo("—");
  }
}

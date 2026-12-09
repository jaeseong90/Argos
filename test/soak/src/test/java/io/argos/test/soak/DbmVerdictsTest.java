/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.test.soak;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.test.soak.DbmVerdicts.ServerSample;
import io.argos.test.soak.DbmVerdicts.TargetSample;
import io.argos.test.soak.SoakVerdicts.Criterion;
import io.argos.test.soak.SoakVerdicts.Verdict;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("req:C-306")
class DbmVerdictsTest {

  @Test
  @DisplayName(
      "T-SOAK-002e options: --dbm takes postgres (postgresql) and mysql once each, none or empty"
          + " for no target, refuses another engine and mysql without --dbm-driver-dir; the DBM"
          + " verdicts are valid from 24 hours on the dedicated machine, whatever the load")
  void options() {
    SoakOptions none = SoakOptions.parse("--machine-profile=dev-laptop");
    assertThat(none.dbm()).isEmpty();
    SoakOptions both =
        SoakOptions.parse(
            "--machine-profile=argos-bench-app",
            "--duration=24h",
            "--tps=100",
            "--dbm=postgresql, MySQL,postgres",
            "--dbm-driver-dir=build/it-drivers/mysql");
    assertThat(both.dbm()).containsExactly("postgres", "mysql");
    assertThat(both.dbmInvalidReason()).isEmpty();
    assertThat(both.invalidReason()).isPresent();
    assertThat(SoakOptions.parse("--dbm=none").dbm()).isEmpty();
    assertThatThrownBy(() -> SoakOptions.parse("--dbm=oracle"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("unknown engine oracle");
    assertThatThrownBy(() -> SoakOptions.parse("--dbm=mysql"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("--dbm-driver-dir");
    SoakOptions laptop =
        SoakOptions.parse("--machine-profile=dev-laptop", "--duration=15m", "--dbm=postgres");
    assertThat(laptop.dbmInvalidReason().orElseThrow())
        .contains("duration 15m < 24h")
        .contains("'dev-laptop' is not a dedicated");
  }

  @Test
  @DisplayName(
      "T-SOAK-002e verdicts of a valid run: chain PASS per target, sessions within the account"
          + " limit and flat PASS, server DBM heap flat PASS, monitoring time 0.5 % PASS; the"
          + " interval after a statistics reset is left out")
  void validRun() {
    DbmVerdicts.Results r = results("postgres", "mysql");
    for (int i = 0; i <= 12; i++) {
      double s = i * 600.0;
      // 3 s of monitoring statement time per 600 s = 0.5 %; a reset at point 6.
      double monitor = i < 6 ? i * 3_000.0 : (i - 6) * 3_000.0;
      r.add(new TargetSample(s, "postgres", 1, monitor, i * 60_000_000L));
      r.add(new TargetSample(s, "mysql", i % 2 == 0 ? 1 : 2, i * 3_000.0, -1));
      r.add(new ServerSample(s, 200_000, 100_000));
    }
    List<Criterion> c = DbmVerdicts.evaluate(r, null);
    assertThat(c).extracting(Criterion::verdict).containsOnly(Verdict.PASS);
    assertThat(c)
        .extracting(Criterion::id)
        .containsExactly(
            "T-SOAK-002a",
            "T-SOAK-002a",
            "T-SOAK-002b",
            "T-SOAK-002b",
            "T-SOAK-002c",
            "T-SOAK-002d",
            "T-SOAK-002d");
    Criterion pg = c.get(5);
    assertThat(pg.measured()).startsWith("0.500 %").contains("1 reset").contains("container");
    assertThat(c.get(6).measured()).contains("container CPU not read");
    DbmVerdicts.Share share = DbmVerdicts.share(r.targets("postgres"));
    assertThat(share.intervals()).isEqualTo(11);
    assertThat(share.skipped()).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "T-SOAK-002e leaks fail a valid run: monitoring sessions growing to the account limit,"
          + " the server's DBM classes growing 200 KB/h, monitoring time 2 %; a target that never"
          + " collected or stored fails its chain row in any run")
  void leaks() {
    DbmVerdicts.Results r = results("postgres");
    for (int i = 0; i <= 12; i++) {
      double s = i * 3600.0;
      r.add(new TargetSample(s, "postgres", Math.min(5, 1 + i / 3), i * 72_000.0, -1));
      r.add(new ServerSample(s, 100_000 + i * 150_000L, 50_000 + i * 50_000L));
    }
    List<Criterion> c = DbmVerdicts.evaluate(r, null);
    assertThat(c.get(0).verdict()).isEqualTo(Verdict.PASS);
    assertThat(c.get(1).verdict()).isEqualTo(Verdict.FAIL);
    assertThat(c.get(1).measured()).contains("first third max 2").contains("last third max 5");
    assertThat(c.get(2).verdict()).isEqualTo(Verdict.FAIL);
    assertThat(c.get(2).measured()).startsWith("+195.3 KB/h");
    assertThat(c.get(3).verdict()).isEqualTo(Verdict.FAIL);
    assertThat(c.get(3).measured()).startsWith("2.000 %");

    DbmVerdicts.Results broken = new DbmVerdicts.Results(List.of("mysql"));
    broken.facts.get("mysql").error = "registration failed: IllegalStateException";
    List<Criterion> b = DbmVerdicts.evaluate(broken, "duration 15m < 24h");
    assertThat(b.get(0).verdict()).isEqualTo(Verdict.FAIL);
    assertThat(b.get(0).invariant()).isTrue();
    assertThat(b.get(0).measured()).contains("not collecting").contains("registration failed");
    // Without points the resource rows are INVALID "not measured", never PASS.
    assertThat(b.subList(1, b.size()))
        .allSatisfy(x -> assertThat(x.verdict()).isEqualTo(Verdict.INVALID));
  }

  @Test
  @DisplayName(
      "T-SOAK-002e a short run reports the measured values INVALID with their side of the limit;"
          + " the report section names the method, its limits and no password")
  void shortRun() {
    DbmVerdicts.Results r = results("postgres");
    for (int i = 0; i <= 6; i++) {
      r.add(new TargetSample(i * 15.0, "postgres", 1, i * 30.0, i * 1_000_000L));
      r.add(new ServerSample(i * 60.0, 1000, 1000));
    }
    String reason = "duration 15m < 24h; machine profile 'dev-laptop' is not a dedicated";
    List<Criterion> c = DbmVerdicts.evaluate(r, reason);
    assertThat(c.get(0).verdict()).isEqualTo(Verdict.PASS);
    assertThat(c.subList(1, c.size()))
        .allSatisfy(
            x -> {
              assertThat(x.verdict()).isEqualTo(Verdict.INVALID);
              assertThat(x.reason()).startsWith("INVALID run (duration 15m < 24h");
            });
    // 30 ms per 15 s = 0.2 %: within the limit.
    assertThat(c.get(3).reason()).endsWith("within the limit");
    String section = DbmVerdicts.section(r, reason);
    assertThat(section)
        .contains("## Database Monitoring targets")
        .contains("this run is INVALID")
        .contains("upper bound of the CPU share of one core")
        .contains("| postgres monitoring sessions | 7 | 1 | 1 | 1 | 1 |")
        .doesNotContainIgnoringCase("password ");
  }

  private static DbmVerdicts.Results results(String... engines) {
    DbmVerdicts.Results r = new DbmVerdicts.Results(List.of(engines));
    for (String e : engines) {
      DbmVerdicts.TargetFacts t = r.facts.get(e);
      t.entityId = "1234";
      t.collecting = true;
      t.storedRows = 10;
      t.image = e + ":test";
    }
    return r;
  }
}

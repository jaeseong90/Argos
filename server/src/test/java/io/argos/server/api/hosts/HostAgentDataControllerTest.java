/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.hosts;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.api.hosts.HostAgentDataController.HostHttpCheck;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The check view of the host agent data API (docs/27 section 3.3.12, ADR-0011 C-343 (2)). */
@Tag("req:C-343")
class HostAgentDataControllerTest {

  private static final Instant START = Instant.parse("2026-12-14T00:00:00Z");

  private static List<Instant> grid(int n) {
    List<Instant> out = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      out.add(START.plusSeconds(60L * i));
    }
    return out;
  }

  @Test
  @DisplayName(
      "T-SV-816: a check is up from its last value; since is the first minute of the current"
          + " state (gaps do not end it), or the window start when the state held throughout;"
          + " stale after 3 minutes without a value; the status and duration are the latest")
  void checkView() {
    List<Instant> grid = grid(10);
    Instant now = START.plusSeconds(60L * 9 + 20);
    List<Double> flapped = Arrays.asList(1.0, 1.0, 0.0, 0.0, 1.0, null, 1.0, 1.0, 1.0, 1.0);
    HostHttpCheck up =
        HostAgentDataController.check(
            "api", flapped, grid, Map.of("api", 200.0), Map.of("api", 12.345), now);
    assertThat(up.up()).isTrue();
    assertThat(up.status()).isEqualTo(200);
    assertThat(up.durationMs()).isEqualTo(12.35);
    assertThat(up.since()).isEqualTo(grid.get(4));
    assertThat(up.sinceWindowStart()).isFalse();
    assertThat(up.lastAt()).isEqualTo(grid.get(9));
    assertThat(up.stale()).isFalse();

    List<Double> down = Arrays.asList(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, null, null, null, null);
    HostHttpCheck stale =
        HostAgentDataController.check("db", down, grid, Map.of("db", 0.0), Map.of(), now);
    assertThat(stale.up()).isFalse();
    assertThat(stale.status()).isZero();
    assertThat(stale.durationMs()).isNull();
    assertThat(stale.since()).isEqualTo(grid.get(0));
    assertThat(stale.sinceWindowStart()).isTrue();
    assertThat(stale.lastAt()).isEqualTo(grid.get(5));
    assertThat(stale.stale()).isTrue();

    List<Double> none = Arrays.asList(null, null, null);
    HostHttpCheck empty =
        HostAgentDataController.check("x", none, grid(3), Map.of(), Map.of(), now);
    assertThat(empty.up()).isNull();
    assertThat(empty.stale()).isTrue();
    assertThat(empty.since()).isNull();
  }

  @Test
  @DisplayName(
      "T-SV-879: a check newer than the window is not 'since the window start': without a change"
          + " since is its first value, with a change the last change; values from the window"
          + " start (a gap there up to the 3-minute stale time) mean the whole window")
  void newCheckSince() {
    List<Instant> grid = grid(20);
    Instant now = START.plusSeconds(60L * 19 + 20);

    List<Double> fresh = new ArrayList<>(Collections.nCopies(20, (Double) null));
    for (int i = 12; i < 20; i++) {
      fresh.set(i, 1.0);
    }
    HostHttpCheck newUp =
        HostAgentDataController.check("shop", fresh, grid, Map.of(), Map.of(), now);
    assertThat(newUp.up()).isTrue();
    assertThat(newUp.since()).isEqualTo(grid.get(12));
    assertThat(newUp.sinceWindowStart()).isFalse();

    List<Double> freshDown = new ArrayList<>(Collections.nCopies(20, (Double) null));
    for (int i = 15; i < 20; i++) {
      freshDown.set(i, i == 17 ? null : 0.0);
    }
    HostHttpCheck newDown =
        HostAgentDataController.check("legacy", freshDown, grid, Map.of(), Map.of(), now);
    assertThat(newDown.up()).isFalse();
    assertThat(newDown.since()).isEqualTo(grid.get(15));
    assertThat(newDown.sinceWindowStart()).isFalse();

    List<Double> changed = new ArrayList<>(Collections.nCopies(20, (Double) null));
    for (int i = 10; i < 20; i++) {
      changed.set(i, i < 14 ? 1.0 : 0.0);
    }
    HostHttpCheck flipped =
        HostAgentDataController.check("api", changed, grid, Map.of(), Map.of(), now);
    assertThat(flipped.since()).isEqualTo(grid.get(14));
    assertThat(flipped.sinceWindowStart()).isFalse();

    // The first value 3 minutes after the window start: still the whole window; 4 minutes: new.
    List<Double> gapThree = new ArrayList<>(Collections.nCopies(20, 1.0));
    for (int i = 0; i < 3; i++) {
      gapThree.set(i, null);
    }
    HostHttpCheck old =
        HostAgentDataController.check("old", gapThree, grid, Map.of(), Map.of(), now);
    assertThat(old.since()).isEqualTo(grid.get(0));
    assertThat(old.sinceWindowStart()).isTrue();
    List<Double> gapFour = new ArrayList<>(gapThree);
    gapFour.set(3, null);
    HostHttpCheck late =
        HostAgentDataController.check("late", gapFour, grid, Map.of(), Map.of(), now);
    assertThat(late.since()).isEqualTo(grid.get(4));
    assertThat(late.sinceWindowStart()).isFalse();
  }
}

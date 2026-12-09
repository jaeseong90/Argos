/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.dbm;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.integrations.spi.dbm.SessionSample;
import io.argos.server.integrations.spi.dbm.SessionState;
import io.argos.server.integrations.spi.dbm.WaitGroup;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** One activity snapshot analysed (docs/21 section 3.4, ADR-0011 C-306). */
@Tag("req:C-306")
class ActivityAnalysisTest {

  private static final Instant AT = Instant.parse("2026-12-08T10:00:00Z");

  static SessionSample session(
      String id,
      SessionState state,
      @Nullable WaitGroup wait,
      long statementSecondsAgo,
      long stateSecondsAgo,
      boolean background,
      String... blockedBy) {
    return new SessionSample(
        id,
        "shop",
        "app",
        "order-api",
        "10.0.0.5",
        state,
        background,
        wait,
        wait == null ? null : wait.name().toLowerCase(java.util.Locale.ROOT) + "_event",
        AT.minusSeconds(statementSecondsAgo + 5),
        AT.minusSeconds(statementSecondsAgo),
        AT.minusSeconds(stateSecondsAgo),
        null,
        null,
        false,
        List.of(blockedBy));
  }

  @Test
  @DisplayName(
      "T-SV-156a a blocking chain: the root blocker is the session that blocks and waits for"
          + " nobody; blocked counts, the longest block, the longest query, idle in transaction,"
          + " active sessions per wait group (no wait = CPU); background processes count in none")
  void chain() {
    List<SessionSample> s =
        List.of(
            session("1", SessionState.IDLE_IN_TRANSACTION, null, 400, 400, false),
            session("2", SessionState.ACTIVE, WaitGroup.LOCK, 20, 20, false, "1"),
            session("3", SessionState.ACTIVE, WaitGroup.LOCK, 12, 12, false, "2"),
            session("4", SessionState.ACTIVE, null, 90, 90, false),
            session("5", SessionState.ACTIVE, WaitGroup.IO, 1, 1, true),
            session("6", SessionState.IDLE, null, 0, 600, false));
    ActivityAnalysis.Result r = ActivityAnalysis.analyse(AT, s);
    assertThat(r.total()).isEqualTo(6);
    assertThat(r.blocked()).isEqualTo(2);
    assertThat(r.active()).isEqualTo(3);
    assertThat(r.idleInTransaction()).isEqualTo(1);
    assertThat(r.activeByGroup())
        .containsEntry(WaitGroup.LOCK, 2)
        .containsEntry(WaitGroup.CPU, 1)
        .containsEntry(WaitGroup.IO, 0);
    assertThat(r.blockingMaxSeconds()).isEqualTo(20.0);
    assertThat(r.longestQuerySeconds()).isEqualTo(90.0);
    assertThat(r.idleInTransactionMaxSeconds()).isEqualTo(400.0);
    Map<String, ActivityAnalysis.Session> byId = new java.util.HashMap<>();
    r.sessions().forEach(x -> byId.put(x.sample().sessionId(), x));
    assertThat(byId.get("1").rootBlocker()).isTrue();
    assertThat(byId.get("1").blockingCount()).isEqualTo(1);
    assertThat(byId.get("2").rootBlocker()).isFalse();
    assertThat(byId.get("2").blockingCount()).isEqualTo(1);
    assertThat(r.sessions().get(0).sample().sessionId()).isEqualTo("1");
    assertThat(r.cut()).isFalse();
  }

  @Test
  @DisplayName(
      "T-SV-156b a wait cycle has one root (its smallest session id); a snapshot with more than"
          + " 1,000 sessions keeps the blockers first and says it was cut")
  void cycleAndCut() {
    ActivityAnalysis.Result cycle =
        ActivityAnalysis.analyse(
            AT,
            List.of(
                session("b", SessionState.ACTIVE, WaitGroup.LOCK, 5, 5, false, "c"),
                session("c", SessionState.ACTIVE, WaitGroup.LOCK, 5, 5, false, "b")));
    assertThat(cycle.sessions())
        .filteredOn(ActivityAnalysis.Session::rootBlocker)
        .extracting(x -> x.sample().sessionId())
        .containsExactly("b");
    List<SessionSample> many = new ArrayList<>();
    for (int i = 0; i < ActivityAnalysis.MAX_SESSIONS + 10; i++) {
      many.add(session("s" + i, SessionState.IDLE, null, 0, 1, false));
    }
    many.add(session("root", SessionState.ACTIVE, null, 3, 3, false));
    many.add(session("waiter", SessionState.ACTIVE, WaitGroup.LOCK, 2, 2, false, "root"));
    ActivityAnalysis.Result r = ActivityAnalysis.analyse(AT, many);
    assertThat(r.cut()).isTrue();
    assertThat(r.sessions()).hasSize(ActivityAnalysis.MAX_SESSIONS);
    assertThat(r.sessions().get(0).sample().sessionId()).isEqualTo("root");
    assertThat(r.sessions().get(1).sample().sessionId()).isEqualTo("waiter");
    assertThat(r.total()).isEqualTo(ActivityAnalysis.MAX_SESSIONS + 12);
  }
}

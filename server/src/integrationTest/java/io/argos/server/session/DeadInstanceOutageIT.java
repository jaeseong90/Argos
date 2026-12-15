/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.session;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.Role;
import io.argos.server.session.api.InstanceState;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.MutableClock;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.fakeagent.AgentTokens;
import io.argos.server.testing.fakeagent.FakeAgent;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.JsonNode;

/**
 * ADR-0011 C-345 (4): a dead instance has no data, not missing data. On the real server with real
 * PostgreSQL and ClickHouse and a server clock moved by hand, the collection outage of an instance
 * that died without {@code AgentBye} ends at its DOWN in {@code meta.outages} of {@code GET
 * /apps/{appId}/xlog} (the XLog screen's hatching) and in {@code collection-health}; the same
 * process coming back extends it to the reconnect (a partition); an instance archived before it
 * turned DOWN ends it at the archive, and a deleted one leaves no open outage.
 */
@Tag("integration")
@Tag("req:D-18")
@Tag("req:C-345")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DeadInstanceOutageIT {

  private static final MutableClock CLOCK = new MutableClock();
  private static StateStack stack;
  private static TestUsers.TestUser admin;

  @BeforeAll
  static void start() {
    stack = StateStack.start(CLOCK);
    admin = new TestUsers(stack.env).create(Role.ADMIN, o -> o.mustChangePassword(false));
  }

  @AfterAll
  static void stop() {
    if (stack != null) {
      stack.close();
    }
  }

  private record Span(Instant from, Instant to, String reason) {}

  private static List<Span> spans(JsonNode outages) {
    List<Span> out = new ArrayList<>();
    for (JsonNode o : outages) {
      out.add(
          new Span(
              Instant.parse(o.path("from").asString()),
              o.path("to").isNull() || o.path("to").isMissingNode()
                  ? null
                  : Instant.parse(o.path("to").asString()),
              o.path("reason").asString()));
    }
    return out;
  }

  private static String range(Instant from, Instant to) {
    return "from=" + from + "&to=" + to;
  }

  /** {@code meta.outages} of the XLog points of the range (the XLog screen's request). */
  private static List<Span> xlogOutages(int appId, Instant from, Instant to) {
    ApiResponse r = stack.viewer().get("/api/v1/apps/" + appId + "/xlog?" + range(from, to));
    assertThat(r.status()).as(r.body()).isEqualTo(200);
    return spans(r.json().path("meta").path("outages"));
  }

  private static List<Span> healthOutages(int appId, Instant from, Instant to) {
    return spans(
        stack
            .get("/api/v1/apps/" + appId + "/collection-health?" + range(from, to))
            .path("outages"));
  }

  private static ApiTestClient adminClient() {
    ApiTestClient c = stack.server.client();
    ApiResponse login = c.login(admin.username(), admin.password());
    assertThat(login.status()).as(login.body()).isEqualTo(200);
    return c;
  }

  /** Ends the agent's stream without Bye and waits until the server dropped the session. */
  private static void kill(FakeAgent a, int id) {
    a.cancelSession();
    Awaitility.await()
        .atMost(10, TimeUnit.SECONDS)
        .until(() -> stack.server.bean(SessionRegistry.class).find(id).isEmpty());
  }

  /** Moves the server clock by {@code seconds} in 10 second monitor ticks. */
  private static void tick(int seconds) {
    for (int s = 10; s <= seconds; s += 10) {
      CLOCK.advance(Duration.ofSeconds(10));
      stack.tick();
    }
  }

  private static Instant stateAt(int id, String to) throws Exception {
    stack.flush();
    return stack.events(id).stream()
        .filter(e -> e.type().equals("state") && to.equals(e.to()))
        .reduce((first, second) -> second)
        .orElseThrow(() -> new AssertionError("no " + to + " row of " + id))
        .ts();
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-843 an instance that died without AgentBye: its outage ends at its DOWN (not open"
          + " for ever) in meta.outages of /apps/{appId}/xlog and in collection-health, while the"
          + " range reaches the present; a new process of the instance later keeps it ended at"
          + " the DOWN")
  void deadInstance() throws Exception {
    AgentTokens.IssuedToken token = stack.token("c345-dead");
    int appId = token.appId();
    CLOCK.advance(Duration.ofSeconds(10));
    Instant t0 = CLOCK.instant();
    int id;
    try (FakeAgent a = stack.agent(token, "c345-dead", "host-d:8080", Duration.ZERO)) {
      assertThat(a.connect().accepted()).isTrue();
      id = a.instanceId();
      assertThat(a.heartbeatRound(Duration.ofSeconds(5))).isPresent();
      kill(a, id);
    }
    tick(300);
    assertThat(stack.state(id)).isEqualTo(InstanceState.DOWN);
    Instant staleAt = stateAt(id, "STALE");
    Instant downAt = stateAt(id, "DOWN");
    assertThat(staleAt).isEqualTo(t0);
    assertThat(Duration.between(staleAt, downAt)).isGreaterThanOrEqualTo(Duration.ofSeconds(15));

    Instant from = t0.minusSeconds(60);
    Span dead = new Span(staleAt, downAt, "session_lost");
    assertThat(xlogOutages(appId, from, CLOCK.instant()))
        .as("the XLog band ends at the DOWN although the range reaches the present")
        .containsExactly(dead);
    assertThat(healthOutages(appId, from, CLOCK.instant())).containsExactly(dead);

    // the next day's ranges of the dead instance shade nothing
    assertThat(xlogOutages(appId, downAt.plusSeconds(60), CLOCK.instant())).isEmpty();

    // a new process of the instance (a restart much later): still ended at the DOWN
    try (FakeAgent back = stack.agent(token, "c345-dead", "host-d:8080", Duration.ZERO)) {
      assertThat(back.connect().accepted()).isTrue();
      assertThat(back.instanceId()).isEqualTo(id);
      stack.flush();
      assertThat(stack.events(id))
          .as("the first process and the new one each wrote an agent start row")
          .filteredOn(e -> e.type().equals("start"))
          .hasSize(2);
      CLOCK.advance(Duration.ofSeconds(30));
      assertThat(back.heartbeatRound(Duration.ofSeconds(5))).isPresent();
      assertThat(xlogOutages(appId, from, CLOCK.instant())).containsExactly(dead);
      assertThat(healthOutages(appId, from, CLOCK.instant())).containsExactly(dead);
      // a range that ends before the DOWN: the outage ends with the range
      Instant cut = downAt.minusSeconds(3);
      assertThat(xlogOutages(appId, from, cut))
          .containsExactly(new Span(staleAt, cut, "session_lost"));
    }
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-844 the same agent process back after its DOWN (a partition: no agent start row) was"
          + " alive all along: its outage runs to the reconnect in meta.outages of"
          + " /apps/{appId}/xlog")
  void sameProcessBack() throws Exception {
    String app = "c345-partition";
    AgentTokens.IssuedToken token = stack.token(app);
    int appId = token.appId();
    CLOCK.advance(Duration.ofSeconds(10));
    Instant t0 = CLOCK.instant();
    try (FakeAgent a = stack.agent(token, app, "host-n:8080", Duration.ZERO)) {
      assertThat(a.connect().accepted()).isTrue();
      int id = a.instanceId();
      assertThat(a.heartbeatRound(Duration.ofSeconds(5))).isPresent();
      kill(a, id);
      tick(120);
      assertThat(stack.state(id)).isEqualTo(InstanceState.DOWN);
      Instant staleAt = stateAt(id, "STALE");
      // the same process (same agent epoch) reconnects
      assertThat(a.connect().accepted()).isTrue();
      Instant reconnect = CLOCK.instant();
      stack.flush();
      assertThat(stack.events(id)).filteredOn(e -> e.type().equals("start")).hasSize(1);
      CLOCK.advance(Duration.ofSeconds(30));
      assertThat(a.heartbeatRound(Duration.ofSeconds(5))).isPresent();
      assertThat(xlogOutages(appId, t0.minusSeconds(60), CLOCK.instant()))
          .containsExactly(new Span(staleAt, reconnect, "session_lost"));
    }
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-845 an instance archived before it turned DOWN (archive retires it without a state"
          + " transition) ends its outage at archived_at in meta.outages of /apps/{appId}/xlog and"
          + " collection-health; deleted afterwards, it leaves no open outage")
  void archivedAndDeleted() throws Exception {
    AgentTokens.IssuedToken token = stack.token("c345-archive");
    int appId = token.appId();
    CLOCK.advance(Duration.ofSeconds(10));
    Instant t0 = CLOCK.instant();
    int id;
    try (FakeAgent a = stack.agent(token, "c345-archive", "host-a:8080", Duration.ZERO)) {
      assertThat(a.connect().accepted()).isTrue();
      id = a.instanceId();
      assertThat(a.heartbeatRound(Duration.ofSeconds(5))).isPresent();
      kill(a, id);
    }
    Awaitility.await()
        .atMost(10, TimeUnit.SECONDS)
        .until(() -> stack.state(id) == InstanceState.STALE);
    // archived 12 s after the stream end, before the 15 s DOWN
    CLOCK.advance(Duration.ofSeconds(12));
    ApiTestClient operator = adminClient();
    ApiResponse archived = operator.post("/api/v1/instances/" + id + "/archive", null);
    assertThat(archived.status()).as(archived.body()).isEqualTo(204);
    Instant archivedAt = archivedAt(id);
    tick(300);
    stack.flush();
    assertThat(stack.events(id))
        .filteredOn(e -> e.type().equals("state"))
        .extracting(e -> e.to())
        .as("archiving wrote no DOWN: before C-345 (4) the outage never ended")
        .containsExactly("UP", "STALE");
    Instant staleAt = stateAt(id, "STALE");
    assertThat(staleAt).isEqualTo(t0);

    Instant from = t0.minusSeconds(60);
    Span closed = new Span(staleAt, archivedAt, "session_lost");
    assertThat(xlogOutages(appId, from, CLOCK.instant())).containsExactly(closed);
    assertThat(healthOutages(appId, from, CLOCK.instant())).containsExactly(closed);

    ApiResponse deleted = operator.delete("/api/v1/instances/" + id);
    assertThat(deleted.status()).as(deleted.body()).isEqualTo(204);
    assertThat(xlogOutages(appId, from, CLOCK.instant()))
        .as("a deleted instance ends at its last state row")
        .noneMatch(o -> o.to() == null)
        .isEmpty();
    assertThat(healthOutages(appId, from, CLOCK.instant())).isEmpty();
  }

  private static Instant archivedAt(int id) throws Exception {
    try (Connection c = stack.env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement("SELECT archived_at FROM argos.instances WHERE id = ?")) {
      ps.setInt(1, id);
      try (ResultSet rs = ps.executeQuery()) {
        assertThat(rs.next()).isTrue();
        return rs.getTimestamp(1).toInstant();
      }
    }
  }
}

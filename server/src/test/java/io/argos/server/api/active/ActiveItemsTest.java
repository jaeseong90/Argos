/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.active;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.proto.v1.ActiveState;
import io.argos.proto.v1.ActiveTransaction;
import io.argos.proto.v1.ServerMessage;
import io.argos.proto.v1.SqlParamMode;
import io.argos.server.session.AgentSession;
import io.argos.server.session.AppRef;
import io.argos.server.session.ClockSync;
import io.argos.server.session.SessionStream;
import io.argos.server.session.api.IpMode;
import io.argos.server.session.api.UserIdMode;
import io.argos.server.storage.query.DictionaryNames.Kind;
import io.grpc.stub.ServerCallStreamObserver;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The rows of the running transactions (T-API-365, T-SV-375a unit half, ADR-0011 C-319, 12
 * §5.14.4): the {@code FETCH} state, the step fields of an agent that sends them and their absence
 * for one that does not, {@code http_detail} for an outgoing call only, and never the bind values
 * of a running SQL in a list row or a push.
 */
@Tag("req:C-319")
@Tag("req:SEC-128")
class ActiveItemsTest {

  private static final AgentSession SESSION =
      new AgentSession(
          UUID.randomUUID(),
          UUID.randomUUID(),
          "argos_AbCdEfGh",
          new AppRef(3, "app-3", "prod"),
          9,
          "host-9:8080",
          1L,
          IpMode.MASKED,
          UserIdMode.OFF,
          "1.0.0",
          "",
          false,
          null,
          List.of(),
          SqlParamMode.SQL_PARAM_FULL,
          0L,
          new ClockSync(0L, 0L),
          new SessionStream(new NoopObserver()));

  private static Map<Kind, Map<Long, String>> names(ActiveTransaction t, String state) {
    Map<Kind, Set<Long>> keys = new EnumMap<>(Kind.class);
    ActiveItems.keys(keys, t, state);
    Map<Kind, Map<Long, String>> out = new EnumMap<>(Kind.class);
    keys.forEach(
        (kind, ids) -> {
          Map<Long, String> m = new java.util.HashMap<>();
          ids.forEach(id -> m.put(id, kind.name().toLowerCase(java.util.Locale.ROOT) + ":" + id));
          out.put(kind, m);
        });
    return out;
  }

  private static ActiveTransaction.Builder tx(ActiveState state) {
    return ActiveTransaction.newBuilder()
        .setTxId(11)
        .setServiceId(5)
        .setElapsedMs(9_000)
        .setState(state)
        .setStateNameId(21)
        .setStartTsMs(1_765_000_000_000L);
  }

  @Test
  @DisplayName("T-API-365 FETCH is a state of its own; SQL and FETCH name the SQL, HTTP the host")
  void states() {
    assertThat(ActiveItems.state(ActiveState.IN_FETCH)).isEqualTo("FETCH");
    assertThat(ActiveItems.state(ActiveState.IN_SQL)).isEqualTo("SQL");
    assertThat(ActiveItems.state(ActiveState.ACTIVE_STATE_UNSPECIFIED)).isEqualTo("METHOD");
    assertThat(ActiveItems.STATES).contains("FETCH", "SQL", "HTTP", "DBC", "METHOD", "ASYNC");
    assertThat(ActiveItems.detailKind("FETCH")).isEqualTo(Kind.SQL);
    assertThat(ActiveItems.targetKind("FETCH")).isEqualTo(Kind.DB_TARGET);
    assertThat(ActiveItems.targetKind("HTTP")).isEqualTo(Kind.HOST);
    assertThat(ActiveItems.targetKind("METHOD")).isNull();
  }

  @Test
  @DisplayName(
      "T-SV-375a a running SQL row carries step time, database, rows read and SQL count but never"
          + " its bind values (no field holds them); a fetch reports the rows read")
  void sqlRowWithoutBinds() {
    ActiveTransaction t =
        tx(ActiveState.IN_FETCH)
            .setStepElapsedMs(3_500)
            .setStepTargetId(77)
            .setStepRows(1_234)
            .setStepDetail("1='ARGOS_SEED_kim'")
            .setSqlCount(25)
            .build();
    ActiveTransactions.Item item = ActiveItems.item(SESSION, t, "FETCH", names(t, "FETCH"));
    assertThat(item.state()).isEqualTo("FETCH");
    assertThat(item.stateDetail()).isEqualTo("sql:21");
    assertThat(item.stepElapsedMs()).isEqualTo(3_500L);
    assertThat(item.stepTarget()).isEqualTo("db_target:77");
    assertThat(item.stepRows()).isEqualTo(1_234L);
    assertThat(item.sqlCount()).isEqualTo(25L);
    assertThat(item.httpDetail()).as("binds never in a row").isNull();
    assertThat(item.toString()).doesNotContain("ARGOS_SEED");
    Set<String> fields = new HashSet<>();
    Arrays.stream(ActiveTransactions.Item.class.getRecordComponents())
        .map(RecordComponent::getName)
        .forEach(fields::add);
    assertThat(fields).doesNotContain("stepDetail", "binds", "params");
  }

  @Test
  @DisplayName(
      "T-SV-375a an outgoing call row carries 'METHOD /path' as http_detail and the host as target")
  void httpRow() {
    ActiveTransaction t =
        tx(ActiveState.IN_HTTP)
            .setStepElapsedMs(1_200)
            .setStepTargetId(21)
            .setStepDetail("POST /v1/pay")
            .build();
    ActiveTransactions.Item item = ActiveItems.item(SESSION, t, "HTTP", names(t, "HTTP"));
    assertThat(item.httpDetail()).isEqualTo("POST /v1/pay");
    assertThat(item.stepTarget()).isEqualTo("host:21");
    assertThat(item.stepRows()).isNull();
  }

  @Test
  @DisplayName(
      "T-API-365 an agent before C-319 sends no step detail: the fields are absent, not zero")
  void oldAgent() {
    ActiveTransaction t = tx(ActiveState.IN_SQL).build();
    ActiveTransactions.Item item = ActiveItems.item(SESSION, t, "SQL", names(t, "SQL"));
    assertThat(item.stepElapsedMs()).isNull();
    assertThat(item.stepTarget()).isNull();
    assertThat(item.sqlCount()).isNull();
    ActiveTransaction method = tx(ActiveState.IN_METHOD).setStepElapsedMs(5).build();
    ActiveTransactions.Item m =
        ActiveItems.item(SESSION, method, "METHOD", names(method, "METHOD"));
    assertThat(m.stepElapsedMs()).as("a method has no step").isNull();
  }

  private static final class NoopObserver extends ServerCallStreamObserver<ServerMessage> {
    @Override
    public boolean isCancelled() {
      return false;
    }

    @Override
    public void setOnCancelHandler(Runnable handler) {}

    @Override
    public void setCompression(String compression) {}

    @Override
    public boolean isReady() {
      return true;
    }

    @Override
    public void setOnReadyHandler(Runnable handler) {}

    @Override
    public void disableAutoInboundFlowControl() {}

    @Override
    public void request(int count) {}

    @Override
    public void setMessageCompression(boolean enable) {}

    @Override
    public void onNext(ServerMessage value) {}

    @Override
    public void onError(Throwable t) {}

    @Override
    public void onCompleted() {}
  }
}

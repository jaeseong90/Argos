/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.metric;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.bootstrap.CaptureConfig;
import io.argos.agent.bootstrap.DictKind;
import io.argos.agent.bootstrap.FetchState;
import io.argos.agent.bootstrap.Kind;
import io.argos.agent.bootstrap.SqlState;
import io.argos.agent.bootstrap.StepType;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.core.config.AgentConfig;
import io.argos.agent.core.guard.AgentCounters;
import io.argos.agent.core.trace.TraceRuntime;
import io.argos.agent.core.trace.TracerImpl;
import io.argos.agent.core.trace.Transaction;
import io.argos.proto.v1.ActiveState;
import io.argos.proto.v1.ActiveTransaction;
import io.argos.proto.v1.ActiveTransactionSnapshot;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.FieldVisitor;
import net.bytebuddy.jar.asm.Label;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Active detail (JENNIFER P0 (5), ADR-0011 C-319, 10 §20.2, DSN-10-24): {@code ActiveTransaction}
 * 13 to 17, {@code IN_FETCH}, the publication of the detail by write order and the cost on the
 * application path (T-AG-116), and {@code step_detail} (T-AG-117).
 */
@Tag("req:F-U04")
@Tag("req:C-319")
class ActiveDetailTest {
  private static final long MS = 1_000_000L;
  private static final long NOW_MS = 1_700_000_000_000L;

  /** The method and descriptor of {@code Transaction.active} with the step detail. */
  private static final String ACTIVE_DETAIL =
      "active(IJJJLio/argos/agent/bootstrap/SqlState;" + "Ljava/lang/String;Ljava/lang/String;)V";

  private final TraceRuntime runtime = runtime();
  private final TracerImpl tracer = runtime.tracerImpl();
  private final AtomicInteger detailMinMs = new AtomicInteger(1000);
  private final ActiveSnapshotter snapshotter =
      new ActiveSnapshotter(
          runtime.activeRegistry(),
          runtime.dictionary(),
          runtime.queues().active(),
          detailMinMs::get,
          tracer::capture);
  private final List<TraceContext> open = new ArrayList<TraceContext>();

  private static TraceRuntime runtime() {
    Map<String, String> values = new HashMap<String, String>();
    values.put("app.name", "orders");
    return TraceRuntime.create(AgentConfig.of(values), new AgentCounters());
  }

  @AfterEach
  void endOpen() {
    tracer.setCapture(CaptureConfig.DEFAULT);
    for (TraceContext ctx : open) {
      if (!ctx.isEnded()) {
        tracer.end(ctx, 200, null, null, null, System.nanoTime());
      }
    }
  }

  private TraceContext begin(String service, long startNanos) {
    TraceContext ctx = tracer.begin(Kind.HTTP, service, startNanos);
    assertThat(ctx).isNotNull();
    tracer.activate(null);
    open.add(ctx);
    return ctx;
  }

  private static ActiveTransaction item(ActiveTransactionSnapshot snapshot, TraceContext ctx) {
    for (ActiveTransaction item : snapshot.getItemsList()) {
      if (item.getTxId() == ctx.txId) {
        return item;
      }
    }
    throw new AssertionError("no item of tx " + ctx.txId);
  }

  private void mode(int sqlParamMode) {
    tracer.setCapture(CaptureConfig.DEFAULT.toBuilder().sqlParamMode(sqlParamMode).build());
  }

  /** A prepared statement state with two bind values rendered for the mode in force. */
  private SqlState prepared(long dbId) {
    SqlState state = new SqlState("select * from orders where id = ? and owner = ?", dbId);
    tracer.sqlParam(state, 1, 42L, "setLong");
    tracer.sqlParam(state, 2, "kim", "setString");
    return state;
  }

  // --- T-AG-116 ----------------------------------------------------------------------------------

  @Test
  @DisplayName(
      "T-AG-116a step_elapsed_ms, step_target_id, step_rows and sql_count of SQL, fetch, connection"
          + " wait and HTTP items; empty in a method")
  void fields() {
    long now = System.nanoTime();
    long dbId = tracer.dict(DictKind.DB_TARGET, "h2:mem:shop");
    TraceContext sql = begin("sql", now - 9_000 * MS);
    TraceContext fetching = begin("fetch", now - 8_000 * MS);
    TraceContext wait = begin("wait", now - 7_000 * MS);
    TraceContext http = begin("http", now - 6_000 * MS);
    TraceContext method = begin("method", now - 5_000 * MS);

    long sqlId = tracer.sqlId("select 1 from dual", dbId);
    for (int i = 0; i < 3; i++) {
      sql.addSqlExecution(MS);
    }
    tracer.sqlStepStart(sql, prepared(dbId), sqlId, dbId, now - 2_500 * MS);

    int seq = tracer.sqlStepStart(fetching, prepared(dbId), sqlId, dbId, now - 4_000 * MS);
    FetchState fetch = new FetchState(seq, fetching.txId);
    fetch.sqlId = sqlId;
    fetch.dbId = dbId;
    tracer.fetchStart(fetching, fetch, now - 3_000 * MS);
    tracer.stepEnd(fetching, seq, 0, false, 0, now - 3_000 * MS);
    for (int i = 0; i < 1234; i++) {
      fetch.next(now, true);
    }

    tracer.connectionWait(wait, true, now - 1_500 * MS);
    long host = tracer.hostId("http", "pay.example", 443);
    tracer.httpStart(http, host, "POST", "pay.example", "/v1/pay?card=1", null, now - 1_200 * MS);

    ActiveTransactionSnapshot snapshot = snapshotter.build(NOW_MS, now);

    ActiveTransaction s = item(snapshot, sql);
    assertThat(s.getState()).isEqualTo(ActiveState.IN_SQL);
    assertThat(s.getStepElapsedMs()).isEqualTo(2_500);
    assertThat(s.getStepTargetId()).isEqualTo(dbId).isNotZero();
    assertThat(s.getStepRows()).isZero();
    assertThat(s.getSqlCount()).isEqualTo(3);

    ActiveTransaction f = item(snapshot, fetching);
    assertThat(f.getState()).isEqualTo(ActiveState.IN_FETCH);
    assertThat(f.getStateNameId()).as("sql_id").isEqualTo(sqlId);
    assertThat(f.getStepElapsedMs()).as("since the result set came back").isEqualTo(3_000);
    assertThat(f.getStepTargetId()).isEqualTo(dbId);
    assertThat(f.getStepRows()).isEqualTo(1234);

    ActiveTransaction w = item(snapshot, wait);
    assertThat(w.getState()).isEqualTo(ActiveState.IN_DBC_WAIT);
    assertThat(w.getStepElapsedMs()).isEqualTo(1_500);

    ActiveTransaction h = item(snapshot, http);
    assertThat(h.getState()).isEqualTo(ActiveState.IN_HTTP);
    assertThat(h.getStepElapsedMs()).isEqualTo(1_200);
    assertThat(h.getStepTargetId()).isEqualTo(host).isNotZero();

    ActiveTransaction m = item(snapshot, method);
    assertThat(m.getState()).isEqualTo(ActiveState.IN_METHOD);
    assertThat(m.getStepElapsedMs()).isZero();
    assertThat(m.getStepTargetId()).isZero();
    assertThat(m.getStepDetail()).isEmpty();
    assertThat(m.getSqlCount()).isZero();
  }

  @Test
  @DisplayName(
      "T-AG-116b IN_FETCH when executeQuery returned a result set; back to IN_METHOD at its close,"
          + " IN_SQL at the next execution, and a stale close does not leave a newer fetch")
  void fetchEnterAndLeave() {
    long now = System.nanoTime();
    long dbId = tracer.dict(DictKind.DB_TARGET, "h2:mem:shop");
    long sqlId = tracer.sqlId("select * from orders", dbId);
    TraceContext ctx = begin("fetch", now - 10 * MS);
    Transaction tx = (Transaction) ctx.coreRef;

    int first = tracer.sqlStepStart(ctx, new SqlState(), sqlId, dbId, now);
    assertThat(tx.activeState()).isEqualTo(Transaction.ACTIVE_IN_SQL);
    FetchState rs1 = fetch(first, ctx, sqlId, dbId);
    tracer.fetchStart(ctx, rs1, now + MS);
    tracer.stepEnd(ctx, first, 0, false, 0, now + MS);
    assertThat(tx.activeState()).as("the SQL step end keeps IN_FETCH").isEqualTo(6);
    assertThat(tx.activeNameId()).isEqualTo(sqlId);

    // ResultSet.close() (and the Statement.close() helper of JP0-JDBC): IN_METHOD.
    tracer.fetchEnd(ctx, rs1);
    assertThat(tx.activeState()).isEqualTo(Transaction.ACTIVE_IN_METHOD);
    assertThat(tx.activeNameId()).isZero();
    tracer.fetchEnd(ctx, rs1);
    assertThat(tx.activeState()).as("idempotent").isEqualTo(Transaction.ACTIVE_IN_METHOD);

    // The next execution of the statement: IN_SQL replaces the fetch.
    int second = tracer.sqlStepStart(ctx, new SqlState(), sqlId, dbId, now + 2 * MS);
    FetchState rs2 = fetch(second, ctx, sqlId, dbId);
    tracer.fetchStart(ctx, rs2, now + 3 * MS);
    tracer.stepEnd(ctx, second, 0, false, 0, now + 3 * MS);
    int third = tracer.sqlStepStart(ctx, new SqlState(), sqlId, dbId, now + 4 * MS);
    assertThat(tx.activeState()).isEqualTo(Transaction.ACTIVE_IN_SQL);
    FetchState rs3 = fetch(third, ctx, sqlId, dbId);
    tracer.fetchStart(ctx, rs3, now + 5 * MS);
    tracer.stepEnd(ctx, third, 0, false, 0, now + 5 * MS);
    // The close of the older result set does not end the read of the newer one.
    tracer.fetchEnd(ctx, rs2);
    assertThat(tx.activeState()).isEqualTo(6);
    assertThat(tx.stepFetch()).isSameAs(rs3);

    // A statement without a result set (executeUpdate) leaves IN_SQL at its end as before.
    tracer.fetchEnd(ctx, rs3);
    int update = tracer.sqlStepStart(ctx, new SqlState(), sqlId, dbId, now + 6 * MS);
    tracer.stepEnd(ctx, update, 0, false, 0, now + 7 * MS);
    assertThat(tx.activeState()).isEqualTo(Transaction.ACTIVE_IN_METHOD);
    // A fetch that starts when the transaction is not in its SQL step is ignored.
    tracer.fetchStart(ctx, rs3, now + 8 * MS);
    assertThat(tx.activeState()).isEqualTo(Transaction.ACTIVE_IN_METHOD);
  }

  private static FetchState fetch(int seq, TraceContext ctx, long sqlId, long dbId) {
    FetchState fetch = new FetchState(seq, ctx.txId);
    fetch.sqlId = sqlId;
    fetch.dbId = dbId;
    return fetch;
  }

  @Test
  @DisplayName(
      "T-AG-116c publication by write order: the plain detail fields are written before the"
          + " volatile activeState write, and the snapshot reads the state before the detail")
  void writeOrder() throws IOException {
    Map<String, List<String>> writes = fieldWrites(Transaction.class);
    for (String method : new String[] {ACTIVE_DETAIL, "fetching"}) {
      List<String> order = writes.get(method);
      assertThat(order).as(method).isNotNull();
      assertThat(order.get(order.size() - 1))
          .as(method + " ends with the state")
          .isEqualTo("activeState");
      assertThat(order.subList(0, order.size() - 1))
          .as(method + ": detail fields come first")
          .contains(
              "stepStartNanos", "stepTargetId", "stepFetch", "stepSql", "stepPath", "stepMethod");
    }
    List<String> reads = calls(ActiveSnapshotter.class, "item");
    assertThat(reads.indexOf("activeState"))
        .as("the snapshot reads the state first")
        .isGreaterThanOrEqualTo(0)
        .isLessThan(reads.indexOf("detail"));
  }

  @Test
  @DisplayName(
      "T-AG-116d a query that returns a result set costs one volatile write more: active and leave"
          + " keep two each, fetching adds one (the state; the name only when it differs), the"
          + " result set close replaces the SQL leave")
  void volatileWrites() throws IOException {
    Map<String, int[]> volatiles = volatileWrites(Transaction.class);
    // [unconditional, conditional] volatile field writes per method.
    assertThat(volatiles.get("active(IJ)V")).containsExactly(2, 0);
    assertThat(volatiles.get(ACTIVE_DETAIL))
        .as("the detail form writes no more volatile fields than before")
        .containsExactly(2, 0);
    assertThat(volatiles.get("leave")).as("guarded by the state check").containsExactly(0, 2);
    assertThat(volatiles.get("fetchDone")).as("replaces the SQL leave").containsExactly(0, 2);
    assertThat(volatiles.get("fetching"))
        .as("IN_SQL -> IN_FETCH: one write, the name only when it differs")
        .containsExactly(1, 1);
    // Before: active (2) + leave (2) = 4. Now: active (2) + fetching (1) + fetchDone (2) = 5, the
    // leave at the SQL step end only reads the state.
  }

  // --- T-AG-117 ----------------------------------------------------------------------------------

  @Test
  @DisplayName(
      "T-AG-117a step_detail stays empty below active.detail-min-ms and is filled from it on (also"
          + " 0 ms)")
  void detailMinMs() {
    mode(CaptureConfig.SQL_PARAMS_FULL);
    long now = System.nanoTime();
    long dbId = tracer.dict(DictKind.DB_TARGET, "h2:mem:shop");
    long sqlId = tracer.sqlId("select * from orders where id = ? and owner = ?", dbId);
    TraceContext young = begin("young", now - 1_000 * MS);
    TraceContext old = begin("old", now - 2_000 * MS);
    tracer.sqlStepStart(young, prepared(dbId), sqlId, dbId, now - 999 * MS);
    tracer.sqlStepStart(old, prepared(dbId), sqlId, dbId, now - 1_000 * MS);

    ActiveTransactionSnapshot snapshot = snapshotter.build(NOW_MS, now);
    assertThat(item(snapshot, young).getStepDetail()).isEmpty();
    assertThat(item(snapshot, old).getStepDetail()).isEqualTo("1=42, 2='kim'");

    detailMinMs.set(0);
    snapshot = snapshotter.build(NOW_MS, now);
    assertThat(item(snapshot, young).getStepDetail()).isEqualTo("1=42, 2='kim'");
  }

  @Test
  @DisplayName(
      "T-AG-117b HTTP detail is 'METHOD /path' without query, fragment or path parameters (the XLog"
          + " url_path rule), at most 512 UTF-8 bytes, control characters replaced; other calls"
          + " show their operation")
  void httpDetail() {
    long now = System.nanoTime();
    long host = tracer.hostId("https", "pay.example", 443);
    TraceContext call = begin("call", now - 3_000 * MS);
    tracer.httpStart(
        call,
        host,
        "POST",
        "pay.example",
        "/v1/pay;jsessionid=ABC/confirm?card=4111111111111111&token=s3cr3t#frag",
        null,
        now - 2_000 * MS);
    TraceContext longPath = begin("long", now - 3_000 * MS);
    StringBuilder path = new StringBuilder("/");
    for (int i = 0; i < 300; i++) {
      path.append("가");
    }
    tracer.httpStart(longPath, host, null, "pay.example", path + "?q=1", null, now - 2_000 * MS);
    TraceContext redis = begin("redis", now - 3_000 * MS);
    long redisHost = tracer.hostId("redis", "cache", 6379);
    tracer.callStart(redis, StepType.HTTP, redisHost, "GET\u0001", now - 2_000 * MS);

    ActiveTransactionSnapshot snapshot = snapshotter.build(NOW_MS, now);

    assertThat(item(snapshot, call).getStepDetail()).isEqualTo("POST /v1/pay/confirm");
    String cut = item(snapshot, longPath).getStepDetail();
    assertThat(cut).startsWith("GET /가").doesNotContain("?");
    assertThat(cut.getBytes(StandardCharsets.UTF_8).length)
        .isLessThanOrEqualTo(ActiveSnapshotter.MAX_DETAIL_BYTES);
    assertThat(item(snapshot, redis).getStepDetail()).isEqualTo("GET?");
  }

  @Test
  @DisplayName(
      "T-AG-117c SQL bind values only when capture.sql-parameters is not masked: the values the"
          + " core rendered for the mode, at most 16, also while the result set is read")
  void bindsByMode() {
    long now = System.nanoTime();
    long dbId = tracer.dict(DictKind.DB_TARGET, "h2:mem:shop");
    long sqlId = tracer.sqlId("select * from t where a in (?)", dbId);

    mode(CaptureConfig.SQL_PARAMS_PARTIAL);
    TraceContext partial = begin("partial", now - 5_000 * MS);
    tracer.sqlStepStart(partial, prepared(dbId), sqlId, dbId, now - 2_000 * MS);
    ActiveTransactionSnapshot snapshot = snapshotter.build(NOW_MS, now);
    String detail = item(snapshot, partial).getStepDetail();
    assertThat(detail).as("partial renders types and masked text").isNotEmpty();
    assertThat(detail).doesNotContain("kim");

    mode(CaptureConfig.SQL_PARAMS_FULL);
    TraceContext many = begin("many", now - 5_000 * MS);
    SqlState state = new SqlState("select ?", dbId);
    for (int i = 1; i <= 20; i++) {
      tracer.sqlParam(state, i, (long) i, "setLong");
    }
    tracer.sqlStepStart(many, state, sqlId, dbId, now - 2_000 * MS);
    snapshot = snapshotter.build(NOW_MS, now);
    String sixteen = item(snapshot, many).getStepDetail();
    assertThat(sixteen).startsWith("1=1, 2=2").endsWith("16=16").doesNotContain("17=");

    // While the rows are read, the values come from the SQL step's detail (already rendered).
    TraceContext fetching = begin("fetching", now - 5_000 * MS);
    SqlState fetched = prepared(dbId);
    int seq = tracer.sqlStepStart(fetching, fetched, sqlId, dbId, now - 4_000 * MS);
    FetchState rs = fetch(seq, fetching, sqlId, dbId);
    tracer.fetchStart(fetching, rs, now - 3_000 * MS);
    tracer.stepEnd(fetching, seq, 0, false, 0, now - 3_000 * MS);
    tracer.stepDetail(fetching, seq, fetched.paramDetail());
    fetched.clearParams();
    snapshot = snapshotter.build(NOW_MS, now);
    assertThat(item(snapshot, fetching).getState()).isEqualTo(ActiveState.IN_FETCH);
    assertThat(item(snapshot, fetching).getStepDetail()).isEqualTo("1=42, 2='kim'");
  }

  @Test
  @DisplayName(
      "T-AG-117d masked (the default): no bind value, no length, nothing in step_detail of SQL or"
          + " fetch items")
  void maskedSendsNothing() {
    long now = System.nanoTime();
    long dbId = tracer.dict(DictKind.DB_TARGET, "h2:mem:shop");
    long sqlId = tracer.sqlId("select * from t where a = ?", dbId);
    TraceContext sql = begin("sql", now - 5_000 * MS);
    SqlState state = new SqlState("select ?", dbId);
    // Values left from an earlier mode must not leak once the mode is masked.
    state.param(1, "'ARGOS_SEED_kim'");
    tracer.sqlStepStart(sql, state, sqlId, dbId, now - 3_000 * MS);
    TraceContext fetching = begin("fetching", now - 5_000 * MS);
    int seq = tracer.sqlStepStart(fetching, state, sqlId, dbId, now - 4_000 * MS);
    FetchState rs = fetch(seq, fetching, sqlId, dbId);
    tracer.fetchStart(fetching, rs, now - 3_000 * MS);
    tracer.stepEnd(fetching, seq, 0, false, 0, now - 3_000 * MS);
    tracer.stepDetail(fetching, seq, "1='ARGOS_SEED_kim'");

    ActiveTransactionSnapshot snapshot = snapshotter.build(NOW_MS, now);
    assertThat(item(snapshot, sql).getStepDetail()).isEmpty();
    assertThat(item(snapshot, fetching).getStepDetail()).isEmpty();
    assertThat(snapshot.toString()).doesNotContain("ARGOS_SEED");
  }

  // --- bytecode helpers ---------------------------------------------------------------------

  private static ClassReader reader(Class<?> type) throws IOException {
    String resource = "/" + type.getName().replace('.', '/') + ".class";
    try (InputStream in = type.getResourceAsStream(resource)) {
      return new ClassReader(in);
    }
  }

  /** Field writes in order per method ("name" for unique names, else "name+descriptor"). */
  private static Map<String, List<String>> fieldWrites(Class<?> type) throws IOException {
    final Map<String, List<String>> out = new HashMap<String, List<String>>();
    reader(type)
        .accept(
            new ClassVisitor(Opcodes.ASM9) {
              @Override
              public MethodVisitor visitMethod(
                  int access, String name, String desc, String sig, String[] ex) {
                final List<String> writes = new ArrayList<String>();
                out.put(name + desc, writes);
                if (!out.containsKey(name)) {
                  out.put(name, writes);
                }
                return new MethodVisitor(Opcodes.ASM9) {
                  @Override
                  public void visitFieldInsn(int opcode, String owner, String field, String d) {
                    if (opcode == Opcodes.PUTFIELD) {
                      writes.add(field);
                    }
                  }
                };
              }
            },
            0);
    return out;
  }

  /** Method calls in order in {@code method} of {@code type}. */
  private static List<String> calls(Class<?> type, final String method) throws IOException {
    final List<String> out = new ArrayList<String>();
    reader(type)
        .accept(
            new ClassVisitor(Opcodes.ASM9) {
              @Override
              public MethodVisitor visitMethod(
                  int access, String name, String desc, String sig, String[] ex) {
                if (!name.equals(method)) {
                  return null;
                }
                return new MethodVisitor(Opcodes.ASM9) {
                  @Override
                  public void visitMethodInsn(
                      int opcode, String owner, String called, String d, boolean itf) {
                    out.add(called);
                  }
                };
              }
            },
            0);
    return out;
  }

  /**
   * Volatile field writes per method: {@code [unconditional, conditional]}, a write being
   * conditional when it lies between a forward jump and the jump's target.
   */
  private static Map<String, int[]> volatileWrites(Class<?> type) throws IOException {
    final List<String> volatileFields = new ArrayList<String>();
    final Map<String, int[]> out = new HashMap<String, int[]>();
    ClassReader reader = reader(type);
    reader.accept(
        new ClassVisitor(Opcodes.ASM9) {
          @Override
          public FieldVisitor visitField(
              int access, String name, String desc, String sig, Object value) {
            if ((access & Opcodes.ACC_VOLATILE) != 0) {
              volatileFields.add(name);
            }
            return null;
          }
        },
        0);
    reader.accept(
        new ClassVisitor(Opcodes.ASM9) {
          @Override
          public MethodVisitor visitMethod(
              int access, String name, String desc, String sig, String[] ex) {
            final int[] counts = new int[2];
            out.put(name + desc, counts);
            if (!out.containsKey(name)) {
              out.put(name, counts);
            }
            return new MethodVisitor(Opcodes.ASM9) {
              // Targets of forward jumps not reached yet: a write before one is conditional.
              private final java.util.Set<Label> pending = new java.util.HashSet<Label>();

              @Override
              public void visitJumpInsn(int opcode, Label label) {
                pending.add(label);
              }

              @Override
              public void visitLabel(Label label) {
                pending.remove(label);
              }

              @Override
              public void visitFieldInsn(int opcode, String owner, String field, String d) {
                if (opcode == Opcodes.PUTFIELD && volatileFields.contains(field)) {
                  counts[pending.isEmpty() ? 0 : 1]++;
                }
              }
            };
          }
        },
        0);
    return out;
  }
}

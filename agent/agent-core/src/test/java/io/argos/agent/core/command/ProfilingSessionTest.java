/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.command;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.core.guard.RetransformLimiter;
import io.argos.agent.core.transport.RemoteDispatcher;
import io.argos.proto.v1.AgentEventType;
import io.argos.proto.v1.AgentMessage;
import io.argos.proto.v1.ConfigApplyResult;
import io.argos.proto.v1.ConfigPush;
import io.argos.proto.v1.RejectCode;
import io.argos.proto.v1.RejectedKey;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Profiling sessions on the agent (F-A18, ADR-0010 C-279 (6)): temporary custom method items pushed
 * with a TTL, gated and checked like custom methods (SEC-25, T-AG-046), never configuration, and
 * reverted by the agent's own timer when the TTL ends (no server involved).
 */
@Tag("req:F-A18")
@Tag("req:SEC-25")
class ProfilingSessionTest {
  private static final String TARGET = "org.junit.jupiter.api.Tag";
  private static final String METHODS = "instrumentation.profiling.methods";
  private static final String TTL = "instrumentation.profiling.ttl-seconds";

  @TempDir File dir;
  private RemoteFixture fixture;
  private final AtomicLong millis = new AtomicLong(1_000_000L);
  private final RetransformLimiter limiter =
      new RetransformLimiter(
          new RetransformLimiter.Clock() {
            @Override
            public long millis() {
              return millis.get();
            }
          });
  private final List<String> events = new CopyOnWriteArrayList<String>();

  @AfterEach
  void restore() {
    CustomMethodPolicy.install(null);
    if (fixture != null) {
      fixture.close();
    }
  }

  private static Map<String, String> allowProfiling(String... more) {
    Map<String, String> properties = RemoteFixture.required();
    StringBuilder allow = new StringBuilder("[\"sampling.**\", \"instrumentation.profiling.*\"");
    for (String key : more) {
      allow.append(", ").append(key);
    }
    properties.put("argos.remote-config.allow", allow.append(']').toString());
    return properties;
  }

  private ConfigPushApplier applier(RemoteFixture f, RetransformerTest.FakeInstrumentation inst) {
    ConfigPushApplier applier =
        new ConfigPushApplier(
            f.config,
            f.applier,
            null,
            f.clock(),
            f.control,
            new Retransformer(inst.proxy(), limiter, f.clock()));
    applier.events(
        new RuntimeApplier.Events() {
          @Override
          public void event(AgentEventType type, String module, String detail) {
            events.add(type.name() + "|" + module + "|" + detail);
          }
        });
    return applier;
  }

  private static ConfigPush start(String id, String methods, String ttl) {
    ConfigPush.Builder push = ConfigPush.newBuilder().setChangeId(id).putValues(METHODS, methods);
    if (ttl != null) {
      push.putValues(TTL, ttl);
    }
    return push.build();
  }

  @Test
  @DisplayName(
      "T-AG-082e a profiling push starts a session: both keys applied, its items join the custom"
          + " method policy after the custom methods, classes retransformed, and it is not"
          + " configuration (overlay, value in force and hash unchanged)")
  void startIsNotConfiguration() throws Exception {
    RemoteFixture f = new RemoteFixture(dir, allowProfiling("instrumentation.custom-methods"));
    fixture = f;
    RetransformerTest.FakeInstrumentation inst =
        new RetransformerTest.FakeInstrumentation(RetransformerTest.copiesOfTarget(3));
    ConfigPushApplier applier = applier(f, inst);
    String hashBefore = f.config.configHash();

    ConfigApplyResult result = applier.apply(start("s-1", "[" + TARGET + "#value]", "120"));

    assertThat(result.getAppliedKeysList()).containsExactlyInAnyOrder(METHODS, TTL);
    assertThat(result.getRejectedList()).isEmpty();
    assertThat(result.getRetransformedClasses()).isEqualTo(3);
    assertThat(result.getEffectiveConfigHash()).isEqualTo(hashBefore);
    assertThat(f.config.configHash()).isEqualTo(hashBefore);
    assertThat(f.config.state().overlay()).doesNotContainKeys(METHODS, TTL);
    assertThat(f.config.config().instrumentationProfilingMethods()).isEmpty();
    assertThat(applier.profilingActive()).isTrue();
    assertThat(applier.profiling().id()).isEqualTo("s-1");
    assertThat(CustomMethodPolicy.current().activeItems()).hasSize(1);
    assertThat(CustomMethodPolicy.current().items().get(0).methodGlob()).isEqualTo("value");
    assertThat(applier.profilingDiagnostics())
        .containsEntry(ProfilingSession.EXTRA_ACTIVE, true)
        .containsEntry(ProfilingSession.EXTRA_ITEMS, 1L)
        .containsEntry(ProfilingSession.EXTRA_REMAINING, 120L);
  }

  @Test
  @DisplayName(
      "T-AG-082f the TTL ends on the agent's own timer without any server: the dispatcher reverts"
          + " the session (advice removed even within the retransform minute), the policy is the"
          + " custom methods again and PROFILING_ENDED carries the session id and ttl")
  void ttlRevertWithoutServer() throws Exception {
    RemoteFixture f = new RemoteFixture(dir, allowProfiling());
    fixture = f;
    RetransformerTest.FakeInstrumentation inst =
        new RetransformerTest.FakeInstrumentation(RetransformerTest.copiesOfTarget(2));
    ConfigPushApplier applier = applier(f, inst);
    CommandDispatcher dispatcher =
        new CommandDispatcher(
            Collections.<io.argos.proto.v1.CommandType, CommandHandler>emptyMap(),
            applier,
            null,
            f.clock(),
            null);
    Sink sink = new Sink();
    dispatcher.configPush(start("s-ttl", "[" + TARGET + "#*]", "60"), sink);
    dispatcher.runPending();
    assertThat(sink.results())
        .singleElement()
        .satisfies(r -> assertThat(r.getRejectedList()).isEmpty());
    assertThat(applier.profilingActive()).isTrue();
    assertThat(inst.calls).hasSize(1);
    assertThat(dispatcher.profilingWaitMillis()).isBetween(59_000L, 60_001L);

    f.nanos.addAndGet(TimeUnit.SECONDS.toNanos(59));
    dispatcher.runPending();
    assertThat(applier.profilingActive()).as("one second left").isTrue();

    f.nanos.addAndGet(TimeUnit.SECONDS.toNanos(1));
    assertThat(dispatcher.profilingWaitMillis()).isZero();
    dispatcher.runPending();
    assertThat(applier.profilingActive()).isFalse();
    assertThat(dispatcher.profilingWaitMillis()).isEqualTo(-1L);
    assertThat(inst.calls).as("revert retransformed within the minute").hasSize(2);
    assertThat(CustomMethodPolicy.current().isEmpty()).isTrue();
    assertThat(events).containsExactly("PROFILING_ENDED|profiling|s-ttl ttl");
    assertThat(applier.profilingDiagnostics())
        .containsEntry(ProfilingSession.EXTRA_ACTIVE, false)
        .containsEntry(ProfilingSession.EXTRA_ENDED, 1L);
  }

  @Test
  @DisplayName(
      "T-AG-082g an empty list stops the session early, within the retransform minute (a revert is"
          + " never refused); a second start within the minute is refused LIMIT_EXCEEDED and the"
          + " running session stays")
  void stopAndLimit() throws Exception {
    RemoteFixture f = new RemoteFixture(dir, allowProfiling());
    fixture = f;
    RetransformerTest.FakeInstrumentation inst =
        new RetransformerTest.FakeInstrumentation(RetransformerTest.copiesOfTarget(2));
    ConfigPushApplier applier = applier(f, inst);
    assertThat(applier.apply(start("s-1", "[" + TARGET + "#value]", null)).getRejectedList())
        .isEmpty();
    assertThat(applier.profiling().deadlineNanos() - f.nanos.get())
        .as("default ttl 600 s")
        .isEqualTo(TimeUnit.SECONDS.toNanos(600));

    ConfigApplyResult again = applier.apply(start("s-2", "[" + TARGET + "#*]", "60"));
    assertThat(again.getAppliedKeysList()).isEmpty();
    assertThat(again.getRejectedList())
        .extracting(RejectedKey::getCode)
        .containsOnly(RejectCode.LIMIT_EXCEEDED);
    assertThat(again.getRejected(0).getMessage()).startsWith("retransform_limit: ");
    assertThat(applier.profiling().id()).isEqualTo("s-1");

    ConfigApplyResult stop = applier.apply(start("stop-1", "[]", null));
    assertThat(stop.getAppliedKeysList()).containsExactly(METHODS);
    assertThat(stop.getRejectedList()).isEmpty();
    assertThat(applier.profilingActive()).isFalse();
    assertThat(CustomMethodPolicy.current().isEmpty()).isTrue();
    assertThat(inst.calls).hasSize(2);
    assertThat(events).as("an early stop is answered by its ConfigApplyResult").isEmpty();
  }

  @Test
  @DisplayName(
      "T-AG-082h refusals reject both keys together: not in the allow list NOT_ALLOWED, a forbidden"
          + " prefix FORBIDDEN_PATTERN, a suffix, more than 50 items, a TTL out of 60-1,800 s or a"
          + " TTL alone INVALID_VALUE; nothing is retransformed and no session starts")
  void refusals() throws Exception {
    RemoteFixture f = new RemoteFixture(dir, RemoteFixture.required());
    fixture = f;
    RetransformerTest.FakeInstrumentation inst =
        new RetransformerTest.FakeInstrumentation(RetransformerTest.copiesOfTarget(1));
    ConfigApplyResult notAllowed =
        applier(f, inst).apply(start("n", "[" + TARGET + "#value]", "120"));
    assertThat(notAllowed.getRejectedList())
        .extracting(RejectedKey::getCode)
        .containsOnly(RejectCode.NOT_ALLOWED);
    assertThat(notAllowed.getRejectedList()).hasSize(2);
    f.close();

    RemoteFixture g = new RemoteFixture(dir, allowProfiling());
    fixture = g;
    ConfigPushApplier applier = applier(g, inst);
    assertRefused(
        applier.apply(start("p", "[com.example.A#a, java.lang.String#*]", "120")),
        RejectCode.FORBIDDEN_PATTERN,
        "forbidden_pattern: item 2 starts with the forbidden prefix java.");
    assertRefused(
        applier.apply(start("s", "[" + TARGET + "#value|true]", "120")),
        RejectCode.INVALID_VALUE,
        ConfigPushApplier.PROFILING_SUFFIX);
    StringBuilder many = new StringBuilder("[");
    for (int i = 0; i < 51; i++) {
      many.append(i == 0 ? "" : ", ").append("com.example.C").append(i).append("#m");
    }
    assertRefused(
        applier.apply(start("m", many.append(']').toString(), "120")),
        RejectCode.INVALID_VALUE,
        "invalid_value: ");
    assertRefused(
        applier.apply(start("t", "[" + TARGET + "#value]", "59")),
        RejectCode.INVALID_VALUE,
        "invalid_value: ");
    assertRefused(
        applier.apply(start("t2", "[" + TARGET + "#value]", "1801")),
        RejectCode.INVALID_VALUE,
        "invalid_value: ");
    ConfigApplyResult ttlAlone =
        applier.apply(ConfigPush.newBuilder().setChangeId("a").putValues(TTL, "120").build());
    assertThat(ttlAlone.getRejectedList())
        .singleElement()
        .satisfies(
            r -> {
              assertThat(r.getKey()).isEqualTo(TTL);
              assertThat(r.getMessage()).isEqualTo(ConfigPushApplier.PROFILING_TTL_ALONE);
            });
    assertThat(inst.calls).isEmpty();
    assertThat(applier.profilingActive()).isFalse();
  }

  private static void assertRefused(ConfigApplyResult result, RejectCode code, String message) {
    assertThat(result.getAppliedKeysList()).isEmpty();
    assertThat(result.getRejectedList()).hasSize(2);
    assertThat(result.getRejectedList()).extracting(RejectedKey::getCode).containsOnly(code);
    assertThat(result.getRejected(0).getMessage()).startsWith(message);
  }

  @Test
  @DisplayName(
      "T-AG-082i a ServerHello config never carries a session: profiling keys in it are refused"
          + " NOT_ALLOWED and a running session survives the Hello (and its overlay replacement)")
  void helloLeavesSessionAlone() throws Exception {
    RemoteFixture f = new RemoteFixture(dir, allowProfiling());
    fixture = f;
    RetransformerTest.FakeInstrumentation inst =
        new RetransformerTest.FakeInstrumentation(RetransformerTest.copiesOfTarget(1));
    ConfigPushApplier applier = applier(f, inst);
    applier.apply(start("s-1", "[" + TARGET + "#value]", "300"));
    Map<String, String> hello = new HashMap<String, String>();
    hello.put(METHODS, "[" + TARGET + "#*]");
    hello.put("sampling.profile.normal-rate", "0.5");

    List<RejectedKey> rejected = applier.applyHello(hello);

    assertThat(rejected)
        .singleElement()
        .satisfies(
            r -> {
              assertThat(r.getKey()).isEqualTo(METHODS);
              assertThat(r.getCode()).isEqualTo(RejectCode.NOT_ALLOWED);
            });
    assertThat(f.config.state().overlay()).containsOnlyKeys("sampling.profile.normal-rate");
    assertThat(applier.profilingActive()).isTrue();
    assertThat(applier.profiling().id()).isEqualTo("s-1");
    assertThat(CustomMethodPolicy.current().items().get(0).methodGlob()).isEqualTo("value");
  }

  /** Collects {@code ConfigApplyResult}s. */
  static final class Sink implements RemoteDispatcher.ResultSink {
    final List<AgentMessage> messages = new CopyOnWriteArrayList<AgentMessage>();

    @Override
    public void send(AgentMessage message) {
      messages.add(message);
    }

    List<ConfigApplyResult> results() {
      List<ConfigApplyResult> out = new ArrayList<ConfigApplyResult>();
      for (AgentMessage m : messages) {
        if (m.hasConfigApplyResult()) {
          out.add(m.getConfigApplyResult());
        }
      }
      return out;
    }
  }
}

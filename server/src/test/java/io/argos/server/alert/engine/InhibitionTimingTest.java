/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.argos.server.alert.api.AlertNotification;
import io.argos.server.alert.api.NotificationSink;
import io.argos.server.alert.metric.AlertSampleIntake;
import io.argos.server.alert.templates.TemplateService;
import io.argos.server.auth.AuthTestProperties;
import io.argos.server.realtime.RealtimeBus;
import io.argos.server.session.SessionRegistry;
import io.argos.server.session.api.InstanceState;
import io.argos.server.session.api.InstanceStateChange;
import io.argos.server.storage.postgres.alert.routing.RoutingRepository;
import io.argos.server.storage.postgres.alert.routing.RoutingRepository.InhibitionRow;
import io.argos.server.storage.postgres.alert.routing.RoutingRepository.PolicyRow;
import io.argos.server.storage.postgres.alert.rule.AlertEventRepository;
import io.argos.server.storage.postgres.alert.rule.AlertEventRepository.EventRow;
import io.argos.server.storage.postgres.alert.rule.AlertRuleRepository;
import io.argos.server.storage.postgres.alert.rule.AlertRuleRepository.AlertRuleRow;
import io.argos.server.storage.postgres.alert.rule.AlertStateRepository;
import io.argos.server.storage.postgres.alert.rule.MuteRepository;
import io.argos.server.storage.query.DictionaryNames;
import io.argos.server.storage.query.lookup.AppDirectory;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

/**
 * Inhibition and routing in the engine's notify path (ADR-0010 C-274 (2), (3)) with stubbed stores:
 * two event-driven {@code instance_state} rules of one application, the first labelled {@code
 * role=source}, the second {@code role=target}, and the recommended inhibition (same app, env and
 * instance). The state machine and the history are not changed by inhibition; only the
 * notifications are held, recorded in {@code alert_events.inhibited_by}, and released once.
 */
@Tag("req:F-S17")
@Tag("req:F-S25")
class InhibitionTimingTest {

  private static final UUID CH = UUID.randomUUID();
  private static final UUID POLICY_CH = UUID.randomUUID();
  private static final int INSTANCE = 7;

  private final AtomicLong now = new AtomicLong(1_800_000_000_000L);
  private final Clock clock =
      new Clock() {
        @Override
        public ZoneId getZone() {
          return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
          return this;
        }

        @Override
        public Instant instant() {
          return Instant.ofEpochMilli(now.get());
        }
      };

  private final List<AlertNotification> sent = new CopyOnWriteArrayList<>();
  private final List<EventRow> events = new CopyOnWriteArrayList<>();
  private final AtomicReference<List<AlertRuleRow>> live = new AtomicReference<>();
  private final UUID source = UUID.randomUUID();
  private final UUID target = UUID.randomUUID();
  private final UUID policy = UUID.randomUUID();
  private AlertEngine engine;

  private static String rule(String name, String role, boolean enabled) {
    return "{\"name\":\""
        + name
        + "\",\"enabled\":"
        + enabled
        + ",\"target\":{\"app_id\":1,\"env\":\"prod\",\"type\":\"instance\"},"
        + "\"metric\":\"instance_state\",\"condition\":{\"operator\":\">=\",\"critical\":1},"
        + "\"channels\":{\"warn\":[],\"critical\":[\""
        + CH
        + "\"]},\"labels\":{\"role\":\""
        + role
        + "\"}}";
  }

  private static AlertRuleRow row(UUID id, String spec, boolean enabled) {
    Instant t = Instant.parse("2026-12-01T00:00:00Z");
    return new AlertRuleRow(id, 1, "prod", "r", null, enabled, spec, null, t, t, 1, null);
  }

  private void rules(boolean sourceEnabled) {
    live.set(
        List.of(
            row(source, rule("node down", "source", sourceEnabled), sourceEnabled),
            row(target, rule("instance down (team)", "target", true), true)));
  }

  @BeforeEach
  void start() {
    rules(true);
    AlertRuleRepository ruleStore = mock(AlertRuleRepository.class);
    when(ruleStore.listLive()).thenAnswer(i -> live.get());
    AlertStateRepository stateStore = mock(AlertStateRepository.class);
    when(stateStore.loadAll()).thenReturn(List.of());
    AlertEventRepository eventStore = mock(AlertEventRepository.class);
    doAnswer(
            i -> {
              events.add(i.getArgument(0));
              return null;
            })
        .when(eventStore)
        .insert(any());
    MuteRepository mutes = mock(MuteRepository.class);
    when(mutes.current(any())).thenReturn(List.of());
    AppDirectory apps = mock(AppDirectory.class);
    when(apps.app(anyInt()))
        .thenReturn(Optional.of(new AppDirectory.AppInfo(1, "shop", "prod", 1000, 500, "retail")));
    when(apps.instances(anyCollection()))
        .thenReturn(
            Map.of(
                INSTANCE, new AppDirectory.InstanceInfo(INSTANCE, 1, "shop-1", null, null, null)));
    when(apps.goneInstances(anyCollection())).thenReturn(Set.of());
    when(apps.removedInstances(anyCollection())).thenReturn(Set.of());
    RoutingRepository routing = mock(RoutingRepository.class);
    Instant t = Instant.parse("2026-12-01T00:00:00Z");
    when(routing.policies())
        .thenReturn(
            List.of(
                new PolicyRow(
                    policy,
                    0,
                    "targets to on-call",
                    true,
                    "{\"name\":\"targets to on-call\",\"matchers\":[{\"label\":\"role\",\"op\":\"=\","
                        + "\"value\":\"target\"}],\"channels\":[\""
                        + POLICY_CH
                        + "\"]}",
                    1,
                    null,
                    t,
                    null,
                    t,
                    null)));
    when(routing.inhibitions())
        .thenReturn(
            List.of(
                new InhibitionRow(
                    UUID.randomUUID(),
                    "source holds target",
                    true,
                    "{\"name\":\"source holds target\",\"source\":[{\"label\":\"role\",\"op\":\"=\","
                        + "\"value\":\"source\"}],\"target\":[{\"label\":\"role\",\"op\":\"=\","
                        + "\"value\":\"target\"}],\"equal\":[\"app\",\"env\",\"instance\"]}",
                    1,
                    null,
                    t,
                    null,
                    t,
                    null)));
    @SuppressWarnings("unchecked")
    ObjectProvider<RealtimeBus> bus = mock(ObjectProvider.class);
    NotificationSink sink = sent::add;
    engine =
        new AlertEngine(
            AuthTestProperties.of(
                Map.of(
                    "argos.alert.recommended-rules.enabled", "false",
                    "argos.alert.group-window", "0s")),
            clock,
            new SimpleMeterRegistry(),
            ruleStore,
            stateStore,
            eventStore,
            mutes,
            apps,
            mock(DictionaryNames.class),
            mock(SessionRegistry.class),
            null,
            new AlertSampleIntake(clock, new SimpleMeterRegistry()),
            mock(TemplateService.class),
            List.of(sink),
            bus,
            routing);
    engine.start();
    engine.evaluateNow();
  }

  @AfterEach
  void stop() {
    engine.stop();
  }

  private void instance(InstanceState from, InstanceState to) {
    now.addAndGet(1_000);
    engine.onInstanceState(
        new InstanceStateChange(INSTANCE, 1, "prod", from, to, Set.of(), clock.instant()));
    engine.evaluateNow();
  }

  private EventRow event(UUID rule, String to) {
    return events.stream()
        .filter(e -> e.ruleId().equals(rule) && e.toState().equals(to))
        .reduce((a, b) -> b)
        .orElseThrow(() -> new AssertionError(rule + " " + to + " in " + events));
  }

  private List<AlertNotification> sentFor(UUID rule) {
    return sent.stream().filter(n -> n.items().get(0).ruleId().equals(rule)).toList();
  }

  @Test
  @DisplayName(
      "T-SV-060i held while the source is FIRING or ACKED (state and history kept, inhibited_by ="
          + " the source firing); one notification at the first evaluation after the source"
          + " resolves, to the rule's and the policy's channels; its RESOLVED is then sent")
  void heldThenReleasedOnce() {
    instance(InstanceState.UP, InstanceState.DOWN);
    EventRow sourceFiring = event(source, "FIRING");
    EventRow targetFiring = event(target, "FIRING");
    assertThat(sourceFiring.inhibitedBy()).isNull();
    assertThat(targetFiring.inhibitedBy())
        .as("the target's FIRING row names the source firing")
        .isEqualTo(sourceFiring.id());
    assertThat(engine.state(target, "instance:" + INSTANCE).state()).isEqualTo(AlertState.FIRING);
    assertThat(sentFor(source)).hasSize(1);
    assertThat(sentFor(target)).as("held").isEmpty();
    assertThat(sentFor(source).get(0).items().get(0).labels())
        .containsEntry("app", "shop")
        .containsEntry("app_group", "retail")
        .containsEntry("instance", "shop-1")
        .containsEntry("severity", "critical")
        .containsEntry("target_type", "instance")
        .containsEntry("role", "source");

    now.addAndGet(60_000);
    engine.evaluateNow();
    assertThat(sentFor(target)).as("still held while the source fires").isEmpty();
    UUID ackUser = UUID.randomUUID();
    assertThat(engine.ack(sourceFiring.id(), ackUser, "ops", null))
        .isEqualTo(AlertEngine.AckResult.ACKED);
    now.addAndGet(10_000);
    engine.evaluateNow();
    assertThat(sentFor(target)).as("an ACKED source still holds").isEmpty();

    rules(false);
    engine.reload();
    assertThat(event(source, "RESOLVED").reason()).isEqualTo("rule_disabled");
    now.addAndGet(10_000);
    engine.evaluateNow();
    List<AlertNotification> released = sentFor(target);
    assertThat(released)
        .as("one notification per source of channels: the rule's and the policy's")
        .hasSize(2);
    assertThat(released)
        .allSatisfy(
            n -> {
              assertThat(n.kind()).isEqualTo(AlertNotification.Kind.FIRING);
              assertThat(n.eventIds()).containsExactly(targetFiring.id());
            });
    assertThat(released.stream().map(AlertNotification::policyId))
        .containsExactlyInAnyOrder(null, policy);
    assertThat(
            released.stream()
                .filter(n -> policy.equals(n.policyId()))
                .findFirst()
                .orElseThrow()
                .recipients()
                .channelIds())
        .containsExactly(POLICY_CH);
    UnitState s = engine.state(target, "instance:" + INSTANCE);
    assertThat(s.inhibitedBy()).isNull();
    assertThat(s.firingNotified()).isTrue();

    now.addAndGet(10_000);
    engine.evaluateNow();
    assertThat(sentFor(target)).as("released once").hasSize(2);

    instance(InstanceState.DOWN, InstanceState.UP);
    assertThat(sentFor(target).stream().map(AlertNotification::kind))
        .as("the RESOLVED of a notified firing is sent")
        .contains(AlertNotification.Kind.RESOLVED);
    assertThat(event(target, "RESOLVED").inhibitedBy()).isNull();
  }

  @Test
  @DisplayName(
      "T-SV-060i a target that resolves while still held sends no RESOLVED (its firing was never"
          + " notified); the RESOLVED row keeps inhibited_by; the source's RESOLVED is sent")
  void resolvedWhileHeld() {
    instance(InstanceState.UP, InstanceState.DOWN);
    EventRow sourceFiring = event(source, "FIRING");
    instance(InstanceState.DOWN, InstanceState.UP);
    assertThat(sentFor(source).stream().map(AlertNotification::kind))
        .containsExactly(AlertNotification.Kind.FIRING, AlertNotification.Kind.RESOLVED);
    assertThat(sentFor(target)).isEmpty();
    assertThat(event(target, "RESOLVED").inhibitedBy()).isEqualTo(sourceFiring.id());
    assertThat(engine.state(target, "instance:" + INSTANCE).firingNotified()).isTrue();
    now.addAndGet(10_000);
    engine.evaluateNow();
    assertThat(sentFor(target)).as("nothing released after the resolve").isEmpty();
  }
}

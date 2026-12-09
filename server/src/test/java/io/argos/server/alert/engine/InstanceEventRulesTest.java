/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.argos.server.alert.api.AlertNotification;
import io.argos.server.alert.api.AlertNotification.Item;
import io.argos.server.alert.api.AlertNotification.Severity;
import io.argos.server.alert.api.NotificationSink;
import io.argos.server.alert.metric.AlertSampleIntake;
import io.argos.server.alert.templates.TemplateService;
import io.argos.server.auth.AuthTestProperties;
import io.argos.server.realtime.RealtimeBus;
import io.argos.server.session.SessionRegistry;
import io.argos.server.session.api.InstanceState;
import io.argos.server.session.api.InstanceStateChange;
import io.argos.server.storage.postgres.alert.routing.RoutingRepository;
import io.argos.server.storage.postgres.alert.rule.AlertEventRepository;
import io.argos.server.storage.postgres.alert.rule.AlertEventRepository.EventRow;
import io.argos.server.storage.postgres.alert.rule.AlertRuleRepository;
import io.argos.server.storage.postgres.alert.rule.AlertRuleRepository.AlertRuleRow;
import io.argos.server.storage.postgres.alert.rule.AlertStateRepository;
import io.argos.server.storage.query.DictionaryNames;
import io.argos.server.storage.query.lookup.AppDirectory;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

/**
 * The event rules of the instance states (12 §4.2, §5.3; ADR-0011 C-320, C-321) with stubbed
 * stores: {@code instance_state} fires on DOWN at once, or after its {@code for} when the DOWN
 * lasts (a shorter one leaves no FIRING and no notification); {@code instance_busy} fires a warning
 * on BUSY and resolves with the confirmed cause; STALE fires nothing.
 */
@Tag("req:F-S28")
@Tag("req:C-321")
class InstanceEventRulesTest {

  private static final UUID CH = UUID.randomUUID();
  private static final int INSTANCE = 9;

  private final AtomicLong now =
      new AtomicLong(Instant.parse("2026-12-08T01:00:00Z").toEpochMilli());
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
  private final UUID down = UUID.randomUUID();
  private final UUID downFor30s = UUID.randomUUID();
  private final UUID busy = UUID.randomUUID();
  private AlertEngine engine;

  private static AlertRuleRow row(UUID id, String spec) {
    Instant t = Instant.parse("2026-12-01T00:00:00Z");
    return new AlertRuleRow(id, 1, "prod", "r", null, true, spec, null, t, t, 1, null);
  }

  private static String rule(String name, String metric, String severity, String forDuration) {
    return "{\"name\":\""
        + name
        + "\",\"target\":{\"app_id\":1,\"env\":\"prod\",\"type\":\"instance\"},"
        + "\"metric\":\""
        + metric
        + "\","
        + (forDuration == null ? "" : "\"for\":\"" + forDuration + "\",")
        + "\"condition\":{\"operator\":\">=\",\""
        + severity
        + "\":1},\"channels\":{\"warn\":[\""
        + CH
        + "\"],\"critical\":[\""
        + CH
        + "\"]}}";
  }

  @BeforeEach
  void start() {
    AlertRuleRepository ruleStore = mock(AlertRuleRepository.class);
    when(ruleStore.listLive())
        .thenReturn(
            List.of(
                row(down, rule("down now", "instance_state", "critical", null)),
                row(downFor30s, rule("down 30s", "instance_state", "critical", "30s")),
                row(busy, rule("busy", "instance_busy", "warn", null))));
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
    when(eventStore.find(any())).thenReturn(Optional.empty());
    AppDirectory apps = mock(AppDirectory.class);
    when(apps.app(anyInt()))
        .thenReturn(Optional.of(new AppDirectory.AppInfo(1, "shop", "prod", 1000, 500, "retail")));
    when(apps.instances(anyCollection()))
        .thenReturn(
            Map.of(
                INSTANCE, new AppDirectory.InstanceInfo(INSTANCE, 1, "shop-9", null, null, null)));
    when(apps.goneInstances(anyCollection())).thenReturn(Set.of());
    when(apps.removedInstances(anyCollection())).thenReturn(Set.of());
    RoutingRepository routing = mock(RoutingRepository.class);
    when(routing.policies()).thenReturn(List.of());
    when(routing.inhibitions()).thenReturn(List.of());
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

  private void transition(InstanceState from, InstanceState to, String cause, String confirmed) {
    now.addAndGet(1_000);
    engine.onInstanceState(
        new InstanceStateChange(
            INSTANCE, 1, "prod", from, to, Set.of(), clock.instant(), cause, confirmed));
    engine.evaluateNow();
  }

  private void advance(Duration d) {
    now.addAndGet(d.toMillis());
    engine.evaluateNow();
  }

  private List<String> states(UUID rule) {
    return events.stream().filter(e -> e.ruleId().equals(rule)).map(EventRow::toState).toList();
  }

  private List<Item> items(UUID rule) {
    return sent.stream()
        .flatMap(n -> n.items().stream())
        .filter(i -> i.ruleId().equals(rule))
        .toList();
  }

  @Test
  @DisplayName(
      "T-SV-394d a STALE (suspected down) transition fires no rule: no event row, no notification")
  void staleFiresNothing() {
    transition(InstanceState.UP, InstanceState.STALE, "stream_closed", null);
    advance(Duration.ofSeconds(14));
    assertThat(events).isEmpty();
    assertThat(sent).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-394a,b DOWN fires instance_down at once (for 0); the for: 30s rule waits PENDING and a"
          + " DOWN of 20 s clears without FIRING or notification; a DOWN that lasts 30 s fires it")
  void forDelaysTheEventRule() {
    transition(InstanceState.STALE, InstanceState.DOWN, "stream_closed", null);
    assertThat(states(down)).containsExactly("FIRING");
    assertThat(items(down)).extracting(Item::kind).containsExactly(AlertNotification.Kind.FIRING);
    assertThat(states(downFor30s)).containsExactly("PENDING");
    assertThat(items(downFor30s)).isEmpty();

    advance(Duration.ofSeconds(19));
    transition(InstanceState.DOWN, InstanceState.UP, null, "reconnect");
    assertThat(states(downFor30s)).as("a 20 s DOWN").containsExactly("PENDING", "OK");
    assertThat(items(downFor30s)).as("no notification of the short DOWN").isEmpty();
    assertThat(states(down)).containsExactly("FIRING", "RESOLVED");

    transition(InstanceState.UP, InstanceState.DOWN, "heartbeat_missed", null);
    advance(Duration.ofSeconds(29));
    assertThat(states(downFor30s)).containsExactly("PENDING", "OK", "PENDING");
    advance(Duration.ofSeconds(1));
    assertThat(states(downFor30s)).containsExactly("PENDING", "OK", "PENDING", "FIRING");
    assertThat(items(downFor30s))
        .extracting(Item::kind)
        .containsExactly(AlertNotification.Kind.FIRING);
    assertThat(items(downFor30s).get(0).severity()).isEqualTo(Severity.CRITICAL);
  }

  @Test
  @DisplayName(
      "T-SV-394c instance_busy fires a warning on BUSY and resolves when the instance leaves BUSY;"
          + " the RESOLVED carries the confirmed cause (gc_pause) as its notice; instance_down"
          + " stays quiet")
  void busyFiresAndResolves() {
    transition(InstanceState.UP, InstanceState.BUSY, "gc_pressure", null);
    assertThat(states(busy)).containsExactly("FIRING");
    assertThat(items(busy)).hasSize(1);
    assertThat(items(busy).get(0).severity()).isEqualTo(Severity.WARN);
    advance(Duration.ofSeconds(20));
    transition(InstanceState.BUSY, InstanceState.UP, null, "gc_pause");
    assertThat(states(busy)).containsExactly("FIRING", "RESOLVED");
    assertThat(items(busy))
        .extracting(Item::kind, Item::notice)
        .containsExactly(
            tuple(AlertNotification.Kind.FIRING, null),
            tuple(AlertNotification.Kind.RESOLVED, Item.NOTICE_CONFIRMED_GC_PAUSE));
    assertThat(states(down)).isEmpty();
    assertThat(states(downFor30s)).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-394c BUSY to DOWN (busy_timeout) resolves instance_busy and fires instance_down")
  void busyThenDown() {
    transition(InstanceState.UP, InstanceState.BUSY, "stall", null);
    advance(Duration.ofSeconds(47));
    transition(InstanceState.BUSY, InstanceState.DOWN, "busy_timeout", null);
    assertThat(states(busy)).containsExactly("FIRING", "RESOLVED");
    assertThat(states(down)).containsExactly("FIRING");
    assertThat(items(busy).get(1).notice()).as("no confirmed cause on DOWN").isNull();
  }

  @Test
  @DisplayName("C-320 the confirmed cause maps to a notice; unknown and none give none")
  void confirmedNotice() {
    assertThat(Item.confirmedNotice("gc_pause")).isEqualTo(Item.NOTICE_CONFIRMED_GC_PAUSE);
    assertThat(Item.confirmedNotice("stall")).isEqualTo(Item.NOTICE_CONFIRMED_STALL);
    assertThat(Item.confirmedNotice("reconnect")).isEqualTo(Item.NOTICE_CONFIRMED_RECONNECT);
    assertThat(Item.confirmedNotice("unknown")).isNull();
    assertThat(Item.confirmedNotice(null)).isNull();
    assertThat(
            Grouper.label(
                AlertNotification.Kind.RESOLVED,
                new Item(
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    AlertNotification.Kind.RESOLVED,
                    Severity.WARN,
                    Instant.EPOCH,
                    Map.of(),
                    "m",
                    Map.of(),
                    Item.NOTICE_CONFIRMED_STALL,
                    0,
                    null)))
        .isEqualTo("RESOLVED (STALL CONFIRMED)");
  }
}

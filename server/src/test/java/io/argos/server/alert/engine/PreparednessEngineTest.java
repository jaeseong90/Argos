/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.argos.server.alert.api.AlertNotification;
import io.argos.server.alert.api.AlertNotification.Item;
import io.argos.server.alert.api.AlertTransition;
import io.argos.server.alert.api.NotificationSink;
import io.argos.server.alert.capture.FireCapture;
import io.argos.server.alert.maintenance.MaintenanceFeed;
import io.argos.server.alert.maintenance.MaintenanceWindow;
import io.argos.server.alert.metric.AlertSampleIntake;
import io.argos.server.alert.metric.MetricValue;
import io.argos.server.alert.rule.RuleSpec;
import io.argos.server.alert.templates.TemplateService;
import io.argos.server.auth.AuthTestProperties;
import io.argos.server.realtime.RealtimeBus;
import io.argos.server.session.SessionRegistry;
import io.argos.server.session.api.InstanceState;
import io.argos.server.session.api.InstanceStateChange;
import io.argos.server.storage.postgres.alert.routing.RoutingRepository;
import io.argos.server.storage.postgres.alert.routing.RoutingRepository.PolicyRow;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

/**
 * The outage preparedness of the engine (ADR-0010 C-285 (2) to (4), (6), cross-lane contract) with
 * stubbed stores: maintenance windows hold notifications while evaluation and history go on and end
 * with one "still firing after maintenance" notice; recoveries inside a window; escalation steps,
 * stopped by an acknowledgement and restarted by taking it back; acknowledgement expiry;
 * renotify_max; the evidence capture of a critical firing; the transition listeners.
 */
@Tag("req:F-S17")
@Tag("req:F-S26")
class PreparednessEngineTest {

  private static final UUID CH = UUID.randomUUID();
  private static final UUID ESC1 = UUID.randomUUID();
  private static final UUID ESC2 = UUID.randomUUID();
  private static final int INSTANCE = 7;

  private final AtomicLong now =
      new AtomicLong(Instant.parse("2026-12-07T01:00:00Z").toEpochMilli());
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
  private final List<FireCapture> captures = new CopyOnWriteArrayList<>();
  private final List<AlertTransition> transitions = new CopyOnWriteArrayList<>();
  private final AtomicReference<Double> crashes = new AtomicReference<>(0.0);
  private final UUID down = UUID.randomUUID();
  private final UUID crash = UUID.randomUUID();
  private final FakeFeed feed = new FakeFeed();
  private AlertEngine engine;

  private static AlertRuleRow row(UUID id, String spec) {
    Instant t = Instant.parse("2026-12-01T00:00:00Z");
    return new AlertRuleRow(id, 1, "prod", "r", null, true, spec, null, t, t, 1, null);
  }

  @BeforeEach
  void start() {
    String downRule =
        "{\"name\":\"instance down\",\"target\":{\"app_id\":1,\"env\":\"prod\","
            + "\"type\":\"instance\"},\"metric\":\"instance_state\","
            + "\"condition\":{\"operator\":\">=\",\"critical\":1},"
            + "\"channels\":{\"warn\":[],\"critical\":[\""
            + CH
            + "\"]},\"on_fire_capture\":\"thread_dump\",\"declare_incident\":\"on_critical\"}";
    String crashRule =
        "{\"name\":\"crashes\",\"target\":{\"app_id\":1,\"env\":\"prod\",\"type\":\"app\"},"
            + "\"metric\":\"jvm_crashes\",\"window\":\"10m\","
            + "\"condition\":{\"operator\":\">=\",\"critical\":1},\"renotify_interval\":\"5m\","
            + "\"renotify_max\":2,\"channels\":{\"warn\":[],\"critical\":[\""
            + CH
            + "\"]}}";
    AlertRuleRepository ruleStore = mock(AlertRuleRepository.class);
    when(ruleStore.listLive()).thenReturn(List.of(row(down, downRule), row(crash, crashRule)));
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
                INSTANCE, new AppDirectory.InstanceInfo(INSTANCE, 1, "shop-1", null, null, null)));
    when(apps.goneInstances(anyCollection())).thenReturn(Set.of());
    when(apps.removedInstances(anyCollection())).thenReturn(Set.of());
    RoutingRepository routing = mock(RoutingRepository.class);
    Instant t = Instant.parse("2026-12-01T00:00:00Z");
    when(routing.policies())
        .thenReturn(
            List.of(
                new PolicyRow(
                    UUID.randomUUID(),
                    0,
                    "escalate",
                    true,
                    "{\"name\":\"escalate\",\"matchers\":[{\"label\":\"rule\",\"op\":\"=\","
                        + "\"value\":\"crashes\"}],\"channels\":[],\"escalation\":["
                        + "{\"after_minutes\":5,\"channels\":[\""
                        + ESC1
                        + "\"]},{\"after_minutes\":15,\"channels\":[\""
                        + ESC2
                        + "\"]}]}",
                    1,
                    null,
                    t,
                    null,
                    t,
                    null)));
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
    engine.crashCounts(r -> MetricValue.of(crashes.get()));
    engine.maintenanceFeed(feed);
    engine.captureSink(captures::add);
    engine.transitionListeners(() -> List.of(transitions::add));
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

  private void advance(Duration d) {
    now.addAndGet(d.toMillis());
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

  private MaintenanceWindow window(Instant from, Instant to) {
    return new MaintenanceWindow(
        UUID.randomUUID(),
        "release 42",
        null,
        MaintenanceWindow.Origin.MAINTENANCE,
        new MaintenanceWindow.Scope(
            false, List.of(1), List.of(), List.of(), List.of(), List.of(), List.of()),
        MaintenanceWindow.Schedule.once(from, to),
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        1);
  }

  @Test
  @DisplayName(
      "T-SV-080a a maintenance window holds the firing (FIRING row kept with maintenance_id, no"
          + " notification); at the window's end one 'still firing after maintenance' notice, once;"
          + " start and end events once; the later RESOLVED is sent")
  void maintenanceHoldsThenNotifiesOnce() {
    MaintenanceWindow w =
        window(clock.instant().minusSeconds(60), clock.instant().plusSeconds(3600));
    feed.set(w);
    engine.evaluateNow();
    assertThat(feed.calls).containsExactly("start:" + w.id());
    instance(InstanceState.UP, InstanceState.DOWN);
    EventRow firing = event(down, "FIRING");
    assertThat(firing.maintenanceId()).isEqualTo(w.id());
    assertThat(engine.state(down, "instance:" + INSTANCE).state()).isEqualTo(AlertState.FIRING);
    assertThat(sentFor(down)).as("held by the window").isEmpty();
    assertThat(engine.activeAlerts())
        .anySatisfy(a -> assertThat(a.maintenanceId()).isEqualTo(w.id()));

    advance(Duration.ofMinutes(10));
    assertThat(sentFor(down)).as("still held").isEmpty();

    feed.endNow(w.id(), clock.instant());
    advance(Duration.ofSeconds(10));
    assertThat(feed.calls).containsExactly("start:" + w.id(), "end:" + w.id());
    List<AlertNotification> after = sentFor(down);
    assertThat(after).hasSize(1);
    Item item = after.get(0).items().get(0);
    assertThat(item.notice()).isEqualTo(Item.NOTICE_AFTER_MAINTENANCE);
    assertThat(after.get(0).kind())
        .as("the first notification of a firing that began inside the window")
        .isEqualTo(AlertNotification.Kind.FIRING);
    assertThat(item.variables().get("ack_link"))
        .endsWith("/alerts?alert=" + firing.id() + "&action=ack");

    advance(Duration.ofSeconds(10));
    assertThat(sentFor(down)).as("once").hasSize(1);
    instance(InstanceState.DOWN, InstanceState.UP);
    assertThat(sentFor(down).stream().map(AlertNotification::kind))
        .contains(AlertNotification.Kind.RESOLVED);
  }

  @Test
  @DisplayName(
      "T-SV-080b a firing that began and resolved inside a window sends nothing (the RESOLVED row"
          + " keeps maintenance_id); a firing notified before the window gets its RESOLVED inside"
          + " it")
  void recoveriesInsideWindow() {
    MaintenanceWindow w =
        window(clock.instant().minusSeconds(60), clock.instant().plusSeconds(3600));
    feed.set(w);
    engine.evaluateNow();
    instance(InstanceState.UP, InstanceState.DOWN);
    instance(InstanceState.DOWN, InstanceState.UP);
    assertThat(sentFor(down)).isEmpty();
    assertThat(event(down, "RESOLVED").maintenanceId()).isEqualTo(w.id());

    feed.set();
    engine.evaluateNow();
    instance(InstanceState.UP, InstanceState.DOWN);
    assertThat(sentFor(down)).hasSize(1);
    feed.set(window(clock.instant().minusSeconds(1), clock.instant().plusSeconds(3600)));
    engine.evaluateNow();
    instance(InstanceState.DOWN, InstanceState.UP);
    assertThat(sentFor(down).stream().map(AlertNotification::kind))
        .containsExactly(AlertNotification.Kind.FIRING, AlertNotification.Kind.RESOLVED);
  }

  @Test
  @DisplayName("T-SV-080c an alert acknowledged inside the window gets no notice at its end")
  void ackedInsideWindow() {
    MaintenanceWindow w =
        window(clock.instant().minusSeconds(60), clock.instant().plusSeconds(3600));
    feed.set(w);
    engine.evaluateNow();
    instance(InstanceState.UP, InstanceState.DOWN);
    EventRow firing = event(down, "FIRING");
    assertThat(engine.ack(firing.id(), UUID.randomUUID(), "ops", null))
        .isEqualTo(AlertEngine.AckResult.ACKED);
    feed.endNow(w.id(), clock.instant());
    advance(Duration.ofSeconds(10));
    assertThat(sentFor(down)).isEmpty();
    assertThat(engine.state(down, "instance:" + INSTANCE).maintenanceId()).isNull();
  }

  @Test
  @DisplayName(
      "T-SV-081a escalation steps go out after their delay to the step's channels with the step"
          + " number; an acknowledgement stops them, taking it back restarts the clock")
  void escalation() {
    crashes.set(1.0);
    engine.evaluateNow();
    assertThat(sentFor(crash)).hasSize(1);
    advance(Duration.ofMinutes(5));
    List<AlertNotification> steps = escalations();
    assertThat(steps).hasSize(1);
    assertThat(steps.get(0).escalationStep()).isEqualTo(1);
    assertThat(steps.get(0).recipients().channelIds()).containsExactly(ESC1);
    assertThat(steps.get(0).items().get(0).escalationStep()).isEqualTo(1);

    UUID firing = engine.state(crash, "app").eventId();
    assertThat(engine.ack(firing, UUID.randomUUID(), "ops", null))
        .isEqualTo(AlertEngine.AckResult.ACKED);
    advance(Duration.ofMinutes(20));
    assertThat(escalations()).as("stopped by the acknowledgement").hasSize(1);

    assertThat(engine.unack(firing)).isEqualTo(AlertEngine.UnackResult.UNACKED);
    assertThat(event(crash, "FIRING").reason()).isEqualTo("unacked");
    advance(Duration.ofMinutes(10));
    assertThat(escalations()).as("the clock restarted at the un-ack").hasSize(1);
    advance(Duration.ofMinutes(6));
    assertThat(escalations()).hasSize(2);
    assertThat(escalations().get(1).recipients().channelIds()).containsExactly(ESC2);
    assertThat(escalations().get(1).escalationStep()).isEqualTo(2);
  }

  private List<AlertNotification> escalations() {
    List<AlertNotification> out = new ArrayList<>();
    for (AlertNotification n : sentFor(crash)) {
      if (Item.NOTICE_ESCALATION.equals(n.items().get(0).notice())) {
        out.add(n);
      }
    }
    return out;
  }

  @Test
  @DisplayName(
      "T-SV-082a renotify_max ends the renotifications of a firing; each carries its repeat number")
  void renotifyMax() {
    crashes.set(1.0);
    engine.evaluateNow();
    for (int i = 0; i < 4; i++) {
      advance(Duration.ofMinutes(5));
    }
    List<Integer> repeats =
        sentFor(crash).stream()
            .filter(n -> n.items().get(0).notice() == null)
            .filter(n -> n.kind() == AlertNotification.Kind.RENOTIFY)
            .map(n -> n.items().get(0).repeat())
            .toList();
    assertThat(repeats).containsExactly(1, 2);
    assertThat(sentFor(crash).stream().filter(n -> n.title().contains("(repeat #2)"))).hasSize(1);
  }

  @Test
  @DisplayName(
      "T-SV-082b an acknowledgement with an expiry turns back to FIRING when it expires (reason"
          + " ack_expired) with an 'ACK expired' notice")
  void ackExpiry() {
    instance(InstanceState.UP, InstanceState.DOWN);
    EventRow firing = event(down, "FIRING");
    Instant expires = clock.instant().plus(Duration.ofHours(1));
    assertThat(engine.ack(firing.id(), UUID.randomUUID(), "ops", null, expires))
        .isEqualTo(AlertEngine.AckResult.ACKED);
    assertThat(event(down, "ACKED").ackExpiresAt()).isEqualTo(expires);
    advance(Duration.ofMinutes(59));
    assertThat(engine.state(down, "instance:" + INSTANCE).state()).isEqualTo(AlertState.ACKED);
    advance(Duration.ofMinutes(2));
    assertThat(engine.state(down, "instance:" + INSTANCE).state()).isEqualTo(AlertState.FIRING);
    assertThat(event(down, "FIRING").reason()).isEqualTo("ack_expired");
    assertThat(sentFor(down))
        .anySatisfy(n -> assertThat(n.items().get(0).notice()).isEqualTo(Item.NOTICE_ACK_EXPIRED));
  }

  @Test
  @DisplayName(
      "T-SV-083a a critical firing asks for its evidence once (the unit's instance); inside a"
          + " window the request says so; the transition listeners get the stored transitions with"
          + " declare_incident")
  void captureAndListeners() {
    instance(InstanceState.UP, InstanceState.DOWN);
    assertThat(captures).hasSize(1);
    FireCapture c = captures.get(0);
    assertThat(c.instanceId()).isEqualTo(INSTANCE);
    assertThat(c.mode()).isEqualTo(RuleSpec.Capture.THREAD_DUMP);
    assertThat(c.heldByMaintenance()).isFalse();
    assertThat(c.eventId()).isEqualTo(event(down, "FIRING").id());
    advance(Duration.ofMinutes(10));
    assertThat(captures).as("once per firing").hasSize(1);
    await()
        .atMost(5, TimeUnit.SECONDS)
        .until(
            () ->
                transitions.stream()
                    .anyMatch(
                        t ->
                            t.ruleId().equals(down)
                                && "FIRING".equals(t.toState())
                                && t.declareIncident()
                                && "critical".equals(t.severity())));

    instance(InstanceState.DOWN, InstanceState.UP);
    feed.set(window(clock.instant().minusSeconds(1), clock.instant().plusSeconds(3600)));
    engine.evaluateNow();
    instance(InstanceState.UP, InstanceState.DOWN);
    assertThat(captures).hasSize(2);
    assertThat(captures.get(1).heldByMaintenance()).isTrue();
  }

  /** The maintenance windows of a test, with the event bookkeeping the engine relies on. */
  private static final class FakeFeed implements MaintenanceFeed {
    private volatile List<MaintenanceWindow> windows = List.of();
    final List<String> calls = new CopyOnWriteArrayList<>();

    void set(MaintenanceWindow... w) {
      windows = List.of(w);
    }

    void endNow(UUID id, Instant at) {
      windows =
          windows.stream()
              .map(
                  w ->
                      w.id().equals(id)
                          ? copy(
                              w,
                              MaintenanceWindow.Schedule.once(w.schedule().startsAt(), at),
                              w.startEventFor(),
                              w.endEventFor(),
                              at)
                          : w)
              .toList();
    }

    @Override
    public List<MaintenanceWindow> windows() {
      return windows;
    }

    @Override
    public void started(MaintenanceWindow w, Instant occurrenceStart) {
      calls.add("start:" + w.id());
      replace(w.id(), occurrenceStart, null);
    }

    @Override
    public void ended(MaintenanceWindow w, Instant occurrenceStart, Instant endedAt) {
      calls.add("end:" + w.id());
      replace(w.id(), null, occurrenceStart);
    }

    @Override
    public void housekeeping() {}

    private void replace(UUID id, Instant started, Instant ended) {
      windows =
          windows.stream()
              .map(
                  w ->
                      w.id().equals(id)
                          ? copy(
                              w,
                              w.schedule(),
                              started != null ? started : w.startEventFor(),
                              ended != null ? ended : w.endEventFor(),
                              w.endedEarlyAt())
                          : w)
              .toList();
    }

    private static MaintenanceWindow copy(
        MaintenanceWindow w,
        MaintenanceWindow.Schedule schedule,
        Instant started,
        Instant ended,
        Instant endedEarly) {
      return new MaintenanceWindow(
          w.id(),
          w.name(),
          w.reason(),
          w.origin(),
          w.scope(),
          schedule,
          endedEarly,
          w.skipUntil(),
          started,
          ended,
          w.createdBy(),
          w.createdAt(),
          w.updatedBy(),
          w.updatedAt(),
          w.version());
    }
  }
}

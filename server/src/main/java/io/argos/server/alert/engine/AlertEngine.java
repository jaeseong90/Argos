/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.engine;

import io.argos.server.alert.api.AlertNotification;
import io.argos.server.alert.api.AlertNotification.Group;
import io.argos.server.alert.api.AlertNotification.Item;
import io.argos.server.alert.api.AlertNotification.Recipients;
import io.argos.server.alert.api.AlertNotification.Severity;
import io.argos.server.alert.api.AlertNotification.UserTarget;
import io.argos.server.alert.api.AlertTransition;
import io.argos.server.alert.api.AlertTransitionListener;
import io.argos.server.alert.api.AlertUnitEntities;
import io.argos.server.alert.api.ChannelHealthEvent;
import io.argos.server.alert.api.NotificationSink;
import io.argos.server.alert.capture.FireCapture;
import io.argos.server.alert.capture.FireCaptureSink;
import io.argos.server.alert.engine.StateMachine.Change;
import io.argos.server.alert.maintenance.MaintenanceCoverage;
import io.argos.server.alert.maintenance.MaintenanceFeed;
import io.argos.server.alert.maintenance.MaintenanceSchedule;
import io.argos.server.alert.maintenance.MaintenanceWindow;
import io.argos.server.alert.metric.AlertMetric;
import io.argos.server.alert.metric.AlertSampleIntake;
import io.argos.server.alert.metric.ClickHouseProvider;
import io.argos.server.alert.metric.CounterProvider;
import io.argos.server.alert.metric.LogErrorsProvider;
import io.argos.server.alert.metric.MetricProvider;
import io.argos.server.alert.metric.MetricQueries;
import io.argos.server.alert.metric.MetricRequest;
import io.argos.server.alert.metric.MetricRouter;
import io.argos.server.alert.metric.MetricValue;
import io.argos.server.alert.metric.RegistryProvider;
import io.argos.server.alert.metric.SelfProvider;
import io.argos.server.alert.metric.WindowProvider;
import io.argos.server.alert.routing.AlertLabels;
import io.argos.server.alert.routing.Audience;
import io.argos.server.alert.routing.EscalationStep;
import io.argos.server.alert.routing.NotificationPolicy;
import io.argos.server.alert.routing.RoutingConfig;
import io.argos.server.alert.routing.RoutingConfig.ActiveAlertLabels;
import io.argos.server.alert.routing.RoutingConfigs;
import io.argos.server.alert.rule.RuleCodec;
import io.argos.server.alert.rule.RuleDurations;
import io.argos.server.alert.rule.RuleSpec;
import io.argos.server.alert.rule.RuleSpec.TargetType;
import io.argos.server.alert.template.DeepLinks;
import io.argos.server.alert.template.TemplateRenderer;
import io.argos.server.alert.templates.TemplateService;
import io.argos.server.config.ArgosProperties;
import io.argos.server.metricstore.api.MetricQuery;
import io.argos.server.metricstore.api.MetricQueryResult;
import io.argos.server.metricstore.api.MetricQueryService;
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
import io.argos.server.storage.postgres.alert.rule.AlertStateRepository.Preparedness;
import io.argos.server.storage.postgres.alert.rule.AlertStateRepository.StateRow;
import io.argos.server.storage.query.DictionaryNames;
import io.argos.server.storage.query.QueryExecutor;
import io.argos.server.storage.query.lookup.AppDirectory;
import io.argos.server.storage.query.lookup.AppDirectory.AppInfo;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongFunction;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.event.EventListener;

/**
 * The alert engine (12 §5.4, F-S06, F-S17, F-S25, F-S26; WO-25): one thread ({@code
 * argos-alert-eval}) that every second drains the ingest samples into the windows and handles the
 * queued instance state and channel health events, every {@code argos.alert.evaluation-interval}
 * (10 s) evaluates every enabled rule and unit (gates, metric value, {@link StateMachine}),
 * persists the transitions ({@code alert_states}, {@code alert_events}), pushes them on the
 * WebSocket topic {@code alert}, groups the notifications ({@link Grouper}) and hands them to the
 * delivery side ({@link NotificationSink}); every minute it applies the recommended rules to new
 * applications and drops idle windows.
 *
 * <p>Event-driven rules: {@code instance_state} fires when the instance becomes DOWN and resolves
 * when it is up again (12 §5.4: no evaluation; an {@code AgentBye} followed by a reconnect within
 * the 5-minute grace never becomes DOWN, so it never fires, S-17); {@code
 * argos_notification_failures_total} fires on a failing channel ({@link ChannelHealthEvent}) and
 * notifies every other enabled channel (12 §5.5).
 *
 * <p>Routing and inhibition (ADR-0010 C-274): every notification carries its labels ({@link
 * AlertLabels}); its channels are the rule's own of its severity plus those of the matched
 * notification policies, each once, grouped per policy by its {@code group_by}. While an inhibiting
 * alert is FIRING or ACKED, a target's notifications are held (its transitions and history are
 * kept, {@code alert_events.inhibited_by} names the source); at the first evaluation after no
 * source holds it any more a still FIRING target is notified once. A policy's {@code
 * renotify_interval} replaces the rule's for that policy's channels (evaluated rules only, as the
 * rule's own renotify). The {@code channel_failure} self alert keeps its delivery to every other
 * enabled channel and is neither routed nor inhibited.
 *
 * <p>Teams and personal subscriptions (ADR-0010 C-284 (5), (6)): a notification also reaches the
 * teams and users of its matched policies, the teams whose services include its application (by
 * each team's notification settings) and the users whose subscriptions take it, each channel and
 * user once ({@link RoutingConfig#route(Map, List, Audience, Integer, String, Severity,
 * AlertNotification.Kind)}). The people snapshot ({@link Audience}) is read again after a change
 * and at the latest every {@value #AUDIENCE_RELOAD_MS} ms; the delivery side checks every user
 * again at the send.
 *
 * <p>Outage preparedness (ADR-0010 C-285): one place decides whether a notification is held and why
 * ({@link #hold}): a maintenance window that covers the alert first (evaluation, state transitions
 * and history go on, {@code alert_events.maintenance_id} names the window), then an inhibition.
 * When no window covers a still FIRING, unacknowledged alert any more, it gets one "still firing
 * after maintenance" notice ({@link #releaseHeld}). A RESOLVED is sent only when the firing was
 * notified. Escalation steps of the matched policies and the owning teams ({@link #escalate}) go
 * out when an alert stays FIRING without an acknowledgement or a recovery; an acknowledgement can
 * expire ({@link #expireAcks}) or be taken back ({@link #unack}). A rule's {@code renotify_max}
 * ends its renotifications; its {@code on_fire_capture} asks the {@link FireCaptureSink} for
 * evidence once per critical firing. Every stored transition goes to the {@link
 * AlertTransitionListener} beans on a separate thread.
 *
 * <p>Metric query rules (ADR-0011 C-292, C-295 (3)): a {@code metric_query} rule is evaluated every
 * {@value #METRIC_QUERY_INTERVAL_MS} ms on the metric query threads ({@code argos-alert-metric}),
 * which call {@link MetricQueryService} without a principal; the outcome comes back to the engine
 * thread, which keeps one unit per group (at most {@value #MAX_METRIC_GROUPS}) and runs the same
 * state machine, holds, routing, escalation and incident hand-off as for every other unit. The
 * group values become labels of the notification. A failed query changes no unit (the rule shows
 * the error, {@link #metricRuleStatus}); a group missing from a result gets no value (the rule's
 * {@code no_data} policy), and one missing for {@value #METRIC_GROUP_EXPIRY_MS} ms while other
 * groups report resolves ({@code target_gone}) and is dropped.
 *
 * <p>State lives in memory and is restored from {@code alert_states} at the start. Calls from other
 * threads ({@link #ack}, {@link #reload}, {@link #evaluateNow}) run on the engine thread and wait.
 */
public final class AlertEngine implements SmartLifecycle {

  /** Lifecycle phase: after the session monitor, before the collector. */
  public static final int PHASE = SmartLifecycle.DEFAULT_PHASE - 700;

  /** Units per rule at most (instances, services, hosts of one application). */
  public static final int MAX_UNITS_PER_RULE = 200;

  /** The engine thread's tick. */
  static final long TICK_MS = 1_000;

  /** Housekeeping and the recommended rules job. */
  static final long HOUSEKEEPING_MS = 60_000;

  /** How long a call from another thread waits for the engine thread. */
  static final long CALL_TIMEOUT_SECONDS = 10;

  /**
   * The people snapshot (teams, members, team services, subscriptions) is read again at the latest
   * after this long (C-284: membership and team service changes of the team screens reach routing
   * within it; the delivery side checks access and membership again at every send).
   */
  static final long AUDIENCE_RELOAD_MS = 30_000;

  /** Stored transitions queued for the listeners at most (more are dropped and counted). */
  static final int MAX_QUEUED_TRANSITIONS = 10_000;

  /** How often a {@code metric_query} rule is evaluated (ADR-0011 C-295 (3)). */
  public static final long METRIC_QUERY_INTERVAL_MS = 60_000;

  /**
   * Groups of one {@code metric_query} rule evaluated at most (ADR-0011 C-295 (3)): the store
   * returns the groups worst first (descending last value), the rest are not evaluated and the rule
   * shows {@code group_limit}.
   */
  public static final int MAX_METRIC_GROUPS = 500;

  /**
   * {@code metric_query} rules evaluated at most (ADR-0011 C-295 (3)); the API refuses more, and an
   * enabled rule beyond them (by creation) shows {@code rule_limit} and is not evaluated.
   */
  public static final int MAX_METRIC_QUERY_RULES = 200;

  /**
   * A group missing from the results of its rule while other groups report is resolved ({@code
   * target_gone}) and dropped after this long (ADR-0011 C-295 (3)).
   */
  public static final long METRIC_GROUP_EXPIRY_MS = 24L * 3_600_000L;

  /** A metric query that has not answered after this long is cancelled ({@code query_timeout}). */
  static final long METRIC_QUERY_TIMEOUT_MS = 3 * METRIC_QUERY_INTERVAL_MS;

  /** Units of one {@code metric_query} rule in memory at most (groups now plus missing ones). */
  static final int MAX_METRIC_UNITS_PER_RULE = 2 * MAX_METRIC_GROUPS;

  /** Threads of the metric queries ({@code argos-alert-metric}). */
  static final int METRIC_QUERY_THREADS = 2;

  /**
   * The message of a {@code metric_query} rule without a template (ADR-0011 C-295 (3)): the queried
   * metric and the group instead of the application.
   */
  public static final String METRIC_QUERY_TEMPLATE =
      "[{{severity}}] {{rule}}: {{metric}} {{group}} {{value}} (threshold {{threshold}}) for"
          + " {{duration}} {{link}}";

  private static final Logger LOG = LoggerFactory.getLogger(AlertEngine.class);

  private static final DateTimeFormatter STARTED_AT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss xxx", Locale.ROOT);

  private final Clock clock;
  private final AlertRuleRepository ruleStore;
  private final AlertStateRepository stateStore;
  private final AlertEventRepository eventStore;
  private final AppDirectory apps;
  private final DictionaryNames names;
  private final AlertSampleIntake intake;
  private final TemplateService templates;
  private final RoutingRepository routingStore;
  private final List<NotificationSink> sinks;
  private final ObjectProvider<RealtimeBus> bus;
  private final boolean recommended;
  private final String publicUrl;
  private final ZoneId zone;
  private final long intervalNanos;

  private final WindowProvider windows;
  private final CounterProvider counters;
  private final RegistryProvider registry;
  private final SelfProvider self;
  private final MetricRouter router;
  private volatile LongFunction<String> sloNames = id -> null;
  private final Grouper grouper;

  private final Map<UUID, LoadedRule> rules = new LinkedHashMap<>();
  private final Map<String, UnitState> units = new LinkedHashMap<>();
  private final ConcurrentLinkedQueue<Runnable> inbox = new ConcurrentLinkedQueue<>();
  private final Set<Integer> batchApps = ConcurrentHashMap.newKeySet();
  private final Map<Integer, AppInfo> appCache = new HashMap<>();
  private final Map<String, AtomicInteger> stateGauges = new HashMap<>();
  private final Counter evaluations;
  private final Counter evaluationErrors;
  private final Counter notificationsSubmitted;
  private final Counter notificationsHeld;
  private final Counter maintenanceHeld;
  private final Counter transitionsDropped;

  /** Where the maintenance windows come from (C-285 (2)), or null: none. */
  private volatile MaintenanceFeed maintenanceFeed;

  /** The windows active at the last evaluation (engine thread). */
  private MaintenanceCoverage coverage = MaintenanceCoverage.NONE;

  /**
   * The listeners of stored transitions (C-285 cross-lane contract), resolved on the listener
   * thread at the first transition (beans that depend on the engine are created after it).
   */
  private volatile Supplier<List<AlertTransitionListener>> listenerSource = List::of;

  private volatile List<AlertTransitionListener> transitionListeners;

  /**
   * The entities and owning teams of {@code metric_query} units (ADR-0011 C-337), looked up at each
   * use (the catalog's beans may start after the engine); null or answering null: none.
   */
  private volatile Supplier<AlertUnitEntities> unitEntitiesSource = () -> null;

  /** The thread of the transition listeners ({@code argos-alert-transition}). */
  private volatile ExecutorService transitionExecutor;

  /** Where evidence captures go (C-285 (6)), or null: none. */
  private volatile FireCaptureSink captureSink;

  /** Per unit key: the renotifies sent per policy with its own renotify interval (C-285 (3)). */
  private final Map<String, Map<UUID, Integer>> policyRenotifyCount = new HashMap<>();

  /** The notification policies and inhibition rules in effect (engine thread). */
  private RoutingConfig routing = RoutingConfig.EMPTY;

  /** The network device dependencies of the topology inhibition (docs/24 section 10), or null. */
  private volatile RoutingConfig.DeviceRelation deviceRelation;

  /** Per unit key: the last renotify per policy with its own renotify interval (C-274 (2)). */
  private final Map<String, Map<UUID, Long>> policyRenotify = new HashMap<>();

  /** Where the people snapshot comes from (C-284), or null: no teams and no subscriptions. */
  private volatile Supplier<Audience> audienceSource;

  /** The teams and subscriptions in effect (engine thread). */
  private Audience audience = Audience.EMPTY;

  private long audienceLoadedMs = Long.MIN_VALUE / 2;

  private volatile List<ActiveAlert> active = List.of();

  /** Where the metric queries go (ADR-0011 C-295 (3)); null until the metric store exists. */
  private volatile Supplier<MetricQueryService> metricQueries = () -> null;

  /** The metric query threads ({@code argos-alert-metric}). */
  private volatile ExecutorService metricExecutor;

  /** Per {@code metric_query} rule: its schedule and last outcome (engine thread). */
  private final Map<UUID, MetricRun> metricRuns = new HashMap<>();

  /** The evaluation state of every {@code metric_query} rule (a snapshot for other threads). */
  private volatile Map<UUID, MetricRuleStatus> metricStatus = Map.of();

  private volatile boolean running;
  private volatile Thread engineThread;
  private ScheduledExecutorService executor;
  private ScheduledFuture<?> ticks;
  private long lastEvalNanos = Long.MIN_VALUE / 2;
  private long lastHousekeepingNanos = Long.MIN_VALUE / 2;
  private long lastErrorLogNanos = Long.MIN_VALUE / 2;

  /**
   * The engine.
   *
   * @param sinks the delivery side: at least one (the notifier); every sink receives every
   *     notification (tests add a recording sink next to it)
   * @param queries the ClickHouse reader for windows longer than the retention, or null
   * @param routingStore the notification policies and inhibition rules (C-274), or null: none
   */
  public AlertEngine(
      ArgosProperties properties,
      Clock clock,
      MeterRegistry meters,
      AlertRuleRepository ruleStore,
      AlertStateRepository stateStore,
      AlertEventRepository eventStore,
      AppDirectory apps,
      DictionaryNames names,
      SessionRegistry sessions,
      QueryExecutor queries,
      AlertSampleIntake intake,
      TemplateService templates,
      List<NotificationSink> sinks,
      ObjectProvider<RealtimeBus> bus,
      RoutingRepository routingStore) {
    if (sinks.isEmpty()) {
      throw new IllegalStateException(
          "No NotificationSink bean: the alert engine needs the notifier to deliver alerts");
    }
    ArgosProperties.Alert a = properties.alert();
    this.clock = clock;
    this.ruleStore = ruleStore;
    this.stateStore = stateStore;
    this.eventStore = eventStore;
    this.apps = apps;
    this.names = names;
    this.intake = intake;
    this.templates = templates;
    this.routingStore = routingStore;
    this.sinks = List.copyOf(sinks);
    this.bus = bus;
    this.recommended = a.recommendedRules().enabled();
    this.publicUrl = properties.web() == null ? null : properties.web().publicUrl();
    this.zone = properties.server() == null ? ZoneId.of("UTC") : properties.server().timezone();
    this.intervalNanos = Math.max(1_000_000_000L, a.evaluationInterval().toNanos());
    this.windows = new WindowProvider(a.windowRetention());
    this.counters = new CounterProvider(a.windowRetention());
    this.registry = new RegistryProvider(sessions, counters);
    this.self = new SelfProvider(meters, a.windowRetention().toMillis());
    this.router =
        new MetricRouter(
            windows,
            counters,
            registry,
            queries == null ? null : new ClickHouseProvider(queries),
            self,
            a.windowRetention(),
            queries == null ? null : new LogErrorsProvider(queries));
    this.grouper = new Grouper(a.groupWindow());
    this.evaluations =
        Counter.builder("argos.alert.evaluations")
            .description("Rule unit evaluations of the alert engine (12 §5.4)")
            .register(meters);
    this.evaluationErrors =
        Counter.builder("argos.alert.evaluation.errors")
            .description("Rule evaluations that failed (storage or query errors)")
            .register(meters);
    this.notificationsSubmitted =
        Counter.builder("argos.alert.notifications.submitted")
            .description("Grouped notifications handed to the delivery side")
            .register(meters);
    this.notificationsHeld =
        Counter.builder("argos.alert.notifications.inhibited")
            .description("Notifications held by an inhibition rule (ADR-0010 C-274)")
            .register(meters);
    this.maintenanceHeld =
        Counter.builder("argos.alert.notifications.maintenance")
            .description("Notifications held by a maintenance window (ADR-0010 C-285 (2))")
            .register(meters);
    this.transitionsDropped =
        Counter.builder("argos.alert.transitions.dropped")
            .description("Stored transitions not handed to the listeners: queue full (C-285)")
            .register(meters);
    for (Severity sev : Severity.values()) {
      for (AlertState st :
          List.of(AlertState.PENDING, AlertState.FIRING, AlertState.ACKED, AlertState.NO_DATA)) {
        AtomicInteger n = new AtomicInteger();
        stateGauges.put(sev.wire() + "|" + st.name(), n);
        Gauge.builder("argos.alert.states", n, AtomicInteger::get)
            .description("Rule units per severity and state (12 §5.4)")
            .tag("severity", sev.wire())
            .tag("state", st.name())
            .register(meters);
      }
    }
  }

  // --- lifecycle ------------------------------------------------------------------------------

  @Override
  public synchronized void start() {
    if (running) {
      return;
    }
    running = true;
    AtomicInteger next = new AtomicInteger(1);
    executor =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              Thread t = new Thread(r, "argos-alert-eval-" + next.getAndIncrement());
              t.setDaemon(true);
              engineThread = t;
              return t;
            });
    ThreadPoolExecutor listeners =
        new ThreadPoolExecutor(
            1,
            1,
            0L,
            TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<>(MAX_QUEUED_TRANSITIONS),
            r -> {
              Thread t = new Thread(r, "argos-alert-transition");
              t.setDaemon(true);
              return t;
            },
            (r, pool) -> transitionsDropped.increment());
    transitionExecutor = listeners;
    AtomicInteger metricThread = new AtomicInteger(1);
    metricExecutor =
        new ThreadPoolExecutor(
            METRIC_QUERY_THREADS,
            METRIC_QUERY_THREADS,
            0L,
            TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<>(MAX_METRIC_QUERY_RULES),
            r -> {
              Thread t = new Thread(r, "argos-alert-metric-" + metricThread.getAndIncrement());
              t.setDaemon(true);
              return t;
            });
    executor.execute(this::startOnThread);
    ticks =
        executor.scheduleWithFixedDelay(this::safeCycle, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS);
  }

  private void startOnThread() {
    try {
      if (recommended) {
        int n = templates.applyServerRules();
        if (n > 0) {
          LOG.info("Created {} default server alert rules", n);
        }
      }
    } catch (RuntimeException e) {
      LOG.warn("The default server alert rules could not be created: {}", e.toString());
    }
    try {
      loadRules();
      restoreStates();
    } catch (RuntimeException e) {
      LOG.warn("The alert rules could not be loaded; retried every minute: {}", e.toString());
    }
    loadRouting();
  }

  @Override
  public synchronized void stop() {
    if (!running) {
      return;
    }
    running = false;
    if (ticks != null) {
      ticks.cancel(false);
    }
    executor.shutdownNow();
    ExecutorService metrics = metricExecutor;
    if (metrics != null) {
      metrics.shutdownNow();
    }
    ExecutorService listeners = transitionExecutor;
    if (listeners != null) {
      listeners.shutdown();
    }
    try {
      executor.awaitTermination(5, TimeUnit.SECONDS);
      if (listeners != null) {
        listeners.awaitTermination(2, TimeUnit.SECONDS);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Override
  public boolean isRunning() {
    return running;
  }

  @Override
  public int getPhase() {
    return PHASE;
  }

  // --- public API -----------------------------------------------------------------------------

  /** The active (FIRING or ACKED) alerts, newest first: the firing panels (C-212 (2)). */
  public List<ActiveAlert> activeAlerts() {
    return active;
  }

  /** Whether the application had BATCH transactions since the start. */
  public boolean sawBatch(int appId) {
    return batchApps.contains(appId);
  }

  /** The outcome of an acknowledgement. */
  public enum AckResult {
    /** FIRING became ACKED. */
    ACKED,
    /** No such event. */
    NOT_FOUND,
    /** The event exists but its alert is not FIRING (14 §4.13: 409). */
    NOT_FIRING
  }

  /**
   * Acknowledges the firing of {@code eventId} (F-S26): FIRING becomes ACKED, renotifies stop, the
   * RESOLVED notification is still sent.
   *
   * @param note the operator's note, or null
   */
  public AckResult ack(UUID eventId, UUID userId, String username, String note) {
    return ack(eventId, userId, username, note, null);
  }

  /**
   * Acknowledges the firing of {@code eventId} until {@code expiresAt} (ADR-0010 C-285 (4)): when
   * the acknowledgement expires while the alert still fires, it becomes FIRING again with an "ACK
   * expired" notice and its escalation clock restarts.
   *
   * @param note the operator's note, or null
   * @param expiresAt when the acknowledgement expires, or null: never
   */
  public AckResult ack(UUID eventId, UUID userId, String username, String note, Instant expiresAt) {
    return call(
        () -> {
          for (UnitState s : units.values()) {
            if (eventId.equals(s.eventId) && s.state.active()) {
              LoadedRule lr = rules.get(s.ruleId);
              long now = clock.millis();
              Change c = StateMachine.ack(s, userId, username, note, now);
              if (c == null) {
                return AckResult.NOT_FIRING;
              }
              s.ackExpiresMs = expiresAt == null ? -1 : expiresAt.toEpochMilli();
              persist(lr, s, c, now, Hold.NONE);
              afterTransition(lr, s, c, now, Hold.NONE);
              refreshActive(now);
              return AckResult.ACKED;
            }
          }
          return eventStore.find(eventId).isPresent() ? AckResult.NOT_FIRING : AckResult.NOT_FOUND;
        });
  }

  /** The outcome of taking an acknowledgement back. */
  public enum UnackResult {
    /** ACKED became FIRING. */
    UNACKED,
    /** No such event. */
    NOT_FOUND,
    /** The event exists but its alert is not ACKED (409). */
    NOT_ACKED
  }

  /**
   * Takes the acknowledgement of {@code eventId} back (ADR-0010 C-285 (4)): ACKED becomes FIRING,
   * renotifications and the escalation clock start again from now. No notification is sent.
   */
  public UnackResult unack(UUID eventId) {
    return call(
        () -> {
          for (UnitState s : units.values()) {
            if (eventId.equals(s.eventId) && s.state.active()) {
              LoadedRule lr = rules.get(s.ruleId);
              long now = clock.millis();
              Change c = StateMachine.unack(s, now);
              if (c == null) {
                return UnackResult.NOT_ACKED;
              }
              s.escalationBaseMs = now;
              persist(lr, s, c, now, Hold.NONE);
              afterTransition(lr, s, c, now, Hold.NONE);
              refreshActive(now);
              return UnackResult.UNACKED;
            }
          }
          return eventStore.find(eventId).isPresent()
              ? UnackResult.NOT_ACKED
              : UnackResult.NOT_FOUND;
        });
  }

  /** The source of the maintenance windows (C-285 (2)); set once when the server starts. */
  public void maintenanceFeed(MaintenanceFeed feed) {
    this.maintenanceFeed = feed;
  }

  /**
   * The listeners of stored transitions (C-285); set once when the server starts, resolved at the
   * first transition.
   */
  public void transitionListeners(Supplier<List<AlertTransitionListener>> source) {
    this.listenerSource = source == null ? List::of : source;
    this.transitionListeners = null;
  }

  /**
   * Where the entities and teams of {@code metric_query} units come from (ADR-0011 C-337); set once
   * when the server starts.
   */
  public void unitEntities(Supplier<AlertUnitEntities> source) {
    this.unitEntitiesSource = source == null ? () -> null : source;
  }

  /** What a unit's group names: its entities and their teams (empty for other units). */
  private AlertUnitEntities.Resolved unitEntities(UnitState s) {
    if (s.targetType != TargetType.METRIC || s.group == null || s.group.isEmpty()) {
      return AlertUnitEntities.NONE;
    }
    try {
      AlertUnitEntities resolver = unitEntitiesSource.get();
      return resolver == null ? AlertUnitEntities.NONE : resolver.resolve(s.group);
    } catch (RuntimeException e) {
      LOG.warn(
          "The entities of an alert unit could not be resolved: {}", e.getClass().getSimpleName());
      return AlertUnitEntities.NONE;
    }
  }

  /** Where evidence captures go (C-285 (6)); set once when the server starts. */
  public void captureSink(FireCaptureSink sink) {
    this.captureSink = sink;
  }

  /**
   * The evaluation state of a rule for the alert health check (C-285 (5)).
   *
   * @param ruleId the rule
   * @param units its units in memory
   * @param valued whether any unit has had a value (or a state other than OK)
   * @param noDataSinceMs the earliest NO_DATA start of its units, -1 when none is NO_DATA
   */
  public record RuleHealth(UUID ruleId, int units, boolean valued, long noDataSinceMs) {}

  /** The evaluation state of every loaded rule (C-285 (5)). */
  public Map<UUID, RuleHealth> ruleHealth() {
    return call(
        () -> {
          Map<UUID, int[]> counts = new HashMap<>();
          Map<UUID, Boolean> valued = new HashMap<>();
          Map<UUID, Long> noData = new HashMap<>();
          for (UnitState s : units.values()) {
            counts.computeIfAbsent(s.ruleId, k -> new int[1])[0]++;
            if (s.value != null || s.state != AlertState.OK) {
              valued.put(s.ruleId, true);
            }
            if (s.state == AlertState.NO_DATA) {
              noData.merge(s.ruleId, s.stateSinceMs, Math::min);
            }
          }
          Map<UUID, RuleHealth> out = new LinkedHashMap<>();
          for (UUID id : rules.keySet()) {
            int[] n = counts.get(id);
            out.put(
                id,
                new RuleHealth(
                    id,
                    n == null ? 0 : n[0],
                    valued.getOrDefault(id, false),
                    noData.getOrDefault(id, -1L)));
          }
          return out;
        });
  }

  /**
   * The source of the alert metric {@code jvm_crashes} (ADR-0010 C-282 (2)); set once when the
   * server starts ({@code CrashReportService}).
   */
  public void crashCounts(MetricProvider provider) {
    router.crashes(provider);
  }

  /**
   * The source of the SLO metrics and the names of SLO targets (ADR-0010 C-285 (9)); set once when
   * the server starts.
   */
  public void sloSource(MetricProvider provider, LongFunction<String> names) {
    router.slos(provider);
    this.sloNames = names;
  }

  /**
   * The source of the teams and personal subscriptions (ADR-0010 C-284 (5), (6)); set once when the
   * server starts. Without it no team or subscription is a target.
   */
  public void audienceSource(Supplier<Audience> source) {
    this.audienceSource = source;
  }

  /**
   * Reads the teams and personal subscriptions again after a change of a team's notification
   * settings or of a user's subscriptions (C-284).
   */
  public void reloadAudience() {
    call(
        () -> {
          loadAudience(clock.millis());
          return null;
        });
  }

  /** Reloads the rules after a change (resolving the alerts of removed or disabled rules). */
  public void reload() {
    call(
        () -> {
          loadRules();
          refreshActive(clock.millis());
          return null;
        });
  }

  /**
   * Sets the network device dependencies the topology inhibition rule needs (docs/24 section 10,
   * PD-4; network device monitoring calls it once at start). The relation answers from memory.
   */
  public void useDeviceRelation(RoutingConfig.DeviceRelation relation) {
    this.deviceRelation = relation;
  }

  /** Reloads the notification policies and inhibition rules after a change (C-274). */
  public void reloadRouting() {
    call(
        () -> {
          loadRouting();
          loadAudience(clock.millis());
          return null;
        });
  }

  /**
   * The inhibition of a hypothetical alert with {@code labels} now (the routing preview, C-274
   * (4)): the active alert that would hold its notifications, with the inhibition rule, or empty.
   */
  public Optional<InhibitionView> inhibitionPreview(Map<String, String> labels) {
    return call(
        () ->
            routing
                .inhibition(labels, null, activeLabels(), deviceRelation)
                .map(
                    i -> {
                      LoadedRule lr = rules.get(i.source().ruleId());
                      return new InhibitionView(
                          i.source().eventId(),
                          i.source().ruleId(),
                          lr == null ? null : lr.spec.name(),
                          i.rule().id(),
                          i.rule().name());
                    }));
  }

  /**
   * An inhibiting alert.
   *
   * @param eventId the source firing ({@code alert_events.id})
   * @param ruleId the source alert's rule
   * @param ruleName its name, or null
   * @param inhibitionId the inhibition rule
   * @param inhibitionName its name
   */
  public record InhibitionView(
      UUID eventId, UUID ruleId, String ruleName, UUID inhibitionId, String inhibitionName) {}

  /**
   * One full cycle with an evaluation now, on the engine thread (tests; the scheduled cycle
   * evaluates every {@code evaluation-interval}). The {@code metric_query} rules due now are
   * queried too and their outcomes applied before it returns.
   */
  public void evaluateNow() {
    call(
        () -> {
          cycle(true);
          return null;
        });
    awaitMetricQueries();
  }

  /**
   * Where the {@code metric_query} rules read the generic metric store (ADR-0011 C-295 (3)); set
   * once when the server starts. Without it (or while it supplies null) such a rule shows the error
   * {@code store_unavailable}.
   */
  public void metricQuerySource(Supplier<MetricQueryService> source) {
    this.metricQueries = source == null ? () -> null : source;
  }

  /**
   * The evaluation state of each enabled {@code metric_query} rule (ADR-0011 C-295 (3)), by rule
   * id: a snapshot, readable from any thread without waiting for the engine.
   */
  public Map<UUID, MetricRuleStatus> metricRuleStatus() {
    return metricStatus;
  }

  /**
   * The evaluation state of one {@code metric_query} rule (ADR-0011 C-295 (3)).
   *
   * @param state {@code pending} (not evaluated yet), {@code ok}, {@code no_series} (no series
   *     matched the query in the window), {@code group_limit} (more than {@value
   *     #MAX_METRIC_GROUPS} groups: the worst ones evaluated), {@code rule_limit} (beyond {@value
   *     #MAX_METRIC_QUERY_RULES} rules: not evaluated) or {@code error} (the last query failed; no
   *     unit changed)
   * @param errorCode with {@code error}: {@code store_unavailable}, {@code invalid_query}, {@code
   *     query_failed}, {@code query_timeout} or {@code overloaded}; with {@code rule_limit}: {@code
   *     rule_limit}; else null
   * @param message an English sentence for the operator, or null
   * @param groups the groups of the last successful evaluation
   * @param alerting the rule's units FIRING or ACKED now
   * @param lastEvaluatedAt the last successful evaluation, or null
   * @param lastAttemptAt the last query (successful or not), or null
   * @param durationMs how long the last query took, or null
   * @param unit the queried metric's unit of the last result, or null
   */
  public record MetricRuleStatus(
      String state,
      String errorCode,
      String message,
      int groups,
      int alerting,
      Instant lastEvaluatedAt,
      Instant lastAttemptAt,
      Long durationMs,
      String unit) {}

  /**
   * The minute job now, on the engine thread: recommended rules of new applications, idle windows
   * (tests; it runs every minute).
   */
  public void housekeepingNow() {
    call(
        () -> {
          housekeeping(clock.millis());
          refreshActive(clock.millis());
          return null;
        });
  }

  /** Queued ingest batches (tests wait for 0 before an evaluation). */
  public int pendingSamples() {
    return intake.pending();
  }

  /** The state of a rule unit, for tests: null when the unit has none. */
  public UnitState state(UUID ruleId, String unitKey) {
    return call(() -> units.get(key(ruleId, unitKey)));
  }

  /** Estimated heap bytes of the windows and rings (12 §15 #3). */
  public long estimatedWindowBytes() {
    return call(() -> windows.estimatedFootprintBytes() + counters.estimatedFootprintBytes());
  }

  // --- events ---------------------------------------------------------------------------------

  /**
   * Instance state transitions (12 §4.2): DOWN fires, up resolves the {@code instance_state} rules.
   */
  @EventListener
  public void onInstanceState(InstanceStateChange change) {
    inbox.add(() -> handleInstanceState(change));
  }

  /** Channel health changes (12 §5.5): the {@code channel_failure} self rule. */
  @EventListener
  public void onChannelHealth(ChannelHealthEvent event) {
    inbox.add(() -> handleChannelHealth(event));
  }

  // --- the cycle ------------------------------------------------------------------------------

  private void safeCycle() {
    try {
      cycle(false);
    } catch (RuntimeException e) {
      evaluationErrors.increment();
      logError("The alert engine cycle failed", e);
    }
  }

  private void cycle(boolean forceEval) {
    long now = clock.millis();
    intake.drain(windows, counters, this::onBatchSeen);
    Runnable task;
    while ((task = inbox.poll()) != null) {
      try {
        task.run();
      } catch (RuntimeException e) {
        evaluationErrors.increment();
        logError("An alert event could not be handled", e);
      }
    }
    long nanos = System.nanoTime();
    if (nanos - lastHousekeepingNanos >= TimeUnit.MILLISECONDS.toNanos(HOUSEKEEPING_MS)) {
      lastHousekeepingNanos = nanos;
      housekeeping(now);
    }
    if (forceEval || nanos - lastEvalNanos >= intervalNanos) {
      lastEvalNanos = nanos;
      evaluateAll(now);
    }
    for (AlertNotification n : grouper.flush(now)) {
      submit(n);
    }
  }

  private void onBatchSeen(int appId) {
    if (!batchApps.add(appId) || !recommended) {
      return;
    }
    inbox.add(
        () -> {
          AppInfo app = app(appId);
          if (app != null && templates.applyBatch(appId, app.env())) {
            loadRules();
          }
        });
  }

  private void housekeeping(long now) {
    loadRouting();
    MaintenanceFeed feed = maintenanceFeed;
    if (feed != null) {
      try {
        feed.housekeeping();
      } catch (RuntimeException e) {
        logError("Finished maintenance windows could not be deleted", e);
      }
    }
    resolveGoneTargets(null, now);
    windows.evict(now);
    counters.evict(now);
    registry.evict();
    appCache.clear();
    try {
      if (recommended && templates.applyRecommended(batchApps::contains) > 0) {
        loadRules();
      } else if (rules.isEmpty()) {
        loadRules();
      }
    } catch (RuntimeException e) {
      evaluationErrors.increment();
      logError("The recommended alert rules could not be applied", e);
    }
  }

  private void evaluateAll(long now) {
    self.sample(now);
    refreshMaintenance(now);
    for (LoadedRule lr : List.copyOf(rules.values())) {
      try {
        evaluateRule(lr, now);
      } catch (RuntimeException e) {
        evaluationErrors.increment();
        logError("An alert rule could not be evaluated", e);
      }
    }
    try {
      firePendingEvents(now);
    } catch (RuntimeException e) {
      evaluationErrors.increment();
      logError("The waiting instance state alerts could not be evaluated", e);
    }
    try {
      expireAcks(now);
    } catch (RuntimeException e) {
      evaluationErrors.increment();
      logError("Expired acknowledgements could not be handled", e);
    }
    try {
      releaseHeld(now);
    } catch (RuntimeException e) {
      evaluationErrors.increment();
      logError("Held alert notifications could not be released", e);
    }
    try {
      escalate(now);
    } catch (RuntimeException e) {
      evaluationErrors.increment();
      logError("Alert escalations could not be sent", e);
    }
    try {
      scheduleMetricQueries(now);
    } catch (RuntimeException e) {
      evaluationErrors.increment();
      logError("The metric query rules could not be scheduled", e);
    }
    refreshActive(now);
  }

  private void evaluateRule(LoadedRule lr, long now) {
    RuleSpec r = lr.spec;
    if (!r.enabled()
        || lr.metric.source() == AlertMetric.Source.EVENT
        || lr.metric.source() == AlertMetric.Source.METRIC_STORE
        || lr.metric == AlertMetric.ARGOS_NOTIFICATION_FAILURES_TOTAL) {
      return;
    }
    Integer appId = r.target().appId();
    AppInfo app = null;
    if (appId != null) {
      app = app(appId);
      if (app == null || (r.target().env() != null && !r.target().env().equals(app.env()))) {
        return;
      }
    }
    var local = Instant.ofEpochMilli(now).atZone(zone);
    if (!Gates.active(r, local) || Gates.scheduleMuted(r, local)) {
      return;
    }
    String env = app == null ? r.target().env() : app.env();
    for (Unit u : units(lr, appId, now)) {
      UnitState s = units.computeIfAbsent(key(lr.row.id(), u.key), k -> newUnit(lr, u, env));
      Set<Integer> excluded = new HashSet<>();
      if (appId != null && lr.metric.source() != AlertMetric.Source.SELF) {
        boolean anyWarming = false;
        for (int inst : registry.liveInstances(appId)) {
          if (Gates.warming(registry.warmupStart(inst), r, now)) {
            excluded.add(inst);
            anyWarming = true;
          }
        }
        if (u.type == TargetType.INSTANCE && excluded.contains(u.instanceId())) {
          continue;
        }
        if ((u.type == TargetType.SERVICE || u.type == TargetType.EXT_HOST) && anyWarming) {
          continue;
        }
      }
      MetricValue v =
          router.read(
              new MetricRequest(
                  lr.metric, appId, r.kind(), u.type, u.id, r.window(), now, excluded));
      evaluations.increment();
      List<Change> changes = UnitEvaluation.evaluate(r, lr.metric, s, v, now);
      if (!changes.isEmpty()) {
        apply(lr, s, changes, now);
      }
      policyRenotifies(lr, s, now);
      markCovered(lr, s);
    }
  }

  /** The units of a rule: its targets plus every unit with a non-OK state. */
  private List<Unit> units(LoadedRule lr, Integer appId, long now) {
    RuleSpec r = lr.spec;
    Map<String, Unit> out = new LinkedHashMap<>();
    TargetType type = r.target().type();
    switch (type) {
      case SERVER -> out.put("server", new Unit("server", TargetType.SERVER, null));
      case APP -> {
        if (r.evaluationUnit() == RuleSpec.EvaluationUnit.INSTANCE) {
          for (int id : registry.liveInstances(appId)) {
            putUnit(out, TargetType.INSTANCE, Integer.toString(id));
          }
        } else {
          out.put("app", new Unit("app", TargetType.APP, null));
        }
      }
      case INSTANCE -> {
        Collection<String> ids =
            r.target().ids().isEmpty()
                ? registry.liveInstances(appId).stream().map(String::valueOf).toList()
                : r.target().ids();
        ids.forEach(id -> putUnit(out, TargetType.INSTANCE, id));
      }
      case SERVICE -> {
        if (!r.target().ids().isEmpty()) {
          r.target().ids().forEach(id -> putUnit(out, TargetType.SERVICE, id));
        } else {
          List<Long> ids =
              new ArrayList<>(
                  windows.services(appId, r.kind(), now, r.window(), MAX_UNITS_PER_RULE));
          if (lr.metric == AlertMetric.BATCH_ELAPSED_SECONDS) {
            for (long job : registry.runningBatchJobs(appId, now)) {
              if (!ids.contains(job)) {
                ids.add(job);
              }
            }
          }
          ids.forEach(id -> putUnit(out, TargetType.SERVICE, Long.toUnsignedString(id)));
        }
      }
      case EXT_HOST -> {
        if (!r.target().ids().isEmpty()) {
          r.target().ids().forEach(id -> putUnit(out, TargetType.EXT_HOST, id));
        } else {
          windows
              .hosts(appId, now, r.window(), MAX_UNITS_PER_RULE)
              .forEach(id -> putUnit(out, TargetType.EXT_HOST, Long.toUnsignedString(id)));
        }
      }
      // ADR-0010 C-285 (9): one unit, the SLO of target.ids.
      case SLO -> r.target().ids().forEach(id -> putUnit(out, TargetType.SLO, id));
      // ADR-0011 C-295 (3): the groups come from the rule's metric query (scheduleMetricQueries).
      case METRIC -> {}
    }
    for (UnitState s : units.values()) {
      if (s.ruleId.equals(lr.row.id()) && s.state != AlertState.OK && !out.containsKey(s.unitKey)) {
        Unit u = Unit.of(s.unitKey);
        if (u != null) {
          out.put(u.key, u);
        }
      }
    }
    List<Unit> list = new ArrayList<>(out.values());
    return list.size() > MAX_UNITS_PER_RULE ? list.subList(0, MAX_UNITS_PER_RULE) : list;
  }

  private static void putUnit(Map<String, Unit> out, TargetType type, String id) {
    Unit u = Unit.of(type, id);
    out.putIfAbsent(u.key, u);
  }

  // --- event-driven rules ---------------------------------------------------------------------

  /**
   * The event rules of an instance state transition (12 §4.2, §5.3; ADR-0011 C-320, C-321): {@code
   * instance_state} fires on DOWN and resolves on UP or WARN; {@code instance_busy} fires on BUSY
   * and resolves when the instance leaves BUSY. A rule with a {@code for} waits PENDING first and
   * fires from the evaluation loop when the event still holds ({@link #firePendingEvents}); the end
   * of the event during the wait clears it without a notification. STALE fires nothing. A RESOLVED
   * notification carries the confirmed cause of the recovery as its notice.
   */
  private void handleInstanceState(InstanceStateChange c) {
    long now = clock.millis();
    boolean down = c.to() == InstanceState.DOWN;
    boolean up = c.to().up();
    boolean busy = c.to() == InstanceState.BUSY;
    boolean leftBusy = c.from() == InstanceState.BUSY && !busy;
    if (!down && !up && !busy && !leftBusy) {
      return;
    }
    if (down) {
      resolveGoneTargets(Set.of(c.instanceId()), now);
    }
    for (LoadedRule lr : List.copyOf(rules.values())) {
      RuleSpec r = lr.spec;
      if ((lr.metric != AlertMetric.INSTANCE_STATE && lr.metric != AlertMetric.INSTANCE_BUSY)
          || !r.enabled()
          || !Objects.equals(r.target().appId(), c.appId())
          || (r.target().env() != null && !r.target().env().equals(c.env()))) {
        continue;
      }
      boolean fire = lr.metric == AlertMetric.INSTANCE_STATE ? down : busy;
      boolean end = lr.metric == AlertMetric.INSTANCE_STATE ? up : leftBusy;
      if (!fire && !end) {
        continue;
      }
      String id = Integer.toString(c.instanceId());
      if (r.target().type() == TargetType.INSTANCE
          && !r.target().ids().isEmpty()
          && !r.target().ids().contains(id)) {
        continue;
      }
      Unit u = Unit.of(TargetType.INSTANCE, id);
      UnitState s = units.computeIfAbsent(key(lr.row.id(), u.key), k -> newUnit(lr, u, c.env()));
      List<Change> changes;
      String notice = null;
      if (fire) {
        var local = Instant.ofEpochMilli(now).atZone(zone);
        if (!Gates.active(r, local) || Gates.scheduleMuted(r, local)) {
          continue;
        }
        Severity sev = r.condition().critical() != null ? Severity.CRITICAL : Severity.WARN;
        Double threshold = StateMachine.threshold(r.condition(), sev);
        changes =
            r.forDuration().isZero()
                ? StateMachine.fireNow(s, sev, 1.0, threshold, AlertNotification.Kind.FIRING, now)
                : StateMachine.pendNow(s, sev, 1.0, threshold, now);
      } else if (s.state == AlertState.PENDING) {
        changes = StateMachine.clearPending(s, now);
      } else {
        changes = StateMachine.resolveNow(s, 0.0, AlertNotification.Kind.RESOLVED, now);
        notice = AlertNotification.Item.confirmedNotice(c.confirmedCause());
      }
      if (!changes.isEmpty()) {
        if (notice == null) {
          apply(lr, s, changes, now);
        } else {
          applyWithNotice(lr, s, changes, now, notice);
        }
      }
      markCovered(lr, s);
    }
    refreshActive(now);
  }

  /**
   * Fires the PENDING units of event rules ({@code instance_state}, {@code instance_busy}) whose
   * {@code for} has passed: their event did not end meanwhile (that would have cleared them).
   */
  private void firePendingEvents(long now) {
    for (UnitState s : List.copyOf(units.values())) {
      if (s.state != AlertState.PENDING) {
        continue;
      }
      LoadedRule lr = rules.get(s.ruleId);
      if (lr == null
          || !lr.spec.enabled()
          || (lr.metric != AlertMetric.INSTANCE_STATE && lr.metric != AlertMetric.INSTANCE_BUSY)) {
        continue;
      }
      var local = Instant.ofEpochMilli(now).atZone(zone);
      if (!Gates.active(lr.spec, local) || Gates.scheduleMuted(lr.spec, local)) {
        continue;
      }
      List<Change> changes = StateMachine.firePending(lr.spec, s, now);
      if (!changes.isEmpty()) {
        apply(lr, s, changes, now);
      }
    }
  }

  /**
   * Resolves the FIRING (or ACKED) instance units of evaluated {@code no_data: ignore} rules whose
   * instance is gone (ADR-0010 C-226 (12)): without a value they would never recover. Gone means a
   * DOWN transition, or no session and stored DOWN, archived or deleted (checked every
   * housekeeping, which also covers a merged temporary instance and states restored after a
   * restart). The {@code alert} push of the RESOLVED transition carries {@code reason:
   * target_gone}.
   *
   * <p>The instance units of the event rules {@code instance_down} ({@link
   * AlertMetric#INSTANCE_STATE}) and {@code instance_busy} ({@link AlertMetric#INSTANCE_BUSY},
   * ADR-0011 C-320) are resolved the same way when their instance is archived or deleted (ADR-0010
   * C-236 (2), 12 §4.2), found by the housekeeping pass only; a DOWN transition or a stored DOWN is
   * what fires {@code instance_down} and never resolves it.
   *
   * @param down instances that just became DOWN, or null to look up every candidate's instance
   */
  private void resolveGoneTargets(Set<Integer> down, long now) {
    Map<Integer, List<UnitState>> candidates = new LinkedHashMap<>();
    Map<Integer, List<UnitState>> downCandidates = new LinkedHashMap<>();
    for (UnitState s : units.values()) {
      LoadedRule lr = rules.get(s.ruleId);
      if (lr == null
          || s.targetType != TargetType.INSTANCE
          || s.targetId == null
          || !s.state.active()
          || lr.metric == AlertMetric.ARGOS_NOTIFICATION_FAILURES_TOTAL) {
        continue;
      }
      int id = s.targetId.intValue();
      if (lr.metric.source() == AlertMetric.Source.EVENT) {
        // instance_down and instance_busy (C-320): only an archived or deleted instance is gone
        // (C-236 (2)); a BUSY alert otherwise ends with the instance's next transition.
        if ((lr.metric == AlertMetric.INSTANCE_STATE || lr.metric == AlertMetric.INSTANCE_BUSY)
            && down == null
            && !registry.live(id)) {
          downCandidates.computeIfAbsent(id, k -> new ArrayList<>()).add(s);
        }
        continue;
      }
      if (lr.spec.noData() != RuleSpec.NoData.IGNORE) {
        continue;
      }
      // A DOWN transition is trusted as is; the stored state only without a session (it may lag
      // a reconnect).
      if (down != null ? down.contains(id) : !registry.live(id)) {
        candidates.computeIfAbsent(id, k -> new ArrayList<>()).add(s);
      }
    }
    if (candidates.isEmpty() && downCandidates.isEmpty()) {
      return;
    }
    Set<Integer> gone;
    Set<Integer> removed;
    if (down != null) {
      gone = candidates.keySet();
      removed = Set.of();
    } else {
      try {
        gone = candidates.isEmpty() ? Set.of() : apps.goneInstances(candidates.keySet());
        removed =
            downCandidates.isEmpty() ? Set.of() : apps.removedInstances(downCandidates.keySet());
      } catch (RuntimeException e) {
        evaluationErrors.increment();
        logError("The instances of firing alerts could not be read", e);
        return;
      }
    }
    resolveGone(gone, candidates, now);
    resolveGone(removed, downCandidates, now);
    refreshActive(now);
  }

  private void resolveGone(Set<Integer> gone, Map<Integer, List<UnitState>> candidates, long now) {
    for (Integer id : gone) {
      for (UnitState s : candidates.getOrDefault(id, List.of())) {
        List<Change> changes = StateMachine.resolveGone(s, now);
        if (!changes.isEmpty()) {
          apply(rules.get(s.ruleId), s, changes, now);
        }
      }
    }
  }

  private void handleChannelHealth(ChannelHealthEvent e) {
    long now = clock.millis();
    for (LoadedRule lr : List.copyOf(rules.values())) {
      if (lr.metric != AlertMetric.ARGOS_NOTIFICATION_FAILURES_TOTAL || !lr.spec.enabled()) {
        continue;
      }
      Unit u = new Unit("channel:" + e.channelId(), TargetType.SERVER, null);
      UnitState s = units.computeIfAbsent(key(lr.row.id(), u.key), k -> newUnit(lr, u, null));
      s.targetName = e.name();
      List<Change> changes =
          e.failing()
              ? StateMachine.fireNow(
                  s, Severity.CRITICAL, 1.0, 1.0, AlertNotification.Kind.SELF, now)
              : StateMachine.resolveNow(s, 0.0, AlertNotification.Kind.SELF, now);
      if (!changes.isEmpty()) {
        apply(lr, s, changes, now, e.channelId());
      }
    }
    refreshActive(now);
  }

  // --- transitions ----------------------------------------------------------------------------

  private void apply(LoadedRule lr, UnitState s, List<Change> changes, long now) {
    apply(lr, s, changes, now, null);
  }

  /**
   * {@link #apply} whose RESOLVED notifications carry {@code notice} (the confirmed cause of an
   * instance recovery, ADR-0011 C-320).
   */
  private void applyWithNotice(
      LoadedRule lr, UnitState s, List<Change> changes, long now, String notice) {
    if (s.targetName == null) {
      s.targetName = targetName(s);
    }
    for (Change c : changes) {
      Hold hold = c.notification() == null ? Hold.NONE : hold(lr, s, c, now);
      persist(lr, s, c, now, hold);
      if (c.notification() != null && !hold.held()) {
        notifyChange(
            lr,
            s,
            c,
            now,
            null,
            null,
            false,
            c.notification() == AlertNotification.Kind.RESOLVED ? notice : null,
            0);
      }
      afterTransition(lr, s, c, now, hold);
    }
  }

  private void apply(LoadedRule lr, UnitState s, List<Change> changes, long now, UUID selfChannel) {
    if (s.targetName == null) {
      s.targetName = targetName(s);
    }
    for (Change c : changes) {
      boolean ruleRenotify =
          c.notification() == AlertNotification.Kind.RENOTIFY && c.reason() == null;
      if (ruleRenotify && renotifyCapped(lr, s)) {
        // ADR-0010 C-285 (3): renotify_max reached; the firing stays, its renotifies end.
        continue;
      }
      Hold hold = c.notification() == null || selfChannel != null ? Hold.NONE : hold(lr, s, c, now);
      persist(lr, s, c, now, hold);
      if (c.notification() != null && !hold.held()) {
        int repeat = 0;
        if (ruleRenotify) {
          s.renotifyCount++;
          repeat = s.renotifyCount;
          saveState(s);
        }
        String notice =
            c.reason() == AlertReason.ACK_EXPIRED
                ? AlertNotification.Item.NOTICE_ACK_EXPIRED
                : null;
        notifyChange(
            lr,
            s,
            c,
            now,
            selfChannel,
            null,
            c.notification() == AlertNotification.Kind.RENOTIFY,
            notice,
            repeat);
      }
      afterTransition(lr, s, c, now, hold);
    }
  }

  /** Whether the rule's {@code renotify_max} is reached for the unit's current firing. */
  private static boolean renotifyCapped(LoadedRule lr, UnitState s) {
    int max = lr.spec.options().renotifyMax();
    return max > 0 && s.renotifyCount >= max;
  }

  /**
   * Whether a change's notification is held and why: the one place of that decision (ADR-0010 C-274
   * (3), C-285 (2)), updating the unit's hold state. A new firing starts not notified (and its
   * renotify count, escalation clock and capture start over). A firing, escalation, renotify, ACK
   * expiry or NO_DATA notification is held while a maintenance window covers the unit (first) or an
   * active alert inhibits it. A RESOLVED is held when the firing it ends was never notified (it
   * fired inside a window or while inhibited), and is otherwise always sent.
   */
  private Hold hold(LoadedRule lr, UnitState s, Change c, long now) {
    if (c.notification() == AlertNotification.Kind.RESOLVED) {
      String unit = key(s.ruleId, s.unitKey);
      policyRenotify.remove(unit);
      policyRenotifyCount.remove(unit);
      UUID source = s.inhibitedBy;
      UUID window = s.maintenanceId;
      s.inhibitedBy = null;
      s.maintenanceId = null;
      if (!s.firingNotified) {
        s.firingNotified = true;
        if (window != null) {
          maintenanceHeld.increment();
        } else {
          notificationsHeld.increment();
        }
        return new Hold(true, window == null ? source : null, window);
      }
      return Hold.NONE;
    }
    if (c.notification() == AlertNotification.Kind.FIRING && !c.from().active()) {
      s.firingNotified = false;
      s.inhibitedBy = null;
      s.maintenanceId = null;
      String unit = key(s.ruleId, s.unitKey);
      policyRenotify.remove(unit);
      policyRenotifyCount.remove(unit);
      s.renotifyCount = 0;
      s.escalationSent.clear();
      s.escalationBaseMs = now;
      s.captured = false;
    }
    MaintenanceWindow window = maintenance(lr, s);
    if (window != null) {
      s.maintenanceId = window.id();
      maintenanceHeld.increment();
      return new Hold(true, null, window.id());
    }
    Severity sev = c.severity() == null ? Severity.WARN : c.severity();
    Optional<RoutingConfig.Inhibition> inhibition = inhibition(lr, s, sev);
    if (inhibition.isPresent()) {
      s.inhibitedBy = inhibition.get().source().eventId();
      notificationsHeld.increment();
      return new Hold(true, s.inhibitedBy, null);
    }
    s.inhibitedBy = null;
    s.firingNotified = true;
    return Hold.NONE;
  }

  /**
   * Whether a notification is held, by which source firing (an inhibition) or by which maintenance
   * window.
   */
  private record Hold(boolean held, UUID source, UUID maintenanceId) {
    static final Hold NONE = new Hold(false, null, null);
  }

  /** The active maintenance window that covers the unit now, or null (C-285 (2)). */
  private MaintenanceWindow maintenance(LoadedRule lr, UnitState s) {
    if (coverage.active().isEmpty()
        || lr == null
        || lr.metric == AlertMetric.ARGOS_NOTIFICATION_FAILURES_TOTAL
        || s.unitKey.startsWith("channel:")) {
      return null;
    }
    AppInfo app = s.appId == null ? null : app(s.appId);
    return coverage.covering(
        new MaintenanceCoverage.Unit(
            s.ruleId, s.appId, app == null ? null : app.appGroup(), s.env, s.instanceId()));
  }

  /**
   * Marks a FIRING unit that a maintenance window covers (C-285 (2)), so it gets the "still firing
   * after maintenance" notice when the window ends even if nothing was held during it.
   */
  private void markCovered(LoadedRule lr, UnitState s) {
    if (s.state != AlertState.FIRING || s.eventId == null) {
      return;
    }
    MaintenanceWindow w = maintenance(lr, s);
    if (w != null && !w.id().equals(s.maintenanceId)) {
      s.maintenanceId = w.id();
      saveState(s);
    }
  }

  /** Reads the maintenance windows and writes the events of occurrences that started or ended. */
  private void refreshMaintenance(long now) {
    MaintenanceFeed feed = maintenanceFeed;
    if (feed == null) {
      coverage = MaintenanceCoverage.NONE;
      return;
    }
    List<MaintenanceWindow> windows;
    try {
      windows = feed.windows();
    } catch (RuntimeException e) {
      logError("The maintenance windows could not be read (the last ones stay)", e);
      return;
    }
    Instant t = Instant.ofEpochMilli(now);
    coverage = MaintenanceCoverage.of(windows, t, zone, audience(now));
    for (MaintenanceWindow w : windows) {
      try {
        Optional<MaintenanceSchedule.Occurrence> occ = MaintenanceSchedule.activeAt(w, t, zone);
        Instant started = w.startEventFor();
        if (started != null
            && !started.equals(w.endEventFor())
            && (occ.isEmpty() || !occ.get().start().equals(started))) {
          Instant scheduledEnd =
              w.schedule().kind() == MaintenanceWindow.Kind.ONCE
                  ? w.schedule().endsAt()
                  : started.plus(Duration.ofMinutes(w.schedule().durationMinutes()));
          Instant end =
              MaintenanceSchedule.realEnd(
                  w, new MaintenanceSchedule.Occurrence(started, scheduledEnd));
          feed.ended(w, started, end.isAfter(t) ? t : end);
        }
        if (occ.isPresent() && !occ.get().start().equals(started)) {
          feed.started(w, occ.get().start());
        }
      } catch (RuntimeException e) {
        logError("The maintenance events could not be written", e);
      }
    }
  }

  /** The inhibition of a unit's notification of {@code severity} now, if any. */
  private Optional<RoutingConfig.Inhibition> inhibition(
      LoadedRule lr, UnitState s, Severity severity) {
    if (routing.inhibitions().isEmpty()) {
      return Optional.empty();
    }
    Map<String, String> labels = labels(lr, s, severity);
    if (routing.inhibitionsTargeting(labels).isEmpty()) {
      return Optional.empty();
    }
    return routing.inhibition(labels, key(s.ruleId, s.unitKey), activeLabels(), deviceRelation);
  }

  /** The labels of every FIRING or ACKED unit (the possible inhibition sources). */
  private List<ActiveAlertLabels> activeLabels() {
    List<ActiveAlertLabels> out = new ArrayList<>();
    for (UnitState u : units.values()) {
      if (!u.state.active() || u.eventId == null) {
        continue;
      }
      LoadedRule lr = rules.get(u.ruleId);
      if (lr == null || lr.metric == AlertMetric.ARGOS_NOTIFICATION_FAILURES_TOTAL) {
        continue;
      }
      Severity sev = u.severity == null ? Severity.WARN : u.severity;
      out.add(
          new ActiveAlertLabels(key(u.ruleId, u.unitKey), u.eventId, u.ruleId, labels(lr, u, sev)));
    }
    return out;
  }

  /**
   * Sends the held notification of every unit that is still FIRING and no longer inhibited, once
   * (C-274 (3): "at the next evaluation"); a unit that is still inhibited keeps waiting (by the
   * source that holds it now). An ACKED unit stays held (no renotify while acknowledged).
   */
  private void releaseHeld(long now) {
    if (units.isEmpty()) {
      return;
    }
    var local = Instant.ofEpochMilli(now).atZone(zone);
    for (UnitState s : List.copyOf(units.values())) {
      if (s.maintenanceId != null) {
        releaseMaintenance(s, now, local);
        continue;
      }
      if (s.inhibitedBy == null) {
        continue;
      }
      LoadedRule lr = rules.get(s.ruleId);
      if (!s.state.active()) {
        s.inhibitedBy = null;
        continue;
      }
      if (lr == null || s.state != AlertState.FIRING) {
        continue;
      }
      if (!Gates.active(lr.spec, local) || Gates.scheduleMuted(lr.spec, local)) {
        continue;
      }
      MaintenanceWindow window = maintenance(lr, s);
      if (window != null) {
        s.maintenanceId = window.id();
        saveState(s);
        continue;
      }
      Severity sev = s.severity == null ? Severity.WARN : s.severity;
      Optional<RoutingConfig.Inhibition> still = inhibition(lr, s, sev);
      if (still.isPresent()) {
        UUID source = still.get().source().eventId();
        if (!source.equals(s.inhibitedBy)) {
          s.inhibitedBy = source;
          saveState(s);
        }
        continue;
      }
      AlertNotification.Kind kind =
          s.firingNotified ? AlertNotification.Kind.RENOTIFY : AlertNotification.Kind.FIRING;
      s.inhibitedBy = null;
      s.firingNotified = true;
      s.lastNotifiedMs = now;
      saveState(s);
      Change c =
          new Change(
              s.state,
              s.state,
              sev,
              kind,
              false,
              s.eventId,
              StateMachine.seconds(now - (s.firingSinceMs >= 0 ? s.firingSinceMs : now)),
              null);
      notifyChange(lr, s, c, now, null, null, false);
    }
  }

  /**
   * The end of the maintenance that covered a unit (C-285 (2)): while a window still covers it the
   * unit keeps waiting; otherwise a still FIRING unit that no inhibition holds gets one "still
   * firing after maintenance" notice (its first notification when the firing began inside the
   * window) and its escalation clock restarts; an ACKED or resolved unit just forgets the window.
   */
  private void releaseMaintenance(UnitState s, long now, java.time.ZonedDateTime local) {
    LoadedRule lr = rules.get(s.ruleId);
    if (!s.state.active() || lr == null) {
      s.maintenanceId = null;
      saveState(s);
      return;
    }
    MaintenanceWindow window = maintenance(lr, s);
    if (window != null) {
      if (!window.id().equals(s.maintenanceId)) {
        s.maintenanceId = window.id();
        saveState(s);
      }
      return;
    }
    if (s.state != AlertState.FIRING) {
      s.maintenanceId = null;
      saveState(s);
      return;
    }
    if (!Gates.active(lr.spec, local) || Gates.scheduleMuted(lr.spec, local)) {
      return;
    }
    Severity sev = s.severity == null ? Severity.WARN : s.severity;
    s.maintenanceId = null;
    Optional<RoutingConfig.Inhibition> inhibited = inhibition(lr, s, sev);
    if (inhibited.isPresent()) {
      s.inhibitedBy = inhibited.get().source().eventId();
      saveState(s);
      return;
    }
    AlertNotification.Kind kind =
        s.firingNotified ? AlertNotification.Kind.RENOTIFY : AlertNotification.Kind.FIRING;
    s.firingNotified = true;
    s.lastNotifiedMs = now;
    s.escalationBaseMs = now;
    saveState(s);
    Change c =
        new Change(
            s.state,
            s.state,
            sev,
            kind,
            false,
            s.eventId,
            StateMachine.seconds(now - (s.firingSinceMs >= 0 ? s.firingSinceMs : now)),
            null);
    notifyChange(
        lr, s, c, now, null, null, false, AlertNotification.Item.NOTICE_AFTER_MAINTENANCE, 0);
  }

  /**
   * Expired acknowledgements (C-285 (4)): an ACKED unit whose acknowledgement expired becomes
   * FIRING again with an "ACK expired" notice (held like any other while a window or an inhibition
   * holds the unit); its renotify and escalation clocks restart.
   */
  private void expireAcks(long now) {
    for (UnitState s : List.copyOf(units.values())) {
      if (s.state != AlertState.ACKED || s.ackExpiresMs < 0 || now < s.ackExpiresMs) {
        continue;
      }
      LoadedRule lr = rules.get(s.ruleId);
      if (lr == null) {
        continue;
      }
      Change c = StateMachine.ackExpired(s, now);
      if (c != null) {
        s.escalationBaseMs = now;
        apply(lr, s, List.of(c), now);
      }
    }
  }

  /**
   * The escalation steps (C-285 (3)): for every FIRING unit whose firing was notified and that no
   * window or inhibition holds, each step of a matched policy or of a team that receives the alert
   * goes out once when the unit has been FIRING for its delay since the escalation clock started
   * (critical alerts only unless the step includes warn). The notice skips the group window.
   */
  private void escalate(long now) {
    var local = Instant.ofEpochMilli(now).atZone(zone);
    for (UnitState s : List.copyOf(units.values())) {
      if (s.state != AlertState.FIRING
          || s.eventId == null
          || !s.firingNotified
          || s.maintenanceId != null
          || s.inhibitedBy != null
          || s.unitKey.startsWith("channel:")) {
        continue;
      }
      LoadedRule lr = rules.get(s.ruleId);
      if (lr == null
          || lr.metric == AlertMetric.ARGOS_NOTIFICATION_FAILURES_TOTAL
          || !Gates.active(lr.spec, local)
          || Gates.scheduleMuted(lr.spec, local)) {
        continue;
      }
      if (routing.policies().isEmpty() && audience.teams().isEmpty()) {
        continue;
      }
      long base = s.escalationBaseMs >= 0 ? s.escalationBaseMs : s.firingSinceMs;
      if (base < 0) {
        continue;
      }
      Severity sev = s.severity == null ? Severity.WARN : s.severity;
      boolean critical = sev == Severity.CRITICAL;
      Map<String, String> labels = labels(lr, s, sev);
      RoutingConfig.PeopleRoute route =
          route(lr, s, sev, AlertNotification.Kind.FIRING, labels, now);
      for (NotificationPolicy p : route.matched()) {
        for (int i = 0; i < p.escalation().size(); i++) {
          sendStep(
              lr,
              s,
              sev,
              critical,
              base,
              now,
              "p:" + p.id() + ":" + (i + 1),
              p.id(),
              i,
              p.escalation().get(i),
              labels);
        }
      }
      Set<UUID> teams = firingTeams(s, sev, route, now);
      for (UUID teamId : teams) {
        Audience.Team t = audience.team(teamId);
        if (t == null) {
          continue;
        }
        for (int i = 0; i < t.escalation().size(); i++) {
          sendStep(
              lr,
              s,
              sev,
              critical,
              base,
              now,
              "t:" + t.id() + ":" + (i + 1),
              null,
              i,
              t.escalation().get(i),
              labels);
        }
      }
    }
  }

  private void sendStep(
      LoadedRule lr,
      UnitState s,
      Severity sev,
      boolean critical,
      long base,
      long now,
      String key,
      UUID policyId,
      int index,
      EscalationStep step,
      Map<String, String> labels) {
    if (s.escalationSent.contains(key)
        || !step.applies(critical)
        || now - base < step.afterMinutes() * 60_000L) {
      return;
    }
    s.escalationSent.add(key);
    saveState(s);
    if (step.empty()) {
      return;
    }
    List<UUID> channels = new ArrayList<>(step.channels());
    Map<UUID, UUID> channelTeams = new LinkedHashMap<>();
    List<UserTarget> users = new ArrayList<>();
    for (UUID teamId : step.teams()) {
      Audience.Team t = audience.team(teamId);
      if (t == null) {
        continue;
      }
      for (UUID ch : t.channels()) {
        if (!channels.contains(ch)) {
          channels.add(ch);
          channelTeams.put(ch, t.id());
        }
      }
      if (t.memberEmail()) {
        for (UUID m : t.members()) {
          users.add(new UserTarget(m, t.id()));
        }
      }
    }
    for (UUID u : step.users()) {
      users.add(new UserTarget(u, null));
    }
    int stepNo = index + 1;
    Change c =
        new Change(
            s.state,
            s.state,
            sev,
            AlertNotification.Kind.RENOTIFY,
            false,
            s.eventId,
            StateMachine.seconds(now - (s.firingSinceMs >= 0 ? s.firingSinceMs : now)),
            null);
    Map<String, String> vars = variables(lr, s, c, now, sev);
    String message =
        TemplateRenderer.render(messageTemplate(lr), TemplateRenderer.values(vars, labels));
    Item item =
        new Item(
            s.eventId,
            s.ruleId,
            AlertNotification.Kind.RENOTIFY,
            sev,
            Instant.ofEpochMilli(now),
            vars,
            message,
            labels,
            AlertNotification.Item.NOTICE_ESCALATION,
            0,
            stepNo,
            target(lr, s));
    AppInfo app = s.appId == null ? null : app(s.appId);
    Group group = new Group(s.appId, app == null ? null : app.name(), s.env, sev);
    submit(
        new AlertNotification(
            group,
            AlertNotification.Kind.RENOTIFY,
            List.of(item),
            0,
            Grouper.title(group, AlertNotification.Kind.RENOTIFY, List.of(item), 1),
            message,
            Recipients.of(channels, channelTeams, users),
            List.of(s.eventId),
            policyId,
            stepNo));
  }

  /**
   * The renotifies of the policies with their own {@code renotify_interval} (C-274 (2)) for a
   * FIRING unit that is not held: each such matched policy's channels get a RENOTIFY when its
   * interval has passed since its last notification ({@code 0s}: never).
   */
  private void policyRenotifies(LoadedRule lr, UnitState s, long now) {
    if (s.state != AlertState.FIRING
        || s.inhibitedBy != null
        || s.maintenanceId != null
        || s.eventId == null
        || !routing.hasRenotifyOverride()) {
      return;
    }
    Severity sev = s.severity == null ? Severity.WARN : s.severity;
    Map<String, String> labels = labels(lr, s, sev);
    RoutingConfig.PeopleRoute route =
        route(lr, s, sev, AlertNotification.Kind.RENOTIFY, labels, now);
    Map<UUID, Long> last = null;
    for (NotificationPolicy p : route.matched()) {
      Duration interval = p.renotifyInterval();
      if (interval == null || interval.isZero() || !route.hasPolicy(p.id())) {
        continue;
      }
      if (last == null) {
        last = policyRenotify.computeIfAbsent(key(s.ruleId, s.unitKey), k -> new HashMap<>());
      }
      Long sent = last.get(p.id());
      if (sent == null) {
        last.put(p.id(), s.lastNotifiedMs >= 0 ? s.lastNotifiedMs : now);
        continue;
      }
      if (now - sent < interval.toMillis()) {
        continue;
      }
      if (inhibition(lr, s, sev).isPresent()) {
        return;
      }
      Map<UUID, Integer> counts =
          policyRenotifyCount.computeIfAbsent(key(s.ruleId, s.unitKey), k -> new HashMap<>());
      int sentCount = counts.getOrDefault(p.id(), 0);
      if (p.renotifyMax() > 0 && sentCount >= p.renotifyMax()) {
        continue;
      }
      counts.put(p.id(), sentCount + 1);
      last.put(p.id(), now);
      Change c =
          new Change(
              s.state,
              s.state,
              sev,
              AlertNotification.Kind.RENOTIFY,
              false,
              s.eventId,
              StateMachine.seconds(now - (s.firingSinceMs >= 0 ? s.firingSinceMs : now)),
              null);
      notifyChange(lr, s, c, now, null, p.id(), true, null, sentCount + 1);
    }
  }

  private void saveState(UnitState s) {
    try {
      stateStore.upsert(row(s));
    } catch (RuntimeException e) {
      evaluationErrors.increment();
      logError("An alert state could not be stored", e);
    }
  }

  private static List<UUID> ruleChannels(LoadedRule lr, Severity sev) {
    return sev == Severity.CRITICAL ? lr.spec.channels().critical() : lr.spec.channels().warn();
  }

  /**
   * The labels of a unit's notification (C-274 (1)): app, env, app_group, severity, rule, metric,
   * target_type and, for its unit type, instance, service or host (the stored target name), then
   * the rule's own labels.
   */
  private Map<String, String> labels(LoadedRule lr, UnitState s, Severity severity) {
    Map<String, String> b = new HashMap<>();
    AppInfo app = s.appId == null ? null : app(s.appId);
    if (app != null) {
      b.put("app", app.name());
      b.put("app_group", app.appGroup());
    }
    b.put("env", s.env);
    b.put("severity", severity.wire());
    b.put("rule", lr.spec.name());
    b.put("metric", lr.metric.wire());
    b.put("target_type", s.targetType.wire());
    switch (s.targetType) {
      case INSTANCE -> b.put("instance", s.targetName);
      case SERVICE -> b.put("service", s.targetName);
      case EXT_HOST -> b.put("host", s.targetName);
      case METRIC -> {
        // ADR-0011 C-295 (3): the group values are labels; env, service, instance and host fill
        // the built-in label of that name, the other keys come before the rule's own labels.
        Map<String, String> extra = new java.util.TreeMap<>(lr.spec.labels());
        for (Map.Entry<String, String> g : s.group.entrySet()) {
          if (AlertLabels.RESERVED.contains(g.getKey())) {
            b.put(g.getKey(), g.getValue());
          } else {
            extra.put(g.getKey(), g.getValue());
          }
        }
        return AlertLabels.of(b, extra);
      }
      default -> {}
    }
    return AlertLabels.of(b, lr.spec.labels());
  }

  /** The message template of a rule: its own, or the default of its kind. */
  private static String messageTemplate(LoadedRule lr) {
    String t = lr.spec.messageTemplate();
    if ((t == null || t.isBlank()) && lr.metric == AlertMetric.METRIC_QUERY) {
      return METRIC_QUERY_TEMPLATE;
    }
    return t;
  }

  /**
   * The people route of a unit's notification (C-284): the rule's channels, the matched policies'
   * targets, the owning teams and the subscriptions.
   */
  private RoutingConfig.PeopleRoute route(
      LoadedRule lr,
      UnitState s,
      Severity sev,
      AlertNotification.Kind kind,
      Map<String, String> labels,
      long now) {
    AppInfo app = s.appId == null ? null : app(s.appId);
    return routing.route(
        labels,
        ruleChannels(lr, sev),
        audience(now),
        s.appId,
        app == null ? null : app.appGroup(),
        s.appId == null ? unitEntities(s).teamIds() : Set.of(),
        sev,
        kind);
  }

  /**
   * The teams a FIRING of the unit goes to (C-285 (3), ADR-0011 C-337): the owning teams of its
   * application, else of the entities its group names, that receive it, and the teams of the
   * matched policies.
   */
  private Set<UUID> firingTeams(
      UnitState s, Severity sev, RoutingConfig.PeopleRoute route, long now) {
    Set<UUID> teams = new java.util.LinkedHashSet<>();
    Audience people = audience(now);
    AppInfo app = s.appId == null ? null : app(s.appId);
    for (Audience.Team t : people.owners(s.appId, app == null ? null : app.appGroup())) {
      if (t.receives(sev, AlertNotification.Kind.FIRING)) {
        teams.add(t.id());
      }
    }
    if (s.appId == null) {
      for (UUID teamId : unitEntities(s).teamIds()) {
        Audience.Team t = people.team(teamId);
        if (t != null && t.receives(sev, AlertNotification.Kind.FIRING)) {
          teams.add(t.id());
        }
      }
    }
    for (NotificationPolicy p : route.matched()) {
      teams.addAll(p.teams());
    }
    return teams;
  }

  /** The people snapshot, read again when it is older than {@link #AUDIENCE_RELOAD_MS}. */
  private Audience audience(long now) {
    if (audienceSource != null && now - audienceLoadedMs >= AUDIENCE_RELOAD_MS) {
      loadAudience(now);
    }
    return audience;
  }

  private void loadAudience(long now) {
    Supplier<Audience> source = audienceSource;
    if (source == null) {
      return;
    }
    audienceLoadedMs = now;
    try {
      Audience loaded = source.get();
      audience = loaded == null ? Audience.EMPTY : loaded;
    } catch (RuntimeException e) {
      logError("The teams and alert subscriptions could not be loaded (the last ones stay)", e);
    }
  }

  private void loadRouting() {
    if (routingStore == null) {
      return;
    }
    try {
      routing = RoutingConfigs.load(routingStore);
    } catch (RuntimeException e) {
      logError("The notification policies could not be loaded (the last ones stay)", e);
    }
  }

  private void persist(LoadedRule lr, UnitState s, Change c, long now, Hold hold) {
    try {
      if (c.persist()) {
        eventStore.insert(
            new EventRow(
                c.eventId(),
                s.ruleId,
                s.appId,
                s.env,
                s.targetType.wire(),
                s.targetId,
                s.targetName,
                c.from().name(),
                c.to().name(),
                c.severity() == null ? null : c.severity().wire(),
                s.value,
                s.threshold,
                c.durationS(),
                c.to() == AlertState.ACKED ? s.ackedBy : null,
                c.to() == AlertState.ACKED ? s.ackNote : null,
                Instant.ofEpochMilli(now),
                c.reason() == null ? null : c.reason().wire(),
                hold.source(),
                hold.maintenanceId(),
                c.to() == AlertState.ACKED && s.ackExpiresMs >= 0
                    ? Instant.ofEpochMilli(s.ackExpiresMs)
                    : null,
                s.group));
      }
      stateStore.upsert(row(s));
    } catch (RuntimeException e) {
      evaluationErrors.increment();
      logError("An alert transition could not be stored", e);
    }
    if (c.persist()) {
      publish(lr, s, c, now, hold);
    }
  }

  /**
   * Hands one notification to the grouper and the delivery side.
   *
   * @param onlyPolicy null: every channel of the routing; else the channels of this policy only
   *     (its own renotify)
   * @param renotify a renotify of the rule's interval: the channels of policies with their own
   *     renotify interval skip it
   */
  private void notifyChange(
      LoadedRule lr,
      UnitState s,
      Change c,
      long now,
      UUID selfChannel,
      UUID onlyPolicy,
      boolean renotify) {
    notifyChange(lr, s, c, now, selfChannel, onlyPolicy, renotify, null, 0);
  }

  /**
   * Hands one notification to the grouper and the delivery side, with its notice and renotify
   * number (C-285).
   *
   * @param notice an {@code Item.NOTICE_*} value, or null
   * @param repeat the renotification number ("repeat #n"), 0 when none
   */
  private void notifyChange(
      LoadedRule lr,
      UnitState s,
      Change c,
      long now,
      UUID selfChannel,
      UUID onlyPolicy,
      boolean renotify,
      String notice,
      int repeat) {
    Severity sev = c.severity() == null ? Severity.WARN : c.severity();
    UUID eventId = c.eventId() != null ? c.eventId() : s.eventId;
    Map<String, String> vars = variables(lr, s, c, now, sev);
    Map<String, String> labels = labels(lr, s, sev);
    String message =
        TemplateRenderer.render(messageTemplate(lr), TemplateRenderer.values(vars, labels));
    Item item =
        new Item(
            eventId,
            s.ruleId,
            c.notification(),
            sev,
            Instant.ofEpochMilli(now),
            vars,
            message,
            labels,
            notice,
            repeat,
            null,
            target(lr, s));
    AppInfo app = s.appId == null ? null : app(s.appId);
    Group group = new Group(s.appId, app == null ? null : app.name(), s.env, sev);
    if (selfChannel != null) {
      submit(
          new AlertNotification(
              group,
              AlertNotification.Kind.SELF,
              List.of(item),
              0,
              Grouper.title(group, AlertNotification.Kind.SELF, List.of(item), 1),
              message,
              Recipients.allEnabledExcept(selfChannel),
              List.of(eventId)));
      return;
    }
    RoutingConfig.PeopleRoute route = route(lr, s, sev, c.notification(), labels, now);
    Targets direct = new Targets();
    Map<UUID, Targets> byPolicy = new LinkedHashMap<>();
    for (RoutingConfig.Recipient r : route.recipients()) {
      if (onlyPolicy != null) {
        if (onlyPolicy.equals(r.policyId())) {
          byPolicy.computeIfAbsent(r.policyId(), k -> new Targets()).add(r);
        }
        continue;
      }
      if (r.policyId() == null) {
        direct.add(r);
        continue;
      }
      NotificationPolicy p = route.policy(r.policyId()).orElseThrow();
      if (renotify && p.renotifyInterval() != null) {
        continue;
      }
      byPolicy.computeIfAbsent(p.id(), k -> new Targets()).add(r);
    }
    if (onlyPolicy == null) {
      // The rule's own group is offered even without channels, as before C-274 (it keeps the
      // group window of the application). The owning teams' targets and the subscriptions share
      // it (one application per window, C-284).
      AlertNotification n =
          grouper.offer(
              Grouper.GroupKey.direct(group),
              group,
              item,
              Recipients.of(direct.channels, direct.channelTeams, direct.users),
              now);
      if (n != null) {
        submit(n);
      }
    }
    String unit = key(s.ruleId, s.unitKey);
    for (Map.Entry<UUID, Targets> e : byPolicy.entrySet()) {
      NotificationPolicy p = route.policy(e.getKey()).orElseThrow();
      if (p.renotifyInterval() != null) {
        policyRenotify.computeIfAbsent(unit, k -> new HashMap<>()).put(p.id(), now);
      }
      Targets t = e.getValue();
      if (!t.channels.isEmpty()) {
        AlertNotification n =
            grouper.offer(
                Grouper.GroupKey.policy(p.id(), p.effectiveGroupBy(), labels),
                group,
                item,
                Recipients.of(t.channels, t.channelTeams, List.of()),
                now);
        if (n != null) {
          submit(n);
        }
      }
      if (!t.users.isEmpty()) {
        AlertNotification n =
            grouper.offer(
                Grouper.GroupKey.people(p.id(), p.effectiveGroupBy(), labels, s.appId),
                group,
                item,
                Recipients.of(List.of(), Map.of(), t.users),
                now);
        if (n != null) {
          submit(n);
        }
      }
    }
  }

  /** The channels and users of one window of a notification (C-284). */
  private static final class Targets {
    final List<UUID> channels = new ArrayList<>();
    final Map<UUID, UUID> channelTeams = new LinkedHashMap<>();
    final List<UserTarget> users = new ArrayList<>();

    void add(RoutingConfig.Recipient r) {
      if (r.user()) {
        users.add(new UserTarget(r.id(), r.teamId()));
        return;
      }
      channels.add(r.id());
      if (r.teamId() != null) {
        channelTeams.put(r.id(), r.teamId());
      }
    }
  }

  private void submit(AlertNotification n) {
    if (n.recipients().isEmpty()) {
      return;
    }
    notificationsSubmitted.increment();
    for (NotificationSink sink : sinks) {
      try {
        sink.submit(n);
      } catch (RuntimeException e) {
        logError("A notification could not be queued for delivery", e);
      }
    }
  }

  private Map<String, String> variables(
      LoadedRule lr, UnitState s, Change c, long now, Severity sev) {
    Map<String, String> v = new LinkedHashMap<>();
    AppInfo app = s.appId == null ? null : app(s.appId);
    AlertMetric m = lr.metric;
    v.put("app", app == null ? null : app.name());
    v.put("env", s.env);
    switch (s.targetType) {
      case INSTANCE -> v.put("instance", s.targetName);
      case SERVICE -> v.put("service", s.targetName);
      case EXT_HOST -> v.put("host", s.targetName);
      default -> {}
    }
    if (m == AlertMetric.METRIC_QUERY && lr.spec.query() != null) {
      // ADR-0011 C-295 (3): the queried metric, its unit and the group of the unit.
      MetricRun run = metricRuns.get(s.ruleId);
      String unit = run == null ? null : run.unit;
      for (String k : List.of("instance", "service", "host")) {
        String g = s.group.get(k);
        if (g != null) {
          v.put(k, g);
        }
      }
      v.put("metric", lr.spec.query().name());
      v.put("group", s.group.isEmpty() ? null : s.targetName);
      v.put("value", MetricQueries.format(s.value, unit));
      v.put("threshold", MetricQueries.format(s.threshold, unit));
    } else {
      v.put("metric", m.wire());
      v.put("value", format(m, s.value));
      v.put("threshold", format(m, s.threshold));
    }
    v.put("severity", sev.wire());
    int seconds =
        c.durationS() > 0
            ? c.durationS()
            : StateMachine.seconds(now - (s.firingSinceMs >= 0 ? s.firingSinceMs : now));
    v.put("duration", RuleDurations.human(Duration.ofSeconds(seconds)));
    long firing = s.firingSinceMs >= 0 ? s.firingSinceMs : now;
    v.put("started_at", STARTED_AT.format(Instant.ofEpochMilli(firing).atZone(zone)));
    v.put("link", link(s, firing));
    v.put("runbook", lr.spec.runbookUrl());
    v.put("rule", lr.spec.name());
    if (c.notification() != AlertNotification.Kind.RESOLVED && s.eventId != null) {
      v.put("ack_link", DeepLinks.ack(publicUrl, s.eventId));
    }
    return v;
  }

  /**
   * What a notification of a unit of no application is about (ADR-0011 C-341 (3)): the group of a
   * metric query unit ({@link Grouper#target}); null otherwise (a server self alert says "server").
   */
  private static String target(LoadedRule lr, UnitState s) {
    if (lr.metric != AlertMetric.METRIC_QUERY || lr.spec.query() == null) {
      return null;
    }
    return Grouper.target(s.appId, s.group, lr.spec.query().groupBy());
  }

  private String link(UnitState s, long firingMs) {
    UUID id = s.eventId != null ? s.eventId : UUID.randomUUID();
    if (s.targetType == TargetType.METRIC && s.group != null && s.group.containsKey("db_entity")) {
      // ADR-0011 C-323: a database metric alert opens its database (or query) screen.
      String db = DeepLinks.database(publicUrl, s.group, Instant.ofEpochMilli(firingMs), id);
      if (db != null) {
        return db;
      }
    }
    return DeepLinks.alert(
        publicUrl, s.appId, s.env, s.targetType, s.targetId, Instant.ofEpochMilli(firingMs), id);
  }

  /** A value with its unit, for messages. */
  static String format(AlertMetric m, Double value) {
    if (value == null) {
      return null;
    }
    double v = value;
    return switch (m.unit()) {
      case MS -> String.format(Locale.ROOT, "%.0f ms", v);
      case SECONDS -> String.format(Locale.ROOT, "%.1f s", v);
      case DAYS -> String.format(Locale.ROOT, "%.1f days", v);
      case RATIO -> String.format(Locale.ROOT, "%.1f%%", v * 100);
      case SCORE -> String.format(Locale.ROOT, "%.2f", v);
      case PER_SECOND -> String.format(Locale.ROOT, "%.1f/s", v);
      case PER_MINUTE -> String.format(Locale.ROOT, "%.1f/min", v);
      case STATE -> v >= 1 ? "DOWN" : "UP";
      case FACTOR -> String.format(Locale.ROOT, "x%.1f", v);
      case NUMBER -> MetricQueries.format(v, null);
      case COUNT ->
          v == Math.rint(v)
              ? String.format(Locale.ROOT, "%.0f", v)
              : String.format(Locale.ROOT, "%.2f", v);
    };
  }

  /**
   * Pushes one stored transition on the {@code alert} topic. The push names the hold of the
   * transition's notification like its {@code alert_events} row (held by a maintenance window or
   * inhibited by a firing), so the browser does not sound or notify a held alert (ADR-0011 C-313,
   * 12 §5.14.3).
   */
  private void publish(LoadedRule lr, UnitState s, Change c, long now, Hold hold) {
    RealtimeBus b = bus.getIfAvailable();
    if (b == null) {
      return;
    }
    try {
      AppInfo app = s.appId == null ? null : app(s.appId);
      long firing = s.firingSinceMs >= 0 ? s.firingSinceMs : now;
      AlertPushEvent e =
          new AlertPushEvent(
              c.eventId(),
              now,
              s.appId,
              app == null ? null : app.name(),
              s.env,
              s.targetType.wire(),
              s.targetId,
              s.targetName,
              lr.row.id(),
              lr.spec.name(),
              lr.metric.wire(),
              c.severity() == null ? null : c.severity().wire(),
              c.to().name(),
              s.value,
              s.threshold,
              c.durationS(),
              // The same value as the alert_events row of this transition (C-228 (2)).
              c.reason() == null ? null : c.reason().wire(),
              DeepLinks.alert(
                  publicUrl,
                  s.appId,
                  s.env,
                  s.targetType,
                  s.targetId,
                  Instant.ofEpochMilli(firing),
                  c.eventId()),
              c.from().name(),
              heldBy(hold),
              inhibitedBy(hold));
      b.publishAlert(s.appId, s.env, now, e.toJson());
    } catch (RuntimeException ex) {
      LOG.debug("The alert push failed: {}", ex.toString());
    }
  }

  /** The maintenance window of a held transition with its name while it is active, or null. */
  private AlertPushEvent.HeldByMaintenance heldBy(Hold hold) {
    if (hold.maintenanceId() == null) {
      return null;
    }
    String name = null;
    for (MaintenanceWindow w : coverage.active()) {
      if (w.id().equals(hold.maintenanceId())) {
        name = w.name();
        break;
      }
    }
    return new AlertPushEvent.HeldByMaintenance(hold.maintenanceId(), name);
  }

  /** The inhibiting firing of a held transition with its rule while it is known, or null. */
  private AlertPushEvent.InhibitedBy inhibitedBy(Hold hold) {
    if (hold.source() == null) {
      return null;
    }
    for (UnitState u : units.values()) {
      if (hold.source().equals(u.eventId)) {
        LoadedRule source = rules.get(u.ruleId);
        return new AlertPushEvent.InhibitedBy(
            hold.source(), u.ruleId, source == null ? null : source.spec.name());
      }
    }
    return new AlertPushEvent.InhibitedBy(hold.source(), null, null);
  }

  private void refreshActive(long now) {
    List<ActiveAlert> out = new ArrayList<>();
    Map<String, Integer> counts = new HashMap<>();
    for (UnitState s : units.values()) {
      if (s.severity != null) {
        counts.merge(s.severity.wire() + "|" + s.state.name(), 1, Integer::sum);
      }
      if (!s.state.active()) {
        continue;
      }
      LoadedRule lr = rules.get(s.ruleId);
      if (lr == null) {
        continue;
      }
      AppInfo app = s.appId == null ? null : app(s.appId);
      long firing = s.firingSinceMs >= 0 ? s.firingSinceMs : now;
      out.add(
          new ActiveAlert(
              s.eventId,
              Instant.ofEpochMilli(firing),
              s.appId,
              app == null ? null : app.name(),
              s.env,
              s.targetType.wire(),
              s.targetId == null ? null : Long.toUnsignedString(s.targetId),
              s.targetName,
              s.ruleId,
              lr.spec.name(),
              lr.metric.wire(),
              s.severity == null ? Severity.WARN.wire() : s.severity.wire(),
              s.state.name(),
              s.value,
              s.threshold,
              StateMachine.seconds(now - firing),
              s.ackedBy,
              s.ackedByName,
              s.ackedAtMs >= 0 ? Instant.ofEpochMilli(s.ackedAtMs) : null,
              s.ackNote,
              DeepLinks.alert(
                  publicUrl,
                  s.appId,
                  s.env,
                  s.targetType,
                  s.targetId,
                  Instant.ofEpochMilli(firing),
                  s.eventId),
              s.state == AlertState.ACKED && s.ackExpiresMs >= 0
                  ? Instant.ofEpochMilli(s.ackExpiresMs)
                  : null,
              s.maintenanceId,
              maintenanceName(s.maintenanceId),
              s.group));
    }
    out.sort(Comparator.comparing(ActiveAlert::ts).reversed());
    active = List.copyOf(out);
    RealtimeBus b = bus.getIfAvailable();
    if (b != null) {
      Map<Integer, int[]> firingByApp = new HashMap<>();
      for (ActiveAlert a : out) {
        if (a.appId() != null) {
          int[] c = firingByApp.computeIfAbsent(a.appId(), k -> new int[2]);
          c["critical".equals(a.severity()) ? 0 : 1]++;
        }
      }
      b.updateFiring(firingByApp);
    }
    stateGauges.forEach((k, n) -> n.set(counts.getOrDefault(k, 0)));
  }

  /** The name of a window of the last snapshot, or null. */
  private String maintenanceName(UUID id) {
    if (id == null) {
      return null;
    }
    for (MaintenanceWindow w : coverage.all()) {
      if (w.id().equals(id)) {
        return w.name();
      }
    }
    return null;
  }

  // --- metric query rules (ADR-0011 C-295 (3)) ------------------------------------------------

  /**
   * Starts the queries of the {@code metric_query} rules that are due: enabled, at most {@value
   * #MAX_METRIC_QUERY_RULES} by creation (the others show {@code rule_limit}), inside their active
   * time and outside their recurring mutes, not in flight, and evaluated {@value
   * #METRIC_QUERY_INTERVAL_MS} ms ago or never. A query in flight for {@value
   * #METRIC_QUERY_TIMEOUT_MS} ms is cancelled ({@code query_timeout}).
   */
  private void scheduleMetricQueries(long now) {
    List<LoadedRule> due = new ArrayList<>();
    for (LoadedRule lr : rules.values()) {
      if (lr.metric == AlertMetric.METRIC_QUERY && lr.spec.enabled() && lr.spec.query() != null) {
        due.add(lr);
      }
    }
    Set<UUID> live = new HashSet<>();
    due.forEach(lr -> live.add(lr.row.id()));
    for (Map.Entry<UUID, MetricRun> e : List.copyOf(metricRuns.entrySet())) {
      if (!live.contains(e.getKey())) {
        Future<?> f = e.getValue().inFlight;
        if (f != null) {
          f.cancel(true);
        }
        metricRuns.remove(e.getKey());
      }
    }
    due.sort(
        Comparator.comparing(
                (LoadedRule lr) -> lr.row.createdAt(),
                Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(lr -> lr.row.id()));
    var local = Instant.ofEpochMilli(now).atZone(zone);
    int n = 0;
    for (LoadedRule lr : due) {
      MetricRun run = metricRuns.computeIfAbsent(lr.row.id(), k -> new MetricRun());
      if (++n > MAX_METRIC_QUERY_RULES) {
        run.fail(
            "rule_limit",
            "rule_limit",
            "More than "
                + MAX_METRIC_QUERY_RULES
                + " metric query rules: this rule is not evaluated",
            now);
        continue;
      }
      if (run.inFlight != null) {
        if (now - run.inFlightSinceMs >= METRIC_QUERY_TIMEOUT_MS) {
          run.inFlight.cancel(true);
          run.inFlight = null;
          run.seq++;
          evaluationErrors.increment();
          run.fail(
              "error",
              "query_timeout",
              "The metric store did not answer within "
                  + (METRIC_QUERY_TIMEOUT_MS / 60_000)
                  + " minutes",
              now);
        }
        continue;
      }
      if (run.lastStartMs != Long.MIN_VALUE && now - run.lastStartMs < METRIC_QUERY_INTERVAL_MS) {
        continue;
      }
      if (!Gates.active(lr.spec, local) || Gates.scheduleMuted(lr.spec, local)) {
        continue;
      }
      submitMetricQuery(lr, run, now);
    }
    publishMetricStatus();
  }

  /** Hands one rule's query to the metric query threads; its outcome comes back by the inbox. */
  private void submitMetricQuery(LoadedRule lr, MetricRun run, long now) {
    run.lastStartMs = now;
    MetricQueryService service;
    try {
      service = metricQueries.get();
    } catch (RuntimeException e) {
      service = null;
    }
    ExecutorService ex = metricExecutor;
    if (service == null || ex == null) {
      run.fail(
          "error",
          "store_unavailable",
          "The generic metric store is not available on this server",
          now);
      return;
    }
    MetricQuery query = MetricQueries.request(lr.spec.query(), lr.spec.window(), now);
    UUID ruleId = lr.row.id();
    int version = lr.row.version();
    long seq = ++run.seq;
    MetricQueryService svc = service;
    try {
      run.inFlightSinceMs = now;
      run.inFlight =
          ex.submit(
              () -> {
                long started = System.nanoTime();
                MetricOutcome outcome;
                try {
                  MetricQueryResult r = svc.query(query, null);
                  outcome =
                      r == null
                          ? MetricOutcome.failed(
                              "query_failed", "The metric store returned no result", started)
                          : MetricOutcome.of(r, started);
                } catch (IllegalArgumentException e) {
                  outcome =
                      MetricOutcome.failed(
                          "invalid_query",
                          "The metric store refused the query: "
                              + clip(String.valueOf(e.getMessage()), 300),
                          started);
                } catch (RuntimeException e) {
                  outcome =
                      MetricOutcome.failed(
                          "query_failed",
                          "The metric store query failed (" + e.getClass().getSimpleName() + ")",
                          started);
                }
                MetricOutcome done = outcome;
                inbox.add(() -> applyMetricOutcome(ruleId, version, seq, done));
              });
    } catch (RejectedExecutionException e) {
      run.inFlight = null;
      evaluationErrors.increment();
      run.fail("error", "overloaded", "Too many metric queries are waiting; retried", now);
    }
  }

  /**
   * Applies one rule's query outcome on the engine thread (ADR-0011 C-295 (3)). An outcome of an
   * older query, of a changed, disabled or removed rule is dropped. A failure changes no unit: the
   * rule shows the error and its open alerts stay as they are.
   */
  private void applyMetricOutcome(UUID ruleId, int version, long seq, MetricOutcome outcome) {
    MetricRun run = metricRuns.get(ruleId);
    if (run == null || run.seq != seq) {
      return;
    }
    run.inFlight = null;
    LoadedRule lr = rules.get(ruleId);
    if (lr == null
        || lr.metric != AlertMetric.METRIC_QUERY
        || !lr.spec.enabled()
        || lr.spec.query() == null
        || lr.row.version() != version) {
      return;
    }
    long now = clock.millis();
    run.durationMs = outcome.durationMs();
    if (outcome.result() == null) {
      evaluationErrors.increment();
      logError(
          "A metric query alert rule could not be evaluated",
          new IllegalStateException(outcome.errorCode() + ": " + outcome.message()));
      run.fail("error", outcome.errorCode(), outcome.message(), now);
      publishMetricStatus();
      return;
    }
    MetricQueryResult r = outcome.result();
    run.unit = r.unit();
    List<MetricQueries.Group> groups = MetricQueries.groups(r, lr.spec.query());
    boolean truncated = r.truncated() || groups.size() > MAX_METRIC_GROUPS;
    if (groups.size() > MAX_METRIC_GROUPS) {
      groups = groups.subList(0, MAX_METRIC_GROUPS);
    }
    evaluateMetricGroups(lr, groups, truncated, now);
    run.lastAttemptMs = now;
    run.lastEvaluatedMs = now;
    run.groups = groups.size();
    run.errorCode = null;
    if (truncated) {
      run.state = "group_limit";
      run.message =
          "The query returns more than "
              + MAX_METRIC_GROUPS
              + " groups: the "
              + MAX_METRIC_GROUPS
              + " with the highest values are evaluated; narrow the filters or the group-by";
    } else if (groups.isEmpty()) {
      run.state = "no_series";
      run.message =
          "No series of "
              + lr.spec.query().name()
              + " matches the query in the window: check the metric name and the filters";
    } else {
      run.state = "ok";
      run.message = null;
    }
    publishMetricStatus();
    refreshActive(now);
  }

  /**
   * One evaluation of a rule's groups: every group of the result is evaluated with its value (a
   * group without a value in the window gets the {@code no_data} policy); unless the result was cut
   * at the group limit, a unit missing from it gets no value too, is dropped when it has nothing to
   * remember (OK or resolved with {@code no_data: ignore}), and resolves ({@code target_gone}) and
   * is dropped after {@value #METRIC_GROUP_EXPIRY_MS} ms without data while other groups report.
   */
  private void evaluateMetricGroups(
      LoadedRule lr, List<MetricQueries.Group> groups, boolean truncated, long now) {
    UUID ruleId = lr.row.id();
    String defaultEnv = singleEnv(lr.spec.query());
    Set<String> seen = new HashSet<>();
    for (MetricQueries.Group g : groups) {
      String unitKey = MetricQueries.unitKey(g.group());
      if (!seen.add(unitKey)) {
        continue;
      }
      UnitState s =
          units.computeIfAbsent(
              key(ruleId, unitKey), k -> newMetricUnit(lr, unitKey, g.group(), defaultEnv));
      s.groupSeenMs = now;
      evaluateMetricUnit(lr, s, g.value(), now);
    }
    if (truncated) {
      // The groups beyond the limit were cut: whether a missing unit still reports is unknown.
      return;
    }
    boolean anySeries = !groups.isEmpty();
    List<UnitState> missing = new ArrayList<>();
    for (UnitState s : units.values()) {
      if (s.ruleId.equals(ruleId) && !seen.contains(s.unitKey)) {
        missing.add(s);
      }
    }
    missing.sort(Comparator.comparingLong(s -> s.groupSeenMs));
    int over = seen.size() + missing.size() - MAX_METRIC_UNITS_PER_RULE;
    for (UnitState s : missing) {
      if (s.groupSeenMs < 0) {
        s.groupSeenMs = now;
      }
      boolean expired = anySeries && now - s.groupSeenMs >= METRIC_GROUP_EXPIRY_MS;
      if (expired || over > 0) {
        over--;
        List<Change> changes = StateMachine.expireGroup(s, now);
        if (!changes.isEmpty()) {
          apply(lr, s, changes, now);
        }
        dropUnit(s);
        continue;
      }
      if (lr.spec.noData() == RuleSpec.NoData.IGNORE
          && (s.state == AlertState.OK || s.state == AlertState.RESOLVED)) {
        dropUnit(s);
        continue;
      }
      evaluateMetricUnit(lr, s, null, now);
    }
  }

  /** One evaluation of one metric query unit (the same steps as every other evaluated unit). */
  private void evaluateMetricUnit(LoadedRule lr, UnitState s, Double value, long now) {
    MetricValue v = value == null ? MetricValue.noData(0) : MetricValue.of(value);
    evaluations.increment();
    List<Change> changes = UnitEvaluation.evaluate(lr.spec, lr.metric, s, v, now);
    if (!changes.isEmpty()) {
      apply(lr, s, changes, now);
    }
    policyRenotifies(lr, s, now);
    markCovered(lr, s);
  }

  /** A new unit of a group: no application, the group's or the query's single environment. */
  private UnitState newMetricUnit(
      LoadedRule lr, String unitKey, Map<String, String> group, String defaultEnv) {
    UnitState s = new UnitState(lr.row.id(), unitKey);
    s.appId = null;
    String env = group.getOrDefault("env", defaultEnv);
    s.env = env == null || env.isEmpty() || env.length() > 32 ? null : env;
    s.targetType = TargetType.METRIC;
    s.targetId = null;
    s.group = group;
    s.targetName = MetricQueries.text(group, lr.spec.query().name());
    s.stateSinceMs = clock.millis();
    return s;
  }

  /** The environment a query filters to (exactly one {@code env} value), or null. */
  private static String singleEnv(RuleSpec.MetricQuerySpec q) {
    List<String> envs = q == null ? null : q.filters().get("env");
    return envs != null && envs.size() == 1 ? envs.get(0) : null;
  }

  /** Removes a unit from memory and from {@code alert_states}. */
  private void dropUnit(UnitState s) {
    String unit = key(s.ruleId, s.unitKey);
    units.remove(unit);
    policyRenotify.remove(unit);
    policyRenotifyCount.remove(unit);
    try {
      stateStore.delete(s.ruleId, s.unitKey);
    } catch (RuntimeException e) {
      evaluationErrors.increment();
      logError("An alert state could not be removed", e);
    }
  }

  /** Publishes the evaluation state of every metric query rule (with its alerting units now). */
  private void publishMetricStatus() {
    if (metricRuns.isEmpty()) {
      if (!metricStatus.isEmpty()) {
        metricStatus = Map.of();
      }
      return;
    }
    Map<UUID, Integer> alerting = new HashMap<>();
    for (UnitState u : units.values()) {
      if (u.state.active() && metricRuns.containsKey(u.ruleId)) {
        alerting.merge(u.ruleId, 1, Integer::sum);
      }
    }
    Map<UUID, MetricRuleStatus> out = new LinkedHashMap<>();
    metricRuns.forEach((id, run) -> out.put(id, run.status(alerting.getOrDefault(id, 0))));
    metricStatus = java.util.Collections.unmodifiableMap(out);
  }

  /**
   * Waits (from a caller thread) for the metric queries in flight, then runs one cycle so that
   * their outcomes are applied (tests; {@link #evaluateNow}).
   */
  private void awaitMetricQueries() {
    if (Thread.currentThread() == engineThread) {
      return;
    }
    List<Future<?>> pending =
        call(
            () -> {
              List<Future<?>> out = new ArrayList<>();
              for (MetricRun run : metricRuns.values()) {
                if (run.inFlight != null) {
                  out.add(run.inFlight);
                }
              }
              return out;
            });
    if (pending.isEmpty()) {
      return;
    }
    for (Future<?> f : pending) {
      try {
        f.get(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      } catch (ExecutionException
          | TimeoutException
          | java.util.concurrent.CancellationException e) {
        // the outcome (or its absence) is the rule's status
      }
    }
    call(
        () -> {
          cycle(false);
          return null;
        });
  }

  /** The outcome of one metric query: a result, or an error code with its message. */
  private record MetricOutcome(
      MetricQueryResult result, String errorCode, String message, long durationMs) {

    static MetricOutcome of(MetricQueryResult r, long startedNanos) {
      return new MetricOutcome(r, null, null, elapsedMs(startedNanos));
    }

    static MetricOutcome failed(String code, String message, long startedNanos) {
      return new MetricOutcome(null, code, message, elapsedMs(startedNanos));
    }

    private static long elapsedMs(long startedNanos) {
      return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
    }
  }

  /** The schedule and last outcome of one metric query rule (engine thread). */
  private static final class MetricRun {
    long lastStartMs = Long.MIN_VALUE;
    long seq;
    Future<?> inFlight;
    long inFlightSinceMs = -1;
    String state = "pending";
    String errorCode;
    String message;
    int groups;
    long lastEvaluatedMs = -1;
    long lastAttemptMs = -1;
    Long durationMs;
    String unit;

    void fail(String state, String code, String message, long now) {
      this.state = state;
      this.errorCode = code;
      this.message = message;
      this.lastAttemptMs = now;
    }

    MetricRuleStatus status(int alerting) {
      return new MetricRuleStatus(
          state,
          errorCode,
          message,
          groups,
          alerting,
          lastEvaluatedMs < 0 ? null : Instant.ofEpochMilli(lastEvaluatedMs),
          lastAttemptMs < 0 ? null : Instant.ofEpochMilli(lastAttemptMs),
          durationMs,
          unit);
    }
  }

  // --- transitions to the listeners and captures ---------------------------------------------

  /**
   * After a stored transition: the evidence capture of a critical firing (C-285 (6)) and the
   * transition listeners (the cross-lane contract).
   */
  private void afterTransition(LoadedRule lr, UnitState s, Change c, long now, Hold hold) {
    if (!c.persist() || lr == null) {
      return;
    }
    maybeCapture(lr, s, c, now, hold);
    List<AlertTransitionListener> known = transitionListeners;
    ExecutorService ex = transitionExecutor;
    if ((known != null && known.isEmpty()) || ex == null) {
      return;
    }
    // ADR-0011 C-337: who the engine sent a FIRING to, and what the unit is about.
    List<UUID> channels = List.of();
    List<UUID> teams = List.of();
    AlertUnitEntities.Resolved entities = unitEntities(s);
    if (c.to() == AlertState.FIRING && !hold.held()) {
      Severity sev = c.severity() == null ? Severity.WARN : c.severity();
      RoutingConfig.PeopleRoute route =
          route(lr, s, sev, AlertNotification.Kind.FIRING, labels(lr, s, sev), now);
      List<UUID> ch = new ArrayList<>();
      for (RoutingConfig.Recipient r : route.recipients()) {
        if (!r.user()) {
          ch.add(r.id());
        }
      }
      channels = ch;
      teams = new ArrayList<>(firingTeams(s, sev, route, now));
    }
    AlertTransition t =
        new AlertTransition(
            c.eventId(),
            Instant.ofEpochMilli(now),
            s.ruleId,
            lr.spec.name(),
            s.appId,
            s.env,
            s.targetType.wire(),
            s.targetId,
            s.targetName,
            c.from().name(),
            c.to().name(),
            c.severity() == null ? null : c.severity().wire(),
            lr.spec.options().declareIncident() == RuleSpec.DeclareIncident.ON_CRITICAL,
            lr.metric != null && lr.metric.source() == AlertMetric.Source.SELF,
            channels,
            teams,
            s.group,
            entities.entityIds(),
            hold.held() ? hold.source() : null,
            hold.held() ? hold.maintenanceId() : null);
    try {
      ex.execute(
          () -> {
            List<AlertTransitionListener> listeners = transitionListeners;
            if (listeners == null) {
              try {
                listeners = List.copyOf(listenerSource.get());
              } catch (RuntimeException e) {
                LOG.warn("The alert transition listeners could not be resolved: {}", e.toString());
                return;
              }
              transitionListeners = listeners;
            }
            for (AlertTransitionListener l : listeners) {
              try {
                l.onTransition(t);
              } catch (RuntimeException e) {
                LOG.warn("An alert transition listener failed: {}", e.getClass().getSimpleName());
              }
            }
          });
    } catch (RejectedExecutionException e) {
      transitionsDropped.increment();
    }
  }

  /**
   * The evidence capture of a unit that just became critical FIRING (a firing or a rise to
   * critical), once per firing (C-285 (6)).
   */
  private void maybeCapture(LoadedRule lr, UnitState s, Change c, long now, Hold hold) {
    FireCaptureSink sink = captureSink;
    RuleSpec.Capture mode = lr.spec.options().onFireCapture();
    if (sink == null
        || mode == RuleSpec.Capture.NONE
        || s.captured
        || s.appId == null
        || s.eventId == null
        || c.to() != AlertState.FIRING
        || c.severity() != Severity.CRITICAL
        || (c.notification() != AlertNotification.Kind.FIRING
            && c.notification() != AlertNotification.Kind.ESCALATED)) {
      return;
    }
    s.captured = true;
    saveState(s);
    Integer instance = s.targetType == TargetType.INSTANCE ? s.instanceId() : null;
    try {
      sink.capture(
          new FireCapture(
              s.eventId,
              Instant.ofEpochMilli(s.eventTsMs >= 0 ? s.eventTsMs : now),
              s.ruleId,
              s.appId,
              instance,
              instance == null ? null : s.targetName,
              mode,
              hold.maintenanceId() != null || s.maintenanceId != null));
    } catch (RuntimeException e) {
      logError("An evidence capture could not be queued", e);
    }
  }

  // --- rules and state ------------------------------------------------------------------------

  private void loadRules() {
    Map<UUID, LoadedRule> loaded = new LinkedHashMap<>();
    Set<UUID> live = new HashSet<>();
    for (AlertRuleRow row : ruleStore.listLive()) {
      live.add(row.id());
      try {
        RuleSpec spec = RuleCodec.parseStored(row.specJson());
        AlertMetric metric = AlertMetric.of(spec.metric());
        if (metric != null) {
          loaded.put(row.id(), new LoadedRule(row, spec, metric));
        }
      } catch (RuntimeException e) {
        LOG.warn("Alert rule {} has an invalid stored definition and is skipped", row.id());
      }
    }
    long now = clock.millis();
    Set<UUID> gone = new HashSet<>();
    for (UnitState s : List.copyOf(units.values())) {
      LoadedRule lr = loaded.get(s.ruleId);
      if (lr != null && lr.spec.enabled()) {
        continue;
      }
      LoadedRule old = rules.get(s.ruleId);
      if (s.state.active() && old != null) {
        // Still a live row: disabled, or no longer evaluable (invalid definition, unknown metric).
        AlertReason reason =
            live.contains(s.ruleId) ? AlertReason.RULE_DISABLED : AlertReason.RULE_DELETED;
        List<Change> changes =
            StateMachine.resolveNow(
                s, s.value == null ? 0 : s.value, AlertNotification.Kind.RESOLVED, reason, now);
        apply(old, s, changes, now);
      }
      units.remove(key(s.ruleId, s.unitKey));
      gone.add(s.ruleId);
    }
    for (UUID id : gone) {
      try {
        stateStore.deleteRule(id);
      } catch (RuntimeException e) {
        logError("Alert states could not be removed", e);
      }
    }
    metricQueryChanges(loaded, now);
    rules.clear();
    rules.putAll(loaded);
  }

  /**
   * The units of a {@code metric_query} rule whose query now names another metric or other group-by
   * keys (ADR-0011 C-295 (3)): their groups no longer exist, so the active ones resolve ({@code
   * rule_disabled}: these units can no longer be evaluated) and all are dropped. A rule whose
   * version changed is evaluated again at the next cycle.
   */
  private void metricQueryChanges(Map<UUID, LoadedRule> loaded, long now) {
    for (Map.Entry<UUID, LoadedRule> e : loaded.entrySet()) {
      LoadedRule old = rules.get(e.getKey());
      LoadedRule lr = e.getValue();
      if (old == null || old.metric != AlertMetric.METRIC_QUERY) {
        continue;
      }
      MetricRun run = metricRuns.get(e.getKey());
      if (run != null && old.row.version() != lr.row.version()) {
        run.lastStartMs = Long.MIN_VALUE;
        run.seq++;
        run.inFlight = null;
      }
      RuleSpec.MetricQuerySpec a = old.spec.query();
      RuleSpec.MetricQuerySpec b = lr.spec.query();
      boolean sameGroups =
          a != null
              && b != null
              && lr.metric == AlertMetric.METRIC_QUERY
              && a.name().equals(b.name())
              && a.groupBy().equals(b.groupBy());
      if (sameGroups) {
        continue;
      }
      for (UnitState s : List.copyOf(units.values())) {
        if (!s.ruleId.equals(e.getKey())) {
          continue;
        }
        if (s.state.active()) {
          apply(
              old,
              s,
              StateMachine.resolveNow(
                  s,
                  s.value == null ? 0 : s.value,
                  AlertNotification.Kind.RESOLVED,
                  AlertReason.RULE_DISABLED,
                  now),
              now);
        }
        dropUnit(s);
      }
    }
  }

  private void restoreStates() {
    for (StateRow row : stateStore.loadAll()) {
      LoadedRule lr = rules.get(row.ruleId());
      if (lr == null) {
        continue;
      }
      Unit u = Unit.of(row.unitKey());
      UnitState s = new UnitState(row.ruleId(), row.unitKey());
      s.appId = row.appId();
      s.env = row.env();
      s.targetType = u == null ? TargetType.APP : u.type;
      s.targetId = row.targetId();
      s.targetName = row.targetName();
      AlertState st = AlertState.of(row.state());
      s.state = st == AlertState.RESOLVED ? AlertState.OK : st;
      s.severity = s.state == AlertState.OK ? null : severity(row.severity());
      s.stateSinceMs = ms(row.stateSince());
      s.pendingSinceMs = ms(row.pendingSince());
      s.firingSinceMs = ms(row.firingSince());
      s.recoverSinceMs = ms(row.recoverSince());
      s.lastNotifiedMs = ms(row.lastNotifiedAt());
      s.deescalateTo = severity(row.deescalateTo());
      s.beforeNoData = row.beforeNoData() == null ? null : AlertState.of(row.beforeNoData());
      s.eventId = row.eventId();
      s.eventTsMs = ms(row.eventTs());
      s.value = row.value();
      s.threshold = row.threshold();
      s.ackedBy = row.ackedBy();
      s.ackedAtMs = ms(row.ackedAt());
      s.ackNote = row.ackNote();
      s.inhibitedBy = s.state.active() ? row.inhibitedBy() : null;
      s.firingNotified = !s.state.active() || row.firingNotified();
      Preparedness p = row.preparedness();
      s.maintenanceId = s.state.active() ? p.maintenanceId() : null;
      s.ackExpiresMs = s.state == AlertState.ACKED ? ms(p.ackExpiresAt()) : -1;
      s.escalationBaseMs = ms(p.escalationBaseAt());
      s.escalationSent.addAll(p.escalationSent());
      s.renotifyCount = p.renotifyCount();
      s.captured = p.captured();
      if (s.targetType == TargetType.METRIC) {
        // ADR-0011 C-295 (3): the group values; the 24-hour expiry clock starts again now.
        s.group = row.groupValues();
        s.groupSeenMs = clock.millis();
      }
      units.put(key(row.ruleId(), row.unitKey()), s);
    }
    refreshActive(clock.millis());
  }

  private UnitState newUnit(LoadedRule lr, Unit u, String env) {
    UnitState s = new UnitState(lr.row.id(), u.key);
    s.appId = lr.spec.target().appId();
    s.env = env;
    s.targetType = u.type;
    s.targetId = u.id == null ? null : Long.parseUnsignedLong(u.id);
    s.stateSinceMs = clock.millis();
    return s;
  }

  private String targetName(UnitState s) {
    try {
      return switch (s.targetType) {
        case INSTANCE -> {
          var info = apps.instances(List.of(s.targetId.intValue())).get(s.targetId.intValue());
          yield info == null ? s.unitKey : info.name();
        }
        case SERVICE -> names.name(s.appId, DictionaryNames.Kind.SERVICE, s.targetId);
        case EXT_HOST -> names.name(s.appId, DictionaryNames.Kind.HOST, s.targetId);
        case APP -> {
          AppInfo app = s.appId == null ? null : app(s.appId);
          yield app == null ? null : app.name();
        }
        case SERVER -> "server";
        case SLO -> sloNames.apply(s.targetId);
        case METRIC -> {
          LoadedRule lr = rules.get(s.ruleId);
          String name = lr == null || lr.spec.query() == null ? s.unitKey : lr.spec.query().name();
          yield MetricQueries.text(s.group, name);
        }
      };
    } catch (RuntimeException e) {
      return null;
    }
  }

  private AppInfo app(int appId) {
    AppInfo a = appCache.get(appId);
    if (a == null && !appCache.containsKey(appId)) {
      a = apps.app(appId).orElse(null);
      appCache.put(appId, a);
    }
    return a;
  }

  private static StateRow row(UnitState s) {
    return new StateRow(
        s.ruleId,
        s.unitKey,
        s.appId,
        s.env,
        s.targetType.wire(),
        s.targetId,
        s.targetName == null
            ? null
            : clip(s.targetName, AlertEventRepository.MAX_TARGET_NAME_CHARS),
        s.state.name(),
        s.severity == null ? null : s.severity.wire(),
        Instant.ofEpochMilli(s.stateSinceMs),
        instant(s.pendingSinceMs),
        instant(s.firingSinceMs),
        instant(s.recoverSinceMs),
        instant(s.lastNotifiedMs),
        s.deescalateTo == null ? null : s.deescalateTo.wire(),
        s.beforeNoData == null ? null : s.beforeNoData.name(),
        s.eventId,
        instant(s.eventTsMs),
        s.value,
        s.threshold,
        s.ackedBy,
        instant(s.ackedAtMs),
        s.ackNote == null ? null : clip(s.ackNote, AlertEventRepository.MAX_NOTE_CHARS),
        s.inhibitedBy,
        s.firingNotified,
        new Preparedness(
            s.maintenanceId,
            instant(s.ackExpiresMs),
            instant(s.escalationBaseMs),
            List.copyOf(s.escalationSent),
            s.renotifyCount,
            s.captured),
        s.group);
  }

  private static String clip(String s, int max) {
    return s.length() <= max ? s : s.substring(0, max);
  }

  private static Instant instant(long ms) {
    return ms < 0 ? null : Instant.ofEpochMilli(ms);
  }

  private static long ms(Instant i) {
    return i == null ? -1 : i.toEpochMilli();
  }

  private static Severity severity(String wire) {
    if (wire == null) {
      return null;
    }
    return wire.equals("critical") ? Severity.CRITICAL : Severity.WARN;
  }

  static String key(UUID ruleId, String unitKey) {
    return ruleId + "|" + unitKey;
  }

  private <T> T call(Callable<T> task) {
    if (Thread.currentThread() == engineThread) {
      try {
        return task.call();
      } catch (RuntimeException e) {
        throw e;
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    }
    ScheduledExecutorService ex = executor;
    if (ex == null || !running) {
      throw new IllegalStateException("The alert engine is not running");
    }
    Future<T> f = ex.submit(task);
    try {
      return f.get(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while waiting for the alert engine", e);
    } catch (ExecutionException e) {
      if (e.getCause() instanceof RuntimeException re) {
        throw re;
      }
      throw new IllegalStateException(e.getCause());
    } catch (TimeoutException e) {
      f.cancel(false);
      throw new IllegalStateException("The alert engine did not answer in time", e);
    }
  }

  private void logError(String what, RuntimeException e) {
    long now = System.nanoTime();
    if (now - lastErrorLogNanos >= TimeUnit.MINUTES.toNanos(1)) {
      lastErrorLogNanos = now;
      LOG.warn("{}: {} (further failures this minute are only counted)", what, e.toString());
    } else {
      LOG.debug("{}: {}", what, e.toString());
    }
  }

  private record LoadedRule(AlertRuleRow row, RuleSpec spec, AlertMetric metric) {}

  /**
   * One evaluation unit.
   *
   * @param key the unit key
   * @param type the target type of the unit
   * @param id the instance, service or host id (decimal), null for the application or server
   */
  private record Unit(String key, TargetType type, String id) {

    static Unit of(TargetType type, String id) {
      String prefix =
          switch (type) {
            case INSTANCE -> "instance:";
            case SERVICE -> "service:";
            case EXT_HOST -> "host:";
            case SLO -> "slo:";
            default -> "";
          };
      return new Unit(prefix + id, type, id);
    }

    static Unit of(String key) {
      if (key.equals("app")) {
        return new Unit(key, TargetType.APP, null);
      }
      if (MetricQueries.isUnitKey(key)) {
        return new Unit(key, TargetType.METRIC, null);
      }
      if (key.equals("server") || key.startsWith("channel:")) {
        return new Unit(key, TargetType.SERVER, null);
      }
      int colon = key.indexOf(':');
      if (colon < 0) {
        return null;
      }
      String id = key.substring(colon + 1);
      return switch (key.substring(0, colon)) {
        case "instance" -> new Unit(key, TargetType.INSTANCE, id);
        case "service" -> new Unit(key, TargetType.SERVICE, id);
        case "host" -> new Unit(key, TargetType.EXT_HOST, id);
        case "slo" -> new Unit(key, TargetType.SLO, id);
        default -> null;
      };
    }

    Integer instanceId() {
      return type == TargetType.INSTANCE ? Integer.valueOf(id) : null;
    }
  }
}

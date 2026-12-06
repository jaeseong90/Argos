/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.capture;

import io.argos.server.admin.command.CommandKind;
import io.argos.server.admin.command.CommandRouter;
import io.argos.server.alert.rule.RuleSpec;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorBody;
import io.argos.server.session.AgentSession;
import io.argos.server.session.SessionRegistry;
import io.argos.server.storage.postgres.alert.capture.AlertCaptureRepository;
import io.argos.server.storage.postgres.alert.capture.AlertCaptureRepository.CaptureRow;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * The evidence capture of a critical alert (ADR-0010 C-285 (6), rule option {@code
 * on_fire_capture}): on its own thread ({@code argos-alert-capture}) it picks the instances ({@link
 * CapturePlan#pick}: the alert's instance, else up to 3 live instances with the most active
 * transactions), takes a slot of the server-wide budget (20 per 10 minutes) and requests a thread
 * dump through {@link CommandRouter#issueAsSystem} (actor {@code system}), so every per-instance
 * limit of the command path applies (one in flight, 10 per minute, the heap histogram's cooldown).
 * For {@code thread_dump_and_histogram} the heap histogram follows when the instance has no command
 * in flight any more (at most {@value #HISTOGRAM_WAIT_S} seconds later). Every attempt is one
 * {@code alert_event_captures} row with the command or the reason it was not issued. Heap dumps are
 * never captured automatically (SEC-94).
 */
@Component
public class FireCaptureService implements FireCaptureSink, DisposableBean {

  /** Requests queued at most (a burst beyond is dropped and counted). */
  static final int MAX_QUEUE = 200;

  /** Seconds the heap histogram waits for the thread dump to finish at most. */
  static final int HISTOGRAM_WAIT_S = 130;

  /** Seconds between two looks at an instance's command in flight. */
  static final int POLL_S = 2;

  /** Days the capture rows are kept (as the command results, 30 days). */
  static final int KEEP_DAYS = 30;

  private static final Logger LOG = LoggerFactory.getLogger(FireCaptureService.class);

  private final ObjectProvider<CommandRouter> router;
  private final ObjectProvider<SessionRegistry> sessions;
  private final AlertCaptureRepository store;
  private final Clock clock;
  private final CapturePlan.Budget budget = new CapturePlan.Budget();
  private final ScheduledThreadPoolExecutor executor;
  private final Counter dropped;
  private final Counter issued;
  private final Counter skipped;

  public FireCaptureService(
      ObjectProvider<CommandRouter> router,
      ObjectProvider<SessionRegistry> sessions,
      AlertCaptureRepository store,
      Clock clock,
      MeterRegistry meters) {
    this.router = router;
    this.sessions = sessions;
    this.store = store;
    this.clock = clock;
    this.executor =
        new ScheduledThreadPoolExecutor(
            1,
            r -> {
              Thread t = new Thread(r, "argos-alert-capture");
              t.setDaemon(true);
              return t;
            });
    this.executor.setRemoveOnCancelPolicy(true);
    this.dropped =
        Counter.builder("argos.alert.captures")
            .tag("outcome", "dropped")
            .description("Evidence captures of critical alerts (ADR-0010 C-285 (6))")
            .register(meters);
    this.issued =
        Counter.builder("argos.alert.captures")
            .tag("outcome", "issued")
            .description("Evidence captures of critical alerts (ADR-0010 C-285 (6))")
            .register(meters);
    this.skipped =
        Counter.builder("argos.alert.captures")
            .tag("outcome", "skipped")
            .description("Evidence captures of critical alerts (ADR-0010 C-285 (6))")
            .register(meters);
    var unused = this.executor.scheduleWithFixedDelay(this::retention, 1, 60, TimeUnit.MINUTES);
  }

  @Override
  public void capture(FireCapture request) {
    if (request.mode() == RuleSpec.Capture.NONE) {
      return;
    }
    if (executor.getQueue().size() >= MAX_QUEUE) {
      dropped.increment();
      return;
    }
    try {
      executor.execute(() -> handle(request));
    } catch (RejectedExecutionException e) {
      dropped.increment();
    }
  }

  /** Handles one request now (the capture thread; tests call it directly). */
  void handle(FireCapture request) {
    try {
      if (request.heldByMaintenance()) {
        skip(request, request.instanceId(), request.instanceName(), "thread_dump", "maintenance");
        return;
      }
      List<CapturePlan.Candidate> picked = CapturePlan.pick(live(request), request.instanceId());
      if (picked.isEmpty()) {
        skip(request, request.instanceId(), request.instanceName(), "thread_dump", "no_instance");
        return;
      }
      for (CapturePlan.Candidate c : picked) {
        boolean dump = issue(request, c, CommandKind.THREAD_DUMP);
        if (dump && request.mode() == RuleSpec.Capture.THREAD_DUMP_AND_HISTOGRAM) {
          histogramLater(request, c, 0);
        }
      }
    } catch (RuntimeException e) {
      LOG.warn("An evidence capture failed: {}", e.getClass().getSimpleName());
    }
  }

  private List<CapturePlan.Candidate> live(FireCapture request) {
    SessionRegistry registry = sessions.getIfAvailable();
    if (registry == null || request.appId() == null) {
      return List.of();
    }
    long now = clock.millis();
    List<CapturePlan.Candidate> out = new ArrayList<>();
    for (AgentSession s : registry.byApp(request.appId())) {
      AgentSession.ActiveSnapshot snap = s.latestSnapshot();
      int active =
          snap == null || now - snap.receivedAtMs() > 15_000
              ? -1
              : (int)
                  Math.min(
                      Integer.MAX_VALUE, Integer.toUnsignedLong(snap.snapshot().getTotalActive()));
      out.add(new CapturePlan.Candidate(s.instanceId(), s.instanceName(), active));
    }
    return out;
  }

  private void histogramLater(FireCapture request, CapturePlan.Candidate c, int waitedS) {
    try {
      var unused =
          executor.schedule(
              () -> {
                CommandRouter r = router.getIfAvailable();
                if (r != null && r.idle(c.instanceId())) {
                  issue(request, c, CommandKind.HEAP_HISTOGRAM);
                } else if (waitedS + POLL_S >= HISTOGRAM_WAIT_S) {
                  skip(request, c.instanceId(), c.name(), "heap_histogram", "in_flight");
                } else {
                  histogramLater(request, c, waitedS + POLL_S);
                }
              },
              POLL_S,
              TimeUnit.SECONDS);
    } catch (RejectedExecutionException e) {
      dropped.increment();
    }
  }

  /** Issues one command; true when it was issued. */
  private boolean issue(FireCapture request, CapturePlan.Candidate c, CommandKind kind) {
    String kindName = kind == CommandKind.HEAP_HISTOGRAM ? "heap_histogram" : "thread_dump";
    CommandRouter r = router.getIfAvailable();
    if (r == null) {
      skip(request, c.instanceId(), c.name(), kindName, "error");
      return false;
    }
    if (!budget.take(clock.millis())) {
      skip(request, c.instanceId(), c.name(), kindName, "server_cap");
      return false;
    }
    try {
      CommandRouter.Issued done = r.issueAsSystem(c.instanceId(), kind);
      record(request, c.instanceId(), c.name(), kindName, done.commandId(), null);
      issued.increment();
      return true;
    } catch (ApiException e) {
      budget.giveBack();
      skip(request, c.instanceId(), c.name(), kindName, reason(e));
      return false;
    }
  }

  /** The skip reason of a refused command. */
  static String reason(ApiException e) {
    return switch (e.errorCode()) {
      case RATE_LIMITED -> cooldown(e) ? "cooldown" : "rate_limited";
      case INVALID_STATE -> "in_flight";
      case INSTANCE_OFFLINE, NOT_FOUND -> "instance_offline";
      case SECRET_UNAVAILABLE -> "secret_unavailable";
      default -> "error";
    };
  }

  private static boolean cooldown(ApiException e) {
    for (ErrorBody.Detail d : e.details()) {
      if ("cooldown".equals(d.reason())) {
        return true;
      }
    }
    return false;
  }

  private void skip(
      FireCapture request, Integer instanceId, String instanceName, String kind, String reason) {
    skipped.increment();
    record(request, instanceId, instanceName, kind, null, reason);
  }

  private void record(
      FireCapture request,
      Integer instanceId,
      String instanceName,
      String kind,
      UUID commandId,
      String reason) {
    try {
      store.insert(
          new CaptureRow(
              UUID.randomUUID(),
              request.eventId(),
              request.eventTs(),
              request.ruleId(),
              request.appId(),
              instanceId,
              instanceName,
              kind,
              commandId,
              reason,
              clock.instant(),
              null));
    } catch (RuntimeException e) {
      LOG.warn("An evidence capture row could not be stored: {}", e.getClass().getSimpleName());
    }
  }

  private void retention() {
    try {
      store.deleteOlderThan(clock.instant().minus(Duration.ofDays(KEEP_DAYS)));
    } catch (RuntimeException e) {
      LOG.debug("Old evidence capture rows could not be deleted: {}", e.toString());
    }
  }

  /** The time now (tests). */
  Instant now() {
    return clock.instant();
  }

  @Override
  public void destroy() {
    executor.shutdownNow();
  }
}

/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.admin.profiling;

import io.argos.proto.v1.AgentEvent;
import io.argos.proto.v1.AgentEventType;
import io.argos.proto.v1.ConfigApplyResult;
import io.argos.proto.v1.ConfigPush;
import io.argos.proto.v1.RejectedKey;
import io.argos.server.admin.configchange.AllowPatterns;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.query.UntrustedStrings;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.Role;
import io.argos.server.session.AgentSession;
import io.argos.server.session.SessionRegistry;
import io.argos.server.session.api.AgentEventSink;
import io.argos.server.session.api.ConfigApplyResultFilter;
import io.argos.server.session.api.SessionMessenger;
import io.argos.server.storage.postgres.profiling.ProfilingRepository;
import io.argos.server.storage.postgres.profiling.ProfilingRepository.NewSession;
import io.argos.server.storage.postgres.profiling.ProfilingRepository.SessionRow;
import io.argos.server.storage.query.DictionaryNames;
import io.argos.server.storage.query.QueryExecutor;
import io.argos.server.storage.query.QueryOptions;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryRow;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;

/**
 * Dynamic method profiling sessions (F-A18, ADR-0010 C-279 (6); 12 §6.3, 14 §4.10, 16 §5.6).
 *
 * <p><b>Start</b> ({@link #start}, administrators only: a bytecode change): the methods (1 to
 * {@value #MAX_METHODS} items {@code <class glob>#<method glob>}, no suffix; a class glob under a
 * forbidden prefix of SEC-25 is {@code 400 forbidden_pattern}, as on the agent) and the TTL (1 to
 * 30 minutes, default 10) → the instance (404) with a live session ({@code 409 instance_offline})
 * whose agent allows both session keys in its local {@code remote-config.allow} ({@code 409
 * profiling_not_allowed}) and has no live session yet ({@code 409 profiling_running}) → a {@code
 * profiling_sessions} row ({@code starting}) → a {@code ConfigPush} whose {@code change_id} is the
 * session id. The agent's {@code ConfigApplyResult} makes it {@code active} (started now, ending
 * after the TTL) or {@code failed} with the agent's reject code; no answer within {@link
 * #RESULT_TIMEOUT} is {@code failed} ({@code no_result}).
 *
 * <p><b>End</b>: the agent reverts the session by itself when the TTL ends (also without the
 * server) and reports {@code AgentEvent PROFILING_ENDED}; the server records the end by its own
 * clock as well ({@link #tick}: an active session past its end is {@code expired}), and notes the
 * agent's report ({@code agent_reverted_at}). An early stop ({@link #stop}) pushes an empty list
 * under its own change id: {@code stopped} when the agent applied it, otherwise the session stays
 * {@code active} until its TTL.
 *
 * <p><b>Summary</b> ({@link #summary}): the METHOD steps of the instance's profiled transactions in
 * the session window, per method (calls, total, average, maximum, an example transaction).
 *
 * <p>Audit: the closed list of 16 §11.1 has no profiling event, so a start, a stop and an end are
 * {@code CUSTOM_METHOD_CHANGED} (target {@code profiling_session}, {@code after.profiling} = {@code
 * start}, {@code stop} or {@code end}).
 */
public class ProfilingService implements ConfigApplyResultFilter, AgentEventSink {

  /** Methods of a session at most (C-279 (6)). */
  public static final int MAX_METHODS = 50;

  /** Characters of one method item at most (the agent's item limit). */
  public static final int MAX_ITEM_CHARS = 800;

  /** TTL bounds and default in minutes. */
  public static final int MIN_TTL_MINUTES = 1;

  public static final int MAX_TTL_MINUTES = 30;
  public static final int DEFAULT_TTL_MINUTES = 10;

  /** Sessions of an instance listed at most. */
  public static final int MAX_LIST = 50;

  /** Methods of a summary at most. */
  public static final int MAX_SUMMARY_ROWS = 200;

  /** A push without its {@code ConfigApplyResult} for this long has no answer. */
  public static final Duration RESULT_TIMEOUT = Duration.ofSeconds(30);

  /** The agent keys of a session (docs/agent-config.md "Profiling sessions"). */
  public static final String METHODS_KEY = "instrumentation.profiling.methods";

  public static final String TTL_KEY = "instrumentation.profiling.ttl-seconds";

  /** Class name prefixes no item may name (16 §5.6, SEC-25; the agent's list). */
  public static final List<String> FORBIDDEN_PREFIXES =
      List.of(
          "java.", "javax.", "jakarta.", "jdk.", "sun.", "com.sun.", "io.argos.", "net.bytebuddy.");

  static final Pattern ITEM = Pattern.compile("[A-Za-z0-9_$.*?]{1,512}#[A-Za-z0-9_$*?<>]{1,256}");

  private static final Logger LOG = LoggerFactory.getLogger(ProfilingService.class);

  /** A push waiting for its answer: the start or the stop of a session. */
  private record Pending(UUID sessionId, boolean stop, long sentAtMs) {}

  /** One method of a summary. */
  public record MethodSummary(
      String methodId,
      @Nullable String method,
      long calls,
      long totalMs,
      double avgMs,
      long maxMs,
      long transactions,
      String exampleTxId,
      @Nullable Instant exampleTs) {}

  /** A summary: the window it covers and its methods. */
  public record Summary(
      SessionRow session,
      @Nullable Instant from,
      @Nullable Instant to,
      List<MethodSummary> methods) {}

  private final ProfilingRepository repository;
  private final SessionMessenger messenger;
  private final SessionRegistry sessions;
  private final AuditService audit;
  private final QueryExecutor queries;
  private final DictionaryNames dictionary;
  private final Clock clock;
  private final Duration retention;
  private final Executor worker;
  private final Map<UUID, Pending> pending = new ConcurrentHashMap<>();

  public ProfilingService(
      ProfilingRepository repository,
      SessionMessenger messenger,
      SessionRegistry sessions,
      AuditService audit,
      QueryExecutor queries,
      DictionaryNames dictionary,
      Clock clock,
      Duration retention,
      Executor worker) {
    this.repository = repository;
    this.messenger = messenger;
    this.sessions = sessions;
    this.audit = audit;
    this.queries = queries;
    this.dictionary = dictionary;
    this.clock = clock;
    this.retention = retention;
    this.worker = worker;
  }

  // --- Start and stop --------------------------------------------------------------------------

  /**
   * Starts a session on an instance (see the class comment).
   *
   * @throws ApiException 400, 403, 404, 409 as the class comment says
   */
  public SessionRow start(
      ArgosPrincipal principal,
      Actor actor,
      int instanceId,
      @Nullable List<String> methods,
      @Nullable Integer ttlMinutes) {
    requireAdmin(principal);
    int minutes = ttlMinutes == null ? DEFAULT_TTL_MINUTES : ttlMinutes;
    if (minutes < MIN_TTL_MINUTES || minutes > MAX_TTL_MINUTES) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "ttl_minutes is 1 to 30")
          .detail("ttl_minutes", "out_of_range");
    }
    List<String> items = checkMethods(methods);
    int appId =
        repository.appOf(instanceId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    Optional<AgentSession> live = sessions.find(instanceId);
    if (live.isEmpty() || !messenger.hasLiveSession(instanceId)) {
      throw new ApiException(ErrorCode.INSTANCE_OFFLINE);
    }
    AllowPatterns allow = AllowPatterns.of(live.get().remoteConfigAllow());
    if (!allow.matches(METHODS_KEY) || !allow.matches(TTL_KEY)) {
      throw new ApiException(
              ErrorCode.INVALID_STATE,
              "The agent's remote-config.allow does not name instrumentation.profiling.*")
          .detail("instance_id", "profiling_not_allowed");
    }
    long now = clock.millis();
    UUID id = UUID.randomUUID();
    int ttlS = minutes * 60;
    try {
      repository.insert(
          new NewSession(
              id, appId, instanceId, items, ttlS, principal.userId(), Instant.ofEpochMilli(now)));
    } catch (DuplicateKeyException e) {
      throw running();
    }
    ConfigPush push =
        ConfigPush.newBuilder()
            .setChangeId(id.toString())
            .putValues(METHODS_KEY, flowList(items))
            .putValues(TTL_KEY, Integer.toString(ttlS))
            .setIssuedAtMs(now)
            .build();
    pending.put(id, new Pending(id, false, now));
    if (!messenger.pushConfig(instanceId, push)) {
      pending.remove(id);
      repository.markFailed(id, Instant.ofEpochMilli(now), "no_result", "instance_offline");
      throw new ApiException(ErrorCode.INSTANCE_OFFLINE);
    }
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("profiling", "start");
    after.put("instance_id", instanceId);
    after.put("ttl_s", ttlS);
    after.put("methods", items);
    record(actor, id, instanceId, after);
    return repository.find(id).orElseThrow(() -> new ApiException(ErrorCode.STORAGE_UNAVAILABLE));
  }

  /**
   * Stops an active session early (an empty list under its own change id).
   *
   * @throws ApiException 403, 404, 409 {@code invalid_state} when it is not active, 409 {@code
   *     instance_offline} without a live session (the TTL still ends it)
   */
  public SessionRow stop(ArgosPrincipal principal, Actor actor, UUID sessionId) {
    requireAdmin(principal);
    SessionRow row = find(sessionId);
    if (!ProfilingRepository.ACTIVE.equals(row.status())) {
      throw new ApiException(ErrorCode.INVALID_STATE, "The session is not active")
          .detail("status", row.status());
    }
    if (!messenger.hasLiveSession(row.instanceId())) {
      throw new ApiException(ErrorCode.INSTANCE_OFFLINE);
    }
    UUID change = UUID.randomUUID();
    if (!repository.markStopping(sessionId, principal.userId(), change)) {
      throw new ApiException(ErrorCode.INVALID_STATE, "The session is not active");
    }
    long now = clock.millis();
    pending.put(change, new Pending(sessionId, true, now));
    ConfigPush push =
        ConfigPush.newBuilder()
            .setChangeId(change.toString())
            .putValues(METHODS_KEY, "[]")
            .setIssuedAtMs(now)
            .build();
    if (!messenger.pushConfig(row.instanceId(), push)) {
      pending.remove(change);
      repository.revertStopping(sessionId);
      throw new ApiException(ErrorCode.INSTANCE_OFFLINE);
    }
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("profiling", "stop");
    after.put("instance_id", row.instanceId());
    record(actor, sessionId, row.instanceId(), after);
    return find(sessionId);
  }

  /**
   * The checked method items: trimmed, duplicates removed, 1 to {@value #MAX_METHODS}, each {@code
   * <class glob>#<method glob>} without a suffix, no class glob under a forbidden prefix.
   */
  static List<String> checkMethods(@Nullable List<String> methods) {
    if (methods == null || methods.isEmpty()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "At least one method is required")
          .detail("methods", "required");
    }
    Set<String> out = new LinkedHashSet<>();
    for (int i = 0; i < methods.size(); i++) {
      String raw = methods.get(i);
      String item = raw == null ? "" : raw.strip();
      if (item.isEmpty() || item.length() > MAX_ITEM_CHARS || !ITEM.matcher(item).matches()) {
        throw new ApiException(
                ErrorCode.INVALID_REQUEST, "A method is not <class glob>#<method glob>")
            .detail("methods[" + i + "]", "invalid_format");
      }
      String prefix = forbiddenPrefix(item);
      if (prefix != null) {
        throw new ApiException(
                ErrorCode.INVALID_REQUEST,
                "A method names a class under a forbidden prefix (" + prefix + ")")
            .detail("methods[" + i + "]", "forbidden_pattern");
      }
      out.add(item);
    }
    if (out.size() > MAX_METHODS) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "At most 50 methods per session")
          .detail("methods", "too_many");
    }
    return List.copyOf(out);
  }

  /** The forbidden prefix the item's class glob starts with, or null. */
  static @Nullable String forbiddenPrefix(String item) {
    int hash = item.indexOf('#');
    String classGlob = hash < 0 ? item : item.substring(0, hash);
    for (String prefix : FORBIDDEN_PREFIXES) {
      if (classGlob.startsWith(prefix)) {
        return prefix;
      }
    }
    return null;
  }

  /** The YAML flow list the agent reads ({@code KeySpec.splitList}). */
  static String flowList(List<String> items) {
    StringBuilder out = new StringBuilder("[");
    for (int i = 0; i < items.size(); i++) {
      out.append(i == 0 ? "" : ", ").append('"').append(items.get(i)).append('"');
    }
    return out.append(']').toString();
  }

  // --- Agent answers -----------------------------------------------------------------------------

  @Override
  public boolean claim(int instanceId, ConfigApplyResult result) {
    UUID change;
    try {
      change = UUID.fromString(result.getChangeId());
    } catch (IllegalArgumentException e) {
      return false;
    }
    Pending p = pending.get(change);
    if (p == null) {
      // A push of this node before a restart: the start's id is the session id, a stop's id is
      // recorded on its session.
      try {
        Optional<SessionRow> start = repository.find(change);
        if (start.isPresent()) {
          p = new Pending(change, false, 0);
        } else {
          Optional<SessionRow> stop = repository.findByStopChange(change);
          if (stop.isEmpty()) {
            return false;
          }
          p = new Pending(stop.get().id(), true, 0);
        }
      } catch (RuntimeException e) {
        return false;
      }
    }
    Pending answered = p;
    pending.remove(change);
    submit(() -> answered(instanceId, answered, result));
    return true;
  }

  /** The answer to a start or a stop (worker). */
  private void answered(int instanceId, Pending p, ConfigApplyResult result) {
    Optional<SessionRow> found = repository.find(p.sessionId());
    if (found.isEmpty() || found.get().instanceId() != instanceId) {
      return;
    }
    SessionRow row = found.get();
    Instant now = clock.instant();
    boolean applied = result.getAppliedKeysList().contains(METHODS_KEY);
    if (p.stop()) {
      if (applied) {
        repository.markStopped(row.id(), now);
      } else {
        repository.revertStopping(row.id());
      }
      return;
    }
    if (applied) {
      repository.markActive(
          row.id(), now, now.plusSeconds(row.ttlS()), result.getRetransformedClasses());
    } else {
      String code = "rejected";
      for (RejectedKey k : result.getRejectedList()) {
        code = k.getCode().name().toLowerCase(Locale.ROOT);
        break;
      }
      repository.markFailed(row.id(), now, "rejected", code);
    }
  }

  @Override
  public void onEvent(int instanceId, AgentEvent event) {
    if (event.getType() != AgentEventType.PROFILING_ENDED) {
      return;
    }
    String detail = event.getDetail();
    int space = detail.indexOf(' ');
    UUID id;
    try {
      id = UUID.fromString(space < 0 ? detail : detail.substring(0, space));
    } catch (IllegalArgumentException e) {
      return;
    }
    submit(() -> reverted(instanceId, id));
  }

  /** The agent's report that it reverted a session (worker). */
  void reverted(int instanceId, UUID id) {
    Optional<SessionRow> row = repository.find(id);
    if (row.isEmpty() || row.get().instanceId() != instanceId) {
      return;
    }
    Instant now = clock.instant();
    repository.markAgentReverted(id, now);
    if (ProfilingRepository.ACTIVE.equals(row.get().status())
        || ProfilingRepository.STOPPING.equals(row.get().status())) {
      Instant end =
          row.get().endsAt() != null && row.get().endsAt().isBefore(now) ? row.get().endsAt() : now;
      if (repository.markExpired(id, end)) {
        ended(row.get(), "ttl");
      }
    }
  }

  // --- Periodic check
  // ------------------------------------------------------------------------------

  /**
   * Every few seconds: unanswered starts fail ({@code no_result}), unanswered stops go back to
   * {@code active}, active sessions past their end expire (recorded at their end). Public for tests
   * that move a clock.
   */
  public void tick() {
    long now = clock.millis();
    List<SessionRow> live;
    try {
      live = repository.live();
    } catch (RuntimeException e) {
      LOG.debug("The profiling session check failed: {}", e.getClass().getSimpleName());
      return;
    }
    for (SessionRow row : live) {
      switch (row.status()) {
        case ProfilingRepository.STARTING -> {
          if (now - row.requestedAt().toEpochMilli() >= RESULT_TIMEOUT.toMillis()) {
            pending.remove(row.id());
            repository.markFailed(row.id(), Instant.ofEpochMilli(now), "no_result", "no_result");
          }
        }
        case ProfilingRepository.STOPPING -> {
          if (row.endsAt() != null && !row.endsAt().isAfter(Instant.ofEpochMilli(now))) {
            expire(row);
          } else if (stopUnanswered(row, now)) {
            repository.revertStopping(row.id());
          }
        }
        default -> {
          if (row.endsAt() != null && !row.endsAt().isAfter(Instant.ofEpochMilli(now))) {
            expire(row);
          }
        }
      }
    }
  }

  private boolean stopUnanswered(SessionRow row, long now) {
    UUID change = row.stopChangeId();
    Pending p = change == null ? null : pending.get(change);
    if (p == null) {
      return true;
    }
    if (now - p.sentAtMs() >= RESULT_TIMEOUT.toMillis()) {
      pending.remove(change);
      return true;
    }
    return false;
  }

  private void expire(SessionRow row) {
    if (repository.markExpired(row.id(), row.endsAt())) {
      ended(row, "ttl");
    }
  }

  /** The retention (hourly): sessions that ended longer ago than the command results are kept. */
  public void retention() {
    try {
      int n = repository.deleteEndedBefore(clock.instant().minus(retention));
      if (n > 0) {
        LOG.info("Deleted {} ended profiling sessions", n);
      }
    } catch (RuntimeException e) {
      LOG.warn("The profiling session retention failed: {}", e.getClass().getSimpleName());
    }
  }

  // --- Reads -----------------------------------------------------------------------------------

  /** A session (404 when it does not exist). */
  public SessionRow find(UUID id) {
    return repository.find(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
  }

  /** The newest sessions of an instance (404 for an unknown instance). */
  public List<SessionRow> list(int instanceId, int limit) {
    if (repository.appOf(instanceId).isEmpty()) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    return repository.listByInstance(instanceId, Math.max(1, Math.min(MAX_LIST, limit)));
  }

  /**
   * The per-method summary of a session: the window from its start to its end (or now), the METHOD
   * steps of the instance's profiled transactions that started in it. A session that never started
   * has no window and no rows.
   */
  public Summary summary(UUID id) {
    SessionRow row = find(id);
    Instant from = row.startedAt();
    if (from == null) {
      return new Summary(row, null, null, List.of());
    }
    Instant now = clock.instant();
    Instant to = row.endedAt() != null ? row.endedAt() : now;
    if (row.endsAt() != null && row.endsAt().isBefore(to)) {
      to = row.endsAt();
    }
    if (!to.isAfter(from)) {
      return new Summary(row, from, to, List.of());
    }
    QueryParams params =
        QueryParams.create()
            .uint32("app", row.appId())
            .uint32("instance", row.instanceId())
            .dateTime64("from", from)
            .dateTime64("to", to)
            .int64("limit", MAX_SUMMARY_ROWS);
    List<QueryRow> rows =
        queries.query("profiling/summary", params, QueryOptions.defaults()).rows();
    List<Long> keys = new ArrayList<>();
    rows.forEach(r -> keys.add(r.getLong("method_id")));
    Map<Long, String> names = new LinkedHashMap<>();
    dictionary
        .names(row.appId(), DictionaryNames.Kind.METHOD, keys)
        .forEach((k, v) -> names.put(k, UntrustedStrings.name(v).value()));
    List<MethodSummary> out = new ArrayList<>(rows.size());
    for (QueryRow r : rows) {
      long methodId = r.getLong("method_id");
      long calls = r.getLong("calls");
      long total = r.getLong("total_ms");
      out.add(
          new MethodSummary(
              Long.toUnsignedString(methodId),
              names.get(methodId),
              calls,
              total,
              calls == 0 ? 0.0 : Math.round(total * 1000.0 / calls) / 1000.0,
              r.getLong("max_ms"),
              r.getLong("transactions"),
              r.getUInt64("example_tx_id"),
              r.isNull("example_ts") ? null : r.getInstant("example_ts")));
    }
    return new Summary(row, from, to, out);
  }

  // --- Helpers -----------------------------------------------------------------------------------

  private void ended(SessionRow row, String reason) {
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("profiling", "end");
    after.put("instance_id", row.instanceId());
    after.put("reason", reason);
    record(Actor.system(), row.id(), row.instanceId(), after);
  }

  private void record(Actor actor, UUID id, int instanceId, Map<String, Object> after) {
    try {
      audit.record(
          AuditEvent.CUSTOM_METHOD_CHANGED,
          actor,
          new Target("profiling_session", id.toString(), Integer.toString(instanceId)),
          AuditResult.success(),
          null,
          after);
    } catch (RuntimeException e) {
      LOG.debug("An audit record failed: {}", e.getClass().getSimpleName());
    }
  }

  private void submit(Runnable task) {
    try {
      worker.execute(
          () -> {
            try {
              task.run();
            } catch (RuntimeException e) {
              LOG.warn("A profiling task failed: {}", e.getClass().getSimpleName());
            }
          });
    } catch (RejectedExecutionException e) {
      LOG.debug("A profiling task was dropped: the worker is busy");
    }
  }

  private static ApiException running() {
    return new ApiException(
            ErrorCode.INVALID_STATE, "A profiling session of this instance is running")
        .detail("instance_id", "profiling_running");
  }

  private static void requireAdmin(ArgosPrincipal principal) {
    if (!principal.hasRole(Role.ADMIN)) {
      throw new ApiException(
          ErrorCode.FORBIDDEN, "Profiling sessions require the administrator role");
    }
  }
}

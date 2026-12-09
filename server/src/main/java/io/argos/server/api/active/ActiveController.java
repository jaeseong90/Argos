/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.active;

import io.argos.proto.v1.ActiveTransaction;
import io.argos.proto.v1.ActiveTransactionSnapshot;
import io.argos.proto.v1.SqlParamMode;
import io.argos.server.api.apps.InstanceStates;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosAudit;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosPii;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.api.query.QueryLimits;
import io.argos.server.api.query.ResponseEnvelope;
import io.argos.server.api.query.UntrustedStrings;
import io.argos.server.api.transactions.BindParams;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import io.argos.server.auth.AppAccessPolicy;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.session.AgentSession;
import io.argos.server.session.SessionRegistry;
import io.argos.server.storage.query.DictionaryNames;
import io.argos.server.storage.query.DictionaryNames.Kind;
import io.argos.server.storage.query.lookup.AppDirectory;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The running transactions of an application (14 §4.9, F-U04): the latest active-transaction
 * snapshot of every live session in the collector's in-memory {@link SessionRegistry} (WO-21,
 * 5-second snapshots), filtered, with names. Only instances with a live session are listed, each
 * with its state from the instance state machine ({@link InstanceStates}, 12 §4.2; ADR-0010 C-218
 * (4)), the same value as in {@code GET /apps/{appId}/instances}.
 */
@RestController
@RequiresRole(Role.VIEWER)
public class ActiveController {

  /** Most items of a response (14 §4.9). */
  public static final int MAX_ITEMS = 2_000;

  /** Bind values in a single-transaction response (10 §20.2 "≤ 16개"). */
  public static final int MAX_BINDS = 16;

  private static final Set<String> STATES = ActiveItems.STATES;

  private static final Pattern TX_ID = Pattern.compile("[0-9]{1,20}");

  private final SessionRegistry sessions;
  private final DictionaryNames names;
  private final AppDirectory directory;
  private final AppAccessPolicy access;
  private final InstanceStates states;
  private final ActiveThresholds thresholds;
  private final AuditService audit;

  public ActiveController(
      SessionRegistry sessions,
      DictionaryNames names,
      AppDirectory directory,
      AppAccessPolicy access,
      InstanceStates states,
      ActiveThresholds thresholds,
      AuditService audit) {
    this.sessions = sessions;
    this.names = names;
    this.directory = directory;
    this.access = access;
    this.states = states;
    this.thresholds = thresholds;
    this.audit = audit;
  }

  /** The running transactions (14 §4.9). */
  @GetMapping(value = "/api/v1/apps/{appId}/active", produces = MediaType.APPLICATION_JSON_VALUE)
  @Operation(
      operationId = "active_get",
      summary = "Running transactions of an application",
      description =
          "The latest 5-second snapshot of every live agent session (memory). At most 2,000"
              + " items, longest first (meta.truncated). per_instance lists only the instances"
              + " with a live session, each with its instance state (UP, WARN, STALE, DOWN) as in"
              + " GET /apps/{appId}/instances. default_thresholds_ms are the operator-wide default"
              + " elapsed-colour thresholds of the screen (argos.ui.active-thresholds-ms)."
              + " step_elapsed_ms, step_target, step_rows, http_detail and sql_count describe the"
              + " current SQL, fetch, connection wait or outgoing call when the agent sends them"
              + " (C-319); SQL bind values are never in this list (GET /apps/{appId}/active/{txId}).")
  @ArgosLimits(rowsMax = MAX_ITEMS)
  @ArgosSource({"memory:active_snapshots", "postgres:dictionary"})
  public ResponseEnvelope<ActiveTransactions> active(
      @PathVariable("appId") int appId,
      @Parameter(description = "Instances, repeatable, at most 100")
          @RequestParam(value = "instance", required = false)
          List<Integer> instance,
      @Parameter(description = "HTTP (default), BATCH, MESSAGE, ALL")
          @RequestParam(value = "kind", required = false)
          String kind,
      @Parameter(description = "SQL, HTTP, DBC, METHOD, ASYNC, FETCH")
          @RequestParam(value = "state", required = false)
          String state,
      @RequestParam(value = "min_elapsed_ms", required = false) Long minElapsedMs) {
    access.check(ArgosPrincipal.current().orElse(null), appId);
    if (appId <= 0 || directory.app(appId).isEmpty()) {
      throw new ApiException(ErrorCode.NOT_FOUND).detail("appId", "unknown");
    }
    Set<Integer> instances =
        new HashSet<>(QueryLimits.array("instance", instance, QueryLimits.MAX_ARRAY_VALUES));
    QueryLimits.TxKind kinds = QueryLimits.kind(kind);
    String wantedState = state == null ? null : state.strip().toUpperCase(Locale.ROOT);
    if (wantedState != null && !STATES.contains(wantedState)) {
      throw new ApiException(ErrorCode.FILTER_INVALID).detail("state", "unsupported_value");
    }
    long minElapsed = minElapsedMs == null ? 0 : minElapsedMs;
    if (minElapsed < 0) {
      throw new ApiException(ErrorCode.FILTER_INVALID).detail("min_elapsed_ms", "out_of_range");
    }

    List<ActiveTransactions.PerInstance> perInstance = new ArrayList<>();
    List<Pending> pending = new ArrayList<>();
    Map<Kind, Set<Long>> keys = new EnumMap<>(Kind.class);
    Instant newest = null;
    List<AgentSession> live = new ArrayList<>(sessions.byApp(appId));
    live.sort(Comparator.comparingInt(AgentSession::instanceId));
    for (AgentSession s : live) {
      if (!instances.isEmpty() && !instances.contains(s.instanceId())) {
        continue;
      }
      AgentSession.ActiveSnapshot latest = s.latestSnapshot();
      ActiveTransactionSnapshot snap = latest == null ? null : latest.snapshot();
      Instant at = snap == null ? null : Instant.ofEpochMilli(snap.getSnapshotTsMs());
      if (at != null && (newest == null || at.isAfter(newest))) {
        newest = at;
      }
      long[] buckets = new long[4];
      long max = -1;
      if (snap != null) {
        for (ActiveTransaction t : snap.getItemsList()) {
          long e = t.getElapsedMs();
          buckets[e < 1_000 ? 0 : e < 3_000 ? 1 : e < 8_000 ? 2 : 3]++;
          max = Math.max(max, e);
          String st = ActiveItems.state(t.getState());
          if (!kinds.storedValues().contains(ActiveItems.kind(t.getKind()))
              || (wantedState != null && !wantedState.equals(st))
              || e < minElapsed) {
            continue;
          }
          pending.add(new Pending(s, t, st));
          ActiveItems.keys(keys, t, st);
        }
      }
      perInstance.add(
          new ActiveTransactions.PerInstance(
              s.instanceId(),
              ActiveItems.clean(s.instanceName()),
              states.state(s.instanceId()),
              at,
              snap == null ? 0 : snap.getTotalActive(),
              max < 0 ? null : max,
              List.of(buckets[0], buckets[1], buckets[2], buckets[3]),
              snap != null && snap.getTruncated()));
    }
    pending.sort(
        Comparator.comparingLong((Pending p) -> p.tx().getElapsedMs())
            .reversed()
            .thenComparingInt(p -> p.session().instanceId())
            .thenComparing(p -> Long.toUnsignedString(p.tx().getTxId())));
    boolean truncated = pending.size() > MAX_ITEMS;
    List<Pending> shown = truncated ? pending.subList(0, MAX_ITEMS) : pending;
    Map<Kind, Map<Long, String>> resolved = new EnumMap<>(Kind.class);
    keys.forEach((k, ids) -> resolved.put(k, names.names(appId, k, ids)));
    List<ActiveTransactions.Item> items = new ArrayList<>(shown.size());
    for (Pending p : shown) {
      // ADR-0011 C-319: a list row never carries the bind values of a running SQL.
      items.add(ActiveItems.item(p.session(), p.tx(), p.state(), resolved));
    }
    return ResponseEnvelope.builder(
            new ActiveTransactions(newest, perInstance, items, thresholds.values()))
        .truncated(truncated)
        .counts(items.size(), pending.size())
        .build();
  }

  private record Pending(AgentSession session, ActiveTransaction tx, String state) {}

  /**
   * One running transaction with its SQL and bind values (14 §4.9, ADR-0011 C-319, 12 §5.14.4,
   * SEC-128): the row of the list plus the normalized SQL and the bind values of a running SQL or
   * fetch by the instance's mode. {@code full} values only for an administrator with {@code
   * pii.view} (audited {@code SENSITIVE_VIEW} type {@code active_binds}); anyone else gets none,
   * {@code params_mode: masked_by_role} and {@code step_detail_restricted}. 404 when the latest
   * snapshot of the instance does not hold the transaction.
   */
  @GetMapping(
      value = "/api/v1/apps/{appId}/active/{txId}",
      produces = MediaType.APPLICATION_JSON_VALUE)
  @ArgosPii
  @ArgosAudit(AuditEvent.SENSITIVE_VIEW)
  @Operation(
      operationId = "active_transaction_get",
      summary = "One running transaction with its SQL and bind values",
      description =
          "The transaction in the latest 5-second snapshot of the instance's live session"
              + " (memory, never stored): the row of GET /apps/{appId}/active plus sql_text (the"
              + " normalized SQL of a running SQL or fetch) and binds (at most 16, as the agent"
              + " rendered them for its capture.sql-parameters mode, sent only once the step ran"
              + " active.detail-min-ms). A full-mode value goes only to an administrator with"
              + " pii.view and is audited (SENSITIVE_VIEW type active_binds); anyone else gets"
              + " params_mode masked_by_role and step_detail_restricted without values. 404 when"
              + " the snapshot does not hold the transaction.")
  @ArgosLimits(rowsMax = 1)
  @ArgosSource({"memory:active_snapshots", "postgres:dictionary"})
  public ResponseEnvelope<ActiveTransactionDetail> transaction(
      @PathVariable("appId") int appId,
      @PathVariable("txId") String txId,
      @Parameter(description = "The instance that runs it (required)", required = true)
          @RequestParam(value = "instance")
          int instance,
      HttpServletRequest request) {
    ArgosPrincipal principal = ArgosPrincipal.current().orElse(null);
    access.check(principal, appId);
    if (appId <= 0 || directory.app(appId).isEmpty()) {
      throw new ApiException(ErrorCode.NOT_FOUND).detail("appId", "unknown");
    }
    if (txId == null || !TX_ID.matcher(txId).matches()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("txId", "invalid_format");
    }
    long id;
    try {
      id = Long.parseUnsignedLong(txId);
    } catch (NumberFormatException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("txId", "invalid_format");
    }
    AgentSession session =
        sessions
            .find(instance)
            .filter(s -> s.appId() == appId)
            .orElseThrow(
                () -> new ApiException(ErrorCode.NOT_FOUND).detail("instance", "no_session"));
    AgentSession.ActiveSnapshot latest = session.latestSnapshot();
    ActiveTransaction found = null;
    if (latest != null) {
      for (ActiveTransaction t : latest.snapshot().getItemsList()) {
        if (t.getTxId() == id) {
          found = t;
          break;
        }
      }
    }
    if (found == null) {
      throw new ApiException(ErrorCode.NOT_FOUND).detail("txId", "not_active");
    }
    String state = ActiveItems.state(found.getState());
    Map<Kind, Set<Long>> keys = new EnumMap<>(Kind.class);
    ActiveItems.keys(keys, found, state);
    Map<Kind, Map<Long, String>> resolved = new EnumMap<>(Kind.class);
    keys.forEach((k, ids) -> resolved.put(k, names.names(appId, k, ids)));
    ActiveTransactions.Item item = ActiveItems.item(session, found, state, resolved);

    boolean sql = "SQL".equals(state) || "FETCH".equals(state);
    String sqlText = null;
    Boolean sqlTruncated = null;
    List<String> binds = null;
    String paramsMode = null;
    boolean restricted = false;
    if (sql) {
      long sqlId = found.getStateNameId();
      if (sqlId != 0) {
        String raw = names.name(appId, Kind.SQL, sqlId);
        UntrustedStrings.Text text =
            UntrustedStrings.sql(raw == null ? DictionaryNames.unknown(sqlId) : raw);
        sqlText = text.value();
        sqlTruncated = text.truncated();
      }
      SqlParamMode mode = session.sqlParamMode();
      paramsMode = paramsMode(mode);
      String detail = found.getStepDetail();
      boolean full = session.sendsFullBindValues();
      boolean mayViewFull =
          principal != null
              && principal.hasRole(Role.ADMIN)
              && principal.hasPermission(ArgosPrincipal.PII_VIEW);
      if (full && !mayViewFull) {
        paramsMode = "masked_by_role";
        restricted = !detail.isEmpty();
      } else if (!detail.isEmpty() && mode != SqlParamMode.SQL_PARAM_MASKED) {
        binds = new ArrayList<>();
        for (String entry : BindParams.entries(detail, MAX_BINDS)) {
          binds.add(UntrustedStrings.name(entry).value());
        }
        if (full && principal != null) {
          Map<String, Object> after = new LinkedHashMap<>();
          after.put("type", "active_binds");
          after.put("tx_id", Long.toUnsignedString(id));
          after.put("app_id", appId);
          after.put("instance_id", instance);
          audit.record(
              AuditEvent.SENSITIVE_VIEW,
              Actor.user(principal, request),
              new Target("transaction", Long.toUnsignedString(id), null),
              AuditResult.success(),
              null,
              after);
        }
      }
    }
    return ResponseEnvelope.builder(
            ActiveTransactionDetail.of(item, sqlText, sqlTruncated, binds, paramsMode, restricted))
        .build();
  }

  /** The {@code params_mode} name of the session's {@code capture.sql-parameters}. */
  private static String paramsMode(SqlParamMode mode) {
    return switch (mode) {
      case SQL_PARAM_MASKED -> "masked";
      case SQL_PARAM_PARTIAL -> "partial";
      default -> "full";
    };
  }
}

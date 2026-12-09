/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.transactions;

import io.argos.server.api.query.UntrustedStrings;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.Role;
import io.argos.server.storage.query.DictionaryNames;
import io.argos.server.storage.query.DictionaryNames.Kind;
import io.argos.server.storage.query.lookup.AppDirectory;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Builds the view of an {@code active_profile} result (ADR-0011 C-319, 12 §5.14.4, 11 §8.2) from
 * the agent's JSON: dictionary ids become names of the instance's application (the transaction
 * detail's kinds, 14 §4.6), times become milliseconds, an SQL step's detail (its bind values,
 * already rendered for the agent's mode) follows the transaction detail's {@code pii.view} rule.
 * Showing {@code full} values is audited {@code SENSITIVE_VIEW} type {@code active_binds}. The
 * agent JSON is untrusted input: unknown fields are ignored, missing ones read as absent, at most
 * {@value #MAX_STEPS} steps are read.
 */
@Component
public class ActiveProfileViews {

  /** Steps read from one result (the agent sends at most its {@code max-steps}, 1,000). */
  static final int MAX_STEPS = TransactionDetailService.MAX_STEPS;

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final String[] FAILURES = {
    null, "timeout", "connect_fail", "http_5xx", "other_error"
  };

  private final DictionaryNames names;
  private final AppDirectory directory;
  private final AuditService audit;

  public ActiveProfileViews(DictionaryNames names, AppDirectory directory, AuditService audit) {
    this.names = names;
    this.directory = directory;
    this.audit = audit;
  }

  /**
   * The view of {@code json}, the result of command {@code commandId} on {@code instanceId}; null
   * when it is not a readable active profile (it is then shown as nothing rather than raw text,
   * which could carry bind values).
   */
  public @Nullable ActiveProfileView view(
      UUID commandId,
      int instanceId,
      @Nullable String json,
      @Nullable ArgosPrincipal principal,
      @Nullable Actor actor) {
    if (json == null || json.isEmpty()) {
      return null;
    }
    JsonNode root;
    try {
      root = JSON.readTree(json);
    } catch (RuntimeException e) {
      return null;
    }
    if (root == null || !root.isObject()) {
      return null;
    }
    AppDirectory.InstanceInfo instance = directory.instances(List.of(instanceId)).get(instanceId);
    int appId = instance == null ? 0 : instance.appId();
    String paramMode = instance == null ? null : instance.sqlParamMode();
    boolean fullMode = paramMode == null || !Set.of("masked", "partial").contains(paramMode);
    boolean mayViewFull =
        principal != null
            && principal.hasRole(Role.ADMIN)
            && principal.hasPermission(ArgosPrincipal.PII_VIEW);

    List<JsonNode> raw = new ArrayList<>();
    JsonNode stepsNode = root.path("steps");
    boolean cut = false;
    if (stepsNode.isArray()) {
      for (JsonNode s : stepsNode) {
        if (raw.size() >= MAX_STEPS) {
          cut = true;
          break;
        }
        if (s.isObject()) {
          raw.add(s);
        }
      }
    }
    Map<Kind, Set<Long>> keys = new EnumMap<>(Kind.class);
    for (JsonNode s : raw) {
      int typeNo = TransactionDetailService.typeNumber(s.path("type").asString(""));
      Kind nk = TransactionDetailService.nameKind(typeNo);
      if (nk != null) {
        add(keys, nk, id(s.path("name_id")));
      }
      Kind tk = TransactionDetailService.targetKind(typeNo);
      if (tk != null) {
        add(keys, tk, id(s.path("target_id")));
      }
    }
    Map<Kind, Map<Long, String>> resolved = new EnumMap<>(Kind.class);
    if (appId > 0) {
      keys.forEach((kind, ids) -> resolved.put(kind, names.names(appId, kind, ids)));
    }

    List<ActiveProfileView.Step> steps = new ArrayList<>(raw.size());
    boolean fullShown = false;
    String profileParamsMode = paramMode;
    for (JsonNode s : raw) {
      int typeNo = TransactionDetailService.typeNumber(s.path("type").asString(""));
      String type = typeNo == 0 ? "UNKNOWN" : s.path("type").asString();
      long nameId = id(s.path("name_id"));
      long targetId = id(s.path("target_id"));
      boolean running = s.path("running").asBoolean(false);
      long elapsedUs = Math.max(0, s.path("elapsed_us").asLong(0));
      long fetchUs = Math.max(0, s.path("fetch_us").asLong(0));
      int status = (int) Math.max(0, s.path("status").asLong(0));
      int failureNo = (int) Math.max(0, s.path("failure").asLong(0));
      int stored = status != 0 ? status : failureNo;
      Integer outStatus = null;
      String failure = null;
      if (typeNo == 5 && stored >= 100) {
        outStatus = stored;
      } else if (stored != 0) {
        outStatus = stored;
        failure = stored < FAILURES.length ? FAILURES[stored] : "other_error";
      }
      Kind nameKind = TransactionDetailService.nameKind(typeNo);
      Kind targetKind = TransactionDetailService.targetKind(typeNo);
      boolean sqlStep = typeNo == 1;
      String detail = s.path("detail").isString() ? s.path("detail").asString() : null;
      String params = null;
      String stepParamsMode = null;
      if (sqlStep) {
        stepParamsMode = paramMode == null ? "full" : paramMode;
        if (detail != null && !detail.isEmpty()) {
          if (fullMode && !mayViewFull) {
            params = UntrustedStrings.name(BindParams.mask(detail)).value();
            stepParamsMode = "masked_by_role";
          } else {
            params = UntrustedStrings.name(detail).value();
            fullShown |= fullMode;
          }
        } else if (fullMode && !mayViewFull) {
          stepParamsMode = "masked_by_role";
        }
        if ("masked_by_role".equals(stepParamsMode)) {
          profileParamsMode = stepParamsMode;
        }
      }
      UntrustedStrings.Text sql =
          sqlStep && nameId != 0 ? UntrustedStrings.sql(raw(resolved, Kind.SQL, nameId)) : null;
      long rows = Math.max(0, s.path("rows").asLong(0));
      long batch = Math.max(0, s.path("batch_size").asLong(0));
      steps.add(
          new ActiveProfileView.Step(
              (int) Math.max(1, s.path("seq").asLong(1)),
              (int) Math.max(0, s.path("parent_seq").asLong(0)),
              type,
              Math.max(0, s.path("start_offset_us").asLong(0)) / 1000L,
              elapsedUs / 1000L,
              running,
              nameKind == null || sqlStep ? null : name(resolved, nameKind, nameId),
              sqlStep || nameId == 0 ? null : Ids.keyOrNull(nameId),
              targetKind == null ? null : name(resolved, targetKind, targetId),
              outStatus,
              failure,
              s.path("error").asBoolean(false),
              (int) Math.max(1, s.path("repeat_count").asLong(1)),
              sqlStep ? Math.max(0, elapsedUs - fetchUs) / 1000L : null,
              sqlStep ? fetchUs / 1000L : null,
              sqlStep || typeNo == 5 ? rows : null,
              sqlStep && batch > 0 ? batch : null,
              sqlStep ? Ids.keyOrNull(nameId) : null,
              sql == null ? null : sql.value(),
              sql == null ? null : sql.truncated(),
              params,
              stepParamsMode,
              (typeNo == 5 || typeNo == 10) && detail != null && !detail.isEmpty()
                  ? UntrustedStrings.name(detail).value()
                  : null));
    }
    long capturedMs = root.path("captured_at_ms").asLong(0);
    String txId = root.path("tx_id").asString("");
    if (fullShown && principal != null && actor != null) {
      Map<String, Object> after = new LinkedHashMap<>();
      after.put("type", "active_binds");
      after.put("command_id", commandId.toString());
      after.put("tx_id", txId);
      after.put("instance_id", instanceId);
      audit.record(
          AuditEvent.SENSITIVE_VIEW,
          actor,
          new Target("command", commandId.toString(), "active_profile"),
          AuditResult.success(),
          null,
          after);
    }
    return new ActiveProfileView(
        UntrustedStrings.name(txId).value(),
        Instant.ofEpochMilli(Math.max(0, capturedMs)),
        Math.max(0, root.path("elapsed_ms").asLong(0)),
        true,
        Math.max(0, root.path("total_steps").asLong(raw.size())),
        root.path("summarized").asBoolean(false),
        root.path("truncated").asBoolean(false) || cut,
        profileParamsMode,
        steps);
  }

  /** An id sent as an unsigned decimal string (or a number); 0 when unreadable. */
  static long id(JsonNode node) {
    if (node == null || node.isMissingNode() || node.isNull()) {
      return 0L;
    }
    if (node.isIntegralNumber()) {
      return node.asLong();
    }
    String text = node.asString("");
    if (text.isEmpty() || text.length() > 20) {
      return 0L;
    }
    try {
      return Long.parseUnsignedLong(text);
    } catch (NumberFormatException e) {
      return 0L;
    }
  }

  private static void add(Map<Kind, Set<Long>> keys, Kind kind, long id) {
    if (id != 0) {
      keys.computeIfAbsent(kind, k -> new HashSet<>()).add(id);
    }
  }

  private static String raw(Map<Kind, Map<Long, String>> resolved, Kind kind, long id) {
    Map<Long, String> m = resolved.get(kind);
    String text = m == null ? null : m.get(id);
    return text == null ? DictionaryNames.unknown(id) : text;
  }

  private static @Nullable String name(Map<Kind, Map<Long, String>> resolved, Kind kind, long id) {
    return id == 0 ? null : UntrustedStrings.name(raw(resolved, kind, id)).value();
  }
}

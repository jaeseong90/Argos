/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.active;

import io.argos.proto.v1.ActiveState;
import io.argos.proto.v1.ActiveTransaction;
import io.argos.proto.v1.TransactionKind;
import io.argos.server.api.query.UntrustedStrings;
import io.argos.server.session.AgentSession;
import io.argos.server.storage.query.DictionaryNames;
import io.argos.server.storage.query.DictionaryNames.Kind;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * The rows of the running transactions (14 §4.9), shared by {@code GET /apps/{appId}/active}, the
 * WebSocket {@code active} topic and {@code GET /apps/{appId}/active/{txId}}: state names, the
 * dictionaries of the ids, and the step detail of JENNIFER P0 (5) (ADR-0011 C-319, 12 §5.14.4).
 *
 * <p>Bind values: the agent sends the bind values of a running SQL in {@code step_detail} (only
 * when its {@code capture.sql-parameters} is not {@code masked}). They never reach an {@link
 * ActiveTransactions.Item}: a list row and a push carry {@code http_detail} for an outgoing call
 * only; the single-transaction endpoint reads the binds from the snapshot itself under its {@code
 * pii.view} rule. The snapshot stays in memory and is never stored or logged.
 */
public final class ActiveItems {

  /** The state names of the API (14 §4.9; {@code FETCH} added by C-319). */
  public static final Set<String> STATES = Set.of("SQL", "HTTP", "DBC", "METHOD", "ASYNC", "FETCH");

  private ActiveItems() {}

  /** The API name of a protocol state; an unknown value reads {@code METHOD}. */
  public static String state(ActiveState state) {
    return switch (state) {
      case IN_SQL -> "SQL";
      case IN_HTTP -> "HTTP";
      case IN_DBC_WAIT -> "DBC";
      case IN_ASYNC -> "ASYNC";
      case IN_FETCH -> "FETCH";
      default -> "METHOD";
    };
  }

  /** The API name of a transaction kind. */
  public static String kind(TransactionKind kind) {
    return switch (kind) {
      case BATCH -> "BATCH";
      case MESSAGE -> "MESSAGE";
      default -> "HTTP";
    };
  }

  /** The dictionary of {@code state_name_id} (SQL and fetch: sql_id, HTTP: host, DBC: target). */
  public static Kind detailKind(String state) {
    return switch (state) {
      case "SQL", "FETCH" -> Kind.SQL;
      case "HTTP" -> Kind.HOST;
      case "DBC" -> Kind.DB_TARGET;
      default -> null;
    };
  }

  /** The dictionary of {@code step_target_id} (C-319: database or host). */
  public static Kind targetKind(String state) {
    return switch (state) {
      case "SQL", "FETCH", "DBC" -> Kind.DB_TARGET;
      case "HTTP" -> Kind.HOST;
      default -> null;
    };
  }

  /** Whether the item carries a step (SQL, fetch, connection wait, outgoing call). */
  public static boolean inStep(String state) {
    return targetKind(state) != null;
  }

  /**
   * Whether an agent sent the step detail of C-319 for this item: an agent before it leaves fields
   * 13 to 16 at zero (a step that has just begun without a known target reads as missing for one
   * snapshot).
   */
  public static boolean hasStepDetail(ActiveTransaction t, String state) {
    return inStep(state)
        && (t.getStepElapsedMs() != 0
            || t.getStepTargetId() != 0
            || t.getStepRows() != 0
            || !t.getStepDetail().isEmpty());
  }

  /** Adds the dictionary ids of {@code t} to {@code keys}. */
  public static void keys(Map<Kind, Set<Long>> keys, ActiveTransaction t, String state) {
    add(keys, Kind.SERVICE, t.getServiceId());
    add(keys, Kind.THREAD, t.getThreadNameId());
    Kind detail = detailKind(state);
    if (detail != null) {
      add(keys, detail, t.getStateNameId());
    }
    Kind target = targetKind(state);
    if (target != null) {
      add(keys, target, t.getStepTargetId());
    }
  }

  /** The list row of {@code t}: never the bind values of a running SQL. */
  public static ActiveTransactions.Item item(
      AgentSession session,
      ActiveTransaction t,
      String state,
      Map<Kind, Map<Long, String>> resolved) {
    Kind detail = detailKind(state);
    String userId = t.getUserId();
    boolean step = hasStepDetail(t, state);
    Kind target = targetKind(state);
    String httpDetail =
        step && "HTTP".equals(state) && !t.getStepDetail().isEmpty()
            ? clean(t.getStepDetail())
            : null;
    long sqlCount = Integer.toUnsignedLong(t.getSqlCount());
    return new ActiveTransactions.Item(
        session.instanceId(),
        Long.toUnsignedString(t.getTxId()),
        name(resolved, Kind.SERVICE, t.getServiceId()),
        t.getServiceId() == 0 ? null : Long.toUnsignedString(t.getServiceId()),
        Integer.toUnsignedLong(t.getElapsedMs()),
        state,
        detail == null ? null : name(resolved, detail, t.getStateNameId()),
        name(resolved, Kind.THREAD, t.getThreadNameId()),
        t.getVirtualThread(),
        userId.isEmpty() ? null : userId,
        session.userIdMode().storedName(),
        address(t.getRemoteIp().toByteArray()),
        session.ipMode().storedName(),
        kind(t.getKind()),
        Instant.ofEpochMilli(t.getStartTsMs()),
        step ? Integer.toUnsignedLong(t.getStepElapsedMs()) : null,
        step && target != null ? name(resolved, target, t.getStepTargetId()) : null,
        step && "FETCH".equals(state) ? Integer.toUnsignedLong(t.getStepRows()) : null,
        httpDetail,
        sqlCount == 0 ? null : sqlCount);
  }

  private static void add(Map<Kind, Set<Long>> keys, Kind kind, long id) {
    if (id != 0) {
      keys.computeIfAbsent(kind, k -> new HashSet<>()).add(id);
    }
  }

  /** The name of {@code id}, the 2 KB cap of 14 §2.10 applied; null for 0. */
  public static String name(Map<Kind, Map<Long, String>> resolved, Kind kind, long id) {
    if (id == 0) {
      return null;
    }
    Map<Long, String> m = resolved.get(kind);
    String text = m == null ? null : m.get(id);
    return clean(text == null ? DictionaryNames.unknown(id) : text);
  }

  /** {@code raw} as an untrusted name (cut, control characters removed); null stays null. */
  public static String clean(String raw) {
    return raw == null ? null : UntrustedStrings.name(raw).value();
  }

  /** The text of 4 or 16 address bytes as the agent's mode sent them; null when none. */
  public static String address(byte[] bytes) {
    if (bytes.length != 4 && bytes.length != 16) {
      return null;
    }
    try {
      return InetAddress.getByAddress(bytes).getHostAddress();
    } catch (UnknownHostException e) {
      return null;
    }
  }
}

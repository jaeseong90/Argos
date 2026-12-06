/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.routing;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * One escalation step of a notification policy (at most {@value #MAX_POLICY_STEPS}) or of a team's
 * notification settings (at most {@value #MAX_TEAM_STEPS}) (ADR-0010 C-285 (3)): when an alert has
 * been FIRING for {@code afterMinutes} without an acknowledgement or a recovery, its targets get an
 * escalation notice. Critical alerts only unless {@code includeWarn}. An acknowledgement, a
 * recovery and a maintenance window stop the clock; taking the acknowledgement back, its expiry and
 * the end of a maintenance window restart it.
 *
 * @param afterMinutes minutes since the clock started, 5 to 1,440
 * @param includeWarn whether warn alerts escalate too
 * @param channels channels, at most {@value #MAX_CHANNELS}
 * @param teams teams (each by its notification settings), at most {@value #MAX_TEAMS}
 * @param users users (an e-mail each), at most {@value #MAX_USERS}
 */
public record EscalationStep(
    int afterMinutes,
    boolean includeWarn,
    List<UUID> channels,
    List<UUID> teams,
    List<UUID> users) {

  /** Steps of a notification policy at most. */
  public static final int MAX_POLICY_STEPS = 3;

  /** Steps of a team's notification settings at most. */
  public static final int MAX_TEAM_STEPS = 2;

  /** Channels of a step at most. */
  public static final int MAX_CHANNELS = 10;

  /** Teams of a step at most. */
  public static final int MAX_TEAMS = 10;

  /** Users of a step at most. */
  public static final int MAX_USERS = 20;

  /** The shortest delay. */
  public static final int MIN_MINUTES = 5;

  /** The longest delay (24 hours). */
  public static final int MAX_MINUTES = 1_440;

  private static final Set<String> FIELDS =
      Set.of("after_minutes", "include_warn", "channels", "teams", "users");

  /** Copies. */
  public EscalationStep {
    channels = channels == null ? List.of() : List.copyOf(channels);
    teams = teams == null ? List.of() : List.copyOf(teams);
    users = users == null ? List.of() : List.copyOf(users);
  }

  /** Whether the step names no target (a health check finding, C-285 (5)). */
  public boolean empty() {
    return channels.isEmpty() && teams.isEmpty() && users.isEmpty();
  }

  /** Whether an alert of {@code critical} severity (or not) escalates by this step. */
  public boolean applies(boolean critical) {
    return critical || includeWarn;
  }

  /**
   * Parses and validates a step list ({@code null} or absent: none); delays rise strictly from one
   * step to the next.
   *
   * @param field the request field ({@code escalation})
   * @param max the steps at most
   * @throws ApiException {@code invalid_request} with {@code <field>[<i>].<name>} details
   */
  public static List<EscalationStep> parse(JsonNode node, String field, int max) {
    List<EscalationStep> out = new ArrayList<>();
    if (node == null || node.isNull()) {
      return out;
    }
    ApiException e = null;
    if (!node.isArray()) {
      throw invalid(null, field, "invalid");
    }
    if (node.size() > max) {
      throw invalid(null, field, "too_many");
    }
    int i = 0;
    int last = 0;
    for (JsonNode s : node.values()) {
      String at = field + "[" + i + "]";
      if (s == null || !s.isObject()) {
        throw invalid(e, at, "not_an_object");
      }
      for (String f : s.propertyNames()) {
        if (!FIELDS.contains(f)) {
          e = invalid(e, at + "." + f, "unknown_field");
        }
      }
      JsonNode m = s.get("after_minutes");
      int minutes = 0;
      if (m == null || !m.isIntegralNumber()) {
        e = invalid(e, at + ".after_minutes", "required");
      } else {
        minutes = m.intValue();
        if (minutes < MIN_MINUTES || minutes > MAX_MINUTES) {
          e = invalid(e, at + ".after_minutes", "out_of_range");
        } else if (minutes <= last) {
          e = invalid(e, at + ".after_minutes", "not_ascending");
        }
      }
      last = Math.max(last, minutes);
      JsonNode w = s.get("include_warn");
      boolean warn = false;
      if (w != null && !w.isNull()) {
        if (!w.isBoolean()) {
          e = invalid(e, at + ".include_warn", "not_a_boolean");
        } else {
          warn = w.booleanValue();
        }
      }
      List<UUID> channels = new ArrayList<>();
      List<UUID> teams = new ArrayList<>();
      List<UUID> users = new ArrayList<>();
      e = ids(e, s.get("channels"), at + ".channels", MAX_CHANNELS, channels);
      e = ids(e, s.get("teams"), at + ".teams", MAX_TEAMS, teams);
      e = ids(e, s.get("users"), at + ".users", MAX_USERS, users);
      out.add(new EscalationStep(minutes, warn, channels, teams, users));
      i++;
    }
    if (e != null) {
      throw e;
    }
    return out;
  }

  /** The JSON of a step list (stored and returned). */
  public static ArrayNode toJson(List<EscalationStep> steps) {
    ArrayNode a = JsonNodeFactory.instance.arrayNode();
    for (EscalationStep s : steps) {
      ObjectNode o = a.addObject();
      o.put("after_minutes", s.afterMinutes());
      o.put("include_warn", s.includeWarn());
      ArrayNode ch = o.putArray("channels");
      s.channels().forEach(id -> ch.add(id.toString()));
      ArrayNode tm = o.putArray("teams");
      s.teams().forEach(id -> tm.add(id.toString()));
      ArrayNode us = o.putArray("users");
      s.users().forEach(id -> us.add(id.toString()));
    }
    return a;
  }

  /** Every channel, team and user the steps name. */
  public static List<UUID> channelsOf(List<EscalationStep> steps) {
    List<UUID> out = new ArrayList<>();
    for (EscalationStep s : steps) {
      for (UUID c : s.channels()) {
        if (!out.contains(c)) {
          out.add(c);
        }
      }
    }
    return out;
  }

  private static ApiException ids(
      ApiException e, JsonNode a, String field, int max, List<UUID> out) {
    if (a == null || a.isNull()) {
      return e;
    }
    if (!a.isArray()) {
      return invalid(e, field, "invalid");
    }
    if (a.size() > max) {
      return invalid(e, field, "too_many");
    }
    for (JsonNode v : a.values()) {
      UUID id = null;
      if (v != null && v.isString()) {
        try {
          id = UUID.fromString(v.asString());
        } catch (IllegalArgumentException ex) {
          id = null;
        }
      }
      if (id == null) {
        return invalid(e, field, "invalid_id");
      }
      if (!out.contains(id)) {
        out.add(id);
      }
    }
    return e;
  }

  private static ApiException invalid(ApiException e, String field, String reason) {
    ApiException out =
        Objects.requireNonNullElseGet(
            e,
            () -> new ApiException(ErrorCode.INVALID_REQUEST, "The escalation steps are invalid"));
    return out.detail(field, reason);
  }
}

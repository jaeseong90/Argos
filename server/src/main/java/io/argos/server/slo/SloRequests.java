/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.slo;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.slo.Slo.LatencyThreshold;
import io.argos.server.slo.Slo.SliType;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * The SLO request body of {@code POST /slos} and {@code PUT /slos/{sloId}} (ADR-0010 C-285 (9), 14
 * §4.21): strict parsing into a {@link Draft}. Every invalid field is one detail of a {@code 400
 * invalid_request} ({@code field}, snake_case {@code reason}); unknown fields are refused. The
 * references (application, service, team, name, limits) are checked by {@link SloService}.
 */
public final class SloRequests {

  /** Characters of a name at most. */
  public static final int MAX_NAME_CHARS = 100;

  /** Characters of a description at most. */
  public static final int MAX_DESCRIPTION_CHARS = 1_000;

  /** The fields of the body. */
  public static final Set<String> FIELDS =
      Set.of(
          "name",
          "description",
          "app_id",
          "service_id",
          "env",
          "sli_type",
          "latency_threshold",
          "target_percent",
          "window_days",
          "team_id");

  /** Response fields accepted and ignored on input (a client may send back what it read). */
  public static final Set<String> READ_ONLY_FIELDS =
      Set.of(
          "id",
          "app",
          "service",
          "team",
          "status",
          "created_at",
          "updated_at",
          "max_burn_rate",
          "apdex_t_ms",
          "rules");

  private static final Pattern ENV = Pattern.compile("[A-Za-z0-9._-]{1,32}");
  private static final Pattern KEY = Pattern.compile("[0-9]{1,20}");
  private static final Pattern UUID_TEXT =
      Pattern.compile(
          "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

  private SloRequests() {}

  /**
   * A validated SLO request.
   *
   * @param name the name (stripped)
   * @param description the description, or null
   * @param appId the application
   * @param serviceId the service key, or null for every service
   * @param env the environment, or null
   * @param sliType the SLI
   * @param latencyThreshold the latency threshold of a latency SLI, else null
   * @param targetPercent the target, 90.00 to 99.99
   * @param windowDays 7, 28 or 30
   * @param teamId the owning team, or null
   */
  public record Draft(
      String name,
      @Nullable String description,
      int appId,
      @Nullable Long serviceId,
      @Nullable String env,
      SliType sliType,
      @Nullable LatencyThreshold latencyThreshold,
      BigDecimal targetPercent,
      int windowDays,
      @Nullable UUID teamId) {}

  /**
   * Parses and validates a body.
   *
   * @throws ApiException 400 {@code invalid_request} with one detail per invalid field
   */
  public static Draft parse(@Nullable JsonNode body) {
    if (body == null || !body.isObject()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The body must be a JSON object")
          .detail("body", "required");
    }
    Map<String, String> e = new LinkedHashMap<>();
    for (String f : body.propertyNames()) {
      if (!FIELDS.contains(f) && !READ_ONLY_FIELDS.contains(f)) {
        e.putIfAbsent(f, "unknown_field");
      }
    }
    String name = text(body, "name", e);
    if (name == null) {
      e.putIfAbsent("name", "required");
    } else {
      name = name.strip();
      int chars = name.codePointCount(0, name.length());
      if (chars < 1 || chars > MAX_NAME_CHARS) {
        e.putIfAbsent("name", "length");
      } else if (hasControl(name, false)) {
        e.putIfAbsent("name", "invalid");
      }
    }
    String description = text(body, "description", e);
    if (description != null) {
      description = description.strip();
      if (description.isEmpty()) {
        description = null;
      } else if (description.codePointCount(0, description.length()) > MAX_DESCRIPTION_CHARS) {
        e.putIfAbsent("description", "length");
      } else if (hasControl(description, true)) {
        e.putIfAbsent("description", "invalid");
      }
    }
    Integer appId = null;
    JsonNode a = body.get("app_id");
    if (a == null || a.isNull()) {
      e.putIfAbsent("app_id", "required");
    } else if (!a.isIntegralNumber() || a.longValue() < 1 || a.longValue() > Integer.MAX_VALUE) {
      e.putIfAbsent("app_id", "invalid");
    } else {
      appId = a.intValue();
    }
    Long serviceId = null;
    JsonNode s = body.get("service_id");
    if (s != null && !s.isNull()) {
      String v = s.isIntegralNumber() || s.isString() ? s.asString() : null;
      if (v == null || !KEY.matcher(v).matches()) {
        e.putIfAbsent("service_id", "invalid");
      } else {
        try {
          long bits = Long.parseUnsignedLong(v);
          if (bits == 0) {
            e.putIfAbsent("service_id", "invalid");
          } else {
            serviceId = bits;
          }
        } catch (NumberFormatException ex) {
          e.putIfAbsent("service_id", "invalid");
        }
      }
    }
    String env = text(body, "env", e);
    if (env != null) {
      if (env.isBlank()) {
        env = null;
      } else if (!ENV.matcher(env).matches()) {
        e.putIfAbsent("env", "invalid");
      }
    }
    SliType sliType = null;
    String sli = text(body, "sli_type", e);
    if (sli == null) {
      e.putIfAbsent("sli_type", "required");
    } else {
      sliType = SliType.of(sli);
      if (sliType == null) {
        e.putIfAbsent("sli_type", "unsupported_value");
      }
    }
    LatencyThreshold threshold = null;
    String th = text(body, "latency_threshold", e);
    if (th != null) {
      threshold = LatencyThreshold.of(th);
      if (threshold == null) {
        e.putIfAbsent("latency_threshold", "unsupported_value");
      }
    }
    if (sliType == SliType.LATENCY && threshold == null) {
      e.putIfAbsent("latency_threshold", "required");
    }
    if (sliType == SliType.AVAILABILITY && threshold != null) {
      e.putIfAbsent("latency_threshold", "not_for_availability");
    }
    BigDecimal target = null;
    JsonNode t = body.get("target_percent");
    if (t == null || t.isNull()) {
      e.putIfAbsent("target_percent", "required");
    } else if (!t.isNumber()) {
      e.putIfAbsent("target_percent", "invalid");
    } else {
      BigDecimal v = t.decimalValue();
      if (!SloMath.validTarget(v)) {
        e.putIfAbsent("target_percent", "out_of_range");
      } else {
        target = v.setScale(2, RoundingMode.UNNECESSARY);
      }
    }
    Integer windowDays = null;
    JsonNode w = body.get("window_days");
    if (w == null || w.isNull()) {
      e.putIfAbsent("window_days", "required");
    } else if (!w.isIntegralNumber()
        || (w.intValue() != 7 && w.intValue() != 28 && w.intValue() != 30)) {
      e.putIfAbsent("window_days", "unsupported_value");
    } else {
      windowDays = w.intValue();
    }
    UUID teamId = null;
    String team = text(body, "team_id", e);
    if (team != null && !team.isBlank()) {
      if (!UUID_TEXT.matcher(team).matches()) {
        e.putIfAbsent("team_id", "invalid");
      } else {
        teamId = UUID.fromString(team);
      }
    }
    if (!e.isEmpty()) {
      ApiException ex = new ApiException(ErrorCode.INVALID_REQUEST, "The SLO is invalid");
      e.forEach(ex::detail);
      throw ex;
    }
    return new Draft(
        name, description, appId, serviceId, env, sliType, threshold, target, windowDays, teamId);
  }

  /** A string field, null when absent or null; an other type is a detail. */
  private static @Nullable String text(JsonNode body, String field, Map<String, String> e) {
    JsonNode n = body.get(field);
    if (n == null || n.isNull()) {
      return null;
    }
    if (!n.isString()) {
      e.putIfAbsent(field, "invalid");
      return null;
    }
    return n.asString();
  }

  /** Control characters (line breaks and tabs allowed when {@code multiline}). */
  private static boolean hasControl(String s, boolean multiline) {
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (multiline && (c == '\n' || c == '\r' || c == '\t')) {
        continue;
      }
      if (Character.isISOControl(c)) {
        return true;
      }
    }
    return false;
  }
}

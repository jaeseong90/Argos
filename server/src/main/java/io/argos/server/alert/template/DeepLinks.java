/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.template;

import io.argos.server.alert.rule.RuleSpec.TargetType;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * The deep link of an alert (14 §6 "알림 딥링크 생성 규약", URL grammar of ADR-0010 C-166 and C-189 (1)):
 * {@code <public-url>/apps/{appId}/dashboard?env=..&from=<firing − 15m>&to=<firing +
 * 15m>&f.<target>=..&alert=<eventId>} with absolute ISO times (no {@code live}: the UI stops the
 * live mode for an {@code alert} key). A server self alert has no dashboard: its link is the alert
 * history {@code <public-url>/alerts/events?from=..&to=..&alert=<eventId>}. An SLO alert links its
 * SLO detail {@code <public-url>/slos/{sloId}} (ADR-0010 C-285 (9)).
 */
public final class DeepLinks {

  /** The fixed range around the firing (14 §6, 05 §2.0). */
  public static final Duration AROUND = Duration.ofMinutes(15);

  private DeepLinks() {}

  /**
   * The link of a metric query alert whose group names a database entity (ADR-0011 C-323): the
   * database screen {@code <public-url>/databases/{db_entity}?from=..&to=..&alert=<eventId>}, its
   * query screen {@code /databases/{db_entity}/queries/{query_signature}} when the group names a
   * query too; null when the group has no valid {@code db_entity} (unsigned decimal) or a {@code
   * query_signature} that is not one.
   *
   * @param publicUrl {@code argos.web.public-url}, or null for a path
   * @param group the unit's group-by values
   * @param firingAt the firing time
   * @param eventId the event the UI highlights
   */
  public static @Nullable String database(
      @Nullable String publicUrl, Map<String, String> group, Instant firingAt, UUID eventId) {
    String entity = group.get("db_entity");
    if (!unsignedDecimal(entity)) {
      return null;
    }
    String base = publicUrl == null ? "" : publicUrl.replaceAll("/+$", "");
    StringBuilder b = new StringBuilder(base).append("/databases/").append(entity);
    String signature = group.get("query_signature");
    if (signature != null && !signature.isEmpty()) {
      if (!unsignedDecimal(signature)) {
        return null;
      }
      b.append("/queries/").append(signature);
    }
    Instant at = firingAt.truncatedTo(ChronoUnit.SECONDS);
    b.append("?from=").append(enc(at.minus(AROUND).toString()));
    b.append("&to=").append(enc(at.plus(AROUND).toString()));
    b.append("&alert=").append(eventId);
    return b.toString();
  }

  private static boolean unsignedDecimal(@Nullable String s) {
    if (s == null || s.isEmpty() || s.length() > 20) {
      return false;
    }
    for (int i = 0; i < s.length(); i++) {
      if (s.charAt(i) < '0' || s.charAt(i) > '9') {
        return false;
      }
    }
    try {
      Long.parseUnsignedLong(s);
      return true;
    } catch (NumberFormatException e) {
      return false;
    }
  }

  /**
   * The link of an alert.
   *
   * @param publicUrl {@code argos.web.public-url} (trailing slashes ignored), or null for a path
   * @param appId the application, null for a server self alert
   * @param env the application's environment, or null
   * @param targetType the unit's target type
   * @param targetId the unit's instance, service, host or SLO id, or null
   * @param firingAt the firing time
   * @param eventId the event the UI highlights
   */
  public static String alert(
      String publicUrl,
      Integer appId,
      String env,
      TargetType targetType,
      Long targetId,
      Instant firingAt,
      UUID eventId) {
    String base = publicUrl == null ? "" : publicUrl.replaceAll("/+$", "");
    if (targetType == TargetType.SLO && targetId != null) {
      return base + "/slos/" + Long.toUnsignedString(targetId);
    }
    Instant at = firingAt.truncatedTo(ChronoUnit.SECONDS);
    StringBuilder b = new StringBuilder(base);
    if (appId == null) {
      b.append("/alerts/events?");
    } else {
      b.append("/apps/").append(appId).append("/dashboard?");
      if (env != null) {
        b.append("env=").append(enc(env)).append('&');
      }
    }
    b.append("from=").append(enc(at.minus(AROUND).toString()));
    b.append("&to=").append(enc(at.plus(AROUND).toString()));
    if (appId != null && targetId != null) {
      String key =
          switch (targetType) {
            case INSTANCE -> "f.instance";
            case SERVICE -> "f.service";
            case EXT_HOST -> "f.host";
            default -> null;
          };
      if (key != null) {
        b.append('&').append(key).append('=').append(Long.toUnsignedString(targetId));
      }
    }
    b.append("&alert=").append(eventId);
    return b.toString();
  }

  /**
   * The link that opens an alert's acknowledgement dialog (ADR-0010 C-285 (3)): {@code
   * <public-url>/alerts?alert=<eventId>&action=ack} (the UI asks for a login first).
   *
   * @param publicUrl {@code argos.web.public-url} (trailing slashes ignored), or null for a path
   * @param eventId the FIRING event of the current firing (the acknowledgement target)
   */
  public static String ack(String publicUrl, UUID eventId) {
    String base = publicUrl == null ? "" : publicUrl.replaceAll("/+$", "");
    return base + "/alerts?alert=" + eventId + "&action=ack";
  }

  private static String enc(String s) {
    return URLEncoder.encode(s, StandardCharsets.UTF_8);
  }
}

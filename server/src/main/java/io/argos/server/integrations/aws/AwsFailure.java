/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws;

import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * A failed AWS call as the runner sees it: a reason code of {@link AwsReasons} and a short detail
 * (the AWS error code and HTTP status, never a credential, a signature or the request).
 */
public final class AwsFailure extends RuntimeException {
  private static final long serialVersionUID = 1L;

  /** At most this much of an AWS message goes into the detail. */
  static final int MAX_DETAIL = 200;

  /** Anything that looks like an access key id is masked in details. */
  private static final Pattern KEY_ID = Pattern.compile("(?:AKIA|ASIA)[A-Z0-9]{12}([A-Z0-9]{4})");

  private final String reason;
  private final @Nullable String detail;

  public AwsFailure(String reason, @Nullable String detail) {
    super(reason, null, false, false);
    this.reason = Objects.requireNonNull(reason, "reason");
    this.detail = detail == null ? null : sanitize(detail);
  }

  /** The reason code. */
  public String reason() {
    return reason;
  }

  /** The detail, or null. */
  public @Nullable String detail() {
    return detail;
  }

  /**
   * The reason of an AWS error answer.
   *
   * @param service the service name of the SDK ({@code CloudWatch}, {@code Rds}, {@code Sts})
   * @param status the HTTP status
   * @param errorCode the AWS error code, or null
   */
  public static String classify(@Nullable String service, int status, @Nullable String errorCode) {
    String code = errorCode == null ? "" : errorCode;
    String lower = code.toLowerCase(Locale.ROOT);
    boolean sts = service != null && service.toLowerCase(Locale.ROOT).startsWith("sts");
    if (lower.contains("throttl")
        || lower.equals("requestlimitexceeded")
        || lower.equals("toomanyrequestsexception")
        || lower.equals("limitexceededexception")
        || status == 429) {
      return AwsReasons.THROTTLED;
    }
    if (lower.equals("expiredtoken") || lower.equals("expiredtokenexception")) {
      return AwsReasons.CREDENTIALS_EXPIRED;
    }
    if (lower.equals("requestexpired") || lower.equals("requesttimetooskewed")) {
      return AwsReasons.CLOCK_SKEW;
    }
    if (lower.equals("dbinstancenotfound") || lower.equals("dbinstancenotfoundfault")) {
      return AwsReasons.INSTANCE_NOT_FOUND;
    }
    if (lower.startsWith("accessdenied") || lower.equals("unauthorizedoperation")) {
      return sts ? AwsReasons.ASSUME_ROLE_FAILED : AwsReasons.ACCESS_DENIED;
    }
    if (lower.equals("invalidclienttokenid")
        || lower.equals("unrecognizedclientexception")
        || lower.equals("signaturedoesnotmatch")
        || lower.equals("incompletesignature")
        || lower.equals("invalidaccesskeyid")
        || lower.equals("authfailure")
        || lower.equals("missingauthenticationtoken")
        || status == 401) {
      return AwsReasons.AUTH_FAILED;
    }
    if (sts && status == 403) {
      return AwsReasons.ASSUME_ROLE_FAILED;
    }
    if (status == 403) {
      return AwsReasons.ACCESS_DENIED;
    }
    return AwsReasons.SERVICE_ERROR;
  }

  /** The detail text of an AWS error answer: {@code <service> <status> <code>}. */
  public static String detail(@Nullable String service, int status, @Nullable String errorCode) {
    return (service == null ? "AWS" : service)
        + " HTTP "
        + status
        + ((errorCode == null || errorCode.isEmpty()) ? "" : " " + errorCode);
  }

  /** Masks key ids and cuts the text. */
  static String sanitize(String text) {
    String masked = KEY_ID.matcher(text).replaceAll("****************$1");
    String oneLine = masked.replaceAll("[\\r\\n\\t]+", " ");
    return oneLine.length() <= MAX_DETAIL ? oneLine : oneLine.substring(0, MAX_DETAIL) + "...";
  }
}

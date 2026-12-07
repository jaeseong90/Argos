/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;

/**
 * A metric query beyond the limits of {@code MetricQuery} or otherwise invalid (the {@link
 * IllegalArgumentException} of {@code MetricQueryService#query}). It carries the API error it
 * answers with: the code ({@code invalid_request}, {@code limit_exceeded}, {@code range_invalid})
 * and one detail (the field in API spelling and a snake_case reason). The message is a fixed server
 * text, never request data.
 */
public final class MetricQueryException extends IllegalArgumentException {

  private static final long serialVersionUID = 1L;

  private final transient ErrorCode code;
  private final String field;
  private final String reason;

  public MetricQueryException(ErrorCode code, String message, String field, String reason) {
    super(message);
    this.code = code;
    this.field = field;
    this.reason = reason;
  }

  /** The API error code. */
  public ErrorCode code() {
    return code;
  }

  /** The field of the detail. */
  public String field() {
    return field;
  }

  /** The reason of the detail. */
  public String reason() {
    return reason;
  }

  /** The API error, with the field prefixed (for example {@code queries[2].}). */
  public ApiException toApiException(String fieldPrefix) {
    return new ApiException(code, getMessage()).detail(fieldPrefix + field, reason);
  }

  static MetricQueryException invalid(String message, String field, String reason) {
    return new MetricQueryException(ErrorCode.INVALID_REQUEST, message, field, reason);
  }

  static MetricQueryException limit(String message, String field, String reason) {
    return new MetricQueryException(ErrorCode.LIMIT_EXCEEDED, message, field, reason);
  }

  static MetricQueryException range(String message, String field, String reason) {
    return new MetricQueryException(ErrorCode.RANGE_INVALID, message, field, reason);
  }

  /** The same error as a {@link MetricQueryException} (from the source planner). */
  static MetricQueryException of(ApiException e) {
    String field = e.details().isEmpty() ? "query" : e.details().get(0).field();
    String reason = e.details().isEmpty() ? "invalid" : e.details().get(0).reason();
    String message = e.clientMessage() != null ? e.clientMessage() : e.errorCode().defaultMessage();
    return new MetricQueryException(e.errorCode(), message, field, reason);
  }
}

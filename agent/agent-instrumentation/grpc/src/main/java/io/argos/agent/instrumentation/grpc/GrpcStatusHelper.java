/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.grpc;

import io.grpc.Status;
import java.net.SocketTimeoutException;

/**
 * Status, error and address rules shared by the client and server helpers (ADR-0010 C-281 (3)),
 * injected into the class loader of grpc-java (10 §5.4). No static state.
 *
 * <ul>
 *   <li>{@link #httpStatus}: the HTTP status of a server transaction for a gRPC status code (OK
 *       200, INVALID_ARGUMENT / FAILED_PRECONDITION / OUT_OF_RANGE 400, UNAUTHENTICATED 401,
 *       PERMISSION_DENIED 403, NOT_FOUND 404, ALREADY_EXISTS / ABORTED 409, RESOURCE_EXHAUSTED 429,
 *       CANCELLED 499, UNIMPLEMENTED 501, UNAVAILABLE 503, DEADLINE_EXCEEDED 504, any other 500).
 *   <li>{@link #errorClass}: {@code grpc.<CODE>} for a code whose HTTP status is 500 or more
 *       (UNKNOWN, DEADLINE_EXCEEDED, UNIMPLEMENTED, INTERNAL, UNAVAILABLE, DATA_LOSS): only these
 *       make a server transaction an error, as in the OpenTelemetry server rules (ADR-0010 C-281
 *       (3), PM decision); 4xx and 499 keep their status only, like an HTTP 404.
 *   <li>{@link #failure}: what the tracer classifies for a client call (10 §6.5): DEADLINE_EXCEEDED
 *       is TIMEOUT, UNAVAILABLE caused by a refused or unresolvable connection is CONNECT_FAIL (the
 *       tracer reads the cause chain), every other non-OK status is OTHER.
 * </ul>
 */
public final class GrpcStatusHelper {
  /** Prefix of the error class of a server error status. */
  static final String ERROR_PREFIX = "grpc.";

  /** Scheme of the HOST text of a client call. */
  static final String SCHEME = "grpc";

  /** Characters of a full method name kept at most (service names and operations). */
  static final int MAX_METHOD_CHARS = 512;

  private GrpcStatusHelper() {}

  /** The HTTP status of the gRPC status code {@code code} (its enum name). */
  public static int httpStatus(String code) {
    if (code == null) {
      return 500;
    }
    switch (code) {
      case "OK":
        return 200;
      case "INVALID_ARGUMENT":
      case "FAILED_PRECONDITION":
      case "OUT_OF_RANGE":
        return 400;
      case "UNAUTHENTICATED":
        return 401;
      case "PERMISSION_DENIED":
        return 403;
      case "NOT_FOUND":
        return 404;
      case "ALREADY_EXISTS":
      case "ABORTED":
        return 409;
      case "RESOURCE_EXHAUSTED":
        return 429;
      case "CANCELLED":
        return 499;
      case "UNIMPLEMENTED":
        return 501;
      case "UNAVAILABLE":
        return 503;
      case "DEADLINE_EXCEEDED":
        return 504;
      default:
        return 500;
    }
  }

  /** True when {@code code} is a server error: its HTTP status is 500 or more. */
  public static boolean serverError(String code) {
    return httpStatus(code) >= 500;
  }

  /** {@code grpc.<CODE>} for a server error code ({@link #serverError}), null otherwise. */
  public static String errorClass(String code) {
    return code != null && serverError(code) ? ERROR_PREFIX + code : null;
  }

  /** The code name of {@code status} ({@code UNKNOWN} for null). */
  static String code(Status status) {
    return status == null ? "UNKNOWN" : status.getCode().name();
  }

  /**
   * The error the tracer classifies for a client call that closed with {@code status}; null for OK.
   * The application's status and its cause are never changed: a new {@code SocketTimeoutException}
   * stands in for DEADLINE_EXCEEDED, the cause of an UNAVAILABLE status is passed as it is (a
   * {@code ConnectException} or {@code UnknownHostException} makes it CONNECT_FAIL), and a new
   * {@code IllegalStateException} stands in for anything else.
   */
  public static Throwable failure(Status status) {
    if (status == null || status.isOk()) {
      return null;
    }
    String code = code(status);
    if ("DEADLINE_EXCEEDED".equals(code)) {
      return new SocketTimeoutException(code);
    }
    if ("UNAVAILABLE".equals(code) && status.getCause() != null) {
      return status.getCause();
    }
    return new IllegalStateException(code);
  }

  /** {@code name} cut at {@link #MAX_METHOD_CHARS}; {@code "unknown"} for null or empty. */
  static String method(String name) {
    if (name == null || name.isEmpty()) {
      return "unknown";
    }
    return name.length() > MAX_METHOD_CHARS ? name.substring(0, MAX_METHOD_CHARS) : name;
  }

  /**
   * {@code {host, port}} of a call authority ({@code host:port}, {@code [v6]:port}, {@code host});
   * the port is null when there is none; null for a null or empty authority. User info is dropped.
   */
  public static String[] hostPort(String authority) {
    if (authority == null) {
      return null;
    }
    String a = authority.trim();
    int at = a.lastIndexOf('@');
    if (at >= 0) {
      a = a.substring(at + 1);
    }
    if (a.isEmpty()) {
      return null;
    }
    if (a.startsWith("[")) {
      int close = a.indexOf(']');
      if (close < 0) {
        return null;
      }
      String host = a.substring(1, close);
      String rest = a.substring(close + 1);
      String port = rest.startsWith(":") && digits(rest.substring(1)) ? rest.substring(1) : null;
      return host.isEmpty() ? null : new String[] {host, port};
    }
    int colon = a.lastIndexOf(':');
    if (colon > 0 && a.indexOf(':') == colon && digits(a.substring(colon + 1))) {
      return new String[] {a.substring(0, colon), a.substring(colon + 1)};
    }
    return new String[] {a, null};
  }

  private static boolean digits(String s) {
    if (s.isEmpty() || s.length() > 5) {
      return false;
    }
    for (int i = 0; i < s.length(); i++) {
      if (s.charAt(i) < '0' || s.charAt(i) > '9') {
        return false;
      }
    }
    return true;
  }

  /**
   * The detail of a client step at its close: the operation of its start, then the status code when
   * it is not OK, then the message counts of a streaming call ({@code (sent 1, received 5)}).
   */
  static String closedDetail(
      String operation, String code, boolean streaming, int sent, int received) {
    boolean ok = "OK".equals(code);
    if (ok && !streaming) {
      return operation;
    }
    StringBuilder out = new StringBuilder(operation.length() + 48).append(operation);
    if (!ok) {
      out.append(' ').append(code);
    }
    if (streaming) {
      out.append(" (sent ").append(sent).append(", received ").append(received).append(')');
    }
    return out.toString();
  }
}

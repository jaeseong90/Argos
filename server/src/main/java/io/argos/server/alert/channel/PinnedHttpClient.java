/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;

/**
 * The HTTP client of every HTTP notification channel (16 §8.1 steps 6 and 7, §8.7, SEC-51,
 * SEC-126): HTTP/1.1 {@code POST} (or {@code PUT} for a templated webhook) over a JDK socket to the
 * <em>pinned</em> address of a {@link Destination}, never a new name lookup (DNS rebinding). For
 * https the TLS session uses the original host name for SNI and for the certificate's host name
 * check, and the {@code Host} header carries it too.
 *
 * <ul>
 *   <li>Redirects are never followed: a 3xx answer is the failure {@code redirect}.
 *   <li>Connect within 3 seconds, everything (connect, TLS, request, response head) within the
 *       total time limit ({@code argos.alert.webhook.timeout}, 5 seconds).
 *   <li>The response body is read, at most 64 KB, and discarded, or handed to the channel for its
 *       success check (Telegram {@code ok}, a templated webhook's success literal) and then
 *       dropped; it is never stored, logged or shown. Only the status code and the duration are
 *       recorded.
 *   <li>One request per connection ({@code Connection: close}).
 * </ul>
 */
public final class PinnedHttpClient {

  /** Connect time limit (16 §8.1 step 7). */
  static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);

  /** Response bytes read at most (16 §8.1 step 7). */
  static final int MAX_BODY_BYTES = 64 * 1024;

  /** Response head bytes accepted at most. */
  static final int MAX_HEAD_BYTES = 16 * 1024;

  private final ChannelTls tls;
  private final Duration total;
  private final String userAgent;

  /**
   * The client.
   *
   * @param tls TLS of the outbound connections
   * @param total total time limit of one request
   * @param userAgent {@code User-Agent} value
   */
  public PinnedHttpClient(ChannelTls tls, Duration total, String userAgent) {
    this.tls = Objects.requireNonNull(tls, "tls");
    this.total = Objects.requireNonNull(total, "total");
    this.userAgent = Objects.requireNonNull(userAgent, "userAgent");
  }

  /** The outcome of a request that got a 2xx answer. */
  public record HttpOutcome(int status, long durationMs) {}

  /**
   * One request (12 §5.14.2).
   *
   * @param method {@code POST} or {@code PUT}
   * @param requestTarget the path and query to send, or null for the destination URL's own; a
   *     Telegram request path holds the bot token (never logged, never part of an exception)
   * @param headers extra request headers (names and values without CR or LF)
   * @param contentType the body's media type
   * @param body the body
   * @param readBody keep the response body (at most {@link #MAX_BODY_BYTES}) for the caller's check
   *     (Telegram {@code ok}, a templated webhook's success literal); it is never stored, logged or
   *     shown
   */
  @SuppressWarnings("ArrayRecordComponent") // a one-shot carrier, never compared or hashed
  public record HttpRequest(
      String method,
      String requestTarget,
      Map<String, String> headers,
      String contentType,
      byte[] body,
      boolean readBody) {

    @Override
    public String toString() {
      return "HttpRequest[" + method + ", " + body.length + " bytes]";
    }
  }

  /**
   * The final answer of a request, whatever its status.
   *
   * @param status the HTTP status
   * @param durationMs the duration
   * @param retryAfter the {@code Retry-After} wait (seconds or an HTTP date), or null
   * @param body the response body when the request asked for it (at most 64 KB), else empty
   */
  @SuppressWarnings("ArrayRecordComponent") // a one-shot carrier, never compared or hashed
  public record HttpResponse(int status, long durationMs, Duration retryAfter, byte[] body) {

    @Override
    public String toString() {
      return "HttpResponse[" + status + "]";
    }
  }

  /**
   * Posts {@code body} to {@code destination}.
   *
   * @param headers extra request headers (names and values without CR or LF)
   * @param contentType the body's media type
   * @return status and duration of a 2xx answer
   * @throws DeliveryException for every other outcome, with the status when the peer answered
   */
  public HttpOutcome post(
      Destination destination, Map<String, String> headers, String contentType, byte[] body)
      throws DeliveryException {
    HttpResponse response =
        exchange(destination, new HttpRequest("POST", null, headers, contentType, body, false));
    int status = response.status();
    if (status >= 200 && status < 300) {
      return new HttpOutcome(status, response.durationMs());
    }
    if (status >= 300 && status < 400) {
      throw DeliveryException.permanent("redirect", status);
    }
    throw DeliveryException.ofStatus("http_status", status, response.retryAfter());
  }

  /**
   * Sends {@code request} to {@code destination} and returns the final answer, whatever its status
   * (a 3xx is returned too and never followed). Transport failures are exceptions: {@code
   * connect_timeout}, {@code connect_failed}, {@code tls_failed}, {@code timeout} and {@code
   * io_error} are transient, {@code protocol_error} is permanent.
   */
  public HttpResponse exchange(Destination destination, HttpRequest request)
      throws DeliveryException {
    long start = System.nanoTime();
    long deadline = start + total.toNanos();
    byte[] body = request.body();
    String target =
        request.requestTarget() == null ? destination.requestTarget() : request.requestTarget();
    byte[] head =
        requestHead(
            request.method(),
            target,
            destination,
            request.headers(),
            request.contentType(),
            body.length);
    Socket raw = new Socket();
    Socket socket = raw;
    try {
      try {
        int connectMs =
            (int) Math.max(1, Math.min(CONNECT_TIMEOUT.toMillis(), remainingMs(deadline)));
        raw.connect(new InetSocketAddress(destination.pinned(), destination.port()), connectMs);
      } catch (SocketTimeoutException e) {
        throw DeliveryException.transientFailure("connect_timeout", null);
      } catch (IOException e) {
        throw DeliveryException.transientFailure("connect_failed", null);
      }
      if (destination.https()) {
        try {
          SSLSocket ssl =
              (SSLSocket)
                  tls.context()
                      .getSocketFactory()
                      .createSocket(raw, destination.host(), destination.port(), true);
          ssl.setSSLParameters(tls.clientParameters(destination.host(), true));
          ssl.setSoTimeout(timeoutMs(deadline));
          socket = ssl;
          ssl.startHandshake();
        } catch (SocketTimeoutException e) {
          throw DeliveryException.transientFailure("timeout", null);
        } catch (SSLException e) {
          throw DeliveryException.transientFailure("tls_failed", null);
        } catch (IOException e) {
          throw DeliveryException.transientFailure("tls_failed", null);
        }
      }
      Head answer;
      byte[] responseBody;
      try {
        socket.setSoTimeout(timeoutMs(deadline));
        OutputStream out = socket.getOutputStream();
        out.write(head);
        out.write(body);
        out.flush();
        InputStream in = new BufferedInputStream(socket.getInputStream(), 8192);
        answer = readStatus(socket, in, deadline);
        responseBody = readBody(socket, in, deadline, request.readBody());
      } catch (SocketTimeoutException e) {
        throw DeliveryException.transientFailure("timeout", null);
      } catch (SSLException e) {
        throw DeliveryException.transientFailure("tls_failed", null);
      } catch (IOException e) {
        throw DeliveryException.transientFailure("io_error", null);
      }
      long durationMs = (System.nanoTime() - start) / 1_000_000L;
      return new HttpResponse(answer.status(), durationMs, answer.retryAfter(), responseBody);
    } finally {
      try {
        socket.close();
      } catch (IOException ignored) {
        // closing a failed connection
      }
    }
  }

  private byte[] requestHead(
      String method,
      String target,
      Destination destination,
      Map<String, String> headers,
      String contentType,
      int length) {
    if (!"POST".equals(method) && !"PUT".equals(method)) {
      throw new IllegalArgumentException("method");
    }
    if (!safe(target) || target.indexOf(' ') >= 0 || !target.startsWith("/")) {
      throw new IllegalArgumentException("request target");
    }
    StringBuilder sb = new StringBuilder(256);
    sb.append(method).append(' ').append(target).append(" HTTP/1.1\r\n");
    header(sb, "Host", destination.hostHeader());
    boolean ownAgent = false;
    boolean ownAccept = false;
    for (String name : headers.keySet()) {
      ownAgent |= "user-agent".equalsIgnoreCase(name);
      ownAccept |= "accept".equalsIgnoreCase(name);
    }
    if (!ownAgent) {
      header(sb, "User-Agent", userAgent);
    }
    header(sb, "Content-Type", contentType);
    header(sb, "Content-Length", Integer.toString(length));
    if (!ownAccept) {
      header(sb, "Accept", "*/*");
    }
    header(sb, "Connection", "close");
    for (Map.Entry<String, String> e : headers.entrySet()) {
      header(sb, e.getKey(), e.getValue());
    }
    sb.append("\r\n");
    return sb.toString().getBytes(StandardCharsets.US_ASCII);
  }

  private static void header(StringBuilder sb, String name, String value) {
    if (!safe(name) || !safe(value) || name.indexOf(':') >= 0) {
      throw new IllegalArgumentException("header with a control character");
    }
    sb.append(name).append(": ").append(value).append("\r\n");
  }

  private static boolean safe(String s) {
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c < 0x20 || c >= 0x7f) {
        return false;
      }
    }
    return true;
  }

  /** The status and {@code Retry-After} of a final response head. */
  private record Head(int status, Duration retryAfter) {}

  /** Reads response heads until a final (non-1xx) status; the head is bounded. */
  private static Head readStatus(Socket socket, InputStream in, long deadline)
      throws IOException, DeliveryException {
    while (true) {
      String head = readHead(socket, in, deadline);
      int lineEnd = head.indexOf("\r\n");
      String statusLine = lineEnd < 0 ? head : head.substring(0, lineEnd);
      String[] parts = statusLine.split(" ", 3);
      if (parts.length < 2 || !parts[0].toUpperCase(Locale.ROOT).startsWith("HTTP/1.")) {
        throw DeliveryException.permanent("protocol_error", null);
      }
      int status;
      try {
        status = Integer.parseInt(parts[1]);
      } catch (NumberFormatException e) {
        throw DeliveryException.permanent("protocol_error", null);
      }
      if (status < 100 || status > 599) {
        throw DeliveryException.permanent("protocol_error", null);
      }
      if (status >= 200 || status == 101) {
        return new Head(status, retryAfter(head));
      }
    }
  }

  /**
   * The {@code Retry-After} of a response head (RFC 9110 §10.2.3): delay seconds or an HTTP date;
   * null when absent or unreadable, never negative.
   */
  static Duration retryAfter(String head) {
    for (String line : head.split("\r\n", -1)) {
      int colon = line.indexOf(':');
      if (colon <= 0 || !"retry-after".equalsIgnoreCase(line.substring(0, colon).strip())) {
        continue;
      }
      String value = line.substring(colon + 1).strip();
      try {
        long seconds = Long.parseLong(value);
        return seconds < 0 ? null : Duration.ofSeconds(Math.min(seconds, 86_400L));
      } catch (NumberFormatException e) {
        try {
          java.time.ZonedDateTime at =
              java.time.ZonedDateTime.parse(
                  value, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME);
          Duration d = Duration.between(java.time.Instant.now(), at.toInstant());
          return d.isNegative() ? Duration.ZERO : d;
        } catch (java.time.format.DateTimeParseException ignored) {
          return null;
        }
      }
    }
    return null;
  }

  private static String readHead(Socket socket, InputStream in, long deadline)
      throws IOException, DeliveryException {
    ByteArrayOutputStream head = new ByteArrayOutputStream(512);
    int matched = 0;
    while (true) {
      socket.setSoTimeout(timeoutMs(deadline));
      int b = in.read();
      if (b < 0) {
        throw DeliveryException.permanent("protocol_error", null);
      }
      head.write(b);
      if (head.size() > MAX_HEAD_BYTES) {
        throw DeliveryException.permanent("protocol_error", null);
      }
      matched =
          switch (matched) {
            case 0, 2 -> b == '\r' ? matched + 1 : 0;
            case 1, 3 -> b == '\n' ? matched + 1 : (b == '\r' ? 1 : 0);
            default -> 0;
          };
      if (matched == 4) {
        return head.toString(StandardCharsets.ISO_8859_1);
      }
    }
  }

  /**
   * Reads at most {@link #MAX_BODY_BYTES}; a slow or endless body only ends the read. The bytes are
   * kept only when {@code keep} (for the caller's check), otherwise dropped.
   */
  private static byte[] readBody(Socket socket, InputStream in, long deadline, boolean keep) {
    byte[] buffer = new byte[8192];
    ByteArrayOutputStream kept = keep ? new ByteArrayOutputStream(1024) : null;
    int read = 0;
    try {
      while (read < MAX_BODY_BYTES) {
        long left = remainingMs(deadline);
        if (left <= 0) {
          break;
        }
        socket.setSoTimeout((int) Math.min(Integer.MAX_VALUE, left));
        int n = in.read(buffer, 0, Math.min(buffer.length, MAX_BODY_BYTES - read));
        if (n < 0) {
          break;
        }
        if (kept != null) {
          kept.write(buffer, 0, n);
        }
        read += n;
      }
    } catch (IOException e) {
      // the status is what counts; a partial body is checked as it is
    }
    return kept == null ? new byte[0] : kept.toByteArray();
  }

  private static long remainingMs(long deadline) {
    return (deadline - System.nanoTime()) / 1_000_000L;
  }

  private static int timeoutMs(long deadline) throws SocketTimeoutException {
    long left = remainingMs(deadline);
    if (left <= 0) {
      throw new SocketTimeoutException("deadline");
    }
    return (int) Math.min(Integer.MAX_VALUE, left);
  }
}

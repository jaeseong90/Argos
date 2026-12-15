/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.logs;

import io.argos.server.logs.api.LogLine.Level;
import io.argos.server.session.api.IpMode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The nginx error log parser (docs/23 section 4, ADR-0011 C-340): the severity and, for an upstream
 * failure, its cause.
 *
 * <pre>
 * 2026/12/14 10:00:00 [error] 1234#1234: *5678 connect() failed (111: Connection refused) while
 *     connecting to upstream, client: 10.0.0.1, server: shop, request: "GET /api HTTP/1.1",
 *     upstream: "http://127.0.0.1:8080/api", host: "shop.example"
 * </pre>
 *
 * Severities {@code emerg}, {@code alert}, {@code crit} and {@code error} are ERROR, {@code warn}
 * WARN, {@code notice}, {@code info} and {@code debug} INFO. The line's time has no zone (the
 * host's local time), so the receive time of the agent stays the line's time. Addresses follow the
 * IP mode, query values of the request and the upstream are never kept.
 */
final class NginxErrorLog {

  private static final Pattern LINE =
      Pattern.compile(
          "^(\\d{4}/\\d{2}/\\d{2} \\d{2}:\\d{2}:\\d{2}) \\[([a-z]{1,8}+)\\] (\\d{1,10}+)#(\\d{1,10}+):"
              + " (.*)$",
          Pattern.DOTALL);

  private static final Pattern CLIENT = Pattern.compile("(, client: )([^,\\s]{1,128}+)");
  private static final Pattern SERVER = Pattern.compile(", server: ([^,\\s]{1,256}+)");
  private static final Pattern REQUEST =
      Pattern.compile(
          "(, request: \")([A-Z]{1,16}+) ([^\"\\s]{1,8192}+)((?: HTTP/[0-9.]{1,8}+)?\")");
  private static final Pattern UPSTREAM = Pattern.compile("(, upstream: \")([^\"]{1,8192}+)(\")");
  private static final Pattern HOST = Pattern.compile(", host: \"([^\"]{1,256}+)\"");

  /**
   * Causes of an upstream failure, in match order: the text nginx writes and the attribute value.
   */
  private static final List<String[]> FAILURES =
      List.of(
          new String[] {"no live upstreams", "no_live_upstreams"},
          new String[] {"Connection refused", "connection_refused"},
          new String[] {"upstream timed out", "timed_out"},
          new String[] {"Connection timed out", "timed_out"},
          new String[] {"Connection reset by peer", "connection_reset"},
          new String[] {"upstream prematurely closed", "prematurely_closed"},
          new String[] {"No route to host", "no_route_to_host"},
          new String[] {"Network is unreachable", "network_unreachable"},
          new String[] {"could not be resolved", "resolve_failed"},
          new String[] {"upstream sent too big header", "header_too_big"},
          new String[] {"upstream sent invalid", "invalid_response"},
          new String[] {"SSL_do_handshake() failed", "tls_handshake"},
          new String[] {"upstream SSL certificate", "tls_certificate"});

  private NginxErrorLog() {}

  /**
   * One parsed error log line.
   *
   * @param level the level of the severity
   * @param message the line with addresses and query values masked
   * @param attributes the parsed attributes
   */
  record Parsed(Level level, String message, Map<String, String> attributes) {}

  /** Parses {@code line}; null when it is not an nginx error log line. */
  static @Nullable Parsed parse(String line, IpMode mode) {
    if (line.length() > NginxAccessLog.MAX_LINE) {
      return null;
    }
    Matcher m = LINE.matcher(line);
    if (!m.matches()) {
      return null;
    }
    String severity = m.group(2);
    Map<String, String> a = new LinkedHashMap<>();
    a.put(Attributes.SEVERITY, severity);
    String text = m.group(5);
    String failure = failure(text);
    if (failure != null) {
      a.put(Attributes.UPSTREAM_FAILURE, failure);
    }
    Matcher client = CLIENT.matcher(text);
    if (client.find()) {
      String ip = LogText.ip(client.group(2), mode);
      a.put(Attributes.CLIENT_IP, ip);
      text = text.substring(0, client.start(2)) + ip + text.substring(client.end(2));
    }
    Matcher server = SERVER.matcher(text);
    if (server.find()) {
      a.put(Attributes.SERVER_NAME, LogText.value(server.group(1), 256));
    }
    Matcher request = REQUEST.matcher(text);
    if (request.find()) {
      a.put(Attributes.METHOD, request.group(2));
      a.put(Attributes.PATH, LogText.value(LogText.path(request.group(3)), Attributes.MAX_VALUE));
      text =
          text.substring(0, request.start(3))
              + LogText.maskQuery(request.group(3))
              + text.substring(request.end(3));
    }
    Matcher upstream = UPSTREAM.matcher(text);
    if (upstream.find()) {
      String url = LogText.url(upstream.group(2), mode);
      a.put(Attributes.UPSTREAM, LogText.value(url, Attributes.MAX_VALUE));
      text = text.substring(0, upstream.start(2)) + url + text.substring(upstream.end(2));
    }
    Matcher host = HOST.matcher(text);
    if (host.find()) {
      a.put(Attributes.HOST_HEADER, LogText.value(host.group(1), 256));
    }
    String message =
        m.group(1) + " [" + severity + "] " + m.group(3) + "#" + m.group(4) + ": " + text;
    return new Parsed(level(severity), message, a);
  }

  /** The level of an nginx severity. */
  static Level level(String severity) {
    return switch (severity) {
      case "emerg", "alert", "crit", "error" -> Level.ERROR;
      case "warn" -> Level.WARN;
      default -> Level.INFO;
    };
  }

  /** The cause of an upstream failure the line names, or null. */
  static @Nullable String failure(String text) {
    boolean upstream = text.contains("upstream");
    for (String[] f : FAILURES) {
      if (text.contains(f[0]) && (upstream || f[1].equals("no_live_upstreams"))) {
        return f[1];
      }
    }
    return null;
  }
}

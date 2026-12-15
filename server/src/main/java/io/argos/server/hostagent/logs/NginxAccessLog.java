/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.logs;

import io.argos.server.logs.api.LogLine.Level;
import io.argos.server.session.api.IpMode;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The nginx access log parser (docs/23 section 4, ADR-0011 C-340): the {@code combined} format and
 * its common extensions, as attributes of the line.
 *
 * <pre>
 * $remote_addr - $remote_user [$time_local] "$request" $status $body_bytes_sent
 *     "$http_referer" "$http_user_agent" ["$http_x_forwarded_for"] [extensions]
 * </pre>
 *
 * The extensions after the user agent are read in any order: a quoted value right after the user
 * agent is {@code X-Forwarded-For} (the {@code main} format of the nginx packages); {@code
 * key=value} pairs (value optionally quoted) with the keys {@code rt}/{@code request_time}, {@code
 * urt}/{@code upstream_response_time}, {@code uct}/{@code upstream_connect_time}, {@code
 * uht}/{@code upstream_header_time}, {@code ua}/{@code upstream_addr}, {@code us}/{@code
 * upstream_status}, {@code rl}/{@code request_length} and {@code xff}/{@code http_x_forwarded_for};
 * a bare decimal number is {@code $request_time} (a format that ends with it). A line that is not
 * the combined format is not parsed (the caller keeps it as a plain line).
 *
 * <p>Personal data (16 §6): the client and forwarded addresses follow the server's IP mode (IPv4
 * and IPv6), the remote user is replaced by {@value LogText#MASK}, query values of the request and
 * the referer's query are never kept (the message keeps the query keys with masked values); the log
 * component then masks message and attributes with the C-280 rules. Linear patterns, bounded input.
 */
final class NginxAccessLog {

  /** Longest line parsed (the receiver cuts entries at 16 KiB). */
  static final int MAX_LINE = 16 * 1024;

  /**
   * A quoted field: nginx writes a quote inside a value as {@code \x22}, so a field holds no quote
   * (a character class, linear, no recursion on long lines).
   */
  private static final String QUOTED = "\"([^\"]{0,8192}+)\"";

  private static final Pattern COMBINED =
      Pattern.compile(
          "^(\\S{1,128}+) \\S{1,128}+ (\\S{1,256}+) \\[([^\\]]{1,64}+)\\] "
              + QUOTED
              + " (\\d{3}) (\\d{1,20}+|-)(?: "
              + QUOTED
              + " "
              + QUOTED
              + ")?(.*)$",
          Pattern.DOTALL);

  private static final Pattern REQUEST =
      Pattern.compile("^([A-Z]{1,16}+) (\\S{1,8192}+)(?: (HTTP/[0-9.]{1,8}+))?$");

  private static final Pattern DECIMAL = Pattern.compile("[0-9]{1,9}+(?:\\.[0-9]{1,6}+)?");

  private static final DateTimeFormatter TIME_LOCAL =
      DateTimeFormatter.ofPattern("dd/MMM/yyyy:HH:mm:ss Z", Locale.ENGLISH);

  private static final Map<String, String> KEYS =
      Map.ofEntries(
          Map.entry("rt", Attributes.REQUEST_TIME),
          Map.entry("request_time", Attributes.REQUEST_TIME),
          Map.entry("urt", Attributes.UPSTREAM_RESPONSE_TIME),
          Map.entry("upstream_response_time", Attributes.UPSTREAM_RESPONSE_TIME),
          Map.entry("uct", Attributes.UPSTREAM_CONNECT_TIME),
          Map.entry("upstream_connect_time", Attributes.UPSTREAM_CONNECT_TIME),
          Map.entry("uht", Attributes.UPSTREAM_HEADER_TIME),
          Map.entry("upstream_header_time", Attributes.UPSTREAM_HEADER_TIME),
          Map.entry("ua", Attributes.UPSTREAM_ADDR),
          Map.entry("upstream_addr", Attributes.UPSTREAM_ADDR),
          Map.entry("us", Attributes.UPSTREAM_STATUS),
          Map.entry("upstream_status", Attributes.UPSTREAM_STATUS),
          Map.entry("rl", Attributes.REQUEST_LENGTH),
          Map.entry("request_length", Attributes.REQUEST_LENGTH),
          Map.entry("xff", Attributes.FORWARDED_FOR),
          Map.entry("http_x_forwarded_for", Attributes.FORWARDED_FOR),
          Map.entry("x_forwarded_for", Attributes.FORWARDED_FOR));

  private NginxAccessLog() {}

  /**
   * One parsed access log line.
   *
   * @param level ERROR for a 5xx status, WARN for 4xx, INFO otherwise
   * @param tsMs the {@code $time_local} of the line, epoch milliseconds, 0 when unreadable
   * @param status the HTTP status
   * @param requestTimeSeconds {@code $request_time} in seconds, NaN when the format has none
   * @param message the line with addresses, the remote user and query values masked
   * @param attributes the parsed attributes (masked like the message)
   */
  record Parsed(
      Level level,
      long tsMs,
      int status,
      double requestTimeSeconds,
      String message,
      Map<String, String> attributes) {}

  /** Parses {@code line} for a server in {@code mode}; null when it is not the combined format. */
  static @Nullable Parsed parse(String line, IpMode mode) {
    if (line.length() > MAX_LINE) {
      return null;
    }
    Matcher m = COMBINED.matcher(line);
    if (!m.matches()) {
      return null;
    }
    Map<String, String> a = new LinkedHashMap<>();
    String client = LogText.ip(m.group(1), mode);
    a.put(Attributes.CLIENT_IP, client);
    String request = m.group(4);
    String maskedRequest = request;
    Matcher r = REQUEST.matcher(request);
    if (r.matches()) {
      a.put(Attributes.METHOD, r.group(1));
      a.put(Attributes.PATH, LogText.value(LogText.path(r.group(2)), Attributes.MAX_VALUE));
      maskedRequest =
          r.group(1)
              + " "
              + LogText.maskQuery(r.group(2))
              + (r.group(3) == null ? "" : " " + r.group(3));
    } else if (!request.isEmpty()) {
      maskedRequest = LogText.maskQuery(request);
    }
    int status = Integer.parseInt(m.group(5));
    a.put(Attributes.STATUS, m.group(5));
    a.put(Attributes.STATUS_CLASS, statusClass(status));
    if (!"-".equals(m.group(6))) {
      a.put(Attributes.BYTES_SENT, m.group(6));
    }
    String referer = m.group(7);
    String maskedReferer = referer;
    if (referer != null && !referer.isEmpty() && !"-".equals(referer)) {
      maskedReferer = LogText.url(referer, mode);
      a.put(Attributes.REFERER, LogText.value(maskedReferer, Attributes.MAX_VALUE));
    }
    String agent = m.group(8);
    if (agent != null && !agent.isEmpty() && !"-".equals(agent)) {
      a.put(Attributes.USER_AGENT, LogText.value(agent, 512));
    }
    String rest = m.group(9) == null ? "" : m.group(9);
    StringBuilder maskedRest = new StringBuilder(rest.length());
    double requestTime = extensions(rest, mode, a, maskedRest, referer != null);
    StringBuilder message = new StringBuilder(line.length());
    message.append(client).append(" - ");
    String user = m.group(2);
    message.append("-".equals(user) ? "-" : LogText.MASK);
    message.append(" [").append(m.group(3)).append("] \"").append(maskedRequest).append("\" ");
    message.append(m.group(5)).append(' ').append(m.group(6));
    if (referer != null) {
      message
          .append(" \"")
          .append("-".equals(referer) ? "-" : maskedReferer)
          .append("\" \"")
          .append(agent)
          .append('"');
    }
    message.append(maskedRest);
    Level level = status >= 500 ? Level.ERROR : status >= 400 ? Level.WARN : Level.INFO;
    return new Parsed(level, time(m.group(3)), status, requestTime, message.toString(), a);
  }

  /** The {@code status_class} of a status: {@code 1xx} to {@code 5xx}, {@code other}. */
  static String statusClass(int status) {
    return status >= 100 && status < 600 ? (status / 100) + "xx" : "other";
  }

  /**
   * Reads the extensions after the user agent into {@code a} and writes their masked text to {@code
   * out}.
   *
   * @return {@code $request_time} in seconds, or NaN
   */
  private static double extensions(
      String rest, IpMode mode, Map<String, String> a, StringBuilder out, boolean afterAgent) {
    double requestTime = Double.NaN;
    boolean firstQuoted = afterAgent;
    int i = 0;
    int n = rest.length();
    while (i < n) {
      char c = rest.charAt(i);
      if (c == ' ') {
        out.append(c);
        i++;
        continue;
      }
      if (c == '"') {
        int end = closingQuote(rest, i);
        String value = rest.substring(i + 1, end);
        if (firstQuoted && !a.containsKey(Attributes.FORWARDED_FOR)) {
          String masked = forwarded(value, mode, a);
          out.append('"').append(masked).append('"');
        } else {
          out.append(rest, i, Math.min(n, end + 1));
        }
        firstQuoted = false;
        i = Math.min(n, end + 1);
        continue;
      }
      firstQuoted = false;
      int end = i;
      while (end < n && rest.charAt(end) != ' ' && rest.charAt(end) != '=') {
        end++;
      }
      if (end < n && rest.charAt(end) == '=') {
        String key = rest.substring(i, end).toLowerCase(Locale.ROOT);
        int valueStart = end + 1;
        int valueEnd;
        String value;
        boolean quoted = valueStart < n && rest.charAt(valueStart) == '"';
        if (quoted) {
          valueEnd = closingQuote(rest, valueStart);
          value = rest.substring(valueStart + 1, valueEnd);
          valueEnd = Math.min(n, valueEnd + 1);
        } else {
          valueEnd = valueStart;
          while (valueEnd < n && rest.charAt(valueEnd) != ' ') {
            valueEnd++;
          }
          value = rest.substring(valueStart, valueEnd);
        }
        String attribute = KEYS.get(key);
        String written = value;
        if (attribute != null && !value.isEmpty() && !"-".equals(value)) {
          if (attribute.equals(Attributes.FORWARDED_FOR)) {
            written = forwarded(value, mode, a);
          } else if (attribute.equals(Attributes.UPSTREAM_ADDR)) {
            written = LogText.ipList(value, mode);
            a.put(attribute, LogText.value(written, Attributes.MAX_VALUE));
          } else {
            a.put(attribute, LogText.value(value, 128));
            if (attribute.equals(Attributes.REQUEST_TIME) && DECIMAL.matcher(value).matches()) {
              requestTime = Double.parseDouble(value);
            }
          }
        }
        out.append(rest, i, valueStart);
        out.append(quoted ? "\"" + written + "\"" : written);
        i = valueEnd;
        continue;
      }
      String token = rest.substring(i, end);
      if (Double.isNaN(requestTime) && DECIMAL.matcher(token).matches()) {
        requestTime = Double.parseDouble(token);
        a.put(Attributes.REQUEST_TIME, token);
      }
      out.append(token);
      i = end;
    }
    return requestTime;
  }

  private static String forwarded(String value, IpMode mode, Map<String, String> a) {
    if (value.isEmpty() || "-".equals(value)) {
      return value;
    }
    String masked = LogText.ipList(value, mode);
    a.put(Attributes.FORWARDED_FOR, LogText.value(masked, Attributes.MAX_VALUE));
    return masked;
  }

  /** The index of the quote that closes the one at {@code open}, or the end of the text. */
  private static int closingQuote(String s, int open) {
    int i = open + 1;
    while (i < s.length()) {
      char c = s.charAt(i);
      if (c == '\\') {
        i += 2;
        continue;
      }
      if (c == '"') {
        return i;
      }
      i++;
    }
    return s.length();
  }

  private static long time(String timeLocal) {
    try {
      return OffsetDateTime.parse(timeLocal, TIME_LOCAL).toInstant().toEpochMilli();
    } catch (DateTimeParseException e) {
      return 0;
    }
  }
}

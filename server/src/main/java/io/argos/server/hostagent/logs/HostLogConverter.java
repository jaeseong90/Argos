/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.logs;

import com.google.protobuf.ByteString;
import io.argos.server.logs.api.LogLine;
import io.argos.server.logs.api.LogLine.Level;
import io.argos.server.otlp.proto.common.v1.AnyValue;
import io.argos.server.otlp.proto.common.v1.KeyValue;
import io.argos.server.otlp.proto.logs.v1.LogRecord;
import io.argos.server.otlp.proto.logs.v1.ResourceLogs;
import io.argos.server.otlp.proto.logs.v1.ScopeLogs;
import io.argos.server.session.api.IpMode;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Turns the OTLP log records of one host into log lines of the log component (ADR-0011 C-340,
 * docs/23 sections 2.2 to 4), by the record's {@code argos.source} (the template sets it on every
 * receiver):
 *
 * <ul>
 *   <li>{@code nginx}: {@link NginxAccessLog} (level by status, the line's time, attributes) and
 *       the log-based metrics ({@link NginxLogMetrics}); an unparsable line stays a plain line,
 *   <li>{@code nginx_error}: {@link NginxErrorLog},
 *   <li>{@code journald} (or a map body): only {@code MESSAGE}, {@code PRIORITY}, {@code
 *       SYSLOG_IDENTIFIER} and {@code _SYSTEMD_UNIT} are read (SEC-143: never the command line,
 *       user or process id), the level by priority (0 to 3 ERROR, 4 WARN),
 *   <li>any other source (a {@code --log} file): the level from the record's severity, else from a
 *       level word of the first line ({@code ERROR}, {@code FATAL}, {@code SEVERE}, {@code WARN}
 *       ... in capitals, or {@code level=error}), else ERROR for an entry with a Java stack trace;
 *       a multi-line entry with a stack trace keeps its first line as the message and the rest as
 *       the stack, with the exception class.
 * </ul>
 *
 * The message is cut to {@value #MAX_MESSAGE} characters and the stack to {@value #MAX_STACK}
 * ({@code truncated}). The line time is the record time, else its observed time, else the receive
 * time. The file path is the {@code log.file.path} attribute of the file receiver. No other record
 * or resource attribute is stored.
 */
public final class HostLogConverter {

  /** The longest stored message (the Java agent's bound). */
  public static final int MAX_MESSAGE = 8 * 1024;

  /** The longest stored stack. */
  public static final int MAX_STACK = 16 * 1024;

  /** The longest stored file path. */
  public static final int MAX_FILE = 255;

  /** The record attribute naming the source. */
  public static final String SOURCE_ATTRIBUTE = "argos.source";

  /** The record attribute of the file receiver's path. */
  public static final String FILE_ATTRIBUTE = "log.file.path";

  /** The source of a file without a name. */
  public static final String FILE = "file";

  /** The source of an nginx access log. */
  public static final String NGINX = "nginx";

  /** The source of an nginx error log. */
  public static final String NGINX_ERROR = "nginx_error";

  /** The source of the journal. */
  public static final String JOURNALD = "journald";

  /** The journal fields read (SEC-143). */
  static final Set<String> JOURNAL_FIELDS =
      Set.of("MESSAGE", "PRIORITY", "SYSLOG_IDENTIFIER", "_SYSTEMD_UNIT");

  private static final Pattern SOURCE = Pattern.compile("[a-z][a-z0-9_.-]{0,31}");

  private static final Pattern LEVEL_WORD =
      Pattern.compile(
          "(?<![A-Za-z])(FATAL|SEVERE|CRITICAL|CRIT|EMERG|ALERT|PANIC|ERROR|ERR|WARNING|WARN)"
              + "(?![A-Za-z])");

  private static final Pattern LEVEL_KEY =
      Pattern.compile(
          "(?i)(?<![A-Za-z])\"?(?:level|severity|lvl)\"?\\s{0,2}[=:]\\s{0,2}\"?"
              + "(fatal|critical|crit|error|err|warning|warn)(?![A-Za-z])");

  private static final Pattern STACK_LINE =
      Pattern.compile("\\n(?:\\tat |\\s{2,8}at |Caused by: |\\s{0,8}\\.\\.\\. \\d+ more)");

  private static final Pattern EXCEPTION =
      Pattern.compile(
          "(?m)^(?:Exception in thread \"[^\"\\n]{0,128}\" )?((?:[a-zA-Z_$][\\w$]{0,64}\\.){1,16}"
              + "(?:[A-Z][\\w$]{0,64})?(?:Exception|Error|Throwable))(?::|$)");

  /** The lines and what was left out. */
  public record Converted(List<LogLine> lines, int empty) {}

  private HostLogConverter() {}

  /**
   * Converts the records of one host.
   *
   * @param entityId the host entity (for the metrics)
   * @param resources the host's resource logs
   * @param mode the server's IP mode
   * @param receivedAtMs the receive time
   * @param metrics the nginx log metrics, or null
   */
  public static Converted convert(
      long entityId,
      List<ResourceLogs> resources,
      IpMode mode,
      long receivedAtMs,
      @Nullable NginxLogMetrics metrics) {
    List<LogLine> out = new ArrayList<>();
    int empty = 0;
    for (ResourceLogs rl : resources) {
      for (ScopeLogs sl : rl.getScopeLogsList()) {
        for (LogRecord r : sl.getLogRecordsList()) {
          LogLine line = line(entityId, r, mode, receivedAtMs, metrics);
          if (line == null) {
            empty++;
          } else {
            out.add(line);
          }
        }
      }
    }
    return new Converted(out, empty);
  }

  /** The number of records of {@code resources}. */
  public static int records(List<ResourceLogs> resources) {
    int n = 0;
    for (ResourceLogs rl : resources) {
      for (ScopeLogs sl : rl.getScopeLogsList()) {
        n += sl.getLogRecordsCount();
      }
    }
    return n;
  }

  static @Nullable LogLine line(
      long entityId,
      LogRecord r,
      IpMode mode,
      long receivedAtMs,
      @Nullable NginxLogMetrics metrics) {
    long tsMs = time(r, receivedAtMs);
    String file = LogText.value(attribute(r.getAttributesList(), FILE_ATTRIBUTE), MAX_FILE);
    AnyValue body = r.getBody();
    String source = source(attribute(r.getAttributesList(), SOURCE_ATTRIBUTE), body);
    long hi = 0;
    long lo = 0;
    long span = 0;
    if (r.getTraceId().size() == 16) {
      hi = r.getTraceId().substring(0, 8).asReadOnlyByteBuffer().getLong();
      lo = r.getTraceId().substring(8, 16).asReadOnlyByteBuffer().getLong();
    }
    if (r.getSpanId().size() == 8) {
      span = r.getSpanId().asReadOnlyByteBuffer().getLong();
    }
    if (JOURNALD.equals(source)) {
      return journal(body, tsMs, hi, lo, span);
    }
    String text = text(body);
    if (text == null || text.isBlank()) {
      return null;
    }
    text = stripLineEnd(text);
    if (NGINX.equals(source)) {
      NginxAccessLog.Parsed p = NginxAccessLog.parse(text, mode);
      if (p != null) {
        long ts = p.tsMs() > 0 ? p.tsMs() : tsMs;
        if (metrics != null) {
          metrics.record(entityId, ts, p.status(), p.requestTimeSeconds(), receivedAtMs);
        }
        return plain(
            ts, p.level(), "nginx", p.message(), source, file, p.attributes(), hi, lo, span);
      }
      return plain(tsMs, Level.INFO, "nginx", text, source, file, Map.of(), hi, lo, span);
    }
    if (NGINX_ERROR.equals(source)) {
      NginxErrorLog.Parsed p = NginxErrorLog.parse(text, mode);
      if (p != null) {
        return plain(
            tsMs, p.level(), "nginx", p.message(), source, file, p.attributes(), hi, lo, span);
      }
      return plain(tsMs, Level.ERROR, "nginx", text, source, file, Map.of(), hi, lo, span);
    }
    return fileLine(text, r.getSeverityNumberValue(), tsMs, source, file, hi, lo, span);
  }

  private static LogLine fileLine(
      String text,
      int severityNumber,
      long tsMs,
      String source,
      String file,
      long hi,
      long lo,
      long span) {
    String message = text;
    String stack = "";
    String exception = "";
    Matcher st = STACK_LINE.matcher(text);
    boolean hasStack = st.find();
    if (hasStack) {
      int nl = text.indexOf('\n');
      message = text.substring(0, nl);
      stack = text.substring(nl + 1);
      Matcher ex = EXCEPTION.matcher(text.length() > 4096 ? text.substring(0, 4096) : text);
      if (ex.find()) {
        exception = ex.group(1);
      }
    }
    Level level = level(severityNumber, firstLine(text), hasStack);
    boolean truncated = message.length() > MAX_MESSAGE || stack.length() > MAX_STACK;
    return new LogLine(
        tsMs,
        level,
        "",
        "",
        cut(message, MAX_MESSAGE),
        0,
        hi,
        lo,
        span,
        exception,
        cut(stack, MAX_STACK),
        truncated,
        Map.of(),
        source,
        file,
        Map.of());
  }

  /** The level of a file entry. */
  static Level level(int severityNumber, String firstLine, boolean hasStack) {
    if (severityNumber > 0) {
      return severityNumber >= 17 ? Level.ERROR : severityNumber >= 13 ? Level.WARN : Level.INFO;
    }
    String head = firstLine.length() > 256 ? firstLine.substring(0, 256) : firstLine;
    Matcher key = LEVEL_KEY.matcher(head);
    String word = null;
    if (key.find()) {
      word = key.group(1).toUpperCase(java.util.Locale.ROOT);
    } else {
      Matcher w = LEVEL_WORD.matcher(head);
      if (w.find()) {
        word = w.group(1);
      }
    }
    if (word != null) {
      return word.startsWith("WARN") ? Level.WARN : Level.ERROR;
    }
    return hasStack ? Level.ERROR : Level.INFO;
  }

  private static @Nullable LogLine journal(AnyValue body, long tsMs, long hi, long lo, long span) {
    String message = null;
    String priority = null;
    String identifier = null;
    String unit = null;
    if (body.getValueCase() == AnyValue.ValueCase.KVLIST_VALUE) {
      for (KeyValue kv : body.getKvlistValue().getValuesList()) {
        switch (kv.getKey()) {
          case "MESSAGE" -> message = text(kv.getValue());
          case "PRIORITY" -> priority = text(kv.getValue());
          case "SYSLOG_IDENTIFIER" -> identifier = text(kv.getValue());
          case "_SYSTEMD_UNIT" -> unit = text(kv.getValue());
          default -> {
            // SEC-143: every other journal field is ignored, never read or stored
          }
        }
      }
    } else {
      message = text(body);
    }
    if (message == null || message.isBlank()) {
      return null;
    }
    Map<String, String> a = new java.util.LinkedHashMap<>();
    Level level = Level.INFO;
    if (priority != null
        && priority.length() == 1
        && priority.charAt(0) >= '0'
        && priority.charAt(0) <= '7') {
      a.put(Attributes.PRIORITY, priority);
      int p = priority.charAt(0) - '0';
      level = p <= 3 ? Level.ERROR : p == 4 ? Level.WARN : Level.INFO;
    }
    String id = LogText.value(identifier, 128);
    String u = LogText.value(unit, 256);
    if (!u.isEmpty()) {
      a.put(Attributes.UNIT, u);
    }
    if (!id.isEmpty()) {
      a.put(Attributes.IDENTIFIER, id);
    }
    String m = stripLineEnd(message);
    boolean truncated = m.length() > MAX_MESSAGE;
    return new LogLine(
        tsMs,
        level,
        !id.isEmpty() ? id : u,
        "",
        cut(m, MAX_MESSAGE),
        0,
        hi,
        lo,
        span,
        "",
        "",
        truncated,
        Map.of(),
        JOURNALD,
        "",
        a);
  }

  private static LogLine plain(
      long tsMs,
      Level level,
      String logger,
      String message,
      String source,
      String file,
      Map<String, String> attributes,
      long hi,
      long lo,
      long span) {
    boolean truncated = message.length() > MAX_MESSAGE;
    return new LogLine(
        tsMs,
        level,
        logger,
        "",
        cut(message, MAX_MESSAGE),
        0,
        hi,
        lo,
        span,
        "",
        "",
        truncated,
        Map.of(),
        source,
        file,
        attributes);
  }

  /** The source of a record: its {@code argos.source} when valid, {@code journald} for a map. */
  static String source(@Nullable String attribute, AnyValue body) {
    if (attribute != null
        && SOURCE.matcher(attribute).matches()
        && !LogLine.JAVA.equals(attribute)) {
      return attribute;
    }
    return body.getValueCase() == AnyValue.ValueCase.KVLIST_VALUE ? JOURNALD : FILE;
  }

  private static long time(LogRecord r, long receivedAtMs) {
    long nanos = r.getTimeUnixNano() != 0 ? r.getTimeUnixNano() : r.getObservedTimeUnixNano();
    return nanos > 0 ? TimeUnit.NANOSECONDS.toMillis(nanos) : receivedAtMs;
  }

  private static @Nullable String attribute(List<KeyValue> attributes, String key) {
    for (KeyValue kv : attributes) {
      if (key.equals(kv.getKey())) {
        return text(kv.getValue());
      }
    }
    return null;
  }

  private static @Nullable String text(AnyValue v) {
    return switch (v.getValueCase()) {
      case STRING_VALUE -> v.getStringValue();
      case BYTES_VALUE -> utf8(v.getBytesValue());
      case INT_VALUE -> Long.toString(v.getIntValue());
      case DOUBLE_VALUE -> Double.toString(v.getDoubleValue());
      case BOOL_VALUE -> Boolean.toString(v.getBoolValue());
      default -> null;
    };
  }

  private static String utf8(ByteString bytes) {
    return bytes.size() > 4 * MAX_STACK
        ? bytes.substring(0, 4 * MAX_STACK).toString(StandardCharsets.UTF_8)
        : bytes.toString(StandardCharsets.UTF_8);
  }

  private static String firstLine(String text) {
    int nl = text.indexOf('\n');
    return nl < 0 ? text : text.substring(0, nl);
  }

  private static String stripLineEnd(String s) {
    int end = s.length();
    while (end > 0 && (s.charAt(end - 1) == '\n' || s.charAt(end - 1) == '\r')) {
      end--;
    }
    return end == s.length() ? s : s.substring(0, end);
  }

  private static String cut(String s, int max) {
    if (s.length() <= max) {
      return s;
    }
    int end = max;
    if (Character.isHighSurrogate(s.charAt(end - 1))) {
      end--;
    }
    return s.substring(0, end);
  }
}

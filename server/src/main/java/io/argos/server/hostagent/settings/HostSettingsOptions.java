/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.settings;

import io.argos.server.hostagent.HostAgentConfigRenderer;
import io.argos.server.hostagent.HostAgentConfigRenderer.HttpCheck;
import io.argos.server.hostagent.HostAgentConfigRenderer.InvalidOptionException;
import io.argos.server.hostagent.HostAgentConfigRenderer.LogFile;
import io.argos.server.hostagent.HostAgentConfigRenderer.WatchedProcess;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * The collection options of a host agent profile (docs/27 section 3.3.11, ADR-0011 C-342): option
 * lines in the syntax of {@code install.sh}, checked with the same rules as {@code install.sh} and
 * the host's sync script before they are stored or sent.
 *
 * <p>Line syntax (the shared contract of the settings endpoint): one option a line, {@code --name}
 * or {@code --name value}, exactly one space after the name, the value is the rest of the line
 * verbatim (no quoting, no escapes, never evaluated); no tab, CR or NUL; at most {@value
 * #MAX_LINE_BYTES} bytes a line, {@value #MAX_LINES} lines, {@value #MAX_BYTES} bytes. {@code
 * --journald=<unit>,...} is one option name with its units. An administrator's text may separate
 * the name and the value by several spaces and have blank lines; the normalised text has neither.
 *
 * <p>Options allowed remotely: {@code --env}, {@code --top-processes}, {@code --process}, {@code
 * --nginx-status-url}, {@code --log}, {@code --nginx-access-log}, {@code --nginx-error-log}, {@code
 * --journald}, {@code --http-check}, {@code --custom-metrics-otlp}, {@code
 * --custom-metrics-statsd}. The installation options ({@link #NEVER_REMOTE}) are refused: a profile
 * can never change the collector address, the token, the CA, TLS, the export target or the local
 * policy (C-342 (4)).
 *
 * <p>The normalised text lists the options in a fixed order ({@link #ORDER}; the order within one
 * option is kept), one a line, each line ended by LF.
 */
public final class HostSettingsOptions {

  /** Longest line in bytes. */
  public static final int MAX_LINE_BYTES = 1024;

  /** Most lines of a body (header lines included). */
  public static final int MAX_LINES = 300;

  /** Largest body in bytes. */
  public static final int MAX_BYTES = 65_536;

  /** Highest {@code --top-processes}. */
  public static final int MAX_TOP_PROCESSES = 50;

  /** Most {@code --http-check} options. */
  public static final int MAX_HTTP_CHECKS = 20;

  /** Longest {@code --http-check} URL. */
  public static final int MAX_HTTP_CHECK_URL = 512;

  /** Lowest and highest {@code --custom-metrics-statsd} port. */
  public static final int MIN_STATSD_PORT = 1024;

  /** Highest {@code --custom-metrics-statsd} port. */
  public static final int MAX_STATSD_PORT = 65535;

  /** The options a profile may hold, in the order of the normalised text. */
  public static final List<String> ORDER =
      List.of(
          "--env",
          "--top-processes",
          "--process",
          "--nginx-status-url",
          "--log",
          "--nginx-access-log",
          "--nginx-error-log",
          "--journald",
          "--http-check",
          "--custom-metrics-otlp",
          "--custom-metrics-statsd");

  /** Options given at most once. */
  static final Set<String> SINGLE =
      Set.of(
          "--env",
          "--top-processes",
          "--journald",
          "--custom-metrics-otlp",
          "--custom-metrics-statsd");

  /** Options without a value. */
  static final Set<String> FLAGS = Set.of("--custom-metrics-otlp");

  /**
   * Installation options and actions of {@code install.sh} that a profile never holds (C-342 (4)):
   * refused by the server here and by the host's parser in remote mode.
   */
  public static final Set<String> NEVER_REMOTE =
      Set.of(
          "--server",
          "--token-file",
          "--ca-file",
          "--server-name",
          "--plaintext",
          "--ec2",
          "--package",
          "--download",
          "--api-url",
          "--remote-settings",
          "--deny-remote",
          "--upgrade",
          "--uninstall",
          "--print-config",
          "--settings-file",
          "--help",
          "-h");

  /**
   * One problem of an option text.
   *
   * @param line the 1-based line of the text (0: the text as a whole)
   * @param option the option name, or empty
   * @param code a fixed snake_case reason
   * @param message a fixed text (never the value)
   */
  public record Problem(int line, String option, String code, String message) {}

  /**
   * One option.
   *
   * @param name the option name ({@code --journald} for {@code --journald=<units>})
   * @param value the value, or null for a flag (the units of {@code --journald=...})
   * @param line the 1-based line of the text it came from
   */
  public record Option(String name, @Nullable String value, int line) {

    /**
     * The normalised line, the form {@code install.sh} and the sync script print ({@code
     * ha_option_lines}): a process with its regular expression, a log with its source, numbers
     * without leading zeros; empty for {@code --top-processes 0} (the same as no option).
     */
    public String text() {
      String v = value;
      return switch (name) {
        case "--journald" -> v == null ? name : name + "=" + v;
        case "--top-processes" -> {
          int n = HostAgentConfigRenderer.topProcesses(v);
          yield n == 0 ? "" : name + " " + n;
        }
        case "--process" -> {
          WatchedProcess p = HostAgentConfigRenderer.process(v);
          yield name + " " + p.name() + "=" + p.regex();
        }
        case "--log" -> {
          LogFile f = HostAgentConfigRenderer.logFile(v);
          yield name + " " + f.glob() + "=" + f.source();
        }
        case "--custom-metrics-statsd" -> name + " " + HostAgentConfigRenderer.statsdPort(v);
        default -> v == null ? name : name + " " + v;
      };
    }
  }

  /**
   * The collection choices of valid options.
   *
   * @param env the environment, or null
   * @param topProcesses the top processes reported (0: off)
   * @param processes the watched processes
   * @param nginxUrls the nginx stub_status URLs
   * @param logs the log collection
   * @param httpChecks the HTTP checks
   * @param customOtlp whether the local OTLP intake for custom metrics is on
   * @param customStatsdPort the local DogStatsD port, or null
   */
  public record Collection(
      @Nullable String env,
      int topProcesses,
      List<WatchedProcess> processes,
      List<String> nginxUrls,
      HostAgentConfigRenderer.Logs logs,
      List<HttpCheck> httpChecks,
      boolean customOtlp,
      @Nullable Integer customStatsdPort) {

    /** Copies the lists. */
    public Collection {
      processes = List.copyOf(processes);
      nginxUrls = List.copyOf(nginxUrls);
      httpChecks = List.copyOf(httpChecks);
    }
  }

  /**
   * The outcome of {@link #parse}.
   *
   * @param options the valid options in the order of the text
   * @param problems the problems; empty when the text is valid
   * @param warnings log paths that the hosts refuse unless their local policy allows more than its
   *     defaults (outside the default log directories, a file name that does not look like a log)
   */
  public record Parsed(List<Option> options, List<Problem> problems, List<Problem> warnings) {

    /** Whether the text is valid. */
    public boolean valid() {
      return problems.isEmpty();
    }

    /** The normalised text (valid texts only). */
    public String normalized() {
      if (!valid()) {
        throw new IllegalStateException("The options are invalid");
      }
      return HostSettingsOptions.normalized(options);
    }

    /** The normalised option lines (valid texts only). */
    public List<String> lines() {
      String text = normalized();
      return text.isEmpty()
          ? List.of()
          : List.of(text.split("\n", -1)).stream().filter(l -> !l.isEmpty()).toList();
    }

    /** The collection choices (valid texts only). */
    public Collection collection() {
      if (!valid()) {
        throw new IllegalStateException("The options are invalid");
      }
      return HostSettingsOptions.collection(options);
    }
  }

  private HostSettingsOptions() {}

  /** Parses and checks an administrator's or a stored option text. */
  public static Parsed parse(@Nullable String text) {
    List<Problem> problems = new ArrayList<>();
    List<Option> options = new ArrayList<>();
    String t = text == null ? "" : text;
    if (t.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
      problems.add(new Problem(0, "", "too_large", "the options are at most 64 KiB"));
      return new Parsed(List.of(), problems, List.of());
    }
    String[] lines = t.split("\n", -1);
    int count = 0;
    for (int i = 0; i < lines.length; i++) {
      String raw = lines[i];
      int n = i + 1;
      if (raw.endsWith("\r")) {
        raw = raw.substring(0, raw.length() - 1);
      }
      if (raw.isBlank()) {
        continue;
      }
      count++;
      if (count > MAX_LINES) {
        problems.add(new Problem(n, "", "too_many_lines", "at most 300 option lines"));
        break;
      }
      if (raw.getBytes(StandardCharsets.UTF_8).length > MAX_LINE_BYTES) {
        problems.add(new Problem(n, "", "line_too_long", "a line is at most 1024 bytes"));
        continue;
      }
      if (raw.indexOf('\t') >= 0 || raw.indexOf('\r') >= 0 || raw.indexOf('\0') >= 0) {
        problems.add(
            new Problem(n, "", "line_invalid", "a line holds no tab, carriage return or NUL"));
        continue;
      }
      String line = raw.strip();
      if (line.startsWith("#")) {
        problems.add(
            new Problem(
                n, "", "comment_not_kept", "comments are not kept; describe the profile instead"));
        continue;
      }
      if (!line.startsWith("-")) {
        problems.add(
            new Problem(n, "", "line_invalid", "a line is an option: --name or --name value"));
        continue;
      }
      int space = line.indexOf(' ');
      String name = space < 0 ? line : line.substring(0, space);
      String value = space < 0 ? null : line.substring(space + 1).strip();
      String units = null;
      if (name.startsWith("--journald=")) {
        units = name.substring("--journald=".length());
        name = "--journald";
        if (value != null) {
          problems.add(
              new Problem(
                  n,
                  name,
                  "value_not_allowed",
                  "--journald takes its units after '=' (--journald=a.service,b.service)"));
          continue;
        }
        value = units;
      }
      Option option = new Option(name, value, n);
      String problem = optionProblem(option, units != null);
      if (problem != null) {
        problems.add(new Problem(n, name, problem, message(problem)));
        continue;
      }
      try {
        check(option);
      } catch (InvalidOptionException e) {
        problems.add(new Problem(n, name, code(name), e.getMessage()));
        continue;
      }
      String path = logPath(option);
      if (path != null && HostLogPolicy.denied(path)) {
        problems.add(
            new Problem(
                n,
                name,
                "log_path_denied",
                "never allowed: secrets, kernel files and the agent's own files are refused on"
                    + " every host"));
        continue;
      }
      if (path != null && HostLogPolicy.hasBrackets(path)) {
        problems.add(new Problem(n, name, "log_path_brackets", HostLogPolicy.BRACKETS_MESSAGE));
        continue;
      }
      options.add(option);
    }
    problems.addAll(crossChecks(options));
    List<Problem> warnings = new ArrayList<>();
    for (Option o : options) {
      String path = logPath(o);
      if (path != null) {
        String w = HostLogPolicy.defaultPolicyProblem(path);
        if (w != null) {
          warnings.add(new Problem(o.line(), o.name(), w, HostLogPolicy.message(w)));
        }
      }
    }
    return new Parsed(List.copyOf(options), List.copyOf(problems), List.copyOf(warnings));
  }

  /** The path glob of a log option, or null. */
  private static @Nullable String logPath(Option o) {
    return switch (o.name()) {
      case "--log" -> HostAgentConfigRenderer.logFile(o.value()).glob();
      case "--nginx-access-log", "--nginx-error-log" -> o.value();
      default -> null;
    };
  }

  /** The problem code of an option's name and value form, or null. */
  private static @Nullable String optionProblem(Option o, boolean journaldUnits) {
    String name = o.name();
    if (NEVER_REMOTE.contains(name) || name.startsWith("--allow-")) {
      return "option_not_remote";
    }
    if (!ORDER.contains(name)) {
      return "option_unknown";
    }
    if (FLAGS.contains(name)) {
      return o.value() == null ? null : "value_not_allowed";
    }
    if (name.equals("--journald")) {
      if (journaldUnits && (o.value() == null || o.value().isEmpty())) {
        return "value_required";
      }
      return null;
    }
    if (o.value() == null || o.value().isEmpty()) {
      return "value_required";
    }
    return null;
  }

  private static String message(String code) {
    return switch (code) {
      case "option_not_remote" ->
          "this installation option is set by install.sh on the host, never by a profile";
      case "option_unknown" -> "unknown option";
      case "value_not_allowed" -> "this option takes no value";
      case "value_required" -> "this option needs a value";
      default -> "invalid option";
    };
  }

  /** The problem code of an invalid value of {@code name}. */
  private static String code(String name) {
    return name.substring(2).replace('-', '_') + "_invalid";
  }

  /** Checks the value of one option (the rules of install.sh). */
  static void check(Option o) {
    String v = o.value();
    switch (o.name()) {
      case "--env" -> HostAgentConfigRenderer.env(v);
      case "--top-processes" -> topProcesses(v);
      case "--process" -> HostAgentConfigRenderer.process(v);
      case "--nginx-status-url" -> HostAgentConfigRenderer.nginxLabel(v);
      case "--log" -> HostAgentConfigRenderer.logFile(v);
      case "--nginx-access-log" -> HostAgentConfigRenderer.logPath("nginx_access_log", v);
      case "--nginx-error-log" -> HostAgentConfigRenderer.logPath("nginx_error_log", v);
      case "--journald" -> journaldUnits(v);
      case "--http-check" -> HostAgentConfigRenderer.httpCheck(v);
      case "--custom-metrics-statsd" -> HostAgentConfigRenderer.statsdPort(v);
      default -> {
        // --custom-metrics-otlp: no value
      }
    }
  }

  /** {@code --top-processes <0..50>}. */
  static int topProcesses(@Nullable String v) {
    return HostAgentConfigRenderer.topProcesses(v);
  }

  /** The units of {@code --journald=a,b} (null or empty: every unit). */
  static List<String> journaldUnits(@Nullable String v) {
    if (v == null) {
      return List.of();
    }
    if (v.isEmpty() || v.startsWith(",") || v.endsWith(",") || v.contains(",,")) {
      throw new InvalidOptionException(
          "journald", "a unit name is 1 to 128 letters, digits, '_', '.', '@', ':' or '-'");
    }
    List<String> units = List.of(v.split(",", -1));
    Set<String> seen = new LinkedHashSet<>();
    for (String u : units) {
      if (!seen.add(HostAgentConfigRenderer.journaldUnit(u))) {
        throw new InvalidOptionException("journald", "a unit is given twice");
      }
    }
    if (units.size() > HostAgentConfigRenderer.MAX_JOURNALD_UNITS) {
      throw new InvalidOptionException(
          "journald", "at most " + HostAgentConfigRenderer.MAX_JOURNALD_UNITS + " journal units");
    }
    return units;
  }

  /** Repetitions, counts and duplicates across the options. */
  private static List<Problem> crossChecks(List<Option> options) {
    List<Problem> problems = new ArrayList<>();
    Map<String, Integer> counts = new LinkedHashMap<>();
    Set<String> processNames = new LinkedHashSet<>();
    Set<String> nginxLabels = new LinkedHashSet<>();
    Set<String> paths = new LinkedHashSet<>();
    Set<String> checkNames = new LinkedHashSet<>();
    for (Option o : options) {
      int n = counts.merge(o.name(), 1, Integer::sum);
      String name = o.name();
      if (SINGLE.contains(name) && n == 2) {
        problems.add(new Problem(o.line(), name, "option_repeated", "this option is given once"));
      }
      switch (name) {
        case "--process" -> {
          if (n == HostAgentConfigRenderer.MAX_PROCESSES + 1) {
            problems.add(new Problem(o.line(), name, "too_many", "at most 50 watched processes"));
          }
          if (!processNames.add(HostAgentConfigRenderer.process(o.value()).name())) {
            problems.add(new Problem(o.line(), name, "duplicate", "a process name is given twice"));
          }
        }
        case "--nginx-status-url" -> {
          if (n == HostAgentConfigRenderer.MAX_NGINX + 1) {
            problems.add(new Problem(o.line(), name, "too_many", "at most 8 nginx status URLs"));
          }
          if (!nginxLabels.add(HostAgentConfigRenderer.nginxLabel(o.value()))) {
            problems.add(
                new Problem(
                    o.line(),
                    name,
                    "duplicate",
                    "two nginx status URLs have the same host and port"));
          }
        }
        case "--log" -> {
          if (n == HostAgentConfigRenderer.MAX_LOGS + 1) {
            problems.add(new Problem(o.line(), name, "too_many", "at most 20 log options"));
          }
          if (!paths.add(HostAgentConfigRenderer.logFile(o.value()).glob())) {
            problems.add(new Problem(o.line(), name, "duplicate", "a log path is given twice"));
          }
        }
        case "--nginx-access-log", "--nginx-error-log" -> {
          if (n == HostAgentConfigRenderer.MAX_NGINX_LOGS + 1) {
            problems.add(
                new Problem(
                    o.line(), name, "too_many", "at most 8 nginx access and error log paths each"));
          }
          if (!paths.add(o.value())) {
            problems.add(new Problem(o.line(), name, "duplicate", "a log path is given twice"));
          }
        }
        case "--http-check" -> {
          if (n == MAX_HTTP_CHECKS + 1) {
            problems.add(new Problem(o.line(), name, "too_many", "at most 20 HTTP checks"));
          }
          if (!checkNames.add(HostAgentConfigRenderer.httpCheck(o.value()).name())) {
            problems.add(
                new Problem(o.line(), name, "duplicate", "an HTTP check name is given twice"));
          }
        }
        default -> {
          // single options: counted above
        }
      }
    }
    return problems;
  }

  /** The normalised text of valid options. */
  static String normalized(List<Option> options) {
    StringBuilder out = new StringBuilder();
    for (String name : ORDER) {
      for (Option o : options) {
        String line = o.name().equals(name) ? o.text() : "";
        if (!line.isEmpty()) {
          out.append(line).append('\n');
        }
      }
    }
    return out.toString();
  }

  /** The collection choices of valid options. */
  static Collection collection(List<Option> options) {
    String env = null;
    int top = 0;
    List<WatchedProcess> processes = new ArrayList<>();
    List<String> nginx = new ArrayList<>();
    List<LogFile> files = new ArrayList<>();
    List<String> access = new ArrayList<>();
    List<String> error = new ArrayList<>();
    boolean journald = false;
    List<String> units = new ArrayList<>();
    List<HttpCheck> checks = new ArrayList<>();
    boolean otlp = false;
    Integer statsd = null;
    for (String name : ORDER) {
      for (Option o : options) {
        if (!o.name().equals(name)) {
          continue;
        }
        String v = o.value();
        switch (name) {
          case "--env" -> env = v;
          case "--top-processes" -> top = topProcesses(v);
          case "--process" -> processes.add(HostAgentConfigRenderer.process(v));
          case "--nginx-status-url" -> nginx.add(v);
          case "--log" -> files.add(HostAgentConfigRenderer.logFile(v));
          case "--nginx-access-log" -> access.add(v);
          case "--nginx-error-log" -> error.add(v);
          case "--journald" -> {
            journald = true;
            units.addAll(journaldUnits(v));
          }
          case "--http-check" -> checks.add(HostAgentConfigRenderer.httpCheck(v));
          case "--custom-metrics-otlp" -> otlp = true;
          case "--custom-metrics-statsd" -> statsd = HostAgentConfigRenderer.statsdPort(v);
          default -> {
            // not a remote option
          }
        }
      }
    }
    return new Collection(
        env,
        top,
        processes,
        nginx,
        new HostAgentConfigRenderer.Logs(files, access, error, journald, units),
        checks,
        otlp,
        statsd);
  }

  /**
   * The log sources the options configure (the log sources status, C-343 (5)): {@code --log} globs
   * with their source, nginx access and error logs, and the journal.
   */
  public static List<ConfiguredSource> sources(Collection c) {
    List<ConfiguredSource> out = new ArrayList<>();
    for (LogFile f : c.logs().files()) {
      out.add(new ConfiguredSource(f.source(), f.glob(), "log"));
    }
    for (String p : c.logs().nginxAccess()) {
      out.add(new ConfiguredSource("nginx", p, "nginx_access_log"));
    }
    for (String p : c.logs().nginxError()) {
      out.add(new ConfiguredSource("nginx_error", p, "nginx_error_log"));
    }
    if (c.logs().journald()) {
      out.add(
          new ConfiguredSource(
              "journald",
              c.logs().journaldUnits().isEmpty()
                  ? null
                  : String.join(",", c.logs().journaldUnits()),
              "journald"));
    }
    return out;
  }

  /**
   * One configured log source.
   *
   * @param source the {@code source} of its lines
   * @param pattern the path glob ({@code null} for the whole journal; the units for {@code
   *     --journald=})
   * @param option the option ({@code log}, {@code nginx_access_log}, {@code nginx_error_log},
   *     {@code journald})
   */
  public record ConfiguredSource(String source, @Nullable String pattern, String option) {}
}

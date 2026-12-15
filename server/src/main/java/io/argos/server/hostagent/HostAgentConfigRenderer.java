/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Renders the host agent configuration (docs/27 section 3.3.5, ADR-0011 C-336) from {@code
 * config.yaml.tmpl}, the same file as {@code deploy/host-agent/config.yaml.tmpl} (a unit test keeps
 * the copies equal; {@code install.sh} renders it with awk by the same rules, checked against the
 * same golden files).
 *
 * <p>Template rules: a line that starts with {@code #@} is a directive and never output: {@code
 * #@IF NAME}, {@code #@IFNOT NAME} and {@code #@END} keep or drop the lines between them (they
 * nest); {@code #@EACH NAME} ({@code PROCESS}, {@code NGINX}, {@code LOG}, {@code
 * NGINX_ACCESS_LOG}, {@code NGINX_ERROR_LOG}, {@code JOURNALD_UNIT}, {@code HTTP_CHECK}) repeats
 * the lines up to its {@code #@END} once per item of that list (no directive inside).
 * {@code @NAME@} is replaced by its value (in a list the global values first, then the item's); an
 * unknown name stays as it is. Every value is checked here against a character set that cannot
 * break the YAML or OTTL quoting of the template, so the rendered file needs no escaping.
 */
public final class HostAgentConfigRenderer {

  /** The otelcol-contrib version the template and the installer are pinned to. */
  public static final String COLLECTOR_VERSION = "0.166.0";

  /** The classpath copy of {@code deploy/host-agent/config.yaml.tmpl}. */
  public static final String TEMPLATE = "/io/argos/server/hostagent/config.yaml.tmpl";

  /** Most watched processes. */
  public static final int MAX_PROCESSES = 50;

  /** Most nginx endpoints. */
  public static final int MAX_NGINX = HostAgentTracker.MAX_NGINX;

  static final Pattern SERVER = Pattern.compile("[A-Za-z0-9.\\-\\[\\]:]{1,250}:[0-9]{1,5}");
  static final Pattern ENV = Pattern.compile("[A-Za-z0-9._-]{1,32}");
  static final Pattern PATH = Pattern.compile("/[A-Za-z0-9._/-]{1,255}");
  static final Pattern HOST_NAME = Pattern.compile("[A-Za-z0-9.-]{1,253}");
  static final Pattern VERSION = Pattern.compile("[A-Za-z0-9._+-]{1,64}");
  static final Pattern PROCESS_NAME = Pattern.compile("[A-Za-z0-9._-]{1,64}");
  static final Pattern PROCESS_REGEX =
      Pattern.compile("[A-Za-z0-9._^$|()\\[\\]*+?{},\\\\-]{1,256}");
  static final Pattern NGINX_URL =
      Pattern.compile(
          "http://(127\\.0\\.0\\.1|localhost|\\[::1\\])(:[0-9]{1,5})?(/[A-Za-z0-9._~/-]*)?");

  /** Most {@code --log} options (ADR-0011 C-340; the files they match: {@value #MAX_LOG_FILES}). */
  public static final int MAX_LOGS = 20;

  /** Most files all log options may match at install time (docs/23 section 2.2). */
  public static final int MAX_LOG_FILES = 500;

  /** Most nginx access or error log paths. */
  public static final int MAX_NGINX_LOGS = 8;

  /** Most journal units. */
  public static final int MAX_JOURNALD_UNITS = 50;

  /**
   * A log file glob: an absolute path of letters, digits and {@code . _ - /} with the wildcards
   * {@code * ? [ ]} ({@code **} matches directories), whose first directory is literal.
   */
  static final Pattern LOG_GLOB =
      Pattern.compile("/[A-Za-z0-9._-]+/[A-Za-z0-9._/*?\\[\\]-]{1,240}");

  /** A log source name (the {@code source} of the lines of a {@code --log}). */
  public static final Pattern LOG_SOURCE = Pattern.compile("[a-z][a-z0-9_.-]{0,31}");

  /** A systemd unit name. */
  static final Pattern JOURNALD_UNIT = Pattern.compile("[A-Za-z0-9_@:][A-Za-z0-9_.@:-]{0,127}");

  /** Source names a {@code --log} may not take: they name the other sources (ADR-0011 C-340). */
  public static final Set<String> RESERVED_SOURCES =
      Set.of("java", "nginx", "nginx_error", "journald");

  /**
   * Directories a log glob may not start in: kernel and device trees, the agent's token and state
   * (the template also excludes them, with the shadow password files, from every file receiver).
   */
  static final List<String> FORBIDDEN_LOG_DIRS =
      List.of(
          "/proc/",
          "/sys/",
          "/dev/",
          "/run/",
          "/etc/argos-host-agent/",
          "/var/lib/argos-host-agent/");

  /** Highest {@code --top-processes} (ADR-0011 C-343 (1)). */
  public static final int MAX_TOP_PROCESSES = 50;

  /** Most {@code --http-check} options (ADR-0011 C-343 (2)). */
  public static final int MAX_HTTP_CHECKS = 20;

  /** Longest {@code --http-check} URL. */
  public static final int MAX_HTTP_CHECK_URL = 512;

  /** An HTTP check name. */
  static final Pattern HTTP_CHECK_NAME = Pattern.compile("[a-z0-9][a-z0-9_.-]{0,31}");

  /**
   * An HTTP check URL: {@code http://} or {@code https://}, a host, an optional port and path and
   * query of URL characters without spaces, quotes, {@code $}, backslashes or backticks (the
   * template quotes it in YAML; the collector would expand {@code $}).
   */
  static final Pattern HTTP_CHECK_URL =
      Pattern.compile(
          "https?://(\\[[0-9A-Fa-f:.]{2,45}\\]|[A-Za-z0-9.-]{1,253})(:[0-9]{1,5})?"
              + "([/?#][A-Za-z0-9._~:/?#\\[\\]@!&()*+,;=%-]*)?");

  /** Lowest {@code --custom-metrics-statsd} port (below 1024 needs root). */
  public static final int MIN_STATSD_PORT = 1024;

  /**
   * The port on 127.0.0.1 where the collector serves its own metrics unless {@code install.sh
   * --telemetry-port} says otherwise (lib.sh {@code HA_DEFAULT_TELEMETRY_PORT}).
   */
  public static final int DEFAULT_TELEMETRY_PORT = 8888;

  /**
   * The custom metrics OTLP ports, never a telemetry port (lib.sh {@code ha_check_telemetry_port}).
   */
  static final Set<Integer> OTLP_PORTS = Set.of(4317, 4318);

  /** The settings modes of {@code argos.settings.mode} (ADR-0011 C-342). */
  public static final Set<String> SETTINGS_MODES = Set.of("local", "remote");

  /**
   * An HTTP check ({@code --http-check <name>=<url>}, ADR-0011 C-343 (2)).
   *
   * @param name the {@code argos.check} name
   * @param url the URL the collector requests every 30 s (never exported)
   */
  public record HttpCheck(String name, String url) {}

  /**
   * A watched process.
   *
   * @param name the {@code process} label
   * @param regex the executable name regular expression (RE2)
   */
  public record WatchedProcess(String name, String regex) {}

  /**
   * A log file option ({@code --log <glob>[=<source>]}).
   *
   * @param glob the files
   * @param source the {@code source} of their lines ({@code file} by default)
   */
  public record LogFile(String glob, String source) {}

  /**
   * The log collection choices (ADR-0011 C-340).
   *
   * @param files the {@code --log} options
   * @param nginxAccess the nginx access log paths
   * @param nginxError the nginx error log paths
   * @param journald whether the system journal is read
   * @param journaldUnits the units read (empty: every unit)
   */
  public record Logs(
      List<LogFile> files,
      List<String> nginxAccess,
      List<String> nginxError,
      boolean journald,
      List<String> journaldUnits) {

    /** No log collection. */
    public static final Logs NONE = new Logs(List.of(), List.of(), List.of(), false, List.of());

    /** Copies the lists. */
    public Logs {
      files = List.copyOf(files);
      nginxAccess = List.copyOf(nginxAccess);
      nginxError = List.copyOf(nginxError);
      journaldUnits = List.copyOf(journaldUnits);
    }

    /** Whether any log is read. */
    public boolean any() {
      return !files.isEmpty() || !nginxAccess.isEmpty() || !nginxError.isEmpty() || journald;
    }
  }

  /**
   * The installation choices (the options of {@code install.sh}).
   *
   * @param server the collector address {@code host:port}
   * @param env the environment, or null
   * @param agentVersion the collector version
   * @param caFile the CA file the collector trusts, or null for the system trust store
   * @param serverName the TLS server name to check, or null for the address's host
   * @param plaintext whether the collector port is plaintext (evaluation only)
   * @param ec2 whether the EC2 resource detector runs
   * @param processes the watched processes
   * @param nginxUrls the local nginx stub_status URLs
   * @param logs the log collection choices
   * @param extras the collection features of ADR-0011 C-343 and the settings markers
   * @param telemetryPort the port of the collector's own metrics on 127.0.0.1 ({@code install.sh
   *     --telemetry-port}, an installation option written to the local policy; never a remote
   *     setting)
   */
  public record Options(
      String server,
      @Nullable String env,
      String agentVersion,
      @Nullable String caFile,
      @Nullable String serverName,
      boolean plaintext,
      boolean ec2,
      List<WatchedProcess> processes,
      List<String> nginxUrls,
      Logs logs,
      Extras extras,
      int telemetryPort) {

    /** Copies the lists. */
    public Options {
      processes = List.copyOf(processes);
      nginxUrls = List.copyOf(nginxUrls);
      logs = logs == null ? Logs.NONE : logs;
      extras = extras == null ? Extras.NONE : extras;
    }

    /** Options with the default telemetry port 8888. */
    public Options(
        String server,
        @Nullable String env,
        String agentVersion,
        @Nullable String caFile,
        @Nullable String serverName,
        boolean plaintext,
        boolean ec2,
        List<WatchedProcess> processes,
        List<String> nginxUrls,
        Logs logs,
        Extras extras) {
      this(
          server,
          env,
          agentVersion,
          caFile,
          serverName,
          plaintext,
          ec2,
          processes,
          nginxUrls,
          logs,
          extras,
          DEFAULT_TELEMETRY_PORT);
    }

    /** These options with {@code port} as the telemetry port. */
    public Options withTelemetryPort(int port) {
      return new Options(
          server,
          env,
          agentVersion,
          caFile,
          serverName,
          plaintext,
          ec2,
          processes,
          nginxUrls,
          logs,
          extras,
          port);
    }

    /** Options without the collection features of ADR-0011 C-343 (local mode, version 0). */
    public Options(
        String server,
        @Nullable String env,
        String agentVersion,
        @Nullable String caFile,
        @Nullable String serverName,
        boolean plaintext,
        boolean ec2,
        List<WatchedProcess> processes,
        List<String> nginxUrls,
        Logs logs) {
      this(
          server,
          env,
          agentVersion,
          caFile,
          serverName,
          plaintext,
          ec2,
          processes,
          nginxUrls,
          logs,
          Extras.NONE);
    }

    /** Options without log collection. */
    public Options(
        String server,
        @Nullable String env,
        String agentVersion,
        @Nullable String caFile,
        @Nullable String serverName,
        boolean plaintext,
        boolean ec2,
        List<WatchedProcess> processes,
        List<String> nginxUrls) {
      this(
          server,
          env,
          agentVersion,
          caFile,
          serverName,
          plaintext,
          ec2,
          processes,
          nginxUrls,
          Logs.NONE);
    }
  }

  /**
   * The collection features that the settings of ADR-0011 C-342 and C-343 add, and the settings
   * markers of every exported resource.
   *
   * @param topProcesses the top processes reported (0: off; the server keeps the top n by CPU and
   *     by memory)
   * @param httpChecks the HTTP checks
   * @param customOtlp whether the local OTLP intake for custom metrics (127.0.0.1:4317 and 4318) is
   *     on
   * @param customStatsdPort the local DogStatsD port (127.0.0.1, UDP), or null
   * @param settingsVersion the applied settings version ({@code argos.settings.version}; 0 in local
   *     mode)
   * @param settingsMode {@code local} or {@code remote} ({@code argos.settings.mode})
   */
  public record Extras(
      int topProcesses,
      List<HttpCheck> httpChecks,
      boolean customOtlp,
      @Nullable Integer customStatsdPort,
      int settingsVersion,
      String settingsMode) {

    /** None of the features, local mode. */
    public static final Extras NONE = new Extras(0, List.of(), false, null, 0, "local");

    /** Copies the list. */
    public Extras {
      httpChecks = List.copyOf(httpChecks);
      settingsMode = settingsMode == null ? "local" : settingsMode;
    }
  }

  /** A value that cannot be rendered (the message names the option, never echoes the value). */
  public static final class InvalidOptionException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;
    private final String option;

    public InvalidOptionException(String option, String message) {
      super(message);
      this.option = option;
    }

    /** The option name. */
    public String option() {
      return option;
    }
  }

  private final String template;

  /** A renderer of the classpath template. */
  public HostAgentConfigRenderer() {
    this(load());
  }

  /** A renderer of {@code template} (tests). */
  public HostAgentConfigRenderer(String template) {
    this.template = template;
  }

  /** The template text. */
  public String template() {
    return template;
  }

  /**
   * Parses one {@code --process} value: {@code name} (the executable name exactly) or {@code
   * name=regex}.
   */
  public static WatchedProcess process(String spec) {
    String s = spec == null ? "" : spec.strip();
    int eq = s.indexOf('=');
    String name = eq < 0 ? s : s.substring(0, eq);
    String regex = eq < 0 ? "^" + name.replace(".", "\\.") + "$" : s.substring(eq + 1);
    if (!PROCESS_NAME.matcher(name).matches()) {
      throw new InvalidOptionException(
          "process", "a process name is 1 to 64 letters, digits, '.', '_' or '-'");
    }
    if (!PROCESS_REGEX.matcher(regex).matches() || regex.contains("$$") || regex.contains("${")) {
      throw new InvalidOptionException(
          "process",
          "a process regular expression is 1 to 256 characters of letters, digits and"
              + " . _ ^ $ | ( ) [ ] * + ? { } , \\ - (no $$ or ${, which the collector expands)");
    }
    return new WatchedProcess(name, regex);
  }

  /** The {@code nginx} label of a stub_status URL: its {@code host:port} (port 80 by default). */
  public static String nginxLabel(String url) {
    if (url == null || !NGINX_URL.matcher(url).matches()) {
      throw new InvalidOptionException(
          "nginx_status_url",
          "an nginx status URL is http://127.0.0.1, http://localhost or http://[::1] with an"
              + " optional port and path");
    }
    URI uri = URI.create(url);
    int port = uri.getPort() < 0 ? 80 : uri.getPort();
    return uri.getHost().toLowerCase(Locale.ROOT) + ":" + port;
  }

  /**
   * Parses one {@code --log} value: {@code <glob>} (source {@code file}) or {@code
   * <glob>=<source>}.
   */
  public static LogFile logFile(String spec) {
    String s = spec == null ? "" : spec.strip();
    int eq = s.lastIndexOf('=');
    String glob = eq < 0 ? s : s.substring(0, eq);
    String source = eq < 0 ? "file" : s.substring(eq + 1);
    logGlob("log", glob);
    if (!LOG_SOURCE.matcher(source).matches()) {
      throw new InvalidOptionException(
          "log",
          "a log source is 1 to 32 lower-case letters, digits, '_', '.' or '-', starting with a"
              + " letter");
    }
    if (RESERVED_SOURCES.contains(source)) {
      throw new InvalidOptionException(
          "log",
          "the log sources java, nginx, nginx_error and journald are reserved (use"
              + " --nginx-access-log, --nginx-error-log or --journald)");
    }
    return new LogFile(glob, source);
  }

  /** Checks a log file glob of option {@code option}. */
  static String logGlob(String option, String glob) {
    if (glob == null
        || glob.length() > 255
        || !LOG_GLOB.matcher(glob).matches()
        || glob.contains("//")
        || glob.contains("/../")
        || glob.endsWith("/..")
        || glob.endsWith("/")) {
      throw new InvalidOptionException(
          option,
          "a log path is an absolute path of letters, digits, '.', '_', '-' and '/' with the"
              + " wildcards * ? [ ] (** for directories), its first directory without wildcards");
    }
    for (String dir : FORBIDDEN_LOG_DIRS) {
      if (glob.startsWith(dir)) {
        throw new InvalidOptionException(
            option,
            "a log path may not be under /proc, /sys, /dev, /run or the host agent's own"
                + " directories");
      }
    }
    return glob;
  }

  /** Checks an nginx access or error log path of option {@code option} (a log path rule). */
  public static String logPath(String option, @Nullable String path) {
    return logGlob(option, path);
  }

  /** Checks an environment ({@code --env}). */
  public static String env(@Nullable String env) {
    if (env == null || !ENV.matcher(env).matches()) {
      throw new InvalidOptionException(
          "env", "an environment is 1 to 32 letters, digits, '.', '_' or '-'");
    }
    return env;
  }

  /** Parses {@code --top-processes <0..50>} (ADR-0011 C-343 (1); 0 is off). */
  public static int topProcesses(@Nullable String value) {
    if (value == null
        || !value.matches("[0-9]{1,2}")
        || Integer.parseInt(value) > MAX_TOP_PROCESSES) {
      throw new InvalidOptionException(
          "top_processes", "the top processes are a whole number from 0 (off) to 50");
    }
    return Integer.parseInt(value);
  }

  /**
   * Parses {@code --http-check <name>=<url>} (ADR-0011 C-343 (2)): the name is 1 to 32 lower-case
   * letters, digits, '_', '.' or '-' (first a letter or digit); the URL is http:// or https://, at
   * most {@value #MAX_HTTP_CHECK_URL} characters, without user information, spaces, quotes or
   * {@code $}.
   */
  public static HttpCheck httpCheck(@Nullable String spec) {
    String s = spec == null ? "" : spec;
    int eq = s.indexOf('=');
    String name = eq < 0 ? "" : s.substring(0, eq);
    String url = eq < 0 ? "" : s.substring(eq + 1);
    if (!HTTP_CHECK_NAME.matcher(name).matches()) {
      throw new InvalidOptionException(
          "http_check",
          "an HTTP check is <name>=<url>; the name is 1 to 32 lower-case letters, digits, '_', '.'"
              + " or '-', starting with a letter or digit");
    }
    if (url.length() > MAX_HTTP_CHECK_URL || !HTTP_CHECK_URL.matcher(url).matches()) {
      throw new InvalidOptionException(
          "http_check",
          "an HTTP check URL is http:// or https:// with a host, at most 512 characters, without"
              + " user information, spaces, quotes or $");
    }
    int port = portOf(url);
    if (port == 0 || port > 65535) {
      throw new InvalidOptionException("http_check", "an HTTP check URL port is 1 to 65535");
    }
    return new HttpCheck(name, url);
  }

  /** The explicit port of an HTTP check URL, -1 without one. */
  private static int portOf(String url) {
    String rest = url.substring(url.indexOf("://") + 3);
    int end = 0;
    while (end < rest.length() && "/?#".indexOf(rest.charAt(end)) < 0) {
      end++;
    }
    String authority = rest.substring(0, end);
    int colon = authority.lastIndexOf(':');
    if (colon < 0 || authority.endsWith("]")) {
      return -1;
    }
    String digits = authority.substring(colon + 1);
    return digits.isEmpty() ? 0 : Integer.parseInt(digits);
  }

  /** Parses {@code --custom-metrics-statsd <port>} (1024 to 65535, ADR-0011 C-343 (3)). */
  public static int statsdPort(@Nullable String value) {
    if (value == null
        || !value.matches("[0-9]{4,5}")
        || Integer.parseInt(value) < MIN_STATSD_PORT
        || Integer.parseInt(value) > 65535) {
      throw new InvalidOptionException(
          "custom_metrics_statsd", "the DogStatsD port is a number from 1024 to 65535");
    }
    return Integer.parseInt(value);
  }

  /**
   * Parses {@code --telemetry-port <port>} like lib.sh {@code ha_check_telemetry_port}: 4 or 5
   * digits (leading zeros allowed), 1024 to 65535, not 4317 or 4318 (the custom metrics OTLP
   * ports).
   */
  public static int telemetryPort(@Nullable String value) {
    if (value == null
        || !value.matches("[0-9]{4,5}")
        || Integer.parseInt(value) < 1024
        || Integer.parseInt(value) > 65535
        || OTLP_PORTS.contains(Integer.parseInt(value))) {
      throw new InvalidOptionException(
          "telemetry_port",
          "the telemetry port is a TCP port from 1024 to 65535, not 4317 or 4318 (the custom"
              + " metrics ports)");
    }
    return Integer.parseInt(value);
  }

  /** Checks a systemd unit name of {@code --journald}. */
  public static String journaldUnit(String unit) {
    if (unit == null || !JOURNALD_UNIT.matcher(unit).matches()) {
      throw new InvalidOptionException(
          "journald", "a unit name is 1 to 128 letters, digits, '_', '.', '@', ':' or '-'");
    }
    return unit;
  }

  /** Checks the log collection choices. */
  static void validate(Logs logs) {
    if (logs.files().size() > MAX_LOGS) {
      throw new InvalidOptionException("log", "at most " + MAX_LOGS + " log options");
    }
    Set<String> globs = new LinkedHashSet<>();
    for (LogFile f : logs.files()) {
      logFile(f.glob() + "=" + f.source());
      if (!globs.add(f.glob())) {
        throw new InvalidOptionException("log", "a log path is given twice");
      }
    }
    if (logs.nginxAccess().size() > MAX_NGINX_LOGS || logs.nginxError().size() > MAX_NGINX_LOGS) {
      throw new InvalidOptionException(
          "nginx_log", "at most " + MAX_NGINX_LOGS + " nginx access and error log paths each");
    }
    for (String p : logs.nginxAccess()) {
      if (!globs.add(logGlob("nginx_access_log", p))) {
        throw new InvalidOptionException("nginx_access_log", "a log path is given twice");
      }
    }
    for (String p : logs.nginxError()) {
      if (!globs.add(logGlob("nginx_error_log", p))) {
        throw new InvalidOptionException("nginx_error_log", "a log path is given twice");
      }
    }
    if (logs.journaldUnits().size() > MAX_JOURNALD_UNITS) {
      throw new InvalidOptionException(
          "journald", "at most " + MAX_JOURNALD_UNITS + " journal units");
    }
    if (!logs.journald() && !logs.journaldUnits().isEmpty()) {
      throw new InvalidOptionException("journald", "journal units without journal collection");
    }
    Set<String> units = new LinkedHashSet<>();
    for (String u : logs.journaldUnits()) {
      if (!units.add(journaldUnit(u))) {
        throw new InvalidOptionException("journald", "a unit is given twice");
      }
    }
  }

  /** Checks the options. */
  public static void validate(Options o) {
    if (o.server() == null || !SERVER.matcher(o.server()).matches()) {
      throw new InvalidOptionException("server", "the server is host:port");
    }
    if (o.env() != null && !ENV.matcher(o.env()).matches()) {
      throw new InvalidOptionException(
          "env", "an environment is 1 to 32 letters, digits, '.', '_' or '-'");
    }
    if (o.agentVersion() == null || !VERSION.matcher(o.agentVersion()).matches()) {
      throw new InvalidOptionException("agent_version", "the collector version is invalid");
    }
    if (o.caFile() != null && !PATH.matcher(o.caFile()).matches()) {
      throw new InvalidOptionException(
          "ca_file", "the CA file is an absolute path of letters, digits, '.', '_', '/' or '-'");
    }
    if (o.serverName() != null && !HOST_NAME.matcher(o.serverName()).matches()) {
      throw new InvalidOptionException("server_name", "the TLS server name is a host name");
    }
    if (o.processes().size() > MAX_PROCESSES) {
      throw new InvalidOptionException("process", "at most 50 watched processes");
    }
    Set<String> names = new LinkedHashSet<>();
    for (WatchedProcess p : o.processes()) {
      process(p.name() + "=" + p.regex());
      if (!names.add(p.name())) {
        throw new InvalidOptionException("process", "a process name is given twice");
      }
    }
    if (o.nginxUrls().size() > MAX_NGINX) {
      throw new InvalidOptionException("nginx_status_url", "at most 8 nginx status URLs");
    }
    Set<String> labels = new LinkedHashSet<>();
    for (String url : o.nginxUrls()) {
      if (!labels.add(nginxLabel(url))) {
        throw new InvalidOptionException(
            "nginx_status_url", "two nginx status URLs have the same host and port");
      }
    }
    validate(o.logs());
    validate(o.extras());
    telemetryPort(Integer.toString(o.telemetryPort()));
  }

  /** Checks the collection features of ADR-0011 C-343 and the settings markers. */
  static void validate(Extras e) {
    topProcesses(Integer.toString(e.topProcesses()));
    if (e.httpChecks().size() > MAX_HTTP_CHECKS) {
      throw new InvalidOptionException("http_check", "at most " + MAX_HTTP_CHECKS + " HTTP checks");
    }
    Set<String> names = new LinkedHashSet<>();
    for (HttpCheck c : e.httpChecks()) {
      httpCheck(c.name() + "=" + c.url());
      if (!names.add(c.name())) {
        throw new InvalidOptionException("http_check", "an HTTP check name is given twice");
      }
    }
    if (e.customStatsdPort() != null) {
      statsdPort(Integer.toString(e.customStatsdPort()));
    }
    if (e.settingsVersion() < 0) {
      throw new InvalidOptionException("settings_version", "the settings version is 0 or more");
    }
    if (!SETTINGS_MODES.contains(e.settingsMode())) {
      throw new InvalidOptionException("settings_mode", "the settings mode is local or remote");
    }
  }

  /** The configuration file of {@code options}. */
  public String render(Options options) {
    validate(options);
    Map<String, String> globals = new LinkedHashMap<>();
    globals.put("SERVER", options.server());
    globals.put("ENV", nz(options.env()));
    globals.put("AGENT_VERSION", options.agentVersion());
    globals.put("CA_FILE", nz(options.caFile()));
    globals.put("SERVER_NAME", nz(options.serverName()));
    globals.put("PLAINTEXT", options.plaintext() ? "1" : "");
    globals.put("EC2", options.ec2() ? "1" : "");
    globals.put("DETECTORS", options.ec2() ? "system, ec2" : "system");
    List<String> names = new ArrayList<>();
    List<Map<String, String>> processes = new ArrayList<>();
    for (WatchedProcess p : options.processes()) {
      names.add(p.name());
      Map<String, String> item = new LinkedHashMap<>();
      item.put("P_NAME", p.name());
      item.put("P_REGEX", p.regex());
      item.put("P_OTTL", p.regex().replace("\\", "\\\\"));
      processes.add(item);
    }
    globals.put("PROCESS", processes.isEmpty() ? "" : "1");
    globals.put("PROCESS_WATCH", String.join(",", names));
    List<String> labels = new ArrayList<>();
    List<Map<String, String>> nginx = new ArrayList<>();
    int id = 1;
    for (String url : options.nginxUrls()) {
      Map<String, String> item = new LinkedHashMap<>();
      item.put("N_ID", Integer.toString(id++));
      item.put("N_URL", url);
      item.put("N_LABEL", nginxLabel(url));
      labels.add(nginxLabel(url));
      nginx.add(item);
    }
    globals.put("NGINX", nginx.isEmpty() ? "" : "1");
    globals.put("NGINX_WATCH", String.join(",", labels));
    Logs logs = options.logs();
    List<Map<String, String>> files = new ArrayList<>();
    int logId = 1;
    for (LogFile f : logs.files()) {
      files.add(
          Map.of("L_ID", Integer.toString(logId++), "L_GLOB", f.glob(), "L_SOURCE", f.source()));
    }
    List<Map<String, String>> access = new ArrayList<>();
    for (String p : logs.nginxAccess()) {
      access.add(Map.of("A_PATH", p));
    }
    List<Map<String, String>> error = new ArrayList<>();
    for (String p : logs.nginxError()) {
      error.add(Map.of("E_PATH", p));
    }
    List<Map<String, String>> units = new ArrayList<>();
    for (String u : logs.journaldUnits()) {
      units.add(Map.of("U_NAME", u));
    }
    boolean fileLogs = !files.isEmpty() || !access.isEmpty() || !error.isEmpty();
    globals.put("LOGS", logs.any() ? "1" : "");
    globals.put("FILE_LOGS", fileLogs ? "1" : "");
    globals.put("NGINX_ACCESS_LOG", access.isEmpty() ? "" : "1");
    globals.put("NGINX_ERROR_LOG", error.isEmpty() ? "" : "1");
    globals.put("JOURNALD", logs.journald() ? "1" : "");
    globals.put("JOURNALD_UNITS", units.isEmpty() ? "" : "1");
    Extras extras = options.extras();
    globals.put("SETTINGS_VERSION", Integer.toString(extras.settingsVersion()));
    globals.put("SETTINGS_MODE", extras.settingsMode());
    globals.put("REMOTE", "remote".equals(extras.settingsMode()) ? "1" : "");
    globals.put("TOP", extras.topProcesses() > 0 ? "1" : "");
    globals.put("TOP_PROCESSES", Integer.toString(extras.topProcesses()));
    List<Map<String, String>> checks = new ArrayList<>();
    int checkId = 1;
    for (HttpCheck c : extras.httpChecks()) {
      checks.add(Map.of("H_ID", Integer.toString(checkId++), "H_NAME", c.name(), "H_URL", c.url()));
    }
    globals.put("HTTP_CHECK", checks.isEmpty() ? "" : "1");
    boolean statsd = extras.customStatsdPort() != null;
    globals.put("CUSTOM", extras.customOtlp() || statsd ? "1" : "");
    globals.put("CUSTOM_OTLP", extras.customOtlp() ? "1" : "");
    globals.put("CUSTOM_STATSD", statsd ? "1" : "");
    globals.put("STATSD_PORT", statsd ? Integer.toString(extras.customStatsdPort()) : "");
    // Always set, like lib.sh (the policy's port, 8888 by default): the #@IF TELEMETRY_PORT
    // branch, which renders 8888 exactly as the #@IFNOT one does.
    globals.put("TELEMETRY_PORT", Integer.toString(options.telemetryPort()));
    return render(
        template,
        globals,
        Map.of(
            "PROCESS",
            processes,
            "NGINX",
            nginx,
            "LOG",
            files,
            "NGINX_ACCESS_LOG",
            access,
            "NGINX_ERROR_LOG",
            error,
            "JOURNALD_UNIT",
            units,
            "HTTP_CHECK",
            checks));
  }

  /** The template rules (see the class comment). */
  static String render(
      String template, Map<String, String> globals, Map<String, List<Map<String, String>>> lists) {
    StringBuilder out = new StringBuilder();
    Deque<Boolean> active = new ArrayDeque<>();
    active.push(Boolean.TRUE);
    String each = null;
    List<String> buffer = new ArrayList<>();
    for (String line : template.split("\n", -1)) {
      String l = line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
      if (l.startsWith("#@")) {
        String d = l.substring(2).strip();
        boolean on = active.peek();
        if (d.startsWith("IFNOT ")) {
          active.push(on && globals.getOrDefault(d.substring(6).strip(), "").isEmpty());
        } else if (d.startsWith("IF ")) {
          active.push(on && !globals.getOrDefault(d.substring(3).strip(), "").isEmpty());
        } else if (d.startsWith("EACH ")) {
          each = d.substring(5).strip();
          buffer.clear();
          active.push(on);
        } else if (d.equals("END")) {
          boolean was = active.pop();
          if (each != null) {
            if (was) {
              // The global values first, then the item's: an item value (a URL, a unit name) is
              // never read as a placeholder (the template's rule, install.sh does the same).
              for (Map<String, String> item : lists.getOrDefault(each, List.of())) {
                for (String b : buffer) {
                  out.append(substitute(substitute(b, globals), item)).append('\n');
                }
              }
            }
            each = null;
          }
        }
        continue;
      }
      if (each != null) {
        buffer.add(l);
        continue;
      }
      if (active.peek()) {
        out.append(substitute(l, globals)).append('\n');
      }
    }
    String text = out.toString();
    while (text.endsWith("\n\n")) {
      text = text.substring(0, text.length() - 1);
    }
    return text;
  }

  private static String substitute(String line, Map<String, String> values) {
    String s = line;
    for (Map.Entry<String, String> e : values.entrySet()) {
      s = s.replace("@" + e.getKey() + "@", e.getValue());
    }
    return s;
  }

  private static String nz(@Nullable String s) {
    return s == null ? "" : s;
  }

  private static String load() {
    try (InputStream in = HostAgentConfigRenderer.class.getResourceAsStream(TEMPLATE)) {
      if (in == null) {
        throw new IllegalStateException("The host agent configuration template is missing");
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}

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
 * nest); {@code #@EACH PROCESS} or {@code #@EACH NGINX} repeats the lines up to its {@code #@END}
 * once per watched process or nginx endpoint (no directive inside). {@code @NAME@} is replaced by
 * its value; an unknown name stays as it is. Every value is checked here against a character set
 * that cannot break the YAML or OTTL quoting of the template, so the rendered file needs no
 * escaping.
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

  /**
   * A watched process.
   *
   * @param name the {@code process} label
   * @param regex the executable name regular expression (RE2)
   */
  public record WatchedProcess(String name, String regex) {}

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
      List<String> nginxUrls) {

    /** Copies the lists. */
    public Options {
      processes = List.copyOf(processes);
      nginxUrls = List.copyOf(nginxUrls);
    }
  }

  /** A value that cannot be rendered (the message names the option, never echoes the value). */
  public static final class InvalidOptionException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;
    private final String option;

    InvalidOptionException(String option, String message) {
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
    return render(template, globals, Map.of("PROCESS", processes, "NGINX", nginx));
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
              for (Map<String, String> item : lists.getOrDefault(each, List.of())) {
                for (String b : buffer) {
                  out.append(substitute(substitute(b, item), globals)).append('\n');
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

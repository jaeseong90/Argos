/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.hostagent.HostAgentConfigRenderer.InvalidOptionException;
import io.argos.server.hostagent.HostAgentConfigRenderer.LogFile;
import io.argos.server.hostagent.HostAgentConfigRenderer.Logs;
import io.argos.server.hostagent.HostAgentConfigRenderer.Options;
import io.argos.server.hostagent.HostAgentConfigRenderer.WatchedProcess;
import io.argos.server.hostagent.otlp.HostMetricsConverter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The host agent configuration renderer (ADR-0011 C-336, docs/27 section 3.3.5): the classpath
 * template is {@code deploy/host-agent/config.yaml.tmpl}, the output for each case of {@code
 * deploy/host-agent/test/cases.tsv} equals the golden file that {@code install.sh --print-config}
 * also produces, the template rules, and option validation.
 */
class HostAgentConfigRendererTest {

  private static Path repositoryRoot() {
    String p = System.getProperty("argos.repositoryRoot");
    return (p != null ? Path.of(p) : Path.of("..")).toAbsolutePath().normalize();
  }

  private static Path hostAgentDir() {
    return repositoryRoot().resolve("deploy/host-agent");
  }

  private static Options options(String args) {
    String server = null;
    String env = null;
    String ca = null;
    String serverName = null;
    boolean plaintext = false;
    boolean ec2 = false;
    List<WatchedProcess> processes = new ArrayList<>();
    List<String> nginx = new ArrayList<>();
    List<LogFile> files = new ArrayList<>();
    List<String> access = new ArrayList<>();
    List<String> error = new ArrayList<>();
    boolean journald = false;
    List<String> units = new ArrayList<>();
    int top = 0;
    List<HostAgentConfigRenderer.HttpCheck> checks = new ArrayList<>();
    boolean otlp = false;
    Integer statsd = null;
    int telemetry = HostAgentConfigRenderer.DEFAULT_TELEMETRY_PORT;
    String[] a = args.split(" ", -1);
    for (int i = 0; i < a.length; i++) {
      switch (a[i]) {
        case "--server" -> server = a[++i];
        case "--env" -> env = a[++i];
        case "--ca-file" -> {
          i++;
          ca = "/etc/argos-host-agent/ca.pem";
        }
        case "--server-name" -> serverName = a[++i];
        case "--plaintext" -> plaintext = true;
        case "--ec2" -> ec2 = a[++i].equals("on");
        case "--process" -> processes.add(HostAgentConfigRenderer.process(a[++i]));
        case "--nginx-status-url" -> nginx.add(a[++i]);
        case "--log" -> files.add(HostAgentConfigRenderer.logFile(a[++i]));
        case "--nginx-access-log" -> access.add(a[++i]);
        case "--nginx-error-log" -> error.add(a[++i]);
        case "--journald" -> journald = true;
        case "--top-processes" -> top = HostAgentConfigRenderer.topProcesses(a[++i]);
        case "--http-check" -> checks.add(HostAgentConfigRenderer.httpCheck(a[++i]));
        case "--custom-metrics-otlp" -> otlp = true;
        case "--custom-metrics-statsd" -> statsd = HostAgentConfigRenderer.statsdPort(a[++i]);
        case "--telemetry-port" -> telemetry = HostAgentConfigRenderer.telemetryPort(a[++i]);
        default -> {
          if (!a[i].startsWith("--journald=")) {
            throw new IllegalArgumentException("unknown option in cases.tsv: " + a[i]);
          }
          journald = true;
          units.addAll(List.of(a[i].substring("--journald=".length()).split(",", -1)));
        }
      }
    }
    return new Options(
        server,
        env,
        HostAgentConfigRenderer.COLLECTOR_VERSION,
        ca,
        serverName,
        plaintext,
        ec2,
        processes,
        nginx,
        new Logs(files, access, error, journald, units),
        new HostAgentConfigRenderer.Extras(top, checks, otlp, statsd, 0, "local"),
        telemetry);
  }

  @Test
  @DisplayName(
      "T-SV-676a: the classpath template is deploy/host-agent/config.yaml.tmpl, byte for byte")
  void templateCopy() throws IOException {
    String deploy =
        Files.readString(hostAgentDir().resolve("config.yaml.tmpl"), StandardCharsets.UTF_8);
    assertThat(new HostAgentConfigRenderer().template()).isEqualTo(deploy);
  }

  @Test
  @DisplayName(
      "T-SV-676b: every case of cases.tsv renders to its golden file (the same files as"
          + " install.sh --print-config)")
  void golden() throws IOException {
    HostAgentConfigRenderer renderer = new HostAgentConfigRenderer();
    int cases = 0;
    for (String line :
        Files.readAllLines(hostAgentDir().resolve("test/cases.tsv"), StandardCharsets.UTF_8)) {
      if (line.isBlank() || line.startsWith("#")) {
        continue;
      }
      int tab = line.indexOf('\t');
      String name = line.substring(0, tab);
      String expected =
          Files.readString(
              hostAgentDir().resolve("test/golden/" + name + ".yaml"), StandardCharsets.UTF_8);
      assertThat(renderer.render(options(line.substring(tab + 1))))
          .as("golden/" + name + ".yaml")
          .isEqualTo(expected.replace("\r\n", "\n"));
      cases++;
    }
    assertThat(cases).isGreaterThanOrEqualTo(5);
  }

  @Test
  @DisplayName(
      "T-SV-751: ADR-0011 C-341 (5): the template uses the current otelcol-contrib 0.166.0"
          + " component names (host_metrics, resource_detection, file_log) and the file system"
          + " scraper skips read-only images (iso9660, udf, squashfs, erofs, cramfs)")
  void currentComponentNames() {
    String template = new HostAgentConfigRenderer().template();
    String full =
        render(
            "--server a:9100 --process java --nginx-status-url http://127.0.0.1/s"
                + " --log /var/log/a/*.log --nginx-access-log /var/log/nginx/access.log"
                + " --journald");
    for (String old : List.of("hostmetrics", "resourcedetection", "filelog", "otlp/", "logging")) {
      assertThat(template).as(old).doesNotContain(old);
      assertThat(full).as(old).doesNotContain(old);
    }
    assertThat(full)
        .contains("  host_metrics:\n", "  host_metrics/process:\n", "  resource_detection:\n")
        .contains("  file_log/1:\n", "  file_log/nginx_access:\n", "  journald/argos:\n");
    String fsTypes =
        full.lines().filter(l -> l.strip().startsWith("fs_types:")).findFirst().orElseThrow();
    for (String type : List.of("iso9660", "udf", "squashfs", "erofs", "cramfs", "tmpfs")) {
      assertThat(fsTypes).contains(type);
      assertThat(HostMetricsConverter.skippedFileSystem(type)).as(type).isTrue();
    }
  }

  @Test
  @DisplayName(
      "T-SV-750: log options (ADR-0011 C-340): --log <glob>[=<source>] renders one file_log"
          + " receiver each with offsets on disk, multi-line stack traces and its source; nginx"
          + " access and error logs and the journal have their own receivers; logs go to a"
          + " separate exporter with a 1 GiB queue on disk that retries without end; checks:"
          + " absolute paths, no /proc /sys /dev /run or agent directories, reserved sources,"
          + " at most 20 options, 8 nginx logs and 50 units, no duplicates; never echoes a value")
  void logOptions() {
    String out =
        render(
            "--server a:9100 --log /var/log/app/*.log --log /opt/x/**/c*.log=tomcat"
                + " --nginx-error-log /var/log/nginx/error.log --journald=sshd.service");
    assertThat(out)
        .contains("  file_storage/argos:\n    directory: /var/lib/argos-host-agent/file_storage")
        .contains("    include: ['/var/log/app/*.log']")
        .contains("      argos.source: 'file'")
        .contains("    include: ['/opt/x/**/c*.log']")
        .contains("      argos.source: 'tomcat'")
        .contains("    preserve_leading_whitespaces: true\n")
        .contains("    operators:\n      - type: recombine\n        combine_field: body\n")
        .contains("        source_identifier: 'attributes[\"log.file.path\"]'")
        .contains("      argos.source: nginx_error")
        .doesNotContain("file_log/nginx_access")
        .contains("    units:\n      - 'sshd.service'")
        .contains(
            "'keep_keys(body, [\"MESSAGE\", \"PRIORITY\", \"SYSLOG_IDENTIFIER\", \"_SYSTEMD_UNIT\"])'")
        .contains("  otlp_grpc/argos_logs:")
        .contains(
            "      storage: file_storage/argos\n      num_consumers: 2\n      sizer: bytes\n      queue_size: 1073741824")
        .contains("      max_elapsed_time: 0s")
        .contains("  extensions: [file_storage/argos]")
        .contains("    logs/files:", "    logs/journald:");
    // three file receivers, each excluding the agent's token directory
    assertThat(out.split("'/etc/argos-host-agent/\\*\\*'", -1)).hasSize(4);
    // one Java stack trace one entry (T-SV-877): a recombine for each --log receiver, the nginx
    // log read line by line
    assertThat(out.split("type: recombine", -1)).hasSize(3);
    assertThat(out.substring(out.indexOf("  file_log/nginx_error:"), out.indexOf("  journald/")))
        .doesNotContain("recombine", "multiline", "preserve_leading_whitespaces");
    // without log options nothing of the above
    String none = render("--server a:9100");
    assertThat(none)
        .doesNotContain("file_storage", "file_log", "journald", "argos_logs", "extensions:");

    assertThat(HostAgentConfigRenderer.logFile("/var/log/a.log"))
        .isEqualTo(new LogFile("/var/log/a.log", "file"));
    assertThat(HostAgentConfigRenderer.logFile("/var/log/x/[ab]?.log=my-app.v2"))
        .isEqualTo(new LogFile("/var/log/x/[ab]?.log", "my-app.v2"));
    for (String bad :
        List.of(
            "var/log/a.log",
            "/a.log",
            "/*/a.log",
            "/var/log/a b.log",
            "/var/log/a'.log",
            "/var/log/${env:X}.log",
            "/var/log/{a,b}.log",
            "/var/log/../etc/shadow",
            "/var/log//a.log",
            "/var/log/",
            "/proc/1/environ",
            "/sys/kernel/x",
            "/dev/kmsg",
            "/run/secrets/x",
            "/etc/argos-host-agent/token",
            "/var/lib/argos-host-agent/file_storage/x",
            "/var/log/a.log=Tomcat",
            "/var/log/a.log=",
            "/var/log/a.log=java",
            "/var/log/a.log=nginx",
            "/var/log/a.log=nginx_error",
            "/var/log/a.log=journald",
            "/var/log/" + "a".repeat(250))) {
      assertThatThrownBy(() -> HostAgentConfigRenderer.logFile(bad))
          .as(bad)
          .isInstanceOf(InvalidOptionException.class)
          .hasMessageNotContaining(bad)
          .satisfies(e -> assertThat(((InvalidOptionException) e).option()).isEqualTo("log"));
    }
    for (String unit : List.of("", "-x", "a b", "a'b", "a,b", "x".repeat(129))) {
      assertThatThrownBy(() -> HostAgentConfigRenderer.journaldUnit(unit))
          .isInstanceOf(InvalidOptionException.class);
    }
    assertThat(HostAgentConfigRenderer.journaldUnit("getty@tty1.service"))
        .isEqualTo("getty@tty1.service");
    assertThatThrownBy(() -> render("--server a:9100 --log /var/log/a.log --log /var/log/a.log=x"))
        .hasMessageContaining("twice");
    assertThatThrownBy(
            () -> render("--server a:9100 --log /var/log/a.log --nginx-access-log /var/log/a.log"))
        .hasMessageContaining("twice");
    assertThatThrownBy(() -> render("--server a:9100 --nginx-error-log /proc/x"))
        .isInstanceOf(InvalidOptionException.class)
        .satisfies(
            e -> assertThat(((InvalidOptionException) e).option()).isEqualTo("nginx_error_log"));
    assertThatThrownBy(() -> render("--server a:9100 --journald=a.service,a.service"))
        .hasMessageContaining("twice");
    StringBuilder many = new StringBuilder("--server a:9100");
    for (int i = 0; i <= HostAgentConfigRenderer.MAX_LOGS; i++) {
      many.append(" --log /var/log/f").append(i).append(".log");
    }
    assertThatThrownBy(() -> render(many.toString())).hasMessageContaining("at most 20");
    StringBuilder nginx = new StringBuilder("--server a:9100");
    for (int i = 0; i <= HostAgentConfigRenderer.MAX_NGINX_LOGS; i++) {
      nginx.append(" --nginx-access-log /var/log/nginx/a").append(i).append(".log");
    }
    assertThatThrownBy(() -> render(nginx.toString())).hasMessageContaining("at most 8");
    StringBuilder units = new StringBuilder("--server a:9100 --journald=u0");
    for (int i = 1; i <= HostAgentConfigRenderer.MAX_JOURNALD_UNITS; i++) {
      units.append(",u").append(i);
    }
    assertThatThrownBy(() -> render(units.toString())).hasMessageContaining("at most 50");
    Logs unitsWithoutJournal =
        new Logs(List.of(), List.of(), List.of(), false, List.of("sshd.service"));
    assertThatThrownBy(
            () ->
                new HostAgentConfigRenderer()
                    .render(
                        new Options(
                            "a:9100",
                            null,
                            "0.166.0",
                            null,
                            null,
                            false,
                            false,
                            List.of(),
                            List.of(),
                            unitsWithoutJournal)))
        .isInstanceOf(InvalidOptionException.class);
  }

  @Test
  @DisplayName(
      "T-SV-676c: template rules: directives never output, IF/IFNOT nest, EACH repeats per item,"
          + " globals before item values (an item value is never read as a placeholder), unknown"
          + " names stay, trailing blank lines trimmed")
  void rules() {
    String template =
        """
        #@ a comment directive
        a @X@ @Y@ @UNKNOWN@
        #@IF X
        x on
        #@IFNOT Z
        z off
        #@END
        #@IF Z
        never
        #@END
        #@END
        #@EACH PROCESS
        - @P_NAME@ @X@
        #@END
        #@IF Z
        #@EACH NGINX
        - @N_ID@
        #@END
        #@END



        """;
    String out =
        HostAgentConfigRenderer.render(
            template,
            Map.of("X", "1", "Y", "y", "Z", ""),
            Map.of(
                "PROCESS",
                List.of(Map.of("P_NAME", "java"), Map.of("P_NAME", "@X@")),
                "NGINX",
                List.of(Map.of("N_ID", "1"))));
    // ADR-0011 C-342: the template's rule since remote settings (an http-check URL or a unit name
    // that looks like @NAME@ stays text), the same order as install.sh's awk renderer.
    assertThat(out).isEqualTo("a 1 y @UNKNOWN@\nx on\nz off\n- java 1\n- @X@ 1\n");
  }

  @Test
  @DisplayName(
      "T-SV-676d: options are checked: server, env, CA path, TLS name, process names and"
          + " expressions (no collector expansion), at most 50 processes and 8 nginx endpoints,"
          + " nginx only on loopback, duplicates refused; the message never echoes the value")
  void validation() {
    Options ok = options("--server a.example:9100 --ec2 off");
    assertThat(new HostAgentConfigRenderer().render(ok)).contains("endpoint: 'a.example:9100'");
    assertThat(HostAgentConfigRenderer.process("java"))
        .isEqualTo(new WatchedProcess("java", "^java$"));
    assertThat(HostAgentConfigRenderer.process("my.app"))
        .isEqualTo(new WatchedProcess("my.app", "^my\\.app$"));
    assertThat(HostAgentConfigRenderer.nginxLabel("http://localhost/status"))
        .isEqualTo("localhost:80");
    assertThat(HostAgentConfigRenderer.nginxLabel("http://[::1]:81/")).isEqualTo("[::1]:81");
    for (String bad :
        List.of(
            "a b",
            "x=^a'b$",
            "x=^a\"$",
            "x=${env:SECRET}",
            "x=^a$$",
            "x=a\nb",
            "",
            "x".repeat(65))) {
      assertThatThrownBy(() -> HostAgentConfigRenderer.process(bad))
          .isInstanceOf(InvalidOptionException.class)
          .satisfies(e -> assertThat(((InvalidOptionException) e).option()).isEqualTo("process"));
    }
    for (String url :
        List.of(
            "http://10.0.0.5/status",
            "https://127.0.0.1/status",
            "http://127.0.0.1.evil.example/status",
            "http://127.0.0.1/status?x=1",
            "http://localhost:8080/a b")) {
      assertThatThrownBy(() -> HostAgentConfigRenderer.nginxLabel(url))
          .isInstanceOf(InvalidOptionException.class)
          .hasMessageNotContaining(url);
    }
    assertThatThrownBy(() -> render("--server a.example:9100 --env 'prod'"))
        .isInstanceOf(InvalidOptionException.class);
    assertThatThrownBy(() -> render("--server a.example"))
        .isInstanceOf(InvalidOptionException.class);
    assertThatThrownBy(() -> render("--server a:9100 --server-name a'b"))
        .isInstanceOf(InvalidOptionException.class);
    assertThatThrownBy(() -> render("--server a:9100 --process java --process java=^j$"))
        .hasMessageContaining("twice");
    assertThatThrownBy(
            () ->
                render(
                    "--server a:9100 --nginx-status-url http://127.0.0.1/a"
                        + " --nginx-status-url http://127.0.0.1:80/b"))
        .hasMessageContaining("same host and port");
    StringBuilder many = new StringBuilder("--server a:9100");
    for (int i = 0; i <= HostAgentConfigRenderer.MAX_PROCESSES; i++) {
      many.append(" --process p").append(i);
    }
    assertThatThrownBy(() -> render(many.toString())).hasMessageContaining("at most 50");
    StringBuilder nginx = new StringBuilder("--server a:9100");
    for (int i = 0; i <= HostAgentConfigRenderer.MAX_NGINX; i++) {
      nginx.append(" --nginx-status-url http://127.0.0.1:").append(8000 + i).append('/');
    }
    assertThatThrownBy(() -> render(nginx.toString())).hasMessageContaining("at most 8");
    Options badCa =
        new Options(
            "a:9100", null, "0.166.0", "relative/ca.pem", null, false, false, List.of(), List.of());
    assertThatThrownBy(() -> new HostAgentConfigRenderer().render(badCa))
        .isInstanceOf(InvalidOptionException.class);
  }

  @Test
  @DisplayName(
      "T-SV-785: the telemetry port rule is install.sh's (lib.sh ha_check_telemetry_port): 4 or 5"
          + " digits, leading zeros allowed, 1024 to 65535, not 4317 or 4318; default 8888 as"
          + " HA_DEFAULT_TELEMETRY_PORT; the message never echoes the value")
  void telemetryPortRule() throws IOException {
    assertThat(HostAgentConfigRenderer.telemetryPort("1024")).isEqualTo(1024);
    assertThat(HostAgentConfigRenderer.telemetryPort("8888")).isEqualTo(8888);
    assertThat(HostAgentConfigRenderer.telemetryPort("18888")).isEqualTo(18888);
    assertThat(HostAgentConfigRenderer.telemetryPort("65535")).isEqualTo(65535);
    assertThat(HostAgentConfigRenderer.telemetryPort("4316")).isEqualTo(4316);
    assertThat(HostAgentConfigRenderer.telemetryPort("4319")).isEqualTo(4319);
    assertThat(HostAgentConfigRenderer.telemetryPort("08888")).isEqualTo(8888);
    for (String bad :
        List.of(
            "1023", "4317", "4318", "04317", "65536", "99999", "888", "008888", "-8888", "+8888",
            "8888 ", "8 888", "0x22b8", "", "port")) {
      assertThatThrownBy(() -> HostAgentConfigRenderer.telemetryPort(bad))
          .as(bad)
          .isInstanceOf(InvalidOptionException.class)
          .satisfies(
              e -> assertThat(((InvalidOptionException) e).option()).isEqualTo("telemetry_port"))
          .hasMessageContaining("1024 to 65535")
          .hasMessageContaining("4317");
    }
    assertThatThrownBy(() -> HostAgentConfigRenderer.telemetryPort(null))
        .isInstanceOf(InvalidOptionException.class);
    assertThatThrownBy(
            () ->
                new HostAgentConfigRenderer()
                    .render(options("--server a:9100 --ec2 off").withTelemetryPort(4318)))
        .isInstanceOf(InvalidOptionException.class)
        .satisfies(
            e -> assertThat(((InvalidOptionException) e).option()).isEqualTo("telemetry_port"));
    // The same numbers in lib.sh, read from the file.
    String lib =
        Files.readString(hostAgentDir().resolve("lib.sh"), StandardCharsets.UTF_8)
            .replace("\r\n", "\n");
    assertThat(lib)
        .contains(
            "HA_DEFAULT_TELEMETRY_PORT=" + HostAgentConfigRenderer.DEFAULT_TELEMETRY_PORT + "\n")
        .contains("ha_matches \"$1\" '^[0-9]{4,5}$' && [ \"$(ha_strip_zeros \"$1\")\" -ge 1024 ]")
        .contains("-le 65535")
        .contains("case $(ha_strip_zeros \"$1\") in 4317 | 4318) return 1 ;; esac");
  }

  @Test
  @DisplayName(
      "T-SV-786: a telemetry port renders through the template's TELEMETRY_PORT branch like"
          + " install.sh: golden/telemetry.yaml (install.sh --print-config --telemetry-port 18888)"
          + " byte for byte, only the self-scrape target and the telemetry reader port differ from"
          + " the same options without it, and 8888 renders exactly like no port")
  void telemetryPortRender() throws IOException {
    HostAgentConfigRenderer renderer = new HostAgentConfigRenderer();
    String args =
        Files.readAllLines(hostAgentDir().resolve("test/cases.tsv"), StandardCharsets.UTF_8)
            .stream()
            .filter(l -> l.startsWith("telemetry\t"))
            .findFirst()
            .orElseThrow()
            .substring("telemetry\t".length());
    assertThat(args).contains("--telemetry-port 18888");
    String golden =
        Files.readString(
                hostAgentDir().resolve("test/golden/telemetry.yaml"), StandardCharsets.UTF_8)
            .replace("\r\n", "\n");
    Options withPort = options(args);
    assertThat(withPort.telemetryPort()).isEqualTo(18888);
    String out = renderer.render(withPort);
    assertThat(out).isEqualTo(golden).doesNotContain("@TELEMETRY_PORT@");
    String without = renderer.render(withPort.withTelemetryPort(8888));
    assertThat(without)
        .isEqualTo(
            renderer.render(
                options(args.replace(" --telemetry-port 18888", ""))
                    .withTelemetryPort(HostAgentConfigRenderer.DEFAULT_TELEMETRY_PORT)));
    List<String> a = List.of(out.split("\n", -1));
    List<String> b = List.of(without.split("\n", -1));
    assertThat(a).hasSameSizeAs(b);
    List<String> changed = new ArrayList<>();
    for (int i = 0; i < a.size(); i++) {
      if (!a.get(i).equals(b.get(i))) {
        changed.add(b.get(i).strip() + " -> " + a.get(i).strip());
      }
    }
    assertThat(changed)
        .containsExactly(
            "- targets: ['127.0.0.1:8888'] -> - targets: ['127.0.0.1:18888']",
            "port: 8888 -> port: 18888");
    // 8888 given or not: the minimal golden (no TELEMETRY_PORT branch difference at 8888).
    String minimal =
        Files.readString(hostAgentDir().resolve("test/golden/minimal.yaml"), StandardCharsets.UTF_8)
            .replace("\r\n", "\n");
    assertThat(renderer.render(options("--server argos.example.com:9100 --ec2 off")))
        .isEqualTo(minimal);
    assertThat(
            renderer.render(
                options("--server argos.example.com:9100 --ec2 off --telemetry-port 8888")))
        .isEqualTo(minimal);
  }

  private static String render(String args) {
    return new HostAgentConfigRenderer().render(options(args));
  }
}

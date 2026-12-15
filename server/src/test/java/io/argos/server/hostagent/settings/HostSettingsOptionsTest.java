/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.settings;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.hostagent.settings.HostSettingsOptions.Parsed;
import io.argos.server.hostagent.settings.HostSettingsOptions.Problem;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The option text of a collection profile (docs/27 section 3.3.11, ADR-0011 C-342 (1)). */
class HostSettingsOptionsTest {

  private static List<String> codes(Parsed p) {
    return p.problems().stream().map(Problem::code).toList();
  }

  @Test
  @DisplayName(
      "T-SV-770: every remote option is accepted and normalised to the form of install.sh"
          + " (ha_option_lines): fixed order, a process with its expression, a log with its"
          + " source, numbers without leading zeros, --top-processes 0 dropped")
  void normalised() {
    Parsed p =
        HostSettingsOptions.parse(
            String.join(
                "\r\n",
                "--custom-metrics-statsd 08125",
                "--http-check web=https://shop.example/health",
                "  --log /opt/app/logs/*.log=app  ",
                "--log /var/log/messages",
                "--process nginx",
                "--process java=^java.*shop\\.jar$",
                "--journald=nginx.service,sshd.service",
                "--top-processes 07",
                "",
                "--nginx-status-url http://127.0.0.1:8080/nginx_status",
                "--nginx-access-log /var/log/nginx/access.log",
                "--nginx-error-log /var/log/nginx/error.log",
                "--custom-metrics-otlp",
                "--env prod"));
    assertThat(p.problems()).isEmpty();
    assertThat(p.lines())
        .containsExactly(
            "--env prod",
            "--top-processes 7",
            "--process nginx=^nginx$",
            "--process java=^java.*shop\\.jar$",
            "--nginx-status-url http://127.0.0.1:8080/nginx_status",
            "--log /opt/app/logs/*.log=app",
            "--log /var/log/messages=file",
            "--nginx-access-log /var/log/nginx/access.log",
            "--nginx-error-log /var/log/nginx/error.log",
            "--journald=nginx.service,sshd.service",
            "--http-check web=https://shop.example/health",
            "--custom-metrics-otlp",
            "--custom-metrics-statsd 8125");
    assertThat(p.normalized()).endsWith("--custom-metrics-statsd 8125\n");
    assertThat(HostSettingsOptions.parse("--top-processes 0").normalized()).isEmpty();
    assertThat(HostSettingsOptions.parse("--journald").lines()).containsExactly("--journald");
    // Normalising twice changes nothing (the stored text is the normal form).
    assertThat(HostSettingsOptions.parse(p.normalized()).normalized()).isEqualTo(p.normalized());
    HostSettingsOptions.Collection c = p.collection();
    assertThat(c.env()).isEqualTo("prod");
    assertThat(c.topProcesses()).isEqualTo(7);
    assertThat(c.httpChecks()).hasSize(1);
    assertThat(c.customOtlp()).isTrue();
    assertThat(c.customStatsdPort()).isEqualTo(8125);
    assertThat(c.logs().journaldUnits()).containsExactly("nginx.service", "sshd.service");
  }

  @Test
  @DisplayName(
      "T-SV-771: installation options are never remote, unknown options and comments are refused,"
          + " each problem names its line and option")
  void neverRemote() {
    for (String o :
        List.of(
            "--server a:4317",
            "--token-file /etc/t",
            "--ca-file /etc/ca.pem",
            "--server-name argos",
            "--plaintext",
            "--ec2 on",
            "--package /tmp/o.rpm",
            "--download",
            "--api-url https://argos",
            "--remote-settings off",
            "--allow-log-root /srv/x",
            "--allow-log-pattern *.json",
            "--deny-remote logs",
            "--upgrade",
            "--uninstall",
            "--print-config",
            "--settings-file /tmp/s")) {
      Parsed p = HostSettingsOptions.parse("--env prod\n" + o);
      assertThat(codes(p)).as(o).containsExactly("option_not_remote");
      assertThat(p.problems().get(0).line()).isEqualTo(2);
    }
    assertThat(codes(HostSettingsOptions.parse("--colour red"))).containsExactly("option_unknown");
    assertThat(codes(HostSettingsOptions.parse("# a note"))).containsExactly("comment_not_kept");
    assertThat(codes(HostSettingsOptions.parse("env prod"))).containsExactly("line_invalid");
    assertThat(codes(HostSettingsOptions.parse("--env a\tb"))).containsExactly("line_invalid");
    assertThat(codes(HostSettingsOptions.parse("--custom-metrics-otlp yes")))
        .containsExactly("value_not_allowed");
    assertThat(codes(HostSettingsOptions.parse("--env"))).containsExactly("value_required");
    assertThat(HostSettingsOptions.parse("").valid()).isTrue();
    assertThat(HostSettingsOptions.parse(null).normalized()).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-772: the value rules of install.sh: top-processes 0..50, http-check name and URL"
          + " (http/https, no user information, at most 512, unique names, at most 20), statsd"
          + " 1024..65535, otlp without a value, one env")
  void valueRules() {
    assertThat(HostSettingsOptions.parse("--top-processes 50").valid()).isTrue();
    assertThat(codes(HostSettingsOptions.parse("--top-processes 51")))
        .containsExactly("top_processes_invalid");
    assertThat(codes(HostSettingsOptions.parse("--top-processes -1")))
        .containsExactly("top_processes_invalid");
    assertThat(HostSettingsOptions.parse("--http-check a.b_c-1=http://10.0.0.5:8080/x?y=1").valid())
        .isTrue();
    for (String bad :
        List.of(
            "--http-check Web=https://a",
            "--http-check -a=https://a",
            "--http-check a=ftp://a",
            "--http-check a=https://user:pw@a",
            "--http-check a=https://a/$x",
            "--http-check a=https://a/'x",
            "--http-check a=https://a/\"x",
            "--http-check a=https://a:99999",
            "--http-check a=https://a/" + "x".repeat(510),
            "--http-check " + "a".repeat(33) + "=https://a")) {
      assertThat(codes(HostSettingsOptions.parse(bad)))
          .as(bad)
          .containsExactly("http_check_invalid");
    }
    assertThat(
            codes(HostSettingsOptions.parse("--http-check a=https://a\n--http-check a=https://b")))
        .containsExactly("duplicate");
    StringBuilder many = new StringBuilder();
    for (int i = 0; i < 21; i++) {
      many.append("--http-check c").append(i).append("=https://a\n");
    }
    assertThat(codes(HostSettingsOptions.parse(many.toString()))).containsExactly("too_many");
    assertThat(HostSettingsOptions.parse("--custom-metrics-statsd 1024").valid()).isTrue();
    assertThat(HostSettingsOptions.parse("--custom-metrics-statsd 65535").valid()).isTrue();
    assertThat(codes(HostSettingsOptions.parse("--custom-metrics-statsd 1023")))
        .containsExactly("custom_metrics_statsd_invalid");
    assertThat(codes(HostSettingsOptions.parse("--custom-metrics-statsd 65536")))
        .containsExactly("custom_metrics_statsd_invalid");
    assertThat(codes(HostSettingsOptions.parse("--env a\n--env b")))
        .containsExactly("option_repeated");
    assertThat(codes(HostSettingsOptions.parse("--process a b")))
        .containsExactly("process_invalid");
    assertThat(codes(HostSettingsOptions.parse("--nginx-status-url http://10.0.0.1/s")))
        .containsExactly("nginx_status_url_invalid");
    assertThat(codes(HostSettingsOptions.parse("--log relative/*.log")))
        .containsExactly("log_invalid");
    assertThat(codes(HostSettingsOptions.parse("--log /var/log/a.log=nginx")))
        .containsExactly("log_invalid");
  }

  @Test
  @DisplayName(
      "T-SV-773: size limits (300 lines, 1024 bytes a line, 64 KiB) and the fixed deny list are"
          + " errors; paths outside the default local policy are warnings only")
  void limitsAndPolicy() {
    StringBuilder lines = new StringBuilder();
    for (int i = 0; i < 301; i++) {
      lines.append("--log /var/log/a").append(i).append(".log\n");
    }
    assertThat(codes(HostSettingsOptions.parse(lines.toString()))).contains("too_many_lines");
    assertThat(codes(HostSettingsOptions.parse("--env " + "a".repeat(1100))))
        .containsExactly("line_too_long");
    assertThat(codes(HostSettingsOptions.parse("x".repeat(70_000)))).containsExactly("too_large");
    for (String denied :
        List.of(
            "--log /etc/shadow",
            "--log /etc/gshadow-",
            "--log /root/app.log",
            "--log /home/u/.ssh/*.log",
            "--log /var/log/wtmp",
            "--log /var/log/btmp.1",
            "--log /opt/argos-host-agent/x.log",
            "--log /opt/app/server.key",
            "--log /opt/app/*.p12",
            "--nginx-access-log /etc/nginx/cert.pem")) {
      assertThat(codes(HostSettingsOptions.parse(denied)))
          .as(denied)
          .containsExactly("log_path_denied");
    }
    // The renderer's own rule (as install.sh) already refuses these directories.
    assertThat(codes(HostSettingsOptions.parse("--log /proc/1/*.log")))
        .containsExactly("log_invalid");
    assertThat(codes(HostSettingsOptions.parse("--nginx-error-log /run/n.log")))
        .containsExactly("nginx_error_log_invalid");
    Parsed warned =
        HostSettingsOptions.parse(
            "--log /var/log/messages\n--log /etc/app/app.log\n--log /opt/app/data.json\n"
                + "--log /opt/app/logs/*.log\n--log /data/**/catalina.*");
    assertThat(warned.problems()).isEmpty();
    assertThat(warned.warnings())
        .extracting(Problem::line, Problem::code)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(2, "log_root_not_default"),
            org.assertj.core.groups.Tuple.tuple(3, "log_name_not_default"));
  }

  @Test
  @DisplayName(
      "T-SV-774: the configured log sources of a collection: --log with its source, nginx access"
          + " and error logs, the journal with its units")
  void sources() {
    Parsed p =
        HostSettingsOptions.parse(
            "--log /opt/a/*.log=app\n--nginx-access-log /var/log/nginx/access.log\n"
                + "--nginx-error-log /var/log/nginx/error.log\n--journald=sshd.service");
    assertThat(HostSettingsOptions.sources(p.collection()))
        .containsExactly(
            new HostSettingsOptions.ConfiguredSource("app", "/opt/a/*.log", "log"),
            new HostSettingsOptions.ConfiguredSource(
                "nginx", "/var/log/nginx/access.log", "nginx_access_log"),
            new HostSettingsOptions.ConfiguredSource(
                "nginx_error", "/var/log/nginx/error.log", "nginx_error_log"),
            new HostSettingsOptions.ConfiguredSource("journald", "sshd.service", "journald"));
    assertThat(HostLogPolicy.globMatches("/opt/a/*.log", "/opt/a/x.log")).isTrue();
    assertThat(HostLogPolicy.globMatches("/opt/a/*.log", "/opt/a/b/x.log")).isFalse();
    assertThat(HostLogPolicy.globMatches("/opt/**/*.log", "/opt/a/b/x.log")).isTrue();
    assertThat(HostLogPolicy.globMatches("/opt/**/*.log", "/opt/x.log")).isTrue();
    assertThat(HostLogPolicy.globMatches("/var/log/app[0-9].log", "/var/log/app7.log")).isTrue();
    assertThat(HostLogPolicy.globMatches("/var/log/app?.log", "/var/log/app/.log")).isFalse();
    assertThat(HostLogPolicy.globMatches("/var/log/a+b.log", "/var/log/a+b.log")).isTrue();
  }

  @Test
  @DisplayName(
      "T-SV-783: a remote log path may not use [ ] (lib.sh ha_policy_path): '*[access_log]*' holds"
          + " the letters of a log name pattern but matches almost any file; --log, --nginx-access-log"
          + " and --nginx-error-log are refused with log_path_brackets and a text naming [ ], local"
          + " install options keep [ ]")
  void brackets() {
    for (String bracketed :
        List.of(
            "--log /var/log/*[access_log]*",
            "--log /opt/app/logs/app[0-9].log=app",
            "--log /opt/app/logs/x]y.log",
            "--nginx-access-log /var/log/nginx/access[12].log",
            "--nginx-error-log /var/log/nginx/error[ab].log")) {
      Parsed p = HostSettingsOptions.parse(bracketed);
      assertThat(codes(p)).as(bracketed).containsExactly("log_path_brackets");
      assertThat(p.problems().get(0).message()).contains("[ ]").contains("remote settings");
      assertThat(p.warnings()).as("a refused path is not also a warning").isEmpty();
    }
    // The fixed deny list comes first, as on the host.
    assertThat(codes(HostSettingsOptions.parse("--log /opt/app/[a].key")))
        .containsExactly("log_path_denied");
    // Every bad line is reported, each on its own line number.
    assertThat(
            HostSettingsOptions.parse("--log /var/log/a[1].log\n--env prod\n--log /opt/b[2].log")
                .problems())
        .extracting(Problem::line, Problem::code)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(1, "log_path_brackets"),
            org.assertj.core.groups.Tuple.tuple(3, "log_path_brackets"));
    // Local install options (the configuration generator, install.sh without remote settings)
    // keep bracket expressions.
    assertThat(
            io.argos.server.hostagent.HostAgentConfigRenderer.logFile(
                    "/opt/app/logs/app[0-9].log=app")
                .glob())
        .isEqualTo("/opt/app/logs/app[0-9].log");
    assertThat(
            io.argos.server.hostagent.HostAgentConfigRenderer.logPath(
                "nginx_access_log", "/var/log/nginx/access[12].log"))
        .isEqualTo("/var/log/nginx/access[12].log");
    // ? and * stay allowed.
    assertThat(HostSettingsOptions.parse("--log /var/log/app?/*.log").problems()).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-784: the server's remote path rules equal lib.sh's: the fixed deny list"
          + " (ha_denied_path), the default log directories and log-like names (ha_policy_path,"
          + " HA_DEFAULT_LOG_ROOTS, HA_DEFAULT_LOG_PATTERNS) and the file right under /var/log"
          + " without an extension")
  void sameRulesAsTheHost() throws java.io.IOException {
    java.nio.file.Path lib = libSh();
    String sh = java.nio.file.Files.readString(lib);
    // The default policy of lib.sh, read from the file, is the server's.
    assertThat(shellList(sh, "HA_DEFAULT_LOG_ROOTS")).isEqualTo(HostLogPolicy.DEFAULT_ROOTS);
    assertThat(shellList(sh, "HA_DEFAULT_LOG_PATTERNS")).isEqualTo(HostLogPolicy.DEFAULT_PATTERNS);
    // The deny list patterns of ha_denied_path are all known to the server's list.
    assertThat(sh)
        .contains(
            "/etc/shadow* | /etc/gshadow* | /root | /root/* | /proc/* | /sys/* | /dev/* | /run/*",
            "/etc/argos-host-agent/* | /var/lib/argos-host-agent/* | /opt/argos-host-agent/*",
            "*/.ssh/* | /var/log/btmp* | /var/log/wtmp* | /var/log/lastlog* | /var/log/faillog*",
            "*.pem | *.key | *.p12 | *.jks | *.keystore",
            "*'['* | *']'*) ha_usage");
    for (String denied :
        List.of(
            "/etc/shadow.bak",
            "/etc/gshadow",
            "/root",
            "/root/x.log",
            "/sys/x.log",
            "/etc/argos-host-agent/x.log",
            "/var/lib/argos-host-agent/x.log",
            "/opt/argos-host-agent/x.log",
            "/.ssh/x.log",
            "/home/a/.ssh/x.log",
            "/var/log/lastlog",
            "/var/log/faillog.1",
            "/opt/a/x.jks",
            "/opt/a/x.keystore")) {
      assertThat(HostLogPolicy.denied(denied)).as(denied).isTrue();
    }
    for (String allowed : List.of("/opt/a/x.log", "/home/a/ssh/x.log", "/var/log/syslog")) {
      assertThat(HostLogPolicy.denied(allowed)).as(allowed).isFalse();
    }
    // ha_policy_path with the default policy: accepted, wrong directory, not log-like.
    for (String ok :
        List.of(
            "/var/log/syslog",
            "/var/log/nginx/access.log",
            "/opt/app/logs/*.log",
            "/srv/a/b.out",
            "/data/a/b.err",
            "/app/a.txt",
            "/apps/a/catalina.out",
            "/home/u/app_log",
            "/opt/httpd/x_access_log_2025",
            "/opt/tomcat/logs/catalina.*",
            "/opt/a/**/*.log")) {
      assertThat(HostLogPolicy.defaultPolicyProblem(ok)).as(ok).isNull();
    }
    for (String root :
        List.of("/etc/app/a.log", "/var/logs/a.log", "/optional/a.log", "/var/log", "/*/a.log")) {
      assertThat(HostLogPolicy.defaultPolicyProblem(root))
          .as(root)
          .isEqualTo("log_root_not_default");
    }
    for (String name :
        List.of(
            "/opt/app/data.json",
            "/opt/app/*",
            "/opt/app/logs/app",
            "/var/log/nginx/access",
            "/var/log/syslog.1",
            "/var/log/sys*",
            "/var/log/sys?")) {
      assertThat(HostLogPolicy.defaultPolicyProblem(name))
          .as(name)
          .isEqualTo("log_name_not_default");
    }
  }

  /** {@code deploy/host-agent/lib.sh} of this tree (the tests run in {@code server/}). */
  private static java.nio.file.Path libSh() {
    java.nio.file.Path here = java.nio.file.Path.of("").toAbsolutePath();
    for (java.nio.file.Path d = here; d != null; d = d.getParent()) {
      java.nio.file.Path f = d.resolve("deploy/host-agent/lib.sh");
      if (java.nio.file.Files.isRegularFile(f)) {
        return f;
      }
    }
    throw new AssertionError("deploy/host-agent/lib.sh not found above " + here);
  }

  /** The items of a lib.sh list variable {@code NAME="a$HA_NL b$HA_NL"}. */
  private static List<String> shellList(String sh, String name) {
    java.util.regex.Matcher m =
        java.util.regex.Pattern.compile("(?m)^" + name + "=\"([^\"]*)\"$").matcher(sh);
    assertThat(m.find()).as(name + " in lib.sh").isTrue();
    return java.util.Arrays.stream(m.group(1).replace("${HA_NL}", "$HA_NL").split("\\$HA_NL", -1))
        .filter(x -> !x.isEmpty())
        .toList();
  }
}

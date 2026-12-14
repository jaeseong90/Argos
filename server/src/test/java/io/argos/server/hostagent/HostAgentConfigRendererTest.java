/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.hostagent.HostAgentConfigRenderer.InvalidOptionException;
import io.argos.server.hostagent.HostAgentConfigRenderer.Options;
import io.argos.server.hostagent.HostAgentConfigRenderer.WatchedProcess;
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
        default -> throw new IllegalArgumentException("unknown option in cases.tsv: " + a[i]);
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
        nginx);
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
    assertThat(cases).isGreaterThanOrEqualTo(3);
  }

  @Test
  @DisplayName(
      "T-SV-676c: template rules: directives never output, IF/IFNOT nest, EACH repeats per item,"
          + " item values before globals, unknown names stay, trailing blank lines trimmed")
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
    assertThat(out).isEqualTo("a 1 y @UNKNOWN@\nx on\nz off\n- java 1\n- 1 1\n");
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

  private static String render(String args) {
    return new HostAgentConfigRenderer().render(options(args));
  }
}

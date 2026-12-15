/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.admin.hostagents;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.hostagent.HostAgentConfigRenderer;
import io.argos.server.hostagent.HostAgentConfigRenderer.Options;
import io.argos.server.hostagent.settings.HostSettingsOptions;
import io.argos.server.hostagent.settings.HostSettingsRendering;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The install command of the configuration generator (docs/27 sections 3.3.5 and 3.3.11). */
class HostAgentCommandTest {

  private static Options options(boolean ec2, String collection) {
    return HostSettingsRendering.options(
        HostSettingsOptions.parse(collection).collection(),
        "argos.example:9100",
        null,
        null,
        false,
        ec2,
        0);
  }

  @Test
  @DisplayName(
      "T-SV-779: ADR-0011 C-345 (1): the install command says --ec2 on when EC2 was chosen,"
          + " --ec2 off when it was turned off and --ec2 auto only when no choice was made")
  void ec2() {
    Options o = options(false, "--env prod");
    HostAgentsController.Install off =
        new HostAgentsController.Install(null, false, false, List.of(), List.of(), List.of());
    HostAgentsController.Install on =
        new HostAgentsController.Install(null, false, true, List.of(), List.of(), List.of());
    assertThat(HostAgentsController.command(o, off)).contains(" --ec2 off").doesNotContain("auto");
    assertThat(HostAgentsController.command(options(true, ""), on))
        .contains(" --ec2 on")
        .doesNotContain("auto");
    assertThat(HostAgentsController.command(o)).contains(" --ec2 auto");
  }

  @Test
  @DisplayName(
      "T-SV-780: local mode keeps the collection options in the install command (new ones"
          + " included, quoted where the shell would read them); remote mode has --api-url and the"
          + " policy flags and no collection option; never a token")
  void localAndRemote() {
    Options o =
        options(
            false,
            """
            --env prod
            --top-processes 20
            --process nginx
            --http-check web=https://shop.example/health?x=1&y=2
            --custom-metrics-otlp
            --custom-metrics-statsd 8125
            --journald""");
    String local = HostAgentsController.command(o);
    assertThat(local)
        .startsWith("sudo sh install.sh --server argos.example:9100 --token-file ")
        .contains(" --env prod")
        .contains(" --process 'nginx=^nginx$'")
        .contains(" --top-processes 20")
        .contains(" --http-check 'web=https://shop.example/health?x=1&y=2'")
        .contains(" --custom-metrics-otlp")
        .contains(" --custom-metrics-statsd 8125")
        .contains(" --journald")
        .doesNotContain("--api-url")
        .doesNotContain("argos_h_")
        .endsWith(" --package <otelcol-contrib rpm>");
    HostAgentsController.Install remote =
        new HostAgentsController.Install(
            "https://argos.example",
            true,
            null,
            List.of("/srv/app"),
            List.of("*.json"),
            List.of("journald", "custom_metrics"));
    String r = HostAgentsController.command(o, remote);
    assertThat(r)
        .contains(" --api-url https://argos.example")
        .contains(" --allow-log-root /srv/app")
        .contains(" --allow-log-pattern '*.json'")
        .contains(" --deny-remote journald --deny-remote custom_metrics")
        .contains(" --ec2 auto")
        .doesNotContain("--env")
        .doesNotContain("--process")
        .doesNotContain("--top-processes")
        .doesNotContain("--http-check")
        .doesNotContain("--journald")
        .doesNotContain("--custom-metrics")
        .doesNotContain("--remote-settings")
        .endsWith(" --package <otelcol-contrib rpm>");
    HostAgentsController.Install localWithApi =
        new HostAgentsController.Install(
            "https://argos.example", false, null, List.of(), List.of(), List.of());
    assertThat(HostAgentsController.command(o, localWithApi))
        .contains(" --api-url https://argos.example --remote-settings off")
        .contains(" --env prod");
  }

  @Test
  @DisplayName(
      "T-SV-781: the configuration of a profile in remote mode carries argos.settings.version"
          + " and mode remote, top processes, HTTP checks and custom metrics receivers")
  void remoteConfig() {
    Options o =
        HostSettingsRendering.options(
            HostSettingsOptions.parse(
                    "--top-processes 15\n--http-check web=https://shop.example/health\n"
                        + "--custom-metrics-otlp\n--custom-metrics-statsd 8125")
                .collection(),
            "argos.example:9100",
            null,
            null,
            false,
            false,
            7);
    String config = new HostAgentConfigRenderer().render(o);
    assertThat(config)
        .contains("argos.settings.version")
        .contains("'7'")
        .contains("argos.settings.mode")
        .contains("'remote'")
        .contains("https://shop.example/health")
        .contains("127.0.0.1:8125")
        .doesNotContain("@SETTINGS_")
        .doesNotContain("@TOP_")
        .doesNotContain("@H_");
    Options localOptions =
        new Options(
            "argos.example:9100",
            "prod",
            HostAgentConfigRenderer.COLLECTOR_VERSION,
            null,
            null,
            false,
            false,
            List.of(),
            List.of(),
            new HostAgentConfigRenderer.Logs(List.of(), List.of(), List.of(), false, List.of()));
    String local = new HostAgentConfigRenderer().render(localOptions);
    assertThat(local)
        .contains("argos.settings.mode")
        .contains("'local'")
        .doesNotContain("https://shop.example");
  }

  @Test
  @DisplayName(
      "T-SV-787: a telemetry port other than 8888 is --telemetry-port <port> just before --package"
          + " in both modes (never in the profile's remote options); 8888 adds nothing; the"
          + " remote configuration of the profile uses that port too")
  void telemetryPort() {
    Options local = options(false, "--env prod\n--process nginx").withTelemetryPort(18888);
    assertThat(HostAgentsController.command(local))
        .contains(" --env prod")
        .contains(" --process 'nginx=^nginx$'")
        .endsWith(
            " --process 'nginx=^nginx$' --telemetry-port 18888 --package <otelcol-contrib rpm>");
    HostAgentsController.Install remote =
        new HostAgentsController.Install(
            "https://argos.example", true, false, List.of("/srv/app"), List.of(), List.of());
    Options profile = options(false, "--top-processes 5").withTelemetryPort(9888);
    String r = HostAgentsController.command(profile, remote);
    assertThat(r)
        .endsWith(
            " --api-url https://argos.example --allow-log-root /srv/app --telemetry-port 9888"
                + " --package <otelcol-contrib rpm>")
        .doesNotContain("--top-processes");
    assertThat(r.indexOf("--telemetry-port")).isEqualTo(r.lastIndexOf("--telemetry-port"));
    assertThat(new HostAgentConfigRenderer().render(profile))
        .contains("- targets: ['127.0.0.1:9888']")
        .contains("port: 9888")
        .doesNotContain("8888");
    for (Options o :
        List.of(
            options(false, "--env prod"),
            options(false, "--env prod")
                .withTelemetryPort(HostAgentConfigRenderer.DEFAULT_TELEMETRY_PORT))) {
      assertThat(HostAgentsController.command(o)).doesNotContain("--telemetry-port");
      assertThat(HostAgentsController.command(o, remote)).doesNotContain("--telemetry-port");
    }
  }
}

/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.otlp;

import static io.argos.server.testing.hostagent.HostPipelineRequests.check;
import static io.argos.server.testing.hostagent.HostPipelineRequests.checks;
import static io.argos.server.testing.hostagent.HostPipelineRequests.custom;
import static io.argos.server.testing.hostagent.HostPipelineRequests.gauge;
import static io.argos.server.testing.hostagent.HostPipelineRequests.hostAttributes;
import static io.argos.server.testing.hostagent.HostPipelineRequests.number;
import static io.argos.server.testing.hostagent.HostPipelineRequests.resource;
import static io.argos.server.testing.hostagent.HostPipelineRequests.self;
import static io.argos.server.testing.hostagent.HostPipelineRequests.topProcess;
import static io.argos.server.testing.hostagent.OtlpRequests.attr;
import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.hostagent.otlp.HostPipelines.Pipeline;
import io.argos.server.hostagent.otlp.HostPipelines.Settings;
import io.argos.server.otlp.proto.common.v1.KeyValue;
import io.argos.server.otlp.proto.metrics.v1.ResourceMetrics;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The pipelines of the host agent's exports and their settings markers (ADR-0011 C-342, C-343). */
@Tag("req:C-343")
@Tag("req:C-342")
class HostPipelinesTest {

  private static final Instant AT = Instant.parse("2026-12-14T08:00:00Z");

  private static List<KeyValue> attrs(String pipeline) {
    List<KeyValue> a = new ArrayList<>();
    a.add(attr("host.name", "web-1"));
    if (pipeline != null) {
      a.add(attr("argos.pipeline", pipeline));
    }
    return a;
  }

  @Test
  @DisplayName(
      "T-SV-800: argos.pipeline absent or host is the host metrics, top, check, custom and self"
          + " their pipelines, anything else unknown; the settings markers are a version 0 to"
          + " 2^31-1 and remote or local, else none")
  void pipelinesAndSettings() {
    assertThat(HostPipelines.of(attrs(null))).isEqualTo(Pipeline.HOST);
    assertThat(HostPipelines.of(attrs("host"))).isEqualTo(Pipeline.HOST);
    assertThat(HostPipelines.of(attrs("top"))).isEqualTo(Pipeline.TOP);
    assertThat(HostPipelines.of(attrs("check"))).isEqualTo(Pipeline.CHECK);
    assertThat(HostPipelines.of(attrs("custom"))).isEqualTo(Pipeline.CUSTOM);
    assertThat(HostPipelines.of(attrs("self"))).isEqualTo(Pipeline.SELF);
    assertThat(HostPipelines.of(attrs("Top"))).isEqualTo(Pipeline.UNKNOWN);
    assertThat(HostPipelines.of(attrs("traces"))).isEqualTo(Pipeline.UNKNOWN);

    assertThat(HostPipelines.settings(hostAttributes("web-1", "top", 7, "remote")))
        .isEqualTo(new Settings(7, "remote"));
    assertThat(HostPipelines.settings(hostAttributes("web-1", null, 0, "local")))
        .isEqualTo(new Settings(0, "local"));
    assertThat(HostPipelines.settings(hostAttributes("web-1", null, 2_147_483_647, "remote")))
        .isEqualTo(new Settings(2_147_483_647, "remote"));
    for (String[] bad :
        new String[][] {
          {"-1", "remote"},
          {"01", "remote"},
          {"2147483648", "remote"},
          {"x", "remote"},
          {"3", "Remote"},
          {"3", "auto"}
        }) {
      List<KeyValue> a = attrs(null);
      a.add(attr("argos.settings.version", bad[0]));
      a.add(attr("argos.settings.mode", bad[1]));
      assertThat(HostPipelines.settings(a)).as(String.join(",", bad)).isNull();
    }
    assertThat(HostPipelines.settings(attrs(null))).isNull();
  }

  @Test
  @DisplayName(
      "T-SV-801: a host's resources are split by pipeline: top resources never reach the host"
          + " converter (watched processes stay as reported), the host attributes come from the"
          + " agent's own pipelines and never from custom resources, a custom-only request has"
          + " its own request rate, an unknown pipeline is set apart, the settings markers come"
          + " from any known pipeline")
  void split() {
    ResourceMetrics host =
        resource(
            hostAttributes("web-1", null, 3, "remote"),
            List.of(gauge("system.cpu.load_average.1m", number(AT, AT, 0.5))));
    ResourceMetrics top = topProcess("web-1", AT, 4242, "java", "java -jar app.jar", 0.5, 0.1, 1);
    ResourceMetrics chk = checks("web-1", check("api", AT, 200, 12));
    ResourceMetrics cst =
        custom(
            "web-1",
            Map.of("service.name", "billing", "argos.env", "evil-env"),
            List.of(gauge("jobs.queue.depth", number(AT, AT, 3))));
    ResourceMetrics slf = self("web-1", AT.minusSeconds(3_600), AT, 100, 0);
    ResourceMetrics unknown =
        resource(
            hostAttributes("web-1", "traces", 3, "remote"), List.of(gauge("x", number(AT, AT, 1))));

    HostIntake.Split s = HostIntake.split(List.of(host, top, chk, cst, slf, unknown));
    assertThat(s.of(Pipeline.HOST)).containsExactly(host);
    assertThat(s.of(Pipeline.TOP)).containsExactly(top);
    assertThat(s.of(Pipeline.CHECK)).containsExactly(chk);
    assertThat(s.of(Pipeline.CUSTOM)).containsExactly(cst);
    assertThat(s.of(Pipeline.SELF)).containsExactly(slf);
    assertThat(s.of(Pipeline.UNKNOWN)).containsExactly(unknown);
    assertThat(s.agent()).containsExactly(host, top, chk, slf);
    assertThat(s.customOnly()).isFalse();
    assertThat(s.settings()).isEqualTo(new Settings(3, "remote"));
    // the host description never reads a custom resource's environment
    HostIntake.Description d =
        HostIntake.describeAttributes(
            s.agent().stream().map(r -> r.getResource().getAttributesList()).toList());
    assertThat(d.env()).isNotEqualTo("evil-env");

    HostIntake.Split customOnly = HostIntake.split(List.of(cst));
    assertThat(customOnly.customOnly()).isTrue();
    assertThat(customOnly.agent()).isEmpty();
    assertThat(customOnly.settings()).isEqualTo(new Settings(3, "remote"));
    assertThat(HostIntake.split(List.of(unknown)).settings()).isNull();
    assertThat(HostIntake.split(List.of(unknown)).customOnly()).isFalse();
  }
}

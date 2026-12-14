/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.dockerjava.api.model.HostConfig;
import io.argos.server.auth.Role;
import io.argos.server.hostagent.HostAgentConfigRenderer.Options;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.TestUsers;
import io.argos.storage.clickhouse.Account;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;

/**
 * The host agent end to end (ADR-0011 C-336, docs/27 section 3.3): the upstream otelcol-contrib
 * image, pinned by digest, runs the configuration the server's generator renders (the same template
 * as {@code install.sh}) and sends to the real server over the collector's TLS port with a host
 * token. The host entity, its {@code host_*} series and the watched process appear; when the
 * collector stops, {@code host_agent_up} turns 0 within 75 s (60 s report window and one 15 s
 * tick).
 *
 * <p>Docker Desktop reaches the server's loopback collector through {@code host.docker.internal}
 * ({@code host-gateway}); a Linux Docker Engine runs the collector in the host network namespace
 * and connects to {@code 127.0.0.1}.
 */
@Tag("integration")
@Tag("slow")
@Tag("req:C-336")
class HostAgentCollectorE2eIT {

  /** otelcol-contrib 0.166.0, the multi-architecture index pinned by digest (Apache-2.0). */
  static final String IMAGE =
      "otel/opentelemetry-collector-contrib:0.166.0"
          + "@sha256:3e18fe04181de50bdd72e23ad4a4d6214b54351e63d496f1c58127cc4541ad7f";

  /** The bound of docs/27 section 3.3 for a stopped agent. */
  static final Duration DOWN_BOUND = Duration.ofSeconds(75);

  /** Memory limit of the collector container (the unit's MemoryMax). */
  static final long MEMORY_BYTES = 256L * 1024 * 1024;

  @Test
  @DisplayName(
      "T-SV-690a: the pinned otelcol-contrib with the generated configuration reports the host,"
          + " its host_* series and the watched process; stopped, host_agent_up is 0 within 75 s")
  void collectorEndToEnd() throws Exception {
    try (ServerTestEnvironment env = ServerTestEnvironment.start()) {
      Map<String, Object> p = new LinkedHashMap<>();
      p.put("argos.ratelimit.api-per-user-per-second", "100000");
      p.put("argos.ratelimit.api-burst-per-user", "100000");
      try (ArgosTestServer server = ArgosTestServer.start(env, p)) {
        TestUsers.TestUser user =
            new TestUsers(env).create(Role.ADMIN, o -> o.mustChangePassword(false));
        ApiTestClient admin = server.client();
        assertThat(admin.login(user.username(), user.password()).status()).isEqualTo(200);
        ApiResponse issued =
            admin.post("/api/v1/admin/host-agents/tokens", Map.of("name", "e2e-collector"));
        assertThat(issued.status()).as(issued.toString()).isEqualTo(201);
        String token = issued.json().path("data").path("token").asString();

        String os = DockerClientFactory.instance().client().infoCmd().exec().getOperatingSystem();
        boolean desktop = os != null && os.contains("Docker Desktop");
        String target =
            (desktop ? "host.docker.internal" : "127.0.0.1") + ":" + server.collectorPort();
        String config =
            new HostAgentConfigRenderer()
                .render(
                    new Options(
                        target,
                        "e2e",
                        HostAgentConfigRenderer.COLLECTOR_VERSION,
                        "/etc/argos/ca.pem",
                        "localhost",
                        false,
                        false,
                        List.of(HostAgentConfigRenderer.process("otelcol-contrib")),
                        List.of()));
        String ca = Files.readString(env.collectorCaCertificate(), StandardCharsets.UTF_8);
        GenericContainer<?> collector =
            new GenericContainer<>(DockerImageName.parse(IMAGE))
                .withLabel(ServerTestEnvironment.CONTAINER_LABEL, "host-agent-e2e")
                .withEnv("ARGOS_HOST_TOKEN", token)
                .withCopyToContainer(Transferable.of(config, 0644), "/etc/argos/config.yaml")
                .withCopyToContainer(Transferable.of(ca, 0644), "/etc/argos/ca.pem")
                .withCommand("--config=/etc/argos/config.yaml")
                .withCreateContainerCmdModifier(
                    cmd -> {
                      HostConfig host = Objects.requireNonNull(cmd.getHostConfig());
                      host.withMemory(MEMORY_BYTES).withMemorySwap(MEMORY_BYTES);
                      if (desktop) {
                        cmd.withHostName("argos-e2e-host");
                        host.withExtraHosts("host.docker.internal:host-gateway");
                      } else {
                        host.withNetworkMode("host");
                      }
                    });
        Instant started = Instant.now();
        JsonNode[] row = {null};
        try {
          collector.start();
          Awaitility.await()
              .atMost(Duration.ofSeconds(120))
              .pollInterval(Duration.ofSeconds(1))
              .until(
                  () -> {
                    JsonNode rows = admin.get("/api/v1/admin/host-agents").json().path("data");
                    row[0] = rows.size() == 1 ? rows.get(0) : null;
                    return row[0] != null && row[0].path("up").asBoolean();
                  });
          Duration firstReport = Duration.between(started, Instant.now());
          long entity = Long.parseUnsignedLong(row[0].path("entity_id").asString());
          assertThat(row[0].path("agent_version").asString()).isEqualTo("0.166.0");
          if (desktop) {
            assertThat(row[0].path("host").asString()).isEqualTo("argos-e2e-host");
          }
          // two scrapes: CPU needs a difference; the process scraper's CPU needs two as well
          Awaitility.await()
              .atMost(Duration.ofSeconds(90))
              .pollInterval(Duration.ofSeconds(2))
              .until(
                  () ->
                      series(env, entity)
                          .containsAll(
                              List.of(
                                  "host_cpu_utilization",
                                  "host_memory_utilization",
                                  "host_load_5m_per_cpu",
                                  "host_network_receive_bytes",
                                  "host_process_count",
                                  "host_process_memory_rss_bytes",
                                  "host_agent_up")));
          assertThat(lastValue(env, entity, "host_agent_up")).isEqualTo(1.0);
          JsonNode detail =
              admin.get("/api/v1/hosts/" + Long.toUnsignedString(entity)).json().path("data");
          assertThat(detail.path("host").path("env").asString()).isEqualTo("e2e");
          assertThat(detail.path("processes").toString())
              .contains("\"process\":\"otelcol-contrib\"");
          assertThat(detail.path("cpu_count").asDouble()).isPositive();
          String logs = collector.getLogs();
          assertThat(logs)
              .doesNotContain("Unauthenticated")
              .doesNotContain("Partial success")
              .doesNotContain(token);

          Instant stopped = Instant.now();
          collector.stop();
          Instant[] zeroAt = {null};
          Awaitility.await()
              .atMost(DOWN_BOUND.plusSeconds(20))
              .pollInterval(Duration.ofSeconds(1))
              .until(() -> (zeroAt[0] = firstZero(env, entity, stopped)) != null);
          Duration down = Duration.between(stopped, zeroAt[0]);
          System.out.println(
              "[c336-e2e] first report "
                  + firstReport.toMillis()
                  + " ms after start, host_agent_up 0 "
                  + down.toMillis()
                  + " ms after stop (bound "
                  + DOWN_BOUND.toSeconds()
                  + " s), docker "
                  + (desktop ? "desktop" : "engine"));
          assertThat(down).isLessThanOrEqualTo(DOWN_BOUND);
        } finally {
          collector.stop();
        }
      }
    }
  }

  private static List<String> series(ServerTestEnvironment env, long entity) throws Exception {
    List<String> out = new ArrayList<>();
    try (Connection c = env.connect(PgAccount.OWNER);
        PreparedStatement ps =
            c.prepareStatement(
                "SELECT DISTINCT name FROM argos.metric_series WHERE entity_id = ?")) {
      ps.setLong(1, entity);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(rs.getString(1));
        }
      }
    }
    return out;
  }

  private static Double lastValue(ServerTestEnvironment env, long entity, String name) {
    String v =
        env.clickHouse(Account.READER)
            .scalar(
                "SELECT argMax(value, ts) FROM argos.metric_point WHERE entity_id = "
                    + Long.toUnsignedString(entity)
                    + " AND name = '"
                    + name
                    + "'")
            .strip();
    return v.isEmpty() ? null : Double.parseDouble(v);
  }

  /** The time (to the second) of the first host_agent_up = 0 point after {@code after}, or null. */
  private static Instant firstZero(ServerTestEnvironment env, long entity, Instant after) {
    String v =
        env.clickHouse(Account.READER)
            .scalar(
                "SELECT toUnixTimestamp(min(ts)) FROM argos.metric_point WHERE entity_id = "
                    + Long.toUnsignedString(entity)
                    + " AND name = 'host_agent_up' AND value = 0 AND ts >= toDateTime("
                    + after.getEpochSecond()
                    + ", 'UTC')")
            .strip();
    if (v.isEmpty() || v.equals("\\N") || v.equals("0")) {
      return null;
    }
    return Instant.ofEpochSecond(Long.parseLong(v));
  }
}

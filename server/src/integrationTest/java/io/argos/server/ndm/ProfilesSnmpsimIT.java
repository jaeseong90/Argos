/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.InternetProtocol;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import io.argos.server.auth.Role;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.TestUsers;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import tools.jackson.databind.JsonNode;

/**
 * T-SV-356: built-in vendor profiles end to end (ADR-0011 C-307, docs/24 sections 4 and 16.1) on
 * the real server with PostgreSQL and ClickHouse against the Argos snmpsim test image ({@code
 * test/ndm/snmpsim}, built from the self-generated recordings): a switch, a firewall, a load
 * balancer, a UPS and a server BMC, polled over SNMPv3 (SHA-256/AES-128, random passphrases, the
 * context name selects the recording). Each device gets its profile by sysObjectID, the profile's
 * metadata, its interfaces and hardware, and the profile's metrics.
 */
@Tag("integration")
@Tag("req:C-307")
class ProfilesSnmpsimIT {

  static final String BASE = "/api/v1/network";

  /** The representative devices: profile, device type, metadata and metrics that must appear. */
  private record Vendor(
      String profile,
      String type,
      String vendor,
      Map<String, String> metadata,
      int interfaces,
      List<String> metrics) {}

  private static final List<Vendor> VENDORS =
      List.of(
          new Vendor(
              "cisco-ios",
              "switch",
              "cisco",
              Map.of("os_version", "17.09.04a", "model", "SYNTH-C9300-24T"),
              7,
              List.of(
                  "snmp_cpu_utilization_percent",
                  "snmp_memory_utilization_percent",
                  "snmp_temperature_celsius",
                  "snmp_fan_status",
                  "snmp_psu_status",
                  "snmp_module_status",
                  "snmp_bgp_peer_state")),
          new Vendor(
              "fortinet-fortigate",
              "firewall",
              "fortinet",
              Map.of("os_version", "7.2.8", "serial", "FG100FTK00000001"),
              7,
              List.of(
                  "snmp_cpu_utilization_percent",
                  "snmp_memory_utilization_percent",
                  "snmp_storage_utilization_percent",
                  "snmp_firewall_sessions_active",
                  "snmp_ha_sync_ok",
                  "snmp_fortinet_sensor_status")),
          new Vendor(
              "f5-bigip",
              "load_balancer",
              "f5",
              Map.of("os_version", "16.1.4.1", "model", "BIG-IP i5800", "serial", "chs000001s"),
              5,
              List.of(
                  "snmp_cpu_utilization_percent",
                  "snmp_memory_utilization_percent",
                  "snmp_lb_vs_available",
                  "snmp_ha_role",
                  "snmp_ha_sync_ok",
                  "snmp_fan_status",
                  "snmp_psu_status")),
          new Vendor(
              "apc-ups",
              "ups",
              "apc",
              Map.of("model", "Smart-UPS 1500", "serial", "AS0000000001"),
              2,
              List.of(
                  "snmp_ups_on_battery",
                  "snmp_ups_battery_percent",
                  "snmp_ups_runtime_seconds",
                  "snmp_ups_load_percent",
                  "snmp_apc_battery_replace_needed")),
          new Vendor(
              "dell-idrac",
              "server",
              "dell",
              Map.of("model", "PowerEdge R750", "serial", "SYN0001", "os_version", "7.00.00.00"),
              2,
              List.of(
                  "snmp_dell_system_status",
                  "snmp_temperature_celsius",
                  "snmp_fan_speed_rpm",
                  "snmp_psu_status",
                  "snmp_psu_power_watts")));

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;
  private static GenericContainer<?> snmpsim;
  private static String auth;
  private static String priv;
  private static final Map<String, String> ENTITIES = new LinkedHashMap<>();

  @BeforeAll
  @SuppressWarnings("deprecation") // withDockerfilePath keeps test/ndm as the build context
  static void start() throws Exception {
    auth = NdmItData.secret("auth-");
    priv = NdmItData.secret("priv-");
    List<Integer> ports = new ArrayList<>();
    for (int i = 0; i < VENDORS.size(); i++) {
      ports.add(freeUdpPort(ports));
    }
    Path context =
        Path.of(System.getProperty("argos.repositoryRoot", "..")).resolve("test/ndm").normalize();
    ImageFromDockerfile image =
        new ImageFromDockerfile("argos-test/snmpsim", false)
            .withFileFromPath(".", context)
            .withDockerfilePath("snmpsim/Dockerfile");
    ExposedPort udp = new ExposedPort(1161, InternetProtocol.UDP);
    snmpsim =
        new GenericContainer<>(image)
            .withEnv("SNMPSIM_AUTH_KEY", auth)
            .withEnv("SNMPSIM_PRIV_KEY", priv)
            .withCreateContainerCmdModifier(
                cmd -> {
                  Ports bindings = new Ports();
                  for (int port : ports) {
                    bindings.add(
                        new PortBinding(Ports.Binding.bindIpAndPort("127.0.0.1", port), udp));
                  }
                  cmd.withExposedPorts(udp);
                  cmd.getHostConfig().withPortBindings(bindings).withMemory(256L << 20);
                })
            .waitingFor(Wait.forLogMessage("(?s).*argos-snmpsim: starting.*", 1))
            .withStartupTimeout(Duration.ofMinutes(10));
    snmpsim.start();

    env = ServerTestEnvironment.start();
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    p.put("argos.testing.ndm-allow-loopback", "true");
    server = ArgosTestServer.start(env, p);
    TestUsers users = new TestUsers(env);
    TestUsers.TestUser a = users.create(Role.ADMIN, o -> o.mustChangePassword(false));
    admin = server.client();
    assertThat(admin.login(a.username(), a.password()).status()).isEqualTo(200);

    for (int i = 0; i < VENDORS.size(); i++) {
      Vendor v = VENDORS.get(i);
      Map<String, Object> c = new LinkedHashMap<>();
      c.put("name", "snmpsim-" + v.profile());
      c.put("version", "v3");
      c.put("user", "auth-sha256");
      c.put("auth_protocol", "sha256");
      c.put("auth_passphrase", auth);
      c.put("priv_protocol", "aes128");
      c.put("priv_passphrase", priv);
      c.put("context_name", v.profile());
      c.put("scope", List.of("127.0.0.0/8"));
      ApiResponse cr = admin.post("/api/v1/admin/network/credentials", c);
      assertThat(cr.status()).as(cr.toString()).isEqualTo(201);
      String credential = cr.json().path("data").path("id").asString();
      Map<String, Object> d = new LinkedHashMap<>();
      d.put("address", "127.0.0.1");
      d.put("port", ports.get(i));
      d.put("name", v.profile());
      d.put("credential_id", credential);
      Map<String, Object> items = new LinkedHashMap<>();
      items.put("snmp_reachability", Map.of("enabled", true, "interval_seconds", 10));
      items.put("snmp_if_state", Map.of("enabled", true, "interval_seconds", 15));
      items.put("snmp_interfaces", Map.of("enabled", true, "interval_seconds", 15));
      items.put("snmp_health", Map.of("enabled", true, "interval_seconds", 15));
      d.put("items", items);
      ApiResponse dr = admin.post("/api/v1/admin/network/devices", d);
      assertThat(dr.status()).as(dr.toString()).isEqualTo(201);
      ENTITIES.put(v.profile(), dr.json().path("data").path("entity_id").asString());
    }
    for (Vendor v : VENDORS) {
      Awaitility.await(v.profile() + " up with its profile")
          .atMost(Duration.ofSeconds(180))
          .pollInterval(Duration.ofSeconds(2))
          .until(
              () -> {
                JsonNode d = detail(v.profile()).path("device");
                return "up".equals(d.path("state").asString())
                    && v.profile().equals(d.path("profile").asString())
                    && d.path("interfaces_total").asInt() == v.interfaces();
              });
    }
  }

  @AfterAll
  static void stop() {
    try {
      if (server != null) {
        server.close();
      }
      if (snmpsim != null) {
        snmpsim.stop();
      }
    } finally {
      if (env != null) {
        env.close();
      }
    }
  }

  @Test
  @DisplayName(
      "T-SV-356a switch (cisco-ios): profile by sysObjectID, vendor and type, IOS XE version and"
          + " chassis model, interfaces, hardware inventory, CPU, memory, environment, modules, BGP")
  void ciscoSwitch() {
    check(VENDORS.get(0));
  }

  @Test
  @DisplayName(
      "T-SV-356b firewall (fortinet-fortigate): FortiOS version and serial, CPU, memory, log disk,"
          + " sessions, HA sync, sensor alarms")
  void fortigateFirewall() {
    check(VENDORS.get(1));
  }

  @Test
  @DisplayName(
      "T-SV-356c load balancer (f5-bigip): TMOS version, model and serial, CPU, memory, virtual"
          + " server availability, failover role and sync, fans and power supplies")
  void f5LoadBalancer() {
    check(VENDORS.get(2));
  }

  @Test
  @DisplayName(
      "T-SV-356d UPS (apc-ups): model and serial, on battery, charge, runtime, load, battery"
          + " replacement")
  void apcUps() {
    check(VENDORS.get(3));
  }

  @Test
  @DisplayName(
      "T-SV-356e server BMC (dell-idrac): model, service tag and firmware, global status,"
          + " temperatures, fans, power supplies and their power")
  void dellIdrac() {
    check(VENDORS.get(4));
  }

  private static void check(Vendor v) {
    JsonNode d = detail(v.profile());
    JsonNode device = d.path("device");
    assertThat(device.path("profile").asString()).isEqualTo(v.profile());
    assertThat(device.path("vendor").asString()).isEqualTo(v.vendor());
    assertThat(device.path("type").asString()).isEqualTo(v.type());
    for (Map.Entry<String, String> m : v.metadata().entrySet()) {
      String actual =
          m.getKey().equals("serial")
              ? d.path("serial").asString()
              : device.path(m.getKey()).asString();
      assertThat(actual).as(v.profile() + " " + m.getKey()).isEqualTo(m.getValue());
    }
    JsonNode interfaces =
        admin
            .get(BASE + "/devices/" + ENTITIES.get(v.profile()) + "/interfaces?monitored=all")
            .json()
            .path("data");
    assertThat(interfaces.size()).as(v.profile() + " interfaces").isEqualTo(v.interfaces());
    for (String metric : v.metrics()) {
      Awaitility.await(v.profile() + " " + metric)
          .atMost(Duration.ofSeconds(120))
          .pollInterval(Duration.ofSeconds(2))
          .until(
              () -> {
                JsonNode values =
                    admin
                        .get("/api/v1/metrics/tag-values?name=" + metric + "&key=device")
                        .json()
                        .path("data");
                for (JsonNode n : values) {
                  if (v.profile().equals(n.asString())) {
                    return true;
                  }
                }
                return false;
              });
    }
    // SEC-120: the passphrases never reach the simulator's log (snmpsim prints USM keys at info).
    assertThat(snmpsim.getLogs()).doesNotContain(auth).doesNotContain(priv);
    JsonNode monitoring =
        admin.get(BASE + "/devices/" + ENTITIES.get(v.profile()) + "/monitoring").json();
    for (JsonNode item : monitoring.path("data").path("items")) {
      if (item.path("item").asString().equals("snmp_health")) {
        assertThat(item.path("status").asString()).as(v.profile() + " health item").isEqualTo("ok");
      }
    }
  }

  private static JsonNode detail(String profile) {
    return admin.get(BASE + "/devices/" + ENTITIES.get(profile)).json().path("data");
  }

  /** A UDP port free on loopback now (bound by Docker right after). */
  private static int freeUdpPort(List<Integer> taken) {
    for (int attempt = 0; attempt < 20; attempt++) {
      try (DatagramSocket s = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
        int port = s.getLocalPort();
        if (!taken.contains(port)) {
          return port;
        }
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
    throw new IllegalStateException("no free UDP port");
  }
}

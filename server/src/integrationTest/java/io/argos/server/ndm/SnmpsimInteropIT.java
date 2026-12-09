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
import org.jspecify.annotations.Nullable;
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
 * T-SV-302a~m: SNMPv3 interoperability of the poller (docs/24 sections 3.2 and 3.5, ADR-0011 C-307,
 * SEC-120) against an independent agent, the Argos snmpsim test image ({@code test/ndm/snmpsim}):
 * every authentication protocol, every privacy protocol including both AES-192/256 key extensions
 * (Blumenthal and Cisco/Reeder), with random passphrases per run. One device per simulator user,
 * each on its own loopback port of the same container; the server polls them and the connection
 * test names the other key extension when the chosen one does not decrypt.
 */
@Tag("integration")
@Tag("req:C-307")
@Tag("req:SEC-120")
class SnmpsimInteropIT {

  static final String BASE = "/api/v1/admin/network";

  /** A simulator user (test/ndm/snmpsim README) and the Argos protocol names that match it. */
  private record User(String id, String user, String auth, @Nullable String priv) {}

  private static final List<User> USERS =
      List.of(
          new User("T-SV-302a", "auth-md5", "md5", "aes128"),
          new User("T-SV-302b", "auth-sha1", "sha1", "aes128"),
          new User("T-SV-302c", "auth-sha224", "sha224", "aes128"),
          new User("T-SV-302d", "auth-sha256", "sha256", "aes128"),
          new User("T-SV-302e", "auth-sha384", "sha384", "aes128"),
          new User("T-SV-302f", "auth-sha512", "sha512", "aes128"),
          new User("T-SV-302g", "priv-des", "sha1", "des"),
          new User("T-SV-302h", "priv-aes128", "sha1", "aes128"),
          new User("T-SV-302i", "priv-aes192-blumenthal", "sha1", "aes192-blumenthal"),
          new User("T-SV-302j", "priv-aes256-blumenthal", "sha1", "aes256-blumenthal"),
          new User("T-SV-302k", "priv-aes192-cisco", "sha1", "aes192-cisco"),
          new User("T-SV-302l", "priv-aes256-cisco", "sha1", "aes256-cisco"),
          new User("authNoPriv", "authnopriv-sha256", "sha256", null));

  /** The recording every device reads (the v3 context name selects it). */
  private static final String CONTEXT = "cisco-ios";

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;
  private static GenericContainer<?> snmpsim;
  private static String auth;
  private static String priv;
  private static final List<Integer> PORTS = new ArrayList<>();
  private static final Map<String, String> ENTITIES = new LinkedHashMap<>();

  @BeforeAll
  @SuppressWarnings("deprecation") // withDockerfilePath keeps test/ndm as the build context
  static void start() {
    auth = NdmItData.secret("auth-");
    priv = NdmItData.secret("priv-");
    for (int i = 0; i < USERS.size() + 1; i++) {
      PORTS.add(freeUdpPort(PORTS));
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
                  for (int port : PORTS) {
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

    for (int i = 0; i < USERS.size(); i++) {
      User u = USERS.get(i);
      String credential = credential(u.user(), u.auth(), u.priv());
      Map<String, Object> d = new LinkedHashMap<>();
      d.put("address", "127.0.0.1");
      d.put("port", PORTS.get(i));
      d.put("name", "v3-" + u.user());
      d.put("credential_id", credential);
      d.put("items", Map.of("snmp_reachability", Map.of("enabled", true, "interval_seconds", 10)));
      ApiResponse dr = admin.post(BASE + "/devices", d);
      assertThat(dr.status()).as(dr.toString()).isEqualTo(201);
      ENTITIES.put(u.user(), dr.json().path("data").path("entity_id").asString());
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

  private static String credential(String user, String authProtocol, @Nullable String privacy) {
    Map<String, Object> c = new LinkedHashMap<>();
    c.put("name", "snmpsim-" + user + "-" + (privacy == null ? "nopriv" : privacy));
    c.put("version", "v3");
    c.put("user", user);
    c.put("auth_protocol", authProtocol);
    c.put("auth_passphrase", auth);
    if (privacy != null) {
      c.put("priv_protocol", privacy);
      c.put("priv_passphrase", priv);
    }
    c.put("context_name", CONTEXT);
    c.put("scope", List.of("127.0.0.0/8"));
    ApiResponse cr = admin.post(BASE + "/credentials", c);
    assertThat(cr.status()).as(cr.toString()).isEqualTo(201);
    return cr.json().path("data").path("id").asString();
  }

  @Test
  @DisplayName(
      "T-SV-302a T-SV-302b T-SV-302c T-SV-302d T-SV-302e T-SV-302f T-SV-302g T-SV-302h T-SV-302i"
          + " T-SV-302j T-SV-302k T-SV-302l every v3 authentication (md5 to sha512) and privacy"
          + " protocol (des, aes128, aes192/256 with the Blumenthal and the Cisco key extension),"
          + " and authNoPriv, polls the independent agent: the device is up with its sysName")
  void everyProtocolPolls() {
    for (User u : USERS) {
      String entity = ENTITIES.get(u.user());
      Awaitility.await(u.id() + " " + u.user() + " up")
          .atMost(Duration.ofSeconds(120))
          .pollInterval(Duration.ofSeconds(2))
          .until(
              () ->
                  "up"
                      .equals(
                          admin
                              .get("/api/v1/network/devices/" + entity)
                              .json()
                              .path("data")
                              .path("device")
                              .path("state")
                              .asString()));
      JsonNode device =
          admin.get("/api/v1/network/devices/" + entity).json().path("data").path("device");
      assertThat(device.path("sys_name").asString()).as(u.user()).isNotBlank();
    }
    // SEC-120: the passphrases never reach the simulator's log nor the server's answers.
    assertThat(snmpsim.getLogs()).doesNotContain(auth).doesNotContain(priv);
  }

  @Test
  @DisplayName(
      "T-SV-302m choosing the other AES key extension fails with usm_decryption_error and the"
          + " connection test names the extension that decrypts; the stored credential is not"
          + " changed")
  void otherKeyExtension() {
    for (String[] c :
        List.of(
            new String[] {"priv-aes256-cisco", "aes256-blumenthal", "aes256-cisco"},
            new String[] {"priv-aes192-blumenthal", "aes192-cisco", "aes192-blumenthal"})) {
      String credential = credential(c[0], "sha1", c[1]);
      ApiResponse test =
          admin.post(
              BASE + "/devices/test",
              Map.of(
                  "address",
                  "127.0.0.1",
                  "port",
                  PORTS.get(USERS.size()),
                  "credential_id",
                  credential));
      assertThat(test.status()).as(test.toString()).isEqualTo(200);
      JsonNode r = test.json().path("data");
      assertThat(r.path("ok").asBoolean()).as(r.toString()).isFalse();
      String reason = null;
      for (JsonNode step : r.path("steps")) {
        if (!step.path("ok").asBoolean()) {
          reason = step.path("reason").asString();
        }
      }
      assertThat(reason).as(r.toString()).isEqualTo("usm_decryption_error");
      assertThat(r.path("suggestion").asString()).as(r.toString()).isEqualTo(c[2]);
      assertThat(test.body()).doesNotContain(auth).doesNotContain(priv);
      JsonNode stored = admin.get(BASE + "/credentials/" + credential).json().path("data");
      assertThat(stored.path("priv_protocol").asString()).isEqualTo(c[1]);
    }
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

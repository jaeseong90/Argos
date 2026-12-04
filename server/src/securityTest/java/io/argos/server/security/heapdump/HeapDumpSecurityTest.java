/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.security.heapdump;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.ByteString;
import io.argos.proto.v1.ArtifactChunk;
import io.argos.proto.v1.ArtifactData;
import io.argos.proto.v1.ArtifactEnd;
import io.argos.proto.v1.ArtifactHeader;
import io.argos.proto.v1.ArtifactKind;
import io.argos.proto.v1.ArtifactTrailer;
import io.argos.proto.v1.Command;
import io.argos.proto.v1.CommandResult;
import io.argos.proto.v1.CommandType;
import io.argos.proto.v1.ServerMessage;
import io.argos.server.auth.Role;
import io.argos.server.secrets.MasterKey;
import io.argos.server.secrets.MasterKeyRing;
import io.argos.server.secrets.SecretField;
import io.argos.server.security.SecuritySuiteAccess;
import io.argos.server.storage.postgres.secrets.SecretsRekeyService;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.alert.TestMasterKey;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.AuditLog;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.fakeagent.AgentChannels;
import io.argos.server.testing.fakeagent.AgentTokens;
import io.argos.server.testing.fakeagent.CommandReplies;
import io.argos.server.testing.fakeagent.FakeAgent;
import io.argos.server.testing.fakeagent.HelloResult;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import java.util.zip.Deflater;
import java.util.zip.GZIPOutputStream;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * SEC-94 (ADR-0010 C-282 (3)): heap dumps are for administrators only, travel only on an
 * authenticated session of the instance they were asked of, are stored encrypted, are downloaded
 * with {@code no-store} as an attachment, and survive a master key rotation ({@code secrets rekey}
 * re-wraps their data keys; a server with the new key alone serves them). Real login sessions, the
 * real gRPC listener over TLS, a protocol-level fake agent.
 */
@Tag("req:SEC-94")
@Tag("req:SEC-21")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class HeapDumpSecurityTest {

  private static final String SENTINEL = "ARGOS_SEED_heapsec" + Long.toHexString(System.nanoTime());
  private static final Duration WAIT = Duration.ofSeconds(20);

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ManagedChannel channel;
  private static TestMasterKey key;
  private static Path dir;
  private static final Map<Role, ApiTestClient> CLIENTS = new EnumMap<>(Role.class);
  private static String appName;
  private static AgentTokens.IssuedToken token;
  private static AgentTokens.IssuedToken otherToken;
  private static FakeAgent agent;
  private static UUID stored;
  private static byte[] storedGzip;
  private static final List<FakeAgent> AGENTS = new ArrayList<>();

  @BeforeAll
  static void start() throws Exception {
    env = SecuritySuiteAccess.environment();
    dir = Files.createTempDirectory("argos-heapdump-security");
    key = TestMasterKey.create(dir);
    server = ArgosTestServer.start(env, properties(key));
    channel = AgentChannels.tls("localhost", server.collectorPort(), env.collectorCaCertificate());
    for (Role role : List.of(Role.VIEWER, Role.OPERATOR, Role.ADMIN)) {
      CLIENTS.put(role, login(server, role));
    }
    appName = "heap-sec-" + Long.toHexString(System.nanoTime());
    try (Connection c = env.connect(PgAccount.APP)) {
      int appId = AgentTokens.ensureApp(c, appName, "prod");
      token = AgentTokens.issue(c, appId);
      int otherApp = AgentTokens.ensureApp(c, appName + "-other", "prod");
      otherToken = AgentTokens.issue(c, otherApp);
    }
    agent = agent(token, appName, "main");
  }

  @AfterAll
  static void stop() throws Exception {
    AGENTS.forEach(FakeAgent::close);
    if (channel != null) {
      channel.shutdownNow();
    }
    if (server != null) {
      server.close();
    }
    String log = Files.readString(SecuritySuiteAccess.logFile(), StandardCharsets.UTF_8);
    assertThat(log).as("server log").doesNotContain(SENTINEL);
  }

  private static Map<String, Object> properties(TestMasterKey masterKey) {
    Map<String, Object> p = new LinkedHashMap<>();
    p.put(masterKey.property(), masterKey.file().toString());
    p.put("argos.artifacts.dir", dir.resolve("artifacts").toString());
    p.put("argos.ratelimit.login-per-ip-per-minute", "100000");
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    return p;
  }

  private static ApiTestClient login(ArgosTestServer on, Role role) {
    TestUsers.TestUser user = new TestUsers(env).create(role, o -> o.mustChangePassword(false));
    ApiTestClient client = on.client();
    ApiResponse r = client.login(user.username(), user.password());
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return client;
  }

  private static FakeAgent agent(AgentTokens.IssuedToken t, String app, String suffix) {
    FakeAgent a =
        FakeAgent.builder(channel)
            .token(t.token())
            .appName(app)
            .instanceName(app + "-" + suffix + ":8080")
            .onCommand(HeapDumpSecurityTest::acknowledge)
            .build();
    AGENTS.add(a);
    HelloResult hello = a.connect();
    assertThat(hello.accepted()).as(hello.toString()).isTrue();
    return a;
  }

  private static List<CommandResult> acknowledge(Command command) {
    return command.getType() == CommandType.HEAP_DUMP
        ? CommandReplies.json(command, "{\"state\":\"dumping\"}", false, 1)
        : CommandReplies.rejected(command);
  }

  private static ApiResponse requestAs(Role role, int instanceId) {
    return CLIENTS
        .get(role)
        .post("/api/v1/instances/" + instanceId + "/commands", "{\"type\":\"heap_dump\"}");
  }

  private static String status(UUID id) throws Exception {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement st =
            c.prepareStatement("SELECT status FROM argos.heap_dumps WHERE command_id = ?")) {
      st.setObject(1, id);
      try (ResultSet rs = st.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static void awaitStatus(UUID id, String expected) {
    Awaitility.await()
        .atMost(WAIT.toMillis(), TimeUnit.MILLISECONDS)
        .pollInterval(100, TimeUnit.MILLISECONDS)
        .untilAsserted(() -> assertThat(status(id)).isEqualTo(expected));
  }

  private static byte[] gzipStored(byte[] plain) throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (GZIPOutputStream gz =
        new GZIPOutputStream(out) {
          {
            def.setLevel(Deflater.NO_COMPRESSION);
          }
        }) {
      gz.write(plain);
    }
    return out.toByteArray();
  }

  private static FakeAgent.ArtifactResult upload(
      FakeAgent from, FakeAgent.CallSpec spec, UUID id, byte[] gz) throws Exception {
    FakeAgent.ArtifactCall call = from.uploadArtifact(spec);
    call.send(
        ArtifactChunk.newBuilder()
            .setHeader(
                ArtifactHeader.newBuilder()
                    .setCommandId(id.toString())
                    .setKind(ArtifactKind.ARTIFACT_KIND_HEAP_DUMP)
                    .setContentEncoding("gzip")
                    .setSourceBytes(gz.length))
            .build());
    call.send(
        ArtifactChunk.newBuilder()
            .setData(
                ArtifactData.newBuilder()
                    .setData(ByteString.copyFrom(gz))
                    .setSourceOffset(gz.length))
            .build());
    call.send(
        ArtifactChunk.newBuilder()
            .setTrailer(
                ArtifactTrailer.newBuilder()
                    .setEnd(ArtifactEnd.ARTIFACT_END_COMPLETE)
                    .setEncodedBytes(gz.length)
                    .setSha256(
                        ByteString.copyFrom(MessageDigest.getInstance("SHA-256").digest(gz))))
            .build());
    call.complete();
    return call.await(WAIT);
  }

  // --- tests -------------------------------------------------------------------------------------

  @Test
  @Order(1)
  @DisplayName(
      "T-SEC-94a viewer and operator are refused the heap dump command (403, never delivered,"
          + " COMMAND_REJECTED forbidden); an administrator's request is accepted and audited"
          + " HEAP_DUMP_REQUESTED")
  void onlyAdministratorsRequest() throws Exception {
    for (Role role : List.of(Role.VIEWER, Role.OPERATOR)) {
      ApiResponse r = requestAs(role, agent.instanceId());
      assertThat(r.status()).as(role + " " + r).isEqualTo(403);
    }
    assertThat(agent.serverMessages().stream().filter(ServerMessage::hasCommand)).isEmpty();
    ApiResponse accepted = requestAs(Role.ADMIN, agent.instanceId());
    assertThat(accepted.status()).as(accepted.toString()).isEqualTo(202);
    stored = UUID.fromString(accepted.json().path("data").path("command_id").asString());
    assertThat(
            agent.awaitServerMessage(
                m -> m.hasCommand() && m.getCommand().getType() == CommandType.HEAP_DUMP, WAIT))
        .isPresent();
    awaitStatus(stored, "dumping");
    assertThat(AuditLog.rows(env, "HEAP_DUMP_REQUESTED"))
        .anySatisfy(row -> assertThat(row.targetId()).isEqualTo(stored.toString()));
    assertThat(
            AuditLog.rows(env, "COMMAND_REJECTED").stream()
                .filter(row -> "forbidden".equals(row.reason()))
                .filter(row -> row.after() != null && row.after().contains("heap_dump")))
        .as("the operator's refusal (the viewer is stopped by the role layer before the router)")
        .isNotEmpty();
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SEC-94b only the session of the instance that was asked may upload: another"
          + " application's token is PERMISSION_DENIED or FAILED_PRECONDITION, no token is"
          + " UNAUTHENTICATED; the instance's own upload is stored encrypted (no sentinel on disk)")
  void uploadsBoundToTheSession() throws Exception {
    byte[] plain =
        ("JAVA PROFILE 1.0.2\0" + SENTINEL + "x".repeat(10_000))
            .getBytes(StandardCharsets.ISO_8859_1);
    storedGzip = gzipStored(plain);
    FakeAgent foreign = agent(otherToken, appName + "-other", "foreign");
    FakeAgent.ArtifactResult otherSession =
        upload(foreign, FakeAgent.CallSpec.defaults(), stored, storedGzip);
    assertThat(otherSession.status().getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION);
    FakeAgent.ArtifactResult stolenSession =
        upload(
            foreign,
            FakeAgent.CallSpec.defaults().withSession(agent.instanceId(), agent.sessionId()),
            stored,
            storedGzip);
    assertThat(stolenSession.status().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
    FakeAgent.ArtifactResult anonymous =
        upload(agent, FakeAgent.CallSpec.defaults().withoutToken(), stored, storedGzip);
    assertThat(anonymous.status().getCode()).isEqualTo(Status.Code.UNAUTHENTICATED);
    assertThat(status(stored)).isEqualTo("dumping");

    FakeAgent.ArtifactResult own = upload(agent, FakeAgent.CallSpec.defaults(), stored, storedGzip);
    assertThat(own.status().isOk()).as(own.status().toString()).isTrue();
    awaitStatus(stored, "available");
    try (Stream<Path> files = Files.list(dir.resolve("artifacts"))) {
      for (Path file : files.toList()) {
        String text = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
        assertThat(text).as(file.toString()).doesNotContain(SENTINEL);
      }
    }
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SEC-94c the heap dump endpoints are for administrators: viewer and operator 403 on list,"
          + " read, download and delete; an administrator downloads an attachment with no-store"
          + " and nosniff, audited HEAP_DUMP_DOWNLOADED; unknown ids 404, malformed ids 400")
  void endpointsAreAdministratorOnly() {
    List<String> reads =
        List.of(
            "/api/v1/instances/" + agent.instanceId() + "/heap-dumps",
            "/api/v1/heap-dumps/" + stored,
            "/api/v1/heap-dumps/" + stored + "/download");
    for (Role role : List.of(Role.VIEWER, Role.OPERATOR)) {
      for (String path : reads) {
        assertThat(CLIENTS.get(role).get(path).status()).as(role + " " + path).isEqualTo(403);
      }
      assertThat(CLIENTS.get(role).delete("/api/v1/heap-dumps/" + stored).status())
          .as(role + " delete")
          .isEqualTo(403);
    }
    ApiTestClient admin = CLIENTS.get(Role.ADMIN);
    for (String path : reads.subList(0, 2)) {
      ApiResponse r = admin.get(path);
      assertThat(r.status()).as(path).isEqualTo(200);
      assertThat(r.header("Cache-Control").orElse("")).contains("no-store");
    }
    ApiTestClient.BinaryResponse download = admin.getBinary(reads.get(2));
    assertThat(download.status()).isEqualTo(200);
    assertThat(download.body()).isEqualTo(storedGzip);
    assertThat(download.header("Cache-Control").orElse("")).contains("no-store");
    assertThat(download.header("X-Content-Type-Options").orElse("")).isEqualTo("nosniff");
    assertThat(download.header("Content-Disposition").orElse("")).startsWith("attachment;");
    assertThat(AuditLog.rows(env, "HEAP_DUMP_DOWNLOADED"))
        .anySatisfy(row -> assertThat(row.targetId()).isEqualTo(stored.toString()));
    assertThat(admin.get("/api/v1/heap-dumps/" + UUID.randomUUID()).status()).isEqualTo(404);
    assertThat(admin.get("/api/v1/heap-dumps/not-a-uuid").status()).isEqualTo(400);
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-SEC-94d secrets rekey re-wraps the heap dump's data key under the new master key (the"
          + " file is not re-encrypted); a server with the new key alone downloads the same bytes")
  void rekey() throws Exception {
    server.close();
    server = null;
    TestMasterKey newKey = TestMasterKey.create(dir);
    MasterKeyRing ring =
        MasterKeyRing.of(MasterKey.parse(newKey.hex()), List.of(MasterKey.parse(key.hex())));
    String newKid = MasterKey.parse(newKey.hex()).kid();
    try (Connection c = env.connect(PgAccount.APP)) {
      SecretsRekeyService.over(c, ring).rekey(10, SecretsRekeyService.Progress.NONE);
      try (PreparedStatement st =
          c.prepareStatement("SELECT key_enc FROM argos.heap_dumps WHERE command_id = ?")) {
        st.setObject(1, stored);
        try (ResultSet rs = st.executeQuery()) {
          assertThat(rs.next()).isTrue();
          assertThat(SecretField.kidOf(SecretField.envelope(rs.getBytes(1)))).isEqualTo(newKid);
        }
      }
    } finally {
      ring.destroy();
    }
    Files.delete(key.file());
    server = ArgosTestServer.start(env, properties(newKey));
    ApiTestClient admin = login(server, Role.ADMIN);
    ApiTestClient.BinaryResponse download =
        admin.getBinary("/api/v1/heap-dumps/" + stored + "/download");
    assertThat(download.status()).isEqualTo(200);
    assertThat(download.body()).isEqualTo(storedGzip);
  }
}

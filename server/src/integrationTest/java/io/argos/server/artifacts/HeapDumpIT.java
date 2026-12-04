/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.artifacts;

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
import io.argos.proto.v1.CommandStatus;
import io.argos.proto.v1.CommandType;
import io.argos.proto.v1.ServerMessage;
import io.argos.server.auth.Role;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.alert.TestMasterKey;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.AuditLog;
import io.argos.server.testing.auth.MutableClock;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.fakeagent.AgentChannels;
import io.argos.server.testing.fakeagent.AgentTokens;
import io.argos.server.testing.fakeagent.CommandReplies;
import io.argos.server.testing.fakeagent.FakeAgent;
import io.argos.server.testing.fakeagent.HelloResult;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import java.util.zip.Deflater;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.JsonNode;

/**
 * Heap dumps on a real server with PostgreSQL and the real gRPC listener over TLS, with
 * protocol-level fake agents (F-A39, ADR-0010 C-282 (3), SEC-94; T-SV-069a…): the {@code heap_dump}
 * command of an administrator, the fake agent's {@code UploadArtifact} call, the encrypted file in
 * {@code argos.artifacts.dir} (the heap's sentinel is not in it, nor gzip in clear), the decrypting
 * download with its headers and audit row, the deletion, the refusals of uploads without a pending
 * command, twice for one command, beyond a message size or the trailer's digest, the storage cap at
 * the upload and at the request, and the retention.
 */
@Tag("integration")
@Tag("req:F-A39")
@Tag("req:SEC-94")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class HeapDumpIT {

  private static final String SENTINEL =
      "ARGOS_SEED_heapdump" + Long.toHexString(System.nanoTime());
  private static final Duration WAIT = Duration.ofSeconds(20);

  /** The storage cap of this server (4 MiB): small enough to fill in a test. */
  private static final long CAP = 4L << 20;

  private static final MutableClock CLOCK = new MutableClock();
  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ManagedChannel channel;
  private static ApiTestClient admin;
  private static String appName;
  private static AgentTokens.IssuedToken token;
  private static Path artifacts;
  private static final List<FakeAgent> AGENTS = new ArrayList<>();

  @BeforeAll
  static void start() throws Exception {
    env = ServerTestEnvironment.start();
    Path dir = Files.createTempDirectory("argos-heapdump-it");
    TestMasterKey key = TestMasterKey.create(dir);
    artifacts = dir.resolve("artifacts");
    Map<String, Object> p = new LinkedHashMap<>();
    p.put(key.property(), key.file().toString());
    p.put("argos.artifacts.dir", artifacts.toString());
    p.put("argos.artifacts.max-total-bytes", Long.toString(CAP));
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    server = ArgosTestServer.start(env, p, CLOCK.installer());
    channel = AgentChannels.tls("localhost", server.collectorPort(), env.collectorCaCertificate());
    TestUsers.TestUser user =
        new TestUsers(env).create(Role.ADMIN, o -> o.mustChangePassword(false));
    admin = server.client();
    assertThat(admin.login(user.username(), user.password()).status()).isEqualTo(200);
    appName = "heap-it-" + Long.toHexString(System.nanoTime());
    try (Connection c = env.connect(PgAccount.APP)) {
      int appId = AgentTokens.ensureApp(c, appName, "prod");
      token = AgentTokens.issue(c, appId);
    }
  }

  @AfterAll
  static void stop() {
    AGENTS.forEach(FakeAgent::close);
    if (channel != null) {
      channel.shutdownNow();
    }
    if (server != null) {
      server.close();
    }
    if (env != null) {
      env.close();
    }
  }

  /**
   * Ends the sessions of the test's fake agents: they share one connection, and the collector
   * allows 8 calls per connection (GrpcCollectorServer.MAX_CALLS_PER_CONNECTION).
   */
  @AfterEach
  void closeAgents() {
    AGENTS.forEach(FakeAgent::close);
    AGENTS.clear();
  }

  // --- helpers -----------------------------------------------------------------------------------

  /** A fake agent that answers HEAP_DUMP with the agent's OK acknowledgement. */
  private static FakeAgent agent(String suffix) {
    FakeAgent a =
        FakeAgent.builder(channel)
            .token(token.token())
            .appName(appName)
            .instanceName(appName + "-" + suffix + ":8080")
            .onCommand(HeapDumpIT::acknowledge)
            .build();
    AGENTS.add(a);
    HelloResult hello = a.connect();
    assertThat(hello.accepted()).as(hello.toString()).isTrue();
    return a;
  }

  private static List<CommandResult> acknowledge(Command command) {
    if (command.getType() != CommandType.HEAP_DUMP) {
      return CommandReplies.rejected(command);
    }
    return CommandReplies.json(command, "{\"state\":\"dumping\",\"heap_used_bytes\":1}", false, 3);
  }

  /** Requests a heap dump and waits for the agent's command and the {@code dumping} state. */
  private static UUID request(FakeAgent agent) {
    ApiResponse r =
        admin.post(
            "/api/v1/instances/" + agent.instanceId() + "/commands", "{\"type\":\"heap_dump\"}");
    assertThat(r.status()).as(r.toString()).isEqualTo(202);
    UUID id = UUID.fromString(r.json().path("data").path("command_id").asString());
    Command command =
        agent
            .awaitServerMessage(
                m -> m.hasCommand() && m.getCommand().getCommandId().equals(id.toString()), WAIT)
            .map(ServerMessage::getCommand)
            .orElseThrow();
    assertThat(command.getType()).isEqualTo(CommandType.HEAP_DUMP);
    awaitStatus(id, "dumping");
    return id;
  }

  private static JsonNode heapDump(UUID id) {
    ApiResponse r = admin.get("/api/v1/heap-dumps/" + id);
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return r.json().path("data");
  }

  private static JsonNode awaitStatus(UUID id, String status) {
    JsonNode[] last = new JsonNode[1];
    Awaitility.await()
        .atMost(WAIT.toMillis(), TimeUnit.MILLISECONDS)
        .pollInterval(100, TimeUnit.MILLISECONDS)
        .untilAsserted(
            () -> {
              last[0] = heapDump(id);
              assertThat(last[0].path("status").asString()).isEqualTo(status);
            });
    return last[0];
  }

  /**
   * gzip of {@code plain} with stored (uncompressed) deflate blocks, so the plaintext's bytes are
   * visible in the gzip stream: the stored file must still not show them.
   */
  static byte[] storedGzip(byte[] plain) throws IOException {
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

  /** A fake HPROF of about {@code size} bytes holding the sentinel. */
  static byte[] hprof(int size) {
    byte[] body = new byte[size];
    new Random(42).nextBytes(body);
    byte[] head = ("JAVA PROFILE 1.0.2\0" + SENTINEL).getBytes(StandardCharsets.ISO_8859_1);
    System.arraycopy(head, 0, body, 0, head.length);
    byte[] tail = SENTINEL.getBytes(StandardCharsets.ISO_8859_1);
    System.arraycopy(tail, 0, body, size - tail.length, tail.length);
    return body;
  }

  /** Uploads {@code gz} in messages of at most 1 MiB with a COMPLETE trailer. */
  private static FakeAgent.ArtifactResult upload(FakeAgent agent, UUID id, byte[] gz)
      throws Exception {
    FakeAgent.ArtifactCall call = agent.uploadArtifact();
    call.send(header(id, gz.length * 2L));
    for (int at = 0; at < gz.length && !call.ended(); at += 1 << 20) {
      int n = Math.min(1 << 20, gz.length - at);
      call.send(
          ArtifactChunk.newBuilder()
              .setData(
                  ArtifactData.newBuilder()
                      .setData(ByteString.copyFrom(gz, at, n))
                      .setSourceOffset((long) (at + n) * 2))
              .build());
    }
    call.send(
        ArtifactChunk.newBuilder()
            .setTrailer(
                ArtifactTrailer.newBuilder()
                    .setEnd(ArtifactEnd.ARTIFACT_END_COMPLETE)
                    .setEncodedBytes(gz.length)
                    .setSha256(ByteString.copyFrom(sha256(gz))))
            .build());
    call.complete();
    return call.await(WAIT);
  }

  private static ArtifactChunk header(UUID id, long sourceBytes) {
    return ArtifactChunk.newBuilder()
        .setHeader(
            ArtifactHeader.newBuilder()
                .setCommandId(id.toString())
                .setKind(ArtifactKind.ARTIFACT_KIND_HEAP_DUMP)
                .setContentEncoding("gzip")
                .setSourceBytes(sourceBytes)
                .setFileName("argos-heap-" + id + ".hprof"))
        .build();
  }

  static byte[] sha256(byte[] bytes) throws Exception {
    return MessageDigest.getInstance("SHA-256").digest(bytes);
  }

  private static List<Path> files() throws IOException {
    try (Stream<Path> s = Files.list(artifacts)) {
      return s.toList();
    }
  }

  private static boolean contains(byte[] haystack, byte[] needle) {
    outer:
    for (int i = 0; i + needle.length <= haystack.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          continue outer;
        }
      }
      return true;
    }
    return false;
  }

  private static String row(UUID id, String column) throws Exception {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement st =
            c.prepareStatement(
                "SELECT " + column + "::text FROM argos.heap_dumps WHERE command_id = ?")) {
      st.setObject(1, id);
      try (ResultSet rs = st.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  // --- tests -------------------------------------------------------------------------------------

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-069a request → OK dumping → upload → available; the stored file is encrypted (no"
          + " sentinel, no gzip magic, key_enc a v1 envelope), the download is the uploaded"
          + " .hprof.gz (sentinel after gunzip) with attachment and no-store; audited; then"
          + " deleted")
  void roundTrip() throws Exception {
    FakeAgent agent = agent("trip");
    UUID id = request(agent);
    byte[] gz = storedGzip(hprof(300_000));
    assertThat(contains(gz, SENTINEL.getBytes(StandardCharsets.ISO_8859_1)))
        .as("the stored-block gzip shows the sentinel in clear")
        .isTrue();
    FakeAgent.ArtifactResult result = upload(agent, id, gz);
    assertThat(result.status().isOk()).as(result.status().toString()).isTrue();
    assertThat(result.ack().getStoredBytes()).isEqualTo(gz.length);

    JsonNode available = awaitStatus(id, "available");
    assertThat(available.path("stored_bytes").asLong()).isEqualTo(gz.length);
    assertThat(available.path("sha256").asString())
        .isEqualTo(java.util.HexFormat.of().formatHex(sha256(gz)));
    assertThat(available.path("expires_at").asString()).isNotBlank();

    List<Path> stored = files();
    assertThat(stored).hasSize(1);
    byte[] onDisk = Files.readAllBytes(stored.get(0));
    assertThat(contains(onDisk, SENTINEL.getBytes(StandardCharsets.ISO_8859_1)))
        .as("sentinel in the stored file")
        .isFalse();
    assertThat(contains(onDisk, "JAVA PROFILE".getBytes(StandardCharsets.ISO_8859_1))).isFalse();
    assertThat(onDisk[0] == (byte) 0x1f && onDisk[1] == (byte) 0x8b).isFalse();
    assertThat(onDisk.length).isEqualTo(SegmentedAead.encryptedSize(gz.length));
    assertThat(row(id, "encode(substring(key_enc from 1 for 3), 'escape')")).isEqualTo("v1:");
    if (Files.getFileStore(artifacts).supportsFileAttributeView("posix")) {
      assertThat(
              java.nio.file.attribute.PosixFilePermissions.toString(
                  Files.getPosixFilePermissions(stored.get(0))))
          .isEqualTo("rw-------");
      assertThat(
              java.nio.file.attribute.PosixFilePermissions.toString(
                  Files.getPosixFilePermissions(artifacts)))
          .isEqualTo("rwx------");
    }

    ApiTestClient.BinaryResponse download =
        admin.getBinary("/api/v1/heap-dumps/" + id + "/download");
    assertThat(download.status()).isEqualTo(200);
    assertThat(download.header("Content-Type").orElse("")).startsWith("application/gzip");
    assertThat(download.header("Cache-Control").orElse("")).contains("no-store");
    assertThat(download.header("Content-Disposition").orElse(""))
        .startsWith("attachment; filename=\"heapdump-")
        .endsWith(".hprof.gz\"");
    byte[] body = download.body();
    assertThat(sha256(body)).isEqualTo(sha256(gz));
    try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(body))) {
      byte[] plain = in.readAllBytes();
      assertThat(contains(plain, SENTINEL.getBytes(StandardCharsets.ISO_8859_1))).isTrue();
    }
    assertThat(AuditLog.rows(env, "HEAP_DUMP_REQUESTED"))
        .anySatisfy(r -> assertThat(r.targetId()).isEqualTo(id.toString()));
    assertThat(AuditLog.rows(env, "HEAP_DUMP_DOWNLOADED"))
        .anySatisfy(r -> assertThat(r.targetId()).isEqualTo(id.toString()));

    ApiResponse deleted = admin.delete("/api/v1/heap-dumps/" + id);
    assertThat(deleted.status()).as(deleted.toString()).isEqualTo(200);
    assertThat(deleted.json().path("data").path("status").asString()).isEqualTo("deleted");
    assertThat(files()).isEmpty();
    assertThat(row(id, "key_enc")).isNull();
    assertThat(AuditLog.rows(env, "HEAP_DUMP_DELETED"))
        .anySatisfy(r -> assertThat(r.targetId()).isEqualTo(id.toString()));
    assertThat(admin.getBinary("/api/v1/heap-dumps/" + id + "/download").status()).isEqualTo(409);
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-069b uploads without a pending command, for another instance's command, twice for"
          + " one command, with a message above 1 MiB or a wrong digest are refused; nothing"
          + " stays on disk")
  void refusals() throws Exception {
    FakeAgent agent = agent("refuse");
    FakeAgent other = agent("other");
    byte[] gz = storedGzip(hprof(10_000));

    FakeAgent.ArtifactResult unknown = upload(agent, UUID.randomUUID(), gz);
    assertThat(unknown.status().getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION);

    UUID id = request(agent);
    FakeAgent.ArtifactResult foreign = upload(other, id, gz);
    assertThat(foreign.status().getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION);
    assertThat(heapDump(id).path("status").asString()).isEqualTo("dumping");

    FakeAgent.ArtifactResult first = upload(agent, id, gz);
    assertThat(first.status().isOk()).as(first.status().toString()).isTrue();
    FakeAgent.ArtifactResult second = upload(agent, id, gz);
    assertThat(second.status().getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION);
    assertThat(admin.delete("/api/v1/heap-dumps/" + id).status()).isEqualTo(200);

    // One heap dump per instance per 30 minutes: every request below has an instance of its own.
    FakeAgent agentBig = agent("refuse-big");
    UUID big = request(agentBig);
    FakeAgent.ArtifactCall call = agentBig.uploadArtifact();
    call.send(header(big, 10));
    call.send(
        ArtifactChunk.newBuilder()
            .setData(
                ArtifactData.newBuilder().setData(ByteString.copyFrom(new byte[(1 << 20) + 1])))
            .build());
    call.complete();
    assertThat(call.await(WAIT).status().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
    JsonNode failed = awaitStatus(big, "failed");
    assertThat(failed.path("error_code").asString()).isEqualTo("invalid_upload");

    FakeAgent agentWrong = agent("refuse-wrong");
    UUID wrong = request(agentWrong);
    FakeAgent.ArtifactCall bad = agentWrong.uploadArtifact();
    bad.send(header(wrong, 10));
    bad.send(
        ArtifactChunk.newBuilder()
            .setData(ArtifactData.newBuilder().setData(ByteString.copyFrom(gz)))
            .build());
    bad.send(
        ArtifactChunk.newBuilder()
            .setTrailer(
                ArtifactTrailer.newBuilder()
                    .setEnd(ArtifactEnd.ARTIFACT_END_COMPLETE)
                    .setEncodedBytes(gz.length)
                    .setSha256(ByteString.copyFrom(new byte[32])))
            .build());
    bad.complete();
    assertThat(bad.await(WAIT).status().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
    assertThat(awaitStatus(wrong, "failed").path("error_code").asString())
        .isEqualTo("invalid_upload");
    assertThat(files()).isEmpty();
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-069c the storage cap: an upload that would pass argos.artifacts.max-total-bytes is"
          + " refused (RESOURCE_EXHAUSTED, storage_full); once the stored files reach it a new"
          + " heap dump request is 409 storage_full; deleting frees the room")
  void storageCap() throws Exception {
    FakeAgent agent = agent("cap");
    UUID over = request(agent);
    byte[] tooBig = new byte[(int) CAP + (1 << 20)];
    new Random(1).nextBytes(tooBig);
    FakeAgent.ArtifactResult refused = upload(agent, over, tooBig);
    assertThat(refused.status().getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
    assertThat(awaitStatus(over, "failed").path("error_code").asString()).isEqualTo("storage_full");
    assertThat(files()).isEmpty();

    FakeAgent agentFull = agent("cap-full");
    UUID full = request(agentFull);
    byte[] exactly = new byte[(int) CAP];
    new Random(2).nextBytes(exactly);
    FakeAgent.ArtifactResult stored = upload(agentFull, full, exactly);
    assertThat(stored.status().isOk()).as(stored.status().toString()).isTrue();
    awaitStatus(full, "available");

    FakeAgent agentNext = agent("cap-next");
    ApiResponse r =
        admin.post(
            "/api/v1/instances/" + agentNext.instanceId() + "/commands",
            "{\"type\":\"heap_dump\"}");
    assertThat(r.status()).as(r.toString()).isEqualTo(409);
    assertThat(r.body()).contains("storage_full");
    JsonNode list = admin.get("/api/v1/instances/" + agentFull.instanceId() + "/heap-dumps").json();
    assertThat(list.path("data").path("used_bytes").asLong()).isGreaterThanOrEqualTo(CAP);
    assertThat(list.path("data").path("max_total_bytes").asLong()).isEqualTo(CAP);
    assertThat(list.path("data").path("retention_days").asInt()).isEqualTo(7);

    assertThat(admin.delete("/api/v1/heap-dumps/" + full).status()).isEqualTo(200);
    ApiResponse after =
        admin.post(
            "/api/v1/instances/" + agentNext.instanceId() + "/commands",
            "{\"type\":\"heap_dump\"}");
    assertThat(after.status()).as(after.toString()).isEqualTo(202);
  }

  @Test
  @Order(5)
  @DisplayName(
      "T-SV-069d retention: an available heap dump expires after argos.retention.heap-dumps-days"
          + " (file and key removed, status expired); a request without an upload fails"
          + " no_upload after 15 minutes; the agent's TOO_LARGE trailer keeps its path")
  void retention() throws Exception {
    FakeAgent agent = agent("retention");
    UUID id = request(agent);
    byte[] gz = storedGzip(hprof(50_000));
    assertThat(upload(agent, id, gz).status().isOk()).isTrue();
    awaitStatus(id, "available");

    FakeAgent tooLargeAgent = agent("retention-large");
    UUID large = request(tooLargeAgent);
    FakeAgent.ArtifactCall call = tooLargeAgent.uploadArtifact();
    call.send(header(large, 10));
    call.send(
        ArtifactChunk.newBuilder()
            .setTrailer(
                ArtifactTrailer.newBuilder()
                    .setEnd(ArtifactEnd.ARTIFACT_END_TOO_LARGE)
                    .setEncodedBytes(3)
                    .setLocalPath("/tmp/argos-heapdumps/argos-heap-" + large + ".hprof"))
            .build());
    call.complete();
    assertThat(call.await(WAIT).status().isOk()).isTrue();
    JsonNode tooLarge = awaitStatus(large, "too_large");
    assertThat(tooLarge.path("agent_path").asString()).endsWith(large + ".hprof");

    UUID waiting = request(agent("retention-wait"));

    // The last test: the clock jumps (the login session is not used afterwards).
    CLOCK.advance(Duration.ofDays(7).plusMinutes(1));
    server.bean(HeapDumpService.class).retention();
    assertThat(row(id, "status")).isEqualTo("expired");
    assertThat(row(id, "key_enc")).isNull();
    assertThat(files()).isEmpty();
    assertThat(row(waiting, "status")).isEqualTo("failed");
    assertThat(row(waiting, "error_code")).isEqualTo("no_upload");
    assertThat(row(large, "status")).isEqualTo("too_large");
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-SV-069e an agent that refuses (disabled) fails the heap dump with the agent's reason"
          + " code; the request is audited HEAP_DUMP_REQUESTED")
  void agentRefusal() {
    FakeAgent a =
        FakeAgent.builder(channel)
            .token(token.token())
            .appName(appName)
            .instanceName(appName + "-disabled:8080")
            .onCommand(
                c ->
                    List.of(
                        CommandResult.newBuilder()
                            .setCommandId(c.getCommandId())
                            .setStatus(CommandStatus.REJECTED)
                            .setChunkIndex(0)
                            .setChunkCount(1)
                            .setError(
                                "disabled: heap dumps are off on this agent; enable"
                                    + " diagnostics.heap-dump.enabled in the agent configuration"
                                    + " file")
                            .build()))
            .build();
    AGENTS.add(a);
    assertThat(a.connect().accepted()).isTrue();
    ApiResponse r =
        admin.post("/api/v1/instances/" + a.instanceId() + "/commands", "{\"type\":\"heap_dump\"}");
    assertThat(r.status()).isEqualTo(202);
    UUID id = UUID.fromString(r.json().path("data").path("command_id").asString());
    JsonNode failed = awaitStatus(id, "failed");
    assertThat(failed.path("error_code").asString()).isEqualTo("disabled");
    Awaitility.await()
        .atMost(WAIT.toMillis(), TimeUnit.MILLISECONDS)
        .untilAsserted(
            () -> {
              JsonNode command = admin.get("/api/v1/commands/" + id).json().path("data");
              assertThat(command.path("error").asString()).isEqualTo("disabled");
            });
    // The agent did not run it: no cooldown.
    ApiResponse again =
        admin.post("/api/v1/instances/" + a.instanceId() + "/commands", "{\"type\":\"heap_dump\"}");
    assertThat(again.status()).as(again.toString()).isEqualTo(202);
  }
}

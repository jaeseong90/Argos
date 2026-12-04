/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.admin.command;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.proto.v1.Command;
import io.argos.proto.v1.CommandResult;
import io.argos.proto.v1.CommandStatus;
import io.argos.proto.v1.CommandType;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.Role;
import io.argos.server.secrets.EnvelopeCipher;
import io.argos.server.secrets.MasterKey;
import io.argos.server.secrets.MasterKeyRing;
import io.argos.server.storage.postgres.command.CommandStore;
import io.argos.server.testing.auth.MutableClock;
import io.argos.server.testing.fakeagent.CommandReplies;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The diagnostic commands of F-A17 in {@link CommandRouter} (ADR-0010 C-279 (5); T-SEC-21 role
 * matrix extension, T-SEC-22, T-SEC-24): heap_histogram and gc_run for administrators with a
 * 10-minute server cooldown, loaded_classes for operators with an optional package prefix, the
 * {@code unsupported} error of a JVM that cannot run them, the encrypted result.
 */
@Tag("req:F-A17")
@Tag("req:SEC-21")
@Tag("req:SEC-22")
@Tag("req:SEC-24")
class DiagnosticCommandRouterTest {

  private static final int INSTANCE = 12;

  private final MutableClock clock = new MutableClock();
  private final CommandRouterTest.MemoryStore store = new CommandRouterTest.MemoryStore();
  private final CommandRouterTest.FakeMessenger messenger = new CommandRouterTest.FakeMessenger();
  private final CommandRouterTest.RecordingAudit audit = new CommandRouterTest.RecordingAudit();
  private CommandRouter router;

  @BeforeEach
  void setUp() {
    byte[] key = new byte[MasterKey.LENGTH];
    new SecureRandom().nextBytes(key);
    router =
        new CommandRouter(
            store,
            messenger,
            new EnvelopeCipher(new MasterKeyRing(MasterKey.of(key), null)),
            audit,
            (changeId, commandId, tMs, data) -> {},
            clock,
            new CommandRouter.Settings(
                Duration.ofSeconds(60),
                Duration.ofSeconds(120),
                100,
                1000,
                100,
                Duration.ofDays(30)),
            Runnable::run,
            new SimpleMeterRegistry());
    messenger.live.add(INSTANCE);
    store.instances.add(INSTANCE);
  }

  private static ArgosPrincipal principal(Role role) {
    return new ArgosPrincipal(
        UUID.randomUUID(),
        role.name().toLowerCase(java.util.Locale.ROOT),
        UUID.randomUUID(),
        role,
        Set.of(),
        false);
  }

  private static Actor actor(ArgosPrincipal p) {
    return new Actor(Actor.Type.USER, p.userId().toString(), p.username(), "127.0.0.1", null);
  }

  private static ErrorCode code(Throwable t) {
    return ((ApiException) t).errorCode();
  }

  private Command last() {
    return messenger.sent.get(messenger.sent.size() - 1).command();
  }

  private void answer(List<CommandResult> results) {
    for (CommandResult r : results) {
      router.onResult(INSTANCE, r);
    }
  }

  @Test
  @DisplayName(
      "T-SEC-21f role matrix of the diagnostic commands: heap_histogram and gc_run admin only (403"
          + " for operator and viewer, COMMAND_REJECTED forbidden), loaded_classes operator and"
          + " admin; each goes out as its CommandType")
  void roles() {
    Map<String, CommandType> types =
        Map.of(
            "heap_histogram", CommandType.HEAP_HISTOGRAM,
            "gc_run", CommandType.GC_RUN,
            "loaded_classes", CommandType.LOADED_CLASSES);
    Map<Role, Set<String>> allowed =
        Map.of(
            Role.VIEWER, Set.of(),
            Role.OPERATOR, Set.of("loaded_classes"),
            Role.ADMIN, types.keySet());
    int forbidden = 0;
    for (Role role : List.of(Role.VIEWER, Role.OPERATOR, Role.ADMIN)) {
      ArgosPrincipal p = principal(role);
      for (Map.Entry<String, CommandType> e : types.entrySet()) {
        store.rows.clear();
        if (allowed.get(role).contains(e.getKey())) {
          router.issue(p, actor(p), INSTANCE, e.getKey(), null);
          assertThat(last().getType()).as(role + " " + e.getKey()).isEqualTo(e.getValue());
          answer(CommandReplies.json(last(), "{}", false, 1));
        } else {
          forbidden++;
          assertThatThrownBy(() -> router.issue(p, actor(p), INSTANCE, e.getKey(), null))
              .as(role + " " + e.getKey())
              .satisfies(t -> assertThat(code(t)).isEqualTo(ErrorCode.FORBIDDEN));
        }
      }
    }
    assertThat(forbidden).isEqualTo(3 + 2);
    assertThat(CommandKind.HEAP_HISTOGRAM.role()).isEqualTo(Role.ADMIN);
    assertThat(CommandKind.GC_RUN.role()).isEqualTo(Role.ADMIN);
    assertThat(CommandKind.LOADED_CLASSES.role()).isEqualTo(Role.OPERATOR);
  }

  @Test
  @DisplayName(
      "T-SV-065a loaded_classes takes an optional package prefix (letters, digits, _ $ ., <= 256);"
          + " any other argument or an invalid prefix is 400; the other diagnostic commands take"
          + " no arguments")
  void loadedClassesArgs() {
    ArgosPrincipal operator = principal(Role.OPERATOR);
    router.issue(operator, actor(operator), INSTANCE, "loaded_classes", Map.of("prefix", "com.ex"));
    assertThat(last().getArgsMap()).containsExactly(Map.entry("prefix", "com.ex"));
    answer(CommandReplies.json(last(), "{}", false, 1));
    router.issue(operator, actor(operator), INSTANCE, "loaded_classes", Map.of("prefix", ""));
    assertThat(last().getArgsMap()).isEmpty();
    answer(CommandReplies.json(last(), "{}", false, 1));
    for (Map<String, String> bad :
        List.of(
            Map.of("prefix", "com/ex"),
            Map.of("prefix", "x".repeat(257)),
            Map.of("package", "com.ex"))) {
      assertThatThrownBy(
              () -> router.issue(operator, actor(operator), INSTANCE, "loaded_classes", bad))
          .satisfies(t -> assertThat(code(t)).isEqualTo(ErrorCode.INVALID_REQUEST));
    }
    ArgosPrincipal admin = principal(Role.ADMIN);
    assertThatThrownBy(
            () -> router.issue(admin, actor(admin), INSTANCE, "gc_run", Map.of("prefix", "a")))
        .satisfies(t -> assertThat(code(t)).isEqualTo(ErrorCode.INVALID_REQUEST));
  }

  @Test
  @DisplayName(
      "T-SV-065b heap_histogram and gc_run cool down 10 minutes per instance after a command the"
          + " agent started (429 rate_limited, details.type cooldown, Retry-After, COMMAND_REJECTED"
          + " cooldown; GET cooldowns names the time); an agent refusal starts no cooldown")
  void serverCooldown() {
    ArgosPrincipal admin = principal(Role.ADMIN);
    router.issue(admin, actor(admin), INSTANCE, "heap_histogram", null);
    Command first = last();
    answer(CommandReplies.json(first, "{\"classes\":[]}", false, 5));
    assertThat(store.find(UUID.fromString(first.getCommandId())).orElseThrow().status())
        .isEqualTo(CommandStore.DONE);

    clock.advance(Duration.ofMinutes(9));
    assertThatThrownBy(() -> router.issue(admin, actor(admin), INSTANCE, "heap_histogram", null))
        .satisfies(
            t -> {
              ApiException e = (ApiException) t;
              assertThat(e.errorCode()).isEqualTo(ErrorCode.RATE_LIMITED);
              assertThat(e.details().get(0).reason()).isEqualTo("cooldown");
              assertThat(e.headers()).containsEntry("Retry-After", "60");
            });
    assertThat(audit.rows.get(audit.rows.size() - 1).result().reason()).isEqualTo("cooldown");
    assertThat(router.cooldowns(INSTANCE))
        .containsOnlyKeys("heap_histogram")
        .containsEntry("heap_histogram", clock.instant().plusSeconds(60));
    // Another command of the instance is not held back.
    router.issue(admin, actor(admin), INSTANCE, "gc_run", null);
    answer(CommandReplies.rejected(last()));

    clock.advance(Duration.ofMinutes(1));
    assertThat(router.cooldowns(INSTANCE)).isEmpty();
    router.issue(admin, actor(admin), INSTANCE, "heap_histogram", null);
    assertThat(last().getType()).isEqualTo(CommandType.HEAP_HISTOGRAM);
    assertThat(CommandKind.LOADED_CLASSES.cooldown()).isZero();
  }

  @Test
  @DisplayName(
      "T-SV-065c a REJECTED answer with an unsupported reason is FAILED unsupported (audited"
          + " COMMAND_REJECTED); another refusal stays rejected")
  void unsupported() {
    ArgosPrincipal admin = principal(Role.ADMIN);
    router.issue(admin, actor(admin), INSTANCE, "gc_run", null);
    Command gc = last();
    answer(
        List.of(
            CommandResult.newBuilder()
                .setCommandId(gc.getCommandId())
                .setStatus(CommandStatus.REJECTED)
                .setChunkCount(1)
                .setError("unsupported: explicit GC is disabled in this JVM")
                .build()));
    CommandStore.CommandRow row = store.find(UUID.fromString(gc.getCommandId())).orElseThrow();
    assertThat(row.status()).isEqualTo(CommandStore.FAILED);
    assertThat(row.errorCode()).isEqualTo("unsupported");
    assertThat(audit.events()).contains(AuditEvent.COMMAND_REJECTED);

    router.issue(admin, actor(admin), INSTANCE, "heap_histogram", null);
    Command hh = last();
    answer(CommandReplies.rejected(hh));
    assertThat(store.find(UUID.fromString(hh.getCommandId())).orElseThrow().errorCode())
        .isEqualTo("rejected");
  }

  @Test
  @DisplayName(
      "T-SEC-22c a heap histogram result is stored encrypted (no class name in the stored"
          + " envelope) and read back as text by an administrator only")
  void encryptedResult() {
    ArgosPrincipal admin = principal(Role.ADMIN);
    router.issue(admin, actor(admin), INSTANCE, "heap_histogram", null);
    Command hh = last();
    String payload = "{\"classes\":[{\"rank\":1,\"name\":\"com.example.ARGOS_SEED_hh\"}]}";
    answer(CommandReplies.json(hh, payload, false, 7));
    UUID id = UUID.fromString(hh.getCommandId());
    String envelope = store.results.get(id).envelope();
    assertThat(envelope).doesNotContain("ARGOS_SEED_hh");
    assertThat(new String(envelope.getBytes(StandardCharsets.US_ASCII), StandardCharsets.UTF_8))
        .doesNotContain("com.example");
    CommandRouter.ResultView view = router.result(admin, actor(admin), id, "json");
    assertThat(view.text()).isEqualTo(payload);
    ArgosPrincipal operator = principal(Role.OPERATOR);
    // Not the requester: 403 not_owner before the administrator-only rule (SEC-50).
    assertThatThrownBy(() -> router.result(operator, actor(operator), id, "json"))
        .satisfies(t -> assertThat(code(t).status()).isEqualTo(403));
  }
}

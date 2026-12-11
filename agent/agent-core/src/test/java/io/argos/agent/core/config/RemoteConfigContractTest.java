/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.Collections;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The allow list, the gate's decision codes and the token holder (SEC-06, SEC-23, C-92, C-94). */
class RemoteConfigContractTest {
  private static final String TOKEN = "argos_" + "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789-_abcde";

  @Test
  @Tag("req:SEC-23")
  @DisplayName(
      "C-240 (4)/C-118: the default allow list is the 10 §15 list, sampling.** reaches every"
          + " sampling key; argos.enabled = enabled")
  void defaultAllowList() {
    assertThat(AllowList.DEFAULT.patterns())
        .containsExactly(
            "sampling.**",
            "instrumentation.disabled",
            "instrumentation.ignore-*",
            "log.level",
            "enabled",
            "transaction.slow-stack.*",
            "capture.error-message-max-length",
            "capture.stack-depth",
            "instrumentation.app-packages",
            "async.step",
            "active.snapshot-interval-seconds",
            // The active detail (ADR-0011 C-319).
            "active.detail-min-ms",
            // The 1-second active summary of the live console (ADR-0011 C-329 (5)).
            "active.summary-interval-ms",
            "metrics.interval-seconds",
            "transaction.max-duration-ms",
            // Log collection (ADR-0010 C-280 (12)) and app Micrometer meters (C-279 (9)).
            "logs.enabled",
            "logs.level",
            "logs.exclude-loggers",
            "logs.max-per-second",
            "logs.mask-keys",
            "logs.capture-stdout",
            "metrics.micrometer.enabled",
            // GC events and JVM crash logs (ADR-0010 C-282 (1), (2)).
            "metrics.gc-events.enabled",
            "diagnostics.crash-log.enabled",
            // JDBC resource tracking (ADR-0011 C-309~C-312, PM decision PJ-8).
            "jdbc.leak.**",
            "jdbc.fetch.*");
    assertThat(AllowList.DEFAULT.matches("enabled")).isTrue();
    assertThat(AllowList.DEFAULT.matches("argos.enabled")).isTrue();
    assertThat(AllowList.DEFAULT.matches("log.level")).isTrue();
    assertThat(AllowList.DEFAULT.matches("instrumentation.ignore-paths")).isTrue();
    // SEC-23 "sampling.*" means every sampling key (C-118).
    assertThat(AllowList.DEFAULT.matches("sampling.profile.normal-rate")).isTrue();
    assertThat(AllowList.DEFAULT.matches("sampling.profile.slow-threshold-ms")).isTrue();
    assertThat(AllowList.DEFAULT.matches("sampling.profile.slow-threshold-ms.services.shop"))
        .isTrue();
    assertThat(AllowList.DEFAULT.matches("instrumentation.ignore-extensions")).isTrue();
    assertThat(AllowList.DEFAULT.matches("transaction.slow-stack.enabled")).isTrue();
    assertThat(AllowList.DEFAULT.matches("instrumentation.custom-methods")).isFalse();
    assertThat(AllowList.DEFAULT.matches("instrumentation.exclude-classes")).isFalse();
    assertThat(AllowList.DEFAULT.matches("capture.sql-parameters")).isFalse();
    assertThat(AllowList.DEFAULT.matches("server.address")).isFalse();
    // logs.mdc-keys is local only (C-280 (12)): MDC values may hold personal data.
    assertThat(AllowList.DEFAULT.matches("logs.mdc-keys")).isFalse();
    // The crash log directories are local only (C-282 (2)): the agent reads files there.
    assertThat(AllowList.DEFAULT.matches("diagnostics.crash-log.paths")).isFalse();
    assertThat(AllowList.DEFAULT.matches("diagnostics.crash-log.enabled")).isTrue();
    assertThat(AllowList.of(Arrays.asList("argos.enabled", " ", "log.level")).patterns())
        .containsExactly("enabled", "log.level");
  }

  @Test
  @Tag("req:SEC-23")
  @Tag("req:SEC-94")
  @DisplayName(
      "T-AG-086b the heap dump keys are local only: not in the default allow list, Remote '-',"
          + " and IMMUTABLE even when a local allow list names them (ADR-0010 C-282 (3))")
  void heapDumpKeysAreNeverRemote() {
    String[] keys = {
      ConfigKeys.HEAP_DUMP_ENABLED,
      ConfigKeys.HEAP_DUMP_DIR,
      ConfigKeys.HEAP_DUMP_MAX_BYTES,
      ConfigKeys.HEAP_DUMP_MAX_RATE,
      ConfigKeys.HEAP_DUMP_KEEP_LOCAL
    };
    AllowList everything =
        AllowList.of(Arrays.asList("**", "diagnostics.**", "diagnostics.heap-dump.*"));
    RemoteConfigGate gate = RemoteConfigGate.of(AgentConfig.defaults());
    for (String key : keys) {
      assertThat(AllowList.DEFAULT.matches(key)).as(key).isFalse();
      assertThat(ConfigKeys.spec(key).remote()).as(key).isEqualTo(KeySpec.Remote.NONE);
      assertThat(gate.evaluate(key, "true", everything))
          .as(key)
          .isEqualTo(RemoteConfigGate.Decision.IMMUTABLE);
      assertThat(gate.evaluate("argos." + key, "true", everything))
          .as("argos." + key)
          .isEqualTo(RemoteConfigGate.Decision.IMMUTABLE);
    }
    // A key that does not exist yet under the prefix is immutable too (16 §5.5 step 1).
    assertThat(gate.evaluate("diagnostics.heap-dump.future", "1", everything))
        .isEqualTo(RemoteConfigGate.Decision.IMMUTABLE);
    assertThat(AgentConfig.defaults().heapDumpEnabled()).isFalse();
  }

  @Test
  @Tag("req:SEC-23")
  @DisplayName("16 §5.5 globs: * within one segment, ** for the remaining segments")
  void globs() {
    AllowList list =
        AllowList.of(
            Arrays.asList("instrumentation.ignore-*", "transaction.slow-stack.*", "capture.**"));
    assertThat(list.matches("instrumentation.ignore-paths")).isTrue();
    assertThat(list.matches("instrumentation.ignore-user-agents")).isTrue();
    assertThat(list.matches("instrumentation.disabled")).isFalse();
    assertThat(list.matches("transaction.slow-stack.enabled")).isTrue();
    assertThat(list.matches("transaction.max-duration-ms")).isFalse();
    assertThat(list.matches("capture.user-id.mode")).isTrue();
    assertThat(list.matches("capture")).isFalse();
    assertThat(AllowList.globMatches("a.*", "a.b.c")).isFalse();
    assertThat(AllowList.globMatches("a.*.c", "a.b.c")).isTrue();
    assertThat(AllowList.globMatches("a.b*d", "a.bxyd")).isTrue();
    assertThat(AllowList.of(Collections.<String>emptyList()).matches("enabled")).isFalse();
  }

  @Test
  @DisplayName("allow lists keep at most 128 patterns")
  void allowListCap() {
    String[] patterns = new String[AllowList.MAX_PATTERNS + 10];
    for (int i = 0; i < patterns.length; i++) {
      patterns[i] = "key" + i;
    }
    assertThat(AllowList.of(Arrays.asList(patterns)).patterns()).hasSize(AllowList.MAX_PATTERNS);
  }

  @Test
  @Tag("req:SEC-23")
  @DisplayName("gate decisions carry the 16 §5.5 reject reasons")
  void decisionReasons() {
    assertThat(RemoteConfigGate.Decision.APPLY.applies()).isTrue();
    assertThat(RemoteConfigGate.Decision.NOT_ALLOWED.applies()).isFalse();
    assertThat(RemoteConfigGate.Decision.NOT_ALLOWED.reason()).isEqualTo("not_allowed");
    assertThat(RemoteConfigGate.Decision.IMMUTABLE.reason()).isEqualTo("immutable");
    assertThat(RemoteConfigGate.Decision.INVALID_VALUE.reason()).isEqualTo("invalid_value");
    assertThat(RemoteConfigGate.Decision.REDUCE_MASKING.reason()).isEqualTo("reduce_masking");
    assertThat(RemoteConfigGate.Decision.UNKNOWN_KEY.reason()).isEqualTo("unknown_key");
    AgentConfig current = AgentConfig.defaults();
    assertThat(RemoteConfigGate.of(current).current()).isSameAs(current);
  }

  @Test
  @Tag("req:SEC-06")
  @DisplayName("C-94: tokens are shown as argos_****, in toString and in free text")
  void tokenMasking() {
    TokenHolder token = TokenHolder.of(" " + TOKEN + "\n", TokenHolder.Source.FILE);
    assertThat(token.reveal()).isEqualTo(TOKEN);
    assertThat(token.hasValidFormat()).isTrue();
    assertThat(token.masked()).isEqualTo("argos_****");
    assertThat(token.toString()).isEqualTo("argos_**** (FILE)").doesNotContain(TOKEN);
    assertThat(TokenHolder.maskTokens("Bearer " + TOKEN + " end"))
        .isEqualTo("Bearer argos_**** end");
    assertThat(TokenHolder.maskTokens("no token")).isEqualTo("no token");
    assertThat(TokenHolder.of("  ", TokenHolder.Source.PLAIN)).isSameAs(TokenHolder.NONE);
    assertThat(TokenHolder.NONE.masked()).isEqualTo("none");
    assertThat(TokenHolder.of("argos_short", TokenHolder.Source.PLAIN).hasValidFormat()).isFalse();
  }
}

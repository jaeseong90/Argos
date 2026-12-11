/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-AG-130a~c, the agent keys of ADR-0011 C-329 (5) and C-330: {@code active.summary-interval-ms}
 * (public int, 0 or [1000, 5000], default 1000, remote by default through the default {@code
 * remote-config.allow}), {@code sampling.profile.normal-max-per-second} (public int [0, 10000],
 * default 50, remote through {@code sampling.**}) and the new default 1.0 of {@code
 * sampling.profile.normal-rate}: in the key snapshot (T-API-009) and documented in {@code
 * docs/agent-config.md} (the remote apply is T-AG-130c in {@code ConfigPushApplierTest}). The
 * general snapshot and document tests keep every key; this one pins the rows of these keys and the
 * validation of the interval.
 */
@Tag("req:C-329")
@Tag("req:C-330")
@Tag("req:T-API-009")
class LiveConsoleConfigKeysTest {

  @Test
  @DisplayName(
      "T-AG-130a active.summary-interval-ms: public int 0 or [1000, 5000], default 1000, remote Y;"
          + " 0, 1000 and 5000 are taken, 999 and 5001 keep the default with a warning")
  void summaryIntervalKey() throws IOException {
    String key = ConfigKeys.ACTIVE_SUMMARY_INTERVAL_MS;
    assertThat(key).isEqualTo("active.summary-interval-ms");
    KeySpec spec = ConfigKeys.spec(key);
    assertThat(spec).isNotNull();
    assertThat(spec.type()).isEqualTo(KeySpec.Type.INT);
    assertThat(spec.defaultValue()).isEqualTo("1000");
    assertThat(spec.min()).isEqualTo(1_000L);
    assertThat(spec.max()).isEqualTo(5_000L);
    assertThat(spec.orZero()).isTrue();
    assertThat(spec.remote()).isEqualTo(KeySpec.Remote.Y);
    assertThat(spec.kind()).isEqualTo(KeySpec.Kind.PUBLIC);
    assertThat(spec.check("0")).as("0 = off").isNull();
    assertThat(spec.check("1000")).isNull();
    assertThat(spec.check("5000")).isNull();
    assertThat(spec.check("999")).as("below the range").contains("0 or a value in");
    assertThat(spec.check("5001")).as("above the range").isNotNull();
    assertThat(spec.check("-1")).isNotNull();
    assertThat(AgentConfig.defaults().activeSummaryIntervalMs()).isEqualTo(1000);

    assertThat(interval("0").activeSummaryIntervalMs()).isZero();
    assertThat(interval("0").warnings()).isEmpty();
    assertThat(interval("1000").activeSummaryIntervalMs()).isEqualTo(1000);
    assertThat(interval("5000").activeSummaryIntervalMs()).isEqualTo(5000);
    for (String invalid : new String[] {"999", "5001", "-5", "fast"}) {
      AgentConfig config = interval(invalid);
      assertThat(config.activeSummaryIntervalMs()).as(invalid).isEqualTo(1000);
      assertThat(config.warnings()).as(invalid).hasSize(1);
      assertThat(config.warnings().get(0)).contains(key).contains("using the default");
    }

    assertThat(snapshotLines())
        .contains(
            "active.summary-interval-ms\tint\t1000\tY\tpublic\tARGOS_ACTIVE_SUMMARY_INTERVAL_MS");
    assertThat(AllowList.DEFAULT.matches(key)).as("default remote-config.allow").isTrue();
    assertThat(AgentConfig.defaults().remoteConfigAllow()).contains(key);
    assertThat(row(key)).startsWith("| `" + key + "` | int 0 or [1000, 5000] | `1000` | Y |");
  }

  @Test
  @DisplayName(
      "T-AG-130b sampling.profile.normal-max-per-second: public int [0, 10000], default 50, remote"
          + " through sampling.**; sampling.profile.normal-rate defaults to 1.0 (C-330)")
  void normalProfileKeys() throws IOException {
    String key = ConfigKeys.NORMAL_MAX_PER_SECOND;
    assertThat(key).isEqualTo("sampling.profile.normal-max-per-second");
    KeySpec spec = ConfigKeys.spec(key);
    assertThat(spec).isNotNull();
    assertThat(spec.type()).isEqualTo(KeySpec.Type.INT);
    assertThat(spec.defaultValue()).isEqualTo("50");
    assertThat(spec.min()).isZero();
    assertThat(spec.max()).isEqualTo(10_000L);
    assertThat(spec.orZero()).isFalse();
    assertThat(spec.remote()).isEqualTo(KeySpec.Remote.Y);
    assertThat(spec.kind()).isEqualTo(KeySpec.Kind.PUBLIC);
    assertThat(spec.check("0")).as("0 = no cap").isNull();
    assertThat(spec.check("10001")).isNotNull();
    assertThat(AgentConfig.defaults().normalMaxPerSecond()).isEqualTo(50);
    assertThat(AllowList.DEFAULT.matches(key)).as("sampling.**").isTrue();
    assertThat(snapshotLines())
        .contains(
            "sampling.profile.normal-max-per-second\tint\t50\tY\tpublic"
                + "\tARGOS_SAMPLING_PROFILE_NORMAL_MAX_PER_SECOND");
    assertThat(row(key)).startsWith("| `" + key + "` | int [0, 10000] | `50` | Y |");

    assertThat(ConfigKeys.spec(ConfigKeys.NORMAL_RATE).defaultValue()).isEqualTo("1.0");
    assertThat(AgentConfig.defaults().normalRate()).isEqualTo(1.0);
    assertThat(row(ConfigKeys.NORMAL_RATE))
        .startsWith("| `sampling.profile.normal-rate` | number [0.0, 1.0] | `1.0` | Y |");
  }

  private static AgentConfig interval(String value) {
    return AgentConfig.of(Collections.singletonMap(ConfigKeys.ACTIVE_SUMMARY_INTERVAL_MS, value));
  }

  private static String row(String key) throws IOException {
    String row = null;
    for (String line : document()) {
      if (line.startsWith("| `" + key + "` |")) {
        row = line;
      }
    }
    assertThat(row).as("the key row of docs/agent-config.md: " + key).isNotNull();
    return row;
  }

  private static List<String> snapshotLines() throws IOException {
    List<String> lines = new ArrayList<String>();
    InputStream in =
        LiveConsoleConfigKeysTest.class.getResourceAsStream(AgentConfigKeySnapshotTest.SNAPSHOT);
    assertThat(in).as(AgentConfigKeySnapshotTest.SNAPSHOT_PATH).isNotNull();
    try (BufferedReader reader =
        new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
      String line;
      while ((line = reader.readLine()) != null) {
        lines.add(line.trim());
      }
    }
    return lines;
  }

  private static List<String> document() throws IOException {
    File directory = new File(System.getProperty("user.dir")).getAbsoluteFile();
    for (int i = 0; i < 6 && directory != null; i++) {
      File candidate = new File(directory, "docs/agent-config.md");
      if (candidate.isFile()) {
        return Files.readAllLines(candidate.toPath(), StandardCharsets.UTF_8);
      }
      directory = directory.getParentFile();
    }
    throw new IOException("docs/agent-config.md not found above " + System.getProperty("user.dir"));
  }
}

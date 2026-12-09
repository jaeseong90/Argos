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
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-AG-127, the active-detail share (ADR-0011 C-319, 10 §20.4, PJ-8): {@code active.detail-min-ms}
 * is a public int key [0, 60000] with default 1000, changeable remotely by default (it narrows or
 * widens when a detail string is built, never what is collected: bind values still need {@code
 * capture.sql-parameters} other than {@code masked}), in the key snapshot (T-API-009), in the
 * default {@code remote-config.allow} and in {@code docs/agent-config.md}. The general snapshot and
 * document tests keep every key; this one pins the row of this key.
 */
@Tag("req:C-319")
@Tag("req:T-API-009")
class ActiveDetailConfigKeyTest {

  private static final String KEY = ConfigKeys.ACTIVE_DETAIL_MIN_MS;

  @Test
  @DisplayName(
      "T-AG-127 active.detail-min-ms: public int [0, 60000] default 1000, remote Y, env"
          + " ARGOS_ACTIVE_DETAIL_MIN_MS, in the snapshot, the default allow list and the document")
  void activeDetailKey() throws IOException {
    assertThat(KEY).isEqualTo("active.detail-min-ms");
    KeySpec spec = ConfigKeys.spec(KEY);
    assertThat(spec).isNotNull();
    assertThat(spec.type()).isEqualTo(KeySpec.Type.INT);
    assertThat(spec.defaultValue()).isEqualTo("1000");
    assertThat(spec.min()).isZero();
    assertThat(spec.max()).isEqualTo(60_000L);
    assertThat(spec.remote()).isEqualTo(KeySpec.Remote.Y);
    assertThat(spec.kind()).isEqualTo(KeySpec.Kind.PUBLIC);
    assertThat(spec.check("-1")).as("below the range").isNotNull();
    assertThat(spec.check("60001")).as("above the range").isNotNull();
    assertThat(spec.check("0")).as("0 sends the detail of every running step").isNull();
    assertThat(AgentConfig.defaults().activeDetailMinMs()).isEqualTo(1000);

    assertThat(snapshotLines())
        .contains("active.detail-min-ms\tint\t1000\tY\tpublic\tARGOS_ACTIVE_DETAIL_MIN_MS");
    assertThat(AllowList.DEFAULT.matches(KEY)).as("default remote-config.allow").isTrue();
    assertThat(AgentConfig.defaults().remoteConfigAllow()).contains(KEY);

    String row = null;
    for (String line : document()) {
      if (line.startsWith("| `" + KEY + "` |")) {
        row = line;
      }
    }
    assertThat(row).as("the key row of docs/agent-config.md").isNotNull();
    assertThat(row).startsWith("| `" + KEY + "` | int [0, 60000] | `1000` | Y |");
    assertThat(row).contains("masked");
  }

  private static List<String> snapshotLines() throws IOException {
    List<String> lines = new ArrayList<String>();
    InputStream in =
        ActiveDetailConfigKeyTest.class.getResourceAsStream(AgentConfigKeySnapshotTest.SNAPSHOT);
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

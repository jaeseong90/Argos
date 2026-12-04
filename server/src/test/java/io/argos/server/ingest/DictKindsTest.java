/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ingest;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.proto.v1.DictionaryKind;
import io.argos.proto.v1.StepType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The dictionary kinds of profile step names and targets (11 §4.3, ADR-0010 C-279 A). */
@Tag("req:F-A16")
class DictKindsTest {

  @Test
  @DisplayName(
      "T-SV-064a: a MESSAGE_STEP (a Kafka send) names and targets a HOST like an HTTP_CALL (a Redis"
          + " command or an HTTP request), so its name resolves, overflows and is requested like a"
          + " host; METHOD steps keep METHOD_NAME, SQL steps SQL_TEXT and DB_TARGET")
  void messageStepsNameHosts() {
    assertThat(DictKinds.stepName(StepType.MESSAGE_STEP)).contains(DictionaryKind.HOST);
    assertThat(DictKinds.stepTarget(StepType.MESSAGE_STEP)).contains(DictionaryKind.HOST);
    assertThat(DictKinds.stepName(StepType.HTTP_CALL)).contains(DictionaryKind.HOST);
    assertThat(DictKinds.stepTarget(StepType.HTTP_CALL)).contains(DictionaryKind.HOST);
    assertThat(DictKinds.stepName(StepType.METHOD)).contains(DictionaryKind.METHOD_NAME);
    assertThat(DictKinds.stepName(StepType.SQL)).contains(DictionaryKind.SQL_TEXT);
    assertThat(DictKinds.stepTarget(StepType.SQL)).contains(DictionaryKind.DB_TARGET);
    assertThat(DictKinds.stepTarget(StepType.METHOD)).isEmpty();
  }
}

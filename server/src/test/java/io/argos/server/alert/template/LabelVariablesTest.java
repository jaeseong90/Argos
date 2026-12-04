/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.template;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The {@code labels.<key>} template variables (ADR-0010 C-274 (5), SEC-39). */
@Tag("req:SEC-39")
class LabelVariablesTest {

  @Test
  @DisplayName(
      "T-SV-060f labels.<key> is an allowed reference (rendered as plain text, empty when the"
          + " label is absent); other dotted paths, upper case keys and an empty key stay"
          + " forbidden")
  void labelReferences() {
    assertThat(TemplateRenderer.forbiddenReferences("{{labels.team}} {{ labels.tier_2 }}"))
        .isEmpty();
    assertThat(
            TemplateRenderer.forbiddenReferences(
                "{{labels.}} {{labels.Team}} {{app.name}} {{labels.a.b}} {{label.team}}"))
        .containsExactly("labels.", "labels.Team", "app.name", "labels.a.b", "label.team");
    String out =
        TemplateRenderer.render(
            "[{{severity}}] {{labels.team}}/{{labels.missing}} {{rule}}",
            TemplateRenderer.values(
                Map.of("severity", "warn", "rule", "p95"), Map.of("team", "{{app}} <b>pay</b>")));
    assertThat(out).isEqualTo("[warn] {{app}} <b>pay</b>/ p95");
    assertThat(TemplateRenderer.references("{{labels.team}} {{app}}"))
        .containsExactly("labels.team", "app");
  }
}

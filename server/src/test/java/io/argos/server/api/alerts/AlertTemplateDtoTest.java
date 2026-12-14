/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.alerts;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.alert.templates.AwsTemplates;
import io.argos.server.alert.templates.DefaultTemplates;
import io.argos.server.alert.templates.HostTemplates;
import io.argos.server.alert.templates.KafkaTemplates;
import io.argos.server.alert.templates.NetworkTemplates;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("req:F-S24")
class AlertTemplateDtoTest {

  @Test
  @DisplayName(
      "T-SV-033 every part of GET /alerts/templates carries the template's key and version in"
          + " defaults (C-228 (6)), like a rule made from it")
  void partsNameTheirTemplate() {
    // 16 of 01 Appendix A with the stuck request (ADR-0010 C-285 (7)), the JVM crash template
    // (C-282 (2)), four JDBC templates (ADR-0011 C-310), the database status template (C-295
    // (3)), the seven database monitoring templates (C-306), the six of the database monitoring
    // stage 2 (C-323), the two CloudWatch templates of managed databases (docs/21 §5.4 and §7) and
    // the network device monitoring templates (C-307 (8)) and the host, EC2, MSK and Kafka
    // templates
    // (ADR-0011 C-333).
    assertThat(DefaultTemplates.standard().all())
        .hasSize(
            37
                + NetworkTemplates.all().size()
                + HostTemplates.all().size()
                + AwsTemplates.all().size()
                + KafkaTemplates.all().size());
    for (DefaultTemplates.Template t : DefaultTemplates.standard().all()) {
      AlertRuleDtos.Template dto = AlertRuleDtos.Template.of(t);
      assertThat(dto.defaults()).as(t.key()).isNotEmpty();
      for (AlertRuleDtos.TemplatePart part : dto.defaults()) {
        assertThat(part.rule().templateKey()).as(t.key()).isEqualTo(t.key());
        assertThat(part.rule().templateVersion()).as(t.key()).isEqualTo(t.version());
      }
    }
  }
}

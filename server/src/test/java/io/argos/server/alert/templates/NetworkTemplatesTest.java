/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.templates;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.alert.rule.RuleSpec;
import io.argos.server.alert.rule.RuleSpec.Condition;
import io.argos.server.alert.rule.RuleSpec.Operator;
import io.argos.server.alert.templates.DefaultTemplates.Part;
import io.argos.server.alert.templates.DefaultTemplates.Scope;
import io.argos.server.alert.templates.DefaultTemplates.Template;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The network alert templates (docs/24 section 10, ADR-0011 C-307 (8)). */
@Tag("req:C-307")
class NetworkTemplatesTest {

  private static final List<Template> ALL = NetworkTemplates.all();

  private static RuleSpec spec(Template t) {
    assertThat(t.parts()).as(t.key()).hasSize(1);
    Part p = t.parts().get(0);
    assertThat(p.scope()).as(t.key()).isEqualTo(Scope.SERVER);
    return p.spec();
  }

  @Test
  @DisplayName(
      "T-SV-336b every network template is a manual server metric query rule labelled ndm=<key>,"
          + " and its recovery threshold lies on the healthy side of its lowest firing threshold"
          + " (hysteresis)")
  void hysteresis() {
    assertThat(ALL).hasSize(17);
    Set<String> labels = new HashSet<>();
    for (Template t : ALL) {
      assertThat(t.key()).startsWith("ndm_");
      assertThat(t.appliesWhen()).as(t.key()).isEqualTo("manual");
      assertThat(t.parts()).as(t.key()).isNotEmpty();
      for (Part p : t.parts()) {
        assertThat(p.scope()).as(t.key()).isEqualTo(Scope.SERVER);
        RuleSpec s = p.spec();
        String what = t.key() + " / " + s.name();
        assertThat(s.labels())
            .as(what)
            .containsEntry(NetworkTemplates.LABEL, t.key().substring("ndm_".length()));
        labels.add(s.labels().get(NetworkTemplates.LABEL));
        assertThat(s.query()).as(what).isNotNull();
        assertThat(s.query().groupBy()).as(what).contains("device");
        checkHysteresis(what, s);
      }
    }
    assertThat(labels).as("one label value per template").hasSize(17);
  }

  private static void checkHysteresis(String what, RuleSpec s) {
    if (s.recover() == null) {
      return;
    }
    Condition c = s.condition();
    double recover = s.recover().threshold();
    Operator op = c.operator();
    double first =
        switch (op) {
          case GT, GTE -> min(c.warn(), c.critical());
          case LT, LTE -> max(c.warn(), c.critical());
          default -> throw new AssertionError(what + " " + op);
        };
    switch (op) {
      case GT -> assertThat(recover).as(what).isLessThanOrEqualTo(first);
      case GTE -> assertThat(recover).as(what).isLessThan(first);
      case LT -> assertThat(recover).as(what).isGreaterThanOrEqualTo(first);
      case LTE -> assertThat(recover).as(what).isGreaterThan(first);
      default -> throw new AssertionError(what + " " + op);
    }
  }

  @Test
  @DisplayName(
      "T-SV-336c link down and flapping watch critical interfaces only by default"
          + " (interface_critical:true); bandwidth, errors and discards watch both directions")
  void defaultScopes() {
    for (String key : List.of(NetworkTemplates.LINK_DOWN, NetworkTemplates.FLAPS)) {
      Template t = ALL.stream().filter(x -> x.key().equals(key)).findFirst().orElseThrow();
      assertThat(spec(t).query().filters())
          .as(key)
          .containsEntry("interface_critical", List.of("true"));
      assertThat(spec(t).query().groupBy()).as(key).contains("interface");
    }
    for (String key :
        List.of(NetworkTemplates.BANDWIDTH, NetworkTemplates.ERRORS, NetworkTemplates.DISCARDS)) {
      Template t = ALL.stream().filter(x -> x.key().equals(key)).findFirst().orElseThrow();
      assertThat(spec(t).query().filters()).as(key).doesNotContainKey("interface_critical");
      assertThat(spec(t).query().groupBy()).as(key).contains("interface", "direction");
    }
  }

  private static double min(Double a, Double b) {
    return a == null ? b : b == null ? a : Math.min(a, b);
  }

  private static double max(Double a, Double b) {
    return a == null ? b : b == null ? a : Math.max(a, b);
  }
}

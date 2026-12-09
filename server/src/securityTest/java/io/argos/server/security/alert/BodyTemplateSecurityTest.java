/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.security.alert;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.alert.channel.BodyTemplate;
import io.argos.server.alert.channel.BodyTemplate.Format;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * T-SEC-125 (SEC-127, 16 §8.8, ADR-0011 C-318): the body template of a templated webhook channel.
 * No server is needed: the renderer and its save check are the code the API runs (the API answers
 * are in {@code NewChannelsSecurityTest}).
 */
@Tag("req:SEC-127")
class BodyTemplateSecurityTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  /** Values an agent or an operator could report: quotes, escapes, markup, separators. */
  private static final String HOSTILE =
      "\"},\"to\":\"attacker\",\"x\":\"\\\u0000\n\r\t</script><img src=x>&a=b%26c+{{app}}"
          + "\u2028\u2029\u202e\u2066";

  private static Map<String, String> all(String value) {
    Map<String, String> m = new HashMap<>();
    for (String name : BodyTemplate.VARIABLES) {
      m.put(name, value);
    }
    return m;
  }

  @Test
  @DisplayName(
      "T-SEC-125a JSON: a hostile value stays one string: no new key, no breakout, control and"
          + " markup characters as \\u escapes")
  void jsonVector() {
    BodyTemplate t =
        BodyTemplate.parse("{\"to\":\"01012345678\",\"msg\":\"{{app}} {{rule}}\"}", Format.JSON);
    t.check();
    String rendered = t.render(all(HOSTILE));
    JsonNode node = JSON.readTree(rendered);
    assertThat(node.size()).isEqualTo(2);
    assertThat(node.path("to").asString()).isEqualTo("01012345678");
    assertThat(node.path("msg").asString()).startsWith(HOSTILE.substring(0, 10));
    assertThat(rendered)
        .doesNotContain("</script>")
        .doesNotContain("<img")
        .doesNotContain("\u2028")
        .doesNotContain("\n")
        .contains("\\u003c/script\\u003e")
        .contains("\\u2028")
        .contains("\\u0000")
        .contains("\\u0026");
  }

  @Test
  @DisplayName(
      "T-SEC-125a form: every reserved byte percent-encoded: a value adds no field and decodes back")
  void formVector() {
    BodyTemplate t = BodyTemplate.parse("to=010&msg={{app}}&k=v", Format.FORM);
    t.check();
    String rendered = t.render(all(HOSTILE));
    String[] pairs = rendered.split("&");
    assertThat(pairs).hasSize(3);
    assertThat(pairs[1]).startsWith("msg=").doesNotContain("+").doesNotContain(" ");
    assertThat(URLDecoder.decode(pairs[1].substring(4), StandardCharsets.UTF_8)).isEqualTo(HOSTILE);
    assertThat(BodyTemplate.escape("한글 a+b", Format.FORM)).isEqualTo("%ED%95%9C%EA%B8%80%20a%2Bb");
  }

  @Test
  @DisplayName(
      "T-SEC-125a text: C0 controls (but line feed and tab), CR and bidirectional controls removed")
  void textVector() {
    assertThat(BodyTemplate.escape("a\u0000b\rc\nd\te\u202ef\u2069g\u007f", Format.TEXT))
        .isEqualTo("abc\nd\tefg");
  }

  @ParameterizedTest(name = "T-SEC-125b {0} is refused at save (invalid_syntax)")
  @ValueSource(
      strings = {
        "{{#if app}}x{{/if}}",
        "{{> partial}}",
        "{{{app}}}",
        "{{app",
        "{{ app | 0 }}",
        "{{app|5000}}",
        "{{app.toString()}}",
        "{{APP}}",
        "{{app}} {{",
        "{{ }}",
        "{{app|-1}}",
        "{{#each items}}{{/each}}"
      })
  void outsideGrammar(String template) {
    assertThatThrownBy(() -> BodyTemplate.parse(template, Format.TEXT))
        .isInstanceOfSatisfying(
            BodyTemplate.InvalidTemplateException.class,
            e -> assertThat(e.reason()).isEqualTo("invalid_syntax"));
  }

  @Test
  @DisplayName(
      "T-SEC-125b an unknown variable and collected raw text are refused: unknown_variable:<name>")
  void unknownVariable() {
    for (String name : new String[] {"sql", "url", "exception", "user_id", "password", "token"}) {
      assertThatThrownBy(() -> BodyTemplate.parse("x {{" + name + "}}", Format.TEXT))
          .isInstanceOfSatisfying(
              BodyTemplate.InvalidTemplateException.class,
              e -> assertThat(e.reason()).isEqualTo("unknown_variable:" + name));
    }
    BodyTemplate ok =
        BodyTemplate.parse("{{ app }} {{labels.team}} {{items_text|40}}", Format.TEXT);
    assertThat(ok.variableNames()).containsExactly("app", "labels.team", "items_text");
  }

  @Test
  @DisplayName(
      "T-SEC-125c the save check renders hostile values: a variable outside a JSON string or a"
          + " template that is not JSON is refused")
  void saveCheck() {
    assertThatThrownBy(() -> BodyTemplate.parse("{\"n\": {{value}} }", Format.JSON).check())
        .isInstanceOfSatisfying(
            BodyTemplate.InvalidTemplateException.class,
            e -> assertThat(e.reason()).isEqualTo("variable_outside_string"));
    assertThatThrownBy(() -> BodyTemplate.parse("{\"a\": \"x\", {{app}} }", Format.JSON).check())
        .isInstanceOfSatisfying(
            BodyTemplate.InvalidTemplateException.class,
            e -> assertThat(e.reason()).isIn("variable_outside_string", "invalid_json"));
    assertThatThrownBy(() -> BodyTemplate.parse("{\"a\": \"{{app}}\"", Format.JSON).check())
        .isInstanceOfSatisfying(
            BodyTemplate.InvalidTemplateException.class,
            e -> assertThat(e.reason()).isEqualTo("invalid_json"));
    assertThatThrownBy(() -> BodyTemplate.parse("msg={{app}} &to=1", Format.FORM).check())
        .isInstanceOfSatisfying(
            BodyTemplate.InvalidTemplateException.class,
            e -> assertThat(e.reason()).isEqualTo("invalid_form"));
    BodyTemplate.parse("{\"{{app}}\": [\"{{rule}}\", {\"t\": \"{{title|10}}\"}]}", Format.JSON)
        .check();
  }

  @Test
  @DisplayName(
      "T-SEC-125d above 8 KiB the template, and at its longest values above 16 KiB the render, is"
          + " refused")
  void sizes() {
    assertThatThrownBy(() -> BodyTemplate.parse("x".repeat(8 * 1024 + 1), Format.TEXT))
        .isInstanceOfSatisfying(
            BodyTemplate.InvalidTemplateException.class,
            e -> assertThat(e.reason()).isEqualTo("too_long"));
    StringBuilder many = new StringBuilder();
    for (int i = 0; i < 9; i++) {
      many.append("{{items_text}}");
    }
    assertThatThrownBy(() -> BodyTemplate.parse(many.toString(), Format.TEXT).check())
        .isInstanceOfSatisfying(
            BodyTemplate.InvalidTemplateException.class,
            e -> assertThat(e.reason()).isEqualTo("rendered_too_long"));
    StringBuilder cut = new StringBuilder();
    for (int i = 0; i < 9; i++) {
      cut.append("{{items_text|200}}");
    }
    BodyTemplate.parse(cut.toString(), Format.TEXT).check();
  }
}

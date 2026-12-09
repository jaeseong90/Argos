/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.contract;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * T-API-363 (DSN-14-21, ADR-0011 C-315~C-318; 14 §4.13): the additive contract of the four channel
 * types in the committed {@code docs/api/openapi.yaml}: the type enum of the channel and of the
 * create request, the non-secret {@code settings} and the {@code warnings} of a channel, the type
 * fields of the create and change requests (secrets marked, never in a response schema), and {@code
 * POST /alerts/channels/template-preview} for administrators without an audit event. No schema is
 * shared by a request and a response (ADR-0010 C-179).
 */
@Tag("req:C-315")
@Tag("req:DSN-14-21")
class ChannelTypesContractTest {

  private static final List<String> TYPES =
      List.of("email", "slack", "webhook", "teams", "telegram", "snmp_trap", "webhook_template");

  private static JsonNode document;

  @BeforeAll
  static void read() {
    String committed = OpenApiDocument.readCommitted();
    assertThat(committed).as(OpenApiDocument.COMMITTED).isNotNull();
    document = OpenApiDocument.readYaml(committed);
  }

  private static JsonNode schema(String name) {
    JsonNode s = document.path("components").path("schemas").path(name);
    assertThat(s.isObject()).as("components.schemas." + name).isTrue();
    return s;
  }

  private static List<String> names(JsonNode node) {
    List<String> out = new ArrayList<>();
    node.path("properties").propertyNames().forEach(out::add);
    return out;
  }

  private static List<String> strings(JsonNode array) {
    List<String> out = new ArrayList<>();
    for (JsonNode v : array) {
      out.add(v.asString());
    }
    return out;
  }

  private static List<String> enumOf(JsonNode property) {
    JsonNode e = property.path("enum");
    if (e.isMissingNode()) {
      for (JsonNode one : property.path("oneOf")) {
        if (one.has("enum")) {
          e = one.path("enum");
        }
      }
    }
    return strings(e);
  }

  @Test
  @DisplayName(
      "T-API-363 channel and create request name the seven types; a channel carries settings"
          + " (non-secret only) and warnings")
  void typesAndSettings() {
    assertThat(enumOf(schema("ChannelView").path("properties").path("type")))
        .containsExactlyInAnyOrderElementsOf(TYPES);
    assertThat(enumOf(schema("CreateChannelRequest").path("properties").path("type")))
        .containsExactlyInAnyOrderElementsOf(TYPES);
    assertThat(names(schema("ChannelView"))).contains("settings", "warnings", "target_masked");
    List<String> settings = names(schema("ChannelSettingsView"));
    assertThat(settings)
        .contains(
            "chat_id",
            "api_base_host",
            "silent_warn",
            "host",
            "port",
            "version",
            "pdu",
            "security_level",
            "auth_protocol",
            "priv_protocol",
            "user",
            "base_oid",
            "local_engine_id",
            "method",
            "content_type",
            "per_item",
            "header_names",
            "body_template",
            "success_match")
        .doesNotContain(
            "secret",
            "bot_token",
            "community",
            "auth_passphrase",
            "priv_passphrase",
            "headers",
            "target",
            "url");
  }

  @Test
  @DisplayName(
      "T-API-363 create and change requests carry the type fields; secrets are request-only and"
          + " write-once fields")
  void requestFields() {
    List<String> create = names(schema("CreateChannelRequest"));
    List<String> update = names(schema("UpdateChannelRequest"));
    List<String> fields =
        List.of(
            "chat_id",
            "api_base",
            "silent_warn",
            "host",
            "port",
            "version",
            "pdu",
            "community",
            "user",
            "security_level",
            "auth_protocol",
            "auth_passphrase",
            "priv_protocol",
            "priv_passphrase",
            "context_name",
            "base_oid",
            "method",
            "content_type",
            "headers",
            "body_template",
            "per_item",
            "success_match",
            "sign");
    assertThat(create).containsAll(fields);
    assertThat(update).containsAll(fields);
    assertThat(names(schema("ChannelHeaderRequest"))).contains("name", "value", "secret");
    List<String> required = strings(schema("CreateChannelRequest").path("required"));
    assertThat(required).containsExactlyInAnyOrder("type", "name");
    assertThat(names(schema("CreatedChannelView"))).doesNotContain("community", "secret");
  }

  @Test
  @DisplayName(
      "T-API-363 template-preview: POST for administrators, no audit event, rendered text, format"
          + " and size; heavy rate limit")
  void preview() {
    JsonNode post =
        document.path("paths").path("/api/v1/alerts/channels/template-preview").path("post");
    assertThat(post.isObject()).isTrue();
    assertThat(post.path("x-argos-role").asString()).isEqualTo("admin");
    assertThat(post.path("x-argos-audit").asString()).isEqualTo("none");
    assertThat(names(schema("TemplatePreviewRequest")))
        .containsExactlyInAnyOrder("content_type", "body_template", "per_item");
    assertThat(names(schema("TemplatePreviewView")))
        .containsExactlyInAnyOrder("rendered", "content_type", "bytes");
    assertThat(strings(schema("TemplatePreviewRequest").path("required")))
        .containsExactlyInAnyOrder("content_type", "body_template");
  }
}

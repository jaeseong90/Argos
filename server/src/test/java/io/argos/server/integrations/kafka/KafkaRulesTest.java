/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.kafka;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.integrations.TargetRules.Invalid;
import io.argos.server.integrations.kafka.KafkaSettings.SaslMechanism;
import io.argos.server.integrations.kafka.KafkaSettings.Security;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.ThrowingSupplier;

/** T-SV-620 (docs/27 section 3.2.1): validation of a registered Kafka cluster. */
@Tag("req:C-335")
class KafkaRulesTest {

  private static void refused(ThrowingSupplier<?> call, String field, String code) {
    assertThatThrownBy(call::get)
        .isInstanceOf(Invalid.class)
        .satisfies(
            e -> {
              assertThat(((Invalid) e).field()).isEqualTo(field);
              assertThat(((Invalid) e).code()).isEqualTo(code);
            });
  }

  @Test
  @DisplayName(
      "T-SV-620a bootstrap servers need host:port, drop duplicates, keep IPv6 in brackets and"
          + " refuse unspecified addresses and more than 10 entries")
  void bootstrap() {
    assertThat(KafkaRules.bootstrap(List.of("b-1.kafka.example:9096", " b-1.kafka.example:9096")))
        .containsExactly("b-1.kafka.example:9096");
    assertThat(KafkaRules.bootstrap(List.of("[fd00::1]:9092")))
        .singleElement()
        .satisfies(s -> assertThat(s).startsWith("[fd00:").endsWith("]:9092"));
    refused(
        () -> KafkaRules.bootstrap(List.of("kafka.example")), "bootstrap_servers", "port_required");
    refused(() -> KafkaRules.bootstrap(List.of("kafka:0")), "bootstrap_servers", "invalid");
    refused(() -> KafkaRules.bootstrap(List.of()), "bootstrap_servers", "required");
    List<String> eleven = new java.util.ArrayList<>();
    for (int i = 0; i < 11; i++) {
      eleven.add("k" + i + ".example:9092");
    }
    refused(() -> KafkaRules.bootstrap(eleven), "bootstrap_servers", "max_10");
  }

  @Test
  @DisplayName(
      "T-SV-620b SASL: a mechanism with sasl_* only, AWS_MSK_IAM only over SASL_SSL and without"
          + " user or password, SCRAM needs a user; a role ARN only with AWS_MSK_IAM")
  void sasl() {
    assertThat(KafkaRules.mechanism("scram_sha_512", Security.SASL_SSL))
        .isEqualTo(SaslMechanism.SCRAM_SHA_512);
    refused(() -> KafkaRules.mechanism(null, Security.SASL_SSL), "sasl_mechanism", "required");
    refused(() -> KafkaRules.mechanism("plain", Security.SSL), "sasl_mechanism", "not_applicable");
    refused(
        () -> KafkaRules.mechanism("aws_msk_iam", Security.SASL_PLAINTEXT),
        "sasl_mechanism",
        "requires_sasl_ssl");
    refused(() -> KafkaRules.username(null, SaslMechanism.SCRAM_SHA_256), "username", "required");
    refused(
        () -> KafkaRules.username("argos", SaslMechanism.AWS_MSK_IAM),
        "username",
        "not_applicable");
    refused(
        () -> KafkaRules.password("secret", SaslMechanism.AWS_MSK_IAM),
        "password",
        "not_applicable");
    assertThat(
            KafkaRules.roleArn(
                "arn:aws:iam::123456789012:role/argos-msk-read", SaslMechanism.AWS_MSK_IAM))
        .isEqualTo("arn:aws:iam::123456789012:role/argos-msk-read");
    refused(
        () ->
            KafkaRules.roleArn("arn:aws:iam::123456789012:role/argos", SaslMechanism.SCRAM_SHA_512),
        "aws_role_arn",
        "requires_aws_msk_iam");
    refused(
        () -> KafkaRules.roleArn("arn:aws:iam::1:role/x", SaslMechanism.AWS_MSK_IAM),
        "aws_role_arn",
        "invalid");
  }

  @Test
  @DisplayName(
      "T-SV-620c TLS-only settings are refused without TLS; the MSK ARN, intervals, stall window,"
          + " expected brokers, filters and watched topics are checked")
  void others() {
    refused(
        () -> KafkaRules.caBundle("-----BEGIN CERTIFICATE-----", Security.PLAINTEXT),
        "ca_bundle",
        "requires_tls");
    refused(
        () -> KafkaRules.verifyHostname(false, Security.PLAINTEXT),
        "tls_verify_hostname",
        "requires_tls");
    assertThat(
            KafkaRules.mskArn(
                "arn:aws:kafka:ap-northeast-2:123456789012:cluster/orders/0a1b2c3d-4e5f-1"))
        .startsWith("arn:aws:kafka:");
    refused(() -> KafkaRules.mskArn("arn:aws:rds:x"), "msk_cluster_arn", "invalid");
    assertThat(KafkaRules.interval(null)).isEqualTo(30);
    refused(() -> KafkaRules.interval(5), "interval_seconds", "out_of_range");
    assertThat(KafkaRules.stallWindow(null)).isEqualTo(300);
    assertThat(KafkaRules.expectedBrokers(0)).isNull();
    refused(() -> KafkaRules.expectedBrokers(5_000), "expected_brokers", "invalid");
    refused(() -> KafkaRules.regex("group_include", "(["), "group_include", "invalid_regex");
    List<KafkaSettings.WatchedTopic> w =
        KafkaRules.watched(
            List.of(
                new KafkaRules.WatchedInput("orders", null, null),
                new KafkaRules.WatchedInput(null, "payments-.*", 120)));
    assertThat(w)
        .containsExactly(
            new KafkaSettings.WatchedTopic("orders", false, 600),
            new KafkaSettings.WatchedTopic("payments-.*", true, 120));
    refused(
        () -> KafkaRules.watched(List.of(new KafkaRules.WatchedInput("a b", null, null))),
        "watched_topics",
        "invalid_topic");
  }
}

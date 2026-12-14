/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.embedded.kafka.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.integrations.kafka.KafkaAdminFactory.Connection;
import io.argos.server.integrations.kafka.KafkaFailure;
import io.argos.server.integrations.kafka.KafkaReasons;
import io.argos.server.integrations.kafka.KafkaSettings.SaslMechanism;
import io.argos.server.integrations.kafka.KafkaSettings.Security;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import javax.security.auth.login.AppConfigurationEntry;
import org.apache.kafka.common.config.types.Password;
import org.apache.kafka.common.errors.GroupAuthorizationException;
import org.apache.kafka.common.errors.SaslAuthenticationException;
import org.apache.kafka.common.errors.SslAuthenticationException;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.security.JaasContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-622 (docs/27 section 3.2.1, SEC-141): the Kafka client configuration of a connection and the
 * mapping of client errors to reasons whose details carry class names only.
 */
@Tag("req:SEC-141")
class ClientKafkaAdminFactoryTest {

  private static Connection connection(
      Security security,
      SaslMechanism mechanism,
      String username,
      String password,
      String caPem,
      boolean verifyHostname,
      String roleArn,
      String region) {
    return new Connection(
        "argos-monitor-12345678",
        List.of("b-1.kafka.example:9096", "b-2.kafka.example:9096"),
        security,
        mechanism,
        username,
        password,
        caPem,
        verifyHostname,
        roleArn,
        region);
  }

  /** The options of a JAAS line as Kafka parses it. */
  private static Map<String, Object> options(Object jaas) {
    JaasContext c =
        JaasContext.loadClientContext(Map.of("sasl.jaas.config", new Password(jaas.toString())));
    List<AppConfigurationEntry> e = c.configurationEntries();
    assertThat(e).hasSize(1);
    return new java.util.HashMap<>(e.get(0).getOptions());
  }

  @Test
  @DisplayName(
      "T-SV-622a PLAINTEXT: bootstrap list, client id, 10 s requests, no metric reporter or push"
          + " and no SASL or TLS keys")
  void plaintext() {
    Map<String, Object> m =
        ClientKafkaAdminFactory.config(
            connection(Security.PLAINTEXT, null, null, null, null, true, null, null));
    assertThat(m)
        .containsEntry("bootstrap.servers", "b-1.kafka.example:9096,b-2.kafka.example:9096")
        .containsEntry("client.id", "argos-monitor-12345678")
        .containsEntry("security.protocol", "PLAINTEXT")
        .containsEntry("request.timeout.ms", 10_000)
        .containsEntry("enable.metrics.push", false)
        .containsEntry("metric.reporters", "")
        .doesNotContainKeys("sasl.mechanism", "sasl.jaas.config", "ssl.truststore.certificates");
  }

  @Test
  @DisplayName(
      "T-SV-622b SASL_SSL SCRAM: the JAAS line parses back to the exact user and password even"
          + " with quotes, backslashes and semicolons; a PEM CA is the trust store; host name"
          + " verification can be turned off")
  void scram() {
    String password = "p\"a\\ss;w=rd'}";
    Map<String, Object> m =
        ClientKafkaAdminFactory.config(
            connection(
                Security.SASL_SSL,
                SaslMechanism.SCRAM_SHA_512,
                "argos \"monitor\"",
                password,
                "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----\n",
                false,
                null,
                null));
    assertThat(m)
        .containsEntry("security.protocol", "SASL_SSL")
        .containsEntry("sasl.mechanism", "SCRAM-SHA-512")
        .containsEntry("ssl.truststore.type", "PEM")
        .containsEntry("ssl.endpoint.identification.algorithm", "");
    Map<String, Object> o = options(m.get("sasl.jaas.config"));
    assertThat(o.get("username")).isEqualTo("argos \"monitor\"");
    assertThat(o.get("password")).isEqualTo(password);
    assertThat(m.get("sasl.jaas.config").toString())
        .startsWith("org.apache.kafka.common.security.scram.ScramLoginModule required");
    assertThatThrownBy(
            () ->
                ClientKafkaAdminFactory.config(
                    connection(
                        Security.SASL_SSL, SaslMechanism.PLAIN, "u", null, null, true, null, null)))
        .isInstanceOf(KafkaFailure.class)
        .satisfies(
            e -> assertThat(((KafkaFailure) e).reason()).isEqualTo(KafkaReasons.CONFIGURATION));
  }

  @Test
  @DisplayName(
      "T-SV-622c AWS_MSK_IAM: the MSK IAM login module and callback handler, the default"
          + " credential chain without a role, or the role ARN with a session name and the STS"
          + " region")
  void awsIam() {
    Map<String, Object> plain =
        ClientKafkaAdminFactory.config(
            connection(
                Security.SASL_SSL, SaslMechanism.AWS_MSK_IAM, null, null, null, true, null, null));
    assertThat(plain)
        .containsEntry("sasl.mechanism", "AWS_MSK_IAM")
        .containsEntry(
            "sasl.client.callback.handler.class", ClientKafkaAdminFactory.IAM_CALLBACK_HANDLER);
    assertThat(options(plain.get("sasl.jaas.config"))).isEmpty();
    Map<String, Object> role =
        ClientKafkaAdminFactory.config(
            connection(
                Security.SASL_SSL,
                SaslMechanism.AWS_MSK_IAM,
                null,
                null,
                null,
                true,
                "arn:aws:iam::123456789012:role/argos-msk-read",
                "ap-northeast-2"));
    assertThat(options(role.get("sasl.jaas.config")))
        .containsEntry("awsRoleArn", "arn:aws:iam::123456789012:role/argos-msk-read")
        .containsEntry("awsRoleSessionName", "argos-monitor")
        .containsEntry("awsStsRegion", "ap-northeast-2");
  }

  @Test
  @DisplayName(
      "T-SV-622d client errors map to reasons (TLS, sign-in, AWS credentials, authorization,"
          + " unreachable on the first call, timeout later) and details name classes only, never"
          + " the error message")
  void errors() {
    String secret = "message-with-secret-hunter2";
    KafkaFailure tls =
        KafkaErrors.failure(
            new SslAuthenticationException(secret), KafkaErrors.Call.CONNECT, false);
    assertThat(tls.reason()).isEqualTo(KafkaReasons.TLS_FAILED);
    KafkaFailure auth =
        KafkaErrors.failure(
            new ExecutionException(new SaslAuthenticationException(secret)),
            KafkaErrors.Call.OTHER,
            false);
    assertThat(auth.reason()).isEqualTo(KafkaReasons.AUTH_FAILED);
    assertThat(
            KafkaErrors.failure(
                    new SaslAuthenticationException(secret), KafkaErrors.Call.OTHER, true)
                .reason())
        .isEqualTo(KafkaReasons.AWS_CREDENTIALS);
    KafkaFailure group =
        KafkaErrors.failure(new GroupAuthorizationException(secret), KafkaErrors.Call.OTHER, false);
    assertThat(group.reason()).isEqualTo(KafkaReasons.NOT_AUTHORIZED);
    assertThat(
            KafkaErrors.failure(new TimeoutException(secret), KafkaErrors.Call.CONNECT, false)
                .reason())
        .isEqualTo(KafkaReasons.UNREACHABLE);
    assertThat(
            KafkaErrors.failure(new TimeoutException(secret), KafkaErrors.Call.OTHER, false)
                .reason())
        .isEqualTo(KafkaReasons.TIMEOUT);
    for (KafkaFailure f : List.of(tls, auth, group)) {
      assertThat(f.detail()).doesNotContain(secret);
      assertThat(f.getMessage()).doesNotContain(secret);
    }
    assertThat(auth.detail()).isEqualTo("SaslAuthenticationException");
  }
}

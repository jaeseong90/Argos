/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.embedded.kafka.client;

import io.argos.server.integrations.kafka.KafkaAdmin;
import io.argos.server.integrations.kafka.KafkaAdminFactory;
import io.argos.server.integrations.kafka.KafkaFailure;
import io.argos.server.integrations.kafka.KafkaReasons;
import io.argos.server.integrations.kafka.KafkaSettings.SaslMechanism;
import io.argos.server.integrations.kafka.KafkaSettings.Security;
import java.util.HashMap;
import java.util.Map;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.common.KafkaException;
import org.jspecify.annotations.Nullable;

/**
 * Opens Kafka Admin clients ({@code kafka-clients}) for the runner and the connection test.
 *
 * <p>The client configuration: one request waits at most {@value #REQUEST_TIMEOUT_MS} ms (docs/27
 * section 3.2.2); no JMX reporter and no client metrics pushed to the brokers ({@code
 * metric.reporters} empty, {@code enable.metrics.push=false}); SCRAM and PLAIN sign in with a JAAS
 * line built here (the password lives in that {@code Password} value only, which Kafka never logs);
 * {@code AWS_MSK_IAM} uses the MSK IAM module with the server's default AWS credentials and, when
 * given, the role it assumes (docs/27 section 3.2.1); TLS trusts the cluster's CA bundle (PEM) when
 * one is set, else the JDK's.
 */
public final class ClientKafkaAdminFactory implements KafkaAdminFactory {

  /** The request timeout of every Admin call (docs/27 section 3.2.2). */
  static final int REQUEST_TIMEOUT_MS = 10_000;

  /** The MSK IAM login module (aws-msk-iam-auth, named by class only). */
  static final String IAM_LOGIN_MODULE = "software.amazon.msk.auth.iam.IAMLoginModule";

  /** The MSK IAM SASL callback handler. */
  static final String IAM_CALLBACK_HANDLER =
      "software.amazon.msk.auth.iam.IAMClientCallbackHandler";

  @Override
  public KafkaAdmin open(Connection connection) {
    Map<String, Object> config = config(connection);
    Thread current = Thread.currentThread();
    ClassLoader before = current.getContextClassLoader();
    // The login modules and callback handlers are loaded through the context class loader.
    current.setContextClassLoader(ClientKafkaAdminFactory.class.getClassLoader());
    try {
      Admin admin = Admin.create(config);
      return new ClientKafkaAdmin(admin, connection.saslMechanism() == SaslMechanism.AWS_MSK_IAM);
    } catch (KafkaException e) {
      throw KafkaErrors.failure(
          e, KafkaErrors.Call.CONNECT, connection.saslMechanism() == SaslMechanism.AWS_MSK_IAM);
    } finally {
      current.setContextClassLoader(before);
    }
  }

  /** The client configuration of a connection (also read by the tests). */
  static Map<String, Object> config(Connection c) {
    Map<String, Object> m = new HashMap<>();
    m.put("bootstrap.servers", String.join(",", c.bootstrapServers()));
    m.put("client.id", c.clientId());
    m.put("security.protocol", c.security().name());
    m.put("request.timeout.ms", REQUEST_TIMEOUT_MS);
    m.put("default.api.timeout.ms", REQUEST_TIMEOUT_MS + 5_000);
    m.put("socket.connection.setup.timeout.ms", 5_000);
    m.put("socket.connection.setup.timeout.max.ms", REQUEST_TIMEOUT_MS);
    m.put("reconnect.backoff.ms", 1_000);
    m.put("reconnect.backoff.max.ms", REQUEST_TIMEOUT_MS);
    m.put("metric.reporters", "");
    m.put("enable.metrics.push", false);
    boolean tls = c.security() == Security.SSL || c.security() == Security.SASL_SSL;
    if (tls) {
      m.put("ssl.endpoint.identification.algorithm", c.verifyHostname() ? "https" : "");
      if (c.caPem() != null) {
        m.put("ssl.truststore.type", "PEM");
        m.put("ssl.truststore.certificates", c.caPem());
      }
    }
    SaslMechanism mech = c.saslMechanism();
    if (mech != null) {
      m.put("sasl.mechanism", mech.kafkaName());
      if (mech == SaslMechanism.AWS_MSK_IAM) {
        m.put("sasl.jaas.config", iamJaas(c.awsRoleArn(), c.awsRegion()));
        m.put("sasl.client.callback.handler.class", IAM_CALLBACK_HANDLER);
      } else {
        if (c.username() == null || c.password() == null) {
          throw new KafkaFailure(KafkaReasons.CONFIGURATION, "user name and password required");
        }
        String module =
            mech == SaslMechanism.PLAIN
                ? "org.apache.kafka.common.security.plain.PlainLoginModule"
                : "org.apache.kafka.common.security.scram.ScramLoginModule";
        m.put(
            "sasl.jaas.config",
            module
                + " required username=\""
                + jaasQuote(c.username())
                + "\" password=\""
                + jaasQuote(c.password())
                + "\";");
      }
    }
    return m;
  }

  /** The JAAS line of the MSK IAM module. */
  static String iamJaas(@Nullable String roleArn, @Nullable String region) {
    StringBuilder b = new StringBuilder(IAM_LOGIN_MODULE).append(" required");
    if (roleArn != null) {
      b.append(" awsRoleArn=\"").append(jaasQuote(roleArn)).append('"');
      b.append(" awsRoleSessionName=\"argos-monitor\"");
      if (region != null) {
        b.append(" awsStsRegion=\"").append(jaasQuote(region)).append('"');
      }
    }
    return b.append(';').toString();
  }

  /** A value inside double quotes of a JAAS line (Kafka's parser reads backslash escapes). */
  static String jaasQuote(String value) {
    return value.replace("\\", "\\\\").replace("\"", "\\\"");
  }
}

/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.kafka;

import io.argos.server.integrations.spi.ItemStatus;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The reason codes of the Kafka collection (docs/27 section 3.2) with their fix hints: the {@code
 * kafka} item of a cluster and the steps of a connection test.
 */
public final class KafkaReasons {

  private KafkaReasons() {}

  /** No bootstrap server or broker could be reached (DNS, refused, connect timeout). */
  public static final String UNREACHABLE = "kafka_unreachable";

  /** The brokers were reached but did not answer within the request timeout. */
  public static final String TIMEOUT = "kafka_timeout";

  /** SASL sign-in failed (user, password or mechanism). */
  public static final String AUTH_FAILED = "kafka_auth_failed";

  /** The TLS handshake or the certificate check failed. */
  public static final String TLS_FAILED = "kafka_tls_failed";

  /** The user may not describe the cluster or its topics. */
  public static final String NOT_AUTHORIZED = "kafka_not_authorized";

  /** The user may not read the consumer groups (group metrics are missing). */
  public static final String GROUPS_NOT_AUTHORIZED = "kafka_groups_not_authorized";

  /** The user may not read the topic configurations (the under min ISR count is missing). */
  public static final String CONFIGS_NOT_AUTHORIZED = "kafka_configs_not_authorized";

  /** More topics, partitions or groups than one poll reads: the first ones by name were read. */
  public static final String LIMIT_EXCEEDED = "kafka_limit_exceeded";

  /** AWS IAM sign-in of MSK failed: no credentials, or the role could not be assumed. */
  public static final String AWS_CREDENTIALS = "kafka_aws_credentials";

  /** The settings cannot be used (a library or option is missing). */
  public static final String CONFIGURATION = "kafka_configuration";

  /** The stored password cannot be opened (master key missing or replaced). */
  public static final String SECRET_UNAVAILABLE = "secret_unavailable";

  /** Any other error of the Kafka client. */
  public static final String ERROR = "kafka_error";

  /** Every code with its hint, in display order. */
  public static final Map<String, String> HINTS = hints();

  /** The hint of a code (the generic error's hint for a code outside the list). */
  public static String hint(String code) {
    String h = HINTS.get(code);
    return h == null ? HINTS.get(ERROR) : h;
  }

  /** How bad a failure of this code is for the item. */
  public static ItemStatus status(String code) {
    return switch (code) {
      case GROUPS_NOT_AUTHORIZED, CONFIGS_NOT_AUTHORIZED, LIMIT_EXCEEDED -> ItemStatus.WARNING;
      default -> ItemStatus.CRITICAL;
    };
  }

  private static Map<String, String> hints() {
    Map<String, String> m = new LinkedHashMap<>();
    m.put(
        UNREACHABLE,
        "No broker answered. Check the bootstrap servers (host and port of the listener for this"
            + " security protocol), DNS, and that the Argos server may open TCP connections to"
            + " every broker (security groups, firewalls). Brokers must advertise addresses the"
            + " Argos server can reach.");
    m.put(
        TIMEOUT,
        "The brokers did not answer within 10 seconds. Check the broker load and the network"
            + " between the Argos server and the brokers; Argos backs off and retries.");
    m.put(
        AUTH_FAILED,
        "The brokers refused the sign-in. Check the SASL mechanism, the user name and the"
            + " password (enter it again), and that the user exists for this mechanism"
            + " (kafka-configs --describe --entity-type users).");
    m.put(
        TLS_FAILED,
        "The TLS connection failed. Check that the port is a TLS listener, that the CA bundle"
            + " contains the CA of the broker certificates and that the certificates name the"
            + " broker host names (or turn host name verification off knowingly).");
    m.put(
        NOT_AUTHORIZED,
        "The user may not describe the cluster or its topics. Grant DESCRIBE on the cluster and"
            + " on the topics (kafka-acls ... --operation Describe), or the MSK IAM actions"
            + " kafka-cluster:Connect, kafka-cluster:DescribeCluster, kafka-cluster:DescribeTopic.");
    m.put(
        GROUPS_NOT_AUTHORIZED,
        "The cluster is collected, but some consumer groups could not be read. Grant DESCRIBE on"
            + " the groups (and on their topics), or the MSK IAM action kafka-cluster:DescribeGroup.");
    m.put(
        CONFIGS_NOT_AUTHORIZED,
        "The topic configurations could not be read, so partitions under min ISR are not counted."
            + " Grant DESCRIBE_CONFIGS on the topics, or the MSK IAM action"
            + " kafka-cluster:DescribeTopicDynamicConfiguration.");
    m.put(
        LIMIT_EXCEEDED,
        "The cluster has more topics, partitions or consumer groups than one poll reads (2,000"
            + " topics, 50,000 partitions, 500 groups). Use the include and exclude filters to"
            + " choose what to watch; the first ones by name are read meanwhile.");
    m.put(
        AWS_CREDENTIALS,
        "AWS IAM sign-in failed. The server uses its own AWS credentials (instance role,"
            + " container credentials or the AWS environment variables); check that they exist,"
            + " that the role (if set) may be assumed, and that the policy allows"
            + " kafka-cluster:Connect on this cluster.");
    m.put(
        CONFIGURATION,
        "The settings cannot be used by the Kafka client. Check the security protocol, the SASL"
            + " mechanism and the CA bundle.");
    m.put(
        SECRET_UNAVAILABLE,
        "The stored password cannot be opened: the server's master key is missing or was"
            + " replaced. Restore the master key file or enter the password again.");
    m.put(
        ERROR,
        "The Kafka client reported an error. Argos retries with backoff; the detail shows the"
            + " error class.");
    return Collections.unmodifiableMap(m);
  }
}

/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.entity.api;

import java.util.Locale;

/** Kinds of entities (ADR-0011 C-288). The key is stored and appears in the API. */
public enum EntityKind {
  /** An application of the APM, {@code (name, env)} = {@code app_id}. */
  SERVICE("service"),
  /** One agent process ({@code instance_id}). */
  INSTANCE("instance"),
  /** A machine: the normalised host name (plus the machine id when known). */
  HOST("host"),
  /** A database server instance: vendor, host and port (Oracle: plus the service name). */
  DATABASE("database"),
  /**
   * A network device polled with SNMP (ADR-0011 C-307 (7), docs/24 section 9.1): identity {@code
   * <namespace>/<address>[:port]}.
   */
  NETWORK_DEVICE("network_device"),
  /**
   * A monitored interface of a network device (only monitored ones; docs/24 section 9.1): identity
   * {@code <device identity>#<basis>} (ifName, ifDescr or {@code idx:<ifIndex>}, docs/24 section
   * 5.6).
   */
  NETWORK_INTERFACE("network_interface"),
  /**
   * A Kafka cluster (ADR-0011 C-333, docs/27 section 2.1): identity the AWS MSK cluster ARN, or
   * {@code kafka:<cluster.id>} of a self-run cluster (an MSK cluster registered for the Kafka
   * integration too gets that key as an alias).
   */
  KAFKA_CLUSTER("kafka_cluster"),
  /** A broker of a Kafka cluster: identity {@code <cluster identity>/<broker id>}. */
  KAFKA_BROKER("kafka_broker"),
  /** A consumer group of a Kafka cluster: identity {@code <cluster identity>/<group id>}. */
  KAFKA_CONSUMER_GROUP("kafka_consumer_group"),
  /**
   * A CloudWatch resource of an AWS account connection that is no EC2 instance (ADR-0011 C-347,
   * docs/27 section 2.1): identity {@code aws:<AWS account id>:<region>:<namespace>:<dimension>=
   * <value>} (an ALB, a NAT gateway, an SQS queue ... of the extra metrics), {@code aws:<AWS
   * account id>:<region>:<namespace>} for extra metrics without a resource dimension, and {@code
   * aws:<AWS account id>:<region>} for the account and region of a connection (its {@code
   * aws_collection_ok}).
   */
  AWS_RESOURCE("aws_resource");

  private final String key;

  EntityKind(String key) {
    this.key = key;
  }

  /** The stored and API name. */
  public String key() {
    return key;
  }

  /** The kind of a stored or API name; IllegalArgumentException for an unknown one. */
  public static EntityKind of(String key) {
    String k = key == null ? "" : key.strip().toLowerCase(Locale.ROOT);
    for (EntityKind kind : values()) {
      if (kind.key.equals(k)) {
        return kind;
      }
    }
    throw new IllegalArgumentException("unknown entity kind: " + key);
  }
}

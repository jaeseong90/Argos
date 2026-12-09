/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.entity.api;

import java.util.Locale;

/** Directed relations between entities (ADR-0011 C-288). */
public enum RelationKind {
  /** instance -> service. */
  INSTANCE_OF("instance_of"),
  /** instance -> host. */
  RUNS_ON("runs_on"),
  /** service -> database (from the agent's {@code db_target}). */
  USES("uses"),
  /** database -> host (when the database host is also a known host). */
  HOSTED_ON("hosted_on"),
  /** service -> service (distributed traces). */
  CALLS("calls"),
  /**
   * database instance -> database cluster (an Aurora or RDS cluster member, a replica set member;
   * ADR-0011 C-301).
   */
  MEMBER_OF("member_of"),
  /** network interface -> network device (ADR-0011 C-307 (7)). */
  INTERFACE_OF("interface_of"),
  /**
   * network interface -> network interface, from LLDP or CDP neighbours (both directions are
   * recorded; ADR-0011 C-307 (7)).
   */
  CONNECTED_TO("connected_to"),
  /**
   * network device -> upstream network device, set by an administrator (LLDP only suggests it);
   * topology inhibition follows it (ADR-0011 C-307 (13) PD-4).
   */
  DEPENDS_ON("depends_on");

  private final String key;

  RelationKind(String key) {
    this.key = key;
  }

  /** The stored and API name. */
  public String key() {
    return key;
  }

  /** The relation of a stored or API name; IllegalArgumentException for an unknown one. */
  public static RelationKind of(String key) {
    String k = key == null ? "" : key.strip().toLowerCase(Locale.ROOT);
    for (RelationKind relation : values()) {
      if (relation.key.equals(k)) {
        return relation;
      }
    }
    throw new IllegalArgumentException("unknown relation: " + key);
  }
}

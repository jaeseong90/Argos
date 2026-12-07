/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.entity;

import java.util.List;
import java.util.Set;

/** The producers of the entity catalog ({@code entity_sources.source}, V028). */
public final class EntitySources {

  /** An agent Hello (service, instance, host and their relations). */
  public static final String AGENT = "agent";

  /** A {@code db_target} dictionary entry (database entities and {@code uses}). */
  public static final String DISCOVERY = "discovery";

  /** A monitoring target of the integrations runner. */
  public static final String INTEGRATION = "integration";

  /** An administrator. */
  public static final String ADMIN = "admin";

  /** Tag precedence: a later producer's tag wins over an earlier one's of the same key. */
  public static final List<String> PRECEDENCE = List.of(DISCOVERY, AGENT, INTEGRATION, ADMIN);

  /** Producers whose entities and relations age out after 90 days unseen. */
  public static final Set<String> AGING = Set.of(AGENT, DISCOVERY);

  private EntitySources() {}

  /** Whether {@code source} is a known producer. */
  public static boolean known(String source) {
    return PRECEDENCE.contains(source);
  }
}

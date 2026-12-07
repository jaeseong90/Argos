/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.entity.api;

import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * What a producer knows about an entity (ADR-0011 C-288). {@code tags} are the producer's own tags
 * (keys {@code [a-z_][a-z0-9_]{0,31}}, values 1 to 128 characters, at most 32); the registry keeps
 * them per source, so one producer never removes another's tags. Values for the reserved keys of
 * {@code io.argos.server.metricstore.api.MetricTags#RESERVED} are ignored (and counted): the
 * catalog computes those itself.
 *
 * @param kind the kind
 * @param identityKey the identity (for a database: {@link DatabaseIdentity#key})
 * @param name the display name (operator-typed or collected; rendered as text only), or null: the
 *     identity
 * @param env the environment, or null when the producer does not know it
 * @param tags the producer's tags
 * @param source the producer: {@code agent}, {@code discovery}, {@code integration} or {@code
 *     admin}
 */
public record EntityUpsert(
    EntityKind kind,
    String identityKey,
    String name,
    String env,
    Map<String, String> tags,
    String source) {

  /** Fills the defaults and copies the tags. */
  public EntityUpsert {
    Objects.requireNonNull(kind, "kind");
    Objects.requireNonNull(identityKey, "identityKey");
    Objects.requireNonNull(source, "source");
    name = name == null || name.isBlank() ? identityKey : name;
    tags = tags == null ? Map.of() : Map.copyOf(new TreeMap<>(tags));
  }

  /** The id this upsert creates or refreshes. */
  public long id() {
    return EntityIds.of(kind, identityKey);
  }
}

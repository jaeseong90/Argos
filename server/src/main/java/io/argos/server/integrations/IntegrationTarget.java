/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations;

import io.argos.server.integrations.spi.TargetInfo;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * A monitored database as stored ({@code integration_targets}, V030): the spec, where it runs, the
 * encrypted password (an envelope string, never plaintext) and the operator's choices.
 *
 * @param id the target id
 * @param name the operator's name (1 to 100 characters, unique ignoring case)
 * @param spec where and how to connect
 * @param placement self-hosted or AWS (region, cluster)
 * @param passwordEnvelope the {@code SecretField.INTEGRATION_PASSWORD} envelope
 * @param items per collection item id, the operator's setting (items not listed use their defaults)
 * @param enabled whether the runner collects from it
 * @param serverVersion the last server version the runner saw (major.minor), or null; automatic
 *     driver selection uses it after a restart
 * @param serverVersionText the server's own version text, or null
 * @param createdAt creation
 * @param createdBy the creating user's name, or null (deleted user, CLI)
 * @param updatedAt last change (the runner reconnects when it changes)
 * @param updatedBy the changing user's name, or null
 */
public record IntegrationTarget(
    UUID id,
    String name,
    TargetSpec spec,
    Placement placement,
    String passwordEnvelope,
    Map<String, ItemSetting> items,
    boolean enabled,
    @Nullable String serverVersion,
    @Nullable String serverVersionText,
    Instant createdAt,
    @Nullable String createdBy,
    Instant updatedAt,
    @Nullable String updatedBy) {

  /** Copies the items in id order. */
  public IntegrationTarget {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(spec, "spec");
    Objects.requireNonNull(placement, "placement");
    Objects.requireNonNull(passwordEnvelope, "passwordEnvelope");
    items = items == null ? Map.of() : Map.copyOf(new TreeMap<>(items));
  }

  /** What a collection item may know. */
  public TargetInfo info() {
    return new TargetInfo(
        id, name, spec.vendor(), spec.entityId(), spec.identityKey(), spec.database());
  }

  /** The same target with another last-seen server version. */
  public IntegrationTarget withServerVersion(
      @Nullable String version, @Nullable String versionText) {
    return new IntegrationTarget(
        id,
        name,
        spec,
        placement,
        passwordEnvelope,
        items,
        enabled,
        version,
        versionText,
        createdAt,
        createdBy,
        updatedAt,
        updatedBy);
  }

  @Override
  public String toString() {
    return "IntegrationTarget[id=" + id + ", " + spec.destination() + "]";
  }
}

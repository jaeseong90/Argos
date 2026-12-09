/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.integrations.IntegrationTarget;
import io.argos.server.integrations.TargetRules;
import io.argos.server.integrations.Variant;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * A monitored database with its CloudWatch settings.
 *
 * @param target the integration target (variant {@code aws_rds} or {@code aws_aurora}, with a
 *     region)
 * @param settings its CloudWatch settings
 * @param lastPointAt the newest data point written for it, or null
 */
public record CloudWatchTarget(
    IntegrationTarget target, CloudWatchSettings settings, @Nullable Instant lastPointAt) {

  public CloudWatchTarget {
    Objects.requireNonNull(target, "target");
    Objects.requireNonNull(settings, "settings");
  }

  /** The target id. */
  public UUID id() {
    return target.id();
  }

  /** The region, or empty when the target has none. */
  public Optional<String> region() {
    return Optional.ofNullable(target.placement().awsRegion());
  }

  /** The DB instance identifier, or empty when neither the settings nor the host give one. */
  public Optional<String> instanceIdentifier() {
    try {
      return Optional.of(
          AwsRules.instanceIdentifier(settings.instanceIdentifier(), target.spec().host()));
    } catch (TargetRules.Invalid e) {
      return Optional.empty();
    }
  }

  /** The DATABASE entity of the instance. */
  public long entityId() {
    return target.spec().entityId();
  }

  /** The cluster identifier of the target's placement, or null. */
  public @Nullable String clusterIdentifier() {
    return target.placement().clusterIdentifier();
  }

  /** The DATABASE entity of the cluster, or null. */
  public @Nullable Long clusterEntityId() {
    return target.placement().clusterEntityId(vendor());
  }

  /** The cluster's identity key (one poller per cluster writes the cluster metrics), or null. */
  public @Nullable String clusterKey() {
    return target.placement().clusterIdentityKey(vendor());
  }

  /** The vendor. */
  public Vendor vendor() {
    return target.spec().vendor();
  }

  /** Whether the placement says Aurora. */
  public boolean aurora() {
    return target.placement().variant() == Variant.AWS_AURORA;
  }

  /** Whether CloudWatch should be polled for it now. */
  public boolean active() {
    return settings.enabled() && target.enabled() && target.placement().variant().aws();
  }
}

/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations;

import io.argos.server.entity.api.DatabaseIdentity;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Where a monitored database runs (PM update of C-295 (4)): the variant and, for AWS, the region
 * and the cluster. CloudWatch collection (stage 2) will use the region; stage 1 stores it.
 *
 * @param variant the variant
 * @param awsRegion the AWS region ({@code ap-northeast-2}), AWS variants only, or null
 * @param clusterIdentifier the DB cluster identifier (lower-case), AWS variants only, or null
 * @param clusterEndpoint the cluster (writer) endpoint host, or null
 * @param readerEndpoint the reader endpoint host, or null
 */
public record Placement(
    Variant variant,
    @Nullable String awsRegion,
    @Nullable String clusterIdentifier,
    @Nullable String clusterEndpoint,
    @Nullable String readerEndpoint) {

  /** A self-hosted database. */
  public static final Placement SELF_HOSTED =
      new Placement(Variant.SELF_HOSTED, null, null, null, null);

  /** Checks the variant. */
  public Placement {
    Objects.requireNonNull(variant, "variant");
  }

  /** Whether a cluster entity is registered for the target. */
  public boolean hasCluster() {
    return variant.aws() && clusterIdentifier != null && awsRegion != null;
  }

  /**
   * The identity of the cluster entity (a DATABASE entity, ADR-0011 C-301): {@code
   * <vendor>://aws-cluster/<region>/<cluster identifier>}. A cluster identifier is unique per AWS
   * account and region and is not a host, so it is not a {@link DatabaseIdentity#key}; the cluster
   * and reader endpoints are aliases of it.
   */
  public @Nullable String clusterIdentityKey(DatabaseIdentity.Vendor vendor) {
    if (!hasCluster()) {
      return null;
    }
    return vendor.key()
        + "://aws-cluster/"
        + Objects.requireNonNull(awsRegion).toLowerCase(Locale.ROOT)
        + "/"
        + Objects.requireNonNull(clusterIdentifier).toLowerCase(Locale.ROOT);
  }

  /** The cluster entity id, or null. */
  public @Nullable Long clusterEntityId(DatabaseIdentity.Vendor vendor) {
    String key = clusterIdentityKey(vendor);
    return key == null ? null : EntityIds.of(EntityKind.DATABASE, key);
  }

  /** The alias identities of the cluster entity: the endpoints at the target's port. */
  public List<String> aliasKeys(DatabaseIdentity.Vendor vendor, int port) {
    List<String> keys = new ArrayList<>();
    if (!hasCluster()) {
      return keys;
    }
    for (String endpoint : new String[] {clusterEndpoint, readerEndpoint}) {
      if (endpoint != null) {
        keys.add(DatabaseIdentity.key(vendor, endpoint, port, null));
      }
    }
    return keys;
  }
}

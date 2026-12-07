/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import java.util.Locale;
import java.util.Optional;

/**
 * Where a monitored database runs (PM update of C-295 (4), 2026-12-07): on the operator's own hosts
 * or as an AWS managed service. Managed services have no superuser and are reached through an
 * instance endpoint; the AWS fields (region, cluster) are allowed only for them.
 */
public enum Variant {
  /** On the operator's own hosts or virtual machines. */
  SELF_HOSTED("self_hosted"),
  /** Amazon RDS (every vendor). */
  AWS_RDS("aws_rds"),
  /** Amazon Aurora (PostgreSQL or MySQL compatible). */
  AWS_AURORA("aws_aurora");

  private final String key;

  Variant(String key) {
    this.key = key;
  }

  /** The stored and API name. */
  public String key() {
    return key;
  }

  /** The variant of a stored or API name. */
  public static Optional<Variant> of(String key) {
    String k = key == null ? "" : key.strip().toLowerCase(Locale.ROOT);
    for (Variant v : values()) {
      if (v.key.equals(k)) {
        return Optional.of(v);
      }
    }
    return Optional.empty();
  }

  /** Whether the variant is an AWS managed service. */
  public boolean aws() {
    return this != SELF_HOSTED;
  }

  /** Whether the vendor exists in this variant (Aurora: PostgreSQL and MySQL only). */
  public boolean supports(Vendor vendor) {
    return this != AWS_AURORA || vendor == Vendor.POSTGRESQL || vendor == Vendor.MYSQL;
  }
}

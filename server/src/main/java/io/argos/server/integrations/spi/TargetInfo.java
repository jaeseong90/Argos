/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi;

import io.argos.server.entity.api.DatabaseIdentity;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * What a collection item knows about its target (never the password).
 *
 * @param id the target id
 * @param name the operator's name (text only)
 * @param vendor the vendor
 * @param entityId the DATABASE entity of the target
 * @param identityKey the entity's identity ({@link DatabaseIdentity#key})
 * @param database the initial database of the connection, or null for the vendor default
 */
public record TargetInfo(
    UUID id,
    String name,
    DatabaseIdentity.Vendor vendor,
    long entityId,
    String identityKey,
    @Nullable String database) {

  /** Checks the required parts. */
  public TargetInfo {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(vendor, "vendor");
    Objects.requireNonNull(identityKey, "identityKey");
  }
}

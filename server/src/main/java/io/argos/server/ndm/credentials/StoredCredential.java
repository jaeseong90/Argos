/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.credentials;

import io.argos.server.integrations.spi.snmp.AddressRange;
import io.argos.server.integrations.spi.snmp.AuthProtocol;
import io.argos.server.integrations.spi.snmp.PrivProtocol;
import io.argos.server.integrations.spi.snmp.SnmpVersion;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * An SNMP credential as stored ({@code ndm_credentials}, V034): the secrets are master key
 * envelopes ({@code SecretField.NDM_*}); this record never holds plaintext.
 *
 * @param id the id
 * @param name the display name
 * @param version v2c or v3
 * @param usagePoll may be sent when polling
 * @param usageTrap authenticates traps
 * @param communityEnvelope the v2c community envelope, or null
 * @param user the v3 user, or null
 * @param authProtocol the v3 authentication protocol, or null
 * @param authEnvelope the v3 authentication passphrase envelope, or null
 * @param privProtocol the v3 privacy protocol, or null
 * @param privEnvelope the v3 privacy passphrase envelope, or null
 * @param contextName the v3 context, or null
 * @param scope the address ranges it may be sent to
 * @param priority the selection order
 * @param createdAt created
 * @param updatedAt updated
 */
public record StoredCredential(
    UUID id,
    String name,
    SnmpVersion version,
    boolean usagePoll,
    boolean usageTrap,
    @Nullable String communityEnvelope,
    @Nullable String user,
    @Nullable AuthProtocol authProtocol,
    @Nullable String authEnvelope,
    @Nullable PrivProtocol privProtocol,
    @Nullable String privEnvelope,
    @Nullable String contextName,
    List<AddressRange> scope,
    int priority,
    Instant createdAt,
    Instant updatedAt) {

  /** Copies the scope. */
  public StoredCredential {
    Objects.requireNonNull(id, "id");
    scope = List.copyOf(scope);
  }

  /** Never the envelopes. */
  @Override
  public String toString() {
    return "StoredCredential[id=" + id + ", version=" + version.key() + "]";
  }
}

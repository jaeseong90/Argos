/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.snmp;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * A decrypted SNMP credential (docs/24 section 3.3) as the polling engine and the trap listener use
 * it. Secrets are {@link SecretBytes} ({@code toString()} prints {@code ****}).
 *
 * @param id the credential id ({@code ndm_credentials.id})
 * @param name the display name
 * @param version v2c or v3
 * @param poll whether it may be used for polling
 * @param trap whether it authenticates traps
 * @param scope the address ranges the credential may be sent to (never empty)
 * @param community the v2c community, null for v3
 * @param user the v3 user name, null for v2c
 * @param authProtocol the v3 authentication protocol, null for v2c
 * @param authPassphrase the v3 authentication passphrase, null for v2c
 * @param privProtocol the v3 privacy protocol, null for v2c and authNoPriv
 * @param privPassphrase the v3 privacy passphrase, null for v2c and authNoPriv
 * @param contextName the v3 context name, or null
 * @param priority automatic selection order (lower first)
 */
public record SnmpCredential(
    UUID id,
    String name,
    SnmpVersion version,
    boolean poll,
    boolean trap,
    List<AddressRange> scope,
    @Nullable SecretBytes community,
    @Nullable String user,
    @Nullable AuthProtocol authProtocol,
    @Nullable SecretBytes authPassphrase,
    @Nullable PrivProtocol privProtocol,
    @Nullable SecretBytes privPassphrase,
    @Nullable String contextName,
    int priority) {

  /** Checks the shape of a v2c or v3 credential. */
  public SnmpCredential {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(version, "version");
    scope = List.copyOf(scope);
    if (scope.isEmpty()) {
      throw new IllegalArgumentException("scope is required");
    }
    if (version == SnmpVersion.V3) {
      if (user == null || authProtocol == null || authPassphrase == null) {
        throw new IllegalArgumentException("v3 needs a user and authentication");
      }
      if ((privProtocol == null) != (privPassphrase == null)) {
        throw new IllegalArgumentException("privacy protocol and passphrase go together");
      }
    } else if (community == null) {
      throw new IllegalArgumentException("v2c needs a community");
    }
  }

  /** The v3 security level (authNoPriv or authPriv), null for v2c. */
  public @Nullable SecurityLevel securityLevel() {
    if (version != SnmpVersion.V3) {
      return null;
    }
    return privProtocol == null ? SecurityLevel.AUTH_NO_PRIV : SecurityLevel.AUTH_PRIV;
  }

  /** Whether {@code address} is in the scope. */
  public boolean inScope(java.net.InetAddress address) {
    for (AddressRange r : scope) {
      if (r.contains(address)) {
        return true;
      }
    }
    return false;
  }

  /** Overwrites every secret. */
  public void destroy() {
    if (community != null) {
      community.destroy();
    }
    if (authPassphrase != null) {
      authPassphrase.destroy();
    }
    if (privPassphrase != null) {
      privPassphrase.destroy();
    }
  }

  /** v3 security levels: noAuthNoPriv is not supported (docs/24 section 3.2). */
  public enum SecurityLevel {
    /** Authentication without privacy (allowed, with the {@code v3_no_privacy} hint). */
    AUTH_NO_PRIV("auth_no_priv"),
    /** Authentication and privacy (the default). */
    AUTH_PRIV("auth_priv");

    private final String key;

    SecurityLevel(String key) {
      this.key = key;
    }

    /** The API name. */
    public String key() {
      return key;
    }
  }
}

/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations;

import io.argos.server.entity.api.DatabaseIdentity;
import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Where and how to connect to a monitored database, validated ({@link TargetRules}); never the
 * password. A password entered for one spec is sent only to a spec with the same destination
 * ({@link #sameDestination}).
 *
 * @param vendor the vendor
 * @param host the host name or IP address (an IPv6 address without brackets); for AWS the instance
 *     endpoint
 * @param port the port
 * @param oracleService the Oracle service name (Oracle only, required there), else null
 * @param database the initial database (not for Oracle), or null for the vendor default
 * @param username the account
 * @param tlsMode the TLS mode
 * @param caBundle the uploaded CA bundle (only with {@link TlsMode#VERIFY_FULL}), or null for the
 *     JVM trust store
 * @param driver the selected driver ({@code shipped} or a jar file name of the driver directory),
 *     or null for automatic selection (the newest driver that supports the server version)
 */
public record TargetSpec(
    Vendor vendor,
    String host,
    int port,
    @Nullable String oracleService,
    @Nullable String database,
    String username,
    TlsMode tlsMode,
    @Nullable CaBundle caBundle,
    @Nullable String driver) {

  /** Checks the required parts. */
  public TargetSpec {
    Objects.requireNonNull(vendor, "vendor");
    Objects.requireNonNull(host, "host");
    Objects.requireNonNull(username, "username");
    Objects.requireNonNull(tlsMode, "tlsMode");
  }

  /** The entity identity ({@link DatabaseIdentity#key}). */
  public String identityKey() {
    return DatabaseIdentity.key(vendor, host, port, oracleService);
  }

  /** The DATABASE entity id. */
  public long entityId() {
    return EntityIds.of(EntityKind.DATABASE, identityKey());
  }

  /**
   * The {@code db_instance} tag: the identity without the vendor scheme ({@code host:port} or
   * {@code host:port/SERVICE}), the same for a registered target and an auto-discovered one.
   */
  public String dbInstance() {
    String key = identityKey();
    int scheme = key.indexOf("://");
    return scheme < 0 ? key : key.substring(scheme + 3);
  }

  /**
   * Whether a password entered for {@code other} may be sent with this spec (SEC-100 (2)): the same
   * vendor, host, port, service and account, the same CA bundle, and TLS no weaker.
   */
  public boolean sameDestination(TargetSpec other) {
    return vendor == other.vendor
        && identityKey().equals(other.identityKey())
        && username.equals(other.username)
        && Objects.equals(caSha256(), other.caSha256())
        && !tlsMode.weakerThan(other.tlsMode);
  }

  /** The SHA-256 of the CA bundle, or null. */
  public @Nullable String caSha256() {
    return caBundle == null ? null : caBundle.sha256();
  }

  /** The address as an operator reads it ({@code host:port[/service]}). */
  public String address() {
    String h = host.indexOf(':') >= 0 ? "[" + host + "]" : host;
    return h + ":" + port + (oracleService == null ? "" : "/" + oracleService);
  }

  /** The destination fields only (vendor, host, port, service): for comparisons and logs. */
  public String destination() {
    return vendor.key() + "://" + address();
  }
}

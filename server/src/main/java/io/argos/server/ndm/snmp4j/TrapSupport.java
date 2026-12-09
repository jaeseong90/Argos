/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.snmp4j;

import io.argos.server.integrations.spi.snmp.AuthProtocol;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.PrivProtocol;
import io.argos.server.integrations.spi.snmp.SnmpCredential;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import org.snmp4j.security.SecurityProtocols;
import org.snmp4j.smi.OID;
import org.snmp4j.smi.Variable;

/**
 * The parts of the SNMP4J adapter that the trap listener ({@code ndm.snmp4j.trap}) shares with the
 * poller (docs/24 section 2.4, AS-8): value conversion and USM keys (Ku once per credential and
 * passphrase, localization per engine). A thin public view of the package's own classes; nothing
 * here sends a PDU.
 */
public final class TrapSupport {

  private final UsmKeys keys;

  /**
   * Keys over {@code protocols} ({@link #allProtocols()}).
   *
   * @param protocols the protocols the USM of the caller uses
   */
  public TrapSupport(SecurityProtocols protocols) {
    this.keys = new UsmKeys(protocols);
  }

  /** Every authentication and privacy protocol of docs/24 section 3.2. */
  public static SecurityProtocols allProtocols() {
    return UsmKeys.allProtocols();
  }

  /** The SPI value of an SNMP4J variable. */
  public static SnmpValue value(Variable v) {
    return Snmp4jValues.toValue(v);
  }

  /**
   * The SPI OID of an SNMP4J OID.
   *
   * @throws IllegalArgumentException when it is longer than {@link Oid#MAX_LENGTH}
   */
  public static Oid oid(OID oid) {
    return Snmp4jValues.fromOid(oid);
  }

  /** The SNMP4J OID of an SPI OID. */
  public static OID oid(Oid oid) {
    return Snmp4jValues.toOid(oid);
  }

  /** The SNMP4J authentication protocol OID of a v3 credential. */
  public static OID authProtocol(SnmpCredential credential) {
    return UsmKeys.authOid(Objects.requireNonNull(credential.authProtocol()));
  }

  /** The SNMP4J privacy protocol OID of a v3 credential, or null for authNoPriv. */
  public static @Nullable OID privProtocol(SnmpCredential credential) {
    return credential.privProtocol() == null ? null : UsmKeys.privOid(credential.privProtocol());
  }

  /** The SNMP4J authentication protocol OID of {@code protocol} (the trap test sender). */
  public static OID authProtocol(AuthProtocol protocol) {
    return UsmKeys.authOid(protocol);
  }

  /** The SNMP4J privacy protocol OID of {@code protocol} (the trap test sender). */
  public static OID privProtocol(PrivProtocol protocol) {
    return UsmKeys.privOid(protocol);
  }

  /** The keys of a v3 credential localized to {@code engineId} (RFC 3414 A.2). */
  public Localized localizedKeys(SnmpCredential credential, byte[] engineId) {
    UsmKeys.Keys k = keys.keys(credential, engineId);
    return new Localized(k.auth(), k.priv());
  }

  /** Localized keys (copies the caller may clear). */
  public static final class Localized {
    private final byte[] auth;
    private final byte @Nullable [] priv;

    Localized(byte[] auth, byte @Nullable [] priv) {
      this.auth = auth;
      this.priv = priv;
    }

    /** The authentication key. */
    public byte[] auth() {
      return auth;
    }

    /** The privacy key, or null for authNoPriv. */
    public byte @Nullable [] priv() {
      return priv;
    }
  }
}

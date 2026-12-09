/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.snmp4j;

import io.argos.server.integrations.spi.snmp.AuthProtocol;
import io.argos.server.integrations.spi.snmp.PrivProtocol;
import io.argos.server.integrations.spi.snmp.SecretBytes;
import io.argos.server.integrations.spi.snmp.SnmpCredential;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import org.snmp4j.security.AuthHMAC128SHA224;
import org.snmp4j.security.AuthHMAC192SHA256;
import org.snmp4j.security.AuthHMAC256SHA384;
import org.snmp4j.security.AuthHMAC384SHA512;
import org.snmp4j.security.AuthMD5;
import org.snmp4j.security.AuthSHA;
import org.snmp4j.security.AuthenticationProtocol;
import org.snmp4j.security.PrivAES128;
import org.snmp4j.security.PrivAES192;
import org.snmp4j.security.PrivAES256;
import org.snmp4j.security.PrivDES;
import org.snmp4j.security.PrivacyProtocol;
import org.snmp4j.security.SecurityProtocols;
import org.snmp4j.security.nonstandard.PrivAES192With3DESKeyExtension;
import org.snmp4j.security.nonstandard.PrivAES256With3DESKeyExtension;
import org.snmp4j.smi.OID;
import org.snmp4j.smi.OctetString;

/**
 * USM keys of v3 credentials (docs/24 section 3.4, RFC 3414 A.2, RFC 7860): the key Ku derived from
 * a passphrase (one megabyte of hashing) is computed once per credential and passphrase, the key
 * localized to an engine ID once per engine; both are cached with bounds. The passphrase bytes are
 * copied out of {@link SecretBytes} only for the derivation and cleared right after. Cache keys are
 * a SHA-256 fingerprint of protocol and passphrase (no weaker than Ku itself), never the
 * passphrase.
 */
final class UsmKeys {

  /** Kus kept at most (one per credential and passphrase). */
  static final int MAX_MASTER_KEYS = 2_000;

  /** Localized key pairs kept at most (credential x engine). */
  static final int MAX_LOCALIZED = 50_000;

  private static final int ONE_MEGABYTE = 1_048_576;

  private final SecurityProtocols protocols;
  private final Map<String, byte[]> masterKeys = lru(MAX_MASTER_KEYS);
  private final Map<String, Keys> localized = lru(MAX_LOCALIZED);

  /** The localized keys of one user on one engine. */
  static final class Keys {
    private final byte[] auth;
    private final byte @Nullable [] priv;

    Keys(byte[] auth, byte @Nullable [] priv) {
      this.auth = auth;
      this.priv = priv;
    }

    /** The authentication key (a copy). */
    byte[] auth() {
      return auth.clone();
    }

    /** The privacy key (a copy), or null for authNoPriv. */
    byte @Nullable [] priv() {
      return priv == null ? null : priv.clone();
    }
  }

  UsmKeys(SecurityProtocols protocols) {
    this.protocols = protocols;
  }

  /** Every protocol of docs/24 section 3.2, the two AES key extensions included. */
  static SecurityProtocols allProtocols() {
    SecurityProtocols p = new SecurityProtocols(SecurityProtocols.SecurityProtocolSet.none);
    p.addAuthenticationProtocol(new AuthMD5());
    p.addAuthenticationProtocol(new AuthSHA());
    p.addAuthenticationProtocol(new AuthHMAC128SHA224());
    p.addAuthenticationProtocol(new AuthHMAC192SHA256());
    p.addAuthenticationProtocol(new AuthHMAC256SHA384());
    p.addAuthenticationProtocol(new AuthHMAC384SHA512());
    p.addPrivacyProtocol(new PrivDES());
    p.addPrivacyProtocol(new PrivAES128());
    p.addPrivacyProtocol(new PrivAES192());
    p.addPrivacyProtocol(new PrivAES256());
    p.addPrivacyProtocol(new PrivAES192With3DESKeyExtension());
    p.addPrivacyProtocol(new PrivAES256With3DESKeyExtension());
    return p;
  }

  /** The SNMP4J OID of an authentication protocol name (docs/24 section 3.2 table). */
  static OID authOid(AuthProtocol p) {
    return switch (p) {
      case MD5 -> AuthMD5.ID;
      case SHA1 -> AuthSHA.ID;
      case SHA224 -> AuthHMAC128SHA224.ID;
      case SHA256 -> AuthHMAC192SHA256.ID;
      case SHA384 -> AuthHMAC256SHA384.ID;
      case SHA512 -> AuthHMAC384SHA512.ID;
    };
  }

  /** The SNMP4J OID of a privacy protocol name (docs/24 section 3.2 table). */
  static OID privOid(PrivProtocol p) {
    return switch (p) {
      case DES -> PrivDES.ID;
      case AES128 -> PrivAES128.ID;
      case AES192_BLUMENTHAL -> PrivAES192.ID;
      case AES256_BLUMENTHAL -> PrivAES256.ID;
      case AES192_CISCO -> PrivAES192With3DESKeyExtension.ID;
      case AES256_CISCO -> PrivAES256With3DESKeyExtension.ID;
    };
  }

  private static String digestName(AuthProtocol p) {
    return switch (p) {
      case MD5 -> "MD5";
      case SHA1 -> "SHA-1";
      case SHA224 -> "SHA-224";
      case SHA256 -> "SHA-256";
      case SHA384 -> "SHA-384";
      case SHA512 -> "SHA-512";
    };
  }

  AuthenticationProtocol auth(AuthProtocol p) {
    return Objects.requireNonNull(protocols.getAuthenticationProtocol(authOid(p)), "auth protocol");
  }

  PrivacyProtocol priv(PrivProtocol p) {
    return Objects.requireNonNull(protocols.getPrivacyProtocol(privOid(p)), "priv protocol");
  }

  /**
   * The keys of a v3 credential localized to {@code engineId}.
   *
   * @throws IllegalArgumentException for a v2c credential
   */
  Keys keys(SnmpCredential credential, byte[] engineId) {
    AuthProtocol authName = credential.authProtocol();
    SecretBytes authPass = credential.authPassphrase();
    if (authName == null || authPass == null) {
      throw new IllegalArgumentException("not a v3 credential");
    }
    PrivProtocol privName = credential.privProtocol();
    SecretBytes privPass = credential.privPassphrase();
    String authFp = fingerprint("auth:" + authName.key(), authPass);
    String privFp =
        privName == null || privPass == null
            ? null
            : fingerprint("priv:" + authName.key() + ":" + privName.key(), privPass);
    String cacheKey =
        authFp + "|" + (privFp == null ? "-" : privFp) + "|" + HexFormat.of().formatHex(engineId);
    synchronized (localized) {
      Keys cached = localized.get(cacheKey);
      if (cached != null) {
        return cached;
      }
    }
    AuthenticationProtocol auth = auth(authName);
    byte[] authKey = localize(auth, master(authFp, authName, authPass), engineId);
    byte[] privKey = null;
    if (privFp != null && privName != null && privPass != null) {
      PrivacyProtocol priv = priv(privName);
      byte[] kul = localize(auth, master(privFp, authName, privPass), engineId);
      privKey = fitPrivacyKey(priv, auth, kul, engineId);
      Arrays.fill(kul, (byte) 0);
    }
    Keys keys = new Keys(authKey, privKey);
    synchronized (localized) {
      localized.put(cacheKey, keys);
    }
    return keys;
  }

  /** Drops every cached key (tests; credential rotation is covered by the fingerprints). */
  void clear() {
    synchronized (masterKeys) {
      masterKeys.values().forEach(k -> Arrays.fill(k, (byte) 0));
      masterKeys.clear();
    }
    synchronized (localized) {
      localized.clear();
    }
  }

  private byte[] master(String fingerprint, AuthProtocol authName, SecretBytes passphrase) {
    synchronized (masterKeys) {
      byte[] ku = masterKeys.get(fingerprint);
      if (ku != null) {
        return ku;
      }
    }
    byte[] pass = passphrase.bytes();
    try {
      byte[] ku = passwordToMasterKey(digestName(authName), pass);
      synchronized (masterKeys) {
        masterKeys.put(fingerprint, ku);
      }
      return ku;
    } finally {
      Arrays.fill(pass, (byte) 0);
    }
  }

  /** RFC 3414 A.2: the digest of the passphrase repeated to one megabyte. */
  static byte[] passwordToMasterKey(String digest, byte[] password) {
    if (password.length == 0) {
      throw new IllegalArgumentException("empty passphrase");
    }
    MessageDigest md = digest(digest);
    byte[] block = new byte[64];
    int index = 0;
    for (int count = 0; count < ONE_MEGABYTE; count += block.length) {
      for (int i = 0; i < block.length; i++) {
        block[i] = password[index++ % password.length];
      }
      md.update(block);
    }
    Arrays.fill(block, (byte) 0);
    return md.digest();
  }

  /** RFC 3414 A.2: Kul = H(Ku || engineID || Ku). */
  static byte[] localize(AuthenticationProtocol auth, byte[] ku, byte[] engineId) {
    byte[] buffer = new byte[ku.length * 2 + engineId.length];
    System.arraycopy(ku, 0, buffer, 0, ku.length);
    System.arraycopy(engineId, 0, buffer, ku.length, engineId.length);
    System.arraycopy(ku, 0, buffer, ku.length + engineId.length, ku.length);
    byte[] out = auth.hash(buffer);
    Arrays.fill(buffer, (byte) 0);
    return out;
  }

  /**
   * Cuts a localized privacy key to the cipher's length or extends it with the protocol's own key
   * extension (Blumenthal for {@code PrivAES192/256}, Reeder for the Cisco variants).
   */
  static byte[] fitPrivacyKey(
      PrivacyProtocol priv, AuthenticationProtocol auth, byte[] kul, byte[] engineId) {
    if (kul.length >= priv.getMinKeyLength()) {
      return Arrays.copyOf(kul, Math.min(kul.length, priv.getMaxKeyLength()));
    }
    // Neither extension reads the passphrase (an empty one is passed).
    return priv.extendShortKey(kul.clone(), new OctetString(), engineId, auth);
  }

  private static String fingerprint(String context, SecretBytes secret) {
    byte[] pass = secret.bytes();
    try {
      MessageDigest md = digest("SHA-256");
      md.update(context.getBytes(StandardCharsets.UTF_8));
      md.update((byte) 0);
      md.update(pass);
      return HexFormat.of().formatHex(md.digest());
    } finally {
      Arrays.fill(pass, (byte) 0);
    }
  }

  private static MessageDigest digest(String name) {
    try {
      return MessageDigest.getInstance(name);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("missing digest " + name, e);
    }
  }

  private static <V> Map<String, V> lru(int max) {
    return new LinkedHashMap<>(256, 0.75f, true) {
      private static final long serialVersionUID = 1L;

      @Override
      protected boolean removeEldestEntry(Map.Entry<String, V> eldest) {
        return size() > max;
      }
    };
  }
}

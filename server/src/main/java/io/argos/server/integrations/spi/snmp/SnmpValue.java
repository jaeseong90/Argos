/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.snmp;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The value of one variable binding (SMIv2 types, RFC 2578, and the RFC 3416 exceptions). Numbers
 * are kept as {@code long}: Counter64 holds the unsigned 64-bit bits ({@link #doubleValue()} reads
 * them unsigned). {@link #toString()} never prints octet string contents (SEC-120: a value may be
 * personal data or, from a misconfigured device, a secret).
 */
public final class SnmpValue {

  /** The value types. */
  public enum Type {
    INTEGER("integer"),
    OCTET_STRING("octet_string"),
    OBJECT_IDENTIFIER("oid"),
    IP_ADDRESS("ip_address"),
    COUNTER32("counter32"),
    GAUGE32("gauge32"),
    TIMETICKS("timeticks"),
    OPAQUE("opaque"),
    COUNTER64("counter64"),
    NULL("null"),
    NO_SUCH_OBJECT("no_such_object"),
    NO_SUCH_INSTANCE("no_such_instance"),
    END_OF_MIB_VIEW("end_of_mib_view");

    private final String key;

    Type(String key) {
      this.key = key;
    }

    /** The stored and API name ({@code ndm_trap} varbind type, docs/24 section 9.3). */
    public String key() {
      return key;
    }

    /** noSuchObject, noSuchInstance or endOfMibView: no value at this OID. */
    public boolean isException() {
      return this == NO_SUCH_OBJECT || this == NO_SUCH_INSTANCE || this == END_OF_MIB_VIEW;
    }

    /** A number type ({@link #longValue()} works). */
    public boolean isNumeric() {
      return this == INTEGER
          || this == COUNTER32
          || this == GAUGE32
          || this == TIMETICKS
          || this == COUNTER64;
    }

    /** The type of an API name, or null. */
    public static @Nullable Type ofKey(String key) {
      for (Type t : values()) {
        if (t.key.equals(key)) {
          return t;
        }
      }
      return null;
    }
  }

  private static final SnmpValue NULL = new SnmpValue(Type.NULL, 0, null, null);
  private static final SnmpValue NO_SUCH_OBJECT = new SnmpValue(Type.NO_SUCH_OBJECT, 0, null, null);
  private static final SnmpValue NO_SUCH_INSTANCE =
      new SnmpValue(Type.NO_SUCH_INSTANCE, 0, null, null);
  private static final SnmpValue END_OF_MIB_VIEW =
      new SnmpValue(Type.END_OF_MIB_VIEW, 0, null, null);

  private static final long U32 = 0xFFFF_FFFFL;

  private final Type type;
  private final long number;
  private final byte @Nullable [] bytes;
  private final @Nullable Oid oid;

  private SnmpValue(Type type, long number, byte @Nullable [] bytes, @Nullable Oid oid) {
    this.type = type;
    this.number = number;
    this.bytes = bytes;
    this.oid = oid;
  }

  /** Integer32. */
  public static SnmpValue integer(int value) {
    return new SnmpValue(Type.INTEGER, value, null, null);
  }

  /** Counter32 (0 to 2^32-1). */
  public static SnmpValue counter32(long value) {
    return new SnmpValue(Type.COUNTER32, checkU32(value), null, null);
  }

  /** Gauge32 / Unsigned32 (0 to 2^32-1). */
  public static SnmpValue gauge32(long value) {
    return new SnmpValue(Type.GAUGE32, checkU32(value), null, null);
  }

  /** TimeTicks in hundredths of a second (0 to 2^32-1). */
  public static SnmpValue timeTicks(long value) {
    return new SnmpValue(Type.TIMETICKS, checkU32(value), null, null);
  }

  /** Counter64: the unsigned 64-bit value as {@code long} bits. */
  public static SnmpValue counter64(long unsignedBits) {
    return new SnmpValue(Type.COUNTER64, unsignedBits, null, null);
  }

  /** OCTET STRING (copied). */
  public static SnmpValue octets(byte[] value) {
    return new SnmpValue(Type.OCTET_STRING, 0, value.clone(), null);
  }

  /** OCTET STRING of the UTF-8 bytes of {@code text}. */
  public static SnmpValue text(String text) {
    return new SnmpValue(Type.OCTET_STRING, 0, text.getBytes(StandardCharsets.UTF_8), null);
  }

  /** Opaque (copied). */
  public static SnmpValue opaque(byte[] value) {
    return new SnmpValue(Type.OPAQUE, 0, value.clone(), null);
  }

  /** IpAddress (4 bytes). */
  public static SnmpValue ipAddress(byte[] address) {
    if (address.length != 4) {
      throw new IllegalArgumentException("IpAddress is 4 bytes");
    }
    return new SnmpValue(Type.IP_ADDRESS, 0, address.clone(), null);
  }

  /** OBJECT IDENTIFIER. */
  public static SnmpValue oid(Oid value) {
    return new SnmpValue(Type.OBJECT_IDENTIFIER, 0, null, Objects.requireNonNull(value));
  }

  /** NULL (the value of a request varbind). */
  public static SnmpValue nul() {
    return NULL;
  }

  /** noSuchObject. */
  public static SnmpValue noSuchObject() {
    return NO_SUCH_OBJECT;
  }

  /** noSuchInstance. */
  public static SnmpValue noSuchInstance() {
    return NO_SUCH_INSTANCE;
  }

  /** endOfMibView. */
  public static SnmpValue endOfMibView() {
    return END_OF_MIB_VIEW;
  }

  private static long checkU32(long value) {
    if (value < 0 || value > U32) {
      throw new IllegalArgumentException("unsigned 32-bit value out of range");
    }
    return value;
  }

  /** The type. */
  public Type type() {
    return type;
  }

  /** No value at this OID (noSuchObject, noSuchInstance, endOfMibView). */
  public boolean isException() {
    return type.isException();
  }

  /** Whether {@link #longValue()} works. */
  public boolean isNumeric() {
    return type.isNumeric();
  }

  /**
   * The number (Counter64: the unsigned bits; use {@link #doubleValue()} or {@link
   * Long#compareUnsigned}).
   *
   * @throws IllegalStateException for a non-numeric type
   */
  public long longValue() {
    if (!type.isNumeric()) {
      throw new IllegalStateException("not a number: " + type.key);
    }
    return number;
  }

  /** The number as a double, Counter64 read unsigned. */
  public double doubleValue() {
    long v = longValue();
    if (type == Type.COUNTER64 && v < 0) {
      return (double) (v >>> 1) * 2.0 + (v & 1L);
    }
    return v;
  }

  /** The bytes of an OCTET STRING, Opaque or IpAddress (a copy), or an empty array. */
  public byte[] bytes() {
    return bytes == null ? new byte[0] : bytes.clone();
  }

  /** Length of the bytes (0 for other types). */
  public int length() {
    return bytes == null ? 0 : bytes.length;
  }

  /** The OID of an OBJECT IDENTIFIER value, or null. */
  public @Nullable Oid oidValue() {
    return oid;
  }

  /**
   * The text of an OCTET STRING: the UTF-8 text when the bytes are valid UTF-8 without control
   * characters other than tab, CR and LF (a trailing NUL is dropped), otherwise null (use {@link
   * #hex()}). Other types: their usual text form (number, dotted OID, dotted IPv4).
   */
  public @Nullable String text() {
    return switch (type) {
      case OCTET_STRING, OPAQUE -> decodeText();
      case IP_ADDRESS -> {
        byte[] b = bytes == null ? new byte[4] : bytes;
        yield (b[0] & 0xFF) + "." + (b[1] & 0xFF) + "." + (b[2] & 0xFF) + "." + (b[3] & 0xFF);
      }
      case OBJECT_IDENTIFIER -> String.valueOf(oid);
      case COUNTER64 -> Long.toUnsignedString(number);
      case INTEGER, COUNTER32, GAUGE32, TIMETICKS -> Long.toString(number);
      default -> null;
    };
  }

  private @Nullable String decodeText() {
    byte[] b = bytes == null ? new byte[0] : bytes;
    int len = b.length;
    while (len > 0 && b[len - 1] == 0) {
      len--;
    }
    String s;
    try {
      s =
          StandardCharsets.UTF_8
              .newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT)
              .decode(ByteBuffer.wrap(b, 0, len))
              .toString();
    } catch (CharacterCodingException e) {
      return null;
    }
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (Character.isISOControl(c) && c != '\t' && c != '\r' && c != '\n') {
        return null;
      }
    }
    return s;
  }

  /** The bytes as lower-case hex (empty for types without bytes). */
  public String hex() {
    return bytes == null ? "" : HexFormat.of().formatHex(bytes);
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof SnmpValue v
        && v.type == type
        && v.number == number
        && Arrays.equals(v.bytes, bytes)
        && Objects.equals(v.oid, oid);
  }

  @Override
  public int hashCode() {
    return Objects.hash(type, number, Arrays.hashCode(bytes), oid);
  }

  /** Type and number or length only, never octet string contents (SEC-120). */
  @Override
  public String toString() {
    return switch (type) {
      case OCTET_STRING, OPAQUE -> type.key + "(len=" + length() + ")";
      case OBJECT_IDENTIFIER -> type.key + "(" + oid + ")";
      case IP_ADDRESS -> type.key;
      case INTEGER, COUNTER32, GAUGE32, TIMETICKS -> type.key + "(" + number + ")";
      case COUNTER64 -> type.key + "(" + Long.toUnsignedString(number) + ")";
      default -> type.key.toUpperCase(Locale.ROOT);
    };
  }
}

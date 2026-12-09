/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.testing.snmp;

import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * Reads and writes snmpsim recordings ({@code .snmprec}, docs/24 section 16.1): one variable per
 * line, {@code OID|TYPE|VALUE}. TYPE is the BER tag: 2 Integer32, 4 OctetString, 5 Null, 6 OBJECT
 * IDENTIFIER, 64 IpAddress, 65 Counter32, 66 Gauge32, 67 TimeTicks, 68 Opaque, 70 Counter64; a
 * trailing {@code x} ({@code 4x}, {@code 64x}, {@code 68x}) means the value is hex. Blank lines and
 * lines starting with {@code #} are skipped. snmpsim variation modules ({@code 4:numeric}) are not
 * supported: the recordings of Argos are static synthetic data.
 */
public final class Snmprec {

  private Snmprec() {}

  /**
   * Parses a recording.
   *
   * @throws IllegalArgumentException with the line number for an invalid line
   */
  public static SortedMap<Oid, SnmpValue> parse(String text) {
    SortedMap<Oid, SnmpValue> out = new TreeMap<>();
    String[] lines = text.split("\n", -1);
    for (int i = 0; i < lines.length; i++) {
      String line = lines[i].strip();
      if (line.isEmpty() || line.startsWith("#")) {
        continue;
      }
      int first = line.indexOf('|');
      int second = first < 0 ? -1 : line.indexOf('|', first + 1);
      if (first < 0 || second < 0) {
        throw new IllegalArgumentException("line " + (i + 1) + ": expected OID|TYPE|VALUE");
      }
      try {
        Oid oid = Oid.parse(line.substring(0, first));
        String type = line.substring(first + 1, second).strip().toLowerCase(Locale.ROOT);
        // The value keeps its own spaces (only the line's ends were stripped).
        String value = lines[i].substring(lines[i].indexOf('|', lines[i].indexOf('|') + 1) + 1);
        if (value.endsWith("\r")) {
          value = value.substring(0, value.length() - 1);
        }
        out.put(oid, value(type, value));
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException("line " + (i + 1) + ": " + e.getMessage(), e);
      }
    }
    return out;
  }

  /** Reads a recording file (UTF-8). */
  public static SortedMap<Oid, SnmpValue> read(Path file) {
    try {
      return parse(Files.readString(file, StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Reads a recording from the class path (UTF-8). */
  public static SortedMap<Oid, SnmpValue> resource(String name) {
    try (var in = Snmprec.class.getClassLoader().getResourceAsStream(name)) {
      if (in == null) {
        throw new IllegalArgumentException("no such resource: " + name);
      }
      return parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static SnmpValue value(String type, String raw) {
    boolean hex = type.endsWith("x");
    String tag = hex ? type.substring(0, type.length() - 1) : type;
    String v = raw.strip();
    return switch (tag) {
      case "2" -> SnmpValue.integer(Integer.parseInt(v));
      case "4" ->
          SnmpValue.octets(hex ? HexFormat.of().parseHex(v) : raw.getBytes(StandardCharsets.UTF_8));
      case "5" -> SnmpValue.nul();
      case "6" -> SnmpValue.oid(Oid.parse(v));
      case "64" -> SnmpValue.ipAddress(hex ? HexFormat.of().parseHex(v) : dottedQuad(v));
      case "65" -> SnmpValue.counter32(Long.parseLong(v));
      case "66" -> SnmpValue.gauge32(Long.parseLong(v));
      case "67" -> SnmpValue.timeTicks(Long.parseLong(v));
      case "68" ->
          SnmpValue.opaque(hex ? HexFormat.of().parseHex(v) : raw.getBytes(StandardCharsets.UTF_8));
      case "70" -> SnmpValue.counter64(Long.parseUnsignedLong(v));
      default -> throw new IllegalArgumentException("unsupported type " + type);
    };
  }

  private static byte[] dottedQuad(String v) {
    String[] parts = v.split("\\.", -1);
    if (parts.length != 4) {
      throw new IllegalArgumentException("invalid IpAddress");
    }
    byte[] out = new byte[4];
    for (int i = 0; i < 4; i++) {
      int b = Integer.parseInt(parts[i]);
      if (b < 0 || b > 255) {
        throw new IllegalArgumentException("invalid IpAddress");
      }
      out[i] = (byte) b;
    }
    return out;
  }

  /**
   * Writes a recording in OID order. Octet strings that are printable ASCII without {@code |} are
   * written as text, others as hex ({@code 4x}). Exception values (noSuchObject ...) are left out.
   */
  public static String write(Map<Oid, SnmpValue> values) {
    StringBuilder sb = new StringBuilder();
    for (Map.Entry<Oid, SnmpValue> e : new TreeMap<>(values).entrySet()) {
      SnmpValue v = e.getValue();
      String line =
          switch (v.type()) {
            case INTEGER -> "2|" + v.longValue();
            case OCTET_STRING -> printable(v) ? "4|" + v.text() : "4x|" + v.hex();
            case NULL -> "5|";
            case OBJECT_IDENTIFIER -> "6|" + v.oidValue();
            case IP_ADDRESS -> "64|" + v.text();
            case COUNTER32 -> "65|" + v.longValue();
            case GAUGE32 -> "66|" + v.longValue();
            case TIMETICKS -> "67|" + v.longValue();
            case OPAQUE -> "68x|" + v.hex();
            case COUNTER64 -> "70|" + Long.toUnsignedString(v.longValue());
            case NO_SUCH_OBJECT, NO_SUCH_INSTANCE, END_OF_MIB_VIEW -> null;
          };
      if (line != null) {
        sb.append(e.getKey()).append('|').append(line).append('\n');
      }
    }
    return sb.toString();
  }

  private static boolean printable(SnmpValue v) {
    byte[] b = v.bytes();
    if (b.length == 0) {
      return true;
    }
    for (byte x : b) {
      if (x < 0x20 || x > 0x7e || x == '|') {
        return false;
      }
    }
    // A leading or trailing space would be lost on reading.
    return b[0] != ' ' && b[b.length - 1] != ' ';
  }
}

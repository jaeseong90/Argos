/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.testing.aws;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * A small CBOR (RFC 8949) codec for the fake CloudWatch endpoint (Smithy RPC v2 CBOR): decodes the
 * SDK's requests (definite and indefinite lengths, tags, half, single and double floats) into
 * {@code Map<String, Object>}, {@code List<Object>}, {@code String}, {@code Long}, {@code Double},
 * {@code byte[]}, {@code Boolean}, {@code null} and {@link Tagged}; encodes responses from the same
 * types plus {@link Instant} (tag 1, epoch seconds as a double).
 */
public final class Cbor {

  private Cbor() {}

  /** A tagged value. */
  public record Tagged(long tag, Object value) {}

  /** Decodes one data item. */
  public static Object decode(byte[] bytes) {
    Reader r = new Reader(bytes);
    Object v = r.item();
    if (v == BREAK) {
      throw new IllegalArgumentException("unexpected break");
    }
    return v;
  }

  /** Encodes one value. */
  public static byte[] encode(Object value) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    write(out, value);
    return out.toByteArray();
  }

  /** The epoch instant of a decoded timestamp (tag 1 over a number). */
  public static Instant instant(Object v) {
    Object n = v instanceof Tagged t ? t.value() : v;
    if (n instanceof Long l) {
      return Instant.ofEpochSecond(l);
    }
    if (n instanceof Double d) {
      long millis = Math.round(d * 1000);
      return Instant.ofEpochMilli(millis);
    }
    throw new IllegalArgumentException("not a timestamp: " + v);
  }

  private static final Object BREAK = new Object();

  private static final class Reader {
    private final byte[] b;
    private int pos;

    Reader(byte[] b) {
      this.b = b;
    }

    private int u8() {
      if (pos >= b.length) {
        throw new IllegalArgumentException("truncated CBOR");
      }
      return b[pos++] & 0xff;
    }

    private long argument(int info) {
      if (info < 24) {
        return info;
      }
      int n =
          switch (info) {
            case 24 -> 1;
            case 25 -> 2;
            case 26 -> 4;
            case 27 -> 8;
            default -> throw new IllegalArgumentException("bad additional info " + info);
          };
      long v = 0;
      for (int i = 0; i < n; i++) {
        v = (v << 8) | u8();
      }
      return v;
    }

    private byte[] bytes(int length) {
      if (pos + length > b.length) {
        throw new IllegalArgumentException("truncated CBOR");
      }
      byte[] out = new byte[length];
      System.arraycopy(b, pos, out, 0, length);
      pos += length;
      return out;
    }

    @Nullable Object item() {
      int ib = u8();
      int major = ib >>> 5;
      int info = ib & 0x1f;
      return switch (major) {
        case 0 -> argument(info);
        case 1 -> -1 - argument(info);
        case 2 -> info == 31 ? chunks(2) : bytes((int) argument(info));
        case 3 ->
            info == 31
                ? new String(chunks(3), StandardCharsets.UTF_8)
                : new String(bytes((int) argument(info)), StandardCharsets.UTF_8);
        case 4 -> list(info);
        case 5 -> map(info);
        case 6 -> new Tagged(argument(info), item());
        default -> simple(info);
      };
    }

    private List<Object> list(int info) {
      List<Object> list = new ArrayList<>();
      if (info == 31) {
        for (Object v = item(); v != BREAK; v = item()) {
          list.add(v);
        }
      } else {
        long n = argument(info);
        for (long i = 0; i < n; i++) {
          list.add(item());
        }
      }
      return list;
    }

    private Map<String, Object> map(int info) {
      Map<String, Object> map = new LinkedHashMap<>();
      if (info == 31) {
        for (Object k = item(); k != BREAK; k = item()) {
          map.put(String.valueOf(k), item());
        }
      } else {
        long n = argument(info);
        for (long i = 0; i < n; i++) {
          Object k = item();
          map.put(String.valueOf(k), item());
        }
      }
      return map;
    }

    private byte[] chunks(int major) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      while (true) {
        int ib = u8();
        if (ib == 0xff) {
          return out.toByteArray();
        }
        if (ib >>> 5 != major) {
          throw new IllegalArgumentException("bad chunk");
        }
        byte[] c = bytes((int) argument(ib & 0x1f));
        out.write(c, 0, c.length);
      }
    }

    private @Nullable Object simple(int info) {
      return switch (info) {
        case 20 -> false;
        case 21 -> true;
        case 22, 23 -> null;
        case 25 -> (double) halfToFloat((int) argument(25));
        case 26 -> (double) Float.intBitsToFloat((int) argument(26));
        case 27 -> Double.longBitsToDouble(argument(27));
        case 31 -> BREAK;
        default -> throw new IllegalArgumentException("unsupported simple value " + info);
      };
    }
  }

  private static float halfToFloat(int h) {
    int sign = (h >>> 15) & 1;
    int exp = (h >>> 10) & 0x1f;
    int mant = h & 0x3ff;
    float v;
    if (exp == 0) {
      v = (float) (mant * Math.pow(2, -24));
    } else if (exp == 31) {
      v = mant == 0 ? Float.POSITIVE_INFINITY : Float.NaN;
    } else {
      v = (float) ((1 + mant / 1024.0) * Math.pow(2, exp - 15));
    }
    return sign == 1 ? -v : v;
  }

  private static void head(ByteArrayOutputStream out, int major, long value) {
    int m = major << 5;
    if (value < 24) {
      out.write(m | (int) value);
    } else if (value < 0x100) {
      out.write(m | 24);
      out.write((int) value);
    } else if (value < 0x10000) {
      out.write(m | 25);
      out.write((int) (value >>> 8));
      out.write((int) value & 0xff);
    } else if (value < 0x100000000L) {
      out.write(m | 26);
      for (int s = 24; s >= 0; s -= 8) {
        out.write((int) (value >>> s) & 0xff);
      }
    } else {
      out.write(m | 27);
      for (int s = 56; s >= 0; s -= 8) {
        out.write((int) (value >>> s) & 0xff);
      }
    }
  }

  private static void write(ByteArrayOutputStream out, Object v) {
    if (v == null) {
      out.write(0xf6);
    } else if (v instanceof Boolean bool) {
      out.write(bool ? 0xf5 : 0xf4);
    } else if (v instanceof Integer || v instanceof Long) {
      long l = ((Number) v).longValue();
      if (l >= 0) {
        head(out, 0, l);
      } else {
        head(out, 1, -1 - l);
      }
    } else if (v instanceof Double || v instanceof Float) {
      out.write(0xfb);
      long bits = Double.doubleToLongBits(((Number) v).doubleValue());
      for (int s = 56; s >= 0; s -= 8) {
        out.write((int) (bits >>> s) & 0xff);
      }
    } else if (v instanceof String s) {
      byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
      head(out, 3, bytes.length);
      out.write(bytes, 0, bytes.length);
    } else if (v instanceof byte[] bytes) {
      head(out, 2, bytes.length);
      out.write(bytes, 0, bytes.length);
    } else if (v instanceof Instant i) {
      head(out, 6, 1);
      write(out, i.toEpochMilli() / 1000.0);
    } else if (v instanceof Tagged t) {
      head(out, 6, t.tag());
      write(out, t.value());
    } else if (v instanceof List<?> list) {
      head(out, 4, list.size());
      for (Object o : list) {
        write(out, o);
      }
    } else if (v instanceof Map<?, ?> map) {
      head(out, 5, map.size());
      for (Map.Entry<?, ?> e : map.entrySet()) {
        write(out, String.valueOf(e.getKey()));
        write(out, e.getValue());
      }
    } else {
      throw new IllegalArgumentException("cannot encode " + v.getClass());
    }
  }
}

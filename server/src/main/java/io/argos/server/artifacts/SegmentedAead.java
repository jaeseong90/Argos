/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.artifacts;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Objects;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Streaming encryption of a stored artifact (ADR-0010 C-282 (3), SEC-94, 16 §8.3): AES-256-GCM in
 * segments of {@value #SEGMENT_BYTES} plaintext bytes, so that a heap dump of gigabytes is written
 * and read with one segment in memory, and every segment is authenticated before a byte of it is
 * released.
 *
 * <pre>
 * file    = header || segment_0 || ... || segment_n
 * header  = "ARGOSAF1" (8 B) || segment size (u32 BE) || nonce prefix (8 random bytes)
 * segment = AES-GCM(key, nonce = prefix || i (u32 BE), aad, plaintext_i) (ciphertext || 16-B tag)
 * aad     = header || "|" || artifact id || "|" || i || "|" || (last ? "L" : "M")
 * </pre>
 *
 * Every segment but the last holds exactly {@value #SEGMENT_BYTES} plaintext bytes; the last holds
 * 0 to {@value #SEGMENT_BYTES}. The index and the last-segment flag in the associated data make a
 * reordered, removed, duplicated or truncated segment fail; the artifact id binds the file to its
 * row ({@code heap_dumps.command_id}), so a file copied over another one does not decrypt. The key
 * is a random 256-bit data key per artifact; the master key only wraps it ({@code
 * heap_dumps.key_enc}, {@link io.argos.server.secrets.SecretField#HEAP_DUMP_KEY}).
 */
public final class SegmentedAead {

  /** Plaintext bytes of a full segment. */
  public static final int SEGMENT_BYTES = 64 * 1024;

  /** Bytes of the GCM tag. */
  public static final int TAG_BYTES = 16;

  /** Bytes of the header. */
  public static final int HEADER_BYTES = 20;

  /** Bytes of a data key. */
  public static final int KEY_BYTES = 32;

  private static final byte[] MAGIC = "ARGOSAF1".getBytes(StandardCharsets.US_ASCII);

  private SegmentedAead() {}

  /** A new random data key. */
  public static byte[] newKey(SecureRandom random) {
    byte[] key = new byte[KEY_BYTES];
    random.nextBytes(key);
    return key;
  }

  /** The encrypted size of {@code plainBytes} plaintext bytes. */
  public static long encryptedSize(long plainBytes) {
    long segments = plainBytes == 0 ? 1 : (plainBytes + SEGMENT_BYTES - 1) / SEGMENT_BYTES;
    return HEADER_BYTES + plainBytes + segments * TAG_BYTES;
  }

  /**
   * An output stream that encrypts what is written into {@code out}; {@link OutputStream#close()}
   * writes the last segment and closes {@code out}. The key bytes are copied.
   */
  public static OutputStream encrypt(
      OutputStream out, byte[] key, String artifactId, SecureRandom random) throws IOException {
    return new Encrypting(out, key, artifactId, random);
  }

  /**
   * An input stream of the plaintext of {@code in}: each segment is authenticated before its bytes
   * are returned; a wrong key, a changed byte, a missing or reordered segment or a truncated file
   * makes {@code read} throw {@link IOException} ({@code authentication failed}).
   */
  public static InputStream decrypt(InputStream in, byte[] key, String artifactId)
      throws IOException {
    return new Decrypting(in, key, artifactId);
  }

  private static byte[] nonce(byte[] prefix, long index) {
    return ByteBuffer.allocate(12).put(prefix).putInt((int) index).array();
  }

  private static byte[] aad(byte[] header, String artifactId, long index, boolean last) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(header.length + 64);
    out.write(header, 0, header.length);
    byte[] tail =
        ("|" + artifactId + "|" + index + "|" + (last ? "L" : "M"))
            .getBytes(StandardCharsets.UTF_8);
    out.write(tail, 0, tail.length);
    return out.toByteArray();
  }

  private static Cipher cipher(int mode, SecretKey key, byte[] nonce, byte[] aad)
      throws GeneralSecurityException {
    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
    cipher.init(mode, key, new GCMParameterSpec(TAG_BYTES * 8, nonce));
    cipher.updateAAD(aad);
    return cipher;
  }

  /** The writer: one buffered segment, written as "more" once the next byte arrives. */
  private static final class Encrypting extends FilterOutputStream {
    private final SecretKey key;
    private final String artifactId;
    private final byte[] header;
    private final byte[] prefix;
    private final byte[] buffer = new byte[SEGMENT_BYTES];
    private int length;
    private long index;
    private boolean closed;

    Encrypting(OutputStream out, byte[] key, String artifactId, SecureRandom random)
        throws IOException {
      super(out);
      if (key.length != KEY_BYTES) {
        throw new IllegalArgumentException("a data key has 32 bytes");
      }
      this.key = new SecretKeySpec(key, "AES");
      this.artifactId = Objects.requireNonNull(artifactId, "artifactId");
      this.prefix = new byte[8];
      random.nextBytes(prefix);
      this.header =
          ByteBuffer.allocate(HEADER_BYTES).put(MAGIC).putInt(SEGMENT_BYTES).put(prefix).array();
      out.write(header);
    }

    @Override
    public void write(int b) throws IOException {
      write(new byte[] {(byte) b}, 0, 1);
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
      if (closed) {
        throw new IOException("closed");
      }
      while (len > 0) {
        if (length == SEGMENT_BYTES) {
          seal(false);
        }
        int n = Math.min(len, SEGMENT_BYTES - length);
        System.arraycopy(b, off, buffer, length, n);
        length += n;
        off += n;
        len -= n;
      }
    }

    private void seal(boolean last) throws IOException {
      try {
        Cipher cipher =
            cipher(
                Cipher.ENCRYPT_MODE,
                key,
                nonce(prefix, index),
                aad(header, artifactId, index, last));
        out.write(cipher.doFinal(buffer, 0, length));
      } catch (GeneralSecurityException e) {
        throw new IOException("artifact encryption failed", e);
      }
      Arrays.fill(buffer, 0, length, (byte) 0);
      length = 0;
      index++;
      if (index > 0xFFFF_FFFFL) {
        throw new IOException("artifact too large for its segment counter");
      }
    }

    @Override
    public void flush() throws IOException {
      out.flush();
    }

    @Override
    public void close() throws IOException {
      if (closed) {
        return;
      }
      closed = true;
      try {
        seal(true);
        out.flush();
      } finally {
        out.close();
      }
    }
  }

  /** The reader: a segment is read whole, its successor peeked to know whether it is the last. */
  private static final class Decrypting extends InputStream {
    private final PushbackInputStream in;
    private final SecretKey key;
    private final String artifactId;
    private final byte[] header = new byte[HEADER_BYTES];
    private final byte[] prefix = new byte[8];
    private final byte[] sealed = new byte[SEGMENT_BYTES + TAG_BYTES];
    private byte[] plain = new byte[0];
    private int position;
    private long index;
    private boolean done;

    Decrypting(InputStream in, byte[] key, String artifactId) throws IOException {
      this.in = new PushbackInputStream(in, 1);
      this.key = new SecretKeySpec(key.clone(), "AES");
      this.artifactId = artifactId;
      readFully(header, HEADER_BYTES);
      ByteBuffer h = ByteBuffer.wrap(header);
      byte[] magic = new byte[MAGIC.length];
      h.get(magic);
      if (!Arrays.equals(magic, MAGIC) || h.getInt() != SEGMENT_BYTES) {
        throw new IOException("not an artifact file");
      }
      h.get(prefix);
    }

    @Override
    public int read() throws IOException {
      byte[] one = new byte[1];
      int n = read(one, 0, 1);
      return n < 0 ? -1 : one[0] & 0xff;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      if (len == 0) {
        return 0;
      }
      while (position == plain.length) {
        if (done) {
          return -1;
        }
        next();
      }
      int n = Math.min(len, plain.length - position);
      System.arraycopy(plain, position, b, off, n);
      position += n;
      return n;
    }

    private void next() throws IOException {
      int n = readUpTo(sealed, sealed.length);
      if (n < TAG_BYTES) {
        throw new IOException("artifact authentication failed (truncated)");
      }
      boolean last;
      if (n < sealed.length) {
        last = true;
      } else {
        int peek = in.read();
        last = peek < 0;
        if (!last) {
          in.unread(peek);
        }
      }
      try {
        Cipher cipher =
            cipher(
                Cipher.DECRYPT_MODE,
                key,
                nonce(prefix, index),
                aad(header, artifactId, index, last));
        Arrays.fill(plain, (byte) 0);
        plain = cipher.doFinal(sealed, 0, n);
      } catch (GeneralSecurityException e) {
        throw new IOException("artifact authentication failed", e);
      }
      if (!last && plain.length != SEGMENT_BYTES) {
        throw new IOException("artifact authentication failed (segment size)");
      }
      position = 0;
      index++;
      done = last;
    }

    private void readFully(byte[] target, int length) throws IOException {
      if (readUpTo(target, length) != length) {
        throw new EOFException("not an artifact file");
      }
    }

    private int readUpTo(byte[] target, int length) throws IOException {
      int total = 0;
      while (total < length) {
        int n = in.read(target, total, length - total);
        if (n < 0) {
          break;
        }
        total += n;
      }
      return total;
    }

    @Override
    public void close() throws IOException {
      Arrays.fill(plain, (byte) 0);
      in.close();
    }
  }
}

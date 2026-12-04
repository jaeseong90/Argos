/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.artifacts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The segmented AES-256-GCM format of stored artifacts (ADR-0010 C-282 (3), SEC-94, 16 §5.8): round
 * trips of every size class, no plaintext in the file, and authentication failures for a changed
 * byte, a removed or reordered segment, a truncated file, another artifact id and another key.
 */
@Tag("req:SEC-94")
class SegmentedAeadTest {
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final String ID = "0a1b2c3d-4e5f-4a6b-8c7d-000000000001";

  private static byte[] encrypt(byte[] plain, byte[] key, String id) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (OutputStream enc = SegmentedAead.encrypt(out, key, id, RANDOM)) {
      // Odd write sizes cross segment boundaries.
      int at = 0;
      int step = 7_777;
      while (at < plain.length) {
        int n = Math.min(step, plain.length - at);
        enc.write(plain, at, n);
        at += n;
        step = step * 3 % 100_003 + 1;
      }
    }
    return out.toByteArray();
  }

  private static byte[] decrypt(byte[] sealed, byte[] key, String id) throws IOException {
    try (InputStream in = SegmentedAead.decrypt(new ByteArrayInputStream(sealed), key, id)) {
      return in.readAllBytes();
    }
  }

  @Test
  @DisplayName(
      "T-SV-069f round trip of 0 bytes, one byte, one segment exactly, several segments and a"
          + " partial last segment; the size is header + plaintext + one tag per segment")
  void roundTrip() throws Exception {
    byte[] key = SegmentedAead.newKey(RANDOM);
    int segment = SegmentedAead.SEGMENT_BYTES;
    for (int size : new int[] {0, 1, segment - 1, segment, segment + 1, 3 * segment, 200_001}) {
      byte[] plain = new byte[size];
      new Random(size).nextBytes(plain);
      byte[] sealed = encrypt(plain, key, ID);
      assertThat(sealed.length).as("size %d", size).isEqualTo(SegmentedAead.encryptedSize(size));
      assertThat(decrypt(sealed, key, ID)).as("size %d", size).isEqualTo(plain);
    }
  }

  @Test
  @DisplayName("T-SV-069f the file holds no plaintext: a sentinel in the input is not in the file")
  void noPlaintext() throws Exception {
    byte[] key = SegmentedAead.newKey(RANDOM);
    byte[] sentinel = "ARGOS_SEED_segmented_sentinel".getBytes(StandardCharsets.US_ASCII);
    byte[] plain = new byte[100_000];
    for (int i = 0; i + sentinel.length < plain.length; i += 5_000) {
      System.arraycopy(sentinel, 0, plain, i, sentinel.length);
    }
    byte[] sealed = encrypt(plain, key, ID);
    String text = new String(sealed, StandardCharsets.ISO_8859_1);
    assertThat(text).doesNotContain("ARGOS_SEED").startsWith("ARGOSAF1");
  }

  @Test
  @DisplayName(
      "T-SV-069f tampering fails before the bytes are released: a changed byte, a removed or"
          + " swapped segment, a truncated file, another artifact id, another key")
  void tampering() throws Exception {
    byte[] key = SegmentedAead.newKey(RANDOM);
    int segment = SegmentedAead.SEGMENT_BYTES + SegmentedAead.TAG_BYTES;
    byte[] plain = new byte[3 * SegmentedAead.SEGMENT_BYTES + 100];
    new Random(3).nextBytes(plain);
    byte[] sealed = encrypt(plain, key, ID);
    int header = SegmentedAead.HEADER_BYTES;

    byte[] flipped = sealed.clone();
    flipped[header + segment + 5] ^= 1;
    assertThatThrownBy(() -> decrypt(flipped, key, ID)).isInstanceOf(IOException.class);

    byte[] removed = new byte[sealed.length - segment];
    System.arraycopy(sealed, 0, removed, 0, header + segment);
    System.arraycopy(
        sealed,
        header + 2 * segment,
        removed,
        header + segment,
        sealed.length - header - 2 * segment);
    assertThatThrownBy(() -> decrypt(removed, key, ID)).isInstanceOf(IOException.class);

    byte[] swapped = sealed.clone();
    System.arraycopy(sealed, header, swapped, header + segment, segment);
    System.arraycopy(sealed, header + segment, swapped, header, segment);
    assertThatThrownBy(() -> decrypt(swapped, key, ID)).isInstanceOf(IOException.class);

    byte[] truncated = Arrays.copyOf(sealed, header + 2 * segment);
    assertThatThrownBy(() -> decrypt(truncated, key, ID)).isInstanceOf(IOException.class);

    assertThatThrownBy(() -> decrypt(sealed, key, "0a1b2c3d-4e5f-4a6b-8c7d-000000000002"))
        .isInstanceOf(IOException.class);
    assertThatThrownBy(() -> decrypt(sealed, SegmentedAead.newKey(RANDOM), ID))
        .isInstanceOf(IOException.class);
    assertThatThrownBy(() -> decrypt(Arrays.copyOf(sealed, 10), key, ID))
        .isInstanceOf(IOException.class);
  }
}

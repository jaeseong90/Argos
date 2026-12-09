/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.testing.aws;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * T-SV-460 (docs/21 section 5.4): the fake AWS endpoint's own codecs are right, so the tests that
 * use it prove the collector and not the fake: the SigV4 signing key of the AWS documentation
 * example and CBOR (RFC 8949 appendix A vectors, indefinite lengths, tag 1 timestamps).
 */
class FakeAwsCodecTest {

  @Test
  @DisplayName("T-SV-460a the SigV4 signing key of the AWS documentation example")
  void signingKey() {
    byte[] key =
        SigV4.signingKey(
            "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY", "20150830", "us-east-1", "iam");
    assertThat(SigV4.hex(key))
        .isEqualTo("c4afb1cc5771d871763a393e44b703571b55cc28424d1a5e86da6ed3c154a4b9");
    assertThat(
            SigV4.Authorization.parse(
                "AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/20150830/us-east-1/iam/aws4_request,"
                    + " SignedHeaders=content-type;host;x-amz-date, Signature=abc"))
        .satisfies(
            a -> {
              assertThat(a.accessKeyId()).isEqualTo("AKIDEXAMPLE");
              assertThat(a.region()).isEqualTo("us-east-1");
              assertThat(a.service()).isEqualTo("iam");
              assertThat(a.signedHeaders()).containsExactly("content-type", "host", "x-amz-date");
            });
    assertThat(SigV4.Authorization.parse("Basic abc")).isNull();
  }

  @Test
  @DisplayName(
      "T-SV-460b CBOR: RFC 8949 vectors decode, indefinite maps, arrays and strings decode, values"
          + " round-trip, timestamps are tag 1")
  void cbor() {
    HexFormat hex = HexFormat.of();
    assertThat(Cbor.decode(hex.parseHex("1903e8"))).isEqualTo(1000L);
    assertThat(Cbor.decode(hex.parseHex("3863"))).isEqualTo(-100L);
    assertThat(Cbor.decode(hex.parseHex("f93c00"))).isEqualTo(1.0);
    assertThat(Cbor.decode(hex.parseHex("fa47c35000"))).isEqualTo(100000.0);
    assertThat(Cbor.decode(hex.parseHex("fb3ff199999999999a"))).isEqualTo(1.1);
    assertThat(Cbor.decode(hex.parseHex("6449455446"))).isEqualTo("IETF");
    assertThat(Cbor.decode(hex.parseHex("7f657374726561646d696e67ff"))).isEqualTo("streaming");
    assertThat(Cbor.decode(hex.parseHex("9f018202039f0405ffff")))
        .isEqualTo(List.of(1L, List.of(2L, 3L), List.of(4L, 5L)));
    assertThat(Cbor.decode(hex.parseHex("bf61610161629f0203ffff")))
        .isEqualTo(Map.of("a", 1L, "b", List.of(2L, 3L)));
    assertThat(Cbor.decode(hex.parseHex("c11a514b67b0")))
        .isEqualTo(new Cbor.Tagged(1, 1363896240L));
    assertThat(Cbor.instant(Cbor.decode(hex.parseHex("c1fb41d452d9ec200000"))))
        .isEqualTo(Instant.ofEpochMilli(1363896240500L));

    Map<String, Object> m = new LinkedHashMap<>();
    m.put("Id", "m0");
    m.put("Values", List.of(1.5, -2.0));
    m.put("Timestamps", List.of(Instant.parse("2026-12-09T10:00:00Z")));
    m.put("Count", 70000L);
    m.put("Ok", true);
    m.put("None", null);
    @SuppressWarnings("unchecked")
    Map<String, Object> back = (Map<String, Object>) Cbor.decode(Cbor.encode(m));
    assertThat(back)
        .containsEntry("Id", "m0")
        .containsEntry("Count", 70000L)
        .containsEntry("Ok", true);
    assertThat(back.get("Values")).isEqualTo(List.of(1.5, -2.0));
    assertThat(Cbor.instant(((List<?>) back.get("Timestamps")).get(0)))
        .isEqualTo(Instant.parse("2026-12-09T10:00:00Z"));
    assertThat(back).containsKey("None");
  }
}

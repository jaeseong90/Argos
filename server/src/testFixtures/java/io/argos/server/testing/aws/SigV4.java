/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.testing.aws;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.jspecify.annotations.Nullable;

/**
 * An independent AWS Signature Version 4 verifier (the fake AWS endpoint checks every request the
 * SDK signs): it rebuilds the canonical request from what arrived on the wire and compares the
 * signature, so a signing mistake (wrong region, service, key or header) fails the request.
 */
public final class SigV4 {

  /** The amz date format. */
  public static final DateTimeFormatter AMZ_DATE =
      DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

  private SigV4() {}

  /**
   * The parsed {@code Authorization} header.
   *
   * @param accessKeyId the credential's key id
   * @param date the scope date {@code yyyyMMdd}
   * @param region the scope region
   * @param service the scope service
   * @param signedHeaders lower-case names, in order
   * @param signature hex
   */
  public record Authorization(
      String accessKeyId,
      String date,
      String region,
      String service,
      List<String> signedHeaders,
      String signature) {

    /** Parses {@code AWS4-HMAC-SHA256 Credential=..., SignedHeaders=..., Signature=...}. */
    public static @Nullable Authorization parse(@Nullable String header) {
      if (header == null || !header.startsWith("AWS4-HMAC-SHA256 ")) {
        return null;
      }
      String credential = null;
      String signed = null;
      String signature = null;
      for (String part : header.substring("AWS4-HMAC-SHA256 ".length()).split(",", -1)) {
        String p = part.trim();
        int eq = p.indexOf('=');
        if (eq < 0) {
          continue;
        }
        String k = p.substring(0, eq);
        String v = p.substring(eq + 1);
        switch (k) {
          case "Credential" -> credential = v;
          case "SignedHeaders" -> signed = v;
          case "Signature" -> signature = v;
          default -> {}
        }
      }
      if (credential == null || signed == null || signature == null) {
        return null;
      }
      String[] c = credential.split("/", -1);
      if (c.length != 5 || !c[4].equals("aws4_request")) {
        return null;
      }
      return new Authorization(c[0], c[1], c[2], c[3], List.of(signed.split(";", -1)), signature);
    }
  }

  /**
   * Whether {@code a} signs this request with {@code secretAccessKey}.
   *
   * @param method the HTTP method
   * @param rawPath the request path as sent (percent-encoded)
   * @param rawQuery the query as sent, or null
   * @param headers lower-case names to their values (in arrival order)
   * @param body the payload
   */
  public static boolean verify(
      Authorization a,
      String secretAccessKey,
      String method,
      String rawPath,
      @Nullable String rawQuery,
      Map<String, List<String>> headers,
      byte[] body) {
    String amzDate = first(headers, "x-amz-date");
    if (amzDate == null || !amzDate.startsWith(a.date())) {
      return false;
    }
    StringBuilder canonicalHeaders = new StringBuilder();
    for (String name : a.signedHeaders()) {
      List<String> values = headers.get(name);
      if (values == null) {
        return false;
      }
      List<String> trimmed = new ArrayList<>();
      for (String v : values) {
        trimmed.add(v.trim().replaceAll(" +", " "));
      }
      canonicalHeaders.append(name).append(':').append(String.join(",", trimmed)).append('\n');
    }
    String payloadHash = first(headers, "x-amz-content-sha256");
    if (payloadHash == null
        || payloadHash.startsWith("UNSIGNED")
        || payloadHash.startsWith("STREAMING")) {
      payloadHash = hex(sha256(body));
    }
    String canonical =
        method
            + "\n"
            + canonicalUri(rawPath)
            + "\n"
            + canonicalQuery(rawQuery)
            + "\n"
            + canonicalHeaders
            + "\n"
            + String.join(";", a.signedHeaders())
            + "\n"
            + payloadHash;
    String scope = a.date() + "/" + a.region() + "/" + a.service() + "/aws4_request";
    String toSign =
        "AWS4-HMAC-SHA256\n"
            + amzDate
            + "\n"
            + scope
            + "\n"
            + hex(sha256(canonical.getBytes(StandardCharsets.UTF_8)));
    byte[] key = signingKey(secretAccessKey, a.date(), a.region(), a.service());
    String expected = hex(hmac(key, toSign));
    return MessageDigest.isEqual(
        expected.getBytes(StandardCharsets.US_ASCII),
        a.signature().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII));
  }

  /** The request time of {@code x-amz-date}, or null. */
  public static @Nullable Instant requestTime(Map<String, List<String>> headers) {
    String d = first(headers, "x-amz-date");
    if (d == null) {
      return null;
    }
    try {
      return Instant.from(AMZ_DATE.parse(d));
    } catch (RuntimeException e) {
      return null;
    }
  }

  private static @Nullable String first(Map<String, List<String>> headers, String name) {
    List<String> v = headers.get(name);
    return (v == null || v.isEmpty()) ? null : v.get(0);
  }

  // Non-S3 services encode each path segment once more for the canonical URI.
  private static String canonicalUri(String rawPath) {
    if (rawPath.isEmpty()) {
      return "/";
    }
    StringBuilder sb = new StringBuilder();
    String[] segments = rawPath.split("/", -1);
    for (int i = 0; i < segments.length; i++) {
      if (i > 0) {
        sb.append('/');
      }
      sb.append(encode(segments[i]));
    }
    return sb.toString();
  }

  private static String canonicalQuery(@Nullable String rawQuery) {
    if (rawQuery == null || rawQuery.isEmpty()) {
      return "";
    }
    TreeMap<String, List<String>> params = new TreeMap<>();
    for (String pair : rawQuery.split("&", -1)) {
      if (pair.isEmpty()) {
        continue;
      }
      int eq = pair.indexOf('=');
      String k = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
      String v = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
      params.computeIfAbsent(encode(k), x -> new ArrayList<>()).add(encode(v));
    }
    List<String> out = new ArrayList<>();
    params.forEach(
        (k, vs) -> {
          vs.sort(null);
          for (String v : vs) {
            out.add(k + "=" + v);
          }
        });
    return String.join("&", out);
  }

  /** RFC 3986 unreserved characters stay, everything else is %XX (upper case). */
  static String encode(String s) {
    StringBuilder sb = new StringBuilder();
    for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
      int c = b & 0xff;
      if ((c >= 'A' && c <= 'Z')
          || (c >= 'a' && c <= 'z')
          || (c >= '0' && c <= '9')
          || c == '-'
          || c == '_'
          || c == '.'
          || c == '~') {
        sb.append((char) c);
      } else {
        sb.append('%').append(String.format(Locale.ROOT, "%02X", c));
      }
    }
    return sb.toString();
  }

  /** The SigV4 signing key. */
  public static byte[] signingKey(String secret, String date, String region, String service) {
    byte[] k = hmac(("AWS4" + secret).getBytes(StandardCharsets.UTF_8), date);
    k = hmac(k, region);
    k = hmac(k, service);
    return hmac(k, "aws4_request");
  }

  private static byte[] hmac(byte[] key, String data) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key, "HmacSHA256"));
      return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  /** SHA-256. */
  public static byte[] sha256(byte[] data) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(data);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Lower-case hex. */
  public static String hex(byte[] b) {
    return HexFormat.of().formatHex(b);
  }
}

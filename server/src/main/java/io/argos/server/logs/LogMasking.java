/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.logs;

import io.argos.server.ingest.ServerMasking;
import io.argos.server.session.api.IpMode;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The server's second masking of collected log lines (ADR-0010 C-280 (4), 12 §3.5: the agent masked
 * them already; an old or modified agent must not get raw values into storage). The same built-in
 * rules as the agent's {@code LogMasker}, in its order, without {@code logs.mask-keys} (an agent
 * setting the server does not know):
 *
 * <ol>
 *   <li>{@code secret_kv}: the value after a secret key ({@value #BUILT_IN_KEYS}, also as the end
 *       of a longer key) in {@code key=value}, {@code key: value} or JSON form becomes {@value
 *       #MASK}, quotes kept;
 *   <li>{@code Bearer <token>} becomes {@code Bearer ****}; an agent token {@code argos_<...>}
 *       becomes {@code argos_****};
 *   <li>the default set of 16 §6.6 without ipv4 ({@link ServerMasking}): email, kr_mobile, kr_rrn,
 *       card (Luhn), jwt;
 *   <li>IPv4 addresses by the session's IP mode: {@code full} keeps them, {@code masked} zeroes the
 *       last octet, {@code off} writes {@code <ip>}.
 * </ol>
 *
 * Masking an already masked text changes nothing ({@value #MASK}, {@code <email>} and a zeroed
 * octet match no rule again). Linear patterns only; input cut to {@link
 * ServerMasking#MAX_INPUT_CHARS} characters. Stateless and thread-safe.
 */
public final class LogMasking {

  /** The replacement of a secret value. */
  public static final String MASK = "****";

  /** The built-in secret key names (the agent's {@code LogMasker.BUILT_IN_KEYS}). */
  public static final String BUILT_IN_KEYS =
      "password|passwd|pwd|passphrase|secret|token|api[_-]?key|access[_-]?key|authorization"
          + "|credentials?|private[_-]?key|cookie|session[_-]?id|jsessionid";

  private static final Pattern KEY_VALUE =
      Pattern.compile(
          "(?<![A-Za-z0-9_])([\"']?)([A-Za-z0-9_.-]{0,64}?(?:"
              + BUILT_IN_KEYS
              + "))\\1(\\s{0,3}[=:]\\s{0,3})("
              + "\"[^\"\\r\\n]{0,512}\"|'[^'\\r\\n]{0,512}'"
              + "|(?:(?:bearer|basic|digest)\\s{1,3})?[^\\s,;&\"'<>{}\\[\\]()]{1,512})",
          Pattern.CASE_INSENSITIVE);

  private static final Pattern BEARER =
      Pattern.compile("(?<![A-Za-z0-9_])([Bb]earer)\\s++[A-Za-z0-9._~+/=-]{8,}+");

  private static final Pattern ARGOS_TOKEN =
      Pattern.compile("(?<![A-Za-z0-9_])argos_(?=[A-Za-z0-9_-]{0,64}[A-Z0-9])[A-Za-z0-9_-]{20,}+");

  private static final Pattern IPV4 =
      Pattern.compile("(?<![0-9.])((?:\\d{1,3}\\.){3})\\d{1,3}(?![0-9]|\\.\\d)");

  private LogMasking() {}

  /** {@code text} masked for a session in {@code ipMode}; {@code null} stays {@code null}. */
  public static String mask(String text, IpMode ipMode) {
    if (text == null || text.isEmpty()) {
      return text;
    }
    String out =
        text.length() > ServerMasking.MAX_INPUT_CHARS
            ? text.substring(0, ServerMasking.MAX_INPUT_CHARS)
            : text;
    out = secrets(out);
    out = replaceAll(BEARER, out, "$1 " + MASK);
    out = replaceAll(ARGOS_TOKEN, out, "argos_" + MASK);
    out = ServerMasking.mask(out, false);
    if (ipMode == IpMode.FULL) {
      return out;
    }
    return replaceAll(IPV4, out, ipMode == IpMode.MASKED ? "$10" : "<ip>");
  }

  private static String secrets(String text) {
    Matcher m = KEY_VALUE.matcher(text);
    StringBuilder out = null;
    int copied = 0;
    while (m.find()) {
      if (out == null) {
        out = new StringBuilder(text.length());
      }
      String value = m.group(4);
      char first = value.charAt(0);
      out.append(text, copied, m.start(4));
      if (first == '"' || first == '\'') {
        out.append(first).append(MASK).append(first);
      } else {
        out.append(MASK);
      }
      copied = m.end(4);
    }
    return out == null ? text : out.append(text, copied, text.length()).toString();
  }

  private static String replaceAll(Pattern pattern, String text, String replacement) {
    Matcher m = pattern.matcher(text);
    return m.find() ? m.replaceAll(replacement) : text;
  }
}

/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.masking;

import io.argos.agent.bootstrap.CaptureConfig;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Masking of collected application log lines (ADR-0010 C-280 (4), 10 §6.9.2): built-in rules only,
 * no user regular expression in 1.0 (an application JVM must never run an operator's pattern on
 * every log line, ReDoS). Runs on the agent thread that encodes log batches, never on the logging
 * thread. The server applies the same built-in rules once more ({@code LogMasking}, 12 §3.5).
 *
 * <p>Rules, in this order:
 *
 * <ol>
 *   <li>{@code secret_kv}: a value after a secret key, written {@code key=value}, {@code key:
 *       value}, {@code "key": "value"} or {@code 'key'='value'}, becomes {@value #MASK} (quotes
 *       kept). Keys, case-insensitive, also as the end of a longer key ({@code db.password}, {@code
 *       userPassword}): {@value #BUILT_IN_KEYS}, plus the names of {@code logs.mask-keys} (literal
 *       names, never patterns). A value is a quoted string or a run without whitespace and {@code
 *       ,;&"'<>{}[]()}, at most 512 characters; an authorization scheme word ({@code Bearer},
 *       {@code Basic}, {@code Digest}) in front of it is masked with it;
 *   <li>{@code bearer}: {@code Bearer <token>} becomes {@code Bearer ****};
 *   <li>{@code argos_token}: an agent token {@code argos_<base64url>} becomes {@code argos_****};
 *   <li>the default set of 16 §6.6 ({@link MaskPatterns}) without its ipv4 rule: {@code jwt},
 *       {@code email}, {@code kr_mobile}, {@code kr_rrn} and {@code card} (Luhn check);
 *   <li>{@code ipv4} by the IP collection mode ({@code capture.remote-ip}): {@code full} keeps the
 *       address, {@code masked} (the default) zeroes the last octet as the remote IP is masked
 *       ({@code 192.0.2.0}), {@code off} writes {@code <ip>}.
 * </ol>
 *
 * <p>Every pattern is linear in the input: the key and token rules start only at the start of a
 * word (a negative lookbehind) and read bounded runs; the input is cut to {@link
 * Masker#MAX_INPUT_CHARS} characters first. Immutable and thread-safe.
 */
public final class LogMasker {
  /** The replacement of a secret value. */
  public static final String MASK = "****";

  /** The built-in secret key names (regular expression alternatives, case-insensitive). */
  public static final String BUILT_IN_KEYS =
      "password|passwd|pwd|passphrase|secret|token|api[_-]?key|access[_-]?key|authorization"
          + "|credentials?|private[_-]?key|cookie|session[_-]?id|jsessionid";

  /** Most extra keys ({@code logs.mask-keys} items). */
  public static final int MAX_EXTRA_KEYS = 32;

  /** Longest extra key, in characters. */
  public static final int MAX_EXTRA_KEY_CHARS = 64;

  private static final Pattern BEARER =
      Pattern.compile("(?<![A-Za-z0-9_])([Bb]earer)\\s++[A-Za-z0-9._~+/=-]{8,}+");

  private static final Pattern ARGOS_TOKEN =
      Pattern.compile("(?<![A-Za-z0-9_])argos_(?=[A-Za-z0-9_-]{0,64}[A-Z0-9])[A-Za-z0-9_-]{20,}+");

  private static final Pattern IPV4 =
      Pattern.compile("(?<![0-9.])((?:\\d{1,3}\\.){3})\\d{1,3}(?![0-9]|\\.\\d)");

  private static final List<MaskPatterns.Rule> DEFAULTS = defaultsWithoutIp();

  private static final LogMasker DEFAULT =
      new LogMasker(keyValue(null), CaptureConfig.REMOTE_IP_MASKED);

  private final Pattern keyValue;
  private final int ipMode;

  private LogMasker(Pattern keyValue, int ipMode) {
    this.keyValue = keyValue;
    this.ipMode = ipMode;
  }

  /** The built-in rules with the {@code masked} IP mode. */
  public static LogMasker defaults() {
    return DEFAULT;
  }

  /**
   * The built-in rules with the extra key names {@code extraKeys} ({@code logs.mask-keys}; blank,
   * surplus or overlong names are ignored) and the {@link CaptureConfig} remote IP mode {@code
   * ipMode} ({@code REMOTE_IP_*}).
   */
  public static LogMasker of(List<String> extraKeys, int ipMode) {
    return new LogMasker(keyValue(extraKeys), ipMode);
  }

  /** The IP mode this masker applies ({@link CaptureConfig} {@code REMOTE_IP_*}). */
  public int ipMode() {
    return ipMode;
  }

  /** {@code text} cut to {@link Masker#MAX_INPUT_CHARS} characters and masked; null stays null. */
  public String mask(String text) {
    if (text == null || text.isEmpty()) {
      return text;
    }
    String out =
        text.length() > Masker.MAX_INPUT_CHARS ? text.substring(0, Masker.MAX_INPUT_CHARS) : text;
    out = secrets(out);
    out = replaceAll(BEARER, out, "$1 " + MASK);
    out = replaceAll(ARGOS_TOKEN, out, "argos_" + MASK);
    for (MaskPatterns.Rule rule : DEFAULTS) {
      out = Masker.replace(rule, out, out);
    }
    return ip(out);
  }

  private String secrets(String text) {
    Matcher m = keyValue.matcher(text);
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

  private String ip(String text) {
    if (ipMode == CaptureConfig.REMOTE_IP_FULL) {
      return text;
    }
    return replaceAll(IPV4, text, ipMode == CaptureConfig.REMOTE_IP_OFF ? "<ip>" : "$10");
  }

  private static String replaceAll(Pattern pattern, String text, String replacement) {
    Matcher m = pattern.matcher(text);
    return m.find() ? m.replaceAll(replacement) : text;
  }

  /**
   * The secret key-value pattern: group 1 the opening quote of the key (or nothing), group 2 the
   * key, group 3 the separator, group 4 the value.
   */
  static Pattern keyValue(List<String> extraKeys) {
    StringBuilder keys = new StringBuilder(BUILT_IN_KEYS);
    if (extraKeys != null) {
      int n = 0;
      for (String key : extraKeys) {
        if (key == null) {
          continue;
        }
        String k = key.trim();
        if (k.isEmpty() || k.length() > MAX_EXTRA_KEY_CHARS || n >= MAX_EXTRA_KEYS) {
          continue;
        }
        keys.append('|').append(Pattern.quote(k.toLowerCase(Locale.ROOT)));
        n++;
      }
    }
    return Pattern.compile(
        "(?<![A-Za-z0-9_])([\"']?)([A-Za-z0-9_.-]{0,64}?(?:"
            + keys
            + "))\\1(\\s{0,3}[=:]\\s{0,3})("
            + "\"[^\"\\r\\n]{0,512}\"|'[^'\\r\\n]{0,512}'"
            + "|(?:(?:bearer|basic|digest)\\s{1,3})?[^\\s,;&\"'<>{}\\[\\]()]{1,512})",
        Pattern.CASE_INSENSITIVE);
  }

  private static List<MaskPatterns.Rule> defaultsWithoutIp() {
    List<MaskPatterns.Rule> rules = new ArrayList<MaskPatterns.Rule>();
    // jwt first: its dots and dashes must not be read as other values.
    for (String name : new String[] {"jwt", "email", "kr_mobile", "kr_rrn", "card"}) {
      for (MaskPatterns.Rule rule : MaskPatterns.defaults()) {
        if (rule.name().equals(name)) {
          rules.add(rule);
        }
      }
    }
    return Collections.unmodifiableList(rules);
  }
}

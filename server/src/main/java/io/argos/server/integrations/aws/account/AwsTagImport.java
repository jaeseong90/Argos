/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws.account;

import io.argos.server.metricstore.api.MetricTags;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The EC2 tags an account connection imports as host tags (ADR-0011 C-347, docs/27 section 3.1 item
 * 8.6).
 *
 * <ul>
 *   <li>{@link #imported}: the instance's tags as AWS has them, at most {@value #MAX_TAGS} in key
 *       order, without the {@code aws:} prefix, the account's excluded key globs and the keys whose
 *       entity form is reserved or one of the runner's own host tags; keys cut at {@value #MAX_KEY}
 *       characters, values at {@value #MAX_VALUE}. The EC2 inventory API shows these.
 *   <li>{@link #entityTags}: the same tags as entity tags of the runner's producer (the catalog's
 *       rules: key {@code [a-z_][a-z0-9_]{0,31}}, value at most {@value #ENTITY_VALUE} characters,
 *       at most {@value #ENTITY_TAGS} tags per producer), so that they filter and group metrics and
 *       alerts. A tag that disappears from the instance disappears from the host at the next
 *       discovery (a producer's tags are replaced as a whole); tags of other producers and
 *       operators stay.
 * </ul>
 */
public final class AwsTagImport {

  /** Imported tags of one instance at most. */
  public static final int MAX_TAGS = 50;

  /** Longest imported key. */
  public static final int MAX_KEY = 128;

  /** Longest imported value. */
  public static final int MAX_VALUE = 256;

  /** Excluded key globs of an account at most. */
  public static final int MAX_EXCLUDES = 50;

  /** Entity tags of one producer at most (the entity catalog's rule, C-295 (1)). */
  public static final int ENTITY_TAGS = 32;

  /** Longest entity tag value (the entity catalog's rule). */
  public static final int ENTITY_VALUE = 128;

  private AwsTagImport() {}

  /**
   * The imported tags of an instance.
   *
   * @param tags the instance's tags
   * @param excludes the account's excluded key globs ({@code *}, {@code ?}; case ignored)
   * @param own the entity keys the runner sets itself (cloud_region, instance_type ...)
   */
  public static Map<String, String> imported(
      Map<String, String> tags, List<String> excludes, Set<String> own) {
    List<Pattern> globs = globs(excludes);
    Map<String, String> out = new LinkedHashMap<>();
    for (Map.Entry<String, String> e : new TreeMap<>(tags).entrySet()) {
      if (out.size() >= MAX_TAGS) {
        break;
      }
      String key = e.getKey();
      String value = e.getValue();
      if (key == null || value == null || key.isBlank()) {
        continue;
      }
      if (key.toLowerCase(Locale.ROOT).startsWith("aws:") || excluded(key, globs)) {
        continue;
      }
      String entityKey = entityKey(key);
      if (entityKey == null || MetricTags.RESERVED.contains(entityKey) || own.contains(entityKey)) {
        continue;
      }
      String k = key.length() <= MAX_KEY ? key : key.substring(0, MAX_KEY);
      String v = value.length() <= MAX_VALUE ? value : value.substring(0, MAX_VALUE);
      out.put(k, strip(v));
    }
    return out;
  }

  /**
   * The entity tags of imported tags, at most {@code room} (what the producer's other tags leave of
   * the catalog's 32), in key order; the first of keys that normalize alike wins.
   */
  public static Map<String, String> entityTags(Map<String, String> imported, int room) {
    Map<String, String> out = new LinkedHashMap<>();
    for (Map.Entry<String, String> e : new TreeMap<>(imported).entrySet()) {
      if (out.size() >= room) {
        break;
      }
      String key = entityKey(e.getKey());
      String value = e.getValue().strip();
      if (value.length() > ENTITY_VALUE) {
        value = value.substring(0, ENTITY_VALUE);
      }
      if (key == null
          || out.containsKey(key)
          || value.isEmpty()
          || value.chars().anyMatch(Character::isISOControl)) {
        continue;
      }
      out.put(key, value);
    }
    return out;
  }

  /**
   * The entity tag key of an EC2 tag key: lower case, every character outside {@code [a-z0-9_]} an
   * underscore, an underscore in front of a leading digit, at most 32 characters; null when nothing
   * is left.
   */
  public static @Nullable String entityKey(String key) {
    StringBuilder sb = new StringBuilder(key.length());
    for (char c : key.toLowerCase(Locale.ROOT).toCharArray()) {
      sb.append((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' ? c : '_');
    }
    String k = sb.toString();
    if (k.isEmpty() || k.chars().allMatch(c -> c == '_')) {
      return null;
    }
    if (Character.isDigit(k.charAt(0))) {
      k = "_" + k;
    }
    if (k.length() > 32) {
      k = k.substring(0, 32);
    }
    return MetricTags.KEY.matcher(k).matches() ? k : null;
  }

  /** Whether a key matches one of the globs. */
  static boolean excluded(String key, List<Pattern> globs) {
    for (Pattern p : globs) {
      if (p.matcher(key).matches()) {
        return true;
      }
    }
    return false;
  }

  /** The patterns of key globs ({@code *} any characters, {@code ?} one; case ignored). */
  public static List<Pattern> globs(List<String> excludes) {
    List<Pattern> out = new ArrayList<>();
    for (String g : excludes) {
      StringBuilder re = new StringBuilder();
      for (int i = 0; i < g.length(); i++) {
        char c = g.charAt(i);
        if (c == '*') {
          re.append(".*");
        } else if (c == '?') {
          re.append('.');
        } else {
          re.append(Pattern.quote(String.valueOf(c)));
        }
      }
      out.add(Pattern.compile(re.toString(), Pattern.CASE_INSENSITIVE | Pattern.DOTALL));
    }
    return out;
  }

  private static String strip(String v) {
    StringBuilder sb = new StringBuilder(v.length());
    for (int i = 0; i < v.length(); i++) {
      char c = v.charAt(i);
      sb.append(Character.isISOControl(c) ? ' ' : c);
    }
    return sb.toString();
  }
}

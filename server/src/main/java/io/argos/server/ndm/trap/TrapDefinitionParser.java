/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.ndm.trap.TrapDefinition.VarbindDefinition;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * Parses a trap definition file (docs/24 section 8.5, format agreed with the profiles lane):
 *
 * <pre>
 * traps_version: 1
 * group: standard                  # [a-z0-9-]{1,64}, the file name
 * traps:                           # at most 500
 *   - oid: 1.3.6.1.6.3.1.1.5.3     # numeric, unique in the file
 *     name: linkDown               # [A-Za-z][A-Za-z0-9-]{0,63}
 *     mib: IF-MIB                  # [A-Z][A-Za-z0-9-]{0,63}
 *     ref: https://...             # optional, https
 *     severity: warning            # info | warning | critical
 *     description: ...             # optional, at most 256 characters
 *     varbinds:                    # optional, at most 32
 *       - { oid: 1.3.6.1.2.1.2.2.1.1, name: ifIndex, sensitive: false }
 * </pre>
 *
 * An unknown key, a missing required key or a value out of its rule makes the whole file invalid
 * ({@link InvalidTrapFileException}); the caller skips the file. The YAML is read with SnakeYAML's
 * safe constructor (no types, no duplicate keys, no aliases, at most 1 MiB). Error messages name
 * the file, the trap index and the key, never a value.
 */
public final class TrapDefinitionParser {

  /** The only format version. */
  public static final int VERSION = 1;

  /** Definitions per file at most. */
  public static final int MAX_TRAPS = 500;

  /** Named varbinds per definition at most. */
  public static final int MAX_VARBINDS = 32;

  /** Characters of a description at most. */
  public static final int MAX_DESCRIPTION = 256;

  /** Bytes of a file at most. */
  public static final int MAX_FILE_BYTES = 1 << 20;

  static final Pattern GROUP = Pattern.compile("[a-z0-9-]{1,64}");
  static final Pattern NAME = Pattern.compile("[A-Za-z][A-Za-z0-9-]{0,63}");
  static final Pattern MIB = Pattern.compile("[A-Z][A-Za-z0-9-]{0,63}");
  private static final Pattern NUMERIC_OID = Pattern.compile("[0-9]+(\\.[0-9]+)+");
  private static final Set<String> FILE_KEYS = Set.of("traps_version", "group", "traps");
  private static final Set<String> TRAP_KEYS =
      Set.of("oid", "name", "mib", "ref", "severity", "description", "varbinds");
  private static final Set<String> VARBIND_KEYS = Set.of("oid", "name", "sensitive");

  /** A file that does not follow the format. */
  public static final class InvalidTrapFileException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    InvalidTrapFileException(String message) {
      super(message);
    }
  }

  private TrapDefinitionParser() {}

  /**
   * Parses one file.
   *
   * @param fileName the file name ({@code cisco.yaml}); the group must equal it without {@code
   *     .yaml}
   * @param yamlText the content
   * @throws InvalidTrapFileException when the file does not follow the format
   */
  public static TrapDefinitionFile parse(String fileName, String yamlText) {
    String where = fileName;
    if (yamlText.length() > MAX_FILE_BYTES) {
      throw invalid(where, "file larger than 1 MiB");
    }
    Object root;
    try {
      root = yaml().load(yamlText);
    } catch (RuntimeException e) {
      throw invalid(where, "not valid YAML (" + e.getClass().getSimpleName() + ")");
    }
    Map<?, ?> file = map(root, where);
    keys(file, FILE_KEYS, where);
    Object version = file.get("traps_version");
    if (!(version instanceof Integer v) || v != VERSION) {
      throw invalid(where, "traps_version must be " + VERSION);
    }
    String group = string(file, "group", where, true);
    if (group == null || !GROUP.matcher(group).matches()) {
      throw invalid(where, "group must match " + GROUP.pattern());
    }
    String expected = baseName(fileName);
    if (!group.equals(expected)) {
      throw invalid(where, "group must equal the file name '" + expected + "'");
    }
    Object list = file.get("traps");
    if (!(list instanceof List<?> traps)) {
      throw invalid(where, "traps must be a list");
    }
    if (traps.size() > MAX_TRAPS) {
      throw invalid(where, "more than " + MAX_TRAPS + " traps");
    }
    List<TrapDefinition> out = new ArrayList<>(traps.size());
    Set<Oid> seen = new HashSet<>();
    for (int i = 0; i < traps.size(); i++) {
      TrapDefinition d = trap(traps.get(i), where + " traps[" + i + "]", group);
      if (!seen.add(d.oid())) {
        throw invalid(where + " traps[" + i + "]", "duplicate oid");
      }
      out.add(d);
    }
    return new TrapDefinitionFile(group, out);
  }

  private static TrapDefinition trap(Object node, String where, String group) {
    Map<?, ?> m = map(node, where);
    keys(m, TRAP_KEYS, where);
    Oid oid = oid(m, where);
    String name = string(m, "name", where, true);
    if (name == null || !NAME.matcher(name).matches()) {
      throw invalid(where, "name must match " + NAME.pattern());
    }
    String mib = string(m, "mib", where, true);
    if (mib == null || !MIB.matcher(mib).matches()) {
      throw invalid(where, "mib must match " + MIB.pattern());
    }
    // Optional (docs/24 8.5); when given, an https URL. The built-in files all carry one
    // (T-SV-354).
    String ref = string(m, "ref", where, false);
    if (ref == null) {
      ref = "";
    } else if (!ref.startsWith("https://") || ref.length() > 512 || hasSpace(ref)) {
      throw invalid(where, "ref must be an https URL");
    }
    TrapSeverity severity = TrapSeverity.ofKey(string(m, "severity", where, true));
    if (severity == null) {
      throw invalid(where, "severity must be info, warning or critical");
    }
    String description = string(m, "description", where, false);
    if (description != null && description.length() > MAX_DESCRIPTION) {
      throw invalid(where, "description longer than " + MAX_DESCRIPTION + " characters");
    }
    List<VarbindDefinition> varbinds = new ArrayList<>();
    Object vb = m.get("varbinds");
    if (vb != null) {
      if (!(vb instanceof List<?> list)) {
        throw invalid(where, "varbinds must be a list");
      }
      if (list.size() > MAX_VARBINDS) {
        throw invalid(where, "more than " + MAX_VARBINDS + " varbinds");
      }
      for (int j = 0; j < list.size(); j++) {
        varbinds.add(varbind(list.get(j), where + " varbinds[" + j + "]"));
      }
    }
    return new TrapDefinition(oid, name, mib, ref, severity, description, varbinds, group);
  }

  private static VarbindDefinition varbind(Object node, String where) {
    Map<?, ?> m = map(node, where);
    keys(m, VARBIND_KEYS, where);
    Oid oid = oid(m, where);
    String name = string(m, "name", where, true);
    if (name == null || !NAME.matcher(name).matches()) {
      throw invalid(where, "name must match " + NAME.pattern());
    }
    Object s = m.get("sensitive");
    if (s != null && !(s instanceof Boolean)) {
      throw invalid(where, "sensitive must be true or false");
    }
    return new VarbindDefinition(oid, name, Boolean.TRUE.equals(s));
  }

  private static Oid oid(Map<?, ?> m, String where) {
    Object v = m.get("oid");
    String text = v == null ? null : String.valueOf(v);
    if (text == null || !NUMERIC_OID.matcher(text).matches() || !Oid.isValid(text)) {
      throw invalid(where, "oid must be a numeric OID");
    }
    return Oid.parse(text);
  }

  private static @Nullable String string(Map<?, ?> m, String key, String where, boolean required) {
    Object v = m.get(key);
    if (v == null) {
      if (required) {
        throw invalid(where, "missing " + key);
      }
      return null;
    }
    if (!(v instanceof String s)) {
      throw invalid(where, key + " must be a string");
    }
    return s;
  }

  private static Map<?, ?> map(@Nullable Object node, String where) {
    if (!(node instanceof Map<?, ?> m)) {
      throw invalid(where, "must be a mapping");
    }
    return m;
  }

  private static void keys(Map<?, ?> m, Set<String> allowed, String where) {
    for (Object k : m.keySet()) {
      if (!(k instanceof String s) || !allowed.contains(s)) {
        throw invalid(where, "unknown key '" + safeKey(k) + "'");
      }
    }
  }

  private static String safeKey(@Nullable Object k) {
    String s = String.valueOf(k);
    return s.length() > 40 || !s.matches("[A-Za-z0-9_.-]*") ? "?" : s;
  }

  private static boolean hasSpace(String s) {
    for (int i = 0; i < s.length(); i++) {
      if (Character.isWhitespace(s.charAt(i))) {
        return true;
      }
    }
    return false;
  }

  /** {@code cisco.yaml} → {@code cisco}. */
  static String baseName(String fileName) {
    String n = fileName;
    int slash = Math.max(n.lastIndexOf('/'), n.lastIndexOf('\\'));
    if (slash >= 0) {
      n = n.substring(slash + 1);
    }
    String lower = n.toLowerCase(Locale.ROOT);
    if (lower.endsWith(".yaml")) {
      return n.substring(0, n.length() - 5);
    }
    if (lower.endsWith(".yml")) {
      return n.substring(0, n.length() - 4);
    }
    return n;
  }

  private static InvalidTrapFileException invalid(String where, String why) {
    return new InvalidTrapFileException(where + ": " + why);
  }

  private static Yaml yaml() {
    LoaderOptions options = new LoaderOptions();
    options.setAllowDuplicateKeys(false);
    options.setMaxAliasesForCollections(0);
    options.setAllowRecursiveKeys(false);
    options.setCodePointLimit(MAX_FILE_BYTES);
    return new Yaml(new SafeConstructor(options));
  }
}

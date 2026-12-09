/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.profile;

import io.argos.server.integrations.spi.snmp.Oid;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

/**
 * The vendor of a sysObjectID from its IANA private enterprise number (docs/24 section 4.2): the
 * table {@code ndm/vendors.yaml} (chosen numbers of the IANA registry, Korean vendors included).
 *
 * <pre>
 * vendors:
 *   - pen: 9
 *     key: cisco
 *     name: Cisco
 * </pre>
 */
public final class VendorTable {

  /** The enterprises arc {@code 1.3.6.1.4.1}. */
  public static final Oid ENTERPRISES = Oid.parse("1.3.6.1.4.1");

  private static final Pattern KEY = Pattern.compile("[a-z0-9-]{1,64}");

  /**
   * A vendor.
   *
   * @param pen the private enterprise number
   * @param key the vendor key (the {@code device_vendor} tag)
   * @param name the display name
   */
  public record Vendor(long pen, String key, String name) {}

  private final Map<Long, Vendor> byPen;
  private final List<String> errors;

  private VendorTable(Map<Long, Vendor> byPen, List<String> errors) {
    this.byPen = Collections.unmodifiableMap(byPen);
    this.errors = List.copyOf(errors);
  }

  /** An empty table. */
  public static VendorTable empty() {
    return new VendorTable(Map.of(), List.of());
  }

  /** Parses the table; invalid rows are skipped and reported in {@link #errors()}. */
  public static VendorTable parse(String text) {
    List<String> errors = new ArrayList<>();
    Map<Long, Vendor> out = new TreeMap<>();
    Object root;
    try {
      LoaderOptions options = new LoaderOptions();
      options.setAllowDuplicateKeys(false);
      options.setMaxAliasesForCollections(10);
      options.setCodePointLimit(1 << 20);
      root = new Yaml(new SafeConstructor(options)).load(text);
    } catch (YAMLException e) {
      return new VendorTable(Map.of(), List.of("vendors.yaml: not valid YAML"));
    }
    if (!(root instanceof Map<?, ?> m) || !(m.get("vendors") instanceof List<?> rows)) {
      return new VendorTable(Map.of(), List.of("vendors.yaml: expected a 'vendors' list"));
    }
    for (int i = 0; i < rows.size(); i++) {
      if (!(rows.get(i) instanceof Map<?, ?> row)
          || !(row.get("pen") instanceof Number pen)
          || !(row.get("key") instanceof String key)
          || !(row.get("name") instanceof String name)
          || !KEY.matcher(key).matches()
          || name.isBlank()
          || name.length() > 128
          || pen.longValue() < 0) {
        errors.add("vendors[" + i + "]: needs pen (number), key ([a-z0-9-]{1,64}) and name");
        continue;
      }
      if (out.putIfAbsent(pen.longValue(), new Vendor(pen.longValue(), key, name)) != null) {
        errors.add("vendors[" + i + "]: duplicate pen");
      }
    }
    return new VendorTable(out, errors);
  }

  /** The vendor of a sysObjectID under {@code 1.3.6.1.4.1.<pen>}. */
  public Optional<Vendor> vendorOf(@Nullable Oid sysObjectId) {
    if (sysObjectId == null
        || sysObjectId.size() <= ENTERPRISES.size()
        || !sysObjectId.startsWith(ENTERPRISES)) {
      return Optional.empty();
    }
    return Optional.ofNullable(byPen.get(sysObjectId.get(ENTERPRISES.size())));
  }

  /** Rows that were skipped. */
  public List<String> errors() {
    return errors;
  }

  /** Number of vendors. */
  public int size() {
    return byPen.size();
  }
}

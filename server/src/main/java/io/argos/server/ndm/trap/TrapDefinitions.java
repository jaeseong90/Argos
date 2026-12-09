/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.storage.postgres.ndm.NdmTrapOverrideRepository;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The trap definitions in effect and the administrators' overrides (docs/24 section 8.5): the
 * catalogue is read at start and again when a file of the operator's directory changes ({@link
 * #refresh()}, every minute); the overrides are read at start, after each change through the API
 * and every minute.
 */
public final class TrapDefinitions {

  /**
   * What applies to one notification OID.
   *
   * @param definition the definition, or null (stored as the numeric OID)
   * @param severity the severity in effect (override, definition, else info)
   * @param ignored whether it is ignored (not stored)
   */
  public record Resolved(
      @Nullable TrapDefinition definition, TrapSeverity severity, boolean ignored) {}

  private record Rule(@Nullable TrapSeverity severity, boolean ignored) {}

  private static final Logger LOG = LoggerFactory.getLogger(TrapDefinitions.class);

  private final @Nullable Path operatorDir;
  private final @Nullable NdmTrapOverrideRepository overrides;
  private volatile TrapCatalog catalog = TrapCatalog.empty();
  private volatile Map<Oid, Rule> rules = Map.of();
  private volatile long stamp = Long.MIN_VALUE;

  /**
   * @param operatorDir the operator's directory ({@code argos.ndm.trap-dir}), or null
   * @param overrides the override table, or null (none)
   */
  public TrapDefinitions(
      @Nullable Path operatorDir, @Nullable NdmTrapOverrideRepository overrides) {
    this.operatorDir = operatorDir;
    this.overrides = overrides;
  }

  /** Reads the catalogue when the operator's files changed and the overrides. */
  public void refresh() {
    long s = TrapCatalog.operatorStamp(operatorDir);
    if (s != stamp) {
      TrapCatalog c = TrapCatalog.load(operatorDir);
      catalog = c;
      stamp = s;
      for (String e : c.errors()) {
        LOG.warn("A trap definition was skipped: {}", e);
      }
      LOG.info(
          "SNMP trap definitions: {} in effect ({} from the trap directory)",
          c.size(),
          c.operatorDefinitions());
    }
    reloadOverrides();
  }

  /** Reads the overrides again (after a change). */
  public void reloadOverrides() {
    if (overrides == null) {
      return;
    }
    try {
      Map<Oid, Rule> m = new HashMap<>();
      for (NdmTrapOverrideRepository.TrapOverride o : overrides.list()) {
        if (Oid.isValid(o.trapOid())) {
          m.put(Oid.parse(o.trapOid()), new Rule(TrapSeverity.ofKey(o.severity()), o.ignored()));
        }
      }
      rules = Map.copyOf(m);
    } catch (RuntimeException e) {
      LOG.warn("Reading the SNMP trap overrides failed: {}", e.getClass().getSimpleName());
    }
  }

  /** What applies to {@code trapOid}. */
  public Resolved resolve(Oid trapOid) {
    TrapDefinition d = catalog.find(trapOid);
    Rule r = rules.get(trapOid);
    TrapSeverity s = TrapSeverity.INFO;
    if (r != null && r.severity() != null) {
      s = r.severity();
    } else if (d != null) {
      s = d.severity();
    }
    return new Resolved(d, s, r != null && r.ignored());
  }

  /** The catalogue in effect. */
  public TrapCatalog catalog() {
    return catalog;
  }

  /** The skipped files and definitions of the catalogue in effect. */
  public List<String> errors() {
    return catalog.errors();
  }

  /** Replaces the catalogue (tests). */
  void catalog(TrapCatalog c) {
    this.catalog = c;
    this.stamp = Long.MIN_VALUE + 1;
  }
}

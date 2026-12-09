/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.items;

import io.argos.server.ndm.device.NdmDevice.InterfaceRules;
import io.argos.server.ndm.metrics.InterfaceStatus;
import io.argos.server.ndm.metrics.LinkRules;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Interface selection and identity (docs/24 sections 5.3, 5.6): which interfaces are monitored and
 * the identity basis of each. Pure functions; the inventory item applies them.
 */
public final class InterfaceSelection {

  /** Monitored interfaces of one device by default. */
  public static final int DEFAULT_CAP = 1024;

  /** Monitored interfaces of one device at most. */
  public static final int HARD_CAP = 4096;

  private InterfaceSelection() {}

  /**
   * One interface as the inventory read it.
   *
   * @param ifIndex ifIndex
   * @param name ifName, or null
   * @param descr ifDescr, or null
   * @param alias ifAlias (raw, before the privacy mode), or null
   * @param type ifType, or 0
   * @param admin ifAdminStatus, or 0
   * @param oper ifOperStatus, or 0
   * @param everUp the stored ever-up flag
   * @param monitorOverride the operator's decision, or null
   * @param critical whether it is critical (override or automatic)
   */
  public record Candidate(
      long ifIndex,
      @Nullable String name,
      @Nullable String descr,
      @Nullable String alias,
      int type,
      int admin,
      int oper,
      boolean everUp,
      @Nullable Boolean monitorOverride,
      boolean critical) {}

  /**
   * The identity basis of every interface (docs/24 section 5.6): a unique non-empty ifName, else a
   * unique ifDescr, else {@code idx:<ifIndex>}. A basis stored earlier for the same ifIndex (and
   * still unique) is kept, so the entity survives a name change only when the operator wants it.
   *
   * @param previous ifIndex to the stored basis
   */
  public static Map<Long, String> bases(List<Candidate> all, Map<Long, String> previous) {
    Map<String, Integer> names = new HashMap<>();
    Map<String, Integer> descrs = new HashMap<>();
    for (Candidate c : all) {
      if (c.name() != null && !c.name().isBlank()) {
        names.merge(c.name(), 1, Integer::sum);
      }
      if (c.descr() != null && !c.descr().isBlank()) {
        descrs.merge(c.descr(), 1, Integer::sum);
      }
    }
    Map<Long, String> out = new HashMap<>();
    java.util.Set<String> used = new java.util.HashSet<>();
    for (Candidate c : all) {
      String basis;
      if (c.name() != null && !c.name().isBlank() && names.get(c.name()) == 1) {
        basis = "name:" + c.name();
      } else if (c.descr() != null && !c.descr().isBlank() && descrs.get(c.descr()) == 1) {
        basis = "descr:" + c.descr();
      } else {
        basis = "idx:" + c.ifIndex();
      }
      String old = previous.get(c.ifIndex());
      if (old != null && old.startsWith("idx:") && !basis.startsWith("idx:")) {
        // The interface was first seen without a unique name: it keeps its index identity.
        basis = old;
      }
      if (basis.length() > 300) {
        basis = "idx:" + c.ifIndex();
      }
      if (!used.add(basis)) {
        basis = "idx:" + c.ifIndex();
        used.add(basis);
      }
      out.put(c.ifIndex(), basis);
    }
    return out;
  }

  /**
   * Why an interface is not monitored, or null when it is (before the cap): default exclusions,
   * never up and administratively down, the operator's rules; an operator override decides first.
   */
  public static @Nullable String filterReason(Candidate c, InterfaceRules rules) {
    if (c.monitorOverride() != null) {
      return c.monitorOverride() ? null : "override";
    }
    String name = c.name() == null ? "" : c.name();
    if (c.type() == LinkRules.LOOPBACK_TYPE) {
      return "software_loopback";
    }
    String lower = name.toLowerCase(Locale.ROOT);
    if (lower.startsWith("null") || "lo".equals(lower)) {
      return "null_name";
    }
    if (!c.everUp()
        && c.admin() == InterfaceStatus.ADMIN_DOWN
        && c.oper() != InterfaceStatus.OPER_UP) {
      return "never_up_admin_down";
    }
    if (!rules.includeTypes().isEmpty() && !rules.includeTypes().contains(c.type())) {
      return "rule";
    }
    if (rules.excludeTypes().contains(c.type())) {
      return "rule";
    }
    String alias = c.alias() == null ? "" : c.alias();
    if (rules.includeName() != null && !find(rules.includeName(), name)) {
      return "rule";
    }
    if (rules.excludeName() != null && find(rules.excludeName(), name)) {
      return "rule";
    }
    if (rules.includeAlias() != null && !find(rules.includeAlias(), alias)) {
      return "rule";
    }
    if (rules.excludeAlias() != null && find(rules.excludeAlias(), alias)) {
      return "rule";
    }
    return null;
  }

  /**
   * The monitored interfaces after the cap: critical ones first, then by ifIndex (docs/24 section
   * 5.3).
   *
   * @return the ifIndexes over the cap
   */
  public static List<Long> overCap(List<Candidate> monitored, int cap) {
    List<Candidate> sorted = new ArrayList<>(monitored);
    sorted.sort(
        Comparator.comparing((Candidate c) -> !c.critical())
            .thenComparing(c -> c.monitorOverride() == null)
            .thenComparingLong(Candidate::ifIndex));
    List<Long> out = new ArrayList<>();
    for (int i = Math.min(cap, HARD_CAP); i < sorted.size(); i++) {
      out.add(sorted.get(i).ifIndex());
    }
    return out;
  }

  /**
   * Whether the counters are read per row with GET (docs/24 section 5.3): fewer than a quarter of
   * the interfaces are monitored and at most 100.
   */
  public static boolean perIndexReads(int monitored, int total) {
    return monitored <= 100 && monitored * 4 < total;
  }

  private static boolean find(String regex, String input) {
    try {
      String in = input.length() > 1024 ? input.substring(0, 1024) : input;
      return Pattern.compile(regex).matcher(in).find();
    } catch (RuntimeException e) {
      return false;
    }
  }
}

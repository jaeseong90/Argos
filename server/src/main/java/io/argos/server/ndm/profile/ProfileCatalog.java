/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.profile;

import io.argos.server.integrations.spi.snmp.Oid;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * The loaded profiles (docs/24 sections 4.2, 4.5): built-in and user files parsed, inheritance
 * resolved, and the selection rules. Immutable; a reload builds a new catalog. A file with an error
 * is left out (with its errors); the rest apply.
 */
public final class ProfileCatalog {

  /** Profile files at most (built-in and user together). */
  public static final int MAX_FILES = 500;

  /** Depth of {@code extends} at most (parents of parents ...). */
  public static final int MAX_DEPTH = 4;

  /** The fall-back profile name (docs/24 section 4.2 rule 6). */
  public static final String GENERIC = "generic";

  /**
   * One profile file's text.
   *
   * @param origin built-in or user
   * @param file the file name relative to its root
   * @param text the content
   */
  public record Input(ProfileDefinition.Origin origin, String file, String text) {}

  /**
   * A file or profile that could not be used.
   *
   * @param origin built-in or user
   * @param file the file
   * @param profile the profile name when known, else null
   * @param errors what is wrong
   */
  public record Problem(
      ProfileDefinition.Origin origin, String file, @Nullable String profile, List<String> errors) {

    /** Copies the list. */
    public Problem {
      errors = List.copyOf(errors);
    }
  }

  /**
   * A usable profile.
   *
   * @param profile the resolved profile
   * @param overridesBuiltin a user profile that replaces a built-in of the same name
   */
  public record Entry(ResolvedProfile profile, boolean overridesBuiltin) {}

  /**
   * The outcome of selection for one device.
   *
   * @param profile the profile
   * @param reason {@code pinned}, {@code sys_object_id} or {@code generic}
   * @param warning a warning (a tie between user profiles), or null
   */
  public record Selection(ResolvedProfile profile, String reason, @Nullable String warning) {}

  private final Map<String, Entry> entries;
  private final List<Problem> problems;
  private final List<String> builtinConflicts;
  private final ResolvedProfile generic;

  private ProfileCatalog(
      Map<String, Entry> entries, List<Problem> problems, List<String> builtinConflicts) {
    this.entries = Collections.unmodifiableMap(entries);
    this.problems = List.copyOf(problems);
    this.builtinConflicts = List.copyOf(builtinConflicts);
    Entry g = entries.get(GENERIC);
    this.generic =
        g != null
            ? g.profile()
            : new ResolvedProfile(
                new ProfileDefinition(
                    GENERIC,
                    1,
                    "Built-in fall-back without metrics",
                    ProfileDefinition.Origin.BUILTIN,
                    "",
                    List.of(),
                    List.of(),
                    List.of(),
                    null,
                    null,
                    Map.of(),
                    List.of()),
                List.of(GENERIC),
                null,
                null,
                Map.of(),
                List.of());
  }

  /** An empty catalog (only the synthetic {@code generic}). */
  public static ProfileCatalog empty() {
    return new ProfileCatalog(Map.of(), List.of(), List.of());
  }

  /** Parses, validates and resolves {@code inputs}. */
  public static ProfileCatalog build(List<Input> inputs) {
    return build(inputs, List.of());
  }

  /** As {@link #build(List)}, with problems found before parsing (files too large to read). */
  public static ProfileCatalog build(List<Input> inputs, List<Problem> earlier) {
    List<Problem> problems = new ArrayList<>(earlier);
    Map<String, ProfileDefinition> builtins = new TreeMap<>();
    Map<String, ProfileDefinition> users = new TreeMap<>();
    int count = 0;
    for (Input in : inputs) {
      if (++count > MAX_FILES) {
        problems.add(
            new Problem(
                in.origin(), in.file(), null, List.of("file: more than 500 profile files")));
        continue;
      }
      ProfileParser.Result r = ProfileParser.parse(in.file(), in.text(), in.origin());
      ProfileDefinition d = r.definition();
      if (d == null) {
        problems.add(new Problem(in.origin(), in.file(), null, r.errors()));
        continue;
      }
      Map<String, ProfileDefinition> target =
          in.origin() == ProfileDefinition.Origin.BUILTIN ? builtins : users;
      ProfileDefinition previous = target.putIfAbsent(d.name(), d);
      if (previous != null) {
        problems.add(
            new Problem(
                in.origin(),
                in.file(),
                d.name(),
                List.of("profile: the name is already used by " + previous.file())));
      }
    }
    Map<String, ProfileDefinition> effective = new TreeMap<>(builtins);
    effective.putAll(users);
    Map<String, ResolvedProfile> resolved = new TreeMap<>();
    Map<String, List<String>> failed = new TreeMap<>();
    Map<String, Integer> depths = new HashMap<>();
    for (String name : effective.keySet()) {
      resolve(name, effective, resolved, failed, new ArrayList<>(), depths);
    }
    Map<String, Entry> entries = new LinkedHashMap<>();
    for (Map.Entry<String, ResolvedProfile> e : resolved.entrySet()) {
      ProfileDefinition d = e.getValue().definition();
      boolean overrides =
          d.origin() == ProfileDefinition.Origin.USER && builtins.containsKey(e.getKey());
      entries.put(e.getKey(), new Entry(e.getValue(), overrides));
    }
    for (Map.Entry<String, List<String>> e : failed.entrySet()) {
      ProfileDefinition d = effective.get(e.getKey());
      problems.add(new Problem(d.origin(), d.file(), d.name(), e.getValue()));
    }
    return new ProfileCatalog(entries, problems, conflicts(entries));
  }

  private static @Nullable ResolvedProfile resolve(
      String name,
      Map<String, ProfileDefinition> defs,
      Map<String, ResolvedProfile> done,
      Map<String, List<String>> failed,
      List<String> stack,
      Map<String, Integer> depths) {
    ResolvedProfile r = done.get(name);
    if (r != null) {
      return r;
    }
    if (failed.containsKey(name)) {
      return null;
    }
    ProfileDefinition d = defs.get(name);
    if (d == null) {
      return null;
    }
    if (stack.contains(name)) {
      failed.put(name, List.of("extends: cycle through " + String.join(" -> ", stack)));
      return null;
    }
    if (stack.size() > MAX_DEPTH) {
      failed.put(name, List.of("extends: deeper than " + MAX_DEPTH));
      return null;
    }
    stack.add(name);
    List<String> chain = new ArrayList<>();
    chain.add(name);
    String vendor = null;
    io.argos.server.integrations.spi.snmp.NdmTags.DeviceType type = null;
    Map<String, MetadataDef> metadata = new LinkedHashMap<>();
    LinkedHashMap<String, MetricDef> metrics = new LinkedHashMap<>();
    List<String> errors = new ArrayList<>();
    for (String parent : d.extendsNames()) {
      if (!defs.containsKey(parent)) {
        errors.add("extends: unknown profile " + parent);
        continue;
      }
      ResolvedProfile p = resolve(parent, defs, done, failed, stack, depths);
      if (p == null) {
        errors.add("extends: profile " + parent + " is not usable");
        continue;
      }
      for (String c : p.chain()) {
        if (!chain.contains(c)) {
          chain.add(c);
        }
      }
      if (p.vendor() != null) {
        vendor = p.vendor();
      }
      if (p.type() != null) {
        type = p.type();
      }
      metadata.putAll(p.metadata());
      for (MetricDef m : p.metrics()) {
        metrics.put(m.overrideKey(), m);
      }
    }
    stack.remove(stack.size() - 1);
    if (!errors.isEmpty()) {
      failed.put(name, errors);
      return null;
    }
    if (d.vendor() != null) {
      vendor = d.vendor();
    }
    if (d.type() != null) {
      type = d.type();
    }
    metadata.putAll(d.metadata());
    for (MetricDef m : d.metrics()) {
      metrics.put(m.overrideKey(), m);
    }
    if (metrics.size() > ProfileParser.MAX_METRICS) {
      failed.put(name, List.of("metrics: more than 500 definitions with inheritance"));
      return null;
    }
    ResolvedProfile out =
        new ResolvedProfile(d, chain, vendor, type, metadata, new ArrayList<>(metrics.values()));
    // Depth = the longest chain of parents (PROFILES B1: the number of ancestors is not a depth).
    int depth = 0;
    for (String parent : d.extendsNames()) {
      depth = Math.max(depth, depths.getOrDefault(parent, 0) + 1);
    }
    if (depth > MAX_DEPTH) {
      failed.put(name, List.of("extends: deeper than " + MAX_DEPTH));
      return null;
    }
    depths.put(name, depth);
    done.put(name, out);
    return out;
  }

  /** Pairs of built-in profiles that rank equally for some pattern (rule 5: a build failure). */
  @SuppressWarnings("ReferenceEquality") // skips comparing a profile with itself
  private static List<String> conflicts(Map<String, Entry> entries) {
    List<String> out = new ArrayList<>();
    List<ResolvedProfile> builtins = new ArrayList<>();
    for (Entry e : entries.values()) {
      if (e.profile().definition().origin() == ProfileDefinition.Origin.BUILTIN
          && e.profile().definition().matchable()) {
        builtins.add(e.profile());
      }
    }
    Set<String> seen = new HashSet<>();
    for (ResolvedProfile a : builtins) {
      for (OidPattern pa : a.definition().sysObjectIds()) {
        for (ResolvedProfile b : builtins) {
          if (a == b) {
            continue;
          }
          for (OidPattern pb : b.definition().sysObjectIds()) {
            boolean sameDescr =
                a.definition().sysDescrContains().isEmpty()
                    == b.definition().sysDescrContains().isEmpty();
            if (pa.equals(pb) && sameDescr) {
              String key =
                  a.name().compareTo(b.name()) < 0
                      ? a.name() + "|" + b.name() + "|" + pa
                      : b.name() + "|" + a.name() + "|" + pa;
              if (seen.add(key)) {
                out.add(key);
              }
            }
          }
        }
      }
    }
    return out;
  }

  /**
   * Selects the profile of a device (docs/24 section 4.2).
   *
   * @param pinned the operator's pinned profile, or null
   * @param sysObjectId the device's sysObjectID, or null before the first inventory
   * @param sysDescr the device's sysDescr, or null
   */
  public Selection select(
      @Nullable String pinned, @Nullable Oid sysObjectId, @Nullable String sysDescr) {
    if (pinned != null) {
      Entry e = entries.get(pinned);
      if (e != null) {
        return new Selection(e.profile(), "pinned", null);
      }
    }
    if (sysObjectId == null) {
      return new Selection(generic, "generic", null);
    }
    String descr = sysDescr == null ? "" : sysDescr.toLowerCase(Locale.ROOT);
    List<Candidate> candidates = new ArrayList<>();
    for (Entry e : entries.values()) {
      ProfileDefinition d = e.profile().definition();
      int best = -1;
      for (OidPattern p : d.sysObjectIds()) {
        if (p.matches(sysObjectId)) {
          best = Math.max(best, p.rank());
        }
      }
      if (best < 0) {
        continue;
      }
      boolean descrRule = !d.sysDescrContains().isEmpty();
      if (descrRule && d.sysDescrContains().stream().noneMatch(descr::contains)) {
        continue;
      }
      candidates.add(
          new Candidate(e.profile(), best, descrRule, d.origin() == ProfileDefinition.Origin.USER));
    }
    if (candidates.isEmpty()) {
      return new Selection(generic, "generic", null);
    }
    Comparator<Candidate> order =
        Comparator.comparingInt(Candidate::rank)
            .thenComparing(Candidate::descr)
            .thenComparing(Candidate::user)
            .reversed()
            .thenComparing(c -> c.profile().name());
    candidates.sort(order);
    Candidate first = candidates.get(0);
    String warning = null;
    if (candidates.size() > 1) {
      Candidate second = candidates.get(1);
      if (second.rank() == first.rank()
          && second.descr() == first.descr()
          && second.user() == first.user()) {
        warning =
            "profiles "
                + first.profile().name()
                + " and "
                + second.profile().name()
                + " match equally; using "
                + first.profile().name();
      }
    }
    return new Selection(first.profile(), "sys_object_id", warning);
  }

  private record Candidate(ResolvedProfile profile, int rank, boolean descr, boolean user) {}

  /** A profile by name. */
  public Optional<ResolvedProfile> get(String name) {
    Entry e = entries.get(Objects.requireNonNull(name));
    return e == null ? Optional.empty() : Optional.of(e.profile());
  }

  /** The usable profiles in name order. */
  public List<Entry> entries() {
    return new ArrayList<>(entries.values());
  }

  /** Files and profiles that could not be used. */
  public List<Problem> problems() {
    return problems;
  }

  /**
   * Built-in profiles that rank equally for the same pattern ({@code a|b|pattern}); the build test
   * (T-SV-350) requires none.
   */
  public List<String> builtinConflicts() {
    return builtinConflicts;
  }

  /** The fall-back profile. */
  public ResolvedProfile generic() {
    return generic;
  }
}

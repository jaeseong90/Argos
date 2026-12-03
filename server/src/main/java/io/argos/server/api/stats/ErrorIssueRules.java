/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.stats;

import java.time.Instant;
import java.util.Collection;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * The status rules of error issues (15 §9.7, ADR-0010 C-266), without storage: what a stored status
 * means on read, and which statuses a list filter selects.
 *
 * <p>Regression: a group stored as {@code resolved} is <b>regressed</b> when it occurred again
 * after the status was set ({@code last_seen > changed_at}); when the status names {@code
 * resolved_in_version}, only an occurrence in that version or a later one counts ({@link
 * VersionOrder}). An occurrence whose version cannot be ordered against it (no version reported, or
 * no order determinable) counts as well: the rule falls back to time only, so a fix that did not
 * hold is never hidden. A regressed group is open again on read; the stored status and its history
 * stay as they are until a user sets a new status (the server never writes on read). {@code
 * ignored} stays ignored whatever happens.
 */
public final class ErrorIssueRules {

  /** The stored and effective statuses. */
  public enum Status {
    /** Open (also every group without a stored status, and a regressed group on read). */
    OPEN,
    /** Resolved by a user (optionally in a version). */
    RESOLVED,
    /** Ignored by a user: hidden from the list unless asked for. */
    IGNORED;

    /** The API value. */
    public String api() {
      return name().toLowerCase(Locale.ROOT);
    }

    /** The status of an API or stored value, or null for anything else. */
    public static @Nullable Status of(@Nullable String value) {
      if (value == null) {
        return null;
      }
      return switch (value) {
        case "open" -> OPEN;
        case "resolved" -> RESOLVED;
        case "ignored" -> IGNORED;
        default -> null;
      };
    }
  }

  /** Values of the list filter {@code status} (comma-separated, 14 §4.8). */
  public enum Filter {
    /** Open groups, regressed ones included. */
    OPEN,
    /** Regressed groups only. */
    REGRESSED,
    /** Resolved groups that did not regress. */
    RESOLVED,
    /** Ignored groups. */
    IGNORED;

    /** The filter of an API value, or null. */
    public static @Nullable Filter of(String value) {
      return switch (value) {
        case "open" -> OPEN;
        case "regressed" -> REGRESSED;
        case "resolved" -> RESOLVED;
        case "ignored" -> IGNORED;
        default -> null;
      };
    }
  }

  /** The default list filter: every group except the ignored ones. */
  public static final Set<Filter> DEFAULT_FILTER = Set.of(Filter.OPEN, Filter.RESOLVED);

  /** Every status. */
  public static final Set<Filter> ALL = Set.of(Filter.values());

  /**
   * A group's status on read.
   *
   * @param status the effective status ({@link Status#OPEN} for a regressed group)
   * @param regressed whether a resolved group occurred again (see the class comment)
   */
  public record Effective(Status status, boolean regressed) {

    /** A group without a stored status. */
    public static final Effective OPEN = new Effective(Status.OPEN, false);

    /** Whether the list filter selects this status. */
    public boolean selectedBy(Set<Filter> filter) {
      return switch (status) {
        case OPEN ->
            filter.contains(Filter.OPEN) || (regressed && filter.contains(Filter.REGRESSED));
        case RESOLVED -> filter.contains(Filter.RESOLVED);
        case IGNORED -> filter.contains(Filter.IGNORED);
      };
    }
  }

  private ErrorIssueRules() {}

  /**
   * The effective status of a stored one.
   *
   * @param stored the stored status
   * @param resolvedInVersion the version of a {@code resolved} status, or null
   * @param changedAt when the status was set
   * @param lastSeen the group's last occurrence, or null (deleted by the clean-up)
   * @param versionsSince the versions the group occurred in after {@code changedAt} (null when they
   *     were not looked up: only needed with {@code resolvedInVersion}); {@code null} entries or
   *     blank strings are occurrences without a reported version
   * @param firstSeen first time each version was seen by the application
   */
  public static Effective evaluate(
      Status stored,
      @Nullable String resolvedInVersion,
      Instant changedAt,
      @Nullable Instant lastSeen,
      @Nullable Collection<@Nullable String> versionsSince,
      Map<String, Instant> firstSeen) {
    if (stored != Status.RESOLVED) {
      return new Effective(stored, false);
    }
    if (lastSeen == null || !lastSeen.isAfter(changedAt)) {
      return new Effective(Status.RESOLVED, false);
    }
    if (resolvedInVersion == null || resolvedInVersion.isBlank()) {
      return new Effective(Status.OPEN, true);
    }
    if (versionsSince == null || versionsSince.isEmpty()) {
      // last_seen moved past changed_at but ClickHouse has no row after it (yet, or its rollup
      // expired): the occurrence's version is unknown, so time decides.
      return new Effective(Status.OPEN, true);
    }
    for (String version : versionsSince) {
      if (countsAsRegression(version, resolvedInVersion, firstSeen)) {
        return new Effective(Status.OPEN, true);
      }
    }
    return new Effective(Status.RESOLVED, false);
  }

  /**
   * Whether an occurrence in {@code version} after the status change is a regression of a group
   * resolved in {@code resolvedInVersion}: the same or a later version, or no order determinable.
   */
  static boolean countsAsRegression(
      @Nullable String version, String resolvedInVersion, Map<String, Instant> firstSeen) {
    if (version == null || version.isBlank()) {
      return true;
    }
    OptionalInt order = VersionOrder.compare(version, resolvedInVersion, firstSeen);
    return order.isEmpty() || order.getAsInt() >= 0;
  }

  /**
   * The list filter of the {@code status} parameter: comma-separated {@code open}, {@code
   * regressed}, {@code resolved}, {@code ignored} or {@code all}; absent or blank is {@link
   * #DEFAULT_FILTER}.
   *
   * @return the filter, or null for an invalid value
   */
  public static @Nullable Set<Filter> parseFilter(@Nullable String value) {
    if (value == null || value.isBlank()) {
      return DEFAULT_FILTER;
    }
    EnumSet<Filter> out = EnumSet.noneOf(Filter.class);
    for (String part : value.split(",", -1)) {
      String p = part.strip();
      if (p.equals("all")) {
        out.addAll(ALL);
        continue;
      }
      Filter f = Filter.of(p);
      if (f == null) {
        return null;
      }
      out.add(f);
    }
    return Set.copyOf(out);
  }
}

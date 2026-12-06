/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.incident;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.auth.VisibleApps;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * The fixed rules of incidents (ADR-0010 C-285 (8)): severities and statuses with their
 * transitions, the limits, the visibility rule and the time windows of the timeline and of "what
 * changed". Pure functions, no state.
 */
public final class IncidentRules {

  /** Incidents that are not resolved at most (declarations and reopenings beyond are refused). */
  public static final int MAX_OPEN = 100;

  /** Linked applications of an incident at most. */
  public static final int MAX_APPS = 20;

  /** Channels picked at the declaration at most. */
  public static final int MAX_CHANNELS = 10;

  /** Linked alerts of an incident at most. */
  public static final int MAX_ALERTS = 500;

  /** Notes of an incident at most. */
  public static final int MAX_NOTES = 1_000;

  /** Automatic timeline rows of an incident at most (later ones are not written). */
  public static final int MAX_AUTO_ROWS = 2_000;

  /** Characters of a title. */
  public static final int MAX_TITLE = 200;

  /** Characters of the impact description. */
  public static final int MAX_IMPACT = 2_000;

  /** Characters of the summary, the root cause and the postmortem each. */
  public static final int MAX_LONG_TEXT = 20_000;

  /** Characters of a note. */
  public static final int MAX_NOTE = 4_000;

  /** A resolved incident may be reopened this long after its resolution. */
  public static final Duration REOPEN_WINDOW = Duration.ofDays(7);

  /** A note may be dated this long before the incident's start at most. */
  public static final Duration NOTE_BACKDATE = Duration.ofHours(24);

  /** An incident may start this long before its declaration at most. */
  public static final Duration START_BACKDATE = Duration.ofDays(30);

  /** Clock skew tolerated for times "now" (a start or a note a little in the future). */
  public static final Duration FUTURE_SKEW = Duration.ofMinutes(1);

  /** The timeline starts this long before the incident's start. */
  public static final Duration TIMELINE_BEFORE = Duration.ofMinutes(30);

  /** The timeline ends this long after the resolution (or now). */
  public static final Duration TIMELINE_AFTER = Duration.ofMinutes(10);

  /** "What changed" covers this long before the incident's start. */
  public static final Duration CHANGES_BEFORE = Duration.ofMinutes(60);

  private IncidentRules() {}

  /** The four fixed severities. */
  public enum Severity {
    /** Total outage. */
    SEV1("total_outage"),
    /** A major function is down. */
    SEV2("major_function_down"),
    /** Partial degradation. */
    SEV3("partial_degradation"),
    /** Minor. */
    SEV4("minor");

    private final String meaning;

    Severity(String meaning) {
      this.meaning = meaning;
    }

    /** The meaning key ({@code total_outage}, ...). */
    public String meaning() {
      return meaning;
    }

    /** The English meaning for messages ("total outage", ...). */
    public String meaningText() {
      return meaning.replace('_', ' ');
    }

    /** Whether teams with the minimum severity {@code critical} receive it (SEV1, SEV2). */
    public boolean critical() {
      return this == SEV1 || this == SEV2;
    }

    /**
     * The severity of an incident declared from an alert: critical is SEV2, warn (and anything
     * else) is SEV3.
     */
    public static Severity ofAlert(@Nullable String alertSeverity) {
      return "critical".equals(alertSeverity) ? SEV2 : SEV3;
    }

    /**
     * Parses a severity.
     *
     * @throws ApiException 400 {@code invalid_request} ({@code <field>: unsupported_value})
     */
    public static Severity parse(String field, @Nullable String value) {
      if (value != null) {
        try {
          return valueOf(value.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
          // below
        }
      }
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The severity is SEV1, SEV2, SEV3 or SEV4")
          .detail(field, "unsupported_value");
    }
  }

  /** The statuses: active, stable (mitigated, cause under investigation), resolved. */
  public enum Status {
    /** The outage is ongoing. */
    ACTIVE,
    /** Mitigated; the cause is being investigated. */
    STABLE,
    /** Over. */
    RESOLVED;

    /** The API and stored value. */
    public String wire() {
      return name().toLowerCase(Locale.ROOT);
    }

    /** The status of a stored or API value. */
    public static Status of(String value) {
      return valueOf(value.strip().toUpperCase(Locale.ROOT));
    }

    /**
     * Parses a status.
     *
     * @throws ApiException 400 {@code invalid_request} ({@code <field>: unsupported_value})
     */
    public static Status parse(String field, @Nullable String value) {
      if (value != null) {
        try {
          return of(value);
        } catch (IllegalArgumentException e) {
          // below
        }
      }
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The status is active, stable or resolved")
          .detail(field, "unsupported_value");
    }
  }

  /** The outcome of a status change check. */
  public enum Transition {
    /** Allowed. */
    ALLOWED,
    /** The incident already has that status (nothing to do). */
    SAME,
    /** Not a transition of the model (resolved to stable). */
    NOT_ALLOWED,
    /** A reopening more than {@link #REOPEN_WINDOW} after the resolution. */
    REOPEN_WINDOW_PASSED
  }

  /**
   * Whether an incident may go from {@code from} to {@code to}: active and stable go to each other
   * and to resolved; resolved goes back to active (a reopening) within {@link #REOPEN_WINDOW} of
   * {@code resolvedAt}; resolved never goes to stable.
   */
  public static Transition transition(
      Status from, Status to, @Nullable Instant resolvedAt, Instant now) {
    if (from == to) {
      return Transition.SAME;
    }
    if (from != Status.RESOLVED) {
      return Transition.ALLOWED;
    }
    if (to != Status.ACTIVE) {
      return Transition.NOT_ALLOWED;
    }
    if (resolvedAt == null || resolvedAt.plus(REOPEN_WINDOW).isBefore(now)) {
      return Transition.REOPEN_WINDOW_PASSED;
    }
    return Transition.ALLOWED;
  }

  /**
   * Whether a user with visibility {@code visible} sees an incident linking {@code appIds}: at
   * least one of them, and for an incident without an application every application.
   */
  public static boolean visible(VisibleApps visible, Collection<Integer> appIds) {
    if (visible == null) {
      return false;
    }
    if (appIds.isEmpty()) {
      return visible.all();
    }
    for (Integer app : appIds) {
      if (app != null && visible.contains(app)) {
        return true;
      }
    }
    return false;
  }

  /**
   * A time window.
   *
   * @param from the first instant (inclusive)
   * @param to the end (exclusive)
   */
  public record Window(Instant from, Instant to) {}

  /**
   * The timeline window: from {@link #TIMELINE_BEFORE} before the start to {@link #TIMELINE_AFTER}
   * after the resolution, or after now while the incident is not resolved.
   */
  public static Window timelineWindow(
      Instant startedAt, @Nullable Instant resolvedAt, Instant now) {
    Instant end = resolvedAt != null ? resolvedAt : now;
    if (end.isBefore(startedAt)) {
      end = startedAt;
    }
    return new Window(startedAt.minus(TIMELINE_BEFORE), end.plus(TIMELINE_AFTER));
  }

  /** The "what changed" window: the {@link #CHANGES_BEFORE} before the start. */
  public static Window changesWindow(Instant startedAt) {
    return new Window(startedAt.minus(CHANGES_BEFORE), startedAt);
  }

  /**
   * A required single-line title of 1 to {@value #MAX_TITLE} characters, stripped.
   *
   * @throws ApiException 400 {@code invalid_request} ({@code title: required}, {@code too_long},
   *     {@code invalid_characters})
   */
  public static String title(@Nullable String value) {
    String v = value == null ? "" : value.strip();
    if (v.isEmpty()) {
      throw invalid("title", "required");
    }
    if (v.codePointCount(0, v.length()) > MAX_TITLE) {
      throw invalid("title", "too_long");
    }
    if (v.chars().anyMatch(Character::isISOControl)) {
      throw invalid("title", "invalid_characters");
    }
    return v;
  }

  /**
   * An optional multi-line text of at most {@code max} characters (newlines and tabs kept, other
   * control characters refused, trailing blanks stripped); null stays null, blank becomes empty
   * (cleared).
   *
   * @throws ApiException 400 {@code invalid_request} ({@code <field>: too_long}, {@code
   *     invalid_characters})
   */
  public static @Nullable String text(String field, @Nullable String value, int max) {
    if (value == null) {
      return null;
    }
    String v = value.stripTrailing();
    if (v.isBlank()) {
      return "";
    }
    if (v.codePointCount(0, v.length()) > max) {
      throw invalid(field, "too_long");
    }
    for (int i = 0; i < v.length(); i++) {
      char c = v.charAt(i);
      if (Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t') {
        throw invalid(field, "invalid_characters");
      }
    }
    return v;
  }

  /**
   * A required note of 1 to {@value #MAX_NOTE} characters.
   *
   * @throws ApiException 400 {@code invalid_request} ({@code text: required}, ...)
   */
  public static String note(@Nullable String value) {
    String v = text("text", value, MAX_NOTE);
    if (v == null || v.isEmpty()) {
      throw invalid("text", "required");
    }
    return v;
  }

  /**
   * The start of a new or changed incident: not after now (beyond {@link #FUTURE_SKEW}) and at most
   * {@link #START_BACKDATE} before now.
   *
   * @throws ApiException 400 {@code invalid_request} ({@code started_at: in_future}, {@code
   *     too_old})
   */
  public static Instant startedAt(Instant value, Instant now) {
    if (value.isAfter(now.plus(FUTURE_SKEW))) {
      throw invalid("started_at", "in_future");
    }
    if (value.isBefore(now.minus(START_BACKDATE))) {
      throw invalid("started_at", "too_old");
    }
    return value;
  }

  /**
   * The time of a note: not after now (beyond {@link #FUTURE_SKEW}) and at most {@link
   * #NOTE_BACKDATE} before the incident's start.
   *
   * @throws ApiException 400 {@code invalid_request} ({@code ts: in_future}, {@code too_old})
   */
  public static Instant noteTime(Instant value, Instant startedAt, Instant now) {
    if (value.isAfter(now.plus(FUTURE_SKEW))) {
      throw invalid("ts", "in_future");
    }
    if (value.isBefore(startedAt.minus(NOTE_BACKDATE))) {
      throw invalid("ts", "too_old");
    }
    return value;
  }

  /** The {@code INC-<n>} name of an incident number. */
  public static String name(long number) {
    return "INC-" + number;
  }

  private static ApiException invalid(String field, String reason) {
    return new ApiException(ErrorCode.INVALID_REQUEST, "The incident is invalid")
        .detail(field, reason);
  }
}

/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.stats;

import io.argos.server.api.dashboard.TimeQueries;
import io.argos.server.api.dashboard.Values;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.query.UntrustedStrings;
import io.argos.server.api.stats.ErrorIssueRules.Effective;
import io.argos.server.api.stats.ErrorIssueRules.Filter;
import io.argos.server.api.stats.ErrorIssueRules.Status;
import io.argos.server.storage.postgres.errorissue.ErrorIssueRepository;
import io.argos.server.storage.postgres.errorissue.ErrorIssueRepository.Change;
import io.argos.server.storage.postgres.errorissue.ErrorIssueRepository.HistoryRow;
import io.argos.server.storage.postgres.errorissue.ErrorIssueRepository.StatusRow;
import io.argos.server.storage.query.DictionaryNames;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryRow;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Error issue status and regression (15 §9.7, ADR-0010 C-266): the status users give error groups
 * (PG {@code error_issue_status}, changes in {@code error_issue_history}) and what it means on read
 * ({@link ErrorIssueRules}). The regression is computed on every read and never written: the facts
 * are {@code error_groups.last_seen} (PostgreSQL) and, for a status with a resolved version, the
 * versions of the occurrences after the change ({@code error_stat_1m}, one ClickHouse statement for
 * every such group of the application that occurred again).
 *
 * <p>An application's statuses are read up to {@value #MAX_STATUS_ROWS} rows, latest change first:
 * statuses are set by people one group at a time, so the bound is far above real use; rows beyond
 * it would read as open.
 */
@Service
public class ErrorIssueService {

  /** Most stored statuses of an application read for one list. */
  static final int MAX_STATUS_ROWS = 10_000;

  /** Status changes shown in the group detail. */
  static final int HISTORY_SHOWN = 50;

  /** Longest note in characters (14 §4.8). */
  static final int NOTE_MAX_CHARS = 500;

  /** Longest resolved version in characters (the agent's version limit, 10 §15). */
  static final int VERSION_MAX_CHARS = 128;

  private final ErrorIssueRepository repository;
  private final StatsSupport support;
  private final TimeQueries queries;
  private final Clock clock;

  @Autowired
  public ErrorIssueService(ErrorIssueRepository repository, StatsSupport support) {
    this(repository, support, Clock.systemUTC());
  }

  ErrorIssueService(ErrorIssueRepository repository, StatsSupport support, Clock clock) {
    this.repository = repository;
    this.support = support;
    this.queries = support.queries();
    this.clock = clock;
  }

  /**
   * A stored status with its meaning on read.
   *
   * @param row the stored status
   * @param effective the status on read
   */
  public record Entry(StatusRow row, Effective effective) {

    /** The API view of the stored status. */
    public StatsViews.ErrorIssue view() {
      return new StatsViews.ErrorIssue(
          row.status(),
          text(row.resolvedInVersion()),
          text(row.note()),
          text(row.changedByName()),
          row.changedAt());
    }
  }

  /**
   * The statuses of one application on read.
   *
   * @param entries group to its stored status and meaning
   */
  public record Index(Map<Long, Entry> entries) {

    /** No stored status. */
    static final Index EMPTY = new Index(Map.of());

    /** The entry of a group, or null when it never had a status. */
    public @Nullable Entry entry(long groupId) {
      return entries.get(groupId);
    }

    /** The status on read of a group. */
    public Effective effective(long groupId) {
      Entry e = entries.get(groupId);
      return e == null ? Effective.OPEN : e.effective();
    }

    /**
     * How a filter narrows the list: the groups to keep only (when it does not select open groups:
     * every listed group then has a stored status) or the groups to leave out (when it does).
     */
    public Selection select(Set<Filter> filter) {
      List<Long> out = new ArrayList<>();
      if (filter.contains(Filter.OPEN)) {
        for (Map.Entry<Long, Entry> e : entries.entrySet()) {
          if (!e.getValue().effective().selectedBy(filter)) {
            out.add(e.getKey());
          }
        }
        return new Selection(false, out);
      }
      for (Map.Entry<Long, Entry> e : entries.entrySet()) {
        if (e.getValue().effective().selectedBy(filter)) {
          out.add(e.getKey());
        }
      }
      return new Selection(true, out);
    }
  }

  /**
   * A list narrowing.
   *
   * @param only true: keep only {@code groups}; false: leave out {@code groups}
   * @param groups the groups
   */
  public record Selection(boolean only, List<Long> groups) {

    /** Whether the narrowing changes nothing. */
    public boolean none() {
      return !only && groups.isEmpty();
    }
  }

  /** The statuses of an application on read (one PostgreSQL statement, ClickHouse when needed). */
  public Index index(int appId) {
    List<StatusRow> rows = repository.statuses(appId, MAX_STATUS_ROWS);
    if (rows.isEmpty()) {
      return Index.EMPTY;
    }
    return new Index(evaluate(appId, rows));
  }

  /** The stored status of one group on read, or null when it never had one. */
  public @Nullable Entry entry(int appId, long groupId) {
    StatusRow row = repository.status(appId, groupId);
    if (row == null) {
      return null;
    }
    return evaluate(appId, List.of(row)).get(groupId);
  }

  /** The status changes of a group, newest first, at most {@value #HISTORY_SHOWN}. */
  public List<StatsViews.ErrorIssueChange> history(int appId, long groupId) {
    List<StatsViews.ErrorIssueChange> out = new ArrayList<>();
    for (HistoryRow h : repository.history(appId, groupId, HISTORY_SHOWN)) {
      out.add(
          new StatsViews.ErrorIssueChange(
              h.status(),
              text(h.resolvedInVersion()),
              text(h.note()),
              text(h.changedByName()),
              h.changedAt()));
    }
    return out;
  }

  /**
   * Sets the status of a known group (operator or administrator, 16 §7.10).
   *
   * @param status {@code open}, {@code resolved} or {@code ignored}
   * @param resolvedInVersion with {@code resolved} only, 1 to 128 characters, or null
   * @param note at most 500 characters (line breaks and tabs allowed), or null
   * @param user the user who sets it
   * @return the stored status as read back (a status just set is not regressed)
   * @throws ApiException 400 {@code invalid_request} for an invalid field, 404 {@code not_found}
   *     for a group the application never had
   */
  public StatsViews.ErrorIssueStatus set(
      int appId,
      long groupId,
      @Nullable String status,
      @Nullable String resolvedInVersion,
      @Nullable String note,
      @Nullable UUID user) {
    Status s = parseStatus(status);
    String version = version(s, resolvedInVersion);
    String n = note(note);
    if (!repository.groupExists(appId, groupId)) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    repository.save(appId, groupId, new Change(s.api(), version, n, user, now));
    StatusRow stored = repository.status(appId, groupId);
    StatsViews.ErrorIssue issue =
        stored == null
            ? new StatsViews.ErrorIssue(s.api(), text(version), text(n), null, now)
            : new Entry(stored, new Effective(s, false)).view();
    return new StatsViews.ErrorIssueStatus(Values.id(groupId), s.api(), false, issue);
  }

  // ------------------------------------------------------------------------------- validation

  static Status parseStatus(@Nullable String value) {
    if (value == null || value.isBlank()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("status", "required");
    }
    Status s = Status.of(value.strip());
    if (s == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("status", "invalid");
    }
    return s;
  }

  /** The resolved version: stripped, only with {@code resolved}, no control characters. */
  static @Nullable String version(Status status, @Nullable String value) {
    String v = value == null ? "" : value.strip();
    if (v.isEmpty()) {
      return null;
    }
    if (status != Status.RESOLVED) {
      throw new ApiException(ErrorCode.INVALID_REQUEST)
          .detail("resolved_in_version", "not_allowed");
    }
    if (v.length() > VERSION_MAX_CHARS) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("resolved_in_version", "too_long");
    }
    for (int i = 0; i < v.length(); i++) {
      if (Character.isISOControl(v.charAt(i))) {
        throw new ApiException(ErrorCode.INVALID_REQUEST)
            .detail("resolved_in_version", "control_character");
      }
    }
    return v;
  }

  /**
   * The note: stripped, at most 500 characters, control characters other than line breaks refused.
   */
  static @Nullable String note(@Nullable String value) {
    String v = value == null ? "" : value.strip();
    if (v.isEmpty()) {
      return null;
    }
    if (v.length() > NOTE_MAX_CHARS) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("note", "too_long");
    }
    for (int i = 0; i < v.length(); i++) {
      char c = v.charAt(i);
      if (Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t') {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("note", "control_character");
      }
    }
    return v;
  }

  // ------------------------------------------------------------------------------- regression

  private Map<Long, Entry> evaluate(int appId, List<StatusRow> rows) {
    List<StatusRow> versioned = new ArrayList<>();
    for (StatusRow r : rows) {
      if (needsVersions(r)) {
        versioned.add(r);
      }
    }
    Map<Long, List<@Nullable String>> since =
        versioned.isEmpty() ? Map.of() : versionsSince(appId, versioned);
    Map<String, Instant> firstSeen = Map.of();
    if (!versioned.isEmpty()) {
      Set<String> texts = new LinkedHashSet<>();
      for (StatusRow r : versioned) {
        texts.add(r.resolvedInVersion().strip());
        for (String v : since.getOrDefault(r.groupId(), List.of())) {
          if (v != null && !v.isBlank()) {
            texts.add(v.strip());
          }
        }
      }
      if (texts.stream().anyMatch(t -> !VersionOrder.isNumeric(t))) {
        firstSeen = repository.versionFirstSeen(appId, texts);
      }
    }
    Map<Long, Entry> out = new LinkedHashMap<>();
    for (StatusRow r : rows) {
      Status stored = Status.of(r.status());
      Effective effective =
          ErrorIssueRules.evaluate(
              stored == null ? Status.OPEN : stored,
              r.resolvedInVersion(),
              r.changedAt(),
              r.lastSeen(),
              needsVersions(r) ? since.getOrDefault(r.groupId(), List.of()) : null,
              firstSeen);
      out.put(r.groupId(), new Entry(r, effective));
    }
    return out;
  }

  /** A resolved status with a version whose group occurred after the change. */
  private static boolean needsVersions(StatusRow r) {
    return "resolved".equals(r.status())
        && r.resolvedInVersion() != null
        && !r.resolvedInVersion().isBlank()
        && r.lastSeen() != null
        && r.lastSeen().isAfter(r.changedAt());
  }

  /**
   * The versions each group occurred in after its own change ({@code null} for occurrences without
   * a reported version, {@code <unknown:…>} for a version the dictionary does not know).
   */
  private Map<Long, List<@Nullable String>> versionsSince(int appId, Collection<StatusRow> rows) {
    Map<Long, Instant> changedAt = new HashMap<>();
    Instant from = Instant.MAX;
    for (StatusRow r : rows) {
      changedAt.put(r.groupId(), r.changedAt());
      if (r.changedAt().isBefore(from)) {
        from = r.changedAt();
      }
    }
    QueryParams params =
        QueryParams.create()
            .uint32("app", appId)
            .uint64Array("groups", changedAt.keySet())
            .dateTime("from", from.truncatedTo(ChronoUnit.MINUTES));
    Map<Long, Set<Long>> keys = new HashMap<>();
    Set<Long> allKeys = new LinkedHashSet<>();
    for (QueryRow row : queries.run("stats/error_versions_since", params)) {
      long g = row.getLong("g");
      Instant at = changedAt.get(g);
      if (at != null && row.getInstant("l").isAfter(at)) {
        long v = row.getLong("v");
        keys.computeIfAbsent(g, k -> new LinkedHashSet<>()).add(v);
        if (v != 0) {
          allKeys.add(v);
        }
      }
    }
    Map<Long, String> names =
        allKeys.isEmpty()
            ? Map.of()
            : support.names(appId, DictionaryNames.Kind.APP_VERSION, allKeys);
    Map<Long, List<@Nullable String>> out = new HashMap<>();
    keys.forEach(
        (g, vs) -> {
          List<@Nullable String> list = new ArrayList<>();
          for (long v : vs) {
            list.add(v == 0 ? null : names.get(v));
          }
          out.put(g, list);
        });
    return out;
  }

  private static @Nullable String text(@Nullable String value) {
    return value == null ? null : UntrustedStrings.name(value).value();
  }
}

/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.hosts;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.entity.EntityCatalog;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.hostagent.HostAgentTracker;
import io.argos.server.hostagent.HostAgentTracker.HostAgentView;
import io.argos.server.hostagent.settings.HostLogPolicy;
import io.argos.server.hostagent.settings.HostSettingsOptions;
import io.argos.server.hostagent.settings.HostSettingsService;
import io.argos.server.hostagent.settings.HostSettingsService.HostSettingsView;
import io.argos.server.storage.query.QueryExecutor;
import io.argos.server.storage.query.QueryOptions;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryResult;
import io.argos.server.storage.query.QueryRow;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * The log sources of a host (docs/27 section 3.3.11, ADR-0011 C-343 (5)): the log sources of the
 * settings the host applied joined with the files it sent in the last 24 hours, so a source that
 * sends nothing (a wrong path, a policy refusal, no lines) shows next to the ones that do. Same
 * visibility as the host.
 */
@RestController
@RequiresRole(Role.VIEWER)
public class HostLogSourcesController {

  /** The files of one answer at most. */
  public static final int MAX_FILES = 500;

  /** A source with lines in the last hour is receiving; older lines make it silent. */
  public static final Duration RECEIVING = Duration.ofHours(1);

  private static final Duration WINDOW = Duration.ofHours(24);
  private static final int TIMEOUT_SECONDS = 10;

  private final EntityCatalog catalog;
  private final HostAgentTracker agents;
  private final HostSettingsService settings;
  private final QueryExecutor executor;
  private final Clock clock;

  public HostLogSourcesController(
      EntityCatalog catalog,
      HostAgentTracker agents,
      HostSettingsService settings,
      QueryExecutor executor,
      Clock clock) {
    this.catalog = catalog;
    this.agents = agents;
    this.settings = settings;
    this.executor = executor;
    this.clock = clock;
  }

  /** One file the host sent lines of. */
  public record SeenFile(
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String file,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("last_line") Instant lastLine,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("lines_1h") long lines1h,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("lines_24h") long lines24h) {}

  /** One log source. */
  public record LogSource(
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description =
                  "The source of its lines (file, nginx, nginx_error, journald or a name)")
          @ArgosUntrusted
          String source,
      @Schema(
              description =
                  "The configured path glob (the units for journald with units); null for the"
                      + " whole journal and for files no setting names")
          @ArgosUntrusted
          @Nullable String pattern,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description =
                  "log, nginx_access_log, nginx_error_log, journald; unconfigured: lines of a file"
                      + " no applied setting names (local options, an older version)")
          String option,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description =
                  "receiving (lines in the last hour), silent (lines in the last 24 hours only),"
                      + " not_seen (no line in 24 hours: a wrong path, a refusal of the host's"
                      + " local policy, an empty file)")
          String state,
      @Schema(description = "The newest line of the source in 24 hours") @JsonProperty("last_line")
          @Nullable Instant lastLine,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("lines_1h") long lines1h,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("lines_24h") long lines24h,
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "The files that matched")
          List<SeenFile> files) {}

  /** The answer. */
  public record LogSources(
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("entity_id") String entityId,
      @Schema(description = "remote or local as the host last said; null when it never reported")
          @Nullable String mode,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "The settings version the configured sources come from (0: none)")
          @JsonProperty("settings_version")
          int settingsVersion,
      @Schema(requiredMode = RequiredMode.REQUIRED) List<LogSource> sources,
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "More files than 500")
          boolean truncated) {}

  /** The log sources of host {@code entityId}. */
  @GetMapping("/api/v1/hosts/{entityId}/log-sources")
  @Operation(
      operationId = "hosts_log_sources",
      summary = "The log sources of a host and what each sent in the last 24 hours",
      description =
          "The sources of the remote settings the host applied, each with its state (receiving,"
              + " silent, not_seen) and the files it matched, then the files no applied setting"
              + " names (option unconfigured). 404 for a host the caller cannot see.")
  @ArgosLimits(rangeMax = "24h", rowsMax = MAX_FILES, timeoutS = TIMEOUT_SECONDS)
  @ArgosSource({"logs", "postgres:host_agent_sync", "postgres:host_agent_profile_versions"})
  public Envelope<LogSources> logSources(@PathVariable("entityId") String entityId) {
    ArgosPrincipal principal =
        ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
    long id;
    try {
      id = EntityIds.parse(entityId);
    } catch (IllegalArgumentException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("entityId", "invalid");
    }
    if (catalog.find(id).filter(v -> v.kind() == EntityKind.HOST).isEmpty()
        || !catalog.canSee(principal, id)) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    HostAgentView agent = agents.find(id).orElse(null);
    HostSettingsView view = settings.view(id, agent == null ? null : agent.tokenId()).orElse(null);
    List<HostSettingsOptions.ConfiguredSource> configured = new ArrayList<>();
    int version = 0;
    if (view != null && view.appliedProfileId() != null && view.appliedVersion() > 0) {
      String options =
          settings.versionOptions(view.appliedProfileId(), view.appliedVersion()).orElse(null);
      if (options != null) {
        HostSettingsOptions.Parsed parsed = HostSettingsOptions.parse(options);
        configured.addAll(HostSettingsOptions.sources(parsed.collection()));
        version = view.appliedVersion();
      }
    }
    Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
    QueryResult result =
        executor.query(
            "hosts/log_sources",
            QueryParams.create()
                .uint64("entity", id)
                .dateTime64("hour", now.minus(RECEIVING))
                .dateTime64("from", now.minus(WINDOW))
                .dateTime64("to", now.plusMillis(1))
                .uint32("limit", MAX_FILES + 1L),
            QueryOptions.defaults()
                .withTimeoutSeconds(TIMEOUT_SECONDS)
                .withMaxResultRows(MAX_FILES + 1L));
    List<Seen> seen = new ArrayList<>();
    for (QueryRow r : result.rows()) {
      if (seen.size() >= MAX_FILES) {
        break;
      }
      seen.add(
          new Seen(
              r.getString("source"),
              r.getString("file"),
              r.getInstant("last_line"),
              r.getLong("lines_1h"),
              r.getLong("lines_24h")));
    }
    boolean truncated = result.rows().size() > MAX_FILES;
    return Envelope.of(
        new LogSources(
            EntityIds.format(id),
            view == null ? null : view.mode(),
            version,
            join(configured, seen, now),
            truncated));
  }

  /** A row of the query. */
  record Seen(String source, String file, Instant lastLine, long lines1h, long lines24h) {}

  /** The configured sources with their files, then the files no source names. */
  static List<LogSource> join(
      List<HostSettingsOptions.ConfiguredSource> configured, List<Seen> seen, Instant now) {
    List<LogSource> out = new ArrayList<>();
    Set<Seen> used = new HashSet<>();
    for (HostSettingsOptions.ConfiguredSource c : configured) {
      List<Seen> files = new ArrayList<>();
      for (Seen s : seen) {
        if (matches(c, s)) {
          files.add(s);
          used.add(s);
        }
      }
      out.add(source(c.source(), c.pattern(), c.option(), files, now));
    }
    for (Seen s : seen) {
      if (!used.contains(s)) {
        out.add(source(s.source(), null, "unconfigured", List.of(s), now));
      }
    }
    return out;
  }

  private static boolean matches(HostSettingsOptions.ConfiguredSource c, Seen s) {
    if (!c.source().equals(s.source())) {
      return false;
    }
    if (c.option().equals("journald")) {
      return true;
    }
    return c.pattern() != null && HostLogPolicy.globMatches(c.pattern(), s.file());
  }

  private static LogSource source(
      String source, @Nullable String pattern, String option, List<Seen> files, Instant now) {
    Instant last = null;
    long h = 0;
    long d = 0;
    List<SeenFile> views = new ArrayList<>();
    for (Seen s : files) {
      if (last == null || s.lastLine().isAfter(last)) {
        last = s.lastLine();
      }
      h += s.lines1h();
      d += s.lines24h();
      views.add(new SeenFile(s.file(), s.lastLine(), s.lines1h(), s.lines24h()));
    }
    String state;
    if (last == null) {
      state = "not_seen";
    } else if (h > 0 || !last.isBefore(now.minus(RECEIVING))) {
      state = "receiving";
    } else {
      state = "silent";
    }
    return new LogSource(source, pattern, option, state, last, h, d, views);
  }
}

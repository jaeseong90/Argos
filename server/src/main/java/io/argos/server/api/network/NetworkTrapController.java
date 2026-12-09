/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.network;

import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.api.query.ResponseEnvelope;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * SNMP traps for viewers: {@code GET /api/v1/network/traps} and {@code /traps/{id}} (docs/24
 * sections 8 and 11, ADR-0011 C-307). A trap follows its device's visibility (PD-5); unmatched
 * traps are for administrators only.
 */
@RestController
@RequestMapping("/api/v1/network")
@RequiresRole(Role.VIEWER)
public class NetworkTrapController {

  /** Range of a list request at most (the longest trap retention). */
  static final Duration MAX_RANGE = Duration.ofDays(90);

  private static final Set<String> SEVERITIES = Set.of("info", "warning", "critical");
  private static final Set<String> MATCHES =
      Set.of("engine_id", "agent_addr", "trap_address", "source", "unmatched");

  private final NetworkTrapQueries queries;
  private final Clock clock;

  public NetworkTrapController(NetworkTrapQueries queries, Clock clock) {
    this.queries = queries;
    this.clock = clock;
  }

  /** The traps the user may see. */
  @GetMapping("/traps")
  @ArgosLimits(rangeMax = "90d", rowsMax = NetworkTrapQueries.MAX_LIMIT, timeoutS = 10)
  @ArgosSource({"ndm_trap"})
  @Operation(
      operationId = "network_traps_list",
      summary = "List SNMP traps",
      description =
          "Stored traps and informs, newest first; a repeat within 60 seconds is one dedup_summary"
              + " row at the end of its window. from and to (ISO-8601, default the last 24 hours,"
              + " at most 90 days); device (NETWORK_DEVICE entity); severity (info, warning,"
              + " critical); q (a numeric OID: that OID and below, else a name substring); match"
              + " (engine_id, agent_addr, trap_address, source, unmatched); unmatched=true for"
              + " unmatched traps only (administrators, else 403). limit 1 to 500 (default 100),"
              + " cursor from meta.next_cursor. Unmatched traps are listed to administrators"
              + " only.")
  public ResponseEnvelope<List<NetworkTrapDtos.Trap>> traps(
      @RequestParam(value = "from", required = false) @Nullable String from,
      @RequestParam(value = "to", required = false) @Nullable String to,
      @Parameter(schema = @Schema(pattern = NetworkDtos.ID_PATTERN))
          @RequestParam(value = "device", required = false)
          @Nullable String device,
      @Parameter(schema = @Schema(allowableValues = {"info", "warning", "critical"}))
          @RequestParam(value = "severity", required = false)
          @Nullable String severity,
      @Parameter(schema = @Schema(maxLength = 600)) @RequestParam(value = "q", required = false)
          @Nullable String q,
      @Parameter(
              schema =
                  @Schema(
                      allowableValues = {
                        "engine_id",
                        "agent_addr",
                        "trap_address",
                        "source",
                        "unmatched"
                      }))
          @RequestParam(value = "match", required = false)
          @Nullable String match,
      @RequestParam(value = "unmatched", required = false, defaultValue = "false")
          boolean unmatched,
      @RequestParam(value = "limit", required = false, defaultValue = "100") int limit,
      @RequestParam(value = "cursor", required = false) @Nullable String cursor) {
    if (limit < 1 || limit > NetworkTrapQueries.MAX_LIMIT) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED)
          .detail("limit", "max_" + NetworkTrapQueries.MAX_LIMIT);
    }
    String sev = NetworkController.blank(severity);
    if (sev != null && !SEVERITIES.contains(sev)) {
      throw new ApiException(ErrorCode.FILTER_INVALID).detail("severity", "invalid");
    }
    String m = NetworkController.blank(match);
    if (m != null && !MATCHES.contains(m)) {
      throw new ApiException(ErrorCode.FILTER_INVALID).detail("match", "invalid");
    }
    String text = NetworkController.blank(q);
    if (text != null && text.length() > 600) {
      throw new ApiException(ErrorCode.FILTER_INVALID).detail("q", "too_long");
    }
    Instant t = to == null ? clock.instant() : instant("to", to);
    Instant f = from == null ? t.minus(Duration.ofHours(24)) : instant("from", from);
    if (!f.isBefore(t)) {
      throw new ApiException(ErrorCode.RANGE_INVALID).detail("from", "after_to");
    }
    if (Duration.between(f, t).compareTo(MAX_RANGE) > 0) {
      throw new ApiException(ErrorCode.RANGE_INVALID).detail("from", "max_90d");
    }
    ArgosPrincipal p = NetworkController.principal();
    long deviceEntity = 0;
    String d = NetworkController.blank(device);
    if (d != null) {
      // A viewer may filter only by a device they see (404 otherwise); an administrator also by
      // a deleted device whose traps are still kept.
      deviceEntity =
          p.hasRole(Role.ADMIN)
              ? NetworkQueries.entityId(d)
              : queries.visibleDevice(p, d).entityId();
    }
    boolean onlyUnmatched = unmatched || "unmatched".equals(m);
    NetworkTrapQueries.Page page =
        queries.list(
            p,
            new NetworkTrapQueries.Filter(deviceEntity, sev, text, m, onlyUnmatched),
            f,
            t,
            limit,
            NetworkController.blank(cursor));
    ResponseEnvelope.Builder<List<NetworkTrapDtos.Trap>> b =
        ResponseEnvelope.builder(page.rows()).range(f, t).truncated(page.nextCursor() != null);
    if (page.nextCursor() != null) {
      b.nextCursor(page.nextCursor());
    }
    return b.build();
  }

  /** One trap with its varbind table. */
  @GetMapping("/traps/{id}")
  @ArgosLimits(rangeMax = "1d", rowsMax = 1, timeoutS = 10)
  @ArgosSource({"ndm_trap"})
  @Operation(
      operationId = "network_traps_get",
      summary = "One SNMP trap",
      description =
          "The trap with its v1 fields, definition description and varbind table (OID, name, type,"
              + " value; values masked before storage, sensitive varbinds '****'). 404 when"
              + " unknown, expired, hidden or unmatched for a non-administrator.")
  public Envelope<NetworkTrapDtos.TrapDetail> trap(
      @Parameter(schema = @Schema(format = "uuid")) @PathVariable("id") String id) {
    return Envelope.of(queries.detail(NetworkController.principal(), id));
  }

  private static Instant instant(String field, String text) {
    try {
      return Instant.parse(text);
    } catch (DateTimeParseException e) {
      throw new ApiException(ErrorCode.RANGE_INVALID).detail(field, "iso8601");
    }
  }
}

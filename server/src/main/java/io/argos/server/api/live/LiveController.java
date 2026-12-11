/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.live;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.api.query.ResponseEnvelope;
import io.argos.server.auth.AppAccessPolicy;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.realtime.PulsePayloads;
import io.argos.server.realtime.RealtimeBus;
import io.argos.server.storage.query.lookup.AppDirectory;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The live console's history (ADR-0011 C-329 (4), 14 §4.29): the 1-second {@code pulse} windows the
 * server holds in memory, in the shape of the WebSocket {@code pulse} pushes, so that the console's
 * lines start with the last ten minutes instead of empty.
 */
@RestController
@RequiresRole(Role.VIEWER)
public class LiveController {

  /** Applications of one request at most (as a {@code pulse} subscription). */
  public static final int MAX_APPS = 12;

  /** Seconds of history at most (the ring). */
  public static final int MAX_SECONDS = 600;

  private final RealtimeBus bus;
  private final AppAccessPolicy access;
  private final AppDirectory directory;
  private final Clock clock;

  public LiveController(
      RealtimeBus bus, AppAccessPolicy access, AppDirectory directory, Clock clock) {
    this.bus = bus;
    this.access = access;
    this.directory = directory;
    this.clock = clock;
  }

  /** The newest pulse windows of up to 12 applications. */
  @GetMapping(value = "/api/v1/live/pulse", produces = MediaType.APPLICATION_JSON_VALUE)
  @Operation(
      operationId = "live_pulse_get",
      summary = "The last seconds of the live console's 1-second windows",
      description =
          "The pulse windows (the data of the WebSocket topic pulse) of the applications that the"
              + " server holds in memory: per application the newest 600 one-second windows,"
              + " oldest first; a window lists the requested applications that have it, in the"
              + " order requested. Every kind of transaction counts; ids only, no names. Elapsed"
              + " lists are kept for the newest 10 windows only (older windows have"
              + " active_elapsed_ms [] and active_truncated true when active > 0). After a"
              + " server start the history begins then: meta.since is the start of the first"
              + " window the server closed (absent before the first). An application out of the"
              + " user's scope or unknown is 404.")
  @ArgosLimits(rowsMax = MAX_SECONDS)
  @ArgosSource({"memory:pulse", "postgres:apps"})
  public ResponseEnvelope<List<PulsePayloads.Pulse>> pulse(
      @Parameter(description = "Applications, repeatable, 1 to 12") @RequestParam("app")
          List<Integer> app,
      @Parameter(description = "Seconds of history, 1 to 600 (default 600)")
          @RequestParam(value = "seconds", required = false)
          Integer seconds) {
    ArgosPrincipal principal = ArgosPrincipal.current().orElse(null);
    if (app == null || app.isEmpty()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("app", "missing");
    }
    Set<Integer> apps = new LinkedHashSet<>();
    for (Integer a : app) {
      if (a == null || a <= 0) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("app", "invalid_value");
      }
      apps.add(a);
    }
    if (apps.size() > MAX_APPS) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED).detail("app", "too_many_values");
    }
    int window = seconds == null ? MAX_SECONDS : seconds;
    if (window < 1 || window > MAX_SECONDS) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("seconds", "out_of_range");
    }
    for (int a : apps) {
      access.check(principal, a);
      if (directory.app(a).isEmpty()) {
        throw new ApiException(ErrorCode.NOT_FOUND).detail("app", "unknown");
      }
    }
    long now = clock.millis();
    List<PulsePayloads.Pulse> windows =
        bus.pulseWindows(new ArrayList<>(apps), now - window * 1000L);
    ResponseEnvelope.Builder<List<PulsePayloads.Pulse>> envelope =
        ResponseEnvelope.builder(windows).counts(windows.size(), windows.size());
    Long since = bus.pulseSinceMs();
    if (since != null) {
      envelope.since(Instant.ofEpochMilli(since));
    }
    return envelope.build();
  }
}

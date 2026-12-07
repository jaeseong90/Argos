/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.runner;

import io.argos.server.integrations.Placement;
import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.TargetRules;
import io.argos.server.integrations.TargetSpec;
import io.argos.server.integrations.items.ConnectionItem;
import io.argos.server.integrations.jdbc.DriverSupport;
import io.argos.server.integrations.jdbc.FailureClassifier;
import io.argos.server.integrations.spi.CollectionContext;
import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.ItemStatus;
import io.argos.server.integrations.spi.SqlSession;
import io.argos.server.integrations.spi.TargetInfo;
import io.argos.server.metricstore.api.MetricSink;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * The dry connection test of the administration (ADR-0011 C-295 (4)): connects with values that are
 * not saved, runs the {@code connection} item once and closes. It reports each step, the server
 * version, the driver used and whether that driver supports the server version, and the placement
 * warnings. Nothing is stored and no metric or entity is written.
 */
public final class ConnectionTester {

  /** The budget of the version query. */
  static final Duration QUERY_BUDGET = Duration.ofSeconds(10);

  private final Connector connector;
  private final Clock clock;
  private final ConnectionItem item = new ConnectionItem();

  public ConnectionTester(Connector connector, Clock clock) {
    this.connector = Objects.requireNonNull(connector, "connector");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /** The outcome of one step. */
  public enum StepStatus {
    OK,
    WARNING,
    FAILED,
    SKIPPED;

    /** The API name. */
    public String key() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  /**
   * One step of the test.
   *
   * @param step {@code driver}, {@code connect} or {@code version}
   * @param status the outcome
   * @param reason the reason code of a warning or failure, or null
   * @param durationMs the time it took
   */
  public record Step(String step, StepStatus status, @Nullable String reason, long durationMs) {}

  /**
   * The test result.
   *
   * @param status ok, warning or failed (the worst step)
   * @param reason the reason of a warning or failure, or null
   * @param hint its hint, or null
   * @param detail the scrubbed database message, or null
   * @param durationMs the whole test
   * @param steps the steps in order
   * @param serverVersion the server version (major.minor), or null
   * @param serverVersionText the server's own version text, or null
   * @param driverId the driver used ({@code shipped} or a jar file name), or null
   * @param driverVersion its version, or null
   * @param driverSupport whether it supports the server version
   * @param unsupportedSettings session settings the server version does not have
   * @param refusedSettings session settings the server refused
   * @param warnings placement warnings ({@code cluster_endpoint_host}, {@code
   *     aws_host_self_hosted})
   */
  public record Report(
      StepStatus status,
      @Nullable String reason,
      @Nullable String hint,
      @Nullable String detail,
      long durationMs,
      List<Step> steps,
      @Nullable String serverVersion,
      @Nullable String serverVersionText,
      @Nullable String driverId,
      @Nullable String driverVersion,
      DriverSupport.Support driverSupport,
      List<String> unsupportedSettings,
      List<String> refusedSettings,
      List<String> warnings) {

    /** Copies the lists. */
    public Report {
      steps = List.copyOf(steps);
      unsupportedSettings = List.copyOf(unsupportedSettings);
      refusedSettings = List.copyOf(refusedSettings);
      warnings = List.copyOf(warnings);
    }
  }

  /**
   * Tests a connection.
   *
   * @param serverVersion the last known server version of a saved target (driver choice), or null
   */
  public Report test(
      TargetSpec spec, String password, Placement placement, @Nullable String serverVersion) {
    Instant start = clock.instant();
    List<Step> steps = new ArrayList<>();
    List<String> warnings = TargetRules.warnings(spec, placement);
    Connector.Session session;
    try {
      session = connector.open(null, spec, password, serverVersion);
    } catch (Connector.OpenFailure f) {
      long ms = millis(start);
      boolean driverStep =
          java.util.Set.of(
                  Reasons.DRIVER_MISSING, Reasons.DRIVER_INSECURE, Reasons.DRIVER_LOAD_FAILED)
              .contains(f.failure().reason());
      steps.add(
          new Step(
              "driver",
              driverStep ? StepStatus.FAILED : StepStatus.OK,
              driverStep ? f.failure().reason() : null,
              driverStep ? ms : 0));
      steps.add(
          new Step(
              "connect",
              driverStep ? StepStatus.SKIPPED : StepStatus.FAILED,
              driverStep ? null : f.failure().reason(),
              driverStep ? 0 : ms));
      steps.add(new Step("version", StepStatus.SKIPPED, null, 0));
      return new Report(
          StepStatus.FAILED,
          f.failure().reason(),
          f.failure().hint(),
          f.failure().detail(),
          ms,
          steps,
          null,
          null,
          f.driverId(),
          null,
          DriverSupport.Support.UNKNOWN,
          List.of(),
          List.of(),
          warnings);
    }
    try (session) {
      long connectMs = millis(start);
      steps.add(new Step("driver", StepStatus.OK, null, 0));
      steps.add(
          new Step(
              "connect",
              session.refusedSettings().isEmpty() ? StepStatus.OK : StepStatus.WARNING,
              session.refusedSettings().isEmpty() ? null : Reasons.SESSION_SETTINGS_PARTIAL,
              connectMs));
      Instant versionStart = clock.instant();
      Instant deadline = versionStart.plus(QUERY_BUDGET);
      session.deadline(deadline);
      TargetInfo info =
          new TargetInfo(
              UUID.nameUUIDFromBytes(
                  spec.identityKey().getBytes(java.nio.charset.StandardCharsets.UTF_8)),
              spec.address(),
              spec.vendor(),
              spec.entityId(),
              spec.identityKey(),
              spec.database());
      ItemResult result;
      try {
        result =
            item.collect(
                new Context(
                    info,
                    session,
                    points -> new MetricSink.WriteResult(0, 0, 0),
                    clock,
                    QUERY_BUDGET,
                    deadline));
      } catch (SQLException e) {
        FailureClassifier.Failure f =
            FailureClassifier.classify(e, spec.vendor(), FailureClassifier.Stage.QUERY, password);
        result = ItemResult.critical(f.reason(), f.hint(), f.detail());
      }
      String version = result.facts().get("version");
      String text = result.facts().get("server_version");
      DriverSupport.Support support =
          DriverSupport.support(spec.vendor(), session.driverVersion(), version);
      StepStatus versionStatus =
          switch (result.status()) {
            case OK ->
                support == DriverSupport.Support.UNSUPPORTED ? StepStatus.WARNING : StepStatus.OK;
            case WARNING, UNKNOWN -> StepStatus.WARNING;
            case CRITICAL -> StepStatus.FAILED;
          };
      String reason = result.reason();
      if (reason == null && support == DriverSupport.Support.UNSUPPORTED) {
        reason = Reasons.DRIVER_UNSUPPORTED;
      }
      steps.add(new Step("version", versionStatus, reason, millis(versionStart)));
      StepStatus overall = StepStatus.OK;
      String overallReason = null;
      for (Step s : steps) {
        if (rank(s.status()) > rank(overall)) {
          overall = s.status();
          overallReason = s.reason();
        }
      }
      return new Report(
          overall,
          overallReason,
          overallReason == null ? null : Reasons.hint(overallReason),
          result.status() == ItemStatus.OK ? null : result.detail(),
          millis(start),
          steps,
          version,
          text,
          session.driverId(),
          session.driverVersion(),
          support,
          session.unsupportedSettings(),
          session.refusedSettings(),
          warnings);
    }
  }

  private long millis(Instant from) {
    return Math.max(0, Duration.between(from, clock.instant()).toMillis());
  }

  private static int rank(StepStatus s) {
    return switch (s) {
      case OK, SKIPPED -> 0;
      case WARNING -> 1;
      case FAILED -> 2;
    };
  }

  private record Context(
      TargetInfo target,
      SqlSession sql,
      MetricSink metrics,
      Clock clock,
      Duration budget,
      Instant deadline)
      implements CollectionContext {}
}

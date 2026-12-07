/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.admin.integrations;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.auth.Sensitive;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.integrations.CaBundle;
import io.argos.server.integrations.IntegrationTarget;
import io.argos.server.integrations.Placement;
import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.TargetSpec;
import io.argos.server.integrations.embedded.IntegrationTargetService;
import io.argos.server.integrations.jdbc.DriverRegistry;
import io.argos.server.integrations.runner.ConnectionTester;
import io.argos.server.integrations.runner.TargetHealth;
import io.argos.server.integrations.spi.CollectionItem;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Request and response bodies of {@code /api/v1/admin/integrations/*} (ADR-0011 C-295 (4), 14). The
 * password is write-only: requests carry it, no response does ({@code password_set} only). Operator
 * text, host names, driver file names and the database's messages are untrusted text (rendered as
 * text only).
 */
final class IntegrationDtos {

  private IntegrationDtos() {}

  static @Nullable Instant millis(@Nullable Instant instant) {
    return instant == null ? null : instant.truncatedTo(ChronoUnit.MILLIS);
  }

  /** One item setting of a request. */
  record ItemSettingRequest(
      @Schema(description = "Collect the item; the connection item cannot be turned off")
          Boolean enabled,
      @Schema(description = "Interval in seconds (at least the item's minimum, at most 86400)")
          @JsonProperty("interval_seconds")
          Integer intervalSeconds) {}

  /** {@code POST /targets} and {@code PUT /targets/{id}}: the target's fields. */
  record TargetRequest(
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {"postgresql", "mysql", "sqlserver", "oracle"})
          String vendor,
      @Schema(allowableValues = {"self_hosted", "aws_rds", "aws_aurora"}) String variant,
      @Schema(requiredMode = RequiredMode.REQUIRED, maxLength = 100) String name,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              maxLength = 253,
              description = "DNS name or IP address; for AWS the instance endpoint")
          String host,
      @Schema(description = "1 to 65535; the vendor default when absent") Integer port,
      @Schema(description = "Oracle only (required there)", maxLength = 128)
          @JsonProperty("oracle_service")
          String oracleService,
      @Schema(description = "The initial database (not Oracle)", maxLength = 128) String database,
      @Schema(requiredMode = RequiredMode.REQUIRED, maxLength = 128) String username,
      @Schema(
              description =
                  "Write-only. Required on create, and on update when the destination (vendor,"
                      + " host, port, service, account, CA bundle) changes or TLS gets weaker",
              maxLength = 256)
          @Sensitive
          String password,
      @Schema(allowableValues = {"verify_full", "require", "native_encryption", "disable"})
          @JsonProperty("tls_mode")
          String tlsMode,
      @Schema(
              description =
                  "PEM CA bundle (verify_full only). On update: absent keeps it, an empty text"
                      + " removes it")
          @JsonProperty("ca_bundle")
          String caBundle,
      @Schema(description = "auto (default), shipped, or a jar file name of the driver directory")
          String driver,
      @Schema(description = "AWS variants only") @JsonProperty("aws_region") String awsRegion,
      @Schema(description = "AWS variants only; needs aws_region")
          @JsonProperty("cluster_identifier")
          String clusterIdentifier,
      @Schema(description = "AWS variants only; needs cluster_identifier")
          @JsonProperty("cluster_endpoint")
          String clusterEndpoint,
      @Schema(description = "AWS variants only; needs cluster_identifier")
          @JsonProperty("reader_endpoint")
          String readerEndpoint,
      @Schema(description = "Per collection item id") Map<String, ItemSettingRequest> items,
      Boolean enabled) {

    IntegrationTargetService.Command command() {
      return IntegrationDtos.command(
          vendor,
          variant,
          name,
          host,
          port,
          oracleService,
          database,
          username,
          password,
          tlsMode,
          caBundle,
          driver,
          awsRegion,
          clusterIdentifier,
          clusterEndpoint,
          readerEndpoint,
          items,
          enabled);
    }

    @Override
    public String toString() {
      return "TargetRequest[vendor=" + vendor + ", name=" + name + ", host=" + host + "]";
    }
  }

  /** {@code POST /targets/test}: the fields to test, optionally of a saved target. */
  record TestRequest(
      @Schema(description = "A saved target whose password is used when none is given")
          @JsonProperty("target_id")
          String targetId,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {"postgresql", "mysql", "sqlserver", "oracle"})
          String vendor,
      @Schema(allowableValues = {"self_hosted", "aws_rds", "aws_aurora"}) String variant,
      @Schema(requiredMode = RequiredMode.REQUIRED, maxLength = 253) String host,
      Integer port,
      @JsonProperty("oracle_service") String oracleService,
      String database,
      @Schema(requiredMode = RequiredMode.REQUIRED, maxLength = 128) String username,
      @Schema(description = "Write-only; may be absent with target_id for the same destination")
          @Sensitive
          String password,
      @Schema(allowableValues = {"verify_full", "require", "native_encryption", "disable"})
          @JsonProperty("tls_mode")
          String tlsMode,
      @JsonProperty("ca_bundle") String caBundle,
      String driver,
      @JsonProperty("aws_region") String awsRegion,
      @JsonProperty("cluster_identifier") String clusterIdentifier,
      @JsonProperty("cluster_endpoint") String clusterEndpoint,
      @JsonProperty("reader_endpoint") String readerEndpoint) {

    IntegrationTargetService.Command command() {
      return IntegrationDtos.command(
          vendor,
          variant,
          "test",
          host,
          port,
          oracleService,
          database,
          username,
          password,
          tlsMode,
          caBundle,
          driver,
          awsRegion,
          clusterIdentifier,
          clusterEndpoint,
          readerEndpoint,
          null,
          null);
    }

    @Override
    public String toString() {
      return "TestRequest[vendor=" + vendor + ", host=" + host + "]";
    }
  }

  @SuppressWarnings("TooManyParameters")
  static IntegrationTargetService.Command command(
      String vendor,
      String variant,
      String name,
      String host,
      Integer port,
      String oracleService,
      String database,
      String username,
      String password,
      String tlsMode,
      String caBundle,
      String driver,
      String awsRegion,
      String clusterIdentifier,
      String clusterEndpoint,
      String readerEndpoint,
      @Nullable Map<String, ItemSettingRequest> items,
      Boolean enabled) {
    Map<String, IntegrationTargetService.ItemInput> in = null;
    if (items != null) {
      in = new LinkedHashMap<>();
      for (Map.Entry<String, ItemSettingRequest> e : items.entrySet()) {
        ItemSettingRequest r = e.getValue();
        in.put(
            e.getKey(),
            r == null
                ? null
                : new IntegrationTargetService.ItemInput(r.enabled(), r.intervalSeconds()));
      }
    }
    return new IntegrationTargetService.Command(
        vendor,
        variant,
        name,
        host,
        port,
        oracleService,
        database,
        username,
        password,
        tlsMode,
        caBundle,
        driver,
        awsRegion,
        clusterIdentifier,
        clusterEndpoint,
        readerEndpoint,
        in,
        enabled);
  }

  /** A CA bundle without its text. */
  record CaBundleView(
      int certificates,
      String sha256,
      @JsonProperty("earliest_expiry") Instant earliestExpiry,
      @Schema(description = "Subjects of the first three certificates") @ArgosUntrusted
          List<String> subjects) {

    static @Nullable CaBundleView of(@Nullable CaBundle b) {
      return b == null
          ? null
          : new CaBundleView(
              b.certificates().size(), b.sha256(), millis(b.earliestExpiry()), b.subjects(3));
    }
  }

  /** One item of a target. */
  record TargetItemView(
      String id,
      boolean enabled,
      @JsonProperty("interval_seconds") @Nullable Integer intervalSeconds,
      @JsonProperty("effective_interval_seconds") long effectiveIntervalSeconds) {}

  /** The runner's summary of a target. */
  record StatusView(
      @Schema(allowableValues = {"pending", "connected", "backoff", "disabled", "runner_disabled"})
          String state,
      @Schema(allowableValues = {"ok", "warning", "critical", "unknown"}) String overall,
      @Nullable String reason,
      @Nullable String hint,
      @JsonProperty("connected_since") @Nullable Instant connectedSince,
      @JsonProperty("last_check_at") @Nullable Instant lastCheckAt,
      @JsonProperty("next_check_at") @Nullable Instant nextCheckAt,
      @JsonProperty("consecutive_failures") int consecutiveFailures) {

    static StatusView of(TargetHealth h) {
      return new StatusView(
          h.state().key(),
          h.overall().key(),
          h.reason(),
          h.reason() == null ? null : Reasons.hint(h.reason()),
          millis(h.connectedSince()),
          millis(h.lastCheckAt()),
          millis(h.nextCheckAt()),
          h.consecutiveFailures());
    }
  }

  /** A monitored database ({@code GET /targets} item, {@code GET /targets/{id}}). */
  record TargetView(
      @JsonProperty("target_id") String targetId,
      @ArgosUntrusted String name,
      String vendor,
      String variant,
      @ArgosUntrusted String host,
      int port,
      @JsonProperty("oracle_service") @ArgosUntrusted @Nullable String oracleService,
      @ArgosUntrusted @Nullable String database,
      @ArgosUntrusted String username,
      @Schema(description = "Always true: the password is write-only") @JsonProperty("password_set")
          boolean passwordSet,
      @JsonProperty("tls_mode") String tlsMode,
      @JsonProperty("ca_bundle") @Nullable CaBundleView caBundle,
      @Schema(description = "auto, shipped or a jar file name") @ArgosUntrusted String driver,
      @Schema(description = "The driver of the current or last connection")
          @JsonProperty("driver_in_use")
          @ArgosUntrusted
          @Nullable String driverInUse,
      @JsonProperty("driver_version") @ArgosUntrusted @Nullable String driverVersion,
      @Schema(allowableValues = {"supported", "unverified", "unsupported", "unknown"})
          @JsonProperty("driver_support")
          String driverSupport,
      @JsonProperty("aws_region") @Nullable String awsRegion,
      @JsonProperty("cluster_identifier") @ArgosUntrusted @Nullable String clusterIdentifier,
      @JsonProperty("cluster_endpoint") @ArgosUntrusted @Nullable String clusterEndpoint,
      @JsonProperty("reader_endpoint") @ArgosUntrusted @Nullable String readerEndpoint,
      List<TargetItemView> items,
      boolean enabled,
      @Schema(description = "The DATABASE entity of the instance (unsigned decimal)")
          @JsonProperty("entity_id")
          String entityId,
      @JsonProperty("identity_key") @ArgosUntrusted String identityKey,
      @Schema(description = "The AWS cluster entity (unsigned decimal), or null")
          @JsonProperty("cluster_entity_id")
          @Nullable String clusterEntityId,
      @JsonProperty("server_version") @Nullable String serverVersion,
      @JsonProperty("server_version_text") @ArgosUntrusted @Nullable String serverVersionText,
      StatusView status,
      @Schema(description = "cluster_endpoint_host, aws_host_self_hosted") List<String> warnings,
      @JsonProperty("created_at") Instant createdAt,
      @JsonProperty("created_by") @ArgosUntrusted @Nullable String createdBy,
      @JsonProperty("updated_at") Instant updatedAt,
      @JsonProperty("updated_by") @ArgosUntrusted @Nullable String updatedBy) {

    static TargetView of(IntegrationTargetService.View v, List<CollectionItem> catalog) {
      IntegrationTarget t = v.target();
      TargetSpec s = t.spec();
      Placement p = t.placement();
      TargetHealth h = v.health();
      List<TargetItemView> items = new ArrayList<>();
      for (CollectionItem item : catalog) {
        if (!item.vendors().contains(s.vendor())) {
          continue;
        }
        var setting = t.items().get(item.id());
        boolean on =
            setting == null ? item.enabledByDefault() : setting.enabled() || !item.optional();
        Integer interval = setting == null ? null : setting.intervalSeconds();
        long effective =
            Math.max(
                item.minimumInterval().toSeconds(),
                interval == null ? item.defaultInterval().toSeconds() : interval);
        items.add(new TargetItemView(item.id(), on, interval, effective));
      }
      Long cluster = p.clusterEntityId(s.vendor());
      return new TargetView(
          t.id().toString(),
          t.name(),
          s.vendor().key(),
          p.variant().key(),
          s.host(),
          s.port(),
          s.oracleService(),
          s.database(),
          s.username(),
          true,
          s.tlsMode().key(),
          CaBundleView.of(s.caBundle()),
          s.driver() == null ? "auto" : s.driver(),
          h.driverId(),
          h.driverVersion(),
          h.driverSupport(),
          p.awsRegion(),
          p.clusterIdentifier(),
          p.clusterEndpoint(),
          p.readerEndpoint(),
          items,
          t.enabled(),
          EntityIds.format(s.entityId()),
          s.identityKey(),
          cluster == null ? null : EntityIds.format(cluster),
          h.serverVersion() != null ? h.serverVersion() : t.serverVersion(),
          h.serverVersionText() != null ? h.serverVersionText() : t.serverVersionText(),
          StatusView.of(h),
          v.warnings(),
          millis(t.createdAt()),
          t.createdBy(),
          millis(t.updatedAt()),
          t.updatedBy());
    }
  }

  /** One item of the health. */
  record ItemHealthView(
      String item,
      @Schema(allowableValues = {"ok", "warning", "critical", "unknown"}) String status,
      @Nullable String reason,
      @Nullable String hint,
      @Schema(description = "The database's own message, scrubbed of the password") @ArgosUntrusted
          @Nullable String detail,
      @Schema(description = "server_version, version, driver, driver_version, driver_support, ...")
          @ArgosUntrusted
          Map<String, String> facts,
      @JsonProperty("last_run_at") @Nullable Instant lastRunAt,
      @JsonProperty("last_ok_at") @Nullable Instant lastOkAt,
      @JsonProperty("duration_ms") long durationMs,
      @JsonProperty("next_run_at") @Nullable Instant nextRunAt) {}

  /** {@code GET /targets/{id}/health}. */
  record HealthView(
      @JsonProperty("target_id") String targetId,
      StatusView status,
      @JsonProperty("server_version") @Nullable String serverVersion,
      @JsonProperty("server_version_text") @ArgosUntrusted @Nullable String serverVersionText,
      @JsonProperty("driver_in_use") @ArgosUntrusted @Nullable String driverInUse,
      @JsonProperty("driver_version") @ArgosUntrusted @Nullable String driverVersion,
      @JsonProperty("driver_support") String driverSupport,
      List<ItemHealthView> items) {

    static HealthView of(TargetHealth h) {
      List<ItemHealthView> items =
          h.items().stream()
              .map(
                  i ->
                      new ItemHealthView(
                          i.item(),
                          i.status().key(),
                          i.reason(),
                          i.hint(),
                          i.detail(),
                          i.facts(),
                          millis(i.lastRunAt()),
                          millis(i.lastOkAt()),
                          i.durationMs(),
                          millis(i.nextRunAt())))
              .toList();
      return new HealthView(
          h.targetId().toString(),
          StatusView.of(h),
          h.serverVersion(),
          h.serverVersionText(),
          h.driverId(),
          h.driverVersion(),
          h.driverSupport(),
          items);
    }
  }

  /** One step of a connection test. */
  record TestStepView(
      @Schema(allowableValues = {"driver", "connect", "version"}) String step,
      @Schema(allowableValues = {"ok", "warning", "failed", "skipped"}) String status,
      @Nullable String reason,
      @JsonProperty("duration_ms") long durationMs) {}

  /** {@code POST /targets/test}. */
  record TestResultView(
      @Schema(allowableValues = {"ok", "warning", "failed"}) String status,
      @Nullable String reason,
      @Nullable String hint,
      @Schema(description = "The database's own message, scrubbed of the password") @ArgosUntrusted
          @Nullable String detail,
      @JsonProperty("duration_ms") long durationMs,
      List<TestStepView> steps,
      @JsonProperty("server_version") @Nullable String serverVersion,
      @JsonProperty("server_version_text") @ArgosUntrusted @Nullable String serverVersionText,
      @ArgosUntrusted @Nullable String driver,
      @JsonProperty("driver_version") @ArgosUntrusted @Nullable String driverVersion,
      @Schema(allowableValues = {"supported", "unverified", "unsupported", "unknown"})
          @JsonProperty("driver_support")
          String driverSupport,
      @JsonProperty("unsupported_settings") List<String> unsupportedSettings,
      @JsonProperty("refused_settings") List<String> refusedSettings,
      List<String> warnings) {

    static TestResultView of(ConnectionTester.Report r) {
      return new TestResultView(
          r.status().key(),
          r.reason(),
          r.hint(),
          r.detail(),
          r.durationMs(),
          r.steps().stream()
              .map(s -> new TestStepView(s.step(), s.status().key(), s.reason(), s.durationMs()))
              .toList(),
          r.serverVersion(),
          r.serverVersionText(),
          r.driverId(),
          r.driverVersion(),
          r.driverSupport().key(),
          r.unsupportedSettings(),
          r.refusedSettings(),
          r.warnings());
    }
  }

  /** A jar of the driver directory. */
  record JarView(
      @ArgosUntrusted String file,
      @JsonProperty("size_bytes") long sizeBytes,
      @Nullable String sha256,
      @ArgosUntrusted @Nullable String version,
      @Nullable String vendor,
      @Nullable String note) {

    static JarView of(DriverRegistry.JarInfo j) {
      return new JarView(
          j.file(),
          j.sizeBytes(),
          j.sha256(),
          j.version(),
          j.vendor() == null ? null : j.vendor().key(),
          j.note());
    }
  }

  /** A target that uses a driver now. */
  record UsedByView(@JsonProperty("target_id") String targetId, @ArgosUntrusted String name) {}

  /** One driver candidate. */
  record CandidateView(
      @Schema(description = "shipped, or the jar file name") @ArgosUntrusted String id,
      @Schema(allowableValues = {"shipped", "directory"}) String source,
      @JsonProperty("driver_class") String driverClass,
      @ArgosUntrusted @Nullable String version,
      @Schema(description = "Server versions it supports, e.g. 19.0+")
          @JsonProperty("supported_servers")
          @Nullable String supportedServers,
      @Nullable JarView jar,
      List<JarView> helpers,
      boolean usable,
      @Nullable String reason,
      @Nullable String detail,
      @JsonProperty("used_by") List<UsedByView> usedBy) {}

  /** The drivers of one vendor. */
  record VendorDriversView(
      String vendor,
      @Schema(description = "Whether the server ships a driver for the vendor") boolean shipped,
      List<CandidateView> candidates) {}

  /** {@code GET /drivers}. */
  record DriversView(
      @ArgosUntrusted String directory,
      @Schema(
              allowableValues = {
                "ok",
                "missing",
                "not_directory",
                "unreadable",
                "insecure_permissions"
              })
          @JsonProperty("directory_state")
          String directoryState,
      @JsonProperty("scanned_at") Instant scannedAt,
      List<VendorDriversView> vendors,
      List<JarView> ignored) {

    /**
     * The view of a scan.
     *
     * @param targets per target id: its name and vendor (only targets with a known driver count)
     */
    static DriversView of(
        DriverRegistry.Scan scan, Map<UUID, TargetHealth> health, Map<UUID, String[]> targets) {
      Map<String, List<UsedByView>> used = new LinkedHashMap<>();
      health.forEach(
          (id, h) -> {
            String[] t = targets.get(id);
            if (h.driverId() != null && t != null) {
              used.computeIfAbsent(t[1] + ":" + h.driverId(), k -> new ArrayList<>())
                  .add(new UsedByView(id.toString(), t[0]));
            }
          });
      List<VendorDriversView> vendors = new ArrayList<>();
      for (var vendor : io.argos.server.entity.api.DatabaseIdentity.Vendor.values()) {
        List<CandidateView> cs = new ArrayList<>();
        boolean shipped = false;
        for (DriverRegistry.Candidate c : scan.of(vendor)) {
          shipped |= DriverRegistry.SHIPPED.equals(c.id());
          cs.add(
              new CandidateView(
                  c.id(),
                  c.source(),
                  c.driverClass(),
                  c.version(),
                  c.supportedServers(),
                  c.jar() == null ? null : JarView.of(c.jar()),
                  c.helpers().stream().map(JarView::of).toList(),
                  c.usable(),
                  c.reason(),
                  c.detail(),
                  List.copyOf(used.getOrDefault(vendor.key() + ":" + c.id(), List.of()))));
        }
        vendors.add(new VendorDriversView(vendor.key(), shipped, cs));
      }
      return new DriversView(
          scan.directory(),
          scan.directoryState(),
          millis(scan.scannedAt()),
          vendors,
          scan.ignored().stream().map(JarView::of).toList());
    }
  }

  /** One collection item of the catalog. */
  record ItemCatalogView(
      String id,
      List<String> vendors,
      @JsonProperty("default_interval_seconds") long defaultIntervalSeconds,
      @JsonProperty("minimum_interval_seconds") long minimumIntervalSeconds,
      @JsonProperty("enabled_by_default") boolean enabledByDefault,
      @Schema(description = "false: always collected (the connection item)") boolean optional) {

    static ItemCatalogView of(CollectionItem i) {
      return new ItemCatalogView(
          i.id(),
          i.vendors().stream().map(v -> v.key()).sorted().toList(),
          i.defaultInterval().toSeconds(),
          i.minimumInterval().toSeconds(),
          i.enabledByDefault(),
          i.optional());
    }
  }
}

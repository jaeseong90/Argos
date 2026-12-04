/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.admin.heapdumps;

import io.argos.server.api.Envelope;
import io.argos.server.api.apps.AppScope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosAudit;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.artifacts.HeapDumpService;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.ObjectAccessPolicy;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.config.ArgosProperties;
import io.argos.server.storage.postgres.heapdump.HeapDumpRepository.HeapDumpRow;
import io.argos.server.web.security.RateLimitBucket;
import io.argos.server.web.security.RateLimited;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The heap dump API (14 §4.10, 16 §5.8, ADR-0010 C-282 (3), SEC-94): the heap dumps of an instance,
 * one heap dump, its decrypted download and its deletion. Administrators only, within their
 * application scope (another application's heap dump is 404, ADR-0010 C-276); a dump is requested
 * through {@code POST /instances/{instanceId}/commands} with {@code type = heap_dump}. Every {@code
 * /api/**} response is {@code Cache-Control: no-store}; the download sets it again.
 */
@RestController
@RequiresRole(Role.ADMIN)
public class HeapDumpsController {

  /** Heap dumps listed by default. */
  static final int DEFAULT_LIST = 20;

  /** Heap dumps listed at most. */
  static final int MAX_LIST = 100;

  private final HeapDumpService heapDumps;
  private final AppScope scope;
  private final int retentionDays;

  public HeapDumpsController(
      HeapDumpService heapDumps, AppScope scope, ArgosProperties properties) {
    this.heapDumps = heapDumps;
    this.scope = scope;
    this.retentionDays = properties.retention().heapDumpsDays();
  }

  /** The heap dumps of an instance. */
  @GetMapping("/api/v1/instances/{instanceId}/heap-dumps")
  @Operation(
      operationId = "heap_dumps_list",
      summary = "Heap dumps of an instance",
      description =
          "The newest heap dumps of the instance (limit default 20, at most 100) with their state"
              + " (requested, dumping, uploading with progress, available, too_large, failed with"
              + " error_code, deleted, expired) and the storage figures (used_bytes,"
              + " max_total_bytes, retention_days). Administrators only, within their application"
              + " scope (404 otherwise).")
  @ArgosLimits(rowsMax = MAX_LIST, timeoutS = 10)
  @ArgosSource({"postgres:heap_dumps"})
  public Envelope<HeapDumpDtos.HeapDumpList> list(
      @PathVariable("instanceId") int instanceId,
      @Parameter(description = "Rows, at most 100 (default 20)")
          @RequestParam(value = "limit", required = false)
          Integer limit) {
    int n = limit == null ? DEFAULT_LIST : limit;
    if (n < 1 || n > MAX_LIST) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED).detail("limit", "out_of_range");
    }
    scope.checkInstance(instanceId);
    return Envelope.of(
        new HeapDumpDtos.HeapDumpList(
            heapDumps.list(instanceId, n).stream().map(HeapDumpDtos.HeapDumpView::of).toList(),
            heapDumps.usedBytes(),
            heapDumps.maxTotalBytes(),
            retentionDays));
  }

  /** One heap dump. */
  @GetMapping("/api/v1/heap-dumps/{commandId}")
  @Operation(
      operationId = "heap_dumps_get",
      summary = "A heap dump",
      description =
          "One heap dump by its command id (UUIDv4). Administrators only, 404 outside"
              + " their application scope.")
  @ArgosLimits(timeoutS = 10)
  @ArgosSource({"postgres:heap_dumps"})
  public Envelope<HeapDumpDtos.HeapDumpView> get(@PathVariable("commandId") String commandId) {
    return Envelope.of(HeapDumpDtos.HeapDumpView.of(scoped(commandId)));
  }

  /** The decrypted heap dump. */
  @GetMapping("/api/v1/heap-dumps/{commandId}/download")
  @RateLimited(RateLimitBucket.HEAVY)
  @ArgosAudit(AuditEvent.HEAP_DUMP_DOWNLOADED)
  @Operation(
      operationId = "heap_dumps_download",
      summary = "Download a heap dump",
      description =
          "The available heap dump, decrypted while it streams, as a gzip-compressed HPROF file"
              + " (application/gzip, Content-Disposition attachment *.hprof.gz, Cache-Control"
              + " no-store). Open it in Eclipse MAT or VisualVM; it holds every value the"
              + " application had in memory (passwords, tokens, personal data). Recorded as"
              + " HEAP_DUMP_DOWNLOADED. 409 invalid_state unless available, 409"
              + " secret_unavailable without the master key of its data key.",
      responses =
          @ApiResponse(
              responseCode = "200",
              description = "The .hprof.gz file",
              content =
                  @Content(
                      mediaType = "application/gzip",
                      schema = @Schema(type = "string", format = "binary"))))
  @ArgosLimits(timeoutS = 3600)
  @ArgosSource({"postgres:heap_dumps", "file:artifacts"})
  public void download(
      @PathVariable("commandId") String commandId,
      HttpServletRequest request,
      HttpServletResponse response)
      throws IOException {
    HeapDumpRow row = scoped(commandId);
    ArgosPrincipal principal = principal();
    HeapDumpService.Download download =
        heapDumps.download(row.commandId(), Actor.user(principal, request));
    response.setStatus(HttpServletResponse.SC_OK);
    response.setContentType("application/gzip");
    response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    response.setHeader(
        HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + download.fileName() + "\"");
    response.setHeader("X-Content-Type-Options", "nosniff");
    Long size = row.storedBytes();
    if (size != null) {
      response.setContentLengthLong(size);
    }
    try (InputStream in = download.content()) {
      OutputStream out = response.getOutputStream();
      in.transferTo(out);
      out.flush();
    }
  }

  /** Deletes a heap dump. */
  @DeleteMapping("/api/v1/heap-dumps/{commandId}")
  @ArgosAudit(AuditEvent.HEAP_DUMP_DELETED)
  @Operation(
      operationId = "heap_dumps_delete",
      summary = "Delete a heap dump",
      description =
          "Deletes the stored file and its data key of an available, too_large or failed heap"
              + " dump; the record stays as deleted. 409 invalid_state while it is requested,"
              + " dumping or uploading, or when already deleted or expired. Recorded as"
              + " HEAP_DUMP_DELETED.")
  @ArgosLimits(timeoutS = 10)
  @ArgosSource({"postgres:heap_dumps", "file:artifacts"})
  public Envelope<HeapDumpDtos.HeapDumpView> delete(
      @PathVariable("commandId") String commandId, HttpServletRequest request) {
    HeapDumpRow row = scoped(commandId);
    ArgosPrincipal principal = principal();
    return Envelope.of(
        HeapDumpDtos.HeapDumpView.of(
            heapDumps.delete(row.commandId(), principal.userId(), Actor.user(principal, request))));
  }

  /** The heap dump of {@code commandId} when its instance is in the user's scope (404 else). */
  private HeapDumpRow scoped(String commandId) {
    UUID id = ObjectAccessPolicy.requireUuidV4(commandId, "commandId");
    HeapDumpRow row = heapDumps.find(id);
    if (!scope.visible(row.appId())) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    scope.checkInstance(row.instanceId());
    return row;
  }

  private static ArgosPrincipal principal() {
    return ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
  }
}

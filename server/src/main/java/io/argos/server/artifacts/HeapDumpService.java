/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.artifacts;

import com.google.protobuf.ByteString;
import io.argos.proto.v1.ArtifactHeader;
import io.argos.proto.v1.ArtifactKind;
import io.argos.proto.v1.ArtifactTrailer;
import io.argos.server.admin.command.CommandHooks;
import io.argos.server.admin.command.CommandKind;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import io.argos.server.collector.api.ArtifactReceiver;
import io.argos.server.secrets.EnvelopeCipher;
import io.argos.server.secrets.SecretField;
import io.argos.server.secrets.SecretUnavailableException;
import io.argos.server.storage.postgres.heapdump.HeapDumpRepository;
import io.argos.server.storage.postgres.heapdump.HeapDumpRepository.HeapDumpRow;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Heap dumps (F-A39, ADR-0010 C-282 (3), SEC-94): the {@code heap_dumps} record beside each {@code
 * HEAP_DUMP} command ({@link CommandHooks}), the {@code UploadArtifact} intake ({@link
 * ArtifactReceiver}), the decrypting download, the delete and the retention.
 *
 * <p><b>States.</b> {@code requested} (command queued) → {@code dumping} (the agent answered OK) →
 * {@code uploading} (the agent's call claimed the row) → {@code available}; or {@code failed} (the
 * command ended badly, no upload within {@value #UPLOAD_WAIT_MINUTES} minutes, the upload broke,
 * was refused or timed out, the server restarted during it), {@code too_large} (over the agent's
 * {@code diagnostics.heap-dump.max-bytes}: the file stays on the application server), {@code
 * deleted}, {@code expired} ({@code argos.retention.heap-dumps-days} after the upload).
 *
 * <p><b>Uploads.</b> Accepted only for a row of the calling session's instance that waits for its
 * upload ({@code requested} or {@code dumping}), once per command id; refused when the stored files
 * already reach {@code argos.artifacts.max-total-bytes} or would pass it, beyond {@value
 * #MAX_ARTIFACT_BYTES} bytes per artifact, and when the trailer's size or SHA-256 differ from what
 * arrived. Data is encrypted while it arrives ({@link SegmentedAead}) into {@code
 * <id>.argos-artifact.part} (0600 on POSIX, the directory 0700) and renamed when complete; the
 * plaintext never touches the disk. The random data key is stored only wrapped by the master key
 * ({@link SecretField#HEAP_DUMP_KEY}); {@code argos-admin secrets rekey} re-wraps it, the file is
 * never re-encrypted.
 *
 * <p><b>Threads.</b> Upload methods run on the call's gRPC thread, serialized per call; the
 * accounting of the stored bytes is shared ({@link AtomicLong}). Nothing here logs content.
 */
public class HeapDumpService implements CommandHooks, ArtifactReceiver {

  /** Bytes of one artifact at most (the agent's own cap is 2 GiB by default and at most). */
  public static final long MAX_ARTIFACT_BYTES = 2L << 30;

  /** Minutes a requested heap dump waits for its upload before it fails ({@code no_upload}). */
  public static final long UPLOAD_WAIT_MINUTES = 15;

  /** The suffix of a stored file. */
  static final String SUFFIX = ".argos-artifact";

  /** The suffix of a file being written. */
  static final String PART = ".part";

  private static final long PROGRESS_EVERY_NANOS = Duration.ofSeconds(2).toNanos();
  private static final Pattern UUID_V4 =
      Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
  private static final Logger LOG = LoggerFactory.getLogger(HeapDumpService.class);

  /** A heap dump being downloaded: its record and the decrypted {@code .hprof.gz} bytes. */
  public record Download(HeapDumpRow row, String fileName, InputStream content) {}

  private final HeapDumpRepository repository;
  private final EnvelopeCipher cipher;
  private final AuditService audit;
  private final Clock clock;
  private final Path dir;
  private final long maxTotalBytes;
  private final Duration retention;
  private final Duration rowRetention;
  private final MeterRegistry meters;
  private final SecureRandom random = new SecureRandom();
  private final AtomicLong usedBytes = new AtomicLong();
  private final Map<UUID, Active> active = new ConcurrentHashMap<>();

  /**
   * @param dir {@code argos.artifacts.dir}
   * @param maxTotalBytes {@code argos.artifacts.max-total-bytes}
   * @param retention {@code argos.retention.heap-dumps-days}
   * @param rowRetention how long final rows stay ({@code argos.retention.command-results})
   */
  public HeapDumpService(
      HeapDumpRepository repository,
      EnvelopeCipher cipher,
      AuditService audit,
      Clock clock,
      Path dir,
      long maxTotalBytes,
      Duration retention,
      Duration rowRetention,
      MeterRegistry meters) {
    this.repository = Objects.requireNonNull(repository, "repository");
    this.cipher = Objects.requireNonNull(cipher, "cipher");
    this.audit = Objects.requireNonNull(audit, "audit");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.dir = Objects.requireNonNull(dir, "dir");
    this.maxTotalBytes = maxTotalBytes;
    this.retention = retention;
    this.rowRetention = rowRetention;
    this.meters = Objects.requireNonNull(meters, "meters");
  }

  // --- start -----------------------------------------------------------------------------------

  /**
   * Creates the directory (0700 on POSIX) and counts the stored bytes. No database access: the
   * schema may not be migrated yet; the first {@link #retention()} run fails the uploads a previous
   * process left running ({@code server_restarted}) and deletes the files of no available heap
   * dump.
   */
  public void start() {
    try {
      Files.createDirectories(dir);
      restrict(dir, "rwx------");
    } catch (IOException e) {
      LOG.warn("The heap dump directory could not be prepared: {}", e.getClass().getSimpleName());
      return;
    }
    usedBytes.set(storedBytesOnDisk());
  }

  // --- command hooks ---------------------------------------------------------------------------

  @Override
  public void beforeIssue(CommandKind kind, int instanceId) {
    if (kind != CommandKind.HEAP_DUMP) {
      return;
    }
    if (usedBytes.get() >= maxTotalBytes) {
      throw new ApiException(ErrorCode.INVALID_STATE, "The heap dump storage is full")
          .detail("artifacts", "storage_full");
    }
    if (!Files.isDirectory(dir) || !Files.isWritable(dir)) {
      throw new ApiException(ErrorCode.STORAGE_UNAVAILABLE, "The heap dump directory is missing")
          .detail("artifacts", "storage_unavailable");
    }
  }

  @Override
  public void issued(
      CommandKind kind, UUID commandId, int instanceId, UUID requestedBy, Actor actor, Instant at) {
    if (kind != CommandKind.HEAP_DUMP) {
      return;
    }
    int appId = repository.appOf(instanceId).orElse(0);
    if (appId == 0) {
      return;
    }
    repository.insert(commandId, appId, instanceId, requestedBy, at);
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("instance_id", instanceId);
    after.put("app_id", appId);
    audit.record(
        AuditEvent.HEAP_DUMP_REQUESTED,
        actor,
        target(commandId),
        AuditResult.success(),
        null,
        after);
    meters.counter("argos.heap.dumps", "outcome", "requested").increment();
  }

  @Override
  public void ended(
      CommandKind kind,
      UUID commandId,
      int instanceId,
      String status,
      @Nullable String code,
      Instant at) {
    if (kind != CommandKind.HEAP_DUMP) {
      return;
    }
    if ("DONE".equals(status)) {
      repository.markDumping(commandId);
      return;
    }
    if (repository.failBeforeUpload(commandId, code == null ? "agent_failed" : code, at)) {
      meters.counter("argos.heap.dumps", "outcome", "failed").increment();
    }
  }

  // --- uploads ---------------------------------------------------------------------------------

  @Override
  public Upload start(int appId, int instanceId, ArtifactHeader header) throws Refusal {
    String id = header.getCommandId();
    if (header.getKind() != ArtifactKind.ARTIFACT_KIND_HEAP_DUMP
        || !"gzip".equals(header.getContentEncoding())
        || !UUID_V4.matcher(id).matches()) {
      throw new Refusal("INVALID_ARGUMENT", "invalid_upload", "The artifact header is invalid");
    }
    UUID commandId = UUID.fromString(id);
    if (usedBytes.get() >= maxTotalBytes) {
      // The row is not claimed yet (it may be another instance's): it fails as no_upload later.
      throw new Refusal("RESOURCE_EXHAUSTED", "storage_full", "The artifact storage is full");
    }
    byte[] key = SegmentedAead.newKey(random);
    String envelope;
    try {
      envelope = SecretField.HEAP_DUMP_KEY.encrypt(cipher, key, id);
    } catch (SecretUnavailableException e) {
      Arrays.fill(key, (byte) 0);
      throw new Refusal("FAILED_PRECONDITION", "secret_unavailable", "No master key is loaded");
    }
    String fileName = id + SUFFIX;
    Instant now = clock.instant();
    if (!repository.startUpload(
        commandId,
        instanceId,
        Math.max(0L, header.getSourceBytes()),
        SecretField.stored(envelope),
        fileName,
        now)) {
      Arrays.fill(key, (byte) 0);
      throw new Refusal(
          "FAILED_PRECONDITION",
          "no_pending_command",
          "No heap dump of this instance waits for this upload");
    }
    Path part = dir.resolve(fileName + PART);
    OutputStream out;
    try {
      Files.deleteIfExists(part);
      Files.createFile(part);
      restrict(part, "rw-------");
      out =
          SegmentedAead.encrypt(
              new BufferedOutputStream(
                  Files.newOutputStream(part, StandardOpenOption.WRITE), 1 << 16),
              key,
              id,
              random);
    } catch (IOException e) {
      Arrays.fill(key, (byte) 0);
      deleteQuietly(part);
      repository.markFailed(commandId, "upload_failed", now);
      throw new Refusal("INTERNAL", "upload_failed", "The artifact file could not be created");
    } finally {
      Arrays.fill(key, (byte) 0);
    }
    Active upload = new Active(commandId, part, fileName, out);
    active.put(commandId, upload);
    meters.counter("argos.heap.dumps", "outcome", "upload_started").increment();
    return upload;
  }

  /** One running upload (its call's thread). */
  private final class Active implements Upload {
    final UUID commandId;
    final Path part;
    final String fileName;
    final OutputStream out;
    final MessageDigest digest = sha256();
    long bytes;
    long sourceOffset;
    long lastProgressNanos = System.nanoTime();
    volatile long lastActivity = System.nanoTime();
    boolean done;

    Active(UUID commandId, Path part, String fileName, OutputStream out) {
      this.commandId = commandId;
      this.part = part;
      this.fileName = fileName;
      this.out = out;
    }

    @Override
    public long lastActivityNanos() {
      return lastActivity;
    }

    @Override
    public void data(ByteString data, long offset) throws Refusal {
      lastActivity = System.nanoTime();
      int n = data.size();
      if (bytes + n > MAX_ARTIFACT_BYTES) {
        end("too_large_for_server");
        throw new Refusal(
            "RESOURCE_EXHAUSTED", "too_large_for_server", "The artifact passes 2 GiB");
      }
      if (usedBytes.addAndGet(n) > maxTotalBytes) {
        usedBytes.addAndGet(-n);
        end("storage_full");
        throw new Refusal("RESOURCE_EXHAUSTED", "storage_full", "The artifact storage is full");
      }
      try {
        data.writeTo(out);
      } catch (IOException e) {
        usedBytes.addAndGet(-n);
        end("upload_failed");
        throw new Refusal("INTERNAL", "upload_failed", "The artifact could not be written");
      }
      for (var buffer : data.asReadOnlyByteBufferList()) {
        digest.update(buffer);
      }
      bytes += n;
      sourceOffset = Math.max(sourceOffset, offset);
      long now = System.nanoTime();
      if (now - lastProgressNanos >= PROGRESS_EVERY_NANOS) {
        lastProgressNanos = now;
        try {
          repository.progress(commandId, sourceOffset);
        } catch (RuntimeException e) {
          // Progress is informative; the upload goes on.
        }
      }
    }

    @Override
    public long finish(ArtifactTrailer trailer) throws Refusal {
      lastActivity = System.nanoTime();
      Instant now = clock.instant();
      return switch (trailer.getEnd()) {
        case ARTIFACT_END_COMPLETE -> complete(trailer, now);
        case ARTIFACT_END_TOO_LARGE -> {
          discard();
          repository.markTooLarge(
              commandId,
              trailer.getLocalPath().isEmpty() ? null : cut(trailer.getLocalPath()),
              now);
          meters.counter("argos.heap.dumps", "outcome", "too_large").increment();
          yield 0L;
        }
        case ARTIFACT_END_FAILED -> {
          discard();
          repository.markFailed(commandId, "dump_failed", now);
          meters.counter("argos.heap.dumps", "outcome", "failed").increment();
          yield 0L;
        }
        default -> throw refuse("invalid_upload", "The artifact trailer is invalid");
      };
    }

    /** A complete upload: checked against the trailer, renamed, recorded as available. */
    private long complete(ArtifactTrailer trailer, Instant now) throws Refusal {
      String sha = HexFormat.of().formatHex(digest.digest());
      String claimed = HexFormat.of().formatHex(trailer.getSha256().toByteArray());
      if (trailer.getEncodedBytes() != bytes || !sha.equals(claimed)) {
        throw refuse("invalid_upload", "The artifact size or SHA-256 differs from the trailer");
      }
      Path stored = dir.resolve(fileName);
      try {
        out.close();
        move(part, stored);
      } catch (IOException e) {
        end("upload_failed");
        throw new Refusal("INTERNAL", "upload_failed", "The artifact could not be stored");
      }
      done = true;
      active.remove(commandId);
      // The accounting holds the plaintext bytes so far; the file is a little larger.
      long storedSize = sizeOf(stored);
      usedBytes.addAndGet(storedSize - bytes);
      String path = trailer.getLocalPath().isEmpty() ? null : cut(trailer.getLocalPath());
      if (!repository.markAvailable(commandId, bytes, sha, path, now, now.plus(retention))) {
        deleteQuietly(stored);
        usedBytes.addAndGet(-storedSize);
        throw new Refusal(
            "FAILED_PRECONDITION", "no_pending_command", "The heap dump is no longer pending");
      }
      meters.counter("argos.heap.dumps", "outcome", "available").increment();
      return bytes;
    }

    /** Ends the upload with {@code code} and returns the INVALID_ARGUMENT refusal to throw. */
    private Refusal refuse(String code, String description) {
      end(code);
      return new Refusal("INVALID_ARGUMENT", code, description);
    }

    @Override
    public void abort(String code) {
      end(code);
    }

    /** Discards the upload and fails the row with {@code code}. */
    private void end(String code) {
      if (done) {
        return;
      }
      discard();
      try {
        repository.markFailed(commandId, code, clock.instant());
      } catch (RuntimeException e) {
        LOG.warn("A heap dump could not be marked failed: {}", e.getClass().getSimpleName());
      }
      meters.counter("argos.heap.dumps", "outcome", "failed").increment();
    }

    private void discard() {
      if (done) {
        return;
      }
      done = true;
      active.remove(commandId);
      try {
        out.close();
      } catch (IOException e) {
        // the file is deleted below
      }
      usedBytes.addAndGet(-bytes);
      deleteQuietly(part);
    }
  }

  // --- administrator API -------------------------------------------------------------------------

  /** The newest heap dumps of an instance. */
  public List<HeapDumpRow> list(int instanceId, int limit) {
    return repository.listByInstance(instanceId, limit);
  }

  /** One heap dump. */
  public HeapDumpRow find(UUID commandId) {
    return repository.find(commandId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
  }

  /**
   * Opens the decrypted {@code .hprof.gz} of an available heap dump and audits {@code
   * HEAP_DUMP_DOWNLOADED} (16 §5.8, SEC-94).
   *
   * @throws ApiException 404, 409 {@code invalid_state} when it is not available, 409 {@code
   *     secret_unavailable} without the master key of its data key, 503 when the file is missing
   */
  public Download download(UUID commandId, Actor actor) {
    HeapDumpRow row = find(commandId);
    if (!HeapDumpRepository.AVAILABLE.equals(row.status()) || row.fileName() == null) {
      throw new ApiException(ErrorCode.INVALID_STATE, "The heap dump is not available")
          .detail("status", row.status());
    }
    byte[] envelope =
        repository.keyOf(commandId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    byte[] key;
    try {
      key =
          SecretField.HEAP_DUMP_KEY.decrypt(
              cipher, SecretField.envelope(envelope), commandId.toString());
    } catch (SecretUnavailableException e) {
      throw new ApiException(ErrorCode.SECRET_UNAVAILABLE);
    }
    InputStream content;
    try {
      content =
          SegmentedAead.decrypt(
              new BufferedInputStream(Files.newInputStream(dir.resolve(row.fileName())), 1 << 16),
              key,
              commandId.toString());
    } catch (IOException e) {
      throw new ApiException(ErrorCode.STORAGE_UNAVAILABLE, "The heap dump file is unreadable");
    } finally {
      Arrays.fill(key, (byte) 0);
    }
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("instance_id", row.instanceId());
    after.put("app_id", row.appId());
    after.put("bytes", row.storedBytes());
    audit.record(
        AuditEvent.HEAP_DUMP_DOWNLOADED,
        actor,
        target(commandId),
        AuditResult.success(),
        null,
        after);
    return new Download(row, downloadName(row), content);
  }

  /**
   * Deletes a final heap dump (its file and data key) and audits {@code HEAP_DUMP_DELETED}.
   *
   * @throws ApiException 404, 409 {@code invalid_state} while it is requested, dumping or
   *     uploading, or already deleted or expired
   */
  public HeapDumpRow delete(UUID commandId, @Nullable UUID by, Actor actor) {
    HeapDumpRow row = find(commandId);
    if (!repository.markDeleted(commandId, by, clock.instant())) {
      throw new ApiException(ErrorCode.INVALID_STATE, "The heap dump cannot be deleted now")
          .detail("status", row.status());
    }
    if (row.fileName() != null) {
      Path file = dir.resolve(row.fileName());
      long size = sizeOf(file);
      if (deleteQuietly(file)) {
        usedBytes.addAndGet(-size);
      }
    }
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("instance_id", row.instanceId());
    after.put("app_id", row.appId());
    after.put("status", row.status());
    audit.record(
        AuditEvent.HEAP_DUMP_DELETED, actor, target(commandId), AuditResult.success(), null, after);
    return find(commandId);
  }

  /** Stored bytes of the heap dump files now. */
  public long usedBytes() {
    return usedBytes.get();
  }

  /** {@code argos.artifacts.max-total-bytes}. */
  public long maxTotalBytes() {
    return maxTotalBytes;
  }

  // --- retention -------------------------------------------------------------------------------

  /**
   * The periodic run: expires available heap dumps whose time is up (file and key removed), fails
   * the requests without an upload for {@value #UPLOAD_WAIT_MINUTES} minutes ({@code no_upload}),
   * deletes files that belong to no available heap dump and final rows older than the command
   * retention. Public for tests that move the clock.
   */
  public void retention() {
    Instant now = clock.instant();
    try {
      for (UUID id : repository.dueForExpiry(now)) {
        HeapDumpRow row = repository.find(id).orElse(null);
        if (row == null || !repository.markExpired(id, now)) {
          continue;
        }
        if (row.fileName() != null) {
          Path file = dir.resolve(row.fileName());
          long size = sizeOf(file);
          if (deleteQuietly(file)) {
            usedBytes.addAndGet(-size);
          }
        }
        meters.counter("argos.heap.dumps", "outcome", "expired").increment();
      }
      for (UUID id : repository.uploading()) {
        // An upload this process does not run: the server restarted during it.
        if (!active.containsKey(id) && repository.markFailed(id, "server_restarted", now)) {
          meters.counter("argos.heap.dumps", "outcome", "failed").increment();
        }
      }
      for (UUID id : repository.waitingSince(now.minus(Duration.ofMinutes(UPLOAD_WAIT_MINUTES)))) {
        if (!active.containsKey(id) && repository.failBeforeUpload(id, "no_upload", now)) {
          meters.counter("argos.heap.dumps", "outcome", "failed").increment();
        }
      }
      removeOrphans();
      int deleted = repository.deleteOlderThan(now.minus(rowRetention));
      if (deleted > 0) {
        LOG.info("Deleted {} old heap dump records", deleted);
      }
    } catch (RuntimeException e) {
      LOG.warn("The heap dump retention failed: {}", e.getClass().getSimpleName());
    }
    usedBytes.set(storedBytesOnDisk());
  }

  /** Deletes stored files that belong to no available heap dump and no running upload. */
  private void removeOrphans() {
    Set<String> keep = new HashSet<>(repository.availableFiles());
    for (Active a : active.values()) {
      keep.add(a.part.getFileName().toString());
    }
    try (DirectoryStream<Path> files = Files.newDirectoryStream(dir)) {
      for (Path file : files) {
        String name = file.getFileName().toString();
        if ((name.endsWith(SUFFIX) || name.endsWith(SUFFIX + PART)) && !keep.contains(name)) {
          deleteQuietly(file);
        }
      }
    } catch (IOException e) {
      LOG.warn("The heap dump directory could not be listed: {}", e.getClass().getSimpleName());
    }
  }

  private long storedBytesOnDisk() {
    long total = 0;
    try (DirectoryStream<Path> files = Files.newDirectoryStream(dir)) {
      for (Path file : files) {
        total += sizeOf(file);
      }
    } catch (IOException e) {
      return usedBytes.get();
    }
    for (Active a : active.values()) {
      total += a.bytes - sizeOf(a.part);
    }
    return Math.max(0L, total);
  }

  // --- helpers ---------------------------------------------------------------------------------

  /** {@code heapdump-<instance>-<yyyyMMdd-HHmmss>Z.hprof.gz} (instance name sanitized). */
  public static String downloadName(HeapDumpRow row) {
    String instance =
        row.instanceName() == null ? "instance-" + row.instanceId() : row.instanceName();
    String safe = instance.replaceAll("[^A-Za-z0-9._-]", "_");
    if (safe.length() > 64) {
      safe = safe.substring(0, 64);
    }
    Instant at = row.completedAt() != null ? row.completedAt() : row.requestedAt();
    String time =
        java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT)
            .withZone(java.time.ZoneOffset.UTC)
            .format(at);
    return "heapdump-" + safe + "-" + time + "Z.hprof.gz";
  }

  private static Target target(UUID commandId) {
    return new Target("heap_dump", commandId.toString(), null);
  }

  private static String cut(String path) {
    return path.length() > 4096 ? path.substring(0, 4096) : path;
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void move(Path from, Path to) throws IOException {
    try {
      Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (AtomicMoveNotSupportedException e) {
      Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
    }
  }

  private static long sizeOf(Path file) {
    try {
      return Files.size(file);
    } catch (IOException e) {
      return 0L;
    }
  }

  private static boolean deleteQuietly(Path file) {
    try {
      return Files.deleteIfExists(file);
    } catch (IOException e) {
      LOG.warn("A heap dump file could not be deleted yet: {}", e.getClass().getSimpleName());
      return false;
    }
  }

  /** Owner-only permissions on POSIX file systems; nothing elsewhere. */
  static void restrict(Path path, String permissions) throws IOException {
    try {
      Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions));
    } catch (UnsupportedOperationException e) {
      // Windows: the data directory's ACL applies.
    }
  }
}

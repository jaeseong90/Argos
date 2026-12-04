/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.testing.collector;

import java.nio.file.Path;
import java.time.Instant;

/**
 * One {@code UploadArtifact} call the {@link FakeCollector} received (ADR-0010 C-282 (3)): the
 * header, the data written to {@link #file()} as it arrived, and the trailer.
 *
 * @param commandId {@code ArtifactHeader.command_id}
 * @param kind {@code ArtifactKind} name
 * @param contentEncoding {@code gzip}
 * @param sourceBytes {@code ArtifactHeader.source_bytes}
 * @param fileName {@code ArtifactHeader.file_name}
 * @param file the received data (the encoded artifact), deleted when the collector closes
 * @param bytes data bytes received
 * @param dataMessages {@code ArtifactData} messages received
 * @param largestMessage the largest {@code ArtifactData.data}
 * @param lastSourceOffset the last {@code ArtifactData.source_offset}
 * @param end {@code ArtifactEnd} name of the trailer, or {@code NONE} when the call ended without
 *     one (cancelled, broken)
 * @param encodedBytes {@code ArtifactTrailer.encoded_bytes}
 * @param sha256 {@code ArtifactTrailer.sha256}, 64 hex characters or empty
 * @param localPath {@code ArtifactTrailer.local_path}
 * @param detail {@code ArtifactTrailer.detail}
 * @param firstDataAt when the first data message arrived (null when none)
 * @param lastDataAt when the last data message arrived (null when none)
 */
public record ReceivedArtifact(
    String commandId,
    String kind,
    String contentEncoding,
    long sourceBytes,
    String fileName,
    Path file,
    long bytes,
    int dataMessages,
    int largestMessage,
    long lastSourceOffset,
    String end,
    long encodedBytes,
    String sha256,
    String localPath,
    String detail,
    Instant firstDataAt,
    Instant lastDataAt) {}

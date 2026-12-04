/* SPDX-License-Identifier: Apache-2.0 */

/**
 * Stored diagnostic artifacts (ADR-0010 C-282 (3), F-A39, SEC-94): heap dumps uploaded by agents
 * over {@code UploadArtifact}, kept encrypted under {@code argos.artifacts.dir} ({@link
 * io.argos.server.artifacts.SegmentedAead}: AES-256-GCM in segments with a random key per artifact
 * wrapped by the master key), their lifecycle beside the {@code HEAP_DUMP} command ({@link
 * io.argos.server.artifacts.HeapDumpService}), the decrypting download and the retention.
 */
package io.argos.server.artifacts;

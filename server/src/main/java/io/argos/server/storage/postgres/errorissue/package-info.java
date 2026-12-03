/* SPDX-License-Identifier: Apache-2.0 */

/**
 * PostgreSQL access to {@code error_issue_status} and {@code error_issue_history} (V016): the issue
 * status of error groups (open, resolved with an optional version, ignored) and its changes
 * (ADR-0010 C-266, 15 §9.7) through {@link
 * io.argos.server.storage.postgres.errorissue.ErrorIssueRepository}.
 *
 * <p>Owner: C-266 (error issue status and regression).
 */
package io.argos.server.storage.postgres.errorissue;

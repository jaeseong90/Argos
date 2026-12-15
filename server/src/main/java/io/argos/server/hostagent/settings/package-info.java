/* SPDX-License-Identifier: Apache-2.0 */

/**
 * The remote collection settings of the host agent (docs/27 section 3.3.11, ADR-0011 C-342, C-343
 * (5), C-344 (2)): collection profiles (option lines in the syntax of {@code install.sh}, checked
 * with its rules), their assignment to hosts and host tokens, the settings endpoints the host's
 * sync script calls with its host token, and the sync state of every host.
 *
 * <p>Owner: HA-SETTINGS lane.
 */
package io.argos.server.hostagent.settings;

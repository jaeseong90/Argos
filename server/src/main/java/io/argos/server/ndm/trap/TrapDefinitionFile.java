/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

import java.util.List;
import java.util.Objects;

/**
 * One parsed {@code ndm/traps/<group>.yaml} file.
 *
 * @param group the group (= the file name without {@code .yaml})
 * @param traps the definitions in file order
 */
public record TrapDefinitionFile(String group, List<TrapDefinition> traps) {

  /** Checks and copies. */
  public TrapDefinitionFile {
    Objects.requireNonNull(group, "group");
    traps = List.copyOf(traps);
  }
}

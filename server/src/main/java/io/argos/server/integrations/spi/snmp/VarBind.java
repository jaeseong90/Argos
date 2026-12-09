/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.snmp;

import java.util.Objects;

/**
 * One variable binding of a response.
 *
 * @param oid the instance OID
 * @param value its value ({@link SnmpValue#isException()} when the device has none)
 */
public record VarBind(Oid oid, SnmpValue value) {

  /** Checks the parts. */
  public VarBind {
    Objects.requireNonNull(oid, "oid");
    Objects.requireNonNull(value, "value");
  }
}

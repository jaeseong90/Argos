/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.snmp4j.trap;

import io.argos.server.ndm.trap.TrapLimits;
import java.util.ArrayDeque;
import java.util.function.LongSupplier;
import org.snmp4j.mp.SnmpConstants;
import org.snmp4j.security.UsmTimeEntry;
import org.snmp4j.security.UsmTimeTable;
import org.snmp4j.smi.OctetString;

/**
 * The USM time table of the trap listener (docs/24 section 8.2, SEC-123): the engines of v3 trap
 * senders are tracked without SNMP4J's per-eviction warning, at most {@link
 * TrapLimits#ENGINES_TRACKED} (oldest first out), and at most {@link
 * TrapLimits#LOCALIZATIONS_PER_SECOND} new engines a second are taken in; others are refused as
 * unknown engines (counted {@code auth_failed}). Argos's own engine (the authoritative engine of
 * informs) is never added.
 */
final class TrapTimeTable extends UsmTimeTable {

  private static final long serialVersionUID = 1L;

  private final OctetString local;
  private final transient ArrayDeque<OctetString> order = new ArrayDeque<>();
  private final transient RateLimit newEngines;
  private final int max;

  TrapTimeTable(OctetString localEngineId, int engineBoots, LongSupplier nanos, int max) {
    super(localEngineId, engineBoots);
    this.local = localEngineId;
    this.newEngines =
        new RateLimit(
            nanos, TrapLimits.LOCALIZATIONS_PER_SECOND, (int) TrapLimits.LOCALIZATIONS_PER_SECOND);
    this.max = max;
  }

  @Override
  public synchronized int checkEngineID(
      OctetString engineID, boolean discoveryAllowed, int engineBoots, int engineTime) {
    if (local.equals(engineID) || getEntry(engineID) != null) {
      return SnmpConstants.SNMPv3_USM_OK;
    }
    if (!discoveryAllowed || engineID.length() < 5 || engineID.length() > 32) {
      return SnmpConstants.SNMPv3_USM_UNKNOWN_ENGINEID;
    }
    if (!newEngines.tryTake()) {
      return SnmpConstants.SNMPv3_USM_UNKNOWN_ENGINEID;
    }
    while (order.size() >= max) {
      removeEntry(order.pollFirst());
    }
    OctetString id = new OctetString(engineID.getValue());
    addEntry(new UsmTimeEntry(id, engineBoots, engineTime));
    order.addLast(id);
    return SnmpConstants.SNMPv3_USM_OK;
  }

  /** Engines tracked now. */
  synchronized int tracked() {
    return order.size();
  }
}

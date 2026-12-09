/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.snmp;

import java.util.List;

/**
 * The SNMP side of one device for an item run (docs/24 sections 2.2, 5.3). Read only: GET, GETNEXT
 * and GETBULK; there is no SET method (SEC-121). The session applies the device's request shape
 * (GET batch, GETBULK max-repetitions, halved on {@code tooBig} and remembered per device), at most
 * one outstanding PDU per device and at most {@link #MAX_REQUESTS_PER_SECOND} requests per second,
 * and never runs past the run's deadline.
 *
 * <p>Not thread-safe: an item uses it on the thread that runs it, during its run only.
 */
public interface SnmpSession {

  /** Default GET batch (OIDs per GET PDU). */
  int DEFAULT_GET_BATCH = 10;

  /** Largest GET batch. */
  int MAX_GET_BATCH = 60;

  /** Default GETBULK max-repetitions. */
  int DEFAULT_MAX_REPETITIONS = 10;

  /** Largest GETBULK max-repetitions. */
  int MAX_REPETITIONS = 25;

  /** Default cap of varbinds one item run reads. */
  int DEFAULT_VARBIND_CAP = 10_000;

  /** Hard cap of varbinds one item run reads. */
  int HARD_VARBIND_CAP = 50_000;

  /** Requests per second per device (token bucket). */
  int MAX_REQUESTS_PER_SECOND = 20;

  /** The protocol version of the session (v2c or v3). */
  SnmpVersion version();

  /**
   * GETs {@code oids} (split into batches); the result has one varbind per requested OID in request
   * order, with {@link SnmpValue#noSuchObject()} or {@link SnmpValue#noSuchInstance()} where the
   * device has none.
   */
  List<VarBind> get(List<Oid> oids) throws SnmpException;

  /** GETNEXT of each OID (one varbind per requested OID, in order). */
  List<VarBind> getNext(List<Oid> oids) throws SnmpException;

  /**
   * Walks the subtree under {@code root} with GETBULK, at most {@code limit} varbinds (in OID
   * order, exception values left out). Stops at the end of the subtree, the limit or the deadline.
   */
  List<VarBind> walk(Oid root, int limit) throws SnmpException;

  /**
   * Reads the columns of one table with GETBULK (several columns per PDU), at most {@code limit}
   * varbinds; {@link SnmpTable#truncated()} when the limit or deadline stopped it.
   */
  SnmpTable bulkTable(List<Oid> columns, int limit) throws SnmpException;

  /**
   * Reads the given columns of the given rows with GET (index by index; docs/24 section 5.3: a few
   * monitored interfaces of a large switch).
   */
  SnmpTable getRows(List<Oid> columns, List<Oid> indexes) throws SnmpException;

  /** Requests sent in this run so far. */
  int requests();

  /** Varbinds received in this run so far. */
  int varBinds();

  /** The device's current GET batch (after {@code tooBig} reductions). */
  int getBatch();

  /** The device's current GETBULK max-repetitions. */
  int maxRepetitions();
}
